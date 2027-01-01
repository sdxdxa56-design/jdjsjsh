package app.nasaqdeck.android.pro

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import app.nasaqdeck.android.BuildConfig
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.service.SleepLockAccessibilityService
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class SecretEntry(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val category: String = CATEGORY_ACCOUNT, // account, api_key, subscription, other
    val siteOrPackage: String = "",
    val url: String = "",
    val email: String = "",
    val username: String = "",
    val password: String = "",
    val apiTokenOrKey: String = "",
    val notes: String = "",
    val autoCaptured: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    companion object {
        const val CATEGORY_ACCOUNT = "account"
        const val CATEGORY_API_KEY = "api_key"
        const val CATEGORY_SUBSCRIPTION = "subscription"
        const val CATEGORY_OTHER = "other"
    }
}

data class ModelQuotaEntry(
    val status: String, // OK, EXHAUSTED, ZERO_LIMIT, OVERLOADED, INVALID_KEY
    val reason: String = "",
    val resetAtMs: Long = 0L,
    val updatedAtMs: Long = System.currentTimeMillis()
)

data class GeminiApiKeySlot(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val apiKey: String,
    val provider: String = PROVIDER_GEMINI, // gemini, openai, deepseek, groq, openrouter, custom
    val baseUrl: String = "",
    val customModel: String = "",
    val exhausted: Boolean = false,
    val lastError: String? = null,
    val modelQuotas: Map<String, ModelQuotaEntry> = emptyMap()
) {
    companion object {
        const val PROVIDER_GEMINI = "gemini"
        const val PROVIDER_OPENAI = "openai"
        const val PROVIDER_DEEPSEEK = "deepseek"
        const val PROVIDER_GROQ = "groq"
        const val PROVIDER_OPENROUTER = "openrouter"
        const val PROVIDER_CUSTOM = "custom"

        fun providerDisplayName(p: String): String = when (p.lowercase()) {
            PROVIDER_OPENAI -> "ChatGPT / OpenAI"
            PROVIDER_DEEPSEEK -> "DeepSeek"
            PROVIDER_GROQ -> "Groq"
            PROVIDER_OPENROUTER -> "OpenRouter"
            PROVIDER_CUSTOM -> "مخصص (OpenAI API)"
            else -> "Gemini"
        }

        fun defaultModelsForProvider(p: String): List<String> = when (p.lowercase()) {
            PROVIDER_OPENAI -> listOf("gpt-4o-mini", "gpt-4.1-mini", "gpt-4o")
            PROVIDER_DEEPSEEK -> listOf("deepseek-chat", "deepseek-reasoner")
            PROVIDER_GROQ -> listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant")
            PROVIDER_OPENROUTER -> listOf(
                "openai/gpt-4o-mini",
                "google/gemini-2.0-flash-001",
                "deepseek/deepseek-chat-v3-0324",
                "meta-llama/llama-3.3-70b-instruct"
            )
            PROVIDER_CUSTOM -> emptyList()
            else -> listOf("gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-4-hydrogen", "gemini-2.5-flash-lite", "gemini-4-neon")
        }

        fun detectProviderFromKey(rawKey: String): String {
            val k = rawKey.trim()
            return when {
                k.startsWith("AIza") || k.startsWith("AQ.") -> PROVIDER_GEMINI
                k.startsWith("gsk_") -> PROVIDER_GROQ
                k.startsWith("sk-or-") -> PROVIDER_OPENROUTER
                k.startsWith("sk-proj-") -> PROVIDER_OPENAI
                k.startsWith("sk-") -> PROVIDER_OPENAI
                else -> PROVIDER_GEMINI
            }
        }
    }
}

