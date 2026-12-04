package app.phonenas.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import app.phonenas.MainActivity
import app.phonenas.R
import app.phonenas.connect.NasClient
import app.phonenas.connect.RemoteEntry
import app.phonenas.connect.SignInRequired
import app.phonenas.connect.StorageError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

enum class TransferState(val label: String) {
    QUEUED("Queued"), RUNNING("Transferring"), PAUSED("Paused"), WAITING("Waiting for connection…"),
    DONE("Done"), FAILED("Finished with errors"), CANCELLED("Cancelled"),
}

enum class FileState { PENDING, ACTIVE, DONE, FAILED, SKIPPED }

data class FileRow(val key: Int, val name: String, val size: Long, val done: Long, val state: FileState, val error: String?)

data class TransferItem(
    val id: Int,
    val upload: Boolean,
    val title: String,
    val move: Boolean,
    val detail: String,
    val done: Long,
    val total: Long,
    val bytesPerSec: Long,
    val state: TransferState,
    val error: String?,
    val files: List<FileRow>,
) {
    val active get() = state == TransferState.RUNNING || state == TransferState.QUEUED || state == TransferState.WAITING
}

private class Paused : IOException("Paused")
private class Skipped : IOException("Skipped")

private class Task(
    val key: Int,
    val name: String,
    val size: Long,
    val remotePath: String,
    val uri: Uri? = null,          // upload source
    val mime: String? = null,
    val localDir: String? = null,  // download destination (under Download/)
    val entry: RemoteEntry? = null,
) {
    @Volatile var state = FileState.PENDING
    @Volatile var done = 0L
    @Volatile var error: String? = null
    @Volatile var skip = false
    var mediaUri: Uri? = null      // download target, kept so a download can resume
}

private class TJob(val id: Int, val upload: Boolean, val title: String, val move: Boolean, @Volatile var client: NasClient) {
    val tasks = ArrayList<Task>()
    var prepare: (suspend (TJob) -> Unit)? = null
    /** Moved folders on this phone, deepest first: removed once they're empty after a move. */
    var emptiedDirs: List<DocumentFile> = emptyList()
    @Volatile var state = TransferState.QUEUED
    @Volatile var paused = false
    @Volatile var cancelled = false
    @Volatile var detail = ""
    @Volatile var error: String? = null
    var speedBytes = 0L
    var speedAt = System.currentTimeMillis()
    var bytesPerSec = 0L
    val total get() = tasks.sumOf { maxOf(it.size, 0) }
    val done get() = tasks.sumOf { if (it.state == FileState.DONE || it.state == FileState.SKIPPED) maxOf(it.size, 0) else it.done }
}

/**
 * The transfer queue: one transfer at a time, the rest wait. Uploads go up in 8 MB pieces and downloads resume
 * from the last byte, so pausing, Wi-Fi drops or the NAS restarting only cost the current piece. While the NAS
 * can't be reached a transfer waits ("Waiting for connection…") and continues by itself. Runs in a foreground
 * service so it keeps going with the screen off.
 */
object Transfers {
    private const val CHUNK = 8L * 1024 * 1024
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ids = AtomicInteger(1)
    private val keys = AtomicInteger(1)
    private val jobs = ArrayList<TJob>()
    private var worker: Job? = null
    private lateinit var app: Context
    private val _items = MutableStateFlow<List<TransferItem>>(emptyList())
    val items: StateFlow<List<TransferItem>> = _items.asStateFlow()

    /** Called when an upload finishes, so the open folder refreshes. */
    @Volatile var onChanged: (() -> Unit)? = null

    fun hasActive() = synchronized(jobs) { jobs.any { it.active() } }

    // ---------------- controls ----------------

    fun pause(id: Int) = find(id)?.let { j ->
        if (j.state == TransferState.QUEUED) j.state = TransferState.PAUSED
        j.paused = true; publish()
    }

