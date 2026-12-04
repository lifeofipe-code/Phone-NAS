package app.phonenas.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AColor
import android.os.Build
import android.util.Size
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.util.concurrent.Executors

@Composable
fun NasTheme(content: @Composable () -> Unit) {
    // "Neon" - the colours of the app icon: deep navy, glowing electric blue and cyan. Always dark.
    val scheme = darkColorScheme(
        primary = Color(0xFF3D9BFF), onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFF0B3A8C), onPrimaryContainer = Color(0xFFD3E6FF),
        secondary = Color(0xFF3FE0FF), onSecondary = Color(0xFF00222B),
        secondaryContainer = Color(0xFF0E3550), onSecondaryContainer = Color(0xFFBDF1FF),
        tertiary = Color(0xFF9C8CFF), onTertiary = Color(0xFF1A0F4D),
        background = Color(0xFF070C1C), onBackground = Color(0xFFE6EEFF),
        surface = Color(0xFF070C1C), onSurface = Color(0xFFE6EEFF),
        surfaceVariant = Color(0xFF142043), onSurfaceVariant = Color(0xFF9FB2D6),
        surfaceTint = Color(0xFF3D9BFF),
        surfaceContainerLowest = Color(0xFF050A18), surfaceContainerLow = Color(0xFF0A1228),
        surfaceContainer = Color(0xFF0D1530), surfaceContainerHigh = Color(0xFF111B3A), surfaceContainerHighest = Color(0xFF162246),
        surfaceBright = Color(0xFF1B2850), surfaceDim = Color(0xFF070C1C),
        outline = Color(0xFF2E4675), outlineVariant = Color(0xFF1D2D52),
        error = Color(0xFFFF6B6B), onError = Color(0xFF3B0000),
        errorContainer = Color(0xFF5C1620), onErrorContainer = Color(0xFFFFD9DC),
        inverseSurface = Color(0xFFE6EEFF), inverseOnSurface = Color(0xFF0D1530), inversePrimary = Color(0xFF0B63B5),
        scrim = Color(0xFF000000),
    )
    MaterialTheme(colorScheme = scheme, content = content)
}

val Ok = Color(0xFF3BE0A0)
val Warn = Color(0xFFFFB547)
val Bad = Color(0xFFFF6B6B)

/**
 * The connection QR code in the app's style: deep-navy dots on white (high contrast, scans anywhere) with the
 * app icon in the middle. Error correction "Q" (25%) covers the logo (~4% of the code) while staying less dense than "H"
 * - tested: it still decodes when shown small.
 */
fun qrBitmap(text: String, size: Int = 720, logo: Bitmap? = null): Bitmap {
    val hints = mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.Q, EncodeHintType.MARGIN to 2)
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
    val px = IntArray(m.width * m.height)
    val dot = 0xFF0A1A3F.toInt()
    for (y in 0 until m.height) for (x in 0 until m.width) px[y * m.width + x] = if (m[x, y]) dot else AColor.WHITE
    val bmp = Bitmap.createBitmap(px, m.width, m.height, Bitmap.Config.ARGB_8888).copy(Bitmap.Config.ARGB_8888, true)
    if (logo != null) {
        val c = android.graphics.Canvas(bmp)
        val s = m.width * 0.18f
        val l = (m.width - s) / 2f; val t = (m.height - s) / 2f
        val pad = s * 0.08f
        val white = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = AColor.WHITE }
        c.drawRoundRect(android.graphics.RectF(l - pad, t - pad, l + s + pad, t + s + pad), s * 0.28f, s * 0.28f, white)
        c.drawBitmap(logo, null, android.graphics.RectF(l, t, l + s, t + s), android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
    }
    return bmp
}

fun copyText(ctx: Context, label: String, text: String) {
    (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(label, text))
    if (Build.VERSION.SDK_INT < 33) Toast.makeText(ctx, "Copied", Toast.LENGTH_SHORT).show()
}

fun toast(ctx: Context, msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()

fun humanBytes(b: Long): String = app.phonenas.server.NasHandler.human(b)

/** Live camera preview that reports the first QR code it sees. */
@Composable
fun QrScanner(modifier: Modifier = Modifier, onDenied: () -> Unit, onResult: (String) -> Unit) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED)
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        if (!it) onDenied()
    }
    // Granted in Settings meanwhile (or revoked): check again whenever the app comes back.
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }
    LaunchedEffect(Unit) { if (!granted) ask.launch(Manifest.permission.CAMERA) }
    if (!granted) {
        // Never a blank screen: say what's needed and how to fix it.
        Column(modifier.padding(20.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Phone NAS needs the camera to scan the QR code.", color = Color.White, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            Spacer(Modifier.height(12.dp))
            Button(onClick = { ask.launch(Manifest.permission.CAMERA) }) { Text("Allow camera") }
            TextButton(onClick = {
                ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + ctx.packageName)))
            }) { Text("Open app settings (if Android doesn't ask)", color = Color.White) }
        }
        return
    }
    var camError by remember { mutableStateOf<String?>(null) }

    var done by remember { mutableStateOf(false) }
    val executor = remember { Executors.newSingleThreadExecutor() }
    val scanner = remember {
        BarcodeScanning.getClient(BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build())
    }
    DisposableEffect(Unit) {
        onDispose { scanner.close(); executor.shutdown() }
    }
    AndroidView(modifier = modifier, factory = { c ->
        val view = PreviewView(c).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        val future = ProcessCameraProvider.getInstance(c)
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder().build().also { it.surfaceProvider = view.surfaceProvider }
            @Suppress("DEPRECATION")
            val analysis = ImageAnalysis.Builder()
                .setTargetResolution(Size(1280, 720))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(executor) { proxy ->
                val img = proxy.image
                if (img == null || done) { proxy.close(); return@setAnalyzer }
                scanner.process(InputImage.fromMediaImage(img, proxy.imageInfo.rotationDegrees))
                    .addOnSuccessListener { codes ->
                        val v = codes.firstNotNullOfOrNull { it.rawValue }
                        if (v != null && !done) { done = true; onResult(v) }
                    }
                    .addOnCompleteListener { proxy.close() }
            }
            try {
                provider.unbindAll()
                provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                camError = "The camera didn't start (${e.message ?: e.javaClass.simpleName}). Close other camera apps and try again, or scan a picture of the code."
            }
        }, ContextCompat.getMainExecutor(c))
        view
    })
    camError?.let { Text(it, modifier.padding(20.dp), color = Color.White) }
}
