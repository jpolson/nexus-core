package dev.jpolson.nexuscore.ui.decks

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.jpolson.nexuscore.core.contract.ComputeVenue
import dev.jpolson.nexuscore.core.contract.ContextBlock
import dev.jpolson.nexuscore.core.contract.ContextBlockRole
import dev.jpolson.nexuscore.core.contract.McpToolCall
import dev.jpolson.nexuscore.core.contract.McpToolResult
import dev.jpolson.nexuscore.core.contract.RoutingPolicyMode
import dev.jpolson.nexuscore.ui.components.ChamferPanel
import dev.jpolson.nexuscore.ui.components.CipherSectionHeader
import dev.jpolson.nexuscore.ui.components.GuardedAircraftSwitch
import dev.jpolson.nexuscore.ui.components.HoldToConfirmButton
import dev.jpolson.nexuscore.ui.components.NxChevronIcon
import dev.jpolson.nexuscore.ui.components.SyntaxJsonBlock
import dev.jpolson.nexuscore.ui.haptics.rememberNxHaptics
import dev.jpolson.nexuscore.ui.shader.NexusOrb
import dev.jpolson.nexuscore.ui.shader.OrbVisualMode
import dev.jpolson.nexuscore.ui.shader.rememberOrbState
import dev.jpolson.nexuscore.ui.state.AgentRunPhase
import dev.jpolson.nexuscore.ui.state.CockpitActions
import dev.jpolson.nexuscore.ui.state.CockpitUiState
import dev.jpolson.nexuscore.ui.state.DuplexCaptionItem
import dev.jpolson.nexuscore.ui.state.ModelVenueOption
import dev.jpolson.nexuscore.ui.state.VoiceEngineMode
import dev.jpolson.nexuscore.ui.theme.LocalActiveSignal
import dev.jpolson.nexuscore.ui.theme.LocalReducedMotion
import dev.jpolson.nexuscore.ui.theme.Nx
import dev.jpolson.nexuscore.ui.theme.NxMotion
import dev.jpolson.nexuscore.ui.theme.NxShapes
import dev.jpolson.nexuscore.ui.theme.NxType
import dev.jpolson.nexuscore.ui.theme.Signal
import kotlinx.serialization.json.JsonObject

/**
 * 01 // COMMAND DECK (§A8.1)
 * Top 38% plasma orb that collapses with LazyListState scroll offset,
 * guarded aircraft LOCAL LOCK flip-switch, venue/model selector strip,
 * AI Core status pill, message stream with write-head bar / dim thought traces /
 * 1-line mono tool cards, 3-row rolling Duplex Live Captions, and tactical input bar.
 */
