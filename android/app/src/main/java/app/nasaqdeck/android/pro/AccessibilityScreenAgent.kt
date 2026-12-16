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
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.service.SleepLockAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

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

        withContext(Dispatchers.Main) {
            runCatching {
                val roots = collectTargetRoots(context, service)
                var nextId = 1
                val seenKeys = HashSet<String>()

                for (root in roots) {
                    val rootPkg = root.packageName?.toString().orEmpty()
                    if (rootPkg.isNotBlank() && rootPkg != context.packageName && activePkg == "unknown") {
                        activePkg = rootPkg
                    }
                    traverseNode(
                        node = root,
                        screenW = screenW,
                        screenH = screenH,
                        out = capturedNodes,
                        seenKeys = seenKeys,
                        nextId = { nextId++ },
                        maxNodes = 95
                    )
                }

                // Extract URL or page heading heuristic
                val urlCandidate = capturedNodes.firstOrNull { n ->
                    val vid = n.viewId?.lowercase().orEmpty()
                    val t = n.text.orEmpty()
                    (vid.contains("url") || vid.contains("location") || vid.contains("address")) &&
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
                    n.text?.takeIf { it.isNotBlank() }?.let { "text=\"${it.take(120)}\"" },
                    n.hint?.takeIf { it.isNotBlank() }?.let { "hint=\"${it.take(60)}\"" },
                    n.desc?.takeIf { it.isNotBlank() && it != n.text }?.let { "desc=\"${it.take(80)}\"" },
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
                if (win.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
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
        // Prioritize browser windows first if multiple application windows are present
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
        if (out.size >= maxNodes || depth > 26) return
        if (!node.isVisibleToUser) return

        val rect = Rect()
        node.getBoundsInScreen(rect)
        val clippedOk = rect.width() > 4 && rect.height() > 4 &&
            rect.right > 0 && rect.bottom > 0 &&
            rect.left < screenW && rect.top < screenH

        val text = node.text?.toString()?.trim()?.replace('\n', ' ')
        val desc = node.contentDescription?.toString()?.trim()?.replace('\n', ' ')
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.hintText?.toString()?.trim()?.replace('\n', ' ')
        } else null
        val viewId = node.viewIdResourceName
        val editable = node.isEditable
        val clickable = node.isClickable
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
                        className = node.className?.toString().orEmpty(),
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
        return withTimeoutOrNull(2600L) {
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

                                    val maxW = 820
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
                                    scaled.compress(Bitmap.CompressFormat.JPEG, 66, baos)
                                    scaled.recycle()
                                    Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                                }.getOrNull()
                                if (cont.isActive) cont.resume(b64)
                            }

                            override fun onFailure(errorCode: Int) {
                                TempDiagnosticsInspector.logWarn(
                                    "PRO_AI_SCREENSHOT",
                                    "takeScreenshot failed with errorCode=$errorCode"
                                )
                                if (cont.isActive) cont.resume(null)
                            }
                        }
                    )
                }.onFailure {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    suspend fun tapNode(context: Context, nodeId: Int): Boolean {
        val service = SleepLockAccessibilityService.instance ?: return false
        val snap = lastNodes[nodeId] ?: return false

        // For browsers/WebViews, gesture tap at center coordinates is far more reliable on HTML links/buttons
        val preferGesture = snap.pkg in browserPackages || snap.className.contains("WebView", ignoreCase = true)
        if (!preferGesture) {
            val clickedNative = withContext(Dispatchers.Main) {
                val live = findLiveNodeMatching(context, service, snap)
                if (live != null && live.isClickable) {
                    live.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } else false
            }
            if (clickedNative) return true
        }
        return tapAbsolute(service, snap.centerX, snap.centerY)
    }

    suspend fun tapNormalized(xNorm: Float, yNorm: Float): Boolean {
        val service = SleepLockAccessibilityService.instance ?: return false
        val x = (xNorm.coerceIn(0.01f, 0.99f)) * lastScreenWidth
        val y = (yNorm.coerceIn(0.01f, 0.99f)) * lastScreenHeight
        return tapAbsolute(service, x, y)
    }

    private suspend fun tapAbsolute(
        service: SleepLockAccessibilityService,
        x: Float,
        y: Float
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val path = Path().apply { moveTo(x, y) }
                val stroke = GestureDescription.StrokeDescription(path, 0L, 90L)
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

    suspend fun fillNode(
        context: Context,
        nodeId: Int,
        text: String,
        submitAfter: Boolean = false
    ): Boolean {
        val service = SleepLockAccessibilityService.instance ?: return false
        val snap = lastNodes[nodeId] ?: return false

        // Tap first to focus web/native input cleanly
        tapAbsolute(service, snap.centerX, snap.centerY)
        delay(220L)

        var filled = withContext(Dispatchers.Main) {
            val target = findLiveEditableOrMatching(context, service, snap) ?: return@withContext false
            runCatching { target.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return@withContext true
            }
            // Clipboard paste fallback (works on Chromium WebView inputs where ACTION_SET_TEXT is ignored)
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("NasaqProAI", text))
            // Select existing text if possible then paste
            val selArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, snap.text?.length ?: 0)
            }
            runCatching { target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs) }
            target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }

        if (filled && submitAfter) {
            delay(180L)
            withContext(Dispatchers.Main) {
                val target = findLiveEditableOrMatching(context, service, snap)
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
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false

        val w = lastScreenWidth.toFloat()
        val h = lastScreenHeight.toFloat()
        val (sx, sy, ex, ey) = when (direction.lowercase()) {
            "up" -> listOf(w * 0.5f, h * 0.30f, w * 0.5f, h * 0.75f)
            "left" -> listOf(w * 0.25f, h * 0.5f, w * 0.80f, h * 0.5f)
            "right" -> listOf(w * 0.80f, h * 0.5f, w * 0.25f, h * 0.5f)
            else -> listOf(w * 0.5f, h * 0.75f, w * 0.5f, h * 0.28f) // down
        }

        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val path = Path().apply {
                    moveTo(sx, sy)
                    lineTo(ex, ey)
                }
                val stroke = GestureDescription.StrokeDescription(path, 0L, 340L)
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
        var bestDist = Int.MAX_VALUE
        val r = Rect()

        fun search(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 26) return
            node.getBoundsInScreen(r)
            val dx = kotlin.math.abs(r.centerX() - snap.centerX.toInt())
            val dy = kotlin.math.abs(r.centerY() - snap.centerY.toInt())
            val dist = dx + dy
            if (dist < 42 && dist < bestDist) {
                bestDist = dist
                best = node
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                search(child, depth + 1)
            }
        }

        roots.forEach { search(it, 0) }
        return best
    }

    private fun findLiveEditableOrMatching(
        context: Context,
        service: SleepLockAccessibilityService,
        snap: ScreenNodeSnapshot
    ): AccessibilityNodeInfo? {
        val roots = collectTargetRoots(context, service)
        // Prefer currently focused input node first
        for (root in roots) {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable) return focused
        }
        val byBounds = findLiveNodeMatching(context, service, snap)
        if (byBounds != null && byBounds.isEditable) return byBounds

        // Find nearest editable node
        var bestEditable: AccessibilityNodeInfo? = null
        var bestDist = Int.MAX_VALUE
        val r = Rect()
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 26) return
            if (node.isEditable && node.isVisibleToUser) {
                node.getBoundsInScreen(r)
                val dist = kotlin.math.abs(r.centerX() - snap.centerX.toInt()) +
                    kotlin.math.abs(r.centerY() - snap.centerY.toInt())
                if (dist < bestDist) {
                    bestDist = dist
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
