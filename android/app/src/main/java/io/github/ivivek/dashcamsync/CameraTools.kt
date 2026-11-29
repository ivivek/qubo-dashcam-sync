package io.github.ivivek.dashcamsync

import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.CompanionDeviceManager
import android.companion.WifiDeviceFilter
import android.content.Intent
import android.content.IntentSender
import android.net.wifi.ScanResult
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.regex.Pattern

/**
 * The two setup actions that need the Activity: pairing the camera (companion device, so later
 * joins need no prompt) and writing the NFC sticker. Messages are Compose state for the setup screen.
 */
class CameraTools(private val a: ComponentActivity) {

    companion object {
        const val TAG_URI = "dashcamsync://sync"
    }

    var pairMsg by mutableStateOf("")
    var tagMsg by mutableStateOf("")
    var tagWaiting by mutableStateOf(false)

    private val prefs = Prefs(a)
    private val pairLauncher = a.registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        onPaired(it.resultCode, it.data)
    }

    // --- Pairing -----------------------------------------------------------------------------

    fun pair() {
        if (prefs.ssid.isEmpty()) {
            pairMsg = "Enter the camera Wi-Fi name first (step 1)."
            return
        }
        val cdm = a.getSystemService(CompanionDeviceManager::class.java)
        val request = AssociationRequest.Builder()
            .addDeviceFilter(WifiDeviceFilter.Builder()
                .setNamePattern(Pattern.compile(Pattern.quote(prefs.ssid))).build())
            .setSingleDevice(true)
            .build()
        pairMsg = "Looking for the camera Wi-Fi…"
        AppLog.add(a, "pair: looking for the camera Wi-Fi…")
        cdm.associate(request, object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(chooser: IntentSender) = launch(chooser)     // Android 13+
            @Suppress("OVERRIDE_DEPRECATION")
            override fun onDeviceFound(chooser: IntentSender) = launch(chooser)            // Android 10-12
            override fun onFailure(error: CharSequence?) {
                AppLog.add(a, "pair failed: $error")
                pairMsg = if (error?.contains("timeout") == true)
                    "Couldn't see the camera Wi-Fi. Sit in the car with the ignition on, then try again."
                else "Pairing failed ($error). Try again."
            }
        }, null)
    }

    private fun launch(chooser: IntentSender) = pairLauncher.launch(IntentSenderRequest.Builder(chooser).build())

    @Suppress("DEPRECATION")
    private fun onPaired(resultCode: Int, data: Intent?) {
        if (resultCode != android.app.Activity.RESULT_OK || data == null) {
            AppLog.add(a, "pair: cancelled")
            pairMsg = "Pairing cancelled."
            return
        }
        val mac = if (Build.VERSION.SDK_INT >= 33) {
            data.getParcelableExtra(CompanionDeviceManager.EXTRA_ASSOCIATION, AssociationInfo::class.java)
                ?.deviceMacAddress?.toString()
        } else {
            data.getParcelableExtra<ScanResult>(CompanionDeviceManager.EXTRA_DEVICE)?.BSSID
        }
        if (mac.isNullOrEmpty()) {
            AppLog.add(a, "pair: no device address returned")
            pairMsg = "Pairing didn't return the camera. Try again."
            return
        }
        prefs.bssid = mac
        AppLog.add(a, "pair: ✅ camera paired")
        pairMsg = ""
    }

    // --- NFC sticker: a URI record + this app's package, so a tap opens TapActivity directly ---

    fun nfc(): NfcAdapter? = NfcAdapter.getDefaultAdapter(a)

    fun writeTag() {
        val nfc = nfc() ?: run { tagMsg = "This phone has no NFC. Use the Sync now button instead."; return }
        if (!nfc.isEnabled) {
            tagMsg = "Turn NFC on first (step 4)."
            return
        }
        tagWaiting = true
        tagMsg = "Hold a blank NFC sticker to the back of the phone…"
        val flags = NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_V
        nfc.enableReaderMode(a, { tag -> write(tag); a.runOnUiThread { stopTagWrite() } }, flags, null)
    }

    fun stopTagWrite() {
        if (tagWaiting) nfc()?.disableReaderMode(a)
        tagWaiting = false
    }

    private fun write(tag: Tag) {
        val msg = NdefMessage(arrayOf(NdefRecord.createUri(TAG_URI), NdefRecord.createApplicationRecord(a.packageName)))
        tagMsg = try {
            val ndef = Ndef.get(tag)
            if (ndef != null) {
                ndef.connect()
                ndef.use {
                    if (!it.isWritable) return fail("This sticker is read-only. Use a blank one.")
                    if (it.maxSize < msg.byteArrayLength) return fail("This sticker is too small.")
                    it.writeNdefMessage(msg)
                }
            } else {
                val f = NdefFormatable.get(tag) ?: return fail("This isn't a writable NFC sticker.")
                f.connect()
                f.use { it.format(msg) }
            }
            prefs.tagWritten = true
            AppLog.add(a, "tag: ✅ written")
            ""
        } catch (e: Exception) {
            AppLog.add(a, "tag: write failed (${e.javaClass.simpleName})")
            "Couldn't write it. Hold the sticker still against the phone and try again."
        }
    }

    private fun fail(msg: String) {
        AppLog.add(a, "tag: $msg")
        tagMsg = msg
    }
}
