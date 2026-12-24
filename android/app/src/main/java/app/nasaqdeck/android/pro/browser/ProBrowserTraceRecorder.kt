package app.nasaqdeck.android.pro.browser

import android.content.Context
import android.os.Build
import app.nasaqdeck.android.BuildConfig
import app.nasaqdeck.android.pro.AiAttemptTrace
import app.nasaqdeck.android.pro.ProAiTraceRecorder
import app.nasaqdeck.android.pro.ProSecretsVault
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class BrowserTraceStats(
    val runCount: Int = 0,
    val totalSteps: Int = 0,
    val totalActions: Int = 0,
    val failedActions: Int = 0,
    val anomalyCount: Int = 0,
    val consoleErrorCount: Int = 0,
    val avgDomScanMs: Long = 0L,
    val avgAiLatencyMs: Long = 0L,
    val latestSummary: String = ""
)

/**
 * Dedicated performance & execution trace inspector for the Built-in AI Browser.
 * Masks all passwords/API tokens automatically and produces a copyable report
 * highlighting errors, slow steps, loops, console errors, and CAPTCHA/2FA pauses.
 */
object ProBrowserTraceRecorder {
    private const val PREF_NAME = "nasaq_pro_browser_trace_v1"
    private const val KEY_RUNS = "browser_trace_runs"
    private const val MAX_RUNS = 10
    private const val MAX_STEPS = 26
    private const val SLOW_DOM_MS = 1400L
    private const val SLOW_AI_MS = 8500L
    private const val SLOW_ACTION_MS = 3500L

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile
    private var lastActionSig: String = ""

    @Volatile
    private var lastDomHash: String = ""

    @Volatile
    private var repeatStreak: Int = 0

    private val recentTabSwitches = ArrayDeque<String>()

    @Volatile
    private var tabPingPongWarning: String? = null

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private fun nowStr(): String = synchronized(timeFmt) { timeFmt.format(Date()) }

    @Synchronized
    fun startRun(context: Context, goal: String, startUrl: String): String {
        val runId = "B-" + UUID.randomUUID().toString().take(6)
        lastActionSig = ""
        lastDomHash = ""
        repeatStreak = 0
        recentTabSwitches.clear()
        tabPingPongWarning = null

        val runs = loadRuns(context)
        val obj = JSONObject().apply {
            put("id", runId)
            put("goal", ProAiTraceRecorder.maskSensitive(goal).take(220))
            put("startUrl", startUrl.take(120))
            put("status", "RUNNING")
            put("startedAt", System.currentTimeMillis())
            put("startedAtStr", nowStr())
            put("anomalies", JSONArray())
            put("steps", JSONArray())
        }
        val next = JSONArray()
        next.put(obj)
        for (i in 0 until minOf(runs.length(), MAX_RUNS - 1)) {
            next.put(runs.getJSONObject(i))
        }
        saveRuns(context, next)
        return runId
    }

