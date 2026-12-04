package app.phonenas.ui

import android.content.Context
import android.os.Build
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import coil.ImageLoader
import kotlinx.coroutines.launch
import coil.compose.SubcomposeAsyncImage
import coil.decode.GifDecoder
import coil.decode.ImageDecoderDecoder
import coil.disk.DiskCache
import coil.memory.MemoryCache
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.size.Size
import app.phonenas.connect.NasClient
import app.phonenas.connect.RemoteEntry
import java.text.DateFormat
import java.util.Date

/** One image loader per connection: it uses that route's HTTP client (hotspot/relay) and caches on disk. */
object Images {
    private var forClient: NasClient? = null
    private var loader: ImageLoader? = null

    @Synchronized
    fun loader(ctx: Context, client: NasClient): ImageLoader {
        if (forClient === client && loader != null) return loader!!
        val app = ctx.applicationContext
        loader = ImageLoader.Builder(app)
            .okHttpClient(client.httpClient())
            .components {
                if (Build.VERSION.SDK_INT >= 28) add(ImageDecoderDecoder.Factory()) else add(GifDecoder.Factory())
                add(coil.decode.SvgDecoder.Factory())
            }
            .memoryCache { MemoryCache.Builder(app).maxSizePercent(0.25).build() }
            .diskCache { DiskCache.Builder().directory(app.cacheDir.resolve("nas_images")).maxSizeBytes(300L * 1024 * 1024).build() }
            .respectCacheHeaders(false)
            .crossfade(true)
            .build()
        forClient = client
        return loader!!
    }

    /** Cache key that doesn't depend on the route (Wi-Fi/hotspot/internet URLs differ). */
    private fun key(client: NasClient, path: String, e: RemoteEntry, kind: String) = "${client.info.id}|$kind|$path|${e.size}|${e.mtime}"

    fun thumb(ctx: Context, client: NasClient, path: String, e: RemoteEntry): ImageRequest =
        ImageRequest.Builder(ctx)
            .data(client.thumbUrl(path, 256))
            .addHeader("Authorization", "Bearer ${client.info.token}")
            .memoryCacheKey(key(client, path, e, "t"))
            .diskCacheKey(key(client, path, e, "t"))
            .diskCachePolicy(CachePolicy.ENABLED)
            .build()

    /** Camera RAW files Android can't decode: show the full-size JPEG preview stored inside them. */
    private fun isRaw(e: RemoteEntry) = e.mime.startsWith("image/x-") && e.mime != "image/x-icon" && e.mime != "image/x-adobe-dng"

    fun full(ctx: Context, client: NasClient, path: String, e: RemoteEntry): ImageRequest =
        ImageRequest.Builder(ctx)
            .data(if (isRaw(e)) client.thumbUrl(path, 4096) else client.fileUrl(path))
            .addHeader("Authorization", "Bearer ${client.info.token}")
            .memoryCacheKey(key(client, path, e, "f"))
            .diskCacheKey(key(client, path, e, "f"))
            // Big enough to zoom into, small enough not to run out of memory on 50 MP photos.
            .size(if (e.mime == "image/gif") Size.ORIGINAL else Size(3072, 3072))
            .build()
}

/**
 * Second chance when the viewer's direct load fails: fetch the whole file with the same download path the
 * Transfers use (retries + connection healing), keep it in the cache, and let Coil decode the local copy.
 */
