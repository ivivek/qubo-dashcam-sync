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

    /** The mock's troubled day (MOCK_GAPS=1, own mock on port 18097): every kind of evidence. */
    @Test
    fun gapsAndStops() {
        val script = File("../../tools/mockcam.py")
        assumeTrue("needs tools/mockcam.py and python3", script.exists())
        val port = 18097
        val mock = ProcessBuilder("python3", script.path, "$port").apply {
            environment()["MOCK_GAPS"] = "1"
            redirectErrorStream(true)
            redirectOutput(File("/dev/null"))                // Redirect.DISCARD isn't in the Android API
        }.start()
        try {
            val base = "http://127.0.0.1:$port"
            for (i in 0 until 50) {
                try { (URL("$base/").openConnection() as HttpURLConnection).apply { connectTimeout = 200 }.responseCode; break }
                catch (e: Exception) { Thread.sleep(100) }
            }
            val dest = Files.createTempDirectory("camcheck").toFile()
            CamSync(base, dest, open).run(60_000, photos = false)
            val r = CamCheck(base, dest, open).run(60_000).also { println(it.text()) }
            assertEquals(null, r.error)
            assertEquals(0, r.missing)
            assertEquals(5, r.drives)                       // A, B, C + yesterday + today
            assertEquals(1, r.noGps)                        // C
            assertEquals(1, r.unfinished)                   // A's last clip has no moov
            assertEquals(1, r.onStops)                      // A -> B: photos go on
            assertEquals(1, r.offStops)                     // B -> C: nothing
            val text = r.text()
            assertTrue(text.contains("Locked clips (Emergency00): 1"))
            assertTrue(text.contains("1 locked"))
            assertTrue(text.contains("· jolt "))
            assertTrue(text.contains("last clip cut off"))
            assertTrue(text.contains("last clip finished"))  // B
            assertTrue(text.contains("⚠️ GPS without video"))  // A's GPS file runs on through the break
            assertTrue(text.contains("camera on (photos): "))
            assertTrue(text.contains("GPS in "))
            dest.deleteRecursively()
        } finally {
            mock.destroy()
        }
    }
}
