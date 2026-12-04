package app.phonenas.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.phonenas.NasConfig
import app.phonenas.NasService
import app.phonenas.NasState
import app.phonenas.NasStatus
import app.phonenas.bench.BenchResult
import app.phonenas.bench.NasBench
import app.phonenas.bench.SpecGroup
import app.phonenas.bench.Vitals
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

fun scoreColor(score: Int) = when {
    score >= 80 -> Ok; score >= 60 -> Color(0xFF4A9FE0); score >= 40 -> Warn; else -> Bad
}

/** Where the factory reset lives on this phone's brand of Android. */
fun factoryResetPath(): String = when (android.os.Build.MANUFACTURER.lowercase()) {
    "samsung" -> "Settings → General management → Reset → Factory data reset"
    "tecno", "infinix", "itel" -> "Settings → System → Reset options → Reset phone"
    "xiaomi", "redmi", "poco" -> "Settings → About phone → Factory reset"
    "oppo", "realme", "oneplus" -> "Settings → System settings → Back up & reset → Reset phone"
    "huawei", "honor" -> "Settings → System & updates → Reset → Reset phone"
    else -> "Settings → System → Reset options → Erase all data (factory reset)"
}

/**
 * Android only lets system apps open the factory-reset screen directly (it needs MASTER_CLEAR),
 * so we try it, then fall back to the closest screen we're allowed to open and show the path.
 */
fun openFactoryReset(ctx: Context) {
    val candidates = listOf(
        Intent("com.android.settings.action.FACTORY_RESET"),
        Intent("android.settings.MASTER_CLEAR"),
        Intent("transsion.settings.reset_phone"),
        Intent().setClassName("com.android.settings", "com.android.settings.Settings\$ResetDashboardFragmentActivity"),
        Intent(Settings.ACTION_SETTINGS),
    )
    for (i in candidates) {
        try {
            ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); break
        } catch (_: Exception) {}
    }
    toast(ctx, factoryResetPath())
}

