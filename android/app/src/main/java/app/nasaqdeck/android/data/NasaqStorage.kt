package app.nasaqdeck.android.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class DailyTaskItem(
    val id: String,
    val title: String,
    val notes: String,
    val triggerAtMillis: Long,
    val enabled: Boolean = true
)

data class ResumeCheckpoint(
    val type: String, // "video", "pdf", "task", "scanner"
    val title: String,
    val uriString: String,
    val positionMs: Long = 0L,
    val pageIndex: Int = 0,
    val updatedAt: Long = System.currentTimeMillis()
)

data class TaggedScreenshotItem(
    val id: String,
    val uriString: String,
    val tagName: String,
    val deleteAtMillis: Long?
)

object NasaqStorage {
    private const val PREF_NAME = "nasaqdeck_store_v1"
    private const val KEY_TASKS = "tasks_json"
    private const val KEY_CHECKPOINT = "resume_checkpoint_json"
    private const val KEY_REPLIES = "quick_replies_json"
    private const val KEY_SCREENSHOTS = "tagged_screenshots_json"
    private const val KEY_PDF_PROGRESS = "pdf_progress_json"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun loadTasks(context: Context): List<DailyTaskItem> {
        val raw = prefs(context).getString(KEY_TASKS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        DailyTaskItem(
                            id = o.getString("id"),
                            title = o.getString("title"),
                            notes = o.optString("notes", ""),
                            triggerAtMillis = o.getLong("triggerAtMillis"),
                            enabled = o.optBoolean("enabled", true)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveTasks(context: Context, tasks: List<DailyTaskItem>) {
        val arr = JSONArray()
        tasks.forEach { t ->
            arr.put(
                JSONObject().apply {
                    put("id", t.id)
                    put("title", t.title)
                    put("notes", t.notes)
                    put("triggerAtMillis", t.triggerAtMillis)
                    put("enabled", t.enabled)
                }
            )
        }
        prefs(context).edit().putString(KEY_TASKS, arr.toString()).apply()
    }

    fun saveCheckpoint(context: Context, cp: ResumeCheckpoint) {
        val obj = JSONObject().apply {
            put("type", cp.type)
            put("title", cp.title)
            put("uriString", cp.uriString)
            put("positionMs", cp.positionMs)
            put("pageIndex", cp.pageIndex)
            put("updatedAt", cp.updatedAt)
        }
        prefs(context).edit().putString(KEY_CHECKPOINT, obj.toString()).apply()
    }

    fun loadCheckpoint(context: Context): ResumeCheckpoint? {
        val raw = prefs(context).getString(KEY_CHECKPOINT, null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            ResumeCheckpoint(
                type = o.getString("type"),
                title = o.getString("title"),
                uriString = o.optString("uriString", ""),
                positionMs = o.optLong("positionMs", 0L),
                pageIndex = o.optInt("pageIndex", 0),
                updatedAt = o.optLong("updatedAt", 0L)
            )
        }.getOrNull()
    }

    fun loadQuickReplies(context: Context): List<String> {
        val raw = prefs(context).getString(KEY_REPLIES, null)
        if (raw == null) {
            return listOf(
                "في الطريق الآن، أصل خلال دقائق",
                "سأرد عليك بعد قليل بإذن الله",
                "تم الاستلام، شكراً لك",
                "أنا في اجتماع حالياً، أرسل لي رسالة"
            )
        }
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { arr.getString(it) }
        }.getOrDefault(emptyList())
    }

    fun saveQuickReplies(context: Context, replies: List<String>) {
        val arr = JSONArray(replies)
        prefs(context).edit().putString(KEY_REPLIES, arr.toString()).apply()
    }

    fun loadTaggedScreenshots(context: Context): List<TaggedScreenshotItem> {
        val raw = prefs(context).getString(KEY_SCREENSHOTS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val del = if (o.has("deleteAtMillis") && !o.isNull("deleteAtMillis")) {
                        o.getLong("deleteAtMillis")
                    } else null
                    add(
                        TaggedScreenshotItem(
                            id = o.getString("id"),
                            uriString = o.getString("uriString"),
                            tagName = o.getString("tagName"),
                            deleteAtMillis = del
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveTaggedScreenshots(context: Context, list: List<TaggedScreenshotItem>) {
        val arr = JSONArray()
        list.forEach { item ->
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("uriString", item.uriString)
                    put("tagName", item.tagName)
                    if (item.deleteAtMillis != null) put("deleteAtMillis", item.deleteAtMillis)
                }
            )
        }
        prefs(context).edit().putString(KEY_SCREENSHOTS, arr.toString()).apply()
    }

    fun savePdfPage(context: Context, uriString: String, pageIndex: Int) {
        val raw = prefs(context).getString(KEY_PDF_PROGRESS, "{}") ?: "{}"
        val obj = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        obj.put(uriString, pageIndex)
        prefs(context).edit().putString(KEY_PDF_PROGRESS, obj.toString()).apply()
    }

    fun loadPdfPage(context: Context, uriString: String): Int {
        val raw = prefs(context).getString(KEY_PDF_PROGRESS, "{}") ?: "{}"
        return runCatching { JSONObject(raw).optInt(uriString, 0) }.getOrDefault(0)
    }
}
