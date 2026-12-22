package io.github.ivivek.dashcamsync

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** User settings. The camera BSSID (its MAC) is stored here only, never logged. */
class Prefs(c: Context) {
    private val p = c.getSharedPreferences("cfg", Context.MODE_PRIVATE)
    var ssid: String
        get() = p.getString("ssid", "") ?: ""
        set(v) = p.edit().putString("ssid", v).apply()
    var password: String
        get() = p.getString("password", "") ?: ""
        set(v) = p.edit().putString("password", v).apply()
    var bssid: String                       // from the companion-device pairing; "" = not paired
        get() = p.getString("bssid", "") ?: ""
        set(v) = p.edit().putString("bssid", v).apply()
    var timeLimitS: Int                     // per sync, after the join; the rest waits for the next tap
        get() = p.getInt("time_limit_s", 60)
        set(v) = p.edit().putInt("time_limit_s", v).apply()
    var photos: Boolean
        get() = p.getBoolean("photos", true)
        set(v) = p.edit().putBoolean("photos", v).apply()
    var sounds: Boolean                     // beep on joining / leaving the camera Wi-Fi
        get() = p.getBoolean("sounds", true)
        set(v) = p.edit().putBoolean("sounds", v).apply()
    var mockHost: String                   // debug builds only: "127.0.0.1:18091" = tools/mockcam.py
        get() = p.getString("mock_host", "") ?: ""
        set(v) = p.edit().putString("mock_host", v).apply()
    var tagWritten: Boolean
        get() = p.getBoolean("tag_written", false)
        set(v) = p.edit().putBoolean("tag_written", v).apply()
    var setupSeen: Boolean                  // the setup wizard was finished or skipped once
        get() = p.getBoolean("setup_seen", false)
        set(v) = p.edit().putBoolean("setup_seen", v).apply()

    /** Last sync result, shown on the home screen. */
    var lastAt: Long
        get() = p.getLong("last_at", 0)
        set(v) = p.edit().putLong("last_at", v).apply()
    var lastText: String                    // starts with ✅ / ⚠️ / ❌ / ⏹
        get() = p.getString("last_text", "") ?: ""
        set(v) = p.edit().putString("last_text", v).apply()
    var lastOkAt: Long                      // last sync that got everything (✅)
        get() = p.getLong("last_ok_at", 0)
        set(v) = p.edit().putLong("last_ok_at", v).apply()

    /** Upload to the Pi (DESIGN.md §2.5). The token is a secret: never logged. */
    var uploadUrl: String                   // https://100.x.y.z:8443 ("" = uploads off)
        get() = p.getString("upload_url", "") ?: ""
        set(v) = p.edit().putString("upload_url", v).apply()
    var uploadToken: String
        get() = p.getString("upload_token", "") ?: ""
        set(v) = p.edit().putString("upload_token", v).apply()
    var uploadPin: String                   // SHA-256 fingerprint of the Pi's certificate
        get() = p.getString("upload_pin", "") ?: ""
        set(v) = p.edit().putString("upload_pin", v).apply()
    var uploadPhotosOnMobile: Boolean
        get() = p.getBoolean("upload_photos_mobile", false)
        set(v) = p.edit().putBoolean("upload_photos_mobile", v).apply()
    var uploadBlocked: Boolean              // token rejected / certificate changed: wait for new settings
        get() = p.getBoolean("upload_blocked", false)
        set(v) = p.edit().putBoolean("upload_blocked", v).apply()
    var uploadAt: Long                      // last upload result
        get() = p.getLong("upload_at", 0)
        set(v) = p.edit().putLong("upload_at", v).apply()
    var uploadText: String                  // starts with ✅ / ⏳ / ❌
        get() = p.getString("upload_text", "") ?: ""
        set(v) = p.edit().putString("upload_text", v).apply()
    var pauseTailscale: Boolean             // pause Tailscale's VPN during a sync (it blocks the camera)
        get() = p.getBoolean("pause_tailscale", true)
        set(v) = p.edit().putBoolean("pause_tailscale", v).apply()
    var tsPausedAt: Long                    // 0 = nothing owed; else this app paused Tailscale at that time
        get() = p.getLong("ts_paused_at", 0)
        set(v) = p.edit().putLong("ts_paused_at", v).commit().let { }   // commit: must survive a crash
    val uploadConfigured get() = uploadUrl.isNotEmpty() && uploadToken.isNotEmpty() && uploadPin.isNotEmpty()

    companion object {
        /** Synced data: Android/data/<app>/files/footage (same tree as the Pi's footage/). */
        fun footage(c: Context) = File(c.getExternalFilesDir(null), "footage")
        /** Debug builds: data from the mock camera, kept apart so fake GPS never mixes into real GPX. */
        fun footageMock(c: Context) = File(c.getExternalFilesDir(null), "footage-mock")
        /** Debug: the last camera check's report (times and counts), app-private, never uploaded. */
        fun checkReport(c: Context) = File(c.filesDir, "camcheck.txt")
    }
}

/** Small on-phone log shown in the app (no camera MAC, no file contents). */
object AppLog {
    private const val KEEP = 300
    private fun file(c: Context) = File(c.filesDir, "log.txt")

    @Synchronized
    fun add(c: Context, msg: String) {
        val t = SimpleDateFormat("dd-MMM HH:mm:ss", Locale.US).format(Date())
        val f = file(c)
        val lines = (if (f.exists()) f.readLines() else emptyList()) + "$t  $msg"
        f.writeText(lines.takeLast(KEEP).joinToString("\n") + "\n")
        android.util.Log.i("DashcamSync", msg)
    }

    fun read(c: Context): String = file(c).takeIf { it.exists() }?.readText() ?: ""
    fun clear(c: Context) { file(c).delete() }
}

/** Live sync state for the UI (the home screen polls it). Platform-free on purpose. */
object SyncStatus {
    @Volatile var running = false
    @Volatile var phase = ""                // "Joining camera", "GPS", "Photos", ...
    @Volatile var done = 0
    @Volatile var total = 0                 // 0 = no count yet (indeterminate)
}

/** Live upload state for the UI. */
object UploadStatus {
    @Volatile var running = false
    @Volatile var done = 0
    @Volatile var total = 0
}

/** Camera file server (see DESIGN.md §1.4). */
object Camera {
    const val BASE = "http://192.168.1.1:8080"
}
