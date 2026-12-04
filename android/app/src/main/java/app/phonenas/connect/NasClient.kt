package app.phonenas.connect

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import app.phonenas.ConnectInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

enum class Route(val label: String) { LAN("Wi-Fi"), HOTSPOT("NAS hotspot"), RELAY("Internet") }

data class RemoteEntry(val name: String, val dir: Boolean, val size: Long, val mtime: Long, val mime: String)

/** A gallery album: a folder that holds photos/videos. */
data class Album(val path: String, val name: String, val count: Int, val videos: Int, val mtime: Long, val cover: RemoteEntry)

data class RemoteInfo(val name: String, val label: String, val free: Long, val total: Long, val battery: Int = -1, val charging: Boolean = true)

/** The NAS answered with an error (not a connection problem) - retrying won't help. */
class StorageError(val code: Int, msg: String) : IOException(msg)

/** The NAS wants a (new) username/password sign-in. */
class SignInRequired(msg: String) : IOException(msg)

class NasClient(
    info: ConnectInfo,
    base: String,
    val route: Route,
    private val http: OkHttpClient,
    private val release: () -> Unit = {},
    /** Hotspot route: lets other apps (video players) reach the NAS through a loopback port. */
    private val forwarder: LocalForwarder? = null,
    /** Other addresses the NAS answered on (same route), best first - used to self-heal. */
    private val alternatives: List<String> = emptyList(),
) {
    @Volatile var base: String = base
        private set

    /** Browsing the NAS on the NAS phone itself (NAS Mode → Browse files). */
    val isLocal: Boolean get() = base.startsWith("http://127.0.0.1")

    /**
     * The address in use stopped answering (e.g. the NAS's USB-tethering IP went away): quickly re-check
     * every known address of this NAS on the current route and switch to one that answers.
     */
    suspend fun heal(): Boolean = withContext(Dispatchers.IO) {
        val found = bestReachable(http, (listOf(base) + alternatives).distinct(), info.id, 2500) ?: return@withContext false
        if (found != base) {
            base = found
            found.toHttpUrl().let { u -> forwarder?.retarget(u.host, u.port) }
        }
        true
    }
    var info: ConnectInfo = info
        private set

    // ---- NAS settings from another device (signed in) ----
    private fun jsonBody(o: JSONObject) = o.toString().toRequestBody("application/json".toMediaTypeOrNull())
    suspend fun nasSettings(): JSONObject = io { call(req(url("nassettings")).build()) }
    suspend fun setHotspot(name: String, pass: String, reset: Boolean = false): JSONObject = io {
        call(req(url("hotspotconfig")).post(jsonBody(JSONObject().put("name", name).put("pass", pass).put("reset", reset))).build())
    }
    suspend fun joinWifi(ssid: String, pass: String): String = io {
        call(req(url("joinwifi")).post(jsonBody(JSONObject().put("ssid", ssid).put("pass", pass))).build()).optString("message")
    }
    /** Change the NAS username/password from here. The NAS signs everyone out, then hands us a fresh session. */
    suspend fun changeAccount(current: String, user: String, pass: String): JSONObject = io {
        val r = call(req(url("account")).post(jsonBody(JSONObject().put("current", current).put("user", user).put("pass", pass))).build())
        info = info.copy(token = r.optString("token"), user = r.optString("user"),
            ssid = r.optString("ssid").ifEmpty { info.ssid }, pass = r.optString("pass").ifEmpty { info.pass })
        r
    }

    suspend fun setNasSetting(key: String, value: Any, extra: JSONObject = JSONObject()): JSONObject = io {
        call(req(url("nassetting")).post(jsonBody(extra.put("key", key).put("value", value))).build())
    }

    suspend fun forgetWifi(ssid: String) = io { call(req(url("forgetwifi")).post(jsonBody(JSONObject().put("ssid", ssid))).build()) }

    /** On the hotspot of a NAS without an account: get its access key (nothing to type). False if it has a password. */
    suspend fun hotspotKey(): Boolean = io {
        http.newCall(Request.Builder().url(url("hotspotkey")).build()).execute().use { res ->
            val o = try { JSONObject(res.body?.string() ?: "{}") } catch (_: Exception) { JSONObject() }
            if (!res.isSuccessful || o.optString("key").isEmpty()) return@io false
            info = info.copy(token = o.optString("key"), name = o.optString("name", info.name), id = o.optString("id", info.id))
            true
        }
    }

    /** The NAS's /api/ping (proxy port, VPN on/off...). */
    suspend fun ping(): JSONObject = io {
        try { http.newCall(Request.Builder().url("$base/api/ping").build()).execute().use { JSONObject(it.body?.string() ?: "{}") } }
        catch (_: Exception) { JSONObject() }
    }

    /** We reached the NAS through the house Wi-Fi [ssid]: remember it for "Connect via Wi-Fi". */
    fun rememberHouse(ssid: String?) { if (ssid != null && ssid != info.ssid) info = info.copy(houseSsid = ssid) }

    /** The NAS hotspot got a new name/password: remember it so we can rejoin it. */
    fun rememberHotspot(ssid: String, pass: String) { info = info.copy(ssid = ssid, pass = pass, sec = 1, band = "5 GHz · Wi-Fi Direct") }

    /** Signed in with username & password: learn this NAS's real name/id and all its routes (Wi-Fi, hotspot...). */
    suspend fun learnRoutes() = io {
        val ping = http.newCall(Request.Builder().url("$base/api/ping").build()).execute().use { JSONObject(it.body?.string() ?: "{}") }
        info = info.copy(name = ping.optString("name", info.name), id = ping.optString("id", info.id))
        try {
            val full = ConnectInfo.fromJson(call(req(url("connectinfo")).build()))
            if (full != null) info = full.copy(
                token = info.token, user = info.user,
                houseSsid = full.houseSsid ?: info.houseSsid, housePass = full.housePass ?: info.housePass,
                // keep the address that works right now first
                lan = (listOfNotNull(base.toHttpUrl().host.takeIf { route == Route.LAN }) + full.lan).distinct(),
            )
        } catch (_: StorageError) {} // older NAS without /api/connectinfo
    }

    private val slow = http.newBuilder().readTimeout(10, TimeUnit.MINUTES).writeTimeout(10, TimeUnit.MINUTES).build()

    private fun url(endpoint: String, vararg q: Pair<String, String>): HttpUrl {
        val b = "$base/api/$endpoint".toHttpUrl().newBuilder()
        for ((k, v) in q) b.addQueryParameter(k, v)
        return b.build()
    }

    private fun req(u: HttpUrl) = Request.Builder().url(u).header("Authorization", "Bearer ${info.token}")

    /** Sign in with the NAS account; the session token is kept in [info] (save it to stay signed in). */
    suspend fun signIn(user: String, pass: String): ConnectInfo = io {
        val body = JSONObject().put("user", user).put("pass", pass).toString()
            .toRequestBody("application/json".toMediaTypeOrNull())
        http.newCall(Request.Builder().url(url("login")).post(body).build()).execute().use { res ->
            val o = try { JSONObject(res.body?.string() ?: "") } catch (_: Exception) { JSONObject() }
            if (!res.isSuccessful) throw IOException(o.optString("error").ifEmpty { "Sign-in failed (HTTP ${res.code})" })
            info = info.copy(token = o.getString("token"), user = user)
            info
        }
    }

    private fun call(r: Request, client: OkHttpClient = http): JSONObject {
        client.newCall(r).execute().use { res ->
            val text = res.body?.string() ?: ""
            val o = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
            if (res.code == 401) throw SignInRequired(o.optString("error").ifEmpty { "Sign in required" })
            // The NAS answered with an error: that's an answer, not a lost connection.
            if (!res.isSuccessful) throw StorageError(res.code, o.optString("error").ifEmpty { "HTTP ${res.code}" })
            return o
        }
    }

    private val empty = ByteArray(0).toRequestBody(null)

    /** A drive on the NAS: kind ("internal", "sd", "usb"), space and how fast it saves (MB/s, 0 = not measured). */
    data class DriveInfo(val name: String, val kind: String, val free: Long, val total: Long, val writeMBs: Int)

    suspend fun drives(): List<DriveInfo> = io {
        try {
            val a = call(req(url("drives")).build()).optJSONArray("drives") ?: return@io emptyList<DriveInfo>()
            (0 until a.length()).map { i -> a.getJSONObject(i).let { o ->
                DriveInfo(o.optString("name"), o.optString("kind"), o.optLong("free"), o.optLong("total"), o.optInt("writeMBs"))
            } }
        } catch (_: Exception) { emptyList() } // older NAS
    }

    suspend fun info(): RemoteInfo = io {
        val o = call(req(url("info")).build())
        RemoteInfo(o.optString("name"), o.optString("label"), o.optLong("free"), o.optLong("total"), o.optInt("battery", -1), o.optBoolean("charging", true))
    }

    suspend fun list(path: String): List<RemoteEntry> = io {
        val a = call(req(url("list", "path" to path)).build()).getJSONArray("items")
        (0 until a.length()).map {
            val o = a.getJSONObject(it)
            RemoteEntry(o.getString("name"), o.getBoolean("dir"), o.optLong("size"), o.optLong("mtime"), o.optString("mime"))
        }
    }

    suspend fun specs(): JSONObject = io { call(req(url("specs")).build()) }

    /** Every folder under [root] with photos/videos (scanning a big drive can take a while). */
    suspend fun albums(root: String = "/", refresh: Boolean = false): List<Album> = io {
        val o = call(req(url("albums", "path" to root, "refresh" to if (refresh) "1" else "0")).build(), slow)
        val a = o.getJSONArray("albums")
        (0 until a.length()).map {
            val j = a.getJSONObject(it)
            val p = j.getString("path")
            Album(p, j.getString("name"), j.getInt("count"), j.optInt("videos"), j.optLong("mtime"),
                RemoteEntry(j.getString("cover"), false, j.optLong("coverSize"), j.optLong("mtime"), j.optString("coverMime")))
        }
    }

    suspend fun mkdir(path: String) = io { call(req(url("mkdir", "path" to path)).post(empty).build()) }
    suspend fun delete(path: String) = io { call(req(url("delete", "path" to path)).post(empty).build()) }
    suspend fun rename(path: String, name: String) =
        io { call(req(url("rename", "path" to path, "name" to name)).post(empty).build()) }

    /**
     * Move (or copy) [path] into the folder [toDir] on the NAS. A name that's already taken there is kept as
     * "name (1)". Returns the new path. Moving between drives copies the data, so allow plenty of time.
     */
    suspend fun moveTo(path: String, toDir: String, copy: Boolean = false): String = io {
        val name = path.substringAfterLast('/')
        val to = if (toDir == "/") "/$name" else "$toDir/$name"
        val long = slow.newBuilder().readTimeout(2, TimeUnit.HOURS).build()
        call(req(url(if (copy) "copy" else "move", "path" to path, "to" to to, "conflict" to "rename")).post(empty).build(), long).optString("path", to)
    }

    suspend fun thumb(path: String, size: Int = 256): ByteArray? = io {
        http.newCall(req(url("thumb", "path" to path, "s" to size.toString())).build()).execute().use {
            if (it.isSuccessful) it.body?.bytes() else null
        }
    }

    /** The HTTP client for this route (bound to the hotspot network when needed). */
    fun httpClient(): OkHttpClient = slow

    fun thumbUrl(path: String, size: Int): String = url("thumb", "path" to path, "s" to size.toString()).toString()

    /** Plain file URL (send the Authorization header with it). */
    fun fileUrl(path: String): String = url("file", "path" to path).toString()

    /** A URL other apps (video players) can open directly; the key rides in the query. */
    fun streamUrl(path: String): String? {
        // /s/<session>/<path/to/film.mkv>: ends in the real filename, so MX Player/VLC show the right
        // title and detect the format; seeking is a plain range request.
        val b = "$base/s/".toHttpUrl().newBuilder().addPathSegment(info.token)
        for (seg in path.split('/').filter { it.isNotEmpty() }) b.addPathSegment(seg)
        val u = b.build()
        // Other apps (video players) can't use a network we bound to ourselves: they go through the loopback relay.
        val f = forwarder ?: return if (route == Route.HOTSPOT) null else u.toString()
        return u.newBuilder().scheme("http").host("127.0.0.1").port(f.port).build().toString()
    }

    suspend fun download(path: String, out: OutputStream, cancelled: () -> Boolean = { false }, progress: (Long, Long) -> Unit) = io {
        slow.newCall(req(url("file", "path" to path)).build()).execute().use { res ->
            if (!res.isSuccessful) throw IOException("HTTP ${res.code}")
            val body = res.body ?: throw IOException("Empty response")
            val total = body.contentLength()
            body.byteStream().use { input -> copy(input, out, total, cancelled, progress) }
        }
    }

    suspend fun upload(path: String, input: InputStream, length: Long, mime: String?, cancelled: () -> Boolean = { false }, progress: (Long, Long) -> Unit): String = io {
        val body = object : RequestBody() {
            override fun contentType() = mime?.toMediaTypeOrNull()
            override fun contentLength() = length
            override fun writeTo(sink: BufferedSink) {
                copy(input, sink.outputStream(), length, cancelled, progress)
            }
        }
        call(req(url("file", "path" to path, "overwrite" to "0")).put(body).build(), slow).optString("path")
    }

    // ---------------- resumable transfers ----------------

    /** How many bytes of a resumable upload the NAS already has. */
    suspend fun partialSize(path: String, total: Long): Long = io {
        call(req(url("partial", "path" to path, "total" to total.toString())).build()).optLong("size", 0)
    }

    class ChunkResult(val complete: Boolean, val size: Long, val path: String?)

    /**
     * Send one piece of a resumable upload ([len] bytes from [input], starting at [offset] of a [total]-byte file).
     * On an offset mismatch the NAS answers with its real size, which is returned so the caller can continue.
     */
    suspend fun uploadChunk(
        path: String, total: Long, offset: Long, input: InputStream, len: Long, mime: String?, overwrite: Boolean,
        cancelled: () -> Boolean, progress: (Long) -> Unit,
    ): ChunkResult = io {
        val body = object : RequestBody() {
            override fun contentType() = mime?.toMediaTypeOrNull()
            override fun contentLength() = len
            override fun writeTo(sink: BufferedSink) {
                val buf = ByteArray(128 * 1024)
                var sent = 0L
                val out = sink.outputStream()
                while (sent < len) {
                    if (cancelled()) throw IOException("Cancelled")
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), len - sent).toInt())
                    if (n < 0) throw IOException("Local file ended early")
                    out.write(buf, 0, n); sent += n
                    progress(sent)
                }
                out.flush()
            }
        }
        val u = url("file", "path" to path, "total" to total.toString(), "offset" to offset.toString(), "overwrite" to if (overwrite) "1" else "0")
        slow.newCall(req(u).put(body).build()).execute().use { res ->
            val o = try { JSONObject(res.body?.string() ?: "") } catch (_: Exception) { JSONObject() }
            when {
                res.code == 409 -> ChunkResult(false, o.optLong("size", 0), null)
                res.code == 401 -> throw SignInRequired(o.optString("error", "Sign in required"))
                !res.isSuccessful -> throw StorageError(res.code, o.optString("error").ifEmpty { "HTTP ${res.code}" })
                else -> ChunkResult(o.optBoolean("complete"), o.optLong("size"), o.optString("path").ifEmpty { null })
            }
        }
    }

    /**
     * Download from byte [from] onward (resuming). Returns false if the NAS sent the whole file instead of the
     * requested part (the caller must then restart from 0).
     */
    suspend fun downloadFrom(path: String, from: Long, out: OutputStream, cancelled: () -> Boolean, progress: (Long) -> Unit): Boolean = io {
        val r = req(url("file", "path" to path)).apply { if (from > 0) header("Range", "bytes=$from-") }.build()
        slow.newCall(r).execute().use { res ->
            if (res.code == 401) throw SignInRequired("Sign in required")
            if (!res.isSuccessful) throw StorageError(res.code, "HTTP ${res.code}")
            if (from > 0 && res.code != 206) return@io false
            val body = res.body ?: throw IOException("Empty response")
            body.byteStream().use { input ->
                val buf = ByteArray(128 * 1024)
                var got = 0L
                while (true) {
                    if (cancelled()) throw IOException("Cancelled")
                    val n = input.read(buf); if (n < 0) break
                    out.write(buf, 0, n); got += n
                    progress(from + got)
                }
                out.flush()
            }
            true
        }
    }

    fun close() {
        forwarder?.close()
        release()
    }
    companion object {
        private suspend fun <T> io(f: () -> T): T = withContext(Dispatchers.IO) { f() }

        fun copy(input: InputStream, out: OutputStream, total: Long, cancelled: () -> Boolean = { false }, progress: (Long, Long) -> Unit) {
            val buf = ByteArray(128 * 1024)
            var done = 0L
            var last = 0L
            while (true) {
                if (cancelled()) throw IOException("Cancelled")
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                done += n
                val now = System.currentTimeMillis()
                if (now - last > 150) { progress(done, total); last = now }
            }
            out.flush()
            progress(done, total)
        }

        @Volatile private var localToken: String? = null

        /** A client for this phone's own running NAS, so NAS Mode can browse and organise its files. */
        fun local(cfg: app.phonenas.NasConfig, port: Int): NasClient {
            val token = if (cfg.hasAccount) localToken?.takeIf { cfg.validSession(it) } ?: cfg.newSession().also { localToken = it } else cfg.token
            val info = ConnectInfo(
                name = cfg.name, id = cfg.nasId, token = token, port = port, lan = listOf("127.0.0.1"),
                relay = null, ssid = null, pass = null, user = cfg.username,
            )
            return NasClient(info, "http://127.0.0.1:$port", Route.LAN, baseHttp)
        }

        private val baseHttp = OkHttpClient.Builder()
            // Many thumbnails load at once when a big folder opens (OkHttp's default is 5 per host).
            .dispatcher(okhttp3.Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 16 })
            .connectionPool(okhttp3.ConnectionPool(16, 5, TimeUnit.MINUTES))
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

        /** Is the NAS with this id answering at [base]? (No sign-in needed for the ping.) */
        /**
         * Check every address on this phone's Wi-Fi (a /24 home network) for the NAS with [id]. Finds it when its
         * address changed and the network hides discovery. ~2-4 s.
         */
        suspend fun sweepForNas(ctx: Context, id: String, port: Int): String? = withContext(Dispatchers.IO) {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            @Suppress("DEPRECATION")
            val wifi = cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
                ?: return@withContext null
            val lp = cm.getLinkProperties(wifi) ?: return@withContext null
            val mine = lp.linkAddresses.firstOrNull { it.address is Inet4Address && it.prefixLength >= 22 } ?: return@withContext null
            val parts = mine.address.hostAddress!!.split('.')
            val prefix = "${parts[0]}.${parts[1]}.${parts[2]}."
            if (!mine.address.isSiteLocalAddress) return@withContext null
            val client = baseHttp.newBuilder().socketFactory(wifi.socketFactory).build()
            val gate = kotlinx.coroutines.sync.Semaphore(48)
            coroutineScope {
                val jobs = (1..254).map { n -> "$prefix$n" }.filter { it != mine.address.hostAddress }.map { ip ->
                    async {
                        gate.acquire()
                        try { if (probe(client, "http://$ip:$port", id, 1500)) "http://$ip:$port" else null } finally { gate.release() }
                    }
                }
                var hit: String? = null
                for (j in jobs) { val r = j.await(); if (r != null) { hit = r; break } }
                jobs.forEach { it.cancel() }
                hit
            }
        }

        private fun probe(client: OkHttpClient, base: String, id: String, timeoutMs: Long): Boolean = try {
            val c = client.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
            c.newCall(Request.Builder().url("$base/api/ping").build()).execute().use {
                // id "" = any Phone NAS (signing in without a QR code: we learn the id from the ping)
                it.isSuccessful && JSONObject(it.body?.string() ?: "{}").let { o -> o.optString("app") == "PhoneNAS" && (id.isEmpty() || o.optString("id") == id) }
            }
        } catch (_: Exception) {
            false
        }

        /** Try the fastest route first: same network → internet relay → join the NAS's offline hotspot. */
        /** Routes this NAS offers (from its QR code). */
        /** A Phone NAS found on this Wi-Fi (it announces itself). */
        data class Found(val name: String, val host: String, val port: Int, val id: String)

        /** List the Phone NAS devices on this Wi-Fi for [ms] milliseconds. */
        suspend fun discover(ctx: Context, ms: Long = 4000): List<Found> = withContext(Dispatchers.Main) {
            val nsd = ctx.getSystemService(Context.NSD_SERVICE) as android.net.nsd.NsdManager
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            val lock = wm.createMulticastLock("PhoneNAS:discover").apply { setReferenceCounted(false); try { acquire() } catch (_: Exception) {} }
            val found = java.util.concurrent.ConcurrentHashMap<String, Found>()
            val pending = java.util.concurrent.LinkedBlockingQueue<android.net.nsd.NsdServiceInfo>()
            val listener = object : android.net.nsd.NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(t: String) {}
                override fun onDiscoveryStopped(t: String) {}
                override fun onStartDiscoveryFailed(t: String, e: Int) {}
                override fun onStopDiscoveryFailed(t: String, e: Int) {}
                override fun onServiceLost(i: android.net.nsd.NsdServiceInfo) {}
                override fun onServiceFound(i: android.net.nsd.NsdServiceInfo) { pending.add(i) }
            }
            try {
                nsd.discoverServices(app.phonenas.NasService.NSD_TYPE, android.net.nsd.NsdManager.PROTOCOL_DNS_SD, listener)
                val end = System.currentTimeMillis() + ms
                while (System.currentTimeMillis() < end) {
                    val i = pending.poll()
                    if (i == null) { kotlinx.coroutines.delay(150); continue }
                    // resolve one at a time (older Android allows only one resolve at once)
                    val r = withTimeoutOrNull(2500) {
                        suspendCancellableCoroutine<android.net.nsd.NsdServiceInfo?> { cont ->
                            @Suppress("DEPRECATION")
                            nsd.resolveService(i, object : android.net.nsd.NsdManager.ResolveListener {
                                override fun onResolveFailed(s: android.net.nsd.NsdServiceInfo, e: Int) { if (cont.isActive) cont.resume(null) }
                                override fun onServiceResolved(s: android.net.nsd.NsdServiceInfo) { if (cont.isActive) cont.resume(s) }
                            })
                        }
                    } ?: continue
                    @Suppress("DEPRECATION")
                    val host = r.host?.hostAddress?.takeIf { it.contains('.') } ?: continue
                    val id = r.attributes["id"]?.let { String(it) }.orEmpty()
                    found[id.ifEmpty { host }] = Found(r.serviceName, host, r.port, id)
                }
            } catch (_: Exception) {
            } finally {
                try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}
                try { lock.release() } catch (_: Exception) {}
            }
            found.values.sortedBy { it.name.lowercase() }
        }

        fun routes(info: ConnectInfo): List<Route> = listOfNotNull(
            if (info.lan.isNotEmpty()) Route.LAN else null,
            if (info.ssid != null) Route.HOTSPOT else null,
            if (info.relay != null) Route.RELAY else null,
        )

        /** True if joining the NAS hotspot would drop this phone's current Wi-Fi (no dual Wi-Fi support). */
        fun hotspotDropsWifi(ctx: Context): Boolean {
            if (Build.VERSION.SDK_INT < 31) return true
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            return !wm.isStaConcurrencyForLocalOnlyConnectionsSupported
        }

        /**
         * Connect by the fastest route: same Wi-Fi → internet relay → the NAS's hotspot.
         * [only] forces one route (the user picked it, or we're failing over).
         */
        suspend fun connect(ctx: Context, info: ConnectInfo, only: Route? = null, skip: Route? = null, hotspotFirst: Boolean = false, step: (String) -> Unit): NasClient {
            val problems = ArrayList<String>()
            fun want(r: Route) = (only == null || only == r) && skip != r
            // First connection to this NAS: its own hotspot - it's always there (no router or internet needed) and it's
            // the fastest link. Later connections try the home Wi-Fi first (this device keeps its internet).
            var hotspotFirstTried = false
            if (hotspotFirst && only == null && info.ssid != null && !info.bridge && want(Route.HOTSPOT)) {
                hotspotFirstTried = true
                step("Joining the NAS's own Wi-Fi \"${info.ssid}\" - tap Connect if Android asks")
                when (val r = joinHotspot(ctx, info, step)) {
                    is HotspotResult.Ok -> return r.client
                    is HotspotResult.Fail -> { problems.add(r.reason); step("The NAS's Wi-Fi didn't answer (${r.reason}) - trying the home Wi-Fi") }
                }
            }
            if (want(Route.LAN) && info.lan.isNotEmpty()) {
                step("Looking for the NAS on this Wi-Fi…")
                // Bridge mode: the NAS's Mobile Hotspot address is tried first
                var lanIps = info.hotspotIp?.takeIf { info.bridge }?.let { b -> listOf(b) + (info.lan - b) } ?: info.lan
                if (info.bridge) {
                    // The Mobile Hotspot's address changes each time it's turned on: the NAS is the gateway of the Wi-Fi we're on.
                    val cm0 = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                    val gw = cm0.activeNetwork?.let { cm0.getLinkProperties(it) }?.let { lp ->
                        (listOfNotNull(if (Build.VERSION.SDK_INT >= 30) lp.dhcpServerAddress?.hostAddress else null) +
                            lp.routes.mapNotNull { it.gateway }.filter { it is Inet4Address && !it.isAnyLocalAddress }.map { it.hostAddress!! })
                    }.orEmpty()
                    lanIps = (lanIps + gw).distinct()
                }
                val lanBases = lanIps.map { "http://$it:${info.port}" }
                // Normally the default route reaches the NAS. But when Android sends apps over mobile data while Wi-Fi
                // shows connected (Samsung "Switch to mobile data", weak-Wi-Fi switching, a VPN), home addresses are
                // unreachable that way - so also try each Wi-Fi network directly.
                var lanHttp = baseHttp
                var lanNet: Network? = null
                var found = bestReachable(baseHttp, lanBases, info.id, 2500)
                if (found == null) {
                    val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                    @Suppress("DEPRECATION")
                    val wifiNets = cm.allNetworks.filter { n -> cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
                    for (n in wifiNets) {
                        val c = baseHttp.newBuilder().socketFactory(n.socketFactory).build()
                        val f = bestReachable(c, lanBases, info.id, 2500) ?: continue
                        found = f; lanHttp = c; lanNet = n
                        step("Found on this Wi-Fi ($f) - Android was sending this app over mobile data, using Wi-Fi directly")
                        break
                    }
                }
                found?.let {
                    step("Found on this Wi-Fi ($it)")
                    // The NAS reaches the router only on slow 2.4 GHz but runs its own hotspot on 5 GHz: go straight to it.
                    if (false && only == null && info.ssid != null && !info.bridge && want(Route.HOTSPOT)) {
                        val ping = withContext(Dispatchers.IO) {
                            try {
                                baseHttp.newCall(Request.Builder().url("$it/api/ping").build()).execute().use { r -> JSONObject(r.body?.string() ?: "{}") }
                            } catch (_: Exception) { JSONObject() }
                        }
                        val fast = Regex("5 GHz|6 GHz")
                        if (ping.optString("wifiBand") == "2.4 GHz" && fast.containsMatchIn(ping.optString("hotspotBand").ifEmpty { info.band })) {
                            step("The NAS is on slow 2.4 GHz Wi-Fi - joining its 5 GHz hotspot instead")
                            when (val r = joinHotspot(ctx, info, step)) {
                                is HotspotResult.Ok -> return r.client
                                is HotspotResult.Fail -> step("5 GHz hotspot didn't work (${r.reason}) - using this Wi-Fi")
                            }
                        }
                    }
                    val fwd = lanNet?.let { n -> val h = it.toHttpUrl(); try { LocalForwarder(n, h.host, h.port) } catch (_: Exception) { null } }
                    return NasClient(info, it, Route.LAN, lanHttp, forwarder = fwd, alternatives = lanBases - it)
                }
                // An idle NAS can answer slowly (its Wi-Fi dozes), and the router may have given it a new address:
                // ask again with more patience, then check every address on this Wi-Fi for this NAS.
                if (info.id.isNotEmpty()) {
                    step("Looking harder for the NAS on this Wi-Fi…")
                    val slow = bestReachable(baseHttp, lanBases, info.id, 7000)
                        ?: sweepForNas(ctx, info.id, info.port)
                    if (slow != null) {
                        step("Found on this Wi-Fi ($slow)")
                        return NasClient(info.copy(lan = (listOf(slow.toHttpUrl().host) + info.lan).distinct()), slow, Route.LAN, baseHttp,
                            alternatives = lanBases - slow)
                    }
                }
                problems.add("Not on the same Wi-Fi as the NAS (or the NAS phone's Wi-Fi address changed - scan its code again)")
            }
            // Bridge mode: join the NAS's Mobile Hotspot before falling back to the internet relay.
            var hotspotTried = false
            if (info.bridge && info.ssid != null && want(Route.HOTSPOT)) {
                hotspotTried = true
                step("Joining the NAS Bridge hotspot \"${info.ssid}\" - tap Connect if Android asks")
                when (val r = joinHotspot(ctx, info, step)) {
                    is HotspotResult.Ok -> return r.client
                    is HotspotResult.Fail -> problems.add(r.reason)
                }
            }
            info.relayBase?.takeIf { want(Route.RELAY) }?.let { rb ->
                step("Trying the internet relay…")
                if (withContext(Dispatchers.IO) { probe(baseHttp, rb, info.id, 12_000) }) {
                    step("Connected over the internet")
                    return NasClient(info, rb, Route.RELAY, baseHttp.newBuilder().readTimeout(90, TimeUnit.SECONDS).build())
                }
                problems.add("Internet relay unreachable")
            }
            if (hotspotTried || hotspotFirstTried) {
                // already tried above
            } else if (info.ssid != null && want(Route.HOTSPOT)) {
                step("Joining the NAS hotspot \"${info.ssid}\" - tap Connect if Android asks")
                when (val r = joinHotspot(ctx, info, step)) {
                    is HotspotResult.Ok -> return r.client
                    is HotspotResult.Fail -> problems.add(r.reason)
                }
            } else if (info.relay == null && info.lan.isEmpty()) {
                problems.add("The NAS has neither the offline hotspot nor internet access turned on")
            } else if (info.relay == null && info.ssid == null) {
                problems.add("This is a Wi-Fi code, so it only works on the same Wi-Fi as the NAS. Check the NAS is running, or scan its Hotspot code instead")
            }
            throw IOException(problems.joinToString("\n• ", prefix = "Couldn't reach ${info.name}:\n• "))
        }

        /**
         * Probe all addresses at once, then pick the best one that answered, in the given priority order
         * (not simply the fastest - e.g. the hotspot gateway beats a USB-tethering address that happens to answer).
         */
        suspend fun bestReachable(client: OkHttpClient, bases: List<String>, id: String, timeoutMs: Long): String? {
            if (bases.isEmpty()) return null
            return coroutineScope {
                val ok = bases.map { b -> async(Dispatchers.IO) { probe(client, b, id, timeoutMs) } }.map { it.await() }
                bases.firstOrNull { ok[bases.indexOf(it)] }
            }
        }

        private suspend fun firstReachable(client: OkHttpClient, bases: List<String>, id: String, timeoutMs: Long): String? {
            if (bases.isEmpty()) return null
            return coroutineScope {
                val jobs = bases.map { b -> async(Dispatchers.IO) { if (probe(client, b, id, timeoutMs)) b else null } }
                var result: String? = null
                val remaining = jobs.toMutableList()
                while (remaining.isNotEmpty() && result == null) {
                    val (job, value) = select { remaining.forEach { j -> j.onAwait { j to it } } }
                    remaining.remove(job)
                    result = value
                }
                remaining.forEach { it.cancel() }
                result
            }
        }

        private sealed class HotspotResult {
            class Ok(val client: NasClient) : HotspotResult()
            class Fail(val reason: String) : HotspotResult()
        }

        /** The strongest BSSID currently broadcasting [ssid] (null without Wi-Fi scan permission or if not seen). */
        private suspend fun currentBssid(ctx: Context, ssid: String, forceScan: Boolean = false): String? {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            // Only trust recent sightings: the hotspot's address changes whenever the NAS restarts it.
            fun look(maxAgeMs: Long): String? = try {
                val now = android.os.SystemClock.elapsedRealtime()
                @Suppress("DEPRECATION")
                wm.scanResults.filter { r ->
                    ((if (Build.VERSION.SDK_INT >= 33) r.wifiSsid?.toString()?.trim('"') else r.SSID) ?: "") == ssid &&
                        now - r.timestamp / 1000 < maxAgeMs
                }.maxWithOrNull(compareBy({ it.timestamp }, { it.level }))?.BSSID
            } catch (_: SecurityException) { null }
            if (!forceScan) look(20_000)?.let { return it }
            @Suppress("DEPRECATION") try { wm.startScan() } catch (_: Exception) {}
            kotlinx.coroutines.delay(4000)
            return look(if (forceScan) 6_000 else 60_000)
        }

        /**
         * Join the NAS's Wi-Fi Direct group as a Wi-Fi Direct CLIENT. Unlike joining it as an ordinary Wi-Fi network,
         * this runs alongside the phone's normal Wi-Fi: files go straight to the NAS while the home Wi-Fi (and its
         * internet) stays connected. Null if it isn't possible here (then the ordinary way is used).
         */
        @android.annotation.SuppressLint("MissingPermission")
        private suspend fun joinWifiDirect(ctx: Context, info: ConnectInfo, step: (String) -> Unit): HotspotResult? {
            if (Build.VERSION.SDK_INT < 29) return null
            val ssid = info.ssid ?: return null
            val pass = info.pass
            if (info.bridge || !ssid.startsWith("DIRECT-") || pass.isNullOrEmpty()) return null
            val app = ctx.applicationContext
            val mgr = app.getSystemService(Context.WIFI_P2P_SERVICE) as? android.net.wifi.p2p.WifiP2pManager ?: return null
            val ch = mgr.initialize(app, android.os.Looper.getMainLooper(), null) ?: return null
            fun leave() {
                try { mgr.removeGroup(ch, null) } catch (_: Exception) {}
                try { ch.close() } catch (_: Exception) {}
            }
            suspend fun action(block: (android.net.wifi.p2p.WifiP2pManager.ActionListener) -> Unit): Boolean =
                suspendCancellableCoroutine { c ->
                    block(object : android.net.wifi.p2p.WifiP2pManager.ActionListener {
                        override fun onSuccess() { if (c.isActive) c.resume(true) }
                        override fun onFailure(reason: Int) { if (c.isActive) c.resume(false) }
                    })
                }
            try {
                val g0 = withContext(Dispatchers.Main) {
                    suspendCancellableCoroutine<android.net.wifi.p2p.WifiP2pGroup?> { c -> mgr.requestGroupInfo(ch) { if (c.isActive) c.resume(it) } }
                }
                val already = g0 != null && !g0.isGroupOwner && g0.networkName == ssid
                if (g0 != null && !already) {
                    if (g0.isGroupOwner) { try { ch.close() } catch (_: Exception) {}; return null } // this phone runs its own hotspot
                    withContext(Dispatchers.Main) { action { mgr.removeGroup(ch, it) } }
                    kotlinx.coroutines.delay(1000)
                }
                if (!already) {
                    step("Connecting straight to the NAS - your Wi-Fi and internet stay on…")
                    val cfg = android.net.wifi.p2p.WifiP2pConfig.Builder().setNetworkName(ssid).setPassphrase(pass)
                        .enablePersistentMode(false).build()
                    if (!withContext(Dispatchers.Main) { action { mgr.connect(ch, cfg, it) } }) { leave(); return null }
                }
                var go: String? = null
                for (i in 0 until 40) { // up to ~20 s
                    val ci = withContext(Dispatchers.Main) {
                        suspendCancellableCoroutine<android.net.wifi.p2p.WifiP2pInfo?> { c -> mgr.requestConnectionInfo(ch) { if (c.isActive) c.resume(it) } }
                    }
                    if (ci != null && ci.groupFormed && !ci.isGroupOwner && ci.groupOwnerAddress != null) { go = ci.groupOwnerAddress.hostAddress; break }
                    kotlinx.coroutines.delay(500)
                }
                if (go == null) { leave(); return null }
                val bases = (listOf(go) + listOfNotNull(info.hotspotIp)).distinct().map { "http://$it:${info.port}" }
                var found: String? = null
                for (i in 0 until 8) {
                    found = bestReachable(baseHttp, bases, info.id, 2000)
                    if (found != null) break
                    kotlinx.coroutines.delay(500)
                }
                if (found == null) { leave(); return null }
                step("Connected straight to the NAS ($found) - your Wi-Fi and internet stay on")
                return HotspotResult.Ok(NasClient(info, found, Route.HOTSPOT, baseHttp, { leave() }, null, bases - found))
            } catch (_: SecurityException) {
                try { ch.close() } catch (_: Exception) {}
                return null
            } catch (e: Exception) {
                leave()
                if (e is kotlinx.coroutines.CancellationException) throw e
                return null
            }
        }

        /** Android 9 and older: the app joins the hotspot itself, then finds the NAS on it. */
        private suspend fun joinHotspotLegacy(ctx: Context, info: ConnectInfo, step: (String) -> Unit): HotspotResult {
            val ssid = info.ssid ?: return HotspotResult.Fail("No hotspot in this code")
            step("Joining the NAS hotspot \"$ssid\"…")
            if (!LegacyWifi.join(ctx, ssid, info.pass)) return HotspotResult.Fail("Couldn't join \"$ssid\" - pick it in Wi-Fi settings")
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            for (i in 0 until 30) {
                kotlinx.coroutines.delay(1000)
                @Suppress("DEPRECATION")
                val n = cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true } ?: continue
                val gw = cm.getLinkProperties(n)?.routes?.mapNotNull { it.gateway }?.firstOrNull { it is Inet4Address && !it.isAnyLocalAddress }?.hostAddress
                val bases = (listOfNotNull(gw, info.hotspotIp) + info.lan).distinct().map { "http://$it:${info.port}" }
                // the hotspot may have no internet: talk to the NAS over that Wi-Fi network explicitly
                val client = baseHttp.newBuilder().socketFactory(n.socketFactory).build()
                val found = bestReachable(client, bases, info.id, 2000) ?: continue
                step("Connected through the hotspot ($found)")
                val host = found.toHttpUrl()
                val fwd = try { LocalForwarder(n, host.host, host.port) } catch (_: Exception) { null }
                return HotspotResult.Ok(NasClient(info, found, Route.HOTSPOT, client, {}, fwd, bases - found))
            }
            return HotspotResult.Fail("Joined \"$ssid\" but the NAS didn't answer")
        }

        private suspend fun joinHotspot(ctx: Context, info: ConnectInfo, step: (String) -> Unit): HotspotResult {
            // Best: Wi-Fi Direct client - keeps this phone on its home Wi-Fi at the same time.
            joinWifiDirect(ctx, info, step)?.let { return it }
            if (Build.VERSION.SDK_INT < 29) return joinHotspotLegacy(ctx, info, step)
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            // WPA2/WPA3 transition hotspots accept either; WPA3-only needs SAE.
            val attempts = when (info.sec) {
                0 -> listOf(0)
                2 -> listOf(2)
                3 -> listOf(1, 2)
                else -> listOf(1)
            }
            var lastReason = "The NAS hotspot wasn't found nearby (is the NAS phone close and NAS Mode on?)"
            // A Wi-Fi Direct hotspot gets a new BSSID every time it starts. Android remembers an earlier "Connect"
            // approval by name, skips its dialog, then waits for the OLD BSSID forever. Asking for the BSSID it has
            // right now avoids that (a fresh approval dialog, or a direct connect). Without one we try by name too.
            step("Looking for the NAS's Wi-Fi \"${info.ssid}\"…")
            val bssid = currentBssid(ctx, info.ssid!!)
            val tries = ArrayDeque(attempts.flatMap { sec -> listOfNotNull(bssid?.let { sec to it }, sec to null) })
            var rescanned = false
            while (tries.isNotEmpty()) {
                val (sec, pin) = tries.removeFirst()
                val t0 = System.currentTimeMillis()
                val b = WifiNetworkSpecifier.Builder().setSsid(info.ssid!!)
                pin?.let { try { b.setBssid(android.net.MacAddress.fromString(it)) } catch (_: Exception) {} }
                when (sec) {
                    1 -> b.setWpa2Passphrase(info.pass ?: "")
                    2 -> b.setWpa3Passphrase(info.pass ?: "")
                }
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(b.build())
                    .build()
                var callback: ConnectivityManager.NetworkCallback? = null
                val network: Network? = withTimeoutOrNull(if (pin == null && bssid != null) 15_000L else 45_000L) {
                    suspendCancellableCoroutine<Network?> { cont ->
                        val cb = object : ConnectivityManager.NetworkCallback() {
                            override fun onAvailable(network: Network) { if (cont.isActive) cont.resume(network) }
                            override fun onUnavailable() { if (cont.isActive) cont.resume(null) }
                        }
                        callback = cb
                        cm.requestNetwork(request, cb)
                    }
                }
                val cb = callback
                if (network == null) {
                    cb?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }
                    if (!rescanned && System.currentTimeMillis() - t0 < 15_000) {
                        // Failed at once: usually Android used an old sighting of the hotspot (it gets a new address
                        // whenever the NAS restarts it). Scan again and retry once with what's there now.
                        rescanned = true
                        step("Looking for the NAS's Wi-Fi again…")
                        tries.addFirst(sec to currentBssid(ctx, info.ssid!!, forceScan = true))
                    }
                    lastReason = if (info.bridge)
                        "Couldn't join the Mobile Hotspot \"${info.ssid}\". Check its hotspot is on, and that the name and password in Phone NAS (NAS Mode → Bridge mode) are exactly the same as in the phone's hotspot settings - then scan the new QR code."
                    else "Couldn't join the hotspot \"${info.ssid}\". If the NAS restarted, its hotspot name changed - scan its QR code again."
                    continue
                }
                step("Joined the hotspot - looking for the NAS…")
                val client = baseHttp.newBuilder().socketFactory(network.socketFactory).build()
                // The NAS is the hotspot's gateway, which is more reliable than the IPs baked into the QR.
                val targets = LinkedHashSet<String>()
                cm.getLinkProperties(network)?.let { lp ->
                    if (Build.VERSION.SDK_INT >= 30) lp.dhcpServerAddress?.hostAddress?.let { targets.add(it) }
                    lp.routes.mapNotNull { it.gateway }.filter { it is Inet4Address && !it.isAnyLocalAddress }
                        .forEach { targets.add(it.hostAddress!!) }
                }
                info.hotspotIp?.let { targets.add(it) }
                targets.addAll(info.lan)
                val bases = targets.map { "http://$it:${info.port}" }
                var found: String? = null
                for (i in 0 until 8) {
                    found = bestReachable(client, bases, info.id, 2000)
                    if (found != null) break
                }
                if (found == null) {
                    cb?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }
                    return HotspotResult.Fail("Joined the hotspot but the NAS didn't answer (tried ${targets.joinToString()})")
                }
                step("Connected through the hotspot ($found)")
                val host = found.toHttpUrl()
                val fwd = try { LocalForwarder(network, host.host, host.port) } catch (_: Exception) { null }
                return HotspotResult.Ok(NasClient(info, found, Route.HOTSPOT, client, {
                    cb?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }
                }, fwd, bases - found))
            }
            return HotspotResult.Fail(lastReason)
        }
    }
}

