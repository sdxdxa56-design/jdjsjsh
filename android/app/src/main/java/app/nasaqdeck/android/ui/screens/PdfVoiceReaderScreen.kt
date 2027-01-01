package app.nasaqdeck.android.ui.screens

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.pdf.PdfRenderer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.nasaqdeck.android.data.NasaqStorage
import app.nasaqdeck.android.data.ResumeCheckpoint
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.pro.ProAiProviderRouter
import app.nasaqdeck.android.pro.ProAiStorage
import app.nasaqdeck.android.ui.theme.*
import com.googlecode.tesseract.android.TessBaseAPI
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.Normalizer
import java.util.Locale

private enum class ReaderSourceType { NONE, PDF, IMAGE }

/**
 * Reusable cached Tesseract engine so opening pages doesn't pay cold-start tessdata init repeatedly.
 */
private object ArabicOcrEngineCache {
    private val mutex = Mutex()
    private var tess: TessBaseAPI? = null
    private var initializedLangs: String? = null

    suspend fun warmup(context: Context) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                ensureTess(context.applicationContext)
            }
        }
    }

    suspend fun recognizeBitmap(context: Context, source: Bitmap): String {
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                val api = ensureTess(context.applicationContext) ?: return@withLock ""
                val prepared = preprocessForArabicOcr(source)
                runCatching {
                    api.setImage(prepared)
                    val text = api.getUTF8Text() ?: ""
                    if (prepared !== source) prepared.recycle()
                    text
                }.getOrElse { err ->
                    TempDiagnosticsInspector.logError("PDF_OCR", "OCR recognize failed", err)
                    if (prepared !== source) prepared.recycle()
                    ""
                }
            }
        }
    }

    private fun ensureTess(appContext: Context): TessBaseAPI? {
        if (tess != null && initializedLangs != null) return tess
        return runCatching {
            val tessDir = File(appContext.filesDir, "tessdata")
            if (!tessDir.exists()) tessDir.mkdirs()

            val langsToEnsure = listOf("ara", "eng")
            val availableLangs = mutableListOf<String>()

            for (lang in langsToEnsure) {
                val destFile = File(tessDir, "$lang.traineddata")
                if (!destFile.exists() || destFile.length() == 0L) {
                    runCatching {
                        appContext.assets.open("tessdata/$lang.traineddata").use { input ->
                            destFile.outputStream().use { output -> input.copyTo(output) }
                        }
                    }
                }
                if (destFile.exists() && destFile.length() > 0L) {
                    availableLangs.add(lang)
                }
            }

            if (availableLangs.isEmpty()) {
                TempDiagnosticsInspector.logWarn("PDF_OCR", "tessdata files not found in assets/tessdata")
                return null
            }

            val langStr = if (availableLangs.contains("ara") && availableLangs.contains("eng")) {
                "ara+eng"
            } else {
                availableLangs.first()
            }

            val engine = TessBaseAPI()
            val ok = engine.init(appContext.filesDir.absolutePath, langStr)
            if (!ok) {
                engine.recycle()
                TempDiagnosticsInspector.logError("PDF_OCR", "TessBaseAPI.init failed for $langStr")
                return null
            }
            engine.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
            tess = engine
            initializedLangs = langStr
            TempDiagnosticsInspector.log("PDF_OCR", "Tesseract Arabic OCR warmed up ($langStr)")
            engine
        }.getOrElse { err ->
            TempDiagnosticsInspector.logError("PDF_OCR", "Tesseract init error", err)
            null
        }
    }

    private fun preprocessForArabicOcr(src: Bitmap): Bitmap {
        // Scale down oversized bitmaps to ~1240px width for 3-4x faster mobile OCR while preserving Arabic diacritics/dots
        val maxDim = 1280
        val ratio = if (src.width > maxDim || src.height > maxDim) {
            minOf(maxDim.toFloat() / src.width, maxDim.toFloat() / src.height)
        } else {
            1f
        }
        val targetW = (src.width * ratio).toInt().coerceAtLeast(320)
        val targetH = (src.height * ratio).toInt().coerceAtLeast(320)

        val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val cm = ColorMatrix().apply {
            setSaturation(0f)
            // Boost contrast cleanly so scanned book backgrounds stay white and Arabic ink stays crisp black
            val contrast = 1.38f
            val translate = (-0.5f * contrast + 0.5f) * 255f
            postConcat(
                ColorMatrix(
                    floatArrayOf(
                        contrast, 0f, 0f, 0f, translate,
                        0f, contrast, 0f, 0f, translate,
                        0f, 0f, contrast, 0f, translate,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(cm)
        }
        canvas.drawBitmap(
            src,
            android.graphics.Rect(0, 0, src.width, src.height),
            android.graphics.Rect(0, 0, targetW, targetH),
            paint
        )
        return out
    }
}

@Composable
fun PdfVoiceReaderScreen(initialPdfUri: String? = null, initialPage: Int = 0) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var sourceUri by remember { mutableStateOf(initialPdfUri?.let { Uri.parse(it) }) }
    var sourceType by remember {
        mutableStateOf(if (initialPdfUri != null) ReaderSourceType.PDF else ReaderSourceType.NONE)
    }
    var currentPage by remember { mutableIntStateOf(initialPage) }
    var pageCount by remember { mutableIntStateOf(0) }
    var pageBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var pageText by remember { mutableStateOf("") }

    var reverseArabicOrder by remember { mutableStateOf(false) }
    var forceArabicOcr by remember { mutableStateOf(false) }
    var naturalFlowMode by remember { mutableStateOf(true) }
    var autoSpeakOnReady by remember { mutableStateOf(true) }
    var ocrBusy by remember { mutableStateOf(false) }
    var ocrUsedOnPage by remember { mutableStateOf(false) }

    // Natural human-like prosody defaults: keep pitch=1.00f so neural voices aren't distorted!
    var readingPreset by remember { mutableStateOf("human") } // human, calm, fast
    var speechRate by remember { mutableFloatStateOf(1.00f) }
    var speechPitch by remember { mutableFloatStateOf(1.00f) }
    var isSpeaking by remember { mutableStateOf(false) }
    var ttsReady by remember { mutableStateOf(false) }
    var arabicVoices by remember { mutableStateOf<List<Voice>>(emptyList()) }
    var selectedVoiceName by remember { mutableStateOf<String?>(null) }
    var activeChunkText by remember { mutableStateOf<String?>(null) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var smartBusy by remember { mutableStateOf(false) }
    var smartTitle by remember { mutableStateOf("") }
    var smartOutput by remember { mutableStateOf("") }
    var ideaQuery by remember { mutableStateOf("") }

    // Warm up Tesseract OCR models in background immediately when opening the reader tab
    LaunchedEffect(Unit) {
        ArabicOcrEngineCache.warmup(context)
    }

    val preferredEngine = remember {
        runCatching {
            context.packageManager.getPackageInfo("com.google.android.tts", 0)
            "com.google.android.tts"
        }.getOrNull()
    }

    val tts = remember {
        lateinit var ttsRef: TextToSpeech
        val onlineNow = isInternetAvailable(context)
        val listener = TextToSpeech.OnInitListener { status ->
            val ok = (status == TextToSpeech.SUCCESS)
            ttsReady = ok
            if (ok) {
                val detectedArabic = rankArabicVoices(ttsRef.voices, preferNetworkNeural = onlineNow)
                arabicVoices = detectedArabic
                val bestArabic = detectedArabic.firstOrNull { !it.name.endsWith("-language", ignoreCase = true) }
                    ?: detectedArabic.firstOrNull()
                if (bestArabic != null) {
                    ttsRef.voice = bestArabic
                    selectedVoiceName = bestArabic.name
                } else {
                    ttsRef.language = Locale("ar")
                }

                TempDiagnosticsInspector.log(
                    "PDF_TTS",
                    "TTS ready (engine=${preferredEngine ?: "system"}, online=$onlineNow, arabicVoices=${detectedArabic.size}, selected=${bestArabic?.name ?: "default"})"
                )
            } else {
                TempDiagnosticsInspector.logError("PDF_TTS", "TTS init failed (status=$status)")
            }
        }

        ttsRef = if (preferredEngine != null) {
            TextToSpeech(context, listener, preferredEngine)
        } else {
            TextToSpeech(context, listener)
        }

        ttsRef.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (utteranceId?.startsWith("chunk_") == true) {
                    isSpeaking = true
                }
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId == "chunk_end") {
                    isSpeaking = false
                    activeChunkText = null
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                handleTtsErrorFallback()
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                TempDiagnosticsInspector.logWarn("PDF_TTS", "Utterance error=$errorCode on voice=$selectedVoiceName")
                handleTtsErrorFallback()
            }

            private fun handleTtsErrorFallback() {
                // If an online neural voice timed out offline, fall back transparently to best local Arabic voice
                val currentVoice = arabicVoices.firstOrNull { it.name == selectedVoiceName }
                val localFallback = arabicVoices.firstOrNull {
                    !it.isNetworkConnectionRequired && !it.name.endsWith("-language", ignoreCase = true)
                }
                if (currentVoice?.isNetworkConnectionRequired == true && localFallback != null && pageText.isNotBlank()) {
                    selectedVoiceName = localFallback.name
                    ttsRef.voice = localFallback
                    statusMessage = "تعذر استخدام الصوت السحابي؛ تم التحويل تلقائياً للصوت العربي المحلي."
                    speakNaturalConnected(
                        tts = ttsRef,
                        rawText = pageText,
                        rate = speechRate,
                        pitch = speechPitch,
                        arabicVoices = arabicVoices,
                        preferredVoiceName = localFallback.name,
                        connectedFlow = naturalFlowMode,
                        onFirstParagraph = { activeChunkText = it }
                    )
                } else {
                    isSpeaking = false
                    activeChunkText = null
                }
            }
        })
        ttsRef
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                tts.stop()
                tts.shutdown()
            }
        }
    }

    val pdfPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            sourceUri = uri
            sourceType = ReaderSourceType.PDF
            currentPage = NasaqStorage.loadPdfPage(context, uri.toString())
            statusMessage = null
        }
    }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            sourceUri = uri
            sourceType = ReaderSourceType.IMAGE
            currentPage = 0
            pageCount = 1
            statusMessage = null
        }
    }

    LaunchedEffect(sourceUri, sourceType, currentPage, reverseArabicOrder, forceArabicOcr) {
        val uri = sourceUri ?: return@LaunchedEffect
        if (sourceType == ReaderSourceType.NONE) return@LaunchedEffect

        tts.stop()
        isSpeaking = false
        activeChunkText = null
        ocrBusy = true
        val startMs = System.currentTimeMillis()

        runCatching {
            if (sourceType == ReaderSourceType.IMAGE) {
                val imgBmp = withContext(Dispatchers.IO) { decodeSampledBitmap(context, uri, 1600) }
                if (imgBmp == null) {
                    statusMessage = "تعذر فتح الصورة المختارة."
                    return@runCatching
                }
                pageBitmap = imgBmp
                pageCount = 1
                val ocrRaw = ArabicOcrEngineCache.recognizeBitmap(context, imgBmp)
                val clean = normalizeArabicText(ocrRaw, reverseArabicLineOrder = reverseArabicOrder)
                ocrUsedOnPage = true
                pageText = clean
                val elapsed = System.currentTimeMillis() - startMs

                statusMessage = if (clean.isNotBlank()) {
                    "تم استخراج النص من الصورة (${elapsed / 1000.0} ث) ✓"
                } else {
                    "لم يظهر نص عربي واضح في الصورة؛ جرّب صورة أوضح أو أضف النص هنا."
                }
                TempDiagnosticsInspector.log(
                    "IMAGE_READER",
                    "Image OCR done in ${elapsed}ms: chars=${clean.length}, arabic=${containsArabicScript(clean)}, sample='${clean.replace('\n', ' ').take(48)}'"
                )
            } else {
                // PDF mode
                val extraction = withContext(Dispatchers.IO) {
                    var renderedBmp: Bitmap? = null
                    var totalPages = 0
                    val pfd: ParcelFileDescriptor? = context.contentResolver.openFileDescriptor(uri, "r")
                    pfd?.use { descriptor ->
                        PdfRenderer(descriptor).use { renderer ->
                            totalPages = renderer.pageCount
                            val safePage = currentPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
                            renderer.openPage(safePage).use { page ->
                                val scale = (1280f / page.width.coerceAtLeast(1)).coerceIn(1.2f, 2.2f)
                                val targetW = (page.width * scale).toInt().coerceIn(720, 1440)
                                val targetH = (page.height * scale).toInt().coerceIn(900, 2100)
                                val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                                bmp.eraseColor(android.graphics.Color.WHITE)
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                renderedBmp = bmp
                            }
                        }
                    }

                    var rawStripperText = ""
                    if (!forceArabicOcr) {
                        context.contentResolver.openInputStream(uri)?.use { stream ->
                            PDDocument.load(stream).use { doc ->
                                val safePageNum = (currentPage + 1).coerceIn(1, doc.numberOfPages.coerceAtLeast(1))
                                val stripper = PDFTextStripper().apply {
                                    sortByPosition = true
                                    suppressDuplicateOverlappingText = true
                                    startPage = safePageNum
                                    endPage = safePageNum
                                }
                                rawStripperText = stripper.getText(doc)
                            }
                        }
                    }

                    Triple(renderedBmp, totalPages, rawStripperText)
                }

                val renderedBmp = extraction.first
                pageCount = extraction.second
                pageBitmap = renderedBmp

                val normalizedStripper = normalizeArabicText(
                    raw = extraction.third,
                    reverseArabicLineOrder = reverseArabicOrder
                )
                val shouldRunOcr = forceArabicOcr ||
                    normalizedStripper.isBlank() ||
                    looksLikeBrokenArabicFont(normalizedStripper)

                var finalText = normalizedStripper
                var usedOcr = false
                if (shouldRunOcr && renderedBmp != null) {
                    val ocrRaw = ArabicOcrEngineCache.recognizeBitmap(context, renderedBmp)
                    val ocrClean = normalizeArabicText(ocrRaw, reverseArabicLineOrder = false)
                    if (ocrClean.isNotBlank()) {
                        finalText = ocrClean
                        usedOcr = true
                    }
                }

                ocrUsedOnPage = usedOcr
                pageText = finalText
                val elapsed = System.currentTimeMillis() - startMs

                statusMessage = when {
                    usedOcr -> "تم استخراج النص العربي من الصفحة (${elapsed / 1000.0} ث) ✓"
                    finalText.isBlank() -> "تعذر استخراج نص تلقائياً من هذه الصفحة؛ جرّب تفعيل OCR العربي أو افتح صورة الصفحة."
                    else -> "الصفحة جاهزة للقراءة الفورية (${elapsed / 1000.0} ث)"
                }

                TempDiagnosticsInspector.log(
                    "PDF_READER",
                    "Page ${currentPage + 1} (${elapsed}ms): stripperChars=${normalizedStripper.length}, ocr=$usedOcr, finalChars=${finalText.length}, arabic=${containsArabicScript(finalText)}, sample='${finalText.replace('\n', ' ').take(48)}'"
                )

                NasaqStorage.savePdfPage(context, uri.toString(), currentPage)
                NasaqStorage.saveCheckpoint(
                    context,
                    ResumeCheckpoint("pdf", uri.lastPathSegment ?: "كتاب PDF", uri.toString(), 0L, currentPage)
                )
            }

            if (autoSpeakOnReady && ttsReady && pageText.isNotBlank()) {
                speakNaturalConnected(
                    tts = tts,
                    rawText = pageText,
                    rate = speechRate,
                    pitch = speechPitch,
                    arabicVoices = arabicVoices,
                    preferredVoiceName = selectedVoiceName,
                    connectedFlow = naturalFlowMode,
                    onFirstParagraph = { activeChunkText = it }
                )
                isSpeaking = true
            }
        }.onFailure { err ->
            TempDiagnosticsInspector.logError("PDF_READER", "Error loading book/image", err)
            statusMessage = "تعذر فتح المحتوى: ${err.localizedMessage}"
        }
        ocrBusy = false
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("القارئ العربي السريع (كتب PDF والصور)", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Text(
                    "يقرأ الصور وملفات PDF العربية بأسلوب طبيعي متصل بدون تقطيع الكلام.",
                    color = NasaqMuted,
                    fontSize = 12.sp
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { pdfPicker.launch(arrayOf("application/pdf")) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.MenuBook, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("رفع PDF", fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = { imagePicker.launch("image/*") },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Image, null, Modifier.size(18.dp), tint = NasaqGold)
                        Spacer(Modifier.width(6.dp))
                        Text("قراءة صورة صفحة", fontSize = 12.sp, color = NasaqGold)
                    }
                }
            }
        }

        if (ttsReady && arabicVoices.isEmpty()) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF2B1F0A))) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "لم يتم العثور على حزمة صوت عربي في محرك النطق بهاتفك",
                            color = NasaqGold,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                        Text(
                            "لتسمع الكتب والصور العربية بصوت بشري طبيعي، ثبّت حزمة الصوت العربي من Google Speech.",
                            color = Color(0xFFE2E8F0),
                            fontSize = 12.sp
                        )
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            }
                        ) {
                            Text("تثبيت حزمة الصوت العربي الآن", color = NasaqGold)
                        }
                    }
                }
            }
        }

        if (sourceUri == null) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = NasaqSurface)) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(Icons.Default.RecordVoiceOver, null, tint = NasaqGold, modifier = Modifier.size(44.dp))
                        Text(
                            "اختر كتاب PDF أو صورة صفحة عربية ليقرأها لك فوراً بصوت واضح متصل.",
                            color = NasaqMuted,
                            fontSize = 13.sp
                        )
                        OutlinedButton(
                            enabled = ttsReady,
                            onClick = {
                                val demo = "مرحباً بك في القارئ العربي المتصل. يمكنك الآن فتح أي كتاب أو صورة صفحة مكتوبة بالعربية، وسيقوم التطبيق باستخراج النص وقراءته بتدفق بشري سلس بدون تقطيع الكلمات."
                                pageText = demo
                                speakNaturalConnected(
                                    tts = tts,
                                    rawText = demo,
                                    rate = speechRate,
                                    pitch = speechPitch,
                                    arabicVoices = arabicVoices,
                                    preferredVoiceName = selectedVoiceName,
                                    connectedFlow = naturalFlowMode,
                                    onFirstParagraph = { activeChunkText = it }
                                )
                                isSpeaking = true
                            }
                        ) {
                            Icon(Icons.Default.PlayArrow, null, Modifier.size(16.dp), tint = NasaqTeal)
                            Spacer(Modifier.width(6.dp))
                            Text("تجربة نبرة الصوت العربي الآن", color = NasaqTeal, fontSize = 12.sp)
                        }
                    }
                }
            }
        } else {
            item {
                pageBitmap?.let { bmp ->
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "عرض الصفحة",
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 190.dp, max = 310.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color.White)
                    )
                }
            }

            if (ocrBusy) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = NasaqTeal)
                        Spacer(Modifier.width(8.dp))
                        Text("جاري التعرّف السريع على النص العربي...", color = NasaqTeal, fontSize = 12.sp)
                    }
                }
            }

            item {
                Card(colors = CardDefaults.cardColors(containerColor = NasaqSurface)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (sourceType == ReaderSourceType.PDF) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                IconButton(
                                    enabled = currentPage > 0,
                                    onClick = { currentPage-- }
                                ) { Icon(Icons.Default.SkipPrevious, "الصفحة السابقة") }

                                Text(
                                    "صفحة ${currentPage + 1} من ${pageCount.coerceAtLeast(1)}",
                                    fontWeight = FontWeight.Bold
                                )

                                IconButton(
                                    enabled = currentPage + 1 < pageCount,
                                    onClick = { currentPage++ }
                                ) { Icon(Icons.Default.SkipNext, "الصفحة التالية") }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    if (ocrUsedOnPage) "وضع القراءة البصرية (OCR نشط ✓)"
                                    else "إجبار القراءة البصرية للصفحات المصوّرة",
                                    fontSize = 12.sp,
                                    color = if (forceArabicOcr || ocrUsedOnPage) NasaqTeal else NasaqGold
                                )
                                Switch(
                                    checked = forceArabicOcr,
                                    onCheckedChange = { forceArabicOcr = it }
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("تشغيل القراءة تلقائياً فور تجهيز الصفحة:", fontSize = 12.sp, color = NasaqMuted)
                            Switch(checked = autoSpeakOnReady, onCheckedChange = { autoSpeakOnReady = it })
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("دمج الجُمل المتصل (يمنع تقطيع الكلام):", fontSize = 12.sp, color = NasaqTeal)
                            Switch(checked = naturalFlowMode, onCheckedChange = { naturalFlowMode = it })
                        }

                        Text("أسلوب الإلقاء البشري:", fontSize = 12.sp, color = NasaqGold, fontWeight = FontWeight.Bold)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(
                                Triple("human", "شرح طبيعي متصل", 1.00f to 1.00f),
                                Triple("calm", "تلاوة متأنية", 0.90f to 0.99f),
                                Triple("fast", "مراجعة نشطة", 1.16f to 1.02f)
                            ).forEach { (id, label, tuning) ->
                                FilterChip(
                                    selected = readingPreset == id,
                                    onClick = {
                                        readingPreset = id
                                        speechRate = tuning.first
                                        speechPitch = tuning.second
                                    },
                                    label = { Text(label, fontSize = 11.sp) }
                                )
                            }
                        }

                        if (arabicVoices.isNotEmpty()) {
                            Text("اختيار الصوت العربي (${arabicVoices.size} متاح):", fontSize = 12.sp, color = NasaqMuted)
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                items(arabicVoices.take(8)) { v ->
                                    val selected = v.name == selectedVoiceName
                                    Surface(
                                        color = if (selected) NasaqTeal.copy(alpha = 0.22f) else NasaqSurfaceAlt,
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier
                                            .border(
                                                1.dp,
                                                if (selected) NasaqTeal else Color(0xFF26334D),
                                                RoundedCornerShape(10.dp)
                                            )
                                            .clickable {
                                                selectedVoiceName = v.name
                                                tts.voice = v
                                                TempDiagnosticsInspector.log("PDF_TTS", "Selected Arabic voice: ${v.name}")
                                            }
                                    ) {
                                        Text(
                                            text = friendlyArabicVoiceLabel(v),
                                            color = if (selected) NasaqTeal else Color.White,
                                            fontSize = 11.sp,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                        )
                                    }
                                }
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = ttsReady && pageText.isNotBlank() && !ocrBusy,
                                onClick = {
                                    speakNaturalConnected(
                                        tts = tts,
                                        rawText = pageText,
                                        rate = speechRate,
                                        pitch = speechPitch,
                                        arabicVoices = arabicVoices,
                                        preferredVoiceName = selectedVoiceName,
                                        connectedFlow = naturalFlowMode,
                                        onFirstParagraph = { activeChunkText = it }
                                    )
                                    isSpeaking = true
                                    TempDiagnosticsInspector.log(
                                        "PDF_SPEAK",
                                        "Started fluent speaking (chars=${pageText.length}, arabic=${containsArabicScript(pageText)}, voice=$selectedVoiceName)"
                                    )
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.VolumeUp, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (isSpeaking) "إعادة القراءة المتصلة" else "استمع الآن بسلاسة")
                            }

                            OutlinedButton(
                                onClick = {
                                    tts.stop()
                                    isSpeaking = false
                                    activeChunkText = null
                                }
                            ) {
                                Icon(Icons.Default.Stop, null, Modifier.size(18.dp))
                                Text("إيقاف")
                            }
                        }

                        Text(
                            "السرعة: ${String.format(Locale.US, "%.2fx", speechRate)} · النبرة: ${String.format(Locale.US, "%.2f", speechPitch)}",
                            fontSize = 12.sp,
                            color = NasaqMuted
                        )
                        Slider(
                            value = speechRate,
                            onValueChange = { speechRate = it },
                            valueRange = 0.70f..1.55f
                        )
                        Slider(
                            value = speechPitch,
                            onValueChange = { speechPitch = it },
                            valueRange = 0.85f..1.15f
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("عكس ترتيب الحروف (لبعض ملفات PDF القديمة):", fontSize = 11.sp, color = NasaqMuted)
                            Switch(
                                checked = reverseArabicOrder,
                                onCheckedChange = { reverseArabicOrder = it }
                            )
                        }

                        statusMessage?.let { msg ->
                            Text(msg, color = NasaqTeal, fontSize = 12.sp)
                        }

                        activeChunkText?.let { chunk ->
                            Text(
                                "يُقرأ الآن: ${chunk.take(120)}...",
                                color = NasaqGold,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }

                        OutlinedTextField(
                            value = pageText,
                            onValueChange = { pageText = it },
                            label = { Text("النص المستخرج (عربي / إنجليزي)") },
                            maxLines = 7,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }

            // Smart Arabic PDF Assistant Card
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF0E1B2E)),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, NasaqTeal.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "✨ قارئ PDF الذكي العربي",
                            color = NasaqTeal,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                        val runSmartAction: (String, String, String) -> Unit = { title, instruction, fallbackMode ->
                            val cleanText = pageText.trim()
                            if (cleanText.isBlank()) {
                                smartTitle = title
                                smartOutput = "لا يوجد نص مستخرج في هذه الصفحة بعد."
                            } else {
                                smartBusy = true
                                smartTitle = title
                                smartOutput = "جاري المعالجة..."
                                scope.launch {
                                    val aiRes = withContext(Dispatchers.IO) {
                                        ProAiProviderRouter.generate(
                                            context = context,
                                            preferredModel = ProAiStorage.getSelectedModel(context),
                                            systemInstruction = "أنت مساعد قراءة PDF عربي خبير. أجب بالعربية الواضحة والمنظمة وبإيجاز دقيق دون اختراع معلومات غير موجودة بالنص.",
                                            userPrompt = "$instruction\n\n---\n${cleanText.take(6500)}",
                                            temperature = 0.2,
                                            maxOutputTokens = 1100
                                        )
                                    }
                                    smartOutput = if (aiRes.ok && aiRes.replyText.isNotBlank()) {
                                        aiRes.replyText
                                    } else {
                                        // Clean offline extractive fallback when offline or no AI key configured
                                        val sents = cleanText.split(Regex("[.\\n؟!]+"))
                                            .map { it.trim() }.filter { it.length > 18 }
                                        when (fallbackMode) {
                                            "table" -> cleanText.lines()
                                                .filter { it.contains("\t") || it.contains("|") || Regex("\\s{2,}").containsMatchIn(it) }
                                                .take(25).joinToString("\n").ifBlank { "لم يُعثر على بنية جدول واضحة محلياً (أضف مفتاح AI للتحليل الذكي)." }
                                            "cards" -> sents.take(6).mapIndexed { i, s ->
                                                "س${i + 1}: ماذا يوضح النص حول «${s.take(40)}»؟\nج: $s"
                                            }.joinToString("\n\n").ifBlank { cleanText.take(400) }
                                            else -> "ملخص محلي سريع (بدون إنترنت/مفتاح):\n" + sents.take(5).joinToString("\n• ", prefix = "• ")
                                        }
                                    }
                                    smartBusy = false
                                }
                            }
                        }

                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            item {
                                FilledTonalButton(
                                    enabled = !smartBusy && pageText.isNotBlank(),
                                    onClick = { runSmartAction("ملخص الصفحة ${currentPage + 1}", "لخّص أهم أفكار هذه الصفحة في نقاط عربية واضحة:", "summary") },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) { Text("لخّص الصفحة", fontSize = 11.sp) }
                            }
                            item {
                                FilledTonalButton(
                                    enabled = !smartBusy && pageText.isNotBlank(),
                                    onClick = { runSmartAction("ترجمة (عربي ↔ إنجليزي)", "ترجم النص التالي بدقة طبيعية (إذا كان عربياً ترجمه للإنجليزية، وإذا كان إنجليزياً أو مختلطاً ترجمه للعربية):", "summary") },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) { Text("ترجم", fontSize = 11.sp) }
                            }
                            item {
                                FilledTonalButton(
                                    enabled = !smartBusy && pageText.isNotBlank(),
                                    onClick = { runSmartAction("استخراج الجداول", "استخرج أي جداول أو قوائم بيانات من هذا النص ونسّقها كجدول Markdown واضح:", "table") },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) { Text("استخرج جدول", fontSize = 11.sp) }
                            }
                            item {
                                FilledTonalButton(
                                    enabled = !smartBusy && pageText.isNotBlank(),
                                    onClick = { runSmartAction("بطاقات مراجعة", "أنشئ 4 إلى 6 بطاقات مراجعة للمذاكرة (سؤال وجواب) مستخلصة من أهم حقائق هذه الصفحة:", "cards") },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) { Text("بطاقات مراجعة", fontSize = 11.sp) }
                            }
                        }

                        // Multi-page semantic / keyword idea search inside entire PDF
                        if (sourceType == ReaderSourceType.PDF && sourceUri != null) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedTextField(
                                    value = ideaQuery,
                                    onValueChange = { ideaQuery = it },
                                    placeholder = { Text("ابحث عن فكرة داخل الكتاب...", fontSize = 11.sp) },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                Button(
                                    enabled = !smartBusy && ideaQuery.isNotBlank(),
                                    onClick = {
                                        val q = ideaQuery.trim()
                                        val pdfUri = sourceUri ?: return@Button
                                        smartBusy = true
                                        smartTitle = "بحث عن فكرة: $q"
                                        smartOutput = "جاري فحص صفحات PDF..."
                                        scope.launch {
                                            val result = withContext(Dispatchers.IO) {
                                                val terms = q.lowercase().split(Regex("\\s+")).filter { it.length >= 2 }
                                                val hits = mutableListOf<Pair<Int, String>>()
                                                runCatching {
                                                    context.contentResolver.openInputStream(pdfUri)?.use { ins ->
                                                        PDDocument.load(ins).use { doc ->
                                                            val stripper = PDFTextStripper()
                                                            val maxScan = doc.numberOfPages.coerceAtMost(80)
                                                            for (p in 1..maxScan) {
                                                                stripper.startPage = p
                                                                stripper.endPage = p
                                                                val txt = stripper.getText(doc).orEmpty()
                                                                val low = txt.lowercase()
                                                                val score = terms.count { low.contains(it) }
                                                                if (score > 0) {
                                                                    val matchIdx = terms.mapNotNull { low.indexOf(it).takeIf { i -> i >= 0 } }.minOrNull() ?: 0
                                                                    val snippet = txt.substring((matchIdx - 45).coerceAtLeast(0), (matchIdx + 140).coerceAtMost(txt.length))
                                                                        .replace('\n', ' ').trim()
                                                                    hits.add(score to "ص$p: ...$snippet...")
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                                if (hits.isEmpty()) "لم يُعثر على تطابق مباشر لعبارة «$q» في أول 80 صفحة."
                                                else hits.sortedByDescending { it.first }.take(12).joinToString("\n\n") { it.second }
                                            }
                                            smartOutput = result
                                            smartBusy = false
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                                ) {
                                    Icon(Icons.Default.Search, null, Modifier.size(16.dp))
                                }
                            }
                        }

                        if (smartBusy) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = NasaqTeal)
                        }
                        if (smartOutput.isNotBlank()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFF0A1220))
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(smartTitle, color = NasaqGold, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    TextButton(
                                        enabled = ttsReady && smartOutput.isNotBlank(),
                                        onClick = {
                                            speakNaturalConnected(
                                                tts = tts,
                                                rawText = smartOutput,
                                                rate = speechRate,
                                                pitch = speechPitch,
                                                arabicVoices = arabicVoices,
                                                preferredVoiceName = selectedVoiceName,
                                                connectedFlow = naturalFlowMode,
                                                onFirstParagraph = { activeChunkText = it }
                                            )
                                            isSpeaking = true
                                        },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                                    ) {
                                        Icon(Icons.Default.VolumeUp, null, Modifier.size(15.dp), tint = NasaqTeal)
                                        Spacer(Modifier.width(4.dp))
                                        Text("اقرأ بصوت عالٍ", fontSize = 10.5.sp, color = NasaqTeal)
                                    }
                                }
                                Text(smartOutput, color = Color(0xFFE2E8F0), fontSize = 12.sp, lineHeight = 19.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun isInternetAvailable(context: Context): Boolean {
    return runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } else {
            @Suppress("DEPRECATION")
            cm.activeNetworkInfo?.isConnected == true
        }
    }.getOrDefault(false)
}

private fun rankArabicVoices(voices: Set<Voice>?, preferNetworkNeural: Boolean): List<Voice> {
    if (voices.isNullOrEmpty()) return emptyList()
    return voices
        .filter { it.locale.language.equals("ar", ignoreCase = true) }
        .sortedWith(
            compareByDescending<Voice> { !it.name.endsWith("-language", ignoreCase = true) }
                // Google's Neural/Wavenet Arabic voices (most natural human timbre) use network when internet is active
                .thenByDescending { if (preferNetworkNeural) it.isNetworkConnectionRequired else !it.isNetworkConnectionRequired }
                .thenByDescending { it.quality }
                .thenBy { it.latency }
                .thenBy { it.name }
        )
}

private fun decodeSampledBitmap(context: Context, uri: Uri, maxDim: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    var sample = 1
    while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
        sample *= 2
    }
    val opts = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    return context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
}

private fun containsArabicScript(text: String): Boolean {
    return text.any { ch ->
        ch in '\u0600'..'\u06FF' ||
            ch in '\u0750'..'\u077F' ||
            ch in '\uFB50'..'\uFDFF' ||
            ch in '\uFE70'..'\uFEFF'
    }
}

private fun looksLikeBrokenArabicFont(text: String): Boolean {
    if (text.isBlank()) return true
    if (containsArabicScript(text)) return false
    val nonSpace = text.filterNot { it.isWhitespace() }
    if (nonSpace.isEmpty()) return true
    val cleanAsciiWordChars = nonSpace.count { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
    val weirdChars = nonSpace.count { it.code > 127 || it in "^~`|\\{}[]<>@#$%*+=_" }
    val ratioClean = cleanAsciiWordChars.toFloat() / nonSpace.length
    val ratioWeird = weirdChars.toFloat() / nonSpace.length
    return ratioWeird > 0.12f || ratioClean < 0.55f
}

private fun normalizeArabicText(raw: String, reverseArabicLineOrder: Boolean): String {
    if (raw.isBlank()) return ""
    // Convert Unicode Arabic Presentation Forms back to standard contextual letters and strip invisible control glyphs
    val text = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        .replace(Regex("[\u200B-\u200F\u202A-\u202E\u2066-\u2069\u0640]"), "")
        .replace(Regex("[|\\[\\]{}<>_~^•▪▫◆◇]+"), " ")
        .replace("\r\n", "\n")

    val processedLines = text.lines().mapNotNull { line ->
        val trimmed = line.trim().replace(Regex(" {2,}"), " ")
        // Drop standalone noise/page numbers like "12" or "---"
        if (trimmed.isEmpty() || trimmed.matches(Regex("^[-–—*•\\d\\s/]{1,6}$"))) {
            null
        } else if (reverseArabicLineOrder && containsArabicScript(trimmed)) {
            trimmed.reversed()
        } else {
            trimmed
        }
    }

    val sb = StringBuilder()
    for (line in processedLines) {
        if (sb.isNotEmpty()) {
            val prevChar = sb[sb.length - 1]
            val isSentenceEnd = prevChar in charArrayOf('.', '!', '؟', '?')
            sb.append(if (isSentenceEnd) "\n" else " ")
        }
        sb.append(line)
    }
    return sb.toString()
        .replace(Regex(" {2,}"), " ")
        .trim()
}

/**
 * Formats extracted text into natural flowing prose so Android TTS preserves human breath & intonation
 * without breaking every single word or inserting stuttering audio restarts.
 */
private fun formatNaturalArabicFlow(rawText: String, connectedFlow: Boolean): List<String> {
    val cleaned = rawText
        .replace(Regex("[\u064B-\u0652]"), "") // Remove noisy OCR diacritic misreads that distort pronunciation
        .replace(Regex("\\(\\s*([^)]{1,40})\\s*\\)"), "، $1، ")
        .replace(Regex("[;؛:]"), if (connectedFlow) "،" else ".")
        .replace(Regex("\\s*\n+\\s*"), if (connectedFlow) "، " else ".\n")
        .replace(Regex("[،,]{2,}"), "،")
        .replace(Regex(" {2,}"), " ")
        .trim()

    if (cleaned.isEmpty()) return emptyList()

    // Group into long natural blocks (~850 chars max) split ONLY on real sentence ends so speech is never choppy
    val sentences = cleaned.split(Regex("""(?<=[.!؟?])\s+"""))
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    val blocks = mutableListOf<String>()
    val current = StringBuilder()
    for (s in sentences) {
        if (current.length + s.length + 1 > 850 && current.isNotEmpty()) {
            blocks.add(current.toString().trim())
            current.clear()
        }
        if (current.isNotEmpty()) current.append(' ')
        current.append(s)
    }
    if (current.isNotEmpty()) {
        blocks.add(current.toString().trim())
    }
    return blocks.ifEmpty { listOf(cleaned.take(3500)) }
}

private fun speakNaturalConnected(
    tts: TextToSpeech,
    rawText: String,
    rate: Float,
    pitch: Float,
    arabicVoices: List<Voice>,
    preferredVoiceName: String?,
    connectedFlow: Boolean,
    onFirstParagraph: (String) -> Unit
) {
    tts.stop()
    val hasArabic = containsArabicScript(rawText)
    if (hasArabic) {
        val chosen = arabicVoices.firstOrNull { it.name == preferredVoiceName }
            ?: arabicVoices.firstOrNull { !it.name.endsWith("-language", ignoreCase = true) }
            ?: arabicVoices.firstOrNull()
        if (chosen != null) {
            tts.voice = chosen
        } else {
            tts.language = Locale("ar")
        }
    } else {
        tts.language = Locale.US
    }

    tts.setSpeechRate(rate)
    tts.setPitch(pitch)

    val blocks = formatNaturalArabicFlow(rawText, connectedFlow)
    if (blocks.isEmpty()) return

    onFirstParagraph(blocks.first())

    // Queue blocks cleanly without playSilentUtterance so the audio synthesizer never breaks word flow
    blocks.forEachIndexed { idx, block ->
        val queueMode = if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val isLast = idx == blocks.lastIndex
        val uttId = if (isLast) "chunk_end" else "chunk_$idx"
        tts.speak(block.take(3500), queueMode, null, uttId)
    }
}

private fun friendlyArabicVoiceLabel(v: Voice): String {
    val country = when (v.locale.country.uppercase(Locale.US)) {
        "SA" -> "السعودية"
        "EG" -> "مصر"
        "AE" -> "الإمارات"
        "JO" -> "الأردن"
        "LB" -> "لبنان"
        else -> "فصحى"
    }
    val typeTag = if (v.isNetworkConnectionRequired) "طبيعي HD" else "محلي"
    val suffix = v.name.substringAfterLast("-").take(5)
    return "$country · $typeTag ($suffix)"
}
