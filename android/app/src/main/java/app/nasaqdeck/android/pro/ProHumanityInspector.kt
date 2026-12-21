package app.nasaqdeck.android.pro

import android.content.Context
import android.os.Build
import app.nasaqdeck.android.BuildConfig
import app.nasaqdeck.android.pro.browser.ProBrowserTraceRecorder
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class HumanitySubScores(
    val speed: Int = 0,
    val directness: Int = 0,
    val accuracy: Int = 0,
    val batching: Int = 0,
    val scrollEfficiency: Int = 0
)

data class HumanityMetrics(
    val hasData: Boolean = false,
    val overallScore: Int = 0,
    val gradeLabel: String = "لا توجد جلسات مسجّلة بعد",
    val runsAnalyzed: Int = 0,
    val totalSteps: Int = 0,
    val totalActions: Int = 0,
    val avgAiLatencyMs: Long = 0L,
    val avgActionMs: Long = 0L,
    val avgDomScanMs: Long = 0L,
    val estimatedHumanSeconds: Double = 0.0,
    val actualAgentSeconds: Double = 0.0,
    val speedRatio: Double = 1.0,
    val batchingRatio: Double = 0.0,
    val backtrackCount: Int = 0,
    val repeatedActionCount: Int = 0,
    val wastedActionCount: Int = 0,
    val failedActionCount: Int = 0,
    val scrollCount: Int = 0,
    val scrollOscillationCount: Int = 0,
    val subScores: HumanitySubScores = HumanitySubScores(),
    val findings: List<String> = emptyList(),
    val recommendations: List<String> = emptyList()
)

/**
 * فاحص الإنساني (Humanity Inspector)
 * يقيس كفاءة تحركات الوكيل الذكي (المتصفح المدمج + المساعد العائم) ويقارنها بالأداء البشري:
 * السرعة، عدم التراجع (Backtracking)، التخطيط الدفعي (Batching)، دقة أول محاولة، وكفاءة التمرير.
 * يخفي جميع كلمات السر ومفاتيح API تلقائياً قبل النسخ.
 */
object ProHumanityInspector {
    private const val HUMAN_MS_PER_ACTION = 1450L
    private const val HUMAN_MS_PER_SCREEN_THINK = 1100L
    private const val HUMAN_IDEAL_BATCH = 2.6

