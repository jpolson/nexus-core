package dev.jpolson.nexuscore.service

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import dev.jpolson.nexuscore.core.contract.ComputeVenue
import dev.jpolson.nexuscore.core.contract.HitlResolution
import dev.jpolson.nexuscore.core.contract.PendingHitlRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.math.abs

/**
 * Floating Cyber-HUD Overlay Service (§A8 / §B5 / P0 #3 / P1 #11).
 *
 * - Prefers `TYPE_ACCESSIBILITY_OVERLAY` (hosted via [NexusAccessibilityService]) and falls back
 *   to `TYPE_APPLICATION_OVERLAY` when Accessibility is disabled.
 * - Magnetic upper-third edge docking (never covers bottom/back gesture zones).
 * - Sets `filterTouchesWhenObscured = true` against tapjacking (P0 #3).
 * - Toggles `FLAG_NOT_FOCUSABLE` OFF **only** while the inline JSON argument editor is open (P1 #11).
 * - Mirrors HITL requests to a high-priority fallback notification with Approve (`BiometricGateActivity`
 *   / confirmation activity) & Deny actions when foreground apps set `setHideOverlayWindows(true)`.
 */
class CyberHudOverlayService : Service(), OverlayHostController {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var windowManager: WindowManager
    private var composeView: ComposeView? = null
    private var lifecycleOwner: OverlayLifecycleOwner? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var attachedViaAccessibility = false
    private var snapAnimator: ValueAnimator? = null
    private var idleDimJob: Job? = null
    private var hitlNotifJob: Job? = null
    private var lastPostedHitlRequestId: String? = null

    override val hudSnapshot: StateFlow<HudOverlaySnapshot>
        get() = ServicePortRegistry.hudSnapshot

    private val _isExpanded = MutableStateFlow(false)
    override val isExpanded: StateFlow<Boolean> = _isExpanded.asStateFlow()

    private val _isDocked = MutableStateFlow(false)
    override val isDocked: StateFlow<Boolean> = _isDocked.asStateFlow()

    private val _isDimmed = MutableStateFlow(false)
    override val isDimmed: StateFlow<Boolean> = _isDimmed.asStateFlow()