    fun resume(id: Int) = find(id)?.let { j ->
        j.paused = false
        if (j.state == TransferState.PAUSED || j.state == TransferState.FAILED) {
            j.tasks.filter { it.state == FileState.FAILED }.forEach { it.state = FileState.PENDING; it.error = null }
            j.state = TransferState.QUEUED; j.error = null
        }
        publish(); kick()
    }

    fun cancel(id: Int) = find(id)?.let { j ->
        j.cancelled = true
        if (j.state == TransferState.QUEUED || j.state == TransferState.PAUSED) { j.state = TransferState.CANCELLED; cleanup(j) }
        publish()
    }

    /** Skip one file of a transfer (the rest continue). */
    fun cancelFile(id: Int, key: Int) = find(id)?.let { j ->
        j.tasks.firstOrNull { it.key == key }?.let { t ->
            if (t.state == FileState.PENDING) t.state = FileState.SKIPPED
            if (t.state == FileState.ACTIVE) t.skip = true
        }
        publish()
    }

    /**
     * Undo "cancel this file" (or retry a failed one): the file goes back into its transfer. A finished or
     * cancelled transfer is started again for just the files that still need doing.
     */
    fun restoreFile(id: Int, key: Int) = find(id)?.let { j ->
        synchronized(j) {
            val t = j.tasks.firstOrNull { it.key == key } ?: return@let
            if (t.state != FileState.SKIPPED && t.state != FileState.FAILED) return@let
            if (j.state == TransferState.CANCELLED) {
                // the rest of a cancelled transfer stays cancelled - only this file comes back
                j.tasks.filter { it.state == FileState.PENDING || it.state == FileState.ACTIVE }.forEach { it.state = FileState.SKIPPED }
                j.cancelled = false
            }
            t.state = FileState.PENDING; t.skip = false; t.error = null; t.done = 0
            if (j.state == TransferState.DONE || j.state == TransferState.FAILED || j.state == TransferState.CANCELLED) {
                j.state = TransferState.QUEUED; j.error = null; j.paused = false
            }
        }
        publish(); kick()
    }

    fun pauseAll() = synchronized(jobs) { jobs.filter { it.active() }.map { it.id } }.forEach { pause(it) }
    fun resumeAll() = synchronized(jobs) { jobs.filter { it.state == TransferState.PAUSED }.map { it.id } }.forEach { resume(it) }
    fun clearFinished() {
        synchronized(jobs) { jobs.removeAll { it.state == TransferState.DONE || it.state == TransferState.CANCELLED || it.state == TransferState.FAILED } }
        publish()
    }

    /** A new connection to the same NAS (reconnect / route switch): queued and waiting transfers use it. */
    fun useClient(c: NasClient) {
        synchronized(jobs) { jobs.filter { it.client.info.id == c.info.id }.forEach { it.client = c } }
    }

    private fun TJob.active() = state == TransferState.QUEUED || state == TransferState.RUNNING || state == TransferState.WAITING
    private fun find(id: Int) = synchronized(jobs) { jobs.firstOrNull { it.id == id } }

    // ---------------- enqueue ----------------

    private fun add(ctx: Context, j: TJob) {
        app = ctx.applicationContext
        synchronized(jobs) { jobs.add(j) }
        publish(); kick()
    }

    fun uploadFiles(ctx: Context, client: NasClient, dir: String, uris: List<Uri>, move: Boolean = false) {
        if (uris.isEmpty()) return
        val j = TJob(ids.getAndIncrement(), true, if (uris.size == 1) nameSize(ctx, uris[0]).first else "${uris.size} files", move, client)
        for (u in uris) {
            val (name, size) = nameSize(ctx, u)
            j.tasks.add(Task(keys.getAndIncrement(), name, size, join(dir, name), uri = u, mime = ctx.contentResolver.getType(u)))
        }
        add(ctx, j)
    }

