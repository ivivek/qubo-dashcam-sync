package io.github.ivivek.dashcamsync

import android.app.Activity
import android.app.KeyguardManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper

/**
 * Opened by the NFC tag. Shows nothing. It stays open until the Wi-Fi join finishes,
 * because Android only handles an app's Wi-Fi request while the app is in the foreground.
 */
class TapActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())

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
        val locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked
        AppLog.add(this, "NFC tap received (phone ${if (locked) "locked" else "unlocked"})")
        if (SyncService.running) return finish()
        SyncService.onJoinDone = { main.post { finish() } }
        SyncService.start(this, "nfc")
        main.postDelayed({ finish() }, 75_000)    // safety net
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