    private val _isEditorFocused = MutableStateFlow(false)
    override val isEditorFocused: StateFlow<Boolean> = _isEditorFocused.asStateFlow()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        ensureHitlNotificationChannel()
        attachOverlayIfPermitted()
        observeHitlFallbackNotifications()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SHOW_HUD -> {
                if (composeView == null) attachOverlayIfPermitted()
                composeView?.visibility = View.VISIBLE
                notifyUserInteraction()
            }
            ACTION_HIDE_HUD -> {
                detachOverlay()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_EXPAND_HITL -> {
                if (composeView == null) attachOverlayIfPermitted()
                setExpanded(true)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        hitlNotifJob?.cancel()
        idleDimJob?.cancel()
        snapAnimator?.cancel()
        cancelHitlFallbackNotification()
        detachOverlay()
        if (instance === this) {
            instance = null
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun setExpanded(expanded: Boolean) {
        _isExpanded.value = expanded
        if (expanded) {
            _isDocked.value = false
            _isDimmed.value = false
            idleDimJob?.cancel()
        } else {
            setEditorFocused(false)
            scheduleIdleDim()
        }
        updateOverlayTouchableBounds()
        ServiceEventBus.emit(ServiceEvent.OverlayVisibilityChanged(visible = composeView != null, expanded = expanded))
    }

    override fun setDocked(docked: Boolean) {
        _isDocked.value = docked
        if (docked) {
            _isExpanded.value = false
            setEditorFocused(false)
            snapToUpperThirdEdge()
            scheduleIdleDim()
        } else {
            notifyUserInteraction()
        }
    }

    /**
     * P1 finding #11: Removes `FLAG_NOT_FOCUSABLE` ONLY while inline JSON arg editor is open
     * so the soft keyboard (IME) can appear, then restores `FLAG_NOT_FOCUSABLE` immediately
     * so underlying apps retain Back/focus control.
     */
    override fun setEditorFocused(focused: Boolean) {
        if (_isEditorFocused.value == focused) return
        _isEditorFocused.value = focused
        val lp = layoutParams ?: return
        val view = composeView ?: return
        if (focused) {
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        } else {
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        updateLayoutInternal(view, lp)
    }

    override fun notifyUserInteraction() {
        _isDimmed.value = false
        if (!_isExpanded.value) {
            scheduleIdleDim()
        }
    }

    override fun startHoldToTalk() {
        notifyUserInteraction()
        ServiceEventBus.emit(ServiceEvent.VoiceActivationRequested(source = "HUD", mode = "LOCAL"))
        ServicePortRegistry.currentCoordinatorPort()?.startVoiceTurn()
    }

    override fun stopHoldToTalk() {
        ServicePortRegistry.currentCoordinatorPort()?.stopVoiceTurn()
    }

    override fun resolveHitl(requestId: String, resolution: HitlResolution) {
        notifyUserInteraction()
        setEditorFocused(false)
        cancelHitlFallbackNotification()
        ServicePortRegistry.currentCoordinatorPort()?.resolveHitl(requestId, resolution)
    }

    override fun triggerKillSwitch() {
        setEditorFocused(false)
        cancelHitlFallbackNotification()
        ServiceEventBus.emit(ServiceEvent.KillSwitchTriggered(source = "HUD"))
        ServicePortRegistry.currentCoordinatorPort()?.triggerKillSwitch()
    }

    override fun openMainApp() {
        val launch = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        } ?: return
        runCatching { startActivity(launch) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachOverlayIfPermitted() {
        if (composeView != null) return

        val accessibility = NexusAccessibilityService.instance
        val canDrawSaw = Settings.canDrawOverlays(this)
        if (accessibility == null && !canDrawSaw) {
            return
        }

        val owner = OverlayLifecycleOwner().apply {
            performCreate()
        }

        val view = ComposeView(this).apply {
            filterTouchesWhenObscured = true
            owner.attachToView(this)
            setContent {
                val customFactory = ServicePortRegistry.currentOverlayContentFactory()
                if (customFactory != null) {
                    customFactory.Content(this@CyberHudOverlayService)
                } else {
                    DefaultCyberHudOverlay(controller = this@CyberHudOverlayService)
                }
            }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                updateOverlayTouchableBounds()
            }
        }

        val density = resources.displayMetrics.density
        val topSafeMargin = getStatusBarTopMarginPx() + (8 * density).toInt()
        val windowType = if (accessibility != null) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            x = (12 * density).toInt()
            y = topSafeMargin
        }

        installUpperThirdDragHandler(view, params)

        val attached = if (accessibility != null) {
            val ok = accessibility.attachAccessibilityOverlay(view, params)
            attachedViaAccessibility = ok
            ok
        } else {
            runCatching {
                windowManager.addView(view, params)
                attachedViaAccessibility = false
                true
            }.getOrDefault(false)
        }

        if (attached) {
            composeView = view
            layoutParams = params
            lifecycleOwner = owner
            owner.performResume()
            ServicePortRegistry.setOverlayVisible(true)
            updateOverlayTouchableBounds()
            scheduleIdleDim()
        } else {
            owner.performDestroy()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun installUpperThirdDragHandler(view: View, params: WindowManager.LayoutParams) {
        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var dragging = false
        val touchSlopPx = (10 * resources.displayMetrics.density)

        view.setOnTouchListener { _, event ->
            if (_isExpanded.value || _isEditorFocused.value) {
                return@setOnTouchListener false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    notifyUserInteraction()
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    dragging = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY
                    if (!dragging && (abs(dx) > touchSlopPx || abs(dy) > touchSlopPx)) {
                        dragging = true
                    }
                    if (dragging) {
                        val metrics = windowManager.currentWindowMetrics
                        val screenW = metrics.bounds.width()
                        val screenH = metrics.bounds.height()
                        val maxUpperThirdY = (screenH / 3).coerceAtLeast(getStatusBarTopMarginPx() + 60)
                        val minY = getStatusBarTopMarginPx()
                        val maxX = (screenW - view.width).coerceAtLeast(0)

                        params.x = (initialX + dx.toInt()).coerceIn(0, maxX)
                        params.y = (initialY + dy.toInt()).coerceIn(minY, maxUpperThirdY)
                        updateLayoutInternal(view, params)
                        updateOverlayTouchableBounds()
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        snapToUpperThirdEdge()
                        dragging = false
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }
    }

    private fun snapToUpperThirdEdge() {
        val view = composeView ?: return
        val lp = layoutParams ?: return
        val metrics = windowManager.currentWindowMetrics
        val screenW = metrics.bounds.width()
        val screenH = metrics.bounds.height()
        val viewW = view.width.coerceAtLeast((132 * resources.displayMetrics.density).toInt())

        val minY = getStatusBarTopMarginPx()
        val maxUpperThirdY = (screenH / 3).coerceAtLeast(minY + 48)
        lp.y = lp.y.coerceIn(minY, maxUpperThirdY)

        val centerX = lp.x + viewW / 2
        val targetX = if (centerX < screenW / 2) 0 else (screenW - viewW).coerceAtLeast(0)

        snapAnimator?.cancel()
        val startX = lp.x
        snapAnimator = ValueAnimator.ofInt(startX, targetX).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val curView = composeView ?: return@addUpdateListener
                val curLp = layoutParams ?: return@addUpdateListener
                curLp.x = anim.animatedValue as Int
                updateLayoutInternal(curView, curLp)
                updateOverlayTouchableBounds()
            }
            start()
        }
        _isDocked.value = targetX == 0 || targetX >= (screenW - viewW - 4)
    }

    private fun getStatusBarTopMarginPx(): Int {
        val insets = windowManager.currentWindowMetrics.windowInsets
            .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout())
        return insets.top
    }

    private fun updateLayoutInternal(view: View, params: WindowManager.LayoutParams) {
        if (attachedViaAccessibility) {
            NexusAccessibilityService.instance?.updateAccessibilityOverlay(view, params)
        } else {
            runCatching { windowManager.updateViewLayout(view, params) }
        }
    }

    private fun detachOverlay() {
        val view = composeView
        composeView = null
        layoutParams = null
        if (view != null) {
            if (attachedViaAccessibility) {
                NexusAccessibilityService.instance?.detachAccessibilityOverlay(view)
            } else {
                runCatching { windowManager.removeViewImmediate(view) }
            }
        }
        lifecycleOwner?.performDestroy()
        lifecycleOwner = null
        ServicePortRegistry.setOverlayVisible(false)
        ServicePortRegistry.setOverlayBounds(null)
    }

    private fun updateOverlayTouchableBounds() {
        val view = composeView
        val lp = layoutParams
        if (view == null || lp == null || view.visibility != View.VISIBLE) {
            ServicePortRegistry.setOverlayBounds(null)
            return
        }
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val w = view.width
        val h = view.height
        if (w > 0 && h > 0) {
            ServicePortRegistry.setOverlayBounds(Rect(loc[0], loc[1], loc[0] + w, loc[1] + h))
        } else {
            ServicePortRegistry.setOverlayBounds(
                Rect(lp.x, lp.y, lp.x + (140 * resources.displayMetrics.density).toInt(), lp.y + (48 * resources.displayMetrics.density).toInt())
            )
        }
    }

    private fun scheduleIdleDim() {
        idleDimJob?.cancel()
        idleDimJob = serviceScope.launch {
            delay(IDLE_DIM_TIMEOUT_MS)
            if (isActive && !_isExpanded.value && hudSnapshot.value.activeHitl == null) {
                _isDimmed.value = true
            }
        }
    }

    private fun observeHitlFallbackNotifications() {
        hitlNotifJob?.cancel()
        hitlNotifJob = serviceScope.launch {
            ServicePortRegistry.hudSnapshot.collect { snap ->
                val hitl = snap.activeHitl
                if (hitl != null) {
                    _isDimmed.value = false
                    if (!_isExpanded.value) {
                        setExpanded(true)
                    }
                    if (lastPostedHitlRequestId != hitl.requestId) {
                        lastPostedHitlRequestId = hitl.requestId
                        postHitlFallbackNotification(hitl)
                    }
                } else {
                    if (lastPostedHitlRequestId != null) {
                        lastPostedHitlRequestId = null
                        cancelHitlFallbackNotification()
                    }
                }
            }
        }
    }

    private fun ensureHitlNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            HITL_CHANNEL_ID,
            "NEXUS // HITL Security Prompts",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "High-priority approval prompts when overlays are hidden by system/protected apps"
        }
        nm.createNotificationChannel(channel)
    }

    /**
     * §B5: Apps using `setHideOverlayWindows(true)` and system dialogs hide SAW overlays.
     * Mirror HITL prompts to a high-priority notification whose Approve action opens a
     * confirmation/biometric Activity (never a silent broadcast).
     */
    private fun postHitlFallbackNotification(hitl: PendingHitlRequest) {
        val approveIntent = Intent(this, BiometricGateActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            putExtra(BiometricGateActivity.EXTRA_REQUEST_ID, hitl.requestId)
            putExtra(BiometricGateActivity.EXTRA_NOTIFICATION_HITL_APPROVE, true)
            putExtra(BiometricGateActivity.EXTRA_TITLE_OVERRIDE, "HITL APPROVE // ${hitl.summary.take(36)}")
        }
        val approvePi = PendingIntent.getActivity(
            this,
            hitl.requestId.hashCode(),
            approveIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val denyIntent = Intent(this, TriggerReceiver::class.java).apply {
            action = TriggerReceiver.ACTION_HITL_DENY
            putExtra(TriggerReceiver.EXTRA_HITL_REQUEST_ID, hitl.requestId)
        }
        val denyPi = PendingIntent.getBroadcast(
            this,
            hitl.requestId.hashCode() + 1,
            denyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, HITL_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("HITL INTERCEPT // ACTION REQUIRED")
            .setContentText(hitl.summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(hitl.summary))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(true)
            .setOngoing(true)
            .addAction(0, "APPROVE", approvePi)
            .addAction(0, "DENY", denyPi)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.notify(HITL_NOTIFICATION_ID, notification) }
    }

    private fun cancelHitlFallbackNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.cancel(HITL_NOTIFICATION_ID) }
    }

    companion object {
        const val ACTION_SHOW_HUD = "dev.jpolson.nexuscore.action.SHOW_HUD"
        const val ACTION_HIDE_HUD = "dev.jpolson.nexuscore.action.HIDE_HUD"
        const val ACTION_EXPAND_HITL = "dev.jpolson.nexuscore.action.EXPAND_HITL"

        private const val HITL_CHANNEL_ID = "nexus_hitl_channel"
        private const val HITL_NOTIFICATION_ID = 8842
        private const val IDLE_DIM_TIMEOUT_MS = 4_000L

        @Volatile
        var instance: CyberHudOverlayService? = null
            private set

        /**
         * Temporarily hides the overlay for 1 frame so `AccessibilityService.takeScreenshot()`
         * does not capture NEXUS's own HUD (§B5).
         */
        fun setTemporaryHiddenForScreenshot(hidden: Boolean) {
            val svc = instance ?: return
            val view = svc.composeView ?: return
            view.post {
                view.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
            }
        }
    }
}

/**
 * Built-in Tactical Neural OS Cyber-HUD fallback Composable (§A2, §A4, §A8, §A9).
 * Uses strict design tokens (`#CC0B1017` Glass, `#00F0FF` Local, `#FFB800` Cloud, `#D37CFF` Live,
 * `#FF2A54` Threat, chamfered opposing corners, 1px hairline border, 700ms hold Approve,
 * 1.2s hold KILL, and inline JSON arg editor toggling `FLAG_NOT_FOCUSABLE`).
 */
@Composable
private fun DefaultCyberHudOverlay(controller: OverlayHostController) {
    val snapshot by controller.hudSnapshot.collectAsState()
    val isExpanded by controller.isExpanded.collectAsState()
    val isDocked by controller.isDocked.collectAsState()
    val isDimmed by controller.isDimmed.collectAsState()
    val scope = rememberCoroutineScope()

    val routeColor = when {
        snapshot.activeHitl != null -> Color(0xFFFF2A54)
        snapshot.isLocalLocked -> Color(0xFF00F0FF)
        snapshot.activeVenue == ComputeVenue.CLOUD_GEMINI_LIVE_DUPLEX -> Color(0xFFD37CFF)
        snapshot.activeVenue == ComputeVenue.CLOUD_GEMINI ||
            snapshot.activeVenue == ComputeVenue.CLOUD_MULTI_PROVIDER -> Color(0xFFFFB800)
        else -> Color(0xFF00F0FF)
    }

    val capsuleShape = CutCornerShape(topStart = 8.dp, bottomEnd = 8.dp)
    val panelShape = CutCornerShape(topStart = 10.dp, bottomEnd = 10.dp)
    val alpha = if (isDimmed && !isExpanded && snapshot.activeHitl == null) 0.40f else 1.0f

    if (!isExpanded) {
        if (isDocked) {
            // 6dp glowing edge blade when magnetically docked in upper third (§A8)
            Box(
                modifier = Modifier
                    .alpha(alpha)
                    .width(8.dp)
                    .height(48.dp)
                    .background(Color(0xCC0B1017), CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                    .border(Dp.Hairline, routeColor, CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = { controller.setExpanded(true) }
                        )
                    }
            )
        } else {
            // 132x36dp chamfered capsule (§A8)
            Surface(
                modifier = Modifier
                    .alpha(alpha)
                    .width(140.dp)
                    .height(36.dp)
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = { controller.setExpanded(true) },
                            onLongPress = { controller.setDocked(true) }
                        )
                    },
                shape = capsuleShape,
                color = Color(0xCC0B1017),
                border = BorderStroke(Dp.Hairline, routeColor.copy(alpha = 0.55f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size((10f + snapshot.orbRmsLevel * 6f).dp)
                            .background(routeColor, CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                    )
                    Text(
                        text = snapshot.tickerLabel.uppercase(),
                        color = Color(0xFFE6F7FF),
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
        return
    }

    // Expanded Cyber-HUD / HITL Intercept Card
    var jsonEditOpen by remember(snapshot.activeHitl?.requestId) { mutableStateOf(false) }
    var editedJsonText by remember(snapshot.activeHitl?.requestId) {
        val initial = (snapshot.activeHitl as? PendingHitlRequest.ToolApproval)
            ?.call?.arguments?.toString() ?: "{}"
        mutableStateOf(initial)
    }
    var approveProgress by remember(snapshot.activeHitl?.requestId) { mutableFloatStateOf(0f) }
    var killProgress by remember { mutableFloatStateOf(0f) }

    Surface(
        modifier = Modifier
            .width(308.dp)
            .border(Dp.Hairline, routeColor, panelShape),
        shape = panelShape,
        color = Color(0xCC0B1017)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = if (snapshot.activeHitl != null) "HITL // INTERCEPT" else "NEXUS // HUD",
                    color = routeColor,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 1.4.sp
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "OPEN",
                        color = Color(0xFF8FA3B3),
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.pointerInput(Unit) {
                            detectTapGestures(onTap = { controller.openMainApp() })
                        }
                    )
                    Text(
                        text = "MIN",
                        color = Color(0xFFE6F7FF),
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.pointerInput(Unit) {
                            detectTapGestures(onTap = { controller.setExpanded(false) })
                        }
                    )
                }
            }

            if (snapshot.partialTranscript.isNotBlank()) {
                Text(
                    text = snapshot.partialTranscript,
                    color = Color(0xFFE6F7FF),
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            val hitl = snapshot.activeHitl
            if (hitl != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0x1FFF2A54), CutCornerShape(topStart = 6.dp, bottomEnd = 6.dp))
                        .border(Dp.Hairline, Color(0xFFFF2A54).copy(alpha = 0.5f), CutCornerShape(topStart = 6.dp, bottomEnd = 6.dp))
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = hitl.summary,
                        color = Color(0xFFE6F7FF),
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace
                    )

                    if (hitl is PendingHitlRequest.ToolApproval) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "${hitl.call.toolName} · ${hitl.toolDefinition?.riskTier?.name ?: "GUARDED"}",
                                color = Color(0xFFD8E3E8),
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace
                            )
                            Text(
                                text = if (jsonEditOpen) "CLOSE JSON" else "EDIT JSON",
                                color = Color(0xFF00F0FF),
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.pointerInput(Unit) {
                                    detectTapGestures(onTap = {
                                        val next = !jsonEditOpen
                                        jsonEditOpen = next
                                        controller.setEditorFocused(next)
                                    })
                                }
                            )
                        }