@Composable
fun ScoreRing(score: Int, size: Int = 96) {
    val col = scoreColor(score)
    val track = MaterialTheme.colorScheme.surfaceVariant
    Box(Modifier.size(size.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val sw = size.dp.toPx() * 0.1f
            val arc = Size(this.size.width - sw, this.size.height - sw)
            val tl = Offset(sw / 2, sw / 2)
            drawArc(track, 135f, 270f, false, tl, arc, style = Stroke(sw, cap = StrokeCap.Round))
            drawArc(col, 135f, 270f * score / 100f, false, tl, arc, style = Stroke(sw, cap = StrokeCap.Round))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("$score", fontSize = (size / 3.2).sp, fontWeight = FontWeight.Bold)
            Text("/ 100", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private data class Check(
    val ok: Boolean?, // null = advice we can't verify
    val title: String,
    val detail: String,
    val action: String? = null,
    val onAction: (() -> Unit)? = null,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HealthScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val cfg = remember { NasConfig(ctx) }
    val bench by NasBench.state.collectAsStateWithLifecycle()
    val st by NasState.status.collectAsStateWithLifecycle()
    var specs by remember { mutableStateOf<List<SpecGroup>>(emptyList()) }
    var vitals by remember { mutableStateOf<Vitals?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var dialog by remember { mutableStateOf<String?>(null) }
    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) { NasBench.load(ctx) }
    // Re-read specs whenever we come back from a settings screen, so the checklist updates.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh++ }
    LaunchedEffect(refresh, bench.running) {
        withContext(Dispatchers.IO) {
            val storage = try { app.phonenas.storage.StorageFactory.build(ctx, cfg) } catch (_: Exception) { null }
            specs = NasBench.specs(ctx, storage)
            vitals = NasBench.vitals(ctx, storage)
        }
    }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("NAS health & specs") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
        )
    }) { pad ->
        Column(
            Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BenchCard(bench.result, bench.running, bench.step, bench.progress, bench.error) { NasBench.start(ctx) }

            vitals?.let { v ->
                SectionTitle("Best NAS setup")
                Text(
                    "Checked live on this phone. Fix the orange items to get the most out of it.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(vertical = 4.dp)) {
                        checks(ctx, cfg, v, st, onAutostart = { cfg.autostart = true; refresh++ }, onReset = { dialog = "factory" })
                            .forEach { CheckRow(it) }
                    }
                }
            }

            specs.forEach { g ->
                SectionTitle(g.title)
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        g.items.forEach { s ->
                            Row {
                                Text(s.label, Modifier.weight(0.42f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(s.value, Modifier.weight(0.58f), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }

            SectionTitle("Reset")
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Reset NAS app", fontWeight = FontWeight.SemiBold)
                    Text(
                        "Stops the NAS and clears its folder, access key and settings. Old QR codes stop working. Your files are NOT deleted.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(onClick = { dialog = "nas" }) { Text("Reset NAS app") }
                    HorizontalDivider()
                    Text("Factory reset this phone", fontWeight = FontWeight.SemiBold, color = Bad)
                    Text(
                        "Erases EVERYTHING on the phone (apps, photos, accounts, this app) to make it a clean, dedicated NAS. " +
                            "Android asks you to confirm on its own screen.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = { dialog = "factory" },
                        colors = ButtonDefaults.buttonColors(containerColor = Bad, contentColor = Color.White),
                    ) { Text("Factory reset phone…") }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    when (dialog) {
        "nas" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Reset the NAS app?") },
            text = { Text("The NAS stops, the shared folder and access key are cleared, and every connected device loses access. Files in the folder stay where they are.") },
            confirmButton = {
                TextButton(onClick = {
                    dialog = null
                    NasService.stop(ctx)
                    cfg.resetNas(ctx)
                    NasBench.clear(ctx)
                    NasState.update { NasStatus() }
                    toast(ctx, "NAS app reset")
                    onBack()
                }) { Text("Reset", color = Bad) }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } },
        )
        "factory" -> FactoryResetDialog(onDismiss = { dialog = null })
    }
}

@Composable
fun FactoryResetDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.Warning, null, tint = Bad) },
        title = { Text("Factory reset this phone?") },
        text = {
            Text(
                "This erases everything on this phone - including Phone NAS and any files stored on it.\n\n" +
                    "Before you continue:\n" +
                    "• Back up anything you want to keep\n" +
                    "• Remember your Google account password\n" +
                    "• Keep the phone charging\n\n" +
                    "After the reset, sign in, install Phone NAS again, and set up NAS Mode.\n\n" +
                    "Android only lets you start a factory reset yourself. On this phone go to:\n" +
                    factoryResetPath() + "\n(or search Settings for \"factory reset\").",
            )
        },
        confirmButton = { TextButton(onClick = { onDismiss(); openFactoryReset(ctx) }) { Text("Open Settings", color = Bad) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun BenchCard(r: BenchResult?, running: Boolean, step: String, progress: Float, error: String?, onRun: () -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            if (r != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ScoreRing(r.score)
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text(r.verdict, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = scoreColor(r.score))
                        Text(
                            "Real transfer speed ≈ ${"%.0f".format(r.effectiveMBs)} MB/s",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            "Tested " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(r.time)),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                FlowRowChips(r.bestFor)
                Spacer(Modifier.height(12.dp))
                Metric("Storage write", "%.0f MB/s".format(r.writeMBs), r.parts["Storage write"], 25)
                Metric("Storage read" + if (r.readCached) " *" else "", "%.0f MB/s".format(r.readMBs), r.parts["Storage read"], 15)
                Metric("Small files", "%.0f files/s".format(r.smallFilesPerSec), r.parts["Small files"], 15)
                Metric("Network (est.)", if (r.netEstMBs > 0) "%.0f MB/s".format(r.netEstMBs) else "No Wi-Fi", r.parts["Network"], 25)
                Metric("CPU", "%.0f MB/s · %.0f single".format(r.cpuMultiMBs, r.cpuSingleMBs), r.parts["CPU"], 10)
                Metric("Memory", "", r.parts["Memory"], 5)
                Metric("Power & heat", "", r.parts["Power"], 5)
                if (r.drives.size > 1) {
                    Spacer(Modifier.height(8.dp))
                    Text("Each drive", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    r.drives.forEach { d ->
                        Row(Modifier.padding(vertical = 2.dp)) {
                            Text(d.name, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            Text(
                                "W %.0f · R %.0f MB/s · %.0f files/s".format(d.writeMBs, d.readMBs, d.smallPerSec),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
                if (r.readCached) Text(
                    "* Read speed measured on a just-written file, so it may be higher than real (cached).",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (!running) {
                Text("Benchmark this phone", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "Measures storage speed, small-file speed (photo backups), CPU and network, then scores how good this phone is as a NAS. Takes about 30 seconds.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (running) {
                Spacer(Modifier.height(8.dp))
                Text(step)
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            } else {
                Spacer(Modifier.height(12.dp))
                Button(onClick = onRun, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.Speed, null); Spacer(Modifier.width(8.dp))
                    Text(if (r == null) "Run benchmark" else "Run again")
                }
            }
            error?.let { Text(it, color = Bad, modifier = Modifier.padding(top = 8.dp)) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowRowChips(items: List<String>) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Good for:", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 4.dp))
        items.forEach {
            Box(Modifier.clip(RoundedCornerShape(50)).background(Ok.copy(alpha = 0.15f)).padding(horizontal = 10.dp, vertical = 4.dp)) {
                Text(it, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun Metric(label: String, value: String, pts: Int?, max: Int) {
    Column(Modifier.padding(vertical = 4.dp)) {
        Row {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            Text("  ${pts ?: 0}/$max", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val frac = ((pts ?: 0).toFloat() / max).coerceIn(0f, 1f)
        LinearProgressIndicator(
            progress = { frac }, modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)),
            color = scoreColor((frac * 100).toInt()),
        )
    }
}

private fun checks(ctx: Context, cfg: NasConfig, v: Vitals, st: NasStatus, onAutostart: () -> Unit, onReset: () -> Unit): List<Check> {
    fun open(i: Intent) = try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
    val appSettings = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
    val freePct = if (v.sharedTotal > 0) v.sharedFree * 100 / v.sharedTotal else 100
    val goodWifi = v.ethernet || (v.onWifi && v.wifiGhz >= 4.9 && v.rssi >= -67)
    return listOf(
        Check(
            if (cfg.cleanDevice) true else null, "Dedicated, freshly reset phone",
            if (cfg.cleanDevice) "Marked as a clean NAS phone."
            else "A factory-reset phone has no other apps using CPU, RAM, battery or Wi-Fi, and the most free space.",
            if (cfg.cleanDevice) null else "Reset…", onReset,
        ),
        Check(
            v.charging, "Always plugged in",
            if (v.charging) "Charging now." else "A NAS runs 24/7 - keep it on a charger.",
        ),
        Check(
            null, "Battery protection on",
            "Limit charging to ~80-85% so the battery doesn't swell from being plugged in all the time (Samsung: Battery → Protect battery).",
            "Open", { open(Intent(Intent.ACTION_POWER_USAGE_SUMMARY)) },
        ),
        Check(
            v.unrestricted, "Unrestricted battery use",
            if (v.unrestricted) "Android won't pause the NAS in the background."
            else "Set Phone NAS → Battery → Unrestricted, or Android may pause the NAS when the screen is off.",
            if (v.unrestricted) null else "Fix", { open(appSettings) },
        ),
        Check(
            cfg.autostart, "Start on boot",
            if (cfg.autostart) "The NAS comes back by itself after a restart or update." else "Turn on so the NAS survives reboots and updates.",
            if (cfg.autostart) null else "Turn on", onAutostart,
        ),
        Check(
            goodWifi, "Fast network",
            when {
                v.ethernet -> "Ethernet adapter - best possible."
                !v.onWifi -> "Not on Wi-Fi. Connect to your router's 5 GHz network (or use a USB Ethernet adapter)."
                v.wifiGhz < 4.9 -> "On 2.4 GHz (slow). Switch to the router's 5 GHz network."
                v.rssi < -67 -> "Weak signal (${v.rssi} dBm). Place the phone closer to the router."
                else -> "5 GHz with a strong signal (${v.linkMbps} Mbps link)."
            },
            if (goodWifi) null else "Wi-Fi", { open(Intent(Settings.ACTION_WIFI_SETTINGS)) },
        ),
        Check(
            v.batteryTempC in 0.0..40.0, "Running cool",
            "Battery at %.1f °C. Keep it out of the sun, off soft surfaces, and ideally without a case.".format(v.batteryTempC),
        ),
        Check(
            freePct >= 10, "Enough free space",
            if (v.sharedTotal > 0) "$freePct% free in the shared folder's storage." else "Choose a shared folder first.",
        ),
        Check(
            if (v.removable.isNotEmpty()) true else null, "Extra storage (optional)",
            if (v.removable.isNotEmpty()) "Connected: ${v.removable.joinToString()} - you can pick it as the shared folder."
            else "For more space, add a microSD card or a USB SSD through a USB-C hub with charging pass-through.",
        ),
        Check(
            null, "Fixed network address",
            "In your router, reserve this phone's IP (${st.lanIps.firstOrNull() ?: "-"}) so saved connections and mapped drives keep working.",
        ),
    )
}

@Composable
private fun CheckRow(c: Check) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        val (icon, col) = when (c.ok) {
            true -> Icons.Filled.CheckCircle to Ok
            false -> Icons.Filled.Error to Warn
            null -> Icons.Filled.Lightbulb to MaterialTheme.colorScheme.onSurfaceVariant
        }
        Icon(icon, null, tint = col, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(c.title, fontWeight = FontWeight.Medium)
            Text(c.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (c.action != null && c.onAction != null) {
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = c.onAction, contentPadding = PaddingValues(horizontal = 12.dp)) { Text(c.action) }
        }
    }
}

/** First time in NAS Mode: recommend a factory reset so the phone is a dedicated NAS. */
@Composable
fun DedicatedNasIntro(onReset: () -> Unit, onContinue: (clean: Boolean) -> Unit) {
    Column(
        Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier.size(64.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Filled.Storage, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(34.dp)) }
        Text("Make this a dedicated NAS", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(
            "For the best NAS, we recommend factory resetting (formatting) this phone first, then installing only Phone NAS.",
            style = MaterialTheme.typography.bodyLarge,
        )
        IntroPoint(Icons.Filled.Memory, "All the CPU and RAM go to serving your files - no other apps running in the background.")
        IntroPoint(Icons.Filled.SdStorage, "Maximum free storage for your files.")
        IntroPoint(Icons.Filled.BatteryChargingFull, "Less heat and battery drain, so it can run 24/7.")
        IntroPoint(Icons.Filled.Wifi, "The Wi-Fi is used only by the NAS, so transfers are faster.")
        IntroPoint(Icons.Filled.Lock, "Nothing personal left on a phone that sits on your network.")
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
            Text(
                "A factory reset erases everything on this phone, including this app. Back up first, then after the reset " +
                    "sign in, reinstall Phone NAS and open NAS Mode again.",
                Modifier.padding(14.dp), color = MaterialTheme.colorScheme.onErrorContainer,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        Button(
            onClick = onReset, modifier = Modifier.fillMaxWidth().height(52.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Bad, contentColor = Color.White),
        ) { Text("Factory reset this phone…") }
        OutlinedButton(onClick = { onContinue(true) }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text("This phone is already reset - continue")
        }
        TextButton(onClick = { onContinue(false) }, modifier = Modifier.fillMaxWidth()) {
            Text("Skip - use this phone as it is", textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun IntroPoint(icon: ImageVector, text: String) {
    Row(verticalAlignment = Alignment.Top) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(12.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}
