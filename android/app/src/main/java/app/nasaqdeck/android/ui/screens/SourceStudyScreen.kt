package app.nasaqdeck.android.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.nasaqdeck.android.pro.ProAiProviderRouter
import app.nasaqdeck.android.pro.ProAiStorage
import app.nasaqdeck.android.pro.ProSecretsVault
import app.nasaqdeck.android.pro.browser.ProBrowserDownloads
import app.nasaqdeck.android.pro.browser.ProBrowserManager
import app.nasaqdeck.android.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

private data class StudySourceFile(
    val path: String,
    val content: String,
    val linesCount: Int,
    val sizeBytes: Int
)

private data class StudyProjectSummary(
    val permissions: List<String> = emptyList(),
    val activities: List<String> = emptyList(),
    val services: List<String> = emptyList(),
    val receivers: List<String> = emptyList(),
    val providers: List<String> = emptyList(),
    val dependencies: List<String> = emptyList()
)

private data class StudyChatItem(
    val isUser: Boolean,
    val text: String,
    val meta: String = ""
)

private object SourceStudyGuard {
    const val MAX_FILES = 120
    const val MAX_FILE_BYTES = 120_000
    const val MAX_TOTAL_BYTES = 6_000_000

    val REJECTED_BINARY_EXTS = setOf(
        "apk", "dex", "so", "class", "jar", "aab", "odex", "vdex", "oat",
        "exe", "dll", "dylib", "bin", "elf", "xapk", "apks"
    )

    val ALLOWED_TEXT_EXTS = setOf(
        "kt", "kts", "java", "xml", "gradle", "json", "ts", "tsx", "js", "jsx",
        "py", "md", "txt", "properties", "yaml", "yml", "html", "css", "sql",
        "sh", "toml", "c", "cpp", "h", "swift", "dart", "go", "rs", "cfg", "ini", "pro"
    )

    private val SKIPPED_DIR_SEGMENTS = setOf(
        "node_modules", ".git", "build", ".gradle", ".idea", "dist", "__pycache__"
    )

    fun extensionOf(name: String): String =
        name.substringAfterLast('.', "").lowercase()

    fun isSafeArchiveEntryPath(rawPath: String): Boolean {
        if (rawPath.isBlank()) return false
        val normalized = rawPath.replace('\\', '/')
        if (normalized.startsWith("/") || normalized.contains("..") || normalized.contains(":")) {
            return false
        }
        val parts = normalized.split('/')
        if (parts.any { it in SKIPPED_DIR_SEGMENTS }) return false
        return true
    }

    fun isBinaryRejected(name: String): Boolean = extensionOf(name) in REJECTED_BINARY_EXTS

    fun isAllowedTextFile(name: String): Boolean {
        val base = name.substringAfterLast('/')
        if (base.equals("Dockerfile", ignoreCase = true) ||
            base.equals("Makefile", ignoreCase = true) ||
            base.equals("README", ignoreCase = true)
        ) return true
        return extensionOf(base) in ALLOWED_TEXT_EXTS
    }
}

private fun queryDisplayName(context: Context, uri: Uri): String {
    return runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment.orEmpty().substringAfterLast('/')
}

private fun looksLikeZipUri(context: Context, uri: Uri): Boolean {
    val name = queryDisplayName(context, uri).lowercase()
    if (name.endsWith(".zip") || name.endsWith(".xzip")) return true
    val mime = runCatching { context.contentResolver.getType(uri).orEmpty().lowercase() }.getOrDefault("")
    if (mime.contains("zip")) return true
    return runCatching {
        context.contentResolver.openInputStream(uri)?.use { ins ->
            val hdr = ByteArray(4)
            val n = ins.read(hdr)
            n >= 4 && hdr[0] == 0x50.toByte() && hdr[1] == 0x4B.toByte() &&
                (hdr[2] == 0x03.toByte() || hdr[2] == 0x05.toByte() || hdr[2] == 0x07.toByte())
        } ?: false
    }.getOrDefault(false)
}

private data class ImportAuditEntry(
    val path: String,
    val status: String, // ACCEPTED, REJECTED_BINARY, SKIPPED_SIZE, SKIPPED_NON_TEXT, SKIPPED_BINARY_BYTES, BLOCKED_PATH, ERROR
    val reason: String,
    val sizeBytes: Long = 0L
)

private data class ImportResult(
    val files: List<StudySourceFile>,
    val rejectedCount: Int,
    val skippedCount: Int,
    val rejectedBinaryWarning: Boolean,
    val statusMessage: String,
    val auditEntries: List<ImportAuditEntry> = emptyList(),
    val sourceLabel: String = ""
)