    @Synchronized
    fun recordStepMeta(
        context: Context,
        runId: String?,
        step: Int,
        tabId: String,
        url: String,
        title: String,
        domScanMs: Long,
        aiLatencyMs: Long,
        elementCount: Int,
        hasScreenshot: Boolean,
        domHash: String,
        modelUsed: String,
        consoleErrors: List<String>,
        httpError: String?,
        replyText: String,
        usedProvider: String = "",
        usedKeyLabel: String = "",
        promptChars: Int = 0,
        screenshotKb: Int = 0,
        attempts: List<AiAttemptTrace> = emptyList()
    ) {
        if (runId.isNullOrBlank()) return
        mutateRun(context, runId) { run ->
            val steps = run.optJSONArray("steps") ?: JSONArray().also { run.put("steps", it) }
            val st = findOrCreateStep(steps, step)
            st.put("time", nowStr())
            st.put("tabId", tabId)
            st.put("url", url.take(120))
            st.put("title", title.take(70))
            st.put("domScanMs", domScanMs)
            st.put("aiLatencyMs", aiLatencyMs)
            st.put("elements", elementCount)
            st.put("shot", hasScreenshot)
            st.put("shotKb", screenshotKb)
            st.put("promptChars", promptChars)
            st.put("domHash", domHash.take(10))
            st.put("model", modelUsed)
            if (usedProvider.isNotBlank()) st.put("provider", usedProvider)
            if (usedKeyLabel.isNotBlank()) st.put("keyLabel", usedKeyLabel.take(36))
            st.put("consoleErrors", consoleErrors.size)
            st.put("reply", ProAiTraceRecorder.maskSensitive(replyText).take(160))
            if (!httpError.isNullOrBlank()) st.put("httpError", httpError.take(90))
            if (attempts.isNotEmpty()) {
                val wf = JSONArray()
                attempts.forEach { a ->
                    wf.put("${a.provider}/${a.keyLabel.take(14)}/${a.model}:${a.outcome}(${a.httpCode}) ${a.latencyMs}ms${if (a.note.isNotBlank()) " [${a.note.take(45)}]" else ""}")
                }
                st.put("waterfall", wf)
            }
            while (steps.length() > MAX_STEPS) steps.remove(0)

            val anomalies = run.optJSONArray("anomalies") ?: JSONArray().also { run.put("anomalies", it) }
            if (domScanMs >= SLOW_DOM_MS) anomalies.put("S$step SLOW_DOM (${domScanMs}ms) on ${url.take(55)}")
            if (aiLatencyMs >= SLOW_AI_MS) anomalies.put("S$step SLOW_AI (${aiLatencyMs}ms, model=$modelUsed)")
            if (promptChars > 16_000 || screenshotKb > 90) {
                anomalies.put("S$step PAYLOAD_HUGE (prompt=${promptChars}c, shot=${screenshotKb}KB)")
            }
            val count503 = attempts.count { it.outcome == "OVERLOADED_503" }
            if (count503 >= 2) anomalies.put("S$step MODEL_503_STORM ($count503 overloaded models)")
            if (attempts.any { it.outcome == "TIMEOUT" }) anomalies.put("S$step AI_TIMEOUT encountered")
            if (url.lowercase().contains("/signin/rejected")) anomalies.put("S$step GOOGLE_WEBVIEW_BLOCK")
            if (!httpError.isNullOrBlank()) anomalies.put("S$step HTTP_ERROR: $httpError")
            if (consoleErrors.isNotEmpty()) {
                anomalies.put("S$step CONSOLE_ERR(${consoleErrors.size}): ${ProAiTraceRecorder.maskSensitive(consoleErrors.last()).take(90)}")
            }
            trimAnomalies(anomalies)
        }
    }