    /** Upload a whole folder (and its sub-folders) picked with the system folder picker. */
    fun uploadFolder(ctx: Context, client: NasClient, dir: String, tree: Uri, move: Boolean = false) {
        val root = DocumentFile.fromTreeUri(ctx, tree) ?: return
        uploadItems(ctx, client, dir, listOf(root), move)
    }

    /**
     * Upload several folders and/or files in one transfer: each folder keeps its name and sub-folders on the
     * NAS, files go straight into [dir].
     */
    fun uploadItems(ctx: Context, client: NasClient, dir: String, items: List<DocumentFile>, move: Boolean = false) {
        if (items.isEmpty()) return
        val folders = items.count { it.isDirectory }
        val title = when {
            items.size == 1 -> (if (folders == 1) "Folder " else "") + (items[0].name ?: "Folder")
            folders == items.size -> "$folders folders"
            folders == 0 -> "${items.size} files"
            else -> "$folders folders, ${items.size - folders} files"
        }
        val j = TJob(ids.getAndIncrement(), true, title, move, client)
        j.prepare = { job ->
            job.detail = "Reading folders…"; publish()
            val dirs = ArrayList<String>()
            val docs = ArrayList<Pair<Int, DocumentFile>>()
            fun walk(d: DocumentFile, rel: String) {
                dirs.add(rel); docs.add(rel.count { it == '/' } to d)
                for (c in d.listFiles()) {
                    if (job.cancelled) throw Skipped()
                    val r = "$rel/${c.name}"
                    if (c.isDirectory) walk(c, r)
                    else job.tasks.add(Task(keys.getAndIncrement(), r, c.length(), join(dir, r), uri = c.uri, mime = c.type))
                }
            }
            for (it in items) {
                val name = it.name ?: "Folder"
                if (it.isDirectory) walk(it, name)
                else job.tasks.add(Task(keys.getAndIncrement(), name, it.length(), join(dir, name), uri = it.uri, mime = it.type))
            }
            if (move) job.emptiedDirs = docs.sortedByDescending { it.first }.map { it.second }
            publish()
            for (d in dirs) try { job.client.mkdir(join(dir, d)) } catch (e: StorageError) {
                if (e.code != 405) throw e // 405 = already exists (uploading the same folder again is fine)
            }
        }
        add(ctx, j)
    }

    /** Download files/folders to Download/PhoneNAS. [move] deletes them from the NAS once safely on this phone. */
    fun download(ctx: Context, client: NasClient, dir: String, entries: List<RemoteEntry>, move: Boolean = false) {
        if (entries.isEmpty()) return
        val j = TJob(ids.getAndIncrement(), false, if (entries.size == 1) entries[0].name else "${entries.size} items", move, client)
        j.prepare = { job ->
            suspend fun expand(path: String, local: String, e: RemoteEntry) {
                if (job.cancelled) throw Skipped()
                if (!e.dir) { job.tasks.add(Task(keys.getAndIncrement(), e.name, e.size, path, localDir = "Download/PhoneNAS$local", entry = e)); return }
                job.detail = "Listing ${e.name}…"; publish()
                for (c in job.client.list(path)) expand("$path/${c.name}", "$local/${e.name}", c)
            }
            for (e in entries) expand(join(dir, e.name), "", e)
        }
        add(ctx, j)
    }

    // ---------------- engine ----------------

    @Synchronized
    private fun kick() {
        if (worker?.isActive == true) return
        TransferService.start(app)
        worker = scope.launch {
            try {
                while (true) {
                    val next = synchronized(jobs) { jobs.firstOrNull { it.state == TransferState.QUEUED } } ?: break
                    run(next)
                    publish()
                }
            } finally {
                TransferService.stop(app)
            }
        }
    }

