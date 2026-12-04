package app.phonenas.bench

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.storage.StorageManager
import app.phonenas.NasConfig
import app.phonenas.NasService
import app.phonenas.server.NasHandler.Companion.human
import app.phonenas.storage.NasStorage
import app.phonenas.storage.StorageFactory
import app.phonenas.storage.VolumesStorage
import app.phonenas.storage.Drives
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlin.concurrent.thread
import kotlin.math.roundToInt

data class Spec(val label: String, val value: String)
data class SpecGroup(val title: String, val items: List<Spec>)

/** Live numbers the checklist and score need (the SpecGroups are for display). */
data class Vitals(
    val ramBytes: Long,
    val cores: Int,
    val onWifi: Boolean,
    val wifiGhz: Double,
    val linkMbps: Int,
    val rssi: Int,
    val ethernet: Boolean,
    val charging: Boolean,
    val batteryPct: Int,
    val batteryTempC: Double,
    val unrestricted: Boolean,
    val sharedFree: Long,
    val sharedTotal: Long,
    val removable: List<String>,
    val staApConcurrency: Boolean?,
)

data class DriveBench(val name: String, val writeMBs: Double, val readMBs: Double, val smallPerSec: Double)

data class BenchResult(
    val time: Long,
    val writeMBs: Double,
    val readMBs: Double,
    val readCached: Boolean,
    val smallFilesPerSec: Double,
    val cpuSingleMBs: Double,
    val cpuMultiMBs: Double,
    val netEstMBs: Double,
    val score: Int,
    val parts: Map<String, Int>,
    val drives: List<DriveBench> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("time", time); put("write", writeMBs); put("read", readMBs); put("readCached", readCached)
        put("small", smallFilesPerSec); put("cpu1", cpuSingleMBs); put("cpuN", cpuMultiMBs); put("net", netEstMBs)
        put("score", score); put("parts", JSONObject(parts as Map<*, *>))
        put("drives", JSONArray(drives.map { JSONObject().put("n", it.name).put("w", it.writeMBs).put("r", it.readMBs).put("s", it.smallPerSec) }))
    }

    val verdict: String
        get() = when {
            score >= 80 -> "Excellent NAS"
            score >= 60 -> "Good NAS"
            score >= 40 -> "Fair NAS"
            else -> "Basic NAS"
        }

    /** Effective transfer speed over the network = the slower of disk and Wi-Fi. */
    val effectiveMBs: Double get() = minOf(minOf(writeMBs, readMBs), if (netEstMBs > 0) netEstMBs else Double.MAX_VALUE)

    val bestFor: List<String>
        get() {
            val out = ArrayList<String>()
            val eff = effectiveMBs
            out.add("Documents")
            if (smallFilesPerSec >= 20 && writeMBs >= 10) out.add("Photo backup")
            if (eff >= 3) out.add("HD streaming")
            if (eff >= 8 && readMBs >= 20) out.add("4K streaming")
            if (eff >= 20) out.add("Large file transfers")
            return out
        }

    companion object {
        fun fromJson(o: JSONObject): BenchResult? = try {
            val p = o.optJSONObject("parts") ?: JSONObject()
            BenchResult(
                o.getLong("time"), o.getDouble("write"), o.getDouble("read"), o.optBoolean("readCached"),
                o.getDouble("small"), o.getDouble("cpu1"), o.getDouble("cpuN"), o.optDouble("net", 0.0),
                o.getInt("score"), p.keys().asSequence().associateWith { p.getInt(it) },
                o.optJSONArray("drives")?.let { a ->
                    (0 until a.length()).map { i -> a.getJSONObject(i).let { DriveBench(it.getString("n"), it.getDouble("w"), it.getDouble("r"), it.getDouble("s")) } }
                } ?: emptyList(),
            )
        } catch (_: Exception) {
            null
        }
    }
}

data class BenchState(
    val running: Boolean = false,
    val step: String = "",
    val progress: Float = 0f,
    val result: BenchResult? = null,
    val error: String? = null,
)

