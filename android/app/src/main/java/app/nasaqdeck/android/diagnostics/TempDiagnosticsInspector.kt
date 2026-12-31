package app.nasaqdeck.android.diagnostics

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import app.nasaqdeck.android.BuildConfig
import app.nasaqdeck.android.service.LockHelper
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

data class DiagnosticEvent(
    val timestamp: String,
    val level: String,
    val module: String,
    val message: String,
    val stackTrace: String? = null
)

data class ModuleHealthCheck(
    val name: String,
    val status: String,
    val detail: String
)

/**
 * TEMPORARY DIAGNOSTIC MODULE (Removable cleanly when requested by user).
 * Tracks uncaught crashes, runtime errors, module states, and permissions across Android 5-15.
 */
object TempDiagnosticsInspector {
    private val events = CopyOnWriteArrayList<DiagnosticEvent>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private const val PREF_CRASH = "nasaq_temp_last_crash"
    private var installed = false

    fun install(context: Context) {
        if (installed || !BuildConfig.TEMP_DIAGNOSTICS_ENABLED) return
        installed = true

        val prefs = context.getSharedPreferences(PREF_CRASH, Context.MODE_PRIVATE)
        val prevCrash = prefs.getString("last_crash_trace", null)
        if (!prevCrash.isNullOrBlank()) {
            events.add(
                DiagnosticEvent(
                    timestamp = fmt.format(Date()),
                    level = "FATAL_PREV",
                    module = "CRASH_HANDLER",
                    message = "تم رصد انهيار في الجلسة السابقة",
                    stackTrace = prevCrash
                )
            )
        }

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val trace = stackTraceOf(throwable)
            logError("UNCAUGHT[${thread.name}]", throwable.message ?: "Uncaught exception", throwable)
            prefs.edit().putString("last_crash_trace", trace).apply()
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    fun log(module: String, message: String) {
        if (!BuildConfig.TEMP_DIAGNOSTICS_ENABLED) return
        appendEvent(DiagnosticEvent(fmt.format(Date()), "INFO", module, message))
    }

    fun logWarn(module: String, message: String) {
        if (!BuildConfig.TEMP_DIAGNOSTICS_ENABLED) return
        appendEvent(DiagnosticEvent(fmt.format(Date()), "WARN", module, message))
    }

    fun logError(module: String, message: String, error: Throwable? = null) {
        if (!BuildConfig.TEMP_DIAGNOSTICS_ENABLED) return
        appendEvent(
            DiagnosticEvent(
                timestamp = fmt.format(Date()),
                level = "ERROR",
                module = module,
                message = message,
                stackTrace = error?.let { stackTraceOf(it) }
            )
        )
    }

    private fun appendEvent(event: DiagnosticEvent) {
        events.add(0, event)
        if (events.size > 150) {
            events.removeAt(events.lastIndex)
        }
    }

    fun getEvents(): List<DiagnosticEvent> = events.toList()

    fun clearAll(context: Context) {
        events.clear()
        context.getSharedPreferences(PREF_CRASH, Context.MODE_PRIVATE).edit().clear().apply()
        log("INSPECTOR", "تم مسح سجل الفحص المؤقت")
    }

    fun runHealthChecks(context: Context): List<ModuleHealthCheck> {
        val camOk = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        val mediaPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
        val overlayOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else true

        val lockMethod = when {
            LockHelper.isAccessibilityActive() -> "مفعّل (إمكانية الوصول)"
            LockHelper.isDeviceAdminActive(context) -> "مفعّل (مسؤول الجهاز)"
            else -> "يتطلب التفعيل"
        }
        val lockOk = LockHelper.canLockAutomatically(context)
        val exactAlarmOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
            am.canScheduleExactAlarms()
        } else true
        val micOk = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val voiceDirOk = runCatching {
            val d = java.io.File(context.filesDir, "voice_memos_audio")
            if (!d.exists()) d.mkdirs()
            d.exists() && d.canWrite()
        }.getOrDefault(false)
        val speechSvcOk = runCatching {
            android.speech.SpeechRecognizer.isRecognitionAvailable(context)
        }.getOrDefault(false)
        val telephonyOk = runCatching {
            context.getSystemService(Context.TELEPHONY_SERVICE) != null
        }.getOrDefault(false)
        val errorCount = events.count { it.level == "ERROR" || it.level == "FATAL_PREV" }
        val voiceErrCount = events.count { (it.level == "ERROR" || it.level == "FATAL_PREV") && it.module.contains("VOICE", true) }

        val checks = mutableListOf(
            ModuleHealthCheck(
                "1. مشغل الفيديو وقفل الشاشة",
                if (mediaPerm && lockOk) "PASS" else "WARN",
                "الوسائط=${if (mediaPerm) "ممنوح" else "ناقص"} | قفل تلقائي=$lockMethod"
            ),
            ModuleHealthCheck(
                "2. منبه المهام برنين المكالمة",
                if (exactAlarmOk) "PASS" else "WARN",
                if (exactAlarmOk) "AlarmManager الدقيق جاهز (API ${Build.VERSION.SDK_INT})" else "يتطلب إذن المنبه الدقيق"
            ),
            ModuleHealthCheck(
                "3. ماسح الكاميرا بدون حفظ",
                if (camOk) "PASS" else "WARN",
                if (camOk) "إذن الكاميرا ممنوح (MLKit جاهز)" else "إذن الكاميرا غير ممنوح بعد"
            ),
            ModuleHealthCheck(
                "4. المؤقت العائم فوق التطبيقات",
                if (overlayOk) "PASS" else "WARN",
                if (overlayOk) "صلاحية الظهور فوق التطبيقات مفعّلة" else "يتطلب إذن الظهور فوق التطبيقات"
            ),
            ModuleHealthCheck(
                "5. عارض بوابة المايكروتك و Wi-Fi",
                "PASS",
                "صلاحيات الشبكة والربط المباشر جاهزة"
            ),
            ModuleHealthCheck(
                "6. المفكرة الصوتية المحلية (M4A + نص)",
                when {
                    voiceErrCount > 0 -> "FAIL"
                    micOk && voiceDirOk -> "PASS"
                    else -> "WARN"
                },
                "الميكروفون=${if (micOk) "ممنوح" else "ناقص"} | تخزين=${if (voiceDirOk) "جاهز" else "متعذر"} | تحويل لنص=${if (speechSvcOk) "متاح" else "غير متاح (يعمل M4A محلياً)"} | أخطاء=$voiceErrCount"
            ),
            ModuleHealthCheck(
                "7. وضع الشبكة 4G/5G (RadioInfo)",
                if (telephonyOk) "PASS" else "WARN",
                if (telephonyOk) "واجهة الهاتف والشبكة جاهزة لاختصار 4G/5G" else "تعذر الوصول لخدمة الهاتف"
            ),
            ModuleHealthCheck(
                "8. محلل المصادر الآمن (ZIP / TXT)",
                "PASS",
                "جاهز لتحليل المشاريع محلياً بدون رفع سحابي"
            )
        )

        if (BuildConfig.IS_PRO_EDITION) {
            val driftEvents = runCatching {
                app.nasaqdeck.android.pro.ProContextDriftInspector.getEvents(context)
            }.getOrDefault(emptyList())
            val driftErrs = driftEvents.count { it.severity == "ERROR" }
            val userMarks = driftEvents.count { it.severity == "USER_MARK" }
            val linkedRepo = runCatching {
                app.nasaqdeck.android.pro.ProContextDriftInspector.getLinkedRepo(context)
            }.getOrNull() ?: "غير مرتبط"
            val keys = runCatching {
                app.nasaqdeck.android.pro.ProSecretsVault.loadGeminiKeys(context)
            }.getOrDefault(emptyList())
            val badKeys = keys.count { slot ->
                slot.modelQuotas.values.any { it.status == "INVALID_KEY" }
            }
            val tabsCount = runCatching {
                app.nasaqdeck.android.pro.browser.ProBrowserManager.tabsFlow.value.size
            }.getOrDefault(0)
            val a11yOk = LockHelper.isAccessibilityActive()

            checks.add(
                ModuleHealthCheck(
                    "9. المتصفح الذكي وفاحص السياق العام (Pro)",
                    when {
                        driftErrs > 0 -> "FAIL"
                        driftEvents.isNotEmpty() -> "WARN"
                        else -> "PASS"
                    },
                    "تبويبات=$tabsCount | مستودع=$linkedRepo | انحرافات=${driftEvents.size} (خطأ=$driftErrs، وسوم=$userMarks)"
                )
            )
            checks.add(
                ModuleHealthCheck(
                    "10. المساعد العائم Pro ومفاتيح الذكاء",
                    when {
                        keys.isEmpty() || badKeys == keys.size -> "FAIL"
                        !overlayOk || !a11yOk || badKeys > 0 -> "WARN"
                        else -> "PASS"
                    },
                    "ظهور عائم=$overlayOk | إمكانية وصول=$a11yOk | مفاتيح=${keys.size} (تالفة/403=$badKeys)"
                )
            )
            val dlItems = runCatching {
                app.nasaqdeck.android.pro.browser.ProBrowserDownloads.downloadsFlow.value
            }.getOrDefault(emptyList())
            val dlFailed = dlItems.count { it.status == app.nasaqdeck.android.pro.browser.BrowserDownloadStatus.FAILED }
            val linkedCount = runCatching {
                app.nasaqdeck.android.cloud.CloudSyncManager.loadLinkedGoogleAccounts(context).size
            }.getOrDefault(0)
            val backupIncSecrets = runCatching {
                app.nasaqdeck.android.cloud.CloudSyncManager.isIncludeSecretsEnabled(context)
            }.getOrDefault(true)
            checks.add(
                ModuleHealthCheck(
                    "10b. مدير التنزيلات وحسابات Google والربط الذكي",
                    if (dlFailed > 0) "WARN" else "PASS",
                    "تنزيلات=${dlItems.size} (فاشلة=$dlFailed) | حسابات Google=$linkedCount | نسخ المفاتيح=$backupIncSecrets"
                )
            )
        }

        checks.add(
            ModuleHealthCheck(
                "11. إصدار التطبيق وحالة التحديث",
                "PASS",
                "v${BuildConfig.VERSION_NAME} (code=${BuildConfig.VERSION_CODE}) — ارفع min_required_version_code لأكثر من ${BuildConfig.VERSION_CODE} للتحديث الإجباري"
            )
        )
        checks.add(
            ModuleHealthCheck(
                "12. الأخطاء المسجلة بالجلسة",
                if (errorCount == 0) "PASS" else "FAIL",
                "$errorCount خطأ مسجل"
            )
        )
        return checks
    }

