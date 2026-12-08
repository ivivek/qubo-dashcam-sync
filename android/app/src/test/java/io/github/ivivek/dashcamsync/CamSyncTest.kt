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
 * Runs CamSync against the mock camera (synthetic files only):
 *   python3 tools/mockcam.py 18091 &
 *   MOCK_URL=http://127.0.0.1:18091 bash android/build.sh test
 * Skipped when MOCK_URL is not set.
 */
class CamSyncTest {
    private val url = System.getenv("MOCK_URL").orEmpty()
    private val open = { u: URL -> u.openConnection() as HttpURLConnection }
    @Volatile private var cancelFlag = false

    private fun sync(dest: File, limitMs: Long, photos: Boolean = true) =
        CamSync(url, dest, open, log = { println("  log: $it") }).run(limitMs, photos)
            .also { println(it.summary()) }

    @Test
    fun incrementalSync() {
        assumeTrue("set MOCK_URL to run", url.isNotEmpty())
        val dest = Files.createTempDirectory("camsync").toFile()

        // 1. a time limit that's already over: stops cleanly, nothing half-written
        val r0 = sync(dest, 0)
        assertTrue(r0.timedOut)
        assertTrue(r0.summary().startsWith("⚠️"))

        // 2. first full sync: all GPS files, all photos, a GPX per GPS day
        val r1 = sync(dest, 60_000)
        assertEquals(null, r1.error)
        assertEquals(5, r1.gpsFiles)
        assertTrue(r1.gpsPoints >= 5 * 150)
        // mock: yesterday's 3 back-to-back files are one drive, today's 2 another; 2.384 km per file
        assertEquals(2, r1.trips)
        assertTrue(r1.km in 11.9..13.0)
        assertTrue(r1.photos > 200)
        assertEquals(0, r1.photosLeft)
        assertTrue(r1.gpxDays.isNotEmpty())
        assertTrue(File(dest, "gpx").listFiles().orEmpty().isNotEmpty())
        assertTrue(dest.walk().none { it.name.endsWith(".part") })

        // 3. again: only the growing GPS file can change, no photos re-downloaded,
        //    yesterday's GPS and photo folders are marked done (not listed again)
        Thread.sleep(2_500)
        val r2 = sync(dest, 60_000)
        assertTrue(r2.gpsFiles <= 1)
        assertTrue(r2.trips <= 1)                       // only today's drive grew
        assertTrue(r2.km < 1.0)                         // only the new part of the growing file
        assertEquals(0, r2.photos)
        val state = File(dest, ".sync_state.json").readText()
        assertTrue(state.contains("\"done_dirs\": [\""))
        assertTrue(state.contains("\"photo_done_dirs\": [\""))

        // 4. cancelled from the start: stops at once, says so
        val rc = CamSync(url, Files.createTempDirectory("camsync").toFile(), open, cancelled = { true }).run(60_000)
        assertTrue(rc.cancelled)
        assertTrue(rc.summary().startsWith("⏹"))

        // 4b. cancelled mid-photos via abort(): stops, nothing counted as failed, no error
        var steps = 0
        lateinit var cs: CamSync
        cs = CamSync(url, Files.createTempDirectory("camsync").toFile(), open,
            progress = { phase, _, _ -> if (phase == "Photos" && ++steps == 20) { cancelFlag = true; cs.abort() } },
            cancelled = { cancelFlag })
        val rm = cs.run(60_000)
        println(rm.summary())
        assertTrue(rm.cancelled)
        assertEquals(null, rm.error)
        assertEquals(0, rm.failed)
        assertEquals(5, rm.gpsFiles)
        assertTrue(rm.photos in 15..20)

        // 5. fresh folder, GPS only, short limit: GPS still arrives first
        val dest2 = Files.createTempDirectory("camsync").toFile()
        val r3 = sync(dest2, 60_000, photos = false)
        assertEquals(5, r3.gpsFiles)
        assertEquals(0, r3.photos)

        dest.deleteRecursively()
        dest2.deleteRecursively()
    }
}