/** Collects device specs and runs the NAS benchmark (once per request, in the background). */
object NasBench {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(BenchState())
    val state: StateFlow<BenchState> = _state.asStateFlow()
    private var loaded = false

    fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        val s = ctx.getSharedPreferences("nas", Context.MODE_PRIVATE).getString("bench", null) ?: return
        BenchResult.fromJson(JSONObject(s))?.let { r -> _state.value = _state.value.copy(result = r) }
    }

    fun clear(ctx: Context) {
        ctx.getSharedPreferences("nas", Context.MODE_PRIVATE).edit().remove("bench").apply()
        _state.value = BenchState()
    }

    fun start(ctx: Context) {
        if (_state.value.running) return
        val app = ctx.applicationContext
        val storage = StorageFactory.build(app) ?: run {
            _state.value = _state.value.copy(error = "Choose what to share first (full access or a folder)")
            return
        }
        _state.value = _state.value.copy(running = true, step = "Starting…", progress = 0f, error = null)
        scope.launch {
            try {
                val r = run(app, storage) { step, p ->
                    _state.value = _state.value.copy(step = step, progress = p)
                }
                app.getSharedPreferences("nas", Context.MODE_PRIVATE).edit().putString("bench", r.toJson().toString()).apply()
                _state.value = BenchState(result = r)
            } catch (e: Exception) {
                _state.value = _state.value.copy(running = false, error = "Benchmark failed: ${e.message}")
            }
        }
    }

    // ------------------------------------------------------------------ benchmark

    private const val BENCH_DIR = ".phonenas-benchmark"
    private const val SEQ_BYTES = 128L * 1024 * 1024
    private const val SMALL_FILES = 60

    private fun run(ctx: Context, st: NasStorage, progress: (String, Float) -> Unit): BenchResult {
        // Every shared drive gets its own storage test ("/" when a single folder is shared).
        val targets: List<Pair<String, String>> =
            if (st is VolumesStorage) st.topNames().map { it to "/$it" } else listOf(st.label.substringAfterLast('/') to "/")
        if (targets.isEmpty()) throw IllegalStateException("No drives to test")
        val results = ArrayList<DriveBench>()
        val span = 0.8f / targets.size
        targets.forEachIndexed { idx, (name, base) ->
            val p0 = 0.02f + idx * span
            results.add(benchDrive(st, name, base) { step, f -> progress(if (targets.size > 1) "$name: $step" else step, p0 + f * span) })
        }
        // Score the main drive: the biggest one (where files will mostly live).
        val main = if (st is VolumesStorage) {
            val big = st.topNames().maxByOrNull { st.spaceFor("/$it").second }
            results.firstOrNull { it.name == big } ?: results.first()
        } else results.first()

        progress("Testing CPU…", 0.85f)
        val cpu1 = hashMBs(1)
        progress("Testing CPU (all cores)…", 0.92f)
        val cpuN = hashMBs(Runtime.getRuntime().availableProcessors())

        val v = vitals(ctx, st)
        val net = netEstimate(v)
        val parts = linkedMapOf(
            "Storage write" to part(main.writeMBs, 40.0, 25),
            "Storage read" to part(main.readMBs, 60.0, 15),
            "Small files" to part(main.smallPerSec, 50.0, 15),
            "Network" to part(net, 30.0, 25),
            "CPU" to part(cpuN, 800.0, 10),
            "Memory" to part(v.ramBytes / 1e9, 4.0, 5),
            "Power" to (if (v.charging) 3 else 0) + (if (v.batteryTempC in 0.0..40.0) 2 else 0),
        )
        return BenchResult(
            System.currentTimeMillis(), main.writeMBs, main.readMBs, lastReadCached, main.smallPerSec, cpu1, cpuN, net,
            parts.values.sum().coerceIn(0, 100), parts, results,
        )
    }

    @Volatile private var lastReadCached = false

    private fun benchDrive(st: NasStorage, name: String, base: String, progress: (String, Float) -> Unit): DriveBench {
        val b = if (base == "/") "" else base
        val dir = "$b/$BENCH_DIR"
        try { st.delete(dir) } catch (_: Exception) {}
        st.mkdir(dir)
        try {
            // 1. Sequential write (flushed to disk, so the number is honest)
            val buf = ByteArray(1024 * 1024).also { java.util.Random(7).nextBytes(it) }
            val t0 = System.nanoTime()
            val (_, os) = st.openWrite("$dir/seq.bin", true)
            var written = 0L
            os.use { o ->
                while (written < SEQ_BYTES) {
                    o.write(buf); written += buf.size
                    progress("Testing write speed…", 0.35f * written / SEQ_BYTES)
                }
                o.flush()
                (o as? FileOutputStream)?.fd?.sync()
            }
            val writeMBs = mb(written, System.nanoTime() - t0)

            // 2. Sequential read. A file we just wrote is in RAM cache, so prefer an older big file.
            val old = findOldLargeFile(st, base, 0)
            lastReadCached = old == null
            val t1 = System.nanoTime()
            var read = 0L
            st.openInputStream(old ?: "$dir/seq.bin").use { i ->
                val rb = ByteArray(1024 * 1024)
                while (read < SEQ_BYTES) {
                    val n = i.read(rb); if (n < 0) break; read += n
                    progress("Testing read speed…", 0.35f + 0.3f * read / SEQ_BYTES)
                }
            }
            val readMBs = mb(read, System.nanoTime() - t1)

            // 3. Many small files (what photo backups look like)
            val small = ByteArray(8 * 1024).also { java.util.Random(3).nextBytes(it) }
            val t2 = System.nanoTime()
            for (k in 0 until SMALL_FILES) {
                st.openWrite("$dir/s$k.jpg", true).second.use { it.write(small) }
                progress("Testing small files (photo backup)…", 0.65f + 0.3f * k / SMALL_FILES)
            }
            val smallPerSec = SMALL_FILES / ((System.nanoTime() - t2) / 1e9)
            return DriveBench(name, writeMBs, readMBs, smallPerSec)
        } finally {
            progress("Cleaning up…", 0.98f)
            try { st.delete(dir) } catch (_: Exception) {}
        }
    }

    private fun part(v: Double, full: Double, weight: Int) = (weight * (v / full).coerceIn(0.0, 1.0)).roundToInt()

    private fun mb(bytes: Long, ns: Long) = bytes / 1048576.0 / (ns / 1e9)

    private fun findOldLargeFile(st: NasStorage, path: String, depth: Int): String? {
        if (depth > 2) return null
        val cutoff = System.currentTimeMillis() - 3600_000
        val items = try { st.list(path) } catch (_: Exception) { return null }
        items.firstOrNull { !it.isDir && it.size >= 64L * 1024 * 1024 && it.mtime in 1 until cutoff }?.let {
            return (if (path == "/") "" else path) + "/" + it.name
        }
        for (d in items.filter { it.isDir && !it.name.startsWith(".") }.take(8)) {
            findOldLargeFile(st, (if (path == "/") "" else path) + "/" + d.name, depth + 1)?.let { return it }
        }
        return null
    }

    private fun hashMBs(threads: Int): Double {
        val data = ByteArray(4 * 1024 * 1024).also { java.util.Random(1).nextBytes(it) }
        val rounds = 8
        val t0 = System.nanoTime()
        val ts = (0 until threads).map {
            thread {
                val md = MessageDigest.getInstance("SHA-256")
                repeat(rounds) { md.update(data) }
                md.digest()
            }
        }
        ts.forEach { it.join() }
        return mb(data.size.toLong() * rounds * threads, System.nanoTime() - t0)
    }

    /** Real-world Wi-Fi throughput is roughly half the link rate. */
    fun netEstimate(v: Vitals): Double = when {
        v.ethernet -> 80.0
        v.onWifi && v.linkMbps > 0 -> v.linkMbps * 0.5 / 8
        else -> 0.0
    }

    // ------------------------------------------------------------------ specs

    fun vitals(ctx: Context, st: NasStorage?): Vitals {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val bat = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bat?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val plugged = (bat?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val temp = (bat?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION") val wi = wm.connectionInfo
        val onWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true && wi != null && wi.networkId != -1 || (wi?.linkSpeed ?: -1) > 0
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val (free, total) = try { st?.space() ?: (0L to 0L) } catch (_: Exception) { 0L to 0L }
        val sm = ctx.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        val removable = sm.storageVolumes.filter { it.isRemovable && it.state == Environment.MEDIA_MOUNTED }
            .map { it.getDescription(ctx) }
        return Vitals(
            ramBytes = mi.totalMem,
            cores = Runtime.getRuntime().availableProcessors(),
            onWifi = onWifi,
            wifiGhz = if (onWifi) (wi?.frequency ?: 0) / 1000.0 else 0.0,
            linkMbps = if (onWifi) wi?.linkSpeed ?: 0 else 0,
            rssi = wi?.rssi ?: -127,
            ethernet = caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true,
            charging = plugged,
            batteryPct = if (level >= 0) level * 100 / scale else -1,
            batteryTempC = temp,
            unrestricted = pm.isIgnoringBatteryOptimizations(ctx.packageName),
            sharedFree = free,
            sharedTotal = total,
            removable = removable,
            staApConcurrency = if (Build.VERSION.SDK_INT >= 30) wm.isStaApConcurrencySupported else null,
        )
    }

    private fun readSys(path: String): String? = try { File(path).readText().trim() } catch (_: Exception) { null }

    fun specs(ctx: Context, st: NasStorage?): List<SpecGroup> {
        val v = vitals(ctx, st)
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION") val wi = wm.connectionInfo
        val maxFreq = (0 until v.cores).mapNotNull { readSys("/sys/devices/system/cpu/cpu$it/cpufreq/cpuinfo_max_freq")?.toLongOrNull() }.maxOrNull()
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val internal = StatFs(Environment.getDataDirectory().path)
        val bat = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val health = when (bat?.getIntExtra(BatteryManager.EXTRA_HEALTH, 0)) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "Good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Overheating"
            BatteryManager.BATTERY_HEALTH_DEAD -> "Dead"
            BatteryManager.BATTERY_HEALTH_COLD -> "Cold"
            else -> "Unknown"
        }
        val plugType = when (bat?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)) {
            BatteryManager.BATTERY_PLUGGED_AC -> "Charger"
            BatteryManager.BATTERY_PLUGGED_USB -> "USB"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Wireless"
            else -> "Not charging"
        }
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermal = if (Build.VERSION.SDK_INT < 29) "Unknown" else when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "Normal"
            PowerManager.THERMAL_STATUS_LIGHT -> "Warm"
            PowerManager.THERMAL_STATUS_MODERATE -> "Hot (throttling)"
            else -> "Very hot"
        }
        val wifiStd = if (Build.VERSION.SDK_INT >= 30 && v.onWifi) when (wi.wifiStandard) {
            4 -> "Wi-Fi 4 (n)"; 5 -> "Wi-Fi 5 (ac)"; 6 -> if (v.wifiGhz > 5.9) "Wi-Fi 6E (ax)" else "Wi-Fi 6 (ax)"; 8 -> "Wi-Fi 7 (be)"
            else -> "Legacy"
        } else null
        val bands = buildList {
            add("2.4 GHz")
            if (wm.is5GHzBandSupported) add("5 GHz")
            if (Build.VERSION.SDK_INT >= 30 && wm.is6GHzBandSupported) add("6 GHz")
        }.joinToString(" / ")

        val out = ArrayList<SpecGroup>()
        out.add(SpecGroup("Device", listOfNotNull(
            Spec("Model", "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"),
            Spec("Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"),
            Spec("Security patch", Build.VERSION.SECURITY_PATCH),
            if (Build.VERSION.SDK_INT >= 31) Spec("Chip", "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}") else null,
            Spec("CPU", "${v.cores} cores" + (maxFreq?.let { " · up to %.2f GHz".format(it / 1e6) } ?: "")),
            Spec("Architecture", Build.SUPPORTED_ABIS.firstOrNull() ?: "?"),
        )))
        out.add(SpecGroup("Maximum potential (now → supported)", potential(ctx, v)))
        out.add(SpecGroup("Memory & storage", listOfNotNull(
            Spec("RAM", "${human(mi.totalMem)} (${human(mi.availMem)} free)"),
            if (st != null) Spec(if (st is VolumesStorage) "Shared drives" else "Shared folder", st.label) else null,
            if (v.sharedTotal > 0) Spec("NAS capacity", "${human(v.sharedFree)} free of ${human(v.sharedTotal)}") else null,
            Spec("Internal storage", "${human(internal.availableBytes)} free of ${human(internal.totalBytes)}"),
            Spec("SD card / USB drive", v.removable.joinToString().ifEmpty { "None connected" }),
            Spec("File access", if (StorageFactory.hasAllFilesAccess()) "Full access (all drives)" else "Single folder"),
        )))
        if (st is VolumesStorage) {
            out.add(SpecGroup("Drives", st.drives().map { d ->
                Spec(d.name, "${human(d.free)} free of ${human(d.total)}" + when (d.kind) { "usb" -> " · USB"; "sd" -> " · microSD"; else -> "" })
            }))
        }
        out.add(SpecGroup("External storage (safe limits)", storageLimits(ctx)))
        out.add(SpecGroup("Network", listOfNotNull(
            Spec("Connection", when { v.ethernet -> "Ethernet (USB adapter)"; v.onWifi -> "Wi-Fi"; else -> "No Wi-Fi" }),
            if (v.onWifi) Spec("Wi-Fi band", "%.1f GHz".format(v.wifiGhz)) else null,
            wifiStd?.let { Spec("Wi-Fi standard", it) },
            if (v.onWifi) Spec("Link speed", "${v.linkMbps} Mbps") else null,
            if (v.onWifi) Spec("Signal", "${v.rssi} dBm (${signalWord(v.rssi)})") else null,
            if (Build.VERSION.SDK_INT >= 30 && v.onWifi && wi.maxSupportedRxLinkSpeedMbps > 0)
                Spec("Max link supported", "${wi.maxSupportedRxLinkSpeedMbps} Mbps") else null,
            Spec("Bands supported", bands),
            v.staApConcurrency?.let { Spec("Hotspot while on Wi-Fi", if (it) "Yes" else "No (Wi-Fi drops when hotspot is on)") },
            Spec("IP address", NasService.lanIps().joinToString().ifEmpty { "-" }),
        )))
        out.add(SpecGroup("Power & temperature", listOf(
            Spec("Battery", "${v.batteryPct}% · $plugType"),
            Spec("Battery health", health),
            Spec("Battery temperature", "%.1f °C".format(v.batteryTempC)),
            Spec("Thermal state", thermal),
            Spec("Background limits", if (v.unrestricted) "Unrestricted" else "Optimized (may pause the NAS)"),
        )))
        return out
    }

    private fun mbs(v: Double) = if (v < 10) "%.1f MB/s".format(v) else "%.0f MB/s".format(v)

    /**
     * Does this phone have a microSD slot? Android has no API for an EMPTY slot, but the phone's storage table
     * (fstab, readable by apps) lists every slot vold manages: "voldmanaged=sdcard..." on an SD controller.
     * When the table points at a controller we can look for, a missing controller means the slot isn't fitted.
     * true = yes, false = no slot, null = couldn't tell.
     */
    fun sdSlot(ctx: Context, cardInserted: Boolean): Boolean? {
        if (cardInserted) return true
        val lines = ArrayList<String>()
        for (dir in listOf("/vendor/etc", "/odm/etc", "/system/etc", "/")) {
            val files = try { File(dir).listFiles { f -> f.name.startsWith("fstab.") } } catch (_: Exception) { null } ?: continue
            for (f in files) try { f.readLines().filterTo(lines) { !it.trimStart().startsWith("#") && it.contains("voldmanaged=") } } catch (_: Exception) {}
        }
        if (lines.isEmpty()) return null
        val sdLines = lines.filter { l ->
            val src = l.trim().split(Regex("\\s+")).firstOrNull().orEmpty().lowercase()
            val low = l.lowercase()
            !src.contains("usb") && (low.contains("voldmanaged=sdcard") || low.contains("voldmanaged=extsd") || low.contains("voldmanaged=sd:") ||
                src.contains("mmc") || src.contains("sdhci") || src.contains("sdcard"))
        }
        if (sdLines.isEmpty()) return false // the phone only manages USB drives: no slot
        // Is that SD controller actually in this phone? Brands list an SD slot in the table even on models
        // without one (e.g. Galaxy S24 Ultra lists 8804000.sdhci). Apps can't list /sys, but can check if a
        // controller exists: /sys/devices/platform/11240000.mmc (TECNO: yes) vs .../soc/8804000.sdhci (S24 Ultra: no).
        var checked = 0
        for (l in sdLines) {
            val src = l.trim().split(Regex("\\s+")).first()
            if (!src.startsWith("/devices/")) continue
            val parts = src.split('/').filter { it.isNotEmpty() }
            val fixed = parts.takeWhile { !it.contains('*') }
            val ctrl = if (fixed.size < parts.size && parts[fixed.size].endsWith("*") && !parts[fixed.size].startsWith("*"))
                fixed + parts[fixed.size].trimEnd('*') else fixed   // "11240000.mmc*" -> "11240000.mmc"
            if (ctrl.size < 3) continue // too generic to tell ("/devices/*/block/...")
            checked++
            if (File("/sys/" + ctrl.joinToString("/")).exists()) return true
        }
        return if (checked > 0) false else true
    }

    /** Card/drive sizes as sold ("512 GB") - the usable size Android shows is always a bit lower. */
    private fun soldSize(bytes: Long): String {
        val gb = bytes / 1e9
        if (gb < 12) return if (gb < 1) "%.0f MB".format(bytes / 1e6) else "%.0f GB".format(gb)
        val std = listOf(16, 32, 64, 128, 256, 512, 1000, 1024, 2000, 4000, 5000, 8000, 10000, 12000, 16000, 20000, 24000)
        val n = std.firstOrNull { it >= gb * 0.97 } ?: gb.roundToInt()
        return if (n >= 1000) (if (n % 1000 == 0) "${n / 1000} TB" else "%.1f TB".format(n / 1000.0)) else "$n GB"
    }

    /**
     * "Current → maximum" for everything that limits the NAS: SD card, USB drives, Wi-Fi, USB port.
     * SD slots follow the SDXC standard (2 TB max; phones don't support SDUC). USB drives have no Android size
     * limit - power, format and the phone's class set the safe maximum (see [storageLimits]).
     */
    private fun potential(ctx: Context, v: Vitals): List<Spec> {
        val out = ArrayList<Spec>()
        val drives = try { Drives.list(ctx) } catch (_: Exception) { emptyList() }
        load(ctx)
        val bench = state.value.result
        val usbHost = ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_USB_HOST)
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val ram = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.totalMem / 1e9
        val (usb3, _) = usbSpeed(ctx)
        val (hubDrives, perDriveTb) = when {
            ram >= 7.5 && Runtime.getRuntime().availableProcessors() >= 8 && usb3 == true -> 4 to 8
            ram >= 3.5 -> 2 to 4
            else -> 1 to 2
        }

        // microSD: does this phone even have a slot, and how big a card can it take?
        val sd = drives.filter { it.kind == "sd" }
        val slot = sdSlot(ctx, sd.isNotEmpty())
        when {
            sd.isNotEmpty() -> for (d in sd) {
                val sold = soldSize(d.total)
                val cls = when { d.total <= 2.2e9 -> "SD"; d.total <= 34e9 -> "SDHC"; else -> "SDXC" }
                val times = (2e12 / d.total).let { when { it > 64 -> " - you could use a much bigger card"; it >= 1.9 -> " - you could use a card %.0f× bigger".format(it); else -> " - you're already at the maximum" } }
                val speed = bench?.drives?.firstOrNull { it.name == d.name }?.let { b -> " · reads %.0f MB/s (UHS-I cards max ~90-100)".format(b.readMBs) } ?: ""
                out.add(Spec("microSD card",
                    "$sold $cls card inserted → this phone supports up to 2 TB" +
                        (if (cls == "SDXC") "" else " (likely - every phone from the last ~8 years takes SDXC)") + times + speed))
            }
            slot == true -> out.add(Spec("microSD card", "Empty slot → this phone takes cards up to 2 TB (SDXC). 1 TB is the largest card sold today."))
            slot == false -> out.add(Spec("microSD card", "This phone has no microSD slot - add storage with USB drives instead"))
            else -> out.add(Spec("microSD card", "Couldn't tell if this phone has a microSD slot - check the SIM tray. If it has one, it takes cards up to 2 TB."))
        }

        // USB drives
        val usb = drives.filter { it.kind == "usb" }
        if (!usbHost) out.add(Spec("USB drives", "Not supported by this phone"))
        else {
            for (d in usb) {
                val speed = bench?.drives?.firstOrNull { it.name == d.name }?.let { b -> " · measured %.0f MB/s".format(maxOf(b.readMBs, b.writeMBs)) } ?: ""
                out.add(Spec(d.name, "${soldSize(d.total)} now → supported up to $perDriveTb TB per drive (SSD without a hub; hard disks need a powered hub)$speed"))
            }
            out.add(Spec(if (usb.isEmpty()) "USB drives" else "More USB drives",
                "${usb.size} connected now → up to $hubDrives drive${if (hubDrives > 1) "s" else ""} × $perDriveTb TB = ${hubDrives * perDriveTb} TB with a powered USB-C hub"))
        }

        // total capacity
        val nowTotal = drives.sumOf { it.total }
        val internal = drives.firstOrNull { it.kind == "internal" }?.total ?: 0L
        val sdMax = if (slot != false) 2.0 else 0.0
        val maxTotalTb = internal / 1e12 + sdMax + (if (usbHost) hubDrives * perDriveTb.toDouble() else 0.0)
        out.add(Spec("Total NAS storage", "${soldSize(nowTotal)} now → up to about %.0f TB (internal%s%s)"
            .format(maxTotalTb, if (sdMax > 0) " + 2 TB microSD" else "", if (usbHost) " + ${hubDrives * perDriveTb} TB of USB drives" else "")))
        out.add(Spec("Internal storage", "${soldSize(internal)} - fixed, can't be upgraded"))

        // Wi-Fi
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val phoneStd = if (Build.VERSION.SDK_INT >= 30) when {
            Build.VERSION.SDK_INT >= 33 && wm.isWifiStandardSupported(8) -> "Wi-Fi 7"
            wm.isWifiStandardSupported(6) -> if (wm.is6GHzBandSupported) "Wi-Fi 6E" else "Wi-Fi 6"
            wm.isWifiStandardSupported(5) -> "Wi-Fi 5"
            else -> "Wi-Fi 4"
        } else null
        if (v.onWifi) {
            @Suppress("DEPRECATION") val wi = wm.connectionInfo
            val max = if (Build.VERSION.SDK_INT >= 30) maxOf(wi.maxSupportedRxLinkSpeedMbps, wi.maxSupportedTxLinkSpeedMbps) else 0
            val nowMBs = v.linkMbps * 0.5 / 8
            out.add(Spec("Wi-Fi link",
                "${v.linkMbps} Mbps now (~${mbs(nowMBs)} real)" +
                    (if (max > v.linkMbps) " → up to $max Mbps on this router (~${mbs(max * 0.5 / 8)})" else "") +
                    (if (v.rssi < -65) " · signal ${v.rssi} dBm is holding it back - move closer to the router" else "")))
        } else out.add(Spec("Wi-Fi link", "Not on Wi-Fi now"))
        phoneStd?.let { out.add(Spec("This phone's Wi-Fi", "$it - the router must support it too to reach full speed")) }
        out.add(Spec("Wired (fastest)", if (usbHost) "Supported with a USB-C Ethernet adapter → ~35 MB/s (USB 2) or ~110 MB/s (USB 3 + gigabit)" else "Not supported"))
        return out
    }

    /** What USB speed the phone likely has: measured on a USB drive if one was benchmarked, else from the chip. */
    private fun usbSpeed(ctx: Context): Pair<Boolean?, String> {
        load(ctx)
        state.value.result?.drives?.firstOrNull { d -> Drives.list(ctx).any { it.name == d.name && it.kind == "usb" } }?.let { d ->
            val fast = maxOf(d.readMBs, d.writeMBs) > 60
            return fast to (if (fast) "USB 3 (measured %.0f MB/s)" else "USB 2.0 (measured %.0f MB/s)").format(maxOf(d.readMBs, d.writeMBs))
        }
        val soc = (if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE).uppercase()
        val fast = Regex("^SM8|^SM7[4-9]|^MT6(8[5-9]|9)|^S5E9|^GS[0-9]|^ZUMA|^SM-S9").containsMatchIn(soc) ||
            Build.MODEL.uppercase().let { it.startsWith("SM-S9") || it.startsWith("SC-5") || it.startsWith("SCG") || it.contains("PIXEL") && !it.contains("A") }
        return fast to (if (fast) "USB 3 (likely - connect a drive to measure)" else "USB 2.0 (likely - connect a drive to measure)")
    }

    /**
     * Conservative "how much external storage can this phone run" advice. Android has no hard size limit;
     * the real limits are USB power (phones can't spin hard disks), USB speed, RAM and the drive format.
     */
    fun storageLimits(ctx: Context): List<Spec> {
        val usbHost = ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_USB_HOST)
        if (!usbHost) return listOf(
            Spec("USB drives", "Not supported by this phone (no USB host)"),
            Spec("Safe storage", "microSD card only"),
        )
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val ram = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.totalMem / 1e9
        val cores = Runtime.getRuntime().availableProcessors()
        val (usb3, speedText) = usbSpeed(ctx)
        val (drives, perDrive) = when {
            ram >= 7.5 && cores >= 8 && usb3 == true -> 4 to 8   // flagship
            ram >= 3.5 -> 2 to 4                                  // mid-range
            else -> 1 to 2                                        // entry
        }
        return listOf(
            Spec("USB drives", "Supported"),
            Spec("USB speed", speedText),
            Spec("Safe with a powered hub", "Up to $drives drive${if (drives > 1) "s" else ""} × $perDrive TB (${drives * perDrive} TB total)"),
            Spec("Safe without a hub", "1 SSD up to ${minOf(perDrive, 4)} TB (phone power is enough for SSDs only)"),
            Spec("Hard disks (HDD)", "Need a USB-C hub with its own power - a phone can't spin up hard disks reliably"),
            Spec("Format", "exFAT (drives over 2 TB also need GPT partitioning). FAT32 can't hold files over 4 GB."),
        ) + if (usb3 == false) listOf(Spec("Note", "USB 2.0 shares ~35 MB/s across all drives - fine for photos and HD video, slow for big copies.")) else emptyList()
    }

    private fun signalWord(rssi: Int) = when {
        rssi >= -55 -> "excellent"; rssi >= -67 -> "good"; rssi >= -75 -> "fair"; else -> "weak"
    }

    /** Specs + latest benchmark, served to Connect-mode clients. */
    fun toJson(ctx: Context, st: NasStorage?): JSONObject {
        val groups = JSONArray()
        for (g in specs(ctx, st)) {
            val items = JSONArray()
            for (s in g.items) items.put(JSONObject().put("k", s.label).put("v", s.value))
            groups.put(JSONObject().put("title", g.title).put("items", items))
        }
        load(ctx)
        return JSONObject().put("groups", groups).apply { state.value.result?.let { put("bench", it.toJson()) } }
    }
}
