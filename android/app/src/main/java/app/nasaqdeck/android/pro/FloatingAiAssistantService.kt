package app.nasaqdeck.android.pro

import android.app.Service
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
    private var orbX = 28
    private var orbY = 260
    private var chatX = 20
    private var chatY = 110

    private var lastScreenCapture: ScreenCaptureResult? = null
    private var currentSession: ProAiSession? = null
    private var activeTaskJob: Job? = null
    private var isBusy = false
    private var showSessionPicker = false

    // Expanded panel views
    private var statusBadgeView: TextView? = null
    private var messagesContainer: LinearLayout? = null
    private var messagesScroll: ScrollView? = null
    private var sessionBarContainer: LinearLayout? = null
    private var autoExecToggleView: TextView? = null
    private var stopJobButton: TextView? = null
    private var inputField: EditText? = null
    private var sendButton: TextView? = null
    private var sessionTitleButton: TextView? = null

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
            .setContentText("اضغط على الدائرة العائمة لقراءة الشاشة والتحكم عبر Gemini")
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

    private fun renderCollapsedOrb() {
        val frame = rootFrame ?: return
        val params = windowParams ?: return
        isExpanded = false
        showSessionPicker = false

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
            setStroke(dp(2), Color.parseColor(if (isBusy) "#E8C988" else "#14B8A6"))
        }

        val orbView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = orbBg
            elevation = dp(8).toFloat()
            layoutParams = FrameLayout.LayoutParams(orbSize, orbSize)
        }

        val iconText = TextView(this).apply {
            text = if (isBusy) "⏳" else "✦ AI"
            setTextColor(Color.parseColor(if (isBusy) "#E8C988" else "#5EEAD4"))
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
                        scanAndOpenChat()
                    }
                    true
                }
                else -> false
            }
        }

        frame.addView(orbView)
    }

    private fun scanAndOpenChat() {
        serviceScope.launch {
            val frame = rootFrame
            // Hide our own overlay briefly so Accessibility & Screenshot read the browser/app underneath cleanly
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
        if (isBusy) return
        serviceScope.launch {
            statusBadgeView?.text = "جاري فحص الشاشة الحالية..."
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

    private fun renderExpandedChatWindow() {
        val frame = rootFrame ?: return
        val params = windowParams ?: return
        isExpanded = true

        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val targetW = minOf((screenW * 0.92f).toInt(), dp(365))
        val targetH = minOf((screenH * 0.56f).toInt(), dp(470))

        frame.removeAllViews()
        params.width = targetW
        params.height = targetH
        // Clear FLAG_NOT_FOCUSABLE so keyboard opens for EditText!
        params.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        params.x = chatX.coerceIn(0, (screenW - targetW).coerceAtLeast(0))
        params.y = chatY.coerceIn(40, (screenH - targetH).coerceAtLeast(40))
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
        }

        // 1. Draggable Top Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setBackgroundColor(Color.parseColor("#FF111C31"))
        }

        var dragStartX = 0
        var dragStartY = 0
        var dragTouchX = 0f
        var dragTouchY = 0f
        header.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartX = params.x
                    dragStartY = params.y
                    dragTouchX = ev.rawX
                    dragTouchY = ev.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = (dragStartX + (ev.rawX - dragTouchX).toInt()).coerceAtLeast(0)
                    params.y = (dragStartY + (ev.rawY - dragTouchY).toInt()).coerceAtLeast(30)
                    chatX = params.x
                    chatY = params.y
                    runCatching { windowManager?.updateViewLayout(frame, params) }
                    true
                }
                else -> true
            }
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val sesBtn = TextView(this).apply {
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F1F5F9"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener {
                showSessionPicker = !showSessionPicker
                refreshSessionPickerBar()
            }
        }
        sessionTitleButton = sesBtn

        val statusTv = TextView(this).apply {
            textSize = 10.5f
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

        val scanBtn = makeHeaderActionButton("👁 مسح", "#14B8A6") { rescanScreenWhileOpen() }
        val minBtn = makeHeaderActionButton("—", "#E8C988") { renderCollapsedOrb() }
        val closeBtn = makeHeaderActionButton("✕", "#F87171") { stopSelf() }

        header.addView(titleCol)
        header.addView(scanBtn)
        header.addView(minBtn)
        header.addView(closeBtn)
        rootCol.addView(header)

        // 2. Collapsible Session Switcher Bar (stays in same conversation by default)
        val sesBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setBackgroundColor(Color.parseColor("#FF0F172A"))
        }
        sessionBarContainer = sesBar
        rootCol.addView(sesBar)

        // 3. Scrollable Messages Container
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

        // 4. Control strip (Auto-Execute toggle + Stop button)
        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setBackgroundColor(Color.parseColor("#FF0D1526"))
        }

        val autoToggle = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener {
                val next = !ProAiStorage.isAutoExecute(applicationContext)
                ProAiStorage.setAutoExecute(applicationContext, next)
                refreshControlRow()
            }
        }
        autoExecToggleView = autoToggle

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }

        val stopBtn = TextView(this).apply {
            text = "⏹ إيقاف التنفيذ"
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
                activeTaskJob?.cancel()
                isBusy = false
                refreshControlRow()
                statusBadgeView?.text = "تم إيقاف التنفيذ يدوياً."
            }
        }
        stopJobButton = stopBtn

        ctrlRow.addView(autoToggle)
        ctrlRow.addView(spacer)
        ctrlRow.addView(stopBtn)
        rootCol.addView(ctrlRow)

        // 5. Input Row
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
            hint = "اكتب ما يفعله Gemini في هذه الصفحة..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 12.5f
            background = etBg
            setPadding(dp(10), dp(8), dp(10), dp(8))
            maxLines = 3
            isFocusable = true
            isFocusableInTouchMode = true
            imeOptions = EditorInfo.IME_ACTION_SEND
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
        renderMessagesList()
    }

    private fun makeHeaderActionButton(label: String, colorHex: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.parseColor(colorHex))
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { onClick() }
        }
    }

    private fun refreshChatStatusAndHeader() {
        val session = currentSession ?: ProAiStorage.getOrCreateActiveSession(applicationContext)
        currentSession = session
        sessionTitleButton?.text = "✦ ${session.title} ▾"

        val cap = lastScreenCapture
        statusBadgeView?.apply {
            if (cap == null) {
                text = "اضغط 👁 مسح لقراءة الشاشة"
                setTextColor(Color.parseColor("#94A3B8"))
            } else if (!cap.accessibilityConnected) {
                text = "⚠ فعّل إمكانية الوصول لقراءة الشاشة (اضغط هنا)"
                setTextColor(Color.parseColor("#FBBF24"))
            } else {
                val appShort = cap.packageName.substringAfterLast('.').ifBlank { "الشاشة" }
                val shotBadge = if (cap.screenshotBase64 != null) " + لقطة ✓" else ""
                val titlePart = cap.pageTitleOrUrl?.take(26)?.let { " · $it" }.orEmpty()
                text = "👁 $appShort (${cap.nodes.size} عنصراً$shotBadge)$titlePart"
                setTextColor(Color.parseColor("#34D399"))
            }
        }
    }

    private fun refreshControlRow() {
        val auto = ProAiStorage.isAutoExecute(applicationContext)
        autoExecToggleView?.apply {
            text = if (auto) "⚡ تنفيذ تلقائي: مفعّل" else "✋ تنفيذ بعد التأكيد"
            setTextColor(Color.parseColor(if (auto) "#5EEAD4" else "#E8C988"))
        }
        stopJobButton?.visibility = if (isBusy) View.VISIBLE else View.GONE
        sendButton?.alpha = if (isBusy) 0.5f else 1f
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
                    "تم مسح الشاشة الحالية — اكتب ما تريد (مثل: «أنشئ مستودع جديد باسم كذا»، «املأ الفراغات»، أو «حل الخطأ الظاهر في الصفحة»).\n" +
                    "ستبقى هذه المحادثة مفتوحة معك حتى عند الانتقال بين الصفحات!"
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 12f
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
                ).apply {
                    bottomMargin = dp(8)
                }
                gravity = if (isUser) Gravity.START else Gravity.END
            }

            val bubble = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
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

            if (!m.screenContextLabel.isNullOrBlank()) {
                val ctxTv = TextView(this).apply {
                    text = "📍 ${m.screenContextLabel}"
                    textSize = 10f
                    setTextColor(Color.parseColor("#94A3B8"))
                }
                bubble.addView(ctxTv)
            }

            val bodyTv = TextView(this).apply {
                text = m.text
                textSize = 12.5f
                setTextColor(Color.parseColor("#F1F5F9"))
            }
            bubble.addView(bodyTv)

            if (!isUser && m.actions.isNotEmpty()) {
                val actSummary = TextView(this).apply {
                    text = m.actions.joinToString(" • ") { it.label.ifBlank { it.type } }
                    textSize = 10.5f
                    setTextColor(Color.parseColor("#E8C988"))
                    setPadding(0, dp(4), 0, 0)
                }
                bubble.addView(actSummary)

                if (!m.executionLog.isNullOrBlank()) {
                    val logTv = TextView(this).apply {
                        text = m.executionLog
                        textSize = 10.5f
                        setTextColor(Color.parseColor("#34D399"))
                        setPadding(0, dp(3), 0, 0)
                    }
                    bubble.addView(logTv)
                } else if (!isBusy) {
                    val runBtn = TextView(this).apply {
                        text = "▶ تنفيذ (${m.actions.size}) خطوة على الشاشة"
                        textSize = 11f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(Color.parseColor("#042F2E"))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor("#14B8A6"))
                            cornerRadius = dp(8).toFloat()
                        }
                        setPadding(dp(10), dp(5), dp(10), dp(5))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = dp(6) }
                        setOnClickListener {
                            executeMessageActionsManually(m)
                        }
                    }
                    bubble.addView(runBtn)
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
        if (isBusy) return
        val prompt = inputField?.text?.toString()?.trim().orEmpty()
        if (prompt.isBlank()) return

        val apiKey = ProAiStorage.getApiKey(applicationContext)
        if (apiKey.isBlank()) {
            val session = currentSession ?: ProAiStorage.getOrCreateActiveSession(applicationContext)
            currentSession = ProAiStorage.appendMessageToSession(
                applicationContext,
                session.id,
                ProAiMessage(
                    role = "assistant",
                    text = "⚠ لم يتم حفظ مفتاح Gemini API بعد. افتح تبويب «الذكي Pro» في تطبيق نَسَق دِك وأضف المفتاح أولاً."
                )
            )
            renderMessagesList()
            return
        }

        inputField?.setText("")
        val session = currentSession ?: ProAiStorage.getOrCreateActiveSession(applicationContext)
        val screenLabel = lastScreenCapture?.let {
            val app = it.packageName.substringAfterLast('.')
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
            runGeminiAndActionLoop(
                sessionId = session.id,
                initialHistory = historyBefore,
                instruction = prompt
            )
        }
    }

    private fun executeMessageActionsManually(msg: ProAiMessage) {
        if (isBusy || msg.actions.isEmpty()) return
        val session = currentSession ?: return
        activeTaskJob?.cancel()
        activeTaskJob = serviceScope.launch {
            isBusy = true
            refreshControlRow()
            val log = executeActionsWithHiddenOverlay(msg.actions)
            ProAiStorage.updateLastAssistantExecutionLog(applicationContext, session.id, msg.id, log)
            currentSession = ProAiStorage.getOrCreateActiveSession(applicationContext)
            // Re-scan updated screen
            rootFrame?.visibility = View.GONE
            delay(650L)
            lastScreenCapture = AccessibilityScreenAgent.captureScreen(
                applicationContext,
                includeScreenshot = ProAiStorage.isIncludeScreenshot(applicationContext)
            )
            rootFrame?.visibility = View.VISIBLE
            isBusy = false
            refreshControlRow()
            refreshChatStatusAndHeader()
            renderMessagesList()
        }
    }

    private suspend fun runGeminiAndActionLoop(
        sessionId: String,
        initialHistory: List<ProAiMessage>,
        instruction: String
    ) {
        isBusy = true
        refreshControlRow()
        statusBadgeView?.text = "✦ جاري تحليل الشاشة والتواصل مع Gemini..."

        val apiKey = ProAiStorage.getApiKey(applicationContext)
        val model = ProAiStorage.getSelectedModel(applicationContext)
        var step = 0
        val maxSteps = 5
        var workingHistory = initialHistory

        try {
            while (step < maxSteps) {
                var screen = lastScreenCapture
                if (screen == null || step > 0) {
                    rootFrame?.visibility = View.GONE
                    delay(if (step > 0) 900L else 230L)
                    screen = AccessibilityScreenAgent.captureScreen(
                        applicationContext,
                        includeScreenshot = ProAiStorage.isIncludeScreenshot(applicationContext)
                    )
                    lastScreenCapture = screen
                    rootFrame?.visibility = View.VISIBLE
                    refreshChatStatusAndHeader()
                }

                val response = ProGeminiClient.sendTurn(
                    apiKey = apiKey,
                    preferredModel = model,
                    history = workingHistory,
                    userInstruction = instruction,
                    screen = screen,
                    isContinuationStep = step > 0
                )

                if (!response.ok) {
                    currentSession = ProAiStorage.appendMessageToSession(
                        applicationContext,
                        sessionId,
                        ProAiMessage(
                            role = "assistant",
                            text = "تعذر الحصول على رد من Gemini: ${response.errorMessage ?: "خطأ غير معروف"}"
                        )
                    )
                    renderMessagesList()
                    break
                }

                val assistantMsg = ProAiMessage(
                    role = "assistant",
                    text = response.replyText,
                    actions = response.actions
                )
                currentSession = ProAiStorage.appendMessageToSession(
                    applicationContext,
                    sessionId,
                    assistantMsg
                )
                workingHistory = currentSession?.messages.orEmpty()
                renderMessagesList()

                if (response.actions.isEmpty()) {
                    break
                }

                if (!ProAiStorage.isAutoExecute(applicationContext)) {
                    statusBadgeView?.text = "بانتظار موافقتك لتنفيذ (${response.actions.size}) خطوة"
                    break
                }

                if (!AccessibilityScreenAgent.isServiceConnected()) {
                    ProAiStorage.updateLastAssistantExecutionLog(
                        applicationContext,
                        sessionId,
                        assistantMsg.id,
                        "⚠ تعذر التنفيذ: خدمة إمكانية الوصول غير مفعّلة"
                    )
                    currentSession = ProAiStorage.getOrCreateActiveSession(applicationContext)
                    renderMessagesList()
                    break
                }

                statusBadgeView?.text = "⚡ جاري تنفيذ (${response.actions.size}) إجراء..."
                val execLog = executeActionsWithHiddenOverlay(response.actions)
                ProAiStorage.updateLastAssistantExecutionLog(applicationContext, sessionId, assistantMsg.id, execLog)
                currentSession = ProAiStorage.getOrCreateActiveSession(applicationContext)
                workingHistory = currentSession?.messages.orEmpty()
                renderMessagesList()

                if (!response.wantsContinueAfter) {
                    // Refresh screen capture once more after actions so next user message sees new screen
                    rootFrame?.visibility = View.GONE
                    delay(750L)
                    lastScreenCapture = AccessibilityScreenAgent.captureScreen(
                        applicationContext,
                        includeScreenshot = ProAiStorage.isIncludeScreenshot(applicationContext)
                    )
                    rootFrame?.visibility = View.VISIBLE
                    refreshChatStatusAndHeader()
                    break
                }

                step++
            }
        } finally {
            withContext(Dispatchers.Main) {
                rootFrame?.visibility = View.VISIBLE
                isBusy = false
                refreshControlRow()
                refreshChatStatusAndHeader()
            }
        }
    }

    private suspend fun executeActionsWithHiddenOverlay(actions: List<ProAiAction>): String {
        val frame = rootFrame
        withContext(Dispatchers.Main) {
            frame?.visibility = View.GONE
        }
        delay(220L)

        val logs = mutableListOf<String>()
        for (act in actions) {
            val ok = when (act.type.lowercase()) {
                "tap_node" -> {
                    val nid = act.nodeId ?: -1
                    AccessibilityScreenAgent.tapNode(applicationContext, nid)
                }
                "tap_xy" -> {
                    val x = act.x ?: 0.5f
                    val y = act.y ?: 0.5f
                    AccessibilityScreenAgent.tapNormalized(x, y)
                }
                "fill_node" -> {
                    val nid = act.nodeId ?: -1
                    val txt = act.text.orEmpty()
                    AccessibilityScreenAgent.fillNode(applicationContext, nid, txt, act.submit)
                }
                "scroll" -> {
                    AccessibilityScreenAgent.scrollScreen(act.direction ?: "down")
                }
                "press_back" -> {
                    AccessibilityScreenAgent.pressBack()
                }
                "open_url" -> {
                    act.url?.let { AccessibilityScreenAgent.openUrlInBrowser(applicationContext, it) } ?: false
                }
                "wait_ms" -> {
                    delay((act.ms ?: 900L).coerceIn(150L, 4000L))
                    true
                }
                else -> false
            }
            val tag = if (ok) "✓" else "✕"
            logs.add("$tag ${act.label.ifBlank { act.type }}")
            TempDiagnosticsInspector.log("PRO_AI_ACT", "$tag ${act.type} (${act.label})")
            delay(420L)
        }

        withContext(Dispatchers.Main) {
            frame?.visibility = View.VISIBLE
        }
        return logs.joinToString(" | ")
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
