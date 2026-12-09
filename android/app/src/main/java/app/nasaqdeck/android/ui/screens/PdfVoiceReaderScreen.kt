package app.nasaqdeck.android.ui.screens

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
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
import app.nasaqdeck.android.ui.theme.*
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.Normalizer
import java.util.Locale

@Composable
fun PdfVoiceReaderScreen(initialPdfUri: String? = null, initialPage: Int = 0) {
    val context = LocalContext.current
    var pdfUri by remember { mutableStateOf(initialPdfUri?.let { Uri.parse(it) }) }
    var currentPage by remember { mutableIntStateOf(initialPage) }
    var pageCount by remember { mutableIntStateOf(0) }
    var pageBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var pageText by remember { mutableStateOf("") }
    var reverseArabicOrder by remember { mutableStateOf(false) }

    // Explainer-style voice tuning (warm, calm teacher-like defaults)
    var readingPreset by remember { mutableStateOf("explainer") } // explainer, story, fast
    var speechRate by remember { mutableFloatStateOf(0.94f) }
    var speechPitch by remember { mutableFloatStateOf(0.96f) }
    var isSpeaking by remember { mutableStateOf(false) }
    var ttsReady by remember { mutableStateOf(false) }
    var arabicVoices by remember { mutableStateOf<List<Voice>>(emptyList()) }
    var selectedVoiceName by remember { mutableStateOf<String?>(null) }
    var activeChunkText by remember { mutableStateOf<String?>(null) }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    val preferredEngine = remember {
        runCatching {
            context.packageManager.getPackageInfo("com.google.android.tts", 0)
            "com.google.android.tts"
        }.getOrNull()
    }

    val tts = remember {
        lateinit var engine: TextToSpeech
        val listener = TextToSpeech.OnInitListener { status ->
            val ok = (status == TextToSpeech.SUCCESS)
            ttsReady = ok
            if (ok) {
                val detectedArabic = runCatching {
                    engine.voices
                        ?.filter { it.locale.language.equals("ar", ignoreCase = true) }
                        ?.sortedWith(
                            compareByDescending<Voice> { it.quality }
                                .thenBy { it.isNetworkConnectionRequired }
                                .thenBy { it.name }
                        )
                        ?: emptyList()
                }.getOrDefault(emptyList())

                arabicVoices = detectedArabic
                val bestArabic = detectedArabic.firstOrNull()
                if (bestArabic != null) {
                    engine.voice = bestArabic
                    selectedVoiceName = bestArabic.name
                } else {
                    engine.language = Locale("ar")
                }

                TempDiagnosticsInspector.log(
                    "PDF_TTS",
                    "TTS ready (engine=${preferredEngine ?: "system"}, arabicVoices=${detectedArabic.size}, selected=${bestArabic?.name ?: "default"})"
                )
            } else {
                TempDiagnosticsInspector.logError("PDF_TTS", "TTS init failed (status=$status)")
            }
        }

        engine = if (preferredEngine != null) {
            TextToSpeech(context, listener, preferredEngine)
        } else {
            TextToSpeech(context, listener)
        }

        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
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
                isSpeaking = false
                activeChunkText = null
            }
        })
        engine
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
            pdfUri = uri
            currentPage = NasaqStorage.loadPdfPage(context, uri.toString())
            statusMessage = null
        }
    }

    LaunchedEffect(pdfUri, currentPage, reverseArabicOrder) {
        val uri = pdfUri ?: return@LaunchedEffect
        tts.stop()
        isSpeaking = false
        activeChunkText = null

        withContext(Dispatchers.IO) {
            runCatching {
                val pfd: ParcelFileDescriptor? = context.contentResolver.openFileDescriptor(uri, "r")
                pfd?.use { descriptor ->
                    PdfRenderer(descriptor).use { renderer ->
                        pageCount = renderer.pageCount
                        val safePage = currentPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
                        renderer.openPage(safePage).use { page ->
                            val bmp = Bitmap.createBitmap(page.width * 2, page.height * 2, Bitmap.Config.ARGB_8888)
                            bmp.eraseColor(android.graphics.Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            pageBitmap = bmp
                        }
                    }
                }

                var extracted = ""
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    PDDocument.load(stream).use { doc ->
                        val safePageNum = (currentPage + 1).coerceIn(1, doc.numberOfPages.coerceAtLeast(1))
                        val stripper = PDFTextStripper().apply {
                            sortByPosition = true
                            suppressDuplicateOverlappingText = true
                            startPage = safePageNum
                            endPage = safePageNum
                        }
                        extracted = normalizeArabicPdfText(
                            raw = stripper.getText(doc),
                            reverseArabicLineOrder = reverseArabicOrder
                        )
                    }
                }

                pageText = extracted
                statusMessage = if (extracted.isBlank()) {
                    "تنبيه: هذه الصفحة مصوّرة كصورة بدون طبقة نص قابلة للاستخراج؛ يمكنك لصق نصها في المربع أدناه لقراءته صوتياً."
                } else null

                TempDiagnosticsInspector.log(
                    "PDF_READER",
                    "Page ${currentPage + 1} extracted chars=${extracted.length}, arabic=${containsArabicScript(extracted)}"
                )

                NasaqStorage.savePdfPage(context, uri.toString(), currentPage)
                NasaqStorage.saveCheckpoint(
                    context,
                    ResumeCheckpoint("pdf", uri.lastPathSegment ?: "كتاب PDF", uri.toString(), 0L, currentPage)
                )
            }.onFailure { err ->
                TempDiagnosticsInspector.logError("PDF_READER", "Error rendering/extracting PDF", err)
                statusMessage = "تعذر فتح هذه الصفحة: ${err.localizedMessage}"
            }
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("قارئ كتب PDF العربي بالصوت الطبيعي", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text("يدعم العربية والإنجليزية بأسلوب الشرح الهادئ بدون إنترنت", color = NasaqMuted, fontSize = 12.sp)
                }
                Button(onClick = { pdfPicker.launch(arrayOf("application/pdf")) }) {
                    Icon(Icons.Default.MenuBook, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("رفع PDF")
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
                            "لتسمع الكتب العربية بصوت بشري واضح، ثبّت حزمة الصوت العربي من Google Speech.",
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
                            Text("تثبيت/تنزيل حزمة الصوت العربي الآن", color = NasaqGold)
                        }
                    }
                }
            }
        }

        if (pdfUri == null) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = NasaqSurface)) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(Icons.Default.MenuBook, null, tint = NasaqGold, modifier = Modifier.size(44.dp))
                        Spacer(Modifier.height(10.dp))
                        Text("اختر أي كتاب PDF عربي أو إنجليزي من جهازك ليقرأه لك بأسلوب الشرح الواضح.", color = NasaqMuted)
                    }
                }
            }
        } else {
            item {
                pageBitmap?.let { bmp ->
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "صفحة PDF",
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 210.dp, max = 330.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color.White)
                    )
                }
            }

            item {
                Card(colors = CardDefaults.cardColors(containerColor = NasaqSurface)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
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

                        // Voice Style Presets ("كأنه واحد يشرح لك")
                        Text("أسلوب الإلقاء الصوتي:", fontSize = 12.sp, color = NasaqGold, fontWeight = FontWeight.Bold)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(
                                Triple("explainer", "أسلوب الشرح", 0.94f to 0.96f),
                                Triple("story", "سرد هادئ", 0.88f to 0.92f),
                                Triple("fast", "مراجعة سريعة", 1.18f to 1.00f)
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

                        // Arabic Voice selector when multiple voices exist on the device
                        if (arabicVoices.isNotEmpty()) {
                            Text("اختيار نبرة الصوت العربي (${arabicVoices.size} متاح):", fontSize = 12.sp, color = NasaqMuted)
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
                                enabled = ttsReady && pageText.isNotBlank(),
                                onClick = {
                                    speakExplainerStyle(
                                        tts = tts,
                                        rawText = pageText,
                                        rate = speechRate,
                                        pitch = speechPitch,
                                        arabicVoices = arabicVoices,
                                        preferredVoiceName = selectedVoiceName,
                                        pauseMs = if (readingPreset == "fast") 140L else 360L,
                                        onFirstChunk = { first -> activeChunkText = first }
                                    )
                                    isSpeaking = true
                                    TempDiagnosticsInspector.log(
                                        "PDF_SPEAK",
                                        "Started speaking page ${currentPage + 1} (${pageText.length} chars)"
                                    )
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.VolumeUp, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (isSpeaking) "إعادة الشرح" else "اقرأ لي بصوت الشرح")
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
                            "السرعة: ${String.format(Locale.US, "%.2fx", speechRate)} · دفء النبرة: ${String.format(Locale.US, "%.2f", speechPitch)}",
                            fontSize = 12.sp,
                            color = NasaqMuted
                        )
                        Slider(
                            value = speechRate,
                            onValueChange = { speechRate = it },
                            valueRange = 0.65f..1.65f
                        )
                        Slider(
                            value = speechPitch,
                            onValueChange = { speechPitch = it },
                            valueRange = 0.75f..1.20f
                        )

                        // Fix toggle for older RTL PDFs whose glyphs are stored backwards visually
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("عكس ترتيب الحروف (لبعض ملفات PDF العربية القديمة):", fontSize = 11.sp, color = NasaqMuted)
                            Switch(
                                checked = reverseArabicOrder,
                                onCheckedChange = { reverseArabicOrder = it }
                            )
                        }

                        statusMessage?.let { msg ->
                            Text(msg, color = NasaqGold, fontSize = 12.sp)
                        }

                        activeChunkText?.let { chunk ->
                            Text("يُقرأ الآن: $chunk", color = NasaqTeal, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        }

                        OutlinedTextField(
                            value = pageText,
                            onValueChange = { pageText = it },
                            label = { Text("النص المستخرج من الصفحة (قابل للتعديل أو اللصق)") },
                            maxLines = 6,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
    }
}

private fun containsArabicScript(text: String): Boolean {
    return text.any { ch ->
        ch in '\u0600'..'\u06FF' ||
            ch in '\u0750'..'\u077F' ||
            ch in '\uFB50'..'\uFDFF' ||
            ch in '\uFE70'..'\uFEFF'
    }
}

private fun normalizeArabicPdfText(raw: String, reverseArabicLineOrder: Boolean): String {
    if (raw.isBlank()) return ""
    // Convert PDF Arabic Presentation Forms (FE70-FEFF, FB50-FDFF) back to standard Arabic letters
    var text = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        .replace(Regex("[\u200B-\u200F\u202A-\u202E\u2066-\u2069\u0640]"), "")
        .replace("\r\n", "\n")

    val processedLines = text.lines().map { line ->
        val trimmed = line.trim()
        if (reverseArabicLineOrder && containsArabicScript(trimmed)) {
            trimmed.reversed()
        } else {
            trimmed
        }
    }.filter { it.isNotEmpty() }

    // Join wrapped lines inside sentences so TTS speaks full natural sentences smoothly
    val sb = StringBuilder()
    for (line in processedLines) {
        if (sb.isNotEmpty()) {
            val prevChar = sb[sb.length - 1]
            val isSentenceBreak = prevChar in charArrayOf('.', '!', '؟', '?', ':', '؛')
            sb.append(if (isSentenceBreak) "\n" else " ")
        }
        sb.append(line)
    }
    return sb.toString().replace(Regex(" {2,}"), " ").trim()
}

private fun speakExplainerStyle(
    tts: TextToSpeech,
    rawText: String,
    rate: Float,
    pitch: Float,
    arabicVoices: List<Voice>,
    preferredVoiceName: String?,
    pauseMs: Long,
    onFirstChunk: (String) -> Unit
) {
    tts.stop()
    val hasArabic = containsArabicScript(rawText)
    if (hasArabic) {
        val chosen = arabicVoices.firstOrNull { it.name == preferredVoiceName } ?: arabicVoices.firstOrNull()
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

    val chunks = rawText
        .split(Regex("""(?<=[.!؟?\n؛:])\s+"""))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .ifEmpty { listOf(rawText.take(3500)) }

    onFirstChunk(chunks.first())

    chunks.forEachIndexed { idx, sentence ->
        val queueMode = if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val isLast = idx == chunks.lastIndex
        val uttId = if (isLast) "chunk_end" else "chunk_$idx"
        tts.speak(sentence.take(3500), queueMode, null, uttId)
        if (!isLast) {
            tts.playSilentUtterance(pauseMs, TextToSpeech.QUEUE_ADD, "pause_$idx")
        }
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
    val qualityTag = if (v.quality >= Voice.QUALITY_HIGH) "نقية" else "قياسية"
    val suffix = v.name.substringAfterLast("-").take(4)
    return "عربي · $country ($qualityTag · $suffix)"
}
