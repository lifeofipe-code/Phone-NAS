package app.phonenas.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.phonenas.ConnectInfo
import app.phonenas.NasConfig
import app.phonenas.NasService
import app.phonenas.NasState
import app.phonenas.RelayStatus
import app.phonenas.BuildConfig
import app.phonenas.storage.Drive
import app.phonenas.storage.Drives
import app.phonenas.storage.StorageFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NasScreen(onBack: () -> Unit, onHealth: () -> Unit, onBrowse: () -> Unit = {}, onFullSpeed: () -> Unit = {}) {
    val ctx = LocalContext.current
    val cfg = remember { NasConfig(ctx) }
    val st by NasState.status.collectAsStateWithLifecycle()
    var tick by remember { mutableIntStateOf(0) } // bump to re-read cfg after edits
    var hasAll by remember { mutableStateOf(StorageFactory.hasAllFilesAccess()) }
    var drives by remember { mutableStateOf<List<Drive>>(emptyList()) }
    val rootLabel = remember(tick, hasAll, drives) {
        try { StorageFactory.build(ctx, cfg)?.takeIf { it.isAccessible() }?.label } catch (_: Exception) { null }
    }
    // Coming back from the "All files access" settings page: switch to full access if it was granted.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val now = StorageFactory.hasAllFilesAccess()
        if (now && cfg.wantAllAccess) {
            cfg.storageMode = "all"; cfg.wantAllAccess = false
            if (st.running) { NasService.stop(ctx); NasService.start(ctx) }
            else if (cfg.simpleView) NasService.start(ctx) // tapped "Turn on": finish switching on by itself
        }
        hasAll = now
        tick++
    }
    // Watch for SD cards / USB drives being plugged in or removed.
    LaunchedEffect(hasAll) {
        while (true) {
            drives = withContext(Dispatchers.IO) { Drives.list(ctx) }
            delay(4000)
        }
    }
    var dialog by remember { mutableStateOf<String?>(null) }
    var browseSignIn by remember { mutableStateOf(false) }
    var browseUnlocked by remember { mutableStateOf(false) }
    var page by androidx.compose.runtime.saveable.rememberSaveable { mutableIntStateOf(0) } // 0 status, 1 settings
    var moreDetails by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val simple = cfg.simpleView && !moreDetails
    var onboarded by remember { mutableStateOf(cfg.onboarded) }
    val bench by app.phonenas.bench.NasBench.state.collectAsStateWithLifecycle()
    val raid by app.phonenas.storage.Raid.status.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { app.phonenas.bench.NasBench.load(ctx) }
    // First time a folder is ready: benchmark automatically.
    LaunchedEffect(rootLabel, onboarded) {
        app.phonenas.bench.NasBench.load(ctx) // saved result must be in memory before deciding
        val cur = app.phonenas.bench.NasBench.state.value
        if (onboarded && rootLabel != null && cur.result == null && !cur.running) app.phonenas.bench.NasBench.start(ctx)
    }
    if (!onboarded) {
        var resetDlg by remember { mutableStateOf(false) }
        DedicatedNasIntro(onReset = { resetDlg = true }, onContinue = { clean ->
            cfg.onboarded = true; cfg.cleanDevice = clean; onboarded = true
        })
        if (resetDlg) FactoryResetDialog(onDismiss = { resetDlg = false })
        return
    }
    var hasAccount by remember { mutableStateOf(cfg.authReady) }
    // First setup: the hotspot is the default connection, so it's switched on right away
    // (named after the username with the account's password, or DIRECT-NS-Admin when the account is skipped).
    val setupHotspotPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) toast(ctx, "Allow Nearby devices so the NAS can run its hotspot (Settings → Offline hotspot)")
    }
    fun hotspotOnByDefault() {
        cfg.hotspot = true; cfg.bridge = false; cfg.fastHotspot = true; cfg.hotspotUsesAccount = true
        cfg.autostart = true // a portable NAS comes back by itself after the phone restarts
        setupHotspotPerm.launch(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION)
    }
    if (!hasAccount) {
        AccountSetup(title = "Create your NAS account (optional)", onBack = onBack, onSkip = {
            cfg.skipAccount(); hasAccount = true
            hotspotOnByDefault()
            NasState.update { it.copy(error = null) }
        }) { u, pw ->
            cfg.setAccount(u, pw); hasAccount = true
            hotspotOnByDefault()
            NasState.update { it.copy(error = null) }
        }
        return
    }

    fun restartIfRunning() {
        tick++
        if (st.running) { NasService.stop(ctx); NasService.start(ctx) }
    }

    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            ctx.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            cfg.rootUri = uri.toString()
            cfg.storageMode = "folder"
            restartIfRunning()
        }
    }
    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { NasService.start(ctx) }
    val staAp = remember {
        if (Build.VERSION.SDK_INT >= 30) (ctx.applicationContext.getSystemService(android.content.Context.WIFI_SERVICE) as android.net.wifi.WifiManager).isStaApConcurrencySupported else false
    }
    val hotspotPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) { cfg.hotspot = true; restartIfRunning() } else toast(ctx, "The offline hotspot needs the Nearby devices permission")
    }

    fun start() {
        if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS) else NasService.start(ctx)
    }

    Scaffold(topBar = {
        Column {
            TopAppBar(
                title = { Text("NAS Mode") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
            TabRow(selectedTabIndex = page) {
                Tab(selected = page == 0, onClick = { page = 0 }, text = { Text("Status") }, icon = { Icon(Icons.Filled.Dashboard, null) })
                Tab(selected = page == 1, onClick = { page = 1 }, text = { Text("Settings") }, icon = { Icon(Icons.Filled.Settings, null) })
            }
        }
    }) { pad ->
        Column(
            Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Spacer(Modifier.height(4.dp))
            if (page == 0) {
            // ---- Power card ----
            ElevatedCard(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(56.dp).clip(CircleShape)
                            .background(if (st.running) (if (st.sleeping) Color(0xFF5B6BC0) else Ok) else MaterialTheme.colorScheme.surfaceVariant),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(if (st.sleeping) Icons.Filled.Bedtime else Icons.Filled.Storage, null, tint = if (st.running) Color.White else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            when { !st.running -> if (simple) "Your NAS is off" else "NAS is off"; st.sleeping -> "NAS is sleeping"; else -> if (simple) "Your NAS is on" else "NAS is running" },
                            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                        )
                        if (st.running && st.sleeping) Text(
                            "Saving power - wakes up instantly when a device connects",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
                        )
                        val battery = remember(st.bytesIn, st.clients, st.running) {
                            ctx.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { b ->
                                val l = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1); val sc = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
                                val plugged = b.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0
                                if (l >= 0) " · battery ${l * 100 / sc}%" + (if (plugged) " ⚡" else "") else ""
                            } ?: ""
                        }
                        Text(
                            if (st.running && simple) "${NasState.activeClients(st)} device(s) connected$battery"
                            else if (st.running) "${NasState.activeClients(st)} device(s) connected · ↑ ${humanBytes(st.bytesOut)} · ↓ ${humanBytes(st.bytesIn)}$battery"
                            else if (simple) "Tap Turn on to start sharing"
                            else rootLabel?.let { "Sharing: $it" } ?: "Choose what to share below",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (rootLabel != null && !simple) {
                        Switch(checked = st.running, onCheckedChange = { if (it) start() else NasService.stop(ctx) })
                    }
                }
                if (simple) {
                    // One big, obvious button. The first time it also asks for access to the phone's files.
                    Button(
                        onClick = {
                            when {
                                st.running -> NasService.stop(ctx)
                                rootLabel != null -> start()
                                hasAll -> { cfg.storageMode = "all"; tick++; start() }
                                Build.VERSION.SDK_INT >= 30 -> {
                                    toast(ctx, "Allow Phone NAS to manage your files, then come back")
                                    cfg.wantAllAccess = true
                                    try { ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}"))) }
                                    catch (_: Exception) { ctx.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                                }
                                else -> moreDetails = true // old Android: choose a folder in the full view
                            }
                        },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp).height(60.dp),
                        colors = if (st.running) ButtonDefaults.outlinedButtonColors() else ButtonDefaults.buttonColors(),
                        border = if (st.running) ButtonDefaults.outlinedButtonBorder(true) else null,
                    ) { Text(if (st.running) "Turn off" else "Turn on", style = MaterialTheme.typography.titleMedium) }
                }
                st.error?.let { Text(it, color = Bad, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) }
            }

            // ---- Full speed: Wi-Fi only stays out of power-saving while the screen is on (Android 14+) ----
            // "open automatically": when the NAS is started while this screen is showing
            var wasRunning by remember { mutableStateOf(st.running) }
            LaunchedEffect(st.running) { if (st.running && !wasRunning && cfg.autoFullSpeed) onFullSpeed(); wasRunning = st.running }
            if (st.running && !simple) {
                var auto by remember { mutableStateOf(cfg.autoFullSpeed) }
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Bolt, null, tint = Warn)
                            Spacer(Modifier.width(8.dp))
                            Text("Full-speed screen", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            Button(onClick = onFullSpeed) { Text("Start") }
                        }
                        Text(
                            "With the screen off, Android ${android.os.Build.VERSION.RELEASE} puts Wi-Fi into power saving and transfers drop to a " +
                                "fraction of a MB/s. This keeps the screen on but black (almost no power on AMOLED screens) so Wi-Fi runs at full speed. " +
                                "Tap twice to leave it.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Open it whenever the NAS starts", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            Switch(checked = auto, onCheckedChange = { auto = it; cfg.autoFullSpeed = it })
                        }
                    }
                }
            }

            // ---- Keep running with the screen locked (battery savers stop background apps) ----
            if (st.running) {
                var unrestricted by remember { mutableStateOf(NasService.batteryUnrestricted(ctx)) }
                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { unrestricted = NasService.batteryUnrestricted(ctx) }
                if (!unrestricted) OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.BatteryAlert, null, tint = Warn)
                            Spacer(Modifier.width(8.dp))
                            Text("Keep running when the phone is locked", fontWeight = FontWeight.SemiBold)
                        }
                        Text("Android may pause the NAS to save battery once the screen locks. Allow it to run in the background:",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Button(onClick = { NasService.askBatteryUnrestricted(ctx) }) { Text("Allow") }
                        NasService.makerBackgroundHint()?.let { hint ->
                            Text("Also on this ${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} phone - $hint",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            OutlinedButton(onClick = { NasService.openMakerBackgroundSettings(ctx) }) { Text("Phone's background settings") }
                        }
                    }
                }
                if (Build.VERSION.SDK_INT < 26) Text(
                    "Android ${Build.VERSION.RELEASE}: also set Wi-Fi → Advanced (⋮) → Keep Wi-Fi on during sleep → Always, " +
                        "or the NAS goes offline when the screen locks.",
                    style = MaterialTheme.typography.bodySmall, color = Warn,
                )
            }

            // ---- Wi-Fi & internet, in plain words (simple view) ----
            if (simple && st.running) {
                val band = remember(st.lanIps) { NasService.routerBand(ctx) }
                val home = remember(st.lanIps, tick) {
                    @Suppress("DEPRECATION")
                    (ctx.applicationContext.getSystemService(android.content.Context.WIFI_SERVICE) as android.net.wifi.WifiManager).connectionInfo?.ssid
                        ?.trim('"')?.takeIf { band.isNotEmpty() && it.isNotBlank() && it != "<unknown ssid>" }
                }
                val mobile = remember(st.lanIps) {
                    val cm = ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
                    @Suppress("DEPRECATION")
                    cm.allNetworks.any { n -> cm.getNetworkCapabilities(n)?.let { it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) && it.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) } == true }
                }
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Wi-Fi & internet", fontWeight = FontWeight.SemiBold)
                        Text("NAS Wi-Fi: " + when {
                            cfg.bridge -> cfg.bridgeSsid.ifEmpty { "Mobile Hotspot (name not set yet)" } + (if (st.bridgeIp != null) " - extender on" else " - hotspot is off")
                            else -> st.hotspotSsid?.let { "$it (devices connect here)" } ?: "starting…"
                        }, style = MaterialTheme.typography.bodyMedium)
                        Text("Home Wi-Fi: " + (if (band.isNotEmpty()) "connected" + (home?.let { " to $it" } ?: "") else "not connected"), style = MaterialTheme.typography.bodyMedium)
                        val vpnOn = remember(st.lanIps, tick) { NasService.vpnActive(ctx) }
                        Text("Internet: " + when {
                            band.isNotEmpty() -> "yes, through home Wi-Fi"
                            mobile -> "yes, through mobile data"
                            else -> "none (files still work)"
                        } + if (vpnOn) " · VPN on" else "", style = MaterialTheme.typography.bodyMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { dialog = "housewifi" }) { Text(if (band.isNotEmpty()) "Change / forget Wi-Fi" else "Connect to home Wi-Fi") }
                        }
                        HorizontalDivider(Modifier.padding(vertical = 4.dp))
                        // ---- Extender: connected phones get the NAS AND internet ----
                        Text("Extender (Bridge mode)", fontWeight = FontWeight.SemiBold)
                        val canExtend = remember { NasService.canExtend(ctx) }
                        if (!canExtend) Text(
                            "This phone can't do this: it turns Wi-Fi off when its Mobile Hotspot starts" +
                                (if (Build.VERSION.SDK_INT < 30) " (Android ${Build.VERSION.RELEASE} phones can't run both)" else "") +
                                ". Its hotspot would share mobile data instead. Connect devices through the house Wi-Fi.",
                            style = MaterialTheme.typography.bodySmall, color = Warn,
                        )
                        if (!cfg.bridge.also { tick }) {
                            Text("Give connected phones internet too: this phone shares its Wi-Fi through its Mobile Hotspot, like a Wi-Fi extender.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            OutlinedButton(onClick = { cfg.bridge = true; cfg.hotspot = false; tick++; dialog = "bridgecreds"; restartIfRunning() }) {
                                Text("Turn on extender")
                            }
                        } else {
                            Text(
                                when {
                                    cfg.bridgeSsid.isEmpty() -> "Add the Mobile Hotspot's name and password so the QR code can join phones."
                                    st.bridgeIp == null -> "Turn on this phone's Mobile Hotspot (with Band set to 5 GHz for full speed)."
                                    else -> "On: phones that scan the code join \"${cfg.bridgeSsid}\" and get the NAS plus internet from ${home ?: "your Wi-Fi"}."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (st.bridgeIp != null && cfg.bridgeSsid.isNotEmpty()) Ok else Warn,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { NasService.openHotspotSettings(ctx) }) { Text("Hotspot settings") }
                                TextButton(onClick = { dialog = "bridgecreds" }) { Text("Name & password") }
                            }
                            // Apps can't switch the Mobile Hotspot on - so keep it on.
                            Text("Tip: Android doesn't let apps turn the Mobile Hotspot on. In Hotspot settings set \"Turn off hotspot automatically\" " +
                                "(or the timeout) to Never - it then stays on and your devices can always connect.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            // A VPN (Surfshark...) on this phone: hotspot devices can use it through the NAS's internet relay
                            val vpn = remember(st.lanIps, st.bridgeIp, tick) { NasService.vpnActive(ctx) }
                            if (vpn && st.bridgeIp != null) {
                                if (cfg.shareInternet) Text(
                                    "VPN on this phone: devices on the hotspot can use it too. On the device: Wi-Fi settings → \"${cfg.bridgeSsid}\" → " +
                                        "Proxy → Manual → Host ${st.bridgeIp} · Port ${st.port + 1}. (Phone NAS on that phone shows this with a Copy button; " +
                                        "computers with Phone NAS for Windows use it automatically.)",
                                    style = MaterialTheme.typography.bodySmall, color = Ok,
                                ) else Text(
                                    "VPN on this phone: to let hotspot devices use it, turn on \"Share internet with computers\" in Settings.",
                                    style = MaterialTheme.typography.bodySmall, color = Warn,
                                )
                            }
                            TextButton(onClick = { cfg.bridge = false; cfg.hotspot = true; tick++; restartIfRunning() }) { Text("Turn off extender") }
                        }
                    }
                }
            }

            // ---- Files on this NAS: browse, move, copy, rename, delete right here ----
            if (st.running) {
                // With a NAS account, the files need the username and password here too (unlocked until you leave this screen)
                Button(onClick = { if (cfg.hasAccount && !browseUnlocked) browseSignIn = true else onBrowse() }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.FolderOpen, null)
                    Spacer(Modifier.width(8.dp))
                    Text("Browse & organise files")
                }
            }

            // ---- Google Drive: upload all / download all ----
            if (st.running) DriveCard()

            // ---- Health / benchmark ----
            if (!simple) OutlinedCard(Modifier.fillMaxWidth().clickable(onClick = onHealth)) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    val r = bench.result
                    if (r != null && !bench.running) ScoreRing(r.score, 52)
                    else Icon(Icons.Filled.Speed, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(36.dp))
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            when {
                                bench.running -> "Benchmarking…"
                                r != null -> "${r.verdict} · ≈${"%.0f".format(r.effectiveMBs)} MB/s"
                                else -> "Benchmark & specs"
                            },
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            when {
                                bench.running -> bench.step
                                r != null -> "Good for: " + r.bestFor.joinToString(", ")
                                else -> "See this phone's specs, speed test and the best NAS setup"
                            },
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                        if (bench.running) LinearProgressIndicator(progress = { bench.progress }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                    }
                    Icon(Icons.Filled.ChevronRight, null)
                }
            }

            // ---- Storage ---- (simple view: only while nothing is shared yet, and only on old Android)
            if (!simple) {
            SectionTitle("Storage")
            if (cfg.storageMode == "all" && hasAll) {
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.VerifiedUser, null, tint = Ok)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text("Full access - sharing every drive", fontWeight = FontWeight.SemiBold)
                                Text("Drives you plug in appear automatically.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        val members = cfg.raidMembers.also { tick }
                        // RAID mirror: offered once 2+ external drives (USB SSD/HDD, microSD) are connected.
                        val eligible = drives.filter { it.kind != "internal" || BuildConfig.DEBUG }
                        if (members.isNotEmpty()) {
                            RaidCard(raid, onStop = { dialog = "raidstop" })
                        } else if (eligible.size >= 2) {
                            OutlinedCard(Modifier.fillMaxWidth().clickable { dialog = "raid" }) {
                                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Filled.CopyAll, null, tint = MaterialTheme.colorScheme.primary)
                                    Spacer(Modifier.width(12.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text("RAID mirror available", fontWeight = FontWeight.SemiBold)
                                        Text(
                                            "${eligible.size} drives connected - keep 2+ identical copies of your files, so a drive can fail without losing anything.",
                                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    TextButton(onClick = { dialog = "raid" }) { Text("Set up") }
                                }
                            }
                        }
                        drives.filter { it.id !in members }.forEach { d ->
                            val on = d.id !in cfg.excludedDrives.also { tick }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    when (d.kind) { "usb" -> Icons.Filled.Usb; "sd" -> Icons.Filled.SdCard; else -> Icons.Filled.PhoneAndroid },
                                    null, tint = MaterialTheme.colorScheme.primary,
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(d.name)
                                    if (d.total > 0) {
                                        LinearProgressIndicator(
                                            progress = { (1f - d.free.toFloat() / d.total).coerceIn(0f, 1f) },
                                            modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                                        )
                                        Text("${humanBytes(d.free)} free of ${humanBytes(d.total)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                Spacer(Modifier.width(8.dp))
                                Switch(checked = on, onCheckedChange = { v ->
                                    cfg.excludedDrives = if (v) cfg.excludedDrives - d.id else cfg.excludedDrives + d.id
                                    restartIfRunning()
                                })
                            }
                        }
                        Text(
                            "External SSD/HDD: connect with a USB-C adapter or hub (hard drives need a powered hub). " +
                                "Format drives as exFAT so both the phone and computers can use them.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(onClick = { cfg.storageMode = "folder"; restartIfRunning() }) { Text("Share one folder instead") }
                    }
                }
            } else {
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Storage, null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(10.dp))
                            Text("Full access (recommended)", fontWeight = FontWeight.SemiBold)
                        }
                        Text(
                            "Let Phone NAS use all of this phone's files and folders: internal storage, microSD card and " +
                                "external USB SSD/HDD drives are all shared, and transfers are much faster.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(onClick = {
                            if (hasAll) { cfg.storageMode = "all"; restartIfRunning() }
                            else if (Build.VERSION.SDK_INT >= 30) {
                                cfg.wantAllAccess = true
                                try {
                                    ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}")))
                                } catch (_: Exception) {
                                    ctx.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                                }
                            } else toast(ctx, "Full access needs Android 11 or newer - choose a folder instead")
                        }, modifier = Modifier.fillMaxWidth()) {
                            Text(if (hasAll) "Use full access" else "Allow full access")
                        }
                    }
                }
                OutlinedCard(Modifier.fillMaxWidth().clickable { pickFolder.launch(null) }) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.FolderShared, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Or share just one folder", style = MaterialTheme.typography.labelMedium)
                            Text(
                                (if (cfg.storageMode == "folder") rootLabel else null) ?: "Tap to choose (internal storage, SD card or USB drive)",
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(if (cfg.rootUri == null) "Choose" else "Change", color = MaterialTheme.colorScheme.primary)
                    }
                }
            }

            } // storage

            // ---- QR + addresses ----
            if (st.running) {
                // Two separate codes: "Wi-Fi" (through the router - devices keep their internet) and "Hotspot" (straight
                // to this phone's own hotspot - fastest when that's 5 GHz). Each code holds only its own route.
                val routerBand = remember(st.lanIps, st.hotspotBand) { NasService.routerBand(ctx) }
                val routerIps = st.lanIps.filter { it != st.hotspotIp && it != st.bridgeIp }
                val hotspotOn = st.hotspotSsid != null || (cfg.bridge && st.bridgeIp != null && cfg.bridgeSsid.isNotEmpty())
                // Two codes: Wi-Fi (through the house router) and Hotspot (straight to this phone: the Bridge/extender
                // Mobile Hotspot when that's on - files AND house internet - otherwise its own Wi-Fi Direct hotspot).
                val hasWifi = routerIps.isNotEmpty()
                val hasHotspot = if (cfg.bridge) cfg.bridgeSsid.also { tick }.isNotEmpty() else st.hotspotSsid != null
                val fastHotspot = Regex("5 GHz|6 GHz").containsMatchIn(st.hotspotBand)
                val hotspotBandShort = st.hotspotBand.substringBefore(" ·")
                // ONE code for everything: phones on the house Wi-Fi connect through the router, everyone else joins the
                // NAS hotspot (the Bridge/extender one when it's on - files AND internet - otherwise its own Wi-Fi Direct one).
                val showHotspot = hasHotspot
                val base = ConnectInfo(
                    name = cfg.name, id = cfg.nasId, token = if (cfg.hasAccount) "" else cfg.token, user = cfg.username, port = st.port,
                    lan = emptyList(), relay = null, ssid = null, pass = null,
                )
                val info = base.copy(
                    lan = (routerIps + listOfNotNull(if (cfg.bridge) st.bridgeIp else st.hotspotIp)).distinct(),
                    relay = if (cfg.relayEnabled && cfg.relayUrl.isNotEmpty()) cfg.relayUrl else null,
                    houseSsid = NasService.homeSsid(ctx), preferHotspot = cfg.preferHotspot.also { tick },
                ).let { b ->
                    when {
                        cfg.bridge && cfg.bridgeSsid.isNotEmpty() -> b.copy(ssid = cfg.bridgeSsid.also { tick }, pass = cfg.bridgePass.also { tick },
                            sec = 3, hotspotIp = st.bridgeIp, bridge = true)
                        !cfg.bridge && st.hotspotSsid != null -> b.copy(ssid = st.hotspotSsid, pass = st.hotspotPass, sec = st.hotspotSec,
                            hotspotIp = st.hotspotIp, band = st.hotspotBand)
                        else -> b
                    }
                }
                var tab by remember { mutableIntStateOf(0) }
                // tabs: 0 app, 1 join Wi-Fi (hotspot codes only), 2 browser
                val tabs = if (showHotspot) listOf(0 to "Phone NAS app", 1 to "Join Wi-Fi", 2 to "Browser")
                else listOf(0 to "Phone NAS app", 2 to "Browser")
                if (tabs.none { it.first == tab }) tab = 0
                val browserHost = routerIps.firstOrNull() ?: (if (cfg.bridge) st.bridgeIp else st.hotspotIp) ?: st.lanIps.firstOrNull()
                val qrText = when (tab) {
                    1 -> if (cfg.bridge) wifiQr(cfg.bridgeSsid, cfg.bridgePass, 1) else wifiQr(st.hotspotSsid ?: "", st.hotspotPass ?: "", st.hotspotSec)
                    2 -> "http://$browserHost:${st.port}/" + if (cfg.hasAccount) "" else "#k=${cfg.token}"
                    else -> info.qrText()
                }
                val qr = remember(qrText) { qrBitmap(qrText, logo = android.graphics.BitmapFactory.decodeResource(ctx.resources, app.phonenas.R.drawable.qr_logo)) }
                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        // Only when something needs doing: the extender's hotspot is off or not set up
                        if (cfg.bridge && (st.bridgeIp == null || cfg.bridgeSsid.isEmpty())) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.Router, null, tint = Warn, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    if (cfg.bridgeSsid.isEmpty()) "Add the Mobile Hotspot's name and password (Extender → Name & password) so phones away from the house Wi-Fi can join it."
                                    else "The NAS hotspot \"${cfg.bridgeSsid}\" is off - turn on this phone's Mobile Hotspot so phones away from the house Wi-Fi can connect.",
                                    style = MaterialTheme.typography.bodySmall, color = Warn,
                                )
                            }
                            Spacer(Modifier.height(8.dp))
                        }
                        // Wi-Fi code | Hotspot code
                        if (simple) {
                            Text("Connect a phone or computer", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            val house = NasService.homeSsid(ctx)
                            Text(
                                "Open Phone NAS → Connect Mode → Scan. " + when {
                                    !hasWifi && !hasHotspot -> "Turn on the house Wi-Fi or a hotspot so devices can reach the NAS."
                                    !hasHotspot -> "Phones on ${house?.let { "\"$it\"" } ?: "your house Wi-Fi"} connect through the router."
                                    cfg.preferHotspot -> "Phones join the NAS hotspot \"${info.ssid}\"" + (if (cfg.bridge) " - files and the house internet." else " - files only.")
                                    !hasWifi -> "Phones join the NAS hotspot \"${info.ssid}\"" + (if (cfg.bridge) " - files and the house internet." else " - files only (turn on the Extender for internet).")
                                    else -> "Phones on ${house?.let { "\"$it\"" } ?: "your house Wi-Fi"} connect through the router; others join the NAS hotspot \"${info.ssid}\"" +
                                        (if (cfg.bridge) " and get the house internet too." else " (files only).")
                                },
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                            Spacer(Modifier.height(8.dp))
                        }
                        if (simple) {
                            // no tabs
                        } else if (tabs.size > 1 && (hotspotOn || !cfg.bridge)) {
                            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                tabs.forEachIndexed { i, (id, label) ->
                                    SegmentedButton(
                                        selected = tab == id, onClick = { tab = id },
                                        shape = SegmentedButtonDefaults.itemShape(i, tabs.size),
                                    ) { Text(label, maxLines = 1, style = MaterialTheme.typography.labelMedium) }
                                }
                            }
                            Spacer(Modifier.height(12.dp))
                        } else {
                            Text("Scan to connect", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(10.dp))
                        }
                        Image(
                            qr.asImageBitmap(), "Connection QR code",
                            Modifier.fillMaxWidth(0.8f).aspectRatio(1f).clip(RoundedCornerShape(12.dp)).background(Color.White),
                        )
                        Spacer(Modifier.height(8.dp))
                        // Scanning is fastest, but the NAS Wi-Fi can also be joined by hand from any device's Wi-Fi list.
                        if (tab == 0 && info.ssid != null) {
                            Text("Or join this Wi-Fi by hand:", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            androidx.compose.foundation.text.selection.SelectionContainer {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("Name: ${info.ssid}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                    info.pass?.takeIf { it.isNotEmpty() }?.let {
                                        Text("Password: $it", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                        }
                        if (!simple) Text(
                            when (tab) {
                                1 -> "Step 1 for laptops and phones without the app: scan with the camera to join the NAS Wi-Fi. Then use the Browser code."
                                2 -> if (showHotspot || cfg.bridge) "Step 2: once joined to the NAS Wi-Fi, scan this (or type http://$browserHost:${st.port}) to open the files in a browser."
                                else "On the same Wi-Fi as this phone: scan this (or type http://$browserHost:${st.port}) to open the files in a browser."
                                else -> when {
                                    cfg.bridge && showHotspot -> "Scan with Connect Mode on another phone. It joins this phone's Mobile Hotspot (Bridge mode): the NAS plus the house internet."
                                    showHotspot -> "Hotspot code: devices connect straight to this phone's hotspot \"${st.hotspotSsid}\"" +
                                        (if (fastHotspot) " on $hotspotBandShort - the fastest way." else ".") +
                                        " A PC has no internet while connected this way; phones keep mobile data."
                                    else -> "Wi-Fi code: for devices on the same Wi-Fi as this phone - they keep their internet." +
                                        (if (routerBand == "2.4 GHz" && hasHotspot && fastHotspot) " This phone is on the router's slow 2.4 GHz band, so the Hotspot code is faster." else "") +
                                        (if (info.relay != null) " Also works over the internet." else "")
                                } + " Anyone with this code can access the NAS."
                            },
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (tab == 0) OutlinedButton(onClick = {
                            // For PCs without a camera: send the link (Phone Link, Quick Share, email...) and paste it in Phone NAS for Windows.
                            val send = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                                .putExtra(android.content.Intent.EXTRA_SUBJECT, "Phone NAS - ${cfg.name}" + if (showHotspot) " (hotspot)" else if (!cfg.bridge) " (Wi-Fi)" else "")
                                .putExtra(android.content.Intent.EXTRA_TEXT, info.qrText())
                            ctx.startActivity(android.content.Intent.createChooser(send, "Send the connection link"))
                        }) { Icon(Icons.Filled.Share, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(if (simple) "Send to a computer" else "Share this link (for a PC)") }
                        Spacer(Modifier.height(8.dp))
                        if (!simple) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!cfg.bridge && !showHotspot) RouteChip("Wi-Fi", if (routerIps.isNotEmpty()) Ok else Bad)
                            if (showHotspot) RouteChip(if (fastHotspot) "5 GHz direct" else "Hotspot", Ok)
                            if (cfg.hotspot && !cfg.bridge && !hasHotspot) RouteChip("Hotspot", if (st.hotspotError == null) Warn else Bad)
                            if (cfg.bridge) RouteChip("Bridge", if (st.bridgeIp != null) Ok else Warn)
                            if (info.relay != null) RouteChip(
                                "Internet", when (st.relay) {
                                    RelayStatus.ONLINE -> Ok; RelayStatus.CONNECTING -> Warn; else -> Bad
                                },
                            )
                        }
                        st.relayError?.takeIf { info.relay != null && st.relay != RelayStatus.ONLINE }?.let {
                            Text("Internet: $it", color = Bad, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }

                if (cfg.bridge && !simple) BridgeCard(cfg, st, tick) { dialog = "bridgecreds" }
                if (cfg.hotspot && !cfg.bridge && !simple) {
                    SectionTitle("Offline hotspot")
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            when {
                                hotspotOn -> {
                                    KeyValue("Wi-Fi name", st.hotspotSsid!!)
                                    KeyValue("Password", st.hotspotPass ?: "(none)")
                                    st.hotspotIp?.let { KeyValue("Address", "http://$it:${st.port}") }
                                    if (st.hotspotBand.isNotEmpty()) KeyValue("Band", st.hotspotBand + if (st.hotspotBand.startsWith("2.4")) "  (~6-7 MB/s max)" else "  (fast)")
                                    if (st.fastNeedsWifi) {
                                        Text(
                                            "5 GHz needs Wi-Fi switched ON on this phone (it doesn't need to connect to any network). " +
                                                "Turn it on and the hotspot moves to 5 GHz by itself - devices then scan the new QR code.",
                                            style = MaterialTheme.typography.bodySmall, color = Warn,
                                        )
                                        OutlinedButton(onClick = {
                                            try { ctx.startActivity(android.content.Intent(android.provider.Settings.Panel.ACTION_WIFI)) }
                                            catch (_: Exception) { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)) }
                                        }) { Text("Turn on Wi-Fi") }
                                    } else if (st.fastError != null && cfg.fastHotspot) {
                                        Text("5 GHz didn't start - ${st.fastError}", style = MaterialTheme.typography.bodySmall, color = Warn)
                                        OutlinedButton(onClick = { NasService.restartHotspot(ctx) }) { Text("Try 5 GHz again") }
                                    }
                                    if (st.hotspotBand.startsWith("2.4") && !st.fastNeedsWifi) Text(
                                        (if (Build.VERSION.SDK_INT >= 29 && cfg.fastHotspot)
                                            "This phone couldn't run the hotspot on 5 GHz (often because it's connected to a 2.4 GHz Wi-Fi, or its chip doesn't allow it). "
                                        else "") +
                                            "For ~4x faster transfers: turn on Bridge mode and set this phone's Mobile Hotspot to 5 GHz " +
                                            "(Settings → Hotspot → Band), or put both phones on the same 5 GHz Wi-Fi.",
                                        style = MaterialTheme.typography.bodySmall, color = Warn,
                                    )
                                    Text(
                                        if (st.hotspotBand.contains("Wi-Fi Direct")) "The name and password stay the same, so the QR code keeps working after restarts."
                                        else "Android picks a new name and password each time the hotspot starts. If the NAS restarts, scan the new QR code.",
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                st.hotspotPaused -> Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Filled.PauseCircle, null, tint = Ok)
                                    Spacer(Modifier.width(10.dp))
                                    Text("Paused while this phone is on Wi-Fi - it comes back by itself when the phone leaves Wi-Fi.", style = MaterialTheme.typography.bodyMedium)
                                }
                                st.hotspotError != null -> {
                                    Text(st.hotspotError!!, color = Bad)
                                    OutlinedButton(onClick = { NasService.retryHotspot(ctx) }) { Text("Try again") }
                                }
                                else -> Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(10.dp))
                                    Text("Starting hotspot…")
                                }
                            }
                            HorizontalDivider(Modifier.padding(vertical = 4.dp))
                            var pauseOnWifi by remember { mutableStateOf(cfg.hotspotOffOnWifi) }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Pause while on Wi-Fi", fontWeight = FontWeight.SemiBold)
                                    Text(
                                        if (st.hotspotPaused) "Paused - this phone is on Wi-Fi, so devices use the Wi-Fi code at full speed. It comes back when the phone leaves Wi-Fi."
                                        else "Most phones have one Wi-Fi radio: running the hotspot next to your Wi-Fi can make Wi-Fi transfers several times slower. Pause it while you're home.",
                                        style = MaterialTheme.typography.bodySmall, color = if (st.hotspotPaused) Ok else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(checked = pauseOnWifi, onCheckedChange = { pauseOnWifi = it; cfg.hotspotOffOnWifi = it; NasService.restartHotspot(ctx) })
                            }
                            if (Build.VERSION.SDK_INT >= 29) {
                                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                                var fast by remember { mutableStateOf(cfg.fastHotspot) }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text("5 GHz fast mode", fontWeight = FontWeight.SemiBold)
                                        Text("Runs the hotspot on 5 GHz using Wi-Fi Direct - about 4x faster. Turn off if a device can't join.",
                                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Switch(checked = fast, onCheckedChange = { fast = it; cfg.fastHotspot = it; NasService.restartHotspot(ctx) })
                                }
                            }
                        }
                    }
                }

                if (!simple) SectionTitle("Addresses")
                if (!simple) {
                // Serving on every network at once: the router's Wi-Fi and the NAS's own hotspot.
                st.lanIps.forEach { ip ->
                    val onHotspot = ip == st.hotspotIp
                    val onBridge = ip == st.bridgeIp
                    AddressRow(
                        when {
                            onHotspot -> "Browser (on the NAS hotspot \"${st.hotspotSsid}\")"
                            onBridge -> "Browser (on this phone's Mobile Hotspot)"
                            else -> "Browser (same Wi-Fi)"
                        },
                        "http://$ip:${st.port}/", "http://$ip:${st.port}",
                    )
                }
                if (info.relayBase != null) {
                    AddressRow("Browser (anywhere)", "${info.relayBase}/", "${info.relayBase}/")
                    AddressRow("Network drive (WebDAV)", "${info.relayBase}/dav/", "${info.relayBase}/dav/")
                }
                st.lanIps.firstOrNull()?.let { ip ->
                    AddressRow("Network drive, LAN (WebDAV)", "http://$ip:${st.port}/dav/", "http://$ip:${st.port}/dav/")
                }
                if (cfg.hasAccount) AddressRow("Sign in with (browser, apps, network drive)", cfg.username, "User: ${cfg.username}  ·  your NAS password")
                else AddressRow("Access key (network drive password, any username)", cfg.token, "••••••••••••" + cfg.token.takeLast(4))
                } // addresses
            }

            if (cfg.simpleView) TextButton(onClick = { moreDetails = !moreDetails }, modifier = Modifier.fillMaxWidth()) {
                Icon(if (moreDetails) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null)
                Spacer(Modifier.width(6.dp))
                Text(if (moreDetails) "Fewer details" else "More details (storage, speed, hotspot, addresses…)")
            }
            } // end of Status page

            // ================================================================ Settings page
            if (page == 1) {
            SectionTitle("Account & security")
            if (cfg.hasAccount.also { tick }) {
                SettingRow(Icons.Filled.Person, "Username", "${cfg.username} · ${cfg.sessionCount} device(s) signed in (tap to change)") { dialog = "username" }
                SettingRow(Icons.Filled.Key, "Change password", "Needs the current password. Signs out every device.") { dialog = "password" }
                SettingRow(Icons.Filled.Logout, "Sign out all devices", "Every phone and browser must enter the password again") { dialog = "signout" }
            } else {
                SettingRow(Icons.Filled.LockOpen, "Add a username & password", "Right now anyone who scans the QR code can open the NAS") { dialog = "addaccount" }
                SettingRow(Icons.Filled.Key, "New access key", "Disconnects every device that has the current QR code") { dialog = "key" }
            }
            SettingRow(Icons.Filled.Shield, "Wrong-password lock", "After 5 wrong passwords a device is locked out for a few minutes (always on)") { }
            SwitchRow(Icons.Filled.Fingerprint, "Lock the app with fingerprint",
                "Asks for your fingerprint (or screen lock PIN) when Phone NAS is opened", cfg.appLock.also { tick }) { on ->
                val ok = androidx.biometric.BiometricManager.from(ctx).canAuthenticate(
                    androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK or
                        (if (Build.VERSION.SDK_INT >= 30) androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL else 0),
                ) == androidx.biometric.BiometricManager.BIOMETRIC_SUCCESS
                if (on && !ok) toast(ctx, "Set up a fingerprint or screen lock in the phone's Settings first")
                else { cfg.appLock = on; tick++ }
            }
            if (cfg.hasAccount.also { tick }) SwitchRow(Icons.Filled.WifiPassword, "Hotspot uses my username & password",
                "The 5 GHz hotspot is called DIRECT-NS-${cfg.username} and its Wi-Fi password is your NAS password - one login for everything",
                cfg.hotspotUsesAccount.also { tick } && cfg.hotspotSecret != null) { on ->
                if (on && cfg.hotspotSecret == null) dialog = "hotspotsecret"
                else { cfg.hotspotUsesAccount = on; tick++; NasService.restartHotspot(ctx) }
            }

            SectionTitle("Network")
            SettingRow(Icons.Filled.Badge, "NAS name", cfg.name.also { tick }) { dialog = "name" }
            SettingRow(Icons.Filled.SettingsEthernet, "Port", "${cfg.port.also { tick }} (change only if another app uses it)") { dialog = "port" }
            SwitchRow(
                Icons.Filled.WifiTethering, "Offline hotspot",
                if (staAp) "The NAS also makes its own Wi-Fi, so devices can connect through your router AND directly - even with no router. It's for the NAS only: no internet (Android doesn't let apps share internet on it - use Bridge mode for that)."
                else "The NAS makes its own Wi-Fi for devices to connect directly. This phone can't use Wi-Fi at the same time, so it leaves your router's Wi-Fi.", cfg.hotspot.also { tick },
            ) {
                if (it && !staAp && st.lanIps.isNotEmpty()) dialog = "nodual"
                else if (it) { cfg.bridge = false; hotspotPerm.launch(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION) }
                else { cfg.hotspot = false; restartIfRunning() }
            }
            SettingRow(Icons.Filled.Wifi, "Connect the NAS to your house Wi-Fi",
                NasService.routerBand(ctx).let { if (it.isEmpty()) "Not on Wi-Fi" else "On Wi-Fi ($it)" } +
                    cfg.savedWifi.also { tick }.keys.let { if (it.isEmpty()) "" else " · saved: " + it.joinToString() }) { dialog = "housewifi" }
            if (cfg.hotspot.also { tick }) {
                SettingRow(Icons.Filled.WifiPassword, "Hotspot name & password",
                    "${cfg.p2pName.also { tick }} (5 GHz hotspot) - tap to change") { dialog = "hotspotname" }
                if (Build.VERSION.SDK_INT >= 29) SwitchRow(Icons.Filled.Speed, "5 GHz fast mode", "Hotspot on 5 GHz via Wi-Fi Direct - about 4x faster", cfg.fastHotspot.also { tick }) {
                    cfg.fastHotspot = it; tick++; NasService.restartHotspot(ctx)
                }
                SwitchRow(Icons.Filled.PauseCircle, "Pause hotspot while on Wi-Fi", "Gives your home Wi-Fi the whole radio - faster Wi-Fi transfers", cfg.hotspotOffOnWifi.also { tick }) {
                    cfg.hotspotOffOnWifi = it; tick++; NasService.restartHotspot(ctx)
                }
            }
            SwitchRow(
                Icons.Filled.Router, "Bridge mode",
                "Use this phone's Mobile Hotspot instead: connected devices get the NAS AND internet (shared from Wi-Fi or mobile data)",
                cfg.bridge.also { tick },
            ) {
                cfg.bridge = it
                if (it) { cfg.hotspot = false; dialog = "bridgecreds" }
                restartIfRunning()
            }
            if (cfg.bridge.also { tick }) SettingRow(Icons.Filled.Password, "Mobile Hotspot name & password", cfg.bridgeSsid.ifEmpty { "Not set" }) { dialog = "bridgecreds" }
            SwitchRow(
                Icons.Filled.Public, "Internet access",
                if (cfg.relayUrl.isEmpty()) "Coming soon - relay server not set up yet"
                else "Reach this NAS from anywhere through the secure relay",
                cfg.relayEnabled.also { tick } && cfg.relayUrl.isNotEmpty(), enabled = cfg.relayUrl.isNotEmpty(),
            ) { cfg.relayEnabled = it; restartIfRunning() }
            SettingRow(Icons.Filled.Dns, "Relay server", cfg.relayUrl.ifEmpty { "Not set" }) { dialog = "relay" }

            SwitchRow(Icons.Filled.WifiTethering, "Prefer the NAS hotspot",
                "Phones already on the house Wi-Fi still switch to the NAS hotspot - faster when the house Wi-Fi is slow, but they leave their Wi-Fi",
                cfg.preferHotspot.also { tick }) { cfg.preferHotspot = it; tick++ }
            SwitchRow(Icons.Filled.Language, "Share internet with computers", "Computers on the NAS hotspot use this phone's internet (mobile data or Wi-Fi) - the Phone NAS app on Windows sets it up by itself",
                cfg.shareInternet.also { tick }) { cfg.shareInternet = it; tick++; restartIfRunning() }

            SectionTitle("Power & speed")
            SwitchRow(Icons.Filled.Bolt, "Full-speed screen when the NAS starts",
                "Keeps the screen on but black so Wi-Fi isn't slowed by power saving", cfg.autoFullSpeed.also { tick }) { cfg.autoFullSpeed = it; tick++ }
            SwitchRow(
                Icons.Filled.Bedtime, "Smart sleep",
                "Sleeps after ${cfg.sleepAfterMin} min without use to save power; wakes automatically when a device connects",
                cfg.smartSleep.also { tick },
            ) { cfg.smartSleep = it; tick++ }
            if (cfg.smartSleep.also { tick }) SettingRow(Icons.Filled.Timer, "Sleep after", "${cfg.sleepAfterMin} minutes idle (tap to change)") {
                val opts = listOf(1, 5, 15, 30, 60)
                cfg.sleepAfterMin = opts[(opts.indexOf(cfg.sleepAfterMin) + 1) % opts.size]
                tick++
            }
            SwitchRow(Icons.Filled.RestartAlt, "Start on boot", "Restart the NAS automatically after the phone reboots", cfg.autostart.also { tick }) {
                cfg.autostart = it; tick++
            }
            SettingRow(Icons.Filled.BatteryChargingFull, "Keep running in background", "Set battery usage to Unrestricted for PhoneNAS") {
                ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
            BasicPhoneMode(tick) { tick++ }

            SectionTitle("Display")
            SwitchRow(Icons.Filled.Visibility, "Simple view", "Show only the essentials on the Status page (big on/off button and the QR code)",
                cfg.simpleView.also { tick }) { cfg.simpleView = it; tick++ }

            SectionTitle("About")
            SettingRow(Icons.Filled.Speed, "Benchmark, specs & reset", "Speed test, maximum potential, best setup, reset the NAS app") { onHealth() }
            SettingRow(Icons.Filled.Info, "Version", "Phone NAS ${BuildConfig.VERSION_NAME}") { }
            } // end of Settings page

            if (page == 0 && !simple && st.log.isNotEmpty()) {
                SectionTitle("Activity")
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        st.log.take(25).forEach {
                            Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (browseSignIn) BrowseSignInDialog(cfg, onDismiss = { browseSignIn = false }) {
        browseSignIn = false; browseUnlocked = true; onBrowse()
    }
    when (dialog) {
        "name" -> TextDialog("NAS name", cfg.name, onDismiss = { dialog = null }) { cfg.name = it; dialog = null; tick++; restartIfRunning() }
        "hotspotsecret" -> PasswordCheckDialog(onDismiss = { dialog = null }) { pw ->
            if (!cfg.checkPassword(cfg.username, pw)) { toast(ctx, "That's not your NAS password"); return@PasswordCheckDialog }
            dialog = null
            if (pw.length !in 8..63) { toast(ctx, "Wi-Fi passwords must be 8-63 characters - change your NAS password first"); return@PasswordCheckDialog }
            cfg.hotspotSecret = pw; cfg.hotspotUsesAccount = true; tick++; NasService.restartHotspot(ctx)
            toast(ctx, "Hotspot is now DIRECT-NS-${cfg.username} with your NAS password")
        }
        "housewifi" -> HouseWifiDialog(cfg, onDismiss = { dialog = null; tick++ })
        "hotspotname" -> HotspotNameDialog(cfg, onDismiss = { dialog = null }) { name, pw ->
            dialog = null
            if (name == null) { cfg.hotspotCustomName = ""; cfg.hotspotCustomPass = null }
            else { cfg.hotspotCustomName = cfg.hotspotNameFor(name); cfg.hotspotCustomPass = pw }
            tick++; NasService.restartHotspot(ctx)
            toast(ctx, "Hotspot is now ${cfg.p2pName} - devices scan the new code or pick it in the Wi-Fi scanner")
        }
        "username" -> TextDialog("Username", cfg.username, onDismiss = { dialog = null }) { u ->
            dialog = null
            if (u.isBlank()) return@TextDialog
            cfg.renameUser(u); tick++; NasService.restartHotspot(ctx); toast(ctx, "Username changed - devices sign in again as ${u.trim()}")
        }
        "port" -> TextDialog("Port (1024-65535)", cfg.port.toString(), onDismiss = { dialog = null }) { v ->
            dialog = null
            val n = v.trim().toIntOrNull()
            if (n == null || n !in 1024..65535) { toast(ctx, "Use a number from 1024 to 65535"); return@TextDialog }
            cfg.port = n; tick++; restartIfRunning(); toast(ctx, "Port changed - devices need the new QR code")
        }
        "relay" -> TextDialog("Relay server URL", cfg.relayUrl, onDismiss = { dialog = null }) { cfg.relayUrl = it; dialog = null; restartIfRunning() }
        "bridgecreds" -> BridgeDialog(cfg, onDismiss = { dialog = null; tick++ })
        "nodual" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Wi-Fi will disconnect") },
            text = { Text("This phone can't run the hotspot and stay on your Wi-Fi at the same time. With the hotspot on, devices on your home Wi-Fi (and the internet relay, unless mobile data is on) can't reach the NAS - only devices that join the hotspot can.") },
            confirmButton = {
                TextButton(onClick = {
                    dialog = null
                    hotspotPerm.launch(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION)
                }) { Text("Use hotspot anyway") }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } },
        )
        "raid" -> RaidSetupDialog(drives.filter { it.kind != "internal" || BuildConfig.DEBUG }, onDismiss = { dialog = null }) { ids, source ->
            app.phonenas.storage.Raid.create(ctx, ids, source)
            dialog = null
            restartIfRunning()
            if (!st.running) toast(ctx, "Mirror created - turn the NAS on to start copying")
        }
        "raidstop" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Stop mirroring?") },
            text = { Text("Files stay on every drive in its /PhoneNAS-Mirror folder, but new files will no longer be copied to all of them. Each drive will appear separately again.") },
            confirmButton = { TextButton(onClick = { app.phonenas.storage.Raid.remove(ctx); dialog = null; restartIfRunning() }) { Text("Stop mirroring", color = Bad) } },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } },
        )
        "key" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Make a new access key?") },
            text = { Text("Every phone, browser and network drive using the old QR code loses access until it scans the new one.") },
            confirmButton = { TextButton(onClick = { cfg.regenerateToken(); dialog = null; tick++ }) { Text("Make new key") } },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } },
        )
        "addaccount" -> AccountDialog(onDismiss = { dialog = null }) { u, pw ->
            cfg.setAccount(u, pw); dialog = null; tick++
            toast(ctx, "Password set - devices now sign in with $u")
        }
        "password" -> PasswordDialog(cfg.username, check = { cfg.checkPassword(cfg.username, it) }, onDismiss = { dialog = null }) { pw ->
            cfg.setAccount(cfg.username, pw); dialog = null; tick++
            NasService.restartHotspot(ctx) // the hotspot uses the new password too
            toast(ctx, "Password changed - all devices were signed out")
        }
        "signout" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Sign out all devices?") },
            text = { Text("Every phone and browser will need your NAS password again. Network drives keep working because they send the password each time.") },
            confirmButton = { TextButton(onClick = { cfg.clearSessions(); dialog = null; tick++; toast(ctx, "All devices signed out") }) { Text("Sign out all") } },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun RouteChip(label: String, color: Color) {
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(color.copy(alpha = 0.15f)).padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
fun SectionTitle(t: String) = Text(
    t, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
    modifier = Modifier.padding(top = 8.dp),
)

@Composable
private fun AddressRow(label: String, copy: String, shown: String) {
    val ctx = LocalContext.current
    OutlinedCard(Modifier.fillMaxWidth().clickable { copyText(ctx, label, copy) }) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(shown, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Icon(Icons.Filled.ContentCopy, "Copy", Modifier.size(18.dp))
        }
    }
}

