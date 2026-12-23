package io.github.ivivek.dashcamsync

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Debug tool: is a missing drive the camera's doing or the sync's? A drive is a run of video clips
 * (locked ones in Recordings/Emergency00 included) with no break over 3 min. For each it compares the
 * camera's GPS files with the synced copy in [dest] and shows how much of the drive the GPS covers.
 * For short breaks between drives it shows the evidence for why the camera stopped: did its last
 * clip get finished (moov index written) or was it cut off (power lost), was there a jolt, and did
 * the timelapse photos (one every 12.3 s while the camera has power) go on through the break?
 *
 * Reads only the camera's folder listings, plus the 16-byte MP4 box headers of a drive's last clip,
 * never photos, frames or GPS from the camera. Local GPS files are read for point times, fix and
 * distance only. The report has clock times and counts, never coordinates. Run it right after a GPS
 * sync, so "not on the phone" means the sync didn't get it. No Android APIs (JVM tests run it
 * against tools/mockcam.py).
 */
class CamCheck(
    private val base: String,
    private val dest: File,
    private val open: (URL) -> HttpURLConnection,
    private val progress: (done: Int, total: Int) -> Unit = { _, _ -> },
    private val cancelled: () -> Boolean = { false },
) {
    companion object {
        private const val CLIP_MS = 60_000L                 // loop recording: 1-min clips (DESIGN §1.8)
        private const val RUN_GAP_MS = 3 * 60_000L          // a longer break between clips = not recording
        private const val GPS_GAP_MS = 10 * 60_000L         // GPS files without clips: ~5-min files per drive
        private const val EARLY_MS = 2 * 60_000L            // a drive's GPS may start just before its first clip
        private const val STOP_MS = 90 * 60_000L            // breaks up to this long get the evidence line
        private const val PHOTO_GAP_MS = 60_000L            // timelapse every 12.3 s: a longer gap = no power
        private const val TRIP_GAP_MS = 5 * 60_000L
        private val CLIP = Regex("""_(\d{13})\.mp4$""", RegexOption.IGNORE_CASE)
        private val GPS_NAME = Regex("""G_(\d+)\.gps$""", RegexOption.IGNORE_CASE)
        private val PHOTO = Regex("""_(\d{13})\.jpe?g$""", RegexOption.IGNORE_CASE)
        private val EVENT = Regex("""EVENT_(\d{14})\.jpe?g$""", RegexOption.IGNORE_CASE)

        /** The camera's rounded size column ("344", "2.1k", "4.2M") in bytes, or null. */
        fun humanBytes(s: String): Long? {
            val t = s.trim()
            val mult = when (t.lastOrNull()?.uppercaseChar()) { 'K' -> 1e3; 'M' -> 1e6; 'G' -> 1e9; else -> 1.0 }
            val num = (if (mult == 1.0) t else t.dropLast(1)).toDoubleOrNull() ?: return null
            return (num * mult).toLong()
        }

        private fun s(n: Int) = if (n == 1) "" else "s"
    }

    class Result {
        var days = 0
        var drives = 0
        var noGps = 0                                       // camera: no GPS for a drive
        var noFix = 0                                       // camera: GPS files, but no fix
        var missing = 0                                     // sync: drives with GPS files not on the phone
        var odd = 0                                         // GPS in folders the sync skips
        var unfinished = 0                                  // drives whose last clip was cut off
        var offStops = 0                                    // short breaks with no photos either: no power
        var onStops = 0                                     // short breaks with photos going on: on, not recording
        var stopped = false
        var error: String? = null
        val lines = mutableListOf<String>()

        /** One line, counts only (notification, log). */
        fun summary(): String {
            if (error != null) return "❌ Camera check failed: $error"
            val issues = listOfNotNull(
                "$noGps without GPS on the camera".takeIf { noGps > 0 },
                "$noFix without a GPS fix".takeIf { noFix > 0 },
                "$missing with GPS missing on the phone".takeIf { missing > 0 },
                "$odd folder${s(odd)} with GPS the sync skips".takeIf { odd > 0 },
                "$unfinished ending in a cut-off clip".takeIf { unfinished > 0 },
                "$offStops short stop${s(offStops)} with the camera off".takeIf { offStops > 0 },
                "$onStops with the camera on but not recording".takeIf { onStops > 0 },
            )
            val head = if (issues.isEmpty()) "✅ Camera check: $drives drive${s(drives)} in $days day${s(days)}, all GPS on the phone"
                       else "⚠️ Camera check: $drives drive${s(drives)} · " + issues.joinToString(" · ")
            return head + if (stopped) " (stopped early)" else ""
        }

        fun text() = (listOf(summary()) + lines).joinToString("\n")       // each day starts with a blank line
    }

    private class Clip(val t: Long, val path: String, val locked: Boolean)
    private class Gps(val path: String, val start: Long, val listed: Long?)
    private class Pt(val t: Long, val file: Int, val pds: Double?)
    private class Drive(val start: Long, val end: Long, val clips: List<Clip>) {
        val gps = mutableListOf<Gps>()
        var from = start                                    // GPS window (GPS-only drives: from their points)
        var to = end
    }

    @Volatile private var current: HttpURLConnection? = null
    private val r = Result()
    private val dayFmt = SimpleDateFormat("dd-MMM-yyyy", Locale.US)
    private val hm = SimpleDateFormat("HH:mm", Locale.US)

    fun run(timeLimitMs: Long): Result {
        val deadline = System.nanoTime() + timeLimitMs * 1_000_000
        val clips = mutableListOf<Clip>()
        val gps = mutableListOf<Gps>()
        val photos = mutableListOf<Long>()
        val events = mutableListOf<Long>()
        val photoDays = mutableSetOf<String>()              // days whose Timelapse folder exists
        try {
            val devs = list(CamSync.ROOT)?.filter { it.first.endsWith("/") }?.map { it.first }
                ?: throw IOException("card folder not found")
            val dayDirs = devs.flatMap { dev -> list(dev + "Recordings/").orEmpty().map { dev to it.first }.filter { it.second.endsWith("/") } }
            for ((i, dd) in dayDirs.withIndex()) {
                if (cancelled() || System.nanoTime() > deadline) {
                    r.stopped = true
                    break
                }
                progress(i, dayDirs.size)
                val (dev, dir) = dd
                val name = CamSync.name(dir)
                val locked = CamSync.dayMs(name) == null    // e.g. Emergency00: event-locked clips
                clips += list(dir).orEmpty().mapNotNull { (p, _) ->
                    CLIP.find(p)?.let { Clip(it.groupValues[1].toLong(), p, locked) }
                }
                val dayGps = list(dir + "GPS/").orEmpty().mapNotNull { (p, size) ->
                    GPS_NAME.find(p)?.let { Gps(p, it.groupValues[1].toLong(), humanBytes(size)) }
                }
                if (locked) {
                    if (dayGps.isNotEmpty()) {
                        r.odd++
                        r.lines += "⚠️ Folder \"$name\": ${dayGps.size} GPS file${s(dayGps.size)} the sync skips"
                    }
                    continue
                }
                if (name.takeLast(4).toInt() < 2024) r.lines += "⚠️ Folder $name: the camera's clock was wrong"
                gps += dayGps
                val tl = files(dev + "Timelapse/" + name + "/", 3)
                if (tl != null) {
                    photoDays += name
                    photos += tl.mapNotNull { PHOTO.find(it)?.groupValues?.get(1)?.toLong() }
                }
                val ev = SimpleDateFormat("ddMMyyyyHHmmss", Locale.US)
                events += list(dev + "Images/" + name + "/").orEmpty().mapNotNull { (p, _) ->
                    EVENT.find(p)?.let { m -> try { ev.parse(m.groupValues[1])?.time } catch (e: Exception) { null } }
                }
            }
            if (clips.any { it.locked }) {
                val n = clips.count { it.locked }
                r.lines += "Locked clips (Emergency00): $n, counted in the drives"
            }
            val sorted = clips.groupBy { it.t }.map { (_, cs) -> cs.firstOrNull { !it.locked } ?: cs.first() }.sortedBy { it.t }
            report(drives(sorted, gps.sortedBy { it.start }), gps, photos.sorted(), photoDays, (events + clips.filter { it.locked }.map { it.t }).sorted())
        } catch (e: Exception) {
            if (cancelled()) r.stopped = true else r.error = "${e.javaClass.simpleName}: ${e.message}"
        }
        return r
    }

    /** Cancel from another thread: cut the request in flight. */
    fun abort() {
        current?.disconnect()
    }

    /** Clip runs, each with the GPS files that start in it; GPS files outside every run form their own drives. */
    private fun drives(clips: List<Clip>, gps: List<Gps>): List<Drive> {
        val drives = mutableListOf<Drive>()
        var i = 0
        while (i < clips.size) {
            var j = i
            while (j + 1 < clips.size && clips[j + 1].t - clips[j].t <= RUN_GAP_MS) j++
            drives += Drive(clips[i].t, clips[j].t + CLIP_MS, clips.subList(i, j + 1))
            i = j + 1
        }
        val loose = mutableListOf<Gps>()
        for (g in gps) drives.firstOrNull { g.start in it.start - EARLY_MS..it.end }?.gps?.add(g) ?: loose.add(g)
        var k = 0
        while (k < loose.size) {                             // videos overwritten, GPS still there
            var m = k
            while (m + 1 < loose.size && loose[m + 1].start - loose[m].start <= GPS_GAP_MS) m++
            drives += Drive(loose[k].start, loose[m].start + 5 * 60_000L, emptyList()).apply { this.gps += loose.subList(k, m + 1) }
            k = m + 1
        }
        return drives.sortedBy { it.start }
    }

    private fun report(drives: List<Drive>, allGps: List<Gps>, photos: List<Long>, photoDays: Set<String>, jolts: List<Long>) {
        // Local points (times, fix, per-file distance) of every camera GPS file that's on the phone.
        val newestGps = allGps.maxByOrNull { it.start }
        val whole = allGps.associateWith { g ->
            val f = File(dest, g.path.removePrefix(CamSync.ROOT))
            f.exists() && (g === newestGps || g.listed == null || f.length() >= g.listed * 9 / 10)  // sizes are rounded
        }
        val fixCount = mutableMapOf<Gps, Int>()
        val pts = mutableListOf<Pt>()
        for ((idx, g) in allGps.withIndex()) {
            if (whole[g] != true) continue
            var fix = 0
            File(dest, g.path.removePrefix(CamSync.ROOT)).forEachLine { line ->
                if (!line.startsWith("T-")) return@forEachLine
                val fields = line.split('\t')
                val t = fields[0].drop(2).toLongOrNull() ?: return@forEachLine
                val lat = fields.firstOrNull { it.startsWith("LT-") }?.drop(3)?.trimStart('N', 'S')?.toDoubleOrNull()
                val lon = fields.firstOrNull { it.startsWith("LG-") }?.drop(3)?.trimStart('E', 'W')?.toDoubleOrNull()
                if (lat == null || lon == null || (lat == 0.0 && lon == 0.0)) return@forEachLine
                fix++
                pts += Pt(t, idx, fields.firstOrNull { it.startsWith("pDS-") }?.drop(4)?.toDoubleOrNull())
            }
            fixCount[g] = fix
        }
        pts.sortBy { it.t }
        for (d in drives.filter { it.clips.isEmpty() }) {   // GPS-only: the window is where its points are
            val idx = d.gps.map { allGps.indexOf(it) }.toSet()
            val own = pts.filter { it.file in idx }
            if (own.isNotEmpty()) { d.from = own.first().t; d.to = own.last().t }
        }
        // GPS points outside every drive: the camera logged GPS while it recorded no video.
        val outside = pts.filter { p -> drives.none { p.t in it.from - CLIP_MS..it.to + CLIP_MS } }
        val runs = mutableListOf<List<Pt>>()
        for (p in outside) if (runs.isEmpty() || p.t - runs.last().last().t > TRIP_GAP_MS) runs += listOf(p) else runs[runs.size - 1] = runs.last() + p

        val clipDrives = drives.filter { it.clips.isNotEmpty() }
        val newestClipDrive = clipDrives.lastOrNull()
        val stopAfter = clipDrives.zipWithNext().filter { (a, b) -> b.start - a.end <= STOP_MS }.associate { it.first to it.second }

        class Item(val t: Long, val lines: List<String>)
        val items = mutableListOf<Item>()
        for (d in drives) {
            val ls = mutableListOf(driveLine(d, d === newestClipDrive, pts, whole, fixCount, jolts))
            val next = stopAfter[d]
            if (next != null && d !== newestClipDrive) ls += stopLine(d, next, photos, photoDays)
            items += Item(d.start, ls)
        }
        for (run in runs) items += Item(run.first().t,
            listOf("  ${hm.format(Date(run.first().t))}–${hm.format(Date(run.last().t))}  ⚠️ GPS without video " +
                "(${run.size} point${s(run.size)}): camera on, not recording?"))
        r.drives = drives.size
        val byDay = items.groupBy { dayFmt.format(Date(it.t)) }
        r.days = byDay.size
        for ((day, its) in byDay.entries.sortedByDescending { e -> e.value.maxOf { it.t } }) {
            val n = drives.count { dayFmt.format(Date(it.start)) == day }
            val dayPhotos = photos.filter { dayFmt.format(Date(it)) == day }
            val power = when {
                dayPhotos.isNotEmpty() -> " · camera on (photos): " + photoRuns(dayPhotos)
                day in photoDays -> " · no timelapse photos"
                else -> ""
            }
            r.lines += ""
            r.lines += "$day · $n drive${s(n)}$power"
            for (it in its.sortedBy { it.t }) r.lines += it.lines
        }
    }

    private fun driveLine(d: Drive, now: Boolean, pts: List<Pt>, whole: Map<Gps, Boolean>,
                          fixCount: Map<Gps, Int>, jolts: List<Long>): String {
        val mins = maxOf(1L, (d.to - d.from + 30_000) / 60_000)
        val locked = d.clips.count { it.locked }
        val what = when {
            d.clips.isEmpty() -> "GPS only: the videos are gone"
            else -> "$mins min, ${d.clips.size} clip${s(d.clips.size)}" + (if (locked > 0) ", $locked locked" else "") +
                (if (now) " · camera on now" else "")
        }
        val jolt = jolts.filter { it in d.start..d.end + 30_000 }
            .map { hm.format(Date(it)) }.distinct()          // an EVENT photo and its locked clip: one jolt
            .let { js -> if (js.isEmpty()) "" else " · jolt " + js.take(3).joinToString(", ") }
        val notHere = d.gps.count { whole[it] != true }
        val inside = pts.filter { it.t in d.from..d.to }
        val verdict = when {
            notHere > 0 -> {
                r.missing++
                "❌ sync: $notHere of ${d.gps.size} GPS file${s(d.gps.size)} on the camera not on the phone (or shorter)"
            }
            inside.isEmpty() && d.gps.isNotEmpty() && d.gps.all { (fixCount[it] ?: 0) == 0 } -> {
                r.noFix++
                "⚠️ camera: ${d.gps.size} GPS file${s(d.gps.size)}, but no GPS fix"
            }
            inside.isEmpty() -> {
                r.noGps++
                "⚠️ camera: no GPS for this drive" + if (mins <= 3) " (short: parked, or no fix yet?)" else ""
            }
            else -> {
                val covered = inside.map { (it.t - d.from) / 60_000 }.toSet().size.coerceAtMost(mins.toInt())
                val km = inside.groupBy { it.file }.values.sumOf { ps ->
                    val ds = ps.mapNotNull { it.pds }
                    if (ds.isEmpty()) 0.0 else ds.max() - ds.min()
                }
                val every = (d.to - d.from) / 1000 / inside.size
                "✅ ${inside.size} point${s(inside.size)} · " + "%.1f km".format(Locale.US, km) +
                    " · GPS in $covered of $mins min" + (if (every > 8) ", 1 point per $every s" else "")
            }
        }
        return "  ${hm.format(Date(d.start))}–${hm.format(Date(d.end))} ($what)  $verdict$jolt"
    }

    /** Why the camera stopped between [a] and [b]: its last clip, and the photos during the break. */
    private fun stopLine(a: Drive, b: Drive, photos: List<Long>, photoDays: Set<String>): String {
        val gapMin = (b.start - a.end + 30_000) / 60_000
        val ending = when (a.clips.lastOrNull { !it.locked }?.let { finished(it.path) }) {
            true -> "last clip finished"
            false -> { r.unfinished++; "last clip cut off (power lost?)" }
            null -> "last clip not checked"
        }
        val inGap = photos.filter { it > a.end + 15_000 && it < b.start - 15_000 }
        val power = when {
            dayFmt.format(Date(a.end)) !in photoDays && inGap.isEmpty() -> "no timelapse photos for this day"
            inGap.isEmpty() -> { r.offStops++; "no photos either → camera off" }
            else -> {
                val covered = inGap.map { (it - a.end) / 60_000 }.toSet().size
                if (covered * 10 >= gapMin * 8) { r.onStops++; "photos go on → camera on, not recording" }
                else "photos for $covered of $gapMin min → camera on part of the time"
            }
        }
        return "    ↳ then $gapMin min without video: $ending · $power"   // GPS in the break: its own line
    }

    /** "15:02–15:06, 16:37–17:36" from timelapse photo times (no photo for over a minute = no power). */
    private fun photoRuns(ts: List<Long>): String {
        val runs = mutableListOf<Pair<Long, Long>>()
        for (t in ts) if (runs.isEmpty() || t - runs.last().second > PHOTO_GAP_MS) runs += t to t else runs[runs.size - 1] = runs.last().first to t
        val shown = runs.take(12).joinToString(", ") { "${hm.format(Date(it.first))}–${hm.format(Date(it.second))}" }
        return shown + if (runs.size > 12) ", … (${runs.size} runs)" else ""
    }

    /**
     * Did the camera finish this clip, i.e. write its moov index at the end? A clip cut off by a power
     * loss has none. Reads only top-level box headers (16 bytes each), null if it can't tell.
     */
    private fun finished(path: String): Boolean? = try {
        val total = head(path)
        if (total <= 0) null else {
            var pos = 0L
            var result: Boolean? = false
            for (n in 0 until 8) {
                if (pos + 8 > total) break
                val h = range(path, pos)
                if (h.size < 8) { result = null; break }
                var size = h.u32(0)
                if (size == 1L) {                               // 64-bit size follows the type
                    if (h.size < 16) { result = null; break }
                    size = (h.u32(8) shl 32) or h.u32(12)
                } else if (size == 0L) {                        // box runs to the end of the file
                    size = total - pos
                }
                if (size < 8 || pos + size > total) break       // truncated box: not finished
                if (String(h, 4, 4, Charsets.US_ASCII) == "moov") { result = true; break }
                pos += size
            }
            result
        }
    } catch (e: IOException) {
        null
    }

    private fun ByteArray.u32(i: Int) = ((this[i].toLong() and 0xff) shl 24) or ((this[i + 1].toLong() and 0xff) shl 16) or
        ((this[i + 2].toLong() and 0xff) shl 8) or (this[i + 3].toLong() and 0xff)

    // ------------------------------------------------------------------ HTTP (GET/HEAD only)

    private fun conn(path: String, method: String = "GET"): HttpURLConnection {
        val c = open(URL(base + path.replace(" ", "%20")))
        current = c
        c.requestMethod = method
        c.connectTimeout = 5_000
        c.readTimeout = 15_000
        return c
    }

    private fun list(path: String): List<Pair<String, String>>? {
        val c = conn(path)
        try {
            if (c.responseCode == 404) return null
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode} listing")
            return CamSync.parseListing(c.inputStream.bufferedReader().readText(), path)
        } finally {
            c.disconnect()
        }
    }

    /** File paths under a folder, [depth] levels down; null if the folder doesn't exist. */
    private fun files(path: String, depth: Int): List<String>? {
        val entries = list(path) ?: return null
        return entries.flatMap { (p, _) ->
            if (!p.endsWith("/")) listOf(p) else if (depth > 1) files(p, depth - 1).orEmpty() else emptyList()
        }
    }

    private fun head(path: String): Long {
        val c = conn(path, "HEAD")
        try {
            return if (c.responseCode == 200) c.contentLengthLong else -1
        } finally {
            c.disconnect()
        }
    }

    /** Up to 16 bytes at [pos]: one box header. */
    private fun range(path: String, pos: Long): ByteArray {
        val c = conn(path)
        c.setRequestProperty("Range", "bytes=$pos-${pos + 15}")
        try {
            if (c.responseCode != 206 && !(c.responseCode == 200 && pos == 0L)) throw IOException("HTTP ${c.responseCode}")
            val buf = ByteArray(16)
            var n = 0
            c.inputStream.use { s ->
                while (n < 16) {
                    val k = s.read(buf, n, 16 - n)
                    if (k < 0) break
                    n += k
                }
            }
            return buf.copyOf(n)
        } finally {
            c.disconnect()
        }
    }
}
