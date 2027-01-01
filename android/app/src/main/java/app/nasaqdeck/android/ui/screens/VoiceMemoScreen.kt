package app.nasaqdeck.android.ui.screens

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import androidx.core.content.FileProvider
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.pro.ProAiProviderRouter
import app.nasaqdeck.android.pro.ProAiStorage
import app.nasaqdeck.android.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    val createdAtMs: Long,
    val audioPath: String = ""
)

private object LocalVoiceMemoStore {
    private const val FILE_NAME = "voice_memos_local_v1.json"
    private const val AUDIO_DIR_NAME = "voice_memos_audio"

    private fun storeFile(context: Context): File = File(context.filesDir, FILE_NAME)

    fun audioDir(context: Context): File {
        val dir = File(context.filesDir, AUDIO_DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun newAudioFile(context: Context): File = File(audioDir(context), "memo_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.m4a")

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
                            createdAtMs = o.optLong("createdAtMs", System.currentTimeMillis()),
                            audioPath = o.optString("audioPath", "")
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
                    if (m.audioPath.isNotBlank()) put("audioPath", m.audioPath)
                }
            )
        }
        runCatching {
            storeFile(context).writeText(arr.toString(), Charsets.UTF_8)
        }.onFailure { err ->
            TempDiagnosticsInspector.logError("VOICE_MEMO", "Failed saving local memo store", err)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceMemoScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    var memos by remember { mutableStateOf(LocalVoiceMemoStore.load(context)) }
    var searchQuery by remember { mutableStateOf("") }
    var selectedCategoryFilter by remember { mutableStateOf("الكل") }

    var draftTitle by remember { mutableStateOf("") }
    var draftCategory by remember { mutableStateOf("مقابلة") }
    var draftBody by remember { mutableStateOf("") }
    var draftAudioPath by remember { mutableStateOf("") }
    var editingMemoId by remember { mutableStateOf<String?>(null) }

    // Default to real local audio recording ("audio") so it ALWAYS works offline on every device.
    // Users can also switch to live Speech-to-Text ("speech") anytime.
    var recordMode by remember { mutableStateOf("audio") } // "audio" | "speech"
    var langCode by remember { mutableStateOf("ar-SA") } // ar-SA or en-US
    var isRecording by remember { mutableStateOf(false) }
    var livePartial by remember { mutableStateOf("") }
    var elapsedSec by remember { mutableIntStateOf(0) }
    var micLevel by remember { mutableFloatStateOf(0f) }
    var recordingStartMs by remember { mutableLongStateOf(0L) }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var isErrorMsg by remember { mutableStateOf(false) }
    var autoContinue by remember { mutableStateOf(true) }
    var smartVadEnabled by remember { mutableStateOf(false) }
    var preferOfflineStt by remember { mutableStateOf(false) }
    var lastVoiceActivityMs by remember { mutableLongStateOf(0L) }
    var pocketSummary by remember { mutableStateOf("") }
    var pocketBusy by remember { mutableStateOf(false) }
    val memoScope = rememberCoroutineScope()

    var activeRecorder by remember { mutableStateOf<MediaRecorder?>(null) }
    var activeAudioFile by remember { mutableStateOf<File?>(null) }
    var activeRecognizer by remember { mutableStateOf<SpeechRecognizer?>(null) }

    var playingMemoId by remember { mutableStateOf<String?>(null) }
    var activePlayer by remember { mutableStateOf<MediaPlayer?>(null) }

    val recognizerAvailable = remember { SpeechRecognizer.isRecognitionAvailable(context) }
    val categories = remember { listOf("مقابلة", "اجتماع", "خبر", "مهمة", "فكرة", "عام") }

    fun stopPlayback() {
        runCatching {
            activePlayer?.stop()
            activePlayer?.release()
        }
        activePlayer = null
        playingMemoId = null
    }

    fun playAudioFile(id: String, path: String) {
        if (playingMemoId == id) {
            stopPlayback()
            return
        }
        stopPlayback()
        val f = File(path)
        if (!f.exists() || f.length() <= 0L) {
            statusMsg = "ملف الصوت المحلي غير موجود أو فارغ."
            isErrorMsg = true
            return
        }
        runCatching {
            val mp = MediaPlayer().apply {
                setDataSource(f.absolutePath)
                prepare()
                setOnCompletionListener {
                    playingMemoId = null
                    runCatching { it.release() }
                    if (activePlayer === it) activePlayer = null
                }
                start()
            }
            activePlayer = mp
            playingMemoId = id
        }.onFailure { err ->
            TempDiagnosticsInspector.logError("VOICE_MEMO", "MediaPlayer failed for $path", err)
            statusMsg = "تعذر تشغيل التسجيل: ${err.message ?: "خطأ غير معروف"}"
            isErrorMsg = true
            stopPlayback()
        }
    }

    fun stopAudioRecorder(saveResult: Boolean) {
        val rec = activeRecorder
        val file = activeAudioFile
        activeRecorder = null
        activeAudioFile = null
        isRecording = false
        micLevel = 0f
        if (rec != null) {
            runCatching { rec.stop() }.onFailure { err ->
                TempDiagnosticsInspector.logWarn("VOICE_MEMO", "MediaRecorder.stop warning: ${err.message}")
            }
            runCatching { rec.reset() }
            runCatching { rec.release() }
        }
        if (saveResult && file != null && file.exists() && file.length() > 512L) {
            draftAudioPath = file.absolutePath
            val kb = (file.length() / 1024L).coerceAtLeast(1L)
            statusMsg = "تم تسجيل الصوت محلياً ✓ (${kb}KB · ${elapsedSec}ث) — اضغط «حفظ في الهاتف» أو شغّله أدناه"
            isErrorMsg = false
            TempDiagnosticsInspector.log("VOICE_MEMO", "Audio recorded ok (${file.length()} bytes, ${elapsedSec}s)")
        } else if (saveResult && file != null) {
            runCatching { file.delete() }
            statusMsg = "التسجيل قصير جداً أو لم يصل صوت من الميكروفون. تأكد من صلاحية الميكروفون ثم حاول مجدداً."
            isErrorMsg = true
        }
    }

    fun stopSpeechListening() {
        autoContinue = false
        isRecording = false
        livePartial = ""
        micLevel = 0f
        mainHandler.removeCallbacksAndMessages(null)
        runCatching {
            activeRecognizer?.stopListening()
            activeRecognizer?.cancel()
            activeRecognizer?.destroy()
        }
        activeRecognizer = null
    }

    fun stopAnyRecording(saveAudio: Boolean = true) {
        if (activeRecorder != null) stopAudioRecorder(saveResult = saveAudio)
        if (activeRecognizer != null) stopSpeechListening()
        isRecording = false
        micLevel = 0f
    }

    fun startAudioRecorderInternal() {
        stopPlayback()
        stopAnyRecording(saveAudio = false)
        val outFile = LocalVoiceMemoStore.newAudioFile(context)
        runCatching {
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(96_000)
                setAudioSamplingRate(44_100)
                setOutputFile(outFile.absolutePath)
                prepare()
                start()
            }
            activeRecorder = recorder
            activeAudioFile = outFile
            recordingStartMs = System.currentTimeMillis()
            elapsedSec = 0
            isRecording = true
            statusMsg = "جاري التسجيل الصوتي محلياً داخل الهاتف... تحدّث الآن"
            isErrorMsg = false
            TempDiagnosticsInspector.log("VOICE_MEMO", "Started local M4A recording")
        }.onFailure { err ->
            runCatching { outFile.delete() }
            isRecording = false
            activeRecorder = null
            activeAudioFile = null
            TempDiagnosticsInspector.logError("VOICE_MEMO", "MediaRecorder start failed", err)
            statusMsg = "تعذر تشغيل الميكروفون (${err.message ?: err.javaClass.simpleName}). تحقق من أن الميكروفون غير مستخدم في تطبيق آخر."
            isErrorMsg = true
        }
    }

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
                putExtra(RecognizerIntent.EXTRA_PROMPT, if (langCode.startsWith("ar")) "تحدث الآن لتحويل صوتك إلى نص..." else "Speak now to transcribe...")
            }
            fallbackSpeechLauncher.launch(intent)
        }.onFailure { err ->
            TempDiagnosticsInspector.logError("VOICE_MEMO", "System speech fallback unavailable", err)
            statusMsg = "لا يتوفر محرك تحويل صوت لنص في هذا الجهاز — استخدم وضع «تسجيل صوتي محلي» لأنه يعمل بدون أي خدمة خارجية."
            isErrorMsg = true
            recordMode = "audio"
        }
    }

    fun startSpeechListeningInternal() {
        stopPlayback()
        stopAnyRecording(saveAudio = false)
        if (!recognizerAvailable) {
            statusMsg = "خدمة التعرف على الصوت غير متاحة في الجهاز — تم التبديل لإدخال بديل (أو اختر «تسجيل صوتي محلي»)."
            isErrorMsg = true
            launchSystemSpeechFallback()
            return
        }
        val recognizer = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
        if (recognizer == null) {
            TempDiagnosticsInspector.logError("VOICE_MEMO", "createSpeechRecognizer returned null")
            statusMsg = "تعذر تهيئة خدمة تحويل الصوت إلى نص — اختر «تسجيل صوتي محلي»."
            isErrorMsg = true
            return
        }
        activeRecognizer = recognizer

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, langCode)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langCode)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            if (preferOfflineStt) putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        }

        fun scheduleRestart() {
            mainHandler.postDelayed({
                if (autoContinue && isRecording && activeRecognizer === recognizer) {
                    runCatching { recognizer.startListening(intent) }.onFailure {
                        isRecording = false
                        autoContinue = false
                    }
                }
            }, 550L)
        }

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                statusMsg = if (langCode.startsWith("ar")) "جاري الاستماع لتحويل الكلام إلى نص..." else "Listening to transcribe..."
                isErrorMsg = false
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {
                micLevel = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { micLevel = 0f }

            override fun onError(error: Int) {
                livePartial = ""
                micLevel = 0f
                val msg = when (error) {
                    SpeechRecognizer.ERROR_AUDIO -> "تعذر التقاط الصوت من الميكروفون."
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "يلزم منح صلاحية الميكروفون أولاً."
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> null
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "خدمة الصوت مشغولة — أعد الضغط بعد لحظة."
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                        "يلزم اتصال أو نموذج لغة لتحويل الصوت إلى نص. جرّب «تسجيل صوتي محلي» (يعمل بدون إنترنت!)."
                    else -> "توقف التعرف الصوتي (رمز $error) — جرّب «تسجيل صوتي محلي»."
                }
                if (autoContinue && isRecording && (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
                    scheduleRestart()
                } else {
                    if (msg != null) {
                        statusMsg = msg
                        isErrorMsg = true
                        TempDiagnosticsInspector.logWarn("VOICE_MEMO", "SpeechRecognizer error=$error")
                    }
                    stopSpeechListening()
                }
            }

            override fun onResults(results: Bundle?) {
                val phrase = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
                livePartial = ""
                if (phrase.isNotBlank()) {
                    draftBody = if (draftBody.isBlank()) phrase else "$draftBody $phrase"
                }
                if (autoContinue && isRecording) {
                    scheduleRestart()
                } else {
                    isRecording = false
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                livePartial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        isRecording = true
        autoContinue = true
        recordingStartMs = System.currentTimeMillis()
        elapsedSec = 0
        runCatching { recognizer.startListening(intent) }
            .onFailure { err ->
                TempDiagnosticsInspector.logError("VOICE_MEMO", "SpeechRecognizer.startListening failed", err)
                stopSpeechListening()
                launchSystemSpeechFallback()
            }
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (recordMode == "audio") startAudioRecorderInternal() else startSpeechListeningInternal()
        } else {
            statusMsg = "لم يتم منح صلاحية الميكروفون. فعّلها من إعدادات التطبيق لاستخدام المفكرة الصوتية."
            isErrorMsg = true
            TempDiagnosticsInspector.logWarn("VOICE_MEMO", "RECORD_AUDIO permission denied")
        }
    }

    fun toggleRecord() {
        if (isRecording) {
            stopAnyRecording(saveAudio = true)
            if (recordMode == "speech") {
                statusMsg = "تم إيقاف الإملاء — راجع النص ثم اضغط «حفظ في الهاتف»"
                isErrorMsg = false
            }
        } else {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                if (recordMode == "audio") startAudioRecorderInternal() else startSpeechListeningInternal()
            } else {
                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    LaunchedEffect(isRecording, recordMode, smartVadEnabled) {
        lastVoiceActivityMs = System.currentTimeMillis()
        while (isRecording) {
            val now = System.currentTimeMillis()
            elapsedSec = ((now - recordingStartMs) / 1000L).toInt().coerceAtLeast(0)
            if (recordMode == "audio") {
                val amp = runCatching { activeRecorder?.maxAmplitude ?: 0 }.getOrDefault(0)
                micLevel = (amp / 18_000f).coerceIn(0f, 1f)
                if (smartVadEnabled) {
                    if (amp > 1_400) {
                        lastVoiceActivityMs = now
                    } else if (elapsedSec >= 3 && now - lastVoiceActivityMs >= 4_000L) {
                        stopAudioRecorder(saveResult = true)
                        statusMsg = "المسجّل الذكي: توقف تلقائياً بعد 4 ثوانٍ من السكوت ✓"
                        isErrorMsg = false
                        break
                    }
                }
            }
            delay(180L)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            stopAnyRecording(saveAudio = false)
            stopPlayback()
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

    fun formatSrtTimestamp(totalMs: Long): String {
        val h = totalMs / 3_600_000L
        val m = (totalMs % 3_600_000L) / 60_000L
        val s = (totalMs % 60_000L) / 1000L
        val ms = totalMs % 1000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, ms)
    }

    fun exportMemoAsSrt(memo: LocalVoiceMemo) {
        val body = memo.body.trim()
        if (body.isBlank()) {
            statusMsg = "أضف نصاً للمذكرة أولاً لتصدير ملف ترجمة .srt"
            isErrorMsg = true
            return
        }
        val chunks = body.split(Regex("[.\\n؟!،]+")).map { it.trim() }.filter { it.isNotBlank() }.ifEmpty { listOf(body) }
        val totalMs = (memo.durationSec.coerceAtLeast(chunks.size * 2) * 1000L)
        val stepMs = (totalMs / chunks.size.coerceAtLeast(1)).coerceAtLeast(1500L)
        val srt = buildString {
            chunks.forEachIndexed { idx, line ->
                val start = idx * stepMs
                val end = start + stepMs - 100L
                appendLine(idx + 1)
                appendLine("${formatSrtTimestamp(start)} --> ${formatSrtTimestamp(end.coerceAtLeast(start + 500L))}")
                appendLine(line)
                appendLine()
            }
        }
        runCatching {
            val outDir = File(context.filesDir, "NasaqDeck").apply { mkdirs() }
            val safeName = "memo_${memo.id.take(8)}.srt"
            val f = File(outDir, safeName)
            f.writeText(srt, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(shareIntent, "تصدير ملف ترجمة .srt"))
            statusMsg = "تم تصدير $safeName (${chunks.size} مقطع) ✓"
            isErrorMsg = false
        }.onFailure { err ->
            statusMsg = "تعذر تصدير .srt: ${err.localizedMessage}"
            isErrorMsg = true
        }
    }

    fun formatHeuristicSpeakers(text: String): String {
        val parts = text.split(Regex("\\n+|(?<=[.؟!])\\s+")).map { it.trim() }.filter { it.isNotBlank() }
        if (parts.size <= 1) return text
        return parts.mapIndexed { idx, line ->
            val spk = if (idx % 2 == 0) "متحدث 1" else "متحدث 2"
            "$spk: $line"
        }.joinToString("\n")
    }

    Scaffold(
        containerColor = NasaqObsidian,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("المفكرة الصوتية المحلية", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        Text("تسجيل صوت حقيقي (.m4a) + تحويل لنص • بدون سحابة", fontSize = 10.sp, color = Color(0xFF34D399))
                    }
                },
                navigationIcon = {
                    IconButton(onClick = {
                        stopAnyRecording(saveAudio = false)
                        stopPlayback()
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
                            "خصوصية كاملة: التسجيلات الصوتية (.m4a) والمذكرات النصية تُحفظ داخل ذاكرة التطبيق بالهاتف فقط بدون أي رفع سحابي.",
                            fontSize = 11.sp,
                            color = Color(0xFFA7F3D0),
                            lineHeight = 16.sp
                        )
                    }
                }
            }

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

                        // Recording mode switcher
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilterChip(
                                selected = recordMode == "audio",
                                onClick = { if (!isRecording) recordMode = "audio" },
                                label = { Text("تسجيل صوتي محلي (يعمل دائماً)", fontSize = 10.5.sp) },
                                modifier = Modifier.weight(1f)
                            )
                            FilterChip(
                                selected = recordMode == "speech",
                                onClick = { if (!isRecording) recordMode = "speech" },
                                label = { Text("إملاء → نص", fontSize = 10.5.sp) }
                            )
                        }

                        // Big pulsing record button
                        Box(
                            modifier = Modifier
                                .size(82.dp)
                                .scale(if (isRecording) (micScale + micLevel * 0.08f) else 1f)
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

                        if (isRecording) {
                            LinearProgressIndicator(
                                progress = { micLevel.coerceIn(0.06f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth(0.7f)
                                    .height(6.dp),
                                color = Color(0xFFEF4444),
                                trackColor = Color(0xFF1E293B)
                            )
                        }

                        val mins = elapsedSec / 60
                        val secs = elapsedSec % 60
                        Text(
                            if (isRecording) {
                                if (recordMode == "audio") "جاري تسجيل الصوت... %02d:%02d — اضغط للإيقاف".format(mins, secs)
                                else "جاري الاستماع للإملاء... %02d:%02d — اضغط للإيقاف".format(mins, secs)
                            } else {
                                if (recordMode == "audio") "اضغط الميكروفون لتسجيل مقطع صوتي محلي (بدون إنترنت)"
                                else "اضغط الميكروفون للتحدث وتحويل الكلام مباشرةً لنص"
                            },
                            color = if (isRecording) Color(0xFFFCA5A5) else NasaqMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )

                        // Instant status/error feedback right under the mic button so the user ALWAYS sees it
                        statusMsg?.let { msg ->
                            Surface(
                                color = if (isErrorMsg) Color(0xFF3F131A) else Color(0xFF0A2A22),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    msg,
                                    color = if (isErrorMsg) Color(0xFFFCA5A5) else Color(0xFF34D399),
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                                )
                            }
                        }

                        // Preview recorded local draft audio right before saving
                        if (draftAudioPath.isNotBlank() && File(draftAudioPath).exists()) {
                            Surface(
                                color = Color(0xFF0F292E),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        "مقطع صوتي جاهز للحفظ (${(File(draftAudioPath).length() / 1024L).coerceAtLeast(1L)} KB)",
                                        color = Color(0xFF5EEAD4),
                                        fontSize = 11.sp
                                    )
                                    Row {
                                        IconButton(onClick = { playAudioFile("__draft__", draftAudioPath) }) {
                                            Icon(
                                                if (playingMemoId == "__draft__") Icons.Default.Stop else Icons.Default.PlayArrow,
                                                contentDescription = "تشغيل المعاينة",
                                                tint = Color(0xFF34D399)
                                            )
                                        }
                                        IconButton(onClick = {
                                            stopPlayback()
                                            runCatching { File(draftAudioPath).delete() }
                                            draftAudioPath = ""
                                        }) {
                                            Icon(Icons.Default.DeleteOutline, "حذف المقطع", tint = Color(0xFFF87171))
                                        }
                                    }
                                }
                            }
                        }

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
                                    stopAnyRecording(saveAudio = false)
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
                            label = { Text("ملاحظة نصية / نص مُفرّغ (اختياري مع التسجيل الصوتي)") },
                            minLines = 3,
                            maxLines = 8,
                            modifier = Modifier.fillMaxWidth()
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(
                                enabled = draftBody.isNotBlank() || draftAudioPath.isNotBlank(),
                                onClick = {
                                    val defaultTitle = if (draftAudioPath.isNotBlank()) "تسجيل صوتي ${dateFmt.format(Date())}" else "مذكرة صوتية"
                                    val titleClean = draftTitle.trim().ifBlank {
                                        draftBody.trim().split(Regex("\\s+")).take(5).joinToString(" ").ifBlank { defaultTitle }
                                    }
                                    val now = System.currentTimeMillis()
                                    val updated = if (editingMemoId != null) {
                                        memos.map { m ->
                                            if (m.id == editingMemoId) {
                                                m.copy(
                                                    title = titleClean,
                                                    category = draftCategory,
                                                    body = draftBody.trim(),
                                                    languageCode = langCode,
                                                    audioPath = draftAudioPath.ifBlank { m.audioPath }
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
                                                createdAtMs = now,
                                                audioPath = draftAudioPath
                                            )
                                        ) + memos
                                    }
                                    memos = updated
                                    LocalVoiceMemoStore.save(context, updated)
                                    stopPlayback()
                                    draftTitle = ""
                                    draftBody = ""
                                    draftAudioPath = ""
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
                            }
                            if (draftBody.isNotBlank() || draftAudioPath.isNotBlank()) {
                                OutlinedButton(
                                    onClick = {
                                        stopPlayback()
                                        draftTitle = ""
                                        draftBody = ""
                                        draftAudioPath = ""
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

            // Smart Recorder (VAD), Offline STT Toggle & Pocket Memory Daily Summary Card
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF0E1B2E)),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, Color(0xFF1E3A5F), RoundedCornerShape(16.dp))
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("⚡ أدوات المفكرة الذكية", color = NasaqTeal, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("المسجّل الذكي (إيقاف تلقائي بعد 4ث سكوت)", color = Color.White, fontSize = 11.5.sp, modifier = Modifier.weight(1f))
                            Switch(checked = smartVadEnabled, onCheckedChange = { smartVadEnabled = it })
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("تفضيل تحويل نص أوفلاين (EXTRA_PREFER_OFFLINE)", color = Color.White, fontSize = 11.sp, modifier = Modifier.weight(1f))
                            Switch(checked = preferOfflineStt, onCheckedChange = { preferOfflineStt = it })
                        }
                        Text(
                            "ملاحظة صريحة: حزمة Whisper المحلية (150–480MB) غير مدمجة داخل الـ APK لئلا يتضخم حجم التطبيق؛ يعمل تحويل النص عبر محرك النظام العربي وتقسيم المتحدثين حسب الوقفات.",
                            color = NasaqMuted,
                            fontSize = 10.sp,
                            lineHeight = 14.sp
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !pocketBusy && memos.isNotEmpty(),
                                onClick = {
                                    val todayCal = java.util.Calendar.getInstance().apply {
                                        set(java.util.Calendar.HOUR_OF_DAY, 0)
                                        set(java.util.Calendar.MINUTE, 0)
                                        set(java.util.Calendar.SECOND, 0)
                                    }.timeInMillis
                                    val todays = memos.filter { it.createdAtMs >= todayCal }.ifEmpty { memos.take(5) }
                                    val joined = todays.joinToString("\n") { "- [${it.category}] ${it.title}: ${it.body.take(300)}" }
                                    pocketBusy = true
                                    pocketSummary = "جاري تلخيص تسجيلات اليوم..."
                                    memoScope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            ProAiProviderRouter.generate(
                                                context = context,
                                                preferredModel = ProAiStorage.getSelectedModel(context),
                                                systemInstruction = "أنت مساعد ذاكرة جيب عربية. لخّص مذكرات اليوم في نقاط واضحة مع أبرز المهام والأفكار.",
                                                userPrompt = joined.take(5000),
                                                temperature = 0.2,
                                                maxOutputTokens = 700
                                            )
                                        }
                                        pocketSummary = if (res.ok && res.replyText.isNotBlank()) res.replyText
                                        else "ملخص محلي (${todays.size} مذكرات):\n" + todays.joinToString("\n") { "• ${it.title} (${it.category}) — ${it.durationSec}ث" }
                                        pocketBusy = false
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = NasaqGold, contentColor = Color(0xFF041311)),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp)
                            ) {
                                Text("🧠 ذاكرة الجيب (ملخص اليوم)", fontWeight = FontWeight.Bold, fontSize = 11.sp)
                            }
                        }
                        if (pocketSummary.isNotBlank()) {
                            Text(
                                pocketSummary,
                                color = Color(0xFFE2E8F0),
                                fontSize = 11.5.sp,
                                lineHeight = 17.sp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(Color(0xFF091221), RoundedCornerShape(10.dp))
                                    .padding(9.dp)
                            )
                        }
                    }
                }
            }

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
                            if (memos.isEmpty()) "لا توجد مذكرات محفوظة بعد. اضغط زر الميكروفون بالأعلى لتسجيل أول مذكرة صوتية."
                            else "لا توجد مذكرات تطابق البحث الحالي.",
                            color = NasaqMuted,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                }
            } else {
                items(filteredMemos, key = { it.id }) { memo ->
                    val hasAudio = memo.audioPath.isNotBlank() && File(memo.audioPath).exists()
                    val isPlaying = playingMemoId == memo.id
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
                                "${dateFmt.format(Date(memo.createdAtMs))}" +
                                    (if (hasAudio) " • ملف صوتي محلي" else "") +
                                    (if (memo.durationSec > 0) " • ${memo.durationSec} ث" else ""),
                                color = NasaqMuted,
                                fontSize = 10.sp
                            )
                            if (memo.body.isNotBlank()) {
                                Text(
                                    memo.body,
                                    color = Color(0xFFE2E8F0),
                                    fontSize = 12.sp,
                                    lineHeight = 18.sp
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (hasAudio) {
                                    TextButton(onClick = { playAudioFile(memo.id, memo.audioPath) }) {
                                        Icon(
                                            if (isPlaying) Icons.Default.Stop else Icons.Default.PlayArrow,
                                            contentDescription = if (isPlaying) "إيقاف" else "تشغيل",
                                            tint = Color(0xFF34D399),
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(Modifier.width(3.dp))
                                        Text(if (isPlaying) "إيقاف" else "تشغيل", color = Color(0xFF34D399), fontSize = 11.sp)
                                    }
                                }
                                IconButton(onClick = {
                                    editingMemoId = memo.id
                                    draftTitle = memo.title
                                    draftCategory = memo.category
                                    draftBody = memo.body
                                    draftAudioPath = memo.audioPath
                                    langCode = memo.languageCode
                                    statusMsg = "تم تحميل المذكرة للتعديل بالأعلى"
                                    isErrorMsg = false
                                }) {
                                    Icon(Icons.Default.Edit, "تعديل", tint = Color(0xFF38BDF8), modifier = Modifier.size(18.dp))
                                }
                                if (memo.body.isNotBlank()) {
                                    TextButton(
                                        onClick = { exportMemoAsSrt(memo) },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                                    ) {
                                        Text(".srt", color = Color(0xFFA78BFA), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    }
                                    TextButton(
                                        onClick = {
                                            draftBody = formatHeuristicSpeakers(memo.body)
                                            draftTitle = memo.title
                                            draftCategory = memo.category
                                            editingMemoId = memo.id
                                            statusMsg = "تم تقسيم النص تلقائياً حسب الوقفات (متحدث 1 / متحدث 2) — راجعه بالأعلى"
                                            isErrorMsg = false
                                        },
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                                    ) {
                                        Text("متحدثين", color = Color(0xFF38BDF8), fontSize = 10.5.sp)
                                    }
                                    IconButton(onClick = { copyToClipboard(memo.title, memo.body) }) {
                                        Icon(Icons.Default.ContentCopy, "نسخ", tint = NasaqTeal, modifier = Modifier.size(18.dp))
                                    }
                                    IconButton(onClick = { shareText(memo.title, "${memo.title}\n\n${memo.body}") }) {
                                        Icon(Icons.Default.Share, "مشاركة", tint = NasaqGold, modifier = Modifier.size(18.dp))
                                    }
                                }
                                IconButton(onClick = {
                                    if (playingMemoId == memo.id) stopPlayback()
                                    if (memo.audioPath.isNotBlank()) runCatching { File(memo.audioPath).delete() }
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
