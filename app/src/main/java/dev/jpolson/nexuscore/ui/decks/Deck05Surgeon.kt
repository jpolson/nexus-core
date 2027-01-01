package dev.jpolson.nexuscore.ui.decks

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.jpolson.nexuscore.core.contract.ContextBlock
import dev.jpolson.nexuscore.core.contract.ContextBlockRole
import dev.jpolson.nexuscore.ui.components.ChamferPanel
import dev.jpolson.nexuscore.ui.components.CipherSectionHeader
import dev.jpolson.nexuscore.ui.components.RollingHeroMetric
import dev.jpolson.nexuscore.ui.components.TacticalStepperSlider
import dev.jpolson.nexuscore.ui.state.CockpitActions
import dev.jpolson.nexuscore.ui.state.CockpitUiState
import dev.jpolson.nexuscore.ui.state.TokenBudgetBreakdown
import dev.jpolson.nexuscore.ui.theme.LocalActiveSignal
import dev.jpolson.nexuscore.ui.theme.Nx
import dev.jpolson.nexuscore.ui.theme.NxShapes
import dev.jpolson.nexuscore.ui.theme.NxType
import kotlin.math.roundToInt

private val REF_ID_REGEX = Regex("""#r\w+""")

/**
 * 05 // CONTEXT WINDOW & KV SURGEON (§A8.5)
 * Stacked 4,096-token NPU budget bar (color-coded segments + diagonal-hatch output reserve
 * + hard crimson limit line), AICore Prefix Cache status & flush button, compaction strategy
 * selector, tactical steppers for sampling params, and vertical ContextBlock surgical tape.
 */
