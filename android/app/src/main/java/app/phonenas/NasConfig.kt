package app.phonenas

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

fun randomToken(bytes: Int): String {
    val b = ByteArray(bytes)
    SecureRandom().nextBytes(b)
    return Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
}

private fun pbkdf2(pass: String, salt: ByteArray): ByteArray {
    val spec = javax.crypto.spec.PBEKeySpec(pass.toCharArray(), salt, 120_000, 256)
    return javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
}

fun sha256(s: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

/** Persistent settings for NAS mode and the saved-servers list for Connect mode. */
class NasConfig(ctx: Context) {
    private val p: SharedPreferences = ctx.applicationContext.getSharedPreferences("nas", Context.MODE_PRIVATE)

    private fun str(k: String, gen: () -> String): String =
        p.getString(k, null) ?: gen().also { p.edit().putString(k, it).apply() }

    var rootUri: String?
        get() = p.getString("rootUri", null)
        set(v) = p.edit().putString("rootUri", v).apply()

    var name: String
        get() = p.getString("name", null) ?: Build.MODEL
        set(v) = p.edit().putString("name", v.trim().take(40)).apply()

    // ---- Quick access (login skipped): the QR code carries a random access key ----
    var loginSkipped: Boolean
        get() = p.getBoolean("loginSkipped", false) && !passwordLocked
        set(v) { if (!passwordLocked) p.edit().putBoolean("loginSkipped", v).apply() }

    /** Once a password has been set, this NAS can never go back to "no password" (survives Reset NAS app). */
    /** Setup "Skip": no account (always allowed now) - devices connect with the QR code's access key. */
    fun skipAccount() {
        p.edit().remove("user").remove("passHash").remove("passSalt").remove("sessions").remove("hsSecret")
            .putBoolean("passwordLocked", false).putBoolean("loginSkipped", true).apply()
    }

    val passwordLocked: Boolean get() = p.getBoolean("passwordLocked", false) || hasAccount

    /** Access key used when there's no account. Regenerating it disconnects every device. */
    val token: String get() = str("token") { randomToken(18) }
    fun regenerateToken() = p.edit().putString("token", randomToken(18)).apply()

    /** Ready to serve: either an account exists or the user chose quick access. */
    val authReady: Boolean get() = hasAccount || loginSkipped

    // ---- NAS account (username + password) ----
    val hasAccount: Boolean get() = p.getString("user", null) != null && p.getString("passHash", null) != null
    val username: String get() = p.getString("user", "") ?: ""

    /** Create or change the NAS account. Signs out every device. */
    // ---- The NAS password, kept (encrypted with the phone's hardware keystore) only so the hotspot can use it ----
    private fun secretKey(): javax.crypto.SecretKey {
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry("phonenas_hotspot", null) as? java.security.KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = javax.crypto.KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(android.security.keystore.KeyGenParameterSpec.Builder("phonenas_hotspot",
            android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }

    private fun encryptSecret(v: String): String {
        val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        c.init(javax.crypto.Cipher.ENCRYPT_MODE, secretKey())
        return Base64.encodeToString(c.iv + c.doFinal(v.toByteArray()), Base64.NO_WRAP)
    }

    private fun decryptSecret(enc: String): String? = try {
        val raw = Base64.decode(enc, Base64.NO_WRAP)
        val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        c.init(javax.crypto.Cipher.DECRYPT_MODE, secretKey(), javax.crypto.spec.GCMParameterSpec(128, raw.copyOfRange(0, 12)))
        String(c.doFinal(raw.copyOfRange(12, raw.size)))
    } catch (_: Exception) { null }

    /** House Wi-Fi networks this NAS was asked to join: ssid -> password (kept encrypted). */
    var savedWifi: Map<String, String>
        get() = try {
            val o = org.json.JSONObject(p.getString("savedWifi", "{}") ?: "{}")
            o.keys().asSequence().associateWith { k -> decryptSecret(o.getString(k)) ?: "" }
        } catch (_: Exception) { emptyMap() }
        set(v) {
            val o = org.json.JSONObject()
            v.forEach { (k, pw) -> o.put(k, encryptSecret(pw)) }
            p.edit().putString("savedWifi", o.toString()).apply()
        }

    /** The NAS password for the hotspot (null if not stored - e.g. an account made before this feature). */
    var hotspotSecret: String?
        get() = try {
            p.getString("hsSecret", null)?.let { enc ->
                val raw = Base64.decode(enc, Base64.NO_WRAP)
                val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                c.init(javax.crypto.Cipher.DECRYPT_MODE, secretKey(), javax.crypto.spec.GCMParameterSpec(128, raw.copyOfRange(0, 12)))
                String(c.doFinal(raw.copyOfRange(12, raw.size)))
            }
        } catch (_: Exception) { null }
        set(v) {
            if (v == null) { p.edit().remove("hsSecret").apply(); return }
            try {
                val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                c.init(javax.crypto.Cipher.ENCRYPT_MODE, secretKey())
                p.edit().putString("hsSecret", Base64.encodeToString(c.iv + c.doFinal(v.toByteArray()), Base64.NO_WRAP)).apply()
            } catch (_: Exception) {}
        }

    /** The 5 GHz hotspot is named after the NAS username and uses the NAS password. */
    var hotspotUsesAccount: Boolean
        get() = p.getBoolean("hotspotUsesAccount", true)
        set(v) = p.edit().putBoolean("hotspotUsesAccount", v).apply()

    /** Hotspot name/password the user typed (the name always starts "DIRECT-NS-" - Wi-Fi Direct requires "DIRECT-"). */
    var hotspotCustomName: String
        get() = p.getString("hsName", "") ?: ""
        set(v) = p.edit().putString("hsName", v).apply()
    var hotspotCustomPass: String?
        get() = p.getString("hsPassEnc", null)?.let { decryptSecret(it) }
        set(v) = p.edit().apply { if (v == null) remove("hsPassEnc") else putString("hsPassEnc", encryptSecret(v)) }.apply()

    /** "DIRECT-NS-" + the user's text, cut to Wi-Fi's 32-byte limit. */
    fun hotspotNameFor(text: String): String {
        var n = "DIRECT-NS-" + text.trim().removePrefix("DIRECT-NS-").filter { it.isLetterOrDigit() || it in " -_." }
        while (n.toByteArray().size > 32) n = n.dropLast(1)
        return n
    }

    private fun customHotspot(): Pair<String, String>? {
        val n = hotspotCustomName.takeIf { it.length > 10 } ?: return null
        val pw = hotspotCustomPass?.takeIf { it.length in 8..63 } ?: return null
        return n to pw
    }

    /** Hotspot name/password from the NAS account, when that's possible (Wi-Fi Direct names must start "DIRECT-"). */
    private fun accountHotspot(): Pair<String, String>? {
        // No account (skipped): "DIRECT-NS-Admin". Android won't run a Wi-Fi Direct hotspot without a password,
        // so it gets a fixed default one - it's inside the QR code, so nobody has to type it.
        if (!hasAccount) return if (hotspotUsesAccount && loginSkipped) "DIRECT-NS-Admin" to DEFAULT_HOTSPOT_PASS else null
        if (!hotspotUsesAccount) return null
        val pw = hotspotSecret ?: return null
        if (pw.length !in 8..63) return null
        val u = username.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
        if (u.isEmpty()) return null
        var name = "DIRECT-NS-$u"
        while (name.toByteArray().size > 32) name = name.dropLast(1)
        return name to pw
    }

    companion object { const val DEFAULT_HOTSPOT_PASS = "phonenas" }

    /** Lock the app with fingerprint / face / PIN when it's opened. */
    var appLock: Boolean
        get() = p.getBoolean("appLock", false)
        set(v) = p.edit().putBoolean("appLock", v).apply()

    fun setAccount(user: String, pass: String) {
        hotspotSecret = pass
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        p.edit()
            .putString("user", user.trim())
            .putString("passSalt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .putString("passHash", Base64.encodeToString(pbkdf2(pass, salt), Base64.NO_WRAP))
            .remove("sessions")
            .putBoolean("loginSkipped", false)
            .putBoolean("passwordLocked", true)
            .apply()
    }

    /** New username, same password. Signs every device out (they signed in with the old name). */
    fun renameUser(user: String) = p.edit().putString("user", user.trim()).remove("sessions").apply()

    fun checkPassword(user: String, pass: String): Boolean {
        if (!hasAccount || !user.trim().equals(username, ignoreCase = true)) return false
        val salt = Base64.decode(p.getString("passSalt", ""), Base64.NO_WRAP)
        val want = Base64.decode(p.getString("passHash", ""), Base64.NO_WRAP)
        return java.security.MessageDigest.isEqual(pbkdf2(pass, salt), want)
    }

    /** A signed-in device gets a random session token; only its hash is stored. */
    fun newSession(): String {
        val t = randomToken(24)
        val set = (p.getStringSet("sessions", emptySet()) ?: emptySet()).toMutableSet()
        set.add(sha256(t))
        p.edit().putStringSet("sessions", set).apply()
        return t
    }

    fun validSession(t: String): Boolean =
        t.isNotEmpty() && (p.getStringSet("sessions", emptySet()) ?: emptySet()).contains(sha256(t))

    fun endSession(t: String) {
        val set = (p.getStringSet("sessions", emptySet()) ?: emptySet()).toMutableSet()
        set.remove(sha256(t)); p.edit().putStringSet("sessions", set).apply()
    }

    fun clearSessions() = p.edit().remove("sessions").apply()
    val sessionCount: Int get() = p.getStringSet("sessions", emptySet())?.size ?: 0

    /** Public id used in the relay URL. */
    val nasId: String get() = str("nasId") { randomToken(16) }

    /** Proves to the relay that we own [nasId]. Never leaves this phone except to the relay. */
    val relaySecret: String get() = str("relaySecret") { randomToken(32) }

    var port: Int
        get() = p.getInt("port", 8080)
        set(v) = p.edit().putInt("port", v).apply()

    var relayEnabled: Boolean
        get() = p.getBoolean("relayEnabled", BuildConfig.RELAY_URL.isNotEmpty())
        set(v) = p.edit().putBoolean("relayEnabled", v).apply()

    var relayUrl: String
        get() = p.getString("relayUrl", null) ?: BuildConfig.RELAY_URL
        set(v) = p.edit().putString("relayUrl", v.trim().trimEnd('/')).apply()

    var hotspot: Boolean
        get() = p.getBoolean("hotspot", false)
        set(v) = p.edit().putBoolean("hotspot", v).apply()

    /** Offline hotspot on 5 GHz via Wi-Fi Direct (Android 10-15, where apps can't pick the normal hotspot's band). */
    var fastHotspot: Boolean
        get() = p.getBoolean("fastHotspot", true)
        set(v) = p.edit().putBoolean("fastHotspot", v).apply()

    /** Fixed name + password for the Wi-Fi Direct hotspot, so the QR code stays the same across restarts. */
    val p2pName: String
        get() = customHotspot()?.first ?: accountHotspot()?.first ?: p.getString("p2pName", null) ?: ("DIRECT-NS-PhoneNAS-" + randomToken(3).filter { it.isLetterOrDigit() }.take(4).uppercase())
            .also { p.edit().putString("p2pName", it).apply() }
    val p2pPass: String
        get() = customHotspot()?.second ?: accountHotspot()?.second ?: p.getString("p2pPass", null) ?: randomToken(12).filter { it.isLetterOrDigit() }.take(12).padEnd(10, '7')
            .also { p.edit().putString("p2pPass", it).apply() }

    /** Bridge mode: the phone's own Mobile Hotspot (shares internet) is used instead of the offline hotspot. */
    var bridge: Boolean
        get() = p.getBoolean("bridge", false)
        set(v) = p.edit().putBoolean("bridge", v).apply()

    /** Mobile Hotspot name/password, typed by the user so the QR code can auto-join (apps can't read them). */
    var bridgeSsid: String
        get() = p.getString("bridgeSsid", "") ?: ""
        set(v) = p.edit().putString("bridgeSsid", v.trim()).apply()
    var bridgePass: String
        get() = p.getString("bridgePass", "") ?: ""
        set(v) = p.edit().putString("bridgePass", v).apply()

    var autostart: Boolean
        get() = p.getBoolean("autostart", false)
        set(v) = p.edit().putBoolean("autostart", v).apply()

    /** Whether the service should be running (restored after reboot / process death). */
    var wantRunning: Boolean
        get() = p.getBoolean("wantRunning", false)
        set(v) = p.edit().putBoolean("wantRunning", v).apply()

    /** Release wake locks when idle; any incoming request wakes the NAS again. */
    /** Don't run the offline hotspot while this phone is on Wi-Fi: its single radio then serves only the router. */
    var hotspotOffOnWifi: Boolean
        get() = p.getBoolean("hotspotOffOnWifi", false)
        set(v) = p.edit().putBoolean("hotspotOffOnWifi", v).apply()

    /** Let computers on the NAS hotspot use this phone's internet (through the NAS's small web proxy). */
    /** One QR code for everything; with this on, phones use the NAS hotspot even when they're on the house Wi-Fi. */
    var preferHotspot: Boolean
        get() = p.getBoolean("preferHotspot", false)
        set(v) = p.edit().putBoolean("preferHotspot", v).apply()

    var shareInternet: Boolean
        get() = p.getBoolean("shareInternet", true)
        set(v) = p.edit().putBoolean("shareInternet", v).apply()

    /** Beginner-friendly NAS screen: only the essentials, the rest under "More details". */
    var simpleView: Boolean
        get() = p.getBoolean("simpleView", true)
        set(v) = p.edit().putBoolean("simpleView", v).apply()

    /** Open the full-speed (black, screen-on) screen whenever the NAS is started here. */
    var autoFullSpeed: Boolean
        get() = p.getBoolean("autoFullSpeed", false)
        set(v) = p.edit().putBoolean("autoFullSpeed", v).apply()

    var smartSleep: Boolean
        get() = p.getBoolean("smartSleep", true)
        set(v) = p.edit().putBoolean("smartSleep", v).apply()

    var sleepAfterMin: Int
        get() = p.getInt("sleepAfterMin", 5)
        set(v) = p.edit().putInt("sleepAfterMin", v).apply()

    /** "folder" = one SAF folder; "all" = every drive via All files access. */
    var storageMode: String
        get() = p.getString("storageMode", "folder")!!
        set(v) = p.edit().putString("storageMode", v).apply()

    /** RAID mirror member drive ids (first = original source). Empty = no mirror. */
    var raidMembers: List<String>
        get() = (p.getString("raidMembers", "") ?: "").split(',').filter { it.isNotBlank() }
        set(v) = p.edit().putString("raidMembers", v.joinToString(",")).apply()

    /** Last known names of mirror drives, to show them while unplugged. */
    var raidNames: Map<String, String>
        get() = try { JSONObject(p.getString("raidNames", "{}")!!).let { o -> o.keys().asSequence().associateWith { o.getString(it) } } } catch (_: Exception) { emptyMap() }
        set(v) = p.edit().putString("raidNames", JSONObject(v as Map<*, *>).toString()).apply()

    /** User tapped "Allow full access" and went to Settings; switch mode when they come back. */
    var wantAllAccess: Boolean
        get() = p.getBoolean("wantAllAccess", false)
        set(v) = p.edit().putBoolean("wantAllAccess", v).apply()

    /** Drive ids (volume uuids) the user chose not to share. */
    var excludedDrives: Set<String>
        get() = p.getStringSet("excludedDrives", emptySet())!!.toSet()
        set(v) = p.edit().putStringSet("excludedDrives", v).apply()

    /** First-run "dedicated NAS" advice has been shown. */
    var onboarded: Boolean
        get() = p.getBoolean("onboarded", false)
        set(v) = p.edit().putBoolean("onboarded", v).apply()

    /** User said this phone is freshly reset / dedicated to the NAS. */
    var cleanDevice: Boolean
        get() = p.getBoolean("cleanDevice", false)
        set(v) = p.edit().putBoolean("cleanDevice", v).apply()

    /** Wipe all NAS-mode settings (folder, keys, benchmark). Connect-mode saved servers are kept. */
    fun resetNas(ctx: Context) {
        rootUri?.let { u ->
            try {
                ctx.contentResolver.releasePersistableUriPermission(
                    android.net.Uri.parse(u),
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            } catch (_: Exception) {}
        }
        val saved = p.getString("saved", null)
        val locked = passwordLocked
        p.edit().clear().apply {
            if (saved != null) putString("saved", saved)
            if (locked) putBoolean("passwordLocked", true)
        }.apply()
    }

    // ---- Connect mode ----
    fun savedServers(): List<ConnectInfo> = try {
        val a = JSONArray(p.getString("saved", "[]"))
        (0 until a.length()).mapNotNull { ConnectInfo.fromJson(a.getJSONObject(it)) }
    } catch (_: Exception) {
        emptyList()
    }

    fun saveServer(c: ConnectInfo) {
        val list = savedServers().filter { it.id != c.id }.toMutableList()
        list.add(0, c)
        p.edit().putString("saved", JSONArray(list.map { it.toJson() }).toString()).apply()
    }

    fun forgetServer(id: String) {
        val list = savedServers().filter { it.id != id }
        p.edit().putString("saved", JSONArray(list.map { it.toJson() }).toString()).apply()
    }
}

/** Everything a client needs to reach a NAS; this is what the QR code carries. */
data class ConnectInfo(
    val name: String,
    val id: String,
    /** Session token from signing in (never in the QR code). Empty until signed in. */
    val token: String,
    val port: Int,
    val lan: List<String>,
    val relay: String?,
    val ssid: String?,
    val pass: String?,
    /** Hotspot security: 0 open, 1 WPA2, 2 WPA3-only, 3 WPA2/WPA3 transition. */
    val sec: Int = 1,
    /** NAS address on its own hotspot (clients also try the hotspot gateway). */
    val hotspotIp: String? = null,
    /** NAS account username, pre-filled on the sign-in screen. */
    val user: String = "",
    /** The hotspot is the phone's Mobile Hotspot (bridge mode): it also shares internet. */
    val bridge: Boolean = false,
    /** Band of the NAS's own hotspot ("5 GHz · Wi-Fi Direct"...), so clients can prefer it when it's faster. */
    val band: String = "",
    /** The house Wi-Fi the NAS is on (so "Connect via Wi-Fi" can ask this phone to switch to it). */
    val houseSsid: String? = null,
    /** Its password - only when the NAS knows it, and never in a QR code (signed-in devices only). */
    val housePass: String? = null,
    /** The NAS owner wants phones to use the NAS hotspot even when they're on the house Wi-Fi (faster). */
    val preferHotspot: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("v", 2); put("n", name); put("id", id); put("p", port)
        if (token.isNotEmpty()) put("k", token)
        if (user.isNotEmpty()) put("u", user)
        put("l", JSONArray(lan))
        relay?.let { put("r", it) }
        if (preferHotspot) put("ph", true)
        houseSsid?.let { h -> put("h", JSONObject().put("s", h).apply { housePass?.let { put("p", it) } }) }
        if (ssid != null) put("w", JSONObject().put("s", ssid).put("p", pass ?: "").put("t", sec).put("b", bridge).apply { hotspotIp?.let { put("i", it) }; if (band.isNotEmpty()) put("f", band) })
    }

    /** Relay base for this NAS, e.g. https://relay.example.workers.dev/n/<id> */
    val relayBase: String? get() = relay?.let { "$it/n/$id" }

    /** QR text: a real URL (opens the web UI in any camera app) with the full payload in the fragment. */
    fun qrText(): String {
        val payload = Base64.encodeToString(toJson().toString().toByteArray(), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        // Bridge mode first (works with or without internet on the phone's own Mobile Hotspot), then relay, then Wi-Fi.
        val base = lan.firstOrNull()?.let { "http://$it:$port" } ?: hotspotIp?.let { "http://$it:$port" }
            ?: relayBase ?: "http://0.0.0.0:$port"
        return "$base/#nas=$payload"
    }

    companion object {
        fun fromJson(o: JSONObject): ConnectInfo? = try {
            val l = o.optJSONArray("l") ?: JSONArray()
            val w = o.optJSONObject("w")
            ConnectInfo(
                name = o.optString("n", "NAS"),
                id = o.getString("id"),
                token = o.optString("k", ""),
                port = o.optInt("p", 8080),
                lan = (0 until l.length()).map { l.getString(it) },
                relay = o.optString("r").takeIf { it.isNotEmpty() },
                ssid = w?.optString("s")?.takeIf { it.isNotEmpty() },
                pass = w?.optString("p"),
                sec = w?.optInt("t", 1) ?: 1,
                hotspotIp = w?.optString("i")?.takeIf { it.isNotEmpty() },
                user = o.optString("u", ""),
                bridge = w?.optBoolean("b", false) ?: false,
                band = w?.optString("f").orEmpty(),
                houseSsid = o.optJSONObject("h")?.optString("s")?.takeIf { it.isNotEmpty() },
                housePass = o.optJSONObject("h")?.optString("p")?.takeIf { it.isNotEmpty() },
                preferHotspot = o.optBoolean("ph", false),
            )
        } catch (_: Exception) {
            null
        }

        fun fromQr(text: String): ConnectInfo? {
            val i = text.indexOf("#nas=")
            if (i < 0) return null
            return try {
                val json = String(Base64.decode(text.substring(i + 5).trim(), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP))
                fromJson(JSONObject(json))
            } catch (_: Exception) {
                null
            }
        }
    }
}

enum class RelayStatus { OFF, CONNECTING, ONLINE, ERROR }

data class NasStatus(
    val running: Boolean = false,
    val port: Int = 0,
    val lanIps: List<String> = emptyList(),
    val relay: RelayStatus = RelayStatus.OFF,
    val relayError: String? = null,
    val hotspotSsid: String? = null,
    val hotspotPass: String? = null,
    val hotspotError: String? = null,
    val hotspotIp: String? = null,
    val hotspotSec: Int = 1,
    /** "5 GHz" or "2.4 GHz" (app hotspots are 2.4 GHz before Android 16). */
    val hotspotBand: String = "",
    /** 5 GHz (Wi-Fi Direct) hotspot needs Wi-Fi switched on - true while it's off and the 2.4 GHz one is used instead. */
    val fastNeedsWifi: Boolean = false,
    /** Why the 5 GHz (Wi-Fi Direct) hotspot didn't start, shown on the hotspot card. */
    val fastError: String? = null,
    /** The hotspot is paused because this phone is on Wi-Fi ("pause while on Wi-Fi" option). */
    val hotspotPaused: Boolean = false,
    /** Bridge mode: address of this phone on its own Mobile Hotspot, when that hotspot is on. */
    val bridgeIp: String? = null,
    /** Remote address → last request time, for the "connected devices" count. */
    val clients: Map<String, Long> = emptyMap(),
    /** Smart sleep: locks released, waiting for the next request to wake up. */
    val sleeping: Boolean = false,
    val error: String? = null,
    val log: List<String> = emptyList(),
    val bytesIn: Long = 0,
    val bytesOut: Long = 0,
)

/** Any request or transfer chunk calls [touch]; the service uses it to sleep when idle and wake on access. */
object NasActivity {
    @Volatile var last: Long = System.currentTimeMillis()
        private set
    @Volatile var listener: (() -> Unit)? = null

    fun touch() {
        last = System.currentTimeMillis()
        listener?.invoke()
    }
}

/** Process-wide live status of NAS mode, observed by the UI. */
object NasState {
    private val _s = MutableStateFlow(NasStatus())
    val status: StateFlow<NasStatus> = _s.asStateFlow()

    fun update(f: (NasStatus) -> NasStatus) = _s.update(f)

    fun log(msg: String) {
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(System.currentTimeMillis())
        _s.update { it.copy(log = (listOf("$t  $msg") + it.log).take(60)) }
    }

    private const val CLIENT_WINDOW_MS = 5 * 60_000L

    fun seen(remote: String) {
        val now = System.currentTimeMillis()
        val last = _s.value.clients[remote]
        if (last != null && now - last < 10_000) return
        _s.update { st -> st.copy(clients = (st.clients + (remote to now)).filterValues { now - it < CLIENT_WINDOW_MS }) }
    }

    fun activeClients(st: NasStatus): Int {
        val now = System.currentTimeMillis()
        return st.clients.count { now - it.value < CLIENT_WINDOW_MS }
    }

    fun addBytes(inB: Long, outB: Long) = _s.update { it.copy(bytesIn = it.bytesIn + inB, bytesOut = it.bytesOut + outB) }
}
