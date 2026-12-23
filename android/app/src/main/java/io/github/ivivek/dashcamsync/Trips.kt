package io.github.ivivek.dashcamsync

import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Drives and distance in GPS files, for the sync and upload summaries (same rules as trips.py).
 * Reads only point times and the camera's per-file distance (pDS), never coordinates.
 * No Android APIs: CamSync and Uploader use it in JVM tests too.
 */
object Trips {
    private const val GAP_MS = 5 * 60_000L              // camera: ignition off > 5 min = new trip (DESIGN §1.9)
    private val GPS_NAME = Regex("""^G_\d+\.gps$""", RegexOption.IGNORE_CASE)

    /** Distance driven within one file's text: pDS (km) restarts at 0 in every file (DESIGN §1.7). */
    fun km(text: String) = text.lineSequence().mapNotNull { line ->
        line.split('\t').firstOrNull { it.startsWith("pDS-") }?.removePrefix("pDS-")?.toDoubleOrNull()
    }.maxOrNull() ?: 0.0

    fun km(f: File) = km(f.readText())

    /** (time ms, new?) of each point; points starting at byte [newFrom] or later are new. */
    private fun points(f: File, newFrom: Long): List<Pair<Long, Boolean>> {
        val out = mutableListOf<Pair<Long, Boolean>>()
        val bytes = f.readBytes()
        var start = 0
        while (start < bytes.size) {
            var end = start
            while (end < bytes.size && bytes[end] != '\n'.code.toByte()) end++
            if (end - start > 2 && bytes[start] == 'T'.code.toByte() && bytes[start + 1] == '-'.code.toByte()) {
                var k = start + 2
                while (k < end && bytes[k] != '\t'.code.toByte() && bytes[k] != '\r'.code.toByte()) k++
                String(bytes, start + 2, k - start - 2).toLongOrNull()?.let { out += it to (start >= newFrom) }
            }
            start = end + 1
        }
        return out
    }

    /**
     * Drives with new points. [changed]: GPS files under <dev>/Recordings/<day>/GPS/ -> the bytes each had
     * before (0 = new file). The points of all GPS files of those days and the day before (a drive past
     * midnight) are split where they stop for more than 5 min, also inside one file (the camera sometimes
     * keeps a file across a stop), and the parts holding new points are counted.
     */
    fun count(changed: Map<File, Long>): Int {
        if (changed.isEmpty()) return 0
        val fmt = SimpleDateFormat("dd-MMM-yyyy", Locale.US)
        val dirs = changed.keys.mapNotNull { it.parentFile }.toMutableSet()
        for (d in dirs.toList()) {
            val day = d.parentFile ?: continue
            val ms = CamSync.dayMs(day.name) ?: continue
            dirs += File(File(day.parentFile, fmt.format(ms - 86_400_000L)), "GPS")
        }
        val pts = dirs.flatMap { it.listFiles().orEmpty().filter { f -> GPS_NAME.matches(f.name) } }
            .flatMap { f -> points(f, changed[f] ?: Long.MAX_VALUE) }
            .sortedBy { it.first }
        var trips = 0
        var last = Long.MIN_VALUE / 2
        var counted = false
        for ((t, new) in pts) {
            if (t - last > GAP_MS) counted = false            // a new drive starts here
            if (!counted && new) {
                trips++
                counted = true
            }
            last = t
        }
        return trips
    }

    /** "2 trips, 34.5 km", or null without trips. */
    fun text(trips: Int, km: Double) =
        if (trips > 0) "$trips trip${if (trips == 1) "" else "s"}, %.1f km".format(Locale.US, km) else null
}
