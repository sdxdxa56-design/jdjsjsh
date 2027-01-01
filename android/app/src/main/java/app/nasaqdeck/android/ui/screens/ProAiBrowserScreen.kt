package app.nasaqdeck.android.ui.screens

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import app.nasaqdeck.android.cloud.CloudSyncManager
import app.nasaqdeck.android.pro.ProAiProviderRouter
import app.nasaqdeck.android.pro.ProContextDriftInspector
import app.nasaqdeck.android.pro.ProGeminiClient
import app.nasaqdeck.android.pro.ProHumanityInspector
import app.nasaqdeck.android.pro.ProSecretsVault
import app.nasaqdeck.android.pro.ProUnifiedDiagnostics
import app.nasaqdeck.android.pro.SecretEntry
import app.nasaqdeck.android.pro.browser.BrowserAgentRunStatus
import app.nasaqdeck.android.pro.browser.BrowserDownloadStatus
import app.nasaqdeck.android.pro.browser.ProBrowserAgentService
import app.nasaqdeck.android.pro.browser.ProBrowserDownloads
import app.nasaqdeck.android.pro.browser.ProBrowserManager
import app.nasaqdeck.android.pro.browser.ProBrowserTraceRecorder
import app.nasaqdeck.android.ui.theme.*
import kotlinx.coroutines.launch
import java.util.UUID

