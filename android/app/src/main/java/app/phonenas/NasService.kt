package app.phonenas

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.phonenas.relay.RelayClient
import app.phonenas.server.HttpServer
import app.phonenas.server.NasHandler
import app.phonenas.storage.StorageFactory
import java.net.Inet4Address
import java.net.NetworkInterface

class NasService : Service() {
    private lateinit var cfg: NasConfig
    private var server: HttpServer? = null
    private var share: app.phonenas.server.InternetShare? = null
    private var relay: RelayClient? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    // Android filters network announcements (mDNS) while the screen is off unless an app holds this:
    // without it "Find a NAS nearby" can't see an idle NAS on the house Wi-Fi.
    private var multicastLock: WifiManager.MulticastLock? = null
    private var hotspot: AutoCloseable? = null // the standard hotspot's reservation (Android 8+)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var sleeping = false

    // ---- Smart sleep: hold wake/Wi-Fi locks only while the NAS is being used ----
    private fun acquireLocks() {
        if (wakeLock?.isHeld != true) wakeLock?.acquire()
        if (wifiLock?.isHeld != true) wifiLock?.acquire()
    }

    private fun releaseLocks() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLock?.takeIf { it.isHeld }?.release()
    }

    /** Called on every request (any thread). Incoming packets wake the phone; we then keep it awake. */
    private val onActivity: () -> Unit = {
        if (sleeping) {
            sleeping = false
            acquireLocks()
            NasState.update { it.copy(sleeping = false) }
            NasState.log("Woke up - someone is using the NAS")
            main.post { refreshNotification() }
            scheduleSleepCheck()
        }
    }

    private val sleepCheck = Runnable {
        if (server == null || sleeping) return@Runnable
        val idle = System.currentTimeMillis() - NasActivity.last
        if (cfg.smartSleep && idle >= cfg.sleepAfterMin * 60_000L) {
            sleeping = true
            releaseLocks()
            NasState.update { it.copy(sleeping = true) }
            NasState.log("Sleeping to save power - wakes when someone connects")
            refreshNotification()
        } else scheduleSleepCheck()
    }

    /**
     * "Still here": every 25 s send one tiny packet to the router. Some routers (mesh systems especially) forget where
     * an idle phone is; then other devices can't reach the NAS on the house Wi-Fi until it sends something itself.
     */
    private val presence: Runnable = object : Runnable {
        override fun run() {
            if (destroyed) return
            Thread {
                try {
                    val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
                    @Suppress("DEPRECATION")
                    for (n in cm.allNetworks) {
                        val caps = cm.getNetworkCapabilities(n) ?: continue
                        if (!caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) continue
                        val gw = cm.getLinkProperties(n)?.routes?.mapNotNull { it.gateway }
                            ?.firstOrNull { it is java.net.Inet4Address && !it.isAnyLocalAddress } ?: continue
                        java.net.DatagramSocket().use { s ->
                            n.bindSocket(s)
                            s.send(java.net.DatagramPacket(ByteArray(1), 1, gw, 9)) // port 9 = "discard"
                        }
                    }
                } catch (_: Exception) {}
            }.start()
            main.postDelayed(this, 25_000)
        }
    }

    private fun scheduleSleepCheck() {
        main.removeCallbacks(sleepCheck)
        main.postDelayed(sleepCheck, 30_000)
    }

    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = onNetworkChanged()
        override fun onLost(network: Network) = onNetworkChanged()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        app.phonenas.storage.StorageFactory.appContext = applicationContext
        cfg = NasConfig(this)
        createChannel()
        ContextCompat.registerReceiver(this, wifiStateReceiver,
            android.content.IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    /** Wi-Fi switched on while the 2.4 GHz fallback runs because 5 GHz needed Wi-Fi: move to 5 GHz now. */
    private val wifiStateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val on = i.getIntExtra(WifiManager.EXTRA_WIFI_STATE, -1) == WifiManager.WIFI_STATE_ENABLED
            if (on && NasState.status.value.fastNeedsWifi && !p2pOn && !destroyed && cfg.hotspot && !cfg.bridge && cfg.fastHotspot) {
                NasState.log("Wi-Fi is on - switching the hotspot to 5 GHz")
                main.postDelayed({ restartHotspot() }, 2000)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            cfg.wantRunning = false
            stopSelf()
            return START_NOT_STICKY
        }
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification("Starting…"),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
        if (server == null) startNas()
        else if (intent?.action == ACTION_RETRY_HOTSPOT) retryHotspot()
        else if (intent?.action == ACTION_RESTART_HOTSPOT) restartHotspot()
        return START_STICKY
    }

    // ---- "PhoneNAS on this Wi-Fi": network service discovery, so Connect Mode can list this NAS ----
    private var nsd: android.net.nsd.NsdManager? = null
    private var nsdListener: android.net.nsd.NsdManager.RegistrationListener? = null

    private fun announce(port: Int) {
        try {
            val info = android.net.nsd.NsdServiceInfo().apply {
                serviceName = cfg.name.take(60)
                serviceType = NSD_TYPE
                setPort(port)
                setAttribute("id", cfg.nasId)
                setAttribute("v", BuildConfig.VERSION_NAME)
            }
            val l = object : android.net.nsd.NsdManager.RegistrationListener {
                override fun onServiceRegistered(i: android.net.nsd.NsdServiceInfo) {}
                override fun onRegistrationFailed(i: android.net.nsd.NsdServiceInfo, e: Int) {}
                override fun onServiceUnregistered(i: android.net.nsd.NsdServiceInfo) {}
                override fun onUnregistrationFailed(i: android.net.nsd.NsdServiceInfo, e: Int) {}
            }
            nsd = getSystemService(NSD_SERVICE) as android.net.nsd.NsdManager
            nsd?.registerService(info, android.net.nsd.NsdManager.PROTOCOL_DNS_SD, l)
            nsdListener = l
        } catch (_: Exception) {}
    }

    private fun unannounce() {
        try { nsdListener?.let { nsd?.unregisterService(it) } } catch (_: Exception) {}
        nsdListener = null
    }

    private fun startNas() {
        if (!cfg.authReady) {
            NasState.update { it.copy(running = false, error = "Create the NAS account first (or skip it)") }
            cfg.wantRunning = false
            stopSelf()
            return
        }
        val storage = StorageFactory.build(this, cfg)
        if (storage == null || !storage.isAccessible()) {
            NasState.update { it.copy(running = false, error = if (cfg.storageMode == "all") "Allow full file access (or choose a folder) first" else "Pick a folder to share first") }
            cfg.wantRunning = false
            stopSelf()
            return
        }
        app.phonenas.storage.DriveSpeed.measureAll(this) // so phones can be warned about slow drives (SD cards)
        val handler = NasHandler(this, cfg, storage)
        val srv = HttpServer(handler)
        val port = try {
            srv.start(cfg.port)
        } catch (e: Exception) {
            NasState.update { it.copy(running = false, error = "Could not open a network port: ${e.message}") }
            stopSelf()
            return
        }
        server = srv
        if (cfg.shareInternet) try { share = app.phonenas.server.InternetShare(srv.port + 1).also { it.start() } } catch (e: Exception) {
            NasState.log("Internet sharing couldn't start: ${e.message}")
        }
        announce(srv.port)
        cfg.wantRunning = true

        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneNAS:server").apply { setReferenceCounted(false) }
        @Suppress("DEPRECATION")
        wifiLock = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PhoneNAS:wifi").apply { setReferenceCounted(false) }
        acquireLocks()
        multicastLock = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
            .createMulticastLock("PhoneNAS:discovery").apply { setReferenceCounted(false); acquire() }
        main.postDelayed(presence, 25_000)
        sleeping = false
        NasActivity.touch()
        NasActivity.listener = onActivity
        scheduleSleepCheck()

        NasState.update {
            it.copy(running = true, port = port, lanIps = lanIps(), error = null, bytesIn = 0, bytesOut = 0)
        }
        NasState.log("NAS started on port $port · sharing ${storage.label}")

        if (cfg.relayEnabled) relay = RelayClient(cfg, handler).also { it.start() }
        if (cfg.storageMode == "all") app.phonenas.storage.Raid.start(this)
        if (cfg.hotspot && !cfg.bridge) startHotspot()
        if (cfg.bridge) bridgeWatch.run()

        (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager).registerDefaultNetworkCallback(netCallback)
        refreshNotification()
    }

    /** Bridge mode: notice when the user turns the phone's Mobile Hotspot on/off (apps can't switch it). */
    private val bridgeWatch = object : Runnable {
        override fun run() {
            if (destroyed || !cfg.bridge) return
            val ip = if (hotspot == null) tetherIp(this@NasService) else null
            val before = NasState.status.value.bridgeIp
            if (ip != before) {
                NasState.update { it.copy(bridgeIp = ip, lanIps = lanIps()) }
                NasState.log(if (ip != null) "Bridge: Mobile Hotspot is on ($ip) - serving on it too" else "Bridge: Mobile Hotspot is off")
                refreshNotification()
            }
            main.postDelayed(this, 5000)
        }
    }

    private fun onNetworkChanged() {
        main.postDelayed({
            NasState.update { it.copy(lanIps = lanIps()) }
            relay?.kick()
            refreshNotification()
            applyHotspotPause()
        }, 1500)
    }

    /** "Pause the hotspot while on Wi-Fi": stop it when this phone joins Wi-Fi, bring it back when it leaves. */
    private fun applyHotspotPause() {
        if (destroyed || !cfg.hotspot || cfg.bridge) return
        val onWifi = routerBand(this).isNotEmpty()
        val pause = cfg.hotspotOffOnWifi && onWifi
        val running = hotspot != null || p2pOn || p2pStarting
        if (pause && running) {
            NasState.log("On Wi-Fi - pausing the hotspot so Wi-Fi transfers get the full radio")
            stopP2p(); p2pStarting = false
            hotspot?.close(); hotspot = null
            NasState.update { it.copy(hotspotSsid = null, hotspotPass = null, hotspotIp = null, hotspotError = null, hotspotPaused = true) }
        } else if (!pause && NasState.status.value.hotspotPaused) {
            NasState.update { it.copy(hotspotPaused = false) }
            if (!running) { NasState.log("Hotspot back on"); p2pFailed = false; startHotspot() }
        } else if (pause) {
            NasState.update { it.copy(hotspotPaused = true) }
        }
    }

    private var hotspotRetries = 0
    private var try5GhzFailed = false
    private var lohsAttempt = 0
    @Volatile private var hotspotBand = "2.4 GHz"
    private var destroyed = false

    @SuppressLint("MissingPermission")
    // ---- 5 GHz offline hotspot through Wi-Fi Direct (Android 10-15) ----
    // Apps can't choose the band of Android's LocalOnlyHotspot before Android 16, and most phones start it on
    // 2.4 GHz (~6-7 MB/s). A Wi-Fi Direct group CAN be asked for 5 GHz; other phones join it like normal Wi-Fi.
    private var p2p: WifiP2pManager? = null
    private var p2pCh: WifiP2pManager.Channel? = null
    @Volatile private var p2pOn = false
    @Volatile private var p2pStarting = false
    private var p2pFailed = false

    @SuppressLint("MissingPermission")
    @androidx.annotation.RequiresApi(29)
    private fun startP2pHotspot(onFail: (String) -> Unit) {
        val m = getSystemService(WIFI_P2P_SERVICE) as? WifiP2pManager ?: return onFail("no Wi-Fi Direct")
        val ch = p2pCh ?: m.initialize(this, mainLooper) {
            // Wi-Fi Direct framework went away (Wi-Fi turned off...): start again when possible
            p2pCh = null
            if (p2pOn) { p2pOn = false; hotspotGone() }
        } ?: return onFail("Wi-Fi Direct unavailable")
        p2p = m; p2pCh = ch
        // Most phones have ONE Wi-Fi radio: if this phone is on the router's 5 GHz band, the hotspot must use the SAME
        // channel - on a different 5 GHz channel the radio keeps hopping between the two and both get ~4x slower
        // (measured on a TECNO: 1.4 MB/s vs 5.7 MB/s). DFS channels (52-144) can't host a hotspot: band only then.
        @Suppress("DEPRECATION")
        val staFreq = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).connectionInfo?.frequency ?: 0
        val sameChannelOk = staFreq in 5170..5250 || staFreq in 5735..5895
        fun conf(sameChannel: Boolean) = WifiP2pConfig.Builder()
            .setNetworkName(cfg.p2pName)
            .setPassphrase(cfg.p2pPass)
            .apply {
                val five = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).is5GHzBandSupported
                if (sameChannel) setGroupOperatingFrequency(staFreq)
                else setGroupOperatingBand(if (five) WifiP2pConfig.GROUP_OWNER_BAND_5GHZ else WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
            }
            .build()
        // "Busy" usually means Wi-Fi Direct is still switching on (Android only enables it once an app asks)
        // or the previous hotspot is still shutting down: wait and try again before giving up.
        fun create(attempt: Int, sameChannel: Boolean = sameChannelOk) {
            if (destroyed) return
            m.createGroup(ch, conf(sameChannel), object : WifiP2pManager.ActionListener {
                override fun onSuccess() { main.postDelayed({ readP2pGroup(0, onFail) }, 800) }
                override fun onFailure(reason: Int) {
                    if (sameChannel && reason == WifiP2pManager.ERROR) {
                        // this chip won't put the hotspot on the router's channel: let Android pick a 5 GHz channel
                        main.postDelayed({ create(attempt, false) }, 800)
                        return
                    }
                    if ((reason == WifiP2pManager.BUSY || reason == WifiP2pManager.ERROR) && attempt < 6) {
                        NasState.update { it.copy(hotspotError = null) }
                        main.postDelayed({ create(attempt + 1, sameChannel) }, 1500L + 1000L * attempt)
                        return
                    }
                    onFail(when (reason) { WifiP2pManager.P2P_UNSUPPORTED -> "not supported"; WifiP2pManager.BUSY -> "Wi-Fi busy"; else -> "error $reason" })
                }
            })
        }
        // Wait until Wi-Fi Direct is switched on (up to ~12 s), then clear any group left over from before.
        fun whenEnabled(waited: Int) {
            if (destroyed) return
            m.requestP2pState(ch) { state ->
                if (state != WifiP2pManager.WIFI_P2P_STATE_ENABLED && waited < 12) {
                    main.postDelayed({ whenEnabled(waited + 1) }, 1000)
                    return@requestP2pState
                }
                m.removeGroup(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { main.postDelayed({ create(0) }, 800) }
                    override fun onFailure(reason: Int) { main.postDelayed({ create(0) }, 300) }
                })
            }
        }
        whenEnabled(0)
    }

    @SuppressLint("MissingPermission")
    @androidx.annotation.RequiresApi(29)
    private fun readP2pGroup(attempt: Int, onFail: (String) -> Unit) {
        val m = p2p ?: return; val ch = p2pCh ?: return
        if (destroyed) return
        m.requestGroupInfo(ch) { g ->
            if (g == null || !g.isGroupOwner) {
                if (attempt < 10) main.postDelayed({ readP2pGroup(attempt + 1, onFail) }, 700) else onFail("group didn't start")
                return@requestGroupInfo
            }
            val f = g.frequency
            val band = when { f >= 5900 -> "6 GHz"; f >= 4900 -> "5 GHz"; f > 0 -> "2.4 GHz"; else -> "5 GHz" }
            m.requestConnectionInfo(ch) { info ->
                val ip = info?.groupOwnerAddress?.hostAddress ?: "192.168.49.1"
                p2pOn = true
                p2pStarting = false
                NasState.update { it.copy(fastError = null) }
                hotspotRetries = 0
                NasState.update {
                    it.copy(hotspotSsid = g.networkName, hotspotPass = g.passphrase, hotspotSec = 1, hotspotIp = ip,
                        hotspotBand = "$band · Wi-Fi Direct", hotspotError = null, lanIps = lanIps())
                }
                NasState.log("Offline hotspot on: ${g.networkName} ($band, Wi-Fi Direct" + (if (f > 0) " ch. ${chan(f)}" else "") + ")")
                refreshNotification()
                main.removeCallbacks(p2pWatch); main.postDelayed(p2pWatch, 20_000)
            }
        }
    }

    private fun chan(f: Int) = when { f in 2412..2484 -> (f - 2407) / 5; f in 5000..5900 -> (f - 5000) / 5; else -> f }

    /** Android can drop the Wi-Fi Direct group (Wi-Fi toggled, another app used Wi-Fi Direct): bring it back. */
    private val p2pWatch = object : Runnable {
        @SuppressLint("MissingPermission")
        override fun run() {
            if (destroyed || !p2pOn) return
            val m = p2p; val ch = p2pCh
            if (m == null || ch == null) { p2pOn = false; hotspotGone(); return }
            m.requestGroupInfo(ch) { g ->
                if (g == null) { p2pOn = false; hotspotGone() } else main.postDelayed(this, 20_000)
            }
        }
    }

    private fun hotspotGone() {
        NasState.update { it.copy(hotspotSsid = null, hotspotPass = null, hotspotIp = null) }
        onNetworkChanged()
        if (!destroyed && cfg.hotspot && !cfg.bridge) {
            NasState.log("Hotspot stopped - restarting")
            main.postDelayed({ startHotspot() }, 3000)
        }
    }

    private fun stopP2p() {
        main.removeCallbacks(p2pWatch)
        if (p2pOn) {
            p2pOn = false
            val m = p2p; val ch = p2pCh
            if (m != null && ch != null) try { m.removeGroup(ch, null) } catch (_: Exception) {}
        }
    }

    /** Stop whatever hotspot is running and start again with the current settings. */
    private fun restartHotspot() {
        stopP2p()
        p2pStarting = false
        hotspot?.close(); hotspot = null
        NasState.update { it.copy(hotspotSsid = null, hotspotPass = null, hotspotIp = null, hotspotError = null, fastError = null) }
        p2pFailed = false; try5GhzFailed = false; lohsAttempt = 0; hotspotRetries = 0
        if (cfg.hotspot && !cfg.bridge) main.postDelayed({ startHotspot() }, 5000)
    }

    private fun startHotspot() {
        if (destroyed || hotspot != null || p2pOn || p2pStarting) return
        if (cfg.hotspotOffOnWifi && routerBand(this).isNotEmpty()) {
            NasState.update { it.copy(hotspotPaused = true, hotspotSsid = null, hotspotError = null) }
            return
        }
        NasState.update { it.copy(hotspotPaused = false) }
        if (Build.VERSION.SDK_INT < 26) {
            // Android 7 has no app hotspot: devices connect through the house Wi-Fi or Bridge mode instead
            NasState.update { it.copy(hotspotError = "This phone's Android is too old for the NAS's own hotspot - use the house Wi-Fi or Bridge mode") }
            return
        }
        val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
        if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
            NasState.update { it.copy(hotspotError = "Permission needed for the offline hotspot") }
            return
        }
        val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        // Android 10-15: 5 GHz through Wi-Fi Direct; if the phone can't, the standard hotspot below (2.4 GHz).
        // Wi-Fi Direct only works with Wi-Fi switched on (it doesn't have to be connected to anything).
        // Wi-Fi Direct hotspot (all Android 10+): it takes our name & password (DIRECT-NS-<user>) and can run on 5 GHz.
        val needsWifi = Build.VERSION.SDK_INT >= 29 && cfg.fastHotspot && !wm.isWifiEnabled
        NasState.update { it.copy(fastNeedsWifi = needsWifi) }
        if (needsWifi) NasState.log("5 GHz hotspot needs Wi-Fi switched on - using 2.4 GHz for now")
        if (Build.VERSION.SDK_INT >= 29 && cfg.fastHotspot && !p2pFailed && !needsWifi) {
            NasState.update { it.copy(hotspotError = null) }
            p2pStarting = true
            startP2pHotspot { why ->
                p2pStarting = false
                p2pFailed = true
                // Let go of Wi-Fi Direct completely, or Android can't create the fallback hotspot on the same radio.
                try { p2p?.let { m -> p2pCh?.let { ch -> m.removeGroup(ch, null) } } } catch (_: Exception) {}
                try { p2pCh?.close() } catch (_: Exception) {}
                p2pCh = null
                val wifiOn = wm.isWifiEnabled
                NasState.update { it.copy(fastError = "Wi-Fi Direct: $why (Wi-Fi ${if (wifiOn) "on" else "off"}" +
                    (if (wifiOn && wm.connectionInfo?.networkId != -1) ", connected to a network" else "") + ")") }
                NasState.log("5 GHz Wi-Fi Direct hotspot not available ($why) - using the standard hotspot")
                main.postDelayed({ startHotspot() }, 2000)
            }
            return
        }
        val ipsBefore = lanIps().toSet()
        NasState.update { it.copy(hotspotError = null) }
        try {
            val cb = object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                    if (destroyed) { reservation.close(); return }
                    hotspot = reservation
                    hotspotRetries = 0
                    var sec = 1
                    val (ssid, pass) = if (Build.VERSION.SDK_INT >= 30) {
                        val c = reservation.softApConfiguration
                        sec = when (c.securityType) {
                            SoftApConfiguration.SECURITY_TYPE_OPEN -> 0
                            SoftApConfiguration.SECURITY_TYPE_WPA3_SAE -> 2
                            SoftApConfiguration.SECURITY_TYPE_WPA3_SAE_TRANSITION -> 3
                            else -> 1
                        }
                        (if (Build.VERSION.SDK_INT >= 33) c.wifiSsid?.toString()?.trim('"') else @Suppress("DEPRECATION") c.ssid) to c.passphrase
                    } else {
                        @Suppress("DEPRECATION")
                        val c = reservation.wifiConfiguration
                        @Suppress("DEPRECATION")
                        c?.SSID?.trim('"') to c?.preSharedKey?.trim('"')
                    }
                    NasState.update { it.copy(hotspotSsid = ssid, hotspotPass = pass, hotspotSec = sec, hotspotError = null, hotspotBand = hotspotBand) }
                    NasState.log("Offline hotspot on: $ssid")
                    // The AP interface takes a moment to get its address; find the IP that wasn't there before.
                    fun findIp(attempt: Int) {
                        main.postDelayed({
                            val ip = hotspotIp(ipsBefore)
                            if (ip == null && attempt < 10) { findIp(attempt + 1); return@postDelayed }
                            NasState.update { it.copy(hotspotIp = ip, lanIps = lanIps()) }
                            refreshNotification()
                        }, 700)
                    }
                    findIp(0)
                }

                override fun onStopped() {
                    hotspot = null
                    NasState.update { it.copy(hotspotSsid = null, hotspotPass = null, hotspotIp = null) }
                    onNetworkChanged()
                    // Android can shut the hotspot down (idle timeout, Wi-Fi toggles). Bring it back:
                    // the name/password will change, so the QR code on screen updates.
                    if (!destroyed && cfg.hotspot) {
                        NasState.log("Hotspot stopped by Android - restarting")
                        main.postDelayed({ startHotspot() }, 3000)
                    }
                }

                override fun onFailed(reason: Int) {
                    if (Build.VERSION.SDK_INT >= 36 && lohsAttempt < 3) {
                        lohsAttempt++
                        if (lohsAttempt == 2) NasState.log("This phone won't take a custom hotspot name - using Android's name")
                        main.postDelayed({ startHotspot() }, 500)
                        return
                    }
                    if (hotspotBand == "5 GHz" && !try5GhzFailed) {
                        try5GhzFailed = true
                        NasState.log("5 GHz hotspot not available - using 2.4 GHz")
                        main.postDelayed({ startHotspot() }, 500)
                        return
                    }
                    val msg = when (reason) {
                        ERROR_TETHERING_DISALLOWED -> "Hotspot not allowed on this device"
                        ERROR_INCOMPATIBLE_MODE -> "Turn off the phone's regular hotspot first"
                        ERROR_NO_CHANNEL -> "No Wi-Fi channel available"
                        ERROR_GENERIC -> "Android couldn't start the hotspot (turn Wi-Fi on, or this device may not support it)"
                        else -> "Hotspot failed ($reason)"
                    }
                    NasState.update { it.copy(hotspotError = msg) }
                    NasState.log("Hotspot: $msg")
                    if (!destroyed && cfg.hotspot && hotspotRetries++ < 5) {
                        main.postDelayed({ startHotspot() }, 5000L * hotspotRetries)
                    }
                }
            }
            // Android 16+ lets apps pick the band: 5 GHz is 4-6x faster than the 2.4 GHz default.
            if (Build.VERSION.SDK_INT >= 36 && lohsAttempt < 3) {
                // Android 16+: we can choose the band AND the name/password - same as the Wi-Fi Direct hotspot
                // (the NAS username & password, or DIRECT-NS-Admin), so devices always see the same network.
                // Tries: 0 = name + 5 GHz, 1 = name (any band), 2 = 5 GHz without our name, then Android's default.
                val want5 = wm.is5GHzBandSupported && lohsAttempt != 1
                val named = lohsAttempt <= 1
                hotspotBand = if (want5) "5 GHz" else "2.4 GHz"
                val b = SoftApConfiguration.Builder()
                if (want5) b.setChannels(android.util.SparseIntArray().apply { put(SoftApConfiguration.BAND_5GHZ, 0) }) // 0 = best channel
                if (named) try {
                    // public from Android 16 QPR (API 36.1): looked up at runtime so older 16 builds just skip it
                    b.javaClass.getMethod("setWifiSsid", android.net.wifi.WifiSsid::class.java)
                        .invoke(b, android.net.wifi.WifiSsid.fromBytes(cfg.p2pName.toByteArray()))
                    b.javaClass.getMethod("setPassphrase", String::class.java, Int::class.javaPrimitiveType)
                        .invoke(b, cfg.p2pPass, SoftApConfiguration.SECURITY_TYPE_WPA2_PSK)
                } catch (_: Exception) { lohsAttempt = 2 }
                wm.startLocalOnlyHotspotWithConfiguration(b.build(), { main.post(it) }, cb)
            } else {
                hotspotBand = "2.4 GHz"
                wm.startLocalOnlyHotspot(cb, main)
            }
        } catch (e: Exception) {
            NasState.update { it.copy(hotspotError = e.message ?: "Hotspot failed") }
        }
    }

    /** Retry the hotspot now (e.g. after the user turned off the regular hotspot). */
    private fun retryHotspot() {
        hotspotRetries = 0
        p2pFailed = false // "Try again" tries 5 GHz first again
        startHotspot()
    }

    /** Some phones stop the NAS when Phone NAS is swiped away from Recent apps: come straight back. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (cfg.wantRunning) try {
            val again = Intent(applicationContext, NasService::class.java)
            val pi = if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(applicationContext, 7, again, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                else PendingIntent.getService(applicationContext, 7, again, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            (getSystemService(ALARM_SERVICE) as android.app.AlarmManager)
                .set(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, android.os.SystemClock.elapsedRealtime() + 2000, pi)
        } catch (_: Exception) {}
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        destroyed = true
        NasActivity.listener = null
        main.removeCallbacksAndMessages(null)
        try { (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(netCallback) } catch (_: Exception) {}
        relay?.stop(); relay = null
        unannounce()
        app.phonenas.storage.Raid.stop()
        server?.stop(); server = null
        share?.stop(); share = null
        hotspot?.close(); hotspot = null
        stopP2p()
        try { unregisterReceiver(wifiStateReceiver) } catch (_: Exception) {}
        releaseLocks()
        try { multicastLock?.release() } catch (_: Exception) {}
        multicastLock = null
        NasState.update { it.copy(bridgeIp = null) }
        NasState.update { it.copy(sleeping = false, running = false, lanIps = emptyList(), hotspotSsid = null, hotspotPass = null, hotspotIp = null, clients = emptyMap()) }
        NasState.log("NAS stopped")
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "NAS server", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while this phone is serving files"
                setShowBadge(false)
            },
        )
    }

    private fun refreshNotification() {
        val s = NasState.status.value
        val text = buildString {
            s.lanIps.firstOrNull()?.let { append("http://$it:${s.port}") } ?: append("No local network")
            if (sleeping) append(" · sleeping")
            s.hotspotSsid?.let { append(" · hotspot ").append(it) }
            if (s.bridgeIp != null) append(" · bridge on")
            if (cfg.relayEnabled) append(" · internet ").append(s.relay.name.lowercase())
        }
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).putExtra("screen", "nas"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, NasService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_nas)
            .setContentTitle("${cfg.name} NAS is running")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val CHANNEL = "nas"
        private const val NOTIF_ID = 1
        const val ACTION_STOP = "app.phonenas.STOP"
        const val ACTION_RETRY_HOTSPOT = "app.phonenas.RETRY_HOTSPOT"
        const val NSD_TYPE = "_phonenas._tcp"
        const val ACTION_RESTART_HOTSPOT = "app.phonenas.RESTART_HOTSPOT"

        /** Stop and start the offline hotspot again (e.g. after switching 5 GHz mode). */
        /**
         * Ask this phone to join a Wi-Fi network. Android only lets apps SUGGEST networks: the first time, the
         * phone shows "Allow suggested Wi-Fi networks?" once; after that it connects by itself when in range.
         */
        @androidx.annotation.RequiresApi(29)
        private fun suggestions(ssid: String, pass: String) =
            if (pass.isEmpty()) listOf(android.net.wifi.WifiNetworkSuggestion.Builder().setSsid(ssid).build())
            else listOf(
                android.net.wifi.WifiNetworkSuggestion.Builder().setSsid(ssid).setWpa2Passphrase(pass).build(),
                android.net.wifi.WifiNetworkSuggestion.Builder().setSsid(ssid).setWpa3Passphrase(pass).build(),
            )

        /** Stop joining a house Wi-Fi this NAS was asked to join. */
        fun forgetWifi(ctx: Context, ssid: String) {
            val cfg = NasConfig(ctx)
            val saved = cfg.savedWifi
            val wm = ctx.applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            if (Build.VERSION.SDK_INT >= 29) try { wm.removeNetworkSuggestions(suggestions(ssid, saved[ssid] ?: "")) } catch (_: Exception) {}
            else app.phonenas.connect.LegacyWifi.forget(ctx, ssid)
            cfg.savedWifi = saved - ssid
            NasState.log("Forgot Wi-Fi \"$ssid\"")
        }

        fun joinWifi(ctx: Context, ssid: String, pass: String): String {
            val wm = ctx.applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            val cfg = NasConfig(ctx)
            if (Build.VERSION.SDK_INT < 29) {
                // Android 9 and older: the app can join the network itself
                val ok = app.phonenas.connect.LegacyWifi.join(ctx, ssid, pass)
                if (ok) cfg.savedWifi = cfg.savedWifi + (ssid to pass)
                NasState.log("Joining Wi-Fi \"$ssid\"")
                return if (ok) "Joining \"$ssid\" now." else "The phone refused the Wi-Fi - join it in Wi-Fi settings"
            }
            // replace an older password for the same network
            cfg.savedWifi[ssid]?.let { old -> try { wm.removeNetworkSuggestions(suggestions(ssid, old)) } catch (_: Exception) {} }
            val list = suggestions(ssid, pass)
            try { wm.removeNetworkSuggestions(list) } catch (_: Exception) {}
            val r = wm.addNetworkSuggestions(list)
            if (r == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) cfg.savedWifi = cfg.savedWifi + (ssid to pass)
            NasState.log("Asked this phone to join Wi-Fi \"$ssid\"")
            return when {
                r != WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS -> "The phone refused the Wi-Fi (error $r)"
                !wm.isWifiEnabled -> "Saved - but Wi-Fi is off on the NAS phone; turn it on and it joins \"$ssid\""
                else -> "Saved. The NAS phone joins \"$ssid\" when it's in range. The first time, tap Allow on the NAS phone's \"suggested Wi-Fi\" prompt."
            }
        }

        /** Networks the NAS phone can see (for choosing a home Wi-Fi remotely). */
        @SuppressLint("MissingPermission")
        fun wifiScan(ctx: Context): List<Pair<String, Int>> = try {
            val wm = ctx.applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wm.scanResults.mapNotNull { r ->
                val n = (if (Build.VERSION.SDK_INT >= 33) r.wifiSsid?.toString()?.trim('"') else r.SSID)?.takeIf { it.isNotBlank() && !it.startsWith("DIRECT-") }
                n?.let { it to r.frequency }
            }.distinctBy { it.first }
        } catch (_: Exception) { emptyList() }

        fun restartHotspot(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, NasService::class.java).setAction(ACTION_RESTART_HOTSPOT))
        }

        fun start(ctx: Context) {
            NasConfig(ctx).wantRunning = true
            ContextCompat.startForegroundService(ctx, Intent(ctx, NasService::class.java))
        }

        /**
         * Address on the phone's own hotspot, if one is up: a Wi-Fi-type interface with an address
         * that isn't the phone's Wi-Fi *client* connection (names differ by maker: ap0, swlan0, wlan1, even wlan0).
         */
        fun tetherIp(ctx: Context): String? {
            // Most reliable: the system's sticky tethering broadcast lists the interfaces running a hotspot.
            try {
                val i = ctx.registerReceiver(null, android.content.IntentFilter("android.net.conn.TETHER_STATE_CHANGED"))
                // Only Wi-Fi hotspots - not USB (rndis/ncm), Bluetooth tethering or our own Wi-Fi Direct group.
                val active = i?.getStringArrayListExtra("tetherArray").orEmpty().filter { n ->
                    val l = n.lowercase()
                    !l.startsWith("rndis") && !l.startsWith("usb") && !l.startsWith("ncm") && !l.startsWith("bt") && !l.startsWith("p2p")
                }
                val ip = NetworkInterface.getNetworkInterfaces().toList()
                    .filter { it.isUp && it.name in active }
                    .flatMap { it.inetAddresses.toList() }
                    .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
                if (ip != null) return ip
                // Newer Android sends this broadcast without the list of hotspot interfaces - don't trust an
                // empty list, look at the interfaces themselves instead.
            } catch (_: Exception) {}
            return tetherIpByName(ctx)
        }

        private fun tetherIpByName(ctx: Context): String? = try {
            val cm = ctx.getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            @Suppress("DEPRECATION")
            val clientIfaces = cm.allNetworks.mapNotNull { n ->
                val caps = cm.getNetworkCapabilities(n)
                if (caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true) cm.getLinkProperties(n)?.interfaceName else null
            }.toSet()
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { ni ->
                    val n = ni.name.lowercase()
                    ni.isUp && n !in clientIfaces &&
                        !n.startsWith("p2p") && // our own Wi-Fi Direct hotspot isn't the Mobile Hotspot
                        (n.startsWith("ap") || n.startsWith("swlan") || n.contains("softap") || n.startsWith("wlan") || n.startsWith("wigig"))
                }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        } catch (_: Exception) { null }

        /**
         * Can this phone run its Mobile Hotspot while staying on Wi-Fi (needed for the extender)? Android 7-10 phones
         * turn Wi-Fi off when the hotspot starts.
         */
        fun canExtend(ctx: Context): Boolean =
            Build.VERSION.SDK_INT >= 30 && try { (ctx.applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).isStaApConcurrencySupported } catch (_: Exception) { false }

        /**
         * A VPN app (Surfshark, NordVPN...) is running on this phone. The NAS's internet relay then goes out through it,
         * so devices that use the relay get the VPN too (the Mobile Hotspot itself bypasses VPNs - an Android rule).
         */
        fun vpnActive(ctx: Context): Boolean = try {
            val cm = ctx.getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            @Suppress("DEPRECATION")
            cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true }
        } catch (_: Exception) { false }

        /** Name of the house Wi-Fi this phone is on (null if unknown - Android hides it without Location). */
        fun homeSsid(ctx: Context): String? = try {
            @Suppress("DEPRECATION")
            (ctx.applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).connectionInfo?.ssid?.trim('"')
                ?.takeIf { it.isNotBlank() && it != "<unknown ssid>" && routerBand(ctx).isNotEmpty() }
        } catch (_: Exception) { null }

        /** Open the phone's Mobile Hotspot settings (Samsung first, then stock Android). */
        /** Band of this phone's own Wi-Fi link to the router ("" when not on Wi-Fi). */
        fun routerBand(ctx: Context): String = try {
            @Suppress("DEPRECATION")
            val f = (ctx.applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).connectionInfo?.frequency ?: 0
            when { f >= 5900 -> "6 GHz"; f >= 4900 -> "5 GHz"; f > 0 -> "2.4 GHz"; else -> "" }
        } catch (_: Exception) { "" }

        /** Android won't pause or restrict this app to save battery (needed to keep serving with the screen locked). */
        fun batteryUnrestricted(ctx: Context): Boolean =
            (ctx.getSystemService(POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)

        /** Android's one-tap "Let Phone NAS always run in the background?" prompt. */
        @SuppressLint("BatteryLife")
        fun askBatteryUnrestricted(ctx: Context) {
            try {
                ctx.startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
                try { ctx.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
            }
        }

        /** What to switch on in this maker's extra "background apps" screen (null on stock Android). */
        fun makerBackgroundHint(): String? = when (Build.MANUFACTURER.lowercase()) {
            "tecno", "infinix", "itel" -> "Phone Master → Auto-start (or App launch): allow Phone NAS, and turn off \"Close apps when the screen is locked\"."
            "oppo", "realme", "oneplus" -> "Auto-launch: allow Phone NAS. Also Battery → Phone NAS → Allow background activity."
            "xiaomi", "redmi", "poco" -> "Autostart: allow Phone NAS. Battery saver → Phone NAS → No restrictions."
            "samsung" -> "Battery → Background usage limits → Never sleeping apps: add Phone NAS."
            "vivo", "iqoo" -> "Background power consumption: allow high background power use for Phone NAS."
            "huawei", "honor" -> "App launch → Phone NAS → Manage manually: allow all three."
            else -> null
        }

        /** Open the maker's background/auto-start screen, falling back to this app's settings page. */
        fun openMakerBackgroundSettings(ctx: Context) {
            fun cn(pkg: String, cls: String) = Intent().setComponent(android.content.ComponentName(pkg, cls))
            val tries = when (Build.MANUFACTURER.lowercase()) {
                "tecno", "infinix", "itel" -> listOf(
                    cn("com.transsion.phonemaster", "com.cyin.himgr.autostart.AutoStartActivity"),
                    ctx.packageManager.getLaunchIntentForPackage("com.transsion.phonemaster"),
                )
                "oppo", "realme", "oneplus" -> listOf(
                    cn("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                    cn("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
                    cn("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
                )
                "xiaomi", "redmi", "poco" -> listOf(cn("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"))
                "samsung" -> listOf(cn("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"))
                "vivo", "iqoo" -> listOf(cn("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"))
                "huawei", "honor" -> listOf(cn("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"))
                else -> emptyList()
            }.filterNotNull() + Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:${ctx.packageName}"))
            for (i in tries) {
                try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return } catch (_: Exception) {}
            }
        }

        fun openHotspotSettings(ctx: Context) {
            val tries = listOf(
                Intent("com.samsung.settings.WIFI_AP_SETTINGS"),
                Intent("com.android.settings.WIFI_TETHER_SETTINGS"),
                Intent("android.settings.WIFI_AP_SETTINGS"),
                Intent("android.settings.TETHER_SETTINGS"),
                Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS),
            )
            for (i in tries) {
                try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return } catch (_: Exception) {}
            }
        }

        fun retryHotspot(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, NasService::class.java).setAction(ACTION_RETRY_HOTSPOT))
        }

        /** IP of the phone's own hotspot interface: a new address since it started, or an AP-style interface. */
        fun hotspotIp(before: Set<String>): String? {
            try {
                val cands = ArrayList<Pair<String, String>>()
                for (ni in NetworkInterface.getNetworkInterfaces()) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (a in ni.inetAddresses) if (a is Inet4Address && a.isSiteLocalAddress) cands.add(ni.name.lowercase() to a.hostAddress!!)
                }
                cands.firstOrNull { it.second !in before && it.first != "wlan0" }?.let { return it.second }
                cands.firstOrNull { it.first.startsWith("ap") || it.first.contains("swlan") || it.first.contains("softap") }?.let { return it.second }
                return cands.firstOrNull { it.second !in before }?.second
            } catch (_: Exception) {
                return null
            }
        }

        fun stop(ctx: Context) {
            NasConfig(ctx).wantRunning = false
            ctx.stopService(Intent(ctx, NasService::class.java))
        }

        /** Site-local IPv4 addresses of this phone (Wi-Fi, hotspot, USB/Ethernet). */
        fun lanIps(): List<String> {
            val out = ArrayList<Pair<Int, String>>()
            try {
                for (ni in NetworkInterface.getNetworkInterfaces()) {
                    if (!ni.isUp || ni.isLoopback) continue
                    val n = ni.name.lowercase()
                    if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("dummy") || n.startsWith("tun")) continue
                    // USB / Bluetooth tethering: only the one PC or device on that cable can use these.
                    if (n.startsWith("rndis") || n.startsWith("usb") || n.startsWith("ncm") || n.startsWith("bt-pan")) continue
                    for (a in ni.inetAddresses) {
                        if (a is Inet4Address && a.isSiteLocalAddress) {
                            val rank = when {
                                n.startsWith("wlan0") -> 0
                                n.startsWith("wlan") || n.startsWith("swlan") || n.startsWith("ap") -> 1
                                else -> 2
                            }
                            out.add(rank to a.hostAddress!!)
                        }
                    }
                }
            } catch (_: Exception) {
            }
            return out.sortedBy { it.first }.map { it.second }.distinct()
        }
    }
}
