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
