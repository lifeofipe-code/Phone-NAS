package app.phonenas.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.phonenas.connect.Album
import app.phonenas.connect.NasClient

/** Albums found by the last scan, per NAS - reopening the gallery is instant (then refreshes). */
private object AlbumCache {
    val map = HashMap<String, List<Album>>()
}

private enum class AlbumSort(val label: String) { RECENT("Recent"), NAME("Name"), SIZE("Most items") }

/**
 * Gallery mode: every folder on the NAS that holds photos or videos, shown as an album with its newest
 * picture as the cover. Tapping an album opens that folder as a photo grid.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryScreen(client: NasClient, onClose: () -> Unit, onOpen: (Album) -> Unit) {
    val ctx = LocalContext.current
    val loader = remember(client) { Images.loader(ctx, client) }
    var albums by remember { mutableStateOf(AlbumCache.map[client.info.id]) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var sort by remember { mutableStateOf(AlbumSort.RECENT) }
    var sortMenu by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf<String?>(null) }
    BackHandler(onBack = onClose)
    LaunchedEffect(refresh) {
        loading = true; error = null
        try {
            albums = client.albums("/", refresh = refresh > 0).also { AlbumCache.map[client.info.id] = it }
        } catch (e: Exception) {
            error = e.message ?: "Couldn't scan the NAS"
        }
        loading = false
    }
    val shown = remember(albums, sort, query) {
        val q = query?.trim()?.lowercase().orEmpty()
        albums.orEmpty().filter { q.isEmpty() || it.name.lowercase().contains(q) || it.path.lowercase().contains(q) }.let { l ->
            when (sort) {
                AlbumSort.RECENT -> l.sortedByDescending { it.mtime }
                AlbumSort.NAME -> l.sortedWith { a, b -> NaturalOrder.compare(a.name, b.name) }
                AlbumSort.SIZE -> l.sortedByDescending { it.count }
            }
        }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Gallery")
                        Text(
                            albums?.let { a -> "${a.size} albums · ${a.sumOf { it.count }} photos & videos" } ?: "Looking for photos…",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to files") } },
                actions = {
                    IconButton(onClick = { query = if (query == null) "" else null }) { Icon(Icons.Filled.Search, "Search albums") }
                    Box {
                        IconButton(onClick = { sortMenu = true }) { Icon(Icons.Filled.SwapVert, "Sort albums") }
                        DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                            AlbumSort.entries.forEach { s ->
                                DropdownMenuItem(
                                    text = { Text(s.label) },
                                    leadingIcon = { if (s == sort) Icon(Icons.Filled.Check, null) },
                                    onClick = { sort = s; sortMenu = false },
                                )
                            }
                        }
                    }
                    IconButton(enabled = !loading, onClick = { refresh++ }) { Icon(Icons.Filled.Refresh, "Rescan") }
                },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            query?.let { q ->
                OutlinedTextField(
                    q, { query = it }, singleLine = true, placeholder = { Text("Search albums") },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
            error?.let { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
            if (albums != null && shown.isEmpty() && !loading) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(if (query.isNullOrEmpty()) "No photos or videos on this NAS yet" else "No albums match",
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else if (albums == null && loading) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(12.dp))
                        Text("Looking through every folder for photos and videos…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            } else LazyVerticalGrid(
                columns = GridCells.Adaptive(160.dp),
                contentPadding = PaddingValues(10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(shown, key = { it.path }) { a ->
                    Column(Modifier.clip(RoundedCornerShape(14.dp)).clickable { onOpen(a) }) {
                        Box(
                            Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(14.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                        ) {
                            val coverPath = if (a.path == "/") "/${a.cover.name}" else "${a.path}/${a.cover.name}"
                            coil.compose.AsyncImage(
                                model = Images.thumb(ctx, client, coverPath, a.cover), imageLoader = loader,
                                contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
                            )
                            if (a.videos > 0) Row(
                                Modifier.align(Alignment.BottomEnd).padding(6.dp)
                                    .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(8.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Filled.PlayArrow, null, tint = Color.White, modifier = Modifier.size(14.dp))
                                Text("${a.videos}", color = Color.White, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        Text(a.name, Modifier.padding(start = 4.dp, top = 6.dp), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${a.count} · " + a.path.trimStart('/').substringBeforeLast('/', "").replace("/", " › ").ifEmpty { "Home" },
                            Modifier.padding(start = 4.dp), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
