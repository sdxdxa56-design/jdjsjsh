package app.nasaqdeck.android.pro

import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import app.nasaqdeck.android.NasaqApplication
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.service.LockHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

class FloatingAiAssistantService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var windowManager: WindowManager? = null
    private var rootFrame: FrameLayout? = null
    private var windowParams: WindowManager.LayoutParams? = null

    private var isExpanded = false
    private var isCompactHeight = false
    private var orbX = 28
    private var orbY = 260
    private var chatX = 20
    private var chatY = 95

    private var lastScreenCapture: ScreenCaptureResult? = null
    private var currentSession: ProAiSession? = null
    private var activeTaskJob: Job? = null
    private var isChatting = false
    private var isExecutingActions = false
    private var showSessionPicker = false
    private var showKeySwitcher = false

    // Pending retry state when an API key runs out of quota mid-conversation
    private var pendingRetryInstruction: String? = null
    private var pendingRetryIsContinuation: Boolean = false
    private var activeGoalText: String = ""
    private var activeTraceRunId: String? = null

    // Expanded panel views
    private var statusBadgeView: TextView? = null
    private var messagesContainer: LinearLayout? = null
    private var messagesScroll: ScrollView? = null
    private var sessionBarContainer: LinearLayout? = null
    private var keySwitcherContainer: LinearLayout? = null
    private var autoExecToggleView: TextView? = null
    private var stopJobButton: TextView? = null
    private var inputField: EditText? = null
    private var sendButton: TextView? = null
    private var sessionTitleButton: TextView? = null
    private var sizeToggleBtn: TextView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundCompat()
        isRunning = true
        currentSession = ProAiStorage.getOrCreateActiveSession(applicationContext)
        attachOverlayIfNeeded()
        if (intent?.getBooleanExtra(EXTRA_START_EXPANDED, false) == true && !isExpanded) {
            scanAndOpenChat()
        }
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val notification = NotificationCompat.Builder(this, NasaqApplication.CHANNEL_AI_ASSISTANT)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("مساعد نَسَق دِك Pro جاهز")
            .setContentText("اضغط على الدائرة العائمة فوق أي موقع للتحدث وقراءة الشاشة")
            .setOngoing(true)
            .build()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        ServiceCompat.startForeground(this, 4043, notification, fgsType)
    }

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics
    ).toInt()

    private fun attachOverlayIfNeeded() {
        if (rootFrame != null) return
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = orbX
            y = orbY
        }

        val container = FrameLayout(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        windowParams = params
        rootFrame = container

        runCatching {
            windowManager?.addView(container, params)
            renderCollapsedOrb()
            TempDiagnosticsInspector.log("PRO_AI_OVERLAY", "Floating AI circle attached")
        }.onFailure { err ->
            TempDiagnosticsInspector.logError("PRO_AI_OVERLAY", "Failed attaching AI overlay", err)
            stopSelf()
        }
    }

    private fun enableOverlayInputFocus(enableFocus: Boolean) {
        val frame = rootFrame ?: return
        val params = windowParams ?: return
        if (!isExpanded) return
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        val nextFlags = if (enableFocus) baseFlags else (baseFlags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        if (params.flags != nextFlags) {
            params.flags = nextFlags
            runCatching { windowManager?.updateViewLayout(frame, params) }
        }
    }

    private fun renderCollapsedOrb() {
        val frame = rootFrame ?: return
        val params = windowParams ?: return
        isExpanded = false
        showSessionPicker = false
        showKeySwitcher = false

        frame.removeAllViews()
        params.width = WindowManager.LayoutParams.WRAP_CONTENT
        params.height = WindowManager.LayoutParams.WRAP_CONTENT
        params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        params.x = orbX
        params.y = orbY
        runCatching { windowManager?.updateViewLayout(frame, params) }

        val orbSize = dp(56)
        val orbBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#F00A1424"))
            setStroke(dp(2), Color.parseColor(if (isExecutingActions || isChatting) "#E8C988" else "#14B8A6"))
        }

        val orbView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = orbBg
            elevation = dp(8).toFloat()
            layoutParams = FrameLayout.LayoutParams(orbSize, orbSize)
        }

        val iconText = TextView(this).apply {
            text = if (isExecutingActions) "⚡" else "✦ AI"
            setTextColor(Color.parseColor(if (isExecutingActions) "#E8C988" else "#5EEAD4"))
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        val subText = TextView(this).apply {
            text = "PRO"
            setTextColor(Color.parseColor("#E8C988"))
            textSize = 9f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        orbView.addView(iconText)
        orbView.addView(subText)

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        orbView.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = ev.rawX
                    touchY = ev.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - touchX).toInt()
                    val dy = (ev.rawY - touchY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) moved = true
                    params.x = (startX + dx).coerceAtLeast(0)
                    params.y = (startY + dy).coerceAtLeast(40)
                    orbX = params.x
                    orbY = params.y
                    runCatching { windowManager?.updateViewLayout(frame, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        if (isExecutingActions) {
                            renderExpandedChatWindow()
                        } else {
                            scanAndOpenChat()
                        }
                    }
                    true
                }
                else -> false
            }
        }

        frame.addView(orbView)
    }

    private fun renderLiveExecutionPill(statusText: String) {
        val frame = rootFrame ?: return
        val params = windowParams ?: return
        isExpanded = false

        frame.removeAllViews()
        val screenW = resources.displayMetrics.widthPixels
        params.width = WindowManager.LayoutParams.WRAP_CONTENT
        params.height = WindowManager.LayoutParams.WRAP_CONTENT
        params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        params.x = (screenW * 0.08f).toInt()
        params.y = dp(36)
        runCatching { windowManager?.updateViewLayout(frame, params) }

        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EC0B1322"))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.parseColor("#E8C988"))
            }
        }

        val label = TextView(this).apply {
            text = statusText
            setTextColor(Color.parseColor("#E8C988"))
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(10) }
            setOnClickListener {
                renderExpandedChatWindow()
            }
        }

        val stopPillBtn = TextView(this).apply {
            text = "⏹ إيقاف"
            setTextColor(Color.WHITE)
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(9), dp(4), dp(9), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#DC2626"))
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener {
                stopExecutionNow("تم إيقاف التنفيذ يدوياً.")
            }
        }

        pill.addView(label)
        pill.addView(stopPillBtn)
        frame.addView(pill)
    }

    private fun scanAndOpenChat() {
        serviceScope.launch {
            val frame = rootFrame
            withContext(Dispatchers.Main) {
                frame?.visibility = View.GONE
            }
            delay(230L)
            val capture = AccessibilityScreenAgent.captureScreen(
                context = applicationContext,
                includeScreenshot = ProAiStorage.isIncludeScreenshot(applicationContext)
            )
            lastScreenCapture = capture
            currentSession = ProAiStorage.getOrCreateActiveSession(applicationContext)
            withContext(Dispatchers.Main) {
                frame?.visibility = View.VISIBLE
                renderExpandedChatWindow()
            }
        }
    }

    private fun rescanScreenWhileOpen() {
        if (isExecutingActions || isChatting) return
        serviceScope.launch {
            statusBadgeView?.text = "👁 جاري قراءة الصفحة الحالية..."
            val frame = rootFrame
            withContext(Dispatchers.Main) {
                frame?.visibility = View.GONE
            }
            delay(240L)
            val capture = AccessibilityScreenAgent.captureScreen(
                context = applicationContext,
                includeScreenshot = ProAiStorage.isIncludeScreenshot(applicationContext)
            )
            lastScreenCapture = capture
            withContext(Dispatchers.Main) {
                frame?.visibility = View.VISIBLE
                refreshChatStatusAndHeader()
            }
        }
    }

    private fun attachDragBehavior(handleView: View, frame: FrameLayout, params: WindowManager.LayoutParams) {
        var dragStartX = 0
        var dragStartY = 0
        var dragTouchX = 0f
        var dragTouchY = 0f
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels

        handleView.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartX = params.x
                    dragStartY = params.y
                    dragTouchX = ev.rawX
                    dragTouchY = ev.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxW = (screenW - params.width).coerceAtLeast(0)
                    val maxH = (screenH - params.height).coerceAtLeast(40)
                    params.x = (dragStartX + (ev.rawX - dragTouchX).toInt()).coerceIn(0, maxW)
                    params.y = (dragStartY + (ev.rawY - dragTouchY).toInt()).coerceIn(24, maxH)
                    chatX = params.x
                    chatY = params.y
                    runCatching { windowManager?.updateViewLayout(frame, params) }
                    true
                }
                else -> false
            }
        }
    }

    private fun renderExpandedChatWindow() {
        val frame = rootFrame ?: return
        val params = windowParams ?: return
        isExpanded = true

        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val targetW = minOf((screenW * 0.94f).toInt(), dp(370))
        val targetH = if (isCompactHeight) {
            minOf((screenH * 0.36f).toInt(), dp(305))
        } else {
            minOf((screenH * 0.56f).toInt(), dp(485))
        }

        frame.removeAllViews()
        params.width = targetW
        params.height = targetH
        // Start non-focusable so user can scroll/click websites underneath freely; typing focuses on demand
        params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        params.x = chatX.coerceIn(0, (screenW - targetW).coerceAtLeast(0))
        params.y = chatY.coerceIn(24, (screenH - targetH).coerceAtLeast(24))
        runCatching { windowManager?.updateViewLayout(frame, params) }

        val cardBg = GradientDrawable().apply {
            setColor(Color.parseColor("#F50B1220"))
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), Color.parseColor("#14B8A6"))
        }

        val rootCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnTouchListener { _, ev ->
                if (ev.action == MotionEvent.ACTION_OUTSIDE) {
                    inputField?.clearFocus()
                    enableOverlayInputFocus(false)
                }
                false
            }
        }

        // 1. Draggable Top Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setBackgroundColor(Color.parseColor("#FF111C31"))
        }
        attachDragBehavior(header, frame, params)

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val sesBtn = TextView(this).apply {
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F1F5F9"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener {
                showSessionPicker = !showSessionPicker
                if (showSessionPicker) showKeySwitcher = false
                refreshSessionPickerBar()
                refreshKeySwitcherBar()
            }
        }
        sessionTitleButton = sesBtn

        val statusTv = TextView(this).apply {
            textSize = 10f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener {
                if (lastScreenCapture?.accessibilityConnected != true) {
                    LockHelper.openAccessibilitySettings(applicationContext)
                } else {
                    rescanScreenWhileOpen()
                }
            }
        }
        statusBadgeView = statusTv
        titleCol.addView(sesBtn)
        titleCol.addView(statusTv)

        val traceBtn = makeHeaderActionButton("📊", "#A78BFA") {
            copyTextToClipboard(
                ProAiTraceRecorder.formatReport(applicationContext),
                "✓ تم نسخ تقرير تحركات النموذج"
            )
        }
        val copyAllBtn = makeHeaderActionButton("📋", "#38BDF8") { copyEntireSessionToClipboard() }
        val keyBtn = makeHeaderActionButton("🔑", "#E8C988") {
            showKeySwitcher = !showKeySwitcher
            if (showKeySwitcher) showSessionPicker = false
            refreshKeySwitcherBar()
            refreshSessionPickerBar()
        }
        val scanBtn = makeHeaderActionButton("👁", "#14B8A6") { rescanScreenWhileOpen() }
        val szBtn = makeHeaderActionButton(if (isCompactHeight) "⇕+" else "⇕-", "#CBD5E1") {
            isCompactHeight = !isCompactHeight
            renderExpandedChatWindow()
        }
        sizeToggleBtn = szBtn
        val minBtn = makeHeaderActionButton("—", "#94A3B8") { renderCollapsedOrb() }
        val closeBtn = makeHeaderActionButton("✕", "#F87171") { stopSelf() }

        header.addView(titleCol)
        header.addView(traceBtn)
        header.addView(copyAllBtn)
        header.addView(keyBtn)
        header.addView(scanBtn)
        header.addView(szBtn)
        header.addView(minBtn)
        header.addView(closeBtn)
        rootCol.addView(header)

        // 2. Collapsible Session Switcher Bar
        val sesBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setBackgroundColor(Color.parseColor("#FF0F172A"))
        }
        sessionBarContainer = sesBar
        rootCol.addView(sesBar)

        // 3. Collapsible Inline API Key Switcher Bar (switch keys without losing chat!)
        val keyBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (showKeySwitcher) View.VISIBLE else View.GONE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setBackgroundColor(Color.parseColor("#FF151E33"))
        }
        keySwitcherContainer = keyBar
        rootCol.addView(keyBar)

        // 4. Scrollable Messages Container
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        val msgList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        scroll.addView(msgList)
        messagesScroll = scroll
        messagesContainer = msgList
        rootCol.addView(scroll)

        // 5. Control strip (Grant-before-Execute mode + Stop button + Copy All shortcut)
        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setBackgroundColor(Color.parseColor("#FF0D1526"))
        }

        val autoToggle = TextView(this).apply {
            text = "⚡ تنفيذ فوري مباشر"
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#34D399"))
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }
        autoExecToggleView = autoToggle

        val memBadge = TextView(this).apply {
            val memCount = currentSession?.workingMemory?.size ?: 0
            text = if (memCount > 0) "🧠 ذاكرة ($memCount)" else "✥ اسحب الشريط لتحريك النافذة"
            textSize = 10f
            setTextColor(Color.parseColor(if (memCount > 0) "#E8C988" else "#64748B"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        attachDragBehavior(memBadge, frame, params)

        val stopBtn = TextView(this).apply {
            text = "⏹ إيقاف"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#DC2626"))
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(10), dp(4), dp(10), dp(4))
            visibility = View.GONE
            setOnClickListener {
                stopExecutionNow("تم إيقاف التنفيذ يدوياً.")
            }
        }
        stopJobButton = stopBtn

        ctrlRow.addView(autoToggle)
        ctrlRow.addView(memBadge)
        ctrlRow.addView(stopBtn)
        rootCol.addView(ctrlRow)

        // 6. Input Row
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(8))
            setBackgroundColor(Color.parseColor("#FF111C31"))
        }

        val etBg = GradientDrawable().apply {
            setColor(Color.parseColor("#FF090F1A"))
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), Color.parseColor("#334155"))
        }
        val et = EditText(this).apply {
            hint = "تحاور أو اكتب مهمتك (يعمل على كل المواقع)..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 12.5f
            background = etBg
            setPadding(dp(10), dp(8), dp(10), dp(8))
            maxLines = 3
            isFocusable = true
            isFocusableInTouchMode = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnTouchListener { v, ev ->
                if (ev.action == MotionEvent.ACTION_DOWN) {
                    enableOverlayInputFocus(true)
                    v.requestFocus()
                    v.postDelayed({
                        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                        imm.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
                    }, 60L)
                }
                false
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    handleUserSend()
                    true
                } else {
                    false
                }
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        inputField = et

        val sendBg = GradientDrawable().apply {
            setColor(Color.parseColor("#0D9488"))
            cornerRadius = dp(12).toFloat()
        }
        val sBtn = TextView(this).apply {
            text = "إرسال"
            setTextColor(Color.WHITE)
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            background = sendBg
            setPadding(dp(14), dp(9), dp(14), dp(9))
            setOnClickListener { handleUserSend() }
        }
        sendButton = sBtn

        inputRow.addView(et)
        inputRow.addView(sBtn)
        rootCol.addView(inputRow)

        frame.addView(rootCol)

        refreshChatStatusAndHeader()
        refreshControlRow()
        refreshKeySwitcherBar()
        renderMessagesList()
    }

    private fun stopExecutionNow(reason: String) {
        activeTaskJob?.cancel()
        activeTraceRunId?.let { runId ->
            ProAiTraceRecorder.recordNotice(applicationContext, runId, 0, "STOPPED", reason)
            ProAiTraceRecorder.finishRun(applicationContext, runId, "CANCELLED")
            activeTraceRunId = null
        }
        isExecutingActions = false
        isChatting = false
        if (!isExpanded) {
            renderExpandedChatWindow()
        } else {
            refreshControlRow()
            renderMessagesList()
        }
        statusBadgeView?.text = reason
    }

    private fun makeHeaderActionButton(label: String, colorHex: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.parseColor(colorHex))
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(6), dp(4), dp(6), dp(4))
            setOnClickListener { onClick() }
        }
    }

    private fun copyTextToClipboard(text: String, toastMessage: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("NasaqProChat", text))
        statusBadgeView?.apply {
            this.text = toastMessage
            setTextColor(Color.parseColor("#34D399"))
        }
    }

    private fun copyEntireSessionToClipboard() {
        val msgs = currentSession?.messages.orEmpty()
        if (msgs.isEmpty()) {
            statusBadgeView?.text = "لا توجد رسائل لنسخها بعد."
            return
        }
        val formatted = msgs.joinToString("\n\n---\n\n") { m ->
            val who = if (m.role == "user") "أنت" else "نَسَق دِك AI"
            val extra = if (!m.executionLog.isNullOrBlank()) "\n[التنفيذ: ${m.executionLog}]" else ""
            "$who:\n${m.text}$extra"
        }
        copyTextToClipboard(formatted, "✓ تم نسخ كامل المحادثة (${msgs.size} رسائل)")
    }

    private fun refreshChatStatusAndHeader() {
        val session = currentSession ?: ProAiStorage.getOrCreateActiveSession(applicationContext)
        currentSession = session
        sessionTitleButton?.text = "✦ ${session.title} ▾"

        if (isChatting) {
            statusBadgeView?.apply {
                text = "💬 جاري الحوار مع Gemini وفهم الصفحة..."
                setTextColor(Color.parseColor("#5EEAD4"))
            }
            return
        }
        if (isExecutingActions) {
            statusBadgeView?.apply {
                text = "⚡ جاري تنفيذ الخطة عبر الصفحات..."
                setTextColor(Color.parseColor("#E8C988"))
            }
            return
        }

        val cap = lastScreenCapture
        statusBadgeView?.apply {
            if (cap == null) {
                text = "اضغط 👁 لقراءة الموقع أو التطبيق"
                setTextColor(Color.parseColor("#94A3B8"))
            } else if (!cap.accessibilityConnected) {
                text = "⚠ فعّل إمكانية الوصول لقراءة الشاشة (اضغط هنا)"
                setTextColor(Color.parseColor("#FBBF24"))
            } else {
                val appShort = cap.packageName.substringAfterLast('.').ifBlank { "المتصفح" }
                val shotBadge = if (cap.screenshotBase64 != null) " + لقطة ✓" else ""
                val titlePart = cap.pageTitleOrUrl?.take(24)?.let { " · $it" }.orEmpty()
                text = "👁 $appShort (${cap.nodes.size}$shotBadge)$titlePart"
                setTextColor(Color.parseColor("#34D399"))
            }
        }
    }

    private fun refreshControlRow() {
        autoExecToggleView?.apply {
            text = "⚡ تنفيذ فوري مباشر"
            setTextColor(Color.parseColor("#34D399"))
        }
        stopJobButton?.visibility = if (isExecutingActions) View.VISIBLE else View.GONE
        sendButton?.alpha = if (isChatting || isExecutingActions) 0.5f else 1f
    }

    private fun refreshKeySwitcherBar() {
        val bar = keySwitcherContainer ?: return
        if (!showKeySwitcher) {
            bar.visibility = View.GONE
            return
        }
        bar.visibility = View.VISIBLE
        bar.removeAllViews()

        val titleTv = TextView(this).apply {
            text = "🔑 مفاتيح AI (Gemini / ChatGPT / DeepSeek / Groq / OpenRouter):"
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E8C988"))
            setPadding(0, 0, 0, dp(6))
        }
        bar.addView(titleTv)

        val keys = ProSecretsVault.loadGeminiKeys(applicationContext)
        val activeSlot = ProSecretsVault.getActiveGeminiKeySlot(applicationContext)

        if (keys.isNotEmpty()) {
            val rowScroll = HorizontalScrollView(this)
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            keys.forEach { slot ->
                val isCurrent = slot.id == activeSlot?.id
                val provShort = when (slot.provider) {
                    GeminiApiKeySlot.PROVIDER_OPENAI -> "GPT"
                    GeminiApiKeySlot.PROVIDER_DEEPSEEK -> "DS"
                    GeminiApiKeySlot.PROVIDER_GROQ -> "Groq"
                    GeminiApiKeySlot.PROVIDER_OPENROUTER -> "OR"
                    GeminiApiKeySlot.PROVIDER_CUSTOM -> "API"
                    else -> "G"
                }
                val chip = TextView(this).apply {
                    val stateTag = when {
                        isCurrent && !slot.exhausted -> " ✓"
                        slot.exhausted -> " ⚠ نَفِد"
                        else -> ""
                    }
                    text = "[$provShort] ${slot.label}$stateTag"
                    textSize = 10.5f
                    setTextColor(
                        Color.parseColor(
                            when {
                                slot.exhausted -> "#FCA5A5"
                                isCurrent -> "#5EEAD4"
                                else -> "#CBD5E1"
                            }
                        )
                    )
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor(if (isCurrent) "#0F3D3E" else "#0F172A"))
                        cornerRadius = dp(8).toFloat()
                        setStroke(dp(1), Color.parseColor(if (isCurrent) "#14B8A6" else "#334155"))
                    }
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(6) }
                    setOnClickListener {
                        ProSecretsVault.selectGeminiKey(applicationContext, slot.id)
                        showKeySwitcher = false
                        enableOverlayInputFocus(false)
                        refreshKeySwitcherBar()
                        statusBadgeView?.text = "✓ تم التبديل إلى ${slot.label}"
                        retryPendingAfterKeySwitch()
                    }
                }
                row.addView(chip)
            }
            rowScroll.addView(row)
            bar.addView(rowScroll)
        }

        val addRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }

        val keyEt = EditText(this).apply {
            hint = "ألصق مفتاح Gemini أو sk-... أو gsk_..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 11.5f
            setSingleLine(true)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF090F1A"))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#334155"))
            }
            setOnTouchListener { v, ev ->
                if (ev.action == MotionEvent.ACTION_DOWN) {
                    enableOverlayInputFocus(true)
                    v.requestFocus()
                    v.postDelayed({
                        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                        imm.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
                    }, 60L)
                }
                false
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }

        val saveBtn = TextView(this).apply {
            text = if (pendingRetryInstruction != null) "حفظ ومتابعة" else "حفظ"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#042F2E"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#14B8A6"))
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener {
                val pasted = keyEt.text?.toString()?.trim().orEmpty()
                if (pasted.isBlank()) return@setOnClickListener
                val detected = GeminiApiKeySlot.detectProviderFromKey(pasted)
                ProSecretsVault.addOrActivateGeminiKey(applicationContext, pasted, provider = detected)
                showKeySwitcher = false
                enableOverlayInputFocus(false)
                refreshKeySwitcherBar()
                statusBadgeView?.text = "✓ تم حفظ مفتاح ${GeminiApiKeySlot.providerDisplayName(detected)}"
                retryPendingAfterKeySwitch()
            }
        }

        addRow.addView(keyEt)
        addRow.addView(saveBtn)
        bar.addView(addRow)
    }

    private fun retryPendingAfterKeySwitch() {
        val pending = pendingRetryInstruction ?: return
        val session = currentSession ?: return
        val wasCont = pendingRetryIsContinuation
        pendingRetryInstruction = null
        pendingRetryIsContinuation = false

        activeTaskJob?.cancel()
        activeTaskJob = serviceScope.launch {
            if (wasCont) {
                runMultiStepContinuation(session.id, pending, initialStepIndex = 1)
            } else {
                askGeminiOnly(session.id, session.messages, pending)
            }
        }
    }

    private fun refreshSessionPickerBar() {
        val bar = sessionBarContainer ?: return
        if (!showSessionPicker) {
            bar.visibility = View.GONE
            return
        }
        bar.visibility = View.VISIBLE
        bar.removeAllViews()

        val sessions = ProAiStorage.loadSessions(applicationContext)
        val activeId = currentSession?.id

        val rowScroll = HorizontalScrollView(this)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val newChip = TextView(this).apply {
            text = "+ محادثة جديدة"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#042F2E"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#14B8A6"))
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(10), dp(5), dp(10), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            setOnClickListener {
                currentSession = ProAiStorage.createNewSession(applicationContext)
                app.nasaqdeck.android.pro.browser.ProBrowserManager.reloadFromSharedSession(applicationContext)
                showSessionPicker = false
                refreshSessionPickerBar()
                refreshChatStatusAndHeader()
                renderMessagesList()
            }
        }
        row.addView(newChip)

        sessions.take(8).forEach { s ->
            val selected = s.id == activeId
            val chip = TextView(this).apply {
                text = s.title.take(22)
                textSize = 11f
                setTextColor(Color.parseColor(if (selected) "#E8C988" else "#CBD5E1"))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (selected) "#1E293B" else "#0F172A"))
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), Color.parseColor(if (selected) "#E8C988" else "#334155"))
                }
                setPadding(dp(10), dp(5), dp(10), dp(5))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
                setOnClickListener {
                    ProAiStorage.setActiveSessionId(applicationContext, s.id)
                    currentSession = s
                    app.nasaqdeck.android.pro.browser.ProBrowserManager.reloadFromSharedSession(applicationContext)
                    showSessionPicker = false
                    refreshSessionPickerBar()
                    refreshChatStatusAndHeader()
                    renderMessagesList()
                }
            }
            row.addView(chip)
        }

        rowScroll.addView(row)
        bar.addView(rowScroll)
    }

    private fun renderMessagesList() {
        val container = messagesContainer ?: return
        container.removeAllViews()

        val msgs = currentSession?.messages.orEmpty()
        if (msgs.isEmpty()) {
            val welcome = TextView(this).apply {
                text = "مرحباً بك في نَسَق دِك AI Pro.\n" +
                    "• أعمل مباشرة فوق جميع المواقع والتطبيقات مع ربط الأسرار المحفوظة ومخاطبة أي نموذج ذكاء مثل AI Studio.\n" +
                    "• أرسل مهمتك أو سؤالك وسأنفذ الخطوات فوراً بدون إذن أو زر تأكيد، وأواصل تلقائياً عبر الصفحات والمواقع.\n" +
                    "• يمكنك تحريك النافذة أو تصفح الموقع خلفها بحرية."
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 11.5f
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#FF162238"))
                    cornerRadius = dp(12).toFloat()
                }
            }
            container.addView(welcome)
            return
        }

        msgs.forEach { m ->
            val isUser = m.role == "user"
            val bubbleWrap = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                gravity = if (isUser) Gravity.START else Gravity.END
            }

            val bubble = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(7), dp(10), dp(8))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (isUser) "#FF0F3D3E" else "#FF18243A"))
                    cornerRadius = dp(12).toFloat()
                    if (!isUser) setStroke(dp(1), Color.parseColor("#24324D"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            // Bubble top bar: screen context + 1-tap Copy button
            val topMeta = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(3) }
            }

            val ctxTv = TextView(this).apply {
                text = if (!m.screenContextLabel.isNullOrBlank()) {
                    "📍 ${m.screenContextLabel}"
                } else if (isUser) {
                    "أنت"
                } else {
                    "✦ نَسَق دِك AI"
                }
                textSize = 9.5f
                setTextColor(Color.parseColor("#94A3B8"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val copyMsgBtn = TextView(this).apply {
                text = "📋 نسخ"
                textSize = 9.5f
                setTextColor(Color.parseColor("#38BDF8"))
                setPadding(dp(6), dp(2), dp(6), dp(2))
                setOnClickListener {
                    copyTextToClipboard(m.text, "✓ تم نسخ الرسالة")
                }
            }

            topMeta.addView(ctxTv)
            topMeta.addView(copyMsgBtn)
            bubble.addView(topMeta)

            val bodyTv = TextView(this).apply {
                text = m.text
                textSize = 12.2f
                setTextColor(Color.parseColor("#F1F5F9"))
            }
            bubble.addView(bodyTv)

            if (!isUser && m.actions.isNotEmpty()) {
                val actSummary = TextView(this).apply {
                    text = "الخطة: " + m.actions.joinToString(" ← ") { it.label.ifBlank { it.type } }
                    textSize = 10.5f
                    setTextColor(Color.parseColor("#E8C988"))
                    setPadding(0, dp(6), 0, 0)
                }
                bubble.addView(actSummary)

                if (!m.executionLog.isNullOrBlank()) {
                    val logTv = TextView(this).apply {
                        text = m.executionLog
                        textSize = 10.5f
                        setTextColor(
                            Color.parseColor(
                                if (m.executionLog.contains("✕") || m.executionLog.startsWith("تم إلغاء")) "#FBBF24" else "#34D399"
                            )
                        )
                        setPadding(0, dp(4), 0, 0)
                    }
                    bubble.addView(logTv)
                } else if (isExecutingActions) {
                    val runningTv = TextView(this).apply {
                        text = "⚡ جاري التنفيذ المباشر الآن..."
                        textSize = 10.5f
                        setTextColor(Color.parseColor("#5EEAD4"))
                        setPadding(0, dp(4), 0, 0)
                    }
                    bubble.addView(runningTv)
                }
            }

            bubbleWrap.addView(bubble)
            container.addView(bubbleWrap)
        }

        messagesScroll?.post {
            messagesScroll?.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun handleUserSend() {
        if (isChatting || isExecutingActions) return
        val prompt = inputField?.text?.toString()?.trim().orEmpty()
        if (prompt.isBlank()) return

        enableOverlayInputFocus(false)
        inputField?.clearFocus()

        val apiKey = ProAiStorage.getApiKey(applicationContext)
        if (apiKey.isBlank()) {
            showKeySwitcher = true
            pendingRetryInstruction = prompt
            pendingRetryIsContinuation = false
            refreshKeySwitcherBar()
            val session = currentSession ?: ProAiStorage.getOrCreateActiveSession(applicationContext)
            currentSession = ProAiStorage.appendMessageToSession(
                applicationContext,
                session.id,
                ProAiMessage(
                    role = "assistant",
                    text = "⚠ لم يتم حفظ مفتاح Gemini API بعد. ألصق المفتاح في الخانة أعلاه للمتابعة."
                )
            )
            renderMessagesList()
            return
        }

        inputField?.setText("")
        activeGoalText = prompt
        pendingRetryInstruction = null
        val session = currentSession ?: ProAiStorage.getOrCreateActiveSession(applicationContext)
        val screenLabel = lastScreenCapture?.let {
            val app = it.packageName.substringAfterLast('.').ifBlank { "المتصفح" }
            if (!it.pageTitleOrUrl.isNullOrBlank()) "$app · ${it.pageTitleOrUrl.take(32)}" else app
        }
        val historyBefore = session.messages
        currentSession = ProAiStorage.appendMessageToSession(
            applicationContext,
            session.id,
            ProAiMessage(role = "user", text = prompt, screenContextLabel = screenLabel),
            screenPkg = lastScreenCapture?.packageName,
            screenLabel = lastScreenCapture?.pageTitleOrUrl
        )
        renderMessagesList()
        refreshChatStatusAndHeader()

        activeTaskJob?.cancel()
        activeTaskJob = serviceScope.launch {
            askGeminiOnly(
                sessionId = session.id,
                historyBefore = historyBefore,
                instruction = prompt
            )
        }
    }

    private suspend fun askGeminiOnly(
        sessionId: String,
        historyBefore: List<ProAiMessage>,
        instruction: String
    ) {
        isChatting = true
        refreshControlRow()
        refreshChatStatusAndHeader()

        val apiKey = ProAiStorage.getApiKey(applicationContext)
        val model = ProAiStorage.getSelectedModel(applicationContext)
        val runId = ProAiTraceRecorder.startRun(applicationContext, sessionId, instruction)
        activeTraceRunId = runId

        try {
            rootFrame?.visibility = View.GONE
            delay(200L)
            val freshCapture = AccessibilityScreenAgent.captureScreen(
                applicationContext,
                includeScreenshot = ProAiStorage.isIncludeScreenshot(applicationContext)
            )
            lastScreenCapture = freshCapture
            rootFrame?.visibility = View.VISIBLE
            refreshChatStatusAndHeader()

            val sessionNow = currentSession ?: ProAiStorage.getOrCreateActiveSession(applicationContext)
            val tAi = System.currentTimeMillis()
            val response = ProGeminiClient.sendTurn(
                context = applicationContext,
                apiKey = apiKey,
                preferredModel = model,
                session = sessionNow,
                history = historyBefore,
                userInstruction = instruction,
                screen = freshCapture,
                isContinuationStep = false
            )
            val aiLatencyMs = System.currentTimeMillis() - tAi

            if (!response.ok) {
                ProAiTraceRecorder.recordNotice(
                    applicationContext,
                    runId,
                    1,
                    if (response.needsKeyReplacement) "KEY_QUOTA" else "API_ERROR",
                    response.errorMessage ?: "Unknown Gemini error"
                )
                ProAiTraceRecorder.finishRun(applicationContext, runId, "API_ERROR")
                activeTraceRunId = null
                if (response.needsKeyReplacement) {
                    pendingRetryInstruction = instruction
                    pendingRetryIsContinuation = false
                    showKeySwitcher = true
                    refreshKeySwitcherBar()
                }
                currentSession = ProAiStorage.appendMessageToSession(
                    applicationContext,
                    sessionId,
                    ProAiMessage(
                        role = "assistant",
                        text = if (response.needsKeyReplacement) {
                            "⚠ انتهى رصيد المفتاح الحالي أو المفتاح غير صالح: ${response.errorMessage}\nألصق مفتاحاً جديداً بالخانة فوق 🔑 واضغط «حفظ ومتابعة» لتكملة نفس المحادثة فوراً دون نسيان أي شيء."
                        } else {
                            "تعذر الحصول على رد من Gemini: ${response.errorMessage ?: "خطأ غير معروف"}"
                        }
                    )
                )
                isChatting = false
                renderMessagesList()
                refreshControlRow()
                refreshChatStatusAndHeader()
                return
            }

            ProAiTraceRecorder.recordStepDecision(
                context = applicationContext,
                runId = runId,
                step = 1,
                screenPkg = freshCapture.packageName,
                urlOrTitle = freshCapture.pageTitleOrUrl,
                nodeCount = freshCapture.nodes.size,
                hasScreenshot = freshCapture.screenshotBase64 != null,
                screenHash = freshCapture.screenHash,
                modelUsed = response.usedModel.ifBlank { model },
                aiLatencyMs = aiLatencyMs,
                replyText = response.replyText,
                actions = response.actions,
                wantsContinue = response.wantsContinueAfter,
                usedProvider = response.usedProvider,
                usedKeyLabel = response.usedKeyLabel,
                promptChars = response.promptChars,
                screenshotKb = response.screenshotKb,
                attempts = response.attempts
            )

            val quotaPrefix = if (response.quotaNotices.isNotEmpty()) {
                response.quotaNotices.distinct().take(3).joinToString("\n") + "\n\n"
            } else ""
            val assistantMsg = ProAiMessage(
                role = "assistant",
                text = quotaPrefix + response.replyText,
                actions = response.actions
            )
            currentSession = ProAiStorage.appendMessageToSession(
                applicationContext,
                sessionId,
                assistantMsg
            )
            isChatting = false
            refreshControlRow()
            refreshChatStatusAndHeader()
            renderMessagesList()

            if (response.actions.isNotEmpty() || response.wantsContinueAfter) {
                executeGrantedActions(
                    msg = assistantMsg,
                    autoContinueAfter = true,
                    forceContinueAfter = response.wantsContinueAfter,
                    traceRunId = runId
                )
            } else {
                ProAiTraceRecorder.finishRun(applicationContext, runId, "COMPLETED")
                activeTraceRunId = null
            }
        } catch (ce: CancellationException) {
            ProAiTraceRecorder.finishRun(applicationContext, runId, "CANCELLED")
            if (activeTraceRunId == runId) activeTraceRunId = null
            throw ce
        } finally {
            withContext(Dispatchers.Main) {
                rootFrame?.visibility = View.VISIBLE
                isChatting = false
                refreshControlRow()
                refreshChatStatusAndHeader()
            }
        }
    }

    private fun executeGrantedActions(
        msg: ProAiMessage,
        autoContinueAfter: Boolean,
        forceContinueAfter: Boolean = false,
        traceRunId: String? = activeTraceRunId
    ) {
        if (isExecutingActions || isChatting) return
        if (msg.actions.isEmpty() && !forceContinueAfter) return
        val session = currentSession ?: return

        if (!AccessibilityScreenAgent.isServiceConnected()) {
            ProAiTraceRecorder.recordNotice(
                applicationContext,
                traceRunId,
                1,
                "NO_SERVICE",
                "Accessibility service disconnected before execution"
            )
            ProAiTraceRecorder.finishRun(applicationContext, traceRunId, "FAILED")
            if (activeTraceRunId == traceRunId) activeTraceRunId = null
            ProAiStorage.updateLastAssistantExecutionLog(
                applicationContext,
                session.id,
                msg.id,
                "⚠ تعذر التنفيذ: فعّل خدمة إمكانية الوصول لـ نَسَق دِك أولاً."
            )
            currentSession = ProAiStorage.getOrCreateActiveSession(applicationContext)
            renderMessagesList()
            return
        }

        // Capture original goal if not set yet
        if (activeGoalText.isBlank()) {
            activeGoalText = session.messages.lastOrNull { it.role == "user" }?.text ?: msg.text
        }
        val effectiveRunId = traceRunId ?: ProAiTraceRecorder.startRun(applicationContext, session.id, activeGoalText)
        activeTraceRunId = effectiveRunId

        activeTaskJob?.cancel()
        activeTaskJob = serviceScope.launch {
            isExecutingActions = true
            var finalStatus = "COMPLETED"
            try {
                if (msg.actions.isNotEmpty()) {
                    renderLiveExecutionPill("⚡ خطوة 1: جاري تنفيذ الخطة...")
                    val (log, hadFailure) = executeActionsBatch(
                        sessionId = session.id,
                        actions = msg.actions,
                        step = 1,
                        runId = effectiveRunId
                    )
                    ProAiStorage.updateLastAssistantExecutionLog(applicationContext, session.id, msg.id, log)
                    currentSession = ProAiStorage.getOrCreateActiveSession(applicationContext)

                    val shouldContinue = autoContinueAfter && (
                        forceContinueAfter ||
                            hadFailure ||
                            msg.actions.any {
                                it.type == "open_url" ||
                                    it.type == "tap_node" ||
                                    it.type == "tap_xy" ||
                                    it.type == "scroll" ||
                                    it.type == "scroll_to_text" ||
                                    it.submit
                            } ||
                            lastAiWantsContinueHint(msg.text)
                        )

                    if (shouldContinue) {
                        val lastGoal = activeGoalText.ifBlank { "أكمل المهمة السابقة بناءً على النتيجة الظاهرة" }
                        val loopWarn = ProAiTraceRecorder.getRepeatLoopWarning()?.let { "\n[$it]" }.orEmpty()
                        finalStatus = runMultiStepContinuation(
                            sessionId = session.id,
                            goalText = "$lastGoal\n[نتيجة الخطوة 1: $log]$loopWarn",
                            initialStepIndex = 2,
                            traceRunId = effectiveRunId
                        )
                    } else {
                        finalStatus = if (hadFailure) "COMPLETED_WITH_ERRORS" else "COMPLETED"
                        rootFrame?.visibility = View.GONE
                        delay(700L)
                        lastScreenCapture = AccessibilityScreenAgent.captureScreen(
                            applicationContext,
                            includeScreenshot = ProAiStorage.isIncludeScreenshot(applicationContext)
                        )
                    }
                } else {
                    val lastGoal = activeGoalText.ifBlank { "أكمل المهمة السابقة بناءً على الشاشة الحالية" }
                    finalStatus = runMultiStepContinuation(
                        sessionId = session.id,
                        goalText = lastGoal,
                        initialStepIndex = 2,
                        traceRunId = effectiveRunId
                    )
                }
            } catch (_: CancellationException) {
                finalStatus = "CANCELLED"
                TempDiagnosticsInspector.log("PRO_AI_EXEC", "Granted execution cancelled by user")
            } finally {
                ProAiTraceRecorder.finishRun(applicationContext, effectiveRunId, finalStatus)
                if (activeTraceRunId == effectiveRunId) activeTraceRunId = null
                withContext(Dispatchers.Main) {
                    isExecutingActions = false
                    rootFrame?.visibility = View.VISIBLE
                    renderExpandedChatWindow()
                }
            }
        }
    }

    private fun lastAiWantsContinueHint(text: String): Boolean {
        val lower = text.lowercase()
        return lower.contains("التالية") ||
            lower.contains("متابعة") ||
            lower.contains("انتقال") ||
            lower.contains("بعد ذلك") ||
            lower.contains("ستفتح")
    }

    private suspend fun runMultiStepContinuation(
        sessionId: String,
        goalText: String,
        initialStepIndex: Int,
        traceRunId: String? = activeTraceRunId
    ): String {
        val runId = traceRunId ?: ProAiTraceRecorder.startRun(applicationContext, sessionId, goalText).also {
            activeTraceRunId = it
        }
        val maxSteps = 14
        var step = initialStepIndex
        var nextInstruction = goalText
        var finalStatus = "MAX_STEPS"
        var lastHadFailure = false
        var lastActionWasCleanScroll = false
        var lastScrollDir = ""
        var scrollFlipCount = 0
        var unchangedScrollCount = 0
        var lastActionSig = ""
        var unchangedSameActionCount = 0
        var lastStepScreenHash = ""

        while (step <= maxSteps && isExecutingActions) {
            renderLiveExecutionPill("⚡ خطوة $step/$maxSteps: فحص الصفحة التالية...")
            delay(if (lastActionWasCleanScroll) 450L else 850L)

            val wantShot = ProAiStorage.isIncludeScreenshot(applicationContext) && !lastActionWasCleanScroll
            rootFrame?.visibility = View.GONE
            delay(if (wantShot) 200L else 90L)
            val capture = AccessibilityScreenAgent.captureScreen(
                applicationContext,
                includeScreenshot = wantShot
            )
            lastScreenCapture = capture
            lastStepScreenHash = capture.screenHash
            rootFrame?.visibility = View.VISIBLE
            renderLiveExecutionPill(
                if (wantShot) "⚡ خطوة $step/$maxSteps: تحليل Gemini..."
                else "⚡ خطوة $step/$maxSteps: تحليل DOM سريع..."
            )

            val sessionNow = currentSession ?: ProAiStorage.getOrCreateActiveSession(applicationContext)
            val apiKey = ProAiStorage.getApiKey(applicationContext)
            val model = ProAiStorage.getSelectedModel(applicationContext)

            val tAi = System.currentTimeMillis()
            val response = ProGeminiClient.sendTurn(
                context = applicationContext,
                apiKey = apiKey,
                preferredModel = model,
                session = sessionNow,
                history = sessionNow.messages,
                userInstruction = nextInstruction,
                screen = capture,
                isContinuationStep = true
            )
            val aiLatencyMs = System.currentTimeMillis() - tAi

            if (!response.ok) {
                ProAiTraceRecorder.recordNotice(
                    applicationContext,
                    runId,
                    step,
                    if (response.needsKeyReplacement) "KEY_QUOTA" else "API_ERROR",
                    response.errorMessage ?: "Continuation Gemini error"
                )
                finalStatus = "API_ERROR"
                if (response.needsKeyReplacement) {
                    pendingRetryInstruction = nextInstruction
                    pendingRetryIsContinuation = true
                    showKeySwitcher = true
                }
                currentSession = ProAiStorage.appendMessageToSession(
                    applicationContext,
                    sessionId,
                    ProAiMessage(
                        role = "assistant",
                        text = if (response.needsKeyReplacement) {
                            "⚠ انتهى رصيد مفتاح API أثناء الخطوة $step: ${response.errorMessage}\nألصق مفتاحاً جديداً في 🔑 بالأعلى واضغط «حفظ ومتابعة» لاستكمال باقي الخطوات فوراً!"
                        } else {
                            "توقفت المتابعة في الخطوة $step: ${response.errorMessage}"
                        }
                    )
                )
                break
            }

            ProAiTraceRecorder.recordStepDecision(
                context = applicationContext,
                runId = runId,
                step = step,
                screenPkg = capture.packageName,
                urlOrTitle = capture.pageTitleOrUrl,
                nodeCount = capture.nodes.size,
                hasScreenshot = capture.screenshotBase64 != null,
                screenHash = capture.screenHash,
                modelUsed = response.usedModel.ifBlank { model },
                aiLatencyMs = aiLatencyMs,
                replyText = response.replyText,
                actions = response.actions,
                wantsContinue = response.wantsContinueAfter,
                usedProvider = response.usedProvider,
                usedKeyLabel = response.usedKeyLabel,
                promptChars = response.promptChars,
                screenshotKb = response.screenshotKb,
                attempts = response.attempts
            )

            val contQuotaPrefix = if (response.quotaNotices.isNotEmpty()) {
                response.quotaNotices.distinct().take(2).joinToString("\n") + "\n\n"
            } else ""
            if (response.actions.isEmpty()) {
                currentSession = ProAiStorage.appendMessageToSession(
                    applicationContext,
                    sessionId,
                    ProAiMessage(role = "assistant", text = contQuotaPrefix + response.replyText)
                )
                finalStatus = if (lastHadFailure) "COMPLETED_WITH_ERRORS" else "COMPLETED"
                break
            }

            renderLiveExecutionPill("⚡ خطوة $step/$maxSteps: ${response.actions.first().label.take(24)}")
            val (stepLog, hadFailure) = executeActionsBatch(
                sessionId = sessionId,
                actions = response.actions,
                step = step,
                runId = runId
            )
            lastHadFailure = hadFailure
            val postStepHash = AccessibilityScreenAgent.quickScreenHash(applicationContext)
            val stepChangedScreen = postStepHash != lastStepScreenHash
            val isPureScroll = response.actions.all { it.type.equals("scroll", ignoreCase = true) }
            lastActionWasCleanScroll = isPureScroll && !hadFailure && stepChangedScreen

            if (isPureScroll && response.actions.isNotEmpty()) {
                val curDir = response.actions.last().direction.orEmpty().lowercase().ifBlank { "down" }
                if (lastScrollDir.isNotBlank() && lastScrollDir != curDir) {
                    scrollFlipCount++
                }
                lastScrollDir = curDir
                unchangedScrollCount = if (!stepChangedScreen) unchangedScrollCount + 1 else 0
            } else {
                scrollFlipCount = 0
                unchangedScrollCount = 0
                lastScrollDir = ""
            }

            val curSig = response.actions.joinToString("|") {
                "${it.type.lowercase()}:${it.nodeId ?: -1}:${it.direction.orEmpty()}:${it.url.orEmpty().take(40)}:${it.text.orEmpty().take(24)}"
            }
            if (curSig == lastActionSig && !stepChangedScreen) {
                unchangedSameActionCount++
            } else {
                unchangedSameActionCount = 0
            }
            lastActionSig = curSig

            val stepMsg = ProAiMessage(
                role = "assistant",
                text = response.replyText,
                actions = response.actions,
                executionLog = stepLog
            )
            currentSession = ProAiStorage.appendMessageToSession(
                applicationContext,
                sessionId,
                stepMsg
            )

            if (scrollFlipCount >= 3 || unchangedScrollCount >= 2 || unchangedSameActionCount >= 2) {
                val reason = when {
                    scrollFlipCount >= 3 -> "توقف تلقائي لمنع حلقة التمرير ذهاباً وإياباً ($scrollFlipCount مرات)."
                    unchangedScrollCount >= 2 -> "توقف تلقائي لأن التمرير وصل نهاية الصفحة أو لم يتغيّر المحتوى ($unchangedScrollCount مرات)."
                    else -> "توقف تلقائي لأن نفس الإجراء تكرر دون تغيير في الشاشة ($unchangedSameActionCount مرات)."
                }
                ProAiTraceRecorder.recordNotice(applicationContext, runId, step, "CIRCUIT_BREAKER", reason)
                currentSession = ProAiStorage.appendMessageToSession(
                    applicationContext,
                    sessionId,
                    ProAiMessage(role = "assistant", text = "⏹ $reason\nيمكنك توجيه خطوة محددة أو الضغط «متابعة» بعد تعديل الصفحة.")
                )
                finalStatus = "STOPPED_LOOP_GUARD"
                break
            }

            if (!response.wantsContinueAfter && !hadFailure) {
                // Capture final resulting state
                rootFrame?.visibility = View.GONE
                delay(750L)
                lastScreenCapture = AccessibilityScreenAgent.captureScreen(
                    applicationContext,
                    includeScreenshot = ProAiStorage.isIncludeScreenshot(applicationContext)
                )
                finalStatus = "COMPLETED"
                break
            }

            val loopWarn = ProAiTraceRecorder.getRepeatLoopWarning()?.let { "\n[$it]" }.orEmpty()
            val extraHint = if (!stepChangedScreen) {
                "\n[تنبيه: الشاشة لم تتغير بعد الخطوة السابقة — لا تكرر نفس الإجراء أو التمرير! جرّب scroll_to_text أو عنصراً آخر أو أوقف المهمة واسأل المستخدم.]"
            } else ""
            nextInstruction = "واصل تنفيذ الهدف الأصلي:\n$activeGoalText\n[نتيجة الخطوة $step: $stepLog]$loopWarn$extraHint"
            step++
        }
        return finalStatus
    }

    private suspend fun executeActionsBatch(
        sessionId: String,
        actions: List<ProAiAction>,
        step: Int = 1,
        runId: String? = activeTraceRunId
    ): Pair<String, Boolean> {
        val frame = rootFrame
        withContext(Dispatchers.Main) {
            frame?.visibility = View.GONE
        }
        delay(220L)

        val logs = mutableListOf<String>()
        var anyFailure = false
        val memoryUpdates = LinkedHashMap<String, String>()

        for (act in actions) {
            val targetSnap = act.nodeId?.let { AccessibilityScreenAgent.getNodeSnapshot(it) }
            val execResult = when (act.type.lowercase()) {
                "tap_node" -> AccessibilityScreenAgent.tapNodeDetailed(applicationContext, act.nodeId ?: -1)
                "tap_xy" -> AccessibilityScreenAgent.tapNormalizedDetailed(applicationContext, act.x ?: 0.5f, act.y ?: 0.5f)
                "fill_node" -> AccessibilityScreenAgent.fillNodeDetailed(
                    applicationContext,
                    act.nodeId ?: -1,
                    act.text.orEmpty(),
                    act.submit
                )
                "fill_secret" -> AccessibilityScreenAgent.fillNodeWithSecretDetailed(
                    applicationContext,
                    act.nodeId ?: -1,
                    act.secretId.orEmpty(),
                    act.field.orEmpty(),
                    act.submit
                )
                "scroll" -> AccessibilityScreenAgent.scrollScreenDetailed(applicationContext, act.direction ?: "down")
                "scroll_to_text" -> {
                    val t0 = System.currentTimeMillis()
                    val h0 = AccessibilityScreenAgent.quickScreenHash(applicationContext)
                    val ok = AccessibilityScreenAgent.scrollUntilText(
                        applicationContext,
                        act.text.orEmpty(),
                        act.direction ?: "down"
                    )
                    val h1 = AccessibilityScreenAgent.quickScreenHash(applicationContext)
                    ActionExecResult(
                        ok = ok,
                        method = "SCROLL_TO_TEXT",
                        reasonCode = if (ok) "OK" else "TEXT_NOT_FOUND",
                        details = "target=\"${act.text.orEmpty().take(40)}\"",
                        screenHashBefore = h0,
                        screenHashAfter = h1,
                        screenChanged = h0 != h1,
                        durationMs = System.currentTimeMillis() - t0
                    )
                }
                "press_back" -> {
                    val t0 = System.currentTimeMillis()
                    val h0 = AccessibilityScreenAgent.quickScreenHash(applicationContext)
                    val ok = AccessibilityScreenAgent.pressBack()
                    delay(280L)
                    val h1 = AccessibilityScreenAgent.quickScreenHash(applicationContext)
                    ActionExecResult(
                        ok = ok,
                        method = "GLOBAL_BACK",
                        reasonCode = if (ok) "OK" else "BACK_FAILED",
                        screenHashBefore = h0,
                        screenHashAfter = h1,
                        screenChanged = h0 != h1,
                        durationMs = System.currentTimeMillis() - t0
                    )
                }
                "open_url" -> {
                    val t0 = System.currentTimeMillis()
                    val ok = act.url?.let { AccessibilityScreenAgent.openUrlInBrowser(applicationContext, it) } ?: false
                    ActionExecResult(
                        ok = ok,
                        method = "OPEN_URL",
                        reasonCode = if (ok) "OK" else "INVALID_OR_FAILED_URL",
                        details = act.url.orEmpty().take(90),
                        durationMs = System.currentTimeMillis() - t0
                    )
                }
                "recheck" -> ActionExecResult(
                    ok = true,
                    method = "RECHECK",
                    reasonCode = "OK",
                    details = "Will re-read fresh screen state on next step"
                )
                "save_memory" -> {
                    val k = act.memoryKey?.ifBlank { act.label } ?: "معلومة"
                    val v = act.text.orEmpty()
                    val ok = if (v.isNotBlank()) {
                        memoryUpdates[k] = v
                        true
                    } else false
                    ActionExecResult(
                        ok = ok,
                        method = "SAVE_MEMORY",
                        reasonCode = if (ok) "OK" else "EMPTY_VALUE",
                        details = "key=$k"
                    )
                }
                "save_secret" -> {
                    val saved = ProSecretsVault.mergeCapturedSecret(
                        context = applicationContext,
                        siteOrPackage = act.secretSite ?: act.url ?: "web",
                        url = act.url.orEmpty(),
                        email = act.secretEmail.orEmpty(),
                        username = act.secretUsername.orEmpty(),
                        password = act.secretPassword.orEmpty(),
                        apiTokenOrKey = act.secretToken ?: act.text.orEmpty(),
                        titleHint = act.secretTitle ?: act.label,
                        category = act.secretCategory ?: SecretEntry.CATEGORY_API_KEY,
                        autoCaptured = false
                    )
                    if (saved != null && !saved.apiTokenOrKey.isNullOrBlank()) {
                        memoryUpdates[saved.title] = saved.apiTokenOrKey
                    }
                    ActionExecResult(
                        ok = saved != null,
                        method = "SAVE_SECRET",
                        reasonCode = if (saved != null) "OK" else "SECRET_SAVE_FAILED",
                        details = "title=${saved?.title.orEmpty()}"
                    )
                }
                "wait_ms" -> {
                    val waitMs = (act.ms ?: 1000L).coerceIn(150L, 4500L)
                    delay(waitMs)
                    ActionExecResult(
                        ok = true,
                        method = "WAIT",
                        reasonCode = "OK",
                        durationMs = waitMs
                    )
                }
                else -> ActionExecResult(
                    ok = false,
                    method = "UNKNOWN",
                    reasonCode = "UNKNOWN_ACTION_TYPE",
                    details = act.type
                )
            }

            ProAiTraceRecorder.recordActionResult(
                context = applicationContext,
                runId = runId,
                step = step,
                action = act,
                targetSnapshot = targetSnap,
                result = execResult
            )

            if (!execResult.ok) anyFailure = true
            val tag = if (execResult.ok) "✓" else "✕"
            val reasonTag = if (!execResult.ok || execResult.reasonCode == "SCREEN_UNCHANGED") {
                " [${execResult.reasonCode}]"
            } else ""
            logs.add("$tag ${act.label.ifBlank { act.type }}$reasonTag")
            TempDiagnosticsInspector.log(
                "PRO_AI_ACT",
                "$tag S$step ${act.type} [${execResult.reasonCode}] ${execResult.method} (${act.label})"
            )
            delay(420L)
        }

        if (memoryUpdates.isNotEmpty()) {
            currentSession = ProAiStorage.updateSessionWorkingMemory(applicationContext, sessionId, memoryUpdates)
        }

        withContext(Dispatchers.Main) {
            frame?.visibility = View.VISIBLE
        }
        return logs.joinToString(" | ") to anyFailure
    }

    override fun onDestroy() {
        isRunning = false
        activeTaskJob?.cancel()
        serviceScope.cancel()
        rootFrame?.let { runCatching { windowManager?.removeView(it) } }
        rootFrame = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "app.nasaqdeck.STOP_AI_ASSISTANT"
        const val EXTRA_START_EXPANDED = "extra_start_expanded"

        @Volatile
        var isRunning: Boolean = false
    }
}
