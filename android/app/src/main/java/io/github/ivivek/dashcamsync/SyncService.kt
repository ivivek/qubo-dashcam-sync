package io.github.ivivek.dashcamsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.NetworkRequest
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * One sync: join the camera Wi-Fi (app-only network), wait for its file server, run [CamSync]
 * (GPS first, then photos, within the time limit), leave the Wi-Fi, notify the result.
 */
class SyncService : Service() {

    companion object {
        private const val CH_PROGRESS = "progress"      // silent, updated often
        private const val CH_RESULT = "done"            // pops up with a sound: "done, switch off"
        private const val ID_PROGRESS = 1
        private const val ID_RESULT = 2
        private const val ACTION_CANCEL = "cancel"
        const val JOIN_TIMEOUT_MS = 30_000   // best effort: joins take 7–25 s; else the next sync catches up
        private const val SERVER_WAIT_MS = 45_000L   // the file server starts after the camera's Wi-Fi
        @Volatile var running = false
        @Volatile private var cancel = false
        /** Called (on the sync thread) once the join finished either way; TapActivity closes on it. */
        @Volatile var onJoinDone: (() -> Unit)? = null
        /** When the join gives up (elapsedRealtime ms), for TapActivity's countdown; 0 = not joining yet. */
        @Volatile var joinDeadline = 0L

        fun start(c: Context, source: String) {
            c.startForegroundService(Intent(c, SyncService::class.java).putExtra("source", source))
        }

        fun cancel(c: Context) {
            if (running) c.startService(Intent(c, SyncService::class.java).setAction(ACTION_CANCEL))
        }

        /**
         * UploadJob's outcome into the last sync's result, silently: while that notification is
         * showing or the sync was within the hour. Later uploads only show on the app's card.
         */
        fun showUpload(c: Context, pi: String) {
            val prefs = Prefs(c)
            val nm = c.getSystemService(NotificationManager::class.java)
            val showing = nm.activeNotifications.any { it.id == ID_RESULT }
            if (prefs.lastText.isEmpty() || (!showing && System.currentTimeMillis() - prefs.lastAt > 3_600_000)) return
            nm.notify(ID_RESULT, resultNote(c, prefs.lastText, pi, alert = false))
        }

        private const val PI_QUEUED = "⬆ upload queued"

        /** [pi]: the upload line (queued, or UploadJob's result); null = uploads off. */
        private fun resultNote(c: Context, text: String, pi: String?, alert: Boolean): Notification {
            val icon = when {
                text.startsWith("✅") -> android.R.drawable.stat_sys_download_done
                text.startsWith("⚠️") || text.startsWith("⏹") -> android.R.drawable.stat_sys_warning
                else -> android.R.drawable.stat_notify_error
            }
            val uploaded = pi?.startsWith("✅") == true
            val title = when {
                text.startsWith("✅") && uploaded -> "Dashcam synced and uploaded to the Pi"
                text.startsWith("✅") -> "Dashcam synced · OK to switch off"
                text.startsWith("⚠️") -> "Dashcam partly synced"
                text.startsWith("⏹") -> "Dashcam sync cancelled"
                else -> "Dashcam sync failed"
            }
            val lines = text.lines()
            // Collapsed: the sync line, unless the upload is stuck (waiting / failed): then that.
            val short = if (pi == null || uploaded || pi == PI_QUEUED) lines.first() else "Pi: $pi"
            val big = if (pi == null) text else (listOf(lines.first(), "Pi: $pi") + lines.drop(1)).joinToString("\n")
            return Notification.Builder(c, CH_RESULT)
                .setSmallIcon(icon)
                .setContentTitle(title)
                .setContentText(short)
                .setStyle(Notification.BigTextStyle().bigText(big))
                .setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE))
                .apply {
                    if (!alert) {                                   // the upload's update: no second sound
                        setOnlyAlertOnce(true)
                        setGroup("silent")                          // only a summary may alert; there is none
                        setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
                    }
                }
                .build()
        }
    }

    @Volatile private var engine: CamSync? = null
    @Volatile private var checker: CamCheck? = null
    private var check = false                        // debug "Check camera vs phone": GPS sync, then CamCheck
    private val onCamera = AtomicBoolean(false)    // joined, result not out yet: losing the camera beeps
    private val steps = mutableListOf<String>()      // "join 7.1 s", ...: one timing line per sync
    private var stepT = 0L
    private var startT = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            if (running) {
                cancel = true
                engine?.abort()
                checker?.abort()
                AppLog.add(this, "cancel requested")
            } else stopSelf()
            return START_NOT_STICKY
        }
        channels()
        startForeground(ID_PROGRESS, progressNote("Connecting to camera…", 0, 0, downloading = false),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        if (running) return START_NOT_STICKY
        running = true
        joinDeadline = 0L
        steps.clear()
        startT = SystemClock.elapsedRealtime()
        stepT = startT
        cancel = false
        SyncStatus.running = true
        val source = intent?.getStringExtra("source") ?: "?"
        check = BuildConfig.DEBUG && source == "check"
        thread(name = "sync") {
            try {
                run(source)
            } catch (e: Exception) {
                finish("❌ Something went wrong (${e.javaClass.simpleName}). Tap again.")
            } finally {
                // However the sync ended (done, cancel, error): Tailscale back on if we paused it,
                // then uploads (they need Tailscale).
                try {
                    TailscalePause.resumeIfOwed(this, "sync end")
                } catch (e: Exception) {
                    AppLog.add(this, "Tailscale resume failed (${e.javaClass.simpleName}): watchdog retries")
                }
                running = false
                SyncStatus.running = false
                UploadJob.schedule(this)              // no-op unless uploads are set up
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun run(source: String) {
        val prefs = Prefs(this)
        if (BuildConfig.DEBUG && prefs.mockHost.isNotBlank()) {    // test build: mock camera, no Wi-Fi join
            AppLog.add(this, "sync start ($source), mock camera")
            progress("Joining camera", 0, 0)                       // pretend join: TapActivity stays 5 s
            step("setup")
            val t0 = SystemClock.elapsedRealtime()
            joinDeadline = t0 + JOIN_TIMEOUT_MS
            while (!cancel && SystemClock.elapsedRealtime() - t0 < 5_000) Thread.sleep(200)
            step("join (pretend)")
            joinDone()
            if (cancel) return finish("⏹ Cancelled")
            joined()
            return sync(prefs, "http://${prefs.mockHost.trim()}", { it.openConnection() as HttpURLConnection }, null)
        }
        if (prefs.ssid.isEmpty()) {
            joinDone()
            return finish("❌ Finish the setup first: open the app and enter the camera Wi-Fi.")
        }
        AppLog.add(this, "sync start ($source), paired=${prefs.bssid.isNotEmpty()}")
        if (!getSystemService(WifiManager::class.java).isWifiEnabled) {
            joinDone()
            return finish("❌ Wi-Fi is off. Turn it on and tap again.")
        }
        progress("Joining camera", 0, 0)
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
        val timeline = JoinTimeline()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                timeline.mark("available")
                result.offer(network)
            }
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                if (lp.linkAddresses.isNotEmpty()) timeline.mark("ip")
            }
            override fun onUnavailable() { result.offer("not found or declined") }
            override fun onLost(network: Network) {
                AppLog.add(this@SyncService, "camera Wi-Fi lost")
                if (onCamera.getAndSet(false) && Prefs(this@SyncService).sounds) chime(listOf(1320.0, 880.0, 587.0))
            }
        }

        // Tailscale's VPN blocks this app's traffic on the camera Wi-Fi: pause it (resumed in onStartCommand).
        if (TailscalePause.pauseIfNeeded(this) && cancel) {
            joinDone()
            return finish("⏹ Cancelled")
        }
        step("setup")
        val t0 = SystemClock.elapsedRealtime()
        joinDeadline = t0 + JOIN_TIMEOUT_MS
        timeline.start(t0)
        cm.requestNetwork(request, cb, JOIN_TIMEOUT_MS)
        try {
            var r: Any? = null
            try {
                while (r == null && !cancel && SystemClock.elapsedRealtime() - t0 < JOIN_TIMEOUT_MS + 5_000L) {
                    r = result.poll(500, TimeUnit.MILLISECONDS)
                }
            } finally {
                timeline.stop()
                AppLog.add(this, "join steps: ${timeline.text()}")
            }
            step("join")
            joinDone()
            if (cancel) return finish("⏹ Cancelled")
            if (r !is Network) {
                AppLog.add(this, "join failed (${r ?: "timed out"})")
                return finish("❌ Camera not found in ${JOIN_TIMEOUT_MS / 1000} s. Nothing is lost: the next sync catches up, or tap again.\n" +
                    "Is the ignition on? (Or the \"Connect\" prompt was declined.)")
            }
            val joinS = (SystemClock.elapsedRealtime() - t0) / 1000.0
            AppLog.add(this, "joined camera Wi-Fi in %.1f s".format(Locale.US, joinS))
            joined()
            // Traffic goes over the camera network explicitly: mobile data stays the internet.
            sync(prefs, Camera.BASE, { r.openConnection(it) as HttpURLConnection }, joinS)
        } finally {
            cm.unregisterNetworkCallback(cb)      // releases the camera Wi-Fi: phone returns to normal
            AppLog.add(this, "left camera Wi-Fi")
        }
    }

    private fun sync(prefs: Prefs, base: String, open: (URL) -> HttpURLConnection, joinS: Double?) {
        progress("Waiting for the camera", 0, 0)
        val t1 = SystemClock.elapsedRealtime()
        var lastErr: String? = "no answer"
        while (lastErr != null && !cancel && SystemClock.elapsedRealtime() - t1 < SERVER_WAIT_MS) {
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
        step("camera answer")
        if (cancel) return finish("⏹ Cancelled")
        if (lastErr != null) {
            AppLog.add(this, "file server: $lastErr")
            return finish("❌ The camera is still starting up. Try again in about 20 s.")
        }

        // Mock data in its own folder: fake GPS must never mix into a real day's GPX.
        val dest = if (joinS == null) Prefs.footageMock(this) else Prefs.footage(this)
        val cs = CamSync(base, dest, open,
            log = { AppLog.add(this, it) },
            progress = { phase, done, total -> progress(phase, done, total) },
            cancelled = { cancel },
        )
        engine = cs
        val r = cs.run(prefs.timeLimitS * 1000L, prefs.photos && !check)
        engine = null
        step("sync")
        if (r.error != null) {
            AppLog.add(this, "sync error: ${r.error}")
            r.error = "Lost the camera during the sync. Tap again: nothing is lost, it carries on."
        }
        val checked = if (check && r.error == null && !cancel) "\n" + checkCamera(base, dest, open, mock = joinS == null) else ""
        finish(r.summary() + checked + (joinS?.let { "\nJoined camera in %.0f s".format(Locale.US, it) } ?: ""))
    }

    /** Debug: camera vs phone, drive by drive, into Prefs.checkReport(); returns the summary line. */
    private fun checkCamera(base: String, dest: File, open: (URL) -> HttpURLConnection, mock: Boolean): String {
        val cc = CamCheck(base, dest, open,
            progress = { done, total -> progress("Checking camera, day", done, total) },
            cancelled = { cancel },
        )
        checker = cc
        val r = cc.run(60_000)
        checker = null
        step("check")
        val at = SimpleDateFormat("dd-MMM-yyyy HH:mm", Locale.US).format(Date())
        Prefs.checkReport(this).writeText("Checked $at" + (if (mock) " (mock camera)" else "") + "\n" + r.text() + "\n")
        AppLog.add(this, "check: ${r.days} days, ${r.drives} drives, no GPS ${r.noGps}, no fix ${r.noFix}, " +
            "missing ${r.missing}, odd ${r.odd}" + (if (r.stopped) ", stopped early" else "") + (r.error?.let { ", $it" } ?: ""))
        return r.summary()
    }

    /**
     * Rising beep on joining the camera. A normal end has no beep of its own: the result pops up
     * with its sound (syncs take 1–3 s, so a leave beep would blur into it). Only losing the camera
     * before the result beeps (falling, in onLost).
     */
    private fun joined() {
        onCamera.set(true)
        if (Prefs(this).sounds) chime(listOf(660.0, 990.0))
    }

    /** Short sine beeps on the notification stream (follows its volume and silent mode). */
    private fun chime(freqs: List<Double>) = thread(name = "chime") {
        val rate = 44_100
        val beep = rate * 200 / 1000
        val gap = rate * 40 / 1000
        val pcm = ShortArray(freqs.size * (beep + gap))
        freqs.forEachIndexed { k, f ->
            for (i in 0 until beep) {
                val fade = minOf(i, beep - i, 400) / 400.0               // no clicks at the edges
                pcm[k * (beep + gap) + i] =
                    (Math.sin(2 * Math.PI * f * i / rate) * fade * 0.6 * Short.MAX_VALUE).toInt().toShort()
            }
        }
        try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
            try {
                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep(pcm.size * 1000L / rate + 100)
            } finally {
                track.release()
            }
        } catch (e: Exception) {
            AppLog.add(this, "sound failed (${e.javaClass.simpleName})")
        }
    }

    private fun joinDone() {
        joinDeadline = 0L
        onJoinDone?.invoke()
        onJoinDone = null
    }

    /** Ends a timed step: [name] took from the previous step's end until now. */
    private fun step(name: String) {
        val now = SystemClock.elapsedRealtime()
        steps += "$name %.1f s".format(Locale.US, (now - stepT) / 1000.0)
        stepT = now
    }

    /**
     * What Android reports during the join, as "+seconds" since the request: Wi-Fi scans finishing,
     * connection states (scanning, associating, handshake, IP), the IP address and the network being
     * ready. States only: no network names or addresses. Some phones send fewer of these broadcasts.
     */
    private inner class JoinTimeline {
        private val events = mutableListOf<String>()
        private var t0 = 0L
        private var scans = 0
        private val rx = object : BroadcastReceiver() {
            @Suppress("DEPRECATION")
            override fun onReceive(c: Context, i: Intent) = when (i.action) {
                WifiManager.SCAN_RESULTS_AVAILABLE_ACTION -> { scans++; mark("scan") }
                WifiManager.NETWORK_STATE_CHANGED_ACTION ->
                    i.getParcelableExtra<NetworkInfo>(WifiManager.EXTRA_NETWORK_INFO)
                        ?.detailedState?.let { mark("wifi " + it.name.lowercase()) } ?: Unit
                WifiManager.SUPPLICANT_STATE_CHANGED_ACTION ->
                    i.getParcelableExtra<SupplicantState>(WifiManager.EXTRA_NEW_STATE)
                        ?.let { mark("supplicant " + it.name.lowercase()) } ?: Unit
                else -> Unit
            }
        }

        fun start(t: Long) {
            t0 = t
            @Suppress("DEPRECATION")
            val f = IntentFilter().apply {
                addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
                addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
                addAction(WifiManager.SUPPLICANT_STATE_CHANGED_ACTION)
            }
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(rx, f, RECEIVER_NOT_EXPORTED)
            else registerReceiver(rx, f)
        }

        fun stop() = try { unregisterReceiver(rx) } catch (e: IllegalArgumentException) { }

        @Synchronized
        fun mark(what: String) {
            if (events.lastOrNull()?.startsWith("$what +") == true) return      // same state again
            events += "$what +%.1f".format(Locale.US, (SystemClock.elapsedRealtime() - t0) / 1000.0)
        }

        @Synchronized
        fun text() = (if (events.isEmpty()) "no events" else events.joinToString(", ")) + " ($scans scans)"
    }

    private fun finish(msg: String) {
        onCamera.set(false)                   // the result's own sound covers the end from here
        if (steps.isNotEmpty()) {
            val total = (SystemClock.elapsedRealtime() - startT) / 1000.0
            AppLog.add(this, "timing: ${steps.joinToString(", ")} (total %.1f s)".format(Locale.US, total))
            steps.clear()
        }
        AppLog.add(this, msg.replace("\n", " · "))
        val prefs = Prefs(this).apply {
            lastAt = System.currentTimeMillis()
            lastText = msg
            if (msg.startsWith("✅")) lastOkAt = lastAt
        }
        val pi = when {                       // UploadJob runs after this and fills in the outcome
            !prefs.uploadConfigured -> null
            prefs.uploadBlocked -> prefs.uploadText
            else -> PI_QUEUED
        }
        getSystemService(NotificationManager::class.java).notify(ID_RESULT, resultNote(this, msg, pi, alert = true))
    }

    private fun progress(phase: String, done: Int, total: Int) {
        SyncStatus.phase = phase
        SyncStatus.done = done
        SyncStatus.total = total
        val text = if (total > 0) "$phase ${done + 1} of $total" else "$phase…"
        getSystemService(NotificationManager::class.java)
            .notify(ID_PROGRESS, progressNote(text, done, total, downloading = total > 0))
    }

    private fun channels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.deleteNotificationChannel("sync")                        // single channel of versions <= 0.2
        nm.deleteNotificationChannel("result")                      // DEFAULT: no pop-up; importance can't be raised
        nm.createNotificationChannels(listOf(
            NotificationChannel(CH_PROGRESS, "Sync progress", NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(CH_RESULT, "Sync result", NotificationManager.IMPORTANCE_HIGH),   // heads-up
        ))
    }

    private fun openApp() = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE)

    /** Download animation only while files are coming in; joining/waiting shows a static icon. */
    private fun progressNote(text: String, done: Int, total: Int, downloading: Boolean): Notification {
        val stop = PendingIntent.getService(this, 1,
            Intent(this, SyncService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CH_PROGRESS)
            .setSmallIcon(if (downloading) android.R.drawable.stat_sys_download else R.drawable.ic_stat_connect)
            .setContentTitle(if (downloading) "Syncing dashcam · keep the ignition on" else "Connecting to dashcam…")
            .setContentText(text)
            .setProgress(total, done, total == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp())
            .addAction(Notification.Action.Builder(null, "Cancel", stop).build())
            .build()
    }
}
