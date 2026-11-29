package io.github.ivivek.dashcamsync

import android.app.Activity
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.CompanionDeviceManager
import android.companion.WifiDeviceFilter
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.wifi.ScanResult
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.regex.Pattern

/** Setup screen: camera Wi-Fi, one-time pairing, writing the NFC tag, and the log. */
class MainActivity : Activity() {

    companion object {
        private const val REQ_PAIR = 1
        const val TAG_URI = "dashcamsync://sync"
    }

    private lateinit var prefs: Prefs
    private lateinit var ssid: EditText
    private lateinit var password: EditText
    private lateinit var timeLimit: EditText
    private lateinit var photos: CheckBox
    private lateinit var mockHost: EditText
    private lateinit var status: TextView
    private lateinit var log: TextView
    private val main = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() { show(); main.postDelayed(this, 1_000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }

        ssid = EditText(this).apply { hint = "Camera Wi-Fi name (DashCam GPS_…)"; setText(prefs.ssid); isSingleLine = true }
        password = EditText(this).apply {
            hint = "Camera Wi-Fi password"; setText(prefs.password); isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        timeLimit = EditText(this).apply {
            hint = "Time limit per sync (s)"; setText(prefs.timeLimitS.toString()); isSingleLine = true
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        photos = CheckBox(this).apply { text = "Also sync timelapse/event photos"; isChecked = prefs.photos }
        mockHost = EditText(this).apply {
            hint = "Debug: mock camera host:port (empty = real camera)"; setText(prefs.mockHost); isSingleLine = true
        }
        status = TextView(this).apply { setPadding(0, pad / 2, 0, pad / 2) }
        log = TextView(this).apply { textSize = 12f; setTextIsSelectable(true) }

        col.addView(ssid)
        col.addView(password)
        col.addView(label("Time limit per sync, seconds (GPS first, the rest waits for the next tap)"))
        col.addView(timeLimit)
        col.addView(photos)
        if (BuildConfig.DEBUG) col.addView(mockHost)
        col.addView(button("1. Save") { save() })
        col.addView(button("2. Pair camera (car on, once)") { save(); pair() })
        col.addView(button("3. Write NFC tag") { writeTag() })
        col.addView(button("Test now (without tag)") { save(); SyncService.start(this, "button") })
        col.addView(button("Clear log") { AppLog.clear(this); show() })
        col.addView(status)
        col.addView(log)
        setContentView(ScrollView(this).apply { addView(col) })

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 0)
    }

    override fun onResume() {
        super.onResume()
        main.post(refresh)
    }

    override fun onPause() {
        main.removeCallbacks(refresh)
        NfcAdapter.getDefaultAdapter(this)?.disableReaderMode(this)
        super.onPause()
    }

    private fun label(text: String) = TextView(this).apply { this.text = text; textSize = 12f }

    private fun button(text: String, onClick: () -> Unit) =
        Button(this).apply { this.text = text; isAllCaps = false; setOnClickListener { onClick() } }

    private fun save() {
        prefs.ssid = ssid.text.toString().trim()
        prefs.password = password.text.toString()
        prefs.timeLimitS = timeLimit.text.toString().toIntOrNull()?.coerceIn(10, 3600) ?: 60
        prefs.photos = photos.isChecked
        prefs.mockHost = mockHost.text.toString().trim()
    }

    private fun show() {
        val nfc = NfcAdapter.getDefaultAdapter(this)
        status.text = listOf(
            "Camera: ${if (prefs.ssid.isEmpty()) "not set" else "set"}",
            "Paired: ${if (prefs.bssid.isEmpty()) "no" else "yes"}",
            "NFC: ${when { nfc == null -> "not available"; nfc.isEnabled -> "on"; else -> "off" }}",
        ).joinToString("   ·   ") + "\nData: Android/data/$packageName/files/footage" +
            if (BuildConfig.DEBUG && prefs.mockHost.isNotBlank()) "\nMOCK camera: ${prefs.mockHost}" else ""
        log.text = AppLog.read(this).lines().reversed().joinToString("\n")
    }

    // --- One-time pairing: lets Android approve later joins to this camera without a popup ---

    @Suppress("DEPRECATION")
    private fun pair() {
        if (prefs.ssid.isEmpty()) return AppLog.add(this, "pair: set the camera Wi-Fi name first")
        val cdm = getSystemService(CompanionDeviceManager::class.java)
        val request = AssociationRequest.Builder()
            .addDeviceFilter(WifiDeviceFilter.Builder()
                .setNamePattern(Pattern.compile(Pattern.quote(prefs.ssid))).build())
            .setSingleDevice(true)
            .build()
        AppLog.add(this, "pair: looking for the camera Wi-Fi…")
        cdm.associate(request, object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(chooser: IntentSender) {      // Android 13+
                startIntentSenderForResult(chooser, REQ_PAIR, null, 0, 0, 0)
            }
            @Suppress("OVERRIDE_DEPRECATION")
            override fun onDeviceFound(chooser: IntentSender) {             // Android 10-12
                startIntentSenderForResult(chooser, REQ_PAIR, null, 0, 0, 0)
            }
            override fun onFailure(error: CharSequence?) {
                AppLog.add(this@MainActivity, "pair failed: $error")
            }
        }, null)
    }

    @Deprecated("Activity result API")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PAIR) return
        if (resultCode != RESULT_OK || data == null) return AppLog.add(this, "pair: cancelled")
        val mac = if (Build.VERSION.SDK_INT >= 33) {
            data.getParcelableExtra(CompanionDeviceManager.EXTRA_ASSOCIATION, AssociationInfo::class.java)
                ?.deviceMacAddress?.toString()
        } else {
            data.getParcelableExtra<ScanResult>(CompanionDeviceManager.EXTRA_DEVICE)?.BSSID
        }
        if (mac.isNullOrEmpty()) return AppLog.add(this, "pair: no device address returned")
        prefs.bssid = mac
        AppLog.add(this, "pair: ✅ camera paired")
    }

    // --- NFC tag: a URI record + this app's package, so a tap opens TapActivity directly ---

    private fun writeTag() {
        val nfc = NfcAdapter.getDefaultAdapter(this) ?: return AppLog.add(this, "tag: this phone has no NFC")
        if (!nfc.isEnabled) return AppLog.add(this, "tag: turn NFC on first")
        AppLog.add(this, "tag: hold a blank NFC sticker to the phone…")
        val flags = NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_V
        nfc.enableReaderMode(this, { tag -> write(tag); runOnUiThread { nfc.disableReaderMode(this) } }, flags, null)
    }

    private fun write(tag: Tag) {
        val msg = NdefMessage(arrayOf(NdefRecord.createUri(TAG_URI), NdefRecord.createApplicationRecord(packageName)))
        try {
            val ndef = Ndef.get(tag)
            if (ndef != null) {
                ndef.connect()
                ndef.use {
                    if (!it.isWritable) return AppLog.add(this, "tag: read-only tag")
                    if (it.maxSize < msg.byteArrayLength) return AppLog.add(this, "tag: too small")
                    it.writeNdefMessage(msg)
                }
            } else {
                val f = NdefFormatable.get(tag) ?: return AppLog.add(this, "tag: not an NDEF tag")
                f.connect()
                f.use { it.format(msg) }
            }
            AppLog.add(this, "tag: ✅ written. Tap it to sync.")
        } catch (e: Exception) {
            AppLog.add(this, "tag: write failed (${e.javaClass.simpleName}), hold it still and retry")
        }
    }
}
