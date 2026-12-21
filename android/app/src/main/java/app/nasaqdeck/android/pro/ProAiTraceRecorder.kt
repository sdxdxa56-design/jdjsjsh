package app.nasaqdeck.android.pro

import android.content.Context
import android.os.Build
import app.nasaqdeck.android.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Structured result returned by AccessibilityScreenAgent actions so both Gemini
 * and the AI Movement Trace Recorder know exactly how each action behaved.
 */
data class ActionExecResult(
    val ok: Boolean,
    val method: String = "",        // e.g. SET_TEXT, PASTE_FALLBACK, GESTURE_TAP, ANCESTOR_CLICK, SWIPE+ACTION
    val reasonCode: String = "OK",  // OK, NODE_NOT_FOUND, NO_EDITABLE_MATCH, VALUE_MISMATCH, GESTURE_CANCELLED, NO_SERVICE, SECRET_MISSING, SCREEN_UNCHANGED
    val details: String = "",
    val tapX: Int? = null,
    val tapY: Int? = null,
    val beforeValue: String? = null,
    val afterValue: String? = null,
    val screenHashBefore: String = "",
    val screenHashAfter: String = "",
    val screenChanged: Boolean = false,
    val durationMs: Long = 0L
)

data class TraceStats(
    val runCount: Int = 0,
    val totalActions: Int = 0,
    val failedActions: Int = 0,
    val anomalyCount: Int = 0,
    val lastUpdatedMs: Long = 0L,
    val latestSummary: String = ""
)

object ProAiTraceRecorder {
    private const val PREF_NAME = "nasaq_pro_ai_trace_v1"
    private const val KEY_RUNS = "trace_runs_json"
    private const val MAX_RUNS = 10
    private const val MAX_STEPS_PER_RUN = 18
    private const val MAX_EVENTS_PER_STEP = 14

    @Volatile
    private var activeRunId: String? = null

    @Volatile
    private var lastActionSignature: String = ""

    @Volatile
    private var lastActionScreenHash: String = ""

    @Volatile
    private var repeatActionStreak: Int = 0

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val secretTokenRegex = Regex(
        "(AIza[0-9A-Za-z\\-_]{20,}|AQ\\.[0-9A-Za-z\\-_.]{16,}|ghp_[0-9A-Za-z]{20,}|github_pat_[0-9A-Za-z_]{20,}|sk-[0-9A-Za-z\\-_]{16,}|Bearer\\s+[0-9A-Za-z\\-_.=]{16,})"
    )

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun maskSensitive(raw: String?, forceMask: Boolean = false): String {
        val text = raw?.replace('\n', ' ')?.trim().orEmpty()
        if (text.isEmpty()) return ""
        if (forceMask) {
            return if (text.length <= 4) "****(len=${text.length})"
            else "${text.take(2)}***${text.takeLast(2)}(len=${text.length})"
        }
        return secretTokenRegex.replace(text) { m ->
            val v = m.value
            if (v.length <= 10) "****" else "${v.take(6)}***${v.takeLast(3)}"
        }.take(160)
    }

    private fun nowStr(): String = synchronized(timeFmt) { timeFmt.format(Date()) }

    @Synchronized
    fun startRun(context: Context, sessionId: String, goalText: String): String {
        val runId = UUID.randomUUID().toString().take(8)
        activeRunId = runId
        lastActionSignature = ""
        lastActionScreenHash = ""
        repeatActionStreak = 0

        val runs = loadRunsArray(context)
        val newRun = JSONObject().apply {
            put("id", runId)
            put("sessionId", sessionId.take(12))
            put("startedAt", System.currentTimeMillis())
            put("startedAtStr", nowStr())
            put("goal", maskSensitive(goalText).take(220))
            put("status", "RUNNING")
            put("anomalies", JSONArray())
            put("steps", JSONArray())
        }
        val next = JSONArray()
        next.put(newRun)
        for (i in 0 until minOf(runs.length(), MAX_RUNS - 1)) {
            next.put(runs.getJSONObject(i))
        }
        saveRunsArray(context, next)
        return runId
    }

