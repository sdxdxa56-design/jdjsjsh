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

data class ProGeminiResponse(
    val ok: Boolean,
    val replyText: String,
    val actions: List<ProAiAction> = emptyList(),
    val wantsContinueAfter: Boolean = false,
    val usedModel: String = "",
    val usedProvider: String = "",
    val usedKeyLabel: String = "",
    val errorMessage: String? = null,
    val needsKeyReplacement: Boolean = false,
    val quotaNotices: List<String> = emptyList(),
    val attempts: List<AiAttemptTrace> = emptyList(),
    val promptChars: Int = 0,
    val screenshotKb: Int = 0
)

data class ProBrowserGeminiResponse(
    val ok: Boolean,
    val replyText: String,
    val actions: List<BrowserAction> = emptyList(),
    val usedModel: String = "",
    val usedProvider: String = "",
    val usedKeyLabel: String = "",
    val errorMessage: String? = null,
    val needsKeyReplacement: Boolean = false,
    val quotaNotices: List<String> = emptyList(),
    val attempts: List<AiAttemptTrace> = emptyList(),
    val promptChars: Int = 0,
    val screenshotKb: Int = 0
)

object ProGeminiClient {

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
        if (cleanKey.isNotBlank()) {
            ProSecretsVault.addOrActivateGeminiKey(context, cleanKey)
        }
        val activeSlot = ProSecretsVault.getActiveGeminiKeySlot(context)
            ?: return@withContext false to "أدخل مفتاح API أولاً (Gemini / ChatGPT / DeepSeek / Groq / OpenRouter)."
        val res = ProAiProviderRouter.generate(
            context = context,
            preferredModel = preferredModel,
            systemInstruction = "",
            userPrompt = "قل: جاهز",
            screenshotBase64 = null,
            temperature = 0.0,
            maxOutputTokens = 24
        )
        if (res.ok) {
            val pName = GeminiApiKeySlot.providerDisplayName(res.usedProvider.ifBlank { activeSlot.provider })
            val notes = if (res.quotaNotices.isNotEmpty()) "\n" + res.quotaNotices.distinct().take(4).joinToString("\n") else ""
            true to "تم الاتصال بنجاح عبر $pName · ${res.usedModel} (${res.usedKeyLabel}) ✓$notes"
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
        if (cleanKey.isBlank() && ProSecretsVault.loadGeminiKeys(context).isEmpty()) {
            return@withContext ProGeminiResponse(
                ok = false,
                replyText = "",
                errorMessage = "لا يوجد مفتاح AI نشط. أضف مفتاح Gemini أو ChatGPT أو DeepSeek لمتابعة نفس المحادثة.",
                needsKeyReplacement = true
            )
        }

        val geminiHistory = JSONArray()
        val textHistoryForOpenAi = StringBuilder()
        history.takeLast(12).forEach { msg ->
            if (msg.text.isNotBlank()) {
                val role = if (msg.role == "assistant") "model" else "user"
                val contextPrefix = if (msg.role == "user" && !msg.screenContextLabel.isNullOrBlank()) {
                    "[الشاشة أثناء الرسالة: ${msg.screenContextLabel}]\n"
                } else ""
                val execSuffix = if (msg.role == "assistant" && !msg.executionLog.isNullOrBlank()) {
                    "\n[نتيجة التنفيذ الفعلي على الشاشة: ${msg.executionLog}]"
                } else ""
                val combined = "$contextPrefix${msg.text}$execSuffix"
                geminiHistory.put(
                    JSONObject().apply {
                        put("role", role)
                        put("parts", JSONArray().put(JSONObject().put("text", combined)))
                    }
                )
                textHistoryForOpenAi.appendLine("${if (msg.role == "assistant") "المساعد" else "المستخدم"}: ${combined.take(260)}")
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
            if (textHistoryForOpenAi.isNotBlank() && ProSecretsVault.getActiveGeminiKeySlot(context)?.provider != GeminiApiKeySlot.PROVIDER_GEMINI) {
                appendLine()
                appendLine("=== ملخص المحادثة السابقة ===")
                appendLine(textHistoryForOpenAi.toString().take(2400))
            }
            appendLine()
            appendLine("=== محتوى الشاشة الحالية (Accessibility Tree) ===")
            appendLine(screen.formattedTree.take(14_500))
        }

        val apiResult = ProAiProviderRouter.generate(
            context = context,
            preferredModel = preferredModel,
            systemInstruction = SYSTEM_PROMPT,
            userPrompt = promptText,
            screenshotBase64 = screen.screenshotBase64,
            geminiHistory = geminiHistory,
            temperature = 0.25,
            maxOutputTokens = 1600
        )

        if (!apiResult.ok) {
            return@withContext ProGeminiResponse(
                ok = false,
                replyText = "",
                usedModel = apiResult.usedModel,
                usedProvider = apiResult.usedProvider,
                usedKeyLabel = apiResult.usedKeyLabel,
                errorMessage = apiResult.errorMessage,
                needsKeyReplacement = apiResult.needsKeyReplacement,
                quotaNotices = apiResult.quotaNotices,
                attempts = apiResult.attempts,
                promptChars = apiResult.promptChars,
                screenshotKb = apiResult.screenshotKb
            )
        }
        parseModelText(apiResult.replyText, apiResult.usedModel).copy(
            usedProvider = apiResult.usedProvider,
            usedKeyLabel = apiResult.usedKeyLabel,
            quotaNotices = apiResult.quotaNotices,
            attempts = apiResult.attempts,
            promptChars = apiResult.promptChars,
            screenshotKb = apiResult.screenshotKb
        )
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
   - **التخطيط الدفعي الذكي (إلزامي للسرعة البشرية):** عندما تكون عدة خطوات متتابعة ظاهرة في نفس الشاشة (مثل: كتابة `fill` + الضغط على `Run` أو `Save`، أو ملء حقلي دخول + `Sign in`، أو `save_memory` + `open_tab`) **اجمع 2 إلى 5 أوامر معاً في رد واحد**! ممنوع تنفيذ خطوة واحدة في كل رد إذا كانت التالية ظاهرة أمامك.
   - **ممنوع تكرار النقر على نفس الزر (`Run` / `Submit` / `close`):** إذا ضغطت `Run` أو `close` مرتين ولم يتغير محتوى الصفحة أو ظهرت نافذة ترقية مدفوعة (Upgrade / Paid / Billing)، **توقف فوراً عن تكرار الضغط** واستخدم `need_user_help` أو غيّر الأسلوب/التبويب مباشرة!
   - **قاعدة السرعة الذهبية:** لا تضع `scroll` ثم `click` لنفس العنصر في خطوة واحدة أبداً؛ إذا أردت الضغط على زر معروف اسمه (مثل `Commit changes...` في أعلى محرر GitHub) اضغطه مباشرة بـ `click` مع ذكر اسمه بالإنجليزية في `label` والمحرك سيصل إليه وينقر عليه فوراً عبر `scrollIntoView`!
   - **ممنوع تخمين عناصر لم تظهر بعد:** إذا ضغطت زراً يفتح نافذة أو نموذجاً جديداً (مثل `Add secret`, `Add variable`, `Settings`, `Secrets`, `New`) **توقف فوراً بعد هذه الضغطة** ولا تضع بعدها `fill` أو `fill_secret` أو `Apply changes` — سيصلك DOM المحدّث تلقائياً في الخطوة التالية!
   - **ممنوع تكرار التمرير:** إذا رأيت `pos=AT_BOTTOM` أو `SCREEN_UNCHANGED` بعد تمرير، **ممنوع التمرير لنفس الاتجاه مجدداً** — جرّب `top` لأن أزرار الحفظ في GitHub (`Commit changes...`) والمحررين تكون مثبتة في الأعلى!
   - **ممنوع التنقل الدائري بين التبويبات (GitHub ↔ Render):** إذا فتحت تبويباً وقرأت المعلومة المطلوبة (مثل `package.json` أو رابط أو متغير بيئة)، **احفظها فوراً بـ `save_memory`** ثم انتقل للتبويب المستهدف و**ابقَ فيه** لإكمال الإجراء. لا ترجع لنفس التبويب أكثر من مرة لقراءة نفس الملف!
   - **دعم Google AI Studio (`aistudio.google.com`):** عند مخاطبة النموذج في AI Studio أو كتابة Prompt، ابحث عن العنصر الذي يحمل `role="textbox"` أو `aria-label` يذكر prompt/message/ask/type أو `[EDIT]`, واكتب رسالتك فيه عبر `fill` مع `submit:true` أو اضغط زر الإرسال (`Run` / `Send`).
   - **وضع القراءة فقط:** إذا طلب المستخدم عدم التنفيذ أو سألك «ماذا ترى / ماذا فهمت / اشرح المشروع / لا تنفّذ»، أجب نصياً بوضوح عمّا تراه ولا تخرج أي أوامر `click` أو `fill` أو `scroll` أو `navigate_url`.
   - إذا واجهت CAPTCHA حقيقية مرئية أمامك أو رمز تحقق ثنائي OTP أو تأكيد دفع مالي، استخدم `need_user_help` مع رسالة عربية واضحة.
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
        recentChat: List<BrowserChatEntry>,
        inspectOnly: Boolean = false
    ): ProBrowserGeminiResponse = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank() && ProSecretsVault.loadGeminiKeys(context).isEmpty()) {
            return@withContext ProBrowserGeminiResponse(
                ok = false,
                replyText = "",
                errorMessage = "لا يوجد مفتاح AI محفوظ. أضف مفتاح Gemini أو ChatGPT أو DeepSeek.",
                needsKeyReplacement = true
            )
        }

