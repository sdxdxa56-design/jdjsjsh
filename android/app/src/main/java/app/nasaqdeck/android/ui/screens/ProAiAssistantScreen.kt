package app.nasaqdeck.android.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.nasaqdeck.android.pro.AccessibilityScreenAgent
import app.nasaqdeck.android.pro.FloatingAiAssistantService
import app.nasaqdeck.android.pro.GeminiApiKeySlot
import app.nasaqdeck.android.pro.ProAiProviderRouter
import app.nasaqdeck.android.pro.ProAiSession
import app.nasaqdeck.android.pro.ProAiStorage
import app.nasaqdeck.android.pro.ProAiTraceRecorder
import app.nasaqdeck.android.pro.ProGeminiClient
import app.nasaqdeck.android.pro.ProHumanityInspector
import app.nasaqdeck.android.pro.ProSecretsVault
import app.nasaqdeck.android.pro.SecretEntry
import app.nasaqdeck.android.pro.TraceStats
import app.nasaqdeck.android.pro.browser.ProBrowserTraceRecorder
import app.nasaqdeck.android.service.LockHelper
import app.nasaqdeck.android.ui.theme.*
import kotlinx.coroutines.launch

@Composable
fun ProAiAssistantScreen(onOpenAiBrowser: () -> Unit = {}) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var activeSubTab by remember { mutableIntStateOf(0) } // 0 = Assistant & Keys, 1 = Secrets Vault

    // Assistant & API Keys state
    var keySlots by remember { mutableStateOf(ProSecretsVault.loadGeminiKeys(context)) }
    var activeKeySlot by remember { mutableStateOf(ProSecretsVault.getActiveGeminiKeySlot(context)) }
    var newKeyInput by remember { mutableStateOf("") }
    var newKeyLabel by remember { mutableStateOf("") }
    var newKeyProvider by remember { mutableStateOf(GeminiApiKeySlot.PROVIDER_GEMINI) }
    var newKeyBaseUrl by remember { mutableStateOf("") }
    var newKeyCustomModel by remember { mutableStateOf("") }
    var showNewKey by remember { mutableStateOf(false) }

    var selectedModel by remember { mutableStateOf(ProAiStorage.getSelectedModel(context)) }
    var includeScreenshot by remember { mutableStateOf(ProAiStorage.isIncludeScreenshot(context)) }

    var testingKey by remember { mutableStateOf(false) }
    var probingAll by remember { mutableStateOf(false) }
    var statusNotice by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    var overlayGranted by remember {
        mutableStateOf(Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context))
    }
    var accessibilityActive by remember {
        mutableStateOf(AccessibilityScreenAgent.isServiceConnected())
    }
    var floatingRunning by remember {
        mutableStateOf(FloatingAiAssistantService.isRunning)
    }

    var sessions by remember { mutableStateOf<List<ProAiSession>>(ProAiStorage.loadSessions(context)) }
    var activeSessionId by remember {
        mutableStateOf(ProAiStorage.getOrCreateActiveSession(context).id)
    }

    // AI Movement & Execution Trace Inspector state
    var traceStats by remember { mutableStateOf(ProAiTraceRecorder.getStats(context)) }
    var humanityMetrics by remember { mutableStateOf(ProHumanityInspector.analyze(context)) }
    var showTracePreview by remember { mutableStateOf(false) }

    // Secrets Vault state
    var autoCaptureSecrets by remember { mutableStateOf(ProSecretsVault.isAutoCaptureEnabled(context)) }
    var secrets by remember { mutableStateOf(ProSecretsVault.loadSecrets(context)) }
    var secretSearch by remember { mutableStateOf("") }
    var selectedCategoryFilter by remember { mutableStateOf("all") }
    var showSecretEditor by remember { mutableStateOf(false) }
    var editingSecretId by remember { mutableStateOf<String?>(null) }
    var sTitle by remember { mutableStateOf("") }
    var sCategory by remember { mutableStateOf(SecretEntry.CATEGORY_ACCOUNT) }
    var sSite by remember { mutableStateOf("") }
    var sUrl by remember { mutableStateOf("") }
    var sEmail by remember { mutableStateOf("") }
    var sUsername by remember { mutableStateOf("") }
    var sPassword by remember { mutableStateOf("") }
    var sToken by remember { mutableStateOf("") }
    var sNotes by remember { mutableStateOf("") }
    var revealedSecretIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    fun refreshStates() {
        overlayGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
        accessibilityActive = AccessibilityScreenAgent.isServiceConnected()
        floatingRunning = FloatingAiAssistantService.isRunning
        keySlots = ProSecretsVault.loadGeminiKeys(context)
        activeKeySlot = ProSecretsVault.getActiveGeminiKeySlot(context)
        sessions = ProAiStorage.loadSessions(context)
        activeSessionId = ProAiStorage.getOrCreateActiveSession(context).id
        selectedModel = ProAiStorage.getSelectedModel(context)
        autoCaptureSecrets = ProSecretsVault.isAutoCaptureEnabled(context)
        secrets = ProSecretsVault.loadSecrets(context)
        traceStats = ProAiTraceRecorder.getStats(context)
        humanityMetrics = ProHumanityInspector.analyze(context)
    }

    fun copyToClipboard(label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        statusNotice = true to "تم نسخ ($label) إلى الحافظة ✓"
    }

    fun openSecretForm(entry: SecretEntry? = null) {
        if (entry == null) {
            editingSecretId = null
            sTitle = ""
            sCategory = SecretEntry.CATEGORY_ACCOUNT
            sSite = ""
            sUrl = ""
            sEmail = ""
            sUsername = ""
            sPassword = ""
            sToken = ""
            sNotes = ""
        } else {
            editingSecretId = entry.id
            sTitle = entry.title
            sCategory = entry.category
            sSite = entry.siteOrPackage
            sUrl = entry.url
            sEmail = entry.email
            sUsername = entry.username
            sPassword = entry.password
            sToken = entry.apiTokenOrKey
            sNotes = entry.notes
        }
        showSecretEditor = true
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshStates()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun startFloatingOrb(expandImmediately: Boolean = false) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return
        }
        val svc = Intent(context, FloatingAiAssistantService::class.java)
            .putExtra(FloatingAiAssistantService.EXTRA_START_EXPANDED, expandImmediately)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(svc)
        } else {
            context.startService(svc)
        }
        floatingRunning = true
        statusNotice = true to if (accessibilityActive) {
            "تم تشغيل الدائرة العائمة ✦ تعمل الآن فوق جميع المواقع والمتصفحات والتطبيقات."
        } else {
            "تم تشغيل الدائرة العائمة، فعّل «إمكانية الوصول» لتقرأ جميع المواقع وتتحرك وتملأ الحقول تلقائياً."
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Clean Top Sub-Tab Switcher inside Pro
        TabRow(
            selectedTabIndex = activeSubTab,
            containerColor = NasaqSurface,
            contentColor = NasaqTeal
        ) {
            Tab(
                selected = activeSubTab == 0,
                onClick = { activeSubTab = 0 },
                text = { Text("المساعد العائم والمفاتيح", fontSize = 12.sp, fontWeight = FontWeight.Bold) },
                icon = { Icon(Icons.Default.AutoAwesome, null, Modifier.size(16.dp)) }
            )
            Tab(
                selected = activeSubTab == 1,
                onClick = {
                    activeSubTab = 1
                    refreshStates()
                },
                text = { Text("خزنة الأسرار (${secrets.size})", fontSize = 12.sp, fontWeight = FontWeight.Bold) },
                icon = { Icon(Icons.Default.Lock, null, Modifier.size(16.dp)) }
            )
        }

        if (activeSubTab == 0) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    Spacer(Modifier.height(4.dp))
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF0E2936)),
                        shape = RoundedCornerShape(18.dp)
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.AutoAwesome, null, tint = NasaqGold)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "المساعد الذكي العائم — نَسَق دِك Pro",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 15.sp,
                                    color = Color.White
                                )
                            }
                            Text(
                                "يعمل فوق جميع المواقع والمتصفحات والتطبيقات بدون تقييد بموقع معين: يقرأ الشاشة وينفّذ خطواتك مباشرة بدون زر إذن أو تأكيد عبر كل الصفحات والمواقع، ويسحب بياناته من خزنة الأسرار، ويخاطب AI Studio وأي نموذج ذكاء آخر.",
                                fontSize = 12.sp,
                                color = Color(0xFFCBD5E1),
                                lineHeight = 18.sp
                            )
                        }
                    }
                }

                // Built-in Autonomous Multi-Tab AI Browser (runs in background!)
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF0D233D)),
                        shape = RoundedCornerShape(18.dp)
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Language, null, tint = Color(0xFF38BDF8))
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "المتصفح الذكي المتكامل (يعمل حتى عند إغلاق التطبيق)",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp,
                                    color = Color.White
                                )
                            }
                            Text(
                                "متصفح متعدد التبويبات مثل Chrome يتحكم فيه Gemini مباشرة (AI Studio، GitHub، Render وأي موقع) مع ربط الأسرار والهوية الافتراضية وإشعار فوري فور الانتهاء أو عند طلب تحقق بشري، ومراقب أداء قابل للنسخ.",
                                fontSize = 11.5.sp,
                                color = Color(0xFFCBD5E1),
                                lineHeight = 17.sp
                            )
                            Button(
                                onClick = onOpenAiBrowser,
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7))
                            ) {
                                Icon(Icons.Default.OpenInBrowser, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("فتح المتصفح الذكي المتكامل", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                // Universal Floating Launcher (NO site restriction)
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                        shape = RoundedCornerShape(18.dp)
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("تشغيل الدائرة العائمة الشاملة", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                Text(
                                    if (floatingRunning) "نشطة الآن ✦" else "متوقفة",
                                    color = if (floatingRunning) Color(0xFF34D399) else NasaqMuted,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }

                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { startFloatingOrb(expandImmediately = false) },
                                    modifier = Modifier.weight(1f),
                                    colors = ButtonDefaults.buttonColors(containerColor = NasaqTeal)
                                ) {
                                    Icon(Icons.Default.PlayArrow, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (floatingRunning) "إعادة إظهار الدائرة" else "تشغيل الدائرة العائمة", fontWeight = FontWeight.Bold)
                                }

                                if (floatingRunning) {
                                    OutlinedButton(
                                        onClick = {
                                            context.stopService(Intent(context, FloatingAiAssistantService::class.java))
                                            floatingRunning = false
                                            statusNotice = true to "تم إيقاف الدائرة العائمة."
                                        }
                                    ) {
                                        Icon(Icons.Default.Stop, null, Modifier.size(16.dp), tint = Color(0xFFF87171))
                                        Spacer(Modifier.width(4.dp))
                                        Text("إيقاف", color = Color(0xFFF87171))
                                    }
                                }
                            }
                        }
                    }
                }

                // Permissions Checklist
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                        shape = RoundedCornerShape(18.dp)
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("صلاحيات العمل الشامل فوق المواقع والتطبيقات", fontWeight = FontWeight.Bold, fontSize = 14.sp)

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                    Icon(
                                        if (overlayGranted) Icons.Default.CheckCircle else Icons.Default.Layers,
                                        null,
                                        tint = if (overlayGranted) Color(0xFF34D399) else NasaqGold,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Column {
                                        Text("1. الظهور فوق التطبيقات", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            if (overlayGranted) "مفعّلة ✓" else "مطلوبة لإظهار الدائرة فوق كل التطبيقات",
                                            fontSize = 11.sp,
                                            color = NasaqMuted
                                        )
                                    }
                                }
                                if (!overlayGranted) {
                                    Button(
                                        onClick = {
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                                context.startActivity(
                                                    Intent(
                                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                                        Uri.parse("package:${context.packageName}")
                                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                )
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                    ) { Text("تفعيل", fontSize = 12.sp) }
                                }
                            }

                            HorizontalDivider(color = Color(0xFF1E293B))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                    Icon(
                                        if (accessibilityActive) Icons.Default.CheckCircle else Icons.Default.AccessibilityNew,
                                        null,
                                        tint = if (accessibilityActive) Color(0xFF34D399) else Color(0xFFFBBF24),
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Column {
                                        Text("2. خدمة إمكانية الوصول (Accessibility)", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            if (accessibilityActive) "مفعّلة ✓ (قراءة الصفحات + الضغط والتمرير + التقاط الأسرار)" else "مطلوبة لقراءة المواقع والتحكم بها وحفظ الأسرار",
                                            fontSize = 11.sp,
                                            color = if (accessibilityActive) Color(0xFF34D399) else Color(0xFFFBBF24)
                                        )
                                    }
                                }
                                if (!accessibilityActive) {
                                    Button(
                                        onClick = { LockHelper.openAccessibilitySettings(context) },
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                    ) { Text("تفعيل", fontSize = 12.sp) }
                                }
                            }
                        }
                    }
                }

                // Multi-Provider & Multi-Key AI Pool Card
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                        shape = RoundedCornerShape(18.dp)
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Key, null, tint = NasaqTeal)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "مفاتيح الذكاء الاصطناعي ومراقب الحصص لكل نموذج",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.5.sp
                                )
                            }

                            Text(
                                "يدعم Gemini و ChatGPT (OpenAI) و DeepSeek و Groq و OpenRouter وأي API متوافق، ويعرض حالة حصة كل نموذج على حدة مع التبديل التلقائي السريع.",
                                fontSize = 11.sp,
                                color = NasaqMuted,
                                lineHeight = 15.sp
                            )

                            if (keySlots.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    keySlots.forEach { slot ->
                                        val isAct = slot.id == activeKeySlot?.id
                                        val pName = GeminiApiKeySlot.providerDisplayName(slot.provider)
                                        Card(
                                            colors = CardDefaults.cardColors(
                                                containerColor = if (isAct) Color(0xFF102B30) else Color(0xFF0E1728)
                                            ),
                                            shape = RoundedCornerShape(12.dp)
                                        ) {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                                verticalArrangement = Arrangement.spacedBy(5.dp)
                                            ) {
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    Column(Modifier.weight(1f)) {
                                                        Text(
                                                            text = "[$pName] ${slot.label}" +
                                                                if (isAct) " (نشط ✓)" else if (slot.exhausted) " (منتهي ⚠)" else "",
                                                            fontWeight = FontWeight.Bold,
                                                            fontSize = 12.sp,
                                                            color = when {
                                                                slot.exhausted -> Color(0xFFFCA5A5)
                                                                isAct -> Color(0xFF5EEAD4)
                                                                else -> Color.White
                                                            }
                                                        )
                                                        Text(
                                                            text = slot.apiKey.take(8) + "••••••" + slot.apiKey.takeLast(4),
                                                            fontSize = 10.5.sp,
                                                            fontFamily = FontFamily.Monospace,
                                                            color = NasaqMuted
                                                        )
                                                    }
                                                    if (!isAct || slot.exhausted) {
                                                        TextButton(
                                                            onClick = {
                                                                ProSecretsVault.selectGeminiKey(context, slot.id)
                                                                refreshStates()
                                                                statusNotice = true to "تم تفعيل ${slot.label} ✓"
                                                            },
                                                            contentPadding = PaddingValues(horizontal = 6.dp)
                                                        ) { Text("تفعيل", fontSize = 11.sp) }
                                                    }
                                                    if (slot.modelQuotas.isNotEmpty()) {
                                                        IconButton(
                                                            onClick = {
                                                                ProSecretsVault.resetKeyQuotas(context, slot.id)
                                                                refreshStates()
                                                            },
                                                            modifier = Modifier.size(28.dp)
                                                        ) {
                                                            Icon(Icons.Default.Refresh, contentDescription = "تصفير حصص المفتاح", tint = Color(0xFF38BDF8), modifier = Modifier.size(15.dp))
                                                        }
                                                    }
                                                    IconButton(
                                                        onClick = {
                                                            ProSecretsVault.deleteGeminiKey(context, slot.id)
                                                            refreshStates()
                                                        },
                                                        modifier = Modifier.size(28.dp)
                                                    ) {
                                                        Icon(Icons.Default.Delete, null, tint = Color(0xFFF87171), modifier = Modifier.size(15.dp))
                                                    }
                                                }

                                                // Per-model quota badges
                                                val displayModels = (GeminiApiKeySlot.defaultModelsForProvider(slot.provider) +
                                                    listOfNotNull(slot.customModel.takeIf { it.isNotBlank() }) +
                                                    slot.modelQuotas.keys).distinct()
                                                if (displayModels.isNotEmpty()) {
                                                    Row(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .horizontalScroll(rememberScrollState()),
                                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                                    ) {
                                                        displayModels.forEach { mod ->
                                                            val q = slot.modelQuotas[mod]
                                                            val rem = q?.resetAtMs?.takeIf { it > System.currentTimeMillis() }
                                                                ?.let { " ~${ProSecretsVault.formatRemainingTime(it)}" }.orEmpty()
                                                            val (badge, bgColor, fgColor) = when (q?.status) {
                                                                "OK" -> Triple("🟢 $mod", Color(0xFF0A2E26), Color(0xFF6EE7B7))
                                                                "EXHAUSTED" -> Triple("🟠 $mod$rem", Color(0xFF33200B), Color(0xFFFCD34D))
                                                                "ZERO_LIMIT" -> Triple("⚪ $mod (0)", Color(0xFF1E293B), Color(0xFF94A3B8))
                                                                "OVERLOADED" -> Triple("⏳ $mod (503)", Color(0xFF2B1F3A), Color(0xFFD8B4FE))
                                                                "INVALID_KEY" -> Triple("🔴 مفتاح مرفوض", Color(0xFF361418), Color(0xFFFCA5A5))
                                                                else -> Triple("• $mod", Color(0xFF162033), Color(0xFFCBD5E1))
                                                            }
                                                            Surface(color = bgColor, shape = RoundedCornerShape(8.dp)) {
                                                                Text(
                                                                    text = badge,
                                                                    color = fgColor,
                                                                    fontSize = 9.5.sp,
                                                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                                                )
                                                            }
                                                        }
                                                    }
                                                }

                                                if (!slot.lastError.isNullOrBlank()) {
                                                    Text(
                                                        text = slot.lastError,
                                                        fontSize = 9.8.sp,
                                                        color = Color(0xFFFBBF24),
                                                        lineHeight = 13.sp
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }

                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                    OutlinedButton(
                                        enabled = !probingAll,
                                        onClick = {
                                            probingAll = true
                                            statusNotice = null
                                            scope.launch {
                                                val report = ProAiProviderRouter.probeAllKeysAndModels(context)
                                                probingAll = false
                                                refreshStates()
                                                statusNotice = true to "نتيجة فحص جميع المفاتيح والنماذج:\n$report"
                                            }
                                        },
                                        modifier = Modifier.weight(1.3f),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                                    ) {
                                        Text(if (probingAll) "جاري فحص كل النماذج..." else "فحص كل المفاتيح والنماذج", fontSize = 11.sp)
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            ProSecretsVault.resetAllQuotas(context)
                                            refreshStates()
                                            statusNotice = true to "تم تصفير حالة الحصص لجميع المفاتيح والنماذج ✓"
                                        },
                                        modifier = Modifier.weight(0.7f),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                                    ) {
                                        Text("تصفير الحصص", fontSize = 10.5.sp, color = Color(0xFF38BDF8))
                                    }
                                }
                            }

                            HorizontalDivider(color = Color(0xFF1E293B))

                            Text("اختر المزوّد لإضافة مفتاح جديد:", fontSize = 11.5.sp, color = NasaqMuted)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                listOf(
                                    GeminiApiKeySlot.PROVIDER_GEMINI to "Gemini",
                                    GeminiApiKeySlot.PROVIDER_OPENAI to "ChatGPT",
                                    GeminiApiKeySlot.PROVIDER_DEEPSEEK to "DeepSeek",
                                    GeminiApiKeySlot.PROVIDER_GROQ to "Groq",
                                    GeminiApiKeySlot.PROVIDER_OPENROUTER to "OpenRouter",
                                    GeminiApiKeySlot.PROVIDER_CUSTOM to "مخصص"
                                ).forEach { (pid, pLabel) ->
                                    FilterChip(
                                        selected = newKeyProvider == pid,
                                        onClick = { newKeyProvider = pid },
                                        label = { Text(pLabel, fontSize = 11.sp) }
                                    )
                                }
                            }

                            if (newKeyProvider == GeminiApiKeySlot.PROVIDER_CUSTOM) {
                                OutlinedTextField(
                                    value = newKeyBaseUrl,
                                    onValueChange = { newKeyBaseUrl = it },
                                    label = { Text("Base URL (مثال: https://api.x.ai/v1)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedTextField(
                                    value = newKeyCustomModel,
                                    onValueChange = { newKeyCustomModel = it },
                                    label = { Text("اسم النموذج (مثال: grok-2-latest)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }

                            OutlinedTextField(
                                value = newKeyLabel,
                                onValueChange = { newKeyLabel = it },
                                label = { Text("اسم المفتاح (اختياري، مثلاً: ديب سيك الرئيسي)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )

                            OutlinedTextField(
                                value = newKeyInput,
                                onValueChange = { raw ->
                                    newKeyInput = raw
                                    val t = raw.trim()
                                    if (t.length >= 6 && newKeyProvider != GeminiApiKeySlot.PROVIDER_CUSTOM) {
                                        val auto = GeminiApiKeySlot.detectProviderFromKey(t)
                                        if (auto != GeminiApiKeySlot.PROVIDER_OPENAI || t.startsWith("sk-proj-")) {
                                            newKeyProvider = auto
                                        }
                                    }
                                },
                                label = { Text("ألصق مفتاح API (${GeminiApiKeySlot.providerDisplayName(newKeyProvider)})") },
                                placeholder = {
                                    Text(
                                        when (newKeyProvider) {
                                            GeminiApiKeySlot.PROVIDER_OPENAI -> "sk-proj-... أو sk-..."
                                            GeminiApiKeySlot.PROVIDER_DEEPSEEK -> "sk-..."
                                            GeminiApiKeySlot.PROVIDER_GROQ -> "gsk_..."
                                            GeminiApiKeySlot.PROVIDER_OPENROUTER -> "sk-or-v1-..."
                                            GeminiApiKeySlot.PROVIDER_CUSTOM -> "API Key"
                                            else -> "AIzaSy... أو AQ...."
                                        }
                                    )
                                },
                                singleLine = true,
                                visualTransformation = if (showNewKey) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    IconButton(onClick = { showNewKey = !showNewKey }) {
                                        Icon(
                                            if (showNewKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                            contentDescription = "إظهار/إخفاء"
                                        )
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            )

                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    enabled = !testingKey,
                                    onClick = {
                                        val keyToTest = newKeyInput.trim().ifBlank { activeKeySlot?.apiKey.orEmpty() }
                                        if (newKeyInput.isNotBlank()) {
                                            ProSecretsVault.addOrActivateGeminiKey(
                                                context = context,
                                                rawKey = newKeyInput.trim(),
                                                customLabel = newKeyLabel.trim(),
                                                provider = newKeyProvider,
                                                baseUrl = newKeyBaseUrl.trim(),
                                                customModel = newKeyCustomModel.trim()
                                            )
                                            newKeyInput = ""
                                            newKeyLabel = ""
                                            newKeyBaseUrl = ""
                                            newKeyCustomModel = ""
                                            refreshStates()
                                        }
                                        testingKey = true
                                        statusNotice = null
                                        scope.launch {
                                            val (ok, msg) = ProGeminiClient.verifyApiKey(context, keyToTest, selectedModel)
                                            testingKey = false
                                            refreshStates()
                                            statusNotice = ok to msg
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(if (testingKey) "جاري الفحص..." else "حفظ وتفعيل وفحص", fontWeight = FontWeight.Bold)
                                }

                                OutlinedButton(
                                    onClick = {
                                        val targetUrl = when (newKeyProvider) {
                                            GeminiApiKeySlot.PROVIDER_OPENAI -> "https://platform.openai.com/api-keys"
                                            GeminiApiKeySlot.PROVIDER_DEEPSEEK -> "https://platform.deepseek.com/api_keys"
                                            GeminiApiKeySlot.PROVIDER_GROQ -> "https://console.groq.com/keys"
                                            GeminiApiKeySlot.PROVIDER_OPENROUTER -> "https://openrouter.ai/keys"
                                            else -> "https://aistudio.google.com/apikey"
                                        }
                                        AccessibilityScreenAgent.openUrlInBrowser(context, targetUrl)
                                    }
                                ) {
                                    Text("جلب مفتاح", fontSize = 12.sp)
                                }
                            }

                            Text("النموذج المفضّل لـ Gemini (عند استخدام مفتاح Gemini):", fontSize = 12.sp, color = NasaqMuted)
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                ProAiStorage.AVAILABLE_MODELS.forEach { (modelId, label) ->
                                    val isSelected = selectedModel == modelId
                                    FilterChip(
                                        selected = isSelected,
                                        onClick = {
                                            selectedModel = modelId
                                            ProAiStorage.saveSelectedModel(context, modelId)
                                        },
                                        label = { Text(label, fontSize = 11.sp) },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }

                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("إرسال لقطة حية للشاشة مع العناصر", fontSize = 12.sp)
                                    Switch(
                                        checked = includeScreenshot,
                                        onCheckedChange = {
                                            includeScreenshot = it
                                            ProAiStorage.setIncludeScreenshot(context, it)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                statusNotice?.let { (ok, text) ->
                    item {
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = if (ok) Color(0xFF0A2E2B) else Color(0xFF2D1216)
                            ),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text(
                                text = text,
                                color = if (ok) Color(0xFF5EEAD4) else Color(0xFFFCA5A5),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }
                }

                // Live AI Movement & Execution Trace Inspector Card (Copyable Report)
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF151930)),
                        shape = RoundedCornerShape(18.dp)
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                    Icon(Icons.Default.Analytics, null, tint = Color(0xFFA78BFA), modifier = Modifier.size(19.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        "مراقب وفاحص تحركات النموذج (تقرير للنسخ)",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.5.sp,
                                        color = Color.White
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        traceStats = ProAiTraceRecorder.getStats(context)
                                        humanityMetrics = ProHumanityInspector.analyze(context)
                                    },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = "تحديث", tint = Color(0xFFA78BFA), modifier = Modifier.size(16.dp))
                                }
                            }

                            Text(
                                "يسجّل تلقائياً كيف تحرّك المساعد، كيف قرأ الحقول والـ nearLabel، كيف كتب وتحقّق من القيمة، وهل تغيّرت الشاشة (مع إخفاء جميع كلمات السر والمفاتيح).",
                                fontSize = 11.2.sp,
                                color = Color(0xFFCBD5E1),
                                lineHeight = 16.sp
                            )

                            Surface(
                                color = Color(0xFF0B1020),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(
                                        "${traceStats.runCount} تشغيل · ${traceStats.totalActions} حركة · ${traceStats.failedActions} فشل · ${traceStats.anomalyCount} تنبيه",
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (traceStats.failedActions > 0 || traceStats.anomalyCount > 0) Color(0xFFFBBF24) else Color(0xFF5EEAD4)
                                    )
                                    if (traceStats.latestSummary.isNotBlank()) {
                                        Text(
                                            "آخر جلسة: ${traceStats.latestSummary}",
                                            fontSize = 10.8.sp,
                                            color = NasaqMuted
                                        )
                                    }
                                }
                            }

                            Surface(
                                color = Color(0xFF0A1624),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, Color(0xFF1E3A5F)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            "فاحص الإنساني (مقارنة بالأداء البشري)",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color(0xFF38BDF8)
                                        )
                                        Text(
                                            if (humanityMetrics.hasData) "${humanityMetrics.overallScore}/100" else "—",
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.ExtraBold,
                                            color = when {
                                                !humanityMetrics.hasData -> NasaqMuted
                                                humanityMetrics.overallScore >= 80 -> Color(0xFF34D399)
                                                humanityMetrics.overallScore >= 60 -> Color(0xFFFBBF24)
                                                else -> Color(0xFFF87171)
                                            }
                                        )
                                    }
                                    Text(
                                        humanityMetrics.gradeLabel,
                                        fontSize = 10.8.sp,
                                        color = Color(0xFFCBD5E1)
                                    )
                                    if (humanityMetrics.hasData) {
                                        Text(
                                            "السرعة ${humanityMetrics.subScores.speed} · المباشرة ${humanityMetrics.subScores.directness} · الدقة ${humanityMetrics.subScores.accuracy} · التجميع ${humanityMetrics.subScores.batching} · التمرير ${humanityMetrics.subScores.scrollEfficiency}",
                                            fontSize = 10.2.sp,
                                            color = NasaqMuted
                                        )
                                        Text(
                                            "تراجعات: ${humanityMetrics.backtrackCount} · تكرار: ${humanityMetrics.repeatedActionCount} · مهدرة: ${humanityMetrics.wastedActionCount} · ${"%.2f".format(humanityMetrics.batchingRatio)} حركة/خطوة · ${"%.1f".format(humanityMetrics.speedRatio)}x من زمن الإنسان",
                                            fontSize = 10.2.sp,
                                            color = Color(0xFF93C5FD)
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            humanityMetrics = ProHumanityInspector.analyze(context)
                                            copyToClipboard(
                                                "تقرير فاحص الإنساني",
                                                ProHumanityInspector.formatCopyableReport(context)
                                            )
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                    ) {
                                        Icon(Icons.Default.ContentCopy, null, Modifier.size(14.dp))
                                        Spacer(Modifier.width(5.dp))
                                        Text("نسخ تقرير فاحص الإنساني", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }

                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                Button(
                                    onClick = {
                                        traceStats = ProAiTraceRecorder.getStats(context)
                                        humanityMetrics = ProHumanityInspector.analyze(context)
                                        val unified = buildString {
                                            appendLine(ProHumanityInspector.formatCopyableReport(context))
                                            appendLine()
                                            appendLine(ProSecretsVault.formatQuotaMatrixReport(context))
                                            appendLine()
                                            appendLine(ProBrowserTraceRecorder.formatReport(context, maxRuns = 3))
                                            appendLine()
                                            appendLine(ProAiTraceRecorder.formatReport(context, maxRuns = 3))
                                        }
                                        copyToClipboard(
                                            "الفحص الشامل (الإنساني + الحصص + المتصفح + المساعد)",
                                            unified
                                        )
                                    },
                                    modifier = Modifier.weight(1.5f),
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7C3AED))
                                ) {
                                    Icon(Icons.Default.ContentCopy, null, Modifier.size(15.dp))
                                    Spacer(Modifier.width(5.dp))
                                    Text("نسخ الفحص الشامل (الكل + الحصص)", fontSize = 10.8.sp, fontWeight = FontWeight.Bold)
                                }
                                OutlinedButton(
                                    onClick = {
                                        traceStats = ProAiTraceRecorder.getStats(context)
                                        humanityMetrics = ProHumanityInspector.analyze(context)
                                        showTracePreview = !showTracePreview
                                    },
                                    modifier = Modifier.weight(0.65f),
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                                ) {
                                    Text(if (showTracePreview) "إخفاء" else "عرض", fontSize = 11.sp)
                                }
                                OutlinedButton(
                                    onClick = {
                                        ProAiTraceRecorder.clearAll(context)
                                        traceStats = ProAiTraceRecorder.getStats(context)
                                        humanityMetrics = ProHumanityInspector.analyze(context)
                                        showTracePreview = false
                                        statusNotice = true to "تم مسح سجل تحركات النموذج ✓"
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                                ) {
                                    Text("مسح", fontSize = 11.sp, color = Color(0xFFF87171))
                                }
                            }

                            if (showTracePreview) {
                                Surface(
                                    color = Color(0xFF070B14),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = ProAiTraceRecorder.formatReport(context, maxRuns = 2).take(3500),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 9.5.sp,
                                        lineHeight = 13.sp,
                                        color = Color(0xFFCBD5E1),
                                        modifier = Modifier.padding(10.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // Saved Persistent Conversations Section
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("المحادثات المحفوظة (${sessions.size})", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        TextButton(
                            onClick = {
                                val s = ProAiStorage.createNewSession(context)
                                activeSessionId = s.id
                                sessions = ProAiStorage.loadSessions(context)
                            }
                        ) {
                            Icon(Icons.Default.Add, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("محادثة جديدة")
                        }
                    }
                }

                items(sessions, key = { it.id }) { session ->
                    val isActive = session.id == activeSessionId
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = if (isActive) Color(0xFF14273D) else NasaqSurface
                        ),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = if (isActive) "✦ ${session.title} (نشطة)" else session.title,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = if (isActive) NasaqGold else Color.White
                                )
                                val info = buildString {
                                    append("${session.messages.size} رسالة")
                                    if (session.workingMemory.isNotEmpty()) {
                                        append(" · ${session.workingMemory.size} ذاكرة")
                                    }
                                    if (session.lastPackage.isNotBlank()) {
                                        append(" · ")
                                        append(session.lastPackage.substringAfterLast('.'))
                                    }
                                }
                                Text(info, fontSize = 11.sp, color = NasaqMuted)
                            }
                            IconButton(
                                onClick = {
                                    val fullText = session.messages.joinToString("\n\n") { m ->
                                        val w = if (m.role == "user") "أنت" else "المساعد"
                                        "$w: ${m.text}"
                                    }
                                    copyToClipboard("المحادثة", fullText)
                                }
                            ) {
                                Icon(Icons.Default.ContentCopy, contentDescription = "نسخ", tint = Color(0xFF38BDF8), modifier = Modifier.size(17.dp))
                            }
                            TextButton(
                                onClick = {
                                    ProAiStorage.setActiveSessionId(context, session.id)
                                    activeSessionId = session.id
                                    startFloatingOrb(expandImmediately = true)
                                }
                            ) { Text("فتح", fontSize = 12.sp) }
                            IconButton(
                                onClick = {
                                    ProAiStorage.deleteSession(context, session.id)
                                    refreshStates()
                                }
                            ) {
                                Icon(Icons.Default.Delete, contentDescription = "حذف", tint = Color(0xFFF87171), modifier = Modifier.size(17.dp))
                            }
                        }
                    }
                }

                item { Spacer(Modifier.height(24.dp)) }
            }
        } else {
            // ---------- SUB-TAB 1: SECRETS VAULT & PASSWORD MANAGER ----------
            val filteredSecrets = remember(secrets, secretSearch, selectedCategoryFilter) {
                secrets.filter { s ->
                    val catOk = selectedCategoryFilter == "all" || s.category == selectedCategoryFilter
                    val q = secretSearch.trim().lowercase()
                    val qOk = q.isBlank() ||
                        s.title.lowercase().contains(q) ||
                        s.siteOrPackage.lowercase().contains(q) ||
                        s.email.lowercase().contains(q) ||
                        s.username.lowercase().contains(q) ||
                        s.notes.lowercase().contains(q)
                    catOk && qOk
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                item {
                    Spacer(Modifier.height(4.dp))
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF102438)),
                        shape = RoundedCornerShape(18.dp)
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.VerifiedUser, null, tint = NasaqGold)
                                Spacer(Modifier.width(8.dp))
                                Text("خزنة الأسرار والحسابات (مشفّرة ومربوطة بالذكاء)", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = Color.White)
                            }
                            Text(
                                "تحفظ تلقائياً عمليات تسجيل الدخول، إنشاء الحسابات، البريد، كلمات السر، ومفاتيح API في جميع المواقع والتطبيقات، كما تتيح الإضافة اليدوية ويسحب منها المساعد الذكي تلقائياً عند الحاجة.",
                                fontSize = 11.5.sp,
                                color = Color(0xFFCBD5E1),
                                lineHeight = 17.sp
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("الالتقاط التلقائي للأسرار (يتطلب إمكانية الوصول)", fontSize = 12.sp, color = Color(0xFF5EEAD4))
                                Switch(
                                    checked = autoCaptureSecrets,
                                    onCheckedChange = {
                                        autoCaptureSecrets = it
                                        ProSecretsVault.setAutoCaptureEnabled(context, it)
                                    }
                                )
                            }

                            Button(
                                onClick = { openSecretForm(null) },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = NasaqTeal)
                            ) {
                                Icon(Icons.Default.Add, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("إضافة سر / حساب / اشتراك يدوياً", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                statusNotice?.let { (ok, text) ->
                    item {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = if (ok) Color(0xFF0A2E2B) else Color(0xFF2D1216)),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(text, color = if (ok) Color(0xFF5EEAD4) else Color(0xFFFCA5A5), fontSize = 11.5.sp, modifier = Modifier.padding(10.dp))
                        }
                    }
                }

                if (showSecretEditor) {
                    item {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                            shape = RoundedCornerShape(18.dp)
                        ) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    if (editingSecretId == null) "إضافة سر جديد إلى الخزنة" else "تعديل بيانات السر",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp,
                                    color = NasaqGold
                                )

                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                    listOf(
                                        SecretEntry.CATEGORY_ACCOUNT to "حساب",
                                        SecretEntry.CATEGORY_API_KEY to "مفتاح API",
                                        SecretEntry.CATEGORY_SUBSCRIPTION to "اشتراك",
                                        SecretEntry.CATEGORY_OTHER to "أخرى"
                                    ).forEach { (cat, lbl) ->
                                        FilterChip(
                                            selected = sCategory == cat,
                                            onClick = { sCategory = cat },
                                            label = { Text(lbl, fontSize = 11.sp) }
                                        )
                                    }
                                }

                                OutlinedTextField(
                                    value = sTitle,
                                    onValueChange = { sTitle = it },
                                    label = { Text("اسم الحساب أو الخدمة (مثلاً: GitHub / Render)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedTextField(
                                    value = sSite,
                                    onValueChange = { sSite = it },
                                    label = { Text("الموقع أو التطبيق (مثل github.com)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedTextField(
                                    value = sUrl,
                                    onValueChange = { sUrl = it },
                                    label = { Text("الرابط المباشر (اختياري)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedTextField(
                                    value = sEmail,
                                    onValueChange = { sEmail = it },
                                    label = { Text("البريد الإلكتروني") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedTextField(
                                    value = sUsername,
                                    onValueChange = { sUsername = it },
                                    label = { Text("اسم المستخدم (Username)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedTextField(
                                    value = sPassword,
                                    onValueChange = { sPassword = it },
                                    label = { Text("كلمة السر") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedTextField(
                                    value = sToken,
                                    onValueChange = { sToken = it },
                                    label = { Text("مفتاح API / توكن / رمز اشتراك") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedTextField(
                                    value = sNotes,
                                    onValueChange = { sNotes = it },
                                    label = { Text("ملاحظات (خطة الاشتراك، صلاحيات، إلخ)") },
                                    minLines = 2,
                                    modifier = Modifier.fillMaxWidth()
                                )

                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = {
                                            ProSecretsVault.upsertSecret(
                                                context,
                                                SecretEntry(
                                                    id = editingSecretId ?: java.util.UUID.randomUUID().toString(),
                                                    title = sTitle.ifBlank { sSite.ifBlank { "سر محفوظ" } },
                                                    category = sCategory,
                                                    siteOrPackage = sSite,
                                                    url = sUrl,
                                                    email = sEmail,
                                                    username = sUsername,
                                                    password = sPassword,
                                                    apiTokenOrKey = sToken,
                                                    notes = sNotes,
                                                    autoCaptured = false
                                                )
                                            )
                                            showSecretEditor = false
                                            refreshStates()
                                            statusNotice = true to "تم حفظ السر في الخزنة المشفرة وربطه بالذكاء ✓"
                                        },
                                        modifier = Modifier.weight(1f),
                                        colors = ButtonDefaults.buttonColors(containerColor = NasaqTeal)
                                    ) { Text("حفظ بالخزنة", fontWeight = FontWeight.Bold) }

                                    OutlinedButton(onClick = { showSecretEditor = false }) {
                                        Text("إلغاء")
                                    }
                                }
                            }
                        }
                    }
                }

                // Search & Filter Bar
                item {
                    OutlinedTextField(
                        value = secretSearch,
                        onValueChange = { secretSearch = it },
                        label = { Text("ابحث في الأسرار (موقع، بريد، توكن، اشتراك)...") },
                        leadingIcon = { Icon(Icons.Default.Search, null) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(Modifier.height(6.dp))

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            "all" to "الكل",
                            SecretEntry.CATEGORY_ACCOUNT to "حسابات",
                            SecretEntry.CATEGORY_API_KEY to "مفاتيح",
                            SecretEntry.CATEGORY_SUBSCRIPTION to "اشتراكات"
                        ).forEach { (cat, lbl) ->
                            FilterChip(
                                selected = selectedCategoryFilter == cat,
                                onClick = { selectedCategoryFilter = cat },
                                label = { Text(lbl, fontSize = 11.sp) }
                            )
                        }
                    }
                }

                if (filteredSecrets.isEmpty()) {
                    item {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text(
                                "لا توجد أسرار مطابقة حالياً. يمكنك الإضافة يدوياً بالأعلى، أو تسجيل الدخول في أي موقع/تطبيق وسيتم الالتقاط تلقائياً.",
                                fontSize = 12.sp,
                                color = NasaqMuted,
                                modifier = Modifier.padding(14.dp)
                            )
                        }
                    }
                }

                items(filteredSecrets, key = { it.id }) { secret ->
                    val isRevealed = secret.id in revealedSecretIds
                    Card(
                        colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(secret.title, fontWeight = FontWeight.Bold, fontSize = 14.sp, color = Color.White)
                                    val badge = if (secret.autoCaptured) "التقاط تلقائي" else "يدوي"
                                    val catLbl = when (secret.category) {
                                        SecretEntry.CATEGORY_API_KEY -> "مفتاح/توكن"
                                        SecretEntry.CATEGORY_SUBSCRIPTION -> "اشتراك"
                                        SecretEntry.CATEGORY_OTHER -> "أخرى"
                                        else -> "حساب"
                                    }
                                    Text(
                                        "${secret.siteOrPackage.ifBlank { "-" }} · $catLbl · $badge",
                                        fontSize = 11.sp,
                                        color = NasaqGold
                                    )
                                }
                                Row {
                                    IconButton(
                                        onClick = {
                                            revealedSecretIds = if (isRevealed) revealedSecretIds - secret.id else revealedSecretIds + secret.id
                                        }
                                    ) {
                                        Icon(
                                            if (isRevealed) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                            contentDescription = "إظهار",
                                            tint = NasaqTeal,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    IconButton(onClick = { openSecretForm(secret) }) {
                                        Icon(Icons.Default.Edit, contentDescription = "تعديل", tint = Color(0xFF38BDF8), modifier = Modifier.size(18.dp))
                                    }
                                    IconButton(
                                        onClick = {
                                            ProSecretsVault.deleteSecret(context, secret.id)
                                            refreshStates()
                                        }
                                    ) {
                                        Icon(Icons.Default.Delete, contentDescription = "حذف", tint = Color(0xFFF87171), modifier = Modifier.size(18.dp))
                                    }
                                }
                            }

                            if (secret.email.isNotBlank()) {
                                SecretFieldRow("البريد", secret.email, onCopy = { copyToClipboard("البريد", secret.email) })
                            }
                            if (secret.username.isNotBlank()) {
                                SecretFieldRow("المستخدم", secret.username, onCopy = { copyToClipboard("اسم المستخدم", secret.username) })
                            }
                            if (secret.password.isNotBlank()) {
                                val shown = if (isRevealed) secret.password else "••••••••"
                                SecretFieldRow("كلمة السر", shown, onCopy = { copyToClipboard("كلمة السر", secret.password) })
                            }
                            if (secret.apiTokenOrKey.isNotBlank()) {
                                val shown = if (isRevealed) secret.apiTokenOrKey else secret.apiTokenOrKey.take(6) + "••••••" + secret.apiTokenOrKey.takeLast(3)
                                SecretFieldRow("المفتاح/التوكن", shown, onCopy = { copyToClipboard("المفتاح", secret.apiTokenOrKey) })
                            }
                            if (secret.notes.isNotBlank()) {
                                Text("ملاحظات: ${secret.notes}", fontSize = 11.sp, color = NasaqMuted)
                            }
                        }
                    }
                }

                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

@Composable
private fun SecretFieldRow(label: String, value: String, onCopy: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "$label: $value",
            fontSize = 12.sp,
            color = Color(0xFFE2E8F0),
            modifier = Modifier.weight(1f)
        )
        TextButton(
            onClick = onCopy,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
        ) {
            Icon(Icons.Default.ContentCopy, null, Modifier.size(13.dp))
            Spacer(Modifier.width(4.dp))
            Text("نسخ", fontSize = 11.sp)
        }
    }
}