    @Synchronized
    fun recordStepDecision(
        context: Context,
        runId: String?,
        step: Int,
        screenPkg: String,
        urlOrTitle: String?,
        nodeCount: Int,
        hasScreenshot: Boolean,
        screenHash: String,
        modelUsed: String,
        aiLatencyMs: Long,
        replyText: String,
        actions: List<ProAiAction>,
        wantsContinue: Boolean,
        usedProvider: String = "",
        usedKeyLabel: String = "",
        promptChars: Int = 0,
        screenshotKb: Int = 0,
        attempts: List<AiAttemptTrace> = emptyList()
    ) {
        val id = runId ?: activeRunId ?: return
        mutateRun(context, id) { run ->
            val steps = run.optJSONArray("steps") ?: JSONArray().also { run.put("steps", it) }
            val stepObj = findOrCreateStep(steps, step)
            stepObj.put("time", nowStr())
            stepObj.put("pkg", screenPkg)
            stepObj.put("page", urlOrTitle.orEmpty().take(80))
            stepObj.put("nodes", nodeCount)
            stepObj.put("screenshot", hasScreenshot)
            stepObj.put("shotKb", screenshotKb)
            stepObj.put("promptChars", promptChars)
            stepObj.put("screenHash", screenHash.take(10))
            stepObj.put("model", modelUsed)
            if (usedProvider.isNotBlank()) stepObj.put("provider", usedProvider)
            if (usedKeyLabel.isNotBlank()) stepObj.put("keyLabel", usedKeyLabel.take(36))
            stepObj.put("aiLatencyMs", aiLatencyMs)
            stepObj.put("wantsContinue", wantsContinue)
            stepObj.put("reply", maskSensitive(replyText).take(160))
            stepObj.put("plannedCount", actions.size)
            if (attempts.isNotEmpty()) {
                val wf = JSONArray()
                attempts.forEach { a ->
                    wf.put("${a.provider}/${a.keyLabel.take(14)}/${a.model}:${a.outcome}(${a.httpCode}) ${a.latencyMs}ms${if (a.note.isNotBlank()) " [${a.note.take(45)}]" else ""}")
                }
                stepObj.put("waterfall", wf)
            }
            val planned = JSONArray()
            actions.forEach { a ->
                planned.put(
                    JSONObject().apply {
                        put("type", a.type)
                        if (a.nodeId != null) put("nodeId", a.nodeId)
                        if (a.x != null && a.y != null) put("xy", "${"%.2f".format(Locale.US, a.x)},${"%.2f".format(Locale.US, a.y)}")
                        if (!a.direction.isNullOrBlank()) put("dir", a.direction)
                        if (!a.url.isNullOrBlank()) put("url", a.url.take(90))
                        if (a.submit) put("submit", true)
                        put("label", a.label.take(60))
                        if (a.type == "fill_secret") {
                            put("secretField", a.field.orEmpty())
                        } else if (!a.text.isNullOrBlank()) {
                            put("text", maskSensitive(a.text).take(90))
                        }
                    }
                )
            }
            stepObj.put("planned", planned)
            if (stepObj.optJSONArray("exec") == null) stepObj.put("exec", JSONArray())
            while (steps.length() > MAX_STEPS_PER_RUN) steps.remove(0)
        }
    }