    private suspend fun run(j: TJob) {
        j.state = TransferState.RUNNING; publish()
        // Folder expansion (listing) - retried while the NAS is unreachable.
        j.prepare?.let { prep ->
            while (true) {
                try { prep(j); j.prepare = null; break } catch (e: Skipped) { j.state = TransferState.CANCELLED; return } catch (e: SignInRequired) {
                    j.state = TransferState.FAILED; j.error = "Sign in again, then Resume"; return
                } catch (e: StorageError) {
                    j.state = TransferState.FAILED; j.tasks.clear(); j.prepare = prep
                    j.error = if (e.code == 403) "The NAS refused: ${e.message}. Open a drive/folder first, then upload." else "The NAS refused: ${e.message}"
                    return
                } catch (e: IOException) { j.tasks.clear(); if (!waitForNas(j)) return }
            }
        }
        while (true) {
            val t = j.tasks.firstOrNull { it.state == FileState.ACTIVE } ?: j.tasks.firstOrNull { it.state == FileState.PENDING } ?: break
            while (true) {
                if (j.cancelled) { j.state = TransferState.CANCELLED; cleanup(j); return }
                if (j.paused) { j.state = TransferState.PAUSED; return }
                if (t.state == FileState.SKIPPED) break
                t.state = FileState.ACTIVE; t.skip = false
                j.detail = t.name; publish()
                try {
                    if (j.upload) upload(j, t) else download(j, t)
                    t.state = FileState.DONE
                    if (j.move) removeOriginal(j, t)
                    break
                } catch (e: Paused) {
                    continue // loop re-checks paused/cancelled
                } catch (e: Skipped) {
                    t.state = FileState.SKIPPED; discard(t); break
                } catch (e: SignInRequired) {
                    j.state = TransferState.PAUSED; j.paused = true; j.error = "Sign in again, then Resume"; return
                } catch (e: StorageError) {
                    t.state = FileState.FAILED; t.error = e.message; break // the NAS refused it - retrying won't help
                } catch (e: IOException) {
                    if (!waitForNas(j)) return // connection lost: wait, then resume this file where it stopped
                } catch (e: Exception) {
                    t.state = FileState.FAILED; t.error = e.message; break
                }
            }
        }
        val failed = j.tasks.count { it.state == FileState.FAILED }
        j.state = if (failed > 0) TransferState.FAILED else TransferState.DONE
        // say why, not just how many
        j.error = if (failed > 0) "$failed of ${j.tasks.size} failed" +
            (j.tasks.firstOrNull { it.state == FileState.FAILED }?.error?.let { ": $it" } ?: "") else null
        j.detail = ""
        // A move leaves the phone's folders empty: remove them too (only if really empty - anything that
        // failed or was skipped keeps its folder).
        if (j.move) for (d in j.emptiedDirs) try { if (d.listFiles().isEmpty()) d.delete() } catch (_: Exception) {}
        if (j.upload) onChanged?.invoke()
    }

    /** Wait (showing "Waiting for connection…") until the NAS answers again. False if paused/cancelled meanwhile. */
    private suspend fun waitForNas(j: TJob): Boolean {
        j.state = TransferState.WAITING; publish()
        var wait = 2000L
        while (true) {
            if (j.cancelled) { j.state = TransferState.CANCELLED; cleanup(j); return false }
            if (j.paused) { j.state = TransferState.PAUSED; return false }
            try { if (j.client.heal()) { j.state = TransferState.RUNNING; publish(); return true } } catch (_: Exception) {}
            // A reconnect elsewhere in the app (Session.client) may give us a working client.
            Session.client?.takeIf { it.info.id == j.client.info.id && it !== j.client }?.let { j.client = it }
            delay(wait); wait = minOf(wait * 2, 15_000)
        }
    }

    private fun stopCheck(j: TJob, t: Task): () -> Boolean = { j.paused || j.cancelled || t.skip }
    private fun whyStopped(j: TJob, t: Task): IOException = if (t.skip) Skipped() else Paused()

