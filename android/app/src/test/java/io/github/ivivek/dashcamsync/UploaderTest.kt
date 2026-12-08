package io.github.ivivek.dashcamsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/**
 * Pure checks always run. The upload tests need a local receiver (synthetic files only):
 *   python3 tools/devreceiver.py 18443 &
 *   RECEIVER_PAIRING=$PWD/receiver-dev/pairing.env bash android/build.sh test
 * Skipped when RECEIVER_PAIRING is not set.
 */
class UploaderTest {
    private val pairing: Map<String, String> = System.getenv("RECEIVER_PAIRING").orEmpty()
        .let { File(it) }.takeIf { it.isFile }?.readLines()
        ?.filter { '=' in it }?.associate { it.substringBefore('=') to it.substringAfter('=') }
        .orEmpty()
    private val url get() = pairing["RECEIVER_URL"]!!
    private val token get() = pairing["RECEIVER_TOKEN"]!!
    private val pin get() = pairing["RECEIVER_PIN"]!!

    // A fresh device folder per run, so earlier runs' files on the receiver don't matter.
    private val dev = List(6) { "%02X".format(Random.nextInt(256)) }.joinToString("_")
    private val day = "01-Jan-2026"

    private fun gps(n: Int, t0: Long = 1767261600) = (0 until n).joinToString("") { k ->
        "T-${(t0 + 2 * k) * 1000}\tLT-N%.6f\tLG-E%.6f\tS-30\tpDS-%.3f\tAlt-10\n"
            .format(java.util.Locale.US, 1 + k * 1e-4, 1 + k * 1e-4, k * 0.016)
    }

    private fun footage(): File {
        val dest = Files.createTempDirectory("upload").toFile()
        fun put(rel: String, body: ByteArray) = File(dest, rel).apply { parentFile.mkdirs(); writeBytes(body) }
        put("$dev/Recordings/$day/GPS/G_1767261600000.gps", gps(100).toByteArray())
        put("$dev/Recordings/$day/GPS/G_1767261900000.gps", gps(50, 1767261900).toByteArray())
        for (k in 0 until 5) {
            put("$dev/Timelapse/$day/DRIVE_MODE/1/timelapse_${1767261600000 + k * 12300}.jpeg",
                byteArrayOf(-1, -40) + ByteArray(3000) + byteArrayOf(-1, -39))
        }
        put("$dev/Images/$day/EVENT_01012026100000.jpeg", byteArrayOf(-1, -40, 1, 2, -1, -39))
        // never uploaded: not on the whitelist
        put("$dev/Recordings/$day/VIDEO_01012026100000_1767261600000.mp4", ByteArray(100))
        put("gpx/$day.gpx", "<gpx/>".toByteArray())
        put(".sync_state.json", "{}".toByteArray())
        put("$dev/Recordings/$day/GPS/G_1767262200000.gps.part", ByteArray(10))
        return dest
    }

    private fun uploader(dest: File, pin: String = this.pin, token: String = this.token) =
        Uploader(url, token, pin, dest, log = { println("  log: $it") })

    // ------------------------------------------------------------------ pure

    @Test
    fun allowedUrls() {
        assertTrue(Uploader.allowedUrl("https://100.64.0.1:8443", false))
        assertTrue(Uploader.allowedUrl("https://100.127.255.254:8443/", false))
        assertTrue(Uploader.allowedUrl("https://pi.tail1234.ts.net:8443", false))
        assertFalse(Uploader.allowedUrl("http://100.64.0.1:8443", false))           // not https
        assertFalse(Uploader.allowedUrl("https://100.128.0.1:8443", false))         // outside 100.64/10
        assertFalse(Uploader.allowedUrl("https://100.63.255.255:8443", false))
        assertFalse(Uploader.allowedUrl("https://192.168.1.10:8443", false))
        assertFalse(Uploader.allowedUrl("https://example.com:8443", false))
        assertFalse(Uploader.allowedUrl("https://ts.net.example.com", false))
        assertFalse(Uploader.allowedUrl("https://100.64.0.1.example.com", false))
        assertFalse(Uploader.allowedUrl("https://100.64.0.1:8443/upload", false))   // base URL only
        assertFalse(Uploader.allowedUrl("https://127.0.0.1:18443", false))
        assertTrue(Uploader.allowedUrl("https://127.0.0.1:18443", true))
        assertFalse(Uploader.allowedUrl("not a url", true))
    }