suspend fun Images.localCopy(ctx: Context, client: NasClient, path: String, e: RemoteEntry): java.io.File {
    val dir = ctx.cacheDir.resolve("nas_view").apply { mkdirs() }
    val ext = e.name.substringAfterLast('.', "img").take(8)
    val f = dir.resolve("${(client.info.id + path + e.size + e.mtime).hashCode().toUInt()}.$ext")
    if (f.isFile && f.length() == e.size) return f
    // keep the cache small: drop the oldest copies above ~200 MB
    dir.listFiles()?.sortedBy { it.lastModified() }?.let { all ->
        var total = all.sumOf { it.length() }
        for (old in all) { if (total < 200L * 1024 * 1024) break; total -= old.length(); old.delete() }
    }
    val tmp = dir.resolve(f.name + ".part")
    var last: Exception? = null
    for (attempt in 1..3) {
        try {
            tmp.outputStream().use { out -> client.download(path, out) { _, _ -> } }
            if (!tmp.renameTo(f)) tmp.copyTo(f, true).also { tmp.delete() }
            return f
        } catch (ex: Exception) {
            last = ex
            kotlinx.coroutines.delay(800L * attempt)
            try { client.heal() } catch (_: Exception) {}
        }
    }
    tmp.delete()
    throw last ?: java.io.IOException("Download failed")
}

fun isImage(e: RemoteEntry) = !e.dir && e.mime.startsWith("image/")

/**
 * Full-screen photo viewer: swipe between the folder's pictures, pinch / double-tap to zoom, GIFs animate.
 */
@OptIn(ExperimentalFoundationApi::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun PhotoViewer(
    client: NasClient,
    photos: List<Pair<String, RemoteEntry>>,
    startIndex: Int,
    onClose: () -> Unit,
    onDownload: (RemoteEntry) -> Unit,
    onDelete: (String, RemoteEntry) -> Unit,
    onOpenWith: (RemoteEntry) -> Unit = {},
) {
    val ctx = LocalContext.current
    val activity = ctx as? android.app.Activity
    val loader = remember(client) { Images.loader(ctx, client) }
    val pager = rememberPagerState(initialPage = startIndex.coerceIn(0, (photos.size - 1).coerceAtLeast(0))) { photos.size }
    var chrome by remember { mutableStateOf(true) }
    var zoomed by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    val ctl = remember { activity?.window?.let { WindowCompat.getInsetsController(it, it.decorView) } }
    // Controls visible = system bars visible too (so Home/Back never sit on top of our buttons).
    LaunchedEffect(chrome) {
        ctl?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (chrome) ctl?.show(WindowInsetsCompat.Type.systemBars()) else ctl?.hide(WindowInsetsCompat.Type.systemBars())
    }
    DisposableEffect(Unit) {
        val w = activity?.window
        w?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            ctl?.show(WindowInsetsCompat.Type.systemBars())
            w?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    BackHandler(onBack = onClose)
    if (photos.isEmpty()) { LaunchedEffect(Unit) { onClose() }; return }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(
            state = pager,
            userScrollEnabled = !zoomed,
            beyondViewportPageCount = 1, // preload the next and previous photo
            modifier = Modifier.fillMaxSize(),
            key = { photos[it].first },
        ) { page ->
            val (p, e) = photos[page]
            ZoomableImage(
                request = remember(p, e) { Images.full(ctx, client, p, e) },
                fallback = { Images.localCopy(ctx, client, p, e) },
                bigGif = e.mime == "image/gif",
                thumb = Images.thumb(ctx, client, p, e),
                loader = loader,
                isCurrent = page == pager.currentPage,
                onZoomChanged = { if (page == pager.currentPage) zoomed = it },
                onTap = { chrome = !chrome },
                onOpenWith = { onOpenWith(e) },
            )
        }

        val (curPath, cur) = photos[pager.currentPage.coerceIn(0, photos.size - 1)]
        AnimatedVisibility(chrome, enter = fadeIn(), exit = fadeOut()) {
            Box(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.45f))
                        .windowInsetsPadding(WindowInsets.statusBarsIgnoringVisibility).windowInsetsPadding(WindowInsets.displayCutout).padding(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Close", tint = Color.White) }
                    Column(Modifier.weight(1f)) {
                        Text(cur.name, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${pager.currentPage + 1} of ${photos.size}", color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodySmall)
                    }
                }
                Row(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.45f))
                        .windowInsetsPadding(WindowInsets.navigationBarsIgnoringVisibility).padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    ViewerAction(Icons.Filled.Info, "Info") { info = true }
                    ViewerAction(Icons.Filled.Download, "Download") { onDownload(cur) }
                    ViewerAction(Icons.Filled.DeleteOutline, "Delete") { confirmDelete = true }
                }
            }
        }

        if (info) AlertDialog(
            onDismissRequest = { info = false },
            title = { Text(cur.name) },
            text = {
                Text(
                    "Size: ${humanBytes(cur.size)}\nType: ${cur.mime}\n" +
                        "Modified: ${DateFormat.getDateTimeInstance().format(Date(cur.mtime))}\nFolder: ${curPath.substringBeforeLast('/').ifEmpty { "/" }}",
                )
            },
            confirmButton = { TextButton(onClick = { info = false }) { Text("OK") } },
        )
        if (confirmDelete) AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete ${cur.name}?") },
            text = { Text("The photo will be deleted from the NAS.") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; onDelete(curPath, cur) }) { Text("Delete", color = Bad) } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ViewerAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    TextButton(onClick = onClick) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, null, tint = Color.White)
            Text(label, color = Color.White, style = MaterialTheme.typography.labelSmall)
        }
    }
}

