package app.nasaqdeck.android.pro

import android.content.Context
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class AiAttemptTrace(
    val provider: String,
    val keyLabel: String,
    val model: String,
    val outcome: String, // OK, QUOTA_429, ZERO_LIMIT, OVERLOADED_503, TIMEOUT, INVALID_KEY, ERROR
    val httpCode: Int = 0,
    val latencyMs: Long = 0L,
    val note: String = ""
)

data class MultiProviderCallResult(
    val ok: Boolean,
    val replyText: String = "",
    val usedProvider: String = "",
    val usedKeyLabel: String = "",
    val usedModel: String = "",
    val errorMessage: String? = null,
    val needsKeyReplacement: Boolean = false,
    val quotaNotices: List<String> = emptyList(),
    val attempts: List<AiAttemptTrace> = emptyList(),
    val promptChars: Int = 0,
    val screenshotKb: Int = 0
)

/**
 * Unified, fast, quota-aware AI router supporting:
 * Google Gemini, OpenAI (ChatGPT), DeepSeek, Groq, OpenRouter, and Custom OpenAI-compatible APIs.
 * Tracks exact per-key & per-model quota exhaustion and fails fast on 503/timeout so tasks stay snappy.
 */
object ProAiProviderRouter {
    private const val GEMINI_BASE = "https://generativelanguage.googleapis.com/v1beta/models"
    private const val FAST_CONNECT_TIMEOUT_MS = 5_500
    private const val FAST_READ_TIMEOUT_MS = 9_500
    private const val HEAVY_READ_TIMEOUT_MS = 8_000
    // Track recent latency per model so the fastest healthy model always leads
    private val modelAvgLatencyMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun resolveBaseUrl(slot: GeminiApiKeySlot): String = when (slot.provider.lowercase()) {
        GeminiApiKeySlot.PROVIDER_OPENAI -> "https://api.openai.com/v1"
        GeminiApiKeySlot.PROVIDER_DEEPSEEK -> "https://api.deepseek.com/v1"
        GeminiApiKeySlot.PROVIDER_GROQ -> "https://api.groq.com/openai/v1"
        GeminiApiKeySlot.PROVIDER_OPENROUTER -> "https://openrouter.ai/api/v1"
        GeminiApiKeySlot.PROVIDER_CUSTOM -> slot.baseUrl.trim().trimEnd('/')
        else -> GEMINI_BASE
    }

