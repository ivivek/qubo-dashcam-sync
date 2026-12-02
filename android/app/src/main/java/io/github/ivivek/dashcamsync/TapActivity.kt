package io.github.ivivek.dashcamsync

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast

/**
 * Starts a sync: opened by the NFC tag or the app's Sync now button. Shows nothing. It stays open
 * until the Wi-Fi join finishes, because Android only handles an app's Wi-Fi request while the app
 * is in the foreground.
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
        source = intent.getStringExtra("source") ?: "nfc"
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
        SyncService.onJoinDone = { main.post { finish() } }
        SyncService.start(this, source)
        main.postDelayed({ finish() }, 75_000)     // safety net
    }

    private fun needsWifi() = !(BuildConfig.DEBUG && Prefs(this).mockHost.isNotBlank())
    private fun wifiOn() = getSystemService(WifiManager::class.java).isWifiEnabled

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
