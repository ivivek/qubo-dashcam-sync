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
    var mockHost: String                    // debug builds only: "127.0.0.1:18091" = tools/mockcam.py
        get() = p.getString("mock_host", "") ?: ""
        set(v) = p.edit().putString("mock_host", v).apply()

    companion object {
        /** Synced data: Android/data/<app>/files/footage (same tree as the Pi's footage/). */
        fun footage(c: Context) = File(c.getExternalFilesDir(null), "footage")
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

/** Camera file server (see DESIGN.md §1.4). */
object Camera {
    const val BASE = "http://192.168.1.1:8080"
}
