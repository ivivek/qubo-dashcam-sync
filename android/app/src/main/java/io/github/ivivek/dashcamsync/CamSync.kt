package io.github.ivivek.dashcamsync

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Incremental camera -> phone sync of GPS tracks and photos: the GPS/photo part of sync.py,
 * same folder tree and same `.sync_state.json` keys. GPS first, then the newest photos, within
 * a time limit. No Android APIs, so JVM unit tests can run it against tools/mockcam.py.
 *
 * Reports counts and status only, never file contents or coordinates.
 */
class CamSync(
    private val base: String,                            // e.g. http://192.168.1.1:8080
    private val dest: File,
    private val open: (URL) -> HttpURLConnection,        // over the camera network on the phone
    private val log: (String) -> Unit = {},
    private val progress: (phase: String, done: Int, total: Int) -> Unit = { _, _, _ -> },
    private val cancelled: () -> Boolean = { false },
) {
    companion object {
        const val ROOT = "/HERO_IOTG/"
        private val ROW = Regex(
            """<a href="([^"?]+)">[^<]*</a></td><td>(?:&nbsp;)*([^<]*)</td><td>(?:&nbsp;)*([^<]*)</td>""",
            RegexOption.IGNORE_CASE,
        )
        private val GPS_NAME = Regex("""G_(\d+)\.gps$""", RegexOption.IGNORE_CASE)
        private val PHOTO = Regex("""\.jpe?g$""", RegexOption.IGNORE_CASE)
        private val GPS_FIELD = Regex("""^(T|LT|LG|Alt)-?([NSEW]?)(-?[\d.]+)$""")

        fun dayMs(name: String): Long? = try {
            SimpleDateFormat("dd-MMM-yyyy", Locale.US).apply { isLenient = false }.parse(name)?.time
        } catch (e: Exception) {
            null
        }

        fun name(path: String) = path.trimEnd('/').substringAfterLast('/')

        /** Rows of a camera "Index of" page for [path]: (absolute path, human size); folders end in '/'. */
        fun parseListing(html: String, path: String): List<Pair<String, String>> =
            ROW.findAll(html).map { it.groupValues[1] to it.groupValues[3] }
                .filter { !it.first.endsWith("/..") }
                .map { if (it.first.startsWith("/")) it else (path + it.first) to it.second }
                .filter { it.first.startsWith(path) && it.first != path }
                .toList()
    }

    class Result {
        var gpsFiles = 0
        var gpsPoints = 0
        var trips = 0                                    // drives that got new GPS points
        var km = 0.0                                     // new distance, from the camera's per-file pDS
        var photos = 0
        var photosLeft = 0
        var bytes = 0L
        var failed = 0
        var timedOut = false
        var cancelled = false
        var secs = 0.0
        var error: String? = null
        val gpxDays = sortedSetOf<String>()

        fun summary(): String {
            val parts = mutableListOf<String>()
            Trips.text(trips, km)?.let { parts += it }
            if (photos > 0) parts += "$photos photo${if (photos == 1) "" else "s"}"
            if (bytes > 0) parts += if (bytes >= 1e6) "%.1f MB".format(Locale.US, bytes / 1e6)
                                    else "${bytes / 1000} kB"
            parts += "%.0f s".format(Locale.US, secs)
            val head = when {
                error != null -> "❌ $error"
                cancelled -> "⏹ Cancelled"
                gpsFiles == 0 && photos == 0 && !timedOut && failed == 0 -> "✅ Up to date"
                timedOut || failed > 0 -> "⚠️ Partial"
                else -> "✅ Synced"
            }
            val tail = mutableListOf<String>()
            if (timedOut && !cancelled) tail += if (photosLeft > 0) "time limit, $photosLeft photos left for next tap"
                                  else "time limit, rest next tap"
            if (failed > 0) tail += "$failed failed, retried next tap"
            return (listOf(head) + parts).joinToString(" · ") +
                if (tail.isEmpty()) "" else "\n" + tail.joinToString(", ")
        }
    }

    private class Entry(val path: String, val listedSize: String)

    private val r = Result()
    private val newGps = mutableMapOf<File, Long>()      // local GPS files that got new points -> bytes before
    @Volatile private var current: HttpURLConnection? = null   // for abort()
    private var deadline = 0L
    private val closed = mutableSetOf<String>()          // GPS files that can't change any more
    private val gpsDone = mutableSetOf<String>()         // GPS day folders with every file closed
    private val photoDone = mutableSetOf<String>()       // past photo day folders fully downloaded
    private val stateFile = File(dest, ".sync_state.json")

    private fun timeLeft() = deadline - System.nanoTime()
    private fun outOfTime(): Boolean {
        if (cancelled()) r.cancelled = true
        if (r.cancelled || timeLeft() <= 0) r.timedOut = true
        return r.timedOut
    }

    fun run(timeLimitMs: Long, photos: Boolean = true): Result {
        val t0 = System.nanoTime()
        deadline = t0 + timeLimitMs * 1_000_000
        loadState()
        progress("Reading card", 0, 0)
        try {
            val devs = list(ROOT)?.filter { it.path.endsWith("/") }
                ?: throw IOException("card folder not found")
            syncGps(devs)
            if (photos && !outOfTime()) syncPhotos(devs)
        } catch (e: Exception) {
            if (cancelled()) r.cancelled = true            // abort() cut a request: not an error
            else r.error = "${e.javaClass.simpleName}: ${e.message}"
        } finally {
            saveState()
            try {
                buildGpx()
            } catch (e: Exception) {
                log("gpx failed: ${e.javaClass.simpleName}")
            }
            try {
                r.trips = Trips.count(newGps)
            } catch (e: Exception) {
                log("trips failed: ${e.javaClass.simpleName}")
            }
            r.secs = (System.nanoTime() - t0) / 1e9
        }
        log("sync: gps ${r.gpsFiles} files +${r.gpsPoints} pts, ${r.trips} trips " +
            "${"%.1f".format(Locale.US, r.km)} km, photos ${r.photos} (left ${r.photosLeft}), " +
            "${r.bytes} B, failed ${r.failed}, timed out ${r.timedOut}, ${"%.1f".format(Locale.US, r.secs)} s")
        return r
    }

    // ------------------------------------------------------------------ GPS

    private fun syncGps(devs: List<Entry>) {
        val files = mutableListOf<String>()
        for (dev in devs) {
            val days = list(dev.path + "Recordings/")?.filter { it.path.endsWith("/") && dayMs(name(it.path)) != null }
                ?: continue
            for (day in days) {
                val dir = day.path + "GPS/"
                if (dir in gpsDone) continue
                if (outOfTime()) return
                list(dir)?.forEach { if (GPS_NAME.containsMatchIn(it.path)) files += it.path }
            }
        }
        val epoch = { f: String -> GPS_NAME.find(f)!!.groupValues[1].toLong() }
        val newest = files.maxOfOrNull(epoch) ?: 0
        val ordered = files.sortedByDescending(epoch)      // the trip that just ended first
        for ((i, f) in ordered.withIndex()) {
            if (outOfTime()) break
            progress("GPS", i, ordered.size)
            gpsFile(f, older = epoch(f) < newest)
        }
        // A day folder is finished once every GPS file in it is closed (and it isn't the newest day).
        val byDir = files.groupBy { it.substringBeforeLast('/') + "/" }
        val newestDir = byDir.maxByOrNull { (_, fs) -> fs.maxOf(epoch) }?.key
        for ((d, fs) in byDir) if (d != newestDir && fs.all { it in closed }) gpsDone += d
        closed.retainAll { it in files || gpsDone.any { d -> it.startsWith(d) } }
    }

    /** A .gps file is final once a newer one exists AND we checked it after that. */
    private fun gpsFile(remote: String, older: Boolean) {
        val local = local(remote)
        if (remote in closed && local.exists()) return
        try {
            var oldPts = 0
            var oldKm = 0.0
            val oldSize = if (local.exists()) local.length() else 0L
            if (local.exists()) {
                if (headSize(remote) == local.length()) {
                    if (older) closed += remote
                    return
                }
                oldPts = points(local)                     // grew (or changed): fetch it whole again
                oldKm = Trips.km(local)
            }
            r.bytes += download(remote, local)
            r.gpsFiles++
            val pts = points(local) - oldPts
            r.gpsPoints += pts
            r.km += maxOf(0.0, Trips.km(local) - oldKm)
            if (pts > 0) newGps[local] = minOf(newGps[local] ?: oldSize, oldSize)
            r.gpxDays += name(remote.substringBeforeLast("/GPS/"))
            if (older) closed += remote
        } catch (e: Exception) {
            if (cancelled()) return
            r.failed++
            log("gps failed: ${name(remote)} (${e.javaClass.simpleName})")
        }
    }

    private fun points(f: File) = f.useLines { lines -> lines.count { it.startsWith("T-") } }

    // ------------------------------------------------------------------ photos

    private fun syncPhotos(devs: List<Entry>) {
        class Day(val path: String, val ms: Long, val leaves: List<String>)
        val days = mutableListOf<Day>()
        for (dev in devs) {
            for (top in listOf("Timelapse/", "Images/")) {
                for (d in list(dev.path + top).orEmpty()) {
                    val ms = dayMs(name(d.path)) ?: continue
                    if (!d.path.endsWith("/") || d.path in photoDone) continue
                    if (outOfTime()) return
                    val leaves = if (top == "Timelapse/")
                        list(d.path + "DRIVE_MODE/").orEmpty().filter { it.path.endsWith("/") }.map { it.path }
                    else listOf(d.path)
                    days += Day(d.path, ms, leaves)
                }
            }
        }
        val newestMs = days.maxOfOrNull { it.ms }
        val files = mutableMapOf<Day, List<String>>()
        for (day in days) {
            if (outOfTime()) return
            files[day] = day.leaves.flatMap { leaf ->
                list(leaf).orEmpty().map { it.path }.filter { PHOTO.containsMatchIn(it) }
            }
        }
        val todo = files.flatMap { (day, fs) -> fs.filter { !local(it).exists() }.map { day to it } }
            .sortedWith(compareByDescending<Pair<Day, String>> { it.first.ms }.thenByDescending { name(it.second) })
        for ((i, item) in todo.withIndex()) {
            if (outOfTime()) {
                r.photosLeft = todo.size - i
                break
            }
            progress("Photos", i, todo.size)
            try {
                r.bytes += download(item.second, local(item.second))
                r.photos++
            } catch (e: Exception) {
                if (cancelled()) break
                r.failed++
                log("photo failed (${e.javaClass.simpleName})")
            }
        }
        // Past days never get new photos: once all are here, skip listing them next time.
        for ((day, fs) in files) if (day.ms != newestMs && fs.all { local(it).exists() }) photoDone += day.path
    }

    /** Cancel from another thread: cut the request in flight instead of waiting for it to finish. */
    fun abort() {
        current?.disconnect()
    }

    // ------------------------------------------------------------------ HTTP

    private fun conn(path: String, method: String = "GET"): HttpURLConnection {
        val c = open(URL(base + path.replace(" ", "%20")))
        current = c
        c.requestMethod = method
        c.connectTimeout = 5_000
        c.readTimeout = 15_000                               // per read: a dead link fails fast
        return c
    }

    /** Entries of a camera folder (folders end in '/'), or null if it doesn't exist. */
    private fun list(path: String): List<Entry>? {
        val c = conn(path)
        try {
            if (c.responseCode == 404) return null
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode} listing")
            return parseListing(c.inputStream.bufferedReader().readText(), path).map { Entry(it.first, it.second) }
        } finally {
            c.disconnect()
        }
    }

    private fun headSize(path: String): Long {
        val c = conn(path, "HEAD")
        try {
            return if (c.responseCode == 200) c.contentLengthLong else -1
        } finally {
            c.disconnect()
        }
    }

    /** Whole-file download via .part (files here are small); returns bytes. */
    private fun download(remote: String, local: File): Long {
        local.parentFile?.mkdirs()
        val part = File(local.path + ".part")
        val c = conn(remote)
        try {
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            val expected = c.contentLengthLong
            c.inputStream.use { input -> part.outputStream().use { input.copyTo(it, 64 * 1024) } }
            if (expected >= 0 && part.length() != expected) throw IOException("short read")
        } finally {
            c.disconnect()
        }
        if (!part.renameTo(local)) {
            local.delete()
            if (!part.renameTo(local)) throw IOException("rename failed")
        }
        return local.length()
    }

    private fun local(remote: String) = File(dest, remote.removePrefix(ROOT))

    // ------------------------------------------------------------------ state

    private fun loadState() {
        if (!stateFile.exists()) return
        val json = stateFile.readText()
        fun strings(key: String) = Regex(""""$key"\s*:\s*\[(.*?)]""", RegexOption.DOT_MATCHES_ALL)
            .find(json)?.groupValues?.get(1)
            ?.let { Regex(""""((?:[^"\\]|\\.)*)"""").findAll(it).map { m -> m.groupValues[1] }.toList() }
            .orEmpty()
        closed += strings("closed")
        gpsDone += strings("done_dirs")
        photoDone += strings("photo_done_dirs")
    }

    private fun saveState() {
        fun arr(xs: Collection<String>) = xs.sorted().joinToString(", ", "[", "]") {
            "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        }
        dest.mkdirs()
        val tmp = File(stateFile.path + ".tmp")
        tmp.writeText("""{"closed": ${arr(closed)}, "done_dirs": ${arr(gpsDone)}, "photo_done_dirs": ${arr(photoDone)}}""")
        if (!tmp.renameTo(stateFile)) {
            stateFile.delete()
            tmp.renameTo(stateFile)
        }
    }

    // ------------------------------------------------------------------ GPX

    /** Rebuild gpx/<day>.gpx for the days that got new GPS data (same output as sync.py). */
    private fun buildGpx() {
        if (r.gpxDays.isEmpty()) return
        val utc = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val gpxDir = File(dest, "gpx").apply { mkdirs() }
        for (day in r.gpxDays) {
            val gpsFiles = dest.listFiles().orEmpty().flatMap { dev ->
                File(dev, "Recordings/$day/GPS").listFiles().orEmpty().filter { it.name.endsWith(".gps", true) }
            }
            val pts = mutableListOf<Map<String, Double>>()
            for (f in gpsFiles) f.forEachLine { line ->
                val pt = mutableMapOf<String, Double>()
                for (field in line.trim().split('\t')) {
                    val m = GPS_FIELD.matchEntire(field.trim()) ?: continue
                    val (key, hemi, num) = m.destructured
                    pt[key] = num.toDouble() * if (hemi == "S" || hemi == "W") -1 else 1
                }
                if (pt.keys.containsAll(listOf("T", "LT", "LG")) && !(pt["LT"] == 0.0 && pt["LG"] == 0.0)) {
                    pt["LT"] = degrees(pt["LT"]!!, 90.0)
                    pt["LG"] = degrees(pt["LG"]!!, 180.0)
                    pts += pt
                }
            }
            pts.sortBy { it["T"] }
            val out = StringBuilder()
            out.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            out.append("<gpx version=\"1.1\" creator=\"dashcam sync app\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
            out.append("<trk><name>$day</name><trkseg>\n")
            for (p in pts) {
                val ele = p["Alt"]?.let { "<ele>$it</ele>" } ?: ""
                out.append("<trkpt lat=\"%.7f\" lon=\"%.7f\">%s<time>%s</time></trkpt>\n"
                    .format(Locale.US, p["LT"], p["LG"], ele, utc.format(p["T"]!!.toLong())))
            }
            out.append("</trkseg></trk></gpx>\n")
            File(gpxDir, "$day.gpx").writeText(out.toString())
            log("gpx: $day.gpx ${pts.size} points")
        }
    }

    /** Decimal degrees, or NMEA-style dddmm.mmmm (auto-detected), as in sync.py. */
    private fun degrees(v: Double, max: Double): Double {
        if (kotlin.math.abs(v) <= max) return v
        val a = kotlin.math.abs(v)
        val d = (a / 100).toInt()
        return (d + (a - d * 100) / 60) * if (v >= 0) 1 else -1
    }
}
