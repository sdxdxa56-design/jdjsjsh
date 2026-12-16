package app.nasaqdeck.android.ui.screens

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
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
import app.nasaqdeck.android.pro.ProAiSession
import app.nasaqdeck.android.pro.ProAiStorage
import app.nasaqdeck.android.pro.ProGeminiClient
import app.nasaqdeck.android.service.LockHelper
import app.nasaqdeck.android.ui.theme.*
import kotlinx.coroutines.launch

@Composable
fun ProAiAssistantScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var apiKey by remember { mutableStateOf(ProAiStorage.getApiKey(context)) }
    var showKey by remember { mutableStateOf(false) }
    var selectedModel by remember { mutableStateOf(ProAiStorage.getSelectedModel(context)) }
    var autoExecute by remember { mutableStateOf(ProAiStorage.isAutoExecute(context)) }
    var includeScreenshot by remember { mutableStateOf(ProAiStorage.isIncludeScreenshot(context)) }

    var testingKey by remember { mutableStateOf(false) }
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

    fun refreshStates() {
        overlayGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
        accessibilityActive = AccessibilityScreenAgent.isServiceConnected()
        floatingRunning = FloatingAiAssistantService.isRunning
        sessions = ProAiStorage.loadSessions(context)
        activeSessionId = ProAiStorage.getOrCreateActiveSession(context).id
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
        if (apiKey.isNotBlank()) {
            ProAiStorage.saveApiKey(context, apiKey)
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
            "تم تشغيل الدائرة العائمة ✦ انتقل للمتصفح أو GitHub واضغط عليها لقراءة الصفحة فوراً."
        } else {
            "تم تشغيل الدائرة العائمة، لكن يرجى تفعيل «إمكانية الوصول» لتتمكن من قراءة الصفحات وتعبئة الفراغات."
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Pro Banner
        item {
            Spacer(Modifier.height(6.dp))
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
                        "دائرة عائمة تبقى معك داخل المتصفح وتطبيقاتك: بمجرد الضغط عليها تقرأ الشاشة الحالية وتحل المشاكل البرمجية أو تنفّذ التعليمات وتملأ الحقول على GitHub والمواقع مع حفظ نفس المحادثة بين الصفحات.",
                        fontSize = 12.sp,
                        color = Color(0xFFCBD5E1),
                        lineHeight = 18.sp
                    )
                }
            }
        }

        // Launch / Stop Floating Circle Action Card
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
                        Text("تشغيل الدائرة العائمة", fontWeight = FontWeight.Bold, fontSize = 14.sp)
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

                    OutlinedButton(
                        onClick = {
                            if (!floatingRunning) startFloatingOrb(expandImmediately = false)
                            AccessibilityScreenAgent.openUrlInBrowser(context, "https://github.com")
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.OpenInBrowser, null, Modifier.size(16.dp), tint = NasaqGold)
                        Spacer(Modifier.width(6.dp))
                        Text("تشغيل الدائرة وفتح GitHub في المتصفح", fontSize = 12.sp, color = NasaqGold)
                    }
                }
            }
        }

        // Permissions Checklist for Screen Reading & Browser Automation
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                shape = RoundedCornerShape(18.dp)
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("صلاحيات قراءة الشاشة والتحكم التلقائي", fontWeight = FontWeight.Bold, fontSize = 14.sp)

                    // 1. Overlay Permission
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
                                    if (overlayGranted) "مفعّلة ✓" else "مطلوبة لإظهار الدائرة العائمة فوق المتصفح",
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

                    // 2. Accessibility Service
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
                                    if (accessibilityActive) "مفعّلة ✓ (قراءة العناصر + اللمس والكتابة)" else "مطلوبة لقراءة صفحات المتصفح وتعبئة الفراغات تلقائياً",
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

                    if (!accessibilityActive) {
                        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF221A0E))) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    "في هواتف شاومي/أندرويد 12+: إذا ظهر خيار نَسَق دِك باللون الباهت كـ«إعداد مقيّد»، افتح معلومات التطبيق واضغط القائمة بالزاوية ثم «السماح بالإعدادات المقيدة».",
                                    fontSize = 11.sp,
                                    color = NasaqGold,
                                    lineHeight = 16.sp
                                )
                                OutlinedButton(
                                    onClick = { LockHelper.openAppDetailsSettings(context) },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("فتح معلومات التطبيق للسماح بالإعدادات المقيدة", fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Gemini API Key & Model Setup Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                shape = RoundedCornerShape(18.dp)
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Key, null, tint = NasaqTeal)
                        Spacer(Modifier.width(8.dp))
                        Text("ربط مفتاح Gemini AI (يُحفظ على هاتفك فقط)", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    }

                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = {
                            apiKey = it
                            ProAiStorage.saveApiKey(context, it)
                        },
                        label = { Text("مفتاح Gemini API Key") },
                        placeholder = { Text("AIzaSy...") },
                        singleLine = true,
                        visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showKey = !showKey }) {
                                Icon(
                                    if (showKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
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
                                ProAiStorage.saveApiKey(context, apiKey)
                                testingKey = true
                                statusNotice = null
                                scope.launch {
                                    val (ok, msg) = ProGeminiClient.verifyApiKey(apiKey, selectedModel)
                                    testingKey = false
                                    statusNotice = ok to msg
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (testingKey) "جاري الفحص..." else "حفظ وفحص المفتاح", fontWeight = FontWeight.Bold)
                        }

                        OutlinedButton(
                            onClick = {
                                AccessibilityScreenAgent.openUrlInBrowser(context, "https://aistudio.google.com/apikey")
                            }
                        ) {
                            Text("جلب مفتاح", fontSize = 12.sp)
                        }
                    }

                    Text("اختر نموذج Gemini:", fontSize = 12.sp, color = NasaqMuted)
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

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("تنفيذ الأوامر تلقائياً على الشاشة", fontSize = 12.sp)
                        Switch(
                            checked = autoExecute,
                            onCheckedChange = {
                                autoExecute = it
                                ProAiStorage.setAutoExecute(context, it)
                            }
                        )
                    }

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("إرسال لقطة حية للشاشة مع العناصر (موصى به)", fontSize = 12.sp)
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
                            if (session.lastPackage.isNotBlank()) {
                                append(" · ")
                                append(session.lastPackage.substringAfterLast('.'))
                            }
                        }
                        Text(info, fontSize = 11.sp, color = NasaqMuted, fontFamily = FontFamily.SansSerif)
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
                        Icon(Icons.Default.Delete, contentDescription = "حذف", tint = Color(0xFFF87171), modifier = Modifier.size(18.dp))
                    }
                }
            }
        }

        item { Spacer(Modifier.height(24.dp)) }
    }
}