@Composable
fun Deck01Command(
    state: CockpitUiState,
    actions: CockpitActions,
    modifier: Modifier = Modifier
) {
    val activeSignal = LocalActiveSignal.current
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberNxHaptics()
    val localLocked = state.routingPolicyMode == RoutingPolicyMode.LOCAL_LOCK
    val listState = rememberLazyListState()
    var promptDraft by remember { mutableStateOf("") }
    val expandedTools = remember { mutableStateMapOf<String, Boolean>() }
    val expandedThoughts = remember { mutableStateMapOf<String, Boolean>() }

    // Scroll-linked orb collapse progress (0 = expanded 38%, 1 = collapsed compact band)
    val collapsePx = with(LocalDensity.current) { 180.dp.toPx() }
    val collapseProgress by remember(collapsePx) {
        derivedStateOf {
            if (listState.firstVisibleItemIndex > 0) 1f
            else (listState.firstVisibleItemScrollOffset / collapsePx).coerceIn(0f, 1f)
        }
    }

    // Feed live orb state via State<Float> read only in draw phase
    val orbLevel = remember { mutableFloatStateOf(0f) }
    val orbSpin = remember { mutableFloatStateOf(0f) }
    val shockAnim = remember { Animatable(0f) }

    LaunchedEffect(state.audioRmsLevel) {
        orbLevel.floatValue = state.audioRmsLevel.coerceIn(0f, 1f)
    }
    LaunchedEffect(state.liveTps, state.runPhase) {
        val norm = ((state.liveTps ?: 0f) / 60f).coerceIn(0f, 1f)
        orbSpin.floatValue = if (state.runPhase == AgentRunPhase.THINKING) norm.coerceAtLeast(0.35f) else norm * 0.4f
    }
    LaunchedEffect(state.escalationShockwaveSeq) {
        if (state.escalationShockwaveSeq > 0 && !reducedMotion) {
            shockAnim.snapTo(0f)
            shockAnim.animateTo(1f, tween(NxMotion.T_SLOW, easing = NxMotion.Exit))
            shockAnim.snapTo(0f)
        }
    }

    val orbMode = when {
        state.pendingHitl != null || state.runPhase == AgentRunPhase.HITL_HOLD -> OrbVisualMode.HITL
        state.runPhase == AgentRunPhase.LISTENING -> OrbVisualMode.LISTEN
        state.runPhase == AgentRunPhase.SPEAKING -> OrbVisualMode.SPEAK
        state.runPhase == AgentRunPhase.THINKING -> OrbVisualMode.THINK
        state.activeVenue == ComputeVenue.CLOUD_GEMINI_LIVE_DUPLEX -> OrbVisualMode.LIVE
        state.activeVenue == ComputeVenue.CLOUD_GEMINI || state.activeVenue == ComputeVenue.CLOUD_MULTI_PROVIDER -> OrbVisualMode.CLOUD
        else -> OrbVisualMode.IDLE
    }

    val orbState = rememberOrbState(
        mode = orbMode,
        level = orbLevel,
        spin = orbSpin,
        shock = shockAnim.asState(),
        coreSignal = if (localLocked && orbMode != OrbVisualMode.HITL) Nx.Local else activeSignal
    )

    val visibleBlocks = remember(state.contextBlocks) {
        state.contextBlocks.filter { it.role != ContextBlockRole.SYSTEM }
    }
    val hasLiveThought = state.streamingThoughtText.isNotBlank()
    val hasStreamingModelText = state.streamingModelText.isNotBlank()
    val showingEmptyStandby = visibleBlocks.isEmpty() && !hasLiveThought && !hasStreamingModelText
    val displayedBlockCount = remember(visibleBlocks) {
        visibleBlocks.count { block ->
            when (block.role) {
                ContextBlockRole.TOOL_CALL -> block.toolCall != null
                ContextBlockRole.TOOL_RESULT -> {
                    val callId = block.toolResult?.callId
                    callId == null || visibleBlocks.none { it.toolCall?.callId == callId }
                }
                ContextBlockRole.SYSTEM -> false
                else -> true
            }
        }
    }

    LaunchedEffect(
        displayedBlockCount,
        hasLiveThought,
        hasStreamingModelText,
        state.streamingThoughtText.length,
        state.streamingModelText.length,
        showingEmptyStandby,
        visibleBlocks.lastOrNull()?.blockId
    ) {
        val lastIndex = CommandChatUiPolicy.latestItemIndex(
            visibleBlockCount = displayedBlockCount,
            hasLiveThought = hasLiveThought,
            hasStreamingModelText = hasStreamingModelText,
            showingEmptyStandby = showingEmptyStandby
        )
        if (listState.layoutInfo.totalItemsCount > 0) {
            listState.scrollToItem(lastIndex.coerceAtMost(listState.layoutInfo.totalItemsCount - 1))
        }
    }

    val isRunActive = state.runPhase == AgentRunPhase.THINKING ||
        state.runPhase == AgentRunPhase.EXECUTING_TOOL ||
        state.runPhase == AgentRunPhase.LISTENING ||
        state.runPhase == AgentRunPhase.SPEAKING

    // Pair tool results by callId for compact 1-line tool cards
    val toolResultsByCallId = remember(visibleBlocks) {
        visibleBlocks.mapNotNull { block ->
            val res = block.toolResult
            if (res != null) res.callId to res else null
        }.toMap()
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .drawBehind {
                // 1px cyan perimeter lock frame when LOCAL LOCK is engaged
                if (localLocked) {
                    drawRect(
                        color = Nx.Local.core.copy(alpha = 0.72f),
                        topLeft = Offset(0.5f, 0.5f),
                        size = Size(size.width - 1f, size.height - 1f),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1f)
                    )
                }
            }
    ) {
        val maxOrbHeight = (maxHeight * 0.34f).coerceIn(156.dp, 250.dp)
        val currentOrbHeight = maxOrbHeight - (maxOrbHeight - 54.dp) * collapseProgress

        Column(modifier = Modifier.fillMaxSize()) {
            // Header + Guarded LOCAL LOCK Flip-Switch
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "01 // COMMAND DECK",
                        style = NxType.L0,
                        color = Nx.accentText(if (localLocked) Nx.Local else activeSignal).copy(alpha = 0.85f),
                        maxLines = 1
                    )
                    Text(
                        text = if (state.statusBannerText.isNotBlank()) {
                            state.statusBannerText.uppercase()
                        } else {
                            "PHASE: ${state.runPhase.name} · TPS: ${state.liveTps?.let { String.format("%.1f", it) } ?: "—"}"
                        },
                        style = NxType.L4,
                        color = if (state.isSessionTainted) Nx.Threat.core else Nx.TextMid,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                GuardedAircraftSwitch(
                    locked = localLocked,
                    onToggle = actions::onToggleLocalLock,
                    label = "LOCAL LOCK"
                )
            }

            // Orb Hero Container (smoothly collapses on scroll)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(currentOrbHeight)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                val orbSizeDp = (currentOrbHeight - 10.dp).coerceIn(40.dp, 200.dp)
                NexusOrb(
                    state = orbState,
                    modifier = Modifier
                        .size(orbSizeDp)
                        .graphicsLayer {
                            val s = 1f - collapseProgress * 0.14f
                            scaleX = s
                            scaleY = s
                            alpha = 1f - collapseProgress * 0.25f
                        }
                )

                // Corner telemetry readouts inside orb viewport (hide when collapsed)
                if (collapseProgress < 0.65f) {
                    Column(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .alpha(1f - collapseProgress * 1.4f)
                    ) {
                        Text(
                            text = if (localLocked) "AIR-GAP LOCK" else state.selectedModelOption.label,
                            style = NxType.L4,
                            color = Nx.accentText(if (localLocked) Nx.Local else activeSignal)
                        )
                        Text(
                            text = "CTX ${state.tokenBudget.usedTokens}/${state.tokenBudget.tokenLimit}",
                            style = NxType.L4,
                            color = Nx.TextLo
                        )
                    }
                    // AI Core download/warmup status pill
                    AiCoreStatusPill(
                        status = state.aiCoreTelemetry.featureStatus,
                        prefixWarm = state.aiCoreTelemetry.prefixCacheWarm,
                        downloadBytes = state.aiCoreTelemetry.downloadProgressBytes,
                        onDownload = actions::onTriggerAiCoreDownload,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .alpha(1f - collapseProgress * 1.4f)
                    )
                }

                if (collapseProgress < 0.55f) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .alpha(1f - collapseProgress * 1.6f),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "RMS ${String.format("%.2f", state.audioRmsLevel)}",
                            style = NxType.L4,
                            color = Nx.TextLo
                        )
                        Text(
                            text = if (state.aiCoreTelemetry.functionCallingSupported) "FC: READY" else "FC: JSON-MODE",
                            style = NxType.L4,
                            color = Nx.TextLo
                        )
                    }
                }
            }

            // Venue / Model Selector Strip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ModelVenueOption.entries.forEach { option ->
                    val blockedByLock = localLocked && option.isCloud
                    val selected = state.selectedModelOption == option && !blockedByLock
                    val chipSignal = when {
                        option.venue == ComputeVenue.CLOUD_GEMINI_LIVE_DUPLEX -> Nx.Live
                        option.isCloud -> Nx.Cloud
                        else -> Nx.Local
                    }
                    NxTagChip(
                        label = option.label,
                        signal = chipSignal,
                        selected = selected,
                        enabled = !blockedByLock,
                        onClick = {
                            if (option.isCloud && state.selectedModelOption.isCloud.not()) {
                                haptics.cloudEscalation()
                            } else {
                                haptics.deckSwitch()
                            }
                            actions.onSelectModelOption(option)
                        }
                    )
                }
            }

            NxRowDivider()

            // Message Stream
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (showingEmptyStandby) {
                    item(key = "empty_cmd") {
                        ChamferPanel(
                            modifier = Modifier.fillMaxWidth(),
                            chamferSize = 10.dp,
                            containerColor = Nx.Panel,
                            borderColor = Nx.Hairline
                        ) {
                            CipherSectionHeader(index = "01", title = "STANDBY", signal = activeSignal)
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Local AI Core NPU channel armed. Enter a tactical instruction, latch voice input, or jump to Deck 03 to verify the MCP mesh.",
                                style = NxType.L2.copy(color = Nx.TextMid)
                            )
                        }
                    }
                } else {
                    items(items = visibleBlocks, key = { it.blockId }) { block ->
                        when (block.role) {
                            ContextBlockRole.USER -> UserPromptBubble(block = block)
                            ContextBlockRole.MODEL -> ModelResponseRow(
                                block = block,
                                isStreaming = state.streamingBlockId == block.blockId,
                                activeSignal = activeSignal
                            )
                            ContextBlockRole.THOUGHT -> ThoughtTraceRow(
                                blockId = block.blockId,
                                text = block.text,
                                durationMs = block.latencyMs,
                                tokens = block.estimatedTokens,
                                expanded = CommandChatUiPolicy.thoughtExpanded(expandedThoughts[block.blockId]),
                                onToggle = {
                                    expandedThoughts[block.blockId] =
                                        !CommandChatUiPolicy.thoughtExpanded(expandedThoughts[block.blockId])
                                }
                            )
                            ContextBlockRole.TOOL_CALL -> {
                                val call = block.toolCall
                                if (call != null) {
                                    val result = toolResultsByCallId[call.callId]
                                    CompactToolCallCard(
                                        call = call,
                                        result = result,
                                        expanded = expandedTools[block.blockId] == true,
                                        onToggle = {
                                            expandedTools[block.blockId] = !(expandedTools[block.blockId] ?: false)
                                        }
                                    )
                                }
                            }
                            ContextBlockRole.TOOL_RESULT -> {
                                // Rendered inline with its matching TOOL_CALL; show orphan results only
                                val hasMatchingCall = block.toolResult?.callId?.let { cid ->
                                    visibleBlocks.any { it.toolCall?.callId == cid }
                                } ?: false
                                if (!hasMatchingCall) {
                                    OrphanToolResultCard(block = block)
                                }
                            }
                            ContextBlockRole.SYSTEM -> Unit
                        }
                    }
                }

                if (hasLiveThought) {
                    item(key = CommandChatUiPolicy.LIVE_THOUGHT_KEY) {
                        ThoughtTraceRow(
                            blockId = CommandChatUiPolicy.LIVE_THOUGHT_KEY,
                            text = state.streamingThoughtText,
                            durationMs = state.streamingThoughtDurationMs,
                            tokens = state.streamingThoughtTokens,
                            expanded = CommandChatUiPolicy.thoughtExpanded(
                                expandedThoughts[CommandChatUiPolicy.LIVE_THOUGHT_KEY]
                            ),
                            onToggle = {
                                val key = CommandChatUiPolicy.LIVE_THOUGHT_KEY
                                expandedThoughts[key] = !CommandChatUiPolicy.thoughtExpanded(expandedThoughts[key])
                            }
                        )
                    }
                }

                if (hasStreamingModelText) {
                    item(key = CommandChatUiPolicy.STREAMING_MODEL_KEY) {
                        ModelResponseRow(
                            block = ContextBlock(
                                blockId = state.streamingBlockId ?: CommandChatUiPolicy.STREAMING_MODEL_KEY,
                                sessionId = "",
                                role = ContextBlockRole.MODEL,
                                text = state.streamingModelText,
                                venue = state.activeVenue,
                                modelId = state.selectedModelOption.modelId
                            ),
                            isStreaming = true,
                            activeSignal = activeSignal
                        )
                    }
                }
            }

            // 3-Row Rolling Duplex Live Captions (only visible when captions exist or duplex selected)
            if (state.duplexCaptions.isNotEmpty() || state.voiceEngineMode == VoiceEngineMode.GEMINI_LIVE_DUPLEX) {
                DuplexCaptionsStrip(captions = state.duplexCaptions)
            }

            // Tactical Command Input Bar
            TacticalCommandInputBar(
                prompt = promptDraft,
                onPromptChange = { promptDraft = it },
                onSend = {
                    val trimmed = promptDraft.trim()
                    if (trimmed.isNotEmpty()) {
                        haptics.toolStart()
                        actions.onSendPrompt(trimmed)
                        promptDraft = ""
                    }
                },
                cameraEnabled = state.cameraVisionEnabled,
                onToggleCamera = { actions.onToggleCameraVision(!state.cameraVisionEnabled) },
                screenEnabled = state.screenVisionEnabled,
                onToggleScreen = { actions.onToggleScreenVision(!state.screenVisionEnabled) },
                voiceMode = state.voiceEngineMode,
                localLocked = localLocked,
                onSelectVoiceMode = { mode ->
                    if (!(localLocked && mode == VoiceEngineMode.GEMINI_LIVE_DUPLEX)) {
                        actions.onSelectVoiceEngine(mode)
                    }
                },
                micActive = state.micActive,
                handsFreeLatched = state.handsFreeMicLatched,
                onPushToTalkChanged = actions::onPushToTalkChanged,
                onToggleHandsFree = { actions.onToggleHandsFreeMic(!state.handsFreeMicLatched) },
                isRunActive = isRunActive,
                onKill = actions::onKillActiveRun,
                activeSignal = if (localLocked) Nx.Local else activeSignal
            )
        }
    }
}

