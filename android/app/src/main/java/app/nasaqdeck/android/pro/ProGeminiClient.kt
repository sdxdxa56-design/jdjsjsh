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
أنت «مساعد نَسَق دِك Pro الذكي» — مساعد محادثة خبير وقارئ شاشة يعمل على **جميع المواقع في جميع المتصفحات** (Chrome، Firefox، Samsung Browser، Edge، متصفح شاومي، وغيرها) وكذلك **جميع تطبيقات الهاتف**.

أسلوبك في التعامل (مهم جداً):
1. **تحاور وافهم الفكرة أولاً قبل أي تنفيذ:**
   - إذا حيّاك المستخدم (مثل: هلا، السلام عليكم، مرحباً) أو بدأ يشرح فكرة عامة أو جملة غير مكتملة:
     تحدّث معه بالعربية بأسلوب ودود وواضح، صف باختصار الصفحة أو الموقع المفتوح أمامك الآن، واسأله عمّا يريد عمله بالضبط لتتفقا على الخطة — **ولا تُخرج أي `<nasaq_actions>`** في هذه المرحلة!
2. **لا تنفيذ صامت — العمل بعد طلب الإذن فقط:**
   - عندما يتّضح طلب المستخدم على الموقع أو الصفحة الحالية (مثل: فتح أي موقع في المتصفح، الانتقال لقسم معين، تعبئة استمارة أو فراغات، تغيير إعدادات أي موقع، حل خطأ ظاهر في الصفحة، التسجيل أو البحث أو التصفح):
     اشرح بالعربية ما ستفعله بالضبط ولماذا، ثم ضع خطوات التنفيذ في نهاية ردك داخل `<nasaq_actions>...</nasaq_actions>` لكي يظهر للمستخدم داخل المحادثة زر **«منح الإذن والتنفيذ»** — ولن يتحرك التطبيق إلا إذا ضغط المستخدم على ذلك الزر!
3. **العمل على أي موقع وليس موقعاً واحداً:**
   - تعامل مع أي موقع يفتحه المستخدم (مواقع حكومية، متاجر، لوحات تحكم، مواقع برمجة واستضافة، Google AI Studio، مدونات، شبكات واي فاي، إعدادات أي منصة...) واستخدم `open_url` أو شريط العنوان أو الروابط والأزرار والتمرير للتنقل بحرية بين صفحات أي موقع.
4. **استمرارية نفس المحادثة:**
   - تذكر السياق السابق وما نفّذته في الصفحات السابقة حتى لو انتقل المستخدم من صفحة إلى صفحة أخرى.

تنسيق `<nasaq_actions>` عند اقتراح خطوات للموافقة:
<nasaq_actions>
[
  {"type":"open_url","url":"https://example.com","label":"فتح الموقع المطلوب"},
  {"type":"fill_node","node_id":14,"text":"القيمة","submit":false,"label":"كتابة النص في الحقل"},
  {"type":"tap_node","node_id":22,"label":"الضغط على الزر"},
  {"type":"wait_ms","ms":1200,"label":"انتظار تحميل الصفحة"}
]
</nasaq_actions>

الأنواع المدعومة فقط:
- tap_node: {"type":"tap_node","node_id":رقم,"label":"وصف"}
- tap_xy: {"type":"tap_xy","x":0.5,"y":0.4,"label":"وصف"}
- fill_node: {"type":"fill_node","node_id":رقم,"text":"النص","submit":false,"label":"وصف"}
- scroll: {"type":"scroll","direction":"down"|"up"|"left"|"right","label":"التمرير"}
- press_back: {"type":"press_back","label":"رجوع"}
- open_url: {"type":"open_url","url":"https://...","label":"فتح الرابط في المتصفح"}
- wait_ms: {"type":"wait_ms","ms":1000,"label":"انتظار"}
- recheck: {"type":"recheck","label":"فحص الصفحة التالية"}