object ProSecretsVault {
    private const val PREF_NAME = "nasaq_pro_secrets_vault_v1"
    private const val KEY_SECRETS_ENC = "secrets_encrypted_blob"
    private const val KEY_SECRETS_PLAIN_FALLBACK = "secrets_plain_fallback"
    private const val KEY_GEMINI_POOL_ENC = "gemini_pool_encrypted_blob"
    private const val KEY_ACTIVE_GEMINI_KEY_ID = "active_gemini_key_id"
    private const val KEY_AUTO_CAPTURE = "auto_capture_secrets_enabled"
    private const val KEYSTORE_ALIAS = "nasaqdeck_pro_vault_aes_key"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun isAutoCaptureEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_CAPTURE, true)

    fun setAutoCaptureEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_CAPTURE, enabled).apply()
    }

    // ---------- AES-GCM Hardware KeyStore Encryption (API 23+) with private prefs fallback ----------

    private fun getOrCreateAesKey(): SecretKey? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        return runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey
            if (existing != null) return@runCatching existing
            val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            kg.init(
                KeyGenParameterSpec.Builder(
                    KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            kg.generateKey()
        }.getOrNull()
    }

    private fun encryptString(plain: String): String? {
        val key = getOrCreateAesKey() ?: return null
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val enc = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            Base64.encodeToString(iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(enc, Base64.NO_WRAP)
        }.getOrNull()
    }

    private fun decryptString(blob: String): String? {
        val key = getOrCreateAesKey() ?: return null
        val parts = blob.split(':')
        if (parts.size != 2) return null
        return runCatching {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val enc = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(enc), Charsets.UTF_8)
        }.getOrNull()
    }

    private fun readProtectedJson(context: Context, encKey: String, plainKey: String? = null): String {
        val p = prefs(context)
        val enc = p.getString(encKey, null)
        if (!enc.isNullOrBlank()) {
            val dec = decryptString(enc)
            if (dec != null) return dec
            // Fallback if stored plain on API <23
            if (enc.startsWith("[") || enc.startsWith("{")) return enc
        }
        return if (plainKey != null) p.getString(plainKey, null).orEmpty() else ""
    }

    private fun writeProtectedJson(context: Context, encKey: String, json: String, plainKey: String? = null) {
        val enc = encryptString(json)
        val editor = prefs(context).edit()
        if (enc != null) {
            editor.putString(encKey, enc)
            if (plainKey != null) editor.remove(plainKey)
        } else {
            editor.putString(encKey, json)
        }
        editor.commit()
    }

    // ---------- Secrets CRUD ----------

    @Synchronized
    fun loadSecrets(context: Context): List<SecretEntry> {
        val raw = readProtectedJson(context, KEY_SECRETS_ENC, KEY_SECRETS_PLAIN_FALLBACK)
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                SecretEntry(
                    id = o.optString("id", UUID.randomUUID().toString()),
                    title = o.optString("title", ""),
                    category = o.optString("category", SecretEntry.CATEGORY_ACCOUNT),
                    siteOrPackage = o.optString("siteOrPackage", ""),
                    url = o.optString("url", ""),
                    email = o.optString("email", ""),
                    username = o.optString("username", ""),
                    password = o.optString("password", ""),
                    apiTokenOrKey = o.optString("apiTokenOrKey", ""),
                    notes = o.optString("notes", ""),
                    autoCaptured = o.optBoolean("autoCaptured", false),
                    createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                    updatedAt = o.optLong("updatedAt", System.currentTimeMillis())
                )
            }.sortedByDescending { it.updatedAt }
        }.getOrElse { emptyList() }
    }

    @Synchronized
    fun saveSecrets(context: Context, list: List<SecretEntry>) {
        val arr = JSONArray()
        list.take(250).forEach { s ->
            arr.put(
                JSONObject().apply {
                    put("id", s.id)
                    put("title", s.title)
                    put("category", s.category)
                    put("siteOrPackage", s.siteOrPackage)
                    put("url", s.url)
                    put("email", s.email)
                    put("username", s.username)
                    put("password", s.password)
                    put("apiTokenOrKey", s.apiTokenOrKey)
                    put("notes", s.notes)
                    put("autoCaptured", s.autoCaptured)
                    put("createdAt", s.createdAt)
                    put("updatedAt", s.updatedAt)
                }
            )
        }
        writeProtectedJson(context, KEY_SECRETS_ENC, arr.toString(), KEY_SECRETS_PLAIN_FALLBACK)
    }

    @Synchronized
    fun upsertSecret(context: Context, entry: SecretEntry): SecretEntry {
        val current = loadSecrets(context).toMutableList()
        val now = System.currentTimeMillis()
        val idx = current.indexOfFirst { it.id == entry.id }
        val normalized = entry.copy(
            title = entry.title.trim().ifBlank {
                entry.siteOrPackage.ifBlank { entry.email.ifBlank { "حساب محفوظ" } }
            },
            siteOrPackage = entry.siteOrPackage.trim(),
            url = entry.url.trim(),
            email = entry.email.trim(),
            username = entry.username.trim(),
            password = entry.password,
            apiTokenOrKey = entry.apiTokenOrKey.trim(),
            notes = entry.notes.trim(),
            updatedAt = now
        )
        if (idx >= 0) {
            current[idx] = normalized
        } else {
            current.add(0, normalized)
        }
        saveSecrets(context, current)
        return normalized
    }

    @Synchronized
    fun mergeCapturedSecret(
        context: Context,
        siteOrPackage: String,
        url: String = "",
        email: String = "",
        username: String = "",
        password: String = "",
        apiTokenOrKey: String = "",
        titleHint: String = "",
        category: String = SecretEntry.CATEGORY_ACCOUNT,
        notes: String = "",
        autoCaptured: Boolean = true
    ): SecretEntry? {
        val cleanSite = siteOrPackage.trim().lowercase()
        val cleanEmail = email.trim()
        val cleanUser = username.trim()
        val cleanPass = password.takeIf { it.isNotBlank() && !isMaskedDotsOnly(it) }.orEmpty()
        val rawTok = apiTokenOrKey.trim()
        val cleanToken = rawTok.takeIf { it.isNotBlank() && !isMaskedApiKey(it) }.orEmpty()

        if (cleanEmail.isBlank() && cleanUser.isBlank() && cleanPass.isBlank() && cleanToken.isBlank()) {
            return null
        }

        val list = loadSecrets(context).toMutableList()
        val existingIdx = list.indexOfFirst { s ->
            val sameSite = cleanSite.isNotBlank() && (
                s.siteOrPackage.equals(cleanSite, ignoreCase = true) ||
                    s.url.contains(cleanSite, ignoreCase = true)
                )
            val sameIdentity = (cleanEmail.isNotBlank() && s.email.equals(cleanEmail, ignoreCase = true)) ||
                (cleanUser.isNotBlank() && s.username.equals(cleanUser, ignoreCase = true)) ||
                (cleanToken.isNotBlank() && s.apiTokenOrKey == cleanToken)
            (sameSite && sameIdentity) ||
                (sameSite && cleanEmail.isBlank() && cleanUser.isBlank() && cleanToken.isBlank() && cleanPass.isNotBlank()) ||
                (cleanToken.isNotBlank() && s.apiTokenOrKey == cleanToken)
        }

        val now = System.currentTimeMillis()
        val result = if (existingIdx >= 0) {
            val prev = list[existingIdx]
            val merged = prev.copy(
                title = titleHint.takeIf { it.isNotBlank() } ?: prev.title,
                category = if (cleanToken.isNotBlank() && prev.category == SecretEntry.CATEGORY_ACCOUNT && prev.password.isBlank()) {
                    SecretEntry.CATEGORY_API_KEY
                } else prev.category,
                siteOrPackage = cleanSite.ifBlank { prev.siteOrPackage },
                url = url.trim().ifBlank { prev.url },
                email = cleanEmail.ifBlank { prev.email },
                username = cleanUser.ifBlank { prev.username },
                password = cleanPass.ifBlank { prev.password },
                apiTokenOrKey = cleanToken.ifBlank { prev.apiTokenOrKey },
                notes = if (notes.isNotBlank() && !prev.notes.contains(notes)) {
                    listOf(prev.notes, notes).filter { it.isNotBlank() }.joinToString(" | ")
                } else prev.notes,
                updatedAt = now
            )
            list[existingIdx] = merged
            merged
        } else {
            val created = SecretEntry(
                title = titleHint.ifBlank { cleanSite.ifBlank { "حساب / سر محفوظ" } },
                category = category,
                siteOrPackage = cleanSite,
                url = url.trim(),
                email = cleanEmail,
                username = cleanUser,
                password = cleanPass,
                apiTokenOrKey = cleanToken,
                notes = notes.trim(),
                autoCaptured = autoCaptured,
                createdAt = now,
                updatedAt = now
            )
            list.add(0, created)
            created
        }

        saveSecrets(context, list)
        return result
    }

    @Synchronized
    fun deleteSecret(context: Context, id: String) {
        val next = loadSecrets(context).filterNot { it.id == id }
        saveSecrets(context, next)
    }

    fun getSecretFieldValue(context: Context, secretId: String, field: String): String? {
        val entry = loadSecrets(context).firstOrNull { it.id == secretId } ?: return null
        return when (field.lowercase().trim()) {
            "email", "mail" -> entry.email.takeIf { it.isNotBlank() } ?: entry.username.takeIf { it.contains("@") }
            "username", "user", "login" -> entry.username.takeIf { it.isNotBlank() } ?: entry.email
            "password", "pass", "pwd" -> entry.password.takeIf { it.isNotBlank() }
            "token", "api_key", "apikey", "key", "secret" -> entry.apiTokenOrKey.takeIf { it.isNotBlank() }
            "url", "site" -> entry.url.takeIf { it.isNotBlank() } ?: entry.siteOrPackage
            "notes", "note" -> entry.notes.takeIf { it.isNotBlank() }
            else -> entry.apiTokenOrKey.ifBlank { entry.password.ifBlank { entry.email.ifBlank { entry.username } } }
        }
    }

    fun formatVaultSummaryForAi(context: Context, currentScreenText: String): String {
        val secrets = loadSecrets(context)
        if (secrets.isEmpty()) {
            return "خزنة الأسرار فارغة حالياً (يمكن للمستخدم إضافة الحسابات يدوياً أو تسجيل الدخول في أي موقع وسيتم التقاطها)."
        }

        val lowerScreen = currentScreenText.lowercase()
        val sorted = secrets.sortedByDescending { s ->
            var score = 0
            val site = s.siteOrPackage.lowercase()
            if (site.isNotBlank() && lowerScreen.contains(site.substringBefore('.'))) score += 100
            if (s.title.isNotBlank() && lowerScreen.contains(s.title.lowercase())) score += 80
            if (s.category == SecretEntry.CATEGORY_API_KEY) score += 20
            score
        }

        return buildString {
            appendLine("الأسرار والحسابات المحفوظة في خزنة نَسَق دِك (استخدم `fill_secret` مع `secret_id` و `field` لتعبئتها بدقة 100% دون أخطاء كتابة؛ وإذا احتجت إرسال مفتاح/معرف إلى ذكاء آخر في المحادثة فالقيم المتاحة أدناه):")
            sorted.take(22).forEach { s ->
                val availableFields = buildList {
                    if (s.email.isNotBlank()) add("email=\"${s.email}\"")
                    if (s.username.isNotBlank()) add("username=\"${s.username}\"")
                    if (s.password.isNotBlank()) add("password=[محفوظ في الخزنة - استخدم field=\"password\"]")
                    if (s.apiTokenOrKey.isNotBlank()) {
                        val preview = if (s.apiTokenOrKey.length > 10) s.apiTokenOrKey else s.apiTokenOrKey
                        add("token=\"$preview\"")
                    }
                    if (s.url.isNotBlank()) add("url=\"${s.url}\"")
                    if (s.notes.isNotBlank()) add("notes=\"${s.notes.take(80)}\"")
                }.joinToString(" | ")
                appendLine("- secret_id=\"${s.id}\" | [${s.category}] ${s.title} (${s.siteOrPackage}) => $availableFields")
            }
        }
    }

    private fun isMaskedDotsOnly(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true
        return trimmed.all { it == '•' || it == '*' || it == '●' || it == '·' }
    }

    // ---------- Multi-Key Pool for Gemini API ----------

    @Synchronized
    fun loadGeminiKeys(context: Context): List<GeminiApiKeySlot> {
        val raw = readProtectedJson(context, KEY_GEMINI_POOL_ENC)
        val parsed = if (raw.isNotBlank()) {
            runCatching {
                val arr = JSONArray(raw)
                (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    val apiKey = o.optString("apiKey", "").trim()
                    val qObj = o.optJSONObject("modelQuotas")
                    val qMap = LinkedHashMap<String, ModelQuotaEntry>()
                    if (qObj != null) {
                        val keys = qObj.keys()
                        while (keys.hasNext()) {
                            val mk = keys.next()
                            val mo = qObj.optJSONObject(mk) ?: continue
                            qMap[mk] = ModelQuotaEntry(
                                status = mo.optString("status", "OK"),
                                reason = mo.optString("reason", ""),
                                resetAtMs = mo.optLong("resetAtMs", 0L),
                                updatedAtMs = mo.optLong("updatedAtMs", 0L)
                            )
                        }
                    }
                    GeminiApiKeySlot(
                        id = o.optString("id", UUID.randomUUID().toString()),
                        label = o.optString("label", "مفتاح ${i + 1}"),
                        apiKey = apiKey,
                        provider = o.optString("provider", "").ifBlank { GeminiApiKeySlot.detectProviderFromKey(apiKey) },
                        baseUrl = o.optString("baseUrl", ""),
                        customModel = o.optString("customModel", ""),
                        exhausted = o.optBoolean("exhausted", false),
                        lastError = o.optString("lastError", "").takeIf { it.isNotBlank() },
                        modelQuotas = qMap
                    )
                }.filter { it.apiKey.isNotBlank() }
            }.getOrElse { emptyList() }
        } else emptyList()

        // Ensure legacy single key from ProAiStorage is migrated into slot 1 automatically
        val legacyKey = ProAiStorage.getLegacyRawApiKey(context)
        if (parsed.isEmpty() && legacyKey.isNotBlank()) {
            val slot = GeminiApiKeySlot(
                label = "المفتاح الأساسي",
                apiKey = legacyKey,
                provider = GeminiApiKeySlot.detectProviderFromKey(legacyKey)
            )
            saveGeminiKeys(context, listOf(slot), slot.id)
            return listOf(slot)
        }
        // Auto-migrate misclassified DeepSeek keys (both OpenAI & DeepSeek start with "sk-")
        var migrated = false
        val fixed = parsed.map { slot ->
            val lblLow = slot.label.lowercase()
            if (lblLow.contains("deepseek") && slot.provider == GeminiApiKeySlot.PROVIDER_OPENAI) {
                migrated = true
                slot.copy(
                    provider = GeminiApiKeySlot.PROVIDER_DEEPSEEK,
                    exhausted = false,
                    lastError = null,
                    modelQuotas = emptyMap()
                )
            } else {
                slot
            }
        }
        if (migrated) {
            saveGeminiKeys(context, fixed)
            return fixed
        }
        return fixed
    }

    @Synchronized
    fun saveGeminiKeys(context: Context, slots: List<GeminiApiKeySlot>, activeId: String? = null) {
        val arr = JSONArray()
        slots.forEach { s ->
            val qObj = JSONObject()
            s.modelQuotas.forEach { (mk, q) ->
                qObj.put(
                    mk,
                    JSONObject().apply {
                        put("status", q.status)
                        put("reason", q.reason.take(140))
                        put("resetAtMs", q.resetAtMs)
                        put("updatedAtMs", q.updatedAtMs)
                    }
                )
            }
            arr.put(
                JSONObject().apply {
                    put("id", s.id)
                    put("label", s.label)
                    put("apiKey", s.apiKey.trim())
                    put("provider", s.provider.ifBlank { GeminiApiKeySlot.detectProviderFromKey(s.apiKey) })
                    if (s.baseUrl.isNotBlank()) put("baseUrl", s.baseUrl.trim())
                    if (s.customModel.isNotBlank()) put("customModel", s.customModel.trim())
                    put("exhausted", s.exhausted)
                    if (s.lastError != null) put("lastError", s.lastError)
                    put("modelQuotas", qObj)
                }
            )
        }
        writeProtectedJson(context, KEY_GEMINI_POOL_ENC, arr.toString())
        val chosen = if (activeId != null && slots.any { it.id == activeId }) {
            activeId
        } else {
            val cur = prefs(context).getString(KEY_ACTIVE_GEMINI_KEY_ID, null)
            if (cur != null && slots.any { it.id == cur }) cur else slots.firstOrNull()?.id
        }
        val editor = prefs(context).edit()
        if (chosen != null) editor.putString(KEY_ACTIVE_GEMINI_KEY_ID, chosen) else editor.remove(KEY_ACTIVE_GEMINI_KEY_ID)
        editor.commit()

        val activeSlot = slots.firstOrNull { it.id == chosen } ?: slots.firstOrNull()
        ProAiStorage.saveLegacyRawApiKey(context, activeSlot?.apiKey.orEmpty())
    }

    @Synchronized
    fun getActiveGeminiKeySlot(context: Context): GeminiApiKeySlot? {
        val slots = loadGeminiKeys(context)
        if (slots.isEmpty()) return null
        val activeId = prefs(context).getString(KEY_ACTIVE_GEMINI_KEY_ID, null)
        return slots.firstOrNull { it.id == activeId } ?: slots.firstOrNull()
    }

    @Synchronized
    fun addOrActivateGeminiKey(
        context: Context,
        rawKey: String,
        customLabel: String = "",
        provider: String? = null,
        baseUrl: String = "",
        customModel: String = ""
    ): GeminiApiKeySlot {
        val clean = rawKey.trim()
        val resolvedProvider = provider?.takeIf { it.isNotBlank() }
            ?: if (customLabel.contains("deepseek", ignoreCase = true) && clean.startsWith("sk-")) {
                GeminiApiKeySlot.PROVIDER_DEEPSEEK
            } else {
                GeminiApiKeySlot.detectProviderFromKey(clean)
            }
        val slots = loadGeminiKeys(context).toMutableList()
        val existingIdx = slots.indexOfFirst { it.apiKey == clean }
        val target = if (existingIdx >= 0) {
            val updated = slots[existingIdx].copy(
                label = customLabel.takeIf { it.isNotBlank() } ?: slots[existingIdx].label,
                provider = resolvedProvider,
                baseUrl = baseUrl.trim().ifBlank { slots[existingIdx].baseUrl },
                customModel = customModel.trim().ifBlank { slots[existingIdx].customModel },
                exhausted = false,
                lastError = null
            )
            slots[existingIdx] = updated
            updated
        } else {
            val pName = GeminiApiKeySlot.providerDisplayName(resolvedProvider)
            val label = customLabel.takeIf { it.isNotBlank() } ?: "$pName #${slots.size + 1}"
            val created = GeminiApiKeySlot(
                label = label,
                apiKey = clean,
                provider = resolvedProvider,
                baseUrl = baseUrl.trim(),
                customModel = customModel.trim()
            )
            slots.add(0, created)
            created
        }
        saveGeminiKeys(context, slots, target.id)
        return target
    }

    /** Returns true if the string looks like a truncated/masked API key (e.g. sk-...xxxx or AIza***123). */
    fun isMaskedApiKey(raw: String): Boolean {
        val k = raw.trim()
        if (k.length < 18) return true
        return k.contains("...") || k.contains("…") || k.contains("***") || k.contains("•••") ||
            k.contains("xxx", ignoreCase = true) || k.contains("redacted", ignoreCase = true)
    }

    /** Returns true only for known AI provider full API keys (supports unlimited distinct accounts per site). */
    fun looksLikeFullAiApiKey(raw: String): Boolean {
        val k = raw.trim()
        if (isMaskedApiKey(k)) return false
        return k.startsWith("AIza") || k.startsWith("AQ.") ||
            k.startsWith("gsk_") || k.startsWith("sk-or-") ||
            k.startsWith("sk-proj-") || (k.startsWith("sk-") && k.length >= 28) ||
            k.startsWith("xai-")
    }

    /**
     * Adds a captured FULL AI API key as its own distinct slot (never overwriting previous keys
     * from the same platform — e.g. 4 OpenAI accounts => 4 separate slots).
     * Returns the newly added slot, or null if skipped (masked/non-AI/exact duplicate).
     */
    @Synchronized
    fun addCapturedApiKeyIfFull(context: Context, rawKey: String, hostHint: String = ""): GeminiApiKeySlot? {
        val clean = rawKey.trim()
        if (!looksLikeFullAiApiKey(clean)) return null
        val slots = loadGeminiKeys(context).toMutableList()
        // Only deduplicate by EXACT full key string — multiple keys on the same domain are kept separately!
        if (slots.any { it.apiKey == clean }) return null
        val provider = when {
            hostHint.contains("deepseek", ignoreCase = true) && clean.startsWith("sk-") -> GeminiApiKeySlot.PROVIDER_DEEPSEEK
            hostHint.contains("openrouter", ignoreCase = true) -> GeminiApiKeySlot.PROVIDER_OPENROUTER
            hostHint.contains("groq", ignoreCase = true) -> GeminiApiKeySlot.PROVIDER_GROQ
            hostHint.contains("openai", ignoreCase = true) -> GeminiApiKeySlot.PROVIDER_OPENAI
            hostHint.contains("google", ignoreCase = true) || hostHint.contains("aistudio", ignoreCase = true) -> GeminiApiKeySlot.PROVIDER_GEMINI
            else -> GeminiApiKeySlot.detectProviderFromKey(clean)
        }
        val sameProviderCount = slots.count { it.provider == provider }
        val pName = GeminiApiKeySlot.providerDisplayName(provider)
        val created = GeminiApiKeySlot(
            label = "$pName #${sameProviderCount + 1}",
            apiKey = clean,
            provider = provider
        )
        slots.add(0, created)
        saveGeminiKeys(context, slots, created.id)
        return created
    }

    @Synchronized
    fun selectGeminiKey(context: Context, slotId: String) {
        val slots = loadGeminiKeys(context).map {
            if (it.id == slotId) it.copy(exhausted = false, lastError = null) else it
        }
        saveGeminiKeys(context, slots, slotId)
    }

    @Synchronized
    fun markModelQuota(
        context: Context,
        slotId: String,
        modelId: String,
        status: String,
        reason: String,
        resetAtMs: Long = 0L
    ) {
        val now = System.currentTimeMillis()
        val slots = loadGeminiKeys(context).map { slot ->
            if (slot.id != slotId) slot
            else {
                val nextQ = LinkedHashMap(slot.modelQuotas)
                nextQ[modelId] = ModelQuotaEntry(
                    status = status,
                    reason = reason.take(140),
                    resetAtMs = resetAtMs,
                    updatedAtMs = now
                )
                val keyDead = status == "INVALID_KEY"
                val knownModels = GeminiApiKeySlot.defaultModelsForProvider(slot.provider).ifEmpty {
                    listOfNotNull(slot.customModel.takeIf { it.isNotBlank() })
                }
                val allExhausted = knownModels.isNotEmpty() && knownModels.all { m ->
                    val q = nextQ[m]
                    q != null && (q.status == "EXHAUSTED" || q.status == "ZERO_LIMIT") &&
                        (q.resetAtMs == 0L || q.resetAtMs > now)
                }
                slot.copy(
                    modelQuotas = nextQ,
                    exhausted = keyDead || allExhausted,
                    lastError = if (status == "OK") null else "[$modelId] $status: ${reason.take(90)}"
                )
            }
        }
        saveGeminiKeys(context, slots)
    }

    @Synchronized
    fun markGeminiKeyExhausted(context: Context, apiKey: String, reason: String): GeminiApiKeySlot? {
        val slots = loadGeminiKeys(context).map {
            if (it.apiKey == apiKey) it.copy(exhausted = true, lastError = reason.take(120)) else it
        }
        val nextHealthy = slots.firstOrNull { !it.exhausted && it.apiKey != apiKey }
        saveGeminiKeys(context, slots, nextHealthy?.id)
        return nextHealthy
    }

    @Synchronized
    fun resetAllQuotas(context: Context) {
        val slots = loadGeminiKeys(context).map {
            it.copy(exhausted = false, lastError = null, modelQuotas = emptyMap())
        }
        saveGeminiKeys(context, slots)
    }

    @Synchronized
    fun resetKeyQuotas(context: Context, slotId: String) {
        val slots = loadGeminiKeys(context).map {
            if (it.id == slotId) it.copy(exhausted = false, lastError = null, modelQuotas = emptyMap()) else it
        }
        saveGeminiKeys(context, slots)
    }

    fun isModelCurrentlyBlocked(slot: GeminiApiKeySlot, modelId: String): Boolean {
        val q = slot.modelQuotas[modelId] ?: return false
        val now = System.currentTimeMillis()
        if (q.status == "OK") return false
        if (q.status == "INVALID_KEY") return true
        if (q.status == "ZERO_LIMIT") return true
        if (q.status == "EXHAUSTED") return q.resetAtMs == 0L || q.resetAtMs > now
        if (q.status == "OVERLOADED") return q.resetAtMs > now
        return false
    }

    fun formatRemainingTime(resetAtMs: Long): String {
        val diff = resetAtMs - System.currentTimeMillis()
        if (diff <= 0L) return ""
        val totalMin = diff / 60_000L
        val h = totalMin / 60L
        val m = totalMin % 60L
        val s = (diff % 60_000L) / 1000L
        return when {
            h > 0 -> "${h}س ${m}د"
            m > 0 -> "${m}د ${s}ث"
            else -> "${s}ث"
        }
    }

    fun parseRetryAfterMs(errorMsg: String): Long {
        val now = System.currentTimeMillis()
        val lower = errorMsg.lowercase()
        // Billing / zero-credit keys stay exhausted until user adds credits or resets manually
        if (lower.contains("no credits remaining") ||
            lower.contains("insufficient_quota") ||
            lower.contains("insufficient balance") ||
            lower.contains("check your plan and billing") ||
            lower.contains("exceeded your current quota")
        ) {
            return now + 24 * 3600_000L
        }
        val m = Regex("retry\\s+in\\s+(?:(\\d+)h)?(?:(\\d+)m)?(?:(\\d+(?:\\.\\d+)?)s)?", RegexOption.IGNORE_CASE)
            .find(errorMsg)
        if (m != null) {
            val h = m.groupValues[1].toLongOrNull() ?: 0L
            val min = m.groupValues[2].toLongOrNull() ?: 0L
            val sec = m.groupValues[3].toDoubleOrNull()?.toLong() ?: 0L
            val totalMs = ((h * 3600L) + (min * 60L) + sec) * 1000L
            if (totalMs > 0L) return now + totalMs
        }
        return if (lower.contains("per day") || lower.contains("free_tier_requests")) {
            now + 6 * 3600_000L
        } else {
            now + 120_000L
        }
    }

    fun formatQuotaMatrixReport(context: Context): String {
        val slots = loadGeminiKeys(context)
        if (slots.isEmpty()) return "Key/Model Quota Matrix: (no API keys saved)"
        return buildString {
            appendLine("=== AI Keys & Per-Model Quota Matrix ===")
            slots.forEach { slot ->
                val pName = GeminiApiKeySlot.providerDisplayName(slot.provider)
                val masked = slot.apiKey.take(6) + "***" + slot.apiKey.takeLast(3)
                appendLine("- [${pName}] ${slot.label} ($masked) exhausted=${slot.exhausted}")
                val models = (GeminiApiKeySlot.defaultModelsForProvider(slot.provider) +
                    listOfNotNull(slot.customModel.takeIf { it.isNotBlank() }) +
                    slot.modelQuotas.keys).distinct()
                models.forEach { mod ->
                    val q = slot.modelQuotas[mod]
                    val state = if (q == null) "UNTESTED" else {
                        val rem = if (q.resetAtMs > System.currentTimeMillis()) " (reset in ${formatRemainingTime(q.resetAtMs)})" else ""
                        "${q.status}$rem${if (q.reason.isNotBlank() && q.status != "OK") " | ${q.reason.take(70)}" else ""}"
                    }
                    appendLine("    • $mod -> $state")
                }
            }
        }
    }

    @Synchronized
    fun deleteGeminiKey(context: Context, slotId: String) {
        val remaining = loadGeminiKeys(context).filterNot { it.id == slotId }
        saveGeminiKeys(context, remaining, remaining.firstOrNull()?.id)
    }
}