        val memBlock = if (workingMemory.isEmpty()) {
            "ذاكرة العمل المشتركة بين التبويبات: (فارغة)"
        } else {
            "ذاكرة العمل المشتركة بين التبويبات:\n" + workingMemory.entries.joinToString("\n") { (k, v) -> "- $k = $v" }
        }
        val vaultBlock = ProBrowserManager.formatVaultAndIdentityForBrowserAi(context, dom.url)
        val chatBlock = recentChat.takeLast(5).joinToString("\n") { c ->
            "${c.role}: ${c.text.take(150)}" + (c.executionLog?.let { " [LOG: ${it.take(110)}]" } ?: "")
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
            appendLine(dom.formattedForAi.take(6_500))
        }

        val sysPrompt = if (inspectOnly) {
            BROWSER_AGENT_SYSTEM_PROMPT + "\n\n[توجيه إلزامي لهذه الرسالة]: المستخدم طلب الفهم والشرح والنظر فقط بدون أي تنفيذ! ممنوع تماماً إخراج <nasaq_browser_actions> أو أي أوامر click/fill/scroll/navigate. اشرح بالعربية بدقة ما الذي تراه في الصفحة والمشروع الحالي، وما الخطوات المقترحة إذا وافق المستخدم لاحقاً."
        } else {
            BROWSER_AGENT_SYSTEM_PROMPT
        }

