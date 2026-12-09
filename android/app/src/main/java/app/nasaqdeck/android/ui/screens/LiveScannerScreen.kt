package app.nasaqdeck.android.ui.screens

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.FocusMeteringAction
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.ui.theme.*
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.Locale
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
    val currentFilterMode by rememberUpdatedState(filterMode)
    var detectedTokens by remember { mutableStateOf<List<String>>(emptyList()) }
    var lastCopied by remember { mutableStateOf<String?>(null) }

    var cameraRef by remember { mutableStateOf<Camera?>(null) }
    var hasFlashUnit by remember { mutableStateOf(false) }
    var torchEnabled by remember { mutableStateOf(false) }
    var zoomRatio by remember { mutableFloatStateOf(1.0f) }
    var minZoomRatio by remember { mutableFloatStateOf(1.0f) }
    var maxZoomRatio by remember { mutableFloatStateOf(5.0f) }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        hasCameraPerm = ok
    }

    val analyzerExecutor = remember { Executors.newSingleThreadExecutor() }
    val recognizer = remember { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { cameraRef?.cameraControl?.enableTorch(false) }
            analyzerExecutor.shutdown()
            recognizer.close()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("قارئ الأرقام والرموز المباشر (بدون حفظ أي صورة)", fontWeight = FontWeight.Bold, fontSize = 16.sp)
        Text(
            "يدعم تشغيل الفلاش، والتكبير بالإصبعين على الكاميرا، واللمس للتركيز دون تخزين أي صورة.",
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
                    .height(250.dp)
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
                                            if (mediaImage != null && now - lastScanMs > 420L) {
                                                lastScanMs = now
                                                val img = InputImage.fromMediaImage(
                                                    mediaImage,
                                                    imageProxy.imageInfo.rotationDegrees
                                                )
                                                recognizer.process(img)
                                                    .addOnSuccessListener { visionText ->
                                                        detectedTokens = extractFilteredTokens(
                                                            visionText.text,
                                                            currentFilterMode
                                                        )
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
                                val cam = provider.bindToLifecycle(
                                    lifecycleOwner,
                                    CameraSelector.DEFAULT_BACK_CAMERA,
                                    preview,
                                    analysis
                                )
                                cameraRef = cam
                                hasFlashUnit = cam.cameraInfo.hasFlashUnit()
                                cam.cameraInfo.zoomState.value?.let { zs ->
                                    minZoomRatio = zs.minZoomRatio
                                    maxZoomRatio = zs.maxZoomRatio.coerceAtLeast(1.5f)
                                    zoomRatio = zs.zoomRatio
                                }

                                val scaleDetector = ScaleGestureDetector(
                                    ctx,
                                    object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                                        override fun onScale(detector: ScaleGestureDetector): Boolean {
                                            val zState = cam.cameraInfo.zoomState.value ?: return false
                                            val targetZoom = (zState.zoomRatio * detector.scaleFactor)
                                                .coerceIn(zState.minZoomRatio, zState.maxZoomRatio)
                                            cam.cameraControl.setZoomRatio(targetZoom)
                                            zoomRatio = targetZoom
                                            return true
                                        }
                                    }
                                )

                                previewView.setOnTouchListener { view, event ->
                                    scaleDetector.onTouchEvent(event)
                                    if (event.pointerCount == 1 && event.action == MotionEvent.ACTION_UP && !scaleDetector.isInProgress) {
                                        val point = previewView.meteringPointFactory.createPoint(event.x, event.y)
                                        val action = FocusMeteringAction.Builder(point).build()
                                        cam.cameraControl.startFocusAndMetering(action)
                                        view.performClick()
                                    }
                                    true
                                }

                                TempDiagnosticsInspector.log(
                                    "SCANNER",
                                    "CameraX bound (flash=$hasFlashUnit, maxZoom=${String.format(Locale.US, "%.1fx", maxZoomRatio)})"
                                )
                            }.onFailure { err ->
                                TempDiagnosticsInspector.logError("CAMERAX", "Failed binding CameraX", err)
                            }
                        }, ContextCompat.getMainExecutor(ctx))
                        previewView
                    },
                    modifier = Modifier.fillMaxSize()
                )

                // Overlay controls on camera preview: Torch + Zoom Badge
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .padding(10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        color = Color(0xCC090F1A),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(
                            text = "التكبير: ${String.format(Locale.US, "%.1fx", zoomRatio)} (قرّب بإصبعين)",
                            color = NasaqGold,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }

                    if (hasFlashUnit) {
                        FilledTonalButton(
                            onClick = {
                                val next = !torchEnabled
                                torchEnabled = next
                                cameraRef?.cameraControl?.enableTorch(next)
                                TempDiagnosticsInspector.log("SCANNER_FLASH", "Torch ${if (next) "ON" else "OFF"}")
                            },
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = if (torchEnabled) NasaqGold else Color(0xCC0F172A),
                                contentColor = if (torchEnabled) Color(0xFF090F1A) else Color.White
                            ),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(
                                imageVector = if (torchEnabled) Icons.Default.FlashOn else Icons.Default.FlashOff,
                                contentDescription = "الفلاش",
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(if (torchEnabled) "الفلاش يعمل" else "تشغيل الفلاش", fontSize = 11.sp)
                        }
                    }
                }
            }

            // Precision zoom slider + quick presets for one-handed scanning
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(1.0f, 2.0f, 3.0f.coerceAtMost(maxZoomRatio)).distinct().forEach { preset ->
                    OutlinedButton(
                        onClick = {
                            val clamped = preset.coerceIn(minZoomRatio, maxZoomRatio)
                            zoomRatio = clamped
                            cameraRef?.cameraControl?.setZoomRatio(clamped)
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(32.dp)
                    ) {
                        Text("${String.format(Locale.US, "%.0f", preset)}x", fontSize = 11.sp)
                    }
                }
                Slider(
                    value = zoomRatio.coerceIn(minZoomRatio, maxZoomRatio),
                    onValueChange = { next ->
                        zoomRatio = next
                        cameraRef?.cameraControl?.setZoomRatio(next)
                    },
                    valueRange = minZoomRatio..maxZoomRatio,
                    modifier = Modifier.weight(1f)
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
