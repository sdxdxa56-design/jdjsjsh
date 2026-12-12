package app.nasaqdeck.android.ui.screens

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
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
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.ui.theme.*
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

data class OcrOverlayBox(
    val id: String,
    val text: String,
    val isNumber: Boolean,
    val normLeft: Float,
    val normTop: Float,
    val normRight: Float,
    val normBottom: Float,
    val imgWidth: Int,
    val imgHeight: Int
)

@OptIn(ExperimentalGetImage::class)
@Composable
fun LiveScannerScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val density = LocalDensity.current

    var hasCameraPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var filterMode by remember { mutableStateOf("all") } // all, shipment, wifi, phone
    val currentFilterMode by rememberUpdatedState(filterMode)

    // Interactive Developer Mode: shows clickable bounding boxes directly over camera preview
    var developerModeEnabled by remember { mutableStateOf(false) }
    val currentDeveloperMode by rememberUpdatedState(developerModeEnabled)
    var targetKind by remember { mutableStateOf("both") } // numbers, letters, both
    val currentTargetKind by rememberUpdatedState(targetKind)
    var freezeBoxes by remember { mutableStateOf(false) }
    val currentFreezeBoxes by rememberUpdatedState(freezeBoxes)

    var detectedTokens by remember { mutableStateOf<List<String>>(emptyList()) }
    var overlayBoxes by remember { mutableStateOf<List<OcrOverlayBox>>(emptyList()) }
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

    fun copyTokenNow(value: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("NasaqDeck Scan", value))
        lastCopied = value
        TempDiagnosticsInspector.log("SCANNER", "Copied scanned token without saving photo: $value")
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text("قارئ الأرقام والرموز المباشر (بدون حفظ أي صورة)", fontWeight = FontWeight.Bold, fontSize = 15.sp)

        // Developer Mode Upgrade Toggle Button
        Surface(
            color = if (developerModeEnabled) Color(0xFF0A2E2B) else NasaqSurface,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .border(
                    1.dp,
                    if (developerModeEnabled) NasaqTeal else Color(0xFF334155),
                    RoundedCornerShape(14.dp)
                )
        ) {
            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Default.TouchApp, null, tint = NasaqGold, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            if (developerModeEnabled) "تطوير اللمس مفعّل: اضغط على أي مربع فوق الشاشة للنسخ"
                            else "تطوير القارئ: إظهار مربعات قابلة للضغط والنسخ الفوري",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    }
                    Switch(
                        checked = developerModeEnabled,
                        onCheckedChange = {
                            developerModeEnabled = it
                            if (!it) {
                                freezeBoxes = false
                                overlayBoxes = emptyList()
                            }
                        }
                    )
                }

                if (developerModeEnabled) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            "numbers" to "نسخ أرقام فقط",
                            "letters" to "نسخ حروف فقط",
                            "both" to "أرقام وحروف"
                        ).forEach { (kindId, kindLabel) ->
                            FilterChip(
                                selected = targetKind == kindId,
                                onClick = { targetKind = kindId },
                                label = { Text(kindLabel, fontSize = 11.sp) }
                            )
                        }
                    }
                }
            }
        }

        if (!developerModeEnabled) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("all" to "الكل", "shipment" to "شحنة", "wifi" to "Wi-Fi", "phone" to "هاتف").forEach { (id, label) ->
                    FilterChip(
                        selected = filterMode == id,
                        onClick = { filterMode = id },
                        label = { Text(label, fontSize = 12.sp) }
                    )
                }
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
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (developerModeEnabled) 310.dp else 245.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .border(2.dp, if (developerModeEnabled) NasaqGold else NasaqTeal, RoundedCornerShape(18.dp))
            ) {
                val previewWidthPx = with(density) { maxWidth.toPx() }
                val previewHeightPx = with(density) { maxHeight.toPx() }

                AndroidView(
                    factory = { ctx ->
                        val previewView = PreviewView(ctx).apply {
                            scaleType = PreviewView.ScaleType.FILL_CENTER
                        }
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
                                            if (mediaImage != null && !currentFreezeBoxes && now - lastScanMs > 380L) {
                                                lastScanMs = now
                                                val rotation = imageProxy.imageInfo.rotationDegrees
                                                val rotW = if (rotation == 90 || rotation == 270) imageProxy.height else imageProxy.width
                                                val rotH = if (rotation == 90 || rotation == 270) imageProxy.width else imageProxy.height
                                                val img = InputImage.fromMediaImage(mediaImage, rotation)

                                                recognizer.process(img)
                                                    .addOnSuccessListener { visionText ->
                                                        if (currentDeveloperMode) {
                                                            overlayBoxes = buildInteractiveBoxes(
                                                                visionText = visionText,
                                                                targetKind = currentTargetKind,
                                                                rotWidth = rotW,
                                                                rotHeight = rotH
                                                            )
                                                            detectedTokens = overlayBoxes.map { it.text }.distinct()
                                                        } else {
                                                            overlayBoxes = emptyList()
                                                            detectedTokens = extractFilteredTokens(
                                                                visionText.text,
                                                                currentFilterMode
                                                            )
                                                        }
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

                // Interactive LTR bounding boxes directly over camera preview
                if (developerModeEnabled && overlayBoxes.isNotEmpty() && previewWidthPx > 0f && previewHeightPx > 0f) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            overlayBoxes.forEach { box ->
                                val imgW = box.imgWidth.toFloat().coerceAtLeast(1f)
                                val imgH = box.imgHeight.toFloat().coerceAtLeast(1f)
                                val scale = max(previewWidthPx / imgW, previewHeightPx / imgH)
                                val drawnW = imgW * scale
                                val drawnH = imgH * scale
                                val offsetX = (previewWidthPx - drawnW) / 2f
                                val offsetY = (previewHeightPx - drawnH) / 2f

                                val leftPx = (box.normLeft * drawnW + offsetX).coerceIn(0f, previewWidthPx - 28f)
                                val topPx = (box.normTop * drawnH + offsetY).coerceIn(0f, previewHeightPx - 24f)
                                val widthPx = ((box.normRight - box.normLeft) * drawnW).coerceAtLeast(56f)
                                val heightPx = ((box.normBottom - box.normTop) * drawnH).coerceAtLeast(32f)

                                val isCopied = lastCopied == box.text
                                val boxBorder = if (isCopied) Color(0xFF34D399) else if (box.isNumber) NasaqGold else NasaqTeal

                                Box(
                                    modifier = Modifier
                                        .offset { IntOffset(leftPx.roundToInt(), topPx.roundToInt()) }
                                        .size(
                                            width = with(density) { widthPx.toDp() },
                                            height = with(density) { heightPx.toDp() }
                                        )
                                        .background(
                                            if (isCopied) Color(0x6610B981) else Color(0x44090F1A),
                                            RoundedCornerShape(6.dp)
                                        )
                                        .border(2.dp, boxBorder, RoundedCornerShape(6.dp))
                                        .clickable { copyTokenNow(box.text) }
                                        .padding(horizontal = 4.dp, vertical = 1.dp),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    Text(
                                        text = if (isCopied) "✓ ${box.text}" else box.text,
                                        color = Color.White,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }

                // Overlay controls on camera preview: Torch + Freeze + Zoom Badge
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .padding(8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        color = Color(0xCC090F1A),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(
                            text = "${String.format(Locale.US, "%.1fx", zoomRatio)}",
                            color = NasaqGold,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (developerModeEnabled) {
                            FilledTonalButton(
                                onClick = { freezeBoxes = !freezeBoxes },
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = if (freezeBoxes) NasaqTeal else Color(0xCC0F172A),
                                    contentColor = if (freezeBoxes) Color(0xFF041311) else Color.White
                                ),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Icon(
                                    if (freezeBoxes) Icons.Default.PlayArrow else Icons.Default.Pause,
                                    null,
                                    Modifier.size(15.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(if (freezeBoxes) "تحرير" else "تثبيت المربعات", fontSize = 11.sp)
                            }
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
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Icon(
                                    imageVector = if (torchEnabled) Icons.Default.FlashOn else Icons.Default.FlashOff,
                                    contentDescription = "الفلاش",
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(if (torchEnabled) "الفلاش يعمل" else "فلاش", fontSize = 11.sp)
                            }
                        }
                    }
                }
            }

            // Precision zoom slider + quick presets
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
                        modifier = Modifier.height(30.dp)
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
            Surface(
                color = Color(0xFF064E3B),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "تم النسخ للحافظة بدون حفظ صورة: $copied ✓",
                    color = Color(0xFF6EE7B7),
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
            items(detectedTokens) { token ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(NasaqSurface, RoundedCornerShape(12.dp))
                        .padding(10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = token,
                        fontFamily = FontFamily.Monospace,
                        color = Color.White,
                        modifier = Modifier.weight(1f)
                    )
                    Button(onClick = { copyTokenNow(token) }) {
                        Icon(Icons.Default.ContentCopy, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("نسخ")
                    }
                }
            }
        }
    }
}

private fun buildInteractiveBoxes(
    visionText: Text,
    targetKind: String,
    rotWidth: Int,
    rotHeight: Int
): List<OcrOverlayBox> {
    if (rotWidth <= 0 || rotHeight <= 0) return emptyList()
    val boxes = mutableListOf<OcrOverlayBox>()
    val wF = rotWidth.toFloat()
    val hF = rotHeight.toFloat()

    for (block in visionText.textBlocks) {
        for (line in block.lines) {
            if (targetKind == "numbers") {
                for (el in line.elements) {
                    val cleaned = el.text.trim()
                    val digitsOnly = cleaned.replace(Regex("[^0-9+]"), "")
                    val boxRect = el.boundingBox ?: continue
                    if (digitsOnly.length >= 2) {
                        boxes.add(
                            rectToBox(
                                text = digitsOnly,
                                isNumber = true,
                                rect = boxRect,
                                wF = wF,
                                hF = hF,
                                imgW = rotWidth,
                                imgH = rotHeight,
                                idx = boxes.size
                            )
                        )
                    }
                }
            } else {
                val cleaned = line.text.trim()
                val boxRect = line.boundingBox ?: continue
                if (cleaned.length < 2) continue
                val hasLetters = Regex("""[A-Za-z\u0600-\u06FF]""").containsMatchIn(cleaned)
                val hasDigits = Regex("""\d""").containsMatchIn(cleaned)
                if (targetKind == "letters" && !hasLetters) continue
                boxes.add(
                    rectToBox(
                        text = cleaned,
                        isNumber = hasDigits && !hasLetters,
                        rect = boxRect,
                        wF = wF,
                        hF = hF,
                        imgW = rotWidth,
                        imgH = rotHeight,
                        idx = boxes.size
                    )
                )
            }
        }
    }
    return boxes.take(18)
}

private fun rectToBox(
    text: String,
    isNumber: Boolean,
    rect: Rect,
    wF: Float,
    hF: Float,
    imgW: Int,
    imgH: Int,
    idx: Int
): OcrOverlayBox {
    return OcrOverlayBox(
        id = "${idx}_${text.hashCode()}",
        text = text,
        isNumber = isNumber,
        normLeft = (rect.left / wF).coerceIn(0f, 1f),
        normTop = (rect.top / hF).coerceIn(0f, 1f),
        normRight = (rect.right / wF).coerceIn(0f, 1f),
        normBottom = (rect.bottom / hF).coerceIn(0f, 1f),
        imgWidth = imgW,
        imgHeight = imgH
    )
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