/** Pinch and double-tap zoom; shows the small thumbnail instantly while the full photo loads. */
@Composable
private fun ZoomableImage(
    request: ImageRequest,
    fallback: suspend () -> java.io.File,
    bigGif: Boolean,
    thumb: ImageRequest,
    loader: ImageLoader,
    isCurrent: Boolean,
    onZoomChanged: (Boolean) -> Unit,
    onTap: () -> Unit,
    onOpenWith: () -> Unit,
) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    LaunchedEffect(isCurrent) { if (!isCurrent) { scale = 1f; offset = Offset.Zero } }
    fun setScale(s: Float) {
        scale = s.coerceIn(1f, 6f)
        if (scale == 1f) offset = Offset.Zero
        onZoomChanged(scale > 1.01f)
    }
    val ctx = LocalContext.current
    // null = direct load from the NAS; a File = fallback copy; failure text once both failed
    var model by remember(request) { mutableStateOf<Any>(request) }
    var tries by remember(request) { mutableIntStateOf(0) }
    var failure by remember(request) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun failed(t: Throwable) {
        android.util.Log.w("NasImage", "load failed (${if (model is java.io.File) "local copy" else "direct"})", t)
        if (model !is java.io.File && tries == 0) {
            tries = 1
            scope.launch {
                try {
                    val f = fallback()
                    model = ImageRequest.Builder(ctx).data(f)
                        .size(if (bigGif) Size.ORIGINAL else Size(3072, 3072))
                        .memoryCachePolicy(CachePolicy.DISABLED).diskCachePolicy(CachePolicy.DISABLED).build()
                    tries = 2
                } catch (ex: Exception) {
                    android.util.Log.w("NasImage", "fallback download failed", ex)
                    failure = "Couldn't get the picture from the NAS: ${ex.message ?: ex.javaClass.simpleName}"
                }
            }
        } else {
            failure = if (t is OutOfMemoryError) "The picture is too big to show"
            else "The file arrived, but this phone can't read it as a picture - it may be damaged, or a format Android doesn't support (e.g. TIFF)."
        }
    }
    Box(
        Modifier.fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = { if (scale > 1.01f) setScale(1f) else setScale(2.5f) },
                )
            }
            .pointerInput(Unit) {
                // Two fingers = zoom; one finger pans only when zoomed in. Otherwise the swipe is left
                // unconsumed so the pager moves to the next/previous photo.
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.count { it.pressed }
                        if (pressed >= 2 || scale > 1.01f) {
                            val zoom = event.calculateZoom()
                            val pan = event.calculatePan()
                            if (zoom != 1f) setScale(scale * zoom)
                            if (scale > 1f) offset += pan
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        SubcomposeAsyncImage(
            model = model,
            imageLoader = loader,
            onError = { failed(it.result.throwable) },
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize().graphicsLayer {
                scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y
            },
            loading = {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    coil.compose.AsyncImage(model = thumb, imageLoader = loader, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                    CircularProgressIndicator(color = Color.White)
                }
            },
            error = {
                if (failure == null) {
                    // retrying through the download path: keep showing the preview
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        coil.compose.AsyncImage(model = thumb, imageLoader = loader, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                        CircularProgressIndicator(color = Color.White)
                    }
                } else Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Filled.BrokenImage, null, tint = Color.White.copy(alpha = 0.6f), modifier = Modifier.size(48.dp))
                    Text("Can't show this picture", color = Color.White.copy(alpha = 0.7f))
                    Text(failure ?: "", color = Color.White.copy(alpha = 0.5f), style = MaterialTheme.typography.bodySmall,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(horizontal = 24.dp))
                    TextButton(onClick = { failure = null; tries = 0; model = request }) { Text("Try again", color = Color.White) }
                    OutlinedButton(onClick = onOpenWith, modifier = Modifier.padding(top = 12.dp)) { Text("Open in another app", color = Color.White) }
                }
            },
        )
    }
}