@Composable
private fun AiCoreStatusPill(
    status: String,
    prefixWarm: Boolean,
    downloadBytes: Long,
    onDownload: () -> Unit,
    modifier: Modifier = Modifier
) {
    val upper = status.uppercase()
    val (ledColor, label, clickable) = when {
        upper == "AVAILABLE" -> Triple(
            Nx.Ok.core,
            if (prefixWarm) "AICORE · WARM" else "AICORE · READY",
            false
        )
        upper == "DOWNLOADABLE" -> Triple(Nx.Cloud.core, "GET NANO-4", true)
        upper == "DOWNLOADING" -> {
            val mb = downloadBytes / (1024L * 1024L)
            Triple(Nx.Cloud.core, if (mb > 0) "DL ${mb}MB" else "DL NANO-4", false)
        }
        upper == "UNAVAILABLE" -> Triple(Nx.Threat.core, "AICORE N/A", false)
        else -> Triple(Nx.TextLo, "AICORE CHK", false)
    }

    Row(
        modifier = modifier
            .clip(NxShapes.ChamferXs)
            .background(Nx.PanelRaised)
            .border(Dp.Hairline, Nx.Hairline, NxShapes.ChamferXs)
            .then(if (clickable) Modifier.clickable(onClick = onDownload) else Modifier)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        NxLedDot(color = ledColor, size = 5.dp, glow = upper == "AVAILABLE")
        Text(text = label, style = NxType.L4.copy(color = Nx.TextMid), maxLines = 1)
    }
}

