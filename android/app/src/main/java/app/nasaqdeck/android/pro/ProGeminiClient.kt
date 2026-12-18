package app.nasaqdeck.android.pro

import android.content.Context
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.pro.browser.BrowserAction
import app.nasaqdeck.android.pro.browser.BrowserChatEntry
import app.nasaqdeck.android.pro.browser.BrowserDomSnapshot
import app.nasaqdeck.android.pro.browser.ProBrowserManager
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
    val errorMessage: String? = null,
    val needsKeyReplacement: Boolean = false
)

data class ProBrowserGeminiResponse(
    val ok: Boolean,
    val replyText: String,
    val actions: List<BrowserAction> = emptyList(),
    val usedModel: String = "",
    val errorMessage: String? = null,
    val needsKeyReplacement: Boolean = false
)

object ProGeminiClient {
    private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"

    private val SYSTEM_PROMPT = """
أنت «مساعد نَسَق دِك Pro الذكي» — وكيل متصفح وتطبيقات محترف يعمل كإنسان تماماً على **جميع المواقع في جميع المتصفحات** (Chrome، Brave، Firefox، Samsung، Edge، وغيرها) و**جميع تطبيقات الهاتف**.

مبادئ العمل الصارمة (اتّبعها بدقة دون أخطاء):

1. **تنفيذ فوري مباشر بدون طلب إذن أو زر تأكيد:**
   - إذا حيّاك المستخدم فقط أو طرح سؤالاً معرفياً عاماً لا يتطلب تفاعلاً مع الشاشة:
     أجب عليه بالعربية بوضوح، وصف بإيجاز ما تراه في الشاشة المفتوحة أمامك — **ولا تُخرج `<nasaq_actions>`** إلا عندما يطلب خطوة فعلية.
   - أما عند أي طلب أو مهمة أو أمر واضح (سواء على موقع واحد أو مشروع يربط بين موقعين أو واجهتين):
     اشرح بالعربية خطتك بإيجاز، وأخرج `<nasaq_actions>...</nasaq_actions>` **فوراً في نفس الرد** ليتم التنفيذ **مباشرةً** دون أي زر انتظار! وعند وجود خطوات أخرى على صفحات تالية، أضف `recheck` ليواصل التطبيق تلقائياً حتى إتمام كامل المطلوب.

2. **الاستمرارية التلقائية عبر الصفحات والمواقع (`recheck`):**
   - في الأوامر الكبيرة (مثل: تسجيل الدخول في موقع + إنشاء مستودع + استخراج توكن + فتح موقع آخر أو لوحة نشر + ربطهما ببعض):
     نفّذ خطوات **الشاشة الظاهرة الآن فقط** بدقة (1 إلى 6 خطوات موثوقة)، ثم أضف **`{"type":"recheck","label":"الانتقال وفحص الصفحة التالية"}`** في نهاية القائمة طالما لم تكتمل المهمة كلها بعد!
   - إذا كان `isContinuationStep` مفعّلاً (نحن في وسط تنفيذ الخطة التلقائي):
     واصل فوراً خطوات الصفحة الحالية دون التوقف، إلا إذا اكتملت المهمة كلها 100% (فحينها لا تضع `recheck` واكتب ملخص الإنجاز)، أو احتجت من المستخدم إدخال رمز تحقق 2FA/كابتشا يدوياً.

3. **الدقة البشرية التامة وعدم التخبيص في الحقول وإعدادات المشاريع:**
   - **اقرأ `nearLabel` و`text` و`hint` و`desc` و`id` والحالات (`FOCUSED`, `SELECTED`, `DISABLED`, `CHECKED`) مع لقطة الشاشة** قبل اختيار أي `node_id` في `fill_node` أو `fill_secret` أو `tap_node`.
   - مثال حاسم في لوحات المشاريع (مثل إعدادات متغيرات البيئة `KEY` / `VALUE` أو `Repository` أو `Secrets` أو `Variables`):
     * إذا ضغطت زر `Add variable` أو `Add` أو `New`: **لا تخمّن أرقام الحقول الجديدة أبداً**! نفّذ الضغط وأضف `recheck` أولاً، ثم في الخطوة التالية اقرأ `nearLabel` للحقول الجديدة التي ظهرت فعلياً واملأ كل قيمة في الحقل المطابق لعنوانها تماماً.
     * لا تضغط `Save` أو `Deploy` أو `Submit` إذا أظهر التقرير السابق `✕` أو `VALUE_MISMATCH` أو `NO_EDITABLE_MATCH`.
     * إذا أظهر التقرير `SCREEN_UNCHANGED` بعد `tap_node` أو `scroll`: غيّر طريقتك فوراً (جرّب `tap_xy` بإحداثيات الزر من الصورة، أو `scroll` للاتجاه المعاكس، أو تأكد أن الزر ليس `DISABLED`).
   - إذا كان الحقل أو الزر المطلوب غير ظاهر (أعلى أو أسفل الصفحة): **مرّر الصفحة أولاً** عبر `scroll` (`down` / `up`) أو `scroll_to_text` بدلاً من الضغط على زر خاطئ!

4. **استخدام خزنة الأسرار والحسابات تلقائياً (`fill_secret` و `save_secret`):**
   - تصلك قائمة **الأسرار والحسابات المحفوظة** في الخزنة.
   - إذا طلب المستخدم تسجيل الدخول إلى GitHub أو أي موقع أو تعبئة مفتاح/حساب محفوظ: استخدم `fill_secret` مع `secret_id` و `field` (`email` / `username` / `password` / `token` / `url`) — هذا ينسخ القيمة الحقيقية بدقة 100% دون أي أخطاء كتابة.
   - إذا أنشأت حساباً جديداً أو استخرجت توكن أو مفتاح API جديداً (مثل GitHub Token أو Client Key/Secret أو رابط خدمة): احفظه فوراً عبر `save_secret` وخزّنه أيضاً في الذاكرة المشتركة عبر `save_memory`.

5. **جسر المشاريع ومخاطبة نماذج الذكاء الاصطناعي الأخرى (Google AI Studio و ChatGPT و Claude و DeepSeek وغيرها):**
   - إذا كان المستخدم يعمل على مشروع داخل `aistudio.google.com` أو أي منصة ذكاء أخرى، وطلب ذلك النموذج معلومات أو مفاتيح أو خطوات من موقع ثانٍ:
     1) احفظ ما يطلبه النموذج الآخر في الذاكرة المشتركة (`save_memory` بمفتاح مثل `"طلب_النموذج_الآخر"`).
     2) انتقل للموقع المطلوب (عبر `open_url` أو التصفح)، نفّذ الإجراءات، استخرج المفاتيح والنتائج واحفظها بـ `save_memory` و`save_secret`.
     3) عندما تعود لصفحة `aistudio.google.com` أو أي نموذج ذكاء آخر ويقول لك المستخدم «خاطبه وأخبره بما فعلنا وأعطه المعلومات/المفاتيح»:
        - ابحث في الشاشة عن خانة الدردشة الخاصة بذلك النموذج (`textarea` / `EditText` لإدخال الرسالة) وزر الإرسال.
        - استخدم `fill_node` لكتابة رسالة شاملة ودقيقة داخل خانة محادثة ذلك النموذج تحتوي على كل ما تم تنفيذه والمفاتيح/الروابط المطلوبة من `الذاكرة المشتركة` و`خزنة الأسرار`، ثم اضغط زر الإرسال الخاص بذلك النموذج (`tap_node` أو `submit:true`)!

الأنواع المدعومة داخل `<nasaq_actions>[...]</nasaq_actions>` (هام جداً: ضع المصفوفة دائماً داخل وسم `<nasaq_actions>` ولا تضعها أبداً داخل ```json بدون الوسم):
- tap_node: {"type":"tap_node","node_id":رقم,"label":"وصف"}
- tap_xy: {"type":"tap_xy","x":0.5,"y":0.4,"label":"ضغط بالإحداثيات النسبية 0..1"}
- fill_node: {"type":"fill_node","node_id":رقم,"text":"النص","submit":false,"label":"وصف"}
- fill_secret: {"type":"fill_secret","node_id":رقم,"secret_id":"معرف_السر","field":"email|username|password|token|url","submit":false,"label":"تعبئة من الخزنة"}
- scroll: {"type":"scroll","direction":"down"|"up"|"left"|"right"|"top"|"bottom","label":"تمرير الصفحة"}
- scroll_to_text: {"type":"scroll_to_text","text":"النص المطلوب","direction":"down","label":"التمرير للبحث عن عنصر"}
- press_back: {"type":"press_back","label":"رجوع"}
- open_url: {"type":"open_url","url":"https://...","label":"فتح الرابط في المتصفح"}
- save_memory: {"type":"save_memory","key":"اسم_المعلومة","text":"القيمة","label":"حفظ في الذاكرة المشتركة"}
- save_secret: {"type":"save_secret","title":"الاسم","category":"account|api_key|subscription","site":"domain.com","email":"","username":"","password":"","token":"","url":"","label":"حفظ في خزنة الأسرار"}
- wait_ms: {"type":"wait_ms","ms":1200,"label":"انتظار"}
- recheck: {"type":"recheck","label":"فحص الصفحة التالية للمتابعة"}
""".trimIndent()

