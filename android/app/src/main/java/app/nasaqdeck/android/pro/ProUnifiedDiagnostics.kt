package app.nasaqdeck.android.pro

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import app.nasaqdeck.android.BuildConfig
import app.nasaqdeck.android.NasaqApplication
import app.nasaqdeck.android.alarm.TaskAlarmScheduler
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.pro.browser.ProBrowserManager
import app.nasaqdeck.android.pro.browser.ProBrowserTraceRecorder
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Comprehensive single-button diagnostics aggregator & AI Browser Task-Gap Auditor.
 * Produces a strictly redacted (zero passwords/tokens) report explaining:
 * 1) OS/Battery/Memory/WebView/Alarm/DND/Network conditions the user might miss
 * 2) Runtime health checks & crashes
 * 3) Humanity Inspector benchmark
 * 4) Browser Agent Task Audit ("لماذا قصّر الوكيل؟ وما الذي لم يفهمه؟")
 * 5) Full Browser Trace + AI Quota Matrix + Floating Assistant Trace
 */
object ProUnifiedDiagnostics {

    private const val PREF_AUDIT = "nasaq_task_auditor_v1"
    private const val KEY_LATEST_AUDIT = "latest_audit_json"

    fun recordTaskAudit(
        context: Context,
        goal: String,
        status: String,
        summary: String,
        stepsExecuted: Int,
        maxSteps: Int,
        visitedUrls: List<String>,
        failureEvents: List<String>,
        quotaIssues: List<String>,
        wasBackgroundKilled: Boolean = false
    ) {
        val prefs = context.getSharedPreferences(PREF_AUDIT, Context.MODE_PRIVATE)
        val obj = JSONObject().apply {
            put("timestamp", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            put("goal", ProAiTraceRecorder.maskSensitive(goal).take(400))
            put("status", status)
            put("summary", ProAiTraceRecorder.maskSensitive(summary).take(320))
            put("stepsExecuted", stepsExecuted)
            put("maxSteps", maxSteps)
            put("wasBackgroundKilled", wasBackgroundKilled)
            put("visitedUrls", JSONArray(visitedUrls.take(20)))
            put("failureEvents", JSONArray(failureEvents.take(25).map { ProAiTraceRecorder.maskSensitive(it) }))
            put("quotaIssues", JSONArray(quotaIssues.take(15).map { ProAiTraceRecorder.maskSensitive(it) }))
        }
        prefs.edit().putString(KEY_LATEST_AUDIT, obj.toString()).apply()
    }

    fun formatExtraEnvironmentReport(context: Context): String {
        val pm = runCatching { context.getSystemService(Context.POWER_SERVICE) as PowerManager }.getOrNull()
        val am = runCatching { context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager }.getOrNull()
        val audio = runCatching { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }.getOrNull()
        val nm = runCatching { context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager }.getOrNull()
        val cm = runCatching { context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager }.getOrNull()

        val batteryExempt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && pm != null) {
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } else true

        val memInfo = ActivityManager.MemoryInfo()
        runCatching { am?.getMemoryInfo(memInfo) }
        val availMb = memInfo.availMem / (1024L * 1024L)
        val totalMb = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) memInfo.totalMem / (1024L * 1024L) else 0L

