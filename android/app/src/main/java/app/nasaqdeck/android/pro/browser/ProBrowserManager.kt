package app.nasaqdeck.android.pro.browser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.http.SslError
import android.os.Build
import android.os.Message
import android.util.Base64
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.pro.ProAiMessage
import app.nasaqdeck.android.pro.ProAiStorage
import app.nasaqdeck.android.pro.ProSecretsVault
import app.nasaqdeck.android.pro.SecretEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import kotlin.coroutines.resume

data class BrowserTabInfo(
    val id: String,
    val title: String,
    val url: String,
    val progress: Int = 0,
    val isLoading: Boolean = false,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val desktopMode: Boolean = false,
    val consoleErrorCount: Int = 0,
    val lastHttpError: String? = null,
    val isGoogleBlocked: Boolean = false,
    val isTranslated: Boolean = false
)

data class BrowserAction(
    val type: String, // navigate_url, open_tab, switch_tab, close_tab, click, fill, fill_secret, select_option, scroll, press_enter, go_back, reload, wait_ms, save_memory, save_secret, need_user_help, done
    val elId: Int? = null,
    val tabId: String? = null,
    val url: String? = null,
    val text: String? = null,
    val submit: Boolean = false,
    val direction: String? = null,
    val ms: Long? = null,
    val secretId: String? = null,
    val field: String? = null,
    val memoryKey: String? = null,
    val secretTitle: String? = null,
    val secretSite: String? = null,
    val secretEmail: String? = null,
    val secretUsername: String? = null,
    val secretPassword: String? = null,
    val secretToken: String? = null,
    val label: String = ""
)

data class BrowserDomSnapshot(
    val tabId: String,
    val url: String,
    val title: String,
    val readyState: String,
    val scrollY: Int,
    val scrollHeight: Int,
    val domHash: String,
    val hasCaptcha: Boolean,
    val hasOtp: Boolean,
    val consoleErrors: List<String>,
    val httpError: String?,
    val elementCount: Int,
    val formattedForAi: String,
    val screenshotBase64: String? = null,
    val scanDurationMs: Long = 0L,
    val atTop: Boolean = false,
    val atBottom: Boolean = false
)

data class BrowserActionExecResult(
    val ok: Boolean,
    val reasonCode: String,
    val method: String,
    val beforeValue: String = "",
    val afterValue: String = "",
    val domHashBefore: String = "",
    val domHashAfter: String = "",
    val durationMs: Long = 0L,
    val details: String = "",
    val isSecret: Boolean = false
)

data class BrowserChatEntry(
    val id: String = UUID.randomUUID().toString(),
    val role: String, // user, assistant, system
    val text: String,
    val stepIndex: Int? = null,
    val executionLog: String? = null,
    val timestamp: Long = System.currentTimeMillis()
)

enum class BrowserAgentRunStatus {
    IDLE,
    RUNNING,
    PAUSED_USER_HELP,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class BrowserAgentUiState(
    val status: BrowserAgentRunStatus = BrowserAgentRunStatus.IDLE,
    val statusMessage: String = "جاهز — اكتب أمرك ليبدأ المتصفح الذكي بالتنفيذ",
    val goal: String = "",
    val currentStep: Int = 0,
    val maxSteps: Int = 100,
    val pauseReason: String? = null
)

/**
 * Persistent Multi-Tab WebView Engine held in application scope so AI browser tasks
 * keep executing smoothly inside ProBrowserAgentService even when the app UI is closed
 * or minimized, and seamlessly re-attach when the user reopens the app.
 */
object ProBrowserManager {
    private const val PREF_BROWSER = "nasaq_pro_browser_prefs_v1"
    private const val KEY_DEFAULT_IDENTITY_ID = "default_identity_secret_id"
    private const val KEY_SAVED_TAB_URLS = "saved_tab_urls_json"
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"

    fun isGoogleSignInRejectedUrl(url: String?): Boolean {
        val lower = url.orEmpty().lowercase()
        return lower.contains("accounts.google.com/v3/signin/rejected") ||
            lower.contains("accounts.google.com/signin/rejected") ||
            lower.contains("/signin/rejected") ||
            lower.contains("accounts.google.com/gsi/transform") ||
            lower.contains("accounts.google.com/gsi/")
    }

