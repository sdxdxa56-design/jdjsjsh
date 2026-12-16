package app.nasaqdeck.android.pro

import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class ProGeminiResponse(
    val ok: Boolean,
    val replyText: String,
    val actions: List<ProAiAction> = emptyList(),
    val wantsContinueAfter: Boolean = false,
    val usedModel: String = "",
    val errorMessage: String? = null
)

object ProGeminiClient {
    private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"

    private val SYSTEM_PROMPT = """
أنت «مساعد نَسَق دِك Pro الذكي» — وكيل خبير في قراءة شاشة الهاتف والمتصفح والتحكم التلقائي بها عبر إمكانية الوصول (Accessibility).

مهمتك:
1. قراءة محتوى الشاشة الحالية بدقة (من شجرة العناصر المرقمة [#1], [#2], ... ومن لقطة الشاشة المرفقة إن وجدت).
2. مساعدة المستخدم في المتصفح ومواقع البرمجة مثل GitHub، إعدادات المواقع، تعبئة النماذج والفراغات، إنشاء المستودعات، وحل أخطاء الصفحات.
3. التحدث دائماً باللغة العربية الواضحة والمختصرة والعملية، مع فهم أسماء الحقول والأزرار الإنجليزية أو البرمجية في الصفحة.
4. الاستمرار في نفس المحادثة حتى عند انتقال المستخدم من صفحة إلى صفحة أخرى.

قواعد التحكم التلقائي عبر الإجراءات:
- عندما يطلب المستخدم تنفيذ خطوة، تعبئة فراغات، ضغط زر، حل مشكلة على الشاشة، أو التنقل:
  أضف في نهاية ردك كتلة واحدة فقط بصيغة JSON داخل الوسم التالي:
  <nasaq_actions>
  [
    {"type":"fill_node","node_id":14,"text":"my-awesome-repo","submit":false,"label":"كتابة اسم المستودع"},
    {"type":"tap_node","node_id":22,"label":"الضغط على زر Create repository"},
    {"type":"wait_ms","ms":1200,"label":"انتظار تحميل الصفحة التالية"}
  ]
  </nasaq_actions>

أنواع الإجراءات المدعومة فقط:
- tap_node: {"type":"tap_node","node_id":رقم_العنصر,"label":"وصف مختصر"}
- tap_xy: {"type":"tap_xy","x":0.5,"y":0.4,"label":"وصف"} (إحداثيات نسبية من 0.0 إلى 1.0 تستخدم فقط إذا لم يظهر العنصر في القائمة المرقمة)
- fill_node: {"type":"fill_node","node_id":رقم_العنصر,"text":"النص المطلوب كتابته","submit":false,"label":"وصف"}
- scroll: {"type":"scroll","direction":"down"|"up"|"left"|"right","label":"التمرير"}
- press_back: {"type":"press_back","label":"الرجوع"}
- open_url: {"type":"open_url","url":"https://...","label":"فتح الرابط"}
- wait_ms: {"type":"wait_ms","ms":1000,"label":"انتظار"}
- recheck: {"type":"recheck","label":"متابعة فحص الشاشة بعد الانتقال للصفحة التالية"} (أضفه في آخر القائمة إذا كانت المهمة لا تزال تحتاج خطوات إضافية في الصفحة التالية أو بعد التمرير).

ضوابط مهمة:
- لا تخترع node_id غير موجود في عناصر الشاشة الحالية.
- في كلمات المرور أو عمليات الحذف الخطيرة أو الدفع المالي: لا تنفذ حذفاً أو دفعاً تلقائياً بل اسأل المستخدم أولاً بدون وضع action خطير.
- إذا كان المستخدم يسأل فقط عن شرح المشكلة أو قراءة ما في الشاشة، أو انتهت المهمة بنجاح، أجب بالعربية بوضوح ولا تضع وسم <nasaq_actions>.
""".trimIndent()