    private suspend fun upload(j: TJob, t: Task) {
        val cr = app.contentResolver
        val c = j.client
        if (t.size <= 0) { // size unknown: one plain upload
            cr.openInputStream(t.uri!!)!!.use { input -> c.upload(t.remotePath, input, t.size, t.mime, stopCheck(j, t)) { d, _ -> t.done = d; tick(j) } }
            return
        }
        var offset = c.partialSize(t.remotePath, t.size)
        t.done = offset; tick(j)
        while (true) {
            if (stopCheck(j, t)()) throw whyStopped(j, t)
            val len = minOf(CHUNK, t.size - offset)
            val r = cr.openFileDescriptor(t.uri!!, "r")!!.use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { input ->
                    try { input.channel.position(offset) } catch (_: Exception) { var left = offset; while (left > 0) { val n = input.skip(left); if (n <= 0) break; left -= n } }
                    try {
                        c.uploadChunk(t.remotePath, t.size, offset, input, len, t.mime, false, stopCheck(j, t)) { sent -> t.done = offset + sent; tick(j) }
                    } catch (e: IOException) { if (stopCheck(j, t)()) throw whyStopped(j, t) else throw e }
                }
            }
            if (r.complete) { t.done = t.size; return }
            offset = r.size
        }
    }

    private suspend fun download(j: TJob, t: Task) {
        val cr = app.contentResolver
        val e = t.entry!!
        if (t.mediaUri == null && Build.VERSION.SDK_INT < 29) {
            // Android 9 and older: save straight into the Download folder (storage permission)
            @Suppress("DEPRECATION")
            val dir = java.io.File(android.os.Environment.getExternalStorageDirectory(), t.localDir).apply { mkdirs() }
            var f = java.io.File(dir, e.name)
            var i = 1
            while (f.exists()) f = java.io.File(dir, e.name.substringBeforeLast('.') + " ($i)" + (if (e.name.contains('.')) "." + e.name.substringAfterLast('.') else "")).also { i++ }
            t.mediaUri = android.net.Uri.fromFile(f)
            t.done = 0
        }
        if (t.mediaUri == null && Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, e.name)
                put(MediaStore.Downloads.MIME_TYPE, e.mime.ifEmpty { "application/octet-stream" })
                put(MediaStore.Downloads.RELATIVE_PATH, t.localDir)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            t.mediaUri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw StorageError(0, "Can't save ${e.name} on this phone")
            t.done = 0
        }
        while (true) {
            val from = t.done
            val ok = cr.openOutputStream(t.mediaUri!!, if (from > 0) "wa" else "w")!!.use { out ->
                try {
                    j.client.downloadFrom(t.remotePath, from, out, stopCheck(j, t)) { d -> t.done = d; tick(j) }
                } catch (ex: IOException) { if (stopCheck(j, t)()) throw whyStopped(j, t) else throw ex }
            }
            if (!ok) { t.done = 0; continue } // NAS couldn't resume: start this file again
            break
        }
        if (e.size > 0 && t.done != e.size) throw IOException("Download incomplete")
        if (Build.VERSION.SDK_INT < 29) {
            android.media.MediaScannerConnection.scanFile(app, arrayOf(t.mediaUri!!.path), null, null) // show it in the gallery
            return
        }
        cr.update(t.mediaUri!!, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
    }

    /** Move: delete the source only after the destination has the complete file. */
    private suspend fun removeOriginal(j: TJob, t: Task) {
        try {
            if (j.upload) {
                withContext(Dispatchers.IO) {
                    val u = t.uri!!
                    // picked in Phone NAS's own folder browser (a plain file) or with Android's picker
                    if (u.scheme == "file") { if (!java.io.File(u.path!!).delete()) throw java.io.IOException("Couldn't delete") }
                    else DocumentsContract.deleteDocument(app.contentResolver, u)
                }
            } else {
                j.client.delete(t.remotePath)
            }
        } catch (e: Exception) {
            t.error = "Copied, but couldn't delete the original"
        }
    }

    /** A skipped/cancelled download leaves no half file behind. */
    private fun discard(t: Task) {
        t.mediaUri?.let {
            if (it.scheme == "file") try { java.io.File(it.path!!).delete() } catch (_: Exception) {}
            else try { app.contentResolver.delete(it, null, null) } catch (_: Exception) {}
        }
        t.mediaUri = null
    }

    private fun cleanup(j: TJob) = j.tasks.filter { it.state != FileState.DONE }.forEach { discard(it) }

    private fun tick(j: TJob) {
        val now = System.currentTimeMillis()
        if (now - j.speedAt >= 1000) {
            val d = j.done
            j.bytesPerSec = ((d - j.speedBytes) * 1000 / (now - j.speedAt)).coerceAtLeast(0)
            j.speedBytes = d; j.speedAt = now
            publish()
        }
    }

    private fun publish() {
        _items.value = synchronized(jobs) {
            jobs.map { j ->
                TransferItem(
                    j.id, j.upload, j.title, j.move, j.detail, j.done, j.total,
                    if (j.state == TransferState.RUNNING) j.bytesPerSec else 0, j.state, j.error,
                    j.tasks.map { FileRow(it.key, it.name, it.size, it.done, it.state, it.error) },
                )
            }
        }
    }

    private fun join(dir: String, rel: String) = (if (dir == "/") "" else dir) + "/" + rel.trimStart('/')

    fun nameSize(ctx: Context, uri: Uri): Pair<String, Long> {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) return (c.getString(0) ?: "file") to (if (c.isNull(1)) -1L else c.getLong(1))
        }
        return (uri.lastPathSegment ?: "file") to -1L
    }
}