// ---------------------------------------------------------------- sorting & filtering

enum class SortBy(val label: String) { NAME("Name"), DATE("Date"), SIZE("Size"), TYPE("Type") }
enum class TypeFilter(val label: String) { ALL("All"), MEDIA("Photos & videos"), PHOTOS("Photos"), VIDEOS("Videos"), MUSIC("Music"), DOCS("Documents") }

fun matches(e: RemoteEntry, f: TypeFilter): Boolean = when (f) {
    TypeFilter.ALL -> true
    TypeFilter.MEDIA -> e.mime.startsWith("image/") || e.mime.startsWith("video/")
    TypeFilter.PHOTOS -> e.mime.startsWith("image/")
    TypeFilter.VIDEOS -> e.mime.startsWith("video/")
    TypeFilter.MUSIC -> e.mime.startsWith("audio/")
    TypeFilter.DOCS -> !e.dir && !e.mime.startsWith("image/") && !e.mime.startsWith("video/") && !e.mime.startsWith("audio/")
}

/** "IMG_2" before "IMG_10": compare digit runs as numbers. */
val NaturalOrder = Comparator<String> { a, b ->
    var i = 0; var j = 0
    while (i < a.length && j < b.length) {
        val ca = a[i]; val cb = b[j]
        if (ca.isDigit() && cb.isDigit()) {
            var ie = i; while (ie < a.length && a[ie].isDigit()) ie++
            var je = j; while (je < b.length && b[je].isDigit()) je++
            val na = a.substring(i, ie).trimStart('0'); val nb = b.substring(j, je).trimStart('0')
            if (na.length != nb.length) return@Comparator na.length - nb.length
            val c = na.compareTo(nb); if (c != 0) return@Comparator c
            i = ie; j = je
        } else {
            val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
            if (c != 0) return@Comparator c
            i++; j++
        }
    }
    (a.length - i) - (b.length - j)
}

/** Folders first, then the chosen order. */
fun sortEntries(list: List<RemoteEntry>, by: SortBy, descending: Boolean): List<RemoteEntry> {
    val cmp: Comparator<RemoteEntry> = when (by) {
        SortBy.NAME -> Comparator { x, y -> NaturalOrder.compare(x.name, y.name) }
        SortBy.DATE -> compareBy<RemoteEntry> { it.mtime }.thenComparator { x, y -> NaturalOrder.compare(x.name, y.name) }
        SortBy.SIZE -> compareBy<RemoteEntry> { it.size }.thenComparator { x, y -> NaturalOrder.compare(x.name, y.name) }
        SortBy.TYPE -> compareBy<RemoteEntry> { it.name.substringAfterLast('.', "").lowercase() }.thenComparator { x, y -> NaturalOrder.compare(x.name, y.name) }
    }
    val ordered = if (descending) cmp.reversed() else cmp
    return list.sortedWith(compareBy<RemoteEntry> { !it.dir }.then(ordered))
}
