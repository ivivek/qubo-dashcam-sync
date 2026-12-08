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

    /** First and last point time (ms) of a GPS file, or null without points. */
    private fun span(f: File): Pair<Long, Long>? {
        var first: Long? = null
        var last = 0L
        f.forEachLine { line ->
            if (!line.startsWith("T-")) return@forEachLine
            val t = line.substring(2).substringBefore('\t').toLongOrNull() ?: return@forEachLine
            if (first == null) first = t
            last = maxOf(last, t)
        }
        return first?.let { it to last }
    }

    /**
     * Drives with new data in [changed] (GPS files under <dev>/Recordings/<day>/GPS/): all GPS files of
     * those days and the day before (a drive past midnight) are split where points stop for more than
     * 5 min, and the parts holding a changed file are counted.
     */
    fun count(changed: Set<File>): Int {
        if (changed.isEmpty()) return 0
        val fmt = SimpleDateFormat("dd-MMM-yyyy", Locale.US)
        val dirs = changed.mapNotNull { it.parentFile }.toMutableSet()
        for (d in dirs.toList()) {
            val day = d.parentFile ?: continue
            val ms = CamSync.dayMs(day.name) ?: continue
            dirs += File(File(day.parentFile, fmt.format(ms - 86_400_000L)), "GPS")
        }
        val files = dirs.flatMap { it.listFiles().orEmpty().filter { f -> GPS_NAME.matches(f.name) } }
            .mapNotNull { f -> span(f)?.let { f to it } }
            .sortedBy { it.second.first }
        var trips = 0
        var lastEnd = Long.MIN_VALUE / 2
        var counted = false
        for ((f, sp) in files) {
            if (sp.first - lastEnd > GAP_MS) counted = false   // a new drive starts here
            if (!counted && f in changed) {
                trips++
                counted = true
            }
            lastEnd = maxOf(lastEnd, sp.second)
        }
        return trips
    }

    /** "2 trips, 34.5 km", or null without trips. */
    fun text(trips: Int, km: Double) =
        if (trips > 0) "$trips trip${if (trips == 1) "" else "s"}, %.1f km".format(Locale.US, km) else null
}