/** Keeps transfers running with the screen off / app in the background, with a progress notification. */
class TransferService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var job: kotlinx.coroutines.Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PAUSE) { Transfers.pauseAll(); return START_NOT_STICKY }
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL, "File transfers", NotificationManager.IMPORTANCE_LOW))
        ServiceCompat.startForeground(this, NOTIF, build(null), if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
        if (wake == null) wake = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneNAS:transfer")
            .apply { setReferenceCounted(false); acquire(6 * 3600_000L) }
        if (job == null) job = CoroutineScope(Dispatchers.Main).launch {
            Transfers.items.collect { list ->
                if (job?.isActive == true) nm.notify(NOTIF, build(list.firstOrNull { it.state == TransferState.RUNNING || it.state == TransferState.WAITING }))
            }
        }
        return START_NOT_STICKY
    }

    private fun build(t: TransferItem?) = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_nas)
        .setContentTitle(if (t == null) "Transfers" else "${if (t.upload) "Uploading" else "Downloading"} ${t.title}")
        .setContentText(
            when {
                t == null -> "Preparing…"
                t.state == TransferState.WAITING -> "Waiting for the NAS - continues automatically"
                else -> "${humanBytes(t.done)} / ${humanBytes(t.total)}" + if (t.bytesPerSec > 0) " · ${humanBytes(t.bytesPerSec)}/s" else ""
            },
        )
        .setProgress(100, if (t != null && t.total > 0) (t.done * 100 / t.total).toInt() else 0, t == null || t.total <= 0)
        .setOngoing(true).setOnlyAlertOnce(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .addAction(0, "Pause all", PendingIntent.getService(this, 1, Intent(this, TransferService::class.java).setAction(ACTION_PAUSE), PendingIntent.FLAG_IMMUTABLE))
        .build()

    override fun onDestroy() {
        job?.cancel(); job = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(NOTIF) // no stale "Transfers" notification
        wake?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "transfers"
        private const val NOTIF = 9
        private const val ACTION_PAUSE = "app.phonenas.TRANSFER_PAUSE"

        fun start(ctx: Context) = try { ContextCompat.startForegroundService(ctx, Intent(ctx, TransferService::class.java)) } catch (_: Exception) { null }
        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, TransferService::class.java)) }
    }
}
