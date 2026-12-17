package app.nasaqdeck.android.pro

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class ProAiAction(
    val type: String, // tap_node, tap_xy, fill_node, fill_secret, scroll, scroll_to_text, press_back, open_url, save_secret, save_memory, wait_ms, recheck, done
    val nodeId: Int? = null,
    val x: Float? = null,
    val y: Float? = null,
    val text: String? = null,
    val submit: Boolean = false,
    val direction: String? = null,
    val url: String? = null,
    val ms: Long? = null,
    val label: String = "",
    val secretId: String? = null,
    val field: String? = null,
    val memoryKey: String? = null,
    val secretTitle: String? = null,
    val secretCategory: String? = null,
    val secretSite: String? = null,
    val secretEmail: String? = null,
    val secretUsername: String? = null,
    val secretPassword: String? = null,
    val secretToken: String? = null
)

data class ProAiMessage(
    val id: String = UUID.randomUUID().toString(),
    val role: String, // "user" or "assistant"
    val text: String,
    val timestamp: Long = System.currentTimeMillis(),
    val screenContextLabel: String? = null,
    val actions: List<ProAiAction> = emptyList(),
    val executionLog: String? = null
)

data class ProAiSession(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val lastPackage: String = "",
    val lastScreenLabel: String = "",
    val workingMemory: Map<String, String> = emptyMap(),
    val messages: List<ProAiMessage> = emptyList()
)

object ProAiStorage {
    private const val PREF_NAME = "nasaq_pro_ai_prefs_v1"
    private const val KEY_API_KEY = "gemini_api_key"
    private const val KEY_MODEL = "gemini_model"
    private const val KEY_AUTO_EXECUTE_V2 = "auto_execute_without_grant_v2"
    private const val KEY_INCLUDE_SCREENSHOT = "include_screenshot"
    private const val KEY_SESSIONS = "ai_chat_sessions_json"
    private const val KEY_ACTIVE_SESSION_ID = "active_session_id"

    const val DEFAULT_MODEL = "gemini-3.5-flash-lite"

    val AVAILABLE_MODELS = listOf(
        "gemini-3.5-flash-lite" to "Gemini 3.5 Flash Lite (سريع ومجاني — موصى به)",
        "gemini-3.8-flash" to "Gemini 3.8 Flash (ذكي ومتوازن لجميع المواقع)",
        "gemini-4-hydrogen" to "Gemini 4 Hydrogen (الجيل الرابع السريع)",
        "gemini-4-neon" to "Gemini 4 Neon (تحليل برمجي عميق)"
    )

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    internal fun getLegacyRawApiKey(context: Context): String =
        prefs(context).getString(KEY_API_KEY, "")?.trim().orEmpty()

    internal fun saveLegacyRawApiKey(context: Context, key: String) {
        prefs(context).edit().putString(KEY_API_KEY, key.trim()).commit()
    }

    fun getApiKey(context: Context): String {
        val active = ProSecretsVault.getActiveGeminiKeySlot(context)?.apiKey
        return active?.takeIf { it.isNotBlank() } ?: getLegacyRawApiKey(context)
    }

    fun saveApiKey(context: Context, key: String, label: String = "") {
        val clean = key.trim()
        if (clean.isBlank()) {
            saveLegacyRawApiKey(context, "")
            return
        }
        ProSecretsVault.addOrActivateGeminiKey(context, clean, label)
    }

    fun getSelectedModel(context: Context): String {
        val raw = prefs(context).getString(KEY_MODEL, DEFAULT_MODEL)?.trim().orEmpty()
        val migrated = when (raw) {
            "", "gemini-2.5-flash", "gemini-1.5-flash", "gemini-2.0-flash" -> "gemini-3.5-flash-lite"
            "gemini-2.5-pro", "gemini-1.5-pro", "gemini-2.0-pro" -> "gemini-3.8-flash"
            else -> raw
        }
        if (migrated != raw) {
            saveSelectedModel(context, migrated)
        }
        return migrated
    }

    fun saveSelectedModel(context: Context, model: String) {
        prefs(context).edit().putString(KEY_MODEL, model.trim().ifBlank { DEFAULT_MODEL }).apply()
    }

    // Default false: always converse first and wait for user's "منح الإذن والتنفيذ" tap
    fun isAutoExecute(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_EXECUTE_V2, false)