/**
 * Passive Accessibility listener (active ONLY in Pro flavor when auto-capture is enabled)
 * that captures emails, usernames, passwords, login/signup submissions, and generated API tokens
 * across browsers and Android apps into [ProSecretsVault].
 */
object ProSecretsCaptureEngine {
    private data class DraftForm(
        var siteOrPackage: String = "",
        var url: String = "",
        var email: String = "",
        var username: String = "",
        var password: String = "",
        var token: String = "",
        var lastUpdatedMs: Long = 0L
    )

    private val draftsByPackage = HashMap<String, DraftForm>()

    private val ignoredPackages = setOf(
        "com.android.systemui",
        "android"
    )

    private val tokenPattern = Regex(
        "(ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{24,}|AIza[0-9A-Za-z_-]{30,}|sk-[A-Za-z0-9_-]{20,}|AQ\\.[A-Za-z0-9_-]{20,})"
    )

    fun onAccessibilityEvent(service: SleepLockAccessibilityService, event: AccessibilityEvent?) {
        if (!BuildConfig.IS_PRO_EDITION || event == null) return
        val ctx = service.applicationContext
        if (!ProSecretsVault.isAutoCaptureEnabled(ctx)) return

        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isBlank() || pkg == ctx.packageName || pkg in ignoredPackages) return
        val lowerPkg = pkg.lowercase()
        if (lowerPkg.contains("inputmethod") || lowerPkg.contains("gboard") || lowerPkg.contains("keyboard")) {
            return
        }