    @Synchronized
    fun recordAction(
        context: Context,
        runId: String?,
        step: Int,
        actionType: String,
        label: String,
        ok: Boolean,
        reasonCode: String,
        method: String,
        durationMs: Long,
        domHashBefore: String,
        domHashAfter: String,
        valueBefore: String = "",
        valueAfter: String = "",
        details: String = "",
        isSecret: Boolean = false
    ) {
        if (runId.isNullOrBlank()) return
        val sig = "$actionType:${label.take(28)}:${domHashBefore.take(8)}"
        val repeated = sig == lastActionSig && domHashBefore.isNotBlank() && domHashBefore == lastDomHash
        if (repeated) repeatStreak++ else repeatStreak = 0
        lastActionSig = sig
        lastDomHash = domHashBefore

        var isTabPingPong = false
        if (actionType.lowercase() == "switch_tab") {
            val targetKey = (details.ifBlank { label }).take(32)
            recentTabSwitches.addLast(targetKey)
            while (recentTabSwitches.size > 6) recentTabSwitches.removeFirst()
            if (recentTabSwitches.size >= 4) {
                val tail = recentTabSwitches.takeLast(4)
                val distinct = tail.toSet()
                if (distinct.size == 2 && tail[0] == tail[2] && tail[1] == tail[3]) {
                    isTabPingPong = true
                    tabPingPongWarning = "تحذير مراقبة حرج (TAB_PING_PONG): تبدّل ذهاباً وإياباً بين تبويبين (${distinct.joinToString(" ↔ ")})! توقف عن التبديل، استخدم save_memory لما وجدته، وأكمل العمل في التبويب الحالي."
                }
            }
        } else if (actionType.lowercase() !in setOf("wait_ms", "save_memory")) {
            if (recentTabSwitches.isNotEmpty() && actionType.lowercase() in setOf("click", "fill", "fill_secret", "navigate_url")) {
                tabPingPongWarning = null
            }
        }

        mutateRun(context, runId) { run ->
            val steps = run.optJSONArray("steps") ?: JSONArray().also { run.put("steps", it) }
            val st = findOrCreateStep(steps, step)
            val exec = st.optJSONArray("exec") ?: JSONArray().also { st.put("exec", it) }
            exec.put(
                JSONObject().apply {
                    put("type", actionType)
                    put("label", label.take(60))
                    put("ok", ok)
                    put("reason", reasonCode)
                    put("method", method)
                    put("ms", durationMs)
                    if (domHashBefore.isNotBlank() || domHashAfter.isNotBlank()) {
                        put("changed", domHashBefore != domHashAfter)
                        put("hash", "${domHashBefore.take(6)}->${domHashAfter.take(6)}")
                    }
                    if (valueBefore.isNotBlank() || valueAfter.isNotBlank()) {
                        put("before", ProAiTraceRecorder.maskSensitive(valueBefore, isSecret))
                        put("after", ProAiTraceRecorder.maskSensitive(valueAfter, isSecret))
                    }
                    if (details.isNotBlank()) {
                        put("details", ProAiTraceRecorder.maskSensitive(details, false).take(120))
                    }
                }
            )

            val anomalies = run.optJSONArray("anomalies") ?: JSONArray().also { run.put("anomalies", it) }
            if (!ok) anomalies.put("S$step FAIL $actionType [$reasonCode]: ${label.take(45)}")
            if (durationMs >= SLOW_ACTION_MS) anomalies.put("S$step SLOW_ACT $actionType (${durationMs}ms)")
            if (repeated && repeatStreak >= 1) anomalies.put("S$step LOOP_WARNING: repeated $actionType ($label) on unchanged DOM")
            if (isTabPingPong) anomalies.put("S$step TAB_PING_PONG: oscillating between two tabs (${recentTabSwitches.toSet().joinToString(" <-> ")})")
            if (ok && reasonCode == "SCREEN_UNCHANGED" && (actionType == "scroll" || actionType == "click")) {
                anomalies.put("S$step UNCHANGED after $actionType (${label.take(35)})")
            }
            trimAnomalies(anomalies)
        }
    }

    @Synchronized
    fun recordNotice(context: Context, runId: String?, step: Int, code: String, message: String) {
        if (runId.isNullOrBlank()) return
        mutateRun(context, runId) { run ->
            val anomalies = run.optJSONArray("anomalies") ?: JSONArray().also { run.put("anomalies", it) }
            anomalies.put("S$step [$code] ${ProAiTraceRecorder.maskSensitive(message).take(130)}")
            trimAnomalies(anomalies)
        }
    }

    @Synchronized
    fun finishRun(context: Context, runId: String?, status: String, summary: String = "") {
        if (runId.isNullOrBlank()) return
        mutateRun(context, runId) { run ->
            run.put("status", status)
            run.put("finishedAt", System.currentTimeMillis())
            run.put("finishedAtStr", nowStr())
            if (summary.isNotBlank()) run.put("summary", ProAiTraceRecorder.maskSensitive(summary).take(180))
        }
    }

    fun getLoopWarning(): String? = when {
        !tabPingPongWarning.isNullOrBlank() -> tabPingPongWarning
        repeatStreak >= 1 && lastActionSig.isNotBlank() ->
            "تحذير مراقبة: تكررت نفس الحركة ($lastActionSig) بدون تغيّر في الصفحة. غيّر الأسلوب (مرّر، بدّل التبويب، أو اختر عنصراً آخر)."
        else -> null
    }

    @Synchronized
    fun clearAll(context: Context) {
        lastActionSig = ""
        lastDomHash = ""
        repeatStreak = 0
        recentTabSwitches.clear()
        tabPingPongWarning = null
        prefs(context).edit().remove(KEY_RUNS).apply()
    }

