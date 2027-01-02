package dev.jpolson.nexuscore.ui.decks

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.jpolson.nexuscore.core.contract.ContextBlock
import dev.jpolson.nexuscore.core.contract.ContextBlockRole
import dev.jpolson.nexuscore.core.contract.McpToolCall
import dev.jpolson.nexuscore.core.contract.McpToolResult
import dev.jpolson.nexuscore.ui.components.ChamferPanel
import dev.jpolson.nexuscore.ui.components.CipherSectionHeader
import dev.jpolson.nexuscore.ui.components.NxChevronIcon
import dev.jpolson.nexuscore.ui.components.SyntaxJsonBlock
import dev.jpolson.nexuscore.ui.state.CockpitUiState
import dev.jpolson.nexuscore.ui.theme.Nx
import dev.jpolson.nexuscore.ui.theme.NxShapes
import dev.jpolson.nexuscore.ui.theme.NxType
import dev.jpolson.nexuscore.ui.theme.Signal

internal const val COMMAND_CHAT_TRANSCRIPT_TAG = "command_chat_transcript"
internal const val COMMAND_CHAT_THOUGHT_TAG = "command_chat_thought"
internal const val COMMAND_CHAT_PARTIAL_STT_TAG = "command_chat_partial_stt"

/**
 * 01 // CMD transcript: persisted blocks, collapsed thought traces, live STT,
 * and streaming model text. Always pins to the newest visible row.
 */
@Composable
fun CommandChatTranscript(
    state: CockpitUiState,
    listState: LazyListState,
    activeSignal: Signal,
    modifier: Modifier = Modifier
) {
    val expandedTools = remember { mutableStateMapOf<String, Boolean>() }
    val expandedThoughts = remember { mutableStateMapOf<String, Boolean>() }

    val visibleBlocks = remember(state.contextBlocks) {
        state.contextBlocks.filter { it.role != ContextBlockRole.SYSTEM }
    }
    val hasLiveThought = state.streamingThoughtText.isNotBlank()
    val hasStreamingModelText = state.streamingModelText.isNotBlank()
    val hasPartialTranscript = state.partialTranscript.isNotBlank()
    val showingEmptyStandby = visibleBlocks.isEmpty() &&
        !hasLiveThought &&
        !hasStreamingModelText &&
        !hasPartialTranscript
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
        hasPartialTranscript,
        state.streamingThoughtText.length,
        state.streamingModelText.length,
        state.partialTranscript.length,
        showingEmptyStandby,
        visibleBlocks.lastOrNull()?.blockId
    ) {
        val lastIndex = CommandChatUiPolicy.latestItemIndex(
            visibleBlockCount = displayedBlockCount,
            hasLiveThought = hasLiveThought,
            hasStreamingModelText = hasStreamingModelText,
            showingEmptyStandby = showingEmptyStandby,
            hasPartialTranscript = hasPartialTranscript
        )
        if (listState.layoutInfo.totalItemsCount > 0) {
            listState.scrollToItem(lastIndex.coerceAtMost(listState.layoutInfo.totalItemsCount - 1))
        }
    }

    val toolResultsByCallId = remember(visibleBlocks) {
        visibleBlocks.mapNotNull { block ->
            val res = block.toolResult
            if (res != null) res.callId to res else null
        }.toMap()
    }

    LazyColumn(
        state = listState,
        modifier = modifier.testTag(COMMAND_CHAT_TRANSCRIPT_TAG),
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

        if (hasPartialTranscript) {
            item(key = CommandChatUiPolicy.PARTIAL_TRANSCRIPT_KEY) {
                PartialTranscriptRow(text = state.partialTranscript)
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
}

@Composable
private fun PartialTranscriptRow(text: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(COMMAND_CHAT_PARTIAL_STT_TAG)
            .padding(horizontal = 4.dp, vertical = 2.dp)
    ) {
        Text(text = "HEARD", style = NxType.L4.copy(color = Nx.TextLo))
        Text(text = text, style = NxType.L2.copy(color = Nx.TextHi))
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
internal fun ThoughtTraceRow(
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
            .testTag("$COMMAND_CHAT_THOUGHT_TAG:$blockId")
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
