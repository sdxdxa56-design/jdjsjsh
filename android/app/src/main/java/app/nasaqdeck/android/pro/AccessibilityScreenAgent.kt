package app.nasaqdeck.android.pro

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.service.SleepLockAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.math.abs

data class ScreenNodeSnapshot(
    val id: Int,
    val pkg: String,
    val className: String,
    val viewId: String?,
    val text: String?,
    val desc: String?,
    val hint: String?,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checked: Boolean?
) {
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
    val area: Int get() = ((right - left).coerceAtLeast(0)) * ((bottom - top).coerceAtLeast(0))
}

data class ScreenCaptureResult(
    val packageName: String,
    val pageTitleOrUrl: String?,
    val nodes: List<ScreenNodeSnapshot>,
    val formattedTree: String,
    val screenshotBase64: String?,
    val screenWidth: Int,
    val screenHeight: Int,
    val accessibilityConnected: Boolean,
    val error: String? = null
)

object AccessibilityScreenAgent {
    @Volatile
    private var lastNodes: Map<Int, ScreenNodeSnapshot> = emptyMap()

    @Volatile
    private var lastScreenWidth: Int = 1080

    @Volatile
    private var lastScreenHeight: Int = 2400

    @Volatile
    private var lastBrowserPackage: String? = null

    @Volatile
    private var lastScreenshotAtMs: Long = 0L

