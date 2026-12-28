package app.nasaqdeck.android.ui.screens

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import app.nasaqdeck.android.ui.theme.*
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class LocalVoiceMemo(
    val id: String,
    val title: String,
    val category: String,
    val body: String,
    val languageCode: String,
    val durationSec: Int,
    val createdAtMs: Long
)

private object LocalVoiceMemoStore {
    private const val FILE_NAME = "voice_memos_local_v1.json"

    private fun storeFile(context: Context): File = File(context.filesDir, FILE_NAME)

    fun load(context: Context): List<LocalVoiceMemo> {
        val f = storeFile(context)
        if (!f.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        LocalVoiceMemo(
                            id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                            title = o.optString("title", "مذكرة صوتية"),
                            category = o.optString("category", "عام"),
                            body = o.optString("body", ""),
                            languageCode = o.optString("languageCode", "ar-SA"),
                            durationSec = o.optInt("durationSec", 0),
                            createdAtMs = o.optLong("createdAtMs", System.currentTimeMillis())
                        )
                    )
                }
            }.sortedByDescending { it.createdAtMs }
        }.getOrElse { emptyList() }
    }

    fun save(context: Context, list: List<LocalVoiceMemo>) {
        val arr = JSONArray()
        list.forEach { m ->
            arr.put(
                JSONObject().apply {
                    put("id", m.id)
                    put("title", m.title)
                    put("category", m.category)
                    put("body", m.body)
                    put("languageCode", m.languageCode)
                    put("durationSec", m.durationSec)
                    put("createdAtMs", m.createdAtMs)
                }
            )
        }
        runCatching {
            storeFile(context).writeText(arr.toString(), Charsets.UTF_8)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceMemoScreen(onBack: () -> Unit) {
    val context = LocalContext.current

    var memos by remember { mutableStateOf(LocalVoiceMemoStore.load(context)) }
    var searchQuery by remember { mutableStateOf("") }
    var selectedCategoryFilter by remember { mutableStateOf("الكل") }

    var draftTitle by remember { mutableStateOf("") }
    var draftCategory by remember { mutableStateOf("مقابلة") }
    var draftBody by remember { mutableStateOf("") }
    var editingMemoId by remember { mutableStateOf<String?>(null) }

    var langCode by remember { mutableStateOf("ar-SA") } // ar-SA or en-US
    var isRecording by remember { mutableStateOf(false) }
    var livePartial by remember { mutableStateOf("") }
    var elapsedSec by remember { mutableIntStateOf(0) }
    var recordingStartMs by remember { mutableLongStateOf(0L) }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var isErrorMsg by remember { mutableStateOf(false) }
    var autoContinue by remember { mutableStateOf(true) }

    val recognizerAvailable = remember { SpeechRecognizer.isRecognitionAvailable(context) }
    var activeRecognizer by remember { mutableStateOf<SpeechRecognizer?>(null) }
    val categories = remember { listOf("مقابلة", "اجتماع", "خبر", "مهمة", "فكرة", "عام") }

    val fallbackSpeechLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val matches = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val text = matches?.firstOrNull().orEmpty().trim()
            if (text.isNotBlank()) {
                draftBody = if (draftBody.isBlank()) text else "$draftBody\n$text"
                statusMsg = "تم تحويل التسجيل الصوتي إلى نص ✓ (محفوظ محلياً فقط)"
                isErrorMsg = false
            }
        }
    }

    fun launchSystemSpeechFallback() {
        runCatching {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, langCode)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_PROMPT, if (langCode.startsWith("ar")) "تحدث الآن لتحويل صوتك إلى نص..." else "Speak now to transcribe...")
            }
            fallbackSpeechLauncher.launch(intent)
        }.onFailure {
            statusMsg = "لا يتوفر محرك تعرف على الصوت في هذا الجهاز. فعّل خدمة Google Speech أو اكتب يدوياً."
            isErrorMsg = true
        }
    }

    fun stopListening() {
        autoContinue = false
        isRecording = false
        livePartial = ""
        runCatching {
            activeRecognizer?.stopListening()
            activeRecognizer?.cancel()
            activeRecognizer?.destroy()
        }
        activeRecognizer = null
    }

    fun startListeningInternal() {
        if (!recognizerAvailable) {
            launchSystemSpeechFallback()
            return
        }
        runCatching {
            activeRecognizer?.destroy()
        }
        val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
        activeRecognizer = recognizer

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, langCode)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langCode)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        }

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                statusMsg = if (langCode.startsWith("ar")) "جاري الاستماع محلياً... تحدّث بوضوح" else "Listening locally... speak clearly"
                isErrorMsg = false
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}

            override fun onError(error: Int) {
                val msg = when (error) {
                    SpeechRecognizer.ERROR_AUDIO -> "تعذر التقاط الصوت من الميكروفون."
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "يلزم منح صلاحية الميكروفون أولاً."
                    SpeechRecognizer.ERROR_NO_MATCH -> null
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> null
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                        "لم يتوفر نموذج صوت غير متصل للغة المختارة؛ جرّب التبديل أو استخدم الإدخال النظامي."
                    else -> "توقف التعرف الصوتي (رمز $error)."
                }
                livePartial = ""
                if (autoContinue && isRecording && (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
                    runCatching { recognizer.startListening(intent) }
                } else {
                    if (msg != null) {
                        statusMsg = msg
                        isErrorMsg = true
                    }
                    isRecording = false
                    autoContinue = false
                }
            }

            override fun onResults(results: Bundle?) {
                val phrase = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
                livePartial = ""
                if (phrase.isNotBlank()) {
                    draftBody = if (draftBody.isBlank()) phrase else "$draftBody $phrase"
                }
                if (autoContinue && isRecording) {
                    runCatching { recognizer.startListening(intent) }
                } else {
                    isRecording = false
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
                livePartial = partial
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        isRecording = true
        autoContinue = true
        recordingStartMs = System.currentTimeMillis()
        elapsedSec = 0
        runCatching { recognizer.startListening(intent) }
            .onFailure {
                isRecording = false
                autoContinue = false
                launchSystemSpeechFallback()
            }
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startListeningInternal()
        } else {
            statusMsg = "لم يتم منح صلاحية الميكروفون. فعّلها من إعدادات التطبيق لاستخدام المفكرة الصوتية."
            isErrorMsg = true
        }
    }

    fun toggleRecord() {
        if (isRecording) {
            stopListening()
            statusMsg = "تم إيقاف التسجيل — راجع النص ثم اضغط «حفظ في الهاتف»"
            isErrorMsg = false
        } else {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                startListeningInternal()
            } else {
                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    LaunchedEffect(isRecording) {
        while (isRecording) {
            elapsedSec = ((System.currentTimeMillis() - recordingStartMs) / 1000L).toInt().coerceAtLeast(0)
            delay(500L)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            stopListening()
        }
    }

    val filteredMemos = remember(memos, searchQuery, selectedCategoryFilter) {
        val q = searchQuery.trim().lowercase()
        memos.filter { m ->
            val catOk = selectedCategoryFilter == "الكل" || m.category == selectedCategoryFilter
            val qOk = q.isBlank() || m.title.lowercase().contains(q) || m.body.lowercase().contains(q) || m.category.lowercase().contains(q)
            catOk && qOk
        }
    }

    val pulse = rememberInfiniteTransition(label = "micPulse")
    val micScale by pulse.animateFloat(
        initialValue = 1f,
        targetValue = 1.12f,
        animationSpec = infiniteRepeatable(tween(650), RepeatMode.Reverse),
        label = "scale"
    )
    val dateFmt = remember { SimpleDateFormat("yyyy/MM/dd hh:mm a", Locale("ar")) }

    fun copyToClipboard(label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        statusMsg = "تم النسخ إلى الحافظة ✓"
        isErrorMsg = false
    }

    fun shareText(title: String, text: String) {
        runCatching {
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, title)
                putExtra(Intent.EXTRA_TEXT, text)
            }
            context.startActivity(Intent.createChooser(i, "مشاركة المذكرة النصية"))
        }
    }

    Scaffold(
        containerColor = NasaqObsidian,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("المفكرة الصوتية ← نص", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        Text("تحويل الصوت لنص • حفظ محلي فقط داخل التطبيق بدون سحابة", fontSize = 10.sp, color = Color(0xFF34D399))
                    }
                },
                navigationIcon = {
                    IconButton(onClick = {
                        stopListening()
                        onBack()
                    }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "رجوع", tint = NasaqTeal)
                    }
                },
                actions = {
                    if (memos.isNotEmpty()) {
                        IconButton(
                            onClick = {
                                val allText = memos.joinToString("\n\n──────────\n\n") { m ->
                                    "العنوان: ${m.title}\nالتصنيف: ${m.category} | التاريخ: ${dateFmt.format(Date(m.createdAtMs))}\n\n${m.body}"
                                }
                                shareText("مذكرات نَسَق دِك الصوتية", allText)
                            }
                        ) {
                            Icon(Icons.Default.Share, contentDescription = "تصدير الكل", tint = NasaqGold)
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = NasaqSurface)
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Privacy Banner: Strictly local-only
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF0A241E)),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.Lock, null, tint = Color(0xFF34D399), modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "خصوصية كاملة للصحفيين والموظفين: تُحفظ جميع المذكرات داخل ذاكرة الهاتف الخاصة بالتطبيق فقط ولا تُرفع لأي سحابة أو خادم.",
                            fontSize = 11.sp,
                            color = Color(0xFFA7F3D0),
                            lineHeight = 16.sp
                        )
                    }
                }
            }

            // Recording Studio Card
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(
                            1.dp,
                            if (isRecording) Color(0xFFEF4444) else Color(0xFF1E293B),
                            RoundedCornerShape(20.dp)
                        )
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                if (editingMemoId != null) "تعديل مذكرة محفوظة" else "تسجيل مذكرة جديدة",
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = Color.White
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                FilterChip(
                                    selected = langCode == "ar-SA",
                                    onClick = { if (!isRecording) langCode = "ar-SA" },
                                    label = { Text("عربي", fontSize = 11.sp) }
                                )
                                FilterChip(
                                    selected = langCode == "en-US",
                                    onClick = { if (!isRecording) langCode = "en-US" },
                                    label = { Text("EN", fontSize = 11.sp) }
                                )
                            }
                        }

                        // Big pulsing record button
                        Box(
                            modifier = Modifier
                                .size(82.dp)
                                .scale(if (isRecording) micScale else 1f)
                                .background(
                                    if (isRecording) Color(0xFFDC2626) else NasaqTeal,
                                    CircleShape
                                )
                                .clickable { toggleRecord() },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                if (isRecording) Icons.Default.Stop else Icons.Default.Mic,
                                contentDescription = if (isRecording) "إيقاف التسجيل" else "بدء التسجيل",
                                tint = if (isRecording) Color.White else Color(0xFF041311),
                                modifier = Modifier.size(38.dp)
                            )
                        }

                        val mins = elapsedSec / 60
                        val secs = elapsedSec % 60
                        Text(
                            if (isRecording) "جاري التسجيل... %02d:%02d — اضغط للإيقاف".format(mins, secs)
                            else "اضغط الميكروفون وابدأ الكلام للتحويل الفوري إلى نص",
                            color = if (isRecording) Color(0xFFFCA5A5) else NasaqMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )

                        if (livePartial.isNotBlank()) {
                            Surface(
                                color = Color(0xFF0F292E),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    "«$livePartial»",
                                    color = NasaqTeal,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(8.dp)
                                )
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedTextField(
                                value = draftTitle,
                                onValueChange = { draftTitle = it },
                                label = { Text("عنوان المذكرة") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = {
                                    stopListening()
                                    launchSystemSpeechFallback()
                                },
                                modifier = Modifier.align(Alignment.CenterVertically)
                            ) {
                                Text("إدخال بديل", fontSize = 11.sp, color = NasaqGold)
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            categories.take(4).forEach { cat ->
                                FilterChip(
                                    selected = draftCategory == cat,
                                    onClick = { draftCategory = cat },
                                    label = { Text(cat, fontSize = 10.sp) }
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            categories.drop(4).forEach { cat ->
                                FilterChip(
                                    selected = draftCategory == cat,
                                    onClick = { draftCategory = cat },
                                    label = { Text(cat, fontSize = 10.sp) }
                                )
                            }
                        }

                        OutlinedTextField(
                            value = draftBody,
                            onValueChange = { draftBody = it },
                            label = { Text("النص المُفرّغ (قابل للتعديل يدوياً)") },
                            minLines = 4,
                            maxLines = 9,
                            modifier = Modifier.fillMaxWidth()
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(
                                enabled = draftBody.isNotBlank(),
                                onClick = {
                                    val titleClean = draftTitle.trim().ifBlank {
                                        draftBody.trim().split(Regex("\\s+")).take(5).joinToString(" ").ifBlank { "مذكرة صوتية" }
                                    }
                                    val now = System.currentTimeMillis()
                                    val updated = if (editingMemoId != null) {
                                        memos.map { m ->
                                            if (m.id == editingMemoId) {
                                                m.copy(
                                                    title = titleClean,
                                                    category = draftCategory,
                                                    body = draftBody.trim(),
                                                    languageCode = langCode
                                                )
                                            } else m
                                        }
                                    } else {
                                        listOf(
                                            LocalVoiceMemo(
                                                id = UUID.randomUUID().toString(),
                                                title = titleClean,
                                                category = draftCategory,
                                                body = draftBody.trim(),
                                                languageCode = langCode,
                                                durationSec = elapsedSec,
                                                createdAtMs = now
                                            )
                                        ) + memos
                                    }
                                    memos = updated
                                    LocalVoiceMemoStore.save(context, updated)
                                    draftTitle = ""
                                    draftBody = ""
                                    editingMemoId = null
                                    elapsedSec = 0
                                    statusMsg = "تم حفظ المذكرة محلياً داخل التطبيق ✓ (لا يوجد رفع سحابي)"
                                    isErrorMsg = false
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = NasaqTeal, contentColor = Color(0xFF041311)),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Save, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(5.dp))
                                Text(if (editingMemoId != null) "حفظ التعديل" else "حفظ في الهاتف", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            }
                            if (draftBody.isNotBlank()) {
                                OutlinedButton(
                                    onClick = { copyToClipboard("Voice Memo", draftBody) }
                                ) {
                                    Icon(Icons.Default.ContentCopy, "نسخ", tint = NasaqGold, modifier = Modifier.size(16.dp))
                                }
                                OutlinedButton(
                                    onClick = {
                                        draftTitle = ""
                                        draftBody = ""
                                        editingMemoId = null
                                        elapsedSec = 0
                                    }
                                ) {
                                    Icon(Icons.Default.Clear, "مسح", tint = Color(0xFFF87171), modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
            }

            statusMsg?.let { msg ->
                item {
                    Text(
                        msg,
                        color = if (isErrorMsg) Color(0xFFFCA5A5) else Color(0xFF34D399),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                }
            }

            // Search & Archive header
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "أرشيف المذكرات المحلية (${memos.size})",
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                            color = NasaqGold
                        )
                        if (selectedCategoryFilter != "الكل") {
                            TextButton(onClick = { selectedCategoryFilter = "الكل" }) {
                                Text("عرض الكل", fontSize = 11.sp)
                            }
                        }
                    }
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        leadingIcon = { Icon(Icons.Default.Search, null, tint = NasaqTeal) },
                        label = { Text("ابحث داخل العناوين أو نصوص المذكرات...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            if (filteredMemos.isEmpty()) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (memos.isEmpty()) "لا توجد مذكرات محفوظة بعد. اضغط زر الميكروفون بالأعلى لتسجيل أول مذكرة."
                            else "لا توجد مذكرات تطابق البحث الحالي.",
                            color = NasaqMuted,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                }
            } else {
                items(filteredMemos, key = { it.id }) { memo ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    memo.title,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    memo.category,
                                    color = NasaqTeal,
                                    fontSize = 10.sp,
                                    modifier = Modifier
                                        .background(NasaqTeal.copy(alpha = 0.14f), RoundedCornerShape(8.dp))
                                        .padding(horizontal = 7.dp, vertical = 2.dp)
                                )
                            }
                            Text(
                                "${dateFmt.format(Date(memo.createdAtMs))} • ${if (memo.languageCode.startsWith("ar")) "عربي" else "EN"}" +
                                    if (memo.durationSec > 0) " • ${memo.durationSec} ث" else "",
                                color = NasaqMuted,
                                fontSize = 10.sp
                            )
                            Text(
                                memo.body,
                                color = Color(0xFFE2E8F0),
                                fontSize = 12.sp,
                                lineHeight = 18.sp
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                IconButton(onClick = {
                                    editingMemoId = memo.id
                                    draftTitle = memo.title
                                    draftCategory = memo.category
                                    draftBody = memo.body
                                    langCode = memo.languageCode
                                    statusMsg = "تم تحميل المذكرة للتعديل بالأعلى"
                                    isErrorMsg = false
                                }) {
                                    Icon(Icons.Default.Edit, "تعديل", tint = Color(0xFF38BDF8), modifier = Modifier.size(18.dp))
                                }
                                IconButton(onClick = { copyToClipboard(memo.title, memo.body) }) {
                                    Icon(Icons.Default.ContentCopy, "نسخ", tint = NasaqTeal, modifier = Modifier.size(18.dp))
                                }
                                IconButton(onClick = { shareText(memo.title, "${memo.title}\n\n${memo.body}") }) {
                                    Icon(Icons.Default.Share, "مشاركة", tint = NasaqGold, modifier = Modifier.size(18.dp))
                                }
                                IconButton(onClick = {
                                    val updated = memos.filterNot { it.id == memo.id }
                                    memos = updated
                                    LocalVoiceMemoStore.save(context, updated)
                                    statusMsg = "تم حذف المذكرة نهائياً من الهاتف."
                                    isErrorMsg = false
                                }) {
                                    Icon(Icons.Default.DeleteOutline, "حذف", tint = Color(0xFFF87171), modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(22.dp)) }
        }
    }
}
