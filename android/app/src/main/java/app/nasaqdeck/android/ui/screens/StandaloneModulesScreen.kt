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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import app.nasaqdeck.android.MainActivity
import app.nasaqdeck.android.R
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.service.FloatingTimerService
import app.nasaqdeck.android.service.LockHelper
import app.nasaqdeck.android.ui.theme.*

data class StandaloneModuleSpec(
    val moduleKey: String,
    val defaultAppName: String,
    val description: String,
    val packageId: String,
    val apkAssetName: String?,
    val icon: ImageVector
)

private val STANDALONE_MODULES = listOf(
    StandaloneModuleSpec(
        moduleKey = "timer",
        defaultAppName = "مؤقت نَسَق العائم والقفل",
        description = "مؤقت يظهر فوق أي تطبيق مع خيار إغلاق وقفل الهاتف تلقائياً عند انتهاء المدة.",
        packageId = "app.nasaqdeck.timer",
        apkAssetName = "NasaqDeck-timer-v1.0.0-release.apk",
        icon = Icons.Default.Timer
    ),
    StandaloneModuleSpec(
        moduleKey = "pdf",
        defaultAppName = "قارئ نَسَق العربي",
        description = "قارئ كتب PDF العربية والإنجليزية (يدعم الكتب المصورة OCR) بصوت هادئ.",
        packageId = "app.nasaqdeck.pdf",
        apkAssetName = "NasaqDeck-pdf-v1.0.0-release.apk",
        icon = Icons.Default.MenuBook
    ),
    StandaloneModuleSpec(
        moduleKey = "scanner",
        defaultAppName = "ماسح نَسَق المباشر",
        description = "قارئ أرقام ورموز Wi-Fi والشحنات بالفلاش والتكبير بالإصبعين دون حفظ صورة.",
        packageId = "app.nasaqdeck.scanner",
        apkAssetName = "NasaqDeck-scanner-v1.0.0-release.apk",
        icon = Icons.Default.QrCodeScanner
    ),
    StandaloneModuleSpec(
        moduleKey = "tasks",
        defaultAppName = "منبه مهام نَسَق",
        description = "جدولة المهام بالتاريخ والوقت مع رنين مكالمات متواصل حتى تضغط إيقاف.",
        packageId = "app.nasaqdeck.tasks",
        apkAssetName = "NasaqDeck-tasks-v1.0.0-release.apk",
        icon = Icons.Default.Alarm
    ),
    StandaloneModuleSpec(
        moduleKey = "mikrotik",
        defaultAppName = "عارض مايكروتك نَسَق",
        description = "فتح صفحة كروت شبكات Wi-Fi مباشرة بدون شاشة بيضاء أو الروبوت الأخضر.",
        packageId = "app.nasaqdeck.mikrotik",
        apkAssetName = "NasaqDeck-mikrotik-v1.0.0-release.apk",
        icon = Icons.Default.Wifi
    ),
    StandaloneModuleSpec(
        moduleKey = "media",
        defaultAppName = "مشغل فيديو وقفل نَسَق",
        description = "مشغل الفيديو والمعرض مع مؤقت النوم لإغلاق شاشة الهاتف تلقائياً.",
        packageId = "app.nasaqdeck.android",
        apkAssetName = null,
        icon = Icons.Default.VideoLibrary
    )
)