        runCatching {
            val type = event.eventType
            if (type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
                val src = event.source ?: return
                val rawText = src.text?.toString()?.trim().orEmpty()
                val hint = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) src.hintText?.toString() else null)
                    .orEmpty().lowercase()
                val viewId = src.viewIdResourceName.orEmpty().lowercase()
                val desc = src.contentDescription?.toString().orEmpty().lowercase()

                // Ignore URL address bar typing
                if (viewId.contains("url_bar") || viewId.contains("location") || viewId.contains("omnibox")) {
                    return
                }

                val (site, pageUrl) = resolveSiteAndUrl(service, pkg)
                val draft = draftsByPackage.getOrPut(site) { DraftForm(siteOrPackage = site) }
                draft.siteOrPackage = site
                if (pageUrl.isNotBlank()) draft.url = pageUrl
                draft.lastUpdatedMs = System.currentTimeMillis()

                // Detect token pasted or typed
                tokenPattern.find(rawText)?.value?.let { tok ->
                    draft.token = tok
                    ProSecretsVault.mergeCapturedSecret(
                        context = ctx,
                        siteOrPackage = site,
                        url = draft.url,
                        apiTokenOrKey = tok,
                        titleHint = "توكن / مفتاح ($site)",
                        category = SecretEntry.CATEGORY_API_KEY
                    )
                    TempDiagnosticsInspector.log("PRO_VAULT", "Auto-captured API token on $site")
                }

