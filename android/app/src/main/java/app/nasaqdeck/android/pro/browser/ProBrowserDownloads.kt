package app.nasaqdeck.android.pro.browser

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.CookieManager
import android.webkit.URLUtil
import androidx.core.content.FileProvider
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

enum class BrowserDownloadStatus {
    DOWNLOADING,
    COMPLETED,
    FAILED
}

data class BrowserDownloadItem(
    val id: String = UUID.randomUUID().toString(),
    val fileName: String,
    val url: String,
    val mimeType: String = "application/octet-stream",
    val totalBytes: Long = -1L,
    val downloadedBytes: Long = 0L,
    val status: BrowserDownloadStatus = BrowserDownloadStatus.DOWNLOADING,
    val localPath: String = "",
    val contentUriString: String = "",
    val errorMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis()
) {
    val progressPercent: Int
        get() = if (totalBytes > 0L) ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100) else -1

    val isAnalyzableCode: Boolean
        get() {
            val ext = fileName.substringAfterLast('.', "").lowercase()
            return ext in setOf(
                "zip", "txt", "kt", "kts", "java", "xml", "gradle", "json", "ts", "tsx",
                "js", "jsx", "py", "md", "properties", "yaml", "yml", "html", "css", "sql", "sh"
            )
        }
}

/**
 * Universal in-app Download Manager for ProAiBrowser WebView.
 * Saves any file from any website (ZIP, APK, MP4, PDF, code, etc.) cleanly to Downloads/NasaqDeck
 * and bridges downloaded ZIP/source files directly to SourceStudyScreen with 1 tap.
 */
object ProBrowserDownloads {
    private const val PREF_NAME = "nasaq_browser_downloads_v1"
    private const val KEY_ITEMS = "download_items_json"
    private const val MAX_ITEMS = 50
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _downloadsFlow = MutableStateFlow<List<BrowserDownloadItem>>(emptyList())
    val downloadsFlow: StateFlow<List<BrowserDownloadItem>> = _downloadsFlow.asStateFlow()

    /** Pending file URI handed from Download Manager -> SourceStudyScreen for instant inspection */
    private val _pendingSourceStudyUri = MutableStateFlow<Uri?>(null)
    val pendingSourceStudyUri: StateFlow<Uri?> = _pendingSourceStudyUri.asStateFlow()

    @Volatile
    private var loaded = false

    fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        val raw = context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ITEMS, null) ?: return
        val items = runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val st = runCatching {
                    BrowserDownloadStatus.valueOf(o.optString("status", "FAILED"))
                }.getOrDefault(BrowserDownloadStatus.FAILED)
                BrowserDownloadItem(
                    id = o.optString("id", UUID.randomUUID().toString()),
                    fileName = o.optString("fileName", "download"),
                    url = o.optString("url", ""),
                    mimeType = o.optString("mimeType", "application/octet-stream"),
                    totalBytes = o.optLong("totalBytes", -1L),
                    downloadedBytes = o.optLong("downloadedBytes", 0L),
                    status = if (st == BrowserDownloadStatus.DOWNLOADING) BrowserDownloadStatus.FAILED else st,
                    localPath = o.optString("localPath", ""),
                    contentUriString = o.optString("contentUriString", ""),
                    errorMessage = o.optString("errorMessage", "").takeIf { it.isNotBlank() },
                    createdAt = o.optLong("createdAt", System.currentTimeMillis())
                )
            }
        }.getOrDefault(emptyList())
        _downloadsFlow.value = items
    }

    private fun persist(context: Context) {
        val arr = JSONArray()
        _downloadsFlow.value.take(MAX_ITEMS).forEach { it ->
            arr.put(
                JSONObject().apply {
                    put("id", it.id)
                    put("fileName", it.fileName)
                    put("url", it.url)
                    put("mimeType", it.mimeType)
                    put("totalBytes", it.totalBytes)
                    put("downloadedBytes", it.downloadedBytes)
                    put("status", it.status.name)
                    put("localPath", it.localPath)
                    put("contentUriString", it.contentUriString)
                    if (!it.errorMessage.isNullOrBlank()) put("errorMessage", it.errorMessage)
                    put("createdAt", it.createdAt)
                }
            )
        }
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ITEMS, arr.toString())
            .apply()
    }

    fun requestAnalyzeInSourceStudy(uri: Uri) {
        _pendingSourceStudyUri.value = uri
    }

    fun consumePendingSourceStudyUri(): Uri? {
        val current = _pendingSourceStudyUri.value
        _pendingSourceStudyUri.value = null
        return current
    }

    fun sanitizeFileName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
            .replace(Regex("[\\r\\n\\t:*?\"<>|]"), "_")
            .replace("..", "_")
            .trim('.')
        return base.ifBlank { "nasaq_download_${System.currentTimeMillis()}.bin" }.take(120)
    }

    fun enqueueDownload(
        context: Context,
        rawUrl: String,
        userAgent: String? = null,
        contentDisposition: String? = null,
        mimeType: String? = null,
        contentLength: Long = -1L,
        onStarted: ((String) -> Unit)? = null
    ) {
        val ctx = context.applicationContext
        ensureLoaded(ctx)
        val url = rawUrl.trim()
        if (!url.startsWith("https://", ignoreCase = true) && !url.startsWith("http://", ignoreCase = true)) {
            TempDiagnosticsInspector.logWarn("BROWSER_DL", "Blocked unsupported scheme: ${url.take(60)}")
            onStarted?.invoke("لا يمكن تنزيل هذا الرابط (صيغة غير مدعومة)")
            return
        }

        val guessed = runCatching {
            URLUtil.guessFileName(url, contentDisposition, mimeType)
        }.getOrDefault("download_${System.currentTimeMillis()}")
        val safeName = sanitizeFileName(guessed)
        val resolvedMime = mimeType?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
        val itemId = UUID.randomUUID().toString()
        val initial = BrowserDownloadItem(
            id = itemId,
            fileName = safeName,
            url = url,
            mimeType = resolvedMime,
            totalBytes = contentLength,
            status = BrowserDownloadStatus.DOWNLOADING
        )
        _downloadsFlow.value = (listOf(initial) + _downloadsFlow.value).take(MAX_ITEMS)
        persist(ctx)
        onStarted?.invoke("⬇ بدأ التنزيل: $safeName")

        scope.launch {
            runCatching {
                val cookies = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    if (!userAgent.isNullOrBlank()) setRequestProperty("User-Agent", userAgent)
                    if (!cookies.isNullOrBlank()) setRequestProperty("Cookie", cookies)
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    conn.disconnect()
                    throw IllegalStateException("HTTP $code")
                }
                val total = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    conn.contentLengthLong.takeIf { it > 0L } ?: contentLength
                } else {
                    conn.contentLength.toLong().takeIf { it > 0L } ?: contentLength
                }

                // Always write a local copy inside app's external files (for reliable in-app SourceStudy/open)
                // AND mirror to public Downloads/NasaqDeck on Android 10+ via MediaStore
                val appDir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: ctx.filesDir, "NasaqDeck").apply {
                    mkdirs()
                }
                val targetFile = File(appDir, safeName)
                var downloaded = 0L
                var lastEmit = 0L
                val buf = ByteArray(16 * 1024)
                conn.inputStream.use { input ->
                    FileOutputStream(targetFile).use { out ->
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            downloaded += n
                            val now = System.currentTimeMillis()
                            if (now - lastEmit > 350L) {
                                lastEmit = now
                                updateItem(itemId) {
                                    it.copy(downloadedBytes = downloaded, totalBytes = total)
                                }
                            }
                        }
                        out.flush()
                    }
                }
                conn.disconnect()

                // Mirror to public Downloads/NasaqDeck so the user also sees it in the Files app
                val publicUriStr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    runCatching {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                            put(MediaStore.Downloads.MIME_TYPE, resolvedMime)
                            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/NasaqDeck")
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                        val resolver = ctx.contentResolver
                        val inserted = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        if (inserted != null) {
                            resolver.openOutputStream(inserted)?.use { pubOut ->
                                targetFile.inputStream().use { fi -> fi.copyTo(pubOut) }
                            }
                            values.clear()
                            values.put(MediaStore.Downloads.IS_PENDING, 0)
                            resolver.update(inserted, values, null, null)
                        }
                        inserted?.toString().orEmpty()
                    }.getOrDefault("")
                } else ""

                val usableUri = publicUriStr.ifBlank { Uri.fromFile(targetFile).toString() }
                updateItem(itemId) {
                    it.copy(
                        downloadedBytes = downloaded,
                        totalBytes = if (total > 0L) total else downloaded,
                        status = BrowserDownloadStatus.COMPLETED,
                        localPath = targetFile.absolutePath,
                        contentUriString = usableUri
                    )
                }
                persist(ctx)
                TempDiagnosticsInspector.log("BROWSER_DL", "Downloaded $safeName (${downloaded}B)")
            }.onFailure { err ->
                updateItem(itemId) {
                    it.copy(
                        status = BrowserDownloadStatus.FAILED,
                        errorMessage = err.localizedMessage ?: "فشل التنزيل"
                    )
                }
                persist(ctx)
                TempDiagnosticsInspector.logError("BROWSER_DL", "Failed $safeName", err)
            }
        }
    }

    private fun updateItem(id: String, transform: (BrowserDownloadItem) -> BrowserDownloadItem) {
        _downloadsFlow.value = _downloadsFlow.value.map { if (it.id == id) transform(it) else it }
    }

    fun deleteItem(context: Context, id: String) {
        val ctx = context.applicationContext
        val target = _downloadsFlow.value.firstOrNull { it.id == id }
        if (target?.localPath?.isNotBlank() == true) {
            runCatching { File(target.localPath).delete() }
        }
        _downloadsFlow.value = _downloadsFlow.value.filterNot { it.id == id }
        persist(ctx)
    }

    fun resolveReadableUri(context: Context, item: BrowserDownloadItem): Uri? {
        if (item.localPath.isNotBlank()) {
            val f = File(item.localPath)
            if (f.exists()) {
                return runCatching {
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
                }.getOrElse { Uri.fromFile(f) }
            }
        }
        return item.contentUriString.takeIf { it.isNotBlank() }?.let { runCatching { Uri.parse(it) }.getOrNull() }
    }

    fun openDownloadedFile(context: Context, item: BrowserDownloadItem): Boolean {
        val uri = resolveReadableUri(context, item) ?: return false
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, item.mimeType.ifBlank { "*/*" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun formatBytes(bytes: Long): String = when {
        bytes < 0L -> "—"
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "${bytes / 1024L} KB"
        else -> String.format(java.util.Locale.US, "%.1f MB", bytes.toFloat() / (1024f * 1024f))
    }
}
