package dev.jpolson.nexuscore.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

data class UiRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)

    fun toAndroidRect(): Rect = Rect(left, top, right, bottom)
}

/**
 * Immutable snapshot of an [AccessibilityNodeInfo]. No Android node references are ever retained
 * across events or returned to callers (§B5).
 */
data class UiNodeSnapshot(
    val index: Int,
    val className: String,
    val viewId: String?,
    val packageName: String,
    val text: String?,
    val contentDescription: String?,
    val boundsInScreen: UiRect,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checked: Boolean,
    val focused: Boolean,
    val enabled: Boolean,
    val children: List<UiNodeSnapshot>
)

data class ScreenTreeSnapshot(
    val activePackage: String?,
    val capturedAtMs: Long,
    val nodes: List<UiNodeSnapshot>,
    val interactiveNodes: List<UiNodeSnapshot>
) {
    /**
     * Compact indexed interactive representation (`[12] Button "Send" ⊙`) bounded for Nano 4's
     * 600-token result slot (§B6), wrapped in `<untrusted>` tags (P0 #5).
     */
    fun toCompactUntrustedPromptBlock(maxLines: Int = 48): String {
        val sb = StringBuilder()
        sb.append("PKG=").append(activePackage ?: "unknown").append('\n')
        val limited = interactiveNodes.take(maxLines)
        for (node in limited) {
            val shortClass = node.className.substringAfterLast('.').ifBlank { "Node" }
            val label = (node.text?.takeIf { it.isNotBlank() }
                ?: node.contentDescription?.takeIf { it.isNotBlank() }
                ?: node.viewId?.substringAfterLast('/')
                ?: "")
                .replace('\n', ' ')
                .take(48)
            val flags = buildString {
                if (node.clickable) append("⊙")
                if (node.editable) append("✎")
                if (node.scrollable) append("↕")
                if (node.checked) append("✓")
            }
            sb.append('[').append(node.index).append("] ")
                .append(shortClass)
            if (label.isNotEmpty()) {
                sb.append(" \"").append(label).append('"')
            }
            if (flags.isNotEmpty()) {
                sb.append(' ').append(flags)
            }
            sb.append('\n')
        }
        if (interactiveNodes.size > maxLines) {
            sb.append("…+").append(interactiveNodes.size - maxLines).append(" more\n")
        }
        return ServiceEventBus.wrapUntrusted("screen_accessibility", sb.toString().trimEnd())
    }
}

sealed interface AccessibilityActionResult {
    data class Success(val detail: String) : AccessibilityActionResult
    data class Rejected(val code: String, val reason: String) : AccessibilityActionResult
    data class Failed(val reason: String) : AccessibilityActionResult
}

/**
 * NEXUS // CORE Accessibility Bridge (§B5 + P0 #3).
 *
 * Security & Stability invariants:
 * - Wraps all operations in `supervisorScope` + `CoroutineExceptionHandler` so no exception
 *   ever crashes or disables the system accessibility binding.
 * - Filters out `dev.jpolson.nexuscore` windows from all tree dumps.
 * - Rejects ANY click, type, scroll, or gesture whose target node belongs to `dev.jpolson.nexuscore`
 *   OR whose bounds/coordinates intersect ANY NEXUS window or HUD overlay (P0 #3 anti-self-approve).
 * - Hosts `TYPE_ACCESSIBILITY_OVERLAY` views when active.
 */
class NexusAccessibilityService : AccessibilityService() {

    private val exceptionHandler = CoroutineExceptionHandler { _, _ ->
        // Never allow uncaught coroutine errors to unbind the AccessibilityService (§B5)
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + exceptionHandler)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { runnable ->
        if (Looper.myLooper() == Looper.getMainLooper()) runnable.run() else mainHandler.post(runnable)
    }
    private val screenshotMutex = Mutex()
    private var debounceJob: Job? = null

    @Volatile
    private var lastSnapshot: ScreenTreeSnapshot? = null

    @Volatile
    private var lastScreenshotAtMs: Long = 0L