    @Synchronized
    fun recordActionResult(
        context: Context,
        runId: String?,
        step: Int,
        action: ProAiAction,
        targetSnapshot: ScreenNodeSnapshot?,
        result: ActionExecResult
    ) {
        val id = runId ?: activeRunId ?: return
        val isSensitive = action.type == "fill_secret" ||
            action.field.equals("password", true) ||
            action.field.equals("token", true) ||
            targetSnapshot?.nearLabel?.contains("password", true) == true ||
            targetSnapshot?.nearLabel?.contains("secret", true) == true ||
            targetSnapshot?.nearLabel?.contains("token", true) == true ||
            targetSnapshot?.nearLabel?.contains("كلمة السر", true) == true

        val sig = "${action.type}:${action.nodeId}:${action.direction}:${action.x}:${action.y}:${action.url}"
        val repeatedOnSameScreen = sig == lastActionSignature &&
            result.screenHashBefore.isNotBlank() &&
            result.screenHashBefore == lastActionScreenHash
        if (repeatedOnSameScreen) {
            repeatActionStreak++
        } else {
            repeatActionStreak = 0
        }
        lastActionSignature = sig
        lastActionScreenHash = result.screenHashBefore

        mutateRun(context, id) { run ->
            val steps = run.optJSONArray("steps") ?: JSONArray().also { run.put("steps", it) }
            val stepObj = findOrCreateStep(steps, step)
            val execArr = stepObj.optJSONArray("exec") ?: JSONArray().also { stepObj.put("exec", it) }
            if (execArr.length() < MAX_EVENTS_PER_STEP) {
                val ev = JSONObject().apply {
                    put("time", nowStr())
                    put("type", action.type)
                    put("label", action.label.take(60))
                    put("ok", result.ok)
                    put("reason", result.reasonCode)
                    put("method", result.method)
                    put("durationMs", result.durationMs)
                    if (result.tapX != null && result.tapY != null) {
                        put("tapPx", "${result.tapX},${result.tapY}")
                    }
                    if (targetSnapshot != null) {
                        put(
                            "target",
                            JSONObject().apply {
                                put("id", targetSnapshot.id)
                                put("cls", targetSnapshot.className.substringAfterLast('.'))
                                put("editable", targetSnapshot.editable)
                                put("clickable", targetSnapshot.clickable)
                                put("rect", "${targetSnapshot.left},${targetSnapshot.top},${targetSnapshot.right},${targetSnapshot.bottom}")
                                if (!targetSnapshot.text.isNullOrBlank()) put("text", maskSensitive(targetSnapshot.text, isSensitive).take(50))
                                if (!targetSnapshot.hint.isNullOrBlank()) put("hint", targetSnapshot.hint.take(40))
                                if (!targetSnapshot.nearLabel.isNullOrBlank()) put("nearLabel", targetSnapshot.nearLabel.take(45))
                                if (!targetSnapshot.viewId.isNullOrBlank()) put("viewId", targetSnapshot.viewId.substringAfterLast('/').take(40))
                            }
                        )
                    }
                    if (result.beforeValue != null) put("before", maskSensitive(result.beforeValue, isSensitive))
                    if (result.afterValue != null) put("after", maskSensitive(result.afterValue, isSensitive))
                    if (result.screenHashBefore.isNotBlank() || result.screenHashAfter.isNotBlank()) {
                        put("screenChanged", result.screenChanged)
                        put("hashChange", "${result.screenHashBefore.take(6)}->${result.screenHashAfter.take(6)}")
                    }
                    if (result.details.isNotBlank()) {
                        put("details", maskSensitive(result.details, false).take(140))
                    }
                }
                execArr.put(ev)
            }

            // Record anomalies automatically for fast debugging
            val anomalies = run.optJSONArray("anomalies") ?: JSONArray().also { run.put("anomalies", it) }
            if (!result.ok) {
                anomalies.put("S$step ${action.type}: FAIL(${result.reasonCode}) ${action.label.take(40)}")
            }
            if (repeatedOnSameScreen && repeatActionStreak >= 1) {
                anomalies.put("S$step LOOP_WARNING: repeated $sig on unchanged screen (${result.screenHashBefore.take(6)})")
            }
            if ((action.type == "tap_node" || action.type == "tap_xy" || action.type == "scroll") &&
                result.ok && result.screenHashBefore.isNotBlank() && result.screenHashAfter.isNotBlank() && !result.screenChanged
            ) {
                anomalies.put("S$step SCREEN_UNCHANGED after ${action.type} (${action.label.take(35)})")
            }
            if ((action.type == "fill_node" || action.type == "fill_secret") && targetSnapshot != null && !targetSnapshot.editable) {
                anomalies.put("S$step NON_EDITABLE_TARGET #${targetSnapshot.id} (${targetSnapshot.className.substringAfterLast('.')}) near=${targetSnapshot.nearLabel.orEmpty()}")
            }
            if (anomalies.length() > 30) {
                anomalies.remove(0)
            }
        }
    }

    @Synchronized
    fun recordNotice(context: Context, runId: String?, step: Int, code: String, message: String) {
        val id = runId ?: activeRunId ?: return
        mutateRun(context, id) { run ->
            val anomalies = run.optJSONArray("anomalies") ?: JSONArray().also { run.put("anomalies", it) }
            anomalies.put("S$step [$code] ${maskSensitive(message).take(130)}")
            if (anomalies.length() > 30) anomalies.remove(0)
        }
    }