@Composable
fun StandaloneModulesScreen(
    onBack: () -> Unit,
    onOpenModuleDirectly: (String) -> Unit
) {
    val context = LocalContext.current
    val pinSupported = remember { ShortcutManagerCompat.isRequestPinShortcutSupported(context) }
    val customNames = remember {
        mutableStateMapOf<String, String>().apply {
            STANDALONE_MODULES.forEach { put(it.moduleKey, it.defaultAppName) }
        }
    }
    var feedback by remember { mutableStateOf<String?>(null) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.Default.ArrowBack, contentDescription = "رجوع", tint = NasaqTeal)
                }
                Column(Modifier.weight(1f)) {
                    Text("تقسيم الميزات كتطبيقات مستقلة", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text(
                        "ثبّت أي أداة باسمها خارج التطبيق على شاشتك، أو حمّل ملف APK المستقل لها.",
                        color = NasaqMuted,
                        fontSize = 12.sp
                    )
                }
            }
        }

        feedback?.let { msg ->
            item {
                Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF0A2E2B))) {
                    Text(
                        text = msg,
                        color = NasaqTeal,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        items(STANDALONE_MODULES, key = { it.moduleKey }) { mod ->
            val currentName = customNames[mod.moduleKey] ?: mod.defaultAppName
            Card(
                colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                shape = RoundedCornerShape(18.dp)
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(mod.icon, null, tint = NasaqGold, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(mod.defaultAppName, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            Text(mod.packageId, color = NasaqTeal, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                        }
                        TextButton(onClick = { onOpenModuleDirectly(mod.moduleKey) }) {
                            Text("معاينة", fontSize = 12.sp)
                        }
                    }

                    Text(mod.description, color = NasaqMuted, fontSize = 12.sp)

                    OutlinedTextField(
                        value = currentName,
                        onValueChange = { customNames[mod.moduleKey] = it },
                        label = { Text("اسم التطبيق المستقل على الشاشة الرئيسية", fontSize = 11.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                val label = currentName.trim().ifBlank { mod.defaultAppName }
                                val launchIntent = Intent(context, MainActivity::class.java).apply {
                                    action = Intent.ACTION_VIEW
                                    putExtra("open_module", mod.moduleKey)
                                    addFlags(
                                        Intent.FLAG_ACTIVITY_NEW_TASK or
                                            Intent.FLAG_ACTIVITY_NEW_DOCUMENT or
                                            Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                                    )
                                }
                                val shortcut = ShortcutInfoCompat.Builder(context, "nasaq_standalone_${mod.moduleKey}")
                                    .setShortLabel(label)
                                    .setLongLabel(label)
                                    .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
                                    .setIntent(launchIntent)
                                    .build()

                                val ok = if (pinSupported) {
                                    ShortcutManagerCompat.requestPinShortcut(context, shortcut, null)
                                } else false

                                feedback = if (ok) {
                                    "تم إرسال طلب تثبيت «$label» كتطبيق مستقل على الشاشة الرئيسية ✓"
                                } else {
                                    "امنح التطبيق إذن «إنشاء اختصارات الشاشة الرئيسية» من إعدادات أندرويد/MIUI ثم أعد الضغط."
                                }
                                TempDiagnosticsInspector.log("STANDALONE_PIN", "Pinned '${label}' (key=${mod.moduleKey}, ok=$ok)")
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.AddToHomeScreen, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("تثبيت خارجي", fontSize = 11.sp)
                        }

                        if (mod.apkAssetName != null) {
                            OutlinedButton(
                                onClick = {
                                    val url = "https://github.com/sdxdxa56-design/jdjsjsh/releases/latest/download/${mod.apkAssetName}"
                                    runCatching {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        )
                                        feedback = "جاري فتح تحميل الحزمة المستقلة (${mod.apkAssetName})"
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Download, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("APK مستقل", fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(20.dp)) }
    }
}

/**
 * Dedicated standalone screen when user installs `app.nasaqdeck.timer` APK directly.
 */
@Composable
fun StandaloneTimerScreen() {
    val context = LocalContext.current
    var minutesText by remember { mutableStateOf("25") }
    var autoLock by remember { mutableStateOf(true) }
    var statusMsg by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Card(colors = CardDefaults.cardColors(containerColor = NasaqSurface), shape = RoundedCornerShape(18.dp)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Timer, null, tint = NasaqTeal)
                    Spacer(Modifier.width(8.dp))
                    Text("المؤقت العائم وإغلاق الهاتف التلقائي", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                }
                Text(
                    "يظهر المؤقت فوق كل التطبيقات، وعند انتهاء الوقت يغلق شاشة الهاتف تلقائياً.",
                    color = NasaqMuted,
                    fontSize = 12.sp
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("5", "15", "30", "60").forEach { m ->
                        OutlinedButton(
                            onClick = { minutesText = m },
                            modifier = Modifier.weight(1f)
                        ) { Text("${m}د") }
                    }
                }
                OutlinedTextField(
                    value = minutesText,
                    onValueChange = { minutesText = it.filter(Char::isDigit).take(3) },
                    label = { Text("المدة بالدقائق") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("قفل الشاشة تلقائياً عند انتهاء المؤقت", color = NasaqGold, fontSize = 13.sp)
                    Switch(checked = autoLock, onCheckedChange = { autoLock = it })
                }
                if (autoLock && !LockHelper.canLockAutomatically(context)) {
                    OutlinedButton(
                        onClick = { LockHelper.openLockPermissionSettings(context) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("تفعيل صلاحية القفل التلقائي أولاً")
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                                val mins = minutesText.toIntOrNull()?.coerceIn(1, 360) ?: 25
                                val svc = Intent(context, FloatingTimerService::class.java)
                                    .putExtra(FloatingTimerService.EXTRA_MINUTES, mins)
                                    .putExtra(FloatingTimerService.EXTRA_AUTO_LOCK, autoLock)
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    context.startForegroundService(svc)
                                } else {
                                    context.startService(svc)
                                }
                                statusMsg = "تم تشغيل المؤقت العائم ($mins د)${if (autoLock) " مع القفل التلقائي" else ""}."
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("تشغيل المؤقت العائم") }

                    OutlinedButton(
                        onClick = {
                            context.stopService(Intent(context, FloatingTimerService::class.java))
                            statusMsg = "تم إيقاف المؤقت."
                        }
                    ) { Text("إيقاف") }
                }
                statusMsg?.let { Text(it, color = NasaqTeal, fontSize = 12.sp) }
            }
        }
    }
}
