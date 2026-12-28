package app.nasaqdeck.android.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.nasaqdeck.android.BuildConfig
import app.nasaqdeck.android.alarm.TaskAlarmScheduler
import app.nasaqdeck.android.data.NasaqStorage
import app.nasaqdeck.android.data.ResumeCheckpoint
import app.nasaqdeck.android.data.TaggedScreenshotItem
import app.nasaqdeck.android.service.FloatingTimerService
import app.nasaqdeck.android.service.LockHelper
import app.nasaqdeck.android.service.ScreenshotDeleteWorker
import app.nasaqdeck.android.ui.theme.*
import java.util.UUID

@Composable
fun ShortcutsAndExitScreen(
    onResumeCheckpoint: (ResumeCheckpoint) -> Unit,
    onOpenMikrotikPortal: () -> Unit = {},
    onOpenStandaloneModules: () -> Unit = {},
    onOpenProAi: () -> Unit = {},
    onOpenNetworkMode: () -> Unit = {},
    onOpenAccountSync: () -> Unit = {},
    onOpenSourceStudy: () -> Unit = {},
    onOpenVoiceMemo: () -> Unit = {}
) {
    val context = LocalContext.current
    val checkpoint = remember { NasaqStorage.loadCheckpoint(context) }
    var replies by remember { mutableStateOf(NasaqStorage.loadQuickReplies(context)) }
    var customReply by remember { mutableStateOf("") }
    var feedbackMsg by remember { mutableStateOf<String?>(null) }

    var screenshots by remember { mutableStateOf(NasaqStorage.loadTaggedScreenshots(context)) }
    var pendingScreenshotUri by remember { mutableStateOf<Uri?>(null) }
    var screenshotTag by remember { mutableStateOf("فاتورة مؤقتة") }
    var deleteMinutes by remember { mutableIntStateOf(60) }

    var overlayMinutes by remember { mutableStateOf("25") }
    var overlayAutoLock by remember { mutableStateOf(true) }
    var exitCallerName by remember { mutableStateOf("مكالمة عمل عاجلة") }
    var exitDelaySeconds by remember { mutableIntStateOf(30) }

    val excuses = remember {
        listOf(
            "عذراً للمقاطعة، وصلني اتصال مهم من العمل ويجب أن أرد الآن.",
            "أستأذنكم لدقائق، لدي التزام عائلي طارئ سأتابعه وأعود لكم.",
            "وصل مندوب الشحنة عند الباب، أحتاج للخروج لاستلامها سريعاً."
        )
    }

    val screenshotPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) pendingScreenshotUri = uri
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        if (BuildConfig.IS_PRO_EDITION) {
            item {
                Spacer(Modifier.height(6.dp))
                Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF14213D)), shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.AutoAwesome, null, tint = NasaqGold)
                            Spacer(Modifier.width(8.dp))
                            Text("المساعد الذكي العائم Pro (قراءة الشاشة والتحكم عبر Gemini)", fontWeight = FontWeight.Bold)
                        }
                        Text(
                            "دائرة ذكاء عائمة تعمل فوق جميع المواقع والتطبيقات، مع خزنة أسرار مشفرة (التقاط تلقائي + يدوي)، وتنفيذ متواصل عبر الصفحات ومخاطبة نماذج مثل AI Studio، ونسخ وتبديل المفاتيح داخل نفس المحادثة.",
                            color = Color(0xFFCBD5E1),
                            fontSize = 12.sp
                        )
                        Button(onClick = onOpenProAi, modifier = Modifier.fillMaxWidth()) {
                            Text("فتح الذكي Pro وخزنة الأسرار")
                        }
                    }
                }
            }
        }

        // MikroTik / Wi-Fi Login Fixer Card
        item {
            if (!BuildConfig.IS_PRO_EDITION) Spacer(Modifier.height(6.dp))
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF0E2936)), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Wifi, null, tint = NasaqGold)
                        Spacer(Modifier.width(8.dp))
                        Text("حل صفحة تسجيل دخول شبكات المايكروتك (الكروت)", fontWeight = FontWeight.Bold)
                    }
                    Text(
                        "يعالج مشكلة الشاشة البيضاء والروبوت الأخضر عبر ربط الواي فاي مباشرة وكشف بوابة الكرت.",
                        color = Color(0xFFCBD5E1),
                        fontSize = 12.sp
                    )
                    Button(onClick = onOpenMikrotikPortal, modifier = Modifier.fillMaxWidth()) {
                        Text("فتح صفحة تسجيل دخول الواي فاي الآن")
                    }
                }
            }
        }

        // Hidden Android Network Mode (4G/5G/LTE Radio Info) Card
        item {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF102A3A)), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.NetworkCell, null, tint = NasaqTeal)
                        Spacer(Modifier.width(8.dp))
                        Text("تبديل وضع الشبكة المخفية (4G / 5G / LTE)", fontWeight = FontWeight.Bold)
                    }
                    Text(
                        "اختصار مباشر لقوائم معلومات الراديو وإعدادات الاختبار والشبكة الخلوية والتجوال و APN.",
                        color = Color(0xFFCBD5E1),
                        fontSize = 12.sp
                    )
                    Button(
                        onClick = onOpenNetworkMode,
                        colors = ButtonDefaults.buttonColors(containerColor = NasaqTeal, contentColor = Color(0xFF041311)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("فتح إعدادات وضع الشبكة المخفية", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // User Account & Google Drive AppData Sync Card
        item {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1E223D)), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.CloudSync, null, tint = NasaqGold)
                        Spacer(Modifier.width(8.dp))
                        Text("حسابك ومزامنة بياناتك عبر Google Drive", fontWeight = FontWeight.Bold)
                    }
                    Text(
                        "تسجيل دخول بالبريد الإلكتروني + حفظ واستعادة محادثاتك والذاكرة والمهام والردود وروابط التبويبات على حسابك في Drive فقط (بدون رفع كلمات السر أو ملفات الكوكيز).",
                        color = Color(0xFFCBD5E1),
                        fontSize = 12.sp
                    )
                    Button(
                        onClick = onOpenAccountSync,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF4F46E5), contentColor = Color.White),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("فتح الحساب والنسخ الاحتياطي السحابي", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Open-Source Code Explorer & AI Study Card
        item {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF142838)), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Code, null, tint = Color(0xFF38BDF8))
                        Spacer(Modifier.width(8.dp))
                        Text("مستكشف الأكواد المفتوحة للتعلّم بالذكاء", fontWeight = FontWeight.Bold)
                    }
                    Text(
                        "استورد ملفات أو أرشيف ZIP نصي لمشروع مفتوح المصدر لتصفح الملفات وفحص الصلاحيات والمكتبات وسؤال الذكاء لتعلّم البنية (يرفض APK/DEX المجمّعة).",
                        color = Color(0xFFCBD5E1),
                        fontSize = 12.sp
                    )
                    Button(
                        onClick = onOpenSourceStudy,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7), contentColor = Color.White),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("فتح مستكشف الأكواد المفتوحة", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Local-Only Voice Memo -> Text Card (Employees & Journalists, Zero Cloud)
        item {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF0A241E)), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Mic, null, tint = Color(0xFF34D399))
                        Spacer(Modifier.width(8.dp))
                        Text("المفكرة الصوتية ← نص (محلي بدون سحابة)", fontWeight = FontWeight.Bold)
                    }
                    Text(
                        "اضغط زر الميكروفون لتحويل كلامك أو مقابلاتك إلى نص عربي/إنجليزي فوراً. يُحفظ داخل هاتفك فقط مع بحث وتعديل ونسخ ومشاركة (مناسب للصحفيين والموظفين).",
                        color = Color(0xFFCBD5E1),
                        fontSize = 12.sp
                    )
                    Button(
                        onClick = onOpenVoiceMemo,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981), contentColor = Color(0xFF041311)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("فتح المفكرة الصوتية المحلية", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Standalone Modules / Separate Apps Splitter Card
        item {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2238)), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Apps, null, tint = NasaqTeal)
                        Spacer(Modifier.width(8.dp))
                        Text("تقسيم الميزات كتطبيقات مستقلة (APK + أيقونات)", fontWeight = FontWeight.Bold)
                    }
                    Text(
                        "ثبّت أي أداة (مثل المؤقت العائم أو قارئ PDF) كتطبيق منفصل باسمه على الشاشة أو حمّل له APK مستقل.",
                        color = Color(0xFFCBD5E1),
                        fontSize = 12.sp
                    )
                    Button(onClick = onOpenStandaloneModules, modifier = Modifier.fillMaxWidth()) {
                        Text("فتح قائمة التطبيقات المستقلة")
                    }
                }
            }
        }

        // 4a. Resume Last Point
        item {
            Card(colors = CardDefaults.cardColors(containerColor = NasaqSurface), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.History, null, tint = NasaqTeal)
                        Spacer(Modifier.width(8.dp))
                        Text("إعادة فتح آخر نقطة توقف", fontWeight = FontWeight.Bold)
                    }
                    if (checkpoint != null) {
                        Text(
                            "آخر نشاط: ${checkpoint.title} (${if (checkpoint.type == "pdf") "صفحة ${checkpoint.pageIndex + 1}" else checkpoint.type})",
                            color = NasaqGold,
                            fontSize = 13.sp
                        )
                        Button(onClick = { onResumeCheckpoint(checkpoint) }, modifier = Modifier.fillMaxWidth()) {
                            Text("متابعة فورية من حيث توقفت")
                        }
                    } else {
                        Text("افتح فيديو أو كتاب PDF ليظهر اختصار المتابعة المباشرة هنا.", color = NasaqMuted, fontSize = 12.sp)
                    }
                }
            }
        }

        // 4d. Floating Mini Timer + Auto-Lock Screen
        item {
            Card(colors = CardDefaults.cardColors(containerColor = NasaqSurface), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.PictureInPictureAlt, null, tint = NasaqTeal)
                        Spacer(Modifier.width(8.dp))
                        Text("المؤقت العائم مع قفل وإطفاء الشاشة تلقائياً", fontWeight = FontWeight.Bold)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("5", "15", "30", "60").forEach { m ->
                            OutlinedButton(
                                onClick = { overlayMinutes = m },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("${m}د", fontSize = 11.sp)
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("إغلاق وقفل الهاتف تلقائياً عند انتهاء الوقت", fontSize = 12.sp, color = NasaqGold)
                        Switch(checked = overlayAutoLock, onCheckedChange = { overlayAutoLock = it })
                    }
                    if (overlayAutoLock && !LockHelper.canLockAutomatically(context)) {
                        TextButton(onClick = { LockHelper.openLockPermissionSettings(context) }) {
                            Text("تفعيل صلاحية قفل الشاشة التلقائي من الإعدادات", color = Color(0xFFFBBF24), fontSize = 12.sp)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = overlayMinutes,
                            onValueChange = { overlayMinutes = it.filter(Char::isDigit).take(3) },
                            label = { Text("الدقائق") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            onClick = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            Uri.parse("package:${context.packageName}")
                                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                } else {
                                    val mins = overlayMinutes.toIntOrNull()?.coerceIn(1, 360) ?: 25
                                    val svc = Intent(context, FloatingTimerService::class.java)
                                        .putExtra(FloatingTimerService.EXTRA_MINUTES, mins)
                                        .putExtra(FloatingTimerService.EXTRA_AUTO_LOCK, overlayAutoLock)
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                        context.startForegroundService(svc)
                                    } else {
                                        context.startService(svc)
                                    }
                                    feedbackMsg = if (overlayAutoLock) {
                                        "تم تشغيل المؤقت العائم ($mins د) مع القفل التلقائي للشاشة."
                                    } else {
                                        "تم تشغيل المؤقت العائم فوق التطبيقات ($mins دقيقة)."
                                    }
                                }
                            }
                        ) {
                            Text("تشغيل")
                        }
                        OutlinedButton(
                            onClick = {
                                context.stopService(Intent(context, FloatingTimerService::class.java))
                                feedbackMsg = "تم إيقاف المؤقت العائم."
                            }
                        ) {
                            Text("إيقاف")
                        }
                    }
                }
            }
        }

        // 4b. Instant Screenshot Tagging & Auto-Delete
        item {
            Card(colors = CardDefaults.cardColors(containerColor = NasaqSurface), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Screenshot, null, tint = NasaqGold)
                        Spacer(Modifier.width(8.dp))
                        Text("تسمية وترتيب لقطات الشاشة وحذفها تلقائياً", fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(onClick = { screenshotPicker.launch("image/*") }, modifier = Modifier.fillMaxWidth()) {
                        Text(pendingScreenshotUri?.lastPathSegment ?: "اختيار لقطة شاشة للوسم والجدولة")
                    }
                    OutlinedTextField(
                        value = screenshotTag,
                        onValueChange = { screenshotTag = it },
                        label = { Text("الوسم / الاسم") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(60 to "ساعة", 1440 to "24 ساعة", 10080 to "أسبوع").forEach { (mins, lbl) ->
                            FilterChip(
                                selected = deleteMinutes == mins,
                                onClick = { deleteMinutes = mins },
                                label = { Text("حذف بعد $lbl", fontSize = 11.sp) }
                            )
                        }
                    }
                    Button(
                        enabled = pendingScreenshotUri != null,
                        onClick = {
                            val uri = pendingScreenshotUri ?: return@Button
                            val id = UUID.randomUUID().toString()
                            val deleteAt = System.currentTimeMillis() + deleteMinutes * 60_000L
                            val item = TaggedScreenshotItem(id, uri.toString(), screenshotTag.ifBlank { "لقطة" }, deleteAt)
                            val updated = listOf(item) + screenshots
                            screenshots = updated
                            NasaqStorage.saveTaggedScreenshots(context, updated)
                            ScreenshotDeleteWorker.scheduleDeletion(context, id, uri.toString(), deleteMinutes.toLong())
                            pendingScreenshotUri = null
                            feedbackMsg = "تم وسم اللقطة وجدولة حذفها تلقائياً."
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("حفظ الوسم وجدولة الحذف")
                    }
                }
            }
        }

        // 4c. Quick Replies
        item {
            Card(colors = CardDefaults.cardColors(containerColor = NasaqSurface), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Reply, null, tint = NasaqTeal)
                        Spacer(Modifier.width(8.dp))
                        Text("إرسال رد سريع جاهز", fontWeight = FontWeight.Bold)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = customReply,
                            onValueChange = { customReply = it },
                            label = { Text("إضافة قالب رد جديد") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            onClick = {
                                if (customReply.isNotBlank()) {
                                    val updated = listOf(customReply.trim()) + replies
                                    replies = updated
                                    NasaqStorage.saveQuickReplies(context, updated)
                                    customReply = ""
                                }
                            }
                        ) { Text("إضافة") }
                    }
                }
            }
        }

        items(replies) { reply ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(reply, modifier = Modifier.weight(1f), fontSize = 13.sp)
                IconButton(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Quick Reply", reply))
                        feedbackMsg = "تم نسخ الرد السريع."
                    }
                ) { Icon(Icons.Default.ContentCopy, "نسخ", tint = NasaqTeal) }
                IconButton(
                    onClick = {
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, reply)
                        }
                        context.startActivity(Intent.createChooser(shareIntent, "إرسال الرد السريع"))
                    }
                ) { Icon(Icons.Default.Share, "إرسال", tint = NasaqGold) }
            }
        }

        // 5. Graceful Exit ("الانسحاب الأنيق")
        item {
            Card(colors = CardDefaults.cardColors(containerColor = NasaqSurface), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.PhoneCallback, null, tint = NasaqGold)
                        Spacer(Modifier.width(8.dp))
                        Text("مؤقت «الانسحاب الأنيق»", fontWeight = FontWeight.Bold)
                    }
                    excuses.forEach { ex ->
                        OutlinedButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("Excuse", ex))
                                feedbackMsg = "تم نسخ الذريعة المهذبة للحافظة."
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(ex, fontSize = 12.sp)
                        }
                    }
                    OutlinedTextField(
                        value = exitCallerName,
                        onValueChange = { exitCallerName = it },
                        label = { Text("اسم المتصل الوهمي على الشاشة") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(10 to "10 ثوانٍ", 120 to "دقيقتين", 300 to "5 دقائق").forEach { (sec, lbl) ->
                            FilterChip(
                                selected = exitDelaySeconds == sec,
                                onClick = { exitDelaySeconds = sec },
                                label = { Text(lbl, fontSize = 11.sp) }
                            )
                        }
                    }
                    Button(
                        onClick = {
                            TaskAlarmScheduler.scheduleGracefulExitCall(
                                context,
                                exitCallerName.ifBlank { "مكالمة عمل" },
                                exitDelaySeconds
                            )
                            feedbackMsg = "سيصلك رنين مكالمة انسحاب بعد $exitDelaySeconds ثانية."
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("ضبط مؤقت الانسحاب الأنيق")
                    }
                }
            }
        }

        feedbackMsg?.let { msg ->
            item { Text(msg, color = NasaqTeal, fontWeight = FontWeight.Bold, fontSize = 13.sp) }
        }

        // 6. Developer Support & Direct WhatsApp Admin Link
        item {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF0A241A)), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.SupportAgent, null, tint = Color(0xFF4ADE80))
                        Spacer(Modifier.width(8.dp))
                        Text("عن المطور والتواصل المباشر مع الإدارة", fontWeight = FontWeight.Bold)
                    }
                    Text(
                        "للدعم الفني، المقترحات، أو متابعة التحديثات القادمة تواصل مباشرة مع المشرف عبر واتساب.",
                        color = Color(0xFFCBD5E1),
                        fontSize = 12.sp
                    )
                    Button(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/967775378369"))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF16A34A),
                            contentColor = Color.White
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Chat, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("مراسلة admin عبر واتساب", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        item { Spacer(Modifier.height(20.dp)) }
    }
}
