package app.phonenas.ui

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.core.content.FileProvider
import androidx.core.graphics.drawable.toBitmap
import app.phonenas.ConnectInfo
import app.phonenas.NasConfig
import app.phonenas.connect.NasClient
import app.phonenas.connect.RemoteEntry
import app.phonenas.connect.RemoteInfo
import app.phonenas.connect.Route
import app.phonenas.connect.SignInRequired
import kotlinx.coroutines.launch
import java.io.File
import java.text.DateFormat
import java.util.Date

/** After joining the extender: a hint if the NAS phone's Mobile Hotspot is on slow 2.4 GHz. */
fun extenderBandNote(ctx: Context): String? {
    @Suppress("DEPRECATION")
    val f = (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager).connectionInfo?.frequency ?: return null
    return when {
        f in 1 until 4900 -> "The extender is on 2.4 GHz (slow). On the NAS phone: Settings → Mobile Hotspot → Band → 5 GHz"
        f >= 4900 -> "Extender band: ${if (f >= 5925) "6" else "5"} GHz - full speed"
        else -> null
    }
}

/** Android's Wi-Fi picker: the pop-up panel on Android 10+, the Wi-Fi settings screen before that. */
fun wifiPickerIntent(): Intent = Intent(
    if (android.os.Build.VERSION.SDK_INT >= 29) android.provider.Settings.Panel.ACTION_WIFI else android.provider.Settings.ACTION_WIFI_SETTINGS,
)

/** Gateway of the network this phone is using (the NAS itself when on its hotspot). */
fun currentGateway(ctx: Context): String? = try {
    val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
    cm.activeNetwork?.let { cm.getLinkProperties(it) }?.routes
        ?.mapNotNull { it.gateway }?.firstOrNull { it is java.net.Inet4Address && !it.isAnyLocalAddress }?.hostAddress
} catch (_: Exception) { null }

/**
 * Is this phone on the network that was picked - the NAS hotspot ([extender]) or the house Wi-Fi?
 * Uses the Wi-Fi name when Android shows it, otherwise the gateway (on the hotspot the NAS is the gateway).
 */
fun onPickedNetwork(ctx: Context, info: ConnectInfo, extender: Boolean): Boolean {
    val cur = currentWifiSsid(ctx)
    if (cur != null) return if (extender) cur == info.ssid
        else cur != info.ssid && (info.houseSsid == null || cur == info.houseSsid)
    val gw = currentGateway(ctx)
    return if (extender) gw != null && gw == info.hotspotIp else gw == null || gw != info.hotspotIp
}

/** Which network the phone is on right now (changes when it switches Wi-Fi). */
fun networkKey(ctx: Context): String = currentWifiSsid(ctx) ?: currentGateway(ctx) ?: "none"

/** How we're connected, in plain words. */
fun routeText(ctx: Context, c: NasClient): String {
    if (c.isLocal) return "On this phone"
    @Suppress("DEPRECATION")
    val f = try { (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager).connectionInfo?.frequency ?: 0 } catch (_: Exception) { 0 }
    val band = when { f >= 5925 -> " · 6 GHz"; f >= 4900 -> " · 5 GHz"; f > 0 -> " · 2.4 GHz"; else -> "" }
    return when {
        c.route == Route.RELAY -> "through the internet"
        c.route == Route.HOTSPOT -> "straight to the NAS (Wi-Fi Direct)"
        c.info.ssid != null && (currentWifiSsid(ctx) == c.info.ssid || currentGateway(ctx) == c.info.hotspotIp) -> "through the NAS hotspot$band"
        else -> "through the house Wi-Fi$band"
    }
}

/** The Wi-Fi this phone is on (null if unknown or not on Wi-Fi). */
fun currentWifiSsid(ctx: Context): String? = try {
    @Suppress("DEPRECATION")
    (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager).connectionInfo?.ssid?.trim('"')
        ?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
} catch (_: Exception) { null }

/** Seeing Wi-Fi scan results needs Location (and Nearby devices on Android 13+). */
fun wifiScanPermissions(): Array<String> = if (android.os.Build.VERSION.SDK_INT >= 33)
    arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION, android.Manifest.permission.NEARBY_WIFI_DEVICES)
else arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION)

/** Holds the live connection so it survives navigation between screens. */
object Session {
    var client: NasClient? = null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectHome(onBack: () -> Unit, onConnected: () -> Unit) {
    val ctx = LocalContext.current
    val cfg = remember { NasConfig(ctx) }
    var saved by remember { mutableStateOf(cfg.savedServers()) }
    var scanning by remember { mutableStateOf(false) }
    var scanKey by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var pasteDialog by remember { mutableStateOf(false) }
    val steps = remember { mutableStateListOf<String>() }
    var signInFor by remember { mutableStateOf<NasClient?>(null) }
    var loginDialog by remember { mutableStateOf(false) }
    var routeMenuFor by remember { mutableStateOf<String?>(null) }

    fun finish(c: NasClient) {
        if (c.route == Route.LAN) c.rememberHouse(currentWifiSsid(ctx))
        cfg.saveServer(c.info)
        saved = cfg.savedServers()
        Transfers.useClient(c)
        if (!Transfers.hasActive()) Session.client?.close()
        Session.client = c
        onConnected()
        // Keep the saved NAS up to date (its hotspot name, Bridge mode on/off, house Wi-Fi).
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            try { c.learnRoutes(); if (c.route == Route.LAN) c.rememberHouse(currentWifiSsid(ctx)); cfg.saveServer(c.info) } catch (_: Exception) {}
        }
    }
    val scope = rememberCoroutineScope()
    // Joining a NAS hotspot works best when we can see it in a Wi-Fi scan (its address changes each time it starts),
    // so ask for "Nearby devices" once, just before the first hotspot connection.
    var lastFromScan by remember { mutableStateOf(false) }
    // Saved NAS: show Android's Wi-Fi panel first (pick the NAS hotspot or the house Wi-Fi), then connect.
    var panelFor by remember { mutableStateOf<ConnectInfo?>(null) }
    val openRef = remember { mutableStateOf<((ConnectInfo) -> Unit)?>(null) }
    val wifiPanel = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { _ ->
        panelFor?.let { nas -> panelFor = null; openRef.value?.invoke(nas) }
    }
    fun openSaved(nas: ConnectInfo) {
        panelFor = nas
        try { wifiPanel.launch(wifiPickerIntent()) }
        catch (_: Exception) { panelFor = null; openRef.value?.invoke(nas) }
    }

