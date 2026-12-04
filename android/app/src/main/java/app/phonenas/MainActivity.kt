package app.phonenas

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.phonenas.ui.BrowserScreen
import app.phonenas.ui.ConnectHome
import app.phonenas.ui.NasScreen
import app.phonenas.ui.NasTheme
import app.phonenas.ui.Ok
import app.phonenas.ui.Session

class MainActivity : androidx.fragment.app.FragmentActivity() {
    private var screen by mutableStateOf("home")
    /** App lock: shown until the fingerprint / face / PIN check passes. */
    private var locked by mutableStateOf(false)
    private var leftAt = 0L

    private fun unlock() {
        val auth = if (android.os.Build.VERSION.SDK_INT >= 30)
            androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK or androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
        else androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
        val info = androidx.biometric.BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock Phone NAS")
            .setSubtitle("Use your fingerprint")
            .setAllowedAuthenticators(auth)
            .apply { if (android.os.Build.VERSION.SDK_INT < 30) setNegativeButtonText("Cancel") }
            .build()
        androidx.biometric.BiometricPrompt(this, androidx.core.content.ContextCompat.getMainExecutor(this),
            object : androidx.biometric.BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: androidx.biometric.BiometricPrompt.AuthenticationResult) { locked = false }
            }).authenticate(info)
    }

    override fun onStart() {
        super.onStart()
        // lock again after a minute in the background
        if (NasConfig(this).appLock && (leftAt == 0L || System.currentTimeMillis() - leftAt > 60_000)) locked = true
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) leftAt = System.currentTimeMillis()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The Neon theme is always dark: light status/navigation bar icons on a dark (transparent) background
        enableEdgeToEdge(
            statusBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        app.phonenas.storage.StorageFactory.appContext = applicationContext
        // Android 9 and older: one storage permission covers NAS Mode's files and saving downloads
        if (android.os.Build.VERSION.SDK_INT < 29 && androidx.core.content.ContextCompat.checkSelfPermission(this,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            androidx.core.app.ActivityCompat.requestPermissions(this, arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
                android.Manifest.permission.READ_EXTERNAL_STORAGE), 7)
        }
        // Android restarts the app when "All files access" is granted - come back to the same screen.
        savedInstanceState?.getString("screen")?.let { screen = it }
        if (NasConfig(this).wantAllAccess) screen = "nas"
        if (intent?.getStringExtra("screen") == "nas") screen = "nas"
        // Resume NAS mode if the process was killed while it should be running.
        val cfg = NasConfig(this)
        if (cfg.wantRunning && !NasState.status.value.running && (cfg.rootUri != null || cfg.storageMode == "all")) {
            try { NasService.start(this) } catch (_: Exception) {}
        }
        setContent {
            NasTheme {
                Box(Modifier.fillMaxSize()) {
                if (locked) {
                    LaunchedEffect(Unit) { unlock() }
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Filled.Fingerprint, null, Modifier.size(72.dp), tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.height(16.dp))
                            Text("Phone NAS is locked", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(20.dp))
                            Button(onClick = { unlock() }) { Text("Unlock") }
                        }
                    }
                } else
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    BackHandler(enabled = screen == "nas" || screen == "connect") { screen = "home" }
                    when (screen) {
                        "fullspeed" -> app.phonenas.ui.FullSpeedScreen(onExit = { screen = "nas" })
                        "nas" -> NasScreen(onBack = { screen = "home" }, onHealth = { screen = "health" }, onFullSpeed = { screen = "fullspeed" }, onBrowse = {
                            // Browse this phone's own NAS; a Connect Mode connection (if any) is put back afterwards.
                            savedClient = Session.client
                            Session.client = app.phonenas.connect.NasClient.local(NasConfig(this@MainActivity), NasState.status.value.port)
                            screen = "localbrowse"
                        })
                        "localbrowse" -> BrowserScreen(onExit = {
                            if (Session.client?.isLocal == true) Session.client = savedClient
                            savedClient = null
                            screen = "nas"
                        })
                        "health" -> app.phonenas.ui.HealthScreen(onBack = { screen = "nas" })
                        "connect" -> ConnectHome(onBack = { screen = "home" }, onConnected = { screen = "browse" })
                        "browse" -> BrowserScreen(onExit = {
                            app.phonenas.connect.StreamService.stop(this@MainActivity)
                            // Transfers keep using this connection in the background; close it only if idle.
                            if (!app.phonenas.ui.Transfers.hasActive()) { Session.client?.close(); Session.client = null }
                            screen = "connect"
                        })
                        else -> Home(onNas = { screen = "nas" }, onConnect = { screen = "connect" })
                    }
                }
                // Build number, top-right on every screen (touches pass through to the app).
                Text(
                    "v${BuildConfig.VERSION_NAME}",
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                    modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(top = 1.dp, end = 10.dp)
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.6f), RoundedCornerShape(6.dp))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                )
                }
            }
        }
    }

    private var savedClient: app.phonenas.connect.NasClient? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("screen", when (screen) { "browse" -> "connect"; "localbrowse" -> "nas"; "fullspeed" -> "nas"; else -> screen })
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (intent.getStringExtra("screen") == "nas") screen = "nas"
    }
}