    @Synchronized
    fun finishRun(context: Context, runId: String?, status: String) {
        val id = runId ?: activeRunId ?: return
        mutateRun(context, id) { run ->
            run.put("status", status)
            run.put("finishedAt", System.currentTimeMillis())
            run.put("finishedAtStr", nowStr())
        }
        if (activeRunId == id) activeRunId = null
    }

    fun getRepeatLoopWarning(): String? {
        return if (repeatActionStreak >= 1 && lastActionSignature.isNotBlank()) {
            "تحذير مراقبة: تكررت نفس الحركة ($lastActionSignature) بدون تغيّر في الشاشة. غيّر الأسلوب فوراً (مرّر الصفحة أو استخدم إحداثيات مختلفة أو افحص nearLabel)."
        } else null
    }

    @Synchronized
    fun clearAll(context: Context) {
        activeRunId = null
        lastActionSignature = ""
        lastActionScreenHash = ""
        repeatActionStreak = 0
        prefs(context).edit().remove(KEY_RUNS).apply()
    }

    @Synchronized
    fun getStats(context: Context): TraceStats {
        val runs = loadRunsArray(context)
        if (runs.length() == 0) return TraceStats()
        var totalActions = 0
        var failedActions = 0
        var anomalyCount = 0
        var lastMs = 0L
        var latestSummary = ""

        for (i in 0 until runs.length()) {
            val r = runs.optJSONObject(i) ?: continue
            val ts = r.optLong("finishedAt", r.optLong("startedAt", 0L))
            if (ts > lastMs) lastMs = ts
            anomalyCount += r.optJSONArray("anomalies")?.length() ?: 0
            val steps = r.optJSONArray("steps") ?: JSONArray()
            var rActions = 0
            var rFails = 0
            for (s in 0 until steps.length()) {
                val exec = steps.optJSONObject(s)?.optJSONArray("exec") ?: continue
                rActions += exec.length()
                for (e in 0 until exec.length()) {
                    if (exec.optJSONObject(e)?.optBoolean("ok", true) == false) rFails++
                }
            }
            totalActions += rActions
            failedActions += rFails
            if (i == 0) {
                latestSummary = "${r.optString("status")} · ${steps.length()} خطوة · $rActions حركة ($rFails فشل)"
            }
        }
        return TraceStats(
            runCount = runs.length(),
            totalActions = totalActions,
            failedActions = failedActions,
            anomalyCount = anomalyCount,
            lastUpdatedMs = lastMs,
            latestSummary = latestSummary
        )
    }

