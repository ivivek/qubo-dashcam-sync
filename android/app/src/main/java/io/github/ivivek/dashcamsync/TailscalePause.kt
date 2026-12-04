package io.github.ivivek.dashcamsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock

/**
 * Tailscale's VPN isn't bypassable: while it covers this app, Android refuses the app's traffic on
 * the camera Wi-Fi. So a sync pauses Tailscale (its own DISCONNECT_VPN broadcast) and resumes it
 * afterwards - but only if this app paused it. Several independent safeguards resume it
 * (DESIGN.md §2.5.7): the sync's cleanup, a note in Prefs checked at app start / upload jobs, a
 * watchdog job ~10 min later that runs even after a crash, and a notification with a Resume button
 * that talks to Tailscale directly.
 */
object TailscalePause {
    private const val PKG = "com.tailscale.ipn"
    private const val RECEIVER = "com.tailscale.ipn.IPNReceiver"
    private const val CH = "tailscale"
    private const val NOTE_ID = 3
    const val WATCHDOG_JOB = 103
    private const val WATCHDOG_MS = 10 * 60_000L         // past the longest possible sync (~7 min)
    private const val GIVE_UP_MS = 60 * 60_000L          // stop re-enabling it after an hour
    private const val DOWN_WAIT_MS = 8_000L
    private const val UP_WAIT_MS = 30_000L                 // right after leaving the camera it took ~18 s

    fun installed(c: Context) = try {
        c.packageManager.getPackageInfo(PKG, 0)
        true
    } catch (e: Exception) {
        false
    }

    /** Is this app's traffic going through a VPN right now? */
    fun onVpn(c: Context): Boolean {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }

    private fun send(c: Context, action: String) {
        c.sendBroadcast(Intent(action).setClassName(PKG, RECEIVER))
    }

    private fun waitFor(c: Context, vpn: Boolean, ms: Long): Boolean {
        val t0 = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - t0 < ms) {
            if (onVpn(c) == vpn) return true
            Thread.sleep(250)
        }
        return onVpn(c) == vpn
    }

    /**
     * Before joining the camera (sync thread). Pauses Tailscale if it covers this app.
     * Returns true if a resume is now owed (even if the pause didn't take: then the camera stays
     * blocked and the log says so).
     */
    fun pauseIfNeeded(c: Context): Boolean {
        val prefs = Prefs(c)
        if (!prefs.pauseTailscale || !installed(c) || !onVpn(c)) return false
        prefs.tsPausedAt = System.currentTimeMillis()      // the note: written before anything else
        scheduleWatchdog(c)
        notifyPaused(c)
        val t0 = SystemClock.elapsedRealtime()
        send(c, "$PKG.DISCONNECT_VPN")
        val down = waitFor(c, vpn = false, ms = DOWN_WAIT_MS)
        val s = (SystemClock.elapsedRealtime() - t0) / 1000.0
        AppLog.add(c, if (down) "Tailscale paused for sync (%.1f s)".format(java.util.Locale.US, s)
                      else "Tailscale still on after ${DOWN_WAIT_MS / 1000} s: camera may be blocked")
        return true
    }

    /** Resume Tailscale if this app paused it. Blocking (up to ~30 s): call off the main thread. */
    fun resumeIfOwed(c: Context, why: String) {
        val prefs = Prefs(c)
        val at = prefs.tsPausedAt
        if (at == 0L) return
        if (SyncService.running && why != "sync end") return      // still syncing: not yet
        if (onVpn(c)) return done(c, "Tailscale back on ($why)")
        if (System.currentTimeMillis() - at > GIVE_UP_MS) {
            prefs.tsPausedAt = 0
            cancelWatchdog(c)
            AppLog.add(c, "Tailscale still off after an hour: not resuming it any more (use the notification)")
            return
        }
        val t0 = SystemClock.elapsedRealtime()
        send(c, "$PKG.CONNECT_VPN")
        if (waitFor(c, vpn = true, ms = UP_WAIT_MS)) {
            done(c, "Tailscale resumed ($why, %.1f s)".format(java.util.Locale.US,
                (SystemClock.elapsedRealtime() - t0) / 1000.0))
        } else {
            AppLog.add(c, "Tailscale didn't reconnect ($why): will retry")
            scheduleWatchdog(c, 60_000)                            // keep trying; the notification stays
        }
    }

    private fun done(c: Context, msg: String) {
        Prefs(c).tsPausedAt = 0
        cancelWatchdog(c)
        c.getSystemService(NotificationManager::class.java).cancel(NOTE_ID)
        AppLog.add(c, msg)
    }

    // ------------------------------------------------------------------ watchdog + notification

    private fun scheduleWatchdog(c: Context, delayMs: Long = WATCHDOG_MS) {
        c.getSystemService(JobScheduler::class.java).schedule(
            JobInfo.Builder(WATCHDOG_JOB, ComponentName(c, UploadJob::class.java))
                .setMinimumLatency(delayMs)
                .setOverrideDeadline(delayMs + 2 * 60_000)
                .setPersisted(true)
                .build())
    }

    private fun cancelWatchdog(c: Context) {
        c.getSystemService(JobScheduler::class.java).cancel(WATCHDOG_JOB)
    }

    /** Survives a crash of this app; its button talks to Tailscale directly. */
    private fun notifyPaused(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "Tailscale paused", NotificationManager.IMPORTANCE_LOW))
        val resume = PendingIntent.getBroadcast(c, 0,
            Intent("$PKG.CONNECT_VPN").setClassName(PKG, RECEIVER), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        nm.notify(NOTE_ID, Notification.Builder(c, CH)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Tailscale paused for dashcam sync")
            .setContentText("It's resumed automatically after the sync.")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Resume Tailscale", resume).build())
            .build())
    }
}
