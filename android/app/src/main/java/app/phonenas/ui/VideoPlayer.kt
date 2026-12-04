package app.phonenas.ui

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.util.Rational
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import app.phonenas.connect.NasClient
import app.phonenas.connect.RemoteEntry
import kotlinx.coroutines.delay
import kotlin.math.abs

/** Resize modes, like MX Player's aspect button. */
private enum class Fit(val label: String, val mode: Int) {
    FIT("Fit", AspectRatioFrameLayout.RESIZE_MODE_FIT),
    CROP("Crop / fill", AspectRatioFrameLayout.RESIZE_MODE_ZOOM),
    STRETCH("Stretch", AspectRatioFrameLayout.RESIZE_MODE_FILL),
}

private fun fmt(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/** Remembers where each video was left, like MX Player's "resume". */
private object Resume {
    private fun p(ctx: Context) = ctx.getSharedPreferences("resume", Context.MODE_PRIVATE)
    fun get(ctx: Context, key: String) = p(ctx).getLong(key, 0L)
    fun put(ctx: Context, key: String, pos: Long, dur: Long) {
        // Finished (or barely started) videos start from the beginning next time.
        if (dur > 0 && (pos < 5_000 || pos > dur - 10_000)) p(ctx).edit().remove(key).apply()
        else p(ctx).edit().putLong(key, pos).apply()
    }
}

/**
 * Full-featured player for NAS videos and music: gestures (seek, brightness, volume, double-tap skip,
 * pinch zoom), subtitles (embedded + .srt/.vtt/.ass next to the video), audio tracks, speed, aspect
 * ratio, lock, rotation, loop, sleep timer, resume and picture-in-picture. Plays the folder as a playlist.
 */
@OptIn(UnstableApi::class)
@kotlin.OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun VideoPlayer(
    client: NasClient,
    playlist: List<Pair<String, RemoteEntry>>,
    startIndex: Int,
    subtitles: List<Pair<String, RemoteEntry>> = emptyList(),
    onClose: () -> Unit,
) {
    val ctx = LocalContext.current
    val activity = ctx as? Activity
    val audio = remember { ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    var index by remember { mutableIntStateOf(startIndex) }
    var error by remember { mutableStateOf<String?>(null) }
    var controls by remember { mutableStateOf(true) }
    var locked by remember { mutableStateOf(false) }
    var fit by remember { mutableStateOf(Fit.FIT) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var speed by remember { mutableFloatStateOf(1f) }
    var repeat by remember { mutableIntStateOf(Player.REPEAT_MODE_OFF) }
    var playing by remember { mutableStateOf(true) }
    var position by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    var buffered by remember { mutableLongStateOf(0L) }
    var buffering by remember { mutableStateOf(true) }
    var gestureHint by remember { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf<String?>(null) }
    var sleepAt by remember { mutableLongStateOf(0L) }
    var resumedFrom by remember { mutableLongStateOf(0L) }
    var inPip by remember { mutableStateOf(false) }
    var tracks by remember { mutableStateOf(Tracks.EMPTY) }
    var subSize by remember { mutableFloatStateOf(1f) }
    var playerView by remember { mutableStateOf<PlayerView?>(null) }
    var precise by remember { mutableStateOf(ctx.getSharedPreferences("resume", Context.MODE_PRIVATE).getBoolean("preciseSeek", false)) }
    var lastScrub by remember { mutableLongStateOf(0L) }

    val title = playlist.getOrNull(index)?.second?.name ?: ""
    fun resumeKey(i: Int) = "${client.info.id}|${playlist.getOrNull(i)?.first}"

    // Subtitle files in the same folder whose name starts like the video's ("film.srt", "film.en.srt").
    fun subsFor(videoName: String): List<MediaItem.SubtitleConfiguration> {
        val base = videoName.substringBeforeLast('.').lowercase()
        return subtitles.filter { (_, e) -> e.name.lowercase().startsWith(base) }.map { (p, e) ->
            val ext = e.name.substringAfterLast('.').lowercase()
            val lang = e.name.removeSuffix(".$ext").substring(base.length).trim('.', '_', '-', ' ').ifEmpty { null }
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(client.fileUrl(p)))
                .setMimeType(when (ext) { "vtt" -> MimeTypes.TEXT_VTT; "ass", "ssa" -> MimeTypes.TEXT_SSA; else -> MimeTypes.APPLICATION_SUBRIP })
                .setLanguage(lang).setLabel(lang?.uppercase() ?: e.name)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
        }
    }

    val player = remember {
        val source = OkHttpDataSource.Factory(client.httpClient())
            .setDefaultRequestProperties(mapOf("Authorization" to "Bearer ${client.info.token}"))
        // Resume ~0.7 s after a seek (keeps buffering up to 90 s in the background).
        val load = DefaultLoadControl.Builder().setBufferDurationsMs(15_000, 90_000, 700, 1_200).build()
        ExoPlayer.Builder(ctx, DefaultRenderersFactory(ctx).setEnableDecoderFallback(true))
            .setMediaSourceFactory(DefaultMediaSourceFactory(source))
            .setLoadControl(load)
            .setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(10_000)
            .setHandleAudioBecomingNoisy(true) // pause when headphones are unplugged
            .build().apply {
                setMediaItems(
                    playlist.map { (p, e) ->
                        MediaItem.Builder().setUri(client.fileUrl(p)).setMimeType(e.mime.ifEmpty { null })
                            .setSubtitleConfigurations(subsFor(e.name)).build()
                    },
                    startIndex, Resume.get(ctx, resumeKey(startIndex)).also { resumedFrom = it },
                )
                // Fast seek (like MX Player's default): jump to the nearest keyframe, so the picture appears instantly.
                setSeekParameters(if (precise) androidx.media3.exoplayer.SeekParameters.EXACT else androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC)
                prepare()
                playWhenReady = true
            }
    }
    /** While scrubbing, show frames under the finger (throttled so the network isn't flooded). */
    fun scrubTo(ms: Long) {
        val now = System.currentTimeMillis()
        if (now - lastScrub < 180) return
        lastScrub = now
        player.setSeekParameters(androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC)
        player.seekTo(ms)
    }
    fun seekFinal(ms: Long) {
        player.setSeekParameters(if (precise) androidx.media3.exoplayer.SeekParameters.EXACT else androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC)
        player.seekTo(ms)
    }

    DisposableEffect(player) {
        val l = object : Player.Listener {
            override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                Resume.put(ctx, resumeKey(index), position, duration)
                index = player.currentMediaItemIndex
                error = null; zoom = 1f
                val saved = Resume.get(ctx, resumeKey(index))
                if (saved > 0 && reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) { player.seekTo(saved); resumedFrom = saved }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying }
            override fun onPlaybackStateChanged(state: Int) { buffering = state == Player.STATE_BUFFERING }
            override fun onTracksChanged(t: Tracks) { tracks = t }
            override fun onPlayerError(e: PlaybackException) {
                error = when (e.errorCode) {
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "Lost the connection to the NAS."
                    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "The NAS refused the video (sign in again?)."
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> "This phone can't decode this video. Try MX Player or VLC (⋮ → Play with)."
                    else -> e.message ?: "Playback failed"
                }
            }
        }
        player.addListener(l)
        onDispose { player.removeListener(l) }
    }

    // Position ticker, auto-hiding controls, periodic resume save, sleep timer.
    LaunchedEffect(player) {
        var n = 0
        while (true) {
            position = player.currentPosition; duration = player.duration.coerceAtLeast(0); buffered = player.bufferedPosition
            if (++n % 20 == 0) Resume.put(ctx, resumeKey(index), position, duration)
            if (sleepAt > 0 && System.currentTimeMillis() >= sleepAt) { player.pause(); sleepAt = 0; gestureHint = "Sleep timer: paused" }
            delay(250)
        }
    }
    LaunchedEffect(controls, playing, menu) {
        if (controls && playing && menu == null) { delay(3500); controls = false }
    }
    LaunchedEffect(gestureHint) { if (gestureHint != null) { delay(900); gestureHint = null } }
    LaunchedEffect(resumedFrom) { if (resumedFrom > 0) { delay(4000); resumedFrom = 0 } }

    // Full screen, keep screen on, restore brightness/orientation afterwards.
    val insets = remember { activity?.window?.let { WindowCompat.getInsetsController(it, it.decorView) } }
    LaunchedEffect(controls, inPip) {
        insets?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insets?.hide(WindowInsetsCompat.Type.systemBars())
    }
    DisposableEffect(Unit) {
        val w = activity?.window
        w?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val oldBrightness = w?.attributes?.screenBrightness
        val oldOrientation = activity?.requestedOrientation
        onDispose {
            Resume.put(ctx, resumeKey(index), player.currentPosition, player.duration)
            player.release()
            insets?.show(WindowInsetsCompat.Type.systemBars())
            w?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            w?.attributes = w?.attributes?.apply { screenBrightness = oldBrightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
            oldOrientation?.let { activity.requestedOrientation = it }
        }
    }
    // Picture-in-picture when leaving the app while playing, like MX Player's background play.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        inPip = activity?.isInPictureInPictureMode == true
        if (!inPip) Resume.put(ctx, resumeKey(index), player.currentPosition, player.duration)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { inPip = false }
    fun enterPip() {
        if (Build.VERSION.SDK_INT < 26 || activity == null) return
        val ratio = player.videoSize.let { if (it.width > 0 && it.height > 0) Rational(it.width, it.height) else Rational(16, 9) }
        val safe = Rational(ratio.numerator.coerceAtMost(ratio.denominator * 239 / 100), ratio.denominator)
        try { activity.enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(safe).build()); inPip = true; controls = false } catch (_: Exception) {}
    }
    BackHandler { if (locked) gestureHint = "Locked - tap the lock to unlock" else onClose() }

    fun setBrightness(delta: Float): Float {
        val w = activity?.window ?: return 0f
        val cur = w.attributes.screenBrightness.let { if (it < 0) 0.5f else it }
        val v = (cur + delta).coerceIn(0.01f, 1f)
        w.attributes = w.attributes.apply { screenBrightness = v }
        return v
    }

    val maxVol = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize().graphicsLayer { scaleX = zoom; scaleY = zoom },
            factory = { c ->
                PlayerView(c).apply {
                    this.player = player
                    useController = false
                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                    keepScreenOn = true
                    playerView = this
                }
            },
            update = { v ->
                v.resizeMode = fit.mode
                v.subtitleView?.setFractionalTextSize(0.04f * subSize)
                v.subtitleView?.setStyle(CaptionStyleCompat(android.graphics.Color.WHITE, 0x66000000, android.graphics.Color.TRANSPARENT,
                    CaptionStyleCompat.EDGE_TYPE_OUTLINE, android.graphics.Color.BLACK, null))
            },
        )

        // ------------------------------------------------ gestures
        if (!inPip) Box(
            Modifier.fillMaxSize()
                .pointerInput(locked) {
                    detectTapGestures(
                        onTap = { controls = !controls },
                        onDoubleTap = { o ->
                            if (locked) return@detectTapGestures
                            when {
                                o.x < size.width / 3f -> { player.seekTo((player.currentPosition - 10_000).coerceAtLeast(0)); gestureHint = "⟲ 10 s" }
                                o.x > size.width * 2 / 3f -> { player.seekTo(player.currentPosition + 10_000); gestureHint = "10 s ⟳" }
                                else -> if (player.isPlaying) player.pause() else player.play()
                            }
                        },
                    )
                }
                .pointerInput(locked) {
                    if (locked) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var mode = 0 // 1 seek, 2 brightness, 3 volume, 4 zoom
                        var totalX = 0f; var totalY = 0f
                        val startPos = player.currentPosition
                        var seekTarget = startPos
                        val leftSide = down.position.x < size.width / 2
                        var vol = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
                        do {
                            val ev = awaitPointerEvent()
                            val pressed = ev.changes.filter { it.pressed }
                            if (pressed.size >= 2) {
                                mode = 4
                                zoom = (zoom * ev.calculateZoom()).coerceIn(1f, 4f)
                                gestureHint = "Zoom ${"%.1f".format(zoom)}×"
                                ev.changes.forEach { it.consume() }
                                continue
                            }
                            val ch = pressed.firstOrNull() ?: break
                            val d = ch.positionChange()
                            totalX += d.x; totalY += d.y
                            if (mode == 0 && (abs(totalX) > 24 || abs(totalY) > 24)) {
                                mode = if (abs(totalX) > abs(totalY)) 1 else if (leftSide) 2 else 3
                            }
                            when (mode) {
                                1 -> { // swipe across the screen = 90 seconds
                                    val dur = player.duration.coerceAtLeast(1)
                                    seekTarget = (startPos + (totalX / size.width * 90_000).toLong()).coerceIn(0, (dur - 1_500).coerceAtLeast(0)) // don't fall into the next video
                                    val diff = (seekTarget - startPos) / 1000
                                    gestureHint = "${if (diff >= 0) "+" else "-"}${fmt(abs(diff) * 1000)}  [${fmt(seekTarget)}]"
                                    scrubTo(seekTarget)
                                    ch.consume()
                                }
                                2 -> { val b = setBrightness(-d.y / size.height); gestureHint = "☀ ${(b * 100).toInt()}%"; ch.consume() }
                                3 -> {
                                    vol = (vol - d.y / size.height * maxVol * 1.5f).coerceIn(0f, maxVol.toFloat())
                                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, vol.toInt(), 0)
                                    gestureHint = "🔊 ${(vol / maxVol * 100).toInt()}%"; ch.consume()
                                }
                            }
                        } while (ev.changes.any { it.pressed })
                        if (mode == 1) seekFinal(seekTarget)
                    }
                },
        )

        // ------------------------------------------------ centre indicators
        if (buffering && error == null) CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
        gestureHint?.let {
            Text(it, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(12.dp)).padding(horizontal = 18.dp, vertical = 10.dp))
        }
        if (resumedFrom > 0) Row(
            Modifier.align(Alignment.BottomCenter).padding(bottom = 120.dp).background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(20.dp)).padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Resumed from ${fmt(resumedFrom)}", color = Color.White)
            TextButton(onClick = { player.seekTo(0); resumedFrom = 0 }) { Text("Start over") }
        }

        // ------------------------------------------------ controls
        if (locked && controls && !inPip) {
            IconButton(
                onClick = { locked = false },
                modifier = Modifier.align(Alignment.CenterStart).padding(24.dp).background(Color.Black.copy(alpha = 0.5f), CircleShape),
            ) { Icon(Icons.Filled.Lock, "Unlock", tint = Color.White) }
        }
        AnimatedVisibility(controls && !locked && !inPip, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize()) {
                // top
                Row(
                    Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.5f))
                        .windowInsetsPadding(WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)).padding(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White) }
                    Column(Modifier.weight(1f)) {
                        Text(title, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (playlist.size > 1) Text("${index + 1} / ${playlist.size}", color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
                    }
                    TopIcon(Icons.Filled.ClosedCaption, "Subtitles") { menu = "subs" }
                    TopIcon(Icons.Filled.Audiotrack, "Audio track") { menu = "audio" }
                    TopIcon(Icons.Filled.Speed, "Speed") { menu = "speed" }
                    TopIcon(Icons.Filled.MoreVert, "More") { menu = "more" }
                }
                // centre
                Row(Modifier.align(Alignment.Center), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    RoundBtn(Icons.Filled.SkipPrevious, "Previous", 44) { player.seekToPreviousMediaItem() }
                    RoundBtn(Icons.Filled.Replay10, "Back 10 s", 48) { player.seekBack() }
                    RoundBtn(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (playing) "Pause" else "Play", 68) {
                        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                        if (player.isPlaying) player.pause() else player.play()
                    }
                    RoundBtn(Icons.Filled.Forward10, "Forward 10 s", 48) { player.seekForward() }
                    RoundBtn(Icons.Filled.SkipNext, "Next", 44) { player.seekToNextMediaItem() }
                }
                // bottom
                Column(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.5f))
                        .windowInsetsPadding(WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout).only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    var dragging by remember { mutableStateOf<Float?>(null) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(fmt(dragging?.let { (it * duration).toLong() } ?: position), color = Color.White, fontSize = 13.sp)
                        Slider(
                            value = dragging ?: if (duration > 0) position.toFloat() / duration else 0f,
                            onValueChange = { dragging = it; scrubTo((it * duration).toLong()) },
                            onValueChangeFinished = { dragging?.let { seekFinal((it * duration).toLong()) }; dragging = null },
                            modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                            colors = SliderDefaults.colors(inactiveTrackColor = Color.White.copy(alpha = 0.3f)),
                        )
                        Text(fmt(duration), color = Color.White, fontSize = 13.sp)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        BottomBtn(Icons.Filled.LockOpen, "Lock") { locked = true; controls = true }
                        BottomBtn(Icons.Filled.AspectRatio, fit.label) {
                            fit = Fit.entries[(fit.ordinal + 1) % Fit.entries.size]; zoom = 1f; gestureHint = fit.label
                        }
                        BottomBtn(Icons.Filled.ScreenRotation, "Rotate") {
                            activity?.requestedOrientation =
                                if (activity?.resources?.configuration?.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
                                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        }
                        BottomBtn(
                            when (repeat) { Player.REPEAT_MODE_ONE -> Icons.Filled.RepeatOne; else -> Icons.Filled.Repeat },
                            when (repeat) { Player.REPEAT_MODE_ONE -> "Loop one"; Player.REPEAT_MODE_ALL -> "Loop all"; else -> "No loop" },
                            active = repeat != Player.REPEAT_MODE_OFF,
                        ) {
                            repeat = when (repeat) { Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ONE; Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_ALL; else -> Player.REPEAT_MODE_OFF }
                            player.repeatMode = repeat
                        }
                        if (Build.VERSION.SDK_INT >= 26) BottomBtn(Icons.Filled.PictureInPictureAlt, "Pop-up") { enterPip() }
                    }
                }
            }
        }

        error?.let { msg ->
            Card(Modifier.align(Alignment.Center).padding(24.dp)) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(msg)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { error = null; player.prepare(); player.play() }) { Text("Retry") }
                        val (p, e) = playlist[index]
                        client.streamUrl(p)?.let { url ->
                            OutlinedButton(onClick = {
                                try { ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(url), e.mime).putExtra("title", e.name)) } catch (_: Exception) {}
                            }) { Text("Open in another app") }
                        }
                    }
                }
            }
        }
    }

    // ------------------------------------------------ menus
    when (menu) {
        "speed" -> OptionsDialog("Playback speed", listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f, 4f).map { "${it}×" to (it == speed) }, onDismiss = { menu = null }) { i ->
            speed = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f, 4f)[i]; player.setPlaybackSpeed(speed); menu = null
        }
        "subs", "audio" -> {
            val type = if (menu == "subs") C.TRACK_TYPE_TEXT else C.TRACK_TYPE_AUDIO
            val groups = tracks.groups.filter { it.type == type }
            val opts = ArrayList<Pair<String, Boolean>>()
            val off = type == C.TRACK_TYPE_TEXT
            val disabled = player.trackSelectionParameters.disabledTrackTypes.contains(type)
            if (off) opts.add("Off" to (disabled || groups.none { it.isSelected }))
            groups.forEach { g ->
                val f = g.getTrackFormat(0)
                val name = listOfNotNull(f.label, f.language?.uppercase(), f.sampleMimeType?.substringAfter('/')?.takeIf { type == C.TRACK_TYPE_AUDIO }).distinct().joinToString(" · ")
                opts.add(name.ifEmpty { "Track ${opts.size + if (off) 0 else 1}" } to (g.isSelected && !disabled))
            }
            OptionsDialog(
                if (menu == "subs") "Subtitles" else "Audio track",
                opts,
                footer = if (menu == "subs") ({
                    Column {
                        if (groups.isEmpty()) Text("No subtitles. Put a .srt / .vtt / .ass file with the same name next to the video on the NAS.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("Text size", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
                        Slider(subSize, { subSize = it }, valueRange = 0.6f..2f)
                    }
                }) else null,
                onDismiss = { menu = null },
            ) { i ->
                val b = player.trackSelectionParameters.buildUpon()
                if (off && i == 0) b.setTrackTypeDisabled(type, true)
                else {
                    val g = groups[if (off) i - 1 else i]
                    b.setTrackTypeDisabled(type, false).setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, 0))
                }
                player.trackSelectionParameters = b.build()
                menu = null
            }
        }
        "more" -> OptionsDialog(
            "More",
            listOf(
                "Aspect: ${fit.label}" to false,
                "Reset zoom" to false,
                "Precise seeking (slower, exact frame)" to precise,
                "Sleep timer" + (if (sleepAt > 0) " (${fmt(sleepAt - System.currentTimeMillis())} left)" else "") to (sleepAt > 0),
                "Play in pop-up window" to false,
                "Open in another app" to false,
            ),
            onDismiss = { menu = null },
        ) { i ->
            menu = null
            when (i) {
                0 -> { fit = Fit.entries[(fit.ordinal + 1) % Fit.entries.size]; gestureHint = fit.label }
                1 -> zoom = 1f
                2 -> {
                    precise = !precise
                    ctx.getSharedPreferences("resume", Context.MODE_PRIVATE).edit().putBoolean("preciseSeek", precise).apply()
                    player.setSeekParameters(if (precise) androidx.media3.exoplayer.SeekParameters.EXACT else androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC)
                    gestureHint = if (precise) "Precise seeking" else "Fast seeking"
                }
                3 -> menu = "sleep"
                4 -> enterPip()
                5 -> {
                    val (p, e) = playlist[index]
                    client.streamUrl(p)?.let { url ->
                        player.pause()
                        try { ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(url), e.mime).putExtra("title", e.name), "Play with")) } catch (_: Exception) {}
                    }
                }
            }
        }
        "sleep" -> OptionsDialog("Sleep timer", listOf("Off", "15 minutes", "30 minutes", "45 minutes", "1 hour", "2 hours").map { it to false }, onDismiss = { menu = null }) { i ->
            val mins = listOf(0, 15, 30, 45, 60, 120)[i]
            sleepAt = if (mins == 0) 0 else System.currentTimeMillis() + mins * 60_000L
            gestureHint = if (mins == 0) "Sleep timer off" else "Pausing in $mins min"
            menu = null
        }
    }
}

@Composable
private fun TopIcon(icon: ImageVector, desc: String, onClick: () -> Unit) =
    IconButton(onClick = onClick) { Icon(icon, desc, tint = Color.White) }

@Composable
private fun RoundBtn(icon: ImageVector, desc: String, size: Int, onClick: () -> Unit) {
    Box(
        Modifier.size(size.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, desc, tint = Color.White, modifier = Modifier.size((size * 0.6).dp)) }
}

@Composable
private fun BottomBtn(icon: ImageVector, label: String, active: Boolean = false, onClick: () -> Unit) {
    Column(
        Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, label, tint = if (active) MaterialTheme.colorScheme.primary else Color.White)
        Text(label, color = Color.White, fontSize = 11.sp, maxLines = 1)
    }
}

@Composable
private fun OptionsDialog(
    title: String,
    options: List<Pair<String, Boolean>>,
    footer: (@Composable () -> Unit)? = null,
    onDismiss: () -> Unit,
    onPick: (Int) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                options.forEachIndexed { i, (label, selected) ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { onPick(i) }.padding(vertical = 10.dp, horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected, { onPick(i) })
                        Spacer(Modifier.width(8.dp))
                        Text(label)
                    }
                }
                footer?.invoke()
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