    fun generate(
        context: Context,
        preferredModel: String,
        systemInstruction: String,
        userPrompt: String,
        screenshotBase64: String? = null,
        geminiHistory: JSONArray? = null,
        temperature: Double = 0.22,
        maxOutputTokens: Int = 1600
    ): MultiProviderCallResult {
        val allSlots = ProSecretsVault.loadGeminiKeys(context)
        if (allSlots.isEmpty()) {
            return MultiProviderCallResult(
                ok = false,
                errorMessage = "لا يوجد أي مفتاح AI محفوظ. أضف مفتاح Gemini أو ChatGPT أو DeepSeek.",
                needsKeyReplacement = true
            )
        }
        val activeSlot = ProSecretsVault.getActiveGeminiKeySlot(context)
        val orderedSlots = buildList {
            if (activeSlot != null) add(activeSlot)
            allSlots.filter { it.id != activeSlot?.id }.forEach { add(it) }
        }

        val promptChars = systemInstruction.length + userPrompt.length
        val shotKb = if (!screenshotBase64.isNullOrBlank()) (screenshotBase64.length * 3) / 4096 else 0
        val attempts = mutableListOf<AiAttemptTrace>()
        val quotaNotices = mutableListOf<String>()
        var lastError = "تعذر الاتصال بجميع المفاتيح والنماذج المتاحة."
        var anyQuotaOrKey = false

        for (slot in orderedSlots) {
            val models = buildOrderedModels(slot, preferredModel)
            val pName = GeminiApiKeySlot.providerDisplayName(slot.provider)

            for (model in models) {
                if (ProSecretsVault.isModelCurrentlyBlocked(slot, model)) {
                    val q = slot.modelQuotas[model]
                    val rem = q?.resetAtMs?.takeIf { it > System.currentTimeMillis() }
                        ?.let { " (متبقي ${ProSecretsVault.formatRemainingTime(it)})" }.orEmpty()
                    val reasonLabel = when (q?.status) {
                        "ZERO_LIMIT" -> "غير متاح بالمجاني (limit:0)"
                        "INVALID_KEY" -> "مفتاح غير صالح"
                        "OVERLOADED" -> "مزدحم مؤقتاً (503)"
                        else -> "انتهت حصته$rem"
                    }
                    attempts.add(AiAttemptTrace(slot.provider, slot.label, model, "SKIPPED_${q?.status ?: "BLOCKED"}", note = reasonLabel))
                    quotaNotices.add("تم تخطي $pName / $model على «${slot.label}»: $reasonLabel")
                    continue
                }

                val t0 = System.currentTimeMillis()
                var rawRes = if (slot.provider.lowercase() == GeminiApiKeySlot.PROVIDER_GEMINI) {
                    callGeminiSingle(slot.apiKey, model, systemInstruction, userPrompt, screenshotBase64, geminiHistory, temperature, maxOutputTokens)
                } else {
                    callOpenAiCompatSingle(slot, model, systemInstruction, userPrompt, screenshotBase64, temperature, maxOutputTokens)
                }
                // Automatic text-only retry if model rejects image input (e.g. deepseek-chat on OpenRouter HTTP 404)
                val lowerFirst = rawRes.error.lowercase()
                if (!rawRes.ok && !screenshotBase64.isNullOrBlank() &&
                    slot.provider.lowercase() != GeminiApiKeySlot.PROVIDER_GEMINI &&
                    (lowerFirst.contains("image input") || lowerFirst.contains("does not support image") ||
                        lowerFirst.contains("vision") || lowerFirst.contains("multimodal") ||
                        lowerFirst.contains("no endpoints found that support image"))
                ) {
                    attempts.add(AiAttemptTrace(slot.provider, slot.label, model, "RETRY_TEXT_ONLY", rawRes.code, System.currentTimeMillis() - t0, "No image support"))
                    rawRes = callOpenAiCompatSingle(slot, model, systemInstruction, userPrompt, null, temperature, maxOutputTokens)
                }
                val elapsed = System.currentTimeMillis() - t0

                if (rawRes.ok) {
                    val prevAvg = modelAvgLatencyMs[model]
                    modelAvgLatencyMs[model] = if (prevAvg == null) elapsed else ((prevAvg * 2) + elapsed) / 3
                    ProSecretsVault.markModelQuota(context, slot.id, model, "OK", "")
                    attempts.add(AiAttemptTrace(slot.provider, slot.label, model, "OK", 200, elapsed))
                    if (slot.id != activeSlot?.id) {
                        ProSecretsVault.selectGeminiKey(context, slot.id)
                    }
                    return MultiProviderCallResult(
                        ok = true,
                        replyText = rawRes.text,
                        usedProvider = slot.provider,
                        usedKeyLabel = slot.label,
                        usedModel = model,
                        quotaNotices = quotaNotices,
                        attempts = attempts,
                        promptChars = promptChars,
                        screenshotKb = shotKb
                    )
                }

                val err = rawRes.error
                val lower = err.lowercase()
                lastError = "[$pName · ${slot.label} · $model] $err"

                when {
                    isInvalidKey(rawRes.code, lower) -> {
                        anyQuotaOrKey = true
                        ProSecretsVault.markModelQuota(context, slot.id, model, "INVALID_KEY", err)
                        attempts.add(AiAttemptTrace(slot.provider, slot.label, model, "INVALID_KEY", rawRes.code, elapsed, err.take(90)))
                        quotaNotices.add("⚠ مفتاح «${slot.label}» ($pName) غير صالح أو مرفوض (${rawRes.code})")
                        break // Move immediately to next key!
                    }
                    isZeroLimit(lower) -> {
                        anyQuotaOrKey = true
                        ProSecretsVault.markModelQuota(context, slot.id, model, "ZERO_LIMIT", err)
                        attempts.add(AiAttemptTrace(slot.provider, slot.label, model, "ZERO_LIMIT", rawRes.code, elapsed, err.take(90)))
                        quotaNotices.add("⚪ نموذج $model غير متاح على الخطة المجانية لمفتاح «${slot.label}» (limit: 0)")
                    }
                    isQuotaExhausted(rawRes.code, lower) -> {
                        anyQuotaOrKey = true
                        val resetAt = ProSecretsVault.parseRetryAfterMs(err)
                        val rem = ProSecretsVault.formatRemainingTime(resetAt)
                        ProSecretsVault.markModelQuota(context, slot.id, model, "EXHAUSTED", err, resetAt)
                        attempts.add(AiAttemptTrace(slot.provider, slot.label, model, "QUOTA_429", rawRes.code, elapsed, err.take(90)))
                        quotaNotices.add("🟠 انتهت حصة نموذج ($model) على مفتاح «${slot.label}»" + if (rem.isNotBlank()) " (يعود بعد $rem)" else "")
                    }
                    rawRes.code == 503 || lower.contains("high demand") || lower.contains("overloaded") -> {
                        val pen = elapsed.coerceAtLeast(9_000L)
                        modelAvgLatencyMs[model] = maxOf(modelAvgLatencyMs[model] ?: 0L, pen)
                        val coolMs = System.currentTimeMillis() + 90_000L // 90s cooldown instead of locking out session
                        ProSecretsVault.markModelQuota(context, slot.id, model, "OVERLOADED", "503 High Demand", coolMs)
                        attempts.add(AiAttemptTrace(slot.provider, slot.label, model, "OVERLOADED_503", 503, elapsed, "Cooldown 90s"))
                        quotaNotices.add("⏳ نموذج $model مزدحم مؤقتاً (503) — تم تخطيه 90 ثانية والتبديل لنموذج أسرع")
                    }
                    lower.contains("timeout") || lower.contains("sockettimeout") -> {
                        val pen = elapsed.coerceAtLeast(10_000L)
                        modelAvgLatencyMs[model] = maxOf(modelAvgLatencyMs[model] ?: 0L, pen)
                        val coolMs = System.currentTimeMillis() + 45_000L // 45s cooldown so transient Wi-Fi spikes don't kill all keys
                        ProSecretsVault.markModelQuota(context, slot.id, model, "OVERLOADED", "Timeout", coolMs)
                        attempts.add(AiAttemptTrace(slot.provider, slot.label, model, "TIMEOUT", 0, elapsed, err.take(80)))
                        quotaNotices.add("⏱ انتهت مهلة نموذج $model (${elapsed}ms) — تم تخطيه 45 ثانية والتبديل لنموذج أسرع")
                    }
                    lower.contains("unable to resolve host") || lower.contains("unknownhost") || lower.contains("no address associated") || lower.contains("failed to connect") -> {
                        attempts.add(AiAttemptTrace(slot.provider, slot.label, model, "OFFLINE_DNS", 0, elapsed, err.take(80)))
                        return MultiProviderCallResult(
                            ok = false,
                            errorMessage = "لا يوجد اتصال بالإنترنت أو تعذر الوصول لخادم الذكاء الاصطناعي (تحقق من Wi-Fi/البيانات أو DNS ثم أعد المحاولة).",
                            needsKeyReplacement = false,
                            quotaNotices = quotaNotices,
                            attempts = attempts,
                            promptChars = promptChars,
                            screenshotKb = shotKb
                        )
                    }
                    rawRes.code == 404 || lower.contains("not found") || lower.contains("no longer available") || lower.contains("deprecated") -> {
                        ProSecretsVault.markModelQuota(context, slot.id, model, "ZERO_LIMIT", "Model unavailable (404)")
                        attempts.add(AiAttemptTrace(slot.provider, slot.label, model, "NOT_FOUND_404", 404, elapsed, err.take(80)))
                        quotaNotices.add("⚪ نموذج $model غير متوفر حالياً (404)")
                    }
                    else -> {
                        attempts.add(AiAttemptTrace(slot.provider, slot.label, model, "ERROR", rawRes.code, elapsed, err.take(90)))
                    }
                }
            }
        }

        // Final resilience retry: if every slot/model was only transiently OVERLOADED/TIMEOUT, try active fastest Gemini lite model once fresh
        val hadOnlyTransient = attempts.isNotEmpty() && attempts.all {
            it.outcome == "SKIPPED_OVERLOADED" || it.outcome == "OVERLOADED_503" || it.outcome == "TIMEOUT"
        }
        if (hadOnlyTransient) {
            val fallbackSlot = orderedSlots.firstOrNull { it.provider.lowercase() == GeminiApiKeySlot.PROVIDER_GEMINI }
                ?: orderedSlots.firstOrNull()
            if (fallbackSlot != null) {
                val retryModel = if (fallbackSlot.provider.lowercase() == GeminiApiKeySlot.PROVIDER_GEMINI) {
                    "gemini-2.5-flash-lite"
                } else {
                    GeminiApiKeySlot.defaultModelsForProvider(fallbackSlot.provider).firstOrNull().orEmpty().ifBlank { preferredModel }
                }
                val tRetry = System.currentTimeMillis()
                val retryRes = if (fallbackSlot.provider.lowercase() == GeminiApiKeySlot.PROVIDER_GEMINI) {
                    callGeminiSingle(fallbackSlot.apiKey, retryModel, systemInstruction, userPrompt, screenshotBase64, geminiHistory, temperature, maxOutputTokens)
                } else {
                    callOpenAiCompatSingle(fallbackSlot, retryModel, systemInstruction, userPrompt, screenshotBase64, temperature, maxOutputTokens)
                }
                val rMs = System.currentTimeMillis() - tRetry
                if (retryRes.ok) {
                    ProSecretsVault.markModelQuota(context, fallbackSlot.id, retryModel, "OK", "")
                    attempts.add(AiAttemptTrace(fallbackSlot.provider, fallbackSlot.label, retryModel, "OK_RETRY", 200, rMs))
                    return MultiProviderCallResult(
                        ok = true,
                        replyText = retryRes.text,
                        usedProvider = fallbackSlot.provider,
                        usedKeyLabel = fallbackSlot.label,
                        usedModel = retryModel,
                        quotaNotices = quotaNotices,
                        attempts = attempts,
                        promptChars = promptChars,
                        screenshotKb = shotKb
                    )
                }
                attempts.add(AiAttemptTrace(fallbackSlot.provider, fallbackSlot.label, retryModel, "RETRY_FAIL", retryRes.code, rMs, retryRes.error.take(80)))
            }
        }

        val summaryErr = buildString {
            if (quotaNotices.isNotEmpty()) {
                appendLine(quotaNotices.distinct().take(6).joinToString("\n"))
                appendLine()
            }
            append("آخر خطأ: $lastError")
        }

        return MultiProviderCallResult(
            ok = false,
            errorMessage = summaryErr,
            needsKeyReplacement = anyQuotaOrKey,
            quotaNotices = quotaNotices,
            attempts = attempts,
            promptChars = promptChars,
            screenshotKb = shotKb
        )
    }

