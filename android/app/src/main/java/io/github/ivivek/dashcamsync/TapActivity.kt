package io.github.ivivek.dashcamsync

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

/**
 * Starts a sync: opened by the NFC tag or the app's Sync now button. A small "Connecting to
 * dashcam…" dialog with Cancel stays open until the Wi-Fi join finishes, because Android only
 * handles an app's Wi-Fi request while the app is in the foreground. (Visible on purpose: an
 * invisible activity would block taps on the screen below for the 7–25 s of the join.) It counts
 * down to the join's 30 s limit.
 *
 * Wi-Fi off: apps can't switch it on (Android 10+), so it opens the Wi-Fi settings page and syncs
 * once the user comes back with Wi-Fi on. (Not the Wi-Fi quick panel: on some phones it renders
 * without its switch.)
 */
class TapActivity : Activity() {

    companion object {
        fun start(c: Context, source: String) =
            c.startActivity(Intent(c, TapActivity::class.java).putExtra("source", source)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private val main = Handler(Looper.getMainLooper())
    private var source = "nfc"
    private var askedWifi = false              // the Wi-Fi settings page was opened
    private var pausedForPanel = false         // ...and is (or was) on top of us
    private var countdown: TextView? = null
    private var bar: ProgressBar? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Debug builds: `adb shell am start -n <app>/.TapActivity --es mock 127.0.0.1:18091` points the
        // app at tools/mockcam.py (via `adb reverse`); `--es mock ""` switches back to the real camera.
        // Only changes the setting; start TapActivity without the extra to sync.
        val mock = intent.getStringExtra("mock")
        if (BuildConfig.DEBUG && mock != null) {
            Prefs(this).apply {
                mockHost = mock.trim()
                lastText = ""                      // results of the other mode don't apply
                lastAt = 0
                lastOkAt = 0
            }
            AppLog.add(this, if (mock.isBlank()) "debug: real camera" else "debug: mock camera ${mock.trim()}")
            return finish()
        }
        // Debug builds: `--es upload "<url> <token> <fingerprint>"` pairs with tools/devreceiver.py
        // (receiver-dev/pairing.env); `--es upload ""` turns uploads off. Settings only, no sync.
        val upload = intent.getStringExtra("upload")
        if (BuildConfig.DEBUG && upload != null) {
            val parts = upload.trim().split(Regex("\\s+"))
            Prefs(this).apply {
                uploadUrl = if (parts.size == 3) parts[0] else ""
                uploadToken = if (parts.size == 3) parts[1] else ""
                uploadPin = if (parts.size == 3) parts[2] else ""
                uploadBlocked = false
                uploadText = ""
            }
            AppLog.add(this, if (parts.size == 3) "debug: upload target set" else "debug: uploads off")
            if (parts.size == 3) UploadJob.schedule(this) else UploadJob.cancelAll(this)
            return finish()
        }
        source = intent.getStringExtra("source") ?: "nfc"
        // Debug builds: `--es check 1` = GPS sync, then the camera-vs-phone check (Settings → Camera check).
        if (BuildConfig.DEBUG && intent.hasExtra("check")) source = "check"
        val locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked
        AppLog.add(this, "sync requested ($source, phone ${if (locked) "locked" else "unlocked"})")
        if (SyncService.running) return finish()
        if (needsWifi() && !wifiOn()) {
            AppLog.add(this, "Wi-Fi is off: asking to turn it on")
            Toast.makeText(this, "Turn on Wi-Fi, then go back to sync the dashcam", Toast.LENGTH_LONG).show()
            askedWifi = true
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
            main.postDelayed({ finish() }, 120_000)    // settings left open: give up quietly
            return
        }
        startSync()
    }

    override fun onPause() {
        super.onPause()
        if (askedWifi) pausedForPanel = true
    }

    override fun onResume() {
        super.onResume()
        if (!askedWifi || !pausedForPanel) return
        askedWifi = false                          // back from Wi-Fi settings
        main.removeCallbacksAndMessages(null)
        if (wifiOn()) {
            AppLog.add(this, "Wi-Fi turned on")
            startSync()
        } else {
            AppLog.add(this, "Wi-Fi still off: sync not started")
            Toast.makeText(this, "Wi-Fi is off: sync not started", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun startSync() {
        showConnecting()
        SyncService.onJoinDone = { main.post { finish() } }
        SyncService.start(this, source)
        main.postDelayed({ finish() }, 75_000)     // safety net
        tick()
    }

    /** Countdown to the join's give-up time, once the service has started the join. */
    private fun tick() {
        val deadline = SyncService.joinDeadline
        if (deadline > 0) {
            val left = ((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0) + 999) / 1000
            countdown?.text = "Giving up in $left s"
            bar?.apply {
                isIndeterminate = false
                max = SyncService.JOIN_TIMEOUT_MS / 1000
                progress = left.toInt()
            }
        }
        main.postDelayed(::tick, 250)
    }

    /** Platform views only (the sync path stays library-free). */
    private fun showConnecting() {
        val dp = resources.displayMetrics.density
        val pad = (24 * dp).toInt()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad / 3)
        }
        col.addView(TextView(this).apply {
            text = "Connecting to dashcam…"
            textSize = 20f
        })
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true                 // until the join starts (Tailscale pause first)
            setPadding(0, pad / 2, 0, pad / 3)
        }
        col.addView(bar)
        countdown = TextView(this).apply { textSize = 16f }
        col.addView(countdown)
        col.addView(TextView(this).apply {
            text = "Usually 7–25 s. Keep the ignition on. Nothing is lost if it gives up: the next sync catches up."
        })
        col.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "Cancel"
            setOnClickListener { cancelSync() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { gravity = Gravity.END; topMargin = pad / 2 })
        setContentView(col)
        window.setLayout((resources.displayMetrics.widthPixels * 0.9).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        setFinishOnTouchOutside(false)
    }

    private fun cancelSync() {
        SyncService.cancel(this)
        finish()
    }

    @Deprecated("Back = Cancel: leaving before the join finishes would make it fail anyway")
    override fun onBackPressed() = cancelSync()

    private fun needsWifi() = !(BuildConfig.DEBUG && Prefs(this).mockHost.isNotBlank())
    private fun wifiOn() = getSystemService(WifiManager::class.java).isWifiEnabled

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
