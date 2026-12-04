package io.github.ivivek.dashcamsync

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

class MainActivity : ComponentActivity() {
    private lateinit var tools: CameraTools

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        tools = CameraTools(this)
        setContent { AppTheme { App(tools) } }
        // Checkpoint: a sync that crashed may have left Tailscale paused.
        if (Prefs(this).tsPausedAt != 0L) kotlin.concurrent.thread(name = "tailscale") {
            TailscalePause.resumeIfOwed(applicationContext, "app start")
        }
    }

    override fun onPause() {
        tools.stopTagWrite()
        super.onPause()
    }
}

/** Material You colours from the wallpaper on Android 12+, a fixed blue-grey scheme before that. */
@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val c = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(c) else dynamicLightColorScheme(c)
        dark -> darkColorScheme(primary = Color(0xFF8CCDF0))
        else -> lightColorScheme(primary = Color(0xFF1E6A8A))
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