    suspend fun probeAllKeysAndModels(context: Context): String = withContext(Dispatchers.IO) {
        val slots = ProSecretsVault.loadGeminiKeys(context)
        if (slots.isEmpty()) return@withContext "لا توجد مفاتيح محفوظة للفحص."
        val lines = mutableListOf<String>()
        for (slot in slots) {
            val pName = GeminiApiKeySlot.providerDisplayName(slot.provider)
            val models = buildOrderedModels(slot, "").take(4)
            lines.add("• [$pName] ${slot.label}:")
            for (model in models) {
                val t0 = System.currentTimeMillis()
                val res = if (slot.provider.lowercase() == GeminiApiKeySlot.PROVIDER_GEMINI) {
                    callGeminiSingle(slot.apiKey, model, "", "رد بكلمة: OK", null, null, 0.0, 8)
                } else {
                    callOpenAiCompatSingle(slot, model, "", "Reply OK", null, 0.0, 8)
                }
                val ms = System.currentTimeMillis() - t0
                if (res.ok) {
                    ProSecretsVault.markModelQuota(context, slot.id, model, "OK", "")
                    lines.add("   🟢 $model — شغال (${ms}ms)")
                } else {
                    val lower = res.error.lowercase()
                    when {
                        isInvalidKey(res.code, lower) -> {
                            ProSecretsVault.markModelQuota(context, slot.id, model, "INVALID_KEY", res.error)
                            lines.add("   🔴 $model — المفتاح غير صالح (${res.code})")
                            break
                        }
                        isZeroLimit(lower) -> {
                            ProSecretsVault.markModelQuota(context, slot.id, model, "ZERO_LIMIT", res.error)
                            lines.add("   ⚪ $model — غير متاح بالمجاني (limit: 0)")
                        }
                        isQuotaExhausted(res.code, lower) -> {
                            val reset = ProSecretsVault.parseRetryAfterMs(res.error)
                            val rem = ProSecretsVault.formatRemainingTime(reset)
                            ProSecretsVault.markModelQuota(context, slot.id, model, "EXHAUSTED", res.error, reset)
                            lines.add("   🟠 $model — انتهت الحصة ($rem)")
                        }
                        res.code == 503 -> {
                            lines.add("   ⏳ $model — مزدحم الآن (503)")
                        }
                        else -> {
                            lines.add("   ⚠ $model — خطأ (${res.code}): ${res.error.take(60)}")
                        }
                    }
                }
            }
        }
        lines.joinToString("\n")
    }

