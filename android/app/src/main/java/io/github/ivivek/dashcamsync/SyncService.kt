package io.github.ivivek.dashcamsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.IBinder
import android.os.SystemClock
import java.net.HttpURLConnection
import java.io.File
import java.net.URL
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * One sync: join the camera Wi-Fi (app-only network), wait for its file server, run [CamSync]
 * (GPS first, then photos, within the time limit), leave the Wi-Fi, notify the result.
 */
class SyncService : Service() {

    companion object {
        private const val CHANNEL = "sync"
        private const val ID_PROGRESS = 1
        private const val ID_RESULT = 2
        private const val JOIN_TIMEOUT_MS = 60_000
        private const val SERVER_WAIT_MS = 45_000L   // the file server starts after the camera's Wi-Fi
        @Volatile var running = false
        /** Called (on the sync thread) once the join finished either way; TapActivity closes on it. */
        @Volatile var onJoinDone: (() -> Unit)? = null

        fun start(c: Context, source: String) {
            c.startForegroundService(Intent(c, SyncService::class.java).putExtra("source", source))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        channel()
        startForeground(ID_PROGRESS, note("Connecting to camera…", ongoing = true),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        if (running) return START_NOT_STICKY
        running = true
        val source = intent?.getStringExtra("source") ?: "?"
        thread(name = "sync") {
            try {
                run(source)
            } catch (e: Exception) {
                finish("❌ ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                running = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun run(source: String) {
        val prefs = Prefs(this)
        if (BuildConfig.DEBUG && prefs.mockHost.isNotBlank()) {    // test build: mock camera, no Wi-Fi join
            joinDone()
            AppLog.add(this, "sync start ($source), mock camera")
            return sync(prefs, "http://${prefs.mockHost.trim()}", { it.openConnection() as HttpURLConnection }, null)
        }
        if (prefs.ssid.isEmpty()) {
            joinDone()
            return finish("❌ Set the camera Wi-Fi name in the app first")
        }
        AppLog.add(this, "sync start ($source), paired=${prefs.bssid.isNotEmpty()}")
        val cm = getSystemService(ConnectivityManager::class.java)
        val spec = WifiNetworkSpecifier.Builder().setSsid(prefs.ssid).apply {
            if (prefs.bssid.isNotEmpty()) setBssid(MacAddress.fromString(prefs.bssid))
            if (prefs.password.isNotEmpty()) setWpa2Passphrase(prefs.password)
        }.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)   // camera has no internet
            .setNetworkSpecifier(spec)
            .build()
        val result = LinkedBlockingQueue<Any>()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { result.offer(network) }
            override fun onUnavailable() { result.offer("not found or declined") }
            override fun onLost(network: Network) { AppLog.add(this@SyncService, "camera Wi-Fi lost") }
        }

        val t0 = SystemClock.elapsedRealtime()
        cm.requestNetwork(request, cb, JOIN_TIMEOUT_MS)
        try {
            val r = result.poll(JOIN_TIMEOUT_MS + 5_000L, TimeUnit.MILLISECONDS) ?: "timed out"
            joinDone()
            if (r !is Network) return finish("❌ Camera Wi-Fi not joined ($r)")
            val joinS = (SystemClock.elapsedRealtime() - t0) / 1000.0
            AppLog.add(this, "joined camera Wi-Fi in %.1f s".format(Locale.US, joinS))
            // Traffic goes over the camera network explicitly: mobile data stays the internet.
            sync(prefs, Camera.BASE, { r.openConnection(it) as HttpURLConnection }, joinS)
        } finally {
            cm.unregisterNetworkCallback(cb)      // releases the camera Wi-Fi: phone returns to normal
            AppLog.add(this, "left camera Wi-Fi")
        }
    }

    private fun sync(prefs: Prefs, base: String, open: (URL) -> HttpURLConnection, joinS: Double?) {
        progress("Waiting for the camera's file server…")
        val t1 = SystemClock.elapsedRealtime()
        var lastErr: String? = "no answer"
        while (lastErr != null && SystemClock.elapsedRealtime() - t1 < SERVER_WAIT_MS) {
            try {
                val c = open(URL(base + CamSync.ROOT))
                c.connectTimeout = 5_000
                c.readTimeout = 10_000
                try { c.inputStream.readBytes() } finally { c.disconnect() }
                lastErr = null
            } catch (e: Exception) {
                lastErr = e.javaClass.simpleName
                Thread.sleep(2_000)
            }
        }
        if (lastErr != null) return finish("❌ The camera's file server didn't answer ($lastErr)")

        // Mock data in its own folder: fake GPS must never mix into a real day's GPX.
        val dest = if (joinS == null) File(getExternalFilesDir(null), "footage-mock") else Prefs.footage(this)
        val r = CamSync(base, dest, open,
            log = { AppLog.add(this, it) },
            progress = { progress("Syncing $it…") },
        ).run(prefs.timeLimitS * 1000L, prefs.photos)
        finish(r.summary() + (joinS?.let { "\nJoined camera in %.0f s".format(Locale.US, it) } ?: ""))
    }

    private fun joinDone() {
        onJoinDone?.invoke()
        onJoinDone = null
    }

    private fun finish(msg: String) {
        AppLog.add(this, msg)
        getSystemService(NotificationManager::class.java).notify(ID_RESULT, note(msg, ongoing = false))
    }

    private fun progress(msg: String) =
        getSystemService(NotificationManager::class.java).notify(ID_PROGRESS, note(msg, ongoing = true))

    private fun channel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Sync", NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun note(text: String, ongoing: Boolean): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        // stat_sys_download is animated: only for the in-progress notification
        val icon = when {
            ongoing -> android.R.drawable.stat_sys_download
            text.startsWith("✅") -> android.R.drawable.stat_sys_download_done
            text.startsWith("⚠️") -> android.R.drawable.stat_sys_warning
            else -> android.R.drawable.stat_notify_error
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(icon)
            .setAutoCancel(!ongoing)
            .setContentTitle("Dashcam Sync")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(ongoing)
            .setContentIntent(open)
            .build()
    }
}