    fun analyze(context: Context, maxRunsPerSource: Int = 5): HumanityMetrics {
        val browserRuns = ProBrowserTraceRecorder.getRawRuns(context)
        val assistantRuns = ProAiTraceRecorder.getRawRuns(context)

        val bCount = min(browserRuns.length(), maxRunsPerSource)
        val aCount = min(assistantRuns.length(), maxRunsPerSource)
        val totalRuns = bCount + aCount

        if (totalRuns == 0) {
            return HumanityMetrics(
                hasData = false,
                overallScore = 0,
                gradeLabel = "نفّذ مهمة واحدة على الأقل ثم اضغط تحديث"
            )
        }

        var totalSteps = 0
        var totalActions = 0
        var aiLatencySum = 0L
        var aiLatencySamples = 0
        var actionMsSum = 0L
        var actionMsSamples = 0
        var domMsSum = 0L
        var domMsSamples = 0
        var backtrackCount = 0
        var repeatedActionCount = 0
        var wastedActionCount = 0
        var failedActionCount = 0
        var scrollCount = 0
        var scrollOscillationCount = 0
        var actualDurationMs = 0L
        var screenshotHeavySteps = 0
        var model503Steps = 0

        fun processRun(run: JSONObject, isBrowser: Boolean) {
            val steps = run.optJSONArray("steps") ?: JSONArray()
            val runStart = run.optLong("startedAt", 0L)
            val runFinish = run.optLong("finishedAt", 0L)
            if (runStart > 0L && runFinish > runStart) {
                actualDurationMs += (runFinish - runStart)
            }

            val seenPages = linkedSetOf<String>()
            var lastPageKey = ""
            var lastActionSig = ""
            var lastScrollDir = ""
            var runEstimatedFromStepsMs = 0L

            for (i in 0 until steps.length()) {
                val st = steps.optJSONObject(i) ?: continue
                totalSteps++

                val aiMs = st.optLong("aiLatencyMs", 0L)
                if (aiMs > 0L) {
                    aiLatencySum += aiMs
                    aiLatencySamples++
                    runEstimatedFromStepsMs += aiMs
                }

                if (isBrowser) {
                    val domMs = st.optLong("domScanMs", 0L)
                    if (domMs > 0L) {
                        domMsSum += domMs
                        domMsSamples++
                        runEstimatedFromStepsMs += domMs
                    }
                    if (st.optInt("shotKb", 0) > 65 || st.optInt("promptChars", 0) > 14000) {
                        screenshotHeavySteps++
                    }
                } else if (st.optBoolean("screenshot", false) && st.optInt("shotKb", 0) > 65) {
                    screenshotHeavySteps++
                }

                val wf = st.optJSONArray("waterfall")
                if (wf != null) {
                    var overloaded = 0
                    for (w in 0 until wf.length()) {
                        if (wf.optString(w).contains("OVERLOADED_503")) overloaded++
                    }
                    if (overloaded > 0) model503Steps++
                }

                val pageKey = if (isBrowser) {
                    val u = st.optString("url").substringBefore('#').trim()
                    val h = st.optString("domHash").trim()
                    if (u.isNotBlank()) "$u|$h" else h
                } else {
                    val p = st.optString("page").trim()
                    val h = st.optString("screenHash").trim()
                    if (p.isNotBlank()) "$p|$h" else h
                }

                if (pageKey.isNotBlank() && pageKey != lastPageKey) {
                    if (seenPages.contains(pageKey)) {
                        backtrackCount++
                    } else {
                        seenPages.add(pageKey)
                    }
                    lastPageKey = pageKey
                }

                val exec = st.optJSONArray("exec") ?: JSONArray()
                for (e in 0 until exec.length()) {
                    val ev = exec.optJSONObject(e) ?: continue
                    totalActions++
                    val ok = ev.optBoolean("ok", false)
                    val type = ev.optString("type").lowercase(Locale.US)
                    val reason = ev.optString("reason")
                    val label = ev.optString("label")
                    val ms = if (isBrowser) ev.optLong("ms", 0L) else ev.optLong("durationMs", 0L)
                    if (ms > 0L) {
                        actionMsSum += ms
                        actionMsSamples++
                        runEstimatedFromStepsMs += ms
                    }

                    if (!ok) {
                        failedActionCount++
                        wastedActionCount++
                    } else if (reason == "SCREEN_UNCHANGED" && (type.contains("click") || type.contains("tap") || type.contains("scroll"))) {
                        wastedActionCount++
                    }

                    val sig = "$type:${label.take(26)}:$pageKey"
                    if (sig == lastActionSig && pageKey.isNotBlank()) {
                        repeatedActionCount++
                    }
                    lastActionSig = sig

                    if (type.contains("scroll") || type.contains("swipe")) {
                        scrollCount++
                        val dir = when {
                            label.contains("أعلى") || label.contains("up", true) -> "up"
                            label.contains("أسفل") || label.contains("down", true) -> "down"
                            else -> ev.optString("dir", "down").lowercase(Locale.US)
                        }
                        if (lastScrollDir.isNotBlank() && lastScrollDir != dir) {
                            scrollOscillationCount++
                        }
                        lastScrollDir = dir
                    } else {
                        lastScrollDir = ""
                    }
                }
            }

            if ((runFinish <= runStart || runStart == 0L) && runEstimatedFromStepsMs > 0L) {
                actualDurationMs += runEstimatedFromStepsMs
            }
        }

        for (i in 0 until bCount) {
            browserRuns.optJSONObject(i)?.let { processRun(it, isBrowser = true) }
        }
        for (i in 0 until aCount) {
            assistantRuns.optJSONObject(i)?.let { processRun(it, isBrowser = false) }
        }

        val avgAiLatencyMs = if (aiLatencySamples > 0) aiLatencySum / aiLatencySamples else 0L
        val avgActionMs = if (actionMsSamples > 0) actionMsSum / actionMsSamples else 0L
        val avgDomScanMs = if (domMsSamples > 0) domMsSum / domMsSamples else 0L
        val batchingRatio = if (totalSteps > 0) totalActions.toDouble() / totalSteps.toDouble() else 0.0

        val effectiveActions = max(1, totalActions - wastedActionCount)
        val estimatedHumanMs = (effectiveActions * HUMAN_MS_PER_ACTION) + (max(1, totalRuns) * HUMAN_MS_PER_SCREEN_THINK * 2)
        val actualAgentMs = max(actualDurationMs, (aiLatencySum + actionMsSum + domMsSum).coerceAtLeast(1000L))
        val speedRatio = actualAgentMs.toDouble() / estimatedHumanMs.toDouble()

        val speedScore = when {
            speedRatio <= 1.25 -> 100
            speedRatio >= 6.0 -> 15
            else -> (100 - ((speedRatio - 1.25) / (6.0 - 1.25)) * 85.0).roundToInt()
        }.coerceIn(0, 100)

        val backtrackRate = if (totalSteps > 0) backtrackCount.toDouble() / totalSteps.toDouble() else 0.0
        val repeatRate = if (totalActions > 0) repeatedActionCount.toDouble() / totalActions.toDouble() else 0.0
        val directnessScore = (100 - (backtrackRate * 140.0) - (repeatRate * 120.0)).roundToInt().coerceIn(0, 100)

        val wasteRate = if (totalActions > 0) wastedActionCount.toDouble() / totalActions.toDouble() else 0.0
        val accuracyScore = (100 - (wasteRate * 135.0)).roundToInt().coerceIn(0, 100)

        val batchingScore = ((batchingRatio / HUMAN_IDEAL_BATCH) * 100.0).roundToInt().coerceIn(0, 100)

        val scrollPenalty = if (scrollCount > 0) {
            (scrollOscillationCount.toDouble() / scrollCount.toDouble()) * 110.0 +
                (max(0, scrollCount - max(1, totalActions / 3)) * 6.0)
        } else 0.0
        val scrollEfficiencyScore = (100 - scrollPenalty).roundToInt().coerceIn(0, 100)

        val overall = (
            speedScore * 0.28 +
                directnessScore * 0.24 +
                accuracyScore * 0.22 +
                batchingScore * 0.16 +
                scrollEfficiencyScore * 0.10
            ).roundToInt().coerceIn(0, 100)

        val grade = when {
            overall >= 85 -> "ممتاز — قريب جداً من الإنسان"
            overall >= 70 -> "جيد — لكنه أبطأ أو متردد قليلاً"
            overall >= 50 -> "متوسط — يحتاج تخطيط دفعي وتقليل التراجع"
            else -> "ضعيف — يتحرك كروبوت بطيء ويكرر الخطوات"
        }

        val findings = mutableListOf<String>()
        val recs = mutableListOf<String>()

        if (avgAiLatencyMs >= 4500L) {
            findings.add("زمن تفكير النموذج مرتفع (متوسط ${avgAiLatencyMs}ms لكل خطوة مقارنة بـ ~1100ms للإنسان).")
            recs.add("تفعيل وضع DOM السريع بدون لقطة شاشة في خطوات تعبئة النماذج والنقر النصي الواضح.")
        }
        if (batchingRatio < 1.35 && totalSteps >= 3) {
            findings.add("الوكيل ينفذ حركة واحدة تقريباً في كل استدعاء (معدل ${"%.2f".format(Locale.US, batchingRatio)} حركة/خطوة).")
            recs.add("إلزام الموجه (Prompt) بإرجاع خطة دفعية (3–5 حركات متتالية) للحقول والأزرار الظاهرة معاً.")
        }
        if (backtrackCount > 0) {
            findings.add("حدث تراجع أو عودة لصفحات سابقة $backtrackCount مرة أثناء الجلسات.")
            recs.add("إضافة ذاكرة مسار (Visited Page Memory) تمنع العودة لنفس الرابط أو الشاشة بعد مغادرتها بلا سبب.")
        }
        if (repeatedActionCount > 0) {
            findings.add("تكررت نفس الحركة على نفس الشاشة $repeatedActionCount مرة.")
            recs.add("تفعيل القفل التلقائي بعد فشل محاولة واحدة وتجربة بديل فوري (نقر نصي أو تمرير) بدلاً من التكرار.")
        }
        if (scrollOscillationCount > 0) {
            findings.add("تذبذب بالتمرير (أعلى ↔ أسفل) $scrollOscillationCount مرة — علامة بحث عشوائي عن العنصر.")
            recs.add("البحث الفوري في DOM عبر النص/الـ aria-label مع scrollIntoView المباشر بدلاً من التمرير الأعمى.")
        }
        if (wastedActionCount > 0) {
            findings.add("حركات مهدرة/فاشلة: $wastedActionCount من أصل $totalActions (${(wasteRate * 100).roundToInt()}%).")
            recs.add("التحقق من قابلية النقر والـ fallback بالاسم قبل تسجيل الخطوة كإجراء.")
        }
        if (screenshotHeavySteps > 0) {
            findings.add("رُصدت $screenshotHeavySteps خطوة بحجم لقطة شاشة أو نص DOM كبير يبطّئ الإرسال.")
            recs.add("ضغط DOM وحذف العناصر غير التفاعلية، وإرسال لقطة الشاشة فقط عند الغموض البصري.")
        }
        if (model503Steps > 0) {
            findings.add("تعرّض الوكيل لاختناق 503 في $model503Steps خطوة ما أضاف زمن انتظار غير ضروري.")
            recs.add("إعطاء أولوية لمزود/نموذج سريع (مثل Groq أو Gemini Flash أو مفتاح آخر) وتجاوز النموذج المثقل فوراً.")
        }
        if (findings.isEmpty()) {
            findings.add("لم تُرصد اختناقات واضحة في الجلسات الحالية — المسار مباشر ومنظم.")
            recs.add("جرّب مهمة متعددة المواقع لقياس الثبات تحت ضغط أكبر.")
        }

        return HumanityMetrics(
            hasData = true,
            overallScore = overall,
            gradeLabel = grade,
            runsAnalyzed = totalRuns,
            totalSteps = totalSteps,
            totalActions = totalActions,
            avgAiLatencyMs = avgAiLatencyMs,
            avgActionMs = avgActionMs,
            avgDomScanMs = avgDomScanMs,
            estimatedHumanSeconds = estimatedHumanMs / 1000.0,
            actualAgentSeconds = actualAgentMs / 1000.0,
            speedRatio = speedRatio,
            batchingRatio = batchingRatio,
            backtrackCount = backtrackCount,
            repeatedActionCount = repeatedActionCount,
            wastedActionCount = wastedActionCount,
            failedActionCount = failedActionCount,
            scrollCount = scrollCount,
            scrollOscillationCount = scrollOscillationCount,
            subScores = HumanitySubScores(
                speed = speedScore,
                directness = directnessScore,
                accuracy = accuracyScore,
                batching = batchingScore,
                scrollEfficiency = scrollEfficiencyScore
            ),
            findings = findings,
            recommendations = recs
        )
    }