        val alarmVol = audio?.getStreamVolume(AudioManager.STREAM_ALARM) ?: -1
        val alarmMax = audio?.getStreamMaxVolume(AudioManager.STREAM_ALARM) ?: -1
        val ringerStr = when (audio?.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "SILENT"
            AudioManager.RINGER_MODE_VIBRATE -> "VIBRATE"
            AudioManager.RINGER_MODE_NORMAL -> "NORMAL"
            else -> "UNKNOWN"
        }
        val dndOk = TaskAlarmScheduler.canBypassDnd(context)
        val dndFilter = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && nm != null) {
            when (nm.currentInterruptionFilter) {
                NotificationManager.INTERRUPTION_FILTER_ALL -> "ALL (off)"
                NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "PRIORITY_ONLY"
                NotificationManager.INTERRUPTION_FILTER_NONE -> "TOTAL_SILENCE"
                NotificationManager.INTERRUPTION_FILTER_ALARMS -> "ALARMS_ONLY"
                else -> "UNKNOWN"
            }
        } else "N/A"

        val notifEnabled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && nm != null) {
            nm.areNotificationsEnabled()
        } else true
        val alarmChanImp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            nm.getNotificationChannel(NasaqApplication.CHANNEL_TASK_ALARM)?.importance?.toString() ?: "missing"
        } else "legacy"
        val browserChanImp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            nm.getNotificationChannel(NasaqApplication.CHANNEL_BROWSER_AGENT_STATUS)?.importance?.toString() ?: "missing"
        } else "legacy"

        val exactAlarmOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms()
        } else true

        val overlayOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else true

        val webViewVer = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                android.webkit.WebView.getCurrentWebViewPackage()?.let { "${it.packageName} ${it.versionName}" } ?: "unknown"
            } else "pre-Oreo"
        }.getOrDefault("unavailable")

        val netSummary = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && cm != null) {
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            when {
                caps == null -> "OFFLINE"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ->
                    "WIFI (validated=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)})"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ->
                    "CELLULAR (validated=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)})"
                else -> "OTHER"
            }
        } else "UNKNOWN"

        return buildString {
            appendLine("=== فحوصات النظام الإضافية (Battery / RAM / Alarm / WebView / Network) ===")
            appendLine("• Battery Optimization Exempt: $batteryExempt ${if (!batteryExempt) "⚠ (قد يوقف المتصفح في الخلفية!)" else "✓"}")
            appendLine("• RAM: avail=${availMb}MB / total=${totalMb}MB | lowMemory=${memInfo.lowMemory}")
            appendLine("• Network: $netSummary")
            appendLine("• WebView Engine: $webViewVer")
            appendLine("• Exact Alarms: $exactAlarmOk | Notifications Enabled: $notifEnabled")
            appendLine("• Channel Importance: alarm_v2=$alarmChanImp | browser_agent=$browserChanImp")
            appendLine("• Alarm Stream Volume: $alarmVol/$alarmMax | RingerMode: $ringerStr | DND Bypass: $dndOk | DND Filter: $dndFilter")
            appendLine("• Overlay Permission: $overlayOk | Active Shared Session Messages: ${ProAiStorage.getOrCreateActiveSession(context).messages.size}")
            appendLine("• Open Browser Tabs: ${ProBrowserManager.tabsFlow.value.size}")
        }
    }

    fun formatTaskGapAuditReport(context: Context): String {
        val raw = context.getSharedPreferences(PREF_AUDIT, Context.MODE_PRIVATE).getString(KEY_LATEST_AUDIT, null)
            ?: return "=== مدقق إنجاز المهام (Task Auditor) ===\n(لا توجد مهمة منفّذة لتدقيقها بعد.)\n"
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return ""
        val goal = obj.optString("goal")
        val status = obj.optString("status")
        val summary = obj.optString("summary")
        val steps = obj.optInt("stepsExecuted")
        val maxSteps = obj.optInt("maxSteps")
        val bgKilled = obj.optBoolean("wasBackgroundKilled", false)

        val urls = mutableListOf<String>()
        val uArr = obj.optJSONArray("visitedUrls") ?: JSONArray()
        for (i in 0 until uArr.length()) urls.add(uArr.optString(i))

        val fails = mutableListOf<String>()
        val fArr = obj.optJSONArray("failureEvents") ?: JSONArray()
        for (i in 0 until fArr.length()) fails.add(fArr.optString(i))

        val quotas = mutableListOf<String>()
        val qArr = obj.optJSONArray("quotaIssues") ?: JSONArray()
        for (i in 0 until qArr.length()) quotas.add(qArr.optString(i))

        // Extract meaningful goal keywords to measure coverage
        val keywords = extractGoalKeywords(goal)
        val combinedEvidence = (urls.joinToString(" ") + " " + summary + " " + fails.joinToString(" ")).lowercase(Locale.US)
        val covered = keywords.filter { combinedEvidence.contains(it.lowercase(Locale.US)) }
        val missed = keywords - covered.toSet()
        val coveragePct = if (keywords.isEmpty()) 100 else ((covered.size * 100) / keywords.size)

        // Plain-Arabic root-cause diagnosis
        val causes = mutableListOf<String>()
        if (bgKilled) causes.add("توقف أو أُعيد تشغيل الخدمة بالخلفية أثناء العمل (النظام أزال العملية أو البطارية قيّدتها).")
        if (fails.any { it.contains("TAB_PING_PONG") }) causes.add("دخل الوكيل في حلقة تبديل متكررة بين تبويبين ولم يحفظ ما قرأه في الذاكرة.")
        if (fails.any { it.contains("NON_EDITABLE") || it.contains("NO_EDITABLE") }) causes.add("لم يتعرف على خانة الإدخال المطلوبة (مثلاً role=\"textbox\" أو iframe).")
        if (fails.any { it.contains("SCREEN_UNCHANGED") }) causes.add("نفّذ تمريراً أو نقراً لم يغيّر الصفحة (نهاية الصفحة أو زر مغطى/معطّل).")
        if (fails.any { it.contains("CAPTCHA") || it.contains("HUMAN_HELP") }) causes.add("توقّف بانتظار تحقق بشري أو تسجيل دخول يدوي.")
        if (quotas.isNotEmpty()) causes.add("تأخر أو توقف بسبب حدود الحصة/503/انتهاء المهلة في مفتاح أو نموذج الذكاء.")
        if (steps >= maxSteps) causes.add("وصل للحد الأقصى للخطوات ($maxSteps) قبل إغلاق المهمة.")
        if (status != "COMPLETED" && causes.isEmpty()) causes.add("لم يكتمل الهدف بالكامل ($status) — راجع سجل الخطوات أدناه.")

        return buildString {
            appendLine("=== مدقق إنجاز المهام وفجوات الفهم (Browser Task Auditor) ===")
            appendLine("الوقت: ${obj.optString("timestamp")} | الحالة: $status | الخطوات: $steps/$maxSteps")
            appendLine("الهدف المطلوب: $goal")
            appendLine("الملخص المسجّل: $summary")
            appendLine("نسبة تغطية عناصر المهمة: $coveragePct% (${covered.size}/${keywords.size})")
            if (missed.isNotEmpty()) appendLine("عناصر لم تظهر في المسار/الروابط: ${missed.joinToString(", ")}")
            if (urls.isNotEmpty()) appendLine("الروابط التي زارها: ${urls.distinct().take(12).joinToString(" -> ")}")
            if (causes.isNotEmpty()) {
                appendLine("أسباب التقصير المحتملة:")
                causes.forEachIndexed { idx, c -> appendLine("  ${idx + 1}. $c") }
            }
            if (fails.isNotEmpty()) {
                appendLine("أحداث التعثر المسجّلة (${fails.size}):")
                fails.take(15).forEach { appendLine("  ! $it") }
            }
            if (quotas.isNotEmpty()) {
                appendLine("مشاكل المفاتيح/النماذج (${quotas.size}):")
                quotas.take(8).forEach { appendLine("  * $it") }
            }
        }
    }

    private fun extractGoalKeywords(goal: String): List<String> {
        val g = goal.lowercase(Locale.US)
        val tracked = listOf(
            "github", "render", "aistudio", "vercel", "netlify", "firebase", "supabase",
            "settings", "env", "secret", "token", "deploy", "commit", "repo", "build",
            "login", "signup", "dashboard", "api", "package.json", "server", "سيرفر",
            "سلفر", "إعدادات", "اعدادات", "مستودع", "نشر", "مفتاح", "توكن", "حساب", "تسجيل"
        )
        return tracked.filter { g.contains(it) }.distinct()
    }

    fun buildAllInOneReport(context: Context): String {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        return buildString {
            appendLine("############################################################")
            appendLine("NASAQDECK PRO — التقرير الشامل الموحّد (All-in-One Report)")
            appendLine("App: ${BuildConfig.APPLICATION_ID} v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Generated: $ts")
            appendLine("############################################################")
            appendLine()
            appendLine(formatExtraEnvironmentReport(context))
            appendLine()
            appendLine(formatTaskGapAuditReport(context))
            appendLine()
            appendLine(ProContextDriftInspector.formatReport(context))
            appendLine()
            appendLine(TempDiagnosticsInspector.buildFormattedReport(context))
            appendLine()
            appendLine(ProHumanityInspector.formatCopyableReport(context))
            appendLine()
            appendLine(ProBrowserTraceRecorder.formatReport(context, maxRuns = 4))
            appendLine()
            appendLine(ProAiTraceRecorder.formatReport(context))
        }
    }

    fun copyAllReportsToClipboard(context: Context): Int {
        val text = buildAllInOneReport(context)
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("NasaqDeck All-in-One Report", text))
        return text.length
    }
}
