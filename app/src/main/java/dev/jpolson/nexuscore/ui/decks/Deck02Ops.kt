package dev.jpolson.nexuscore.ui.decks

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.jpolson.nexuscore.core.contract.DagNodeState
import dev.jpolson.nexuscore.core.contract.ExecutionDagNode
import dev.jpolson.nexuscore.ui.components.ChamferPanel
import dev.jpolson.nexuscore.ui.components.CipherSectionHeader
import dev.jpolson.nexuscore.ui.components.RollingHeroMetric
import dev.jpolson.nexuscore.ui.components.SyntaxJsonBlock
import dev.jpolson.nexuscore.ui.components.TacticalStepperSlider
import dev.jpolson.nexuscore.ui.state.CockpitActions
import dev.jpolson.nexuscore.ui.state.CockpitUiState
import dev.jpolson.nexuscore.ui.theme.LocalActiveSignal
import dev.jpolson.nexuscore.ui.theme.LocalReducedMotion
import dev.jpolson.nexuscore.ui.theme.Nx
import dev.jpolson.nexuscore.ui.theme.NxShapes
import dev.jpolson.nexuscore.ui.theme.NxType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * 02 // DAG & SUB-AGENT OPS (§A8.2)
 * Layered Sugiyama-lite Canvas DAG with pan/zoom, vertical sub-agent rack lanes,
 * flowing animated dash ONLY on RUNNING edges, crimson pulse on HITL nodes,
 * 20-segment TPS LED bar, 60s latency sparkline, node detail JSON arg editor,
 * Fork from Turn, and Parallel Sub-Agent launcher.
 */