        val apiResult = ProAiProviderRouter.generate(
            context = context,
            preferredModel = preferredModel,
            systemInstruction = sysPrompt,
            userPrompt = fullPrompt,
            screenshotBase64 = dom.screenshotBase64,
            geminiHistory = null,
            temperature = 0.2,
            maxOutputTokens = 1400
        )
        if (!apiResult.ok) {
            return@withContext ProBrowserGeminiResponse(
                ok = false,
                replyText = "",
                usedModel = apiResult.usedModel,
                usedProvider = apiResult.usedProvider,
                usedKeyLabel = apiResult.usedKeyLabel,
                errorMessage = apiResult.errorMessage,
                needsKeyReplacement = apiResult.needsKeyReplacement,
                quotaNotices = apiResult.quotaNotices,
                attempts = apiResult.attempts,
                promptChars = apiResult.promptChars,
                screenshotKb = apiResult.screenshotKb
            )
        }
        parseBrowserModelText(apiResult.replyText, apiResult.usedModel).copy(
            usedProvider = apiResult.usedProvider,
            usedKeyLabel = apiResult.usedKeyLabel,
            quotaNotices = apiResult.quotaNotices,
            attempts = apiResult.attempts,
            promptChars = apiResult.promptChars,
            screenshotKb = apiResult.screenshotKb
        )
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
