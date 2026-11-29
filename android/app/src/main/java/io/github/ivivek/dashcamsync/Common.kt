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

/** Camera file server facts (see DESIGN.md §1.4). */
object Camera {
    const val BASE = "http://192.168.1.1:8080"
    const val ROOT = "/HERO_IOTG/"

    // Same row format sync.py parses: <a href="...">name</a></td><td>modified</td><td>size</td>
    private val ROW = Regex(
        """<a href="([^"?]+)">[^<]*</a></td><td>(?:&nbsp;)*([^<]*)</td><td>(?:&nbsp;)*([^<]*)</td>""",
        RegexOption.IGNORE_CASE,
    )

    /** Entry paths in a listing, without the parent link. */
    fun entries(html: String, path: String): List<String> =
        ROW.findAll(html).map { it.groupValues[1] }
            .filter { !it.endsWith("/..") }
            .map { if (it.startsWith("/")) it else path + it }
            .filter { it.startsWith(path) && it != path }
            .toList()
}