@Composable
fun Deck02Ops(
    state: CockpitUiState,
    actions: CockpitActions,
    modifier: Modifier = Modifier
) {
    val activeSignal = LocalActiveSignal.current
    val reducedMotion = LocalReducedMotion.current
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current.density

    val layout = remember(state.dagNodes) {
        DagLayoutEngine.computeLayout(state.dagNodes)
    }

    var selectedNodeId by remember { mutableStateOf<String?>(null) }
    var showSpawnPanel by remember { mutableStateOf(false) }
    var spawnPrompt by remember { mutableStateOf("") }
    var spawnCount by remember { mutableIntStateOf(2) }
    var scale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }

    val selectedNode = remember(state.dagNodes, selectedNodeId) {
        state.dagNodes.firstOrNull { it.nodeId == selectedNodeId }
    }

    val hasRunning = remember(state.dagNodes) {
        state.dagNodes.any { it.state == DagNodeState.RUNNING }
    }
    val hasHitl = remember(state.dagNodes) {
        state.dagNodes.any {
            it.state == DagNodeState.AWAITING_APPROVAL || it.state == DagNodeState.AWAITING_BIOMETRIC
        }
    }

    // Only step frame clock when a node is actively RUNNING or awaiting HITL
    val dashPhase = remember { mutableFloatStateOf(0f) }
    val pulseAlpha = remember { mutableFloatStateOf(1f) }
    LaunchedEffect(hasRunning, hasHitl, reducedMotion) {
        if ((!hasRunning && !hasHitl) || reducedMotion) {
            dashPhase.floatValue = 0f
            pulseAlpha.floatValue = 1f
            return@LaunchedEffect
        }
        val t0 = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val sec = (now - t0) / 1_000_000_000f
            dashPhase.floatValue = sec * 42f
            pulseAlpha.floatValue = 0.45f + 0.55f * (0.5f + 0.5f * cos(sec * 6.283f))
        }
    }

    val transformState = rememberTransformableState { zoomChange, panChange, _ ->
        scale = (scale * zoomChange).coerceIn(0.45f, 2.5f)
        panOffset += panChange
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Header + Spawn Launcher Toggle
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "02 // DAG & OPS",
                    style = NxType.L0,
                    color = Nx.accentText(activeSignal).copy(alpha = 0.85f)
                )
                Text(
                    text = "${layout.lanes.size} LANES · ${state.dagNodes.size} NODES",
                    style = NxType.L4,
                    color = Nx.TextLo
                )
            }
            NxActionButton(
                label = if (showSpawnPanel) "CLOSE" else "SPAWN SUB-AGENTS",
                signal = activeSignal,
                filled = showSpawnPanel,
                onClick = { showSpawnPanel = !showSpawnPanel }
            )
        }

        // Parallel Sub-Agents Launcher
        AnimatedVisibility(
            visible = showSpawnPanel,
            enter = expandVertically(),
            exit = shrinkVertically()
        ) {
            ChamferPanel(
                focused = true,
                focusSignal = activeSignal,
                modifier = Modifier.fillMaxWidth()
            ) {
                CipherSectionHeader(index = "02A", title = "PARALLEL SUB-AGENTS", signal = activeSignal)
                Spacer(modifier = Modifier.height(6.dp))
                NxTerminalField(
                    value = spawnPrompt,
                    onValueChange = { spawnPrompt = it },
                    placeholder = "Objective to split across parallel lanes…",
                    singleLine = false,
                    maxLines = 2,
                    accentColor = activeSignal.core
                )
                Spacer(modifier = Modifier.height(6.dp))
                TacticalStepperSlider(
                    value = spawnCount.toFloat(),
                    onValueChange = { spawnCount = it.roundToInt().coerceIn(2, 4) },
                    valueRange = 2f..4f,
                    steps = 2,
                    label = "WORKER LANES",
                    valueLabel = "$spawnCount",
                    signal = activeSignal
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    NxActionButton(
                        label = "LAUNCH $spawnCount LANES",
                        signal = activeSignal,
                        filled = true,
                        enabled = spawnPrompt.isNotBlank(),
                        onClick = {
                            actions.onSpawnParallelSubAgents(spawnPrompt.trim(), spawnCount)
                            spawnPrompt = ""
                            showSpawnPanel = false
                        }
                    )
                }
            }
        }

        // Telemetry Bar: 20-Segment TPS LED Bar + 60s Real Latency Sparkline
        ChamferPanel(
            modifier = Modifier.fillMaxWidth(),
            chamferSize = 6.dp,
            contentPadding = PaddingValues(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                RollingHeroMetric(
                    label = "THROUGHPUT",
                    valueText = state.liveTps?.let { String.format("%.0f", it) } ?: "—",
                    unit = "TPS",
                    signal = activeSignal
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    // 20-segment TPS LED bar
                    Canvas(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(10.dp)
                    ) {
                        val segments = 20
                        val gap = 2f
                        val segW = ((size.width - gap * (segments - 1)) / segments).coerceAtLeast(1f)
                        val activeSegs = state.liveTps?.let { ((it / 60f) * segments).roundToInt().coerceIn(0, segments) } ?: 0
                        for (i in 0 until segments) {
                            val color = when {
                                i >= activeSegs -> Nx.Hairline
                                i >= 16 -> Nx.Cloud.core
                                else -> activeSignal.core
                            }
                            drawRect(
                                color = color,
                                topLeft = Offset(i * (segW + gap), 0f),
                                size = Size(segW, size.height)
                            )
                        }
                    }
                    // 60s real latency sparkline
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = if (state.latencySparklineMs.isEmpty()) "LAT 60S · NO SIGNAL" else "LAT 60S",
                            style = NxType.L4,
                            color = Nx.TextLo
                        )
                        NxMicroOscilloscope(
                            samplesMs = state.latencySparklineMs,
                            color = activeSignal.core,
                            modifier = Modifier
                                .weight(1f)
                                .height(18.dp)
                        )
                    }
                }
            }
        }

        // Layered Sugiyama-lite Execution DAG Canvas
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(NxShapes.ChamferMd)
                .background(Nx.Panel)
                .border(Dp.Hairline, Nx.Hairline, NxShapes.ChamferMd)
                .transformable(state = transformState)
                .pointerInput(layout, scale, panOffset) {
                    detectTapGestures { tap ->
                        val worldX = (tap.x - panOffset.x) / scale
                        val worldY = (tap.y - panOffset.y) / scale
                        val hit = layout.placements.firstOrNull { p ->
                            worldX in (p.centerX - p.width / 2f)..(p.centerX + p.width / 2f) &&
                                worldY in (p.centerY - p.height / 2f)..(p.centerY + p.height / 2f)
                        }
                        selectedNodeId = hit?.node?.nodeId
                    }
                }
        ) {
            if (layout.placements.isEmpty()) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "EXECUTION DAG · NO SIGNAL",
                        style = NxType.L1,
                        color = Nx.TextLo
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Run a prompt on Deck 01 or launch parallel sub-agents.",
                        style = NxType.L4,
                        color = Nx.TextOff
                    )
                }
            } else {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    withTransform({
                        translate(left = panOffset.x, top = panOffset.y)
                        scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
                    }) {
                        // Draw vertical sub-agent rack lanes
                        layout.lanes.forEachIndexed { idx, laneName ->
                            val laneX = 36f + idx * layout.laneWidth
                            drawRect(
                                color = if (idx % 2 == 0) Nx.Void.copy(alpha = 0.45f) else Nx.PanelRaised.copy(alpha = 0.25f),
                                topLeft = Offset(laneX + 6f, 12f),
                                size = Size(layout.laneWidth - 12f, maxOf(layout.totalHeight, size.height / scale))
                            )
                            drawLine(
                                color = Nx.Hairline,
                                start = Offset(laneX + 6f, 12f),
                                end = Offset(laneX + 6f, maxOf(layout.totalHeight, size.height / scale)),
                                strokeWidth = 1f
                            )
                            val labelResult = textMeasurer.measure(
                                text = laneName.uppercase(),
                                style = NxType.L4.copy(color = if (idx == 0) Nx.accentText(activeSignal) else Nx.TextLo)
                            )
                            drawText(
                                textLayoutResult = labelResult,
                                topLeft = Offset(laneX + (layout.laneWidth - labelResult.size.width) * 0.5f, 22f)
                            )
                        }

                        // Draw cubic Bezier edges
                        layout.placements.forEach { child ->
                            val parent = child.node.parentNodeId?.let { layout.placementById[it] } ?: return@forEach
                            val start = Offset(parent.centerX, parent.centerY + parent.height / 2f)
                            val end = Offset(child.centerX, child.centerY - child.height / 2f)
                            val cpY = (start.y + end.y) * 0.5f
                            val path = Path().apply {
                                moveTo(start.x, start.y)
                                cubicTo(start.x, cpY, end.x, cpY, end.x, end.y)
                            }
                            val edgeColor = when (child.node.state) {
                                DagNodeState.RUNNING -> activeSignal.core
                                DagNodeState.AWAITING_APPROVAL, DagNodeState.AWAITING_BIOMETRIC ->
                                    Nx.Threat.core.copy(alpha = pulseAlpha.floatValue)
                                DagNodeState.FAILED -> Nx.Threat.core
                                DagNodeState.COMPLETED -> Nx.Ok.line
                                DagNodeState.SKIPPED -> Nx.TextOff
                                DagNodeState.PENDING -> Nx.Hairline
                            }
                            val effect = if (child.node.state == DagNodeState.RUNNING) {
                                PathEffect.dashPathEffect(floatArrayOf(12f, 8f), -dashPhase.floatValue)
                            } else {
                                null
                            }
                            drawPath(
                                path = path,
                                color = edgeColor,
                                style = Stroke(
                                    width = if (child.node.state == DagNodeState.RUNNING) 2f else 1.25f,
                                    cap = StrokeCap.Square,
                                    pathEffect = effect
                                )
                            )
                        }

                        // Draw chamfered node rects with status LEDs
                        layout.placements.forEach { p ->
                            val n = p.node
                            val isSelected = n.nodeId == selectedNodeId
                            val isHitl = n.state == DagNodeState.AWAITING_APPROVAL ||
                                n.state == DagNodeState.AWAITING_BIOMETRIC
                            val stateColor = when (n.state) {
                                DagNodeState.COMPLETED -> Nx.Ok.core
                                DagNodeState.RUNNING -> venueSignal(n.venue).core
                                DagNodeState.AWAITING_APPROVAL, DagNodeState.AWAITING_BIOMETRIC ->
                                    Nx.Threat.core.copy(alpha = pulseAlpha.floatValue)
                                DagNodeState.FAILED -> Nx.Threat.core
                                DagNodeState.SKIPPED -> Nx.TextOff
                                DagNodeState.PENDING -> Nx.TextLo
                            }

                            val nodeSize = Size(p.width, p.height)
                            val tl = Offset(p.centerX - p.width / 2f, p.centerY - p.height / 2f)
                            val nodePath = NxShapes.chamferPath(nodeSize, cutPx = 8f * density / 2.5f, insetPx = 0.5f)
                            withTransform({ translate(tl.x, tl.y) }) {
                                drawPath(nodePath, if (isSelected) Nx.PanelRaised else Nx.Void)
                                drawPath(
                                    nodePath,
                                    when {
                                        isHitl -> Nx.Threat.core.copy(alpha = pulseAlpha.floatValue)
                                        isSelected -> activeSignal.core
                                        else -> stateColor.copy(alpha = 0.55f)
                                    },
                                    style = Stroke(width = if (isSelected || isHitl) 1.75f else 1f)
                                )
                                // Status LED
                                drawCircle(
                                    color = stateColor,
                                    radius = 4f,
                                    center = Offset(14f, 16f)
                                )
                                // Title
                                val titleRes = textMeasurer.measure(
                                    text = n.title.take(18),
                                    style = NxType.L3.copy(color = Nx.TextHi)
                                )
                                drawText(titleRes, topLeft = Offset(24f, 8f))
                                // Meta line
                                val meta = "${n.state.name.take(8)} · ${formatDurationMs(n.durationMs)} · ${venueShortCode(n.venue)}"
                                val metaRes = textMeasurer.measure(
                                    text = meta,
                                    style = NxType.L4.copy(color = Nx.TextLo)
                                )
                                drawText(metaRes, topLeft = Offset(10f, 34f))
                                // Tokens line
                                val tokRes = textMeasurer.measure(
                                    text = if (n.tokensUsed > 0) "${n.tokensUsed} TOK" else "— TOK",
                                    style = NxType.L4.copy(color = Nx.TextMid)
                                )
                                drawText(tokRes, topLeft = Offset(10f, 50f))
                            }
                        }
                    }
                }
            }

            // Reset View Chip
            if (layout.placements.isNotEmpty() && (scale != 1f || panOffset != Offset.Zero)) {
                NxTagChip(
                    label = "RESET VIEW",
                    signal = activeSignal,
                    onClick = {
                        scale = 1f
                        panOffset = Offset.Zero
                    },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                )
            }
        }

        // Selected Node Detail Drawer with Mid-Flight JSON Arg Editor & Fork from Turn
        AnimatedVisibility(
            visible = selectedNode != null,
            enter = expandVertically(),
            exit = shrinkVertically()
        ) {
            selectedNode?.let { node ->
                NodeDetailDrawer(
                    node = node,
                    onSaveArgs = { newArgs -> actions.onUpdateNodeArguments(node.nodeId, newArgs) },
                    onFork = { actions.onForkFromNode(node.nodeId) },
                    onClose = { selectedNodeId = null }
                )
            }
        }
    }
}

