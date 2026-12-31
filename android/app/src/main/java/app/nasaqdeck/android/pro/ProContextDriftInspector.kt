package app.nasaqdeck.android.pro

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DriftEvent(
    val timestamp: String,
    val code: String,
    val severity: String, // WARN, ERROR, USER_MARK
    val url: String,
    val goal: String,
    val detail: String,
    val snapshot: String = ""
)

/**
 * Universal Project & Context Drift Inspector (works across ALL websites — NOT limited to AI Studio).
 * Detects:
 *  - REPO_DUPLICATION_RISK: trying to create a NEW GitHub repo when an existing linked repo is already in session
 *  - CONTEXT_DRIFT: wandering to an unrelated repo/service/project vs. the user's goal & start tab
 *  - EXCESSIVE_WAIT_LOOP: repeating wait_ms 3+ times without DOM progress
 *  - COPILOT_DELEGATION: passively waiting on another AI assistant (e.g., GitHub Copilot) instead of reading files
 *  - GSI_BLOCK_LOOP: hitting blocked Google Sign-In transform frames
 *  - URL_BAR_FILL_GUARD: preventing accidental overwrite of Chrome's url_bar / omnibox
 *  - INVALID_TAP_COORD: out-of-range tap_xy normalized coordinates (>1.5)
 *  - UNVERIFIED_DONE: calling done right after wait loops / without real file reads
 *  - USER_MARK: live 1-tap feedback pinned by the user during real-world testing
 */
object ProContextDriftInspector {
    private const val PREF_NAME = "nasaq_context_drift_inspector_v1"
    private const val KEY_EVENTS = "events_json"
    private const val KEY_LINKED_REPO = "linked_repo_slug"
    private const val KEY_LINKED_PROJECT_HINT = "linked_project_hint"
    private const val MAX_EVENTS = 60

    private val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    private val repoSlugRegex = Regex("""github\.com/([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)""", RegexOption.IGNORE_CASE)
    private val reservedGithubOwners = setOf(
        "new", "settings", "login", "signup", "features", "marketplace", "explore",
        "topics", "collections", "events", "notifications", "issues", "pulls", "search",
        "organizations", "orgs", "sponsors", "about", "pricing", "security", "codespaces", "copilot"
    )

    fun extractRepoSlug(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val m = repoSlugRegex.find(url) ?: return null
        val slug = m.groupValues[1].trimEnd('/')
        val owner = slug.substringBefore('/').lowercase(Locale.US)
        val repo = slug.substringAfter('/', "").lowercase(Locale.US)
        if (owner in reservedGithubOwners || repo.isBlank()) return null
        if (repo in setOf("new", "settings", "issues", "pulls")) {
            return "$owner/$repo"
        }
        return slug
    }

