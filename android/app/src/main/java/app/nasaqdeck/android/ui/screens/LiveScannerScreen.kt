package app.nasaqdeck.android.ui.screens

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.ui.theme.*
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors

@OptIn(ExperimentalGetImage::class)
@Composable
fun LiveScannerScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasCameraPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var filterMode by remember { mutableStateOf("all") } // all, shipment, wifi, phone
    var detectedTokens by remember { mutableStateOf<List<String>>(emptyList()) }
    var lastCopied by remember { mutableStateOf<String?>(null) }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        hasCameraPerm = ok
    }

    val analyzerExecutor = remember { Executors.newSingleThreadExecutor() }
    val recognizer = remember { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    DisposableEffect(Unit) {
        onDispose {
            analyzerExecutor.shutdown()
            recognizer.close()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("قارئ الأرقام والرموز المباشر (بدون حفظ أي صورة)", fontWeight = FontWeight.Bold, fontSize = 16.sp)
        Text(
            "تُعالج إطارات الكاميرا في الذاكرة المؤقتة وتُنقل للحافظة فوراً دون تخزين صورة بالاستوديو.",
            color = NasaqMuted,
            fontSize = 12.sp
        )

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("all" to "الكل", "shipment" to "شحنة", "wifi" to "Wi-Fi", "phone" to "هاتف").forEach { (id, label) ->
                FilterChip(
                    selected = filterMode == id,
                    onClick = { filterMode = id },
                    label = { Text(label, fontSize = 12.sp) }
                )
            }
        }

        if (!hasCameraPerm) {
            Card(colors = CardDefaults.cardColors(containerColor = NasaqSurface)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("مطلوب إذن الكاميرا للمسح الفوري", fontWeight = FontWeight.Bold)
                    Button(onClick = { permLauncher.launch(Manifest.permission.CAMERA) }) {
                        Text("تشغيل الكاميرا")
                    }
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(230.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .border(2.dp, NasaqTeal, RoundedCornerShape(18.dp))
            ) {
                AndroidView(
                    factory = { ctx ->
                        val previewView = PreviewView(ctx)
                        val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                        cameraProviderFuture.addListener({
                            runCatching {
                                val provider = cameraProviderFuture.get()
                                val preview = Preview.Builder().build().also {
                                    it.surfaceProvider = previewView.surfaceProvider
                                }
                                val analysis = ImageAnalysis.Builder()
                                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                    .build()
                                    .also { imageAnalysis ->
                                        var lastScanMs = 0L
                                        imageAnalysis.setAnalyzer(analyzerExecutor) { imageProxy ->
                                            val now = System.currentTimeMillis()
                                            val mediaImage = imageProxy.image
                                            if (mediaImage != null && now - lastScanMs > 450L) {
                                                lastScanMs = now
                                                val img = InputImage.fromMediaImage(
                                                    mediaImage,
                                                    imageProxy.imageInfo.rotationDegrees
                                                )
                                                recognizer.process(img)
                                                    .addOnSuccessListener { visionText ->
                                                        detectedTokens = extractFilteredTokens(visionText.text, filterMode)
                                                    }
                                                    .addOnCompleteListener {
                                                        imageProxy.close()
                                                    }
                                            } else {
                                                imageProxy.close()
                                            }
                                        }
                                    }
                                provider.unbindAll()
                                provider.bindToLifecycle(
                                    lifecycleOwner,
                                    CameraSelector.DEFAULT_BACK_CAMERA,
                                    preview,
                                    analysis
                                )
                            }.onFailure { err ->
                                TempDiagnosticsInspector.logError("CAMERAX", "Failed binding CameraX", err)
                            }
                        }, ContextCompat.getMainExecutor(ctx))
                        previewView
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        lastCopied?.let { copied ->
            Text("تم النسخ للحافظة بدون حفظ صورة: $copied ✓", color = NasaqTeal, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
            items(detectedTokens) { token ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(NasaqSurface, RoundedCornerShape(12.dp))
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = token,
                        fontFamily = FontFamily.Monospace,
                        color = Color.White,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("NasaqDeck Scan", token))
                            lastCopied = token
                            TempDiagnosticsInspector.log("SCANNER", "Copied scanned token without saving photo")
                        }
                    ) {
                        Icon(Icons.Default.ContentCopy, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("نسخ")
                    }
                }
            }
        }
    }
}

private fun extractFilteredTokens(rawText: String, filterMode: String): List<String> {
    val lines = rawText.lines().map { it.trim() }.filter { it.length >= 4 }
    return when (filterMode) {
        "phone" -> lines.filter { Regex("""\+?\d[\d\s\-]{6,14}\d""").containsMatchIn(it) }
        "wifi" -> lines.filter {
            it.contains("WIFI:", ignoreCase = true) ||
                it.contains("pass", ignoreCase = true) ||
                it.contains("pwd", ignoreCase = true) ||
                Regex("""[A-Za-z0-9@#_\-]{8,}""").containsMatchIn(it)
        }
        "shipment" -> lines.filter { Regex("""[A-Z0-9]{6,20}""").containsMatchIn(it) }
        else -> lines
    }.distinct().take(12)
}