    private val attachedOverlays = LinkedHashSet<View>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        // Ignore our own overlay/app events to prevent feedback loops
        if (pkg == applicationContext.packageName) return

        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            type != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
        ) {
            return
        }

        val cls = event.className?.toString()
        debounceJob?.cancel()
        debounceJob = serviceScope.launch {
            delay(EVENT_DEBOUNCE_MS)
            supervisorScope {
                if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                    ServiceEventBus.emit(ServiceEvent.AccessibilityWindowChanged(pkg, cls))
                }
                _activeForegroundPackage.value = pkg
            }
        }
    }

    override fun onInterrupt() {
        // Required override; keep service alive cleanly
    }

    override fun onDestroy() {
        debounceJob?.cancel()
        attachedOverlays.toList().forEach { detachAccessibilityOverlay(it) }
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
        serviceScope.cancel()
        super.onDestroy()
    }

    /**
     * Captures an immutable snapshot of all non-NEXUS interactive windows.
     */
    suspend fun dumpScreenTree(): ScreenTreeSnapshot = withContext(Dispatchers.Main.immediate) {
        supervisorScope {
            val selfPkg = applicationContext.packageName
            val counter = AtomicInteger(0)
            val allRoots = mutableListOf<UiNodeSnapshot>()
            val interactive = mutableListOf<UiNodeSnapshot>()
            var activePkg: String? = null

            val windowList = runCatching { windows }.getOrNull().orEmpty()
            for (win in windowList) {
                val root = runCatching { win.root }.getOrNull() ?: continue
                val rootPkg = root.packageName?.toString().orEmpty()
                if (rootPkg == selfPkg) continue
                if (win.isActive && activePkg == null && rootPkg.isNotBlank()) {
                    activePkg = rootPkg
                }
                val snap = snapshotNodeRecursive(
                    node = root,
                    selfPkg = selfPkg,
                    counter = counter,
                    interactiveOut = interactive,
                    depth = 0
                )
                if (snap != null) {
                    allRoots.add(snap)
                }
            }

            if (allRoots.isEmpty()) {
                val fallbackRoot = runCatching { rootInActiveWindow }.getOrNull()
                if (fallbackRoot != null && fallbackRoot.packageName?.toString() != selfPkg) {
                    activePkg = fallbackRoot.packageName?.toString()
                    val snap = snapshotNodeRecursive(
                        node = fallbackRoot,
                        selfPkg = selfPkg,
                        counter = counter,
                        interactiveOut = interactive,
                        depth = 0
                    )
                    if (snap != null) allRoots.add(snap)
                }
            }

            val result = ScreenTreeSnapshot(
                activePackage = activePkg ?: _activeForegroundPackage.value,
                capturedAtMs = System.currentTimeMillis(),
                nodes = allRoots,
                interactiveNodes = interactive
            )
            lastSnapshot = result
            result
        }
    }

    /**
     * Clicks an element by snapshot index (e.g. `"12"`) or label substring, or coordinates.
     * Strictly rejects any target inside `dev.jpolson.nexuscore` or intersecting NEXUS windows (P0 #3).
     */
    suspend fun performClick(target: String): AccessibilityActionResult = withContext(Dispatchers.Main.immediate) {
        supervisorScope {
            val trimmed = target.trim()
            if (trimmed.isEmpty()) {
                return@supervisorScope AccessibilityActionResult.Failed("Empty click target")
            }

            val nexusBounds = collectSelfWindowBounds()
            val matchedNode = findLiveNodeLocked(trimmed, nexusBounds)
                ?: return@supervisorScope AccessibilityActionResult.Failed("Target '$trimmed' not found or protected")

            val nodePkg = matchedNode.packageName?.toString().orEmpty()
            val nodeRect = Rect().also { matchedNode.getBoundsInScreen(it) }
            if (isSelfOrIntersectsNexus(nodePkg, nodeRect, nexusBounds)) {
                return@supervisorScope AccessibilityActionResult.Rejected(
                    code = "SELF_PACKAGE_GUARD",
                    reason = "Blocked accessibility click targeting NEXUS window/package ($nodePkg)"
                )
            }

            var current: AccessibilityNodeInfo? = matchedNode
            while (current != null) {
                if (current.isClickable) {
                    val curPkg = current.packageName?.toString().orEmpty()
                    val curRect = Rect().also { current.getBoundsInScreen(it) }
                    if (!isSelfOrIntersectsNexus(curPkg, curRect, nexusBounds) &&
                        current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    ) {
                        return@supervisorScope AccessibilityActionResult.Success("Clicked node '$trimmed' in $curPkg")
                    }
                }
                current = current.parent
            }

            // Fallback to coordinate tap at node center if not clickable via AccessibilityAction
            if (!nodeRect.isEmpty) {
                return@supervisorScope dispatchSafeTap(nodeRect.centerX().toFloat(), nodeRect.centerY().toFloat(), nexusBounds)
            }
            AccessibilityActionResult.Failed("Node '$trimmed' not clickable")
        }
    }

    /**
     * Types [text] into a target input node (by snapshot index or label/hint), enforcing P0 #3.
     */
    suspend fun performType(target: String, text: String): AccessibilityActionResult = withContext(Dispatchers.Main.immediate) {
        supervisorScope {
            val nexusBounds = collectSelfWindowBounds()
            val node = findLiveNodeLocked(target.trim(), nexusBounds)
                ?: return@supervisorScope AccessibilityActionResult.Failed("Editable target '$target' not found")

            val nodePkg = node.packageName?.toString().orEmpty()
            val nodeRect = Rect().also { node.getBoundsInScreen(it) }
            if (isSelfOrIntersectsNexus(nodePkg, nodeRect, nexusBounds)) {
                return@supervisorScope AccessibilityActionResult.Rejected(
                    code = "SELF_PACKAGE_GUARD",
                    reason = "Blocked accessibility text entry into NEXUS window ($nodePkg)"
                )
            }

            runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (ok) {
                AccessibilityActionResult.Success("Set text (${text.length} chars) in $nodePkg")
            } else {
                AccessibilityActionResult.Failed("ACTION_SET_TEXT rejected by node in $nodePkg")
            }
        }
    }

    /**
     * Scrolls a target node or the active scrollable container (`direction`: `"forward"|"down"|"backward"|"up"`).
     */
    suspend fun performScroll(
        target: String? = null,
        direction: String = "forward"
    ): AccessibilityActionResult = withContext(Dispatchers.Main.immediate) {
        supervisorScope {
            val nexusBounds = collectSelfWindowBounds()
            val selfPkg = applicationContext.packageName
            val action = when (direction.lowercase()) {
                "backward", "up", "left" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                else -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            }

            val targetNode = if (!target.isNullOrBlank()) {
                findLiveNodeLocked(target.trim(), nexusBounds)
            } else {
                findFirstScrollableNode(selfPkg, nexusBounds)
            } ?: return@supervisorScope AccessibilityActionResult.Failed("No scrollable target found")

            val nodePkg = targetNode.packageName?.toString().orEmpty()
            val nodeRect = Rect().also { targetNode.getBoundsInScreen(it) }
            if (isSelfOrIntersectsNexus(nodePkg, nodeRect, nexusBounds)) {
                return@supervisorScope AccessibilityActionResult.Rejected(
                    code = "SELF_PACKAGE_GUARD",
                    reason = "Blocked scroll on NEXUS window ($nodePkg)"
                )
            }

            val ok = targetNode.performAction(action)
            if (ok) {
                AccessibilityActionResult.Success("Scrolled $direction in $nodePkg")
            } else {
                AccessibilityActionResult.Failed("ACTION_SCROLL failed in $nodePkg")
            }
        }
    }

    /**
     * Dispatches a touch tap or swipe gesture via `dispatchGesture`, strictly rejecting any
     * trajectory touching NEXUS's own windows or HUD overlay bounds (P0 #3).
     */
    suspend fun performGesture(
        startX: Float,
        startY: Float,
        endX: Float = startX,
        endY: Float = startY,
        durationMs: Long = 180L
    ): AccessibilityActionResult = withContext(Dispatchers.Main.immediate) {
        supervisorScope {
            val nexusBounds = collectSelfWindowBounds()
            if (startX == endX && startY == endY) {
                return@supervisorScope dispatchSafeTap(startX, startY, nexusBounds)
            }

            val gestureBox = Rect(
                minOf(startX, endX).toInt() - 2,
                minOf(startY, endY).toInt() - 2,
                maxOf(startX, endX).toInt() + 2,
                maxOf(startY, endY).toInt() + 2
            )
            if (intersectsAny(gestureBox, nexusBounds)) {
                return@supervisorScope AccessibilityActionResult.Rejected(
                    code = "SELF_PACKAGE_GUARD",
                    reason = "Blocked gesture intersecting NEXUS overlay/window bounds"
                )
            }

            val path = Path().apply {
                moveTo(startX, startY)
                lineTo(endX, endY)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(50L, 2_000L))
            val desc = GestureDescription.Builder().addStroke(stroke).build()
            val deferred = CompletableDeferred<Boolean>()
            val dispatched = dispatchGesture(
                desc,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        deferred.complete(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        deferred.complete(false)
                    }
                },
                mainHandler
            )
            if (!dispatched) {
                return@supervisorScope AccessibilityActionResult.Failed("dispatchGesture returned false")
            }
            val completed = withTimeoutOrNull(3_000L) { deferred.await() } ?: false
            if (completed) {
                AccessibilityActionResult.Success("Gesture ($startX,$startY)->($endX,$endY) completed")
            } else {
                AccessibilityActionResult.Failed("Gesture cancelled or timed out")
            }
        }
    }

    fun performGlobalActionByName(actionName: String): AccessibilityActionResult {
        val actionId = when (actionName.lowercase().trim()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "overview" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings", "quicksettings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power_dialog" -> GLOBAL_ACTION_POWER_DIALOG
            "lock_screen" -> GLOBAL_ACTION_LOCK_SCREEN
            else -> return AccessibilityActionResult.Failed("Unknown global action '$actionName'")
        }
        return if (performGlobalAction(actionId)) {
            AccessibilityActionResult.Success("Global action '$actionName' executed")
        } else {
            AccessibilityActionResult.Failed("Global action '$actionName' rejected by OS")
        }
    }

    /**
     * Captures the screen via `AccessibilityService.takeScreenshot` (API 30+), temporarily
     * hiding our HUD overlay for 1 frame (§B5) and respecting system rate limits.
     */
    suspend fun captureScreenBitmap(hideHudTemporarily: Boolean = true): Bitmap? = screenshotMutex.withLock {
        val now = System.currentTimeMillis()
        if (now - lastScreenshotAtMs < MIN_SCREENSHOT_INTERVAL_MS) {
            return@withLock null
        }

        val deferred = CompletableDeferred<Bitmap?>()
        if (hideHudTemporarily) {
            CyberHudOverlayService.setTemporaryHiddenForScreenshot(true)
            delay(36L) // Allow 1-2 compositor frames with HUD INVISIBLE
        }

        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        lastScreenshotAtMs = System.currentTimeMillis()
                        val hwBuffer = screenshot.hardwareBuffer
                        val colorSpace = screenshot.colorSpace
                        try {
                            val hwBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                            val softwareCopy = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                            hwBitmap?.recycle()
                            deferred.complete(softwareCopy)
                        } catch (_: Throwable) {
                            deferred.complete(null)
                        } finally {
                            runCatching { hwBuffer.close() }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        // Gracefully absorb ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT etc.
                        deferred.complete(null)
                    }
                }
            )
            withTimeoutOrNull(2_000L) { deferred.await() }
        } catch (_: Throwable) {
            null
        } finally {
            if (hideHudTemporarily) {
                CyberHudOverlayService.setTemporaryHiddenForScreenshot(false)
            }
        }
    }

    /**
     * Hosts a `TYPE_ACCESSIBILITY_OVERLAY` window directly inside the AccessibilityService (§A8 / §B5),
     * appearing above other overlays without requiring `SYSTEM_ALERT_WINDOW`.
     */
    fun attachAccessibilityOverlay(view: View, params: WindowManager.LayoutParams): Boolean {
        return try {
            params.type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.addView(view, params)
            attachedOverlays.add(view)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun updateAccessibilityOverlay(view: View, params: WindowManager.LayoutParams): Boolean {
        return try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.updateViewLayout(view, params)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun detachAccessibilityOverlay(view: View) {
        attachedOverlays.remove(view)
        runCatching {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.removeViewImmediate(view)
        }
    }

    private suspend fun dispatchSafeTap(
        x: Float,
        y: Float,
        nexusBounds: List<Rect>
    ): AccessibilityActionResult {
        val ix = x.toInt()
        val iy = y.toInt()
        if (nexusBounds.any { it.contains(ix, iy) }) {
            return AccessibilityActionResult.Rejected(
                code = "SELF_PACKAGE_GUARD",
                reason = "Blocked tap at ($ix,$iy) inside NEXUS window/HUD bounds"
            )
        }
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val desc = GestureDescription.Builder().addStroke(stroke).build()
        val deferred = CompletableDeferred<Boolean>()
        val dispatched = dispatchGesture(
            desc,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    deferred.complete(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    deferred.complete(false)
                }
            },
            mainHandler
        )
        if (!dispatched) return AccessibilityActionResult.Failed("Tap dispatch failed")
        val ok = withTimeoutOrNull(2_000L) { deferred.await() } ?: false
        return if (ok) {
            AccessibilityActionResult.Success("Tapped ($ix,$iy)")
        } else {
            AccessibilityActionResult.Failed("Tap cancelled")
        }
    }

    private fun snapshotNodeRecursive(
        node: AccessibilityNodeInfo,
        selfPkg: String,
        counter: AtomicInteger,
        interactiveOut: MutableList<UiNodeSnapshot>,
        depth: Int
    ): UiNodeSnapshot? {
        if (depth > MAX_TREE_DEPTH) return null
        val pkg = node.packageName?.toString().orEmpty()
        if (pkg == selfPkg) return null
        if (!node.isVisibleToUser) return null

        val idx = counter.getAndIncrement()
        val rect = Rect().also { node.getBoundsInScreen(it) }
        val children = mutableListOf<UiNodeSnapshot>()
        val childCount = node.childCount.coerceAtMost(MAX_CHILDREN_PER_NODE)
        for (i in 0 until childCount) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            val childSnap = snapshotNodeRecursive(child, selfPkg, counter, interactiveOut, depth + 1)
            if (childSnap != null) children.add(childSnap)
        }

        val snap = UiNodeSnapshot(
            index = idx,
            className = node.className?.toString().orEmpty(),
            viewId = node.viewIdResourceName,
            packageName = pkg,
            text = node.text?.toString(),
            contentDescription = node.contentDescription?.toString(),
            boundsInScreen = UiRect(rect.left, rect.top, rect.right, rect.bottom),
            clickable = node.isClickable,
            editable = node.isEditable,
            scrollable = node.isScrollable,
            checked = node.isChecked,
            focused = node.isFocused,
            enabled = node.isEnabled,
            children = children
        )

        val hasLabel = !snap.text.isNullOrBlank() || !snap.contentDescription.isNullOrBlank()
        if (snap.clickable || snap.editable || snap.scrollable || hasLabel) {
            interactiveOut.add(snap)
        }
        return snap
    }

    private fun findLiveNodeLocked(
        query: String,
        nexusBounds: List<Rect>
    ): AccessibilityNodeInfo? {
        val selfPkg = applicationContext.packageName
        val numericIndex = query.toIntOrNull()
        val snapshotNode = if (numericIndex != null) {
            lastSnapshot?.interactiveNodes?.firstOrNull { it.index == numericIndex }
                ?: lastSnapshot?.nodes?.let { findSnapshotByIndex(it, numericIndex) }
        } else {
            null
        }

        val windowList = runCatching { windows }.getOrNull().orEmpty()
        for (win in windowList) {
            val root = runCatching { win.root }.getOrNull() ?: continue
            if (root.packageName?.toString() == selfPkg) continue
            val found = searchNodeRecursive(root, query, snapshotNode, selfPkg, nexusBounds, 0)
            if (found != null) return found
        }

        val active = runCatching { rootInActiveWindow }.getOrNull()
        if (active != null && active.packageName?.toString() != selfPkg) {
            return searchNodeRecursive(active, query, snapshotNode, selfPkg, nexusBounds, 0)
        }
        return null
    }

    private fun searchNodeRecursive(
        node: AccessibilityNodeInfo,
        query: String,
        snapshotTarget: UiNodeSnapshot?,
        selfPkg: String,
        nexusBounds: List<Rect>,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > MAX_TREE_DEPTH) return null
        val pkg = node.packageName?.toString().orEmpty()
        if (pkg == selfPkg) return null

        val rect = Rect().also { node.getBoundsInScreen(it) }
        if (snapshotTarget != null) {
            val targetRect = snapshotTarget.boundsInScreen.toAndroidRect()
            if (rect == targetRect &&
                node.className?.toString().orEmpty() == snapshotTarget.className &&
                !isSelfOrIntersectsNexus(pkg, rect, nexusBounds)
            ) {
                return node
            }
        } else {
            val textMatch = node.text?.toString()?.contains(query, ignoreCase = true) == true
            val descMatch = node.contentDescription?.toString()?.contains(query, ignoreCase = true) == true
            val idMatch = node.viewIdResourceName?.endsWith(query, ignoreCase = true) == true
            if ((textMatch || descMatch || idMatch) && !isSelfOrIntersectsNexus(pkg, rect, nexusBounds)) {
                return node
            }
        }

        val childCount = node.childCount.coerceAtMost(MAX_CHILDREN_PER_NODE)
        for (i in 0 until childCount) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            val hit = searchNodeRecursive(child, query, snapshotTarget, selfPkg, nexusBounds, depth + 1)
            if (hit != null) return hit
        }
        return null
    }

    private fun findSnapshotByIndex(list: List<UiNodeSnapshot>, index: Int): UiNodeSnapshot? {
        for (n in list) {
            if (n.index == index) return n
            val childHit = findSnapshotByIndex(n.children, index)
            if (childHit != null) return childHit
        }
        return null
    }

    private fun findFirstScrollableNode(
        selfPkg: String,
        nexusBounds: List<Rect>
    ): AccessibilityNodeInfo? {
        val windowList = runCatching { windows }.getOrNull().orEmpty()
        for (win in windowList) {
            val root = runCatching { win.root }.getOrNull() ?: continue
            if (root.packageName?.toString() == selfPkg) continue
            val hit = findScrollableRecursive(root, selfPkg, nexusBounds, 0)
            if (hit != null) return hit
        }
        return null
    }

    private fun findScrollableRecursive(
        node: AccessibilityNodeInfo,
        selfPkg: String,
        nexusBounds: List<Rect>,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > MAX_TREE_DEPTH) return null
        val pkg = node.packageName?.toString().orEmpty()
        if (pkg == selfPkg) return null
        val rect = Rect().also { node.getBoundsInScreen(it) }
        if (node.isScrollable && !isSelfOrIntersectsNexus(pkg, rect, nexusBounds)) {
            return node
        }
        val childCount = node.childCount.coerceAtMost(MAX_CHILDREN_PER_NODE)
        for (i in 0 until childCount) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            val hit = findScrollableRecursive(child, selfPkg, nexusBounds, depth + 1)
            if (hit != null) return hit
        }
        return null
    }

    private fun collectSelfWindowBounds(): List<Rect> {
        val selfPkg = applicationContext.packageName
        val result = mutableListOf<Rect>()
        val winList = runCatching { windows }.getOrNull().orEmpty()
        for (win in winList) {
            val pkg = runCatching { win.root?.packageName?.toString() }.getOrNull()
            if (pkg == selfPkg || win.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                val r = Rect()
                win.getBoundsInScreen(r)
                if (!r.isEmpty) result.add(r)
            }
        }
        ServicePortRegistry.overlayBounds.value?.let { hudRect ->
            if (!hudRect.isEmpty) result.add(Rect(hudRect))
        }
        return result
    }

    private fun isSelfOrIntersectsNexus(
        pkg: String,
        bounds: Rect,
        nexusBounds: List<Rect>
    ): Boolean {
        if (pkg == applicationContext.packageName) return true
        return intersectsAny(bounds, nexusBounds)
    }

    private fun intersectsAny(rect: Rect, boundsList: List<Rect>): Boolean {
        if (rect.isEmpty) return false
        return boundsList.any { Rect.intersects(rect, it) }
    }

    companion object {
        @Volatile
        var instance: NexusAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _activeForegroundPackage = MutableStateFlow<String?>(null)
        val activeForegroundPackage: StateFlow<String?> = _activeForegroundPackage.asStateFlow()

        private const val EVENT_DEBOUNCE_MS = 140L
        private const val MIN_SCREENSHOT_INTERVAL_MS = 850L
        private const val MAX_TREE_DEPTH = 28
        private const val MAX_CHILDREN_PER_NODE = 64
    }
}