@Composable
private fun UserPromptBubble(block: ContextBlock) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(0.84f)
                .clip(NxShapes.ChamferMd)
                .background(Nx.PanelRaised)
                .border(Dp.Hairline, Nx.Hairline, NxShapes.ChamferMd)
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Column {
                Text(
                    text = "OPERATOR",
                    style = NxType.L4.copy(color = Nx.TextLo)
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = block.text,
                    style = NxType.L2
                )
            }
        }
    }
}

@Composable
private fun ModelResponseRow(
    block: ContextBlock,
    isStreaming: Boolean,
    activeSignal: Signal
) {
    val sig = venueSignal(block.venue)
    val accent = Nx.accentText(sig)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                // Left 1px semantic route bar
                drawLine(
                    color = sig.core.copy(alpha = if (isStreaming) 0.9f else 0.35f),
                    start = Offset(0f, 0f),
                    end = Offset(0f, size.height),
                    strokeWidth = 2f
                )
            }
            .padding(start = 10.dp, end = 4.dp, top = 2.dp, bottom = 2.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "${venueShortCode(block.venue)} · ${block.modelId.uppercase()}",
                style = NxType.L4.copy(color = accent)
            )
            Text(
                text = buildString {
                    append(if (block.latencyMs > 0) formatDurationMs(block.latencyMs) else "—")
                    append(" · ")
                    append(if (block.estimatedTokens > 0) "${block.estimatedTokens} TOK" else "—")
                },
                style = NxType.L4.copy(color = Nx.TextLo)
            )
        }
        Spacer(modifier = Modifier.height(3.dp))
        Row(
            verticalAlignment = Alignment.Bottom,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = block.text,
                style = NxType.L2,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (isStreaming) {
                Spacer(modifier = Modifier.width(3.dp))
                // 2dp glowing write-head bar on active streaming turn (§A5 #3)
                Box(
                    modifier = Modifier
                        .width(2.dp)
                        .height(18.dp)
                        .background(activeSignal.core)
                )
            }
        }
    }
}