    fun openInExternalChrome(context: Context, url: String) {
        val target = normalizeUrlOrSearch(url)
        val uri = android.net.Uri.parse(target)
        val chromeIntent = android.content.Intent(android.content.Intent.ACTION_VIEW, uri).apply {
            setPackage("com.android.chrome")
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = runCatching {
            context.startActivity(chromeIntent)
            true
        }.getOrDefault(false)
        if (!launched) {
            runCatching {
                context.startActivity(
                    android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    private class ManagedTab(
        val id: String,
        val webView: WebView,
        var info: BrowserTabInfo,
        val consoleErrors: MutableList<String> = mutableListOf()
    )

    private val tabsMap = LinkedHashMap<String, ManagedTab>()

    private val _tabsFlow = MutableStateFlow<List<BrowserTabInfo>>(emptyList())
    val tabsFlow: StateFlow<List<BrowserTabInfo>> = _tabsFlow.asStateFlow()

    private val _activeTabIdFlow = MutableStateFlow("")
    val activeTabIdFlow: StateFlow<String> = _activeTabIdFlow.asStateFlow()

    private val _agentStateFlow = MutableStateFlow(BrowserAgentUiState())
    val agentStateFlow: StateFlow<BrowserAgentUiState> = _agentStateFlow.asStateFlow()

    private val _chatFlow = MutableStateFlow<List<BrowserChatEntry>>(emptyList())
    val chatFlow: StateFlow<List<BrowserChatEntry>> = _chatFlow.asStateFlow()

    private val _memoryFlow = MutableStateFlow<Map<String, String>>(emptyMap())
    val memoryFlow: StateFlow<Map<String, String>> = _memoryFlow.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    fun ensureInitialized(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        ProBrowserDownloads.ensureLoaded(ctx)
        reloadFromSharedSession(ctx)
        if (tabsMap.isEmpty()) {
            val savedUrls = loadSavedTabUrls(ctx)
            if (savedUrls.isNotEmpty()) {
                savedUrls.take(6).forEachIndexed { idx, url ->
                    createTab(ctx, url, switchTo = idx == 0)
                }
            } else {
                createTab(ctx, "https://www.google.com", switchTo = true)
            }
        }
    }

    fun reloadFromSharedSession(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        val session = ProAiStorage.getOrCreateActiveSession(ctx)
        _chatFlow.value = session.messages.takeLast(80).map { m ->
            BrowserChatEntry(
                id = m.id,
                role = m.role,
                text = m.text,
                executionLog = m.executionLog,
                timestamp = m.timestamp
            )
        }
        _memoryFlow.value = LinkedHashMap(session.workingMemory)
    }

    fun startNewSharedConversation(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        ProAiStorage.createNewSession(ctx)
        _chatFlow.value = emptyList()
        _memoryFlow.value = emptyMap()
    }

    fun restoreTabsFromBackup(context: Context, urls: List<String>) {
        val clean = urls.map { it.trim() }.filter { it.startsWith("http://") || it.startsWith("https://") }.take(6)
        if (clean.isEmpty()) return
        val ctx = context.applicationContext
        saveTabUrlsSnapshot(ctx, clean)
        CoroutineScope(Dispatchers.Main).launch {
            tabsMap.values.forEach { tab ->
                runCatching {
                    (tab.webView.parent as? ViewGroup)?.removeView(tab.webView)
                    tab.webView.stopLoading()
                    tab.webView.destroy()
                }
            }
            tabsMap.clear()
            _activeTabIdFlow.value = ""
            clean.forEachIndexed { idx, url ->
                createTab(ctx, url, switchTo = idx == 0)
            }
        }
    }

    fun saveTabUrlsSnapshot(context: Context, explicitUrls: List<String>? = null) {
        val urls = explicitUrls ?: tabsMap.values
            .map { it.info.url.trim() }
            .filter { it.isNotBlank() && it != "about:blank" }
            .take(8)
        runCatching {
            val arr = JSONArray()
            urls.forEach { arr.put(it) }
            context.applicationContext
                .getSharedPreferences(PREF_BROWSER, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_SAVED_TAB_URLS, arr.toString())
                .apply()
        }
    }

    private fun loadSavedTabUrls(context: Context): List<String> {
        val raw = context.applicationContext
            .getSharedPreferences(PREF_BROWSER, Context.MODE_PRIVATE)
            .getString(KEY_SAVED_TAB_URLS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length())
                .map { arr.optString(it, "").trim() }
                .filter { it.startsWith("http://") || it.startsWith("https://") }
        }.getOrDefault(emptyList())
    }

    // ---------- Default Identity (Gmail + Password for Account Creation across all sites) ----------

    fun getDefaultIdentityId(context: Context): String? =
        context.getSharedPreferences(PREF_BROWSER, Context.MODE_PRIVATE)
            .getString(KEY_DEFAULT_IDENTITY_ID, null)
            ?.takeIf { it.isNotBlank() }

    fun setDefaultIdentityId(context: Context, secretId: String?) {
        val ed = context.getSharedPreferences(PREF_BROWSER, Context.MODE_PRIVATE).edit()
        if (secretId.isNullOrBlank()) ed.remove(KEY_DEFAULT_IDENTITY_ID)
        else ed.putString(KEY_DEFAULT_IDENTITY_ID, secretId)
        ed.apply()
    }

    fun getDefaultIdentity(context: Context): SecretEntry? {
        val secrets = ProSecretsVault.loadSecrets(context)
        val pinnedId = getDefaultIdentityId(context)
        return secrets.firstOrNull { it.id == pinnedId }
            ?: secrets.firstOrNull {
                it.category == SecretEntry.CATEGORY_ACCOUNT &&
                    (it.email.contains("@gmail", true) || it.email.contains("@")) &&
                    it.password.isNotBlank()
            }
    }

    fun formatVaultAndIdentityForBrowserAi(context: Context, currentUrl: String): String {
        val defId = getDefaultIdentity(context)
        val vaultText = ProSecretsVault.formatVaultSummaryForAi(context, currentUrl)
        return buildString {
            if (defId != null) {
                appendLine("★ الهوية الافتراضية لإنشاء الحسابات وتسجيل الدخول في أي موقع جديد:")
                appendLine(
                    "- secret_id=\"${defId.id}\" | ${defId.title} | email=\"${defId.email}\" | " +
                        "username=\"${defId.username.ifBlank { defId.email.substringBefore('@') }}\" | " +
                        "password=[محفوظ في الخزنة — استخدم fill_secret مع field=\"password\"]"
                )
                appendLine()
            }
            append(vaultText)
        }
    }

    // ---------- Agent State & Chat Helpers ----------

    fun updateAgentState(transform: (BrowserAgentUiState) -> BrowserAgentUiState) {
        _agentStateFlow.value = transform(_agentStateFlow.value)
    }

    fun appendChat(entry: BrowserChatEntry) {
        _chatFlow.value = (_chatFlow.value + entry).takeLast(80)
        val ctx = appContext ?: return
        runCatching {
            val session = ProAiStorage.getOrCreateActiveSession(ctx)
            val roleMapped = when (entry.role) {
                "user" -> "user"
                "system" -> "assistant"
                else -> "assistant"
            }
            val textMapped = if (entry.role == "system" && !entry.text.startsWith("[النظام]")) {
                "[المتصفح] ${entry.text}"
            } else {
                entry.text
            }
            val activeUrl = getActiveTabInfo()?.url.orEmpty()
            val activeTitle = getActiveTabInfo()?.title.orEmpty()
            ProAiStorage.appendMessageToSession(
                context = ctx,
                sessionId = session.id,
                message = ProAiMessage(
                    id = entry.id,
                    role = roleMapped,
                    text = textMapped,
                    timestamp = entry.timestamp,
                    screenContextLabel = if (activeTitle.isNotBlank()) "متصفح: ${activeTitle.take(36)}" else "متصفح نَسَق AI",
                    executionLog = entry.executionLog
                ),
                screenPkg = "browser:${runCatching { android.net.Uri.parse(activeUrl).host.orEmpty() }.getOrDefault("")}",
                screenLabel = activeTitle.take(40)
            )
        }
    }

    fun clearChat() {
        val ctx = appContext
        if (ctx != null) {
            startNewSharedConversation(ctx)
        } else {
            _chatFlow.value = emptyList()
            _memoryFlow.value = emptyMap()
        }
    }

    fun updateMemory(updates: Map<String, String>) {
        if (updates.isEmpty()) return
        val next = LinkedHashMap(_memoryFlow.value)
        updates.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) next[k.trim()] = v.trim() }
        _memoryFlow.value = next
        val ctx = appContext ?: return
        runCatching {
            val session = ProAiStorage.getOrCreateActiveSession(ctx)
            ProAiStorage.updateSessionWorkingMemory(ctx, session.id, updates)
        }
    }

    fun formatChatAsText(): String {
        return _chatFlow.value.joinToString("\n\n") { m ->
            val who = when (m.role) {
                "user" -> "أنت"
                "assistant" -> "متصفح نَسَق AI"
                else -> "النظام"
            }
            val stepTag = m.stepIndex?.let { " [خطوة $it]" }.orEmpty()
            val log = m.executionLog?.let { "\n  ↳ $it" }.orEmpty()
            "$who$stepTag: ${m.text}$log"
        }
    }

    // ---------- Tab Management ----------

    @SuppressLint("SetJavaScriptEnabled")
    fun createTab(context: Context, initialUrl: String = "https://www.google.com", switchTo: Boolean = true, desktopMode: Boolean = false): String {
        val ctx = context.applicationContext
        appContext = ctx
        val tabId = "T" + (tabsMap.size + 1) + "_" + UUID.randomUUID().toString().take(3)
        val wv = WebView(ctx)
        val info = BrowserTabInfo(
            id = tabId,
            title = "تبويب جديد",
            url = normalizeUrlOrSearch(initialUrl),
            desktopMode = desktopMode
        )
        val managed = ManagedTab(tabId, wv, info)
        configureWebView(ctx, managed)
        tabsMap[tabId] = managed
        if (switchTo || _activeTabIdFlow.value.isBlank()) {
            _activeTabIdFlow.value = tabId
        }
        emitTabs()
        wv.loadUrl(info.url)
        return tabId
    }

    fun getTabWebView(tabId: String): WebView? {
        val wv = tabsMap[tabId]?.webView ?: return null
        // Safely detach from any previous parent container when re-mounting in Compose
        (wv.parent as? ViewGroup)?.removeView(wv)
        return wv
    }

    fun getActiveTabId(): String = _activeTabIdFlow.value.ifBlank { tabsMap.keys.firstOrNull().orEmpty() }

    fun getActiveTabInfo(): BrowserTabInfo? = tabsMap[getActiveTabId()]?.info

    fun switchTab(tabId: String): Boolean {
        if (!tabsMap.containsKey(tabId)) return false
        _activeTabIdFlow.value = tabId
        emitTabs()
        return true
    }

    fun closeTab(tabId: String): Boolean {
        if (tabsMap.size <= 1) {
            // Keep at least one tab open; reset to Google
            val only = tabsMap.values.firstOrNull() ?: return false
            only.webView.loadUrl("https://www.google.com")
            return true
        }
        val removed = tabsMap.remove(tabId) ?: return false
        runCatching {
            (removed.webView.parent as? ViewGroup)?.removeView(removed.webView)
            removed.webView.stopLoading()
            removed.webView.destroy()
        }
        if (_activeTabIdFlow.value == tabId) {
            _activeTabIdFlow.value = tabsMap.keys.lastOrNull().orEmpty()
        }
        emitTabs()
        return true
    }

    fun navigate(tabId: String, input: String) {
        val tab = tabsMap[tabId] ?: return
        val normalized = normalizeUrlOrSearch(input)
        tab.info = tab.info.copy(url = normalized, isLoading = true, lastHttpError = null)
        emitTabs()
        tab.webView.loadUrl(normalized)
    }

    fun reload(tabId: String) {
        tabsMap[tabId]?.webView?.reload()
    }

    fun goBack(tabId: String): Boolean {
        val wv = tabsMap[tabId]?.webView ?: return false
        return if (wv.canGoBack()) {
            wv.goBack()
            true
        } else false
    }

    fun goForward(tabId: String): Boolean {
        val wv = tabsMap[tabId]?.webView ?: return false
        return if (wv.canGoForward()) {
            wv.goForward()
            true
        } else false
    }

    fun toggleDesktopMode(tabId: String) {
        val tab = tabsMap[tabId] ?: return
        val next = !tab.info.desktopMode
        tab.info = tab.info.copy(desktopMode = next)
        tab.webView.settings.apply {
            userAgentString = if (next) DESKTOP_UA else MOBILE_UA
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        emitTabs()
        tab.webView.reload()
    }

    fun describeOpenTabsForAi(): String {
        val active = getActiveTabId()
        return tabsMap.values.joinToString("\n") { t ->
            val mark = if (t.id == active) "★ [ACTIVE]" else " "
            "$mark tab_id=\"${t.id}\" | ${t.info.title.take(40)} | ${t.info.url}"
        }
    }

    fun normalizeUrlOrSearch(raw: String): String {
        val s = raw.trim()
        if (s.isBlank()) return "https://www.google.com"
        if (s.startsWith("http://") || s.startsWith("https://")) return s
        if (s.contains(".") && !s.contains(" ")) return "https://$s"
        return "https://www.google.com/search?q=" + android.net.Uri.encode(s)
    }

    private fun emitTabs() {
        _tabsFlow.value = tabsMap.values.map { it.info }
        appContext?.let { ctx -> saveTabUrlsSnapshot(ctx) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(ctx: Context, tab: ManagedTab) {
        val wv = tab.webView
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            cm.setAcceptThirdPartyCookies(wv, true)
        }

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            allowFileAccess = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
            userAgentString = if (tab.info.desktopMode) DESKTOP_UA else MOBILE_UA
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
        }

        wv.addJavascriptInterface(VaultBridge(ctx), "NasaqVaultBridge")

        wv.setDownloadListener { dlUrl, userAgent, contentDisposition, mimetype, contentLength ->
            ProBrowserDownloads.enqueueDownload(
                context = ctx,
                rawUrl = dlUrl,
                userAgent = userAgent,
                contentDisposition = contentDisposition,
                mimeType = mimetype,
                contentLength = contentLength
            ) { msg ->
                appendChat(BrowserChatEntry(role = "system", text = msg))
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                val u = url.orEmpty()
                tab.consoleErrors.clear()
                tab.info = tab.info.copy(
                    url = u.ifBlank { tab.info.url },
                    isLoading = true,
                    progress = 15,
                    canGoBack = view?.canGoBack() ?: false,
                    canGoForward = view?.canGoForward() ?: false,
                    consoleErrorCount = 0,
                    lastHttpError = null,
                    isGoogleBlocked = isGoogleSignInRejectedUrl(u)
                )
                emitTabs()
                view?.evaluateJavascript(ProBrowserDomScript.INSTALL_HOOKS_JS, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                val u = url.orEmpty().ifBlank { tab.info.url }
                CookieManager.getInstance().flush()
                view?.evaluateJavascript(ProBrowserDomScript.INSTALL_HOOKS_JS, null)
                tab.info = tab.info.copy(
                    url = u,
                    title = view?.title?.takeIf { it.isNotBlank() } ?: tab.info.title,
                    isLoading = false,
                    progress = 100,
                    canGoBack = view?.canGoBack() ?: false,
                    canGoForward = view?.canGoForward() ?: false,
                    isGoogleBlocked = isGoogleSignInRejectedUrl(u)
                )
                emitTabs()
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                if (request?.isForMainFrame == true && errorResponse != null) {
                    val msg = "HTTP ${errorResponse.statusCode} ${errorResponse.reasonPhrase}"
                    tab.info = tab.info.copy(lastHttpError = msg)
                    emitTabs()
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true && error != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    tab.info = tab.info.copy(lastHttpError = "NET ${error.errorCode}: ${error.description}")
                    emitTabs()
                }
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                handler?.cancel()
                tab.info = tab.info.copy(lastHttpError = "SSL_ERROR")
                emitTabs()
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                tab.info = tab.info.copy(
                    progress = newProgress,
                    isLoading = newProgress in 1..99,
                    canGoBack = view?.canGoBack() ?: false,
                    canGoForward = view?.canGoForward() ?: false
                )
                emitTabs()
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (!title.isNullOrBlank()) {
                    tab.info = tab.info.copy(title = title)
                    emitTabs()
                }
            }

            override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
                if (cm?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    val err = cm.message()?.take(180).orEmpty()
                    if (err.isNotBlank()) {
                        tab.consoleErrors.add(err)
                        if (tab.consoleErrors.size > 20) tab.consoleErrors.removeAt(0)
                        tab.info = tab.info.copy(consoleErrorCount = tab.consoleErrors.size)
                        emitTabs()
                    }
                }
                return super.onConsoleMessage(cm)
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val newTabId = createTab(ctx, "about:blank", switchTo = true, desktopMode = tab.info.desktopMode)
                val newWv = tabsMap[newTabId]?.webView ?: return false
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                transport.webView = newWv
                resultMsg.sendToTarget()
                return true
            }
        }
    }

    private val translationCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun translateTabToArabic(tabId: String, onStatus: ((String) -> Unit)? = null) {
        val tab = tabsMap[tabId] ?: return
        val cur = tab.info.url.trim()
        if (cur.isBlank() || cur == "about:blank") return

        // Toggle back to original text instantly without reloading
        if (tab.info.isTranslated) {
            tab.webView.evaluateJavascript(ProBrowserDomScript.RESTORE_TRANSLATIONS_JS, null)
            tab.info = tab.info.copy(isTranslated = false)
            emitTabs()
            onStatus?.invoke("تمت استعادة النص الأصلي بدون إعادة تحميل")
            return
        }

        // Legacy fallback if user manually navigated to translate.google.com
        val parsed = runCatching { android.net.Uri.parse(cur) }.getOrNull()
        val host = parsed?.host.orEmpty().lowercase()
        if (host.contains("translate.google.") || host.endsWith(".translate.goog")) {
            val origParam = parsed?.getQueryParameter("u")
            if (!origParam.isNullOrBlank()) {
                navigate(tabId, origParam)
                return
            }
        }

        // True live in-place DOM translation (parallel + cached + exact array mapping, ZERO page reload!)
        tab.webView.evaluateJavascript(ProBrowserDomScript.COLLECT_TRANSLATE_NODES_JS) { raw ->
            val clean = unquoteJsString(raw)
            val obj = runCatching { JSONObject(clean) }.getOrNull()
            if (obj == null) {
                onStatus?.invoke("تعذر قراءة نصوص الصفحة للترجمة")
                return@evaluateJavascript
            }
            if (obj.optBoolean("alreadyTranslated", false)) {
                tab.webView.evaluateJavascript(ProBrowserDomScript.RESTORE_TRANSLATIONS_JS, null)
                tab.info = tab.info.copy(isTranslated = false)
                emitTabs()
                onStatus?.invoke("تمت استعادة النص الأصلي")
                return@evaluateJavascript
            }
            val arr = obj.optJSONArray("texts")
            if (arr == null || arr.length() == 0) {
                onStatus?.invoke("لا توجد نصوص أجنبية جديدة لترجمتها في هذه الصفحة")
                return@evaluateJavascript
            }
            val originals = (0 until arr.length()).map { arr.optString(it, "") }
            val startMs = System.currentTimeMillis()
            onStatus?.invoke("جاري ترجمة ${originals.size} نص بالتوازي...")

            CoroutineScope(Dispatchers.IO).launch {
                val (translated, changedCount) = translateBatchInPlace(originals)
                val outArr = JSONArray()
                translated.forEach { outArr.put(it) }
                val elapsedMs = System.currentTimeMillis() - startMs
                withContext(Dispatchers.Main) {
                    val liveTab = tabsMap[tabId] ?: return@withContext
                    if (changedCount == 0) {
                        onStatus?.invoke("تعذر الوصول لخدمة الترجمة الآن — تحقق من الإنترنت وأعد المحاولة")
                        return@withContext
                    }
                    liveTab.webView.evaluateJavascript(
                        ProBrowserDomScript.applyTranslationsJs(outArr.toString())
                    ) {
                        liveTab.info = liveTab.info.copy(isTranslated = true)
                        emitTabs()
                        onStatus?.invoke("تمت ترجمة $changedCount عنصر للعربية (${elapsedMs}ms) ✓")
                    }
                }
            }
        }
    }

    private suspend fun translateBatchInPlace(texts: List<String>): Pair<List<String>, Int> = withContext(Dispatchers.IO) {
        val result = texts.toMutableList()
        val missingIndices = mutableListOf<Int>()
        var changedCount = 0

        for (i in texts.indices) {
            val key = texts[i].trim()
            val cached = translationCache[key]
            if (cached != null) {
                result[i] = cached
                if (cached != texts[i]) changedCount++
            } else if (key.length >= 2) {
                missingIndices.add(i)
            }
        }
        if (missingIndices.isEmpty()) return@withContext result to changedCount

        // Deduplicate unique strings to minimize network calls
        val uniqueStrings = missingIndices.map { texts[it].trim() }.distinct()
        val chunks = mutableListOf<List<String>>()
        var cur = mutableListOf<String>()
        var curChars = 0
        for (s in uniqueStrings) {
            if (cur.isNotEmpty() && (cur.size >= 25 || curChars + s.length > 2200)) {
                chunks.add(cur)
                cur = mutableListOf()
                curChars = 0
            }
            cur.add(s)
            curChars += s.length + 12
        }
        if (cur.isNotEmpty()) chunks.add(cur)

        val sem = Semaphore(4)
        val translatedMap = java.util.concurrent.ConcurrentHashMap<String, String>()
        chunks.map { batch ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    val out = requestGoogleArrayTranslatePost(batch) ?: requestGoogleSingleFallbackPost(batch)
                    if (out != null && out.size == batch.size) {
                        for (k in batch.indices) {
                            val v = out[k].trim()
                            if (v.isNotBlank()) {
                                translatedMap[batch[k]] = v
                                translationCache[batch[k]] = v
                            }
                        }
                    }
                }
            }
        }.awaitAll()

        for (idx in missingIndices) {
            val key = texts[idx].trim()
            val t = translatedMap[key]
            if (t != null && t.isNotBlank()) {
                result[idx] = t
                if (t != texts[idx]) changedCount++
            }
        }
        result to changedCount
    }

    private fun requestGoogleArrayTranslatePost(batch: List<String>): List<String>? {
        return try {
            val formBody = batch.joinToString("&") {
                "q=" + java.net.URLEncoder.encode(it, "UTF-8")
            }
            val url = java.net.URL("https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=auto&tl=ar")
            val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5_000
                readTimeout = 7_000
                doOutput = true
                useCaches = false
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
            }
            conn.outputStream.use { it.write(formBody.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            conn.disconnect()
            if (code !in 200..299 || body.isBlank()) return null

            val root = JSONArray(body)
            if (root.length() != batch.size) return null
            val out = ArrayList<String>(batch.size)
            for (i in 0 until root.length()) {
                val item = root.opt(i)
                val value: String = when (item) {
                    is JSONArray -> item.optString(0, batch[i])
                    is String -> item
                    else -> batch[i]
                }
                out.add(value)
            }
            out
        } catch (_: Throwable) {
            null
        }
    }

    private fun requestGoogleSingleFallbackPost(batch: List<String>): List<String>? {
        return try {
            val delim = "\n[[9091]]\n"
            val joined = batch.joinToString(delim)
            val formBody = "q=" + java.net.URLEncoder.encode(joined, "UTF-8")
            val url = java.net.URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=ar&dt=t")
            val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5_000
                readTimeout = 7_000
                doOutput = true
                useCaches = false
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            conn.outputStream.use { it.write(formBody.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            conn.disconnect()
            if (code !in 200..299 || body.isBlank()) return null

            val root = JSONArray(body)
            val segs = root.optJSONArray(0) ?: return null
            val translatedJoined = buildString {
                for (s in 0 until segs.length()) {
                    append(segs.optJSONArray(s)?.optString(0).orEmpty())
                }
            }
            val parts = translatedJoined.split(Regex("\\s*\\[\\[\\s*9091\\s*\\]\\]\\s*"))
            if (parts.size == batch.size) parts else null
        } catch (_: Throwable) {
            null
        }
    }

    fun isTranslatedUrl(url: String): Boolean {
        val l = url.lowercase()
        return l.contains("translate.google.") || l.contains(".translate.goog")
    }

    // ---------- JS Bridge for Automatic Secret Capture ----------

    private class VaultBridge(private val ctx: Context) {
        @JavascriptInterface
        fun onFormSecret(jsonStr: String) {
            if (!ProSecretsVault.isAutoCaptureEnabled(ctx)) return
            runCatching {
                val o = JSONObject(jsonStr)
                val host = o.optString("host", "").ifBlank { "browser" }
                val url = o.optString("url", "")
                val title = o.optString("title", host).take(48)
                val email = o.optString("email", "")
                val username = o.optString("username", "")
                val password = o.optString("password", "")
                val token = o.optString("token", "")
                val saved = ProSecretsVault.mergeCapturedSecret(
                    context = ctx,
                    siteOrPackage = host,
                    url = url,
                    email = email,
                    username = username,
                    password = password,
                    apiTokenOrKey = token,
                    titleHint = if (token.isNotBlank() && password.isBlank()) "مفتاح ($host)" else title,
                    category = if (token.isNotBlank() && password.isBlank()) SecretEntry.CATEGORY_API_KEY else SecretEntry.CATEGORY_ACCOUNT,
                    autoCaptured = true
                )
                if (token.isNotBlank()) {
                    val slot = ProSecretsVault.addCapturedApiKeyIfFull(ctx, token, host)
                    if (slot != null) {
                        TempDiagnosticsInspector.log("PRO_BROWSER_VAULT", "Auto-added AI key slot: ${slot.label} (${slot.provider})")
                    }
                }
                if (saved != null) {
                    TempDiagnosticsInspector.log("PRO_BROWSER_VAULT", "Auto-captured browser secret for $host")
                }
            }
        }

        @JavascriptInterface
        fun onCopiedKey(token: String, host: String, url: String) {
            if (!ProSecretsVault.isAutoCaptureEnabled(ctx)) return
            val clean = token.trim()
            if (clean.isBlank() || ProSecretsVault.isMaskedApiKey(clean)) return
            runCatching {
                val safeHost = host.ifBlank { "browser" }
                ProSecretsVault.mergeCapturedSecret(
                    context = ctx,
                    siteOrPackage = safeHost,
                    url = url,
                    apiTokenOrKey = clean,
                    titleHint = "مفتاح API ($safeHost)",
                    category = SecretEntry.CATEGORY_API_KEY,
                    autoCaptured = true
                )
                val slot = ProSecretsVault.addCapturedApiKeyIfFull(ctx, clean, safeHost)
                if (slot != null) {
                    TempDiagnosticsInspector.log("PRO_BROWSER_VAULT", "Copied full AI key added as ${slot.label}")
                }
            }
        }
    }

    // ---------- DOM Inspection & Screenshot (Works Foreground AND Background) ----------

    private suspend fun evalJs(tabId: String, script: String, timeoutMs: Long = 5500L): String? {
        return withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.Main) {
                val wv = tabsMap[tabId]?.webView ?: return@withContext null
                suspendCancellableCoroutine { cont ->
                    wv.evaluateJavascript(script) { result ->
                        if (cont.isActive) cont.resume(result)
                    }
                }
            }
        }
    }

    private fun unquoteJsString(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null") return ""
        return runCatching {
            if (raw.startsWith("\"")) JSONArray("[$raw]").getString(0) else raw
        }.getOrDefault(raw)
    }

    suspend fun waitForLoadIdle(tabId: String, maxWaitMs: Long = 7000L) {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < maxWaitMs) {
            val loading = tabsMap[tabId]?.info?.isLoading == true
            if (!loading) {
                delay(280L)
                break
            }
            delay(250L)
        }
    }

    suspend fun captureDomSnapshot(tabId: String, includeScreenshot: Boolean = true): BrowserDomSnapshot {
        val t0 = System.currentTimeMillis()
        val tab = tabsMap[tabId] ?: tabsMap.values.firstOrNull()
            ?: return BrowserDomSnapshot(
                tabId = "",
                url = "",
                title = "",
                readyState = "missing",
                scrollY = 0,
                scrollHeight = 0,
                domHash = "",
                hasCaptcha = false,
                hasOtp = false,
                consoleErrors = emptyList(),
                httpError = "NO_TAB",
                elementCount = 0,
                formattedForAi = "(لا يوجد تبويب مفتوح)"
            )

        withContext(Dispatchers.Main) {
            tab.webView.evaluateJavascript(ProBrowserDomScript.INSTALL_HOOKS_JS, null)
        }
        val raw = evalJs(tab.id, ProBrowserDomScript.SCAN_DOM_JS, timeoutMs = 6000L)
        val unquoted = unquoteJsString(raw)
        val scanMs = System.currentTimeMillis() - t0

        val obj = runCatching { JSONObject(unquoted) }.getOrElse { JSONObject() }
        val url = obj.optString("url", tab.info.url)
        val title = obj.optString("title", tab.info.title)
        val readyState = obj.optString("readyState", "unknown")
        val scrollY = obj.optInt("scrollY", 0)
        val scrollH = obj.optInt("scrollHeight", 0)
        val atTop = obj.optBoolean("atTop", scrollY <= 24)
        val atBottom = obj.optBoolean("atBottom", false)
        var domHash = obj.optString("hash", "")
        val hasCaptcha = obj.optBoolean("hasCaptcha", false)
        val hasOtp = obj.optBoolean("hasOtp", false)
        var visibleText = obj.optString("visibleText", "")

        // Fallback for raw.githubusercontent.com / sandboxed plain-text pages where WebView CSP blocks JS execution
        val isRawTextHost = url.contains("raw.githubusercontent.com", ignoreCase = true) ||
            url.contains("gist.githubusercontent.com", ignoreCase = true)
        var rawFallbackUsed = false
        if (isRawTextHost && visibleText.isBlank()) {
            val fetched = fetchPlainTextFallback(url)
            if (fetched.isNotBlank()) {
                visibleText = "[RAW_FILE_CONTENT]\n$fetched"
                domHash = "raw_" + fetched.hashCode().toUInt().toString(16)
                rawFallbackUsed = true
            }
        }

        val jsErrorsArr = obj.optJSONArray("consoleErrors") ?: JSONArray()
        val consoleErrors = buildList {
            for (i in 0 until jsErrorsArr.length()) {
                val e = jsErrorsArr.optString(i)
                if (rawFallbackUsed && e.contains("Blocked script execution", ignoreCase = true)) continue
                add(e)
            }
            tab.consoleErrors.takeLast(5).forEach {
                if (rawFallbackUsed && it.contains("Blocked script execution", ignoreCase = true)) return@forEach
                if (!contains(it)) add(it)
            }
        }

        val elsArr = obj.optJSONArray("elements") ?: JSONArray()
        val elsText = buildString {
            for (i in 0 until elsArr.length()) {
                val e = elsArr.optJSONObject(i) ?: continue
                val flags = buildList {
                    if (e.optBoolean("editable")) add("EDIT")
                    if (e.optBoolean("disabled")) add("DISABLED")
                    if (e.optBoolean("checked")) add("CHECKED")
                    if (!e.optBoolean("inView", true)) add("OFFSCREEN")
                }.joinToString(",")
                val parts = buildList {
                    add("#${e.optInt("id")}")
                    add("<${e.optString("tag")}${if (e.optString("type").isNotBlank()) ":${e.optString("type")}" else ""}>")
                    if (flags.isNotBlank()) add("[$flags]")
                    if (e.optString("text").isNotBlank()) add("text=\"${e.optString("text")}\"")
                    if (e.optString("nearLabel").isNotBlank()) add("near=\"${e.optString("nearLabel")}\"")
                    if (e.optString("hint").isNotBlank()) add("hint=\"${e.optString("hint")}\"")
                    if (e.optString("aria").isNotBlank() && e.optString("aria") != e.optString("nearLabel")) {
                        add("aria=\"${e.optString("aria")}\"")
                    }
                    if (e.optString("name").isNotBlank()) add("name=\"${e.optString("name")}\"")
                    if (e.optString("val").isNotBlank()) add("val=\"${e.optString("val")}\"")
                    if (e.has("href")) add("href=\"${e.optString("href")}\"")
                    if (e.has("opts")) add("opts=${e.optJSONArray("opts")}")
                }
                appendLine(parts.joinToString(" "))
            }
        }

        val formatted = buildString {
            val posTag = when {
                atTop && atBottom -> " | pos=FULL_PAGE_VISIBLE"
                atBottom -> " | pos=AT_BOTTOM (لا تمرّر للأسفل!)"
                atTop -> " | pos=AT_TOP"
                else -> ""
            }
            appendLine("ACTIVE_TAB: ${tab.id} | URL: $url | TITLE: $title | ready=$readyState | scroll=$scrollY/$scrollH$posTag | hash=$domHash")
            if (hasCaptcha) appendLine("⚠ CAPTCHA_DETECTED: yes")
            if (hasOtp) appendLine("⚠ OTP_2FA_DETECTED: yes")
            if (!tab.info.lastHttpError.isNullOrBlank()) appendLine("⚠ HTTP_ERROR: ${tab.info.lastHttpError}")
            if (consoleErrors.isNotEmpty()) appendLine("⚠ CONSOLE_ERRORS: ${consoleErrors.takeLast(4).joinToString(" | ")}")
            appendLine("OPEN_TABS:")
            appendLine(describeOpenTabsForAi())
            appendLine()
            appendLine("INTERACTIVE_ELEMENTS (${elsArr.length()}):")
            appendLine(elsText.ifBlank { "(لا توجد عناصر تفاعلية واضحة — قد تكون الصفحة قيد التحميل أو فارغة)" })
            appendLine("VISIBLE_PAGE_TEXT:")
            val maxText = if (isRawTextHost || url.contains("/blob/")) 3_200 else 2_000
            appendLine(visibleText.take(maxText))
        }

        val screenshot = if (includeScreenshot) captureTabBitmapBase64(tab.id) else null

        return BrowserDomSnapshot(
            tabId = tab.id,
            url = url,
            title = title,
            readyState = readyState,
            scrollY = scrollY,
            scrollHeight = scrollH,
            domHash = domHash,
            hasCaptcha = hasCaptcha,
            hasOtp = hasOtp,
            consoleErrors = consoleErrors,
            httpError = tab.info.lastHttpError,
            elementCount = elsArr.length(),
            formattedForAi = formatted,
            screenshotBase64 = screenshot,
            scanDurationMs = scanMs,
            atTop = atTop,
            atBottom = atBottom
        )
    }

    private suspend fun fetchPlainTextFallback(targetUrl: String): String = withContext(Dispatchers.IO) {
        if (!targetUrl.startsWith("https://")) return@withContext ""
        runCatching {
            val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4_000
                readTimeout = 4_000
                useCaches = false
                setRequestProperty("Accept", "text/plain,*/*")
            }
            val code = conn.responseCode
            val text = if (code in 200..299) {
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    val buf = CharArray(3_400)
                    val read = reader.read(buf)
                    if (read > 0) String(buf, 0, read) else ""
                }
            } else ""
            conn.disconnect()
            text.trim()
        }.getOrDefault("")
    }

