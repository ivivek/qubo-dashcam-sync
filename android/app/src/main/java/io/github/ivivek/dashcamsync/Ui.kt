package io.github.ivivek.dashcamsync

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

enum class Screen { Home, Setup, Settings, Log, Upload, Check }

@Composable
fun App(tools: CameraTools) {
    val c = LocalContext.current
    val prefs = remember { Prefs(c) }
    val configured = prefs.setupSeen || (prefs.ssid.isNotEmpty() && prefs.bssid.isNotEmpty())
    var screen by rememberSaveable { mutableStateOf(if (configured) Screen.Home else Screen.Setup) }
    // Sync status, the last result and settings live outside Compose (the service writes them): poll.
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(500)
            tick++
        }
    }
    val firstRun = screen == Screen.Setup && !prefs.setupSeen
    BackHandler(enabled = screen != Screen.Home && !firstRun) {
        screen = if (screen == Screen.Log || screen == Screen.Upload || screen == Screen.Check) Screen.Settings
                 else Screen.Home
    }
    when (screen) {
        Screen.Home -> HomeScreen(prefs, tick, onSettings = { screen = Screen.Settings }, onSetup = { screen = Screen.Setup })
        Screen.Setup -> SetupScreen(prefs, tools, tick, onDone = { prefs.setupSeen = true; screen = Screen.Home })
        Screen.Settings -> SettingsScreen(prefs, onBack = { screen = Screen.Home },
            onSetup = { screen = Screen.Setup }, onLog = { screen = Screen.Log }, onUpload = { screen = Screen.Upload },
            onCheck = { screen = Screen.Check })
        Screen.Log -> LogScreen(tick, onBack = { screen = Screen.Settings })
        Screen.Check -> CheckScreen(tick, onBack = { screen = Screen.Settings })
        Screen.Upload -> UploadScreen(prefs, onBack = { screen = Screen.Settings })
    }
}

// ------------------------------------------------------------------------------------ Home

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeScreen(prefs: Prefs, tick: Int, onSettings: () -> Unit, onSetup: () -> Unit) {
    val c = LocalContext.current
    Scaffold(topBar = {
        TopAppBar(title = { Text("Dashcam Sync") }, actions = {
            IconButton(onClick = onSettings) { Icon(Icons.Filled.Settings, "Settings") }
        })
    }) { pad ->
        Column(
            Modifier.padding(pad).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StatusChips(prefs, tick, onSetup)
            if (SyncStatus.running) RunningCard() else LastResultCard(prefs, tick)
            Button(
                onClick = { TapActivity.start(c, "button") },     // same path as a tap (Wi-Fi check)
                enabled = !SyncStatus.running,
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) { Text("Sync now", style = MaterialTheme.typography.titleMedium) }
            if (prefs.uploadConfigured) UploadCard(prefs, tick)
            HowToCard()
            TotalsCard(prefs)
        }
    }
}

@Composable
private fun StatusChips(prefs: Prefs, tick: Int, onSetup: () -> Unit) {
    val c = LocalContext.current
    val nfc = remember(tick) { android.nfc.NfcAdapter.getDefaultAdapter(c) }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (prefs.bssid.isNotEmpty()) Chip("Camera paired", Icons.Filled.Check) { onSetup() }
        else Chip("Camera not paired", Icons.Filled.Warning) { onSetup() }
        when {
            nfc == null -> Chip("No NFC", Icons.Filled.Info) {}
            nfc.isEnabled -> Chip("NFC on", Icons.Filled.Check) {}
            else -> Chip("NFC off", Icons.Filled.Warning) { c.startActivity(Intent(Settings.ACTION_NFC_SETTINGS)) }
        }
        if (BuildConfig.DEBUG && prefs.mockHost.isNotBlank()) Chip("Mock camera", Icons.Filled.Info) {}
    }
}

