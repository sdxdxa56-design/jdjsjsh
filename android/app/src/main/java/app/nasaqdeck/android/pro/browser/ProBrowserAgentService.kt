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
import app.nasaqdeck.android.pro.ProGeminiClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
                stopActiveTask("تم إيقاف المتصفح الذكي يدوياً.")
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESUME -> {
                val goal = ProBrowserManager.agentStateFlow.value.goal
                if (goal.isNotBlank()) {
                    startForegroundProgress("جاري استكمال المهمة في المتصفح الذكي...")
                    launchAgentLoop(goal, isResume = true)
                }
            }
            ACTION_RUN_TASK -> {
                val goal = intent.getStringExtra(EXTRA_GOAL)?.trim().orEmpty()
                if (goal.isNotBlank()) {
                    startForegroundProgress("بدء تنفيذ المهمة: ${goal.take(40)}")
                    launchAgentLoop(goal, isResume = false)
                }
            }
        }
        return START_STICKY
    }

    private fun acquireWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nasaqdeck:pro_browser_agent").apply {
                acquire(20 * 60 * 1000L) // max 20 min safety cap
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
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

    private fun launchAgentLoop(goal: String, isResume: Boolean) {
        agentJob?.cancel()
        acquireWakeLock()

        val maxSteps = 24
        if (!isResume) {
            ProBrowserManager.appendChat(BrowserChatEntry(role = "user", text = goal))
        } else {
            ProBrowserManager.appendChat(BrowserChatEntry(role = "system", text = "▶ تم استكمال المهمة بعد تدخلك."))
        }

        val startUrl = ProBrowserManager.getActiveTabInfo()?.url.orEmpty()
        val runId = ProBrowserTraceRecorder.startRun(applicationContext, goal, startUrl)
        activeRunId = runId

        ProBrowserManager.updateAgentState {
            BrowserAgentUiState(
                status = BrowserAgentRunStatus.RUNNING,
                statusMessage = "جاري فحص الصفحة والتخطيط...",
                goal = goal,
                currentStep = 1,
                maxSteps = maxSteps
            )
        }

        val inspectOnly = isInspectOnlyIntent(goal)

        agentJob = serviceScope.launch {
            var lastFeedback = if (isResume) "تم حل التحقق من قبل المستخدم — واصل تنفيذ المهمة من الصفحة الحالية." else ""
            var finalStatus = "MAX_STEPS"
            var finalSummary = "انتهى الحد الأقصى للخطوات ($maxSteps)."
            var lastUrl = ""
            var lastActionFailed = false
            var unchangedScrollStreak = 0
            var lastScrollDir = ""
            val recentTabSwitches = ArrayDeque<String>()
            val visitedTabSummaries = LinkedHashMap<String, String>()
            var blockedSwitchInRow = 0

            try {
                for (step in 1..maxSteps) {
                    val activeTabId = ProBrowserManager.getActiveTabId()
                    ProBrowserManager.updateAgentState {
                        it.copy(currentStep = step, statusMessage = "خطوة $step/$maxSteps: قراءة الصفحة...")
                    }
                    updateProgressNotification(step, maxSteps, "قراءة الصفحة والتخطيط...")

                    ProBrowserManager.waitForLoadIdle(activeTabId, 5000L)
                    // Fast DOM-only mode on routine continuation steps; capture screenshot only on step 1, inspect-only, or failures
                    val curUrlPreview = ProBrowserManager.getActiveTabInfo()?.url.orEmpty()
                    val urlChanged = curUrlPreview != lastUrl
                    val needShot = ProAiStorage.isIncludeScreenshot(applicationContext) &&
                        (step == 1 || inspectOnly || lastActionFailed || (urlChanged && step <= 2))
                    val dom = ProBrowserManager.captureDomSnapshot(
                        activeTabId,
                        includeScreenshot = needShot
                    )
                    lastUrl = dom.url
                    visitedTabSummaries[dom.tabId] = "${dom.title.take(45)} (${dom.url.take(80)})" +
                        if (dom.elementCount > 0) " [${dom.elementCount} عنصر]" else ""

                    // Stop immediately if Google blocks embedded WebView login (saves quota & gives honest Chrome fallback)
                    if (ProBrowserManager.isGoogleSignInRejectedUrl(dom.url)) {
                        val msg = "حظرت Google تسجيل الدخول داخل المتصفح المدمج (سياسة أمان WebView). اضغط «فتح في Chrome» بالبنر العلوي وسجّل دخولك هناك مع الدائرة العائمة، أو استخدم مفتاح API / موقعاً آخر هنا."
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
                        appendLine("المهمة المطلوبة من المستخدم: $goal")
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
                        recentChat = ProBrowserManager.chatFlow.value.takeLast(8),
                        inspectOnly = inspectOnly
                    )
                    val aiMs = System.currentTimeMillis() - tAi

                    if (!aiResp.ok) {
                        val err = aiResp.errorMessage ?: "خطأ غير معروف في Gemini"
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

                        val res = ProBrowserManager.executeAction(applicationContext, effectiveAct, dom.domHash)
                        if (aType == "scroll" && res.reasonCode == "SCREEN_UNCHANGED") {
                            unchangedScrollStreak++
                        } else if (aType == "scroll") {
                            unchangedScrollStreak = 0
                        }
                        lastActionFailed = !res.ok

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
                        val extra = if (!res.ok || res.reasonCode == "SCREEN_UNCHANGED") " [${res.reasonCode}]" else ""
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
                    }

                    if (stopNow) break
                    delay(280L)
                }

                if (finalStatus == "MAX_STEPS") {
                    ProBrowserManager.updateAgentState {
                        it.copy(status = BrowserAgentRunStatus.COMPLETED, statusMessage = "وصل للحد الأقصى (24 خطوة) — يمكنك الضغط على متابعة")
                    }
                    sendCompletionAlert("ℹ متصفح نَسَق دِك وصل للحد الأقصى", "تم تنفيذ 24 خطوة. افتح المتصفح لمراجعة النتيجة أو الضغط على متابعة.")
                }
            } catch (_: CancellationException) {
                finalStatus = "CANCELLED"
                finalSummary = "تم إيقاف المهمة"
            } finally {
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