    @Synchronized
    fun getStats(context: Context): BrowserTraceStats {
        val runs = loadRuns(context)
        if (runs.length() == 0) return BrowserTraceStats()
        var totalSteps = 0
        var totalActions = 0
        var failed = 0
        var anomalies = 0
        var consoleErrs = 0
        var domSum = 0L
        var aiSum = 0L
        var latestSummary = ""

        for (i in 0 until runs.length()) {
            val r = runs.optJSONObject(i) ?: continue
            anomalies += r.optJSONArray("anomalies")?.length() ?: 0
            val steps = r.optJSONArray("steps") ?: JSONArray()
            totalSteps += steps.length()
            var rActions = 0
            var rFails = 0
            for (s in 0 until steps.length()) {
                val st = steps.optJSONObject(s) ?: continue
                domSum += st.optLong("domScanMs", 0L)
                aiSum += st.optLong("aiLatencyMs", 0L)
                consoleErrs += st.optInt("consoleErrors", 0)
                val exec = st.optJSONArray("exec") ?: continue
                rActions += exec.length()
                for (e in 0 until exec.length()) {
                    if (exec.optJSONObject(e)?.optBoolean("ok", true) == false) rFails++
                }
            }
            totalActions += rActions
            failed += rFails
            if (i == 0) {
                latestSummary = "${r.optString("status")} · ${steps.length()} خطوة · $rActions حركة ($rFails فشل)"
            }
        }
        return BrowserTraceStats(
            runCount = runs.length(),
            totalSteps = totalSteps,
            totalActions = totalActions,
            failedActions = failed,
            anomalyCount = anomalies,
            consoleErrorCount = consoleErrs,
            avgDomScanMs = if (totalSteps > 0) domSum / totalSteps else 0L,
            avgAiLatencyMs = if (totalSteps > 0) aiSum / totalSteps else 0L,
            latestSummary = latestSummary
        )
    }

