package app.nasaqdeck.android.pro.browser

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import app.nasaqdeck.android.MainActivity
import app.nasaqdeck.android.NasaqApplication
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.pro.ProAiStorage
import app.nasaqdeck.android.pro.ProContextDriftInspector
import app.nasaqdeck.android.pro.ProGeminiClient
import app.nasaqdeck.android.pro.ProUnifiedDiagnostics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Foreground Service keeping the Built-in AI Browser running autonomously
 * across tabs & websites even after the user minimizes or closes the app.
 * Sends a high-priority Android notification when finished or when human help
 * (CAPTCHA / 2FA OTP) is needed.
 */
class ProBrowserAgentService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var agentJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var activeRunId: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ProBrowserManager.ensureInitialized(applicationContext)
        when (intent?.action) {
            ACTION_STOP -> {
                clearCheckpoint()
                stopActiveTask("تم إيقاف المتصفح الذكي يدوياً.")
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESUME -> {
                val cp = loadCheckpoint()
                val goal = cp?.goal?.ifBlank { ProBrowserManager.agentStateFlow.value.goal }
                    ?: ProBrowserManager.agentStateFlow.value.goal
                if (goal.isNotBlank()) {
                    startForegroundProgress("جاري استكمال المهمة في المتصفح الذكي...")
                    launchAgentLoop(goal, isResume = true, checkpoint = cp)
                }
            }
            ACTION_RUN_TASK -> {
                val goal = intent.getStringExtra(EXTRA_GOAL)?.trim().orEmpty()
                if (goal.isNotBlank()) {
                    clearCheckpoint()
                    startForegroundProgress("بدء تنفيذ المهمة: ${goal.take(40)}")
                    launchAgentLoop(goal, isResume = false, checkpoint = null)
                }
            }
            null -> {
                // OS restarted the service in the background: seamlessly resume from exact saved step!
                val cp = loadCheckpoint()
                if (cp != null && cp.isRunning && cp.goal.isNotBlank()) {
                    TempDiagnosticsInspector.log("PRO_BROWSER_SVC", "Auto-resuming after OS restart at step ${cp.step + 1}")
                    startForegroundProgress("استئناف تلقائي بعد إعادة تشغيل النظام (خطوة ${cp.step + 1})...")
                    launchAgentLoop(cp.goal, isResume = true, checkpoint = cp, wasBackgroundRestart = true)
                } else {
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep checkpoint safe and avoid stopping autonomous task when user swipes app away
        ProBrowserManager.saveTabUrlsSnapshot(applicationContext)
        val cp = loadCheckpoint()
        if (cp != null && cp.isRunning) {
            TempDiagnosticsInspector.log("PRO_BROWSER_SVC", "Task swiped away — preserving checkpoint at step ${cp.step}")
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun acquireWakeLock(forceRenew: Boolean = false) {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nasaqdeck:pro_browser_agent")
            }
            if (wakeLock?.isHeld == true) {
                if (!forceRenew) return
                runCatching { wakeLock?.release() }
            }
            wakeLock?.acquire(45 * 60 * 1000L) // 45 min cap, renewed every 20 steps
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
    }

    private data class AgentCheckpoint(
        val goal: String,
        val step: Int,
        val isRunning: Boolean,
        val lastFeedback: String,
        val visitedTabSummaries: LinkedHashMap<String, String>,
        val recentTabSwitches: List<String>,
        val failureEvents: List<String>,
        val quotaIssues: List<String>
    )

    private fun checkpointPrefs() = getSharedPreferences(PREF_CHECKPOINT, Context.MODE_PRIVATE)

    private fun saveCheckpoint(
        goal: String,
        step: Int,
        isRunning: Boolean,
        lastFeedback: String,
        visitedTabSummaries: Map<String, String>,
        recentTabSwitches: List<String>,
        failureEvents: List<String>,
        quotaIssues: List<String>
    ) {
        runCatching {
            val visitedObj = JSONObject()
            visitedTabSummaries.forEach { (k, v) -> visitedObj.put(k, v) }
            val obj = JSONObject().apply {
                put("goal", goal)
                put("step", step)
                put("isRunning", isRunning)
                put("lastFeedback", lastFeedback.take(1200))
                put("visitedTabs", visitedObj)
                put("recentSwitches", JSONArray(recentTabSwitches.takeLast(8)))
                put("failures", JSONArray(failureEvents.takeLast(25)))
                put("quotaIssues", JSONArray(quotaIssues.takeLast(15)))
                put("updatedAt", System.currentTimeMillis())
            }
            checkpointPrefs().edit().putString(KEY_CHECKPOINT_JSON, obj.toString()).commit()
        }
    }

    private fun loadCheckpoint(): AgentCheckpoint? {
        val raw = checkpointPrefs().getString(KEY_CHECKPOINT_JSON, null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            val visited = LinkedHashMap<String, String>()
            o.optJSONObject("visitedTabs")?.let { vo ->
                val it = vo.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    visited[k] = vo.optString(k, "")
                }
            }
            val switches = mutableListOf<String>()
            o.optJSONArray("recentSwitches")?.let { arr ->
                for (i in 0 until arr.length()) switches.add(arr.optString(i, ""))
            }
            val failures = mutableListOf<String>()
            o.optJSONArray("failures")?.let { arr ->
                for (i in 0 until arr.length()) failures.add(arr.optString(i, ""))
            }
            val quotas = mutableListOf<String>()
            o.optJSONArray("quotaIssues")?.let { arr ->
                for (i in 0 until arr.length()) quotas.add(arr.optString(i, ""))
            }
            AgentCheckpoint(
                goal = o.optString("goal", ""),
                step = o.optInt("step", 0),
                isRunning = o.optBoolean("isRunning", false),
                lastFeedback = o.optString("lastFeedback", ""),
                visitedTabSummaries = visited,
                recentTabSwitches = switches,
                failureEvents = failures,
                quotaIssues = quotas
            )
        }.getOrNull()
    }

    private fun clearCheckpoint() {
        checkpointPrefs().edit().remove(KEY_CHECKPOINT_JSON).apply()
    }

    private fun openBrowserPendingIntent(): PendingIntent {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_module", "pro_browser")
        }
        return PendingIntent.getActivity(
            this,
            5101,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun stopPendingIntent(): PendingIntent {
        val stopIntent = Intent(this, ProBrowserAgentService::class.java).apply {
            action = ACTION_STOP
        }
        return PendingIntent.getService(
            this,
            5102,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun startForegroundProgress(contentText: String) {
        val notif = NotificationCompat.Builder(this, NasaqApplication.CHANNEL_BROWSER_AGENT_STATUS)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle("متصفح نَسَق دِك الذكي يعمل بالخلفية")
            .setContentText(contentText)
            .setOngoing(true)
            .setContentIntent(openBrowserPendingIntent())
            .addAction(android.R.drawable.ic_media_pause, "إيقاف", stopPendingIntent())
            .build()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        ServiceCompat.startForeground(this, NOTIF_PROGRESS_ID, notif, fgsType)
    }

    private fun updateProgressNotification(step: Int, maxSteps: Int, text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = NotificationCompat.Builder(this, NasaqApplication.CHANNEL_BROWSER_AGENT_STATUS)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle("متصفح نَسَق دِك الذكي (خطوة $step/$maxSteps)")
            .setContentText(text.take(90))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(maxSteps, step, false)
            .setContentIntent(openBrowserPendingIntent())
            .addAction(android.R.drawable.ic_media_pause, "إيقاف", stopPendingIntent())
            .build()
        nm.notify(NOTIF_PROGRESS_ID, notif)
    }

    private fun sendCompletionAlert(title: String, message: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = NotificationCompat.Builder(this, NasaqApplication.CHANNEL_BROWSER_AGENT_ALERTS)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(message.take(180))
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openBrowserPendingIntent())
            .build()
        nm.notify(NOTIF_ALERT_ID, notif)
    }

    private fun stopActiveTask(reason: String) {
        agentJob?.cancel()
        releaseWakeLock()
        activeRunId?.let {
            ProBrowserTraceRecorder.recordNotice(applicationContext, it, 0, "STOPPED", reason)
            ProBrowserTraceRecorder.finishRun(applicationContext, it, "CANCELLED", reason)
            activeRunId = null
        }
        ProBrowserManager.updateAgentState {
            it.copy(status = BrowserAgentRunStatus.CANCELLED, statusMessage = reason, pauseReason = null)
        }
        ProBrowserManager.appendChat(BrowserChatEntry(role = "system", text = reason))
    }

    private fun launchAgentLoop(
        goal: String,
        isResume: Boolean,
        checkpoint: AgentCheckpoint? = null,
        wasBackgroundRestart: Boolean = false
    ) {
        agentJob?.cancel()
        acquireWakeLock(forceRenew = true)

        val maxSteps = 100
        val startStep = if (isResume && checkpoint != null && checkpoint.step in 1 until maxSteps) {
            checkpoint.step + 1
        } else 1

        if (!isResume) {
            ProBrowserManager.appendChat(BrowserChatEntry(role = "user", text = goal))
        } else if (wasBackgroundRestart) {
            ProBrowserManager.appendChat(BrowserChatEntry(role = "system", text = "↻ تم استئناف المهمة تلقائياً بعد إعادة تشغيل النظام من الخطوة $startStep/$maxSteps."))
        } else {
            ProBrowserManager.appendChat(BrowserChatEntry(role = "system", text = "▶ تم استكمال المهمة من الخطوة $startStep/$maxSteps."))
        }

        val startUrl = ProBrowserManager.getActiveTabInfo()?.url.orEmpty()
        val runId = ProBrowserTraceRecorder.startRun(applicationContext, goal, startUrl)
        activeRunId = runId

        ProBrowserManager.updateAgentState {
            BrowserAgentUiState(
                status = BrowserAgentRunStatus.RUNNING,
                statusMessage = "جاري فحص الصفحة والتخطيط...",
                goal = goal,
                currentStep = startStep,
                maxSteps = maxSteps
            )
        }

        val inspectOnly = isInspectOnlyIntent(goal)
        val followUpTask = isResume || isFollowUpGoal(goal)
        val runStartChatSize = ProBrowserManager.chatFlow.value.size

        agentJob = serviceScope.launch {
            var lastFeedback = when {
                isResume && checkpoint != null && checkpoint.lastFeedback.isNotBlank() ->
                    checkpoint.lastFeedback + " | [تم الاستكمال من الخطوة $startStep من الصفحة الحالية]"
                isResume -> "تم حل التحقق من قبل المستخدم — واصل تنفيذ المهمة من الصفحة الحالية."
                else -> ""
            }
            var finalStatus = "MAX_STEPS"
            var finalSummary = "انتهى الحد الأقصى للخطوات ($maxSteps)."
            var lastUrl = ""
            var lastActionFailed = false
            var lastRealDomActionFailed = false
            var consecutiveFillErrors = 0
            var hadRealDomSuccessAfterFail = false
            var unchangedScrollStreak = 0
            var lastScrollDir = ""
            val recentTabSwitches = ArrayDeque<String>().apply {
                checkpoint?.recentTabSwitches?.forEach { if (it.isNotBlank()) addLast(it) }
            }
            val visitedTabSummaries = LinkedHashMap<String, String>().apply {
                checkpoint?.visitedTabSummaries?.let { putAll(it) }
            }
            val failureEvents = mutableListOf<String>().apply {
                checkpoint?.failureEvents?.let { addAll(it) }
            }
            val quotaIssues = mutableListOf<String>().apply {
                checkpoint?.quotaIssues?.let { addAll(it) }
            }
            var lastExecutedStep = startStep - 1
            var blockedSwitchInRow = 0
            var lastActionSig = ""
            var repeatedActionStreak = 0
            var lastFillFailSig = ""
            var repeatedFillFailStreak = 0
            var consecutiveWaitStreak = 0
            var totalWaitCount = 0
            var copilotDelegationWarned = false
            val recentClickLabels = ArrayDeque<String>()

            try {
                for (step in startStep..maxSteps) {
                    lastExecutedStep = step
                    if (step % 20 == 0) acquireWakeLock(forceRenew = true)

                    val activeTabId = ProBrowserManager.getActiveTabId()
                    ProBrowserManager.updateAgentState {
                        it.copy(currentStep = step, maxSteps = maxSteps, statusMessage = "خطوة $step/$maxSteps: قراءة الصفحة...")
                    }
                    updateProgressNotification(step, maxSteps, "قراءة الصفحة والتخطيط...")
                    saveCheckpoint(goal, step, true, lastFeedback, visitedTabSummaries, recentTabSwitches.toList(), failureEvents, quotaIssues)
                    ProBrowserManager.saveTabUrlsSnapshot(applicationContext)

                    ProBrowserManager.waitForLoadIdle(activeTabId, 5000L)
                    // Fast DOM-only mode on routine continuation steps; capture screenshot only on step 1, inspect-only, or failures
                    val curUrlPreview = ProBrowserManager.getActiveTabInfo()?.url.orEmpty()
                    val urlChanged = curUrlPreview != lastUrl
                    val needShot = ProAiStorage.isIncludeScreenshot(applicationContext) &&
                        (step == startStep || inspectOnly || lastActionFailed || (urlChanged && step <= startStep + 1))
                    val dom = ProBrowserManager.captureDomSnapshot(
                        activeTabId,
                        includeScreenshot = needShot
                    )
                    lastUrl = dom.url
                    visitedTabSummaries[dom.tabId] = "${dom.title.take(45)} (${dom.url.take(80)})" +
                        if (dom.elementCount > 0) " [${dom.elementCount} عنصر]" else ""
                    ProContextDriftInspector.observeContext(
                        context = applicationContext,
                        goal = goal,
                        currentUrl = dom.url,
                        visitedUrls = visitedTabSummaries.values.toList()
                    )

                    // Stop immediately if Google blocks embedded WebView login (saves quota & gives honest Chrome fallback)
                    if (ProBrowserManager.isGoogleSignInRejectedUrl(dom.url)) {
                        val msg = "حظرت Google تسجيل الدخول داخل المتصفح المدمج (سياسة أمان WebView / GSI). اضغط «فتح في Chrome» بالبنر العلوي وسجّل دخولك هناك مع الدائرة العائمة، أو استخدم مفتاح API / موقعاً آخر هنا."
                        ProContextDriftInspector.recordEvent(
                            applicationContext, "GSI_BLOCK_LOOP", "ERROR", dom.url, goal,
                            "تم إيقاف المهمة فوراً عند صفحة حظر تسجيل دخول Google (${dom.url})."
                        )
                        ProBrowserTraceRecorder.recordNotice(applicationContext, runId, step, "GOOGLE_WEBVIEW_BLOCK", dom.url)
                        ProBrowserManager.appendChat(BrowserChatEntry(role = "system", text = "⚠ $msg", stepIndex = step))
                        ProBrowserManager.updateAgentState {
                            it.copy(
                                status = BrowserAgentRunStatus.PAUSED_USER_HELP,
                                statusMessage = "Google حظرت WebView — افتحه في Chrome",
                                pauseReason = msg
                            )
                        }
                        sendCompletionAlert("⚠ تسجيل دخول Google يتطلب Chrome", msg)
                        finalStatus = "PAUSED_USER_HELP"
                        finalSummary = msg
                        break
                    }

                    // Smart safety pause if CAPTCHA / 2FA OTP appears (don't waste quota retrying!)
                    if ((dom.hasCaptcha || dom.hasOtp) && !isResume) {
                        val what = if (dom.hasCaptcha) "تحقق بشري (CAPTCHA)" else "رمز تحقق ثنائي (OTP / 2FA)"
                        val msg = "الموقع طلب $what في صفحة ${dom.title.take(40)}. افتح المتصفح، أكمل التحقق يدوياً ثم اضغط «متابعة»."
                        ProBrowserTraceRecorder.recordNotice(applicationContext, runId, step, "HUMAN_HELP", what)
                        ProBrowserManager.appendChat(BrowserChatEntry(role = "system", text = "⏸ $msg", stepIndex = step))
                        ProBrowserManager.updateAgentState {
                            it.copy(
                                status = BrowserAgentRunStatus.PAUSED_USER_HELP,
                                statusMessage = "ينتظر تدخلك: $what",
                                pauseReason = msg
                            )
                        }
                        sendCompletionAlert("⏸ متصفح نَسَق دِك ينتظر تدخلك", msg)
                        finalStatus = "PAUSED_USER_HELP"
                        finalSummary = msg
                        break
                    }

                    val apiKey = ProAiStorage.getApiKey(applicationContext)
                    if (apiKey.isBlank()) {
                        val msg = "⚠ لم يتم إضافة مفتاح Gemini API بعد. أضفه من شاشة المساعد Pro ثم أعد المحاولة."
                        ProBrowserManager.appendChat(BrowserChatEntry(role = "system", text = msg))
                        ProBrowserManager.updateAgentState {
                            it.copy(status = BrowserAgentRunStatus.FAILED, statusMessage = msg)
                        }
                        sendCompletionAlert("⚠ توقف المتصفح الذكي", msg)
                        finalStatus = "NO_API_KEY"
                        finalSummary = msg
                        break
                    }

                    val preferredModel = ProAiStorage.getSelectedModel(applicationContext)
                    val loopWarn = ProBrowserTraceRecorder.getLoopWarning()
                    val stepPrompt = buildString {
                        appendLine("=== طلب المستخدم الحالي (نفّذه حرفياً — ممنوع العمل على مشروع آخر) ===")
                        appendLine(goal)
                        appendLine("التبويب النشط الآن: ${dom.title.take(55)} | ${dom.url.take(90)}")
                        appendLine("الخطوة الحالية: $step من $maxSteps")
                        if (visitedTabSummaries.size >= 2) {
                            appendLine("التبويبات التي تمت زيارتها بالفعل (لا ترجع لها إلا لضرورة قصوى):")
                            visitedTabSummaries.entries.forEach { (tid, desc) ->
                                appendLine("  - $tid: $desc")
                            }
                        }
                        if (lastFeedback.isNotBlank()) appendLine("نتيجة الخطوة السابقة: $lastFeedback")
                        if (!loopWarn.isNullOrBlank()) appendLine(loopWarn)
                    }

                    // For a fresh request that names its own topic/project, never poison the AI with stale failed turns from an earlier unrelated task!
                    val allChats = ProBrowserManager.chatFlow.value
                    val scopedChat = if (followUpTask) {
                        allChats.takeLast(4)
                    } else {
                        allChats.drop(runStartChatSize.coerceAtMost(allChats.size)).takeLast(4)
                    }

                    ProBrowserManager.updateAgentState {
                        it.copy(statusMessage = "خطوة $step/$maxSteps: تحليل Gemini...")
                    }
                    val tAi = System.currentTimeMillis()
                    val aiResp = ProGeminiClient.sendBrowserTurn(
                        context = applicationContext,
                        apiKey = apiKey,
                        preferredModel = preferredModel,
                        userGoalPrompt = stepPrompt,
                        dom = dom,
                        workingMemory = ProBrowserManager.memoryFlow.value,
                        recentChat = scopedChat,
                        inspectOnly = inspectOnly
                    )
                    val aiMs = System.currentTimeMillis() - tAi

                    if (!aiResp.ok) {
                        val err = aiResp.errorMessage ?: "خطأ غير معروف في Gemini"
                        if (aiResp.needsKeyReplacement) quotaIssues.add("S$step: $err") else failureEvents.add("S$step API: $err")
                        ProBrowserTraceRecorder.recordNotice(
                            applicationContext,
                            runId,
                            step,
                            if (aiResp.needsKeyReplacement) "KEY_QUOTA" else "API_ERROR",
                            err
                        )
                        ProBrowserManager.appendChat(BrowserChatEntry(role = "system", text = "⚠ خطأ بالخطوة $step: $err"))
                        ProBrowserManager.updateAgentState {
                            it.copy(status = BrowserAgentRunStatus.FAILED, statusMessage = "توقف: $err")
                        }
                        sendCompletionAlert("⚠ توقف المتصفح الذكي", "تعذر إكمال المهمة في الخطوة $step: ${err.take(120)}")
                        finalStatus = "API_ERROR"
                        finalSummary = err
                        break
                    }

                    ProBrowserTraceRecorder.recordStepMeta(
                        context = applicationContext,
                        runId = runId,
                        step = step,
                        tabId = dom.tabId,
                        url = dom.url,
                        title = dom.title,
                        domScanMs = dom.scanDurationMs,
                        aiLatencyMs = aiMs,
                        elementCount = dom.elementCount,
                        hasScreenshot = dom.screenshotBase64 != null,
                        domHash = dom.domHash,
                        modelUsed = aiResp.usedModel.ifBlank { preferredModel },
                        consoleErrors = dom.consoleErrors,
                        httpError = dom.httpError,
                        replyText = aiResp.replyText,
                        usedProvider = aiResp.usedProvider,
                        usedKeyLabel = aiResp.usedKeyLabel,
                        promptChars = aiResp.promptChars,
                        screenshotKb = aiResp.screenshotKb,
                        attempts = aiResp.attempts
                    )

                    if (aiResp.quotaNotices.isNotEmpty()) {
                        quotaIssues.addAll(aiResp.quotaNotices.distinct().take(3).map { "S$step: $it" })
                        ProBrowserManager.appendChat(
                            BrowserChatEntry(
                                role = "system",
                                text = aiResp.quotaNotices.distinct().take(3).joinToString("\n"),
                                stepIndex = step
                            )
                        )
                    }

                    val rawActions = aiResp.actions
                    // Hard safety guard: if user explicitly requested inspect-only / no-execution, block all actions and answer immediately!
                    if (inspectOnly) {
                        val reply = aiResp.replyText.ifBlank { "قرأت الصفحة الحالية: ${dom.title} (${dom.url}). أخبرني ماذا تريدني أن أفعل فيها." }
                        ProBrowserManager.appendChat(BrowserChatEntry(role = "assistant", text = reply, stepIndex = step))
                        ProBrowserManager.updateAgentState {
                            it.copy(status = BrowserAgentRunStatus.COMPLETED, statusMessage = "✅ تم الفحص والشرح بدون تنفيذ")
                        }
                        sendCompletionAlert("✅ شرح الصفحة جاهز", reply.take(140))
                        finalStatus = "COMPLETED"
                        finalSummary = reply
                        break
                    }

                    val actions = rawActions
                    if (actions.isEmpty()) {
                        val reply = aiResp.replyText.ifBlank { "اكتملت المهمة في المتصفح الذكي." }
                        ProBrowserManager.appendChat(BrowserChatEntry(role = "assistant", text = reply, stepIndex = step))
                        ProBrowserManager.updateAgentState {
                            it.copy(status = BrowserAgentRunStatus.COMPLETED, statusMessage = "✅ مكتمل: ${reply.take(60)}")
                        }
                        sendCompletionAlert("✅ اكتملت المهمة في متصفح نَسَق دِك!", reply)
                        finalStatus = "COMPLETED"
                        finalSummary = reply
                        break
                    }

                    val logs = mutableListOf<String>()
                    var stopNow = false
                    var pausedForHelp = false

                    for (act in actions) {
                        val aType = act.type.lowercase().trim()
                        if (aType == "done") {
                            val copilotDoneWithoutRead = (aiResp.replyText + " " + act.text.orEmpty()).let {
                                it.contains("كوبايليت") || it.contains("copilot", ignoreCase = true)
                            } && totalWaitCount >= 3
                            // Hard anti-hallucination guard: never allow claiming completion right after repeated failed fills or passive wait loops!
                            if (consecutiveFillErrors >= 2 || copilotDoneWithoutRead || (lastRealDomActionFailed && !hadRealDomSuccessAfterFail && failureEvents.isNotEmpty())) {
                                val failHint = when {
                                    copilotDoneWithoutRead -> "انتظرت جلسة Copilot ($totalWaitCount مرة) دون قراءة الملفات مباشرة"
                                    else -> failureEvents.takeLast(2).joinToString(" | ").ifBlank { "فشل الإدخال/النقر" }
                                }
                                ProContextDriftInspector.recordEvent(
                                    applicationContext, "UNVERIFIED_DONE", "ERROR", dom.url, goal,
                                    "تم منع إعلان النجاح غير المُثبت: $failHint"
                                )
                                val honestMsg = "⚠ تعذر إكمال المهمة فعلياً — تم منع الإعلان غير المثبت عن النجاح ($failHint). يرجى فتح الصفحة أو توجيه الوكيل لقراءة الملفات مباشرة."
                                ProBrowserTraceRecorder.recordNotice(applicationContext, runId, step, "HALLUCINATED_DONE_BLOCKED", failHint)
                                ProBrowserManager.appendChat(BrowserChatEntry(role = "system", text = honestMsg, stepIndex = step))
                                ProBrowserManager.updateAgentState {
                                    it.copy(
                                        status = BrowserAgentRunStatus.PAUSED_USER_HELP,
                                        statusMessage = "توقف: لم تكتمل المهمة فعلياً",
                                        pauseReason = honestMsg
                                    )
                                }
                                sendCompletionAlert("⚠ لم تكتمل المهمة في متصفح نَسَق دِك", honestMsg)
                                finalStatus = "PAUSED_USER_HELP"
                                finalSummary = honestMsg
                                pausedForHelp = true
                                stopNow = true
                                break
                            }
                            val summary = act.text?.takeIf { it.isNotBlank() } ?: aiResp.replyText.ifBlank { "تم تنفيذ كامل المهمة بنجاح." }
                            ProBrowserTraceRecorder.recordAction(
                                applicationContext, runId, step, "done", act.label.ifBlank { "إنهاء المهمة" },
                                true, "OK", "DONE", 0L, dom.domHash, dom.domHash, details = summary
                            )
                            logs.add("✓ تم الإنجاز")
                            ProBrowserManager.appendChat(
                                BrowserChatEntry(role = "assistant", text = summary, stepIndex = step, executionLog = logs.joinToString(" | "))
                            )
                            ProBrowserManager.updateAgentState {
                                it.copy(status = BrowserAgentRunStatus.COMPLETED, statusMessage = "✅ مكتمل")
                            }
                            sendCompletionAlert("✅ اكتملت المهمة في متصفح نَسَق دِك!", summary)
                            finalStatus = "COMPLETED"
                            finalSummary = summary
                            stopNow = true
                            break
                        }
                        if (aType == "need_user_help") {
                            val reason = act.text?.takeIf { it.isNotBlank() } ?: act.label.ifBlank { "الموقع يتطلب تدخلك اليدوي." }
                            ProBrowserTraceRecorder.recordNotice(applicationContext, runId, step, "USER_HELP", reason)
                            ProBrowserManager.appendChat(
                                BrowserChatEntry(role = "system", text = "⏸ $reason", stepIndex = step)
                            )
                            ProBrowserManager.updateAgentState {
                                it.copy(
                                    status = BrowserAgentRunStatus.PAUSED_USER_HELP,
                                    statusMessage = "ينتظر تدخلك",
                                    pauseReason = reason
                                )
                            }
                            sendCompletionAlert("⏸ متصفح نَسَق دِك ينتظر تدخلك", reason)
                            finalStatus = "PAUSED_USER_HELP"
                            finalSummary = reason
                            pausedForHelp = true
                            stopNow = true
                            break
                        }

                        updateProgressNotification(step, maxSteps, act.label.ifBlank { act.type })

                        // Hard Repo-Duplication Guard: block creating a NEW GitHub repo when an existing linked repo is already in session
                        if (aType in setOf("navigate_url", "open_tab", "click")) {
                            val (risky, riskReason) = ProContextDriftInspector.isNewRepoCreationRisk(
                                applicationContext, goal, act.url.orEmpty(), act.label
                            )
                            if (risky) {
                                ProContextDriftInspector.recordEvent(
                                    applicationContext, "REPO_DUPLICATION_RISK", "ERROR", dom.url, goal,
                                    riskReason ?: "محاولة إنشاء مستودع جديد مع وجود مستودع مرتبط"
                                )
                                val blockMsg = "⛔ تم منع إنشاء مستودع GitHub جديد: ${riskReason.orEmpty()}. استمر داخل المستودع المرتبط أو اطلب صراحةً «أنشئ مستودعاً جديداً»."
                                ProBrowserTraceRecorder.recordAction(
                                    applicationContext, runId, step, aType, act.label.ifBlank { act.url.orEmpty() },
                                    false, "REPO_DUPLICATION_BLOCKED", "GUARD", 0L, dom.domHash, dom.domHash,
                                    details = riskReason.orEmpty()
                                )
                                logs.add(blockMsg)
                                ProBrowserManager.appendChat(BrowserChatEntry(role = "system", text = "⏸ $blockMsg", stepIndex = step))
                                ProBrowserManager.updateAgentState {
                                    it.copy(
                                        status = BrowserAgentRunStatus.PAUSED_USER_HELP,
                                        statusMessage = "مُنع إنشاء مستودع جديد مكرر",
                                        pauseReason = blockMsg
                                    )
                                }
                                sendCompletionAlert("⛔ حارس منع تكرار المستودع", blockMsg)
                                finalStatus = "PAUSED_USER_HELP"
                                finalSummary = blockMsg
                                pausedForHelp = true
                                stopNow = true
                                break
                            }
                        }

                        // Hard Copilot-delegation & excessive wait_ms circuit breaker (stops 24x wait loops like B-26070f!)
                        if (aType == "wait_ms") {
                            consecutiveWaitStreak++
                            totalWaitCount++
                            val waitingForCopilot = (act.label + " " + aiResp.replyText).let {
                                it.contains("كوبايليت") || it.contains("copilot", ignoreCase = true)
                            }
                            if (waitingForCopilot && !copilotDelegationWarned) {
                                copilotDelegationWarned = true
                                ProContextDriftInspector.recordEvent(
                                    applicationContext, "COPILOT_DELEGATION", "WARN", dom.url, goal,
                                    "حاول الوكيل انتظار GitHub Copilot بدلاً من قراءة الملفات مباشرة من DOM."
                                )
                            }
                            if (consecutiveWaitStreak >= 3 || (waitingForCopilot && consecutiveWaitStreak >= 2)) {
                                ProContextDriftInspector.recordEvent(
                                    applicationContext, "EXCESSIVE_WAIT_LOOP", "ERROR", dom.url, goal,
                                    "تكرّر الانتظار wait_ms $consecutiveWaitStreak مرات متتالية (الإجمالي=$totalWaitCount) دون تقدم."
                                )
                                val waitStopMsg = if (waitingForCopilot) {
                                    "⛔ تم إيقاف انتظار GitHub Copilot — يجب قراءة ملفات المستودع مباشرة من روابط الملفات وليس انتظار مساعد ذكاء خارجي. وجّه الوكيل لفتح الملف المطلوب مباشرة."
                                } else {
                                    "⛔ تم إيقاف حلقة الانتظار المتكرر (wait_ms × $consecutiveWaitStreak) لأن الصفحة لم تتغير. راجع التبويب الحالي أو أعطِ توجيهاً مباشراً."
                                }
                                ProBrowserTraceRecorder.recordAction(
                                    applicationContext, runId, step, "wait_ms", act.label.ifBlank { "wait_ms" },
                                    false, "WAIT_LOOP_BLOCKED", "BREAKER", 0L, dom.domHash, dom.domHash,
                                    details = "streak=$consecutiveWaitStreak total=$totalWaitCount copilot=$waitingForCopilot"
                                )
                                logs.add(waitStopMsg)
                                ProBrowserManager.appendChat(BrowserChatEntry(role = "system", text = "⏸ $waitStopMsg", stepIndex = step))
                                ProBrowserManager.updateAgentState {
                                    it.copy(
                                        status = BrowserAgentRunStatus.PAUSED_USER_HELP,
                                        statusMessage = "توقف: حلقة انتظار متكرر",
                                        pauseReason = waitStopMsg
                                    )
                                }
                                sendCompletionAlert("⏸ أُوقفت حلقة الانتظار المتكرر", waitStopMsg)
                                finalStatus = "PAUSED_USER_HELP"
                                finalSummary = waitStopMsg
                                pausedForHelp = true
                                stopNow = true
                                break
                            }
                        } else if (aType != "save_memory") {
                            consecutiveWaitStreak = 0
                        }

                        // Hard anti-scroll-loop breaker: if scrolling same direction stayed stuck twice, jump to top and warn model
                        var effectiveAct = act
                        var loopJumpNote = ""
                        if (aType == "scroll") {
                            val reqDir = (act.direction ?: "down").lowercase().trim()
                            if (reqDir == lastScrollDir && unchangedScrollStreak >= 2) {
                                effectiveAct = act.copy(direction = "top", label = "كسر حلقة التمرير والرجوع لأعلى الصفحة")
                                unchangedScrollStreak = 0
                                lastScrollDir = "top"
                                loopJumpNote = " [كُسر تكرار التمرير: رجع لأعلى الصفحة لأنك وصلت للنهاية — ابحث عن الزر في الأعلى أو انقره بالاسم!]"
                            } else {
                                lastScrollDir = reqDir
                            }
                        } else if (aType != "wait_ms") {
                            unchangedScrollStreak = 0
                            lastScrollDir = ""
                        }

                        // Hard anti-tab-ping-pong circuit breaker (stops GitHub <-> Render infinite loop)
                        if (aType == "switch_tab") {
                            val targetId = act.tabId.orEmpty().trim()
                            val projected = recentTabSwitches.toMutableList().apply {
                                if (targetId.isNotBlank()) add(targetId)
                            }
                            val tail4 = projected.takeLast(4)
                            val oscillating = tail4.size == 4 && tail4.toSet().size == 2 &&
                                tail4[0] == tail4[2] && tail4[1] == tail4[3]
                            if (oscillating || blockedSwitchInRow >= 2) {
                                blockedSwitchInRow++
                                val blockMsg = "⛔ تم منع التبديل المتكرر للتبويب ($targetId) لكسر حلقة التنقل اللانهائية بين تبويبين! ابقَ في التبويب الحالي (${dom.tabId}) ونفّذ الإجراء مباشرة (Settings/Save/Deploy) أو استدعِ done/need_user_help."
                                logs.add(blockMsg)
                                ProBrowserTraceRecorder.recordAction(
                                    applicationContext, runId, step, "switch_tab", act.label.ifBlank { targetId },
                                    false, "TAB_PING_PONG_BLOCKED", "BREAKER", 0L, dom.domHash, dom.domHash,
                                    details = targetId
                                )
                                TempDiagnosticsInspector.logWarn("PRO_BROWSER_ACT", "Blocked tab ping-pong S$step -> $targetId")
                                if (blockedSwitchInRow >= 3) {
                                    val helpMsg = "توقف المتصفح الذكي لتجنب حلقة تبديل متكررة بين تبويبين. راجع التبويب المفتوح حالياً وأعطني توجيهاً مباشراً لإكمال الخطوة."
                                    ProBrowserManager.appendChat(BrowserChatEntry(role = "system", text = "⏸ $helpMsg", stepIndex = step))
                                    ProBrowserManager.updateAgentState {
                                        it.copy(status = BrowserAgentRunStatus.PAUSED_USER_HELP, statusMessage = "توقف: حلقة تبديل تبويبات", pauseReason = helpMsg)
                                    }
                                    sendCompletionAlert("⏸ متصفح نَسَق دِك ينتظر توجيهك", helpMsg)
                                    finalStatus = "PAUSED_USER_HELP"
                                    finalSummary = helpMsg
                                    pausedForHelp = true
                                    stopNow = true
                                }
                                break
                            }
                            if (targetId.isNotBlank()) {
                                recentTabSwitches.addLast(targetId)
                                while (recentTabSwitches.size > 6) recentTabSwitches.removeFirst()
                            }
                        } else if (aType !in setOf("wait_ms", "save_memory")) {
                            blockedSwitchInRow = 0
                        }

                        // Hard anti-repeat-click circuit breaker (stops Run x6 / close x3 / GitHub blob re-click loops!)
                        val curBlobFile = if (dom.url.contains("github.com/") && dom.url.contains("/blob/")) {
                            dom.url.substringBefore('?').substringBefore('#').substringAfterLast('/').lowercase()
                        } else ""
                        val clickingSameBlobFile = aType == "click" && curBlobFile.length >= 3 &&
                            effectiveAct.label.lowercase().contains(curBlobFile)
                        if (clickingSameBlobFile) {
                            val note = "⛔ الملف «$curBlobFile» مفتوح حالياً بالفعل! اقرأ محتواه من VISIBLE_PAGE_TEXT أو انتقل لإجراء آخر ولا تضغط عليه مجدداً."
                            logs.add(note)
                            ProBrowserTraceRecorder.recordAction(
                                applicationContext, runId, step, "click", effectiveAct.label.ifBlank { curBlobFile },
                                false, "ALREADY_ON_FILE_BLOCKED", "BREAKER", 0L, dom.domHash, dom.domHash,
                                details = dom.url
                            )
                            break
                        }

                        val currentActionSig = if (aType == "click") {
                            "click:${effectiveAct.elId ?: -1}:${effectiveAct.label.trim().lowercase().take(28)}"
                        } else {
                            ""
                        }
                        if (currentActionSig.isNotBlank() && currentActionSig == lastActionSig) {
                            repeatedActionStreak++
                            if (repeatedActionStreak >= 3) {
                                val repMsg = "⛔ تم إيقاف تكرار نفس النقرة (${effectiveAct.label.ifBlank { aType }}) ${repeatedActionStreak} مرات متتالية بدون تقدم! إذا ظهرت نافذة ترقية مدفوعة أو زر معطّل، افتح المتصفح للتدخل يدوياً أو وجّه الوكيل لطريقة بديلة."
                                logs.add(repMsg)
                                ProBrowserTraceRecorder.recordAction(
                                    applicationContext, runId, step, effectiveAct.type, effectiveAct.label.ifBlank { aType },
                                    false, "REPEAT_CLICK_BLOCKED", "BREAKER", 0L, dom.domHash, dom.domHash,
                                    details = currentActionSig
                                )
                                ProBrowserManager.appendChat(BrowserChatEntry(role = "system", text = "⏸ $repMsg", stepIndex = step))
                                ProBrowserManager.updateAgentState {
                                    it.copy(
                                        status = BrowserAgentRunStatus.PAUSED_USER_HELP,
                                        statusMessage = "توقف: تكرار نقرة بدون تقدم",
                                        pauseReason = repMsg
                                    )
                                }
                                sendCompletionAlert("⏸ متصفح نَسَق دِك أوقف تكرار النقرة", repMsg)
                                finalStatus = "PAUSED_USER_HELP"
                                finalSummary = repMsg
                                pausedForHelp = true
                                stopNow = true
                                break
                            }
                        } else if (currentActionSig.isNotBlank()) {
                            lastActionSig = currentActionSig
                            repeatedActionStreak = 1
                        } else if (aType !in setOf("wait_ms", "save_memory")) {
                            lastActionSig = ""
                            repeatedActionStreak = 0
                        }

                        // Hard A↔B click oscillation breaker (fixes 17x backtracks like Artifacts ↔ visibility Preview!)
                        if (aType == "click") {
                            val normLabel = effectiveAct.label.trim().lowercase().take(28).ifBlank { "el#${effectiveAct.elId ?: -1}" }
                            val projectedClicks = recentClickLabels.toMutableList().apply { add(normLabel) }
                            val tail4 = projectedClicks.takeLast(4)
                            val isAbPingPong = tail4.size == 4 && tail4.toSet().size == 2 &&
                                tail4[0] == tail4[2] && tail4[1] == tail4[3]
                            val freqInLast6 = projectedClicks.takeLast(6).count { it == normLabel }
                            if (isAbPingPong || freqInLast6 >= 4) {
                                val oscMsg = "⛔ تم إيقاف التبديل المتكرر بين زرين (${tail4.distinct().joinToString(" ↔ ")}) لكسر حلقة التذبذب! اقرأ المحتوى الظاهر أو اختر خطوة أخرى أو تدخّل يدوياً ثم اضغط متابعة."
                                ProContextDriftInspector.recordEvent(
                                    applicationContext, "AB_CLICK_OSCILLATION", "ERROR", dom.url, goal, oscMsg
                                )
                                ProBrowserTraceRecorder.recordAction(
                                    applicationContext, runId, step, "click", normLabel,
                                    false, "AB_OSCILLATION_BLOCKED", "BREAKER", 0L, dom.domHash, dom.domHash,
                                    details = tail4.joinToString("->")
                                )
                                logs.add(oscMsg)
                                ProBrowserManager.appendChat(BrowserChatEntry(role = "system", text = "⏸ $oscMsg", stepIndex = step))
                                ProBrowserManager.updateAgentState {
                                    it.copy(
                                        status = BrowserAgentRunStatus.PAUSED_USER_HELP,
                                        statusMessage = "توقف: تذبذب متكرر بين زرين",
                                        pauseReason = oscMsg
                                    )
                                }
                                sendCompletionAlert("⏸ أُوقف التذبذب بين زرين", oscMsg)
                                finalStatus = "PAUSED_USER_HELP"
                                finalSummary = oscMsg
                                pausedForHelp = true
                                stopNow = true
                                break
                            }
                            recentClickLabels.addLast(normLabel)
                            while (recentClickLabels.size > 6) recentClickLabels.removeFirst()
                        }

                        val res = ProBrowserManager.executeAction(applicationContext, effectiveAct, dom.domHash)
                        if (repeatedActionStreak == 2) {
                            loopJumpNote += " [⚠ تحذير: هذه ثاني مرة تضغط فيها «${effectiveAct.label}» متتالية — ممنوع ضغطها مجدداً؛ غيّر الطريقة أو استخدم need_user_help!]"
                        }
                        if (aType == "scroll" && res.reasonCode == "SCREEN_UNCHANGED") {
                            unchangedScrollStreak++
                        } else if (aType == "scroll") {
                            unchangedScrollStreak = 0
                        }
                        lastActionFailed = !res.ok
                        val isRealDomAct = aType in setOf("click", "fill", "fill_secret", "select_option", "press_enter", "navigate_url")
                        if (isRealDomAct) {
                            if (res.ok) {
                                lastRealDomActionFailed = false
                                hadRealDomSuccessAfterFail = true
                                if (aType == "fill" || aType == "fill_secret") {
                                    consecutiveFillErrors = 0
                                    repeatedFillFailStreak = 0
                                    lastFillFailSig = ""
                                }
                            } else {
                                lastRealDomActionFailed = true
                                hadRealDomSuccessAfterFail = false
                            }
                        }
                        if (!res.ok) {
                            failureEvents.add("S$step ${effectiveAct.type} [${res.reasonCode}]: ${effectiveAct.label}")
                            if (aType == "fill" || aType == "fill_secret") {
                                consecutiveFillErrors++
                                val fSig = "${effectiveAct.type}:${effectiveAct.elId ?: -1}:${dom.domHash}"
                                if (fSig == lastFillFailSig) repeatedFillFailStreak++ else {
                                    lastFillFailSig = fSig
                                    repeatedFillFailStreak = 1
                                }
                                if (res.details.isNotBlank()) {
                                    loopJumpNote += " (${res.details.take(100)})"
                                }
                                if (consecutiveFillErrors >= 3 || repeatedFillFailStreak >= 2) {
                                    val fillErrDetail = res.details.take(120).ifBlank { res.reasonCode }
                                    val repFillMsg = "⛔ تم إيقاف تكرار الكتابة الفاشلة (${effectiveAct.label.ifBlank { aType }}) [$fillErrDetail] لتفادي إهدار الخطوات. افتح الصفحة وتحقق من حقل الإدخال ثم اضغط متابعة."
                                    ProBrowserTraceRecorder.recordAction(
                                        applicationContext, runId, step, effectiveAct.type, effectiveAct.label.ifBlank { aType },
                                        false, res.reasonCode, res.method, res.durationMs, res.domHashBefore, res.domHashAfter,
                                        valueBefore = res.beforeValue, valueAfter = res.afterValue, details = res.details, isSecret = res.isSecret
                                    )
                                    logs.add(repFillMsg)
                                    ProBrowserManager.appendChat(BrowserChatEntry(role = "system", text = "⏸ $repFillMsg", stepIndex = step))
                                    ProBrowserManager.updateAgentState {
                                        it.copy(
                                            status = BrowserAgentRunStatus.PAUSED_USER_HELP,
                                            statusMessage = "توقف: تعذر الكتابة في الحقل",
                                            pauseReason = repFillMsg
                                        )
                                    }
                                    sendCompletionAlert("⏸ تعذر الكتابة في الصفحة", repFillMsg)
                                    finalStatus = "PAUSED_USER_HELP"
                                    finalSummary = repFillMsg
                                    pausedForHelp = true
                                    stopNow = true
                                    break
                                }
                            }
                        }

                        ProBrowserTraceRecorder.recordAction(
                            context = applicationContext,
                            runId = runId,
                            step = step,
                            actionType = effectiveAct.type,
                            label = effectiveAct.label.ifBlank { effectiveAct.type },
                            ok = res.ok,
                            reasonCode = res.reasonCode,
                            method = res.method,
                            durationMs = res.durationMs,
                            domHashBefore = res.domHashBefore,
                            domHashAfter = res.domHashAfter,
                            valueBefore = res.beforeValue,
                            valueAfter = res.afterValue,
                            details = res.details,
                            isSecret = res.isSecret
                        )
                        val mark = if (res.ok) "✓" else "✕"
                        val extra = if (!res.ok || res.reasonCode == "SCREEN_UNCHANGED" || res.reasonCode == "ALREADY_SAVED") " [${res.reasonCode}]" else ""
                        logs.add("$mark ${effectiveAct.label.ifBlank { effectiveAct.type }}$extra$loopJumpNote")
                        TempDiagnosticsInspector.log("PRO_BROWSER_ACT", "$mark S$step ${effectiveAct.type} [${res.reasonCode}] ${effectiveAct.label}")

                        // Critical anti-stale-batch guard: if a click changed DOM/opened a dialog,
                        // pause remaining pre-planned actions so the next turn reads fresh element IDs!
                        val domChangedByClick = aType == "click" && res.ok &&
                            res.domHashBefore.isNotBlank() && res.domHashAfter.isNotBlank() &&
                            res.domHashBefore != res.domHashAfter
                        if (domChangedByClick && effectiveAct !== actions.last()) {
                            logs.add("↻ تغيّرت الصفحة بعد النقر — إعادة فحص العناصر الجديدة بدلاً من استخدام أرقام قديمة")
                            break
                        }
                        delay(180L)
                    }

                    if (!pausedForHelp && !stopNow) {
                        val stepLog = logs.joinToString(" | ")
                        ProBrowserManager.appendChat(
                            BrowserChatEntry(
                                role = "assistant",
                                text = aiResp.replyText,
                                stepIndex = step,
                                executionLog = stepLog
                            )
                        )
                        lastFeedback = stepLog + if (unchangedScrollStreak >= 2) {
                            " | ⚠ تحذير: الصفحة لم تتحرك! ممنوع التمرير لنفس الاتجاه مجدداً — اضغط الزر بالاسم مباشرة أو اصعد للأعلى."
                        } else ""
                        saveCheckpoint(goal, step, true, lastFeedback, visitedTabSummaries, recentTabSwitches.toList(), failureEvents, quotaIssues)
                    }

                    if (stopNow) break
                    delay(280L)
                }

                if (finalStatus == "MAX_STEPS") {
                    ProBrowserManager.updateAgentState {
                        it.copy(status = BrowserAgentRunStatus.COMPLETED, statusMessage = "وصل للحد الأقصى ($maxSteps خطوة) — يمكنك الضغط على متابعة")
                    }
                    sendCompletionAlert("ℹ متصفح نَسَق دِك وصل للحد الأقصى", "تم تنفيذ $maxSteps خطوة. افتح المتصفح لمراجعة النتيجة أو الضغط على متابعة.")
                }
            } catch (_: CancellationException) {
                finalStatus = "CANCELLED"
                finalSummary = "تم إيقاف المهمة"
            } finally {
                if (finalStatus == "PAUSED_USER_HELP") {
                    saveCheckpoint(goal, lastExecutedStep, false, lastFeedback, visitedTabSummaries, recentTabSwitches.toList(), failureEvents, quotaIssues)
                } else {
                    clearCheckpoint()
                }
                ProUnifiedDiagnostics.recordTaskAudit(
                    context = applicationContext,
                    goal = goal,
                    status = finalStatus,
                    summary = finalSummary,
                    stepsExecuted = lastExecutedStep,
                    maxSteps = maxSteps,
                    visitedUrls = visitedTabSummaries.values.toList(),
                    failureEvents = failureEvents,
                    quotaIssues = quotaIssues,
                    wasBackgroundKilled = wasBackgroundRestart
                )
                ProBrowserTraceRecorder.finishRun(applicationContext, runId, finalStatus, finalSummary)
                if (activeRunId == runId) activeRunId = null
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                if (finalStatus != "PAUSED_USER_HELP") {
                    stopSelf()
                }
            }
        }
    }

    private fun isInspectOnlyIntent(goal: String): Boolean {
        val g = goal.lowercase().trim()
        val strongReadOnlyPhrases = listOf(
            "لا تنفذ", "لا تنفد", "بدون تنفيذ", "بدون تعديل", "لا تضغط", "لا تلمس",
            "انظر فقط", "انضر فقط", "اقرأ فقط", "فقط وقلي", "فقط وقل لي",
            "ماذا فهمت", "مدا فهمت", "قلي ما هو", "قل لي ما هو", "قلي مدا",
            "اشرح المشروع", "ما هو المشروع", "ما هذا المشروع", "اقرأ المشروع",
            "don't execute", "do not execute", "read only", "just explain", "only look"
        )
        return strongReadOnlyPhrases.any { g.contains(it) }
    }

    private fun isFollowUpGoal(goal: String): Boolean {
        val g = goal.lowercase().trim()
        val followUps = listOf(
            "اصلحه", "أصلحه", "صلحه", "كمل", "كمّل", "اكمل", "أكمل", "تابع", "واصل",
            "نفسه", "نفس الشي", "جرب", "حاول", "اعد", "أعد", "نعم", "لا ", "عدله",
            "continue", "resume", "retry", "fix it", "go on"
        )
        return followUps.any { g == it || g.startsWith(it) || (g.length <= 24 && g.contains(it)) }
    }

    override fun onDestroy() {
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_RUN_TASK = "app.nasaqdeck.browser.RUN_TASK"
        const val ACTION_RESUME = "app.nasaqdeck.browser.RESUME_TASK"
        const val ACTION_STOP = "app.nasaqdeck.browser.STOP_TASK"
        const val EXTRA_GOAL = "extra_goal"

        private const val NOTIF_PROGRESS_ID = 5100
        private const val NOTIF_ALERT_ID = 5105
        private const val PREF_CHECKPOINT = "nasaq_browser_agent_checkpoint_v1"
        private const val KEY_CHECKPOINT_JSON = "checkpoint_json"

        fun startTask(context: Context, goal: String) {
            val intent = Intent(context, ProBrowserAgentService::class.java).apply {
                action = ACTION_RUN_TASK
                putExtra(EXTRA_GOAL, goal)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun resumeTask(context: Context) {
            val intent = Intent(context, ProBrowserAgentService::class.java).apply {
                action = ACTION_RESUME
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stopTask(context: Context) {
            val intent = Intent(context, ProBrowserAgentService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