                        if (jsonEditOpen) {
                            BasicTextField(
                                value = editedJsonText,
                                onValueChange = { editedJsonText = it },
                                textStyle = TextStyle(
                                    color = Color(0xFFD8E3E8),
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace
                                ),
                                cursorBrush = SolidColor(Color(0xFF00F0FF)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(Color(0xFF030508))
                                    .border(Dp.Hairline, Color(0xFF1C2833))
                                    .padding(6.dp)
                            )
                        }
                    }

                    if (approveProgress > 0f) {
                        LinearProgressIndicator(
                            progress = { approveProgress },
                            modifier = Modifier.fillMaxWidth().height(2.dp),
                            color = Color(0xFF3DFFA8),
                            trackColor = Color(0xFF1C2833)
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        // P0 #3: 700ms hold gesture required to approve HITL
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .background(Color(0x223DFFA8), CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                                .border(Dp.Hairline, Color(0xFF3DFFA8), CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                                .padding(vertical = 8.dp)
                                .pointerInput(hitl.requestId, editedJsonText, jsonEditOpen) {
                                    detectTapGestures(
                                        onPress = {
                                            val holdJob = scope.launch {
                                                val start = System.currentTimeMillis()
                                                while (true) {
                                                    val p = ((System.currentTimeMillis() - start) / 700f).coerceIn(0f, 1f)
                                                    approveProgress = p
                                                    if (p >= 1f) {
                                                        val parsedObj = if (jsonEditOpen) {
                                                            runCatching {
                                                                Json.parseToJsonElement(editedJsonText) as? JsonObject
                                                            }.getOrNull()
                                                        } else null
                                                        controller.resolveHitl(
                                                            hitl.requestId,
                                                            HitlResolution.Approved(modifiedArgumentsJson = parsedObj)
                                                        )
                                                        approveProgress = 0f
                                                        break
                                                    }
                                                    delay(24L)
                                                }
                                            }
                                            tryAwaitRelease()
                                            holdJob.cancel()
                                            approveProgress = 0f
                                        }
                                    )
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "HOLD APPROVE (700MS)",
                                color = Color(0xFF3DFFA8),
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }

                        Box(
                            modifier = Modifier
                                .background(Color(0x22FF2A54), CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                                .border(Dp.Hairline, Color(0xFFFF2A54), CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                                .padding(horizontal = 14.dp, vertical = 8.dp)
                                .pointerInput(hitl.requestId) {
                                    detectTapGestures(onTap = {
                                        controller.resolveHitl(hitl.requestId, HitlResolution.Denied())
                                    })
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "DENY",
                                color = Color(0xFFFF2A54),
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }

            // Hold-to-Talk & 1.2s Hold KILL bar (§A8)
            if (killProgress > 0f) {
                LinearProgressIndicator(
                    progress = { killProgress },
                    modifier = Modifier.fillMaxWidth().height(2.dp),
                    color = Color(0xFFFF2A54),
                    trackColor = Color(0xFF1C2833)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .background(routeColor.copy(alpha = 0.14f), CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                        .border(Dp.Hairline, routeColor, CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                        .padding(vertical = 8.dp)
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onPress = {
                                    controller.startHoldToTalk()
                                    tryAwaitRelease()
                                    controller.stopHoldToTalk()
                                }
                            )
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "HOLD TO TALK",
                        color = Color(0xFFE6F7FF),
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }

                Box(
                    modifier = Modifier
                        .background(Color(0x22FF2A54), CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                        .border(Dp.Hairline, Color(0xFFFF2A54), CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onPress = {
                                    val job = scope.launch {
                                        val start = System.currentTimeMillis()
                                        while (true) {
                                            val p = ((System.currentTimeMillis() - start) / 1200f).coerceIn(0f, 1f)
                                            killProgress = p
                                            if (p >= 1f) {
                                                controller.triggerKillSwitch()
                                                killProgress = 0f
                                                break
                                            }
                                            delay(24L)
                                        }
                                    }
                                    tryAwaitRelease()
                                    job.cancel()
                                    killProgress = 0f
                                }
                            )
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "KILL 1.2S",
                        color = Color(0xFFFF2A54),
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
            Spacer(modifier = Modifier.height(1.dp))
        }
    }
}
