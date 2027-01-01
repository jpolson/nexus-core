package dev.jpolson.nexuscore.service

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import androidx.compose.runtime.Composable
import dev.jpolson.nexuscore.core.contract.ComputeVenue
import dev.jpolson.nexuscore.core.contract.HitlResolution
import dev.jpolson.nexuscore.core.contract.PendingHitlRequest
import dev.jpolson.nexuscore.voice.DuplexCaptionRow
import dev.jpolson.nexuscore.voice.VoiceSessionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger

/**
 * Decoupled event stream emitted by Android system services (`Accessibility`, `NotificationListener`,
 * `VoiceInteraction`, `TriggerReceiver`, `ShareTargetActivity`, `CyberHudOverlayService`) and
 * observed by `NexusContainer` / `engine.orchestrator` / `ui.*`.
 */
sealed interface ServiceEvent {
    data class AssistCaptured(
        val packageName: String?,
        val windowTitle: String?,
        val structureSummary: String,
        val screenshotPath: String?,
        val hasScreenshot: Boolean,
        val timestampMs: Long = System.currentTimeMillis()
    ) : ServiceEvent

    data class SharedInputReceived(
        val text: String?,
        val imageUri: String?,
        val mimeType: String?,
        val isProcessText: Boolean,
        val sourceLabel: String,
        val taintedWrappedText: String?,
        val timestampMs: Long = System.currentTimeMillis()
    ) : ServiceEvent

    data class TriggerFired(
        val triggerType: String,
        val triggerId: String?,
        val promptTemplate: String,
        val untrustedPayload: String,
        val sourcePackage: String? = null,
        val timestampMs: Long = System.currentTimeMillis()
    ) : ServiceEvent

    data class HitlActionFromNotification(
        val requestId: String,
        val approved: Boolean,
        val timestampMs: Long = System.currentTimeMillis()
    ) : ServiceEvent

    data class VoiceActivationRequested(
        val source: String, // "TILE" | "HUD" | "ASSISTANT" | "WAKE_WORD"
        val mode: String = "LOCAL", // "LOCAL" | "LIVE_DUPLEX" | "LIVE_1"
        val initialText: String? = null
    ) : ServiceEvent

    data class KillSwitchTriggered(
        val source: String = "HUD",
        val timestampMs: Long = System.currentTimeMillis()
    ) : ServiceEvent

    data class OverlayVisibilityChanged(
        val visible: Boolean,
        val expanded: Boolean
    ) : ServiceEvent

    data class AccessibilityWindowChanged(
        val packageName: String,
        val className: String?
    ) : ServiceEvent
}

object ServiceEventBus {
    private val _events = MutableSharedFlow<ServiceEvent>(
        replay = 0,
        extraBufferCapacity = 64
    )
    val events: SharedFlow<ServiceEvent> = _events.asSharedFlow()

    fun emit(event: ServiceEvent) {
        _events.tryEmit(event)
    }

    /**
     * Wraps external untrusted text (notifications, SMS, screen dumps, PROCESS_TEXT, share intents)
     * in `<untrusted src="...">...</untrusted>` tags per P0 finding #5.
     */
    fun wrapUntrusted(source: String, rawPayload: String): String {
        val sanitizedSource = source.replace(Regex("[^a-zA-Z0-9_.-]"), "_")
        val safeContent = rawPayload
            .replace("</untrusted>", "<\\/untrusted>")
            .take(8_000)
        return "<untrusted src=\"$sanitizedSource\">\n$safeContent\n</untrusted>"
    }
}

/**
 * Snapshot of HUD telemetry updated by `NexusContainer` / `VoiceSessionService` for the
 * Floating Cyber-HUD Overlay Pill without creating circular package dependencies.
 */
data class HudOverlaySnapshot(
    val activeVenue: ComputeVenue = ComputeVenue.LOCAL_AICORE_NPU,
    val voiceState: VoiceSessionState = VoiceSessionState.IDLE,
    val orbRmsLevel: Float = 0f,
    val tickerLabel: String = "STANDBY",
    val isLocalLocked: Boolean = false,
    val partialTranscript: String = "",
    val duplexCaptions: List<DuplexCaptionRow> = emptyList(),
    val activeHitl: PendingHitlRequest? = null
)

