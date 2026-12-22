package io.github.ivivek.dashcamsync

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Uploads to the Pi in the background (DESIGN.md §2.5.4): after every sync and on "Upload now",
 * whenever a network is up, with exponential backoff while the Pi or Tailscale isn't reachable.
 * GPS goes on any network; photos only on unmetered ones unless the setting allows mobile data
 * (held-back photos get their own job that waits for Wi-Fi).
 *
 * Real data goes only to a Tailscale address over the VPN; debug mock-camera data only to a
 * local test receiver (127.0.0.1 via `adb reverse`), so the two never mix.
 */
class UploadJob : JobService() {

    companion object {
        private const val ID_ANY = 101
        private const val ID_UNMETERED = 102
        private val busy = AtomicBoolean(false)
        @Volatile private var stop = false
        @Volatile private var uploader: Uploader? = null

        fun schedule(c: Context, unmeteredOnly: Boolean = false) {
            val prefs = Prefs(c)
            if (!prefs.uploadConfigured || prefs.uploadBlocked) return
            val id = if (unmeteredOnly) ID_UNMETERED else ID_ANY
            val net = if (unmeteredOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY
            c.getSystemService(JobScheduler::class.java).schedule(
                JobInfo.Builder(id, ComponentName(c, UploadJob::class.java))
                    .setRequiredNetworkType(net)
                    .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                    .setPersisted(true)
                    .build())
        }

        fun cancelAll(c: Context) {
            c.getSystemService(JobScheduler::class.java).apply { cancel(ID_ANY); cancel(ID_UNMETERED) }
        }

        private fun mockMode(prefs: Prefs) = BuildConfig.DEBUG && prefs.mockHost.isNotBlank()

        /** Why this URL can't be used in the current mode, or null if it can. */
        fun urlProblem(prefs: Prefs, url: String): String? {
            val mock = mockMode(prefs)
            return when {
                mock && !Uploader.isLoopback(url) ->
                    "Mock camera mode uploads only to a local test receiver (https://127.0.0.1:port)."
                !Uploader.allowedUrl(url, allowLoopback = mock) ->
                    "Use the https://100.x.y.z:8443 address printed by the Pi installer (Tailscale only)."
                else -> null
            }
        }

        private fun onVpn(c: Context): Boolean {
            val cm = c.getSystemService(ConnectivityManager::class.java)
            return cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }

        /** Settings → Test connection (call off the main thread). */
        fun test(c: Context, url: String, token: String, pin: String): String {
            val prefs = Prefs(c)
            urlProblem(prefs, url)?.let { return "❌ $it" }
            if (Uploader.parsePin(pin) == null) return "❌ The fingerprint should be 64 hex digits (AB:CD:…)."
            if (token.isBlank()) return "❌ Enter the token."
            if (!mockMode(prefs) && !onVpn(c)) return "❌ Tailscale isn't connected on this phone."
            val r = Uploader(url, token, pin, Prefs.footage(c)).ping()
            AppLog.add(c, "upload test: ${r.status}" + (r.error?.let { " ($it)" } ?: ""))
            return when (r.status) {
                Uploader.Status.Done -> "✅ Connected to the Pi"
                Uploader.Status.TokenRejected -> "❌ The Pi rejected the token."
                Uploader.Status.PinMismatch -> "❌ Certificate doesn't match the fingerprint."
                else -> "❌ Pi not reachable (${r.error ?: "no answer"}). Is the receiver running?"
            }
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        if (params.jobId == TailscalePause.WATCHDOG_JOB) {      // safety net: resume Tailscale if still owed
            thread(name = "tailscale") {
                try {
                    TailscalePause.resumeIfOwed(this, "watchdog")
                } finally {
                    jobFinished(params, false)
                }
            }
            return true
        }
        if (!busy.compareAndSet(false, true)) return false     // the running job covers it
        stop = false
        thread(name = "upload") {
            var again = false
            try {
                again = runOnce()
            } catch (e: Exception) {
                AppLog.add(this, "upload error: ${e.javaClass.simpleName}")
                again = true
            } finally {
                uploader = null
                UploadStatus.running = false
                busy.set(false)
                jobFinished(params, again)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stop = true
        uploader?.abort()
        return true                                             // run again later
    }

    /** One pass; true = retry later with backoff. */
    private fun runOnce(): Boolean {
        if (SyncService.running) return true                    // camera sync (Tailscale may be paused)
        TailscalePause.resumeIfOwed(this, "upload")             // checkpoint after a crash
        val prefs = Prefs(this)
        if (!prefs.uploadConfigured || prefs.uploadBlocked) return false
        val url = prefs.uploadUrl
        urlProblem(prefs, url)?.let {
            report(prefs, "❌ $it")
            return false
        }
        val mock = mockMode(prefs)
        val src = if (mock) Prefs.footageMock(this) else Prefs.footage(this)
        val up = Uploader(url, prefs.uploadToken, prefs.uploadPin, src,
            log = { AppLog.add(this, it) },
            progress = { done, total -> UploadStatus.done = done; UploadStatus.total = total },
            cancelled = { stop })
        if (!mock && !onVpn(this)) {
            val n = up.pending().let { (g, p) -> g.size + p.size }
            if (n == 0) return false
            AppLog.add(this, "upload: no VPN, $n files pending")
            report(prefs, "⏳ $n file${s(n)} waiting for Tailscale")
            return true
        }
        val cm = getSystemService(ConnectivityManager::class.java)
        val photos = prefs.uploadPhotosOnMobile || !cm.isActiveNetworkMetered
        uploader = up
        UploadStatus.done = 0
        UploadStatus.total = 0
        UploadStatus.running = true
        val r = up.run(photos)
        return when (r.status) {
            Uploader.Status.Done -> {
                val parts = mutableListOf<String>()
                Trips.text(r.trips, r.km)?.let { parts += it }
                if (r.gpsFiles > 0) parts += "GPS +${r.gpsFiles} file${s(r.gpsFiles)}"
                if (r.photos > 0) parts += "${r.photos} photo${s(r.photos)}"
                if (r.skipped > 0) parts += "${r.skipped} kept as is on the Pi"
                val head = when {
                    r.photosHeld > 0 -> "✅ GPS uploaded · ${r.photosHeld} photo${s(r.photosHeld)} wait for Wi-Fi"
                    r.gpsFiles + r.photos > 0 -> "✅ Uploaded"
                    else -> "✅ Pi up to date"
                }
                report(prefs, (listOf(head) + parts).joinToString(" · "))
                if (r.photosHeld > 0) schedule(this, unmeteredOnly = true)
                false
            }
            Uploader.Status.Offline -> {
                report(prefs, "⏳ ${r.left} file${s(r.left)} waiting: Pi not reachable")
                true
            }
            Uploader.Status.DiskFull -> {
                report(prefs, "❌ The Pi's disk is nearly full · ${r.left} file${s(r.left)} waiting")
                true
            }
            Uploader.Status.TokenRejected -> {
                prefs.uploadBlocked = true
                report(prefs, "❌ The Pi rejected the token: check Settings → Upload")
                false
            }
            Uploader.Status.PinMismatch -> {
                prefs.uploadBlocked = true
                report(prefs, "❌ The Pi's certificate changed: check Settings → Upload")
                false
            }
            Uploader.Status.Cancelled -> true
        }
    }

    private fun s(n: Int) = if (n == 1) "" else "s"

    private fun report(prefs: Prefs, text: String) {
        prefs.uploadText = text
        prefs.uploadAt = System.currentTimeMillis()
        SyncService.showUpload(this, text)
    }
}