@Composable
private fun Chip(label: String, icon: ImageVector, onClick: () -> Unit) =
    AssistChip(onClick = onClick, label = { Text(label) },
        leadingIcon = { Icon(icon, null, Modifier.size(18.dp)) })

@Composable
private fun RunningCard() {
    val c = LocalContext.current
    val total = SyncStatus.total
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(if (total > 0) "${SyncStatus.phase} ${SyncStatus.done + 1} of $total" else "${SyncStatus.phase}…",
                style = MaterialTheme.typography.titleMedium)
            if (total > 0) LinearProgressIndicator(progress = { SyncStatus.done / total.toFloat() }, Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(if (total > 0) "Keep the ignition on until it's done."
                 else "Connecting to the camera, usually 7–25 s. Keep the ignition on.",
                style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { SyncService.cancel(c) }) { Text("Cancel") }
        }
    }
}

@Composable
private fun LastResultCard(prefs: Prefs, tick: Int) {
    val text = prefs.lastText
    if (text.isEmpty()) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("No sync yet", style = MaterialTheme.typography.titleMedium)
                Text("After your next drive, tap the phone on the sticker before switching off the ignition.")
            }
        }
        return
    }
    val lines = text.lines()
    val first = lines[0].substringAfter(' ')                     // drop the leading ✅ / ⚠️ / ❌ / ⏹
    val failed = text.startsWith("❌")
    val segs = first.split(" · ")
    val title = if (failed) "Sync failed" else segs[0]
    val body = (if (failed) listOf(first) else listOf(segs.drop(1).joinToString(" · "))) + lines.drop(1)
    val scheme = MaterialTheme.colorScheme
    val (bg, icon) = when {
        text.startsWith("✅") -> scheme.secondaryContainer to Icons.Filled.CheckCircle
        failed -> scheme.errorContainer to Icons.Filled.Warning
        else -> scheme.tertiaryContainer to Icons.Filled.Info
    }
    val ago = remember(tick / 20, prefs.lastAt) { ago(prefs.lastAt) }
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = bg)) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(icon, null, Modifier.size(28.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(ago, style = MaterialTheme.typography.bodySmall)
                body.filter { it.isNotBlank() }.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
        }
    }
}

@Composable
private fun HowToCard() {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("After each drive", style = MaterialTheme.typography.titleSmall)
            Text("1. Before switching off the ignition, unlock the phone and tap it on the sticker.")
            Text("2. Wait for the \"OK to switch off\" notification (usually 10–60 s).")
            Text("3. Switch off. Missed one? Nothing is lost: the next tap catches up.")
        }
    }
}

private fun ago(t: Long): String =
    if (System.currentTimeMillis() - t < 60_000) "just now"
    else DateUtils.getRelativeTimeSpanString(t).toString()

private class Totals(val gpsDays: Int, val photos: Int, val bytes: Long)

private fun totals(dir: File): Totals {
    var photos = 0
    var bytes = 0L
    dir.walk().filter { it.isFile }.forEach {
        bytes += it.length()
        if (it.name.endsWith(".jpeg", true) || it.name.endsWith(".jpg", true)) photos++
    }
    val days = File(dir, "gpx").listFiles().orEmpty().count { it.name.endsWith(".gpx") }
    return Totals(days, photos, bytes)
}

@Composable
private fun TotalsCard(prefs: Prefs) {
    val c = LocalContext.current
    val mock = BuildConfig.DEBUG && prefs.mockHost.isNotBlank()
    val t by produceState<Totals?>(null, prefs.lastAt, mock) {
        value = withContext(Dispatchers.IO) { totals(if (mock) Prefs.footageMock(c) else Prefs.footage(c)) }
    }
    val s = t ?: return
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(if (mock) "On this phone (mock data)" else "On this phone", style = MaterialTheme.typography.titleSmall)
            Text("GPS tracks: ${s.gpsDays} day${if (s.gpsDays == 1) "" else "s"}")
            Text("Photos: ${s.photos}")
            Text("Storage used: " + if (s.bytes >= 1e9) "%.1f GB".format(Locale.US, s.bytes / 1e9)
                                    else "%.0f MB".format(Locale.US, s.bytes / 1e6))
            if (prefs.lastOkAt > 0) Text("Last complete sync: " + ago(prefs.lastOkAt))
        }
    }
}