    private val browserPackages = setOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "org.mozilla.firefox",
        "com.microsoft.emmx",
        "com.brave.browser",
        "com.opera.browser",
        "com.sec.android.app.sbrowser",
        "com.mi.globalbrowser",
        "com.android.browser",
        "com.kiwibrowser.browser",
        "mark.via.gp"
    )

    fun isServiceConnected(): Boolean = SleepLockAccessibilityService.instance != null

    suspend fun captureScreen(
        context: Context,
        includeScreenshot: Boolean = true
    ): ScreenCaptureResult {
        val service = SleepLockAccessibilityService.instance
        val (screenW, screenH) = getScreenSize(context)
        lastScreenWidth = screenW
        lastScreenHeight = screenH

        if (service == null) {
            return ScreenCaptureResult(
                packageName = "unknown",
                pageTitleOrUrl = null,
                nodes = emptyList(),
                formattedTree = "خدمة إمكانية الوصول غير مفعّلة حالياً.",
                screenshotBase64 = null,
                screenWidth = screenW,
                screenHeight = screenH,
                accessibilityConnected = false,
                error = "الرجاء تفعيل خدمة إمكانية الوصول لـ نَسَق دِك ليتمكن الذكاء الاصطناعي من قراءة الشاشة والتحكم بها."
            )
        }

        val capturedNodes = mutableListOf<ScreenNodeSnapshot>()
        var activePkg = "unknown"
        var detectedUrlOrTitle: String? = null

        repeat(3) { attempt ->
            capturedNodes.clear()
            activePkg = "unknown"
            detectedUrlOrTitle = null

            withContext(Dispatchers.Main) {
                runCatching {
                    val roots = collectTargetRoots(context, service)
                    var nextId = 1
                    val seenKeys = HashSet<String>()

                    for (root in roots) {
                        val rootPkg = root.packageName?.toString().orEmpty()
                        if (rootPkg.isNotBlank() && rootPkg != context.packageName && activePkg == "unknown") {
                            activePkg = rootPkg
                            if (rootPkg in browserPackages) {
                                lastBrowserPackage = rootPkg
                            }
                        }
                        traverseNode(
                            node = root,
                            screenW = screenW,
                            screenH = screenH,
                            out = capturedNodes,
                            seenKeys = seenKeys,
                            nextId = { nextId++ },
                            maxNodes = 175
                        )
                    }

                    val urlCandidate = capturedNodes.firstOrNull { n ->
                        val vid = n.viewId?.lowercase().orEmpty()
                        val t = n.text.orEmpty()
                        (vid.contains("url") || vid.contains("location") || vid.contains("address") || vid.contains("omnibox")) &&
                            t.isNotBlank()
                    }?.text
                    val titleCandidate = capturedNodes.firstOrNull { n ->
                        !n.text.isNullOrBlank() && n.text.length in 3..80 && !n.editable
                    }?.text
                    detectedUrlOrTitle = urlCandidate ?: titleCandidate
                }.onFailure { err ->
                    TempDiagnosticsInspector.logError("PRO_AI_SCAN", "Error traversing accessibility tree", err)
                }
            }

            if (capturedNodes.isNotEmpty() && activePkg != "unknown") return@repeat
            if (attempt < 2) delay(320L)
        }

        lastNodes = capturedNodes.associateBy { it.id }

        val formatted = buildString {
            appendLine("ActiveApp: $activePkg")
            if (!detectedUrlOrTitle.isNullOrBlank()) {
                appendLine("HeaderOrUrl: $detectedUrlOrTitle")
            }
            appendLine("ScreenPx: ${screenW}x${screenH}")
            appendLine("VisibleElements (${capturedNodes.size}):")
            for (n in capturedNodes) {
                val flags = buildList {
                    if (n.editable) add("INPUT")
                    if (n.clickable) add("CLICKABLE")
                    if (n.scrollable) add("SCROLLABLE")
                    if (n.checked != null) add(if (n.checked) "CHECKED" else "UNCHECKED")
                }.joinToString(",")
                val label = listOfNotNull(
                    n.text?.takeIf { it.isNotBlank() }?.let { "text=\"${it.take(140)}\"" },
                    n.hint?.takeIf { it.isNotBlank() }?.let { "hint=\"${it.take(70)}\"" },
                    n.desc?.takeIf { it.isNotBlank() && it != n.text }?.let { "desc=\"${it.take(90)}\"" },
                    n.viewId?.substringAfterLast('/')?.takeIf { it.isNotBlank() }?.let { "id=$it" }
                ).joinToString(" ")
                val shortCls = n.className.substringAfterLast('.')
                appendLine("[#${n.id}] ($shortCls${if (flags.isNotBlank()) " $flags" else ""}) $label rect=(${n.left},${n.top},${n.right},${n.bottom})")
            }
        }

        val screenshotB64 = if (includeScreenshot && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            takeScreenshotBase64(context, service)
        } else {
            null
        }

        TempDiagnosticsInspector.log(
            "PRO_AI_SCAN",
            "Scanned pkg=$activePkg nodes=${capturedNodes.size} hasScreenshot=${screenshotB64 != null}"
        )

        return ScreenCaptureResult(
            packageName = activePkg,
            pageTitleOrUrl = detectedUrlOrTitle,
            nodes = capturedNodes,
            formattedTree = formatted,
            screenshotBase64 = screenshotB64,
            screenWidth = screenW,
            screenHeight = screenH,
            accessibilityConnected = true
        )
    }

    private fun isIgnoredPackage(context: Context, pkg: String): Boolean {
        if (pkg.isBlank()) return true
        if (pkg == context.packageName) return true
        if (pkg == "com.android.systemui") return true
        val lower = pkg.lowercase()
        return lower.contains("inputmethod") ||
            lower.contains("gboard") ||
            lower.contains("swiftkey") ||
            lower.contains("honeyboard") ||
            lower.contains("keyboard")
    }

    private fun collectTargetRoots(
        context: Context,
        service: SleepLockAccessibilityService
    ): List<AccessibilityNodeInfo> {
        val appRoots = mutableListOf<AccessibilityNodeInfo>()
        runCatching {
            val windows = service.windows
            for (win in windows) {
                if (win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                val root = win.root ?: continue
                val pkg = root.packageName?.toString().orEmpty()
                if (isIgnoredPackage(context, pkg)) continue
                if (appRoots.none { it == root }) {
                    appRoots.add(root)
                }
            }
        }
        val active = service.rootInActiveWindow
        if (active != null) {
            val pkg = active.packageName?.toString().orEmpty()
            if (!isIgnoredPackage(context, pkg) && appRoots.none { it == active }) {
                appRoots.add(0, active)
            }
        }
        return appRoots.sortedByDescending { root ->
            val pkg = root.packageName?.toString().orEmpty()
            if (pkg in browserPackages) 2 else 1
        }
    }

    private fun traverseNode(
        node: AccessibilityNodeInfo,
        screenW: Int,
        screenH: Int,
        out: MutableList<ScreenNodeSnapshot>,
        seenKeys: MutableSet<String>,
        nextId: () -> Int,
        maxNodes: Int,
        depth: Int = 0
    ) {
        if (out.size >= maxNodes || depth > 30) return
        if (!node.isVisibleToUser) return

        val rect = Rect()
        node.getBoundsInScreen(rect)
        val clippedOk = rect.width() > 3 && rect.height() > 3 &&
            rect.right > 0 && rect.bottom > 0 &&
            rect.left < screenW && rect.top < screenH

        val text = node.text?.toString()?.trim()?.replace('\n', ' ')
        val desc = node.contentDescription?.toString()?.trim()?.replace('\n', ' ')
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.hintText?.toString()?.trim()?.replace('\n', ' ')
        } else null
        val viewId = node.viewIdResourceName
        val clsName = node.className?.toString().orEmpty()
        val editable = node.isEditable || clsName.contains("EditText", ignoreCase = true)
        val isInteractiveRole = clsName.contains("Button", ignoreCase = true) ||
            clsName.contains("CheckBox", ignoreCase = true) ||
            clsName.contains("Switch", ignoreCase = true) ||
            clsName.contains("Spinner", ignoreCase = true) ||
            clsName.contains("Tab", ignoreCase = true)
        val clickable = node.isClickable || (isInteractiveRole && node.isEnabled)
        val scrollable = node.isScrollable
        val checked = if (node.isCheckable) node.isChecked else null

        val meaningful = clippedOk && (
            !text.isNullOrBlank() ||
                !desc.isNullOrBlank() ||
                !hint.isNullOrBlank() ||
                editable ||
                (clickable && rect.width() < screenW * 0.96f)
            )

        if (meaningful) {
            val key = "${rect.left}:${rect.top}:${rect.right}:${rect.bottom}:${text.orEmpty()}:${desc.orEmpty()}:$editable"
            if (seenKeys.add(key)) {
                out.add(
                    ScreenNodeSnapshot(
                        id = nextId(),
                        pkg = node.packageName?.toString().orEmpty(),
                        className = clsName,
                        viewId = viewId,
                        text = text,
                        desc = desc,
                        hint = hint,
                        left = rect.left.coerceAtLeast(0),
                        top = rect.top.coerceAtLeast(0),
                        right = rect.right.coerceAtMost(screenW),
                        bottom = rect.bottom.coerceAtMost(screenH),
                        clickable = clickable,
                        editable = editable,
                        scrollable = scrollable,
                        checked = checked
                    )
                )
            }
        }

        val count = node.childCount
        for (i in 0 until count) {
            if (out.size >= maxNodes) break
            val child = node.getChild(i) ?: continue
            traverseNode(child, screenW, screenH, out, seenKeys, nextId, maxNodes, depth + 1)
        }
    }

    private suspend fun takeScreenshotBase64(
        context: Context,
        service: SleepLockAccessibilityService
    ): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null

        val elapsed = System.currentTimeMillis() - lastScreenshotAtMs
        if (elapsed in 0..1080L) {
            delay(1100L - elapsed)
        }

        val firstAttempt = singleScreenshotAttempt(context, service)
        if (firstAttempt.first != null) return firstAttempt.first

        // Retry once after cooldown on INTERVAL_TIME_SHORT (3) or transient internal error (1)
        if (firstAttempt.second == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT ||
            firstAttempt.second == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR
        ) {
            delay(1120L)
            return singleScreenshotAttempt(context, service).first
        }
        return null
    }

    private suspend fun singleScreenshotAttempt(
        context: Context,
        service: SleepLockAccessibilityService
    ): Pair<String?, Int?> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null to null
        lastScreenshotAtMs = System.currentTimeMillis()
        return withTimeoutOrNull(2800L) {
            suspendCancellableCoroutine { cont ->
                runCatching {
                    service.takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        context.mainExecutor,
                        object : AccessibilityService.TakeScreenshotCallback {
                            override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                                val b64 = runCatching {
                                    val hwBuffer = screenshot.hardwareBuffer
                                    val rawBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, screenshot.colorSpace)
                                    hwBuffer.close()
                                    if (rawBitmap == null) return@runCatching null
                                    val softBitmap = rawBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                    rawBitmap.recycle()

                                    val maxW = 860
                                    val scaled = if (softBitmap.width > maxW) {
                                        val ratio = maxW.toFloat() / softBitmap.width.toFloat()
                                        val targetH = (softBitmap.height * ratio).toInt().coerceAtLeast(1)
                                        Bitmap.createScaledBitmap(softBitmap, maxW, targetH, true).also {
                                            softBitmap.recycle()
                                        }
                                    } else {
                                        softBitmap
                                    }

                                    val baos = ByteArrayOutputStream()
                                    scaled.compress(Bitmap.CompressFormat.JPEG, 70, baos)
                                    scaled.recycle()
                                    Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                                }.getOrNull()
                                if (cont.isActive) cont.resume(b64 to null)
                            }

                            override fun onFailure(errorCode: Int) {
                                TempDiagnosticsInspector.logWarn(
                                    "PRO_AI_SCREENSHOT",
                                    "takeScreenshot failed with errorCode=$errorCode"
                                )
                                if (cont.isActive) cont.resume(null to errorCode)
                            }
                        }
                    )
                }.onFailure {
                    if (cont.isActive) cont.resume(null to -1)
                }
            }
        } ?: (null to -1)
    }

    suspend fun tapNode(context: Context, nodeId: Int): Boolean {
        val service = SleepLockAccessibilityService.instance ?: return false
        val snap = lastNodes[nodeId] ?: return false

        val isWeb = snap.pkg in browserPackages || snap.className.contains("WebView", ignoreCase = true)
        if (!isWeb) {
            val clickedNative = withContext(Dispatchers.Main) {
                val live = findLiveNodeMatching(context, service, snap)
                tryClickNodeOrAncestor(live)
            }
            if (clickedNative) return true
        }

        // Dispatch crisp tap gesture at center; fallback to ancestor ACTION_CLICK if cancelled
        val tapped = tapAbsolute(service, snap.centerX, snap.centerY, durationMs = 110L)
        if (tapped) return true

        return withContext(Dispatchers.Main) {
            val live = findLiveNodeMatching(context, service, snap)
            tryClickNodeOrAncestor(live)
        }
    }

    private fun tryClickNodeOrAncestor(node: AccessibilityNodeInfo?): Boolean {
        var cur = node
        var hops = 0
        while (cur != null && hops <= 3) {
            if (cur.isClickable) {
                if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
            cur = cur.parent
            hops++
        }
        return false
    }

    suspend fun tapNormalized(xNorm: Float, yNorm: Float): Boolean {
        val service = SleepLockAccessibilityService.instance ?: return false
        val x = (xNorm.coerceIn(0.01f, 0.99f)) * lastScreenWidth
        val y = (yNorm.coerceIn(0.01f, 0.99f)) * lastScreenHeight
        return tapAbsolute(service, x, y, durationMs = 110L)
    }

    private suspend fun tapAbsolute(
        service: SleepLockAccessibilityService,
        x: Float,
        y: Float,
        durationMs: Long = 105L
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val path = Path().apply { moveTo(x, y) }
                val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                val ok = service.dispatchGesture(
                    gesture,
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                    null
                )
                if (!ok && cont.isActive) cont.resume(false)
            }
        }
    }

    suspend fun fillNodeWithSecret(
        context: Context,
        nodeId: Int,
        secretId: String,
        field: String,
        submitAfter: Boolean = false
    ): Boolean {
        val value = ProSecretsVault.getSecretFieldValue(context, secretId, field) ?: return false
        return fillNode(context, nodeId, value, submitAfter)
    }

    suspend fun fillNode(
        context: Context,
        nodeId: Int,
        text: String,
        submitAfter: Boolean = false
    ): Boolean {
        val service = SleepLockAccessibilityService.instance ?: return false
        val snap = lastNodes[nodeId] ?: return false

        // Grab live node reference BEFORE tap (Android keeps it bound to the DOM element even if Chrome scrolls on keyboard open)
        val preTapTarget = withContext(Dispatchers.Main) {
            findStrictEditableMatching(context, service, snap)
        }

        // Tap precisely inside the target node to focus ONLY this exact field
        tapAbsolute(service, snap.centerX, snap.centerY, durationMs = 95L)
        delay(380L)

        var activeTargetRef: AccessibilityNodeInfo? = null
        val filled = withContext(Dispatchers.Main) {
            val refreshedPre = preTapTarget?.takeIf { runCatching { it.refresh() }.getOrElse { false } }
            val target = refreshedPre ?: findStrictEditableMatching(context, service, snap) ?: return@withContext false
            activeTargetRef = target

            runCatching { target.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
            runCatching { target.performAction(AccessibilityNodeInfo.ACTION_CLICK) }

            // Select existing text so it replaces cleanly instead of appending
            val existingLen = target.text?.length ?: snap.text?.length ?: 0
            if (existingLen > 0) {
                val selArgs = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existingLen)
                }
                runCatching { target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs) }
            }

            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val setOk = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (setOk) {
                target.refresh()
                val after = target.text?.toString().orEmpty()
                if (after == text || (text.isNotEmpty() && after.isNotEmpty() && after != snap.text)) {
                    return@withContext true
                }
            }

            // Clipboard paste fallback (works reliably on React / WebView inputs)
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("NasaqProAI", text))
            if (existingLen > 0) {
                val selArgs = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existingLen)
                }
                runCatching { target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs) }
            }
            target.performAction(AccessibilityNodeInfo.ACTION_PASTE) || setOk
        }

        if (filled && submitAfter) {
            delay(200L)
            withContext(Dispatchers.Main) {
                val target = activeTargetRef?.takeIf { runCatching { it.refresh() }.getOrElse { false } }
                    ?: findStrictEditableMatching(context, service, snap)
                if (target != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching {
                        target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                    }
                }
            }
        }
        return filled
    }

    suspend fun scrollScreen(direction: String): Boolean {
        val service = SleepLockAccessibilityService.instance ?: return false
        val dir = direction.lowercase().trim()

        // 1. Try smooth middle-safe-zone touch swipe first (avoids browser top bar & bottom nav bar)
        val gestureOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val w = lastScreenWidth.toFloat()
            val h = lastScreenHeight.toFloat()
            val (sx, sy, ex, ey) = when (dir) {
                "up" -> listOf(w * 0.5f, h * 0.28f, w * 0.5f, h * 0.76f)
                "left" -> listOf(w * 0.22f, h * 0.5f, w * 0.82f, h * 0.5f)
                "right" -> listOf(w * 0.82f, h * 0.5f, w * 0.22f, h * 0.5f)
                "top" -> listOf(w * 0.5f, h * 0.22f, w * 0.5f, h * 0.86f)
                "bottom" -> listOf(w * 0.5f, h * 0.78f, w * 0.5f, h * 0.16f)
                else -> listOf(w * 0.5f, h * 0.70f, w * 0.5f, h * 0.24f) // down
            }
            dispatchSwipe(service, sx, sy, ex, ey, if (dir == "top" || dir == "bottom") 320L else 480L)
        } else false

        // 2. Also attempt native Accessibility scroll action on the largest scrollable container as reinforcement / fallback
        val actionOk = withContext(Dispatchers.Main) {
            val ctx = service.applicationContext
            val roots = collectTargetRoots(ctx, service)
            val scrollAction = when (dir) {
                "up", "top", "left" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                else -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            }
            var bestScrollNode: AccessibilityNodeInfo? = null
            var bestArea = 0
            val r = Rect()

            fun findScrollable(node: AccessibilityNodeInfo, depth: Int) {
                if (depth > 22) return
                if (node.isScrollable && node.isVisibleToUser) {
                    node.getBoundsInScreen(r)
                    val area = (r.width().coerceAtLeast(0)) * (r.height().coerceAtLeast(0))
                    if (area > bestArea) {
                        bestArea = area
                        bestScrollNode = node
                    }
                }
                for (i in 0 until node.childCount) {
                    val c = node.getChild(i) ?: continue
                    findScrollable(c, depth + 1)
                }
            }
            roots.forEach { findScrollable(it, 0) }
            bestScrollNode?.performAction(scrollAction) ?: false
        }

        return gestureOk || actionOk
    }

    suspend fun scrollUntilText(
        context: Context,
        targetText: String,
        direction: String = "down",
        maxSwipes: Int = 5
    ): Boolean {
        val cleanTarget = targetText.trim()
        if (cleanTarget.isBlank()) return false
        repeat(maxSwipes.coerceIn(1, 7)) {
            val snap = captureScreen(context, includeScreenshot = false)
            val found = snap.nodes.any { n ->
                n.text?.contains(cleanTarget, ignoreCase = true) == true ||
                    n.desc?.contains(cleanTarget, ignoreCase = true) == true ||
                    n.hint?.contains(cleanTarget, ignoreCase = true) == true
            }
            if (found) return true
            scrollScreen(direction)
            delay(450L)
        }
        return false
    }

    private suspend fun dispatchSwipe(
        service: SleepLockAccessibilityService,
        sx: Float,
        sy: Float,
        ex: Float,
        ey: Float,
        durationMs: Long
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val path = Path().apply {
                    moveTo(sx, sy)
                    lineTo(ex, ey)
                }
                val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                val ok = service.dispatchGesture(
                    gesture,
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                    null
                )
                if (!ok && cont.isActive) cont.resume(false)
            }
        }
    }

    suspend fun pressBack(): Boolean {
        val service = SleepLockAccessibilityService.instance ?: return false
        return withContext(Dispatchers.Main) {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        }
    }

    fun openUrlInBrowser(context: Context, url: String): Boolean {
        val normalized = if (url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"
        val browserPkg = lastBrowserPackage
        if (!browserPkg.isNullOrBlank()) {
            val targetedOk = runCatching {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(normalized))
                        .setPackage(browserPkg)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                true
            }.getOrElse { false }
            if (targetedOk) return true
        }
        return runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(normalized)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        }.getOrElse { false }
    }

    private fun findLiveNodeMatching(
        context: Context,
        service: SleepLockAccessibilityService,
        snap: ScreenNodeSnapshot
    ): AccessibilityNodeInfo? {
        val roots = collectTargetRoots(context, service)
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MAX_VALUE
        val r = Rect()

        fun search(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 30) return
            node.getBoundsInScreen(r)
            val dx = abs(r.centerX() - snap.centerX.toInt())
            val dy = abs(r.centerY() - snap.centerY.toInt())
            val dist = dx + dy
            if (dist < 75) {
                var penalty = dist
                if (!snap.viewId.isNullOrBlank() && node.viewIdResourceName == snap.viewId) {
                    penalty -= 30
                }
                if (!snap.text.isNullOrBlank() && node.text?.toString() == snap.text) {
                    penalty -= 20
                }
                if (penalty < bestScore) {
                    bestScore = penalty
                    best = node
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                search(child, depth + 1)
            }
        }

        roots.forEach { search(it, 0) }
        return best
    }

    /**
     * Strict editable matcher anchored to the exact bounds/viewId of [snap].
     * Never steals focus onto an unrelated EditText elsewhere on the screen.
     */
    private fun findStrictEditableMatching(
        context: Context,
        service: SleepLockAccessibilityService,
        snap: ScreenNodeSnapshot
    ): AccessibilityNodeInfo? {
        val roots = collectTargetRoots(context, service)
        val r = Rect()

        // 1. Check focused input if near snap bounds OR aligned in the same X-column after Chrome keyboard scroll
        for (root in roots) {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && (focused.isEditable || focused.className?.toString()?.contains("EditText", true) == true)) {
                focused.getBoundsInScreen(r)
                val dx = abs(r.centerX() - snap.centerX.toInt())
                val dy = abs(r.centerY() - snap.centerY.toInt())
                val dist = dx + dy
                val sameId = !snap.viewId.isNullOrBlank() && focused.viewIdResourceName == snap.viewId
                val focusedHint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) focused.hintText?.toString() else null
                val sameHint = !snap.hint.isNullOrBlank() && focusedHint == snap.hint
                if (dist <= 130 || sameId || sameHint || dx <= 160) return focused
            }
        }

        // 2. Exact bounds + viewId editable node match
        val byBounds = findLiveNodeMatching(context, service, snap)
        if (byBounds != null && (byBounds.isEditable || byBounds.className?.toString()?.contains("EditText", true) == true)) {
            return byBounds
        }

        // 3. Nearest visible editable node matching viewId/hint or within 160px of target node
        var bestEditable: AccessibilityNodeInfo? = null
        var bestDist = 165
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 30) return
            val isEdit = node.isEditable || node.className?.toString()?.contains("EditText", true) == true
            if (isEdit && node.isVisibleToUser) {
                val sameId = !snap.viewId.isNullOrBlank() && node.viewIdResourceName == snap.viewId
                val nodeHint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString() else null
                val sameHint = !snap.hint.isNullOrBlank() && nodeHint == snap.hint
                node.getBoundsInScreen(r)
                val dist = abs(r.centerX() - snap.centerX.toInt()) + abs(r.centerY() - snap.centerY.toInt())
                if (sameId || sameHint || dist < bestDist) {
                    bestDist = if (sameId || sameHint) 0 else dist
                    bestEditable = node
                }
            }
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                walk(c, depth + 1)
            }
        }
        roots.forEach { walk(it, 0) }
        return bestEditable ?: byBounds
    }

    private fun getScreenSize(context: Context): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            @Suppress("DEPRECATION")
            val metrics = DisplayMetrics().also { wm.defaultDisplay.getRealMetrics(it) }
            metrics.widthPixels to metrics.heightPixels
        }
    }
}