@Composable
private fun NodeDetailDrawer(
    node: ExecutionDagNode,
    onSaveArgs: (kotlinx.serialization.json.JsonObject) -> Unit,
    onFork: () -> Unit,
    onClose: () -> Unit
) {
    val activeSignal = LocalActiveSignal.current
    var editingJson by remember(node.nodeId) { mutableStateOf(false) }
    var jsonDraft by remember(node.nodeId, node.toolCall?.arguments) {
        mutableStateOf(node.toolCall?.arguments?.toString() ?: "{}")
    }
    var parseError by remember(node.nodeId) { mutableStateOf<String?>(null) }

    ChamferPanel(
        focused = true,
        focusSignal = activeSignal,
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${node.lane} · ${node.title.uppercase()}",
                    style = NxType.L1,
                    color = Nx.accentText(activeSignal),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${node.state.name} · ${formatDurationMs(node.durationMs)} · ${if (node.tokensUsed > 0) "${node.tokensUsed} TOK" else "—"}",
                    style = NxType.L4,
                    color = Nx.TextMid
                )
            }
            NxTagChip(label = "CLOSE", signal = activeSignal, onClick = onClose)
        }

        if (node.detail.isNotBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(text = node.detail, style = NxType.L3.copy(color = Nx.TextMid), maxLines = 3)
        }

        if (node.toolCall != null) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = "TOOL ARGS · ${node.toolCall.toolName}", style = NxType.L4, color = Nx.TextLo)
                NxTagChip(
                    label = if (editingJson) "CANCEL EDIT" else "EDIT ARGS",
                    signal = Nx.Cloud,
                    selected = editingJson,
                    onClick = { editingJson = !editingJson; parseError = null }
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            if (editingJson) {
                NxTerminalField(
                    value = jsonDraft,
                    onValueChange = { jsonDraft = it; parseError = null },
                    placeholder = "{\"key\": \"value\"}",
                    singleLine = false,
                    maxLines = 5,
                    accentColor = Nx.Cloud.core
                )
                if (parseError != null) {
                    Text(text = parseError ?: "", style = NxType.L4.copy(color = Nx.Threat.core))
                }
                Spacer(modifier = Modifier.height(6.dp))
                NxActionButton(
                    label = "APPLY MID-FLIGHT JSON",
                    signal = Nx.Cloud,
                    filled = true,
                    onClick = {
                        val parsed = runCatching { Json.parseToJsonElement(jsonDraft).jsonObject }
                        parsed.onSuccess {
                            onSaveArgs(it)
                            editingJson = false
                        }.onFailure {
                            parseError = "ERR_JSON: ${it.message?.take(48) ?: "invalid object"}"
                        }
                    }
                )
            } else {
                SyntaxJsonBlock(jsonText = node.toolCall.arguments.toString(), maxLines = 6)
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            NxActionButton(
                label = "FORK FROM TURN",
                signal = activeSignal,
                filled = true,
                onClick = onFork
            )
            Spacer(modifier = Modifier.width(4.dp))
        }
    }
}
