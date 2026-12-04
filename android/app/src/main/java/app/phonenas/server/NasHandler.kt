package app.phonenas.server

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Base64
import app.phonenas.BuildConfig
import app.phonenas.NasConfig
import app.phonenas.NasState
import app.phonenas.storage.Entry
import app.phonenas.storage.NasStorage
import app.phonenas.storage.SafStorage
import app.phonenas.storage.StorageException
import org.json.JSONArray
import org.json.JSONObject
import java.io.FilterInputStream
import java.io.InputStream
import java.net.URLEncoder
import java.security.MessageDigest

class NasHandler(
    private val ctx: Context,
    private val cfg: NasConfig,
    private val storage: NasStorage,
) : Handler {
    private val webDav = WebDav(storage, this)
    private val indexHtml: ByteArray by lazy { ctx.assets.open("web/index.html").use { it.readBytes() } }

    override fun handle(req: HttpRequest): HttpResponse {
        val t0 = System.nanoTime()
        return try {
            route(req).also { r -> if (BuildConfig.DEBUG) android.util.Log.d("NasTime", "${req.method} ${req.path.substringAfterLast('/')} range=${req.header("range")} ua=${req.header("user-agent")?.take(40)} -> ${r.status} ${r.headers["Content-Range"] ?: ""} len=${r.length} ${(System.nanoTime() - t0) / 1_000_000} ms") }
        } catch (e: StorageException) {
            HttpResponse.json(JSONObject().put("error", e.message).toString(), e.status)
        } catch (e: SecurityException) {
            HttpResponse.json(JSONObject().put("error", "Storage permission lost - re-pick the folder on the NAS").toString(), 503)
        }
    }

    private fun route(req: HttpRequest): HttpResponse {
        val p = req.path
        app.phonenas.NasActivity.touch()
        if (p.startsWith("/api/") || p.startsWith("/dav")) NasState.seen(req.remote)
        when {
            p == "/" || p == "/index.html" -> if (req.method == "GET" || req.method == "HEAD") return webUi()
            p == "/api/ping" -> return HttpResponse.json(
                JSONObject().put("ok", true).put("app", "PhoneNAS").put("id", cfg.nasId).put("name", cfg.name)
                    .put("auth", if (cfg.hasAccount) "account" else "key")
                    // internet through the NAS: a web proxy on the next port (for computers on the hotspot)
                    .apply { if (cfg.shareInternet) put("proxy", cfg.port + 1) }
                    // a VPN on the NAS phone: devices using the relay above browse through it
                    .put("vpn", app.phonenas.NasService.vpnActive(ctx))
                    // How the NAS itself is connected to the router: clients use it to pick the fastest route.
                    .put("wifiBand", wifiBand()).put("hotspotBand", NasState.status.value.hotspotBand).toString(),
            )
            p == "/api/login" && req.method == "POST" -> return login(req)
            p == "/api/hotspotkey" -> return hotspotKey(req)
            p == "/favicon.ico" -> return HttpResponse(404)
        }
        // Player-friendly stream links for MX Player/VLC: /s/<session>/<path/to/film.mkv>.
        // The link ends in the real filename (players use it for the title and format) and every
        // seek is a plain range request.
        if (p.startsWith("/s/") && (req.method == "GET" || req.method == "HEAD")) {
            val rest = p.removePrefix("/s/")
            val token = rest.substringBefore('/')
            val filePath = SafStorage.normalize(rest.substringAfter('/', ""))
            if (!streamTokenOk(token)) return unauthorized(false)
            app.phonenas.NasActivity.touch()
            return serveFile(req, filePath, false)
        }
        // Windows/macOS probe the server root with OPTIONS/PROPFIND before mapping /dav.
        if (p == "/dav" || p.startsWith("/dav/") || (p == "/" && req.method in listOf("OPTIONS", "PROPFIND"))) {
            if (!authed(req)) return unauthorized(true)
            val sub = if (p.startsWith("/dav")) p.removePrefix("/dav") else "/"
            return webDav.handle(req, sub.ifEmpty { "/" })
        }
        if (!p.startsWith("/api/")) return HttpResponse.text(404, "Not found")
        if (!authed(req)) return unauthorized(false)
        val path = req.query["path"]?.let { SafStorage.normalize(it) } ?: "/"
        return when ("${req.method} ${p.removePrefix("/api/")}") {
            "POST logout" -> { sessionOf(req)?.let { cfg.endSession(it) }; ok().header("Set-Cookie", "nask=; Path=${req.prefix}/; Max-Age=0") }
            "GET info" -> info()
            "GET connectinfo" -> connectInfo()
            "GET nassettings" -> {
                val st = NasState.status.value
                val v = app.phonenas.bench.NasBench.vitals(ctx, storage)
                HttpResponse.json(JSONObject()
                    .put("name", cfg.name).put("version", BuildConfig.VERSION_NAME).put("user", cfg.username).put("hasAccount", cfg.hasAccount)
                    .put("free", v.sharedFree).put("total", v.sharedTotal).put("devices", NasState.activeClients(st))
                    .put("battery", v.batteryPct).put("charging", v.charging).put("tempC", v.batteryTempC)
                    .put("smartSleep", cfg.smartSleep).put("sleepAfterMin", cfg.sleepAfterMin).put("autoFullSpeed", cfg.autoFullSpeed).put("autostart", cfg.autostart)
                    .put("hotspot", cfg.hotspot).put("fastHotspot", cfg.fastHotspot).put("hotspotOffOnWifi", cfg.hotspotOffOnWifi)
                    .put("hotspotUsesAccount", cfg.hotspotUsesAccount)
                    .put("bridge", cfg.bridge).put("bridgeSsid", cfg.bridgeSsid).put("bridgeOn", st.bridgeIp != null)
                    .put("lan", JSONArray(st.lanIps.filter { it != st.hotspotIp }))
                    .put("hotspotName", st.hotspotSsid ?: cfg.p2pName).put("hotspotPass", st.hotspotPass ?: cfg.p2pPass)
                    .put("hotspotBand", st.hotspotBand).put("hotspotOn", st.hotspotSsid != null).put("custom", cfg.hotspotCustomName.isNotEmpty())
                    .put("wifiBand", app.phonenas.NasService.routerBand(ctx))
                    .put("savedWifi", JSONArray(cfg.savedWifi.keys.toList()))
                    .put("networks", JSONArray().apply { app.phonenas.NasService.wifiScan(ctx).forEach { (n, f) -> put(JSONObject().put("ssid", n).put("freq", f)) } })
                    .toString())
            }
            "POST hotspotconfig" -> {
                val b = try { JSONObject(String(req.body.readBytes().take(8192).toByteArray())) } catch (_: Exception) { JSONObject() }
                if (b.optBoolean("reset")) {
                    cfg.hotspotCustomName = ""; cfg.hotspotCustomPass = null
                } else {
                    val name = cfg.hotspotNameFor(b.optString("name"))
                    val pw = b.optString("pass")
                    if (name.length <= 10) throw StorageException(400, "Type a hotspot name")
                    if (pw.length !in 8..63) throw StorageException(400, "The hotspot password must be 8-63 characters")
                    cfg.hotspotCustomName = name; cfg.hotspotCustomPass = pw
                }
                log(req, "Changed the hotspot name/password")
                // restart after the answer has gone out (the caller may be connected through this hotspot)
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ app.phonenas.NasService.restartHotspot(ctx) }, 1500)
                HttpResponse.json(JSONObject().put("ok", true).put("ssid", cfg.p2pName).put("pass", cfg.p2pPass).toString())
            }
            "POST account" -> {
                // Change (or create) the NAS username/password from a connected device. Changing needs the current password.
                val b = try { JSONObject(String(req.body.readBytes().take(8192).toByteArray())) } catch (_: Exception) { JSONObject() }
                val newUser = b.optString("user").trim().ifEmpty { cfg.username.ifEmpty { "admin" } }
                val newPass = b.optString("pass")
                if (cfg.hasAccount && !cfg.checkPassword(cfg.username, b.optString("current"))) throw StorageException(403, "The current password is wrong")
                if (!cfg.hasAccount && newPass.isEmpty()) throw StorageException(400, "Choose a password")
                if (newPass.isNotEmpty() && newPass.length < 8) throw StorageException(400, "The password must be at least 8 characters")
                if (newPass.isNotEmpty()) cfg.setAccount(newUser, newPass) else cfg.renameUser(newUser)
                val token = cfg.newSession()
                log(req, "Changed the NAS account (user $newUser)")
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ app.phonenas.NasService.restartHotspot(ctx) }, 1500)
                HttpResponse.json(JSONObject().put("ok", true).put("token", token).put("user", newUser)
                    .put("ssid", cfg.p2pName).put("pass", cfg.p2pPass).toString())
            }
            "POST nassetting" -> {
                val b = try { JSONObject(String(req.body.readBytes().take(8192).toByteArray())) } catch (_: Exception) { JSONObject() }
                val v = b.opt("value")
                val restart = when (b.optString("key")) {
                    "name" -> { cfg.name = b.optString("value").trim().ifEmpty { cfg.name }; "nas" }
                    "smartSleep" -> { cfg.smartSleep = v == true; "" }
                    "sleepAfterMin" -> { cfg.sleepAfterMin = b.optInt("value", 5).coerceIn(1, 240); "" }
                    "autoFullSpeed" -> { cfg.autoFullSpeed = v == true; "" }
                    "autostart" -> { cfg.autostart = v == true; "" }
                    "hotspot" -> { cfg.hotspot = v == true; if (v == true) cfg.bridge = false; "nas" }
                    "fastHotspot" -> { cfg.fastHotspot = v == true; "hotspot" }
                    "hotspotOffOnWifi" -> { cfg.hotspotOffOnWifi = v == true; "hotspot" }
                    "hotspotUsesAccount" -> { cfg.hotspotUsesAccount = v == true; "hotspot" }
                    "bridge" -> {
                        cfg.bridge = v == true
                        if (v == true) { cfg.hotspot = false; b.optString("ssid").takeIf { it.isNotBlank() }?.let { cfg.bridgeSsid = it }; b.optString("pass").takeIf { it.isNotEmpty() }?.let { cfg.bridgePass = it } }
                        "nas"
                    }
                    else -> throw StorageException(400, "Unknown setting")
                }
                log(req, "Changed NAS setting ${b.optString("key")}")
                val h = android.os.Handler(android.os.Looper.getMainLooper())
                when (restart) {
                    "hotspot" -> h.postDelayed({ app.phonenas.NasService.restartHotspot(ctx) }, 1500)
                    "nas" -> h.postDelayed({ app.phonenas.NasService.stop(ctx); h.postDelayed({ app.phonenas.NasService.start(ctx) }, 1500) }, 1500)
                }
                HttpResponse.json(JSONObject().put("ok", true).put("restarting", restart.isNotEmpty()).toString())
            }
            "POST forgetwifi" -> {
                val b = try { JSONObject(String(req.body.readBytes().take(8192).toByteArray())) } catch (_: Exception) { JSONObject() }
                app.phonenas.NasService.forgetWifi(ctx, b.optString("ssid"))
                log(req, "Forgot Wi-Fi ${b.optString("ssid")}")
                ok()
            }
            "POST joinwifi" -> {
                val b = try { JSONObject(String(req.body.readBytes().take(8192).toByteArray())) } catch (_: Exception) { JSONObject() }
                val ssid = b.optString("ssid").trim()
                if (ssid.isEmpty()) throw StorageException(400, "Choose a Wi-Fi network")
                log(req, "Asked the NAS to join Wi-Fi $ssid")
                HttpResponse.json(JSONObject().put("ok", true).put("message", app.phonenas.NasService.joinWifi(ctx, ssid, b.optString("pass"))).toString())
            }
            "GET drives" -> {
                // each shared drive: kind, space and measured write speed (phones warn before saving to a slow one)
                val arr = JSONArray()
                (storage as? app.phonenas.storage.VolumesStorage)?.drives()?.forEach { d ->
                    arr.put(JSONObject().put("name", d.name).put("kind", d.kind).put("free", d.free).put("total", d.total)
                        .put("writeMBs", app.phonenas.storage.DriveSpeed.get(ctx, d) ?: 0))
                }
                HttpResponse.json(JSONObject().put("drives", arr).toString())
            }
            "GET specs" -> HttpResponse.json(app.phonenas.bench.NasBench.toJson(ctx, storage).toString())
            "GET list" -> list(req, path)
            "GET albums" -> albums(req, path, req.query["refresh"] == "1")
            "GET file", "HEAD file" -> serveFile(req, path, req.query["dl"] == "1")
            "PUT file", "POST file" ->
                if (req.query["total"] != null) uploadChunk(req, safePath(path), req.query["overwrite"] != "0")
                else upload(req, safePath(path), req.query["overwrite"] != "0")
            "GET partial" -> {
                val total = req.query["total"]?.toLongOrNull() ?: throw StorageException(400, "total missing")
                HttpResponse.json(JSONObject().put("size", storage.stat(partialOf(safePath(path), total))?.size ?: 0L).toString())
            }
            "GET thumb" -> thumb(path, req.query["s"]?.toIntOrNull() ?: 256)
            "POST mkdir" -> { storage.mkdir(safePath(path)); log(req, "Created folder $path"); ok() }
            "POST delete" -> { storage.delete(path); log(req, "Deleted $path"); ok() }
            "POST rename" -> {
                val np = storage.rename(path, safeName(req.query["name"] ?: throw StorageException(400, "name missing")))
                log(req, "Renamed $path → $np")
                HttpResponse.json(JSONObject().put("ok", true).put("path", np).toString())
            }
            "POST move", "POST copy" -> {
                val copy = p.endsWith("/copy")
                var to = safePath(SafStorage.normalize(req.query["to"] ?: throw StorageException(400, "to missing")))
                if (to == path) throw StorageException(409, "It's already there")
                // conflict=rename: keep both - "name (1)", "name (2)"... instead of failing or replacing
                if (req.query["conflict"] == "rename" && runCatching { storage.stat(to) }.getOrNull() != null) to = freeName(to)
                val overwrite = req.query["overwrite"] == "1"
                if (copy) storage.copy(path, to, overwrite) else storage.move(path, to, overwrite)
                log(req, (if (copy) "Copied " else "Moved ") + "$path → $to")
                HttpResponse.json(JSONObject().put("ok", true).put("path", to).toString())
            }
            else -> HttpResponse.json("""{"error":"Unknown endpoint"}""", 404)
        }
    }

    private fun ok() = HttpResponse.json("""{"ok":true}""")

    /**
     * Names Android's shared storage refuses: line breaks/tabs/control characters and ? : * " < > | (a folder with
     * them can be made, but nothing can be created inside it - EPERM). New files and folders get safe names instead:
     * control characters become spaces, the others "_". Existing names are left alone.
     */
    private fun safeName(n: String): String {
        // valid names are left exactly as they are; a run of control characters becomes one space
        val s = n.replace(Regex("[\u0000-\u001F\u007F]+"), " ").map { c -> if (c in "?:*\"<>|\\") '_' else c }.joinToString("")
        return s.ifEmpty { "_" }
    }
    private fun safePath(p: String): String = "/" + SafStorage.split(p).joinToString("/") { safeName(it) }

    fun log(req: HttpRequest, msg: String) = NasState.log("$msg  (${if (req.via == "relay") "internet" else req.remote})")

    // ---------------- auth ----------------
    // Clients sign in with the NAS account (username + password) and get a session token.
    // WebDAV clients send the username/password on every request (HTTP Basic).

    private val basicOk = java.util.concurrent.ConcurrentHashMap<String, Long>() // hash(user:pass) -> verified at
    private val failures = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Long>>() // ip -> (count, lockedUntil)

    private fun sessionOf(req: HttpRequest): String? {
        req.header("authorization")?.let { a -> if (a.startsWith("Bearer ", true)) return a.substring(7).trim() }
        req.query["k"]?.let { return it }
        req.header("cookie")?.split(';')?.forEach { c -> val kv = c.trim(); if (kv.startsWith("nask=")) return kv.substring(5) }
        return null
    }

    private fun basicCreds(req: HttpRequest): Pair<String, String>? {
        val a = req.header("authorization") ?: return null
        if (!a.startsWith("Basic ", true)) return null
        val dec = try { String(Base64.decode(a.substring(6).trim(), Base64.DEFAULT)) } catch (_: Exception) { return null }
        val i = dec.indexOf(':')
        return if (i < 0) null else dec.substring(0, i) to dec.substring(i + 1)
    }

    private fun lockedOut(ip: String): Boolean = (failures[ip]?.second ?: 0) > System.currentTimeMillis()

    private fun recordFailure(ip: String) {
        val (n, _) = failures[ip] ?: (0 to 0L)
        val count = n + 1
        // 5 wrong passwords -> locked for 30 s, doubling each further miss (max 15 min).
        val lock = if (count >= 5) System.currentTimeMillis() + minOf(30_000L shl (count - 5).coerceAtMost(5), 900_000L) else 0L
        failures[ip] = count to lock
        if (count == 5) NasState.log("Too many wrong passwords from ${ip} - locked for a while")
    }

    private fun passwordOk(req: HttpRequest, user: String, pass: String): Boolean {
        val key = app.phonenas.sha256("$user\u0000$pass\u0000${cfg.username}")
        val seen = basicOk[key]
        if (seen != null && System.currentTimeMillis() - seen < 600_000) return true
        if (lockedOut(req.remote)) return false
        val ok = cfg.checkPassword(user, pass)
        if (ok) { basicOk[key] = System.currentTimeMillis(); failures.remove(req.remote) } else recordFailure(req.remote)
        return ok
    }

    private fun keyOk(k: String) = cfg.loginSkipped && MessageDigest.isEqual(k.toByteArray(), cfg.token.toByteArray())

    private fun streamTokenOk(t: String) = if (cfg.hasAccount) cfg.validSession(t) else keyOk(t)

    fun authed(req: HttpRequest): Boolean {
        if (!cfg.hasAccount) {
            // Quick access: the QR's access key (any username + key as password for WebDAV).
            if (!cfg.loginSkipped) return false
            basicCreds(req)?.let { return keyOk(it.second) }
            return sessionOf(req)?.let { keyOk(it) } == true
        }
        basicCreds(req)?.let { (u, p) -> return passwordOk(req, u, p) }
        return sessionOf(req)?.let { cfg.validSession(it) } == true
    }

    private fun unauthorized(basic: Boolean): HttpResponse {
        val r = HttpResponse.json("""{"error":"Sign in required"}""", 401)
        if (basic) r.header("WWW-Authenticate", "Basic realm=\"PhoneNAS\", charset=\"UTF-8\"")
        return r
    }

    /** POST /api/login with Basic auth or {"user","pass"} -> session token (+ cookie for browsers). */
    private fun login(req: HttpRequest): HttpResponse {
        if (!cfg.hasAccount) {
            // Quick access: exchange the access key for the cookie browsers use.
            val k = try { JSONObject(String(req.body.readBytes().take(8192).toByteArray())).optString("key") } catch (_: Exception) { "" }
            if (!keyOk(k)) return HttpResponse.json("""{"error":"Wrong access key"}""", 401)
            val secure = if (req.via == "relay") "; Secure" else ""
            return HttpResponse.json(JSONObject().put("ok", true).put("token", k).toString())
                .header("Set-Cookie", "nask=$k; Path=${req.prefix}/; Max-Age=31536000; HttpOnly; SameSite=Lax$secure")
        }
        if (lockedOut(req.remote)) return HttpResponse.json("""{"error":"Too many wrong passwords. Try again in a few minutes."}""", 429)
        var creds = basicCreds(req)
        if (creds == null) {
            val body = try { JSONObject(String(req.body.readBytes().take(8192).toByteArray())) } catch (_: Exception) { JSONObject() }
            creds = body.optString("user") to body.optString("pass")
        }
        if (!passwordOk(req, creds.first, creds.second)) {
            return HttpResponse.json("""{"error":"Wrong username or password"}""", 401)
        }
        val token = cfg.newSession()
        log(req, "Signed in: ${creds.first}")
        val secure = if (req.via == "relay") "; Secure" else ""
        return HttpResponse.json(JSONObject().put("ok", true).put("token", token).put("name", cfg.name).toString())
            .header("Set-Cookie", "nask=$token; Path=${req.prefix}/; Max-Age=31536000; HttpOnly; SameSite=Lax$secure")
    }

    // ---------------- endpoints ----------------

    private fun webUi() = HttpResponse(200, Body.Bytes(indexHtml))
        .header("Content-Type", "text/html; charset=utf-8")
        .header("Cache-Control", "no-cache")

    private fun wifiBand(): String = app.phonenas.NasService.routerBand(ctx)

    /**
     * No account (skipped): a device that joined the NAS hotspot gets the access key, so "Find a NAS nearby" works
     * with nothing to type - joining the hotspot needed its password, just like scanning the QR code.
     */
    private fun hotspotKey(req: HttpRequest): HttpResponse {
        val hip = NasState.status.value.hotspotIp
        val onHotspot = hip != null && req.remote.removePrefix("::ffff:").substringBeforeLast('.') == hip.substringBeforeLast('.')
        if (cfg.hasAccount || !cfg.loginSkipped || !onHotspot) return HttpResponse.json("""{"error":"Sign in required"}""", 401)
        return HttpResponse.json(JSONObject().put("ok", true).put("key", cfg.token).put("name", cfg.name).put("id", cfg.nasId).toString())
    }

    /**
     * Everything a signed-in device needs to reach this NAS later by any route - so signing in once with the
     * username & password (no QR code) is enough to use Wi-Fi AND the hotspot. The session token isn't included.
     */
    private fun connectInfo(): HttpResponse {
        val st = NasState.status.value
        val routerIps = st.lanIps.filter { it != st.hotspotIp }
        val ci = if (cfg.bridge) app.phonenas.ConnectInfo(
            name = cfg.name, id = cfg.nasId, token = "", port = st.port, user = cfg.username,
            lan = (listOfNotNull(st.bridgeIp) + routerIps.filter { it != st.bridgeIp }).distinct(), relay = null, ssid = cfg.bridgeSsid.ifEmpty { null }, pass = cfg.bridgePass,
            sec = 3, hotspotIp = st.bridgeIp, bridge = true,
        ) else app.phonenas.ConnectInfo(
            name = cfg.name, id = cfg.nasId, token = "", port = st.port, user = cfg.username,
            lan = routerIps, relay = if (cfg.relayEnabled && cfg.relayUrl.isNotEmpty()) cfg.relayUrl else null,
            ssid = st.hotspotSsid, pass = st.hotspotPass, sec = st.hotspotSec, hotspotIp = st.hotspotIp, band = st.hotspotBand,
        )
        // The house Wi-Fi too (its password only if the NAS joined it through Phone NAS) - this is signed-in only.
        val house = app.phonenas.NasService.homeSsid(ctx)
        val withHouse = if (house == null) ci else ci.copy(houseSsid = house, housePass = cfg.savedWifi[house])
        return HttpResponse.json(withHouse.toJson().toString())
    }

    private fun info(): HttpResponse {
        val (free, total) = storage.space()
        return HttpResponse.json(
            JSONObject()
                .put("name", cfg.name).put("id", cfg.nasId).put("version", BuildConfig.VERSION_NAME)
                .put("label", storage.label).put("free", free).put("total", total)
                .apply {
                    ctx.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))?.let { b ->
                        val l = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1); val sc = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
                        if (l >= 0) put("battery", l * 100 / sc)
                        put("charging", b.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0)
                    }
                }.toString(),
        )
    }

    private fun list(req: HttpRequest, path: String): HttpResponse {
        val items = storage.list(path).filter { !it.name.endsWith(PARTIAL) }
            .sortedWith(compareBy<Entry> { !it.isDir }.thenComparator { a, b -> app.phonenas.ui.NaturalOrder.compare(a.name, b.name) })
        val arr = JSONArray()
        for (e in items) arr.put(
            JSONObject().put("name", e.name).put("dir", e.isDir).put("size", e.size)
                .put("mtime", e.mtime).put("mime", e.mime),
        )
        return gzipIfBig(req, HttpResponse.json(JSONObject().put("path", path).put("items", arr).toString()))
    }

    private class AlbumScan(val at: Long, val json: String)
    private val albumCache = java.util.concurrent.ConcurrentHashMap<String, AlbumScan>()

    /**
     * Gallery: every folder under [root] that directly holds photos or videos = one album (name, count, newest
     * picture as cover). Hidden folders, Android/ app data and the RAID pool's raw copies are skipped. The scan
     * is cached for a few minutes; ?refresh=1 rescans.
     */
    private fun albums(req: HttpRequest, root: String, refresh: Boolean): HttpResponse {
        albumCache[root]?.takeIf { !refresh && System.currentTimeMillis() - it.at < 3 * 60_000 }?.let {
            return gzipIfBig(req, HttpResponse.json(it.json))
        }
        val arr = JSONArray()
        val queue = ArrayDeque<String>().apply { add(root) }
        val started = System.currentTimeMillis()
        var dirs = 0
        var partial = false
        // With the RAID mirror on, its pictures show once under /Mirror - skip the raw copies on each drive.
        val mirrorOn = runCatching { storage.list("/") }.getOrNull()?.any { it.isDir && it.name == "Mirror" } == true
        while (queue.isNotEmpty()) {
            if (dirs++ > 40_000 || System.currentTimeMillis() - started > 45_000) { partial = true; break }
            val dir = queue.removeFirst()
            val items = try { storage.list(dir) } catch (_: Exception) { continue }
            var count = 0; var videos = 0
            var cover: Entry? = null
            for (e in items) {
                if (e.name.startsWith(".")) continue
                if (e.isDir) {
                    val depth = SafStorage.split(dir).size
                    if ((mirrorOn && e.name == "PhoneNAS-Mirror") || (e.name == "Android" && depth <= 1) || e.name == "LOST.DIR") continue
                    queue.add(if (dir == "/") "/${e.name}" else "$dir/${e.name}")
                } else if (e.mime.startsWith("image/") || e.mime.startsWith("video/")) {
                    if (e.name.endsWith(PARTIAL)) continue
                    count++
                    if (e.mime.startsWith("video/")) videos++
                    // cover: the newest picture (videos only if there are no pictures)
                    val better = cover == null || (cover.mime.startsWith("video/") && e.mime.startsWith("image/")) ||
                        (cover.mime.startsWith("image/") == e.mime.startsWith("image/") && e.mtime > cover.mtime)
                    if (better) cover = e
                }
            }
            val c = cover
            if (count > 0 && c != null) arr.put(
                JSONObject().put("path", dir).put("name", SafStorage.split(dir).lastOrNull() ?: "Home")
                    .put("count", count).put("videos", videos).put("mtime", c.mtime)
                    .put("cover", c.name).put("coverSize", c.size).put("coverMime", c.mime),
            )
        }
        val json = JSONObject().put("albums", arr).put("partial", partial).toString()
        albumCache[root] = AlbumScan(System.currentTimeMillis(), json)
        return gzipIfBig(req, HttpResponse.json(json))
    }

    /** Big folder listings compress ~5-10x - matters over the hotspot and the internet relay. */
    private fun gzipIfBig(req: HttpRequest, r: HttpResponse): HttpResponse {
        val b = r.body as? Body.Bytes ?: return r
        if (b.data.size < 16 * 1024 || req.header("accept-encoding")?.contains("gzip") != true) return r
        val out = java.io.ByteArrayOutputStream(b.data.size / 4)
        java.util.zip.GZIPOutputStream(out).use { it.write(b.data) }
        r.body = Body.Bytes(out.toByteArray())
        return r.header("Content-Encoding", "gzip").header("Vary", "Accept-Encoding")
    }

    private val thumbDir by lazy { java.io.File(ctx.cacheDir, "thumbs").apply { mkdirs() } }
    /** Thumbnail decoding is CPU-heavy: at most one per core, so folder listings stay fast. */
    private val thumbGate = java.util.concurrent.Semaphore(Runtime.getRuntime().availableProcessors().coerceIn(2, 6))

    private fun thumb(path: String, s: Int): HttpResponse {
        val size = s.coerceIn(64, 1024)
        val e = storage.stat(path) ?: return HttpResponse(404)
        // Cached on disk by path + size + modification time: a folder's thumbnails are made once.
        val key = app.phonenas.sha256("${storage.label}|$path|${e.size}|${e.mtime}|$size")
        val cached = java.io.File(thumbDir, "$key.jpg")
        val data = if (cached.isFile) cached.readBytes() else {
            thumbGate.acquire()
            try {
                storage.thumbnail(path, size)?.also { bytes ->
                    try { cached.writeBytes(bytes); trimThumbCache() } catch (_: Exception) {}
                }
            } finally { thumbGate.release() }
        } ?: return HttpResponse(404)
        return HttpResponse(200, Body.Bytes(data))
            .header("Content-Type", "image/jpeg").header("Cache-Control", "private, max-age=86400")
    }

    @Volatile private var lastTrim = 0L
    /** Keep the thumbnail cache under ~300 MB (oldest first). */
    private fun trimThumbCache() {
        val now = System.currentTimeMillis()
        if (now - lastTrim < 60_000) return
        lastTrim = now
        val files = thumbDir.listFiles() ?: return
        var total = files.sumOf { it.length() }
        if (total < 300L * 1024 * 1024) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total < 250L * 1024 * 1024) break
            total -= f.length(); f.delete()
        }
    }

    fun serveFile(req: HttpRequest, path: String, attachment: Boolean): HttpResponse {
        val e = storage.stat(path) ?: throw StorageException(404, "Not found")
        if (e.isDir) throw StorageException(400, "Is a folder")
        val etag = "\"${e.mtime.toString(16)}-${e.size.toString(16)}\""
        if (req.header("if-none-match") == etag) return HttpResponse(304).header("ETag", etag)
        val res = HttpResponse(200)
            .header("Content-Type", e.mime)
            .header("Accept-Ranges", "bytes")
            .header("ETag", etag)
            .header("Last-Modified", httpDate(e.mtime))
        if (attachment) res.header("Content-Disposition", "attachment; filename*=UTF-8''" + URLEncoder.encode(e.name, "UTF-8").replace("+", "%20"))
        if (req.method == "HEAD") {
            res.body = Body.Stream(java.io.ByteArrayInputStream(ByteArray(0)), e.size)
            return res
        }
        var start = 0L
        var end = e.size - 1
        val range = req.header("range")
        val ifRange = req.header("if-range")
        if (range != null && range.startsWith("bytes=") && !range.contains(',') && ifRangeOk(ifRange, etag, e.mtime)) {
            val spec = range.removePrefix("bytes=").trim()
            val a = spec.substringBefore('-')
            val b = spec.substringAfter('-')
            if (a.isEmpty()) {
                val n = b.toLongOrNull() ?: 0
                start = maxOf(0, e.size - n)
            } else {
                start = a.toLongOrNull() ?: 0
                if (b.isNotEmpty()) end = minOf(end, b.toLongOrNull() ?: end)
            }
            if (start >= e.size || start > end) {
                return HttpResponse(416).header("Content-Range", "bytes */${e.size}")
            }
            res.status = 206
            res.header("Content-Range", "bytes $start-$end/${e.size}")
        }
        val pfd = storage.openRead(path)
        val input = ParcelFileDescriptor.AutoCloseInputStream(pfd)
        if (start > 0) {
            try {
                input.channel.position(start)
            } catch (_: Exception) {
                var left = start
                while (left > 0) { val n = input.skip(left); if (n <= 0) break; left -= n }
            }
        }
        val n = end - start + 1
        res.body = Body.Stream(CountingInput(LimitedInputStream(input, n), out = true), n)
        if (start == 0L && req.header("range") == null) log(req, "Download ${e.name}")
        else if (start > 0 && e.mime.startsWith("video/") && res.status == 206) logSeek(req, e, start)
        return res
    }

    /**
     * If-Range may carry an ETag *or* a Last-Modified date (RFC 9110). Players' media stacks often send
     * the date; treating that as a mismatch would restart the video from 0 instead of seeking.
     */
    private fun ifRangeOk(ifRange: String?, etag: String, mtime: Long): Boolean {
        if (ifRange.isNullOrBlank()) return true
        val v = ifRange.trim()
        if (v.startsWith("\"") || v.startsWith("W/")) return v.removePrefix("W/") == etag
        return try {
            val date = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US).parse(v)!!.time
            mtime / 1000 <= date / 1000
        } catch (_: Exception) { true } // unparseable: serve the range rather than restart the video
    }

    @Volatile private var lastSeekLog = 0L
    /** Show player seeks in the Activity log (throttled) - handy to see what MX/VLC actually ask for. */
    private fun logSeek(req: HttpRequest, e: Entry, start: Long) {
        val now = System.currentTimeMillis()
        if (now - lastSeekLog < 1500) return
        lastSeekLog = now
        val ua = req.header("user-agent").orEmpty()
        val app = when {
            ua.contains("MXPlayer", true) -> "MX Player"
            ua.contains("VLC", true) -> "VLC"
            ua.contains("ExoPlayer", true) || ua.contains("okhttp", true) -> "Phone NAS player"
            ua.isNotEmpty() -> ua.substringBefore('/').take(20)
            else -> "player"
        }
        log(req, "Seek in ${e.name} to ${start * 100 / e.size.coerceAtLeast(1)} % - $app")
    }

    /** "dir/name (1).ext" - the first variant of [path] that doesn't exist yet. */
    private fun freeName(path: String): String {
        val parts = SafStorage.split(path)
        val dir = "/" + parts.dropLast(1).joinToString("/")
        val name = parts.last()
        val names = storage.list(dir).map { it.name }.toHashSet()
        val isDir = storage.stat(path)?.isDir == true
        val dot = if (isDir) name.length else name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        var i = 1
        while ("${name.substring(0, dot)} ($i)${name.substring(dot)}" in names) i++
        return (if (dir == "/") "" else dir) + "/${name.substring(0, dot)} ($i)${name.substring(dot)}"
    }

    /**
     * Hidden file that collects a resumable upload, next to the target. Its name is short and fixed-length (a
     * fingerprint of the real name + size): the real name plus a suffix could pass Android's 255-byte file-name
     * limit for long titles (Japanese characters count 3 bytes each), and then the upload failed after 8 MB.
     */
    private fun partialOf(path: String, total: Long): String {
        val parts = SafStorage.split(path)
        val key = app.phonenas.sha256("${parts.last()}|$total").take(24)
        return "/" + (parts.dropLast(1) + ".$key$PARTIAL").joinToString("/")
    }

    /**
     * Resumable upload, one piece at a time: PUT file?path=&total=N&offset=K appends the body to the partial
     * file (which must hold exactly K bytes - otherwise 409 tells the client where to continue). When the
     * partial reaches N bytes it's renamed to the real name. A dropped connection loses at most one piece.
     */
    private fun uploadChunk(req: HttpRequest, path: String, overwrite: Boolean): HttpResponse {
        val total = req.query["total"]?.toLongOrNull() ?: throw StorageException(400, "total missing")
        val offset = req.query["offset"]?.toLongOrNull() ?: 0L
        val parts = SafStorage.split(path)
        if (parts.isEmpty()) throw StorageException(400, "Bad path")
        val partial = partialOf(path, total)
        val have = storage.stat(partial)?.size ?: 0L
        if (offset != have) {
            return HttpResponse.json(JSONObject().put("error", "offset mismatch").put("size", have).toString(), 409)
        }
        if (offset == 0L) {
            val (free, _) = storage.spaceFor(path)
            if (free in 1 until total + 16 * 1024 * 1024) throw StorageException(507, "Not enough space on the NAS")
        }
        val os = if (offset == 0L) storage.openWrite(partial, true).second else storage.openAppend(partial)
        var got = 0L
        os.use { o ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = req.body.read(buf)
                if (n < 0) break
                o.write(buf, 0, n)
                got += n
                if (got and 0xFFFFFL < n.toLong()) app.phonenas.NasActivity.touch()
            }
        } // an interrupted piece keeps what arrived; the client asks for the size and continues
        NasState.addBytes(got, 0)
        val size = storage.stat(partial)?.size ?: (offset + got)
        if (size < total) return HttpResponse.json(JSONObject().put("ok", true).put("complete", false).put("size", size).toString())
        if (size > total) {
            storage.delete(partial); throw StorageException(400, "Received more data than expected - upload again")
        }
        // Complete: give it its real name.
        var name = parts.last()
        val dir = "/" + parts.dropLast(1).joinToString("/")
        if (storage.stat(path) != null) {
            if (overwrite) storage.delete(path)
            else {
                val names = storage.list(dir).map { it.name }.toHashSet()
                val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
                var i = 1
                while ("${name.substring(0, dot)} ($i)${name.substring(dot)}" in names) i++
                name = "${name.substring(0, dot)} ($i)${name.substring(dot)}"
            }
        }
        val finalPath = storage.rename(partial, name)
        log(req, "Upload ${finalPath.substringAfterLast('/')} (${human(total)})")
        return HttpResponse.json(JSONObject().put("ok", true).put("complete", true).put("size", size).put("path", finalPath).toString(), 201)
    }

    fun upload(req: HttpRequest, path: String, overwrite: Boolean): HttpResponse {
        if (req.contentLength > 0) {
            val (free, _) = storage.spaceFor(path)
            if (free in 1 until req.contentLength + 16 * 1024 * 1024) throw StorageException(507, "Not enough space on the NAS")
        }
        val existed = storage.stat(path) != null
        val (finalPath, os) = storage.openWrite(path, overwrite)
        var total = 0L
        try {
        os.use { o ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = req.body.read(buf)
                if (n < 0) break
                o.write(buf, 0, n)
                total += n
                if (total and 0xFFFFFL < n.toLong()) app.phonenas.NasActivity.touch() // ~every MB
            }
        }
        } catch (e: Exception) {
            // Cancelled or dropped mid-upload: never leave a half-written file on the NAS.
            try { storage.delete(finalPath) } catch (_: Exception) {}
            throw e
        }
        if (req.contentLength >= 0 && total != req.contentLength) {
            try { storage.delete(finalPath) } catch (_: Exception) {}
            throw StorageException(400, "Upload interrupted")
        }
        NasState.addBytes(total, 0)
        log(req, "Upload ${finalPath.substringAfterLast('/')} (${human(total)})")
        return HttpResponse.json(JSONObject().put("ok", true).put("path", finalPath).toString(), if (existed && overwrite) 200 else 201)
    }

    companion object {
        const val PARTIAL = ".phonenas-partial"

        fun human(b: Long): String {
            if (b < 1024) return "$b B"
            val u = arrayOf("KB", "MB", "GB", "TB")
            var v = b / 1024.0
            var i = 0
            while (v >= 1024 && i < u.size - 1) { v /= 1024; i++ }
            return String.format(java.util.Locale.US, if (v >= 100) "%.0f %s" else "%.1f %s", v, u[i])
        }
    }
}

/** Counts bytes into [NasState] for the dashboard. */
class CountingInput(src: InputStream, private val out: Boolean) : FilterInputStream(src) {
    private var pending = 0L
    private fun add(n: Int) {
        if (n <= 0) return
        pending += n
        if (pending > 1_000_000) flushCount()
    }

    private fun flushCount() {
        app.phonenas.NasActivity.touch()
        if (out) NasState.addBytes(0, pending) else NasState.addBytes(pending, 0)
        pending = 0
    }

    override fun read(): Int = super.read().also { if (it >= 0) add(1) }
    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { add(it) }
    override fun close() {
        flushCount(); super.close()
    }
}
