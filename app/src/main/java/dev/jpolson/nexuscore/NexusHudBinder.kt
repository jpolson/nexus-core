package dev.jpolson.nexuscore

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import dev.jpolson.nexuscore.core.contract.RoutingPolicyMode
import dev.jpolson.nexuscore.engine.orchestrator.CognitiveOrchestrator
import dev.jpolson.nexuscore.service.CyberHudOverlayService
import dev.jpolson.nexuscore.service.HudOverlaySnapshot
import dev.jpolson.nexuscore.service.NexusAccessibilityService
import dev.jpolson.nexuscore.service.OverlayContentFactory
import dev.jpolson.nexuscore.service.ServicePortRegistry
import dev.jpolson.nexuscore.ui.hud.CyberHudPillComposable
import dev.jpolson.nexuscore.ui.state.AgentRunPhase
import dev.jpolson.nexuscore.ui.state.HudPillMode
import dev.jpolson.nexuscore.ui.state.HudPillUiState
import dev.jpolson.nexuscore.ui.theme.NexusTheme
import dev.jpolson.nexuscore.voice.AudioCaptureHub
import dev.jpolson.nexuscore.voice.GeminiLiveDuplexEngine
import dev.jpolson.nexuscore.voice.LocalVoiceEngine
import dev.jpolson.nexuscore.voice.VoiceSessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Floating Cyber-HUD overlay factory, snapshot sync, and overlay start.
 */
object NexusHudBinder {
    fun registerOverlayFactory() {
        ServicePortRegistry.registerOverlayContentFactory(OverlayContentFactory { controller ->
            val snap by controller.hudSnapshot.collectAsState()
            val isExpanded by controller.isExpanded.collectAsState()
            val isDocked by controller.isDocked.collectAsState()
            val isEditorFocused by controller.isEditorFocused.collectAsState()

            val mode = when {
                isExpanded -> HudPillMode.EXPANDED
                isDocked -> HudPillMode.EDGE_BLADE
                else -> HudPillMode.COLLAPSED
            }
            val runPhase = when {
                snap.activeHitl != null -> AgentRunPhase.HITL_HOLD
                snap.voiceState == VoiceSessionState.LISTENING -> AgentRunPhase.LISTENING
                snap.voiceState == VoiceSessionState.SPEAKING -> AgentRunPhase.SPEAKING
                snap.voiceState == VoiceSessionState.THINKING -> AgentRunPhase.THINKING
                else -> AgentRunPhase.IDLE
            }
            NexusTheme(
                venue = snap.activeVenue,
                localLocked = snap.isLocalLocked,
                hitlActive = snap.activeHitl != null
            ) {
                CyberHudPillComposable(
                    state = HudPillUiState(
                        mode = mode,
                        activeVenue = snap.activeVenue,
                        runPhase = runPhase,
                        tickerText = snap.tickerLabel,
                        audioRmsLevel = snap.orbRmsLevel,
                        isListening = snap.voiceState == VoiceSessionState.LISTENING,
                        localLocked = snap.isLocalLocked,
                        isEditorFocused = isEditorFocused,
                        pendingHitl = snap.activeHitl
                    ),
                    onSetMode = { targetMode ->
                        controller.notifyUserInteraction()
                        when (targetMode) {
                            HudPillMode.EXPANDED -> controller.setExpanded(true)
                            HudPillMode.EDGE_BLADE -> {
                                controller.setExpanded(false)
                                controller.setDocked(true)
                            }
                            HudPillMode.COLLAPSED -> {
                                controller.setExpanded(false)
                                controller.setDocked(false)
                            }
                        }
                    },
                    onOpenCockpit = { controller.openMainApp() },
                    onPushToTalkChanged = { pressed ->
                        if (pressed) controller.startHoldToTalk() else controller.stopHoldToTalk()
                    },
                    onResolveHitl = { resolution ->
                        val reqId = snap.activeHitl?.requestId ?: ""
                        controller.resolveHitl(reqId, resolution)
                    },
                    onKill = { controller.triggerKillSwitch() },
                    onEditorFocusChanged = { focused -> controller.setEditorFocused(focused) }
                )
            }
        })
    }

    fun startSnapshotSync(
        appScope: CoroutineScope,
        orchestrator: CognitiveOrchestrator,
        vaultRoutingPolicyModeFlow: kotlinx.coroutines.flow.StateFlow<RoutingPolicyMode>,
        audioCaptureHub: AudioCaptureHub,
        localVoiceEngine: LocalVoiceEngine,
        geminiLiveEngine: GeminiLiveDuplexEngine
    ) {
        // Keep Floating HUD telemetry snapshot synchronized
        appScope.launch {
            combine(
                orchestrator.activeVenue,
                orchestrator.pendingHitl,
                vaultRoutingPolicyModeFlow,
                audioCaptureHub.rmsLevel,
                localVoiceEngine.sessionState
            ) { venue, hitl, policy, rms, localVoice ->
                HudOverlaySnapshot(
                    activeVenue = venue,
                    voiceState = if (geminiLiveEngine.sessionState.value != VoiceSessionState.IDLE) {
                        geminiLiveEngine.sessionState.value
                    } else {
                        localVoice
                    },
                    orbRmsLevel = rms,
                    tickerLabel = when {
                        hitl != null -> "HITL HOLD"
                        orchestrator.activeRunId.value != null -> "EXEC // ${venue.name.take(9)}"
                        else -> "STANDBY"
                    },
                    isLocalLocked = policy == RoutingPolicyMode.LOCAL_LOCK,
                    partialTranscript = localVoiceEngine.partialTranscript.value,
                    duplexCaptions = geminiLiveEngine.captions.value,
                    activeHitl = hitl
                )
            }.collect { snap ->
                ServicePortRegistry.setHudSnapshot(snap)
            }
        }
    }

    fun startHudOverlayIfPermitted(appContext: Context) {
            val canDraw = android.provider.Settings.canDrawOverlays(appContext) ||
                NexusAccessibilityService.isConnected.value
            if (canDraw) {
                val intent = Intent(appContext, CyberHudOverlayService::class.java).apply {
                    action = CyberHudOverlayService.ACTION_SHOW_HUD
                }
                runCatching { appContext.startForegroundService(intent) }
            }
    }
}
