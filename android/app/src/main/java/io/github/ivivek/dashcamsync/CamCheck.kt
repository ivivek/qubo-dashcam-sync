package io.github.ivivek.dashcamsync

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Debug tool: is a missing drive the camera's doing or the sync's? Reads only the camera's folder
 * listings (GET), never its files. A drive is a run of video clips with no break over 3 min; for each,
 * the GPS files on the camera are compared with the synced copy in [dest]. Run it right after a GPS
 * sync, so "not on the phone" means the sync didn't get it.
 *
 * The report has clock times and counts only: local GPS files are read for point counts, fix and
 * distance, never coordinates. No Android APIs, so JVM tests run it against tools/mockcam.py.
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
        private const val RUN_GAP_MS = 3 * 60_000L          // a longer break between clips = camera was off
        private const val GPS_GAP_MS = 10 * 60_000L         // GPS files without clips: ~5-min files per drive
        private const val EARLY_MS = 2 * 60_000L            // a drive's GPS may start just before its first clip
        private val CLIP = Regex("""_(\d{13})\.mp4$""", RegexOption.IGNORE_CASE)
        private val GPS_NAME = Regex("""G_(\d+)\.gps$""", RegexOption.IGNORE_CASE)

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
        var noGps = 0                                       // camera: no GPS file for a drive
        var noFix = 0                                       // camera: GPS files, but no fix
        var missing = 0                                     // sync: drives with GPS files not on the phone
        var odd = 0                                         // folders the sync skips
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
                "$odd folder${s(odd)} the sync skips".takeIf { odd > 0 },
            )
            val head = if (issues.isEmpty()) "✅ Camera check: $drives drive${s(drives)} in $days day${s(days)}, all GPS on the phone"
                       else "⚠️ Camera check: $drives drive${s(drives)} · " + issues.joinToString(" · ")
            return head + if (stopped) " (stopped early)" else ""
        }

        fun text() = (listOf(summary()) + lines).joinToString("\n")       // each day starts with a blank line
    }

    private class Gps(val path: String, val start: Long, val listed: Long?)
    private class Drive(val start: Long, val end: Long, val clips: Int) {
        val gps = mutableListOf<Gps>()
    }

    @Volatile private var current: HttpURLConnection? = null
    private val r = Result()

    fun run(timeLimitMs: Long): Result {
        val deadline = System.nanoTime() + timeLimitMs * 1_000_000
        val clips = mutableListOf<Long>()
        val gps = mutableListOf<Gps>()
        try {
            val devs = list(CamSync.ROOT)?.filter { it.first.endsWith("/") }
                ?: throw IOException("card folder not found")
            val dayDirs = devs.flatMap { dev -> list(dev.first + "Recordings/").orEmpty().map { it.first }.filter { it.endsWith("/") } }
            for ((i, dir) in dayDirs.withIndex()) {
                if (cancelled() || System.nanoTime() > deadline) {
                    r.stopped = true
                    break
                }
                progress(i, dayDirs.size)
                val name = CamSync.name(dir)
                val dayClips = list(dir).orEmpty().mapNotNull { CLIP.find(it.first)?.groupValues?.get(1)?.toLong() }
                val dayGps = list(dir + "GPS/").orEmpty().mapNotNull { (p, size) ->
                    GPS_NAME.find(p)?.let { Gps(p, it.groupValues[1].toLong(), humanBytes(size)) }
                }
                val ms = CamSync.dayMs(name)
                if (ms == null) {                           // e.g. Emergency00: only worth a line if it holds something
                    if (dayClips.isNotEmpty() || dayGps.isNotEmpty()) {
                        r.odd++
                        r.lines += "⚠️ Folder \"$name\": not a date, the sync skips it " +
                            "(${dayClips.size} clip${s(dayClips.size)}, ${dayGps.size} GPS file${s(dayGps.size)})"
                    }
                    continue
                }
                if (name.takeLast(4).toInt() < 2024) r.lines += "⚠️ Folder $name: the camera's clock was wrong"
                clips += dayClips
                gps += dayGps
            }
        } catch (e: Exception) {
            if (cancelled()) r.stopped = true else r.error = "${e.javaClass.simpleName}: ${e.message}"
        }
        if (r.error == null) report(drives(clips.sorted(), gps.sortedBy { it.start }), gps.maxByOrNull { it.start })
        return r
    }

    /** Cancel from another thread: cut the request in flight. */
    fun abort() {
        current?.disconnect()
    }

    /** Clip runs, each with the GPS files that start in it; GPS files outside every run form their own drives. */
    private fun drives(clips: List<Long>, gps: List<Gps>): List<Drive> {
        val drives = mutableListOf<Drive>()
        var i = 0
        while (i < clips.size) {
            var j = i
            while (j + 1 < clips.size && clips[j + 1] - clips[j] <= RUN_GAP_MS) j++
            drives += Drive(clips[i], clips[j] + CLIP_MS, j - i + 1)
            i = j + 1
        }
        val loose = mutableListOf<Gps>()
        for (g in gps) drives.firstOrNull { g.start in it.start - EARLY_MS..it.end }?.gps?.add(g) ?: loose.add(g)
        var k = 0
        while (k < loose.size) {                             // videos overwritten, GPS still there
            var m = k
            while (m + 1 < loose.size && loose[m + 1].start - loose[m].start <= GPS_GAP_MS) m++
            drives += Drive(loose[k].start, loose[m].start + 5 * 60_000L, 0).apply { this.gps += loose.subList(k, m + 1) }
            k = m + 1
        }
        return drives.sortedBy { it.start }
    }

    private fun report(drives: List<Drive>, newestGps: Gps?) {
        val dayFmt = SimpleDateFormat("dd-MMM-yyyy", Locale.US)
        val hm = SimpleDateFormat("HH:mm", Locale.US)
        val newestClipDrive = drives.lastOrNull { it.clips > 0 }
        val byDay = drives.groupBy { dayFmt.format(Date(it.start)) }
        r.days = byDay.size
        r.drives = drives.size
        for ((day, ds) in byDay.entries.sortedByDescending { it.value.first().start }) {
            r.lines += ""
            r.lines += "$day · ${ds.size} drive${s(ds.size)}"
            for (d in ds.sortedByDescending { it.start }) {
                val mins = (d.end - d.start) / 60_000
                val what = if (d.clips > 0) "$mins min, ${d.clips} clip${s(d.clips)}" else "GPS only: the videos are gone"
                val now = if (d === newestClipDrive) " · camera on now" else ""
                r.lines += "  ${hm.format(Date(d.start))}–${hm.format(Date(d.end))} ($what$now)  ${verdict(d, newestGps)}"
            }
        }
    }

    private fun verdict(d: Drive, newestGps: Gps?): String {
        if (d.gps.isEmpty()) {
            r.noGps++
            return "⚠️ camera: no GPS file for this drive" + if (d.end - d.start <= 3 * 60_000L) " (short: parked, or no fix yet?)" else ""
        }
        var points = 0
        var fix = 0
        var km = 0.0
        var notHere = 0
        for (g in d.gps) {
            val local = File(dest, g.path.removePrefix(CamSync.ROOT))
            // The camera rounds sizes; the newest file may still be growing.
            val whole = local.exists() && (g === newestGps || g.listed == null || local.length() >= g.listed * 9 / 10)
            if (!whole) {
                notHere++
                continue
            }
            local.forEachLine { line ->
                if (!line.startsWith("T-")) return@forEachLine
                points++
                val lat = line.split('\t').firstOrNull { it.startsWith("LT-") }?.drop(3)?.trimStart('N', 'S')?.toDoubleOrNull()
                val lon = line.split('\t').firstOrNull { it.startsWith("LG-") }?.drop(3)?.trimStart('E', 'W')?.toDoubleOrNull()
                if (lat != null && lon != null && !(lat == 0.0 && lon == 0.0)) fix++
            }
            km += Trips.km(local)
        }
        val files = "${d.gps.size} GPS file${s(d.gps.size)}"
        return when {
            notHere > 0 -> {
                r.missing++
                "❌ sync: $notHere of $files on the camera not on the phone (or shorter)"
            }
            fix == 0 -> {
                r.noFix++
                "⚠️ camera: $files, but no GPS fix (0 of $points points)"
            }
            else -> "✅ $files · $fix points · " + "%.1f km".format(Locale.US, km)
        }
    }

    private fun list(path: String): List<Pair<String, String>>? {
        val c = open(URL(base + path.replace(" ", "%20")))
        current = c
        c.connectTimeout = 5_000
        c.readTimeout = 15_000
        try {
            if (c.responseCode == 404) return null
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode} listing")
            return CamSync.parseListing(c.inputStream.bufferedReader().readText(), path)
        } finally {
            c.disconnect()
        }
    }
}