// ----------------------------------------------------------------------------------- Setup

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SetupScreen(prefs: Prefs, tools: CameraTools, tick: Int, onDone: () -> Unit) {
    val c = LocalContext.current
    val nfc = remember(tick) { tools.nfc() }
    val nfcOk = nfc?.isEnabled == true
    val notifOk = Build.VERSION.SDK_INT < 33 ||
        c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    val batteryOk = c.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(c.packageName)
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val allDone = prefs.ssid.isNotEmpty() && prefs.bssid.isNotEmpty() &&
        (prefs.tagWritten || nfc == null) && (nfcOk || nfc == null) && notifOk && batteryOk

    Scaffold(topBar = {
        TopAppBar(title = { Text("Setup") }, navigationIcon = {
            if (prefs.setupSeen) IconButton(onClick = onDone) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        })
    }) { pad ->
        Column(
            Modifier.padding(pad).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Four steps, once. Step 2 needs you in the car with the ignition on.")

            Step(1, "Camera Wi-Fi", done = prefs.ssid.isNotEmpty()) {
                var ssid by remember { mutableStateOf(prefs.ssid) }
                var pw by remember { mutableStateOf(prefs.password) }
                OutlinedTextField(ssid, { ssid = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("Wi-Fi name") }, placeholder = { Text("DashCam GPS_…") })
                OutlinedTextField(pw, { pw = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("Password") }, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                Text("The camera's own Wi-Fi, as shown in the Qubo app or the camera manual.",
                    style = MaterialTheme.typography.bodySmall)
                val changed = ssid.trim() != prefs.ssid || pw != prefs.password
                Button(onClick = {
                    if (ssid.trim() != prefs.ssid) prefs.bssid = ""      // another camera: pair again
                    prefs.ssid = ssid.trim()
                    prefs.password = pw
                }, enabled = changed && ssid.isNotBlank()) { Text(if (prefs.ssid.isEmpty()) "Save" else "Save changes") }
            }

            Step(2, "Pair the camera", done = prefs.bssid.isNotEmpty()) {
                Text("Sit in the car with the ignition on. Android lists the camera: pick it. " +
                    "This lets the app connect without asking every time.")
                if (prefs.bssid.isEmpty()) Button(onClick = { tools.pair() }) { Text("Pair camera") }
                else OutlinedButton(onClick = { tools.pair() }) { Text("Pair again") }
                if (tools.pairMsg.isNotEmpty()) Text(tools.pairMsg, style = MaterialTheme.typography.bodySmall)
            }

            Step(3, "NFC sticker", done = prefs.tagWritten) {
                if (nfc == null) {
                    Text("This phone has no NFC. Use the Sync now button instead.")
                } else {
                    Text("Put a blank NFC sticker (NTAG213/215) where you can reach it from the driver's seat, then write it.")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { tools.writeTag() }, enabled = !tools.tagWaiting) {
                            Text(if (tools.tagWaiting) "Waiting for sticker…" else if (prefs.tagWritten) "Write another" else "Write sticker")
                        }
                        if (tools.tagWaiting) TextButton(onClick = { tools.stopTagWrite() }) { Text("Cancel") }
                    }
                    if (tools.tagMsg.isNotEmpty()) Text(tools.tagMsg, style = MaterialTheme.typography.bodySmall)
                }
            }

            Step(4, "Phone settings", done = (nfcOk || nfc == null) && notifOk && batteryOk) {
                if (nfc != null) CheckRow("NFC on", nfcOk, "Open") { c.startActivity(Intent(Settings.ACTION_NFC_SETTINGS)) }
                CheckRow("Notifications allowed", notifOk, "Allow") {
                    if (Build.VERSION.SDK_INT >= 33) permLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                CheckRow("Sync allowed in the background", batteryOk, "Allow") {
                    @Suppress("BatteryLife")
                    c.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:${c.packageName}")))
                }
                Text("If your phone has \"Require device unlock for NFC\", turn it off. Many phones read " +
                    "stickers only when unlocked: then unlock (e.g. fingerprint) and tap.",
                    style = MaterialTheme.typography.bodySmall)
            }

            Button(onClick = onDone, Modifier.fillMaxWidth().height(52.dp)) {
                Text(if (allDone) "Done" else "Finish later")
            }
        }
    }
}