@Composable
fun Deck05Surgeon(
    state: CockpitUiState,
    actions: CockpitActions,
    modifier: Modifier = Modifier
) {
    val activeSignal = LocalActiveSignal.current
    val budget = state.tokenBudget
    val sampling = state.sampling
    var editingBlockId by remember { mutableStateOf<String?>(null) }
    var editTextDraft by remember { mutableStateOf("") }
    var expandedSystemPrompt by remember { mutableStateOf(false) }
    var systemDraft by remember(state.systemPromptDraft) { mutableStateOf(state.systemPromptDraft) }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Header
        item(key = "srg_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "05 // KV SURGEON",
                        style = NxType.L0,
                        color = Nx.accentText(activeSignal).copy(alpha = 0.85f)
                    )
                    Text(
                        text = "${state.contextBlocks.size} BLOCKS · ${state.contextBlocks.count { it.isEnabledInContext }} ACTIVE",
                        style = NxType.L4,
                        color = Nx.TextLo
                    )
                }
                NxActionButton(
                    label = "FLUSH CACHE",
                    signal = Nx.Cloud,
                    onClick = actions::onFlushPrefixCache
                )
            }
        }

        // Stacked 4,096-Token NPU Budget Bar
        item(key = "budget_bar") {
            ChamferPanel(modifier = Modifier.fillMaxWidth()) {
                CipherSectionHeader(index = "05", title = "NPU TOKEN BUDGET", signal = activeSignal)
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom
                ) {
                    RollingHeroMetric(
                        label = "ALLOCATED",
                        valueText = if (budget.hasMeasuredTokens || budget.usedTokens > 0) {
                            "${budget.usedTokens}"
                        } else {
                            "—"
                        },
                        unit = "/ ${budget.tokenLimit} TOK",
                        signal = if (budget.totalAllocated > budget.tokenLimit) Nx.Threat else activeSignal
                    )
                    // Prefix cache pill
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        NxLedDot(
                            color = if (state.aiCoreTelemetry.prefixCacheWarm) Nx.Ok.core else Nx.TextLo,
                            size = 6.dp,
                            glow = state.aiCoreTelemetry.prefixCacheWarm
                        )
                        Text(
                            text = if (state.aiCoreTelemetry.prefixCacheWarm) "KV CACHE WARM" else "KV COLD",
                            style = NxType.L4,
                            color = Nx.TextMid
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                StackedTokenBudgetBar(budget = budget)
                Spacer(modifier = Modifier.height(6.dp))
                // Legend
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    BudgetLegendItem("SYS ${budget.systemTokens}", Nx.Local.core)
                    BudgetLegendItem("TOOL ${budget.toolTokens}", Nx.Cloud.core)
                    BudgetLegendItem("MEM ${budget.memoryTokens}", Nx.LiveText)
                    BudgetLegendItem("HIST ${budget.historyTokens}", Nx.TextMid)
                    BudgetLegendItem("RES ${budget.outputReserveTokens}", Nx.TextLo)
                }
            }
        }

        // Compaction Strategy + Sampling Steppers
        item(key = "sampling_panel") {
            ChamferPanel(modifier = Modifier.fillMaxWidth()) {
                CipherSectionHeader(index = "CFG", title = "COMPACTION & SAMPLING", signal = activeSignal)
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("SUMMARIZATION", "SLIDING_WINDOW", "MANUAL").forEach { strategy ->
                        NxTagChip(
                            label = if (strategy == "SLIDING_WINDOW") "SLIDING" else strategy.take(9),
                            signal = activeSignal,
                            selected = sampling.compactionStrategy == strategy,
                            onClick = {
                                actions.onUpdateSampling(sampling.copy(compactionStrategy = strategy))
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(10.dp))
                TacticalStepperSlider(
                    value = sampling.temperature,
                    onValueChange = {
                        actions.onUpdateSampling(sampling.copy(temperature = (it * 10f).roundToInt() / 10f))
                    },
                    valueRange = 0f..1.5f,
                    steps = 15,
                    label = "TEMPERATURE",
                    valueLabel = String.format("%.1f", sampling.temperature),
                    signal = activeSignal
                )
                Spacer(modifier = Modifier.height(8.dp))
                TacticalStepperSlider(
                    value = sampling.topK.toFloat(),
                    onValueChange = {
                        actions.onUpdateSampling(sampling.copy(topK = it.roundToInt().coerceIn(1, 64)))
                    },
                    valueRange = 1f..64f,
                    steps = 12,
                    label = "TOP-K",
                    valueLabel = "${sampling.topK}",
                    signal = activeSignal
                )
                Spacer(modifier = Modifier.height(8.dp))
                TacticalStepperSlider(
                    value = sampling.maxOutputTokens.toFloat(),
                    onValueChange = {
                        val v = ((it / 64f).roundToInt() * 64).coerceIn(128, 2048)
                        actions.onUpdateSampling(sampling.copy(maxOutputTokens = v))
                    },
                    valueRange = 128f..2048f,
                    steps = 15,
                    label = "MAX OUTPUT TOKENS",
                    valueLabel = "${sampling.maxOutputTokens}",
                    signal = activeSignal
                )
                Spacer(modifier = Modifier.height(8.dp))
                TacticalStepperSlider(
                    value = sampling.maxTurns.toFloat(),
                    onValueChange = {
                        actions.onUpdateSampling(sampling.copy(maxTurns = it.roundToInt().coerceIn(1, 20)))
                    },
                    valueRange = 1f..20f,
                    steps = 19,
                    label = "MAX AGENT TURNS",
                    valueLabel = "${sampling.maxTurns}",
                    signal = activeSignal
                )
            }
        }

        // Editable System Prompt Prefix (byte-stable warning)
        item(key = "sys_prompt") {
            ChamferPanel(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { expandedSystemPrompt = !expandedSystemPrompt },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "SYSTEM PREFIX (BYTE-STABLE CACHE)",
                        style = NxType.L1,
                        color = Nx.TextMid
                    )
                    Text(
                        text = if (expandedSystemPrompt) "COLLAPSE" else "EDIT",
                        style = NxType.L4,
                        color = Nx.accentText(activeSignal)
                    )
                }
                AnimatedVisibility(visible = expandedSystemPrompt) {
                    Column(modifier = Modifier.padding(top = 8.dp)) {
                        NxTerminalField(
                            value = systemDraft,
                            onValueChange = { systemDraft = it },
                            placeholder = "System instruction…",
                            singleLine = false,
                            maxLines = 6,
                            accentColor = activeSignal.core
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        NxActionButton(
                            label = "UPDATE PREFIX",
                            signal = Nx.Cloud,
                            filled = true,
                            onClick = { actions.onUpdateSystemPrompt(systemDraft) }
                        )
                    }
                }
            }
        }

        // Section Label for Context Tape
        item(key = "tape_label") {
            CipherSectionHeader(index = "TAP", title = "CONTEXT BLOCK TAPE", signal = activeSignal)
        }

        if (state.contextBlocks.isEmpty()) {
            item(key = "tape_empty") {
                ChamferPanel(modifier = Modifier.fillMaxWidth()) {
                    Text(text = "TAPE EMPTY · NO CONTEXT BLOCKS", style = NxType.L4, color = Nx.TextLo)
                }
            }
        } else {
            items(items = state.contextBlocks, key = { it.blockId }) { block ->
                val isEditing = editingBlockId == block.blockId
                val refMatch = remember(block.text) { REF_ID_REGEX.find(block.text)?.value }
                val expandedPayload = refMatch?.let { state.expandedPayloadByRefId[it] }

                ContextTapeBlockCard(
                    block = block,
                    isEditing = isEditing,
                    editDraft = if (isEditing) editTextDraft else block.text,
                    onEditDraftChange = { editTextDraft = it },
                    onStartEdit = {
                        editingBlockId = block.blockId
                        editTextDraft = block.text
                    },
                    onCommitEdit = {
                        actions.onUpdateBlockText(block.blockId, editTextDraft)
                        editingBlockId = null
                    },
                    onCancelEdit = { editingBlockId = null },
                    onToggleEnabled = { actions.onToggleBlockEnabled(block.blockId, !block.isEnabledInContext) },
                    onTogglePinned = { actions.onToggleBlockPinned(block.blockId, !block.isPinned) },
                    onDelete = { actions.onDeleteBlock(block.blockId) },
                    refId = refMatch,
                    expandedPayloadText = expandedPayload?.fullPayloadText,
                    onRequestPayload = { id -> actions.onRequestToolPayload(id) }
                )
            }
        }
    }
}

