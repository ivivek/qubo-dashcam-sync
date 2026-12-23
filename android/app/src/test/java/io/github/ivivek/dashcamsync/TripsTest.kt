package io.github.ivivek.dashcamsync

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Trips.count on synthetic GPS files (made-up points), same cases as tools/test_trips.py. */
class TripsTest {
    private val t0 = 1767261600_000L                  // 01-Jan-2026 10:00 UTC (made up)

    private fun pts(start: Long, n: Int) = (0 until n).joinToString("") {
        "T-${start + it * 2000L}\tLT-N1.000000\tLG-E1.000000\tpDS-%.2f\n".format(java.util.Locale.US, it * 0.01)
    }

    @Test
    fun drives() {
        val root = Files.createTempDirectory("trips").toFile()
        val gps = File(root, "DEV/Recordings/01-Jan-2026/GPS").apply { mkdirs() }
        fun write(name: String, text: String) = File(gps, name).apply { writeText(text) }

        val a = write("G_1.gps", pts(t0, 150))
        val b = write("G_2.gps", pts(t0 + 300_000, 150))
        assertEquals(1, Trips.count(mapOf(a to 0L, b to 0L)))             // back to back: one drive

        val c = write("G_3.gps", pts(t0 + 40 * 60_000L, 50))
        assertEquals(2, Trips.count(mapOf(a to 0L, b to 0L, c to 0L)))   // after a 30-min stop
        assertEquals(1, Trips.count(mapOf(c to 0L)))
        c.delete()

        // one file kept across a 69-min stop (seen on a real camera)
        val before = pts(t0 + 10 * 60_000L, 30)
        val after = pts(t0 + 79 * 60_000L, 30)
        val d = write("G_4.gps", before + after)
        assertEquals(2, Trips.count(mapOf(d to 0L)))
        assertEquals(1, Trips.count(mapOf(d to before.length.toLong())))   // grew across the gap
        assertEquals(1, Trips.count(mapOf(d to (before.length + after.length / 2).toLong())))

        root.deleteRecursively()
    }
}
