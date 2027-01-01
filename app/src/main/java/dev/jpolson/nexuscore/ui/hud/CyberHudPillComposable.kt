package dev.jpolson.nexuscore.ui.hud

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.jpolson.nexuscore.core.contract.ComputeVenue
import dev.jpolson.nexuscore.core.contract.HitlResolution
import dev.jpolson.nexuscore.core.contract.PendingHitlRequest
import dev.jpolson.nexuscore.ui.components.HoldToConfirmButton
import dev.jpolson.nexuscore.ui.components.NxCloseIcon
import dev.jpolson.nexuscore.ui.components.SyntaxJsonBlock
import dev.jpolson.nexuscore.ui.decks.NxActionButton
import dev.jpolson.nexuscore.ui.decks.NxLedDot
import dev.jpolson.nexuscore.ui.decks.NxMicIcon
import dev.jpolson.nexuscore.ui.decks.NxRowDivider
import dev.jpolson.nexuscore.ui.decks.NxTagChip
import dev.jpolson.nexuscore.ui.haptics.rememberNxHaptics
import dev.jpolson.nexuscore.ui.shader.MiniNexusOrb
import dev.jpolson.nexuscore.ui.shader.OrbVisualMode
import dev.jpolson.nexuscore.ui.state.AgentRunPhase
import dev.jpolson.nexuscore.ui.state.HudPillMode
import dev.jpolson.nexuscore.ui.state.HudPillUiState
import dev.jpolson.nexuscore.ui.theme.Nx
import dev.jpolson.nexuscore.ui.theme.NxMotion
import dev.jpolson.nexuscore.ui.theme.NxShapes
import dev.jpolson.nexuscore.ui.theme.NxType
import dev.jpolson.nexuscore.ui.theme.WithClampedFontScale
import dev.jpolson.nexuscore.ui.theme.routeShortLabel
import dev.jpolson.nexuscore.ui.theme.routeSignal
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * Floating Cyber-HUD Pill Composable (§A8, P0 #3, P1 #11):
 * - COLLAPSED: 132x36dp chamfered Nx.Glass capsule (28dp MiniNexusOrb, 10sp mono ticker,
 *   route LED, auto-dims to 0.40f alpha after 4s idle).
 * - EDGE_BLADE: 6dp glowing edge blade (upper third only).
 * - EXPANDED: hold-to-talk orb, inline crimson HITL card (700ms HOLD TO APPROVE / DENY /
 *   EDIT JSON triggering [onEditorFocusChanged] to toggle FLAG_NOT_FOCUSABLE),
 *   and 1200ms HOLD TO KILL circular progress.
 */
@Composable
fun CyberHudPillComposable(
    state: HudPillUiState,
    onSetMode: (HudPillMode) -> Unit,
    onOpenCockpit: () -> Unit,
    onPushToTalkChanged: (Boolean) -> Unit,
    onResolveHitl: (HitlResolution) -> Unit,
    onKill: () -> Unit,
    onEditorFocusChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val hitlActive = state.pendingHitl != null
    val activeSignal = routeSignal(state.activeVenue, state.localLocked, hitlActive)
    val orbLevel = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(state.audioRmsLevel) {
        orbLevel.floatValue = state.audioRmsLevel.coerceIn(0f, 1f)
    }

    val orbMode = when {
        hitlActive || state.runPhase == AgentRunPhase.HITL_HOLD -> OrbVisualMode.HITL
        state.isListening || state.runPhase == AgentRunPhase.LISTENING -> OrbVisualMode.LISTEN
        state.runPhase == AgentRunPhase.SPEAKING -> OrbVisualMode.SPEAK
        state.runPhase == AgentRunPhase.THINKING -> OrbVisualMode.THINK
        state.activeVenue == ComputeVenue.CLOUD_GEMINI_LIVE_DUPLEX -> OrbVisualMode.LIVE
        state.activeVenue == ComputeVenue.CLOUD_GEMINI || state.activeVenue == ComputeVenue.CLOUD_MULTI_PROVIDER -> OrbVisualMode.CLOUD
        else -> OrbVisualMode.IDLE
    }

    // 4-second idle auto-dim to 40% alpha when collapsed & idle
    var isDimmed by remember { mutableStateOf(false) }
    val isBusy = hitlActive || state.isListening || state.runPhase != AgentRunPhase.IDLE
    LaunchedEffect(state.mode, isBusy, state.tickerText) {
        isDimmed = false
        if (state.mode == HudPillMode.COLLAPSED && !isBusy) {
            delay(4_000L)
            isDimmed = true
        }
    }
    val pillAlpha by animateFloatAsState(
        targetValue = if (isDimmed) 0.40f else 1f,
        animationSpec = tween(NxMotion.T_BASE, easing = NxMotion.Emph),
        label = "hudPillAlpha"
    )

    WithClampedFontScale {
        when (state.mode) {
            HudPillMode.EDGE_BLADE -> {
                val bladeShape = if (state.dockedRight) NxShapes.ChamferXs else NxShapes.ChamferXs
                Box(
                    modifier = modifier
                        .width(6.dp)
                        .height(56.dp)
                        .clip(bladeShape)
                        .background(activeSignal.core.copy(alpha = if (hitlActive) 1f else 0.78f))
                        .clickable { onSetMode(HudPillMode.COLLAPSED) }
                )
            }

            HudPillMode.COLLAPSED -> {
                Row(
                    modifier = modifier
                        .alpha(pillAlpha)
                        .size(width = 132.dp, height = 36.dp)
                        .clip(NxShapes.ChamferSm)
                        .background(Nx.Glass)
                        .border(Dp.Hairline, activeSignal.line, NxShapes.ChamferSm)
                        .clickable { onSetMode(HudPillMode.EXPANDED) }
                        .padding(horizontal = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    MiniNexusOrb(
                        mode = orbMode,
                        size = 28.dp,
                        level = orbLevel,
                        accentOverride = activeSignal
                    )
                    Text(
                        text = (if (hitlActive) "HITL HOLD" else state.tickerText).uppercase(),
                        style = NxType.L1.copy(fontSize = 10.sp, color = Nx.TextHi),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    NxLedDot(
                        color = activeSignal.core,
                        size = 6.dp,
                        glow = isBusy
                    )
                }
            }

            HudPillMode.EXPANDED -> {
                ExpandedHudCard(
                    state = state,
                    orbMode = orbMode,
                    orbLevel = orbLevel,
                    onCollapse = {
                        onEditorFocusChanged(false)
                        onSetMode(HudPillMode.COLLAPSED)
                    },
                    onDockEdge = {
                        onEditorFocusChanged(false)
                        onSetMode(HudPillMode.EDGE_BLADE)
                    },
                    onOpenCockpit = {
                        onEditorFocusChanged(false)
                        onOpenCockpit()
                    },
                    onPushToTalkChanged = onPushToTalkChanged,
                    onResolveHitl = onResolveHitl,
                    onKill = onKill,
                    onEditorFocusChanged = onEditorFocusChanged,
                    modifier = modifier
                )
            }
        }
    }
}

@Composable
private fun ExpandedHudCard(
    state: HudPillUiState,
    orbMode: OrbVisualMode,
    orbLevel: androidx.compose.runtime.State<Float>,
    onCollapse: () -> Unit,
    onDockEdge: () -> Unit,
    onOpenCockpit: () -> Unit,
    onPushToTalkChanged: (Boolean) -> Unit,
    onResolveHitl: (HitlResolution) -> Unit,
    onKill: () -> Unit,
    onEditorFocusChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val haptics = rememberNxHaptics()
    val hitl = state.pendingHitl
    val activeSignal = routeSignal(state.activeVenue, state.localLocked, hitl != null)
    val routeBadge = routeShortLabel(state.activeVenue, state.localLocked, hitl != null)

    // Ensure overlay focus flag is always restored if card unmounts
    DisposableEffect(Unit) {
        onDispose { onEditorFocusChanged(false) }
    }

    Column(
        modifier = modifier
            .width(308.dp)
            .clip(NxShapes.ChamferMd)
            .background(Nx.Glass)
            .border(
                Dp.Hairline,
                if (hitl != null) Nx.Threat.core else activeSignal.line,
                NxShapes.ChamferMd
            )
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Header bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MiniNexusOrb(
                mode = orbMode,
                size = 28.dp,
                level = orbLevel,
                accentOverride = activeSignal
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = routeBadge,
                    style = NxType.L1.copy(color = Nx.accentText(activeSignal)),
                    maxLines = 1
                )
                Text(
                    text = state.tickerText.uppercase(),
                    style = NxType.L4.copy(color = Nx.TextMid),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = "DOCK",
                style = NxType.L4.copy(color = Nx.TextLo),
                modifier = Modifier.clickable(onClick = onDockEdge)
            )
            Text(
                text = "APP",
                style = NxType.L4.copy(color = Nx.Local.core),
                modifier = Modifier.clickable(onClick = onOpenCockpit)
            )
            Box(modifier = Modifier.clickable(onClick = onCollapse)) {
                NxCloseIcon(tint = Nx.TextMid, size = 16.dp)
            }
        }

        // Inline HITL Crimson Card (when awaiting operator approval)
        if (hitl != null) {
            InlineHitlHudSection(
                request = hitl,
                onResolve = { res ->
                    onEditorFocusChanged(false)
                    onResolveHitl(res)
                },
                onEditorFocusChanged = onEditorFocusChanged
            )
        } else {
            NxRowDivider()
            // Hold-to-talk trigger
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp)
                        .clip(NxShapes.ChamferSm)
                        .background(if (state.isListening) activeSignal.wash else Nx.PanelRaised)
                        .border(
                            Dp.Hairline,
                            if (state.isListening) activeSignal.core else Nx.Hairline,
                            NxShapes.ChamferSm
                        )
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onPress = {
                                    haptics.toolStart()
                                    onPushToTalkChanged(true)
                                    tryAwaitRelease()
                                    onPushToTalkChanged(false)
                                }
                            )
                        }
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    NxMicIcon(
                        color = if (state.isListening) activeSignal.core else Nx.TextMid,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = if (state.isListening) "LISTENING…" else "HOLD TO TALK",
                        style = NxType.L1.copy(
                            color = if (state.isListening) Nx.TextHi else Nx.TextMid
                        )
                    )
                }

                // 1200ms HOLD TO KILL circular progress
                HoldToConfirmButton(
                    label = "KILL",
                    holdDurationMs = 1200L,
                    signal = Nx.Threat,
                    circularProgress = true,
                    onConfirmed = onKill
                )
            }
        }
    }
}