@Composable
private fun Step(n: Int, title: String, done: Boolean, content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val scheme = MaterialTheme.colorScheme
            Box(
                Modifier.size(28.dp).background(if (done) scheme.primary else scheme.surfaceVariant, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (done) Icon(Icons.Filled.Check, "Done", Modifier.size(18.dp), tint = scheme.onPrimary)
                else Text("$n", color = scheme.onSurfaceVariant)
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                content()
            }
        }
    }
}

@Composable
private fun CheckRow(label: String, ok: Boolean, action: String, onFix: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(if (ok) Icons.Filled.CheckCircle else Icons.Filled.Warning, null, Modifier.size(20.dp),
            tint = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
        Spacer(Modifier.width(8.dp))
        Text(label, Modifier.weight(1f))
        if (!ok) TextButton(onClick = onFix) { Text(action) }
    }
}

// -------------------------------------------------------------------------------- Settings

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(prefs: Prefs, onBack: () -> Unit, onSetup: () -> Unit, onLog: () -> Unit,
                           onUpload: () -> Unit, onCheck: () -> Unit) {
    val c = LocalContext.current
    Scaffold(topBar = {
        TopAppBar(title = { Text("Settings") }, navigationIcon = {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        })
    }) { pad ->
        Column(Modifier.padding(pad).verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
            var limit by remember { mutableFloatStateOf(prefs.timeLimitS.coerceIn(30, 300).toFloat()) }
            Column(Modifier.padding(horizontal = 16.dp)) {
                Text("Time limit per sync: ${limit.toInt()} s", style = MaterialTheme.typography.titleMedium)
                Slider(limit, { limit = it }, onValueChangeFinished = { prefs.timeLimitS = limit.toInt() },
                    valueRange = 30f..300f, steps = 8)
                Text("GPS always comes first. Whatever doesn't fit waits for the next tap.",
                    style = MaterialTheme.typography.bodySmall)
            }
            var photos by remember { mutableStateOf(prefs.photos) }
            ListItem(
                headlineContent = { Text("Sync photos") },
                supportingContent = { Text("Timelapse and event photos, about 6.5 MB per driving hour") },
                trailingContent = { Switch(photos, { photos = it; prefs.photos = it }) },
            )
            var sounds by remember { mutableStateOf(prefs.sounds) }
            ListItem(
                headlineContent = { Text("Camera sounds") },
                supportingContent = { Text("Rising beep on joining the camera, falling beep if it's lost mid-sync. " +
                    "The result pops up with its own sound. Uses the notification volume.") },
                trailingContent = { Switch(sounds, { sounds = it; prefs.sounds = it }) },
            )
            if (TailscalePause.installed(c)) {
                var pauseTs by remember { mutableStateOf(prefs.pauseTailscale) }
                ListItem(
                    headlineContent = { Text("Pause Tailscale during sync") },
                    supportingContent = { Text("Tailscale blocks the camera Wi-Fi for apps it covers. " +
                        "Paused only while syncing, then turned back on.") },
                    trailingContent = { Switch(pauseTs, { pauseTs = it; prefs.pauseTailscale = it }) },
                )
            }
            HorizontalDivider()
            ListItem(headlineContent = { Text("Camera & sticker setup") },
                supportingContent = { Text("Wi-Fi, pairing, NFC sticker, phone settings") },
                modifier = Modifier.clickable(onClick = onSetup))
            ListItem(headlineContent = { Text("Upload to Pi") },
                supportingContent = { Text(if (prefs.uploadConfigured) "On: over Tailscale" else "Off: send synced data to your Raspberry Pi") },
                modifier = Modifier.clickable(onClick = onUpload))
            ListItem(headlineContent = { Text("Diagnostics log") },
                supportingContent = { Text("Status lines only, for troubleshooting") },
                modifier = Modifier.clickable(onClick = onLog))
            if (BuildConfig.DEBUG) {
                ListItem(headlineContent = { Text("Debug: camera check") },
                    supportingContent = { Text("Missing drives: camera or sync? Compares the camera with this phone") },
                    modifier = Modifier.clickable(onClick = onCheck))
                var mock by remember { mutableStateOf(prefs.mockHost) }
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(mock, { mock = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("Debug: mock camera host:port") },
                        supportingText = { Text("Empty = the real camera. Mock data goes to footage-mock/.") })
                    OutlinedButton(onClick = {
                        if (mock.trim() != prefs.mockHost) {
                            prefs.mockHost = mock.trim()
                            prefs.lastText = ""             // results of the other mode don't apply
                            prefs.lastAt = 0
                            prefs.lastOkAt = 0
                        }
                    }) { Text("Save") }
                }
            }
            HorizontalDivider()
            ListItem(headlineContent = { Text("Data folder") },
                supportingContent = { Text("Android/data/${c.packageName}/files/footage") })
            ListItem(headlineContent = { Text("Version") }, supportingContent = { Text(BuildConfig.VERSION_NAME) })
        }
    }
}

