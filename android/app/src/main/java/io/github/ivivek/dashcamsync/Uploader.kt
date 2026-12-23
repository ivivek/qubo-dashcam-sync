package io.github.ivivek.dashcamsync

import java.io.File
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Phone -> Pi upload of the synced GPS files and photos to receiver.py (DESIGN.md §2.5).
 * HTTPS with the Pi's self-signed certificate pinned by its SHA-256 fingerprint, plus a bearer
 * token. `uploaded.json` in [src] remembers the size the Pi acknowledged for each file, so only new
 * or grown files go up. No Android APIs: JVM tests run it against a local receiver.
 *
 * Reports counts and status only, never paths with dates or file contents.
 */
class Uploader(
    private val base: String,                            // e.g. https://100.x.y.z:8443
    private val token: String,
    pin: String,                                         // "AB:CD:…" (64 hex digits)
    private val src: File,                               // the footage folder
    private val log: (String) -> Unit = {},
    private val progress: (done: Int, total: Int) -> Unit = { _, _ -> },
    private val cancelled: () -> Boolean = { false },
) {
    companion object {
        private const val DEV = """[0-9A-F]{2}(?:_[0-9A-F]{2}){5}"""
        private const val DAY = """\d{2}-[A-Z][a-z]{2}-\d{4}"""
        // Same whitelist as receiver.py
        val GPS_PATH = Regex("""$DEV/Recordings/$DAY/GPS/G_\d{1,20}\.gps""")
        val PHOTO_PATH = Regex("""$DEV/(?:Timelapse/$DAY/DRIVE_MODE/\d{1,6}/timelapse_\d{1,20}|Images/$DAY/EVENT_\d{14})\.jpeg""")
        const val MAX_BYTES = 2 * 1024 * 1024
        const val STATE = "uploaded.json"
        private const val SAVE_EVERY = 25

        /** 32 bytes from "AB:CD:…" / "abcd…" (spaces and colons ignored), or null. */
        fun parsePin(s: String): ByteArray? {
            val hex = s.filter { it != ':' && !it.isWhitespace() }.lowercase(Locale.US)
            if (!Regex("[0-9a-f]{64}").matches(hex)) return null
            return ByteArray(32) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
        }

        /** Upload target allowed? https only; a Tailscale address (100.64.0.0/10) or *.ts.net name,
         *  or (debug tests) loopback. */
        fun allowedUrl(url: String, allowLoopback: Boolean): Boolean {
            val u = try { URL(url) } catch (e: Exception) { return false }
            if (u.protocol != "https" || u.path.trim('/').isNotEmpty() || u.query != null) return false
            val host = u.host.lowercase(Locale.US)
            if (host.endsWith(".ts.net") && host.length > 7) return true
            val ip = host.split('.').mapNotNull { it.toIntOrNull()?.takeIf { n -> n in 0..255 && it == "$n" } }
            if (ip.size != 4 || host.count { it == '.' } != 3) return false
            if (ip[0] == 100 && ip[1] in 64..127) return true
            return allowLoopback && ip[0] == 127
        }

        fun isLoopback(url: String) = try { URL(url).host.startsWith("127.") } catch (e: Exception) { false }
    }

    enum class Status { Done, Offline, TokenRejected, PinMismatch, DiskFull, Cancelled }

    class Result {
        var gpsFiles = 0
        var photos = 0
        var trips = 0                                    // drives the Pi got new GPS points of
        var km = 0.0                                     // new distance for the Pi
        var skipped = 0                                  // the Pi kept a different version (409)
        var bytes = 0L
        var left = 0                                     // still pending (stopped early, or photos held back)
        var photosHeld = 0                               // photos not tried: metered network
        var status = Status.Done
        var error: String? = null                        // for the log: exception class / HTTP code

        val sent get() = gpsFiles + photos
    }

    private class PinTrust(val pin: ByteArray) : X509TrustManager {
        @Volatile var mismatch = false
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String?) {
            val got = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded)
            if (!MessageDigest.isEqual(got, pin)) {
                mismatch = true
                throw CertificateException("certificate pin mismatch")
            }
        }
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String?) =
            throw CertificateException("not a server")
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val trust = PinTrust(parsePin(pin) ?: throw IllegalArgumentException("bad fingerprint"))
    private val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), SecureRandom()) }
    private val stateFile = File(src, STATE)
    private val acked = mutableMapOf<String, Long>()     // relpath -> size the Pi has
    private val skipped = mutableSetOf<String>()
    private val newGps = mutableMapOf<File, Long>()      // GPS files the Pi stored or grew this run -> bytes before
    @Volatile private var current: HttpsURLConnection? = null

    private fun conn(path: String, method: String): HttpsURLConnection {
        val c = URL(base.trimEnd('/') + path).openConnection() as HttpsURLConnection
        current = c
        c.sslSocketFactory = ssl.socketFactory
        c.hostnameVerifier = HostnameVerifier { _, _ -> true }   // the pin replaces the hostname check
        c.requestMethod = method
        c.connectTimeout = 10_000
        c.readTimeout = 30_000
        c.useCaches = false
        c.setRequestProperty("Authorization", "Bearer $token")
        return c
    }

    /** Cancel from another thread: cut the request in flight. */
    fun abort() {
        current?.disconnect()
    }

    /** GET /ping: Done if the Pi answers and accepts the token. */
    fun ping(): Result {
        val r = Result()
        try {
            val c = conn("/ping", "GET")
            try {
                when (val code = c.responseCode) {
                    200 -> {}
                    401 -> r.status = Status.TokenRejected
                    else -> { r.status = Status.Offline; r.error = "HTTP $code" }
                }
            } finally {
                c.disconnect()
            }
        } catch (e: IOException) {
            r.status = if (trust.mismatch) Status.PinMismatch else Status.Offline
            r.error = e.javaClass.simpleName
        }
        return r
    }

    // ------------------------------------------------------------------ pending

    private fun rel(f: File) = f.relativeTo(src).invariantSeparatorsPath

    /** Files the Pi doesn't have yet (new, or a GPS file that grew): GPS first, then photos newest first. */
    fun pending(): Pair<List<File>, List<File>> {
        loadState()
        val gps = mutableListOf<File>()
        val photos = mutableListOf<File>()
        src.walk().filter { it.isFile }.forEach { f ->
            val rel = rel(f)
            val isGps = GPS_PATH.matches(rel)
            if (!isGps && !PHOTO_PATH.matches(rel)) return@forEach
            if (acked[rel] == f.length()) return@forEach
            if (isGps) gps += f else photos += f
        }
        gps.sortBy { it.name }
        val day = { f: File -> CamSync.dayMs(rel(f).split('/')[2]) ?: 0L }
        photos.sortWith(compareByDescending(day).thenByDescending { it.name })
        return gps to photos
    }

    // ------------------------------------------------------------------ upload

    fun run(photos: Boolean): Result {
        val r = Result()
        val (gps, pics) = pending()
        val todo = gps + if (photos) pics else emptyList()
        if (!photos) r.photosHeld = pics.size
        var done = 0
        try {
            for (f in todo) {
                if (cancelled()) {
                    r.status = Status.Cancelled
                    break
                }
                progress(done, todo.size)
                if (!upload(f, r)) break
                done++
                if (done % SAVE_EVERY == 0) saveState()
            }
        } finally {
            saveState()
            try {
                r.trips = Trips.count(newGps)
            } catch (e: Exception) {
                log("upload: trips failed (${e.javaClass.simpleName})")
            }
        }
        r.left = todo.size - done + r.photosHeld
        log("upload: gps ${r.gpsFiles}, ${r.trips} trips ${"%.1f".format(Locale.US, r.km)} km, photos ${r.photos}, skipped ${r.skipped}, left ${r.left}" +
            (if (r.photosHeld > 0) " (${r.photosHeld} photos wait for Wi-Fi)" else "") +
            ", ${r.bytes} B, ${r.status}" + (r.error?.let { " ($it)" } ?: ""))
        return r
    }

    /** One file; false = stop the run (r.status says why). */
    private fun upload(f: File, r: Result): Boolean {
        val rel = rel(f)
        val isGps = rel.endsWith(".gps")
        val body = try { f.readBytes() } catch (e: IOException) { return true }   // vanished: next time
        if (body.size > MAX_BYTES) {
            log("upload: file over 2 MB skipped")
            skip(rel, body.size.toLong(), r)
            return true
        }
        val sha = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
        try {
            val c = conn("/upload/$rel", "PUT")
            try {
                c.doOutput = true
                c.setFixedLengthStreamingMode(body.size)
                c.setRequestProperty("X-Sha256", sha)
                c.setRequestProperty("Content-Type", "application/octet-stream")
                c.outputStream.use { it.write(body) }
                when (val code = c.responseCode) {
                    200, 201 -> {
                        val had = acked[rel]?.takeIf { it <= body.size }?.toInt() ?: 0   // GPS files only grow
                        acked[rel] = body.size.toLong()
                        skipped -= rel
                        if (code == 201) {
                            if (isGps) {
                                r.gpsFiles++
                                r.km += maxOf(0.0, Trips.km(String(body)) - Trips.km(String(body, 0, had)))
                                newGps[f] = minOf(newGps[f] ?: had.toLong(), had.toLong())
                            } else r.photos++
                            r.bytes += body.size
                        }
                    }
                    409, 400, 413 -> {                    // retrying wouldn't change the answer
                        log("upload: HTTP $code, file skipped")
                        skip(rel, body.size.toLong(), r)
                    }
                    401 -> { r.status = Status.TokenRejected; return false }
                    507 -> { r.status = Status.DiskFull; return false }
                    else -> { r.status = Status.Offline; r.error = "HTTP $code"; return false }
                }
            } finally {
                c.disconnect()
            }
        } catch (e: IOException) {
            r.status = when {
                trust.mismatch -> Status.PinMismatch
                cancelled() -> Status.Cancelled
                else -> Status.Offline
            }
            r.error = e.javaClass.simpleName
            return false
        }
        return true
    }

    private fun skip(rel: String, size: Long, r: Result) {
        acked[rel] = size
        skipped += rel
        r.skipped++
    }

    // ------------------------------------------------------------------ state

    private fun loadState() {
        acked.clear()
        skipped.clear()
        if (!stateFile.exists()) return
        val json = stateFile.readText()
        val obj = Regex(""""acked"\s*:\s*\{(.*?)\}""", RegexOption.DOT_MATCHES_ALL).find(json)?.groupValues?.get(1).orEmpty()
        Regex(""""([^"]+)"\s*:\s*(\d+)""").findAll(obj).forEach { acked[it.groupValues[1]] = it.groupValues[2].toLong() }
        val arr = Regex(""""skipped"\s*:\s*\[(.*?)]""", RegexOption.DOT_MATCHES_ALL).find(json)?.groupValues?.get(1).orEmpty()
        Regex(""""([^"]+)"""").findAll(arr).forEach { skipped += it.groupValues[1] }
    }

    private fun saveState() {
        // Keys are whitelisted paths: no quotes or backslashes to escape.
        val a = acked.toSortedMap().entries.joinToString(",\n  ", "{\n  ", "\n}") { "\"${it.key}\": ${it.value}" }
        val s = skipped.sorted().joinToString(", ", "[", "]") { "\"$it\"" }
        src.mkdirs()
        val tmp = File(stateFile.path + ".tmp")
        tmp.writeText("{\"acked\": $a, \"skipped\": $s}\n")
        if (!tmp.renameTo(stateFile)) {
            stateFile.delete()
            tmp.renameTo(stateFile)
        }
    }
}