@Composable
private fun ThoughtTraceRow(
    blockId: String,
    text: String,
    durationMs: Long,
    tokens: Int,
    expanded: Boolean,
    onToggle: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                drawLine(
                    color = Nx.TextOff,
                    start = Offset(0f, 0f),
                    end = Offset(0f, size.height),
                    strokeWidth = 1f
                )
            }
            .clickable(onClick = onToggle)
            .padding(start = 10.dp, top = 3.dp, bottom = 3.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "THINKING ${formatDurationMs(durationMs)} · ${if (tokens > 0) "$tokens TOK" else "—"}",
                style = NxType.L4.copy(color = Nx.TextLo)
            )
            NxChevronIcon(tint = Nx.TextLo, expanded = expanded, size = 10.dp)
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            Text(
                text = text,
                style = NxType.L3.copy(color = Nx.TextMid),
                modifier = Modifier.padding(top = 4.dp)
            )
        }
    }
}

@Composable
private fun CompactToolCallCard(
    call: McpToolCall,
    result: McpToolResult?,
    expanded: Boolean,
    onToggle: () -> Unit
) {
    val ledColor = when {
        result == null -> Nx.Cloud.core
        result.isError -> Nx.Threat.core
        else -> Nx.Ok.core
    }
    val argSummary = remember(call.arguments) {
        call.arguments.entries.take(2).joinToString(" ") { (k, v) ->
            "$k:${v.toString().removeSurrounding("\"").take(14)}"
        }
    }
    val latencyLabel = result?.let { formatDurationMs(it.latencyMs) } ?: "RUN"
    val venueTag = venueShortCode(call.requestedByVenue)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(NxShapes.ChamferXs)
            .background(Nx.Panel)
            .border(Dp.Hairline, Nx.Hairline, NxShapes.ChamferXs)
            .clickable(onClick = onToggle)
            .padding(horizontal = 8.dp, vertical = 6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            NxLedDot(color = ledColor, size = 6.dp, glow = result != null)
            Text(
                text = "▸ ${call.toolName}  $argSummary",
                style = NxType.L3.copy(color = Nx.TextHi),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "$latencyLabel · $venueTag",
                style = NxType.L4.copy(color = Nx.TextLo),
                maxLines = 1
            )
            NxChevronIcon(tint = Nx.TextLo, expanded = expanded, size = 10.dp)
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            Column(modifier = Modifier.padding(top = 6.dp)) {
                NxRowDivider()
                Spacer(modifier = Modifier.height(6.dp))
                Text("ARGS", style = NxType.L4.copy(color = Nx.TextLo))
                SyntaxJsonBlock(jsonText = call.arguments.toString())
                if (result != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = if (result.dryRunSimulated) "RESULT (DRY-RUN)" else "RESULT",
                        style = NxType.L4.copy(color = if (result.isError) Nx.Threat.core else Nx.TextLo)
                    )
                    Text(
                        text = result.contentText,
                        style = NxType.L3.copy(color = if (result.isError) Nx.Threat.core else Nx.Bone),
                        maxLines = 8,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun OrphanToolResultCard(block: ContextBlock) {
    val result = block.toolResult ?: return
    val color = if (result.isError) Nx.Threat.core else Nx.Ok.core
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(NxShapes.ChamferXs)
            .background(Nx.Panel)
            .border(Dp.Hairline, Nx.Hairline, NxShapes.ChamferXs)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        NxLedDot(color = color, size = 5.dp)
        Text(
            text = "${result.toolName}: ${result.contentText}",
            style = NxType.L3.copy(color = Nx.TextMid),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun DuplexCaptionsStrip(captions: List<DuplexCaptionItem>) {
    val rows = captions.takeLast(3)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Nx.Panel)
            .border(Dp.Hairline, Nx.Live.line)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        if (rows.isEmpty()) {
            Text(
                text = "DUPLEX CAPTIONS · NO SIGNAL",
                style = NxType.L4.copy(color = Nx.TextLo)
            )
        } else {
            rows.forEachIndexed { idx, row ->
                val ageFromBottom = rows.lastIndex - idx
                val alpha = when (ageFromBottom) {
                    0 -> 1f
                    1 -> 0.65f
                    else -> 0.30f
                }
                val isYou = row.source.equals("YOU", ignoreCase = true)
                val tag = if (isYou) "YOU ›" else "LIVE ‹"
                val tagColor = if (isYou) Nx.Local.core else Nx.LiveText
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(alpha),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = tag,
                        style = NxType.L4.copy(color = tagColor),
                        modifier = Modifier.width(42.dp)
                    )
                    Text(
                        text = row.text,
                        style = NxType.L3.copy(color = Nx.TextHi),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun TacticalCommandInputBar(
    prompt: String,
    onPromptChange: (String) -> Unit,
    onSend: () -> Unit,
    cameraEnabled: Boolean,
    onToggleCamera: () -> Unit,
    screenEnabled: Boolean,
    onToggleScreen: () -> Unit,
    voiceMode: VoiceEngineMode,
    localLocked: Boolean,
    onSelectVoiceMode: (VoiceEngineMode) -> Unit,
    micActive: Boolean,
    handsFreeLatched: Boolean,
    onPushToTalkChanged: (Boolean) -> Unit,
    onToggleHandsFree: () -> Unit,
    isRunActive: Boolean,
    onKill: () -> Unit,
    activeSignal: Signal
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Nx.Panel)
            .drawBehind {
                drawLine(Nx.Hairline, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1f)
            }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Dual-Engine Voice Selector + Vision Toggles
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            NxTagChip(
                label = "LOCAL VOICE",
                signal = Nx.Local,
                selected = voiceMode == VoiceEngineMode.LOCAL_OFFLINE,
                onClick = { onSelectVoiceMode(VoiceEngineMode.LOCAL_OFFLINE) }
            )
            NxTagChip(
                label = "DUPLEX LIVE",
                signal = Nx.Live,
                selected = voiceMode == VoiceEngineMode.GEMINI_LIVE_DUPLEX && !localLocked,
                enabled = !localLocked,
                onClick = { onSelectVoiceMode(VoiceEngineMode.GEMINI_LIVE_DUPLEX) }
            )
            Spacer(modifier = Modifier.weight(1f))
            NxTagChip(
                label = "CAM",
                signal = activeSignal,
                selected = cameraEnabled,
                onClick = onToggleCamera
            )
            NxTagChip(
                label = "SCR",
                signal = activeSignal,
                selected = screenEnabled,
                onClick = onToggleScreen
            )
        }

        // Input Row + PTT / Latch / Send / Emergency KILL
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            NxTerminalField(
                value = prompt,
                onValueChange = onPromptChange,
                placeholder = if (localLocked) "LOCAL NPU COMMAND…" else "COMMAND / TOOL QUERY…",
                textStyle = NxType.L2,
                accentColor = activeSignal.core,
                singleLine = false,
                maxLines = 3,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { onSend() }),
                modifier = Modifier.weight(1f)
            )

            // Push-to-talk (hold) / Double-tap hands-free mic latch
            val micSignal = when {
                handsFreeLatched -> Nx.Live
                micActive -> activeSignal
                else -> Nx.Local
            }
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(NxShapes.ChamferSm)
                    .background(if (micActive || handsFreeLatched) micSignal.wash else Nx.PanelRaised)
                    .border(
                        Dp.Hairline,
                        if (micActive || handsFreeLatched) micSignal.core else Nx.Hairline,
                        NxShapes.ChamferSm
                    )
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onDoubleTap = { onToggleHandsFree() },
                            onPress = {
                                onPushToTalkChanged(true)
                                tryAwaitRelease()
                                onPushToTalkChanged(false)
                            }
                        )
                    },
                contentAlignment = Alignment.Center
            ) {
                NxMicIcon(
                    color = if (micActive || handsFreeLatched) micSignal.core else Nx.TextMid,
                    modifier = Modifier.size(16.dp)
                )
            }

            if (isRunActive && prompt.isBlank()) {
                HoldToConfirmButton(
                    label = "KILL",
                    holdDurationMs = 1200L,
                    signal = Nx.Threat,
                    circularProgress = true,
                    onConfirmed = onKill
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(NxShapes.ChamferSm)
                        .background(if (prompt.isNotBlank()) activeSignal.wash else Nx.PanelRaised)
                        .border(
                            Dp.Hairline,
                            if (prompt.isNotBlank()) activeSignal.core else Nx.Hairline,
                            NxShapes.ChamferSm
                        )
                        .clickable(enabled = prompt.isNotBlank(), onClick = onSend),
                    contentAlignment = Alignment.Center
                ) {
                    NxSendIcon(
                        color = if (prompt.isNotBlank()) activeSignal.core else Nx.TextOff,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}