// ---------------------------------------------------------------------------------- Upload

@Composable
private fun UploadCard(prefs: Prefs, tick: Int) {
    val c = LocalContext.current
    val ago = remember(tick / 20, prefs.uploadAt) { if (prefs.uploadAt > 0) ago(prefs.uploadAt) else "" }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Upload to Pi", style = MaterialTheme.typography.titleSmall)
            if (UploadStatus.running) {
                val total = UploadStatus.total
                Text(if (total > 0) "Uploading ${UploadStatus.done + 1} of $total" else "Uploading…")
                if (total > 0) LinearProgressIndicator(progress = { UploadStatus.done / total.toFloat() }, Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
            } else {
                Text(prefs.uploadText.ifEmpty { "Waiting for the first upload" })
                if (ago.isNotEmpty()) Text(ago, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { UploadJob.schedule(c) }, enabled = !prefs.uploadBlocked) {
                    Text("Upload now")
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UploadScreen(prefs: Prefs, onBack: () -> Unit) {
    val c = LocalContext.current
    var url by remember { mutableStateOf(prefs.uploadUrl) }
    var token by remember { mutableStateOf(prefs.uploadToken) }
    var pin by remember { mutableStateOf(prefs.uploadPin) }
    var mobile by remember { mutableStateOf(prefs.uploadPhotosOnMobile) }
    var msg by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    var testRun by remember { mutableIntStateOf(0) }
    LaunchedEffect(testRun) {
        if (testRun == 0) return@LaunchedEffect
        testing = true
        msg = withContext(Dispatchers.IO) { UploadJob.test(c, url.trim(), token.trim(), pin.trim()) }
        testing = false
    }
    Scaffold(topBar = {
        TopAppBar(title = { Text("Upload to Pi") }, navigationIcon = {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        })
    }) { pad ->
        Column(
            Modifier.padding(pad).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Sends synced GPS and photos to the Pi's receiver over Tailscale, after every sync. " +
                "On the Pi run: sudo bash install-pi.sh receiver. It prints these three values.",
                style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(url, { url = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("Pi address") }, placeholder = { Text("https://100.x.y.z:8443") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("Token") }, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            OutlinedTextField(pin, { pin = it }, Modifier.fillMaxWidth(),
                label = { Text("Certificate fingerprint") }, placeholder = { Text("AB:CD:…") },
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
            ListItem(
                headlineContent = { Text("Upload photos on mobile data") },
                supportingContent = { Text("Off: photos wait for Wi-Fi. GPS always goes (it's tiny).") },
                trailingContent = { Switch(mobile, { mobile = it; prefs.uploadPhotosOnMobile = it }) },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val u = url.trim().trimEnd('/')
                    val problem = UploadJob.urlProblem(prefs, u)
                        ?: if (Uploader.parsePin(pin) == null) "The fingerprint should be 64 hex digits (AB:CD:…)." else null
                        ?: if (token.isBlank()) "Enter the token." else null
                    if (problem != null) {
                        msg = "❌ $problem"
                    } else {
                        prefs.uploadUrl = u
                        prefs.uploadToken = token.trim()
                        prefs.uploadPin = pin.trim()
                        prefs.uploadBlocked = false
                        prefs.uploadText = ""
                        AppLog.add(c, "upload settings saved")
                        UploadJob.schedule(c)
                        msg = "✅ Saved. Uploads start now and after every sync."
                    }
                }) { Text("Save") }
                OutlinedButton(onClick = { testRun++ }, enabled = !testing) {
                    Text(if (testing) "Testing…" else "Test connection")
                }
            }
            if (msg.isNotEmpty()) Text(msg)
            if (prefs.uploadConfigured) {
                HorizontalDivider()
                TextButton(onClick = {
                    prefs.uploadUrl = ""
                    prefs.uploadToken = ""
                    prefs.uploadPin = ""
                    prefs.uploadText = ""
                    UploadJob.cancelAll(c)
                    url = ""; token = ""; pin = ""
                    msg = "Uploads turned off."
                }) { Text("Turn off uploads") }
            }
        }
    }
}

// ---------------------------------------------------------------------------- Camera check

/** Debug builds: runs the camera-vs-phone check (a GPS sync first) and shows its last report. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CheckScreen(tick: Int, onBack: () -> Unit) {
    val c = LocalContext.current
    val report = remember(tick / 2) { Prefs.checkReport(c).takeIf { it.exists() }?.readText()?.trim().orEmpty() }
    Scaffold(topBar = {
        TopAppBar(title = { Text("Camera check") }, navigationIcon = {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        })
    }) { pad ->
        Column(
            Modifier.padding(pad).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("In the car with the ignition on. Syncs GPS first, then lists the camera's folders " +
                "(nothing is read or changed on it) and compares each drive with this phone.",
                style = MaterialTheme.typography.bodyMedium)
            Button(onClick = { TapActivity.start(c, "check") }, enabled = !SyncStatus.running,
                modifier = Modifier.fillMaxWidth()) {
                Text(if (SyncStatus.running) "${SyncStatus.phase}…" else "Check camera vs phone")
            }
            Text("⚠️ camera: video but no GPS, or no fix → the camera didn't capture it.\n" +
                "❌ sync: the camera has GPS the phone doesn't → a sync problem.\n" +
                "✅ on the phone: look at trip counting or the upload instead.",
                style = MaterialTheme.typography.bodySmall)
            HorizontalDivider()
            SelectionContainer {
                Text(report.ifEmpty { "No check yet" }, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            }
        }
    }
}

// ------------------------------------------------------------------------------------- Log

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LogScreen(tick: Int, onBack: () -> Unit) {
    val c = LocalContext.current
    val text = remember(tick / 2) { AppLog.read(c).lines().reversed().joinToString("\n").trim() }
    Scaffold(topBar = {
        TopAppBar(title = { Text("Diagnostics log") }, navigationIcon = {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        }, actions = {
            IconButton(onClick = { AppLog.clear(c) }) { Icon(Icons.Filled.Delete, "Clear log") }
        })
    }) { pad ->
        SelectionContainer(Modifier.padding(pad)) {
            Text(text.ifEmpty { "Empty" },
                Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        }
    }
}