@Composable
private fun SettingRow(icon: ImageVector, title: String, sub: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(vertical = 10.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun SwitchRow(icon: ImageVector, title: String, sub: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = 6.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
fun TextDialog(title: String, initial: String, onDismiss: () -> Unit, onOk: (String) -> Unit) {
    var v by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(v, { v = it }, singleLine = true, modifier = Modifier.fillMaxWidth()) },
        confirmButton = { TextButton(onClick = { if (v.isNotBlank()) onOk(v.trim()) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun KeyValue(k: String, v: String) {
    val ctx = LocalContext.current
    Row(Modifier.fillMaxWidth().clickable { copyText(ctx, k, v) }, verticalAlignment = Alignment.CenterVertically) {
        Text(k, Modifier.width(96.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(v, Modifier.weight(1f), fontFamily = FontFamily.Monospace)
        Icon(Icons.Filled.ContentCopy, "Copy", Modifier.size(16.dp))
    }
}

/** Standard Wi-Fi join QR that every phone camera understands. */
fun wifiQr(ssid: String, pass: String, sec: Int): String {
    fun e(x: String) = x.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace(":", "\\:").replace("\"", "\\\"")
    val t = when (sec) { 0 -> "nopass"; 2 -> "SAE"; else -> "WPA" }
    return if (sec == 0) "WIFI:T:nopass;S:${e(ssid)};;" else "WIFI:T:$t;S:${e(ssid)};P:${e(pass)};;"
}


/** First step of NAS Mode: create the username + password every device will sign in with. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountSetup(title: String, onBack: () -> Unit, onSkip: () -> Unit, onDone: (String, String) -> Unit) {
    var user by remember { mutableStateOf("admin") }
    var pass by remember { mutableStateOf("") }
    var pass2 by remember { mutableStateOf("") }
    var show by remember { mutableStateOf(false) }
    val err = passwordProblem(user, pass, pass2)
    Scaffold(topBar = {
        TopAppBar(
            title = { Text("NAS Mode") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = { TextButton(onClick = onSkip) { Text("Skip") } },
        )
    }) { pad ->
        Column(
            Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(Icons.Filled.Lock, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(44.dp))
            Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text(
                "Every phone, browser and computer will sign in to this NAS with this username and password.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(user, { user = it.trim().take(32) }, label = { Text("Username") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(
                pass, { pass = it.take(128) }, label = { Text("Password") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                visualTransformation = if (show) androidx.compose.ui.text.input.VisualTransformation.None else androidx.compose.ui.text.input.PasswordVisualTransformation(),
                trailingIcon = { IconButton(onClick = { show = !show }) { Icon(if (show) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, "Show password") } },
            )
            OutlinedTextField(
                pass2, { pass2 = it.take(128) }, label = { Text("Confirm password") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                visualTransformation = if (show) androidx.compose.ui.text.input.VisualTransformation.None else androidx.compose.ui.text.input.PasswordVisualTransformation(),
            )
            if (pass.isNotEmpty() && err != null) Text(err, color = Bad, style = MaterialTheme.typography.bodySmall)
            Text(
                "Use at least 8 characters. If the NAS is reachable from the internet, make it long - anyone who knows the address can try to guess it.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = { onDone(user, pass) }, enabled = err == null, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text("Create account")
            }
            if (true) {
            OutlinedButton(onClick = onSkip, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text("Skip - no password") }
            Text(
                "If you skip, devices connect just by scanning the QR code - nothing to type. The NAS hotspot will be " +
                    "DIRECT-NS-Admin (password: ${NasConfig.DEFAULT_HOTSPOT_PASS}, already inside the QR code). You can add a username & password later in Settings.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            }
        }
    }
}

fun passwordProblem(user: String, pass: String, pass2: String): String? = when {
    user.length < 3 -> "Username needs at least 3 characters"
    !user.matches(Regex("[A-Za-z0-9._-]+")) -> "Username: letters, numbers, . _ - only"
    pass.length < 8 -> "Password needs at least 8 characters"
    pass != pass2 -> "Passwords don't match"
    else -> null
}

@Composable
private fun PasswordDialog(user: String, check: (String) -> Boolean, onDismiss: () -> Unit, onOk: (String) -> Unit) {
    var current by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf(false) }
    var pass by remember { mutableStateOf("") }
    var pass2 by remember { mutableStateOf("") }
    val err = passwordProblem(user, pass, pass2)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Change password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(current, { current = it; wrong = false }, label = { Text("Current password") }, singleLine = true, isError = wrong,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                if (wrong) Text("That's not the current password", color = Bad, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(pass, { pass = it }, label = { Text("New password") }, singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                OutlinedTextField(pass2, { pass2 = it }, label = { Text("Confirm") }, singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                if (pass.isNotEmpty() && err != null) Text(err, color = Bad, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = { if (check(current)) onOk(pass) else wrong = true }, enabled = err == null && current.isNotEmpty()) { Text("Change") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}


/** Join a house Wi-Fi: type it or scan its QR code; remembered networks can be forgotten. */
@Composable
private fun HouseWifiDialog(cfg: NasConfig, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var saved by remember { mutableStateOf(cfg.savedWifi) }
    var ssid by remember { mutableStateOf(saved.keys.lastOrNull() ?: "") }
    var pass by remember { mutableStateOf(saved.values.lastOrNull() ?: "") }
    var scanning by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("House Wi-Fi") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (scanning) {
                    Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(16.dp)).background(Color.Black)) {
                        QrScanner(Modifier.fillMaxSize(), onDenied = {}) { text ->
                            val w = parseWifiQr(text)
                            if (w == null) toast(ctx, "That isn't a Wi-Fi QR code") else { ssid = w.first; pass = w.second; scanning = false }
                        }
                    }
                    TextButton(onClick = { scanning = false }) { Text("Stop scanning") }
                } else OutlinedButton(onClick = { scanning = true }) {
                    Icon(Icons.Filled.QrCodeScanner, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Scan the Wi-Fi's QR code")
                }
                OutlinedTextField(ssid, { ssid = it }, label = { Text("Wi-Fi name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(pass, { pass = it }, label = { Text("Wi-Fi password") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                Button(enabled = ssid.isNotBlank(), onClick = {
                    toast(ctx, NasService.joinWifi(ctx, ssid.trim(), pass)); saved = cfg.savedWifi
                }) { Text("Connect to this Wi-Fi") }
                if (saved.isNotEmpty()) {
                    HorizontalDivider()
                    Text("Saved (joins them automatically):", style = MaterialTheme.typography.bodySmall)
                    saved.keys.forEach { name ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Wifi, null, Modifier.size(18.dp), tint = Ok); Spacer(Modifier.width(8.dp))
                            Text(name, Modifier.weight(1f).clickable { ssid = name; pass = saved[name] ?: "" })
                            TextButton(onClick = { NasService.forgetWifi(ctx, name); saved = cfg.savedWifi }) { Text("Forget", color = Bad) }
                        }
                    }
                }
                TextButton(onClick = {
                    try { ctx.startActivity(Intent(Settings.Panel.ACTION_WIFI)) } catch (_: Exception) { ctx.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
                }) { Text("Open Android's Wi-Fi settings") }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
private fun HotspotNameDialog(cfg: NasConfig, onDismiss: () -> Unit, onOk: (String?, String) -> Unit) {
    var name by remember { mutableStateOf(cfg.p2pName.removePrefix("DIRECT-NS-")) }
    var pw by remember { mutableStateOf(cfg.p2pPass) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Hotspot name & password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Wi-Fi Direct hotspots always start with DIRECT-NS-.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, prefix = { Text("DIRECT-NS-") }, singleLine = true)
                OutlinedTextField(pw, { pw = it }, label = { Text("Password (8-63 characters)") }, singleLine = true)
            }
        },
        confirmButton = { TextButton(enabled = name.isNotBlank() && pw.length in 8..63, onClick = { onOk(name, pw) }) { Text("Save") } },
        dismissButton = {
            Row {
                TextButton(onClick = { onOk(null, "") }) { Text("Use default") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

@Composable
private fun PasswordCheckDialog(onDismiss: () -> Unit, onOk: (String) -> Unit) {
    var pw by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Enter your NAS password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("The hotspot will use it as its Wi-Fi password.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(pw, { pw = it }, label = { Text("NAS password") }, singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
            }
        },
        confirmButton = { TextButton(onClick = { onOk(pw) }, enabled = pw.isNotEmpty()) { Text("Use it") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** NAS ↔ Google Drive: "Upload all" backs the NAS up into a "Phone NAS" folder; "Download all" brings it back. */
@Composable
private fun DriveCard() {
    val ctx = LocalContext.current
    val st by app.phonenas.drive.DriveBackup.state.collectAsStateWithLifecycle()
    var wantUpload by remember { mutableStateOf<Boolean?>(null) } // waiting for Google sign-in
    val consent = rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val up = wantUpload; wantUpload = null
        if (r.resultCode == android.app.Activity.RESULT_OK && up != null) app.phonenas.drive.DriveBackup.prepare(ctx, up)
        else toast(ctx, "Google sign-in was cancelled")
    }
    fun go(upload: Boolean) {
        // Ask Google for Drive access (only the first time shows a screen), then count what to copy
        com.google.android.gms.auth.api.identity.Identity.getAuthorizationClient(ctx)
            .authorize(com.google.android.gms.auth.api.identity.AuthorizationRequest.builder()
                .setRequestedScopes(listOf(com.google.android.gms.common.api.Scope(app.phonenas.drive.DriveBackup.SCOPE))).build())
            .addOnSuccessListener { r ->
                if (r.hasResolution()) {
                    wantUpload = upload
                    consent.launch(androidx.activity.result.IntentSenderRequest.Builder(r.pendingIntent!!.intentSender).build())
                } else app.phonenas.drive.DriveBackup.prepare(ctx, upload)
            }
            .addOnFailureListener { e -> toast(ctx, app.phonenas.drive.DriveBackup.explain(e)) }
    }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.CloudSync, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Text("Google Drive", fontWeight = FontWeight.SemiBold)
            }
            when {
                st.plan != null -> {
                    val p = st.plan!!
                    Text(
                        if (p.upload) "Upload ${p.files} file(s) · ${humanBytes(p.bytes)} into \"${app.phonenas.drive.DriveBackup.FOLDER}\" in your Google Drive?"
                        else if (p.files == 0) "There's nothing in the \"${app.phonenas.drive.DriveBackup.FOLDER}\" folder of your Google Drive yet."
                        else "Download ${p.files} file(s) · ${humanBytes(p.bytes)} from Google Drive onto the NAS?",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text("Files already there are skipped." + when {
                        p.driveFree == Long.MAX_VALUE || p.driveFree < 0 -> ""
                        p.driveFree < p.bytes -> " Only ${humanBytes(p.driveFree)} free " + (if (p.upload) "in Google Drive" else "on the NAS") + " - it stops when full."
                        else -> " ${humanBytes(p.driveFree)} free " + (if (p.upload) "in Google Drive." else "on the NAS.")
                    }, style = MaterialTheme.typography.bodySmall,
                        color = if (p.driveFree in 0 until p.bytes) Warn else MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (p.files > 0) Button(onClick = { app.phonenas.drive.DriveBackup.start(ctx) }) { Text(if (p.upload) "Upload" else "Download") }
                        TextButton(onClick = { app.phonenas.drive.DriveBackup.dismiss() }) { Text(if (p.files > 0) "Cancel" else "OK") }
                    }
                }
                st.busy -> {
                    Text(st.phase, style = MaterialTheme.typography.bodyMedium)
                    if (st.total > 0) {
                        LinearProgressIndicator(progress = { if (st.totalBytes > 0) (st.bytes.toFloat() / st.totalBytes).coerceIn(0f, 1f) else st.done.toFloat() / st.total },
                            modifier = Modifier.fillMaxWidth())
                        Text("${st.done} of ${st.total} files · ${humanBytes(st.bytes)} of ${humanBytes(st.totalBytes)}" +
                            (if (st.skipped > 0) " · ${st.skipped} already there" else "") + (if (st.failed > 0) " · ${st.failed} failed" else ""),
                            style = MaterialTheme.typography.bodySmall)
                        if (st.current.isNotEmpty()) Text(st.current, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else LinearProgressIndicator(Modifier.fillMaxWidth())
                    TextButton(onClick = { app.phonenas.drive.DriveBackup.cancel() }) { Text("Stop") }
                }
                else -> {
                    Text("Back up the whole NAS into a \"${app.phonenas.drive.DriveBackup.FOLDER}\" folder in your Google Drive, or bring it back. " +
                        "Files already copied are skipped, so running it again only copies what's new.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    st.result?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Ok) }
                    st.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Bad) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { go(true) }) { Text("Upload all") }
                        OutlinedButton(onClick = { go(false) }) { Text("Download all") }
                    }
                }
            }
        }
    }
}

/** Username + password before browsing this NAS's files on the NAS phone itself. */
@Composable
private fun BrowseSignInDialog(cfg: NasConfig, onDismiss: () -> Unit, onOk: () -> Unit) {
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var show by remember { mutableStateOf(false) }
    var wrong by remember { mutableIntStateOf(0) }
    var lockedUntil by remember { mutableLongStateOf(0L) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(lockedUntil) { while (System.currentTimeMillis() < lockedUntil) { kotlinx.coroutines.delay(1000); now = System.currentTimeMillis() } }
    val locked = now < lockedUntil
    var error by remember { mutableStateOf<String?>(null) }
    fun tryIt() {
        if (cfg.checkPassword(user, pass)) { onOk(); return }
        wrong++; pass = ""
        if (wrong >= 5) { lockedUntil = System.currentTimeMillis() + 60_000; now = System.currentTimeMillis(); wrong = 0; error = "Too many wrong tries - wait a minute." }
        else error = "Wrong username or password"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Sign in to browse") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Enter this NAS's username and password.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(user, { user = it.trim(); error = null }, label = { Text("Username") }, singleLine = true, enabled = !locked)
                OutlinedTextField(
                    pass, { pass = it; error = null }, label = { Text("Password") }, singleLine = true, enabled = !locked,
                    visualTransformation = if (show) androidx.compose.ui.text.input.VisualTransformation.None else androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    trailingIcon = { IconButton(onClick = { show = !show }) { Icon(if (show) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, "Show password") } },
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { if (!locked && user.isNotBlank() && pass.isNotEmpty()) tryIt() }),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Done),
                )
                if (locked) Text("Too many wrong tries - try again in ${((lockedUntil - now) / 1000).coerceAtLeast(1)} s", color = Bad, style = MaterialTheme.typography.bodySmall)
                else error?.let { Text(it, color = Bad, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { TextButton(onClick = { tryIt() }, enabled = !locked && user.isNotBlank() && pass.isNotEmpty()) { Text("Open files") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun AccountDialog(onDismiss: () -> Unit, onOk: (String, String) -> Unit) {
    var user by remember { mutableStateOf("admin") }
    var pass by remember { mutableStateOf("") }
    var pass2 by remember { mutableStateOf("") }
    val err = passwordProblem(user, pass, pass2)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add username & password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Devices will need to sign in and the old QR code stops working. Once set, the password can be changed but never removed.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(user, { user = it.trim() }, label = { Text("Username") }, singleLine = true)
                OutlinedTextField(pass, { pass = it }, label = { Text("Password") }, singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                OutlinedTextField(pass2, { pass2 = it }, label = { Text("Confirm") }, singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                if (pass.isNotEmpty() && err != null) Text(err, color = Bad, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = { onOk(user, pass) }, enabled = err == null) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}


@Composable
private fun RaidCard(raid: app.phonenas.storage.RaidStatus, onStop: () -> Unit) {
    val health = raid.health
    val (col, word) = when (health) {
        "healthy" -> Ok to "Healthy"
        "rebuilding" -> Warn to "Rebuilding"
        "degraded" -> Warn to "Degraded - a copy is missing"
        "failed" -> Bad to "No drive available"
        else -> MaterialTheme.colorScheme.onSurfaceVariant to "Starts when the NAS is on"
    }
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.CopyAll, null, tint = col)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("RAID mirror · ${raid.copies.coerceAtLeast(2)} copies", fontWeight = FontWeight.SemiBold)
                    Text(word, color = col, style = MaterialTheme.typography.bodySmall)
                }
            }
            raid.members.forEach { m ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val (ic, c) = when (m.state) {
                        app.phonenas.storage.MemberState.OK -> Icons.Filled.CheckCircle to Ok
                        app.phonenas.storage.MemberState.REBUILDING -> Icons.Filled.Sync to Warn
                        app.phonenas.storage.MemberState.MISSING -> Icons.Filled.UsbOff to Bad
                        app.phonenas.storage.MemberState.FAILED -> Icons.Filled.Error to Bad
                    }
                    Icon(ic, null, tint = c, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(m.name)
                        when (m.state) {
                            app.phonenas.storage.MemberState.REBUILDING -> LinearProgressIndicator(progress = { m.progress }, modifier = Modifier.fillMaxWidth())
                            app.phonenas.storage.MemberState.MISSING -> Text("Not connected - will be rebuilt when plugged back in", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            app.phonenas.storage.MemberState.FAILED -> Text("Stopped responding - check the cable/hub", style = MaterialTheme.typography.bodySmall, color = Bad)
                            else -> {}
                        }
                    }
                }
            }
            Text(
                "Files in the \"Mirror\" folder are written to every drive. Each drive keeps a normal copy in /PhoneNAS-Mirror, readable on any computer.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onStop) { Text("Stop mirroring", color = Bad) }
        }
    }
}

@Composable
private fun RaidSetupDialog(eligible: List<Drive>, onDismiss: () -> Unit, onCreate: (List<String>, String) -> Unit) {
    var chosen by remember { mutableStateOf(eligible.map { it.id }.toSet()) }
    // Keep the files of the drive that already has the most mirror data (or the fullest one).
    var source by remember {
        mutableStateOf(eligible.maxByOrNull { java.io.File(it.dir, app.phonenas.storage.Raid.DIR).walkTopDown().take(5000).sumOf { f -> f.length() } }?.id ?: eligible.first().id)
    }
    val sel = eligible.filter { it.id in chosen }
    val cap = sel.minOfOrNull { it.total } ?: 0L
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.CopyAll, null) },
        title = { Text("Set up RAID mirror") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Every file is saved on all selected drives. If one fails or is unplugged, the others still have everything.", style = MaterialTheme.typography.bodyMedium)
                eligible.forEach { d ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(d.id in chosen, { c -> chosen = if (c) chosen + d.id else chosen - d.id; if (!c && source == d.id) source = (chosen - d.id).firstOrNull() ?: source })
                        Column(Modifier.weight(1f)) {
                            Text(d.name)
                            Text("${humanBytes(d.total)} · ${humanBytes(d.free)} free", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (sel.size >= 2) {
                    Text("Copy existing mirror files from:", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 6.dp))
                    sel.forEach { d ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(source == d.id, { source = d.id })
                            Text(d.name)
                        }
                    }
                    Text(
                        "Usable space: ${humanBytes(cap)} (the smallest drive) · ${sel.size} copies of every file.\n" +
                            "Only the /PhoneNAS-Mirror folder is used - other files on these drives are not touched, " +
                            "but PhoneNAS-Mirror on the other drives will be made identical to ${sel.firstOrNull { it.id == source }?.name}.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else Text("Select at least 2 drives.", color = Bad, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = sel.size >= 2 && sel.any { it.id == source }, onClick = { onCreate(sel.map { it.id }, source) }) {
                Text("Create mirror (${sel.size} copies)")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}


/** Bridge mode status: is the phone's Mobile Hotspot on, and what do devices need to join it? */
@Composable
private fun BridgeCard(cfg: NasConfig, st: app.phonenas.NasStatus, tick: Int, onEdit: () -> Unit) {
    val ctx = LocalContext.current
    SectionTitle("Bridge mode")
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Router, null, tint = if (st.bridgeIp != null) Ok else Warn)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(if (st.bridgeIp != null) "Mobile Hotspot is on" else "Mobile Hotspot is off", fontWeight = FontWeight.SemiBold)
                    Text(
                        if (st.bridgeIp != null) "Devices on it reach the NAS at http://${st.bridgeIp}:${st.port} and still have internet."
                        else "Turn on this phone's Mobile Hotspot - Android only lets you switch it on yourself.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            OutlinedButton(onClick = { NasService.openHotspotSettings(ctx) }) { Text("Open hotspot settings") }
            val ssid = cfg.bridgeSsid.also { tick }
            if (ssid.isNotEmpty()) {
                KeyValue("Hotspot name", ssid)
                Text("Must match this phone's Mobile Hotspot exactly (name and password) - otherwise other phones can't join from the QR code.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else
                Text("Add the hotspot's name and password (the same ones as in hotspot settings) so the QR code can join phones automatically.", style = MaterialTheme.typography.bodySmall, color = Warn)
            TextButton(onClick = onEdit) { Text(if (ssid.isEmpty()) "Add hotspot name & password" else "Change hotspot name & password") }
            Text(
                "Tip (Samsung): Mobile Hotspot → Wi-Fi sharing shares your home Wi-Fi internet, so this phone stays on your Wi-Fi AND runs the hotspot.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BridgeDialog(cfg: NasConfig, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var ssid by remember { mutableStateOf(cfg.bridgeSsid) }
    var pass by remember { mutableStateOf(cfg.bridgePass) }
    var show by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Mobile Hotspot details") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "The QR code only works if the name and password here are exactly the same as this phone's Mobile Hotspot.",
                    style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold,
                )
                Text("1. Open hotspot settings and look at (or set) the hotspot name and password. For full speed set Band (AP band) to 5 GHz. On Samsung also turn on Wi-Fi sharing.", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { NasService.openHotspotSettings(ctx) }) { Text("Open hotspot settings") }
                Text(
                    "2. Come back and type the same name and password below - capital letters, spaces and symbols must match.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(ssid, { ssid = it }, label = { Text("Hotspot name") }, singleLine = true)
                OutlinedTextField(
                    pass, { pass = it }, label = { Text("Hotspot password") }, singleLine = true,
                    visualTransformation = if (show) androidx.compose.ui.text.input.VisualTransformation.None else androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { show = !show }) {
                            Icon(if (show) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, if (show) "Hide password" else "Show password")
                        }
                    },
                )
                Text(
                    "3. Tap Save - the QR code updates straight away. If you change the hotspot name or password later, change it here too. " +
                        "Also set \"Turn off hotspot automatically\" to Never so the hotspot stays on (apps can't switch it on for you).",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "Tip: a simple name and password (e.g. PhoneNAS / nas12345) set in hotspot settings makes this easy to get right.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(enabled = ssid.isNotBlank() && (pass.isEmpty() || pass.length >= 8), onClick = {
                cfg.bridgeSsid = ssid; cfg.bridgePass = pass
                android.widget.Toast.makeText(ctx, "Saved - the QR code is updated", android.widget.Toast.LENGTH_SHORT).show()
                onDismiss()
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Later") } },
    )
}


/** "Basic phone mode": freeze every app except calls/texts so the NAS gets all the phone's resources. */
@Composable
private fun BasicPhoneMode(tick: Int, changed: () -> Unit) {
    val ctx = LocalContext.current
    val owner = remember(tick) { app.phonenas.Dedicated.isOwner(ctx) }
    val on = remember(tick) { app.phonenas.Dedicated.isOn(ctx) }
    var confirm by remember { mutableStateOf<String?>(null) }
    SectionTitle("Basic phone mode")
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.PhoneAndroid, null, tint = if (on) Ok else MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(if (on) "On - ${app.phonenas.Dedicated.hiddenCount(ctx)} apps frozen" else "Only calls, texts & the NAS", fontWeight = FontWeight.SemiBold)
                    Text(
                        "Freezes every other app so they can't use the CPU, memory, battery or network - like a basic phone. Phone, Messages, Contacts, Clock and Settings keep working.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            when {
                owner && !on -> Button(onClick = { confirm = "on" }, modifier = Modifier.fillMaxWidth()) { Text("Turn on Basic phone mode") }
                owner && on -> OutlinedButton(onClick = { app.phonenas.Dedicated.turnOff(ctx); changed(); toast(ctx, "All apps are back") }, modifier = Modifier.fillMaxWidth()) { Text("Turn off - bring all apps back") }
                else -> {
                    Text(
                        "Needs one-time setup on a freshly reset phone (before adding a Google account): connect it to a PC and use " +
                            "\"Dedicated NAS\" in the Phone Installer, or run:",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(app.phonenas.Dedicated.SETUP_COMMAND, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.clickable { copyText(ctx, "command", app.phonenas.Dedicated.SETUP_COMMAND) })
                    Text(
                        if (android.os.Build.MANUFACTURER.equals("samsung", true))
                            "Without a PC: Samsung's own version is Settings → Battery → Power saving → \"Limit apps and Home screen\" (add Phone NAS to the allowed apps)."
                        else "Without a PC: use your phone's ultra/maximum power saving mode and allow Phone NAS in it.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(onClick = {
                        try { ctx.startActivity(android.content.Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)) } catch (_: Exception) {
                            ctx.startActivity(android.content.Intent(Settings.ACTION_SETTINGS))
                        }
                    }) { Text("Open power saving settings") }
                }
            }
            if (owner) TextButton(onClick = { confirm = "remove" }) { Text("Stop being the device owner", color = Bad) }
        }
    }
    when (confirm) {
        "on" -> AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Turn on Basic phone mode?") },
            text = { Text("${app.phonenas.Dedicated.candidates(ctx).size} apps will be frozen (not deleted - their data stays). Phone NAS becomes the home screen, with buttons for Phone, Messages, Contacts and Settings. You can turn it off here any time.") },
            confirmButton = { TextButton(onClick = { confirm = null; val n = app.phonenas.Dedicated.turnOn(ctx); changed(); toast(ctx, "$n apps frozen") }) { Text("Turn on") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
        "remove" -> AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Stop being the device owner?") },
            text = { Text("All frozen apps come back and Phone NAS gives up its device-owner rights. To use Basic phone mode again you'd need to factory reset and set it up from a PC again.") },
            confirmButton = { TextButton(onClick = { confirm = null; app.phonenas.Dedicated.removeOwner(ctx); changed() }) { Text("Remove", color = Bad) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
}