    suspend fun verifyApiKey(
        apiKey: String,
        preferredModel: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) {
            return@withContext false to "أدخل مفتاح Gemini API أولاً."
        }
        val candidates = buildModelOrder(preferredModel)
        var lastErr = ""
        for (model in candidates) {
            val res = callGenerateContent(
                apiKey = cleanKey,
                model = model,
                payload = JSONObject().apply {
                    put(
                        "contents",
                        JSONArray().put(
                            JSONObject().apply {
                                put("role", "user")
                                put(
                                    "parts",
                                    JSONArray().put(JSONObject().put("text", "قل: جاهز"))
                                )
                            }
                        )
                    )
                    put("generationConfig", JSONObject().put("maxOutputTokens", 24))
                }
            )
            if (res.first) {
                return@withContext true to "تم الاتصال بنجاح عبر النموذج $model ✓"
            }
            lastErr = res.second
            if (!shouldRetryAnotherModel(lastErr)) break
        }
        false to lastErr
    }

    suspend fun sendTurn(
        apiKey: String,
        preferredModel: String,
        history: List<ProAiMessage>,
        userInstruction: String,
        screen: ScreenCaptureResult,
        isContinuationStep: Boolean = false
    ): ProGeminiResponse = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) {
            return@withContext ProGeminiResponse(
                ok = false,
                replyText = "",
                errorMessage = "يرجى إضافة مفتاح Gemini API داخل تبويب «الذكي Pro» أولاً."
            )
        }

        val contents = JSONArray()
        // Include up to 14 prior messages so context stays continuous across pages
        history.takeLast(14).forEach { msg ->
            if (msg.text.isNotBlank()) {
                val role = if (msg.role == "assistant") "model" else "user"
                val contextPrefix = if (msg.role == "user" && !msg.screenContextLabel.isNullOrBlank()) {
                    "[السياق السابق: ${msg.screenContextLabel}]\n"
                } else ""
                val execSuffix = if (msg.role == "assistant" && !msg.executionLog.isNullOrBlank()) {
                    "\n[نتيجة التنفيذ السابقة: ${msg.executionLog}]"
                } else ""
                contents.put(
                    JSONObject().apply {
                        put("role", role)
                        put(
                            "parts",
                            JSONArray().put(
                                JSONObject().put("text", "$contextPrefix${msg.text}$execSuffix")
                            )
                        )
                    }
                )
            }
        }

        // Build current turn parts (prompt + live UI tree + live screenshot)
        val currentParts = JSONArray()
        val turnHeader = if (isContinuationStep) {
            "متابعة تلقائية للخطوة التالية على الشاشة الجديدة الآن:"
        } else {
            "أمر المستخدم الحالي:"
        }
        val promptText = buildString {
            appendLine(turnHeader)
            appendLine(userInstruction)
            appendLine()
            appendLine("=== لقطة عناصر الشاشة الحالية (Accessibility Tree) ===")
            appendLine(screen.formattedTree.take(14_000))
        }
        currentParts.put(JSONObject().put("text", promptText))

        if (!screen.screenshotBase64.isNullOrBlank()) {
            currentParts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject().apply {
                        put("mime_type", "image/jpeg")
                        put("data", screen.screenshotBase64)
                    }
                )
            )
        }

        contents.put(
            JSONObject().apply {
                put("role", "user")
                put("parts", currentParts)
            }
        )

        val payload = JSONObject().apply {
            put(
                "system_instruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT))
                )
            )
            put("contents", contents)
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.25)
                    put("maxOutputTokens", 1400)
                }
            )
        }

        val candidates = buildModelOrder(preferredModel)
        var lastErr = "تعذر الاتصال بـ Gemini"
        for (model in candidates) {
            val (ok, rawOrErr) = callGenerateContent(cleanKey, model, payload)
            if (ok) {
                return@withContext parseModelText(rawOrErr, model)
            }
            lastErr = rawOrErr
            if (!shouldRetryAnotherModel(lastErr)) break
        }

        ProGeminiResponse(
            ok = false,
            replyText = "",
            errorMessage = lastErr
        )
    }

    private fun buildModelOrder(preferred: String): List<String> {
        val base = listOf(
            preferred.trim().ifBlank { ProAiStorage.DEFAULT_MODEL },
            "gemini-2.5-flash",
            "gemini-2.5-pro"
        )
        return base.distinct()
    }

    private fun shouldRetryAnotherModel(err: String): Boolean {
        val lower = err.lowercase()
        return lower.contains("404") ||
            lower.contains("not found") ||
            lower.contains("not supported") ||
            lower.contains("deprecated")
    }

    private fun callGenerateContent(
        apiKey: String,
        model: String,
        payload: JSONObject
    ): Pair<Boolean, String> {
        return runCatching {
            val endpoint = "$BASE_URL/$model:generateContent"
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 20_000
                readTimeout = 45_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("x-goog-api-key", apiKey)
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payload.toString())
                writer.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            conn.disconnect()

            if (code !in 200..299) {
                val errMsg = runCatching {
                    JSONObject(body).optJSONObject("error")?.optString("message")
                }.getOrNull().orEmpty().ifBlank { "HTTP $code" }
                TempDiagnosticsInspector.logWarn("PRO_GEMINI", "API error ($model): HTTP $code - $errMsg")
                return@runCatching false to "($code) $errMsg"
            }

            val root = JSONObject(body)
            val candidates = root.optJSONArray("candidates")
            val first = candidates?.optJSONObject(0)
            val parts = first?.optJSONObject("content")?.optJSONArray("parts")
            val text = buildString {
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        val t = parts.optJSONObject(i)?.optString("text").orEmpty()
                        if (t.isNotBlank()) {
                            if (isNotEmpty()) append('\n')
                            append(t)
                        }
                    }
                }
            }.trim()

            if (text.isBlank()) {
                return@runCatching false to "لم يُرجع النموذج نصاً (ربما تم حظر الرد أو انتهت الحصة)."
            }
            true to text
        }.getOrElse { err ->
            TempDiagnosticsInspector.logError("PRO_GEMINI", "Network call failed ($model)", err)
            false to "تعذر الاتصال: ${err.message ?: "خطأ شبكة"}"
        }
    }

    private fun parseModelText(raw: String, model: String): ProGeminiResponse {
        val regex = Regex("<nasaq_actions>\\s*([\\s\\S]*?)\\s*</nasaq_actions>", RegexOption.IGNORE_CASE)
        val match = regex.find(raw)
        val actions = mutableListOf<ProAiAction>()
        var wantsContinue = false

        if (match != null) {
            val jsonPart = match.groupValues[1]
                .trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            runCatching {
                val arr = JSONArray(jsonPart)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val type = obj.optString("type", "").trim()
                    if (type.isBlank()) continue
                    if (type == "recheck") {
                        wantsContinue = true
                        continue
                    }
                    if (type == "done") continue
                    actions.add(
                        ProAiAction(
                            type = type,
                            nodeId = if (obj.has("node_id")) obj.optInt("node_id") else null,
                            x = if (obj.has("x")) obj.optDouble("x").toFloat() else null,
                            y = if (obj.has("y")) obj.optDouble("y").toFloat() else null,
                            text = if (obj.has("text")) obj.optString("text") else null,
                            submit = obj.optBoolean("submit", false),
                            direction = obj.optString("direction", "").takeIf { it.isNotBlank() },
                            url = obj.optString("url", "").takeIf { it.isNotBlank() },
                            ms = if (obj.has("ms")) obj.optLong("ms") else null,
                            label = obj.optString("label", type)
                        )
                    )
                }
            }.onFailure { err ->
                TempDiagnosticsInspector.logWarn("PRO_GEMINI", "Failed parsing action JSON: ${err.message}")
            }
        }

        val cleanText = raw.replace(regex, "").trim().ifBlank {
            if (actions.isNotEmpty()) "تم تجهيز ${actions.size} إجراء للتنفيذ على الشاشة." else ""
        }

        return ProGeminiResponse(
            ok = true,
            replyText = cleanText,
            actions = actions,
            wantsContinueAfter = wantsContinue,
            usedModel = model
        )
    }
}