    private fun buildOrderedModels(slot: GeminiApiKeySlot, preferredModel: String): List<String> {
        val defaults = GeminiApiKeySlot.defaultModelsForProvider(slot.provider)
        val raw = buildList {
            if (slot.customModel.isNotBlank()) add(slot.customModel.trim())
            // Keep fast flash-lite ahead when preferred model is known slow/overloaded
            if (slot.provider == GeminiApiKeySlot.PROVIDER_GEMINI && preferredModel.startsWith("gemini-")) {
                val prefQuota = slot.modelQuotas[preferredModel]
                if (prefQuota?.status == "OVERLOADED" || prefQuota?.status == "ZERO_LIMIT") {
                    defaults.firstOrNull()?.let { add(it) }
                }
                add(preferredModel.trim())
            } else if (preferredModel.isNotBlank() && preferredModel in defaults) {
                add(preferredModel.trim())
            }
            addAll(defaults)
        }.distinct()
        return raw.sortedBy { m ->
            val q = slot.modelQuotas[m]
            val penalty = when (q?.status) {
                "OK" -> 0L
                "OVERLOADED" -> 100_000L
                "EXHAUSTED" -> 200_000L
                "ZERO_LIMIT", "INVALID_KEY" -> 300_000L
                else -> 10_000L
            }
            penalty + (modelAvgLatencyMs[m] ?: 4_000L)
        }
    }