@Composable
fun ProAiBrowserScreen(
    onCloseBrowser: (() -> Unit)? = null,
    onOpenSourceStudy: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        ProBrowserManager.ensureInitialized(context)
        ProBrowserDownloads.ensureLoaded(context)
    }

    val tabs by ProBrowserManager.tabsFlow.collectAsState()
    val activeTabId by ProBrowserManager.activeTabIdFlow.collectAsState()
    val agentState by ProBrowserManager.agentStateFlow.collectAsState()
    val chatMessages by ProBrowserManager.chatFlow.collectAsState()
    val workingMemory by ProBrowserManager.memoryFlow.collectAsState()
    val downloads by ProBrowserDownloads.downloadsFlow.collectAsState()

    val activeTab = tabs.firstOrNull { it.id == activeTabId } ?: tabs.firstOrNull()
    var addressInput by remember(activeTab?.id, activeTab?.url) {
        mutableStateOf(activeTab?.url.orEmpty())
    }
    var commandInput by remember { mutableStateOf("") }
    var panelExpanded by remember { mutableStateOf(false) }
    var panelTab by remember { mutableIntStateOf(0) } // 0=Chat, 1=Secrets/Identity, 2=Trace Inspector
    var showTabSwitcher by remember { mutableStateOf(false) }
    var showDownloadsSheet by remember { mutableStateOf(false) }
    var showKeyWizard by remember { mutableStateOf(false) }
    var wizardKeyInput by remember { mutableStateOf("") }
    var wizardBusy by remember { mutableStateOf(false) }
    var wizardStatus by remember { mutableStateOf<String?>(null) }
    val linkedGoogleEmails = remember(showKeyWizard, panelExpanded) {
        CloudSyncManager.loadLinkedGoogleAccounts(context)
    }
    var chromeFullscreen by remember { mutableStateOf(false) }
    var toastMsg by remember { mutableStateOf<String?>(null) }

    // Secrets & Default Identity inside Browser
    var secrets by remember { mutableStateOf(ProSecretsVault.loadSecrets(context)) }
    var defaultIdentityId by remember { mutableStateOf(ProBrowserManager.getDefaultIdentityId(context)) }
    var autoCapture by remember { mutableStateOf(ProSecretsVault.isAutoCaptureEnabled(context)) }
    var newAccTitle by remember { mutableStateOf("") }
    var newAccEmail by remember { mutableStateOf("") }
    var newAccPass by remember { mutableStateOf("") }
    var showNewPass by remember { mutableStateOf(false) }

    // Trace Inspector state
    var traceStats by remember { mutableStateOf(ProBrowserTraceRecorder.getStats(context)) }
    var humanityMetrics by remember { mutableStateOf(ProHumanityInspector.analyze(context)) }
    var showTracePreview by remember { mutableStateOf(false) }

    // Auto-refresh trace KPIs when agent status/step changes
    LaunchedEffect(agentState.currentStep, agentState.status) {
        traceStats = ProBrowserTraceRecorder.getStats(context)
        humanityMetrics = ProHumanityInspector.analyze(context)
        if (panelTab == 1) secrets = ProSecretsVault.loadSecrets(context)
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional grant for completion alerts */ }

    fun ensureNotifPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun copyText(label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        toastMsg = "تم نسخ ($label) ✓"
    }

    fun runCommand(goal: String) {
        val clean = goal.trim()
        if (clean.isBlank()) return
        ensureNotifPermission()
        ProBrowserAgentService.startTask(context, clean)
        commandInput = ""
        toastMsg = "يعمل الآن في الخلفية — سيصلك إشعار عند الانتهاء 🔔"
    }

    Column(modifier = Modifier.fillMaxSize().background(NasaqObsidian)) {
        // 1. Chrome-like Navigation & Address Bar (auto-hidden in fullscreen mode for maximum view)
        AnimatedVisibility(visible = !chromeFullscreen) {
            Surface(color = NasaqSurface, tonalElevation = 4.dp) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(1.dp)
                    ) {
                        if (onCloseBrowser != null) {
                            IconButton(
                                onClick = onCloseBrowser,
                                modifier = Modifier.size(30.dp)
                            ) {
                                Icon(Icons.Default.Home, contentDescription = "العودة للتطبيق", tint = NasaqGold, modifier = Modifier.size(18.dp))
                            }
                        }
                        IconButton(
                            onClick = { activeTab?.let { ProBrowserManager.goBack(it.id) } },
                            enabled = activeTab?.canGoBack == true,
                            modifier = Modifier.size(30.dp)
                        ) {
                            Icon(Icons.Default.ArrowForward, contentDescription = "رجوع", modifier = Modifier.size(17.dp))
                        }
                        IconButton(
                            onClick = { activeTab?.let { ProBrowserManager.reload(it.id) } },
                            modifier = Modifier.size(30.dp)
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = "تحديث", modifier = Modifier.size(17.dp))
                        }

                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(36.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF0B1220))
                                .border(1.dp, Color(0xFF475569), RoundedCornerShape(10.dp))
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            if (addressInput.isBlank()) {
                                Text(
                                    "ابحث أو اكتب رابط...",
                                    fontSize = 11.5.sp,
                                    color = NasaqMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            BasicTextField(
                                value = addressInput,
                                onValueChange = { addressInput = it },
                                singleLine = true,
                                textStyle = LocalTextStyle.current.copy(
                                    color = Color.White,
                                    fontSize = 11.5.sp
                                ),
                                cursorBrush = SolidColor(NasaqTeal),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                keyboardActions = KeyboardActions(
                                    onGo = { activeTab?.let { ProBrowserManager.navigate(it.id, addressInput) } }
                                ),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        // One-tap LIVE in-place Translate Page to Arabic (ZERO reload — keeps sessions alive!)
                        val isTranslated = activeTab?.let { it.isTranslated || ProBrowserManager.isTranslatedUrl(it.url) } == true
                        IconButton(
                            onClick = {
                                activeTab?.let {
                                    ProBrowserManager.translateTabToArabic(it.id) { status ->
                                        toastMsg = status
                                    }
                                }
                            },
                            modifier = Modifier.size(30.dp)
                        ) {
                            Icon(
                                Icons.Default.Translate,
                                contentDescription = "ترجمة فورية للعربية",
                                tint = if (isTranslated) Color(0xFF34D399) else NasaqMuted,
                                modifier = Modifier.size(17.dp)
                            )
                        }

                        // Desktop / Mobile toggle
                        IconButton(
                            onClick = { activeTab?.let { ProBrowserManager.toggleDesktopMode(it.id) } },
                            modifier = Modifier.size(30.dp)
                        ) {
                            Icon(
                                if (activeTab?.desktopMode == true) Icons.Default.DesktopWindows else Icons.Default.PhoneAndroid,
                                contentDescription = "وضع الكمبيوتر",
                                tint = if (activeTab?.desktopMode == true) NasaqGold else NasaqMuted,
                                modifier = Modifier.size(17.dp)
                            )
                        }

                        // Quick AI Key Setup Wizard button
                        IconButton(
                            onClick = {
                                showKeyWizard = !showKeyWizard
                                showDownloadsSheet = false
                                showTabSwitcher = false
                            },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                Icons.Default.Key,
                                contentDescription = "معالج مفاتيح الذكاء",
                                tint = if (showKeyWizard) NasaqGold else NasaqMuted,
                                modifier = Modifier.size(16.dp)
                            )
                        }

                        // Universal Downloads Manager button
                        IconButton(
                            onClick = {
                                showDownloadsSheet = !showDownloadsSheet
                                showKeyWizard = false
                                showTabSwitcher = false
                            },
                            modifier = Modifier.size(28.dp)
                        ) {
                            val activeDl = downloads.any { it.status == BrowserDownloadStatus.DOWNLOADING }
                            Icon(
                                Icons.Default.Download,
                                contentDescription = "التنزيلات",
                                tint = when {
                                    activeDl -> Color(0xFF34D399)
                                    showDownloadsSheet -> NasaqTeal
                                    else -> NasaqMuted
                                },
                                modifier = Modifier.size(17.dp)
                            )
                        }

                        // Fullscreen Chrome View Toggle
                        IconButton(
                            onClick = {
                                chromeFullscreen = true
                                showTabSwitcher = false
                                showDownloadsSheet = false
                                showKeyWizard = false
                                panelExpanded = false
                                toastMsg = "وضع ملء الشاشة (اضغط الأيقونة العائمة لإظهار الأدوات)"
                            },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                Icons.Default.Fullscreen,
                                contentDescription = "ملء الشاشة",
                                tint = NasaqTeal,
                                modifier = Modifier.size(18.dp)
                            )
                        }

                        // Tabs counter button
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(RoundedCornerShape(7.dp))
                                .border(1.5.dp, NasaqTeal, RoundedCornerShape(7.dp))
                                .clickable { showTabSwitcher = !showTabSwitcher },
                            contentAlignment = Alignment.Center
                        ) {
                            Text("${tabs.size}", fontSize = 10.5.sp, fontWeight = FontWeight.Bold, color = NasaqTeal)
                        }
                    }

                    if (activeTab?.isLoading == true) {
                        LinearProgressIndicator(
                            progress = { (activeTab.progress / 100f).coerceIn(0.05f, 1f) },
                            color = NasaqTeal,
                            trackColor = Color(0xFF1E293B),
                            modifier = Modifier.fillMaxWidth().height(2.dp)
                        )
                    }
                }
            }
        }

        // 2. Multi-Tab Switcher Bar (Expandable)
        AnimatedVisibility(visible = showTabSwitcher) {
            Surface(color = Color(0xFF0E1729)) {
                Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        listOf(
                            "AI Studio" to "https://aistudio.google.com",
                            "GitHub" to "https://github.com",
                            "Render" to "https://dashboard.render.com",
                            "Google" to "https://www.google.com"
                        ).forEach { (label, url) ->
                            AssistChip(
                                onClick = {
                                    ProBrowserManager.createTab(context, url, switchTo = true, desktopMode = label != "Google")
                                    showTabSwitcher = false
                                },
                                label = { Text("+ $label", fontSize = 11.sp) }
                            )
                        }
                    }

                    tabs.forEach { t ->
                        val selected = t.id == activeTab?.id
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (selected) Color(0xFF16323B) else Color(0xFF131D31))
                                .clickable {
                                    ProBrowserManager.switchTab(t.id)
                                    showTabSwitcher = false
                                }
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    t.title.ifBlank { "تبويب" },
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (selected) NasaqGold else Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    t.url,
                                    fontSize = 10.sp,
                                    color = NasaqMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (t.consoleErrorCount > 0) {
                                Text("⚠${t.consoleErrorCount}", fontSize = 10.sp, color = Color(0xFFFBBF24), modifier = Modifier.padding(end = 6.dp))
                            }
                            IconButton(
                                onClick = { ProBrowserManager.closeTab(t.id) },
                                modifier = Modifier.size(26.dp)
                            ) {
                                Icon(Icons.Default.Close, contentDescription = "إغلاق", tint = Color(0xFFF87171), modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
            }
        }

        // 2b. Universal Downloads Manager Sheet (any file from any website + 1-tap SourceStudy bridge)
        AnimatedVisibility(visible = showDownloadsSheet) {
            Surface(color = Color(0xFF0C1628)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 240.dp)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("التنزيلات (${downloads.size}) — Downloads/NasaqDeck", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = NasaqTeal)
                        TextButton(onClick = { showDownloadsSheet = false }, contentPadding = PaddingValues(0.dp)) {
                            Text("إغلاق", fontSize = 11.sp, color = NasaqMuted)
                        }
                    }
                    if (downloads.isEmpty()) {
                        Text(
                            "أي ملف تحمله من أي موقع (ZIP / APK / MP4 / PDF / كود) سيظهر هنا تلقائياً مع زر تحليل مباشر لمستكشف الأكواد.",
                            fontSize = 11.sp,
                            color = NasaqMuted
                        )
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(downloads, key = { it.id }) { dl ->
                                Surface(
                                    color = Color(0xFF13203A),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                dl.fileName,
                                                color = Color.White,
                                                fontSize = 11.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            val stColor = when (dl.status) {
                                                BrowserDownloadStatus.COMPLETED -> Color(0xFF34D399)
                                                BrowserDownloadStatus.DOWNLOADING -> NasaqGold
                                                BrowserDownloadStatus.FAILED -> Color(0xFFF87171)
                                            }
                                            Text(
                                                when (dl.status) {
                                                    BrowserDownloadStatus.COMPLETED -> ProBrowserDownloads.formatBytes(dl.downloadedBytes)
                                                    BrowserDownloadStatus.DOWNLOADING -> if (dl.progressPercent >= 0) "${dl.progressPercent}%" else "..."
                                                    BrowserDownloadStatus.FAILED -> "فشل"
                                                },
                                                color = stColor,
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                        if (dl.status == BrowserDownloadStatus.DOWNLOADING) {
                                            if (dl.progressPercent >= 0) {
                                                LinearProgressIndicator(
                                                    progress = { (dl.progressPercent / 100f).coerceIn(0f, 1f) },
                                                    color = NasaqTeal,
                                                    modifier = Modifier.fillMaxWidth().height(3.dp)
                                                )
                                            } else {
                                                LinearProgressIndicator(color = NasaqTeal, modifier = Modifier.fillMaxWidth().height(3.dp))
                                            }
                                        }
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            if (dl.status == BrowserDownloadStatus.COMPLETED) {
                                                TextButton(
                                                    onClick = { ProBrowserDownloads.openDownloadedFile(context, dl) },
                                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                                                ) { Text("فتح", fontSize = 10.5.sp, color = Color(0xFF38BDF8)) }
                                                if (dl.isAnalyzableCode && onOpenSourceStudy != null) {
                                                    TextButton(
                                                        onClick = {
                                                            ProBrowserDownloads.resolveReadableUri(context, dl)?.let { uri ->
                                                                ProBrowserDownloads.requestAnalyzeInSourceStudy(uri)
                                                                showDownloadsSheet = false
                                                                onOpenSourceStudy()
                                                            }
                                                        },
                                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                                                    ) { Text("تحليل الأكواد", fontSize = 10.5.sp, color = Color(0xFFC4B5FD), fontWeight = FontWeight.Bold) }
                                                }
                                            }
                                            TextButton(
                                                onClick = { ProBrowserDownloads.deleteItem(context, dl.id) },
                                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                                            ) { Text("حذف", fontSize = 10.5.sp, color = Color(0xFFF87171)) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 2c. Quick AI Key Setup & Auto-Capture Wizard (honest alternative to prohibited CAPTCHA/auto-signup scraping)
        AnimatedVisibility(visible = showKeyWizard) {
            Surface(color = Color(0xFF14182D)) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("معالج إضافة مفاتيح الذكاء السريع (احفظ مفتاحاً احتياطياً!)", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = NasaqGold)
                        TextButton(onClick = { showKeyWizard = false }, contentPadding = PaddingValues(0.dp)) {
                            Text("إغلاق", fontSize = 11.sp, color = NasaqMuted)
                        }
                    }
                    Text(
                        "افتح صفحة المفاتيح الرسمية للمزود بضغطة واحدة، أنشئ/انسخ المفتاح ثم الصقه هنا لحفظه وفحصه فوراً في الخزنة (لا يمكن تجاوز CAPTCHA/2FA للتسجيل التلقائي).",
                        fontSize = 10.sp,
                        color = NasaqMuted,
                        lineHeight = 14.sp
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        listOf(
                            "Gemini" to "https://aistudio.google.com/apikey",
                            "Groq (مجاني سريع)" to "https://console.groq.com/keys",
                            "OpenRouter" to "https://openrouter.ai/keys",
                            "DeepSeek" to "https://platform.deepseek.com/api_keys",
                            "OpenAI" to "https://platform.openai.com/api-keys"
                        ).forEach { (name, url) ->
                            AssistChip(
                                onClick = {
                                    ProBrowserManager.createTab(context, url, switchTo = true, desktopMode = true)
                                    showKeyWizard = false
                                    toastMsg = "تم فتح لوحة مفاتيح $name — انسخ المفتاح ثم اضغط لصق في المعالج ✓"
                                },
                                label = { Text(name, fontSize = 10.sp) }
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = wizardKeyInput,
                            onValueChange = { wizardKeyInput = it },
                            placeholder = { Text("الصق مفتاح API (AIza / AQ. / gsk_ / sk-or- / sk-...)", fontSize = 10.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            enabled = !wizardBusy && wizardKeyInput.trim().length >= 16,
                            onClick = {
                                val raw = wizardKeyInput.trim()
                                wizardBusy = true
                                wizardStatus = "جاري الحفظ وفحص الاتصال..."
                                scope.launch {
                                    ProSecretsVault.addOrActivateGeminiKey(context, raw)
                                    val (ok, msg) = ProGeminiClient.verifyApiKey(context, raw, "")
                                    wizardBusy = false
                                    wizardStatus = msg
                                    if (ok) wizardKeyInput = ""
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = NasaqTeal, contentColor = Color(0xFF041311))
                        ) {
                            Text(if (wizardBusy) "..." else "حفظ وفحص", fontSize = 10.5.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    wizardStatus?.let { st ->
                        Text(st, fontSize = 10.sp, color = Color(0xFF5EEAD4))
                    }
                }
            }
        }

        // Honest Google WebView Sign-In Rejection Banner (with 1-tap Chrome fallback)
        AnimatedVisibility(visible = activeTab?.isGoogleBlocked == true) {
            Surface(color = Color(0xFF3A1D0D)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        "⚠ Google حظرت تسجيل الدخول داخل المتصفح المدمج (سياسة أمان WebView). افتح الصفحة في Chrome وسجّل دخولك بأمان مع الدائرة العائمة.",
                        color = Color(0xFFFED7AA),
                        fontSize = 11.2.sp,
                        lineHeight = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(
                            onClick = {
                                activeTab?.let { ProBrowserManager.openInExternalChrome(context, it.url) }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEA580C)),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Icon(Icons.Default.OpenInBrowser, null, Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("فتح في Chrome", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                        OutlinedButton(
                            onClick = {
                                activeTab?.let { ProBrowserManager.toggleDesktopMode(it.id) }
                            },
                            contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                        ) {
                            Text("وضع الكمبيوتر", fontSize = 10.5.sp, color = Color(0xFFFDE68A))
                        }
                        OutlinedButton(
                            onClick = {
                                activeTab?.let { copyText("رابط الصفحة", it.url) }
                            },
                            contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                        ) {
                            Text("نسخ الرابط", fontSize = 10.5.sp, color = Color(0xFF93C5FD))
                        }
                    }
                }
            }
        }

        // Honest Cloudflare / Bot Challenge Banner (cannot & will not auto-bypass)
        val isCloudflareChallenge = activeTab != null && (
            activeTab.url.contains("challenges.cloudflare.com", ignoreCase = true) ||
                activeTab.url.contains("__cf_chl", ignoreCase = true) ||
                activeTab.title.contains("just a moment", ignoreCase = true) ||
                activeTab.title.contains("checking your browser", ignoreCase = true) ||
                activeTab.title.contains("attention required", ignoreCase = true)
            )
        AnimatedVisibility(visible = isCloudflareChallenge) {
            Surface(color = Color(0xFF1E293B)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "🛡 تحقق أمان Cloudflare — أكمل التحقق يدوياً أو افتح الصفحة في Chrome ثم تابع.",
                        color = Color(0xFFFDE68A),
                        fontSize = 11.sp,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = { activeTab?.let { ProBrowserManager.openInExternalChrome(context, it.url) } },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text("Chrome", fontSize = 11.sp, color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // 3. Live Persistent WebView Viewport
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color.White)
        ) {
            if (activeTab != null) {
                key(activeTab.id) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            FrameLayout(ctx).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                ProBrowserManager.getTabWebView(activeTab.id)?.let { wv ->
                                    addView(
                                        wv,
                                        FrameLayout.LayoutParams(
                                            ViewGroup.LayoutParams.MATCH_PARENT,
                                            ViewGroup.LayoutParams.MATCH_PARENT
                                        )
                                    )
                                }
                            }
                        },
                        update = { container ->
                            val wv = ProBrowserManager.getTabWebView(activeTab.id)
                            if (wv != null && (container.childCount == 0 || container.getChildAt(0) !== wv)) {
                                container.removeAllViews()
                                container.addView(
                                    wv,
                                    FrameLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                )
                            }
                        }
                    )
                }
            }

            // Floating Chrome-Fullscreen exit & translate pill
            if (chromeFullscreen) {
                Surface(
                    color = Color(0xE60B1220),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, NasaqTeal.copy(alpha = 0.7f)),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                    ) {
                        IconButton(
                            onClick = {
                                activeTab?.let {
                                    ProBrowserManager.translateTabToArabic(it.id)
                                    toastMsg = if (it.isTranslated) "↩ تمت استعادة النص الأصلي بدون إعادة تحميل" else "🌐 جاري ترجمة الصفحة فورياً بدون إعادة تحميل..."
                                }
                            },
                            modifier = Modifier.size(30.dp)
                        ) {
                            Icon(
                                Icons.Default.Translate,
                                contentDescription = "ترجمة",
                                tint = if (activeTab?.isTranslated == true) Color(0xFF34D399) else NasaqGold,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        IconButton(
                            onClick = { chromeFullscreen = false },
                            modifier = Modifier.size(30.dp)
                        ) {
                            Icon(Icons.Default.FullscreenExit, contentDescription = "إظهار الأدوات", tint = NasaqTeal, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }

            // Optional floating toast banner inside browser
            toastMsg?.let { msg ->
                Surface(
                    color = Color(0xE60B1220),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(8.dp)
                        .clickable { toastMsg = null }
                ) {
                    Text(msg, color = Color(0xFF5EEAD4), fontSize = 11.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                }
            }
        }

        // 4. Bottom AI Command Dock (collapsible in fullscreen for full Chrome-like browsing!)
        AnimatedVisibility(visible = !chromeFullscreen) {
        Surface(color = NasaqSurface, tonalElevation = 8.dp) {
            Column(Modifier.fillMaxWidth()) {
                // Status & Drawer Toggle Strip
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF0E1A2E))
                        .clickable { panelExpanded = !panelExpanded }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val dotColor = when (agentState.status) {
                        BrowserAgentRunStatus.RUNNING -> NasaqGold
                        BrowserAgentRunStatus.PAUSED_USER_HELP -> Color(0xFFF97316)
                        BrowserAgentRunStatus.COMPLETED -> Color(0xFF34D399)
                        BrowserAgentRunStatus.FAILED -> Color(0xFFF87171)
                        else -> NasaqTeal
                    }
                    Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        agentState.statusMessage,
                        fontSize = 11.sp,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (agentState.status == BrowserAgentRunStatus.PAUSED_USER_HELP) {
                        TextButton(
                            onClick = { ProBrowserAgentService.resumeTask(context) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) {
                            Text("متابعة ▶", color = Color(0xFF34D399), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    if (agentState.status == BrowserAgentRunStatus.RUNNING) {
                        TextButton(
                            onClick = { ProBrowserAgentService.stopTask(context) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) {
                            Text("إيقاف ⏹", color = Color(0xFFF87171), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    Icon(
                        if (panelExpanded) Icons.Default.ExpandMore else Icons.Default.ExpandLess,
                        contentDescription = "فتح اللوحة",
                        tint = NasaqTeal,
                        modifier = Modifier.size(20.dp)
                    )
                }

                // Expandable 3-Tab Workspace Panel
                AnimatedVisibility(visible = panelExpanded) {
                    Column(Modifier.fillMaxWidth().height(250.dp)) {
                        TabRow(
                            selectedTabIndex = panelTab,
                            containerColor = Color(0xFF0B1324),
                            contentColor = NasaqTeal
                        ) {
                            Tab(selected = panelTab == 0, onClick = { panelTab = 0 }, text = { Text("المحادثة (${chatMessages.size})", fontSize = 11.sp) })
                            Tab(selected = panelTab == 1, onClick = { panelTab = 1; secrets = ProSecretsVault.loadSecrets(context) }, text = { Text("الأسرار (${secrets.size})", fontSize = 11.sp) })
                            Tab(selected = panelTab == 2, onClick = { panelTab = 2; traceStats = ProBrowserTraceRecorder.getStats(context) }, text = { Text("فاحص الأداء", fontSize = 11.sp) })
                        }

                        when (panelTab) {
                            // Sub-tab 0: Chat & Live Execution Log
                            0 -> {
                                Column(Modifier.fillMaxSize().padding(8.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            if (workingMemory.isNotEmpty()) "ذاكرة مشتركة: ${workingMemory.size} عنصر" else "يعمل بالخلفية مع إشعار عند الانتهاء",
                                            fontSize = 10.sp,
                                            color = NasaqGold
                                        )
                                        Row {
                                            TextButton(
                                                onClick = { copyText("محادثة المتصفح", ProBrowserManager.formatChatAsText()) },
                                                contentPadding = PaddingValues(horizontal = 6.dp)
                                            ) { Text("نسخ", fontSize = 10.5.sp, color = Color(0xFF38BDF8)) }
                                            TextButton(
                                                onClick = {
                                                    ProBrowserManager.startNewSharedConversation(context)
                                                    toastMsg = "تم بدء محادثة موحّدة جديدة مع العائم ✓"
                                                },
                                                contentPadding = PaddingValues(horizontal = 6.dp)
                                            ) { Text("محادثة جديدة", fontSize = 10.5.sp, color = Color(0xFF34D399)) }
                                        }
                                    }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState())
                                            .padding(bottom = 4.dp),
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text("📌 وسم خطأ:", fontSize = 9.5.sp, color = Color(0xFFFBBF24))
                                        listOf("لخبط المشروع", "فتح مخزن جديد", "وقف ينتظر", "ما فهم طلبي").forEach { tag ->
                                            Surface(
                                                color = Color(0xFF332115),
                                                shape = RoundedCornerShape(10.dp),
                                                border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.45f)),
                                                modifier = Modifier.clickable {
                                                    val tabsSum = tabs.joinToString(" | ") { "${it.title.take(24)} (${it.url.take(45)})" }
                                                    val memSum = workingMemory.entries.joinToString("; ") { "${it.key}=${it.value.take(40)}" }
                                                    val stepsSum = chatMessages.takeLast(3).joinToString(" || ") {
                                                        "${it.role}:${it.text.take(60)}${it.executionLog?.let { l -> " [$l]" }.orEmpty()}"
                                                    }
                                                    ProContextDriftInspector.markUserFeedback(
                                                        context = context,
                                                        tag = tag,
                                                        note = "وسم يدوي من المستخدم أثناء العمل: $tag",
                                                        currentUrl = activeTab?.url.orEmpty(),
                                                        goal = agentState.goal,
                                                        openTabsSummary = tabsSum,
                                                        memorySummary = memSum,
                                                        recentStepsSummary = stepsSum
                                                    )
                                                    toastMsg = "📌 تم تسجيل «$tag» في التقرير الموحّد ✓"
                                                }
                                            ) {
                                                Text(
                                                    tag,
                                                    fontSize = 9.5.sp,
                                                    color = Color(0xFFFDE68A),
                                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                                )
                                            }
                                        }
                                    }
                                    LazyColumn(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        items(chatMessages, key = { it.id }) { m ->
                                            Surface(
                                                color = when (m.role) {
                                                    "user" -> Color(0xFF0F3D3E)
                                                    "system" -> Color(0xFF28203B)
                                                    else -> Color(0xFF14213A)
                                                },
                                                shape = RoundedCornerShape(10.dp),
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Column(Modifier.padding(8.dp)) {
                                                    val tag = m.stepIndex?.let { "خطوة $it · " }.orEmpty()
                                                    Text(tag + m.text, fontSize = 11.2.sp, color = Color.White)
                                                    if (!m.executionLog.isNullOrBlank()) {
                                                        Text(
                                                            m.executionLog,
                                                            fontSize = 10.sp,
                                                            color = if (m.executionLog.contains("✕")) Color(0xFFFBBF24) else Color(0xFF34D399)
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // Sub-tab 1: Browser Secrets & Default Account Identity
                            1 -> {
                                LazyColumn(
                                    modifier = Modifier.fillMaxSize().padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    item {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text("التقاط تلقائي للحسابات والمفاتيح داخل المتصفح", fontSize = 11.sp, color = Color(0xFF5EEAD4))
                                            Switch(
                                                checked = autoCapture,
                                                onCheckedChange = {
                                                    autoCapture = it
                                                    ProSecretsVault.setAutoCaptureEnabled(context, it)
                                                }
                                            )
                                        }
                                    }
                                    item {
                                        Surface(color = Color(0xFF121C32), shape = RoundedCornerShape(10.dp)) {
                                            Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                                Text("إضافة حساب / هوية Gmail افتراضية لإنشاء الحسابات بكل المواقع:", fontSize = 10.8.sp, color = NasaqGold, fontWeight = FontWeight.Bold)
                                                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                                    OutlinedTextField(
                                                        value = newAccTitle,
                                                        onValueChange = { newAccTitle = it },
                                                        label = { Text("الاسم", fontSize = 10.sp) },
                                                        singleLine = true,
                                                        modifier = Modifier.weight(0.9f)
                                                    )
                                                    OutlinedTextField(
                                                        value = newAccEmail,
                                                        onValueChange = { newAccEmail = it },
                                                        label = { Text("Gmail / البريد", fontSize = 10.sp) },
                                                        singleLine = true,
                                                        modifier = Modifier.weight(1.4f)
                                                    )
                                                }
                                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                                    OutlinedTextField(
                                                        value = newAccPass,
                                                        onValueChange = { newAccPass = it },
                                                        label = { Text("كلمة المرور", fontSize = 10.sp) },
                                                        singleLine = true,
                                                        visualTransformation = if (showNewPass) VisualTransformation.None else PasswordVisualTransformation(),
                                                        trailingIcon = {
                                                            IconButton(onClick = { showNewPass = !showNewPass }) {
                                                                Icon(if (showNewPass) Icons.Default.VisibilityOff else Icons.Default.Visibility, null, Modifier.size(16.dp))
                                                            }
                                                        },
                                                        modifier = Modifier.weight(1f)
                                                    )
                                                    Button(
                                                        onClick = {
                                                            if (newAccEmail.isBlank()) return@Button
                                                            val created = ProSecretsVault.upsertSecret(
                                                                context,
                                                                SecretEntry(
                                                                    id = UUID.randomUUID().toString(),
                                                                    title = newAccTitle.ifBlank { newAccEmail.substringBefore('@') },
                                                                    category = SecretEntry.CATEGORY_ACCOUNT,
                                                                    siteOrPackage = "default-identity",
                                                                    email = newAccEmail.trim(),
                                                                    username = newAccEmail.trim().substringBefore('@'),
                                                                    password = newAccPass
                                                                )
                                                            )
                                                            ProBrowserManager.setDefaultIdentityId(context, created.id)
                                                            defaultIdentityId = created.id
                                                            secrets = ProSecretsVault.loadSecrets(context)
                                                            newAccTitle = ""
                                                            newAccEmail = ""
                                                            newAccPass = ""
                                                            toastMsg = "تم حفظ وتعيين الهوية الافتراضية ✓"
                                                        },
                                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                                    ) { Text("حفظ", fontSize = 11.sp) }
                                                }
                                            }
                                        }
                                    }
                                    items(secrets, key = { it.id }) { s ->
                                        val isDefault = s.id == defaultIdentityId
                                        Surface(
                                            color = if (isDefault) Color(0xFF103034) else Color(0xFF111A2E),
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Row(
                                                Modifier.padding(8.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Column(Modifier.weight(1f)) {
                                                    Text(
                                                        (if (isDefault) "★ " else "") + s.title,
                                                        fontSize = 11.5.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = if (isDefault) NasaqGold else Color.White
                                                    )
                                                    Text(
                                                        listOf(s.siteOrPackage, s.email, s.username).filter { it.isNotBlank() }.joinToString(" · "),
                                                        fontSize = 10.sp,
                                                        color = NasaqMuted,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                                if (!isDefault) {
                                                    TextButton(onClick = {
                                                        ProBrowserManager.setDefaultIdentityId(context, s.id)
                                                        defaultIdentityId = s.id
                                                        toastMsg = "تم تعيينها كهوية افتراضية ★"
                                                    }) { Text("تعيين افتراضي", fontSize = 10.sp) }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // Sub-tab 2: Built-in Browser Trace & Performance Inspector
                            2 -> {
                                LazyColumn(
                                    modifier = Modifier.fillMaxSize().padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    item {
                                        Surface(color = Color(0xFF151930), shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                Text(
                                                    "${traceStats.runCount} تشغيل · ${traceStats.totalSteps} خطوة · ${traceStats.totalActions} حركة (${traceStats.failedActions} فشل)",
                                                    fontSize = 11.5.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = if (traceStats.failedActions > 0) Color(0xFFFBBF24) else Color(0xFF5EEAD4)
                                                )
                                                Text(
                                                    "تنبيهات: ${traceStats.anomalyCount} · أخطاء Console: ${traceStats.consoleErrorCount} · متوسط DOM: ${traceStats.avgDomScanMs}ms · متوسط AI: ${traceStats.avgAiLatencyMs}ms",
                                                    fontSize = 10.3.sp,
                                                    color = NasaqMuted
                                                )
                                                if (traceStats.latestSummary.isNotBlank()) {
                                                    Text("آخر جلسة: ${traceStats.latestSummary}", fontSize = 10.2.sp, color = Color(0xFFCBD5E1))
                                                }
                                            }
                                        }
                                    }
                                    item {
                                        Surface(
                                            color = Color(0xFF0A1624),
                                            shape = RoundedCornerShape(10.dp),
                                            border = BorderStroke(1.dp, Color(0xFF1E3A5F)),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Text(
                                                        "فاحص الإنساني (مقارنة بالأداء البشري)",
                                                        fontSize = 11.4.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = Color(0xFF38BDF8)
                                                    )
                                                    Text(
                                                        if (humanityMetrics.hasData) "${humanityMetrics.overallScore}/100" else "—",
                                                        fontSize = 12.5.sp,
                                                        fontWeight = FontWeight.ExtraBold,
                                                        color = when {
                                                            !humanityMetrics.hasData -> NasaqMuted
                                                            humanityMetrics.overallScore >= 80 -> Color(0xFF34D399)
                                                            humanityMetrics.overallScore >= 60 -> Color(0xFFFBBF24)
                                                            else -> Color(0xFFF87171)
                                                        }
                                                    )
                                                }
                                                Text(humanityMetrics.gradeLabel, fontSize = 10.2.sp, color = Color(0xFFCBD5E1))
                                                if (humanityMetrics.hasData) {
                                                    Text(
                                                        "تراجعات: ${humanityMetrics.backtrackCount} · تكرار: ${humanityMetrics.repeatedActionCount} · مهدرة: ${humanityMetrics.wastedActionCount} · ${"%.2f".format(humanityMetrics.batchingRatio)} حركة/خطوة",
                                                        fontSize = 10.sp,
                                                        color = Color(0xFF93C5FD)
                                                    )
                                                }
                                                OutlinedButton(
                                                    onClick = {
                                                        humanityMetrics = ProHumanityInspector.analyze(context)
                                                        copyText("تقرير فاحص الإنساني", ProHumanityInspector.formatCopyableReport(context))
                                                    },
                                                    modifier = Modifier.fillMaxWidth(),
                                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                                ) {
                                                    Icon(Icons.Default.ContentCopy, null, Modifier.size(13.dp))
                                                    Spacer(Modifier.width(4.dp))
                                                    Text("نسخ تقرير فاحص الإنساني", fontSize = 10.6.sp, fontWeight = FontWeight.Bold)
                                                }
                                            }
                                        }
                                    }
                                    item {
                                        val isIgnoringBattery = remember(agentState.status) {
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                                                pm.isIgnoringBatteryOptimizations(context.packageName)
                                            } else true
                                        }
                                        if (!isIgnoringBattery) {
                                            OutlinedButton(
                                                onClick = {
                                                    runCatching {
                                                        context.startActivity(
                                                            Intent(
                                                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                                                Uri.parse("package:${context.packageName}")
                                                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                        )
                                                    }
                                                },
                                                modifier = Modifier.fillMaxWidth(),
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                            ) {
                                                Icon(Icons.Default.BatteryChargingFull, null, Modifier.size(14.dp), tint = Color(0xFFFBBF24))
                                                Spacer(Modifier.width(4.dp))
                                                Text("منع إيقاف المتصفح بالخلفية (استثناء البطارية)", fontSize = 10.3.sp, color = Color(0xFFFBBF24))
                                            }
                                        }
                                    }
                                    item {
                                        val auditText = remember(agentState.status, agentState.currentStep) {
                                            ProUnifiedDiagnostics.formatTaskGapAuditReport(context)
                                        }
                                        Surface(
                                            color = Color(0xFF1A1424),
                                            shape = RoundedCornerShape(10.dp),
                                            border = BorderStroke(1.dp, Color(0xFF5B21B6)),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                Text("مدقق فجوة المهمة (لماذا قصّر الوكيل؟)", fontSize = 11.2.sp, fontWeight = FontWeight.Bold, color = Color(0xFFC4B5FD))
                                                Text(auditText.take(900), fontSize = 9.6.sp, lineHeight = 13.sp, color = Color(0xFFE2E8F0))
                                            }
                                        }
                                    }
                                    item {
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                            Button(
                                                onClick = {
                                                    traceStats = ProBrowserTraceRecorder.getStats(context)
                                                    humanityMetrics = ProHumanityInspector.analyze(context)
                                                    val len = ProUnifiedDiagnostics.copyAllReportsToClipboard(context)
                                                    toastMsg = "تم نسخ كل التقارير الشاملة + تدقيق المهمة ($len حرف) ✓"
                                                },
                                                modifier = Modifier.weight(1.4f),
                                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7C3AED))
                                            ) {
                                                Icon(Icons.Default.ContentCopy, null, Modifier.size(14.dp))
                                                Spacer(Modifier.width(4.dp))
                                                Text("نسخ كل التقارير (شامل + تدقيق)", fontSize = 10.5.sp, fontWeight = FontWeight.Bold)
                                            }
                                            OutlinedButton(
                                                onClick = {
                                                    humanityMetrics = ProHumanityInspector.analyze(context)
                                                    showTracePreview = !showTracePreview
                                                },
                                                modifier = Modifier.weight(0.7f)
                                            ) { Text(if (showTracePreview) "إخفاء" else "عرض", fontSize = 11.sp) }
                                            OutlinedButton(
                                                onClick = {
                                                    ProBrowserTraceRecorder.clearAll(context)
                                                    traceStats = ProBrowserTraceRecorder.getStats(context)
                                                    humanityMetrics = ProHumanityInspector.analyze(context)
                                                    showTracePreview = false
                                                }
                                            ) { Text("مسح", fontSize = 11.sp, color = Color(0xFFF87171)) }
                                        }
                                    }
                                    if (showTracePreview) {
                                        item {
                                            Surface(color = Color(0xFF070B14), shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                                                Text(
                                                    ProBrowserTraceRecorder.formatReport(context, maxRuns = 2).take(3500),
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 9.3.sp,
                                                    color = Color(0xFFCBD5E1),
                                                    modifier = Modifier.padding(8.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Quick Preset & Multi-Account Chips (only when idle & collapsed for clean UI)
                if (!panelExpanded && agentState.status != BrowserAgentRunStatus.RUNNING) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        listOf(
                            "AI Studio" to "https://aistudio.google.com",
                            "GitHub" to "https://github.com",
                            "Render" to "https://dashboard.render.com"
                        ).forEach { (name, url) ->
                            SuggestionChip(
                                onClick = { activeTab?.let { ProBrowserManager.navigate(it.id, url) } },
                                label = { Text(name, fontSize = 10.5.sp) }
                            )
                        }
                        linkedGoogleEmails.take(4).forEach { acc ->
                            SuggestionChip(
                                onClick = { copyText("إيميل Google", acc.email) },
                                label = { Text("✉ ${acc.label.ifBlank { acc.email.substringBefore('@') }}", fontSize = 10.sp) }
                            )
                        }
                    }
                }

                // Command Input Row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedTextField(
                        value = commandInput,
                        onValueChange = { commandInput = it },
                        placeholder = { Text("أعطِ أمراً للذكاء (يعمل حتى لو أغلقت التطبيق)...", fontSize = 11.5.sp) },
                        singleLine = true,
                        textStyle = LocalTextStyle.current.copy(fontSize = 12.sp),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { runCommand(commandInput) }),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            if (agentState.status == BrowserAgentRunStatus.RUNNING) {
                                ProBrowserAgentService.stopTask(context)
                            } else {
                                runCommand(commandInput)
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (agentState.status == BrowserAgentRunStatus.RUNNING) Color(0xFFDC2626) else NasaqTeal
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Text(
                            if (agentState.status == BrowserAgentRunStatus.RUNNING) "إيقاف" else "تنفيذ",
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }
                }
            }
        }
        }
    }
}
