package app.phonenas.ui

import android.app.Activity
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.phonenas.NasState
import kotlinx.coroutines.delay
import kotlin.random.Random

/**
 * Full-speed mode. Android 14+ only keeps Wi-Fi out of power-saving while the screen is on and the app is in
 * front - with the screen off, transfers drop to a fraction of a MB/s. This keeps the display on but black at
 * minimum brightness (black pixels are off on AMOLED screens), with a small dim status line that moves every
 * minute so nothing burns in. Tap twice to leave.
 */
@Composable
fun FullSpeedScreen(onExit: () -> Unit) {
    val ctx = LocalContext.current
    val activity = ctx as? Activity
    val st by NasState.status.collectAsStateWithLifecycle()

    DisposableEffect(Unit) {
        val w = activity?.window
        val ctl = w?.let { WindowCompat.getInsetsController(it, it.decorView) }
        val oldBrightness = w?.attributes?.screenBrightness
        w?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        w?.attributes = w?.attributes?.apply { screenBrightness = 0.01f }
        ctl?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ctl?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            w?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            w?.attributes = w?.attributes?.apply { screenBrightness = oldBrightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
            ctl?.show(WindowInsetsCompat.Type.systemBars())
        }
    }
    BackHandler(onBack = onExit)

    // transfer speed from the byte counters
    var speed by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        var lastIn = NasState.status.value.bytesIn; var lastOut = NasState.status.value.bytesOut
        while (true) {
            delay(1000)
            val s = NasState.status.value
            val up = s.bytesIn - lastIn; val down = s.bytesOut - lastOut
            lastIn = s.bytesIn; lastOut = s.bytesOut
            speed = if (up + down > 0) "↓ ${humanBytes(down)}/s  ↑ ${humanBytes(up)}/s" else ""
        }
    }
    // move the text around (no burn-in)
    var pos by remember { mutableStateOf(0.5f to 0.5f) }
    LaunchedEffect(Unit) { while (true) { delay(60_000); pos = Random.nextFloat() * 0.7f + 0.15f to Random.nextFloat() * 0.8f + 0.1f } }
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(armed) { if (armed) { delay(3000); armed = false } }

    val now = System.currentTimeMillis()
    val devices = st.clients.count { now - it.value < 120_000 }
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Color.Black)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { if (armed) onExit() else armed = true },
    ) {
        val x = maxWidth * pos.first - 120.dp
        val y = maxHeight * pos.second - 30.dp
        Text(
            buildString {
                append(if (st.running) "Phone NAS · full speed" else "NAS is off")
                if (devices > 0) append("\n$devices device${if (devices == 1) "" else "s"} connected")
                if (speed.isNotEmpty()) append("\n$speed")
                if (armed) append("\n\nTap again to leave")
            },
            color = Color.White.copy(alpha = if (armed) 0.8f else 0.28f),
            fontSize = 13.sp, textAlign = TextAlign.Center,
            modifier = Modifier.width(240.dp).offset(x = x.coerceAtLeast(0.dp), y = y.coerceAtLeast(0.dp)),
        )
    }
}