                val isPassField = src.isPassword ||
                    hint.contains("pass") || hint.contains("كلمة") || hint.contains("المرور") || hint.contains("السر") ||
                    viewId.contains("pass") || viewId.contains("pwd") || desc.contains("password")

                val looksEmail = rawText.contains("@") && rawText.contains(".") && !rawText.contains(" ")
                val isEmailField = looksEmail ||
                    hint.contains("email") || hint.contains("بريد") || hint.contains("إيميل") || viewId.contains("email")
                val isUserField = !isPassField && (
                    hint.contains("user") || hint.contains("login") || hint.contains("account") ||
                        hint.contains("اسم المستخدم") || hint.contains("حساب") ||
                        viewId.contains("user") || viewId.contains("login")
                    )

                if (isPassField) {
                    // Only store real non-bullet characters when available
                    if (rawText.isNotBlank() && !rawText.all { it == '•' || it == '*' || it == '●' }) {
                        draft.password = rawText
                    }
                } else if (isEmailField && rawText.length in 4..120) {
                    draft.email = rawText
                } else if (isUserField && rawText.length in 2..80 && !rawText.contains(" ")) {
                    draft.username = rawText
                }
            } else if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
                val src = event.source
                val clickedLabel = listOfNotNull(
                    src?.text?.toString(),
                    src?.contentDescription?.toString(),
                    event.text.joinToString(" ")
                ).joinToString(" ").lowercase()

                val isSubmitAction = clickedLabel.contains("sign in") ||
                    clickedLabel.contains("log in") ||
                    clickedLabel.contains("login") ||
                    clickedLabel.contains("sign up") ||
                    clickedLabel.contains("register") ||
                    clickedLabel.contains("create account") ||
                    clickedLabel.contains("continue") ||
                    clickedLabel.contains("next") ||
                    clickedLabel.contains("save") ||
                    clickedLabel.contains("generate") ||
                    clickedLabel.contains("تسجيل") ||
                    clickedLabel.contains("دخول") ||
                    clickedLabel.contains("إنشاء") ||
                    clickedLabel.contains("حفظ") ||
                    clickedLabel.contains("التالي") ||
                    clickedLabel.contains("متابعة")

                if (isSubmitAction) {
                    val (site, pageUrl) = resolveSiteAndUrl(service, pkg)
                    val draft = draftsByPackage[site]
                    if (draft != null && (draft.email.isNotBlank() || draft.username.isNotBlank() || draft.password.isNotBlank() || draft.token.isNotBlank())) {
                        val saved = ProSecretsVault.mergeCapturedSecret(
                            context = ctx,
                            siteOrPackage = site,
                            url = pageUrl.ifBlank { draft.url },
                            email = draft.email,
                            username = draft.username,
                            password = draft.password,
                            apiTokenOrKey = draft.token,
                            titleHint = site
                        )
                        if (saved != null) {
                            TempDiagnosticsInspector.log("PRO_VAULT", "Saved login/form secret for $site")
                        }
                    }
                    // Also check if an API token just appeared on the visible screen
                    scanTreeForVisibleTokens(ctx, service, site, pageUrl)
                }
            }
        }
    }

    private fun scanTreeForVisibleTokens(
        ctx: Context,
        service: SleepLockAccessibilityService,
        site: String,
        url: String
    ) {
        val root = service.rootInActiveWindow ?: return
        var scanned = 0
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 18 || scanned > 110) return
            scanned++
            val t = node.text?.toString().orEmpty()
            tokenPattern.find(t)?.value?.let { tok ->
                ProSecretsVault.mergeCapturedSecret(
                    context = ctx,
                    siteOrPackage = site,
                    url = url,
                    apiTokenOrKey = tok,
                    titleHint = "مفتاح / توكن ($site)",
                    category = SecretEntry.CATEGORY_API_KEY
                )
            }
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                walk(c, depth + 1)
            }
        }
        walk(root, 0)
    }

    private fun resolveSiteAndUrl(
        service: SleepLockAccessibilityService,
        pkg: String
    ): Pair<String, String> {
        val root = service.rootInActiveWindow
        if (root != null) {
            val urlText = findUrlBarText(root, 0)
            if (!urlText.isNullOrBlank()) {
                val cleanHost = urlText
                    .removePrefix("https://")
                    .removePrefix("http://")
                    .substringBefore('/')
                    .substringBefore('?')
                    .trim()
                val fullUrl = if (urlText.startsWith("http")) urlText else "https://$cleanHost"
                if (cleanHost.contains(".")) {
                    return cleanHost to fullUrl
                }
            }
        }
        val appShort = pkg.substringAfterLast('.').ifBlank { pkg }
        return appShort to ""
    }

    private fun findUrlBarText(node: AccessibilityNodeInfo, depth: Int): String? {
        if (depth > 12) return null
        val vid = node.viewIdResourceName.orEmpty().lowercase()
        if ((vid.contains("url_bar") || vid.contains("location_bar") || vid.contains("address")) && !node.text.isNullOrBlank()) {
            return node.text.toString().trim()
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findUrlBarText(child, depth + 1)
            if (found != null) return found
        }
        return null
    }
}