@Composable
private fun StackedTokenBudgetBar(budget: TokenBudgetBreakdown) {
    val limit = budget.tokenLimit.coerceAtLeast(1).toFloat()
    val overflow = budget.totalAllocated > budget.tokenLimit

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(22.dp)
            .clip(NxShapes.ChamferXs)
            .background(Nx.Void)
    ) {
        val w = size.width
        val h = size.height
        val scale = if (overflow) limit / budget.totalAllocated.toFloat() else 1f
        var x = 0f

        fun drawSegment(tokens: Int, color: androidx.compose.ui.graphics.Color, hatched: Boolean = false) {
            if (tokens <= 0) return
            val segW = (tokens / limit) * w * scale
            if (hatched) {
                drawRect(color = Nx.PanelRaised, topLeft = Offset(x, 0f), size = Size(segW, h))
                drawDiagonalHatch(
                    color = Nx.TextLo.copy(alpha = 0.55f),
                    spacingPx = 8f,
                    strokePx = 1f,
                    topLeft = Offset(x, 0f),
                    areaSize = Size(segW, h)
                )
            } else {
                drawRect(color = color, topLeft = Offset(x, 0f), size = Size(segW, h))
            }
            x += segW
        }

        drawSegment(budget.systemTokens, Nx.Local.core.copy(alpha = 0.85f))
        drawSegment(budget.toolTokens, Nx.Cloud.core.copy(alpha = 0.85f))
        drawSegment(budget.memoryTokens, Nx.Live.core.copy(alpha = 0.85f))
        drawSegment(budget.historyTokens, Nx.TextMid.copy(alpha = 0.80f))
        drawSegment(budget.outputReserveTokens, Nx.TextLo, hatched = true)

        // Outer hairline border
        drawRect(color = Nx.Hairline, size = size, style = Stroke(width = 1f))
        // Hard crimson limit line at right edge (or scaled limit when overflowing)
        val limitX = (w * scale).coerceIn(2f, w - 1f)
        drawLine(
            color = Nx.Threat.core,
            start = Offset(limitX, 0f),
            end = Offset(limitX, h),
            strokeWidth = 2.5f
        )
    }
}

@Composable
private fun BudgetLegendItem(label: String, color: androidx.compose.ui.graphics.Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .background(color)
        )
        Text(text = label, style = NxType.L4.copy(color = Nx.TextLo), maxLines = 1)
    }
}

