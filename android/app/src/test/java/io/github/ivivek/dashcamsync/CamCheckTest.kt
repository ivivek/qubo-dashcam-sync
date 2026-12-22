package io.github.ivivek.dashcamsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files

/**
 * Runs CamCheck against the mock camera (synthetic files only):
 *   python3 tools/mockcam.py 18091 &
 *   MOCK_URL=http://127.0.0.1:18091 bash android/build.sh test
 * Skipped when MOCK_URL is not set.
 */
class CamCheckTest {
    private val url = System.getenv("MOCK_URL").orEmpty()
    private val open = { u: URL -> u.openConnection() as HttpURLConnection }

    private fun check(dest: File) = CamCheck(url, dest, open).run(60_000).also { println(it.text()) }

    @Test
    fun humanSizes() {
        assertEquals(344L, CamCheck.humanBytes("344"))
        assertEquals(2100L, CamCheck.humanBytes("2.1k"))
        assertEquals(4_200_000L, CamCheck.humanBytes("4.2M"))
        assertEquals(null, CamCheck.humanBytes("-"))
    }

    @Test
    fun cameraVsPhone() {
        assumeTrue("set MOCK_URL to run", url.isNotEmpty())
        val dest = Files.createTempDirectory("camcheck").toFile()

        // 1. nothing synced yet: both mock drives (yesterday 20 min, now 30 min) have GPS the phone lacks
        val r0 = check(dest)
        assertEquals(null, r0.error)
        assertEquals(2, r0.drives)
        assertEquals(2, r0.missing)
        assertEquals(0, r0.noGps)
        assertTrue(r0.summary().startsWith("⚠️"))

        // 2. after a GPS sync: everything is on the phone
        CamSync(url, dest, open).run(60_000, photos = false)
        val r1 = check(dest)
        assertEquals(2, r1.drives)
        assertEquals(0, r1.missing + r1.noGps + r1.noFix + r1.odd)
        assertTrue(r1.summary().startsWith("✅"))
        assertTrue(r1.lines.any { it.contains("camera on now") })
        assertTrue(r1.lines.none { it.contains("LT-") || it.contains("LG-") })   // never coordinates

        // 3. one of yesterday's GPS files lost on the phone: that drive is a sync problem
        val gps = dest.walk().filter { it.name.endsWith(".gps") }.sortedBy { it.name }.first()
        gps.delete()
        val r2 = check(dest)
        assertEquals(1, r2.missing)
        assertTrue(r2.lines.any { it.contains("❌ sync: 1 of 3 GPS files") })

        // 4. cancelled: stops, says so, no error
        val rc = CamCheck(url, dest, open, cancelled = { true }).run(60_000)
        assertTrue(rc.stopped)
        assertEquals(null, rc.error)

        dest.deleteRecursively()
    }
}