    private suspend fun captureTabBitmapBase64(tabId: String): String? {
        return withContext(Dispatchers.Main) {
            val wv = tabsMap[tabId]?.webView ?: return@withContext null
            val w = wv.width
            val h = wv.height
            if (w < 80 || h < 80) return@withContext null
            runCatching {
                val scale = minOf(1f, 576f / w.toFloat())
                val bw = (w * scale).toInt().coerceAtLeast(1)
                val bh = (h * scale).toInt().coerceAtLeast(1)
                val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                canvas.scale(scale, scale)
                wv.draw(canvas)
                val bos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 50, bos)
                bmp.recycle()
                Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
            }.getOrNull()
        }
    }

    // ---------- Direct JS Action Execution ----------

    suspend fun executeAction(
        context: Context,
        action: BrowserAction,
        domHashBefore: String
    ): BrowserActionExecResult {
        val t0 = System.currentTimeMillis()
        val activeId = getActiveTabId()
        val targetTabId = action.tabId?.takeIf { tabsMap.containsKey(it) } ?: activeId
        val type = action.type.lowercase().trim()

        return when (type) {
            "navigate_url", "open_url" -> {
                val url = action.url.orEmpty()
                if (url.isBlank()) {
                    return BrowserActionExecResult(false, "EMPTY_URL", "NAVIGATE", durationMs = 0L)
                }
                withContext(Dispatchers.Main) { navigate(targetTabId, url) }
                delay(450L)
                waitForLoadIdle(targetTabId, 7500L)
                val afterSnap = captureDomSnapshot(targetTabId, includeScreenshot = false)
                BrowserActionExecResult(
                    ok = true,
                    reasonCode = "OK",
                    method = "NAVIGATE",
                    afterValue = afterSnap.url.take(90),
                    domHashBefore = domHashBefore,
                    domHashAfter = afterSnap.domHash,
                    durationMs = System.currentTimeMillis() - t0
                )
            }

            "open_tab" -> {
                val url = action.url?.takeIf { it.isNotBlank() } ?: "https://www.google.com"
                val newId = withContext(Dispatchers.Main) {
                    createTab(context, url, switchTo = true, desktopMode = true)
                }
                delay(500L)
                waitForLoadIdle(newId, 7500L)
                val afterSnap = captureDomSnapshot(newId, includeScreenshot = false)
                BrowserActionExecResult(
                    ok = true,
                    reasonCode = "OK",
                    method = "OPEN_TAB",
                    afterValue = "$newId -> ${afterSnap.url.take(70)}",
                    domHashBefore = domHashBefore,
                    domHashAfter = afterSnap.domHash,
                    durationMs = System.currentTimeMillis() - t0
                )
            }

            "switch_tab" -> {
                val req = action.tabId.orEmpty()
                val ok = withContext(Dispatchers.Main) { switchTab(req) }
                delay(260L)
                val afterHash = if (ok) captureDomSnapshot(req, includeScreenshot = false).domHash else domHashBefore
                BrowserActionExecResult(
                    ok = ok,
                    reasonCode = if (ok) "OK" else "TAB_NOT_FOUND",
                    method = "SWITCH_TAB",
                    details = req,
                    domHashBefore = domHashBefore,
                    domHashAfter = afterHash,
                    durationMs = System.currentTimeMillis() - t0
                )
            }

            "close_tab" -> {
                val req = action.tabId?.takeIf { it.isNotBlank() } ?: activeId
                val ok = withContext(Dispatchers.Main) { closeTab(req) }
                BrowserActionExecResult(
                    ok = ok,
                    reasonCode = if (ok) "OK" else "TAB_CLOSE_FAILED",
                    method = "CLOSE_TAB",
                    details = req,
                    durationMs = System.currentTimeMillis() - t0
                )
            }

            "click" -> {
                val elId = action.elId ?: -1
                if (elId <= 0 && action.label.isBlank()) {
                    return BrowserActionExecResult(false, "MISSING_EL_ID", "JS_CLICK")
                }
                val raw = evalJs(targetTabId, ProBrowserDomScript.clickElementJs(elId, action.label))
                val obj = runCatching { JSONObject(unquoteJsString(raw)) }.getOrElse { JSONObject() }
                val ok = obj.optBoolean("ok", false)
                delay(if (ok) 550L else 120L)
                if (ok) waitForLoadIdle(targetTabId, 4500L)
                val afterHash = captureDomSnapshot(targetTabId, includeScreenshot = false).domHash
                BrowserActionExecResult(
                    ok = ok,
                    reasonCode = obj.optString("reason", if (ok) "OK" else "CLICK_FAILED"),
                    method = obj.optString("method", "JS_CLICK"),
                    afterValue = obj.optString("label", ""),
                    domHashBefore = domHashBefore,
                    domHashAfter = afterHash,
                    durationMs = System.currentTimeMillis() - t0,
                    details = obj.optString("details", "")
                )
            }

            "fill", "type" -> {
                val elId = action.elId ?: -1
                if (elId <= 0 && action.label.isBlank()) return BrowserActionExecResult(false, "MISSING_EL_ID", "NATIVE_SETTER")
                val raw = evalJs(targetTabId, ProBrowserDomScript.fillElementJs(elId, action.text.orEmpty(), action.submit, action.label))
                val obj = runCatching { JSONObject(unquoteJsString(raw)) }.getOrElse { JSONObject() }
                val ok = obj.optBoolean("ok", false)
                if (action.submit && ok) {
                    delay(500L)
                    waitForLoadIdle(targetTabId, 5000L)
                } else {
                    delay(180L)
                }
                val afterHash = captureDomSnapshot(targetTabId, includeScreenshot = false).domHash
                BrowserActionExecResult(
                    ok = ok,
                    reasonCode = obj.optString("reason", if (ok) "OK" else "FILL_FAILED"),
                    method = obj.optString("method", "NATIVE_SETTER"),
                    beforeValue = obj.optString("before", ""),
                    afterValue = obj.optString("after", ""),
                    domHashBefore = domHashBefore,
                    domHashAfter = afterHash,
                    durationMs = System.currentTimeMillis() - t0,
                    details = obj.optString("details", "")
                )
            }

            "fill_secret" -> {
                val elId = action.elId ?: -1
                val sid = action.secretId.orEmpty().ifBlank { getDefaultIdentity(context)?.id.orEmpty() }
                val field = action.field.orEmpty().ifBlank { "email" }
                val secretVal = ProSecretsVault.getSecretFieldValue(context, sid, field)
                    ?: return BrowserActionExecResult(
                        false, "SECRET_MISSING", "VAULT_LOOKUP",
                        details = "secretId=$sid field=$field",
                        durationMs = System.currentTimeMillis() - t0,
                        isSecret = true
                    )
                val raw = evalJs(
                    targetTabId,
                    ProBrowserDomScript.fillElementJs(elId, secretVal, action.submit, "${action.label} $field")
                )
                val obj = runCatching { JSONObject(unquoteJsString(raw)) }.getOrElse { JSONObject() }
                val ok = obj.optBoolean("ok", false)
                if (action.submit && ok) {
                    delay(550L)
                    waitForLoadIdle(targetTabId, 5500L)
                } else {
                    delay(180L)
                }
                val afterHash = captureDomSnapshot(targetTabId, includeScreenshot = false).domHash
                BrowserActionExecResult(
                    ok = ok,
                    reasonCode = obj.optString("reason", if (ok) "OK" else "FILL_SECRET_FAILED"),
                    method = "VAULT_${obj.optString("method", "SET")}",
                    beforeValue = "[MASKED]",
                    afterValue = if (ok) "[SECRET_SET:$field]" else "[FAILED]",
                    domHashBefore = domHashBefore,
                    domHashAfter = afterHash,
                    durationMs = System.currentTimeMillis() - t0,
                    isSecret = true
                )
            }

            "select_option" -> {
                val elId = action.elId ?: -1
                val raw = evalJs(targetTabId, ProBrowserDomScript.selectOptionJs(elId, action.text.orEmpty()))
                val obj = runCatching { JSONObject(unquoteJsString(raw)) }.getOrElse { JSONObject() }
                val ok = obj.optBoolean("ok", false)
                delay(220L)
                BrowserActionExecResult(
                    ok = ok,
                    reasonCode = obj.optString("reason", if (ok) "OK" else "SELECT_FAILED"),
                    method = "SELECT_OPTION",
                    afterValue = obj.optString("after", ""),
                    domHashBefore = domHashBefore,
                    domHashAfter = captureDomSnapshot(targetTabId, includeScreenshot = false).domHash,
                    durationMs = System.currentTimeMillis() - t0
                )
            }

            "scroll" -> {
                val raw = evalJs(targetTabId, ProBrowserDomScript.scrollJs(action.direction ?: "down"))
                val obj = runCatching { JSONObject(unquoteJsString(raw)) }.getOrElse { JSONObject() }
                delay(280L)
                val afterHash = captureDomSnapshot(targetTabId, includeScreenshot = false).domHash
                BrowserActionExecResult(
                    ok = obj.optBoolean("ok", true),
                    reasonCode = obj.optString("reason", "OK"),
                    method = "WINDOW_SCROLL",
                    beforeValue = obj.optString("before", ""),
                    afterValue = obj.optString("after", ""),
                    domHashBefore = domHashBefore,
                    domHashAfter = afterHash,
                    durationMs = System.currentTimeMillis() - t0
                )
            }

            "press_enter" -> {
                val raw = evalJs(targetTabId, ProBrowserDomScript.PRESS_ENTER_JS)
                val obj = runCatching { JSONObject(unquoteJsString(raw)) }.getOrElse { JSONObject() }
                delay(650L)
                waitForLoadIdle(targetTabId, 5000L)
                BrowserActionExecResult(
                    ok = obj.optBoolean("ok", true),
                    reasonCode = "OK",
                    method = "DISPATCH_ENTER",
                    domHashBefore = domHashBefore,
                    domHashAfter = captureDomSnapshot(targetTabId, includeScreenshot = false).domHash,
                    durationMs = System.currentTimeMillis() - t0
                )
            }

            "go_back" -> {
                val ok = withContext(Dispatchers.Main) { goBack(targetTabId) }
                if (ok) {
                    delay(400L)
                    waitForLoadIdle(targetTabId, 5000L)
                }
                BrowserActionExecResult(
                    ok = ok,
                    reasonCode = if (ok) "OK" else "NO_HISTORY",
                    method = "HISTORY_BACK",
                    domHashBefore = domHashBefore,
                    domHashAfter = captureDomSnapshot(targetTabId, includeScreenshot = false).domHash,
                    durationMs = System.currentTimeMillis() - t0
                )
            }

            "reload" -> {
                withContext(Dispatchers.Main) { reload(targetTabId) }
                delay(500L)
                waitForLoadIdle(targetTabId, 6500L)
                BrowserActionExecResult(
                    ok = true,
                    reasonCode = "OK",
                    method = "RELOAD",
                    durationMs = System.currentTimeMillis() - t0
                )
            }

            "wait_ms" -> {
                val ms = (action.ms ?: 1200L).coerceIn(200L, 6000L)
                delay(ms)
                BrowserActionExecResult(
                    ok = true,
                    reasonCode = "OK",
                    method = "WAIT",
                    durationMs = ms
                )
            }

            "save_memory" -> {
                val k = (action.memoryKey?.ifBlank { action.label } ?: "note").trim()
                val v = action.text.orEmpty().trim()
                if (v.isNotBlank()) {
                    if (_memoryFlow.value[k] == v) {
                        BrowserActionExecResult(true, "ALREADY_SAVED", "SAVE_MEMORY", afterValue = k, details = "موجود مسبقاً")
                    } else {
                        updateMemory(mapOf(k to v))
                        BrowserActionExecResult(true, "OK", "SAVE_MEMORY", afterValue = k)
                    }
                } else {
                    BrowserActionExecResult(false, "EMPTY_VALUE", "SAVE_MEMORY")
                }
            }

            "save_secret" -> {
                val tabUrl = tabsMap[targetTabId]?.info?.url.orEmpty()
                val host = runCatching { android.net.Uri.parse(action.url ?: tabUrl).host.orEmpty() }.getOrDefault("")
                val saved = ProSecretsVault.mergeCapturedSecret(
                    context = context,
                    siteOrPackage = action.secretSite ?: host.ifBlank { "web" },
                    url = action.url ?: tabUrl,
                    email = action.secretEmail.orEmpty(),
                    username = action.secretUsername.orEmpty(),
                    password = action.secretPassword.orEmpty(),
                    apiTokenOrKey = action.secretToken ?: action.text.orEmpty(),
                    titleHint = action.secretTitle ?: action.label,
                    category = if (!action.secretToken.isNullOrBlank()) SecretEntry.CATEGORY_API_KEY else SecretEntry.CATEGORY_ACCOUNT,
                    autoCaptured = false
                )
                if (saved != null && saved.apiTokenOrKey.isNotBlank()) {
                    updateMemory(mapOf(saved.title to saved.apiTokenOrKey))
                }
                BrowserActionExecResult(
                    ok = saved != null,
                    reasonCode = if (saved != null) "OK" else "SECRET_SAVE_FAILED",
                    method = "SAVE_SECRET",
                    isSecret = true
                )
            }

            "handoff_to_floating" -> {
                val taskNote = action.text?.trim().orEmpty().ifBlank { action.label }
                if (taskNote.isNotBlank()) {
                    updateMemory(mapOf("مهمة_العائم_المسندة" to taskNote))
                }
                val launched = runCatching {
                    val intent = android.content.Intent(
                        context,
                        app.nasaqdeck.android.pro.FloatingAiAssistantService::class.java
                    ).apply {
                        putExtra(app.nasaqdeck.android.pro.FloatingAiAssistantService.EXTRA_START_EXPANDED, true)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
                    else context.startService(intent)
                    true
                }.getOrDefault(false)
                BrowserActionExecResult(
                    ok = launched,
                    reasonCode = if (launched) "OK" else "HANDOFF_FAILED",
                    method = "HANDOFF_FLOATING",
                    afterValue = taskNote.take(80),
                    durationMs = System.currentTimeMillis() - t0
                )
            }

            "need_user_help", "done" -> BrowserActionExecResult(true, "OK", type.uppercase())

            else -> BrowserActionExecResult(false, "UNKNOWN_ACTION", type, details = type)
        }
    }
}