    fun setAutoExecute(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_EXECUTE_V2, enabled).apply()
    }

    fun isIncludeScreenshot(context: Context): Boolean =
        prefs(context).getBoolean(KEY_INCLUDE_SCREENSHOT, true)

    fun setIncludeScreenshot(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_INCLUDE_SCREENSHOT, enabled).apply()
    }

    @Synchronized
    fun loadSessions(context: Context): List<ProAiSession> {
        val raw = prefs(context).getString(KEY_SESSIONS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                val memObj = obj.optJSONObject("workingMemory")
                val memMap = LinkedHashMap<String, String>()
                if (memObj != null) {
                    val keys = memObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = memObj.optString(k, "")
                        if (k.isNotBlank() && v.isNotBlank()) memMap[k] = v
                    }
                }

                val msgsArr = obj.optJSONArray("messages") ?: JSONArray()
                val msgs = (0 until msgsArr.length()).map { j ->
                    val m = msgsArr.getJSONObject(j)
                    val actArr = m.optJSONArray("actions") ?: JSONArray()
                    val actions = (0 until actArr.length()).map { k ->
                        val a = actArr.getJSONObject(k)
                        ProAiAction(
                            type = a.optString("type", ""),
                            nodeId = if (a.has("nodeId") && !a.isNull("nodeId")) a.optInt("nodeId") else null,
                            x = if (a.has("x") && !a.isNull("x")) a.optDouble("x").toFloat() else null,
                            y = if (a.has("y") && !a.isNull("y")) a.optDouble("y").toFloat() else null,
                            text = a.optString("text", "").takeIf { a.has("text") && !a.isNull("text") },
                            submit = a.optBoolean("submit", false),
                            direction = a.optString("direction", "").takeIf { it.isNotBlank() },
                            url = a.optString("url", "").takeIf { it.isNotBlank() },
                            ms = if (a.has("ms") && !a.isNull("ms")) a.optLong("ms") else null,
                            label = a.optString("label", ""),
                            secretId = a.optString("secretId", "").takeIf { it.isNotBlank() },
                            field = a.optString("field", "").takeIf { it.isNotBlank() },
                            memoryKey = a.optString("memoryKey", "").takeIf { it.isNotBlank() },
                            secretTitle = a.optString("secretTitle", "").takeIf { it.isNotBlank() },
                            secretCategory = a.optString("secretCategory", "").takeIf { it.isNotBlank() },
                            secretSite = a.optString("secretSite", "").takeIf { it.isNotBlank() },
                            secretEmail = a.optString("secretEmail", "").takeIf { it.isNotBlank() },
                            secretUsername = a.optString("secretUsername", "").takeIf { it.isNotBlank() },
                            secretPassword = a.optString("secretPassword", "").takeIf { it.isNotBlank() },
                            secretToken = a.optString("secretToken", "").takeIf { it.isNotBlank() }
                        )
                    }
                    ProAiMessage(
                        id = m.optString("id", UUID.randomUUID().toString()),
                        role = m.optString("role", "user"),
                        text = m.optString("text", ""),
                        timestamp = m.optLong("timestamp", System.currentTimeMillis()),
                        screenContextLabel = m.optString("screenContextLabel", "").takeIf { it.isNotBlank() },
                        actions = actions,
                        executionLog = m.optString("executionLog", "").takeIf { it.isNotBlank() }
                    )
                }
                ProAiSession(
                    id = obj.optString("id", UUID.randomUUID().toString()),
                    title = obj.optString("title", "جلسة مساعد الشاشة"),
                    createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                    updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
                    lastPackage = obj.optString("lastPackage", ""),
                    lastScreenLabel = obj.optString("lastScreenLabel", ""),
                    workingMemory = memMap,
                    messages = msgs
                )
            }.sortedByDescending { it.updatedAt }
        }.getOrElse { emptyList() }
    }

    @Synchronized
    fun saveSessions(context: Context, sessions: List<ProAiSession>) {
        val arr = JSONArray()
        sessions.take(25).forEach { s ->
            val memObj = JSONObject()
            s.workingMemory.entries.take(40).forEach { (k, v) ->
                memObj.put(k, v)
            }

            val msgsArr = JSONArray()
            s.messages.takeLast(60).forEach { m ->
                val actArr = JSONArray()
                m.actions.forEach { a ->
                    actArr.put(
                        JSONObject().apply {
                            put("type", a.type)
                            if (a.nodeId != null) put("nodeId", a.nodeId)
                            if (a.x != null) put("x", a.x.toDouble())
                            if (a.y != null) put("y", a.y.toDouble())
                            if (a.text != null) put("text", a.text)
                            put("submit", a.submit)
                            if (a.direction != null) put("direction", a.direction)
                            if (a.url != null) put("url", a.url)
                            if (a.ms != null) put("ms", a.ms)
                            put("label", a.label)
                            if (a.secretId != null) put("secretId", a.secretId)
                            if (a.field != null) put("field", a.field)
                            if (a.memoryKey != null) put("memoryKey", a.memoryKey)
                            if (a.secretTitle != null) put("secretTitle", a.secretTitle)
                            if (a.secretCategory != null) put("secretCategory", a.secretCategory)
                            if (a.secretSite != null) put("secretSite", a.secretSite)
                            if (a.secretEmail != null) put("secretEmail", a.secretEmail)
                            if (a.secretUsername != null) put("secretUsername", a.secretUsername)
                            if (a.secretPassword != null) put("secretPassword", a.secretPassword)
                            if (a.secretToken != null) put("secretToken", a.secretToken)
                        }
                    )
                }
                msgsArr.put(
                    JSONObject().apply {
                        put("id", m.id)
                        put("role", m.role)
                        put("text", m.text)
                        put("timestamp", m.timestamp)
                        if (m.screenContextLabel != null) put("screenContextLabel", m.screenContextLabel)
                        put("actions", actArr)
                        if (m.executionLog != null) put("executionLog", m.executionLog)
                    }
                )
            }
            arr.put(
                JSONObject().apply {
                    put("id", s.id)
                    put("title", s.title)
                    put("createdAt", s.createdAt)
                    put("updatedAt", s.updatedAt)
                    put("lastPackage", s.lastPackage)
                    put("lastScreenLabel", s.lastScreenLabel)
                    put("workingMemory", memObj)
                    put("messages", msgsArr)
                }
            )
        }
        prefs(context).edit().putString(KEY_SESSIONS, arr.toString()).commit()
    }

    fun getOrCreateActiveSession(context: Context): ProAiSession {
        val sessions = loadSessions(context)
        val activeId = prefs(context).getString(KEY_ACTIVE_SESSION_ID, null)
        val found = sessions.firstOrNull { it.id == activeId } ?: sessions.firstOrNull()
        if (found != null) {
            if (found.id != activeId) setActiveSessionId(context, found.id)
            return found
        }
        return createNewSession(context)
    }

    fun setActiveSessionId(context: Context, sessionId: String) {
        prefs(context).edit().putString(KEY_ACTIVE_SESSION_ID, sessionId).commit()
    }

    fun createNewSession(context: Context, initialTitle: String = "محادثة جديدة"): ProAiSession {
        val existing = loadSessions(context)
        val created = ProAiSession(
            id = UUID.randomUUID().toString(),
            title = initialTitle,
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis()
        )
        saveSessions(context, listOf(created) + existing)
        setActiveSessionId(context, created.id)
        return created
    }

    fun appendMessageToSession(
        context: Context,
        sessionId: String,
        message: ProAiMessage,
        screenPkg: String? = null,
        screenLabel: String? = null
    ): ProAiSession {
        val sessions = loadSessions(context).toMutableList()
        val idx = sessions.indexOfFirst { it.id == sessionId }
        val base = if (idx >= 0) sessions[idx] else ProAiSession(id = sessionId, title = "محادثة مساعدة")
        val nextTitle = if (
            base.messages.isEmpty() &&
            message.role == "user" &&
            message.text.isNotBlank() &&
            (base.title == "محادثة جديدة" || base.title == "محادثة مساعدة")
        ) {
            message.text.trim().take(36)
        } else base.title

        val updated = base.copy(
            title = nextTitle,
            updatedAt = System.currentTimeMillis(),
            lastPackage = screenPkg?.takeIf { it.isNotBlank() } ?: base.lastPackage,
            lastScreenLabel = screenLabel?.takeIf { it.isNotBlank() } ?: base.lastScreenLabel,
            messages = base.messages + message
        )
        if (idx >= 0) {
            sessions[idx] = updated
        } else {
            sessions.add(0, updated)
        }
        saveSessions(context, sessions)
        setActiveSessionId(context, updated.id)
        return updated
    }

    @Synchronized
    fun updateSessionWorkingMemory(
        context: Context,
        sessionId: String,
        updates: Map<String, String>
    ): ProAiSession? {
        if (updates.isEmpty()) return null
        val sessions = loadSessions(context).toMutableList()
        val idx = sessions.indexOfFirst { it.id == sessionId }
        if (idx < 0) return null
        val s = sessions[idx]
        val nextMem = LinkedHashMap(s.workingMemory)
        updates.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) nextMem[k.trim()] = v.trim()
        }
        val updated = s.copy(workingMemory = nextMem, updatedAt = System.currentTimeMillis())
        sessions[idx] = updated
        saveSessions(context, sessions)
        return updated
    }

    fun updateLastAssistantExecutionLog(
        context: Context,
        sessionId: String,
        messageId: String,
        executionLog: String
    ) {
        val sessions = loadSessions(context).toMutableList()
        val idx = sessions.indexOfFirst { it.id == sessionId }
        if (idx < 0) return
        val session = sessions[idx]
        val updatedMsgs = session.messages.map { m ->
            if (m.id == messageId) m.copy(executionLog = executionLog) else m
        }
        sessions[idx] = session.copy(messages = updatedMsgs, updatedAt = System.currentTimeMillis())
        saveSessions(context, sessions)
    }

    fun deleteSession(context: Context, sessionId: String) {
        val filtered = loadSessions(context).filterNot { it.id == sessionId }
        saveSessions(context, filtered)
        val activeId = prefs(context).getString(KEY_ACTIVE_SESSION_ID, null)
        if (activeId == sessionId) {
            val nextId = filtered.firstOrNull()?.id
            if (nextId != null) {
                setActiveSessionId(context, nextId)
            } else {
                prefs(context).edit().remove(KEY_ACTIVE_SESSION_ID).commit()
            }
        }
    }
}