@Composable
private fun InlineHitlHudSection(
    request: PendingHitlRequest,
    onResolve: (HitlResolution) -> Unit,
    onEditorFocusChanged: (Boolean) -> Unit
) {
    var editingJson by remember(request.requestId) { mutableStateOf(false) }
    val initialJson = when (request) {
        is PendingHitlRequest.ToolApproval -> request.call.arguments.toString()
        is PendingHitlRequest.CloudEscalationApproval -> ""
    }
    var jsonDraft by remember(request.requestId) { mutableStateOf(initialJson) }
    var parseError by remember(request.requestId) { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(NxShapes.ChamferSm)
            .background(Nx.Threat.ghost)
            .border(Dp.Hairline, Nx.Threat.core, NxShapes.ChamferSm)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (request.requiresBiometric) "HITL · BIOMETRIC" else "HITL INTERCEPT",
                style = NxType.L1.copy(color = Nx.Threat.core)
            )
            if (request is PendingHitlRequest.ToolApproval) {
                NxTagChip(
                    label = if (editingJson) "PREVIEW" else "EDIT JSON",
                    signal = Nx.Cloud,
                    selected = editingJson,
                    onClick = {
                        val next = !editingJson
                        editingJson = next
                        parseError = null
                        // P1 #11: Toggle FLAG_NOT_FOCUSABLE off ONLY while inline editor is open
                        onEditorFocusChanged(next)
                    }
                )
            }
        }

        Text(
            text = request.summary,
            style = NxType.L2.copy(color = Nx.TextHi),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )

        when (request) {
            is PendingHitlRequest.ToolApproval -> {
                if (editingJson) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Nx.Void)
                            .border(Dp.Hairline, Nx.Cloud.core)
                            .padding(6.dp)
                    ) {
                        BasicTextField(
                            value = jsonDraft,
                            onValueChange = { jsonDraft = it; parseError = null },
                            textStyle = NxType.L3,
                            cursorBrush = SolidColor(Nx.Cloud.core),
                            modifier = Modifier
                                .fillMaxWidth()
                                .onFocusChanged { onEditorFocusChanged(it.isFocused || editingJson) }
                        )
                    }
                    parseError?.let {
                        Text(text = it, style = NxType.L4.copy(color = Nx.Threat.core))
                    }
                } else {
                    SyntaxJsonBlock(jsonText = jsonDraft, maxLines = 4)
                }
            }
            is PendingHitlRequest.CloudEscalationApproval -> {
                Text(
                    text = "TARGET: ${request.targetModel.uppercase()}",
                    style = NxType.L4.copy(color = Nx.Cloud.core)
                )
                Text(
                    text = request.redactedPreview,
                    style = NxType.L4.copy(color = Nx.Bone),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // Actions: 700ms HOLD TO APPROVE, DRY-RUN, single-tap DENY
        HoldToConfirmButton(
            label = "HOLD TO APPROVE (700MS)",
            holdDurationMs = 700L,
            signal = Nx.Threat,
            onConfirmed = {
                if (request is PendingHitlRequest.ToolApproval && editingJson) {
                    val parsed = runCatching { Json.parseToJsonElement(jsonDraft).jsonObject }
                    parsed.onSuccess { obj ->
                        onResolve(HitlResolution.Approved(modifiedArgumentsJson = obj))
                    }.onFailure { err ->
                        parseError = "ERR_JSON: ${err.message?.take(40) ?: "invalid"}"
                    }
                } else {
                    onResolve(HitlResolution.Approved())
                }
            },
            modifier = Modifier.fillMaxWidth()
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            NxActionButton(
                label = "DRY-RUN",
                signal = Nx.Live,
                onClick = { onResolve(HitlResolution.DryRunOnly) },
                modifier = Modifier.weight(1f)
            )
            NxActionButton(
                label = "DENY",
                signal = Nx.Threat,
                onClick = { onResolve(HitlResolution.Denied()) },
                modifier = Modifier.weight(1f)
            )
        }
    }
}