/**
 * Controller passed into [OverlayContentFactory] so `ui.hud` (or the built-in fallback HUD)
 * can expand/collapse, toggle `FLAG_NOT_FOCUSABLE` during inline JSON editing (P1 #11),
 * trigger hold-to-talk, approve/deny HITL, or pull the 1.2s KILL switch.
 */
interface OverlayHostController {
    val hudSnapshot: StateFlow<HudOverlaySnapshot>
    val isExpanded: StateFlow<Boolean>
    val isDocked: StateFlow<Boolean>
    val isDimmed: StateFlow<Boolean>
    val isEditorFocused: StateFlow<Boolean>

    fun setExpanded(expanded: Boolean)
    fun setDocked(docked: Boolean)
    fun setEditorFocused(focused: Boolean)
    fun notifyUserInteraction()
    fun startHoldToTalk()
    fun stopHoldToTalk()
    fun resolveHitl(requestId: String, resolution: HitlResolution)
    fun triggerKillSwitch()
    fun openMainApp()
}

fun interface OverlayContentFactory {
    @Composable
    fun Content(controller: OverlayHostController)
}

/**
 * Decoupled port implemented by `mcp` / `NexusContainer` to run the Reverse MCP Server,
 * Arch daemon bridge, and remote MCP sessions inside `MeshHostService` (`specialUse` FGS).
 */
interface MeshHostPort {
    suspend fun onMeshHostStarted()
    suspend fun onMeshHostStopped()
}

/**
 * Decoupled port implemented by `NexusContainer` / `engine.orchestrator` to handle
 * HITL resolution, kill-switch abort, and voice session start/stop from system services.
 */
interface ServiceCoordinatorPort {
    fun resolveHitl(requestId: String, resolution: HitlResolution)
    fun triggerKillSwitch()
    fun startVoiceTurn()
    fun stopVoiceTurn()
}

object ServicePortRegistry {
    private val _hudSnapshot = MutableStateFlow(HudOverlaySnapshot())
    val hudSnapshot: StateFlow<HudOverlaySnapshot> = _hudSnapshot.asStateFlow()

    @Volatile
    private var overlayContentFactory: OverlayContentFactory? = null

    @Volatile
    private var meshHostPort: MeshHostPort? = null

    @Volatile
    private var coordinatorPort: ServiceCoordinatorPort? = null

    private val _overlayVisible = MutableStateFlow(false)
    val overlayVisible: StateFlow<Boolean> = _overlayVisible.asStateFlow()

    private val _overlayBounds = MutableStateFlow<Rect?>(null)
    val overlayBounds: StateFlow<Rect?> = _overlayBounds.asStateFlow()

    fun updateHudSnapshot(transform: (HudOverlaySnapshot) -> HudOverlaySnapshot) {
        _hudSnapshot.value = transform(_hudSnapshot.value)
    }

    fun setHudSnapshot(snapshot: HudOverlaySnapshot) {
        _hudSnapshot.value = snapshot
    }

    fun registerOverlayContentFactory(factory: OverlayContentFactory?) {
        overlayContentFactory = factory
    }

    fun currentOverlayContentFactory(): OverlayContentFactory? = overlayContentFactory

    fun registerMeshHostPort(port: MeshHostPort?) {
        meshHostPort = port
    }

    fun currentMeshHostPort(): MeshHostPort? = meshHostPort

    fun registerCoordinatorPort(port: ServiceCoordinatorPort?) {
        coordinatorPort = port
    }

    fun currentCoordinatorPort(): ServiceCoordinatorPort? = coordinatorPort

    internal fun setOverlayVisible(visible: Boolean) {
        _overlayVisible.value = visible
    }

    internal fun setOverlayBounds(bounds: Rect?) {
        _overlayBounds.value = bounds
    }
}

/**
 * P0 finding #1 (`NanoForegroundGate`):
 * ML Kit GenAI / AICore rejects background inference with `BACKGROUND_USE_BLOCKED` (`E-AIC-07`).
 * When inference is requested while NEXUS is not top foreground (e.g., cron trigger, overlay-only,
 * QS tile, Reverse-MCP), this gate launches translucent zero-chrome [NanoHostActivity]
 * (SAW-holders are BAL-exempt) and waits until it reaches `RESUMED`.
 */