@Composable
private fun ContextTapeBlockCard(
    block: ContextBlock,
    isEditing: Boolean,
    editDraft: String,
    onEditDraftChange: (String) -> Unit,
    onStartEdit: () -> Unit,
    onCommitEdit: () -> Unit,
    onCancelEdit: () -> Unit,
    onToggleEnabled: () -> Unit,
    onTogglePinned: () -> Unit,
    onDelete: () -> Unit,
    refId: String?,
    expandedPayloadText: String?,
    onRequestPayload: (String) -> Unit
) {
    val roleColor = when (block.role) {
        ContextBlockRole.SYSTEM -> Nx.Local.core
        ContextBlockRole.USER -> Nx.TextHi
        ContextBlockRole.MODEL -> venueSignal(block.venue).core
        ContextBlockRole.THOUGHT -> Nx.TextLo
        ContextBlockRole.TOOL_CALL -> Nx.Cloud.core
        ContextBlockRole.TOOL_RESULT -> Nx.Ok.core
    }
    var showFullRef by remember(refId) { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (block.isEnabledInContext) 1f else 0.35f)
            .clip(NxShapes.ChamferXs)
            .background(Nx.Panel)
            .border(
                Dp.Hairline,
                if (block.isPinned) Nx.Local.line else Nx.Hairline,
                NxShapes.ChamferXs
            )
            .drawBehind {
                if (!block.isEnabledInContext) {
                    drawDiagonalHatch(
                        color = Nx.TextLo.copy(alpha = 0.28f),
                        spacingPx = 12f,
                        strokePx = 1f
                    )
                }
                if (block.isPinned) {
                    // Pin bracket glyph on left edge
                    drawLine(Nx.Local.core, Offset(2f, 2f), Offset(10f, 2f), 1.5f)
                    drawLine(Nx.Local.core, Offset(2f, 2f), Offset(2f, size.height - 2f), 1.5f)
                    drawLine(Nx.Local.core, Offset(2f, size.height - 2f), Offset(10f, size.height - 2f), 1.5f)
                }
            }
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                // Enable / Disable square toggle checkbox
                Box(
                    modifier = Modifier
                        .size(14.dp)
                        .background(if (block.isEnabledInContext) roleColor.copy(alpha = 0.25f) else Nx.Void)
                        .border(Dp.Hairline, roleColor, NxShapes.ChamferXs)
                        .clickable(onClick = onToggleEnabled),
                    contentAlignment = Alignment.Center
                ) {
                    if (block.isEnabledInContext) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .background(roleColor)
                        )
                    }
                }
                Text(
                    text = block.role.name,
                    style = NxType.L4.copy(color = roleColor)
                )
                Text(
                    text = "${if (block.estimatedTokens > 0) "${block.estimatedTokens} TOK" else "—"}",
                    style = NxType.L4.copy(color = Nx.TextLo),
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = if (block.isPinned) "[PIN]" else "PIN",
                    style = NxType.L4.copy(color = if (block.isPinned) Nx.Local.core else Nx.TextLo),
                    modifier = Modifier.clickable(onClick = onTogglePinned)
                )
                Text(
                    text = "EDIT",
                    style = NxType.L4.copy(color = Nx.Cloud.core),
                    modifier = Modifier.clickable(onClick = onStartEdit)
                )
                Text(
                    text = "DEL",
                    style = NxType.L4.copy(color = Nx.Threat.core),
                    modifier = Modifier.clickable(onClick = onDelete)
                )
            }

            if (isEditing) {
                NxTerminalField(
                    value = editDraft,
                    onValueChange = onEditDraftChange,
                    placeholder = "Block text…",
                    singleLine = false,
                    maxLines = 6,
                    accentColor = roleColor
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)
                ) {
                    NxTagChip(label = "CANCEL", signal = Nx.Local, onClick = onCancelEdit)
                    NxTagChip(label = "SAVE", signal = Nx.Ok, selected = true, onClick = onCommitEdit)
                }
            } else {
                Text(
                    text = block.text,
                    style = NxType.L3.copy(color = Nx.TextMid),
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (refId != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    NxTagChip(
                        label = if (showFullRef) "HIDE $refId" else "EXPAND $refId",
                        signal = Nx.Local,
                        selected = showFullRef,
                        onClick = {
                            if (!showFullRef) onRequestPayload(refId)
                            showFullRef = !showFullRef
                        }
                    )
                }
                AnimatedVisibility(visible = showFullRef) {
                    Text(
                        text = expandedPayloadText ?: "LOADING FULL PAYLOAD $refId…",
                        style = NxType.L4.copy(color = Nx.Bone),
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Nx.Void)
                            .border(Dp.Hairline, Nx.Hairline)
                            .padding(6.dp)
                    )
                }
            }
        }
    }
}