    val addNetworkRef = remember { mutableStateOf<((Intent) -> Unit)?>(null) }
    var pendingConnect by remember { mutableStateOf<Pair<ConnectInfo, Route?>?>(null) }
    var askedNearby by remember { mutableStateOf(false) }
    val connectRef = remember { mutableStateOf<((ConnectInfo, Route?, Boolean) -> Unit)?>(null) }
    // Android only shows Wi-Fi scan results to apps with Location (Nearby devices alone isn't enough for that).
    val nearbyPermission = android.Manifest.permission.ACCESS_FINE_LOCATION
    val nearbyLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
        pendingConnect?.let { (i, o) -> pendingConnect = null; connectRef.value?.invoke(i, o, lastFromScan) }
    }

    // ---- Extender (Bridge) mode: the NAS phone's real Mobile Hotspot, shared from its home Wi-Fi.
    // Join it as a NORMAL saved Wi-Fi network so every app on this phone gets internet through it (an app-only
    // network would give the files but no internet), then reach the NAS on it.
    var extenderFor by remember { mutableStateOf<ConnectInfo?>(null) }
    fun afterConnect(c: NasClient) {
        busy = null
        scope.launch {
            val signedIn = c.info.token.isNotEmpty() && try { c.info(); true } catch (_: SignInRequired) { false }
            if (signedIn) finish(c) else signInFor = c
        }
    }
    /**
     * Android doesn't let apps switch Wi-Fi themselves: we offer the network (Android's "Save & connect") or open the
     * Wi-Fi panel with the name to tap, then wait until the NAS answers on the new network.
     */
    fun waitForNetwork(info: ConnectInfo, ssid: String, extender: Boolean, panelAfterMs: Long) {
        scope.launch {
            val start = System.currentTimeMillis()
            var openedPanel = false
            while (System.currentTimeMillis() - start < 150_000) {
                busy = "Waiting for this phone to join \"$ssid\"…"
                if (onPickedNetwork(ctx, info, extender)) try {
                    val c = NasClient.connect(ctx, info, Route.LAN) { }
                    if (extender) {
                        steps.add("Joined the extender \"$ssid\" - this phone's internet now goes through the NAS")
                        extenderBandNote(ctx)?.let { steps.add(it) }
                    } else steps.add("On the house Wi-Fi \"$ssid\" - connected through the router")
                    afterConnect(c); return@launch
                } catch (_: Exception) {}
                if (!extender && onPickedNetwork(ctx, info, false)) try {
                    NasClient.discover(ctx, 1500).firstOrNull { it.id == info.id }?.let { f ->
                        afterConnect(NasClient.connect(ctx, info.copy(lan = listOf(f.host) + info.lan, port = f.port), Route.LAN) { })
                        return@launch
                    }
                } catch (_: Exception) {}
                if (!openedPanel && System.currentTimeMillis() - start > panelAfterMs) {
                    openedPanel = true
                    steps.add("Tap \"$ssid\" in the Wi-Fi list - Phone NAS carries on by itself")
                    try { ctx.startActivity(wifiPickerIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
                }
                kotlinx.coroutines.delay(2000)
            }
            busy = null
            error = if (extender) "This phone didn't join \"$ssid\". Check the NAS phone's Mobile Hotspot is on, then try again."
                    else "This phone didn't join \"$ssid\". Pick it in Wi-Fi settings, then try again."
        }
    }
    var afterAdd by remember { mutableStateOf<(() -> Unit)?>(null) }
    /** Offer [ssid] to Android as a saved network ("Save & connect"), then [then]. */
    fun offerNetwork(ssid: String, pass: String?, then: () -> Unit) {
        if (android.os.Build.VERSION.SDK_INT < 29) {
            // Android 9 and older: the app can switch the phone's Wi-Fi itself
            app.phonenas.connect.LegacyWifi.join(ctx, ssid, pass)
            then(); return
        }
        val sug = android.net.wifi.WifiNetworkSuggestion.Builder().setSsid(ssid)
            .apply { if (!pass.isNullOrEmpty()) setWpa2Passphrase(pass) }.build()
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            try {
                afterAdd = then
                addNetworkRef.value?.invoke(Intent(android.provider.Settings.ACTION_WIFI_ADD_NETWORKS)
                    .putParcelableArrayListExtra(android.provider.Settings.EXTRA_WIFI_NETWORK_LIST, arrayListOf(sug)))
                return
            } catch (_: Exception) {}
        }
        try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            wm.addNetworkSuggestions(listOf(sug))
        } catch (_: Exception) {}
        then()
    }
    val addNetwork = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { _ ->
        afterAdd?.let { afterAdd = null; it() }
    }
    addNetworkRef.value = { addNetwork.launch(it) }
    fun joinExtender(full: ConnectInfo, direct: Boolean = false) {
        val ssid = full.ssid ?: return
        // Hotspot code: go straight to the hotspot (don't use the house Wi-Fi even if this phone is on it)
        val info = if (direct) full.copy(lan = listOfNotNull(full.hotspotIp)) else full
        busy = "Connecting to ${info.name}…"
        steps.clear()
        scope.launch {
            // Already on the extender (or, for a saved NAS, on the same house Wi-Fi)? Then no need to switch networks.
            if (!direct || onPickedNetwork(ctx, info, true)) try { afterConnect(NasClient.connect(ctx, info, Route.LAN) { }); return@launch } catch (_: Exception) {}
            steps.add("Looking for ${info.name} on this Wi-Fi…")
            val here = if (direct) null else try { NasClient.discover(ctx, 3000).firstOrNull { it.id == info.id } } catch (_: Exception) { null }
            if (here != null) {
                try {
                    afterConnect(NasClient.connect(ctx, info.copy(lan = listOf(here.host) + info.lan, port = here.port), Route.LAN) { })
                    return@launch
                } catch (_: Exception) {}
            }
            extenderFor = info
            // Android won't let apps switch Wi-Fi: the first time, offer the network ("Save & connect"); after that
            // it's already saved, so open the Wi-Fi list straight away - one tap on it switches the phone.
            val offeredKey = "offered:$ssid"
            val prefs = ctx.getSharedPreferences("connect", Context.MODE_PRIVATE)
            if (!prefs.getBoolean(offeredKey, false)) {
                prefs.edit().putBoolean(offeredKey, true).apply()
                steps.add("Switching this phone to the NAS hotspot \"$ssid\" - tap Save / Connect when Android asks")
                offerNetwork(ssid, info.pass) { waitForNetwork(info, ssid, extender = true, panelAfterMs = 6_000) }
            } else {
                steps.add("Switching this phone to the NAS hotspot \"$ssid\"")
                waitForNetwork(info, ssid, extender = true, panelAfterMs = 0)
            }
        }
    }

    /**
     * The one automatic connect: on the house Wi-Fi -> through the router (no network switch); otherwise -> the NAS's
     * Bridge hotspot (files + house internet), or its own Wi-Fi Direct hotspot (files only). "Prefer the NAS hotspot"
     * on the NAS skips the router.
     */
    fun connectAuto(info: ConnectInfo) {
        busy = "Connecting to ${info.name}…"
        steps.clear(); error = null
        scope.launch {
            val onHotspot = onPickedNetwork(ctx, info, true)
            val cur = currentWifiSsid(ctx)
            // Worth looking on this Wi-Fi? Not if we know it's some other network (a café...) or we're on the NAS hotspot.
            val tryHouse = !info.preferHotspot && !onHotspot && info.lan.any { it != info.hotspotIp } &&
                (cur == null || info.houseSsid == null || cur == info.houseSsid)
            if (tryHouse) {
                steps.add("Looking for ${info.name} on ${cur?.let { "\"$it\"" } ?: "this Wi-Fi"}…")
                val house = info.copy(lan = info.lan.filter { it != info.hotspotIp })
                try { afterConnect(NasClient.connect(ctx, house, Route.LAN) { busy = it }); return@launch } catch (_: Exception) {}
                try {
                    NasClient.discover(ctx, 2500).firstOrNull { it.id == info.id }?.let { f ->
                        afterConnect(NasClient.connect(ctx, house.copy(lan = listOf(f.host) + house.lan, port = f.port), Route.LAN) { })
                        return@launch
                    }
                } catch (_: Exception) {}
            }
            busy = null
            when {
                info.bridge -> joinExtender(info, direct = true)          // switches the phone to the NAS hotspot (with internet)
                else -> connectRef.value?.invoke(info, Route.HOTSPOT, false) // the NAS's own Wi-Fi Direct hotspot
            }
        }
    }

    /** "Connect via Wi-Fi": reach the NAS through the house Wi-Fi, switching this phone to it if needed. */
    fun joinHouse(info: ConnectInfo) {
        busy = "Connecting to ${info.name} through the house Wi-Fi…"
        steps.clear(); error = null
        scope.launch {
            val house = info.copy(lan = info.lan.filter { it != info.hotspotIp })
            val onHouse = onPickedNetwork(ctx, info, false)
            if (onHouse) try { afterConnect(NasClient.connect(ctx, house, Route.LAN) { }); return@launch } catch (_: Exception) {}
            if (onHouse) try {
                NasClient.discover(ctx, 2500).firstOrNull { it.id == info.id }?.let { f ->
                    afterConnect(NasClient.connect(ctx, house.copy(lan = listOf(f.host) + house.lan, port = f.port), Route.LAN) { })
                    return@launch
                }
            } catch (_: Exception) {}
            val ssid = info.houseSsid
            if (ssid == null && !onHouse) {
                // On the NAS hotspot and we don't know the house Wi-Fi's name: open the Wi-Fi list anyway
                steps.add("Switch this phone to the house Wi-Fi - tap it in the Wi-Fi list")
                waitForNetwork(house, "the house Wi-Fi", extender = false, panelAfterMs = 0)
                return@launch
            }
            if (ssid == null) {
                busy = null
                error = "This phone isn't on the same Wi-Fi as the NAS. Join the NAS's house Wi-Fi, then try again."
                try { ctx.startActivity(wifiPickerIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
                return@launch
            }
            steps.add("Switching this phone to the house Wi-Fi \"$ssid\"")
            val prefs = ctx.getSharedPreferences("connect", Context.MODE_PRIVATE)
            if (!info.housePass.isNullOrEmpty() && !prefs.getBoolean("offered:$ssid", false)) {
                prefs.edit().putBoolean("offered:$ssid", true).apply()
                offerNetwork(ssid, info.housePass) { waitForNetwork(house, ssid, extender = false, panelAfterMs = 6_000) }
            }
            else waitForNetwork(house, ssid, extender = false, panelAfterMs = 0)
        }
    }

    /** After the Wi-Fi panel closes: open the NAS through the network the phone is on now. */
    fun openOnCurrentNetwork(nas: ConnectInfo) {
        busy = "Connecting to ${nas.name}…"
        steps.clear(); error = null
        scope.launch {
            val start = System.currentTimeMillis()
            while (System.currentTimeMillis() - start < 20_000) { // the phone may still be joining the Wi-Fi it was switched to
                try { afterConnect(NasClient.connect(ctx, nas, Route.LAN) { busy = it }); return@launch } catch (_: Exception) {}
                try {
                    NasClient.discover(ctx, 1500).firstOrNull { it.id == nas.id }?.let { f ->
                        afterConnect(NasClient.connect(ctx, nas.copy(lan = listOf(f.host) + nas.lan, port = f.port), Route.LAN) { })
                        return@launch
                    }
                } catch (_: Exception) {}
                busy = "Looking for ${nas.name} on ${currentWifiSsid(ctx)?.let { "\"$it\"" } ?: "this Wi-Fi"}…"
                kotlinx.coroutines.delay(1500)
            }
            // Its own Wi-Fi Direct hotspot can be joined without switching the phone's Wi-Fi
            if (!nas.bridge && nas.ssid != null) { busy = null; connectRef.value?.invoke(nas, Route.HOTSPOT, false); return@launch }
            busy = null
            error = "${nas.name} isn't on ${currentWifiSsid(ctx)?.let { "\"$it\"" } ?: "this Wi-Fi"}. Tap it again and pick " +
                listOfNotNull(nas.ssid?.let { "the NAS hotspot \"$it\"" }, nas.houseSsid?.let { "the house Wi-Fi \"$it\"" }).ifEmpty { listOf("the Wi-Fi the NAS is on") }.joinToString(" or ") + "."
        }
    }

    fun connect(scanned: ConnectInfo, only: Route? = null, fromScan: Boolean = false) {
        lastFromScan = fromScan
        if (scanned.ssid != null && !askedNearby &&
            androidx.core.content.ContextCompat.checkSelfPermission(ctx, nearbyPermission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            askedNearby = true
            pendingConnect = scanned to only
            nearbyLauncher.launch(wifiScanPermissions())
            return
        }
        // A code with only one route (e.g. the Wi-Fi code): add what we already know about this NAS (its hotspot,
        // other addresses, our sign-in), so it can still connect when that one route doesn't work.
        val known = cfg.savedServers().firstOrNull { it.id == scanned.id }
        val info = if (known == null) scanned else scanned.copy(
            lan = (scanned.lan + known.lan).distinct(),
            ssid = scanned.ssid ?: known.ssid, pass = if (scanned.ssid != null) scanned.pass else known.pass,
            sec = if (scanned.ssid != null) scanned.sec else known.sec,
            hotspotIp = scanned.hotspotIp ?: known.hotspotIp, band = scanned.band.ifEmpty { known.band },
            bridge = if (scanned.ssid != null) scanned.bridge else known.bridge,
            token = scanned.token.ifEmpty { known.token }, user = scanned.user.ifEmpty { known.user },
            relay = scanned.relay ?: known.relay,
        )
        scanning = false
        error = null
        // One code / one tap: house Wi-Fi when the phone is on it, otherwise the NAS hotspot
        if (only == null && info.ssid != null && !(fromScan && scanned.ssid == null)) { connectAuto(info); return }
        if (!fromScan && only == Route.LAN) { joinHouse(info); return }
        if (only == Route.HOTSPOT && info.bridge && info.ssid != null) { joinExtender(info, direct = true); return }
        // A scanned Wi-Fi code: through the house Wi-Fi only.
        val route = if (fromScan && scanned.ssid == null && scanned.lan.isNotEmpty() && only == null) Route.LAN else only
        busy = "Connecting to ${info.name}…"
        steps.clear()
        scope.launch {
            try {
                // Never connected to this NAS before: start with its hotspot (works with no Wi-Fi or internet at all)
                val c = NasClient.connect(ctx, info, route, hotspotFirst = known == null) { busy = it; steps.add(it) }
                busy = null
                val signedIn = c.info.token.isNotEmpty() && try { c.info(); true } catch (_: SignInRequired) { false }
                if (signedIn) finish(c) else signInFor = c
            } catch (e: Exception) {
                busy = null
                error = e.message ?: "Could not connect"
            }
        }
    }

    connectRef.value = { i, o, f -> connect(i, o, f) }
    openRef.value = { openOnCurrentNetwork(it) }

    /**
     * Sign in with the NAS username & password - no QR code. Reach the NAS at [host] (found on this Wi-Fi or
     * typed) or by joining its hotspot [ssid]; after signing in the NAS tells us all its routes (Wi-Fi + hotspot).
     */
    fun loginConnect(host: String?, port: Int, ssid: String?, hotspotPass: String?, user: String, pass: String) {
        error = null
        busy = "Connecting…"
        steps.clear()
        scope.launch {
            try {
                val info = ConnectInfo(
                    name = host ?: ssid ?: "NAS", id = "", token = "", port = port, lan = listOfNotNull(host), relay = null,
                    ssid = ssid, pass = hotspotPass, sec = 3, user = user,
                )
                val c = NasClient.connect(ctx, info, if (host != null) Route.LAN else Route.HOTSPOT) { busy = it; steps.add(it) }
                if (user.isEmpty()) {
                    // NAS without a password: on its hotspot it hands over its access key - nothing to type
                    busy = "Getting access…"
                    if (!c.hotspotKey()) { c.close(); throw java.io.IOException("This NAS has a password - enter its username and password") }
                } else {
                    busy = "Signing in as $user…"
                    try { c.signIn(user, pass) } catch (e: Exception) { c.close(); throw e }
                }
                busy = "Getting the NAS's Wi-Fi and hotspot details…"
                c.learnRoutes()
                busy = null
                finish(c)
            } catch (e: Exception) {
                busy = null
                error = e.message ?: "Could not sign in"
            }
        }
    }

    fun handleCode(text: String) {
        val info = ConnectInfo.fromQr(text)
        if (info == null) {
            toast(ctx, "That isn't a PhoneNAS code")
            scanKey++
        } else connect(info, fromScan = true)
    }

    // A photo/screenshot of the QR code (camera not needed)
    val pickQr = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            val text = try {
                val img = com.google.mlkit.vision.common.InputImage.fromFilePath(ctx, uri)
                val scanner = com.google.mlkit.vision.barcode.BarcodeScanning.getClient(
                    com.google.mlkit.vision.barcode.BarcodeScannerOptions.Builder().setBarcodeFormats(com.google.mlkit.vision.barcode.common.Barcode.FORMAT_QR_CODE).build())
                kotlinx.coroutines.suspendCancellableCoroutine<String?> { cont ->
                    scanner.process(img).addOnSuccessListener { l -> if (cont.isActive) cont.resumeWith(Result.success(l.firstNotNullOfOrNull { it.rawValue })) }
                        .addOnFailureListener { if (cont.isActive) cont.resumeWith(Result.success(null)) }
                }
            } catch (_: Exception) { null }
            if (text == null) toast(ctx, "No QR code found in that picture") else handleCode(text)
        }
    }

    BackHandler(scanning) { scanning = false }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Connect") },
            navigationIcon = {
                IconButton(onClick = { if (scanning) scanning = false else onBack() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            },
        )
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (scanning) {
                Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(20.dp)).background(Color.Black)) {
                    key(scanKey) {
                        QrScanner(Modifier.fillMaxSize(), onDenied = { toast(ctx, "Camera permission is needed to scan - or scan a picture of the code") }) {
                            handleCode(it)
                        }
                    }
                }
                Text("Point the camera at the QR code on the NAS phone.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                // Used this NAS before? One big button opens it - no scanning again.
                saved.firstOrNull()?.let { last ->
                    Button(onClick = { connect(last) }, modifier = Modifier.fillMaxWidth().height(72.dp), enabled = busy == null) {
                        Icon(Icons.Filled.Storage, null)
                        Spacer(Modifier.width(10.dp))
                        Text("Open ${last.name}", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (saved.isEmpty()) Button(onClick = { scanning = true }, modifier = Modifier.fillMaxWidth().height(64.dp), enabled = busy == null) {
                    Icon(Icons.Filled.QrCodeScanner, null)
                    Spacer(Modifier.width(10.dp))
                    Text("Scan NAS QR code", style = MaterialTheme.typography.titleMedium)
                } else OutlinedButton(onClick = { scanning = true }, modifier = Modifier.fillMaxWidth().height(56.dp), enabled = busy == null) {
                    Icon(Icons.Filled.QrCodeScanner, null)
                    Spacer(Modifier.width(10.dp))
                    Text("Scan a different NAS")
                }
                Text("Scan the QR code on the NAS phone to connect - nothing to type. If the NAS has a password, you'll be asked for the username and password once.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = { loginDialog = true }, modifier = Modifier.fillMaxWidth().height(56.dp), enabled = busy == null) {
                    Icon(Icons.Filled.WifiFind, null)
                    Spacer(Modifier.width(10.dp))
                    Text("Find a NAS nearby")
                }
                var more by remember { mutableStateOf(false) }
                TextButton(onClick = { more = !more }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                    Text(if (more) "Fewer options" else "More ways to connect")
                }
                if (more) Column(Modifier.fillMaxWidth()) {
                    TextButton(onClick = { pickQr.launch(androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                        Icon(Icons.Filled.Image, null); Spacer(Modifier.width(8.dp)); Text("Scan a picture of the QR code")
                    }
                    TextButton(onClick = { pasteDialog = true }) { Icon(Icons.Filled.Link, null); Spacer(Modifier.width(8.dp)); Text("Paste a connection link") }
                }
            }

            busy?.let {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(12.dp))
                    Text(it)
                }
            }
            error?.let {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Text(it, Modifier.padding(14.dp), color = MaterialTheme.colorScheme.onErrorContainer)
                }
            }
            if (steps.isNotEmpty() && (busy != null || error != null)) {
                Column(Modifier.padding(horizontal = 4.dp)) {
                    steps.forEach {
                        Text("• $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            if (!scanning && saved.isNotEmpty()) {
                SectionTitle("Saved NAS")
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(saved, key = { it.id }) { s ->
                        OutlinedCard(Modifier.fillMaxWidth().clickable(enabled = busy == null) { connect(s) }) {
                            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.Storage, null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(s.name, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        listOfNotNull("Wi-Fi", s.ssid?.let { "Hotspot $it" }, s.relay?.let { "Internet" }).joinToString(" · "),
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                // choose how to reach it: Wi-Fi or the NAS hotspot
                                Box {
                                    IconButton(onClick = { routeMenuFor = s.id }, enabled = busy == null) { Icon(Icons.Filled.MoreVert, "Connect via…") }
                                    DropdownMenu(expanded = routeMenuFor == s.id, onDismissRequest = { routeMenuFor = null }) {
                                        // Phone NAS follows the phone's Wi-Fi (house Wi-Fi or the NAS hotspot) - no route to pick.
                                        DropdownMenuItem(text = { Text("Open") }, leadingIcon = { Icon(Icons.Filled.FolderOpen, null) },
                                            onClick = { routeMenuFor = null; connect(s) })
                                        HorizontalDivider()
                                        DropdownMenuItem(text = { Text("Forget this NAS") }, leadingIcon = { Icon(Icons.Filled.DeleteOutline, null) },
                                            onClick = { routeMenuFor = null; cfg.forgetServer(s.id); saved = cfg.savedServers() })
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (pasteDialog) TextDialog("Connection link", "", onDismiss = { pasteDialog = false }) { pasteDialog = false; handleCode(it) }
    if (loginDialog) LoginDialog(onDismiss = { loginDialog = false }) { host, port, ssid, hpass, user, pass ->
        loginDialog = false
        loginConnect(host, port, ssid, hpass, user, pass)
    }
    signInFor?.let { c ->
        SignInDialog(c, onDismiss = { c.close(); signInFor = null }) { signInFor = null; finish(c) }
    }
}

/**
 * Sign in without a QR code: pick a NAS found on this Wi-Fi (they announce themselves), type its address, or
 * join its hotspot by name - then the NAS username & password.
 */
@Composable
private fun LoginDialog(onDismiss: () -> Unit, onGo: (host: String?, port: Int, ssid: String?, hotspotPass: String?, user: String, pass: String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var found by remember { mutableStateOf<List<NasClient.Companion.Found>?>(null) }
    var search by remember { mutableIntStateOf(0) }
    // "found:<index>" | "address" | "hotspot"
    var pick by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var ssid by remember { mutableStateOf("") }
    var hotspotPass by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var show by remember { mutableStateOf(false) }
    var samePass by remember { mutableStateOf(true) } // NAS hotspots use the NAS password
    // Wi-Fi scanner: nearby NAS hotspots ("DIRECT-NS-...")
    var hotspots by remember { mutableStateOf<List<Pair<String, Int>>?>(null) }
    var scanningWifi by remember { mutableStateOf(false) }
    fun pickHotspot(name: String) {
        ssid = name
        // DIRECT-NS-<username>: the username is in the name; DIRECT-NS-Admin = no password on the NAS
        val u = name.removePrefix("DIRECT-NS-")
        user = if (u == "Admin") "" else u
    }
    fun scanWifi() {
        scanningWifi = true
        scope.launch {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            @Suppress("DEPRECATION") try { wm.startScan() } catch (_: Exception) {}
            kotlinx.coroutines.delay(3000)
            hotspots = try {
                @Suppress("DEPRECATION")
                wm.scanResults.mapNotNull { r ->
                    val name = (if (android.os.Build.VERSION.SDK_INT >= 33) r.wifiSsid?.toString()?.trim('"') else r.SSID) ?: return@mapNotNull null
                    if (name.startsWith("DIRECT-NS-")) name to r.frequency else null
                }.distinctBy { it.first }.sortedBy { it.first }
            } catch (_: SecurityException) { emptyList() }
            scanningWifi = false
            if (hotspots.isNullOrEmpty()) toast(ctx, "No NAS hotspot found nearby - is NAS Mode on with its hotspot?")
            else if (pick == "" || pick == "hotspot") { pick = "hotspot"; if (ssid.isBlank()) pickHotspot(hotspots!!.first().first) }
        }
    }
    val wifiPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r[android.Manifest.permission.ACCESS_FINE_LOCATION] == true) scanWifi() else toast(ctx, "Allow Location so Phone NAS can see NAS hotspots nearby")
    }
    fun askScan() = wifiPerm.launch(wifiScanPermissions())
    LaunchedEffect(Unit) { askScan() }
    LaunchedEffect(search) {
        found = null
        found = NasClient.discover(ctx).also { if (it.isNotEmpty() && pick.isEmpty()) pick = "found:0" }
        if (found!!.isEmpty() && pick.isEmpty()) pick = "hotspot"
    }
    val adminHotspot = pick == "hotspot" && ssid.trim() == "DIRECT-NS-Admin"
    val ready = adminHotspot || user.isNotBlank() && pass.isNotEmpty() && when {
        pick.startsWith("found:") -> true
        pick == "address" -> address.isNotBlank()
        pick == "hotspot" -> ssid.isNotBlank() && (samePass || hotspotPass.isNotEmpty())
        else -> false
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Find a NAS nearby") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("No QR code needed - use the username and password set on the NAS phone.", style = MaterialTheme.typography.bodySmall)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("NAS on this Wi-Fi", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    if (found == null) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    else TextButton(onClick = { search++ }) { Text("Search again") }
                }
                found?.let { list ->
                    if (list.isEmpty()) Text("None found. Make sure NAS Mode is on and both phones are on the same Wi-Fi - or use an address or the hotspot below.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    list.forEachIndexed { i, f ->
                        Row(Modifier.fillMaxWidth().clickable { pick = "found:$i" }, verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = pick == "found:$i", onClick = { pick = "found:$i" })
                            Icon(Icons.Filled.Storage, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Column { Text(f.name, fontWeight = FontWeight.Medium); Text("${f.host}:${f.port}", style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().clickable { pick = "address" }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = pick == "address", onClick = { pick = "address" }); Text("Type the NAS address")
                }
                if (pick == "address") OutlinedTextField(address, { address = it.trim() }, label = { Text("Address, e.g. 192.168.1.20") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth().clickable { pick = "hotspot" }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = pick == "hotspot", onClick = { pick = "hotspot" }); Text("Join the NAS hotspot")
                }
                if (pick == "hotspot") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("NAS hotspots nearby", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        if (scanningWifi) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        else TextButton(onClick = { askScan() }) { Icon(Icons.Filled.WifiFind, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Scan") }
                    }
                    hotspots?.forEach { (name, freq) ->
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { pickHotspot(name) }
                            .background(if (ssid == name) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent).padding(6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.WifiTethering, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(name.removePrefix("DIRECT-NS-"), fontWeight = FontWeight.Medium)
                                Text(name + " · " + if (freq >= 4900) "5 GHz" else "2.4 GHz", style = MaterialTheme.typography.bodySmall)
                            }
                            if (ssid == name) Icon(Icons.Filled.Check, null)
                        }
                    }
                    OutlinedTextField(ssid, { ssid = it }, label = { Text("Hotspot name (DIRECT-NS-…)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth().clickable { samePass = !samePass }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = samePass, onCheckedChange = { samePass = it })
                        Text("Hotspot password is my NAS password", style = MaterialTheme.typography.bodyMedium)
                    }
                    if (!samePass) OutlinedTextField(hotspotPass, { hotspotPass = it }, label = { Text("Hotspot password") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
                if (adminHotspot) Text("This NAS has no password - just tap Connect.", fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary)
                if (!adminHotspot) HorizontalDivider(Modifier.padding(vertical = 4.dp))
                if (!adminHotspot) OutlinedTextField(user, { user = it }, label = { Text("NAS username") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (!adminHotspot) OutlinedTextField(
                    pass, { pass = it }, label = { Text("NAS password") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    visualTransformation = if (show) androidx.compose.ui.text.input.VisualTransformation.None else androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    trailingIcon = { IconButton(onClick = { show = !show }) { Icon(if (show) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, "Show password") } },
                )
                Text("After signing in, you can choose Wi-Fi or hotspot any time from the ⋮ menu of the saved NAS.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            Button(enabled = ready, onClick = {
                when {
                    pick.startsWith("found:") -> found?.getOrNull(pick.removePrefix("found:").toInt())?.let { f -> onGo(f.host, f.port, null, null, user.trim(), pass) }
                    pick == "address" -> {
                        val host = address.removePrefix("http://").substringBefore('/').substringBefore(':')
                        val port = address.removePrefix("http://").substringBefore('/').substringAfter(':', "8080").toIntOrNull() ?: 8080
                        onGo(host, port, null, null, user.trim(), pass)
                    }
                    adminHotspot -> onGo(null, 8080, ssid.trim(), app.phonenas.NasConfig.DEFAULT_HOTSPOT_PASS, "", "")
                    else -> onGo(null, 8080, ssid.trim(), if (samePass) pass else hotspotPass, user.trim(), pass)
                }
            }) { Text(if (adminHotspot) "Connect" else "Sign in") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

// ------------------------------------------------------------------------------------------------

private val thumbCache = LruCache<String, ImageBitmap>(200)

private data class Transfer(val label: String, val done: Long, val total: Long, val items: Boolean = false)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserScreen(onExit: () -> Unit) {
    var client by remember { mutableStateOf(Session.client) }
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var reconnecting by remember { mutableStateOf<String?>(null) }
    val c0 = client ?: run { LaunchedEffect(Unit) { onExit() }; return }
    var path by remember { mutableStateOf("/") }
    var items by remember { mutableStateOf<List<RemoteEntry>?>(null) }
    var info by remember { mutableStateOf<RemoteInfo?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var transfer by remember { mutableStateOf<Transfer?>(null) }
    var menuFor by remember { mutableStateOf<RemoteEntry?>(null) }
    var renameFor by remember { mutableStateOf<RemoteEntry?>(null) }
    var deleteFor by remember { mutableStateOf<RemoteEntry?>(null) }
    var newFolder by remember { mutableStateOf(false) }
    var specsSheet by remember { mutableStateOf<org.json.JSONObject?>(null) }
    var needSignIn by remember { mutableStateOf(false) }
    var routeMenu by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf<Pair<String, RemoteEntry>?>(null) }
    var viewing by remember { mutableStateOf<Pair<String, RemoteEntry>?>(null) }
    var chooseFor by remember { mutableStateOf<Pair<String, RemoteEntry>?>(null) }
    val prefs = remember { ctx.getSharedPreferences("browse", Context.MODE_PRIVATE) }
    var sortBy by remember { mutableStateOf(SortBy.valueOf(prefs.getString("sort", "NAME")!!)) }
    var sortDesc by remember { mutableStateOf(prefs.getBoolean("desc", false)) }
    var grid by remember { mutableStateOf(prefs.getBoolean("grid", false)) }
    var typeFilter by remember { mutableStateOf(TypeFilter.ALL) }
    var gallery by remember { mutableStateOf(false) }
    var nasSettingsOpen by remember { mutableStateOf(false) }
    var accountOpen by remember { mutableStateOf(false) }
    var fromGallery by remember { mutableStateOf<String?>(null) } // album opened from the gallery: Back returns there
    var search by remember { mutableStateOf<String?>(null) }
    var sortMenu by remember { mutableStateOf(false) }
    fun savePrefs() = prefs.edit().putString("sort", sortBy.name).putBoolean("desc", sortDesc).putBoolean("grid", grid).apply()
    var autoFailover by remember { mutableStateOf(true) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var deleteSel by remember { mutableStateOf(false) }
    var uploadMenu by remember { mutableStateOf(false) }
    val transfers by Transfers.items.collectAsStateWithLifecycle()
    DisposableEffect(Unit) {
        Transfers.onChanged = { reload++ }
        onDispose { Transfers.onChanged = null }
    }

    val cl: NasClient = client ?: c0

    fun reconnect(only: Route? = null, skip: Route? = null, followed: Boolean = false) {
        val info = cl.info
        reconnecting = if (followed) "The phone changed Wi-Fi - reconnecting…" else "Reconnecting…"
        scope.launch {
            try {
                val n = NasClient.connect(ctx, info, only, skip) { reconnecting = it }
                Transfers.useClient(n)
                if (followed) toast(ctx, "Connected ${routeText(ctx, n)}")
                else if (n.route != cl.route) toast(ctx, "Now connected via ${n.route.label}")
                cl.close()
                Session.client = n
                client = n
                reconnecting = null
                reload++
            } catch (e: Exception) {
                reconnecting = null
                error = e.message ?: "Could not reconnect"
            }
        }
    }

    fun child(name: String) = if (path == "/") "/$name" else "$path/$name"

    // Slow or full drives on the NAS (an SD card can be ~15x slower than internal storage): say so, and ask before
    // uploading or moving into one.
    var nasDrives by remember { mutableStateOf<List<NasClient.DriveInfo>>(emptyList()) }
    LaunchedEffect(cl) { nasDrives = if (cl.isLocal) emptyList() else cl.drives() }
    val driveHere = nasDrives.firstOrNull { d -> path == "/" + d.name || path.startsWith("/" + d.name + "/") }
    val fastDrive = nasDrives.filter { it.writeMBs > 0 }.maxByOrNull { it.writeMBs }
    // USB hard disks are where big files belong: only flag them when really slow. SD cards (and others): flagged
    // when much slower than the fastest drive (e.g. 22 vs 320 MB/s).
    val slowLimit = if (driveHere?.kind == "usb") 15 else (fastDrive?.writeMBs ?: 0) / 3
    val slowHere = driveHere != null && fastDrive != null && driveHere != fastDrive && driveHere.writeMBs in 1 until slowLimit
    // "almost full": 5 % of the drive, but at least 5 GB and at most 50 GB (a 4 TB disk isn't full with 200 GB left)
    val fullHere = driveHere != null && driveHere.total > 0 &&
        driveHere.free < maxOf(5L shl 30, minOf(driveHere.total / 20, 50L shl 30))
    fun driveWord(d: NasClient.DriveInfo) = when (d.kind) { "sd" -> "the SD card"; "usb" -> "a USB drive"; else -> "\"${d.name}\"" }
    fun slowText(): String = buildString {
        val d = driveHere ?: return@buildString
        if (slowHere && fastDrive != null) append("This folder is on ${driveWord(d)}, which saves about ${d.writeMBs} MB/s - ${fastDrive.name} saves about ${fastDrive.writeMBs} MB/s (${fastDrive.writeMBs / d.writeMBs.coerceAtLeast(1)}x faster).")
        if (fullHere) { if (isNotEmpty()) append(" "); append("${d.name} is almost full: only ${humanBytes(d.free)} left.") }
    }
    var slowAsk by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun guardSlow(action: () -> Unit) { if (slowHere || fullHere) slowAsk = action else action() }
    slowAsk?.let { go ->
        AlertDialog(
            onDismissRequest = { slowAsk = null },
            title = { Text(if (slowHere) "Save to a slow drive?" else "This drive is almost full") },
            text = { Text(slowText() + (if (fastDrive != null && fastDrive != driveHere) " For faster transfers, choose a folder on ${fastDrive.name}." else "")) },
            confirmButton = { TextButton(onClick = { slowAsk = null; go() }) { Text("Upload here anyway") } },
            dismissButton = {
                if (fastDrive != null && fastDrive != driveHere) TextButton(onClick = { slowAsk = null; path = "/" + fastDrive.name }) { Text("Go to ${fastDrive.name}") }
                else TextButton(onClick = { slowAsk = null }) { Text("Cancel") }
            },
        )
    }

    // Follow the phone: when it switches Wi-Fi (house Wi-Fi <-> NAS hotspot), reconnect over the new network by itself.
    var netTick by remember { mutableIntStateOf(0) }
    var netKey by remember { mutableStateOf(networkKey(ctx)) }
    DisposableEffect(Unit) {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) { main.post { netTick++ } }
            override fun onLost(network: android.net.Network) { main.post { netTick++ } }
            override fun onLinkPropertiesChanged(network: android.net.Network, lp: android.net.LinkProperties) { main.post { netTick++ } }
        }
        try { cm.registerDefaultNetworkCallback(cb) } catch (_: Exception) {}
        onDispose { try { cm.unregisterNetworkCallback(cb) } catch (_: Exception) {} }
    }
    LaunchedEffect(netTick) {
        kotlinx.coroutines.delay(2500) // let the new network settle (restarts on every change)
        val k = networkKey(ctx)
        if (k == netKey) return@LaunchedEffect
        netKey = k
        // Only links that ride on the phone's normal network move; a direct Wi-Fi Direct link stays as it is.
        if (!cl.isLocal && cl.route != Route.HOTSPOT && reconnecting == null && k != "none") reconnect(only = Route.LAN, followed = true)
    }

    LaunchedEffect(path) { selected = emptySet(); search = null }
    LaunchedEffect(path, reload) {
        error = null
        val cacheKey = "${cl.info.id}|$path"
        FolderCache.get(cacheKey)?.let { items = it } ?: run { if (items != null && FolderCache.lastPath != cacheKey) items = null }
        FolderCache.lastPath = cacheKey
        try {
            items = cl.list(path).also { FolderCache.put(cacheKey, it) }
            info = cl.info()
            autoFailover = true
        } catch (e: SignInRequired) {
            needSignIn = true
            error = "Please sign in again"
        } catch (e: app.phonenas.connect.StorageError) {
            error = e.message ?: "The NAS refused"
        } catch (e: java.io.IOException) {
            // The current route dropped (left the Wi-Fi, hotspot restarted…): try the other routes once by itself.
            if (autoFailover) {
                autoFailover = false; error = null
                // First try the NAS's other addresses on this route (e.g. its hotspot gateway), then other routes.
                if (cl.heal()) { reload++; return@LaunchedEffect }
                reconnect(skip = cl.route); return@LaunchedEffect
            }
            error = e.message ?: "Connection lost"
        } catch (e: Exception) {
            error = e.message ?: "Failed to load"
        }
    }

    fun run(label: String, block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: Exception) {
                toast(ctx, "$label failed: ${e.message}")
            } finally {
                transfer = null
                reload++
            }
        }
    }

    var moveUpload by remember { mutableStateOf(false) } // "upload & delete originals"
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        Transfers.uploadFiles(ctx, cl, path, uris, move = moveUpload)
    }
    // Folders: the system picker returns one folder, so we show what's inside it and let the user tick
    // several sub-folders (and add more folders from elsewhere) before uploading them together.
    var folderPick by remember { mutableStateOf<List<Uri>?>(null) }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) folderPick = folderPick.orEmpty() + uri
    }
    // Android's own folder picker allows ONE folder at a time (and not the top of internal storage), so with
    // "All files access" we use our own browser where any number of folders/files can be ticked, from anywhere.
    var phonePick by remember { mutableStateOf(false) }
    var askAllFiles by remember { mutableStateOf(false) }
    fun chooseFolders() {
        if (app.phonenas.storage.StorageFactory.hasAllFilesAccess()) phonePick = true
        else askAllFiles = true
    }
    if (phonePick) PhoneFolderPicker(move = moveUpload, onDismiss = { phonePick = false }) { items ->
        phonePick = false
        Transfers.uploadItems(ctx, cl, path, items, move = moveUpload)
        toast(ctx, if (moveUpload) "Moving to the NAS" else "Uploading")
    }
    if (askAllFiles) AlertDialog(
        onDismissRequest = { askAllFiles = false },
        title = { Text("Choose several folders at once?") },
        text = {
            Text("Android's folder picker only takes one folder at a time. Allow Phone NAS to see all files on this phone, " +
                "and you can tick as many folders as you like - from anywhere. (Come back and tap the option again after allowing.)")
        },
        confirmButton = {
            TextButton(onClick = {
                askAllFiles = false
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    try {
                        ctx.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}")))
                    } catch (_: Exception) { ctx.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                } else ctx.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
            }) { Text("Allow") }
        },
        dismissButton = { TextButton(onClick = { askAllFiles = false; pickFolder.launch(null) }) { Text("One folder at a time") } },
    )
    folderPick?.let { roots ->
        FolderPickDialog(
            roots = roots,
            move = moveUpload,
            onAddFolder = { pickFolder.launch(null) },
            onDismiss = { folderPick = null },
            onUpload = { items ->
                folderPick = null
                Transfers.uploadItems(ctx, cl, path, items, move = moveUpload)
                toast(ctx, if (moveUpload) "Moving to the NAS" else "Uploading")
            },
        )
    }

    /** Download to the cache and hand the file to another app (formats we can't show ourselves). */
    fun openExternally(e: RemoteEntry) = run("Open") {
        val p = child(e.name)
        val dir = File(ctx.cacheDir, "open").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val f = File(dir, e.name)
        f.outputStream().use { out -> cl.download(p, out) { d, t -> transfer = Transfer("Opening ${e.name}", d, t) } }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
        try {
            ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(uri, e.mime.ifEmpty { "*/*" }).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Open with"))
        } catch (_: Exception) { toast(ctx, "No app can open this file type") }
    }

    fun open(e: RemoteEntry) {
        val p = child(e.name)
        if (isImage(e)) { viewing = p to e; return }
        // Videos and music: the built-in player, or the external player the user picked (MX Player, VLC...).
        if (e.mime.startsWith("video/") || e.mime.startsWith("audio/")) {
            when (val choice = Players.choice(ctx)) {
                Players.ASK -> chooseFor = p to e
                Players.BUILTIN -> playing = p to e
                else -> if (!Players.launch(ctx, cl, p, e, choice)) chooseFor = p to e
            }
            return
        }
        run("Open") {
            val dir = File(ctx.cacheDir, "open").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
            val f = File(dir, e.name)
            f.outputStream().use { out -> cl.download(p, out) { d, t -> transfer = Transfer("Opening ${e.name}", d, t) } }
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
            try {
                ctx.startActivity(
                    Intent(Intent.ACTION_VIEW).setDataAndType(uri, e.mime.ifEmpty { "*/*" })
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                )
            } catch (_: Exception) {
                toast(ctx, "No app can open this file type")
            }
        }
    }

    fun download(list: List<RemoteEntry>, move: Boolean = false) {
        Transfers.download(ctx, cl, path, list, move)
        toast(ctx, if (move) "Moving to Download/PhoneNAS" else "Downloading to Download/PhoneNAS")
    }
    var confirmMove by remember { mutableStateOf<List<RemoteEntry>?>(null) }
    var moveReq by remember { mutableStateOf<MoveReq?>(null) }
    fun cutOrCopy(list: List<RemoteEntry>, cut: Boolean) {
        if (list.isEmpty()) return
        NasClipboard.clip = Clip(cl.info.id, path, list, cut)
        toast(ctx, "${if (cut) "Cut" else "Copied"} ${list.size} item${if (list.size == 1) "" else "s"} - open a folder and tap Paste here")
    }
    fun paste(c: Clip) {
        val dest = path
        run(if (c.cut) "Move" else "Copy") {
            val n = c.entries.size
            c.entries.forEachIndexed { i, e ->
                transfer = Transfer("${if (c.cut) "Moving" else "Copying"} ${e.name}", i.toLong(), n.toLong(), items = true)
                cl.moveTo(if (c.fromDir == "/") "/${e.name}" else "${c.fromDir}/${e.name}", dest, copy = !c.cut)
            }
            if (c.cut) NasClipboard.clip = null // pasted = moved; a copy can be pasted again elsewhere
            toast(ctx, "${if (c.cut) "Moved" else "Copied"} $n item${if (n == 1) "" else "s"} here")
        }
    }

    BackHandler {
        when {
            selected.isNotEmpty() -> selected = emptySet()
            fromGallery != null && path == fromGallery -> { fromGallery = null; typeFilter = TypeFilter.ALL; gallery = true }
            path != "/" -> path = path.substringBeforeLast('/').ifEmpty { "/" }
            else -> onExit()
        }
    }
    val selEntries = items.orEmpty().filter { it.name in selected }
    val visible = remember(items, sortBy, sortDesc, typeFilter, search) {
        val q = search?.trim()?.lowercase().orEmpty()
        sortEntries(
            items.orEmpty().filter { (it.dir && typeFilter == TypeFilter.ALL || matches(it, typeFilter)) && (q.isEmpty() || it.name.lowercase().contains(q)) },
            sortBy, sortDesc,
        )
    }

    Scaffold(
        topBar = {
            if (selected.isNotEmpty()) TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                navigationIcon = { IconButton(onClick = { selected = emptySet() }) { Icon(Icons.Filled.Close, "Cancel selection") } },
                title = { Text("${selected.size} selected") },
                actions = {
                    IconButton(onClick = { selected = visible.map { it.name }.toSet() }) { Icon(Icons.Filled.SelectAll, "Select all") }
                    IconButton(onClick = { download(selEntries); selected = emptySet() }) { Icon(Icons.Filled.Download, "Download") }
                    IconButton(onClick = { cutOrCopy(selEntries, true); selected = emptySet() }) { Icon(Icons.Filled.ContentCut, "Cut") }
                    IconButton(onClick = { deleteSel = true }) { Icon(Icons.Filled.DeleteOutline, "Delete", tint = Bad) }
                    Box {
                        var more by remember { mutableStateOf(false) }
                        IconButton(onClick = { more = true }) { Icon(Icons.Filled.MoreVert, "More") }
                        DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                            DropdownMenuItem(text = { Text("Copy") }, leadingIcon = { Icon(Icons.Filled.ContentCopy, null) },
                                onClick = { more = false; cutOrCopy(selEntries, false); selected = emptySet() })
                            DropdownMenuItem(text = { Text("Move to another folder…") }, leadingIcon = { Icon(Icons.Filled.DriveFileMove, null) },
                                onClick = { more = false; moveReq = MoveReq(path, selEntries, false); selected = emptySet() })
                            DropdownMenuItem(text = { Text("Copy to another folder…") }, leadingIcon = { Icon(Icons.Filled.FileCopy, null) },
                                onClick = { more = false; moveReq = MoveReq(path, selEntries, true); selected = emptySet() })
                            DropdownMenuItem(text = { Text("Move to this phone") }, leadingIcon = { Icon(Icons.Filled.PhoneAndroid, null) },
                                onClick = { more = false; confirmMove = selEntries; selected = emptySet() })
                            if (selected.size == 1) DropdownMenuItem(text = { Text("Rename") }, leadingIcon = { Icon(Icons.Filled.Edit, null) },
                                onClick = { more = false; renameFor = selEntries.first(); selected = emptySet() })
                        }
                    }
                },
            ) else TopAppBar(
                title = {
                    Column {
                        Text(cl.info.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val how = remember(cl, netTick) { routeText(ctx, cl) }
                        Text(
                            how + (info?.let { " · ${humanBytes(it.free)} free" } ?: ""),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (cl.route == Route.RELAY) Warn else Ok,
                            maxLines = 1,
                        )
                    }
                },
                navigationIcon = { IconButton(onClick = onExit) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Disconnect") } },
                actions = {
                    if (cl.isLocal) IconButton(onClick = {
                        scope.launch { try { specsSheet = cl.specs() } catch (e: Exception) { toast(ctx, "Couldn't load specs: ${e.message}") } }
                    }) { Icon(Icons.Filled.Info, "NAS specs") }
                    else {
                        IconButton(onClick = { nasSettingsOpen = true }) { Icon(Icons.Filled.Dns, "NAS - all NAS features") }
                        IconButton(onClick = { accountOpen = true }) { Icon(Icons.Filled.ManageAccounts, "Settings - username & password") }
                    }
                    IconButton(onClick = { gallery = true }) { Icon(Icons.Filled.PhotoLibrary, "Gallery") }
                    IconButton(onClick = { search = if (search == null) "" else null }) { Icon(Icons.Filled.Search, "Search") }
                    IconButton(onClick = { grid = !grid; savePrefs() }) { Icon(if (grid) Icons.AutoMirrored.Filled.ViewList else Icons.Filled.GridView, if (grid) "List view" else "Grid view") }
                    IconButton(onClick = { if (visible.isNotEmpty()) selected = setOf(visible.first().name) }) { Icon(Icons.Filled.Checklist, "Select") }
                    IconButton(onClick = { reload++ }) { Icon(Icons.Filled.Refresh, "Refresh") }
                },
            )
        },
        bottomBar = {
            val c = NasClipboard.clip
            if (c != null && c.nasId == cl.info.id && selected.isEmpty()) {
                val moving = c.entries.filter { it.dir }.map { if (c.fromDir == "/") "/${it.name}" else "${c.fromDir}/${it.name}" }
                val intoItself = c.cut && moving.any { path == it || path.startsWith("$it/") }
                val sameFolder = c.cut && path == c.fromDir
                Surface(tonalElevation = 6.dp, shadowElevation = 6.dp) {
                    Row(
                        Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(if (c.cut) Icons.Filled.ContentCut else Icons.Filled.ContentCopy, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                (if (c.entries.size == 1) c.entries[0].name else "${c.entries.size} items") + if (c.cut) " cut" else " copied",
                                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                when {
                                    intoItself -> "Can't paste a folder into itself"
                                    sameFolder -> "Open the folder to move it to"
                                    else -> "Paste into this folder"
                                },
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(onClick = { NasClipboard.clip = null }) { Text("Cancel") }
                        Button(enabled = !intoItself && !sameFolder && transfer == null, onClick = { paste(c) }) {
                            Icon(Icons.Filled.ContentPaste, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Paste here")
                        }
                    }
                }
            }
        },
        floatingActionButton = {
            if (selected.isEmpty()) Box {
                ExtendedFloatingActionButton(onClick = { uploadMenu = true }, icon = { Icon(Icons.Filled.Add, null) }, text = { Text("Upload") })
                DropdownMenu(expanded = uploadMenu, onDismissRequest = { uploadMenu = false }) {
                    DropdownMenuItem(text = { Text("Upload files") }, leadingIcon = { Icon(Icons.Filled.UploadFile, null) },
                        onClick = { uploadMenu = false; moveUpload = false; guardSlow { pickFiles.launch(arrayOf("*/*")) } })
                    DropdownMenuItem(text = { Text("Upload folders") }, leadingIcon = { Icon(Icons.Filled.DriveFolderUpload, null) },
                        onClick = { uploadMenu = false; moveUpload = false; folderPick = null; guardSlow { chooseFolders() } })
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Column { Text("Upload files & delete originals"); Text("Frees space on this phone", style = MaterialTheme.typography.bodySmall) } },
                        leadingIcon = { Icon(Icons.Filled.DriveFileMove, null) },
                        onClick = { uploadMenu = false; moveUpload = true; guardSlow { pickFiles.launch(arrayOf("*/*")) } })
                    DropdownMenuItem(
                        text = { Column { Text("Move folders to the NAS"); Text("Uploads, then deletes them from this phone", style = MaterialTheme.typography.bodySmall) } },
                        leadingIcon = { Icon(Icons.Filled.DriveFileMove, null) },
                        onClick = { uploadMenu = false; moveUpload = true; folderPick = null; guardSlow { chooseFolders() } })
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text("New folder") }, leadingIcon = { Icon(Icons.Filled.CreateNewFolder, null) },
                        onClick = { uploadMenu = false; newFolder = true })
                }
            }
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            // Breadcrumbs
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                val parts = path.split('/').filter { it.isNotEmpty() }
                AssistChip(onClick = { path = "/" }, label = { Text("Home") }, leadingIcon = { Icon(Icons.Filled.Home, null, Modifier.size(16.dp)) })
                parts.forEachIndexed { i, p ->
                    Icon(Icons.Filled.ChevronRight, null, Modifier.size(16.dp))
                    AssistChip(onClick = { path = "/" + parts.take(i + 1).joinToString("/") }, label = { Text(p, maxLines = 1) })
                }
            }
            info?.takeIf { it.total > 0 }?.let {
                LinearProgressIndicator(
                    progress = { (1f - it.free.toFloat() / it.total).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            search?.let { q ->
                OutlinedTextField(
                    q, { search = it }, singleLine = true, placeholder = { Text("Search this folder") },
                    leadingIcon = { Icon(Icons.Filled.Search, null) },
                    trailingIcon = { IconButton(onClick = { search = null }) { Icon(Icons.Filled.Close, "Close search") } },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Box {
                    AssistChip(
                        onClick = { sortMenu = true },
                        label = { Text("${sortBy.label} ${if (sortDesc) "↓" else "↑"}") },
                        leadingIcon = { Icon(Icons.AutoMirrored.Filled.Sort, null, Modifier.size(16.dp)) },
                    )
                    DropdownMenu(sortMenu, { sortMenu = false }) {
                        SortBy.entries.forEach { b ->
                            DropdownMenuItem(
                                text = { Text(b.label + if (b == sortBy) (if (sortDesc) "  ↓" else "  ↑") else "") },
                                onClick = {
                                    if (b == sortBy) sortDesc = !sortDesc else { sortBy = b; sortDesc = b == SortBy.DATE || b == SortBy.SIZE }
                                    sortMenu = false; savePrefs()
                                },
                            )
                        }
                    }
                }
                TypeFilter.entries.forEach { f ->
                    FilterChip(selected = typeFilter == f, onClick = { typeFilter = f }, label = { Text(f.label) })
                }
            }
            // The NAS is portable: warn before its battery runs out.
            var nasBattery by remember { mutableStateOf<RemoteInfo?>(null) }
            LaunchedEffect(cl) { while (true) { try { nasBattery = cl.info() } catch (_: Exception) {}; kotlinx.coroutines.delay(60_000) } }
            nasBattery?.takeIf { it.battery in 0..20 && !it.charging }?.let { b ->
                Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.BatteryAlert, null, tint = MaterialTheme.colorScheme.onErrorContainer)
                        Spacer(Modifier.width(10.dp))
                        Text("The NAS battery is low (${b.battery}%) - plug the NAS phone into a charger or power bank.",
                            color = MaterialTheme.colorScheme.onErrorContainer)
                    }
                }
            }
            // In a folder on a slow (or nearly full) drive: say so, with a way to the fast one
            if (slowHere || fullHere) Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Speed, null, tint = Warn)
                    Spacer(Modifier.width(10.dp))
                    Text(slowText(), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    if (fastDrive != null && fastDrive != driveHere) TextButton(onClick = { path = "/" + fastDrive.name }) { Text("Go to ${fastDrive.name}") }
                }
            }
            // The NAS phone runs a VPN (Surfshark...): on its hotspot this phone can browse through it via the NAS's relay.
            var nasPing by remember { mutableStateOf<org.json.JSONObject?>(null) }
            var vpnHidden by remember { mutableStateOf(false) }
            LaunchedEffect(cl, netTick) { nasPing = if (cl.isLocal) null else cl.ping() }
            nasPing?.takeIf { p -> !vpnHidden && p.optBoolean("vpn") && p.optInt("proxy") > 0 && cl.info.bridge && onPickedNetwork(ctx, cl.info, true) }?.let { p ->
                val host = android.net.Uri.parse(cl.base).host ?: ""
                val port = p.optInt("proxy")
                Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.VpnKey, null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(10.dp))
                            Text("Use the NAS's VPN", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            IconButton(onClick = { vpnHidden = true }) { Icon(Icons.Filled.Close, "Hide") }
                        }
                        Text("The NAS phone has a VPN on. To browse through it, set this Wi-Fi's proxy once: Wi-Fi settings → \"${cl.info.ssid}\" → " +
                            "Proxy → Manual → Host $host · Port $port. Browsers and most apps then use the VPN.",
                            style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                                    .setPrimaryClip(android.content.ClipData.newPlainText("Proxy", "$host:$port"))
                                toast(ctx, "Copied $host:$port")
                            }) { Text("Copy $host") }
                            TextButton(onClick = {
                                try { ctx.startActivity(Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)) } catch (_: Exception) {}
                            }) { Text("Wi-Fi settings") }
                        }
                    }
                }
            }
            TransfersPanel(transfers)
            transfer?.let { t ->
                Card(Modifier.fillMaxWidth().padding(12.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Text(t.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(6.dp))
                        if (t.total > 0) LinearProgressIndicator(progress = { t.done.toFloat() / t.total }, modifier = Modifier.fillMaxWidth())
                        else LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(
                            if (t.items) "${t.done} of ${t.total}" else humanBytes(t.done) + if (t.total > 0) " / ${humanBytes(t.total)}" else "",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
            when {
                reconnecting != null -> Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(12.dp))
                    Text(reconnecting!!)
                }
                error != null -> Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(error!!, color = Bad)
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = { reload++ }) { Text("Retry") }
                        Button(onClick = { reconnect() }) { Text("Reconnect") }
                    }
                }
                items == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                visible.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(if (items!!.isEmpty()) "This folder is empty" else "Nothing matches", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                grid -> androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
                    columns = androidx.compose.foundation.lazy.grid.GridCells.Adaptive(112.dp),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 6.dp, end = 6.dp, bottom = 96.dp),
                ) {
                    items(visible.size, key = { visible[it].name }) { i ->
                        val e = visible[i]
                        val isSel = e.name in selected
                        GridTile(cl, child(e.name), e, isSel,
                            onClick = {
                                when {
                                    selected.isNotEmpty() -> selected = if (isSel) selected - e.name else selected + e.name
                                    e.dir -> path = child(e.name)
                                    else -> open(e)
                                }
                            },
                            onLongClick = { selected = if (isSel) selected - e.name else selected + e.name })
                    }
                }
                else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 96.dp)) {
                    items(visible, key = { it.name }) { e ->
                        val isSel = e.name in selected
                        FileRow(cl, child(e.name), e,
                            selecting = selected.isNotEmpty(), isSelected = isSel,
                            onClick = {
                                when {
                                    selected.isNotEmpty() -> selected = if (isSel) selected - e.name else selected + e.name
                                    e.dir -> path = child(e.name)
                                    else -> open(e)
                                }
                            },
                            onLongClick = { selected = if (isSel) selected - e.name else selected + e.name },
                            onDownload = { download(listOf(e)) },
                            onMenu = { menuFor = e })
                    }
                }
            }
        }
    }

    if (gallery) {
        Surface(Modifier.fillMaxSize()) {
            GalleryScreen(cl, onClose = { gallery = false }) { album ->
                // Open the album as a photo grid, newest first (doesn't change the saved browsing preferences).
                gallery = false
                selected = emptySet(); search = null
                path = album.path; fromGallery = album.path
                typeFilter = TypeFilter.MEDIA; grid = true; sortBy = SortBy.DATE; sortDesc = true
            }
        }
        return
    }

    viewing?.let { (p, _) ->
        val photos = visible.filter { isImage(it) }.map { child(it.name) to it }
        PhotoViewer(
            cl, photos, photos.indexOfFirst { it.first == p }.coerceAtLeast(0),
            onClose = { viewing = null },
            onDownload = { e -> download(listOf(e)) },
            onDelete = { dp, _ -> viewing = null; run("Delete") { cl.delete(dp) } },
            onOpenWith = { e -> openExternally(e) },
        )
        return
    }

    playing?.let { (p, e) ->
        // Play the folder as a playlist, starting at the tapped file.
        val media = visible.filter { !it.dir && (it.mime.startsWith("video/") || it.mime.startsWith("audio/")) }
            .map { child(it.name) to it }
        val start = media.indexOfFirst { it.first == p }.coerceAtLeast(0)
        // Subtitle files in this folder (film.srt / film.en.vtt / film.ass) load automatically.
        val subs = items.orEmpty().filter { !it.dir && it.name.substringAfterLast('.').lowercase() in setOf("srt", "vtt", "ass", "ssa") }
            .map { child(it.name) to it }
        VideoPlayer(cl, media.ifEmpty { listOf(p to e) }, if (media.isEmpty()) 0 else start, subs, onClose = { playing = null })
        return
    }

    if (routeMenu) RouteDialog(cl, onDismiss = { routeMenu = false }) { r ->
        routeMenu = false
        autoFailover = true
        reconnect(only = r)
    }

    if (needSignIn) SignInDialog(cl, onDismiss = { needSignIn = false }) {
        needSignIn = false
        NasConfig(ctx).saveServer(cl.info)
        reload++
    }

    specsSheet?.let { js ->
        ModalBottomSheet(onDismissRequest = { specsSheet = null }) {
            Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 32.dp).verticalScroll(rememberScrollState())) {
                js.optJSONObject("bench")?.let { app.phonenas.bench.BenchResult.fromJson(it) }?.let { r ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ScoreRing(r.score, 72)
                        Spacer(Modifier.width(14.dp))
                        Column {
                            Text(r.verdict, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = scoreColor(r.score))
                            Text("≈${"%.0f".format(r.effectiveMBs)} MB/s · write ${"%.0f".format(r.writeMBs)} · read ${"%.0f".format(r.readMBs)} MB/s", style = MaterialTheme.typography.bodySmall)
                            Text("Good for: " + r.bestFor.joinToString(", "), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
                val groups = js.optJSONArray("groups")
                for (gi in 0 until (groups?.length() ?: 0)) {
                    val g = groups!!.getJSONObject(gi)
                    Text(g.optString("title"), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
                    val items = g.optJSONArray("items")
                    for (ii in 0 until (items?.length() ?: 0)) {
                        val it = items!!.getJSONObject(ii)
                        Row(Modifier.padding(vertical = 2.dp)) {
                            Text(it.optString("k"), Modifier.weight(0.42f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(it.optString("v"), Modifier.weight(0.58f), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }

    menuFor?.let { e ->
        ModalBottomSheet(onDismissRequest = { menuFor = null }) {
            Text(e.name, Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.titleMedium, maxLines = 2)
            SheetItem(Icons.Filled.Download, if (e.dir) "Download folder to this phone" else "Download to this phone") { menuFor = null; download(listOf(e)) }
            SheetItem(Icons.Filled.CheckBox, "Select") { menuFor = null; selected = selected + e.name }
            if (e.mime.startsWith("video/") || e.mime.startsWith("audio/"))
                SheetItem(Icons.Filled.PlayCircleOutline, "Play with…") { menuFor = null; chooseFor = child(e.name) to e }
            SheetItem(Icons.Filled.ContentCut, "Cut") { menuFor = null; cutOrCopy(listOf(e), true) }
            SheetItem(Icons.Filled.ContentCopy, "Copy") { menuFor = null; cutOrCopy(listOf(e), false) }
            SheetItem(Icons.Filled.DriveFileMove, "Move to another folder…") { menuFor = null; moveReq = MoveReq(path, listOf(e), false) }
            SheetItem(Icons.Filled.FileCopy, "Copy to another folder…") { menuFor = null; moveReq = MoveReq(path, listOf(e), true) }
            SheetItem(Icons.Filled.Edit, "Rename") { menuFor = null; renameFor = e }
            SheetItem(Icons.Filled.DeleteOutline, "Delete", Bad) { menuFor = null; deleteFor = e }
            Spacer(Modifier.height(24.dp))
        }
    }
    renameFor?.let { e ->
        TextDialog("Rename", e.name, onDismiss = { renameFor = null }) { n ->
            renameFor = null
            run("Rename") { cl.rename(child(e.name), n) }
        }
    }
    deleteFor?.let { e ->
        AlertDialog(
            onDismissRequest = { deleteFor = null },
            title = { Text("Delete ${e.name}?") },
            text = { Text(if (e.dir) "The folder and everything in it will be deleted from the NAS." else "The file will be deleted from the NAS.") },
            confirmButton = { TextButton(onClick = { deleteFor = null; run("Delete") { cl.delete(child(e.name)) } }) { Text("Delete", color = Bad) } },
            dismissButton = { TextButton(onClick = { deleteFor = null }) { Text("Cancel") } },
        )
    }
    chooseFor?.let { (p, e) ->
        PlayerChooser(cl, onDismiss = { chooseFor = null }) { pkg, remember ->
            chooseFor = null
            if (remember) Players.setChoice(ctx, pkg)
            if (pkg == Players.BUILTIN) playing = p to e else Players.launch(ctx, cl, p, e, pkg)
        }
    }

    if (nasSettingsOpen) NasPanel(cl, onDismiss = { nasSettingsOpen = false }, onSpecs = {
        scope.launch { try { specsSheet = cl.specs() } catch (e: Exception) { toast(ctx, "Couldn't load specs: ${e.message}") } }
    })
    if (accountOpen) AccountSettingsDialog(cl, onDismiss = { accountOpen = false })

    moveReq?.let { m ->
        NasFolderPicker(cl, m, onDismiss = { moveReq = null }) { dest ->
            moveReq = null
            val verb = if (m.copy) "Copy" else "Move"
            run(verb) {
                val n = m.entries.size
                m.entries.forEachIndexed { i, e ->
                    transfer = Transfer("${if (m.copy) "Copying" else "Moving"} ${e.name}", i.toLong(), n.toLong(), items = true)
                    cl.moveTo(if (m.fromDir == "/") "/${e.name}" else "${m.fromDir}/${e.name}", dest, m.copy)
                }
                val where = dest.substringAfterLast('/').ifEmpty { "Home" }
                toast(ctx, "${if (m.copy) "Copied" else "Moved"} $n item${if (n == 1) "" else "s"} to $where")
            }
        }
    }

    confirmMove?.let { list ->
        AlertDialog(
            onDismissRequest = { confirmMove = null },
            title = { Text("Move ${list.size} item(s) to this phone?") },
            text = { Text("They're downloaded to Download/PhoneNAS, then deleted from the NAS - each file only after it has fully arrived.") },
            confirmButton = { TextButton(onClick = { confirmMove = null; download(list, move = true) }) { Text("Move") } },
            dismissButton = { TextButton(onClick = { confirmMove = null }) { Text("Cancel") } },
        )
    }

    if (deleteSel) {
        val list = selEntries
        AlertDialog(
            onDismissRequest = { deleteSel = false },
            title = { Text("Delete ${list.size} item(s)?") },
            text = {
                Text(
                    list.take(5).joinToString("\n") { (if (it.dir) "📁 " else "") + it.name } +
                        (if (list.size > 5) "\n…and ${list.size - 5} more" else "") +
                        "\n\nThey will be deleted from the NAS" + (if (list.any { it.dir }) ", including everything inside the folders." else "."),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteSel = false; selected = emptySet()
                    run("Delete") { for (e in list) cl.delete(child(e.name)) }
                }) { Text("Delete", color = Bad) }
            },
            dismissButton = { TextButton(onClick = { deleteSel = false }) { Text("Cancel") } },
        )
    }
    if (newFolder) TextDialog("New folder", "", onDismiss = { newFolder = false }) { n ->
        newFolder = false
        run("Create folder") { cl.mkdir(child(n)) }
    }
}

@Composable
private fun SheetItem(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, tint: Color = Color.Unspecified, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 24.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = if (tint == Color.Unspecified) LocalContentColor.current else tint)
        Spacer(Modifier.width(16.dp))
        Text(text, color = tint)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileRow(
    client: NasClient, fullPath: String, e: RemoteEntry,
    selecting: Boolean, isSelected: Boolean,
    onClick: () -> Unit, onLongClick: () -> Unit, onDownload: () -> Unit, onMenu: () -> Unit,
) {
    val thumbable = !e.dir && (e.mime.startsWith("image/") || e.mime.startsWith("video/"))
    val ctx = LocalContext.current
    ListItem(
        modifier = Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick),
        colors = if (isSelected) ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.secondaryContainer) else ListItemDefaults.colors(),
        leadingContent = {
            Box(Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                Icon(iconFor(e), null, tint = if (e.dir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                if (thumbable) coil.compose.AsyncImage(
                    model = Images.thumb(ctx, client, fullPath, e), imageLoader = Images.loader(ctx, client),
                    contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
                )
            }
        },
        headlineContent = { Text(e.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            val date = if (e.mtime > 0) DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(e.mtime)) else ""
            Text(if (e.dir) date else listOf(humanBytes(e.size), date).filter { it.isNotEmpty() }.joinToString(" · "))
        },
        trailingContent = {
            if (selecting) Checkbox(isSelected, { onClick() })
            else Row {
                IconButton(onClick = onDownload) { Icon(Icons.Filled.Download, "Download") }
                IconButton(onClick = onMenu) { Icon(Icons.Filled.MoreVert, "More") }
            }
        },
    )
}

private fun iconFor(e: RemoteEntry) = when {
    e.dir -> Icons.Filled.Folder
    e.mime.startsWith("image/") -> Icons.Filled.Image
    e.mime.startsWith("video/") -> Icons.Filled.Movie
    e.mime.startsWith("audio/") -> Icons.Filled.MusicNote
    e.mime == "application/pdf" -> Icons.Filled.PictureAsPdf
    e.mime.contains("zip") || e.mime.contains("compressed") -> Icons.Filled.FolderZip
    else -> Icons.AutoMirrored.Filled.InsertDriveFile
}

private fun queryNameSize(ctx: Context, uri: Uri): Pair<String, Long> {
    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            val name = c.getString(0) ?: "file"
            val size = if (c.isNull(1)) -1L else c.getLong(1)
            return name to size
        }
    }
    return (uri.lastPathSegment ?: "file") to -1L
}


/** Username/password for the NAS account; on success the client holds a session token. */
@Composable
fun SignInDialog(client: NasClient, onDismiss: () -> Unit, onSignedIn: () -> Unit) {
    val scope = rememberCoroutineScope()
    var user by remember { mutableStateOf(client.info.user) }
    var pass by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        icon = { Icon(Icons.Filled.Lock, null) },
        title = { Text("Sign in to ${client.info.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("via ${client.route.label}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(user, { user = it.trim() }, label = { Text("Username") }, singleLine = true)
                OutlinedTextField(
                    pass, { pass = it }, label = { Text("Password") }, singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                )
                err?.let { Text(it, color = Bad, style = MaterialTheme.typography.bodySmall) }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && user.isNotEmpty() && pass.isNotEmpty(), onClick = {
                busy = true; err = null
                scope.launch {
                    try {
                        client.signIn(user, pass); onSignedIn()
                    } catch (e: Exception) {
                        err = e.message ?: "Sign-in failed"
                    } finally {
                        busy = false
                    }
                }
            }) { Text("Sign in") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") } },
    )
}


/** Pick how to reach the NAS: its Wi-Fi network, its own hotspot, or the internet relay. */
@Composable
private fun RouteDialog(client: NasClient, onDismiss: () -> Unit, onPick: (Route) -> Unit) {
    val ctx = LocalContext.current
    val routes = NasClient.routes(client.info)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Connect to ${client.info.name} via") },
        text = {
            Column {
                routes.forEach { r ->
                    val (icon, detail) = when (r) {
                        Route.LAN -> Icons.Filled.Wifi to "Same Wi-Fi network as the NAS (fastest when you're home)"
                        Route.HOTSPOT -> Icons.Filled.WifiTethering to (
                            (if (client.info.bridge) "Join the NAS phone's Mobile Hotspot \"${client.info.ssid}\" - the NAS plus internet."
                            else "Join \"${client.info.ssid}\" directly - works with no router or internet.") +
                                if (NasClient.hotspotDropsWifi(ctx)) " This phone will leave its current Wi-Fi while connected." else " Your Wi-Fi stays connected."
                            )
                        Route.RELAY -> Icons.Filled.Public to "Through the internet, from anywhere"
                    }
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { onPick(r) }.padding(vertical = 10.dp, horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(icon, null, tint = if (r == client.route) Ok else MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(r.label + if (r == client.route) "  (connected)" else "", fontWeight = FontWeight.Medium)
                            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (routes.size < 2) Text(
                    "Turn on \"Offline hotspot\" on the NAS to also connect without a router, then scan its QR code again.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}


/** Transfer queue: progress, speed, pause/resume, cancel, and a per-file list with its own cancel buttons. */
@Composable
private fun TransfersPanel(list: List<TransferItem>) {
    if (list.isEmpty()) return
    var expanded by remember { mutableStateOf(true) }
    val active = list.count { it.active }
    val paused = list.count { it.state == TransferState.PAUSED }
    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { expanded = !expanded }) {
                Icon(Icons.Filled.SwapVert, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    when { active > 0 -> "$active transfer(s)"; paused > 0 -> "$paused paused"; else -> "Transfers finished" },
                    Modifier.weight(1f), fontWeight = FontWeight.Medium,
                )
                if (active > 0) TextButton(onClick = { Transfers.pauseAll() }) { Text("Pause all") }
                else if (paused > 0) TextButton(onClick = { Transfers.resumeAll() }) { Text("Resume all") }
                if (list.any { !it.active && it.state != TransferState.PAUSED }) TextButton(onClick = { Transfers.clearFinished() }) { Text("Clear") }
                Icon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null)
            }
            if (expanded) Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                list.reversed().forEach { TransferCard(it) }
            }
        }
    }
}

@Composable
private fun TransferCard(t: TransferItem) {
    var showFiles by remember { mutableStateOf(false) }
    val col = when (t.state) {
        TransferState.DONE -> Ok; TransferState.FAILED -> Bad; TransferState.CANCELLED, TransferState.PAUSED, TransferState.WAITING -> Warn
        else -> MaterialTheme.colorScheme.primary
    }
    Column(Modifier.padding(vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(if (t.upload) Icons.Filled.Upload else Icons.Filled.Download, null, Modifier.size(18.dp), tint = col)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f).clickable { showFiles = !showFiles }) {
                Text(
                    (if (t.move) (if (t.upload) "Move to NAS: " else "Move to phone: ") else "") + t.title,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                )
                if (t.total > 0 && t.state != TransferState.DONE) LinearProgressIndicator(
                    progress = { (t.done.toFloat() / t.total).coerceIn(0f, 1f) }, color = col,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                ) else if (t.state == TransferState.RUNNING) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 3.dp))
                val eta = if (t.bytesPerSec > 0 && t.total > t.done) " · ${fmtEta((t.total - t.done) / t.bytesPerSec)} left" else ""
                val files = t.files.size
                val doneFiles = t.files.count { it.state == FileState.DONE }
                Text(
                    listOfNotNull(
                        t.state.label,
                        if (files > 1) "$doneFiles/$files files" else null,
                        if (t.total > 0) "${humanBytes(t.done)} / ${humanBytes(t.total)}" else null,
                        if (t.bytesPerSec > 0) "${humanBytes(t.bytesPerSec)}/s$eta" else null,
                        t.error,
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = if (t.error != null) Bad else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            when (t.state) {
                TransferState.RUNNING, TransferState.QUEUED, TransferState.WAITING ->
                    IconButton(onClick = { Transfers.pause(t.id) }) { Icon(Icons.Filled.Pause, "Pause") }
                TransferState.PAUSED, TransferState.FAILED ->
                    IconButton(onClick = { Transfers.resume(t.id) }) { Icon(if (t.state == TransferState.FAILED) Icons.Filled.Refresh else Icons.Filled.PlayArrow, if (t.state == TransferState.FAILED) "Retry failed" else "Resume") }
                else -> {}
            }
            if (t.state != TransferState.DONE && t.state != TransferState.CANCELLED)
                IconButton(onClick = { Transfers.cancel(t.id) }) { Icon(Icons.Filled.Close, "Cancel") }
        }
        if (showFiles && t.files.isNotEmpty()) Column(Modifier.padding(start = 26.dp)) {
            val shown = t.files.take(200)
            shown.forEach { f ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val (icon, c) = when (f.state) {
                        FileState.DONE -> Icons.Filled.CheckCircle to Ok
                        FileState.ACTIVE -> Icons.Filled.Sync to MaterialTheme.colorScheme.primary
                        FileState.FAILED -> Icons.Filled.Error to Bad
                        FileState.SKIPPED -> Icons.Filled.Block to MaterialTheme.colorScheme.onSurfaceVariant
                        FileState.PENDING -> Icons.Filled.Schedule to MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Icon(icon, null, Modifier.size(14.dp), tint = c)
                    Spacer(Modifier.width(6.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            f.name + when (f.state) {
                                FileState.ACTIVE -> if (f.size > 0) "  ${f.done * 100 / f.size}%" else ""
                                FileState.SKIPPED -> "  (cancelled)"
                                else -> ""
                            },
                            style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        // the reason on its own line - long names used to push it out of sight
                        if (f.state == FileState.FAILED) Text(f.error ?: "Failed", style = MaterialTheme.typography.bodySmall, color = Bad, maxLines = 3)
                    }
                    if ((f.state == FileState.PENDING || f.state == FileState.ACTIVE) && t.state != TransferState.CANCELLED)
                        IconButton(onClick = { Transfers.cancelFile(t.id, f.key) }, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Filled.Close, "Cancel this file", Modifier.size(14.dp))
                        }
                    if (f.state == FileState.SKIPPED || (f.state == FileState.FAILED && t.state != TransferState.RUNNING && t.state != TransferState.WAITING))
                        TextButton(onClick = { Transfers.restoreFile(t.id, f.key) }, contentPadding = PaddingValues(horizontal = 8.dp), modifier = Modifier.height(28.dp)) {
                            Text(if (f.state == FileState.SKIPPED) "Restore" else "Retry", style = MaterialTheme.typography.labelSmall)
                        }
                }
            }
            if (t.files.size > shown.size) Text("…and ${t.files.size - shown.size} more", style = MaterialTheme.typography.bodySmall)
        }
    }
}

private typealias DocFile = androidx.documentfile.provider.DocumentFile

/**
 * Phone NAS's own multi-select browser of this phone's storage (needs "All files access"): go into any folder,
 * tick any number of folders and files - even in different places - then upload or move them all together.
 */
@Composable
private fun PhoneFolderPicker(move: Boolean, onDismiss: () -> Unit, onDone: (List<DocFile>) -> Unit) {
    val ctx = LocalContext.current
    val drives = remember { app.phonenas.storage.Drives.list(ctx) }
    var cur by remember { mutableStateOf<java.io.File?>(drives.singleOrNull()?.dir) }
    val chosen = remember { mutableStateMapOf<String, Boolean>() }
    var items by remember { mutableStateOf<List<java.io.File>?>(null) }
    LaunchedEffect(cur) {
        items = null
        items = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val d = cur ?: return@withContext drives.map { it.dir }
            (d.listFiles() ?: emptyArray()).filter { !it.name.startsWith(".") && !(it.name == "Android" && drives.any { r -> r.dir == d }) }
                .sortedWith(compareBy<java.io.File> { !it.isDirectory }.thenComparator { x, y -> NaturalOrder.compare(x.name, y.name) })
        }
    }
    fun label(f: java.io.File) = drives.firstOrNull { it.dir == f }?.name ?: f.name
    // a ticked folder already includes everything inside it
    val picked = chosen.filterValues { it }.keys.map { java.io.File(it) }
        .let { all -> all.filter { f -> all.none { o -> o != f && f.path.startsWith(o.path + "/") } } }
    val atRoot = cur == null || (drives.size == 1 && cur == drives[0].dir)
    // A full-screen layer over the file browser, in the app's own window (not a dialog): there Android reports the
    // status and navigation bars correctly, so the bottom buttons sit above the Back/Home/Recents buttons.
    androidx.activity.compose.BackHandler(onBack = onDismiss)
    run {
        Surface(Modifier.fillMaxSize().zIndex(10f), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = {
                        val c = cur
                        when {
                            c == null || atRoot -> onDismiss()
                            drives.any { it.dir == c } -> cur = null
                            else -> cur = c.parentFile
                        }
                    }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                    Column(Modifier.weight(1f)) {
                        Text(if (move) "Move to the NAS" else "Upload to the NAS", fontWeight = FontWeight.SemiBold)
                        Text(cur?.let { c -> drives.firstOrNull { c.path.startsWith(it.dir.path) }?.let { d -> d.name + c.path.removePrefix(d.dir.path) } ?: c.path } ?: "This phone",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    items?.takeIf { it.size > 1 && cur != null }?.let { list ->
                        val allOn = list.all { chosen[it.path] == true }
                        TextButton(onClick = { list.forEach { chosen[it.path] = !allOn } }) { Text(if (allOn) "Untick all" else "Tick all") }
                    }
                }
                Text("Tick folders and files - you can go into other folders and tick more. Tap a folder's name to open it.",
                    Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Box(Modifier.weight(1f)) {
                    val list = items
                    if (list == null) CircularProgressIndicator(Modifier.align(Alignment.Center))
                    else if (list.isEmpty()) Text("Empty folder", Modifier.align(Alignment.Center), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else LazyColumn(Modifier.fillMaxSize()) {
                        items(list, key = { it.path }) { f ->
                            val on = chosen[f.path] == true
                            // inside a ticked folder: shown as included
                            val inside = !on && picked.any { f.path.startsWith(it.path + "/") }
                            Row(Modifier.fillMaxWidth().clickable { if (f.isDirectory) cur = f else chosen[f.path] = !on }
                                .padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = on || inside, enabled = !inside, onCheckedChange = { chosen[f.path] = it })
                                Icon(if (f.isDirectory) Icons.Filled.Folder else Icons.Filled.Description, null,
                                    tint = if (f.isDirectory) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(label(f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (!f.isDirectory) Text(humanBytes(f.length()), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (f.isDirectory) Icon(Icons.Filled.ChevronRight, "Open", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                HorizontalDivider()
                Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    val folders = picked.count { it.isDirectory }
                    val files = picked.size - folders
                    Text(listOfNotNull(folders.takeIf { it > 0 }?.let { "$it folder(s)" }, files.takeIf { it > 0 }?.let { "$it file(s)" })
                        .joinToString(", ").ifEmpty { "Nothing ticked yet" }, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    if (picked.isNotEmpty()) TextButton(onClick = { chosen.clear() }) { Text("Clear") }
                    Button(enabled = picked.isNotEmpty(), onClick = { onDone(picked.map { DocFile.fromFile(it) }) }) { Text(if (move) "Move" else "Upload") }
                }
                if (move) Text("The originals are deleted from this phone after each file is safely on the NAS.",
                    Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp), style = MaterialTheme.typography.bodySmall, color = Warn)
            }
        }
    }
}

/**
 * Choose what to upload from the folder(s) picked with the system picker: the whole folder, or any mix of
 * the folders and files inside it. "Add another folder" picks more from elsewhere on the phone.
 */
@Composable
private fun FolderPickDialog(
    roots: List<Uri>,
    move: Boolean,
    onAddFolder: () -> Unit,
    onDismiss: () -> Unit,
    onUpload: (List<DocFile>) -> Unit,
) {
    val ctx = LocalContext.current
    // each picked folder with its contents (loaded off the main thread - big folders take a moment)
    var groups by remember { mutableStateOf<List<Pair<DocFile, List<DocFile>>>?>(null) }
    val chosen = remember { mutableStateMapOf<String, Boolean>() } // uri -> ticked
    LaunchedEffect(roots) {
        val loaded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            roots.mapNotNull { u ->
                val root = DocFile.fromTreeUri(ctx, u) ?: return@mapNotNull null
                val kids = root.listFiles().filter { !(it.name ?: "").startsWith(".") }
                    .sortedWith(compareBy<DocFile> { !it.isDirectory }.thenComparator { a, b -> NaturalOrder.compare(a.name ?: "", b.name ?: "") })
                root to kids
            }
        }
        // a newly picked folder starts with all its sub-folders ticked (or the folder itself when it has none)
        loaded.forEach { (root, kids) ->
            val keys = kids.map { it.uri.toString() } + root.uri.toString()
            if (keys.none { it in chosen }) {
                val subDirs = kids.filter { it.isDirectory }
                if (subDirs.isEmpty()) chosen[root.uri.toString()] = true
                else subDirs.forEach { chosen[it.uri.toString()] = true }
            }
        }
        groups = loaded
    }
    val all = groups.orEmpty()
    fun ticked(d: DocFile) = chosen[d.uri.toString()] == true
    val picked = all.flatMap { (root, kids) -> if (ticked(root)) listOf(root) else kids.filter { ticked(it) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (move) "Move folders to the NAS" else "Upload folders") },
        text = {
            if (groups == null) Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else LazyColumn(Modifier.heightIn(max = 460.dp)) {
                all.forEach { (root, kids) ->
                    item(key = "r" + root.uri) {
                        Row(Modifier.fillMaxWidth().clickable { chosen[root.uri.toString()] = !ticked(root) }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = ticked(root), onCheckedChange = { chosen[root.uri.toString()] = it })
                            Icon(Icons.Filled.Folder, null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text("Whole folder: ${root.name}", fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("or tick only some of what's inside", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    if (!ticked(root)) {
                        if (kids.size > 1) item(key = "a" + root.uri) {
                            val allOn = kids.all { ticked(it) }
                            TextButton(onClick = { kids.forEach { chosen[it.uri.toString()] = !allOn } }, modifier = Modifier.padding(start = 32.dp)) {
                                Text(if (allOn) "Untick all" else "Tick all ${kids.size}")
                            }
                        }
                        items(kids, key = { it.uri.toString() }) { c ->
                            Row(Modifier.fillMaxWidth().padding(start = 32.dp).clickable { chosen[c.uri.toString()] = !ticked(c) }, verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = ticked(c), onCheckedChange = { chosen[c.uri.toString()] = it })
                                Icon(if (c.isDirectory) Icons.Filled.Folder else Icons.Filled.Description, null,
                                    tint = if (c.isDirectory) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.width(8.dp))
                                Text(c.name ?: "", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (kids.isEmpty()) item(key = "e" + root.uri) { Text("(empty)", Modifier.padding(start = 48.dp), style = MaterialTheme.typography.bodySmall) }
                    }
                    item(key = "d" + root.uri) { HorizontalDivider(Modifier.padding(vertical = 4.dp)) }
                }
                item(key = "add") {
                    TextButton(onClick = onAddFolder) {
                        Icon(Icons.Filled.CreateNewFolder, null); Spacer(Modifier.width(6.dp)); Text("Add another folder…")
                    }
                }
                if (move) item(key = "note") {
                    Text("The originals are deleted from this phone after each file is safely on the NAS.",
                        style = MaterialTheme.typography.bodySmall, color = Warn)
                }
            }
        },
        confirmButton = {
            val folders = picked.count { it.isDirectory }
            val files = picked.size - folders
            val what = listOfNotNull(
                if (folders > 0) "$folders folder${if (folders == 1) "" else "s"}" else null,
                if (files > 0) "$files file${if (files == 1) "" else "s"}" else null,
            ).joinToString(", ")
            Button(enabled = picked.isNotEmpty(), onClick = { onUpload(picked) }) {
                Text((if (move) "Move " else "Upload ") + what)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun fmtEta(sec: Long): String = when {
    sec >= 3600 -> "${sec / 3600} h ${sec / 60 % 60} min"
    sec >= 60 -> "${sec / 60} min"
    else -> "$sec s"
}

/** Recently opened folders, so going back shows them instantly (refreshed in the background). */
/** Cut / Copy → Paste: what's waiting to be pasted (survives moving between folders). */
data class Clip(val nasId: String, val fromDir: String, val entries: List<RemoteEntry>, val cut: Boolean)

object NasClipboard {
    var clip by mutableStateOf<Clip?>(null)
}

/** Change the NAS username & password from this device (needs the current password). */
@Composable
private fun AccountSettingsDialog(cl: NasClient, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val cfg = remember { NasConfig(ctx) }
    val scope = rememberCoroutineScope()
    var hasAccount by remember { mutableStateOf<Boolean?>(null) }
    var current by remember { mutableStateOf("") }
    var user by remember { mutableStateOf(cl.info.user) }
    var pass by remember { mutableStateOf("") }
    var pass2 by remember { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        try { val d = cl.nasSettings(); hasAccount = d.optBoolean("hasAccount"); if (user.isEmpty()) user = d.optString("user").ifEmpty { "admin" } }
        catch (e: Exception) { err = e.message }
    }
    val problem = when {
        user.isBlank() -> "Enter a username"
        hasAccount == false && pass.isEmpty() -> "Choose a password"
        pass.isNotEmpty() && pass.length < 8 -> "At least 8 characters"
        pass != pass2 -> "The passwords don't match"
        hasAccount == true && current.isEmpty() -> "Enter the current password"
        else -> null
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (hasAccount == false) "Set a username & password" else "Settings - username & password") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (hasAccount == null && err == null) CircularProgressIndicator()
                if (hasAccount == false) Text("Right now anyone with the QR code can open this NAS. Add a password to protect it - the NAS hotspot will use it too.",
                    style = MaterialTheme.typography.bodySmall)
                if (hasAccount == true) OutlinedTextField(current, { current = it }, label = { Text("Current password") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(), visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                OutlinedTextField(user, { user = it }, label = { Text("Username") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(pass, { pass = it }, label = { Text(if (hasAccount == true) "New password (leave empty to keep)" else "Password") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(), visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                OutlinedTextField(pass2, { pass2 = it }, label = { Text("Confirm password") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                Text("Every other device will need to sign in again. The NAS hotspot's name and password follow your username and password.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                (err ?: problem?.takeIf { pass.isNotEmpty() || current.isNotEmpty() })?.let { Text(it, color = Bad, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Button(enabled = !busy && problem == null && hasAccount != null, onClick = {
                busy = true; err = null
                scope.launch {
                    try {
                        val r = cl.changeAccount(current, user.trim(), pass)
                        cfg.saveServer(cl.info)
                        toast(ctx, "Saved. Hotspot: ${r.optString("ssid")}" + if (cl.route == Route.HOTSPOT && pass.isNotEmpty()) " - reconnect to rejoin it" else "")
                        onDismiss()
                    } catch (e: Exception) { err = e.message ?: "Couldn't save"; busy = false }
                }
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * The NAS button: every NAS feature from this device - status, specs, hotspot, home Wi-Fi, Bridge mode, power.
 */
@Composable
private fun NasPanel(cl: NasClient, onDismiss: () -> Unit, onSpecs: () -> Unit) {
    val ctx = LocalContext.current
    val cfg = remember { NasConfig(ctx) }
    val scope = rememberCoroutineScope()
    var data by remember { mutableStateOf<org.json.JSONObject?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var hsName by remember { mutableStateOf("") }
    var hsPass by remember { mutableStateOf("") }
    var wifi by remember { mutableStateOf("") }
    var wifiPass by remember { mutableStateOf("") }
    var brSsid by remember { mutableStateOf("") }
    var brPass by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var scanWifiQr by remember { mutableStateOf(false) }
    // typed house Wi-Fi details are remembered on this device too (per NAS)
    val wifiPrefs = remember { ctx.getSharedPreferences("nas_wifi_" + cl.info.id, Context.MODE_PRIVATE) }
    LaunchedEffect(Unit) {
        wifi = wifiPrefs.getString("ssid", "") ?: ""
        wifiPass = wifiPrefs.getString("pass", "") ?: ""
    }
    LaunchedEffect(reload) {
        try {
            val d = cl.nasSettings(); data = d; error = null
            hsName = d.optString("hotspotName").removePrefix("DIRECT-NS-"); hsPass = d.optString("hotspotPass")
            brSsid = d.optString("bridgeSsid")
        } catch (e: Exception) { error = e.message ?: "Couldn't reach the NAS" }
    }
    fun set(key: String, value: Any, extra: org.json.JSONObject = org.json.JSONObject(), msg: String? = null) {
        busy = true
        scope.launch {
            try {
                val r = cl.setNasSetting(key, value, extra)
                toast(ctx, msg ?: if (r.optBoolean("restarting")) "Saved - the NAS is applying it (a few seconds)" else "Saved")
                kotlinx.coroutines.delay(if (r.optBoolean("restarting")) 4000 else 300)
            } catch (e: Exception) { toast(ctx, e.message ?: "Couldn't change it") }
            busy = false; reload++
        }
    }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close") }
                    Text("NAS", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    IconButton(onClick = { reload++ }) { Icon(Icons.Filled.Refresh, "Refresh") }
                }
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    error?.let { Text(it, color = Bad) }
                    val d = data ?: run { if (error == null) CircularProgressIndicator(); return@Column }

                    // ---- status
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(d.optString("name"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text("Phone NAS ${d.optString("version")} · ${d.optInt("devices")} device(s) connected", style = MaterialTheme.typography.bodySmall)
                            if (d.optLong("total") > 0) Text("${humanBytes(d.optLong("free"))} free of ${humanBytes(d.optLong("total"))}", style = MaterialTheme.typography.bodySmall)
                            Text("Battery ${d.optInt("battery")}%" + (if (d.optBoolean("charging")) " (charging)" else "") + " · %.0f °C".format(d.optDouble("tempC")),
                                style = MaterialTheme.typography.bodySmall)
                            Text("Wi-Fi: " + d.optString("wifiBand").ifEmpty { "not connected" } + " · Hotspot: " +
                                (if (d.optBoolean("hotspotOn")) d.optString("hotspotBand") else "off"), style = MaterialTheme.typography.bodySmall)
                            OutlinedButton(onClick = onSpecs) { Icon(Icons.Filled.Speed, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Specs & maximum potential") }
                        }
                    }

                    // ---- hotspot
                    SectionTitle("Hotspot (default connection)")
                    PanelSwitch("NAS hotspot", "Devices connect straight to the NAS phone - for the NAS only, no internet (use Bridge mode below if devices need internet)", d.optBoolean("hotspot")) { set("hotspot", it) }
                    if (d.optBoolean("hotspot")) {
                        PanelSwitch("5 GHz fast mode", "About 4x faster than 2.4 GHz", d.optBoolean("fastHotspot")) { set("fastHotspot", it) }
                        PanelSwitch("Pause while the NAS is on Wi-Fi", "Faster Wi-Fi transfers at home", d.optBoolean("hotspotOffOnWifi")) { set("hotspotOffOnWifi", it) }
                        if (d.optBoolean("hasAccount")) PanelSwitch("Same name & password as the NAS account", "DIRECT-NS-${d.optString("user")} with your NAS password",
                            d.optBoolean("hotspotUsesAccount")) { set("hotspotUsesAccount", it) }
                        OutlinedTextField(hsName, { hsName = it }, label = { Text("Hotspot name") }, prefix = { Text("DIRECT-NS-") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(hsPass, { hsPass = it }, label = { Text("Hotspot password (8+ characters)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(enabled = !busy && hsName.isNotBlank() && hsPass.length in 8..63, onClick = {
                                busy = true
                                scope.launch {
                                    try {
                                        val r = cl.setHotspot(hsName, hsPass)
                                        cl.rememberHotspot(r.optString("ssid"), r.optString("pass")); cfg.saveServer(cl.info)
                                        toast(ctx, "Hotspot is now ${r.optString("ssid")}")
                                    } catch (e: Exception) { toast(ctx, e.message ?: "Couldn't change the hotspot") }
                                    busy = false; reload++
                                }
                            }) { Text("Save hotspot") }
                            if (d.optBoolean("custom")) TextButton(enabled = !busy, onClick = {
                                busy = true
                                scope.launch {
                                    try { val r = cl.setHotspot("", "", reset = true); cl.rememberHotspot(r.optString("ssid"), r.optString("pass")); cfg.saveServer(cl.info) }
                                    catch (e: Exception) { toast(ctx, e.message ?: "Couldn't reset") }
                                    busy = false; reload++
                                }
                            }) { Text("Use default") }
                        }
                    }

                    // ---- home Wi-Fi
                    SectionTitle("Connect the NAS to your house Wi-Fi")
                    val saved = d.optJSONArray("savedWifi")
                    if (saved != null && saved.length() > 0) {
                        Text("Saved on the NAS (joins them automatically):", style = MaterialTheme.typography.bodySmall)
                        for (i in 0 until saved.length()) {
                            val name = saved.getString(i)
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.Wifi, null, Modifier.size(18.dp), tint = Ok); Spacer(Modifier.width(8.dp))
                                Text(name, Modifier.weight(1f), fontWeight = FontWeight.Medium)
                                TextButton(enabled = !busy, onClick = {
                                    busy = true
                                    scope.launch {
                                        try { cl.forgetWifi(name); toast(ctx, "The NAS forgot \"$name\"") } catch (e: Exception) { toast(ctx, e.message ?: "Couldn't forget it") }
                                        busy = false; reload++
                                    }
                                }) { Text("Forget", color = Bad) }
                            }
                        }
                    }
                    OutlinedButton(onClick = { scanWifiQr = true }) {
                        Icon(Icons.Filled.QrCodeScanner, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Scan the Wi-Fi's QR code")
                    }
                    Text("Tip: most phones and routers can show their Wi-Fi as a QR code (Wi-Fi settings → Share).",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val nets = d.optJSONArray("networks")
                    if (nets != null) for (i in 0 until minOf(nets.length(), 10)) {
                        val n = nets.getJSONObject(i); val name = n.optString("ssid")
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { wifi = name }
                            .background(if (wifi == name) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent).padding(6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Wifi, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                            Text(name, Modifier.weight(1f)); Text(if (n.optInt("freq") >= 4900) "5 GHz" else "2.4 GHz", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    OutlinedTextField(wifi, { wifi = it }, label = { Text("Wi-Fi name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(wifiPass, { wifiPass = it }, label = { Text("Wi-Fi password") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                    Button(enabled = !busy && wifi.isNotBlank(), onClick = {
                        busy = true
                        wifiPrefs.edit().putString("ssid", wifi).putString("pass", wifiPass).apply()
                        scope.launch { try { toast(ctx, cl.joinWifi(wifi, wifiPass)) } catch (e: Exception) { toast(ctx, e.message ?: "Couldn't send it") }; busy = false; reload++ }
                    }) { Text("Connect NAS to this Wi-Fi") }

                    if (scanWifiQr) androidx.compose.ui.window.Dialog(onDismissRequest = { scanWifiQr = false }) {
                        Surface(shape = RoundedCornerShape(20.dp)) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Scan the Wi-Fi's QR code", style = MaterialTheme.typography.titleMedium)
                                Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(16.dp)).background(Color.Black)) {
                                    QrScanner(Modifier.fillMaxSize(), onDenied = {}) { text ->
                                        val w = parseWifiQr(text)
                                        if (w == null) toast(ctx, "That isn't a Wi-Fi QR code")
                                        else { wifi = w.first; wifiPass = w.second; scanWifiQr = false; toast(ctx, "Got \"${w.first}\" - tap Connect NAS to this Wi-Fi") }
                                    }
                                }
                                TextButton(onClick = { scanWifiQr = false }, modifier = Modifier.align(Alignment.End)) { Text("Cancel") }
                            }
                        }
                    }

                    // ---- bridge
                    SectionTitle("Bridge mode")
                    Text("Use the NAS phone's own Mobile Hotspot: devices get the NAS and internet. Enter its name and password exactly as in the NAS phone's hotspot settings.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(brSsid, { brSsid = it }, label = { Text("Mobile Hotspot name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(brPass, { brPass = it }, label = { Text("Mobile Hotspot password") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(enabled = !busy && brSsid.isNotBlank(), onClick = {
                            set("bridge", true, org.json.JSONObject().put("ssid", brSsid).put("pass", brPass), "Bridge mode on - turn on the NAS phone's Mobile Hotspot")
                        }) { Text(if (d.optBoolean("bridge")) "Update Bridge" else "Turn on Bridge mode") }
                        if (d.optBoolean("bridge")) TextButton(enabled = !busy, onClick = { set("bridge", false) }) { Text("Turn off") }
                    }

                    // ---- power
                    SectionTitle("Power & speed")
                    PanelSwitch("Full-speed screen when the NAS starts", "Keeps Wi-Fi at full speed (screen stays on, black)", d.optBoolean("autoFullSpeed")) { set("autoFullSpeed", it) }
                    PanelSwitch("Smart sleep", "Sleeps after ${d.optInt("sleepAfterMin")} min without use; wakes when a device connects", d.optBoolean("smartSleep")) { set("smartSleep", it) }
                    PanelSwitch("Start on boot", "Restart the NAS after the phone reboots", d.optBoolean("autostart")) { set("autostart", it) }
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }
}

/** "WIFI:T:WPA;S:MyHome;P:secret;;" (the standard Wi-Fi QR code) -> name and password. */
fun parseWifiQr(text: String): Pair<String, String>? {
    if (!text.startsWith("WIFI:", ignoreCase = true)) return null
    val f = HashMap<String, String>()
    val body = text.substring(5)
    var i = 0
    while (i < body.length) {
        val c = body.indexOf(':', i); if (c < 0) break
        val key = body.substring(i, c).uppercase()
        val v = StringBuilder(); var j = c + 1
        while (j < body.length && body[j] != ';') { if (body[j] == '\\' && j + 1 < body.length) j++; v.append(body[j]); j++ }
        f[key] = v.toString(); i = j + 1
        if (i < body.length && body[i] == ';') break
    }
    val ssid = f["S"]?.takeIf { it.isNotEmpty() } ?: return null
    return ssid to (f["P"] ?: "")
}

@Composable
private fun PanelSwitch(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** Move or copy [entries] (which live in [fromDir]) to another folder on the NAS. */
private data class MoveReq(val fromDir: String, val entries: List<RemoteEntry>, val copy: Boolean)

/** Browse the NAS's folders and choose where to move/copy to. */
@Composable
private fun NasFolderPicker(cl: NasClient, m: MoveReq, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var at by remember { mutableStateOf(m.fromDir) }
    var dirs by remember { mutableStateOf<List<RemoteEntry>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var newFolder by remember { mutableStateOf(false) }
    fun join(d: String, n: String) = if (d == "/") "/$n" else "$d/$n"
    LaunchedEffect(at, reload) {
        dirs = null; error = null
        try { dirs = cl.list(at).filter { it.dir && !it.name.startsWith(".") }.sortedWith { a, b -> NaturalOrder.compare(a.name, b.name) } }
        catch (e: Exception) { error = e.message ?: "Couldn't open this folder" }
    }
    // Folders being moved can't receive themselves.
    val moving = m.entries.filter { it.dir }.map { join(m.fromDir, it.name) }
    fun blocked(p: String) = !m.copy && moving.any { p == it || p.startsWith("$it/") }
    val sameFolder = !m.copy && at == m.fromDir
    val what = if (m.entries.size == 1) "\"${m.entries[0].name}\"" else "${m.entries.size} items"
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${if (m.copy) "Copy" else "Move"} $what to…", maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(enabled = at != "/", onClick = { at = at.substringBeforeLast('/').ifEmpty { "/" } }) {
                        Icon(Icons.Filled.ArrowUpward, "Up one folder")
                    }
                    Text(if (at == "/") "Home" else at.trimStart('/').replace("/", " › "),
                        Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    IconButton(onClick = { newFolder = true }) {
                        Icon(Icons.Filled.CreateNewFolder, "New folder here")
                    }
                }
                HorizontalDivider()
                Box(Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 380.dp)) {
                    val list = dirs // snapshot: the lazy list is laid out later, when dirs may already be reloading
                    val err = error
                    when {
                        err != null -> Text(err, Modifier.padding(12.dp), color = Bad)
                        list == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                        list.isEmpty() -> Text("No folders here", Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        else -> LazyColumn {
                            items(list, key = { it.name }) { d ->
                                val p = join(at, d.name)
                                val off = blocked(p)
                                Row(
                                    Modifier.fillMaxWidth().clickable(enabled = !off) { at = p }.padding(vertical = 10.dp, horizontal = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(Icons.Filled.Folder, null, tint = if (off) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.primary)
                                    Spacer(Modifier.width(10.dp))
                                    Text(d.name + if (off) "  (being moved)" else "", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        color = if (off) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.onSurface)
                                    if (!off) Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.outline)
                                }
                            }
                        }
                    }
                }
                if (sameFolder) Text("Open the folder you want to move to.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            Button(enabled = !sameFolder && dirs != null && !blocked(at), onClick = { onPick(at) }) {
                Text(if (m.copy) "Copy here" else "Move here")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
    if (newFolder) TextDialog("New folder", "", onDismiss = { newFolder = false }) { n ->
        newFolder = false
        scope.launch {
            try { cl.mkdir(join(at, n)); at = join(at, n) } catch (e: Exception) { error = e.message; reload++ }
        }
    }
}

object FolderCache {
    private val map = object : LinkedHashMap<String, List<RemoteEntry>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<RemoteEntry>>?) = size > 30
    }
    @Volatile var lastPath: String? = null
    @Synchronized fun get(k: String) = map[k]
    @Synchronized fun put(k: String, v: List<RemoteEntry>) { map[k] = v }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GridTile(client: NasClient, fullPath: String, e: RemoteEntry, isSelected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    val ctx = LocalContext.current
    val thumbable = !e.dir && (e.mime.startsWith("image/") || e.mime.startsWith("video/"))
    Column(
        Modifier.padding(3.dp).clip(RoundedCornerShape(10.dp))
            .background(if (isSelected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(3.dp),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
            Icon(iconFor(e), null, Modifier.size(36.dp), tint = if (e.dir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            if (thumbable) coil.compose.AsyncImage(
                model = Images.thumb(ctx, client, fullPath, e), imageLoader = Images.loader(ctx, client),
                contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
            )
            if (e.mime.startsWith("video/")) Icon(Icons.Filled.PlayCircle, null, Modifier.size(32.dp), tint = Color.White)
            if (isSelected) Icon(Icons.Filled.CheckCircle, null, Modifier.align(Alignment.TopEnd).padding(4.dp), tint = MaterialTheme.colorScheme.primary)
        }
        Text(e.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 3.dp, start = 2.dp))
    }
}


/** Which app plays videos: the built-in player or an installed one (MX Player, VLC...). */
object Players {
    const val ASK = "ask"
    const val BUILTIN = "builtin"

    fun choice(ctx: Context): String = ctx.getSharedPreferences("browse", Context.MODE_PRIVATE).getString("player", ASK) ?: ASK
    fun setChoice(ctx: Context, v: String) = ctx.getSharedPreferences("browse", Context.MODE_PRIVATE).edit().putString("player", v).apply()

    /** Gallery apps that claim video links but can't stream from a local network server. */
    private val notStreamers = setOf("com.google.android.apps.photos", "com.sec.android.gallery3d", "com.miui.gallery", "com.coloros.gallery3d")

    /** Installed apps that can stream a video URL, best-known players first. */
    fun installed(ctx: Context): List<android.content.pm.ResolveInfo> {
        val probe = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("http://127.0.0.1/v.mp4"), "video/*")
        val pm = ctx.packageManager
        val known = listOf("com.mxtech.videoplayer.pro", "com.mxtech.videoplayer.ad", "org.videolan.vlc", "is.xyz.mpv", "com.brouken.player")
        return pm.queryIntentActivities(probe, 0)
            .filter { it.activityInfo.packageName != ctx.packageName && it.activityInfo.packageName !in notStreamers }
            .distinctBy { it.activityInfo.packageName }
            .sortedBy { known.indexOf(it.activityInfo.packageName).let { i -> if (i < 0) 99 else i } }
    }

    /** Hand the stream to another app. Returns false if it isn't installed any more. */
    fun launch(ctx: Context, client: NasClient, path: String, e: RemoteEntry, pkg: String): Boolean {
        val url = client.streamUrl(path) ?: return false
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(Uri.parse(url), e.mime.ifEmpty { "video/*" })
            .setPackage(pkg)
            .putExtra("title", e.name)          // MX Player / VLC show this as the title
            .putExtra("filename", e.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(i)
            // Hotspot route: the player reaches the NAS through our loopback relay - keep us unfrozen.
            if (client.route == app.phonenas.connect.Route.HOTSPOT) {
                val label = try { ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { "video player" }
                app.phonenas.connect.StreamService.start(ctx, label)
            }
            true
        } catch (_: Exception) { false }
    }
}

@Composable
private fun PlayerChooser(client: NasClient, onDismiss: () -> Unit, onPick: (String, Boolean) -> Unit) {
    val ctx = LocalContext.current
    val apps = remember { Players.installed(ctx) }
    var remember by remember { mutableStateOf(true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Play with") },
        text = {
            Column {
                PlayerRow(null, "Phone NAS player", "Built in · works on every connection") { onPick(Players.BUILTIN, remember) }
                apps.forEach { ri ->
                    val label = ri.loadLabel(ctx.packageManager).toString()
                    PlayerRow(ri.loadIcon(ctx.packageManager), label, "Streams directly · instant seeking") { onPick(ri.activityInfo.packageName, remember) }
                }
                if (apps.isEmpty()) Text(
                    "Install MX Player or VLC to play with them - they'll show up here.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (client.streamUrl("/x") == null) Text(
                    "Other apps can't reach the NAS on this connection - use the Phone NAS player.",
                    style = MaterialTheme.typography.bodySmall, color = Warn,
                )
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { remember = !remember }) {
                    Checkbox(remember, { remember = it })
                    Text("Always use this app (change it from a video's ⋮ → Play with…)", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun PlayerRow(icon: android.graphics.drawable.Drawable?, title: String, sub: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick).padding(vertical = 10.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Image(
            icon.toBitmap(96, 96).asImageBitmap(), null, Modifier.size(36.dp),
        ) else Icon(Icons.Filled.PlayCircle, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(14.dp))
        Column {
            Text(title, fontWeight = FontWeight.Medium)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