    @Synchronized
    fun formatReport(context: Context, maxRuns: Int = 3): String {
        val runs = loadRunsArray(context)
        return buildString {
            appendLine("=== NasaqDeck Pro AI Movement & Execution Report ===")
            appendLine("App: ${BuildConfig.APPLICATION_ID} v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            val stats = getStats(context)
            appendLine("Summary: runs=${stats.runCount} totalActions=${stats.totalActions} failed=${stats.failedActions} anomalies=${stats.anomalyCount}")
            appendLine()
            append(ProSecretsVault.formatQuotaMatrixReport(context))
            if (runs.length() == 0) {
                appendLine("(لا توجد جلسات مسجلة بعد — شغّل المساعد العائم ونفّذ مهمة ثم انسخ التقرير.)")
                return@buildString
            }

            val count = minOf(runs.length(), maxRuns)
            for (i in 0 until count) {
                val r = runs.optJSONObject(i) ?: continue
                appendLine()
                appendLine("--- Run #${r.optString("id")} [${r.optString("status")}] ${r.optString("startedAtStr")} -> ${r.optString("finishedAtStr", "...")} ---")
                appendLine("Goal: ${r.optString("goal")}")

                val anomalies = r.optJSONArray("anomalies")
                if (anomalies != null && anomalies.length() > 0) {
                    appendLine("Anomalies (${anomalies.length()}):")
                    for (a in 0 until anomalies.length()) {
                        appendLine("  ! ${anomalies.optString(a)}")
                    }
                }

                val steps = r.optJSONArray("steps") ?: JSONArray()
                for (s in 0 until steps.length()) {
                    val st = steps.optJSONObject(s) ?: continue
                    val provTag = st.optString("provider").takeIf { it.isNotBlank() }?.let { "$it/" }.orEmpty()
                    val keyTag = st.optString("keyLabel").takeIf { it.isNotBlank() }?.let { "($it)" }.orEmpty()
                    appendLine(
                        "  [Step ${st.optInt("step")}] ${st.optString("time")} pkg=${st.optString("pkg")} " +
                            "nodes=${st.optInt("nodes")} prompt=${st.optInt("promptChars")}c shot=${st.optInt("shotKb")}KB " +
                            "model=${provTag}${st.optString("model")}$keyTag latency=${st.optLong("aiLatencyMs")}ms " +
                            "cont=${st.optBoolean("wantsContinue")} hash=${st.optString("screenHash")}"
                    )
                    if (st.optString("page").isNotBlank()) {
                        appendLine("    Page: ${st.optString("page")}")
                    }
                    val wf = st.optJSONArray("waterfall")
                    if (wf != null && wf.length() > 0) {
                        appendLine("    Waterfall:")
                        for (w in 0 until wf.length()) appendLine("      > ${wf.optString(w)}")
                    }
                    if (st.optString("reply").isNotBlank()) {
                        appendLine("    AI Thought: ${st.optString("reply")}")
                    }
                    val exec = st.optJSONArray("exec") ?: JSONArray()
                    for (e in 0 until exec.length()) {
                        val ev = exec.optJSONObject(e) ?: continue
                        val mark = if (ev.optBoolean("ok")) "✓" else "✕"
                        append(
                            "    $mark ${ev.optString("type")} [${ev.optString("reason")}] " +
                                "method=${ev.optString("method")} ${ev.optLong("durationMs")}ms"
                        )
                        if (ev.has("tapPx")) append(" tap=${ev.optString("tapPx")}")
                        if (ev.has("screenChanged")) {
                            append(" changed=${ev.optBoolean("screenChanged")}(${ev.optString("hashChange")})")
                        }
                        appendLine(" — ${ev.optString("label")}")

                        val tgt = ev.optJSONObject("target")
                        if (tgt != null) {
                            val parts = buildList {
                                add("#${tgt.optInt("id")}")
                                add(tgt.optString("cls"))
                                add("edit=${tgt.optBoolean("editable")}")
                                add("rect=(${tgt.optString("rect")})")
                                if (tgt.has("nearLabel")) add("near=\"${tgt.optString("nearLabel")}\"")
                                if (tgt.has("hint")) add("hint=\"${tgt.optString("hint")}\"")
                                if (tgt.has("text")) add("text=\"${tgt.optString("text")}\"")
                                if (tgt.has("viewId")) add("id=${tgt.optString("viewId")}")
                            }
                            appendLine("      Target: ${parts.joinToString(" ")}")
                        }
                        if (ev.has("before") || ev.has("after")) {
                            appendLine("      Value: \"${ev.optString("before")}\" -> \"${ev.optString("after")}\"")
                        }
                        if (ev.optString("details").isNotBlank()) {
                            appendLine("      Details: ${ev.optString("details")}")
                        }
                    }
                }
            }
        }
    }

    private fun findOrCreateStep(steps: JSONArray, stepNum: Int): JSONObject {
        for (i in 0 until steps.length()) {
            val obj = steps.optJSONObject(i) ?: continue
            if (obj.optInt("step") == stepNum) return obj
        }
        return JSONObject().apply {
            put("step", stepNum)
            put("exec", JSONArray())
        }.also { steps.put(it) }
    }

    private fun mutateRun(context: Context, runId: String, block: (JSONObject) -> Unit) {
        val runs = loadRunsArray(context)
        var changed = false
        for (i in 0 until runs.length()) {
            val r = runs.optJSONObject(i) ?: continue
            if (r.optString("id") == runId) {
                block(r)
                changed = true
                break
            }
        }
        if (changed) saveRunsArray(context, runs)
    }

    fun getRawRuns(context: Context): JSONArray = loadRunsArray(context)

    private fun loadRunsArray(context: Context): JSONArray {
        val raw = prefs(context).getString(KEY_RUNS, null) ?: return JSONArray()
        return runCatching { JSONArray(raw) }.getOrElse { JSONArray() }
    }

    private fun saveRunsArray(context: Context, arr: JSONArray) {
        prefs(context).edit().putString(KEY_RUNS, arr.toString()).apply()
    }
}