    @Test
    fun pins() {
        val hex = "AB".repeat(32)
        assertNotNull(Uploader.parsePin(hex))
        assertNotNull(Uploader.parsePin(hex.chunked(2).joinToString(":").lowercase()))
        assertNull(Uploader.parsePin("AB".repeat(31)))
        assertNull(Uploader.parsePin("ZZ".repeat(32)))
    }

    @Test
    fun pendingOrderAndWhitelist() {
        val dest = footage()
        val (gps, photos) = Uploader("https://127.0.0.1:1", "t", "AB".repeat(32), dest).pending()
        assertEquals(2, gps.size)
        assertEquals(6, photos.size)
        assertTrue(gps[0].name < gps[1].name)
        assertTrue(photos.none { it.name.endsWith(".part") || it.name.endsWith(".mp4") })
        val tl = photos.filter { it.name.startsWith("timelapse") }.map { it.name }
        assertEquals(tl.sortedDescending(), tl)                 // newest first
    }

    // ------------------------------------------------------------------ against the receiver

    @Test
    fun uploadIncrementally() {
        assumeTrue("set RECEIVER_PAIRING to run", pairing.isNotEmpty())
        val dest = footage()

        assertEquals(Uploader.Status.Done, uploader(dest).ping().status)

        // 1. GPS only (metered network): photos held back
        val r1 = uploader(dest).run(photos = false)
        assertEquals(Uploader.Status.Done, r1.status)
        assertEquals(2, r1.gpsFiles)
        assertEquals(1, r1.trips)                     // 100 s apart: one drive
        assertEquals(1.584 + 0.784, r1.km, 0.001)
        assertEquals(0, r1.photos)
        assertEquals(6, r1.photosHeld)
        assertEquals(6, r1.left)

        // 2. everything: only the photos go now
        val r2 = uploader(dest).run(photos = true)
        assertEquals(Uploader.Status.Done, r2.status)
        assertEquals(0, r2.gpsFiles)
        assertEquals(6, r2.photos)
        assertEquals(0, r2.left)

        // 3. nothing pending
        val (g, p) = uploader(dest).pending()
        assertTrue(g.isEmpty() && p.isEmpty())

        // 4. an open GPS file grows: just that one goes up again
        File(dest, "$dev/Recordings/$day/GPS/G_1767261900000.gps").writeText(gps(60, 1767261900))
        val r4 = uploader(dest).run(photos = true)
        assertEquals(1, r4.gpsFiles)
        assertEquals(1, r4.trips)
        assertEquals(0.944 - 0.784, r4.km, 0.001)     // only the new part
        assertEquals(0, r4.photos)

        // 5. lost state: everything again, the Pi answers "already stored", nothing counted twice
        File(dest, Uploader.STATE).delete()
        val r5 = uploader(dest).run(photos = true)
        assertEquals(Uploader.Status.Done, r5.status)
        assertEquals(0, r5.gpsFiles + r5.photos)
        assertEquals(0, r5.left)

        // 6. a photo that differs from the Pi's copy: 409, skipped, not retried
        val ev = File(dest, "$dev/Images/$day/EVENT_01012026100000.jpeg")
        ev.writeBytes(byteArrayOf(-1, -40, 9, 9, 9, -1, -39))     // pending = size differs from the acked one
        val r6 = uploader(dest).run(photos = true)
        assertEquals(1, r6.skipped)
        assertEquals(0, uploader(dest).run(photos = true).skipped)
        assertTrue(File(dest, Uploader.STATE).readText().contains("EVENT_01012026100000"))
    }

    @Test
    fun wrongPinOrToken() {
        assumeTrue("set RECEIVER_PAIRING to run", pairing.isNotEmpty())
        val dest = footage()
        assertEquals(Uploader.Status.PinMismatch, uploader(dest, pin = "AB".repeat(32)).ping().status)
        val r = uploader(dest, pin = "AB".repeat(32)).run(photos = true)
        assertEquals(Uploader.Status.PinMismatch, r.status)
        assertEquals(0, r.gpsFiles)
        assertEquals(Uploader.Status.TokenRejected, uploader(dest, token = "x".repeat(43)).ping().status)
        val r2 = uploader(dest, token = "x".repeat(43)).run(photos = true)
        assertEquals(Uploader.Status.TokenRejected, r2.status)
        assertEquals(8, r2.left)
    }
}