    @Synchronized
    fun formatReport(context: Context, maxRuns: Int = 3): String {
        val runs = loadRuns(context)
        val stats = getStats(context)
        return buildString {
            appendLine("=== NasaqDeck Pro AI Browser Diagnostics & Performance Report ===")
            appendLine("App: ${BuildConfig.APPLICATION_ID} v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine(
                "KPIs: runs=${stats.runCount} steps=${stats.totalSteps} actions=${stats.totalActions} " +
                    "failed=${stats.failedActions} anomalies=${stats.anomalyCount} consoleErrs=${stats.consoleErrorCount} " +
                    "avgDom=${stats.avgDomScanMs}ms avgAi=${stats.avgAiLatencyMs}ms"
            )
            appendLine()
            append(ProSecretsVault.formatQuotaMatrixReport(context))
            if (runs.length() == 0) {
                appendLine("(لا توجد جلسات مسجلة في المتصفح الذكي بعد.)")
                return@buildString
            }

            // Compute top slow steps and top failure reasons across recent runs
            val slowList = mutableListOf<Pair<Long, String>>()
            val failCounts = HashMap<String, Int>()
            for (i in 0 until minOf(runs.length(), maxRuns)) {
                val r = runs.optJSONObject(i) ?: continue
                val rid = r.optString("id")
                val steps = r.optJSONArray("steps") ?: JSONArray()
                for (s in 0 until steps.length()) {
                    val st = steps.optJSONObject(s) ?: continue
                    val aiMs = st.optLong("aiLatencyMs", 0L)
                    if (aiMs > 0L) {
                        slowList.add(aiMs to "$rid S${st.optInt("step")} (${st.optString("model")}) prompt=${st.optInt("promptChars")}c shot=${st.optInt("shotKb")}KB")
                    }
                    val exec = st.optJSONArray("exec") ?: continue
                    for (e in 0 until exec.length()) {
                        val ev = exec.optJSONObject(e) ?: continue
                        if (!ev.optBoolean("ok", true)) {
                            val key = "${ev.optString("type")}:${ev.optString("reason")}"
                            failCounts[key] = (failCounts[key] ?: 0) + 1
                        }
                    }
                }
            }
            if (slowList.isNotEmpty()) {
                appendLine()
                appendLine("Top Slowest Steps:")
                slowList.sortedByDescending { it.first }.take(4).forEach { (ms, desc) ->
                    appendLine("  • ${ms}ms — $desc")
                }
            }
            if (failCounts.isNotEmpty()) {
                appendLine("Top Failure Reasons:")
                failCounts.entries.sortedByDescending { it.value }.take(5).forEach { (k, v) ->
                    appendLine("  • $k x$v")
                }
            }

            for (i in 0 until minOf(runs.length(), maxRuns)) {
                val r = runs.optJSONObject(i) ?: continue
                appendLine()
                appendLine("--- Run ${r.optString("id")} [${r.optString("status")}] ${r.optString("startedAtStr")} -> ${r.optString("finishedAtStr", "...")} ---")
                appendLine("Goal: ${r.optString("goal")}")
                if (r.optString("summary").isNotBlank()) appendLine("Summary: ${r.optString("summary")}")

                val anomalies = r.optJSONArray("anomalies")
                if (anomalies != null && anomalies.length() > 0) {
                    appendLine("Anomalies (${anomalies.length()}):")
                    for (a in 0 until anomalies.length()) appendLine("  ! ${anomalies.optString(a)}")
                }

                val steps = r.optJSONArray("steps") ?: JSONArray()
                for (s in 0 until steps.length()) {
                    val st = steps.optJSONObject(s) ?: continue
                    val provTag = st.optString("provider").takeIf { it.isNotBlank() }?.let { "$it/" }.orEmpty()
                    val keyTag = st.optString("keyLabel").takeIf { it.isNotBlank() }?.let { "($it)" }.orEmpty()
                    appendLine(
                        "  [Step ${st.optInt("step")}] ${st.optString("time")} tab=${st.optString("tabId")} " +
                            "dom=${st.optLong("domScanMs")}ms ai=${st.optLong("aiLatencyMs")}ms " +
                            "els=${st.optInt("elements")} prompt=${st.optInt("promptChars")}c shot=${st.optInt("shotKb")}KB " +
                            "model=${provTag}${st.optString("model")}$keyTag hash=${st.optString("domHash")} cerr=${st.optInt("consoleErrors")}"
                    )
                    appendLine("    URL: ${st.optString("url")}")
                    if (st.optString("httpError").isNotBlank()) appendLine("    HTTP_ERR: ${st.optString("httpError")}")
                    val wf = st.optJSONArray("waterfall")
                    if (wf != null && wf.length() > 0) {
                        appendLine("    Waterfall:")
                        for (w in 0 until wf.length()) appendLine("      > ${wf.optString(w)}")
                    }
                    if (st.optString("reply").isNotBlank()) appendLine("    AI: ${st.optString("reply")}")
                    val exec = st.optJSONArray("exec") ?: JSONArray()
                    for (e in 0 until exec.length()) {
                        val ev = exec.optJSONObject(e) ?: continue
                        val mark = if (ev.optBoolean("ok")) "✓" else "✕"
                        append("    $mark ${ev.optString("type")} [${ev.optString("reason")}] ${ev.optString("method")} ${ev.optLong("ms")}ms")
                        if (ev.has("changed")) append(" chg=${ev.optBoolean("changed")}(${ev.optString("hash")})")
                        appendLine(" — ${ev.optString("label")}")
                        if (ev.has("before") || ev.has("after")) {
                            appendLine("      Val: \"${ev.optString("before")}\" -> \"${ev.optString("after")}\"")
                        }
                        if (ev.optString("details").isNotBlank()) {
                            appendLine("      Details: ${ev.optString("details")}")
                        }
                    }
                }
            }
        }
    }

    private fun trimAnomalies(arr: JSONArray) {
        while (arr.length() > 35) arr.remove(0)
    }

    private fun findOrCreateStep(steps: JSONArray, step: Int): JSONObject {
        for (i in 0 until steps.length()) {
            val o = steps.optJSONObject(i) ?: continue
            if (o.optInt("step") == step) return o
        }
        return JSONObject().apply {
            put("step", step)
            put("exec", JSONArray())
        }.also { steps.put(it) }
    }

    private fun mutateRun(context: Context, runId: String, block: (JSONObject) -> Unit) {
        val runs = loadRuns(context)
        var changed = false
        for (i in 0 until runs.length()) {
            val r = runs.optJSONObject(i) ?: continue
            if (r.optString("id") == runId) {
                block(r)
                changed = true
                break
            }
        }
        if (changed) saveRuns(context, runs)
    }

    fun getRawRuns(context: Context): JSONArray = loadRuns(context)

    private fun loadRuns(context: Context): JSONArray {
        val raw = prefs(context).getString(KEY_RUNS, null) ?: return JSONArray()
        return runCatching { JSONArray(raw) }.getOrElse { JSONArray() }
    }

    private fun saveRuns(context: Context, arr: JSONArray) {
        prefs(context).edit().putString(KEY_RUNS, arr.toString()).apply()
    }
}