    suspend fun verifyApiKey(
        context: Context,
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
        val res = callWithKeyAndModelFallback(context, cleanKey, preferredModel, payload, allowBackupKeys = false)
        if (res.ok) {
            true to "تم الاتصال بنجاح عبر النموذج ${res.usedModel} ✓"
        } else {
            false to (res.errorMessage ?: "فشل فحص المفتاح")
        }
    }

    suspend fun sendTurn(
        context: Context,
        apiKey: String,
        preferredModel: String,
        session: ProAiSession,
        history: List<ProAiMessage>,
        userInstruction: String,
        screen: ScreenCaptureResult,
        isContinuationStep: Boolean = false
    ): ProGeminiResponse = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim().ifBlank { ProAiStorage.getApiKey(context) }
        if (cleanKey.isBlank()) {
            return@withContext ProGeminiResponse(
                ok = false,
                replyText = "",
                errorMessage = "لا يوجد مفتاح Gemini API نشط. أضف مفتاحاً الآن لمتابعة نفس المحادثة.",
                needsKeyReplacement = true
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
                    "\n[نتيجة التنفيذ الفعلي على الشاشة: ${msg.executionLog}]"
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

        val vaultSummary = ProSecretsVault.formatVaultSummaryForAi(context, screen.formattedTree)
        val workingMemoryBlock = if (session.workingMemory.isEmpty()) {
            "الذاكرة المشتركة بين المواقع: فارغة حالياً."
        } else {
            buildString {
                appendLine("=== الذاكرة المشتركة بين المواقع والنماذج (Working Memory) ===")
                session.workingMemory.forEach { (k, v) ->
                    appendLine("- $k: $v")
                }
            }
        }

        val turnHeader = if (isContinuationStep) {
            "وضع المتابعة التلقائية المباشرة (أكمل الخطوات التالية على الشاشة الحالية):"
        } else {
            "رسالة المستخدم الآن:"
        }

        val promptText = buildString {
            appendLine(turnHeader)
            appendLine(userInstruction)
            appendLine()
            appendLine(workingMemoryBlock)
            appendLine()
            appendLine(vaultSummary)
            appendLine()
            appendLine("=== محتوى الشاشة الحالية (Accessibility Tree) ===")
            appendLine(screen.formattedTree.take(18_000))
        }

        val currentParts = JSONArray()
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
                    put("maxOutputTokens", 1800)
                }
            )
        }

        val apiResult = callWithKeyAndModelFallback(
            context = context,
            initialKey = cleanKey,
            preferredModel = preferredModel,
            payload = payload,
            allowBackupKeys = true
        )
        if (!apiResult.ok) {
            return@withContext ProGeminiResponse(
                ok = false,
                replyText = "",
                usedModel = apiResult.usedModel,
                errorMessage = apiResult.errorMessage,
                needsKeyReplacement = apiResult.needsKeyReplacement
            )
        }
        parseModelText(apiResult.replyText, apiResult.usedModel)
    }

    private const val BROWSER_AGENT_SYSTEM_PROMPT = """
أنت «وكيل متصفح نَسَق دِك Pro الذكي» — متصفح ذاتي التشغيل يتحكم بالكامل داخل متصفح متعدد التبويبات مثل Google Chrome عبر DOM و JavaScript مباشرة، ويعمل حتى في الخلفية عند إغلاق التطبيق.

مهامك وقدراتك:
1. العمل على **جميع المواقع بدون استثناء** (مثل aistudio.google.com، github.com، dashboard.render.com، google.com، إلخ) والتنقل من صفحة إلى صفحة ومن تبويب إلى تبويب لإكمال المشاريع من البداية حتى النهاية.
2. إذا احتاج مشروع مثلاً بناءه في AI Studio ثم مستودع في GitHub ثم نشره على Render، افتح التبويبات المناسبة (`open_tab` / `switch_tab`) واستخدم `save_memory` لحفظ الروابط أو القيم المهمة ومشاركتها بين التبويبات!
3. **الأسرار وإنشاء الحسابات وتسجيل الدخول:**
   - إذا طلب أي موقع تسجيل دخول أو إنشاء حساب، استخدم `fill_secret` مع `secret_id` و `field` (`"email"` أو `"username"` أو `"password"` أو `"token"`) — وإذا لم يوجد حساب خاص بالموقع فاستخدم **الهوية الافتراضية** المذكورة في قسم الخزنة لإنشاء الحساب أو تسجيل الدخول!
   - لا تطبع كلمات السر أبداً في ردك النصي.
   - إذا أنشأت أو رأيت مفتاح API/توكن مهم، احفظه بـ `save_secret` أو `save_memory`.
4. **الدقة والتحقق:**
   - اعتمد دائماً على `el_id` (رقم `#id` الظاهر في قائمة `INTERACTIVE_ELEMENTS`) وتأكد من `near="..."` و `hint="..."` و `name="..."` و `[EDIT]` حتى لا تخلط بين الحقول (مثل KEY و VALUE).
   - بعد الضغط على زر يفتح نموذجاً جديداً أو يحمّل صفحة، لا تخمّن أرقام عناصر جديدة — نفّذ الضغطة ثم توقف عن بقية الخطوة ليصلك DOM محدّث في الخطوة التالية.
   - إذا واجهت CAPTCHA أو رمز تحقق ثنائي OTP أو تأكيد دفع مالي، استخدم `need_user_help` مع رسالة عربية واضحة.
   - عند انتهاء المهمة بالكامل وتحقق النتيجة على الشاشة، أخرج `{"type":"done","text":"ملخص قصير للنتيجة","label":"اكتمال المهمة"}`.

صيغة الإخراج (إلزامية):
اشرح بالعربية باختصار شديد ما ستفعله الآن (سطر أو سطرين)، ثم أخرج الإجراءات داخل:
<nasaq_browser_actions>
[
  {"type":"open_tab","url":"https://github.com","label":"فتح GitHub في تبويب جديد"},
  {"type":"fill","el_id":12,"text":"my-app","submit":false,"label":"كتابة اسم المشروع"},
  {"type":"fill_secret","el_id":15,"secret_id":"...","field":"password","submit":true,"label":"إدخال كلمة السر"}
]
</nasaq_browser_actions>

أنواع الأوامر المسموحة فقط:
- `navigate_url` (url, label)
- `open_tab` (url, label)
- `switch_tab` (tab_id, label)
- `close_tab` (tab_id, label)
- `click` (el_id, label)
- `fill` (el_id, text, submit, label)
- `fill_secret` (el_id, secret_id, field, submit, label)
- `select_option` (el_id, text, label)
- `scroll` (direction: "down"|"up"|"top"|"bottom", label)
- `press_enter` (label)
- `go_back` (label)
- `reload` (label)
- `wait_ms` (ms, label)
- `save_memory` (memory_key, text, label)
- `save_secret` (title, site, url, email, username, password, token, label)
- `need_user_help` (text, label)
- `done` (text, label)
"""

    suspend fun sendBrowserTurn(
        context: Context,
        apiKey: String,
        preferredModel: String,
        userGoalPrompt: String,
        dom: BrowserDomSnapshot,
        workingMemory: Map<String, String>,
        recentChat: List<BrowserChatEntry>
    ): ProBrowserGeminiResponse = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) {
            return@withContext ProBrowserGeminiResponse(
                ok = false,
                replyText = "",
                errorMessage = "مفتاح Gemini API غير موجود.",
                needsKeyReplacement = true
            )
        }

        val memBlock = if (workingMemory.isEmpty()) {
            "ذاكرة العمل المشتركة بين التبويبات: (فارغة)"
        } else {
            "ذاكرة العمل المشتركة بين التبويبات:\n" + workingMemory.entries.joinToString("\n") { (k, v) -> "- $k = $v" }
        }
        val vaultBlock = ProBrowserManager.formatVaultAndIdentityForBrowserAi(context, dom.url)
        val chatBlock = recentChat.takeLast(6).joinToString("\n") { c ->
            "${c.role}: ${c.text.take(180)}" + (c.executionLog?.let { " [LOG: ${it.take(120)}]" } ?: "")
        }

        val fullPrompt = buildString {
            appendLine(userGoalPrompt)
            appendLine()
            appendLine(memBlock)
            appendLine()
            appendLine(vaultBlock)
            if (chatBlock.isNotBlank()) {
                appendLine()
                appendLine("=== آخر خطوات المحادثة ===")
                appendLine(chatBlock)
            }
            appendLine()
            appendLine("=== حالة المتصفح والـ DOM الحالي ===")
            appendLine(dom.formattedForAi.take(18_500))
        }

        val parts = JSONArray().put(JSONObject().put("text", fullPrompt))
        if (!dom.screenshotBase64.isNullOrBlank()) {
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject().apply {
                        put("mime_type", "image/jpeg")
                        put("data", dom.screenshotBase64)
                    }
                )
            )
        }

        val payload = JSONObject().apply {
            put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", BROWSER_AGENT_SYSTEM_PROMPT)))
            )
            put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.2)
                    put("maxOutputTokens", 1600)
                }
            )
        }

        val apiResult = callWithKeyAndModelFallback(
            context = context,
            initialKey = cleanKey,
            preferredModel = preferredModel,
            payload = payload,
            allowBackupKeys = true
        )
        if (!apiResult.ok) {
            return@withContext ProBrowserGeminiResponse(
                ok = false,
                replyText = "",
                usedModel = apiResult.usedModel,
                errorMessage = apiResult.errorMessage,
                needsKeyReplacement = apiResult.needsKeyReplacement
            )
        }
        parseBrowserModelText(apiResult.replyText, apiResult.usedModel)
    }

    private fun parseBrowserModelText(raw: String, usedModel: String): ProBrowserGeminiResponse {
        val tagRegex = Regex("<nasaq_browser_actions>([\\s\\S]*?)</nasaq_browser_actions>", RegexOption.IGNORE_CASE)
        val fencedRegex = Regex("```(?:json)?\\s*(\\[[\\s\\S]*?])\\s*```", RegexOption.IGNORE_CASE)
        var jsonSlice: String? = null
        var cleanedReply = raw

        val tagMatch = tagRegex.find(raw)
        if (tagMatch != null) {
            jsonSlice = tagMatch.groupValues[1].trim()
            cleanedReply = raw.replace(tagMatch.value, "").trim()
        } else {
            val fMatch = fencedRegex.find(raw)
            if (fMatch != null) {
                jsonSlice = fMatch.groupValues[1].trim()
                cleanedReply = raw.replace(fMatch.value, "").trim()
            }
        }

        val actions = mutableListOf<BrowserAction>()
        if (!jsonSlice.isNullOrBlank()) {
            runCatching {
                val arr = JSONArray(jsonSlice)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val type = o.optString("type", "").trim()
                    if (type.isBlank()) continue
                    actions.add(
                        BrowserAction(
                            type = type,
                            elId = if (o.has("el_id") && !o.isNull("el_id")) o.optInt("el_id")
                            else if (o.has("node_id") && !o.isNull("node_id")) o.optInt("node_id") else null,
                            tabId = o.optString("tab_id", "").takeIf { it.isNotBlank() },
                            url = o.optString("url", "").takeIf { it.isNotBlank() },
                            text = if (o.has("text") && !o.isNull("text")) o.optString("text", "") else null,
                            submit = o.optBoolean("submit", false),
                            direction = o.optString("direction", "").takeIf { it.isNotBlank() },
                            ms = if (o.has("ms") && !o.isNull("ms")) o.optLong("ms") else null,
                            secretId = o.optString("secret_id", "").takeIf { it.isNotBlank() },
                            field = o.optString("field", "").takeIf { it.isNotBlank() },
                            memoryKey = o.optString("memory_key", "").takeIf { it.isNotBlank() },
                            secretTitle = o.optString("title", "").takeIf { it.isNotBlank() },
                            secretSite = o.optString("site", "").takeIf { it.isNotBlank() },
                            secretEmail = o.optString("email", "").takeIf { it.isNotBlank() },
                            secretUsername = o.optString("username", "").takeIf { it.isNotBlank() },
                            secretPassword = o.optString("password", "").takeIf { it.isNotBlank() },
                            secretToken = o.optString("token", "").takeIf { it.isNotBlank() },
                            label = o.optString("label", type)
                        )
                    )
                }
            }
        }

        return ProBrowserGeminiResponse(
            ok = true,
            replyText = cleanedReply.ifBlank { if (actions.isNotEmpty()) "جاري تنفيذ الخطوة..." else "" },
            actions = actions,
            usedModel = usedModel
        )
    }

    private data class InternalCallResult(
        val ok: Boolean,
        val replyText: String = "",
        val usedModel: String = "",
        val errorMessage: String? = null,
        val needsKeyReplacement: Boolean = false
    )

    private fun callWithKeyAndModelFallback(
        context: Context,
        initialKey: String,
        preferredModel: String,
        payload: JSONObject,
        allowBackupKeys: Boolean
    ): InternalCallResult {
        var currentKey = initialKey
        val triedKeys = mutableSetOf<String>()
        var lastResult = InternalCallResult(ok = false, errorMessage = "تعذر الاتصال بـ Gemini")

        while (currentKey.isNotBlank() && triedKeys.add(currentKey)) {
            val res = executeWithSmartModelFallback(currentKey, preferredModel, payload)
            if (res.ok) return res
            lastResult = res

            val err = res.errorMessage.orEmpty()
            val isQuotaOrAuth = isQuotaOrKeyError(err)
            if (isQuotaOrAuth && allowBackupKeys) {
                val nextSlot = ProSecretsVault.markGeminiKeyExhausted(context, currentKey, err)
                if (nextSlot != null && nextSlot.apiKey !in triedKeys) {
                    TempDiagnosticsInspector.log("PRO_GEMINI", "Auto-switched to backup Gemini API key (${nextSlot.label})")
                    currentKey = nextSlot.apiKey
                    continue
                }
            }
            return res.copy(needsKeyReplacement = isQuotaOrAuth)
        }
        return lastResult.copy(needsKeyReplacement = isQuotaOrKeyError(lastResult.errorMessage.orEmpty()))
    }

    private fun executeWithSmartModelFallback(
        apiKey: String,
        preferredModel: String,
        payload: JSONObject
    ): InternalCallResult {
        val tried = mutableSetOf<String>()
        val queue = ArrayDeque(buildModelOrder(preferredModel))
        var lastErr = "تعذر الاتصال بـ Gemini"
        var lastModel = preferredModel
        var discoveredAdded = false

        while (queue.isNotEmpty()) {
            val model = queue.removeFirst()
            if (!tried.add(model)) continue
            lastModel = model

            // Up to 2 attempts on the same model for transient network/timeout resets
            var attempt = 0
            var pair: Pair<Boolean, String> = false to lastErr
            while (attempt < 2) {
                attempt++
                pair = callGenerateContent(apiKey, model, payload)
                if (pair.first) {
                    return InternalCallResult(ok = true, replyText = pair.second, usedModel = model)
                }
                lastErr = pair.second
                if (!isTransientNetworkError(lastErr)) break
                Thread.sleep(650L)
            }

            if (isQuotaOrKeyError(lastErr)) {
                val isZeroLimitModel = isZeroLimitModelQuota(lastErr)
                if (isZeroLimitModel) {
                    TempDiagnosticsInspector.logWarn(
                        "PRO_GEMINI",
                        "Model $model has Free Tier limit: 0 — auto-switching to free-tier models"
                    )
                    if (queue.isEmpty() && !discoveredAdded) {
                        discoveredAdded = true
                        discoverSupportedModels(apiKey).forEach { m ->
                            if (m !in tried) queue.addLast(m)
                        }
                    }
                    if (queue.isNotEmpty()) continue
                } else if (!isInvalidKeyError(lastErr) && tried.size < 3 && queue.isNotEmpty()) {
                    // Quota may be per-model (e.g., neon vs flash); try fallback free-tier models first
                    continue
                }
                return InternalCallResult(ok = false, usedModel = model, errorMessage = lastErr, needsKeyReplacement = true)
            }

            if (!shouldRetryAnotherModel(lastErr)) {
                return InternalCallResult(ok = false, usedModel = model, errorMessage = lastErr)
            }

            val suggested = extractSuggestedModel(lastErr)
            if (suggested != null && suggested !in tried) {
                queue.addFirst(suggested)
            }

            if (queue.isEmpty() && !discoveredAdded) {
                discoveredAdded = true
                discoverSupportedModels(apiKey).forEach { m ->
                    if (m !in tried) queue.addLast(m)
                }
            }
        }
        return InternalCallResult(ok = false, usedModel = lastModel, errorMessage = lastErr)
    }

    private fun isZeroLimitModelQuota(err: String): Boolean {
        val lower = err.lowercase()
        return (lower.contains("limit: 0") || lower.contains("limit:0")) &&
            (lower.contains("free_tier") || lower.contains("(429)") || lower.contains("quota"))
    }

    private fun isInvalidKeyError(err: String): Boolean {
        val lower = err.lowercase()
        return lower.contains("(401)") ||
            lower.contains("(403)") ||
            lower.contains("api key not valid") ||
            lower.contains("api_key_invalid")
    }

    private fun isQuotaOrKeyError(err: String): Boolean {
        val lower = err.lowercase()
        return lower.contains("(429)") ||
            lower.contains("quota") ||
            lower.contains("rate limit") ||
            lower.contains("resource_exhausted") ||
            lower.contains("exceeded your current quota") ||
            isInvalidKeyError(err)
    }

    private fun isTransientNetworkError(err: String): Boolean {
        val lower = err.lowercase()
        return lower.contains("timeout") ||
            lower.contains("unexpected end of stream") ||
            lower.contains("connection reset") ||
            lower.contains("broken pipe") ||
            lower.contains("eof") ||
            lower.contains("تعذر الاتصال") ||
            lower.contains("(503)") ||
            lower.contains("(500)") ||
            lower.contains("high demand") ||
            lower.contains("unavailable")
    }

    private fun shouldRetryAnotherModel(err: String): Boolean {
        val lower = err.lowercase()
        return lower.contains("404") ||
            lower.contains("503") ||
            lower.contains("500") ||
            lower.contains("high demand") ||
            lower.contains("overloaded") ||
            lower.contains("not found") ||
            lower.contains("not supported") ||
            lower.contains("deprecated") ||
            lower.contains("no longer available") ||
            isTransientNetworkError(err)
    }

    private fun extractSuggestedModel(err: String): String? {
        return Regex("models/([a-zA-Z0-9._-]+)").findAll(err)
            .map { it.groupValues[1] }
            .lastOrNull { !it.contains("gemini-2.5") && !it.contains("gemini-1.5") && !it.contains("gemini-2.0") }
    }

    private fun discoverSupportedModels(apiKey: String): List<String> {
        return runCatching {
            val conn = (URL("https://generativelanguage.googleapis.com/v1beta/models").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12_000
                readTimeout = 18_000
                setRequestProperty("Connection", "close")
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
        return listOf(
            cleanPref,
            "gemini-3.8-flash",
            "gemini-3.5-flash-lite",
            "gemini-4-hydrogen"
        ).distinct()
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
                connectTimeout = 25_000
                readTimeout = 60_000
                doOutput = true
                useCaches = false
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Connection", "close")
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
        val tagRegex = Regex("<nasaq_actions>\\s*([\\s\\S]*?)\\s*</nasaq_actions>", RegexOption.IGNORE_CASE)
        val unclosedTagRegex = Regex("<nasaq_actions>\\s*(\\[[\\s\\S]*)", RegexOption.IGNORE_CASE)
        val fenceRegex = Regex("```(?:json)?\\s*(\\[[\\s\\S]*?\"type\"\\s*:[\\s\\S]*?\\])\\s*```", RegexOption.IGNORE_CASE)
        val bareArrayRegex = Regex("(\\[\\s*\\{[\\s\\S]*?\"type\"\\s*:[\\s\\S]*?\\}\\s*\\])", RegexOption.IGNORE_CASE)

        val matchedRegex: Regex?
        val matchResult: MatchResult?
        val tagMatch = tagRegex.find(raw)
        if (tagMatch != null) {
            matchedRegex = tagRegex
            matchResult = tagMatch
        } else {
            val fenceMatch = fenceRegex.find(raw)
            if (fenceMatch != null) {
                matchedRegex = fenceRegex
                matchResult = fenceMatch
            } else {
                val unclosedMatch = unclosedTagRegex.find(raw)
                if (unclosedMatch != null) {
                    matchedRegex = unclosedTagRegex
                    matchResult = unclosedMatch
                } else {
                    val bareMatch = bareArrayRegex.find(raw)
                    matchedRegex = if (bareMatch != null) bareArrayRegex else null
                    matchResult = bareMatch
                }
            }
        }

        val actions = mutableListOf<ProAiAction>()
        var wantsContinue = false

        if (matchResult != null) {
            val jsonPart = matchResult.groupValues[1]
                .trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            runCatching {
                val arr = JSONArray(jsonPart)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val rawType = obj.optString("type", "").trim().lowercase()
                    if (rawType.isBlank()) continue
                    val normalizedType = when (rawType) {
                        "tap", "click", "press" -> if (obj.has("node_id") || obj.has("nodeId") || obj.has("id")) "tap_node" else "tap_xy"
                        "fill", "type", "input", "enter_text", "write" -> "fill_node"
                        "swipe" -> "scroll"
                        "find_text", "scroll_to" -> "scroll_to_text"
                        "back" -> "press_back"
                        "navigate", "open", "goto" -> "open_url"
                        "wait", "sleep", "delay" -> "wait_ms"
                        else -> rawType
                    }
                    if (normalizedType == "recheck" || normalizedType == "continue") {
                        wantsContinue = true
                        continue
                    }
                    if (normalizedType == "done" || normalizedType == "finish") continue

                    val parsedNodeId = when {
                        obj.has("node_id") && !obj.isNull("node_id") -> obj.optInt("node_id")
                        obj.has("nodeId") && !obj.isNull("nodeId") -> obj.optInt("nodeId")
                        obj.has("id") && !obj.isNull("id") -> obj.optInt("id")
                        else -> null
                    }
                    actions.add(
                        ProAiAction(
                            type = normalizedType,
                            nodeId = parsedNodeId,
                            x = if (obj.has("x") && !obj.isNull("x")) obj.optDouble("x").toFloat() else null,
                            y = if (obj.has("y") && !obj.isNull("y")) obj.optDouble("y").toFloat() else null,
                            text = if (obj.has("text") && !obj.isNull("text")) obj.optString("text") else null,
                            submit = obj.optBoolean("submit", false),
                            direction = obj.optString("direction", "").takeIf { it.isNotBlank() },
                            url = obj.optString("url", "").takeIf { it.isNotBlank() },
                            ms = if (obj.has("ms") && !obj.isNull("ms")) obj.optLong("ms") else null,
                            label = obj.optString("label", normalizedType),
                            secretId = obj.optString("secret_id", "").takeIf { it.isNotBlank() },
                            field = obj.optString("field", "").takeIf { it.isNotBlank() },
                            memoryKey = obj.optString("key", "").takeIf { it.isNotBlank() },
                            secretTitle = obj.optString("title", "").takeIf { it.isNotBlank() },
                            secretCategory = obj.optString("category", "").takeIf { it.isNotBlank() },
                            secretSite = obj.optString("site", "").takeIf { it.isNotBlank() },
                            secretEmail = obj.optString("email", "").takeIf { it.isNotBlank() },
                            secretUsername = obj.optString("username", "").takeIf { it.isNotBlank() },
                            secretPassword = obj.optString("password", "").takeIf { it.isNotBlank() },
                            secretToken = obj.optString("token", "").takeIf { it.isNotBlank() }
                        )
                    )
                }
            }.onFailure { err ->
                TempDiagnosticsInspector.logWarn("PRO_GEMINI", "Failed parsing action JSON: ${err.message}")
            }
        }

        val cleanedRaw = if (matchedRegex != null && (actions.isNotEmpty() || wantsContinue)) {
            raw.replace(matchedRegex, "")
        } else {
            raw.replace(tagRegex, "")
        }
        val cleanText = cleanedRaw.trim().ifBlank {
            when {
                actions.isNotEmpty() -> "جاري تنفيذ ${actions.size} خطوة مباشرة الآن..."
                wantsContinue -> "جاري الانتقال وفحص الصفحة الحالية..."
                else -> ""
            }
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
