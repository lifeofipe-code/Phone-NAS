package app.phonenas.drive

import android.content.Context
import app.phonenas.NasActivity
import app.phonenas.storage.NasStorage
import app.phonenas.storage.SafStorage
import app.phonenas.storage.StorageFactory
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * NAS Mode → Google Drive: "Upload all" copies the NAS into a "Phone NAS" folder in the user's Drive (same folder
 * layout); "Download all" brings that folder back onto the NAS. Files already there (same name and size) are skipped,
 * so running it again only copies what's new. Uses the drive.file permission: Phone NAS only sees what it created.
 */
object DriveBackup {
    const val SCOPE = "https://www.googleapis.com/auth/drive.file"
    const val FOLDER = "Phone NAS"

    class ConsentNeeded(val intent: android.app.PendingIntent) : Exception("Google sign-in needed")

    data class Plan(val upload: Boolean, val files: Int, val bytes: Long, val driveFree: Long)

    data class State(
        val busy: Boolean = false,
        val upload: Boolean = true,
        val phase: String = "",
        val plan: Plan? = null, // counted, waiting for the user to confirm
        val done: Int = 0, val total: Int = 0,
        val bytes: Long = 0, val totalBytes: Long = 0,
        val skipped: Int = 0, val failed: Int = 0,
        val current: String = "",
        val result: String? = null,
        val error: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var planned: List<Item> = emptyList()

    private class Item(val path: String, val size: Long, val driveId: String? = null)

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(2, TimeUnit.MINUTES).writeTimeout(2, TimeUnit.MINUTES).build()

    // ---------------------------------------------------------------- sign-in

    private fun request() = AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(SCOPE))).build()

    /** An access token for Drive (silently, once the user agreed). Throws [ConsentNeeded] the first time. */
    fun token(ctx: Context): String {
        val r = Tasks.await(Identity.getAuthorizationClient(ctx).authorize(request()), 30, TimeUnit.SECONDS)
        if (r.hasResolution()) throw ConsentNeeded(r.pendingIntent!!)
        return r.accessToken ?: throw IOException("Google didn't give access to Drive")
    }

    /** Readable reason when Google sign-in fails (the usual one: the app isn't registered in Google Cloud yet). */
    fun explain(e: Throwable): String {
        val m = e.message ?: e.toString()
        val api = (e as? com.google.android.gms.common.api.ApiException) ?: (e.cause as? com.google.android.gms.common.api.ApiException)
        return when {
            api?.statusCode == 10 || m.contains("DEVELOPER_ERROR") || m.contains(" 10:") ->
                "Google Drive isn't set up for this app yet (its Google Cloud sign-in entry is missing)."
            api?.statusCode == 7 || m.contains("NETWORK_ERROR") -> "No internet connection to Google."
            api?.statusCode == 16 || m.contains("canceled", true) -> "Google sign-in was cancelled."
            else -> m
        }
    }

    // ---------------------------------------------------------------- Drive REST

    private class Api(private val ctx: Context) {
        private var tok = token(ctx)

        fun call(build: (Request.Builder) -> Request.Builder): JSONObject {
            for (attempt in 0..1) {
                http.newCall(build(Request.Builder()).header("Authorization", "Bearer $tok").build()).execute().use { r ->
                    if (r.code == 401 && attempt == 0) { tok = token(ctx); return@use }
                    val body = r.body?.string().orEmpty()
                    if (!r.isSuccessful) throw IOException("Google Drive error ${r.code}: " + (try { JSONObject(body).optJSONObject("error")?.optString("message") } catch (_: Exception) { null } ?: body.take(200)))
                    return if (body.isBlank()) JSONObject() else JSONObject(body)
                }
            }
            throw IOException("Google Drive refused the sign-in")
        }

        fun authHeader() = "Bearer $tok"
        fun refresh() { tok = token(ctx) }

        private fun q(s: String) = s.replace("\\", "\\\\").replace("'", "\\'")

        /** Folder [name] inside [parent] ("root" = My Drive), created if missing. */
        fun folder(parent: String, name: String, create: Boolean = true): String? {
            val url = "https://www.googleapis.com/drive/v3/files".toHttpUrl().newBuilder()
                .addQueryParameter("q", "name='${q(name)}' and mimeType='application/vnd.google-apps.folder' and '${q(parent)}' in parents and trashed=false")
                .addQueryParameter("fields", "files(id)").addQueryParameter("spaces", "drive").build()
            call { it.url(url) }.optJSONArray("files")?.optJSONObject(0)?.optString("id")?.takeIf { it.isNotEmpty() }?.let { return it }
            if (!create) return null
            val meta = JSONObject().put("name", name).put("mimeType", "application/vnd.google-apps.folder").put("parents", JSONArray().put(parent))
            return call { it.url("https://www.googleapis.com/drive/v3/files?fields=id").post(meta.toString().toRequestBody(JSON)) }.getString("id")
        }

        class Child(val id: String, val name: String, val folder: Boolean, val size: Long, val gdoc: Boolean)

        fun children(parent: String): List<Child> {
            val out = ArrayList<Child>()
            var page: String? = null
            do {
                val b = "https://www.googleapis.com/drive/v3/files".toHttpUrl().newBuilder()
                    .addQueryParameter("q", "'${q(parent)}' in parents and trashed=false")
                    .addQueryParameter("fields", "nextPageToken,files(id,name,mimeType,size)")
                    .addQueryParameter("pageSize", "1000")
                page?.let { b.addQueryParameter("pageToken", it) }
                val o = call { it.url(b.build()) }
                val arr = o.optJSONArray("files") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val f = arr.getJSONObject(i)
                    val mime = f.optString("mimeType")
                    out.add(Child(f.getString("id"), f.getString("name"), mime == FOLDER_MIME, f.optString("size", "0").toLongOrNull() ?: 0,
                        mime.startsWith("application/vnd.google-apps.") && mime != FOLDER_MIME))
                }
                page = o.optString("nextPageToken").takeIf { it.isNotEmpty() }
            } while (page != null)
            return out
        }

        fun freeSpace(): Long = try {
            val q = call { it.url("https://www.googleapis.com/drive/v3/about?fields=storageQuota") }.getJSONObject("storageQuota")
            val limit = q.optString("limit").toLongOrNull()
            if (limit == null) Long.MAX_VALUE else limit - (q.optString("usage").toLongOrNull() ?: 0)
        } catch (_: Exception) { -1 }

        /** Upload (new file in [parent], or a new version of [existingId]) - resumable, streamed. */
        fun upload(parent: String, name: String, mime: String, size: Long, existingId: String?, open: () -> InputStream, progress: (Long) -> Unit) {
            for (attempt in 0..1) {
                val init = if (existingId == null)
                    Request.Builder().url("https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&fields=id")
                        .post(JSONObject().put("name", name).put("parents", JSONArray().put(parent)).toString().toRequestBody(JSON))
                else Request.Builder().url("https://www.googleapis.com/upload/drive/v3/files/$existingId?uploadType=resumable&fields=id")
                    .patch("{}".toRequestBody(JSON))
                val location = http.newCall(init.header("Authorization", authHeader())
                    .header("X-Upload-Content-Type", mime).header("X-Upload-Content-Length", size.toString()).build()).execute().use { r ->
                    if (r.code == 401 && attempt == 0) { refresh(); null }
                    else if (!r.isSuccessful) throw IOException("Google Drive error ${r.code}")
                    else r.header("Location")
                } ?: continue
                val body = object : RequestBody() {
                    override fun contentType() = mime.toMediaType()
                    override fun contentLength() = size
                    override fun writeTo(sink: BufferedSink) {
                        open().use { inp ->
                            val buf = ByteArray(256 * 1024)
                            var sent = 0L
                            while (true) {
                                val n = inp.read(buf)
                                if (n < 0) break
                                sink.write(buf, 0, n)
                                sent += n
                                progress(sent)
                            }
                        }
                    }
                }
                http.newCall(Request.Builder().url(location).put(body).build()).execute().use { r ->
                    if (!r.isSuccessful) throw IOException("Upload failed (${r.code})")
                }
                return
            }
            throw IOException("Google Drive refused the sign-in")
        }

        fun download(id: String, out: java.io.OutputStream, progress: (Long) -> Unit) {
            for (attempt in 0..1) {
                http.newCall(Request.Builder().url("https://www.googleapis.com/drive/v3/files/$id?alt=media").header("Authorization", authHeader()).build())
                    .execute().use { r ->
                        if (r.code == 401 && attempt == 0) { refresh(); return@use }
                        if (!r.isSuccessful) throw IOException("Download failed (${r.code})")
                        val inp = r.body!!.byteStream()
                        val buf = ByteArray(256 * 1024)
                        var got = 0L
                        while (true) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            got += n
                            progress(got)
                        }
                        return
                    }
            }
            throw IOException("Google Drive refused the sign-in")
        }

        companion object {
            val JSON = "application/json; charset=UTF-8".toMediaType()
            const val FOLDER_MIME = "application/vnd.google-apps.folder"
        }
    }

    // ---------------------------------------------------------------- the jobs

    private fun skipDir(name: String) = name.startsWith(".") || name == "Android" || name == "LOST.DIR"

    private fun walkNas(s: NasStorage, path: String, out: MutableList<Item>) {
        for (e in try { s.list(path) } catch (_: Exception) { emptyList() }) {
            val p = if (path == "/") "/${e.name}" else "$path/${e.name}"
            if (e.isDir) { if (!skipDir(e.name)) walkNas(s, p, out) }
            else if (!e.name.startsWith(".")) out.add(Item(p, e.size))
        }
    }

    private fun walkDrive(api: Api, folderId: String, path: String, out: MutableList<Item>) {
        for (c in api.children(folderId)) {
            val p = if (path == "/") "/${c.name}" else "$path/${c.name}"
            if (c.folder) walkDrive(api, c.id, p, out) else if (!c.gdoc) out.add(Item(p, c.size, c.id))
        }
    }

    /** Step 1: count what would be copied, then wait for the user's OK ([start]). */
    fun prepare(ctx: Context, upload: Boolean) {
        if (_state.value.busy) return
        val app = ctx.applicationContext
        _state.value = State(busy = true, upload = upload, phase = if (upload) "Counting the NAS's files…" else "Looking at the Phone NAS folder in Google Drive…")
        job = scope.launch {
            try {
                val storage = StorageFactory.build(app) ?: throw IOException("Choose what the NAS shares first")
                val api = Api(app)
                val items = ArrayList<Item>()
                if (upload) walkNas(storage, "/", items)
                else api.folder("root", FOLDER, create = false)?.let { walkDrive(api, it, "/", items) }
                planned = items
                val free = if (upload) api.freeSpace() else storage.space().first
                _state.value = State(upload = upload, plan = Plan(upload, items.size, items.sumOf { it.size }, free))
            } catch (e: ConsentNeeded) {
                _state.value = State(upload = upload, error = "Sign in to Google first")
            } catch (e: Exception) {
                _state.value = State(upload = upload, error = explain(e))
            }
        }
    }

    fun dismiss() { if (!_state.value.busy) _state.value = State() }

    fun cancel() {
        job?.cancel()
        _state.value = _state.value.copy(busy = false, plan = null, phase = "", result = "Stopped - run it again to carry on (finished files are skipped)")
    }

    /** Step 2: copy. */
    fun start(ctx: Context) {
        val plan = _state.value.plan ?: return
        val app = ctx.applicationContext
        val items = planned
        _state.value = State(busy = true, upload = plan.upload, phase = if (plan.upload) "Uploading to Google Drive" else "Downloading from Google Drive",
            total = items.size, totalBytes = plan.bytes)
        job = scope.launch {
            var done = 0; var skipped = 0; var failed = 0; var bytes = 0L
            var lastErr: String? = null
            fun publish(cur: String, extra: Long = 0) {
                _state.value = _state.value.copy(done = done, skipped = skipped, failed = failed, bytes = bytes + extra, current = cur)
            }
            try {
                val storage = StorageFactory.build(app) ?: throw IOException("Choose what the NAS shares first")
                val api = Api(app)
                if (plan.upload) {
                    val root = api.folder("root", FOLDER)!!
                    val folders = HashMap<String, String>().apply { put("/", root) }
                    val listing = HashMap<String, Map<String, Api.Child>>()
                    fun folderFor(dir: String): String = folders.getOrPut(dir) {
                        val parent = folderFor(dir.substringBeforeLast('/').ifEmpty { "/" })
                        api.folder(parent, dir.substringAfterLast('/'))!!
                    }
                    for (it in items) {
                        if (!isActive) return@launch
                        NasActivity.touch() // keep the NAS awake while it works
                        val dir = it.path.substringBeforeLast('/').ifEmpty { "/" }
                        val name = it.path.substringAfterLast('/')
                        publish(it.path)
                        try {
                            val fid = folderFor(dir)
                            val have = listing.getOrPut(fid) { api.children(fid).associateBy { c -> c.name } }[name]
                            if (have != null && !have.folder && have.size == it.size) { skipped++; bytes += it.size }
                            else {
                                api.upload(fid, name, SafStorage.mimeOf(name), it.size, have?.takeIf { h -> !h.folder }?.id,
                                    { storage.openInputStream(it.path) }) { sent -> publish(it.path, sent) }
                                bytes += it.size
                            }
                        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; failed++; lastErr = e.message }
                        done++
                        publish(it.path)
                    }
                } else {
                    val tops = storage.list("/").filter { it.isDir }.map { it.name }.toSet()
                    val fallback = tops.firstOrNull()
                    for (it in items) {
                        if (!isActive) return@launch
                        NasActivity.touch()
                        // Same place as before when that drive exists on this NAS, otherwise under "Restored from Drive"
                        val first = it.path.trimStart('/').substringBefore('/')
                        val target = when {
                            first in tops -> it.path
                            fallback != null -> "/$fallback/Restored from Drive${it.path}"
                            else -> "/Restored from Drive${it.path}"
                        }
                        publish(target)
                        try {
                            val existing = try { storage.stat(target) } catch (_: Exception) { null }
                            if (existing != null && !existing.isDir && existing.size == it.size) { skipped++; bytes += it.size }
                            else {
                                ensureDirs(storage, target.substringBeforeLast('/'))
                                val (_, out) = storage.openWrite(target, overwrite = true)
                                out.use { o -> api.download(it.driveId!!, o) { got -> publish(target, got) } }
                                bytes += it.size
                            }
                        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; failed++; lastErr = e.message }
                        done++
                        publish(target)
                    }
                }
                val copied = done - skipped - failed
                _state.value = _state.value.copy(busy = false, phase = "", current = "",
                    result = (if (plan.upload) "Uploaded $copied file(s) to Google Drive → \"$FOLDER\"" else "Downloaded $copied file(s) onto the NAS") +
                        (if (skipped > 0) " · $skipped already there" else "") +
                        (if (failed > 0) " · $failed failed (${lastErr ?: "error"}) - run it again to retry" else ""))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(busy = false, phase = "", error = explain(e))
            }
        }
    }

    private fun ensureDirs(s: NasStorage, dir: String) {
        if (dir.isEmpty() || dir == "/") return
        val e = try { s.stat(dir) } catch (_: Exception) { null }
        if (e != null) return
        ensureDirs(s, dir.substringBeforeLast('/').ifEmpty { "/" })
        try { s.mkdir(dir) } catch (_: Exception) {}
    }
}