private suspend fun importSourceZip(context: Context, uri: Uri): ImportResult = withContext(Dispatchers.IO) {
    val fileName = queryDisplayName(context, uri)
    val audit = mutableListOf<ImportAuditEntry>()
    if (SourceStudyGuard.isBinaryRejected(fileName)) {
        val ext = SourceStudyGuard.extensionOf(fileName).uppercase().ifBlank { "BIN" }
        audit.add(
            ImportAuditEntry(
                path = fileName,
                status = "REJECTED_BINARY",
                reason = "امتداد ثنائي/مجمّع غير مدعوم ($ext). هذه الشاشة مخصصة للأكواد المصدرية النصية فقط."
            )
        )
        return@withContext ImportResult(
            files = emptyList(),
            rejectedCount = 1,
            skippedCount = 0,
            rejectedBinaryWarning = true,
            statusMessage = "تم رفض الملف ($fileName). هذا المستكشف مخصص لأرشيفات الأكواد المصدرية النصية (.zip) فقط وليس ملفات التطبيقات المجمّعة (APK/DEX/JAR).",
            auditEntries = audit,
            sourceLabel = fileName
        )
    }

    val collected = mutableListOf<StudySourceFile>()
    var rejected = 0
    var skipped = 0
    var rejectedBinary = false
    var totalBytes = 0

    runCatching {
        context.contentResolver.openInputStream(uri)?.use { raw ->
            ZipInputStream(raw).use { zis ->
                val buffer = ByteArray(8192)
                var entry = zis.nextEntry
                while (entry != null && collected.size < SourceStudyGuard.MAX_FILES && totalBytes < SourceStudyGuard.MAX_TOTAL_BYTES) {
                    val entryPath = entry.name.replace('\\', '/')
                    if (!entry.isDirectory) {
                        when {
                            !SourceStudyGuard.isSafeArchiveEntryPath(entryPath) -> {
                                skipped++
                                if (audit.size < 200) audit.add(ImportAuditEntry(entryPath, "BLOCKED_PATH", "مسار غير آمن أو مجلد بناء مستبعد"))
                            }
                            SourceStudyGuard.isBinaryRejected(entryPath) -> {
                                rejected++
                                rejectedBinary = true
                                val ext = SourceStudyGuard.extensionOf(entryPath).uppercase()
                                if (audit.size < 200) audit.add(ImportAuditEntry(entryPath, "REJECTED_BINARY", "ملف ثنائي/مجمّع مرفوض ($ext)"))
                            }
                            !SourceStudyGuard.isAllowedTextFile(entryPath) -> {
                                skipped++
                                val ext = SourceStudyGuard.extensionOf(entryPath).ifBlank { "no-ext" }
                                if (audit.size < 200) audit.add(ImportAuditEntry(entryPath, "SKIPPED_NON_TEXT", "امتداد غير نصي مستبعد (.$ext)"))
                            }
                            else -> {
                                val out = ByteArrayOutputStream()
                                var readCount: Int
                                var exceeded = false
                                while (zis.read(buffer).also { readCount = it } != -1) {
                                    if (out.size() + readCount > SourceStudyGuard.MAX_FILE_BYTES) {
                                        exceeded = true
                                        break
                                    }
                                    out.write(buffer, 0, readCount)
                                }
                                if (exceeded) {
                                    skipped++
                                    if (audit.size < 200) audit.add(ImportAuditEntry(entryPath, "SKIPPED_SIZE", "تجاوز الحد الأقصى للملف (120KB)", out.size().toLong()))
                                } else {
                                    val bytes = out.toByteArray()
                                    if (bytes.any { it.toInt() == 0 }) {
                                        skipped++
                                        if (audit.size < 200) audit.add(ImportAuditEntry(entryPath, "SKIPPED_BINARY_BYTES", "يحتوي بايتات صفرية (محتوى ثنائي)", bytes.size.toLong()))
                                    } else {
                                        val text = bytes.toString(Charsets.UTF_8)
                                        totalBytes += bytes.size
                                        collected.add(
                                            StudySourceFile(
                                                path = entryPath,
                                                content = text,
                                                linesCount = text.count { it == '\n' } + 1,
                                                sizeBytes = bytes.size
                                            )
                                        )
                                        if (audit.size < 200) audit.add(ImportAuditEntry(entryPath, "ACCEPTED", "ملف نصي UTF-8 مقبول", bytes.size.toLong()))
                                    }
                                }
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }
    }.onFailure { err ->
        audit.add(ImportAuditEntry(fileName, "ERROR", "خطأ فك ZIP: ${err.localizedMessage ?: "صيغة غير صالحة"}"))
        return@withContext ImportResult(
            files = emptyList(),
            rejectedCount = rejected,
            skippedCount = skipped,
            rejectedBinaryWarning = rejectedBinary,
            statusMessage = "تعذر قراءة ملف ZIP: ${err.localizedMessage ?: "صيغة غير صالحة"}",
            auditEntries = audit,
            sourceLabel = fileName
        )
    }

    val sorted = collected.sortedBy { it.path.lowercase() }
    val msg = buildString {
        append("تم استيراد ${sorted.size} ملف مصدري نصي من الأرشيف")
        if (rejected > 0) append(" • تم تجاهل $rejected ملف ثنائي/مجمّع")
        if (skipped > 0) append(" • تم تخطي $skipped ملف غير نصي أو ضخم")
        if (sorted.size >= SourceStudyGuard.MAX_FILES) append(" (وصل للحد الآمن ${SourceStudyGuard.MAX_FILES} ملف)")
    }
    ImportResult(sorted, rejected, skipped, rejectedBinary, msg, audit, fileName)
}

private suspend fun importIndividualSourceFiles(context: Context, uris: List<Uri>): ImportResult = withContext(Dispatchers.IO) {
    val collected = mutableListOf<StudySourceFile>()
    val audit = mutableListOf<ImportAuditEntry>()
    var rejected = 0
    var skipped = 0
    var rejectedBinary = false
    var totalBytes = 0

    for (uri in uris) {
        val name = queryDisplayName(context, uri).ifBlank { "file_${collected.size + 1}.txt" }
        if (collected.size >= SourceStudyGuard.MAX_FILES || totalBytes >= SourceStudyGuard.MAX_TOTAL_BYTES) {
            skipped++
            audit.add(ImportAuditEntry(name, "SKIPPED_SIZE", "تم تجاوز الحد الإجمالي للاستيراد الآمن"))
            continue
        }
        when {
            SourceStudyGuard.isBinaryRejected(name) -> {
                rejected++
                rejectedBinary = true
                val ext = SourceStudyGuard.extensionOf(name).uppercase()
                audit.add(ImportAuditEntry(name, "REJECTED_BINARY", "امتداد ثنائي/مجمّع غير مدعوم ($ext) — مسموح بالكود النصي فقط"))
            }
            !SourceStudyGuard.isAllowedTextFile(name) -> {
                skipped++
                val ext = SourceStudyGuard.extensionOf(name).ifBlank { "no-ext" }
                audit.add(ImportAuditEntry(name, "SKIPPED_NON_TEXT", "امتداد غير نصي مستبعد (.$ext)"))
            }
            else -> {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var n: Int
                        var tooLarge = false
                        while (input.read(buf).also { n = it } != -1) {
                            if (out.size() + n > SourceStudyGuard.MAX_FILE_BYTES) {
                                tooLarge = true
                                break
                            }
                            out.write(buf, 0, n)
                        }
                        if (tooLarge) {
                            skipped++
                            audit.add(ImportAuditEntry(name, "SKIPPED_SIZE", "أكبر من الحد المسموح (120KB)", out.size().toLong()))
                        } else {
                            val bytes = out.toByteArray()
                            if (bytes.any { it.toInt() == 0 }) {
                                skipped++
                                audit.add(ImportAuditEntry(name, "SKIPPED_BINARY_BYTES", "يحتوي بايتات ثنائية صفرية", bytes.size.toLong()))
                            } else {
                                val text = bytes.toString(Charsets.UTF_8)
                                totalBytes += bytes.size
                                collected.add(
                                    StudySourceFile(
                                        path = name,
                                        content = text,
                                        linesCount = text.count { it == '\n' } + 1,
                                        sizeBytes = bytes.size
                                    )
                                )
                                audit.add(ImportAuditEntry(name, "ACCEPTED", "ملف نصي UTF-8 مقبول", bytes.size.toLong()))
                            }
                        }
                    }
                }.onFailure { err ->
                    skipped++
                    audit.add(ImportAuditEntry(name, "ERROR", "خطأ قراءة: ${err.localizedMessage ?: "غير معروف"}"))
                }
            }
        }
    }

    val msg = buildString {
        append("تم استيراد ${collected.size} ملف مصدري")
        if (rejected > 0) append(" • تم رفض $rejected ملف مجمّع/ثنائي (APK/DEX/JAR/SO)")
        if (skipped > 0) append(" • تم تخطي $skipped ملف غير نصي أو أكبر من 120KB")
    }
    ImportResult(collected, rejected, skipped, rejectedBinary, msg, audit, "${uris.size} ملف")
}

private fun analyzeImportedProject(files: List<StudySourceFile>): StudyProjectSummary {
    val permissions = LinkedHashSet<String>()
    val activities = LinkedHashSet<String>()
    val services = LinkedHashSet<String>()
    val receivers = LinkedHashSet<String>()
    val providers = LinkedHashSet<String>()
    val dependencies = LinkedHashSet<String>()

    val permRegex = Regex("""<uses-permission[^>]*android:name\s*=\s*["']([^"']+)["']""")
    val actRegex = Regex("""<activity[^>]*android:name\s*=\s*["']([^"']+)["']""")
    val svcRegex = Regex("""<service[^>]*android:name\s*=\s*["']([^"']+)["']""")
    val rcvRegex = Regex("""<receiver[^>]*android:name\s*=\s*["']([^"']+)["']""")
    val prvRegex = Regex("""<provider[^>]*android:name\s*=\s*["']([^"']+)["']""")
    val gradleDepRegex = Regex("""(?:implementation|api|compileOnly|kapt|ksp|testImplementation)\s*\(?\s*["']([^"']+:[^"']+)["']""")

    for (f in files) {
        val lower = f.path.lowercase()
        if (lower.endsWith("androidmanifest.xml")) {
            permRegex.findAll(f.content).forEach { permissions.add(it.groupValues[1]) }
            actRegex.findAll(f.content).forEach { activities.add(it.groupValues[1]) }
            svcRegex.findAll(f.content).forEach { services.add(it.groupValues[1]) }
            rcvRegex.findAll(f.content).forEach { receivers.add(it.groupValues[1]) }
            prvRegex.findAll(f.content).forEach { providers.add(it.groupValues[1]) }
        }
        if (lower.endsWith("build.gradle") || lower.endsWith("build.gradle.kts")) {
            gradleDepRegex.findAll(f.content).forEach { dependencies.add(it.groupValues[1]) }
        }
        if (lower.endsWith("package.json")) {
            runCatching {
                val root = JSONObject(f.content)
                listOf("dependencies", "devDependencies").forEach { section ->
                    val obj = root.optJSONObject(section) ?: return@forEach
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        dependencies.add("$k: ${obj.optString(k)}")
                    }
                }
            }
        }
    }

    return StudyProjectSummary(
        permissions = permissions.toList(),
        activities = activities.toList(),
        services = services.toList(),
        receivers = receivers.toList(),
        providers = providers.toList(),
        dependencies = dependencies.take(80).toList()
    )
}

private fun buildStudyContextForAi(
    files: List<StudySourceFile>,
    summary: StudyProjectSummary,
    question: String
): String {
    val keywords = question.lowercase()
        .split(Regex("[^a-zA-Z0-9_\u0600-\u06FF]+"))
        .filter { it.length >= 3 }
        .distinct()

    val ranked = files.map { f ->
        val pathLower = f.path.lowercase()
        val contentLower = f.content.lowercase()
        var score = 0
        if (pathLower.endsWith("androidmanifest.xml")) score += 8
        if (pathLower.endsWith("build.gradle.kts") || pathLower.endsWith("build.gradle") || pathLower.endsWith("package.json")) score += 6
        if (pathLower.contains("mainactivity") || pathLower.contains("readme")) score += 4
        keywords.forEach { kw ->
            if (pathLower.contains(kw)) score += 5
            if (contentLower.contains(kw)) score += 2
        }
        f to score
    }.sortedByDescending { it.second }.take(6)

    return buildString {
        appendLine("=== ملخص المشروع مفتوح المصدر (${files.size} ملف نصي مستورد) ===")
        appendLine("قائمة الملفات (أول 40): " + files.take(40).joinToString(", ") { it.path })
        if (summary.permissions.isNotEmpty()) {
            appendLine("الصلاحيات (${summary.permissions.size}): ${summary.permissions.take(30).joinToString(", ")}")
        }
        if (summary.services.isNotEmpty()) {
            appendLine("الخدمات (Services): ${summary.services.take(20).joinToString(", ")}")
        }
        if (summary.activities.isNotEmpty()) {
            appendLine("الشاشات (Activities): ${summary.activities.take(20).joinToString(", ")}")
        }
        if (summary.dependencies.isNotEmpty()) {
            appendLine("المكتبات/الاعتمادات: ${summary.dependencies.take(30).joinToString(", ")}")
        }
        appendLine()
        appendLine("=== مقاطع من أكثر الملفات صلة بسؤال المستخدم ===")
        var budget = 11_000
        for ((file, _) in ranked) {
            if (budget <= 400) break
            val slice = file.content.take(minOf(2400, budget))
            appendLine("--- FILE: ${file.path} ---")
            appendLine(slice)
            appendLine()
            budget -= slice.length
        }
        appendLine("=== سؤال المستخدم للتعلّم ===")
        appendLine(question)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SourceStudyScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var importedFiles by remember { mutableStateOf<List<StudySourceFile>>(emptyList()) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var isBinaryWarning by remember { mutableStateOf(false) }
    var isImporting by remember { mutableStateOf(false) }

    var activeTab by remember { mutableIntStateOf(0) } // 0 summary, 1 files/search, 2 AI study, 3 inspector
    var searchQuery by remember { mutableStateOf("") }
    var selectedFilePath by remember { mutableStateOf<String?>(null) }
    var auditEntries by remember { mutableStateOf<List<ImportAuditEntry>>(emptyList()) }
    var lastImportLabel by remember { mutableStateOf("") }

    var questionText by remember { mutableStateOf("") }
    var isAskingAi by remember { mutableStateOf(false) }
    var chatMessages by remember { mutableStateOf<List<StudyChatItem>>(emptyList()) }

    val summary = remember(importedFiles) { analyzeImportedProject(importedFiles) }
    val selectedFile = remember(importedFiles, selectedFilePath) {
        importedFiles.firstOrNull { it.path == selectedFilePath } ?: importedFiles.firstOrNull()
    }
    val hasApiKey = remember(activeTab, isAskingAi) {
        ProAiStorage.getApiKey(context).isNotBlank() || ProSecretsVault.loadGeminiKeys(context).isNotEmpty()
    }

    var selectedFolder by remember { mutableStateOf("الكل") }
    val folderOptions = remember(importedFiles) {
        val dirs = importedFiles.map { f ->
            val slash = f.path.lastIndexOf('/')
            if (slash > 0) f.path.substring(0, slash) else "(الجذر)"
        }.distinct().sorted()
        listOf("الكل") + dirs
    }
    val filteredFiles = remember(importedFiles, searchQuery, selectedFolder) {
        val q = searchQuery.trim().lowercase()
        importedFiles.filter { f ->
            val folder = f.path.lastIndexOf('/').let { if (it > 0) f.path.substring(0, it) else "(الجذر)" }
            val matchFolder = selectedFolder == "الكل" || folder == selectedFolder
            val matchQuery = q.isBlank() || f.path.lowercase().contains(q) || f.content.lowercase().contains(q)
            matchFolder && matchQuery
        }
    }

    val zipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            isImporting = true
            scope.launch {
                val res = if (looksLikeZipUri(context, uri)) importSourceZip(context, uri) else importIndividualSourceFiles(context, listOf(uri))
                selectedFolder = "الكل"
                importedFiles = res.files
                selectedFilePath = res.files.firstOrNull()?.path
                statusMessage = res.statusMessage
                isBinaryWarning = res.rejectedBinaryWarning
                auditEntries = res.auditEntries
                lastImportLabel = res.sourceLabel
                isImporting = false
                if (res.rejectedBinaryWarning && res.files.isEmpty()) activeTab = 3
                else if (res.files.isNotEmpty()) activeTab = 0
            }
        }
    }

    val filesPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            isImporting = true
            scope.launch {
                val res = importIndividualSourceFiles(context, uris)
                val merged = (importedFiles + res.files)
                    .associateBy { it.path }
                    .values
                    .sortedBy { it.path.lowercase() }
                    .take(SourceStudyGuard.MAX_FILES)
                importedFiles = merged
                if (selectedFilePath == null) selectedFilePath = merged.firstOrNull()?.path
                statusMessage = res.statusMessage
                isBinaryWarning = res.rejectedBinaryWarning
                auditEntries = (res.auditEntries + auditEntries).take(200)
                lastImportLabel = res.sourceLabel
                isImporting = false
                if (res.rejectedBinaryWarning && res.files.isEmpty()) activeTab = 3
            }
        }
    }

    // Auto-import file handed over from Browser Download Manager ("تحليل في مستكشف الأكواد")
    LaunchedEffect(Unit) {
        val pendingUri = ProBrowserDownloads.consumePendingSourceStudyUri() ?: return@LaunchedEffect
        isImporting = true
        val res = if (looksLikeZipUri(context, pendingUri)) {
            importSourceZip(context, pendingUri)
        } else {
            importIndividualSourceFiles(context, listOf(pendingUri))
        }
        selectedFolder = "الكل"
        importedFiles = res.files
        selectedFilePath = res.files.firstOrNull()?.path
        statusMessage = "من مدير التنزيلات: ${res.statusMessage}"
        isBinaryWarning = res.rejectedBinaryWarning
        auditEntries = res.auditEntries
        lastImportLabel = res.sourceLabel
        isImporting = false
        activeTab = if (res.rejectedBinaryWarning && res.files.isEmpty()) 3 else 0
    }

    fun askAiStudy(promptToSend: String) {
        val clean = promptToSend.trim()
        if (clean.isBlank() || isAskingAi) return
        if (importedFiles.isEmpty()) {
            statusMessage = "استورد ملفات مشروع مفتوح المصدر أو أرشيف ZIP نصي أولاً ليقوم الذكاء بشرحه."
            isBinaryWarning = false
            return
        }
        val preferredModel = ProAiStorage.getSelectedModel(context)
        chatMessages = chatMessages + StudyChatItem(isUser = true, text = clean)
        questionText = ""
        isAskingAi = true

        scope.launch {
            val sysPrompt = """
                أنت مهندس برمجيات ومدرّس تقني تساعد المستخدم على فهم الأكواد المصدرية **مفتوحة المصدر** فقط بغرض التعلّم وتصميم تطبيقاته الخاصة مستقبلاً بطريقة نظيفة وآمنة.
                أجب بالعربية الواضحة والمنظمة، واشرح البنية المعمارية ودور الملفات والصلاحيات والمكتبات، وقدّم خطوات عملية مقترحة لبناء ميزة مشابهة من الصفر.
                لا تخترع ملفات غير موجودة في المقاطع المرسلة.
            """.trimIndent()

            val userPayload = buildStudyContextForAi(importedFiles, summary, clean)
            val result = withContext(Dispatchers.IO) {
                ProAiProviderRouter.generate(
                    context = context,
                    preferredModel = preferredModel,
                    systemInstruction = sysPrompt,
                    userPrompt = userPayload,
                    screenshotBase64 = null,
                    geminiHistory = null,
                    temperature = 0.25,
                    maxOutputTokens = 1600
                )
            }

            chatMessages = if (result.ok) {
                chatMessages + StudyChatItem(
                    isUser = false,
                    text = result.replyText,
                    meta = "${result.usedModel} · ${result.usedKeyLabel}"
                )
            } else {
                chatMessages + StudyChatItem(
                    isUser = false,
                    text = "تعذر الحصول على رد الذكاء: ${result.errorMessage ?: "تأكد من إضافة مفتاح API في إعدادات الذكي Pro."}",
                    meta = "خطأ اتصال"
                )
            }
            isAskingAi = false
        }
    }

    Scaffold(
        containerColor = NasaqObsidian,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("مستكشف الأكواد المفتوحة للتعلّم", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        Text("تحليل المشاريع النصية مفتوحة المصدر فقط", fontSize = 11.sp, color = NasaqMuted)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "رجوع", tint = NasaqTeal)
                    }
                },
                actions = {
                    if (importedFiles.isNotEmpty()) {
                        IconButton(
                            onClick = {
                                importedFiles = emptyList()
                                selectedFilePath = null
                                chatMessages = emptyList()
                                searchQuery = ""
                                statusMessage = "تم تفريغ المشروع المستورد من الذاكرة."
                                isBinaryWarning = false
                            }
                        ) {
                            Icon(Icons.Default.DeleteOutline, contentDescription = "مسح", tint = Color(0xFFF87171))
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = NasaqSurface)
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Educational Boundary & Import Controls
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF102433)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Shield, null, tint = NasaqTeal, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "تحليل تعليمي للأكواد مفتوحة المصدر فقط (يرفض APK / DEX / SO / JAR)",
                            fontSize = 11.sp,
                            color = Color(0xFFBAE6FD),
                            fontWeight = FontWeight.Medium
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(
                            enabled = !isImporting,
                            onClick = {
                                zipPicker.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = NasaqTeal, contentColor = Color(0xFF041311)),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.FolderZip, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("استيراد ZIP مصدري", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                        OutlinedButton(
                            enabled = !isImporting,
                            onClick = { filesPicker.launch(arrayOf("*/*")) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.FolderOpen, null, modifier = Modifier.size(16.dp), tint = NasaqGold)
                            Spacer(Modifier.width(5.dp))
                            Text("إضافة ملفات نصية", fontSize = 11.sp, color = NasaqGold)
                        }
                    }
                    if (isImporting) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = NasaqTeal)
                    }
                }
            }

            statusMessage?.let { msg ->
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (isBinaryWarning) Color(0xFF3B1D1D) else Color(0xFF102A24)
                    ),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            if (isBinaryWarning) Icons.Default.WarningAmber else Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = if (isBinaryWarning) Color(0xFFFCA5A5) else NasaqTeal,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            msg,
                            color = if (isBinaryWarning) Color(0xFFFECACA) else Color(0xFFD1FAE5),
                            fontSize = 11.sp,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            // Inner 4 Tabs
            TabRow(
                selectedTabIndex = activeTab,
                containerColor = NasaqSurface,
                contentColor = NasaqTeal
            ) {
                Tab(
                    selected = activeTab == 0,
                    onClick = { activeTab = 0 },
                    text = { Text("الملخص", fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                )
                Tab(
                    selected = activeTab == 1,
                    onClick = { activeTab = 1 },
                    text = { Text("الملفات", fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                )
                Tab(
                    selected = activeTab == 2,
                    onClick = { activeTab = 2 },
                    text = { Text("الذكي", fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                )
                Tab(
                    selected = activeTab == 3,
                    onClick = { activeTab = 3 },
                    text = {
                        Text(
                            if (auditEntries.any { it.status == "REJECTED_BINARY" || it.status == "ERROR" }) "الفاحص !" else "الفاحص",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (auditEntries.any { it.status == "REJECTED_BINARY" || it.status == "ERROR" }) Color(0xFFFCA5A5) else Color.Unspecified
                        )
                    }
                )
            }

            when (activeTab) {
                0 -> {
                    if (importedFiles.isEmpty()) {
                        EmptyStudyPlaceholder()
                    } else {
                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            item {
                                val totalLines = importedFiles.sumOf { it.linesCount }
                                val totalKb = (importedFiles.sumOf { it.sizeBytes } / 1024).coerceAtLeast(1)
                                SummaryCard(
                                    title = "إحصائيات المشروع النصي",
                                    icon = Icons.Default.Layers,
                                    tint = NasaqTeal,
                                    itemsList = listOf(
                                        "عدد الملفات المستوردة: ${importedFiles.size} (الحد الآمن ${SourceStudyGuard.MAX_FILES})",
                                        "إجمالي الأسطر التقريبي: $totalLines سطر",
                                        "الحجم النصي الكلي: ~$totalKb KB"
                                    )
                                )
                                Spacer(Modifier.height(8.dp))
                                Button(
                                    onClick = {
                                        val brief = buildString {
                                            append("المصدر: ${lastImportLabel.ifBlank { "مشروع مستورد" }} | ")
                                            append("الملفات (${importedFiles.size}): ${importedFiles.take(18).joinToString(", ") { it.path }}")
                                            if (summary.permissions.isNotEmpty()) append(" | الصلاحيات: ${summary.permissions.take(10).joinToString(", ")}")
                                            if (summary.dependencies.isNotEmpty()) append(" | المكتبات: ${summary.dependencies.take(8).joinToString(", ")}")
                                        }.take(950)
                                        val session = ProAiStorage.getOrCreateActiveSession(context)
                                        ProAiStorage.updateSessionWorkingMemory(
                                            context,
                                            session.id,
                                            mapOf("ملخص_تحليل_الأكواد" to brief)
                                        )
                                        ProBrowserManager.updateMemory(mapOf("ملخص_تحليل_الأكواد" to brief))
                                        statusMessage = "تم إرسال ملخص التحليل إلى الذاكرة المشتركة للمتصفح والعائم ✓"
                                        isBinaryWarning = false
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7C3AED), contentColor = Color.White),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Default.Hub, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("مشاركة التحليل مع المتصفح الذكي والمساعد العائم", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            if (summary.permissions.isNotEmpty()) {
                                item {
                                    SummaryCard(
                                        title = "الصلاحيات في AndroidManifest (${summary.permissions.size})",
                                        icon = Icons.Default.Shield,
                                        tint = NasaqGold,
                                        itemsList = summary.permissions
                                    )
                                }
                            }
                            if (summary.services.isNotEmpty() || summary.activities.isNotEmpty() || summary.receivers.isNotEmpty() || summary.providers.isNotEmpty()) {
                                item {
                                    val comps = buildList {
                                        summary.activities.forEach { add("Activity: $it") }
                                        summary.services.forEach { add("Service: $it") }
                                        summary.receivers.forEach { add("Receiver: $it") }
                                        summary.providers.forEach { add("Provider: $it") }
                                    }
                                    SummaryCard(
                                        title = "المكونات الرئيسية للتطبيق (${comps.size})",
                                        icon = Icons.Default.Code,
                                        tint = Color(0xFF38BDF8),
                                        itemsList = comps
                                    )
                                }
                            }
                            if (summary.dependencies.isNotEmpty()) {
                                item {
                                    SummaryCard(
                                        title = "المكتبات والاعتمادات المكتشفة (${summary.dependencies.size})",
                                        icon = Icons.Default.Description,
                                        tint = Color(0xFFA78BFA),
                                        itemsList = summary.dependencies
                                    )
                                }
                            }
                            if (summary.permissions.isEmpty() && summary.dependencies.isEmpty()) {
                                item {
                                    Card(
                                        colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                                        shape = RoundedCornerShape(14.dp)
                                    ) {
                                        Text(
                                            "لم يتم العثور على AndroidManifest.xml أو build.gradle أو package.json ضمن الملفات المستوردة. يمكنك تصفح الملفات النصية في تبويب «الملفات والبحث» أو سؤال الذكاء مباشرة.",
                                            color = NasaqMuted,
                                            fontSize = 12.sp,
                                            modifier = Modifier.padding(12.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                1 -> {
                    if (importedFiles.isEmpty()) {
                        EmptyStudyPlaceholder()
                    } else {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            leadingIcon = { Icon(Icons.Default.Search, null, tint = NasaqTeal) },
                            trailingIcon = {
                                if (searchQuery.isNotBlank()) {
                                    IconButton(onClick = { searchQuery = "" }) {
                                        Icon(Icons.Default.Close, null, tint = NasaqMuted)
                                    }
                                }
                            },
                            label = { Text("ابحث بالاسم أو داخل الكود...") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        // Folder filter chips (shows extracted ZIP folders cleanly)
                        if (folderOptions.size > 2) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                folderOptions.forEach { folder ->
                                    val active = selectedFolder == folder
                                    FilterChip(
                                        selected = active,
                                        onClick = { selectedFolder = folder },
                                        label = {
                                            Text(
                                                if (folder == "الكل") "الكل (${importedFiles.size})" else "📁 $folder",
                                                fontSize = 10.5.sp,
                                                maxLines = 1
                                            )
                                        }
                                    )
                                }
                            }
                        }

                        // File selector strip
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 170.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            items(filteredFiles, key = { it.path }) { f ->
                                val selected = f.path == selectedFile?.path
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(
                                            if (selected) NasaqTeal.copy(alpha = 0.16f) else NasaqSurface,
                                            RoundedCornerShape(10.dp)
                                        )
                                        .border(
                                            1.dp,
                                            if (selected) NasaqTeal else Color.Transparent,
                                            RoundedCornerShape(10.dp)
                                        )
                                        .clickable { selectedFilePath = f.path }
                                        .padding(horizontal = 10.dp, vertical = 7.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        f.path,
                                        color = if (selected) NasaqTeal else Color(0xFFE2E8F0),
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text("${f.linesCount} سطر", color = NasaqMuted, fontSize = 10.sp)
                                }
                            }
                        }

                        // Code viewer with line numbers
                        selectedFile?.let { file ->
                            val numbered = remember(file.path, file.content) {
                                file.content.lines().mapIndexed { idx, line ->
                                    "${(idx + 1).toString().padStart(4, ' ')} | $line"
                                }.joinToString("\n")
                            }
                            Card(
                                colors = CardDefaults.cardColors(containerColor = Color(0xFF0A0F1A)),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f)
                            ) {
                                Column(Modifier.fillMaxSize()) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(NasaqSurface)
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            file.path,
                                            color = NasaqGold,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        IconButton(
                                            onClick = {
                                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                                cm.setPrimaryClip(ClipData.newPlainText(file.path, file.content))
                                                statusMessage = "تم نسخ محتوى ${file.path} للحافظة."
                                                isBinaryWarning = false
                                            },
                                            modifier = Modifier.size(28.dp)
                                        ) {
                                            Icon(Icons.Default.ContentCopy, "نسخ", tint = NasaqTeal, modifier = Modifier.size(16.dp))
                                        }
                                    }
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .verticalScroll(rememberScrollState())
                                            .horizontalScroll(rememberScrollState())
                                            .padding(10.dp)
                                    ) {
                                        Text(
                                            numbered,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            lineHeight = 16.sp,
                                            color = Color(0xFFD6E4F0)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                2 -> {
                    if (!hasApiKey) {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = Color(0xFF33260F)),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                "للسؤال بالذكاء الاصطناعي، أضف مفتاح API الخاص بك (Gemini / OpenAI / DeepSeek / Groq) داخل شاشة «الذكي Pro» أولاً. التصفح والبحث والملخص تعمل محلياً بدون مفتاح.",
                                color = Color(0xFFFDE68A),
                                fontSize = 11.sp,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(
                            "اشرح معمارية المشروع وأهم ملفاته",
                            "ما دور كل صلاحية ومكتبة هنا؟",
                            "كيف أبني ميزة مشابهة بطريقة نظيفة؟"
                        ).forEach { quick ->
                            AssistChip(
                                onClick = { askAiStudy(quick) },
                                label = { Text(quick, fontSize = 11.sp) }
                            )
                        }
                    }

                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (chatMessages.isEmpty()) {
                            item {
                                Text(
                                    "اسأل أي سؤال حول الأكواد المستوردة وسيرسل التطبيق ملخص الملفات وأكثر المقاطع صلة إلى مفتاح الذكاء الخاص بك لشرحها لك خطوة بخطوة.",
                                    color = NasaqMuted,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(vertical = 12.dp)
                                )
                            }
                        }
                        items(chatMessages) { msg ->
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = if (msg.isUser) Color(0xFF132D36) else NasaqSurface
                                ),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            if (msg.isUser) "أنت" else "مدرّس الأكواد الذكي",
                                            color = if (msg.isUser) NasaqTeal else NasaqGold,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                        if (!msg.isUser) {
                                            IconButton(
                                                onClick = {
                                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                                    cm.setPrimaryClip(ClipData.newPlainText("AI Study Reply", msg.text))
                                                    statusMessage = "تم نسخ شرح الذكاء للحافظة."
                                                    isBinaryWarning = false
                                                },
                                                modifier = Modifier.size(24.dp)
                                            ) {
                                                Icon(Icons.Default.ContentCopy, "نسخ", tint = NasaqMuted, modifier = Modifier.size(14.dp))
                                            }
                                        }
                                    }
                                    Text(msg.text, color = Color(0xFFE2E8F0), fontSize = 12.sp, lineHeight = 18.sp)
                                    if (msg.meta.isNotBlank()) {
                                        Text(msg.meta, color = NasaqMuted, fontSize = 10.sp)
                                    }
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutlinedTextField(
                            value = questionText,
                            onValueChange = { questionText = it },
                            label = { Text("اكتب سؤالك للتعلّم من الكود...") },
                            modifier = Modifier.weight(1f),
                            maxLines = 3
                        )
                        Button(
                            enabled = !isAskingAi && questionText.isNotBlank(),
                            onClick = { askAiStudy(questionText) },
                            colors = ButtonDefaults.buttonColors(containerColor = NasaqTeal, contentColor = Color(0xFF041311))
                        ) {
                            if (isAskingAi) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Color(0xFF041311))
                            } else {
                                Icon(Icons.Default.Send, contentDescription = "إرسال", modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }

                3 -> {
                    val accepted = auditEntries.count { it.status == "ACCEPTED" }
                    val rejectedBin = auditEntries.count { it.status == "REJECTED_BINARY" }
                    val skippedOther = auditEntries.size - accepted - rejectedBin
                    val reportText = remember(auditEntries, lastImportLabel, statusMessage) {
                        buildString {
                            appendLine("=== تقرير فاحص مستكشف الأكواد المفتوحة (NasaqDeck) ===")
                            appendLine("المصدر: ${lastImportLabel.ifBlank { "غير محدد" }}")
                            appendLine("مقبول (نصي): $accepted | مرفوض (ثنائي APK/DEX/JAR/SO): $rejectedBin | متخطى/أخطاء: $skippedOther")
                            appendLine("الحدود الآمنة: maxFiles=${SourceStudyGuard.MAX_FILES}, maxFileBytes=${SourceStudyGuard.MAX_FILE_BYTES}, maxTotalBytes=${SourceStudyGuard.MAX_TOTAL_BYTES}")
                            appendLine("الحالة الأخيرة: ${statusMessage.orEmpty()}")
                            appendLine("--- تفاصيل كل ملف ---")
                            auditEntries.take(80).forEach { e ->
                                appendLine("[${e.status}] ${e.path} (${e.sizeBytes}B) — ${e.reason}")
                            }
                        }
                    }

                    Card(
                        colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("فاحص أسباب القبول والرفض", fontWeight = FontWeight.Bold, color = NasaqGold, fontSize = 13.sp)
                                OutlinedButton(
                                    onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText("SourceStudy Report", reportText))
                                        statusMessage = "تم نسخ تقرير الفاحص للحافظة ✓"
                                        isBinaryWarning = false
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Icon(Icons.Default.ContentCopy, null, modifier = Modifier.size(14.dp), tint = NasaqTeal)
                                    Spacer(Modifier.width(4.dp))
                                    Text("نسخ التقرير", fontSize = 11.sp, color = NasaqTeal)
                                }
                            }
                            Text(
                                "مقبول: $accepted • مرفوض (ثنائي/مجمّع): $rejectedBin • متخطى/أخطاء: $skippedOther",
                                fontSize = 11.sp,
                                color = Color(0xFFCBD5E1)
                            )
                            Text(
                                "تنبيه واضح: هذه الشاشة تفحص الملفات المصدرية النصية فقط (.kt, .java, .xml, .gradle, .ts, .json) أو أرشيف ZIP مصدري (مثل تنزيل GitHub Source ZIP). يتم رفض ملفات APK / DEX / SO / JAR / AAB المجمّعة عمداً.",
                                fontSize = 10.sp,
                                color = NasaqMuted,
                                lineHeight = 15.sp
                            )
                        }
                    }

                    if (auditEntries.isEmpty()) {
                        Box(modifier = Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                            Text("استورد ملف ZIP أو ملفات نصية ليظهر تقرير الفحص التفصيلي هنا.", color = NasaqMuted, fontSize = 12.sp)
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(auditEntries) { entry ->
                                val tint = when (entry.status) {
                                    "ACCEPTED" -> Color(0xFF34D399)
                                    "REJECTED_BINARY", "ERROR" -> Color(0xFFF87171)
                                    else -> Color(0xFFFBBF24)
                                }
                                Card(
                                    colors = CardDefaults.cardColors(containerColor = Color(0xFF0F172A)),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text(
                                                entry.status,
                                                color = tint,
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Bold,
                                                fontFamily = FontFamily.Monospace
                                            )
                                            if (entry.sizeBytes > 0L) {
                                                Text("${entry.sizeBytes} B", color = NasaqMuted, fontSize = 10.sp)
                                            }
                                        }
                                        Text(entry.path, color = Color(0xFFE2E8F0), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                                        Text(entry.reason, color = NasaqMuted, fontSize = 10.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyStudyPlaceholder() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Default.Code, null, tint = NasaqTeal.copy(alpha = 0.7f), modifier = Modifier.size(44.dp))
            Text("لا يوجد مشروع مستورد حالياً", fontWeight = FontWeight.Bold, color = Color(0xFFE2E8F0))
            Text(
                "اختر ملف ZIP مصدري (من GitHub مثلاً) أو ملفات نصية (.kt, .java, .xml, .gradle, .ts) للبدء بتحليل البنية والتعلّم منها.",
                color = NasaqMuted,
                fontSize = 12.sp
            )
        }
    }
}

@Composable
private fun SummaryCard(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: Color,
    itemsList: List<String>
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = NasaqSurface),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, tint = tint, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(title, fontWeight = FontWeight.Bold, fontSize = 13.sp, color = Color(0xFFF1F5F9))
            }
            itemsList.forEach { line ->
                Text(
                    "• $line",
                    fontSize = 11.sp,
                    color = Color(0xFFCBD5E1),
                    fontFamily = if (line.contains(".") || line.contains(":")) FontFamily.Monospace else FontFamily.Default
                )
            }
        }
    }
}