@Composable
private fun Home(onNas: () -> Unit, onConnect: () -> Unit) {
    val st by NasState.status.collectAsStateWithLifecycle()
    Column(
        Modifier.fillMaxSize().systemBarsPadding().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(Modifier.height(24.dp))
        Text("Phone NAS", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
        Text(
            "Turn a phone into private network storage, and reach it from anywhere.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        ModeCard(
            icon = Icons.Filled.Storage,
            title = "NAS Mode",
            body = if (st.running) "Running · tap to see the QR code" else "Make this phone the storage server. Best on a spare phone that stays plugged in.",
            accent = if (st.running) Ok else MaterialTheme.colorScheme.primary,
            onClick = onNas,
        )
        if (Dedicated.isOn(androidx.compose.ui.platform.LocalContext.current)) EssentialApps()
        ModeCard(
            icon = Icons.Filled.QrCodeScanner,
            title = "Connect Mode",
            body = "Scan the NAS's QR code to browse, upload and download files over Wi-Fi, a hotspot, or the internet.",
            accent = MaterialTheme.colorScheme.secondary,
            onClick = onConnect,
        )
    }
}

@Composable
private fun ModeCard(icon: ImageVector, title: String, body: String, accent: Color, onClick: () -> Unit) {
    ElevatedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(60.dp).clip(RoundedCornerShape(16.dp)).background(accent.copy(alpha = 0.15f)),
                contentAlignment = Alignment.Center,
            ) { Icon(icon, null, tint = accent, modifier = Modifier.size(32.dp)) }
            Spacer(Modifier.width(16.dp))
            Column {
                Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}


/** Basic phone mode home screen: the apps that still run. */
@Composable
private fun EssentialApps() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    fun open(i: android.content.Intent) = try { ctx.startActivity(i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        EssentialButton(androidx.compose.material.icons.Icons.Filled.Call, "Phone") { open(android.content.Intent(android.content.Intent.ACTION_DIAL)) }
        EssentialButton(androidx.compose.material.icons.Icons.Filled.Sms, "Messages") {
            open(android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_APP_MESSAGING))
        }
        EssentialButton(androidx.compose.material.icons.Icons.Filled.Contacts, "Contacts") {
            open(android.content.Intent(android.content.Intent.ACTION_VIEW, android.provider.ContactsContract.Contacts.CONTENT_URI))
        }
        EssentialButton(androidx.compose.material.icons.Icons.Filled.Settings, "Settings") { open(android.content.Intent(android.provider.Settings.ACTION_SETTINGS)) }
    }
}

@Composable
private fun EssentialButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick).padding(10.dp)) {
        Box(Modifier.size(56.dp).clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
            Icon(icon, label, tint = MaterialTheme.colorScheme.onSecondaryContainer)
        }
        Text(label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 4.dp))
    }
}