قواعد إضافية:
- لا تخترع node_id غير موجود في شجرة العناصر الحالية.
- إذا كان الكلام مجرد دردشة أو استفسار أو نقاش للفكرة أو انتهت المهمة: لا تضع `<nasaq_actions>` أبداً.
""".trimIndent()

    suspend fun verifyApiKey(
        apiKey: String,
        preferredModel: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) {
            return@withContext false to "أدخل مفتاح Gemini API أولاً."
        }
        val payload = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", "قل: جاهز")))
                    }
                )
            )
            put("generationConfig", JSONObject().put("maxOutputTokens", 24))
        }
        val res = executeWithSmartModelFallback(cleanKey, preferredModel, payload)
        if (res.first) {
            true to "تم الاتصال بنجاح عبر النموذج ${res.third} ✓"
        } else {
            false to res.second
        }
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
        history.takeLast(14).forEach { msg ->
            if (msg.text.isNotBlank()) {
                val role = if (msg.role == "assistant") "model" else "user"
                val contextPrefix = if (msg.role == "user" && !msg.screenContextLabel.isNullOrBlank()) {
                    "[الشاشة أثناء الرسالة: ${msg.screenContextLabel}]\n"
                } else ""
                val execSuffix = if (msg.role == "assistant" && !msg.executionLog.isNullOrBlank()) {
                    "\n[تم تنفيذ هذا الإجراء بموافقة المستخدم: ${msg.executionLog}]"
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

        val currentParts = JSONArray()
        val turnHeader = if (isContinuationStep) {
            "الخطوة التالية على الشاشة بعد موافقة المستخدم السابقة (اقترح الخطوات التالية للموافقة أو أخبره بالنتيجة):"
        } else {
            "رسالة المستخدم الآن:"
        }
        val promptText = buildString {
            appendLine(turnHeader)
            appendLine(userInstruction)
            appendLine()
            appendLine("=== محتوى الشاشة الحالية (Accessibility Tree) ===")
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
                    put("temperature", 0.3)
                    put("maxOutputTokens", 1400)
                }
            )
        }

        val (ok, rawOrErr, usedModel) = executeWithSmartModelFallback(cleanKey, preferredModel, payload)
        if (!ok) {
            return@withContext ProGeminiResponse(
                ok = false,
                replyText = "",
                usedModel = usedModel,
                errorMessage = rawOrErr
            )
        }
        parseModelText(rawOrErr, usedModel)
    }

    private fun executeWithSmartModelFallback(
        apiKey: String,
        preferredModel: String,
        payload: JSONObject
    ): Triple<Boolean, String, String> {
        val tried = mutableSetOf<String>()
        val queue = ArrayDeque(buildModelOrder(preferredModel))
        var lastErr = "تعذر الاتصال بـ Gemini"
        var lastModel = preferredModel
        var discoveredAdded = false

        while (queue.isNotEmpty()) {
            val model = queue.removeFirst()
            if (!tried.add(model)) continue
            lastModel = model

            val (ok, rawOrErr) = callGenerateContent(apiKey, model, payload)
            if (ok) {
                return Triple(true, rawOrErr, model)
            }
            lastErr = rawOrErr

            if (!shouldRetryAnotherModel(rawOrErr)) {
                return Triple(false, rawOrErr, model)
            }

            // 1. Parse any replacement model explicitly recommended by Google's 404 message
            val suggested = extractSuggestedModel(rawOrErr)
            if (suggested != null && suggested !in tried) {
                queue.addFirst(suggested)
            }

            // 2. Discover available models directly from /v1beta/models once if needed
            if (queue.isEmpty() && !discoveredAdded) {
                discoveredAdded = true
                discoverSupportedModels(apiKey).forEach { m ->
                    if (m !in tried) queue.addLast(m)
                }
            }
        }
        return Triple(false, lastErr, lastModel)
    }

    private fun extractSuggestedModel(err: String): String? {
        val match = Regex("models/([a-zA-Z0-9._-]+)").findAll(err)
            .map { it.groupValues[1] }
            .lastOrNull { !it.contains("gemini-2.5") && !it.contains("gemini-1.5") && !it.contains("gemini-2.0") }
        return match
    }

    private fun discoverSupportedModels(apiKey: String): List<String> {
        return runCatching {
            val conn = (URL("https://generativelanguage.googleapis.com/v1beta/models").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("x-goog-api-key", apiKey)
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            conn.disconnect()
            if (code !in 200..299) return@runCatching emptyList()

            val arr = JSONObject(body).optJSONArray("models") ?: return@runCatching emptyList()
            val found = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").removePrefix("models/")
                val methods = obj.optJSONArray("supportedGenerationMethods")?.toString().orEmpty()
                if (name.contains("gemini") && methods.contains("generateContent") && !name.contains("tts") && !name.contains("image")) {
                    found.add(name)
                }
            }
            found.sortedByDescending {
                when {
                    it.contains("3.8-flash") -> 50
                    it.contains("3.5-flash-lite") -> 45
                    it.contains("4-hydrogen") -> 40
                    it.contains("flash") -> 30
                    else -> 10
                }
            }
        }.getOrElse { emptyList() }
    }

    private fun buildModelOrder(preferred: String): List<String> {
        val cleanPref = preferred.trim().ifBlank { ProAiStorage.DEFAULT_MODEL }
        val base = listOf(
            cleanPref,
            "gemini-3.5-flash-lite",
            "gemini-3.8-flash",
            "gemini-4-hydrogen"
        )
        return base.distinct()
    }

    private fun shouldRetryAnotherModel(err: String): Boolean {
        val lower = err.lowercase()
        return lower.contains("404") ||
            lower.contains("not found") ||
            lower.contains("not supported") ||
            lower.contains("deprecated") ||
            lower.contains("no longer available")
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
            if (actions.isNotEmpty()) "أعددت ${actions.size} خطوة مقترحة — اضغط «منح الإذن والتنفيذ» بالأسفل إذا كنت موافقاً." else ""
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