    fun getLinkedRepo(context: Context): String? =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LINKED_REPO, null)
            ?.takeIf { it.isNotBlank() }

    fun setLinkedRepo(context: Context, repoSlug: String, projectHint: String = "") {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            putString(KEY_LINKED_REPO, repoSlug)
            if (projectHint.isNotBlank()) putString(KEY_LINKED_PROJECT_HINT, projectHint.take(120))
            apply()
        }
    }

    fun clearSessionLinks(context: Context) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_LINKED_REPO)
            .remove(KEY_LINKED_PROJECT_HINT)
            .apply()
    }

    fun observeContext(
        context: Context,
        goal: String,
        currentUrl: String,
        visitedUrls: List<String> = emptyList()
    ) {
        val currentRepo = extractRepoSlug(currentUrl)
        val linkedRepo = getLinkedRepo(context)
        if (currentRepo != null && !currentRepo.endsWith("/new")) {
            if (linkedRepo.isNullOrBlank()) {
                setLinkedRepo(context, currentRepo, goal.take(80))
            } else if (!linkedRepo.equals(currentRepo, ignoreCase = true)) {
                val goalMentionsCurrent = goal.contains(currentRepo.substringAfter('/'), ignoreCase = true) ||
                    goal.contains(currentRepo, ignoreCase = true)
                if (!goalMentionsCurrent) {
                    recordEvent(
                        context = context,
                        code = "CONTEXT_DRIFT",
                        severity = "WARN",
                        url = currentUrl,
                        goal = goal,
                        detail = "انتقل الوكيل من المستودع المرتبط ($linkedRepo) إلى مستودع آخر ($currentRepo) لم يُذكر في الطلب!"
                    )
                }
            }
        }

        // Check cross-platform project drift hint (Render / AI Studio / Vercel / Firebase / Netlify / Replit)
        val isTrackedPlatform = listOf(
            "github.com", "aistudio.google.com", "render.com", "vercel.com",
            "netlify.com", "console.firebase.google.com", "replit.com"
        ).any { currentUrl.contains(it, ignoreCase = true) }

        if (isTrackedPlatform && currentUrl.contains("github.com/new", ignoreCase = true)) {
            if (!linkedRepo.isNullOrBlank() && !userExplicitlyAskedNewRepo(goal)) {
                recordEvent(
                    context = context,
                    code = "REPO_DUPLICATION_RISK",
                    severity = "ERROR",
                    url = currentUrl,
                    goal = goal,
                    detail = "فتح صفحة إنشاء مستودع جديد رغم وجود مستودع مرتبط مسبقاً: $linkedRepo"
                )
            }
        }

        if (visitedUrls.size >= 4) {
            val distinctRepos = visitedUrls.mapNotNull { extractRepoSlug(it) }.distinctBy { it.lowercase(Locale.US) }
            if (distinctRepos.size >= 3) {
                recordEvent(
                    context = context,
                    code = "CONTEXT_DRIFT",
                    severity = "WARN",
                    url = currentUrl,
                    goal = goal,
                    detail = "تنقّل بين ${distinctRepos.size} مستودعات مختلفة في نفس المهمة: ${distinctRepos.joinToString(", ")}"
                )
            }
        }
    }

    fun userExplicitlyAskedNewRepo(goal: String): Boolean {
        val g = goal.lowercase(Locale.US)
        val triggers = listOf(
            "مستودع جديد", "مخزن جديد", "ريبو جديد", "انشئ مستودع", "أنشئ مستودع",
            "إنشاء مستودع", "انشاء مستودع", "new repo", "new repository",
            "create repo", "create a repo", "create repository", "create a new repository"
        )
        return triggers.any { g.contains(it) }
    }

    fun isNewRepoCreationRisk(
        context: Context,
        goal: String,
        targetUrl: String,
        actionLabel: String
    ): Pair<Boolean, String?> {
        if (userExplicitlyAskedNewRepo(goal)) return false to null
        val linkedRepo = getLinkedRepo(context)
        val labelLow = actionLabel.lowercase(Locale.US)
        val urlLow = targetUrl.lowercase(Locale.US)
        val hittingNewUrl = urlLow.contains("github.com/new") ||
            urlLow.contains("github.com/organizations/") && urlLow.contains("/repositories/new")
        val hittingNewBtn = labelLow.contains("new repository") ||
            labelLow.contains("create repository") ||
            labelLow.contains("create a new repository") ||
            labelLow.contains("مستودع جديد") ||
            labelLow.contains("إنشاء مستودع")
        if ((hittingNewUrl || hittingNewBtn) && !linkedRepo.isNullOrBlank()) {
            return true to "يوجد مستودع مرتبط مسبقاً ($linkedRepo) ولم يطلب المستخدم إنشاء مستودع جديد!"
        }
        return false to null
    }

    fun markUserFeedback(
        context: Context,
        tag: String,
        note: String,
        currentUrl: String,
        goal: String,
        openTabsSummary: String,
        memorySummary: String,
        recentStepsSummary: String
    ) {
        val snapshot = buildString {
            appendLine("Tabs: ${openTabsSummary.take(360)}")
            appendLine("Memory: ${memorySummary.take(360)}")
            appendLine("RecentSteps: ${recentStepsSummary.take(480)}")
        }.trim()
        recordEvent(
            context = context,
            code = "USER_MARK:$tag",
            severity = "USER_MARK",
            url = currentUrl,
            goal = goal,
            detail = note.ifBlank { tag },
            snapshot = snapshot
        )
    }

    fun recordEvent(
        context: Context,
        code: String,
        severity: String,
        url: String,
        goal: String,
        detail: String,
        snapshot: String = ""
    ) {
        runCatching {
            val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString(KEY_EVENTS, "[]") ?: "[]")

            // Deduplicate identical back-to-back automatic events within the same minute
            if (severity != "USER_MARK" && arr.length() > 0) {
                val last = arr.optJSONObject(0)
                if (last != null && last.optString("code") == code && last.optString("detail") == detail) {
                    return
                }
            }

            val obj = JSONObject().apply {
                put("timestamp", timeFmt.format(Date()))
                put("code", code)
                put("severity", severity)
                put("url", ProAiTraceRecorder.maskSensitive(url).take(220))
                put("goal", ProAiTraceRecorder.maskSensitive(goal).take(220))
                put("detail", ProAiTraceRecorder.maskSensitive(detail).take(320))
                if (snapshot.isNotBlank()) put("snapshot", ProAiTraceRecorder.maskSensitive(snapshot).take(900))
            }

            val next = JSONArray()
            next.put(obj)
            for (i in 0 until minOf(arr.length(), MAX_EVENTS - 1)) {
                next.put(arr.get(i))
            }
            prefs.edit().putString(KEY_EVENTS, next.toString()).apply()
        }
    }

    fun getEvents(context: Context): List<DriftEvent> {
        return runCatching {
            val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString(KEY_EVENTS, "[]") ?: "[]"
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        DriftEvent(
                            timestamp = o.optString("timestamp"),
                            code = o.optString("code"),
                            severity = o.optString("severity"),
                            url = o.optString("url"),
                            goal = o.optString("goal"),
                            detail = o.optString("detail"),
                            snapshot = o.optString("snapshot")
                        )
                    )
                }
            }
        }.getOrElse { emptyList() }
    }

    fun clearAll(context: Context) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().clear().apply()
    }

    fun formatReport(context: Context): String {
        val events = getEvents(context)
        val linkedRepo = getLinkedRepo(context) ?: "غير مرتبط بعد"
        val userMarks = events.count { it.severity == "USER_MARK" }
        val errors = events.count { it.severity == "ERROR" }
        val warns = events.count { it.severity == "WARN" }

        return buildString {
            appendLine("=== فاحص الانحراف والسياق العام (Universal Context & Project Drift Inspector) ===")
            appendLine("النطاق: جميع المواقع (GitHub, AI Studio, Render, Vercel, Netlify, Firebase, Replit, وغيرها)")
            appendLine("المستودع المرتبط بالجلسة: $linkedRepo")
            appendLine("الملخص: أخطاء انحراف=$errors | تحذيرات=$warns | وسوم المستخدم اللحظية=$userMarks | الإجمالي=${events.size}")
            if (events.isEmpty()) {
                appendLine("لا توجد حالات انحراف أو تخبيص مسجّلة حتى الآن.")
            } else {
                events.take(25).forEach { ev ->
                    val icon = when (ev.severity) {
                        "USER_MARK" -> "📌"
                        "ERROR" -> "⛔"
                        else -> "⚠"
                    }
                    appendLine("$icon [${ev.timestamp}] (${ev.code}) ${ev.detail}")
                    if (ev.url.isNotBlank()) appendLine("   URL: ${ev.url}")
                    if (ev.goal.isNotBlank()) appendLine("   Goal: ${ev.goal}")
                    if (ev.snapshot.isNotBlank()) {
                        ev.snapshot.lines().forEach { line -> appendLine("   | $line") }
                    }
                }
            }
        }
    }
}