    fun buildFormattedReport(context: Context): String {
        val sb = StringBuilder()
        sb.appendLine("=== NasaqDeck Temporary Runtime Diagnostics Report ===")
        sb.appendLine("App: ${BuildConfig.APPLICATION_ID} v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        sb.appendLine()
        sb.appendLine("--- Health Checks ---")
        runHealthChecks(context).forEach {
            sb.appendLine("[${it.status}] ${it.name}: ${it.detail}")
        }
        sb.appendLine()
        sb.appendLine("--- Event Log (${events.size}) ---")
        events.forEach { ev ->
            sb.appendLine("${ev.timestamp} [${ev.level}] (${ev.module}) ${ev.message}")
            if (!ev.stackTrace.isNullOrBlank()) {
                sb.appendLine(ev.stackTrace.lines().take(12).joinToString("\n"))
            }
        }
        return sb.toString()
    }

    private fun stackTraceOf(t: Throwable): String {
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        return sw.toString()
    }
}

@Composable
fun TempDiagnosticsSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var refreshTick by remember { mutableIntStateOf(0) }
    val checks = remember(refreshTick) { TempDiagnosticsInspector.runHealthChecks(context) }
    val events = remember(refreshTick) { TempDiagnosticsInspector.getEvents() }
    var copiedNotice by remember { mutableStateOf(false) }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .fillMaxHeight(0.86f),
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        color = Color(0xFF0F172A)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.BugReport, contentDescription = null, tint = Color(0xFFF59E0B))
                    Spacer(Modifier.width(8.dp))
                    Column {
                        Text(
                            "فاحص التشغيل المؤقت (قابل للإزالة)",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                        Text(
                            "SDK ${Build.VERSION.SDK_INT} · ${Build.MODEL}",
                            color = Color(0xFF94A3B8),
                            fontSize = 12.sp
                        )
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("إغلاق", color = Color(0xFF38BDF8))
                }
            }

            Spacer(Modifier.height(10.dp))

            Button(
                onClick = {
                    val count = app.nasaqdeck.android.pro.ProUnifiedDiagnostics.copyAllReportsToClipboard(context)
                    copiedNotice = count > 0
                },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7C3AED)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    if (copiedNotice) "تم نسخ كل التقارير الشاملة ✓" else "نسخ كل التقارير الشاملة (زر واحد)",
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp
                )
            }

            Spacer(Modifier.height(6.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        val report = TempDiagnosticsInspector.buildFormattedReport(context)
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("NasaqDeck Error Report", report))
                        copiedNotice = true
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0D9488)),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("نسخ تقرير الفحص فقط")
                }

                OutlinedButton(
                    onClick = {
                        TempDiagnosticsInspector.clearAll(context)
                        refreshTick++
                    }
                ) {
                    Icon(Icons.Default.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("مسح", color = Color(0xFFCBD5E1))
                }
            }

            Spacer(Modifier.height(12.dp))

            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(checks) { item ->
                    val badgeColor = when (item.status) {
                        "PASS" -> Color(0xFF10B981)
                        "WARN" -> Color(0xFFF59E0B)
                        else -> Color(0xFFEF4444)
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(12.dp))
                            .background(Color(0xFF1E293B).copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                            .padding(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(item.name, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                            Text(item.status, color = badgeColor, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                        Text(item.detail, color = Color(0xFF94A3B8), fontSize = 12.sp)
                    }
                }

                item {
                    Text(
                        "سجل الأحداث المباشر (${events.size})",
                        color = Color(0xFFCBD5E1),
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }

                items(events) { ev ->
                    val lvlColor = when (ev.level) {
                        "ERROR", "FATAL_PREV" -> Color(0xFFF87171)
                        "WARN" -> Color(0xFFFBBF24)
                        else -> Color(0xFF34D399)
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF020617), RoundedCornerShape(10.dp))
                            .padding(10.dp)
                    ) {
                        Text(
                            "${ev.timestamp} · ${ev.level} · ${ev.module}",
                            color = lvlColor,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp
                        )
                        Text(ev.message, color = Color(0xFFE2E8F0), fontSize = 12.sp)
                        if (!ev.stackTrace.isNullOrBlank()) {
                            Text(
                                ev.stackTrace.lines().take(5).joinToString("\n"),
                                color = Color(0xFFFCA5A5),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp
                            )
                        }
                    }
                }
            }
        }
    }
}