    fun formatCopyableReport(context: Context, maxRunsPerSource: Int = 5): String {
        val m = analyze(context, maxRunsPerSource)
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        return buildString {
            appendLine("=== NasaqDeck Pro — تقرير فاحص الإنساني (Humanity Inspector) ===")
            appendLine("App: ${BuildConfig.APPLICATION_ID} v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("Generated: $ts")
            appendLine()
            if (!m.hasData) {
                appendLine("الحالة: لا توجد جلسات مسجّلة بعد. شغّل مهمة واحدة في المتصفح الذكي أو المساعد العائم ثم أعد النسخ.")
                return@buildString
            }

            appendLine("الدرجة الكلية للإنسانية: ${m.overallScore}/100 — ${m.gradeLabel}")
            appendLine("الجلسات المحلّلة: ${m.runsAnalyzed} | الخطوات (LLM Turns): ${m.totalSteps} | الحركات المنفّذة: ${m.totalActions}")
            appendLine()
            appendLine("--- المؤشرات الفرعية (0–100) ---")
            appendLine("• السرعة والاستجابة (Speed): ${m.subScores.speed}/100")
            appendLine("• المباشرة وعدم التراجع (Directness): ${m.subScores.directness}/100")
            appendLine("• دقة أول محاولة (Accuracy): ${m.subScores.accuracy}/100")
            appendLine("• التخطيط الدفعي (Batching): ${m.subScores.batching}/100")
            appendLine("• كفاءة التمرير (Scroll Efficiency): ${m.subScores.scrollEfficiency}/100")
            appendLine()
            appendLine("--- مقارنة بالأداء البشري ---")
            appendLine("• الزمن الفعلي للوكيل: ${"%.1f".format(Locale.US, m.actualAgentSeconds)}s | التقدير البشري لنفس المهمة: ${"%.1f".format(Locale.US, m.estimatedHumanSeconds)}s | النسبة: ${"%.2f".format(Locale.US, m.speedRatio)}x أبطأ/أسرع")
            appendLine("• متوسط انتظار الذكاء الاصطناعي: ${m.avgAiLatencyMs}ms (الإنسان ~1100ms)")
            appendLine("• متوسط فحص DOM: ${m.avgDomScanMs}ms | متوسط تنفيذ الحركة: ${m.avgActionMs}ms")
            appendLine("• معدل الحركات لكل استدعاء (Batching): ${"%.2f".format(Locale.US, m.batchingRatio)} (الهدف البشري ≥ 2.50)")
            appendLine("• التراجعات/العودة لصفحات سابقة (Backtracks): ${m.backtrackCount}")
            appendLine("• الحركات المكررة بنفس الشاشة (Repeats): ${m.repeatedActionCount}")
            appendLine("• الحركات المهدرة (فاشلة + بلا أثر): ${m.wastedActionCount} (منها ${m.failedActionCount} فاشلة)")
            appendLine("• التمريرات: ${m.scrollCount} | تذبذب أعلى↔أسفل: ${m.scrollOscillationCount}")
            appendLine()
            appendLine("--- الملاحظات المرصودة ---")
            m.findings.forEachIndexed { idx, f -> appendLine("${idx + 1}. ${ProAiTraceRecorder.maskSensitive(f)}") }
            appendLine()
            appendLine("--- توصيات التسريع ---")
            m.recommendations.forEachIndexed { idx, r -> appendLine("${idx + 1}. ${ProAiTraceRecorder.maskSensitive(r)}") }
        }
    }
}