    private data class SingleHttpRes(val ok: Boolean, val text: String = "", val code: Int = 0, val error: String = "")

    private fun callGeminiSingle(
        apiKey: String,
        model: String,
        systemInstruction: String,
        userPrompt: String,
        screenshotBase64: String?,
        history: JSONArray?,
        temperature: Double,
        maxOutputTokens: Int
    ): SingleHttpRes {
        return runCatching {
            val contents = JSONArray()
            if (history != null) {
                for (i in 0 until history.length()) contents.put(history.get(i))
            }
            val parts = JSONArray().put(JSONObject().put("text", userPrompt))
            if (!screenshotBase64.isNullOrBlank()) {
                parts.put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject().put("mime_type", "image/jpeg").put("data", screenshotBase64)
                    )
                )
            }
            contents.put(JSONObject().put("role", "user").put("parts", parts))

            val payload = JSONObject().apply {
                if (systemInstruction.isNotBlank()) {
                    put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction))))
                }
                put("contents", contents)
                put("generationConfig", JSONObject().put("temperature", temperature).put("maxOutputTokens", maxOutputTokens))
            }

            val isHeavyModel = model.contains("hydrogen", true) || model.contains("neon", true) || model.contains("pro", true)
            val conn = (URL("$GEMINI_BASE/$model:generateContent").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = FAST_CONNECT_TIMEOUT_MS
                readTimeout = if (isHeavyModel) HEAVY_READ_TIMEOUT_MS else FAST_READ_TIMEOUT_MS
                doOutput = true
                useCaches = false
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Connection", "close")
                setRequestProperty("x-goog-api-key", apiKey)
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                it.write(payload.toString())
                it.flush()
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            conn.disconnect()

            if (code !in 200..299) {
                val msg = runCatching { JSONObject(body).optJSONObject("error")?.optString("message") }.getOrNull()
                    .orEmpty().ifBlank { "HTTP $code" }
                TempDiagnosticsInspector.logWarn("PRO_AI", "Gemini ($model) HTTP $code: ${msg.take(180)}")
                return@runCatching SingleHttpRes(false, code = code, error = "($code) $msg")
            }

            val partsOut = JSONObject(body).optJSONArray("candidates")?.optJSONObject(0)
                ?.optJSONObject("content")?.optJSONArray("parts")
            val text = buildString {
                if (partsOut != null) {
                    for (i in 0 until partsOut.length()) {
                        val t = partsOut.optJSONObject(i)?.optString("text").orEmpty()
                        if (t.isNotBlank()) {
                            if (isNotEmpty()) append('\n')
                            append(t)
                        }
                    }
                }
            }.trim()
            if (text.isBlank()) SingleHttpRes(false, code = code, error = "Empty response from Gemini")
            else SingleHttpRes(true, text = text, code = code)
        }.getOrElse { err ->
            TempDiagnosticsInspector.logError("PRO_AI", "Gemini network fail ($model)", err)
            SingleHttpRes(false, error = err.message ?: "timeout")
        }
    }

    private fun callOpenAiCompatSingle(
        slot: GeminiApiKeySlot,
        model: String,
        systemInstruction: String,
        userPrompt: String,
        screenshotBase64: String?,
        temperature: Double,
        maxOutputTokens: Int
    ): SingleHttpRes {
        return runCatching {
            val base = resolveBaseUrl(slot)
            if (base.isBlank()) return@runCatching SingleHttpRes(false, error = "Base URL missing for custom provider")

            val messages = JSONArray()
            if (systemInstruction.isNotBlank()) {
                messages.put(JSONObject().put("role", "system").put("content", systemInstruction))
            }
            val supportsVision = !screenshotBase64.isNullOrBlank() && slot.provider != GeminiApiKeySlot.PROVIDER_DEEPSEEK &&
                slot.provider != GeminiApiKeySlot.PROVIDER_GROQ
            if (supportsVision) {
                val contentArr = JSONArray()
                    .put(JSONObject().put("type", "text").put("text", userPrompt))
                    .put(
                        JSONObject().put("type", "image_url").put(
                            "image_url",
                            JSONObject().put("url", "data:image/jpeg;base64,$screenshotBase64")
                        )
                    )
                messages.put(JSONObject().put("role", "user").put("content", contentArr))
            } else {
                messages.put(JSONObject().put("role", "user").put("content", userPrompt))
            }

            val payload = JSONObject().apply {
                put("model", model)
                put("messages", messages)
                put("temperature", temperature)
                put("max_tokens", maxOutputTokens)
            }

            val conn = (URL("$base/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = FAST_CONNECT_TIMEOUT_MS
                readTimeout = FAST_READ_TIMEOUT_MS
                doOutput = true
                useCaches = false
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Connection", "close")
                setRequestProperty("Authorization", "Bearer ${slot.apiKey}")
                if (slot.provider == GeminiApiKeySlot.PROVIDER_OPENROUTER) {
                    setRequestProperty("HTTP-Referer", "https://nasaqdeck.app")
                    setRequestProperty("X-Title", "NasaqDeck Pro")
                }
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                it.write(payload.toString())
                it.flush()
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            conn.disconnect()

            if (code !in 200..299) {
                val msg = runCatching { JSONObject(body).optJSONObject("error")?.optString("message") }.getOrNull()
                    .orEmpty().ifBlank { body.take(180).ifBlank { "HTTP $code" } }
                TempDiagnosticsInspector.logWarn("PRO_AI", "${slot.provider} ($model) HTTP $code: ${msg.take(160)}")
                return@runCatching SingleHttpRes(false, code = code, error = "($code) $msg")
            }

            val text = JSONObject(body).optJSONArray("choices")?.optJSONObject(0)
                ?.optJSONObject("message")?.optString("content").orEmpty().trim()
            if (text.isBlank()) SingleHttpRes(false, code = code, error = "Empty response from ${slot.provider}")
            else SingleHttpRes(true, text = text, code = code)
        }.getOrElse { err ->
            TempDiagnosticsInspector.logError("PRO_AI", "${slot.provider} network fail ($model)", err)
            SingleHttpRes(false, error = err.message ?: "timeout")
        }
    }

    private fun isZeroLimit(lower: String): Boolean =
        (lower.contains("limit: 0") || lower.contains("limit:0")) &&
            (lower.contains("free_tier") || lower.contains("(429)") || lower.contains("quota"))

    private fun isInvalidKey(code: Int, lower: String): Boolean =
        code == 401 || code == 403 ||
            lower.contains("api key not valid") ||
            lower.contains("api_key_invalid") ||
            lower.contains("incorrect api key") ||
            lower.contains("invalid_api_key") ||
            lower.contains("authentication fails")

    private fun isQuotaExhausted(code: Int, lower: String): Boolean =
        code == 429 || code == 402 ||
            lower.contains("insufficient_quota") ||
            lower.contains("insufficient balance") ||
            lower.contains("quota") ||
            lower.contains("rate limit") ||
            lower.contains("resource_exhausted") ||
            lower.contains("exceeded your current quota")
}