/**
 * Other apps can't use our private hotspot network, so a loopback port pipes their connections
 * (e.g. a video player streaming a file) through it.
 */
class LocalForwarder(private val network: Network, @Volatile private var host: String, @Volatile private var targetPort: Int) {
    fun retarget(h: String, p: Int) { host = h; targetPort = p }

    private val server = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
    val port: Int = server.localPort

    init {
        Thread({
            while (!server.isClosed) {
                val c = try { server.accept() } catch (_: Exception) { break }
                Thread({ bridge(c) }, "nas-fwd").start()
            }
        }, "nas-fwd-accept").start()
    }

    private fun bridge(client: java.net.Socket) {
        try {
            val remote = network.socketFactory.createSocket()
            remote.tcpNoDelay = true; client.tcpNoDelay = true
            remote.connect(java.net.InetSocketAddress(host, targetPort), 5000)
            Thread({ pipe(remote.getInputStream(), client.getOutputStream(), client, remote) }, "nas-fwd-down").start()
            pipe(client.getInputStream(), remote.getOutputStream(), client, remote)
        } catch (_: Exception) {
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun pipe(i: InputStream, o: OutputStream, a: java.net.Socket, b: java.net.Socket) {
        try {
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = i.read(buf)
                if (n < 0) break
                o.write(buf, 0, n)
                o.flush()
            }
        } catch (_: Exception) {
        } finally {
            try { a.close() } catch (_: Exception) {}
            try { b.close() } catch (_: Exception) {}
        }
    }

    fun close() {
        try { server.close() } catch (_: Exception) {}
    }
}