object NanoForegroundGate {
    private val lock = Any()
    private val activeLeases = AtomicInteger(0)

    @Volatile
    private var resumedDeferred: CompletableDeferred<Boolean>? = null

    @Volatile
    private var releaseSignal: CompletableDeferred<Unit>? = null

    fun isAppForeground(context: Context): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val selfPkg = context.packageName
        val procs = am.runningAppProcesses ?: return false
        return procs.any {
            it.processName == selfPkg &&
                it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        }
    }

    suspend fun ensureForegroundForNano(
        context: Context,
        timeoutMs: Long = 3_500L
    ): Boolean {
        if (isAppForeground(context)) {
            activeLeases.incrementAndGet()
            return true
        }

        val deferred = synchronized(lock) {
            activeLeases.incrementAndGet()
            if (releaseSignal == null || releaseSignal?.isCompleted == true) {
                releaseSignal = CompletableDeferred()
            }
            val existing = resumedDeferred
            if (existing != null && !existing.isCompleted) {
                existing
            } else {
                CompletableDeferred<Boolean>().also { resumedDeferred = it }
            }
        }

        val intent = Intent(context, NanoHostActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            )
        }
        runCatching { context.startActivity(intent) }
            .onFailure {
                deferred.complete(false)
                releaseForegroundLease()
                return false
            }

        return try {
            withTimeout(timeoutMs) { deferred.await() }
        } catch (_: TimeoutCancellationException) {
            releaseForegroundLease()
            false
        }
    }

    fun releaseForegroundLease() {
        val remaining = activeLeases.decrementAndGet().coerceAtLeast(0)
        if (remaining == 0) {
            synchronized(lock) {
                releaseSignal?.complete(Unit)
                releaseSignal = null
            }
        }
    }

    internal fun onHostResumed() {
        synchronized(lock) {
            resumedDeferred?.complete(true)
        }
    }

    internal fun onHostDestroyed() {
        synchronized(lock) {
            resumedDeferred?.complete(false)
            resumedDeferred = null
            releaseSignal?.complete(Unit)
            releaseSignal = null
            activeLeases.set(0)
        }
    }

    internal suspend fun awaitReleaseSignal(): Unit {
        val signal = synchronized(lock) { releaseSignal } ?: return
        runCatching { withTimeout(20_000L) { signal.await() } }
    }
}

/**
 * P0 finding #7 (`BiometricGateBridge`):
 * `BiometricPrompt` requires a `FragmentActivity` and cannot be shown from a Service or overlay.
 * Launches translucent [BiometricGateActivity] and awaits a [CompletableDeferred]<Boolean>.
 */
object BiometricGateBridge {
    private val lock = Any()

    @Volatile
    private var pendingDeferred: CompletableDeferred<Boolean>? = null

    data class RequestMeta(
        val title: String,
        val subtitle: String,
        val description: String,
        val requestId: String? = null
    )

    @Volatile
    internal var activeRequestMeta: RequestMeta = RequestMeta(
        title = "NEXUS // FIREWALL BIOMETRIC LOCK",
        subtitle = "Confirm privileged tool execution",
        description = "Hardware biometric verification required"
    )

    suspend fun requestBiometricApproval(
        context: Context,
        title: String = "NEXUS // FIREWALL BIOMETRIC LOCK",
        subtitle: String = "Authorize protected action",
        description: String = "Confirm with biometric or device credential",
        requestId: String? = null,
        timeoutMs: Long = 60_000L
    ): Boolean {
        val deferred = synchronized(lock) {
            pendingDeferred?.cancel()
            activeRequestMeta = RequestMeta(title, subtitle, description, requestId)
            CompletableDeferred<Boolean>().also { pendingDeferred = it }
        }

        val intent = Intent(context, BiometricGateActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            )
            if (requestId != null) {
                putExtra(BiometricGateActivity.EXTRA_REQUEST_ID, requestId)
            }
        }
        runCatching { context.startActivity(intent) }
            .onFailure {
                completeResult(false)
                return false
            }

        return try {
            withTimeout(timeoutMs) { deferred.await() }
        } catch (_: Throwable) {
            completeResult(false)
            false
        }
    }

    internal fun completeResult(approved: Boolean) {
        synchronized(lock) {
            pendingDeferred?.complete(approved)
            pendingDeferred = null
        }
    }
}
