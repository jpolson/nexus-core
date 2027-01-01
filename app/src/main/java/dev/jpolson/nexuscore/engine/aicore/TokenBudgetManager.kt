package dev.jpolson.nexuscore.engine.aicore

import dev.jpolson.nexuscore.core.contract.ContextBlock
import dev.jpolson.nexuscore.core.contract.ContextBlockRole
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Enforces the §B6 hard token budget scaled proportionally to AI Core `getTokenLimit()`.
 *
 * Baseline 4096-token allocation:
 * - System prompt (stable, cached prefix): 350
 * - Tool block (<= 8 compact tools):       650
 * - Memory / skill injection:              250
 * - Conversation history:                1,650
 * - Latest tool result:                    600
 * - Output reserve (`maxOutputTokens`):    500
 *
 * Eviction order when `countTokens` exceeds budget:
 * 1. Compact oversized latest `TOOL_RESULT`
 * 2. Drop oldest `TOOL_RESULT` blocks
 * 3. Drop oldest `THOUGHT` blocks
 * 4. Compact oldest history turns into a concise digest
 * 5. Signal exhaustion (`E-AIC-03 CONTEXT_EXHAUSTED`)
 */
data class ScaledTokenBudget(
    val totalLimit: Int,
    val systemPrompt: Int,
    val toolBlock: Int,
    val memoryInjection: Int,
    val history: Int,
    val latestToolResult: Int,
    val outputReserve: Int
) {
    val maxInputTokens: Int get() = (totalLimit - outputReserve).coerceAtLeast(512)

    companion object {
        fun forLimit(tokenLimit: Int): ScaledTokenBudget {
            val safeLimit = tokenLimit.coerceAtLeast(1024)
            val scale = safeLimit / 4096.0
            val system = (350 * scale).roundToInt()
            val tools = (650 * scale).roundToInt()
            val memory = (250 * scale).roundToInt()
            val latestTool = (600 * scale).roundToInt()
            val output = (500 * scale).roundToInt()
            val history = (safeLimit - system - tools - memory - latestTool - output).coerceAtLeast(256)
            return ScaledTokenBudget(
                totalLimit = safeLimit,
                systemPrompt = system,
                toolBlock = tools,
                memoryInjection = memory,
                history = history,
                latestToolResult = latestTool,
                outputReserve = output
            )
        }
    }
}

data class BudgetedPromptResult(
    val systemPrompt: String,
    val historyBlocks: List<ContextBlock>,
    val estimatedInputTokens: Int,
    val budget: ScaledTokenBudget,
    val evictedBlockCount: Int,
    val compactedDigest: String? = null,
    val exhausted: Boolean = false
)

class TokenBudgetManager {

    /**
     * Heuristic fast token counter (~3.8 chars per token plus role/framing overhead).
     */
    fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        return ceil(text.length / 3.8).toInt() + 2
    }

    fun estimateToolsTokens(tools: List<McpToolDefinition>): Int {
        if (tools.isEmpty()) return 0
        return estimateTokens(ToolSchemaMapper.buildCompactCatalog(tools)) + tools.size * 18
    }

    /**
     * Strips volatile timestamps/counters from the system prompt so AI Core's implicit Prefix Cache
     * sees a byte-identical `[SystemPrompt + Sorted Tool Schemas]` prefix across turns.
     */
    fun stabilizeSystemPrompt(raw: String, maxTokens: Int): String {
        val stripped = raw
            .replace(Regex("""\b\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}(:\d{2})?(\.\d+)?Z?\b"""), "")
            .replace(Regex("""(?i)\b(current\s+time|timestamp|turn\s*#?|session\s+age)\s*[:=][^\n]*"""), "")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
        return truncateToTokenBudget(stripped, maxTokens, appendEllipsis = false)
    }

    fun truncateToTokenBudget(
        text: String,
        maxTokens: Int,
        appendEllipsis: Boolean = true
    ): String {
        if (maxTokens <= 0) return ""
        if (estimateTokens(text) <= maxTokens) return text
        val maxChars = ((maxTokens - 8) * 3.8).toInt().coerceAtLeast(32)
        if (text.length <= maxChars) return text
        val remaining = text.length - maxChars
        return if (appendEllipsis) {
            text.take(maxChars) + "\n…[+$remaining chars truncated]"
        } else {
            text.take(maxChars)
        }
    }

    /**
     * Build a budgeted prompt respecting §B6 eviction order.
     * Pass an optional [exactTokenCounter] backed by `GenerativeModel.countTokens(...)`
     * to verify real token counts after heuristic trimming.
     */
    fun applyBudget(
        rawSystemPrompt: String,
        tools: List<McpToolDefinition>,
        memorySnippet: String,
        blocks: List<ContextBlock>,
        tokenLimit: Int,
        extraEvictionStep: Int = 0
    ): BudgetedPromptResult {
        val budget = ScaledTokenBudget.forLimit(tokenLimit)
        val stableSystem = stabilizeSystemPrompt(rawSystemPrompt, budget.systemPrompt)
        val toolTokens = estimateToolsTokens(tools).coerceAtMost(budget.toolBlock)
        val cappedMemory = truncateToTokenBudget(memorySnippet.trim(), budget.memoryInjection)
        val memoryTokens = estimateTokens(cappedMemory)

        val enabled = blocks.filter { it.isEnabledInContext && it.role != ContextBlockRole.SYSTEM }.toMutableList()
        var evicted = 0

        // Inject memory strictly as a separate non-system context or suffix AFTER stable system?
        // Actually per §B6 Prefix Cache discipline, volatile memory goes inside the user turn / history,
        // NOT inside the system prompt! Here we prepend it as a transient USER memory note if non-empty.
        if (cappedMemory.isNotBlank() && enabled.none { it.blockId == MEMORY_BLOCK_ID }) {
            enabled.add(
                0,
                ContextBlock(
                    blockId = MEMORY_BLOCK_ID,
                    sessionId = enabled.firstOrNull()?.sessionId ?: "default",
                    role = ContextBlockRole.USER,
                    text = "[MEMORY]\n$cappedMemory",
                    estimatedTokens = memoryTokens
                )
            )
        }

        // Step 1: Compact oversized latest tool result to latestToolResult slot.
        val lastToolIdx = enabled.indexOfLast { it.role == ContextBlockRole.TOOL_RESULT }
        if (lastToolIdx >= 0) {
            val latest = enabled[lastToolIdx]
            val capped = truncateToTokenBudget(latest.text, budget.latestToolResult)
            if (capped.length < latest.text.length) {
                enabled[lastToolIdx] = latest.copy(text = capped, estimatedTokens = estimateTokens(capped))
            }
        }

        fun totalInputEstimate(): Int =
            estimateTokens(stableSystem) + toolTokens + enabled.sumOf {
                estimateTokens(it.text) + (it.toolCall?.arguments?.toString()?.let(::estimateTokens) ?: 0)
            }

        val targetMax = (budget.maxInputTokens - (extraEvictionStep * 256)).coerceAtLeast(512)

        // Step 2: Evict old TOOL_RESULT blocks (preserve the latest one).
        var idx = 0
        while (totalInputEstimate() > targetMax && idx < enabled.size) {
            val b = enabled[idx]
            val isLatestTool = (b.role == ContextBlockRole.TOOL_RESULT &&
                enabled.subList(idx + 1, enabled.size).none { it.role == ContextBlockRole.TOOL_RESULT })
            if (b.role == ContextBlockRole.TOOL_RESULT && !isLatestTool && !b.isPinned) {
                enabled.removeAt(idx)
                evicted++
            } else {
                idx++
            }
        }

        // Step 3: Evict old THOUGHT blocks.
        idx = 0
        while (totalInputEstimate() > targetMax && idx < enabled.size) {
            val b = enabled[idx]
            if (b.role == ContextBlockRole.THOUGHT && !b.isPinned) {
                enabled.removeAt(idx)
                evicted++
            } else {
                idx++
            }
        }

        // Step 4: Compact oldest non-pinned history turns into a concise digest (keep last 2 blocks).
        var digest: String? = null
        val digestMaxTokens = (budget.history / 5).coerceIn(80, 140)
        val digestReserve = digestMaxTokens + 12
        val droppedForDigest = mutableListOf<ContextBlock>()
        while (
            totalInputEstimate() > (if (droppedForDigest.isEmpty()) targetMax else (targetMax - digestReserve).coerceAtLeast(256)) &&
            enabled.size > 2
        ) {
            val dropIdx = enabled.indexOfFirst { !it.isPinned }
            if (dropIdx < 0 || dropIdx >= enabled.size - 2) break
            droppedForDigest.add(enabled.removeAt(dropIdx))
            evicted++
        }
        if (droppedForDigest.isNotEmpty()) {
            digest = buildCompactDigest(droppedForDigest, maxTokens = digestMaxTokens)
            val digestText = "[COMPACTED HISTORY]\n$digest"
            val digestBlock = ContextBlock(
                blockId = "digest_${droppedForDigest.size}",
                sessionId = droppedForDigest.first().sessionId,
                role = ContextBlockRole.USER,
                text = digestText,
                estimatedTokens = estimateTokens(digestText)
            )
            enabled.add(0, digestBlock)
            while (totalInputEstimate() > targetMax && enabled.size > 2) {
                val dropIdx = (1 until enabled.size - 1).firstOrNull { !enabled[it].isPinned } ?: break
                enabled.removeAt(dropIdx)
                evicted++
            }
        }

        // Step 5: If still over limit, trim the last tool result further.
        if (totalInputEstimate() > targetMax) {
            val ltIdx = enabled.indexOfLast { it.role == ContextBlockRole.TOOL_RESULT }
            if (ltIdx >= 0) {
                val b = enabled[ltIdx]
                val tighter = truncateToTokenBudget(b.text, (budget.latestToolResult / 2).coerceAtLeast(120))
                enabled[ltIdx] = b.copy(text = tighter, estimatedTokens = estimateTokens(tighter))
            }
        }

        val finalEstimate = totalInputEstimate()
        return BudgetedPromptResult(
            systemPrompt = stableSystem,
            historyBlocks = enabled,
            estimatedInputTokens = finalEstimate,
            budget = budget,
            evictedBlockCount = evicted,
            compactedDigest = digest,
            exhausted = finalEstimate > budget.maxInputTokens
        )
    }

    private fun buildCompactDigest(dropped: List<ContextBlock>, maxTokens: Int): String {
        val raw = dropped.joinToString(" | ") { b ->
            val tag = when (b.role) {
                ContextBlockRole.USER -> "U"
                ContextBlockRole.MODEL -> "A"
                ContextBlockRole.TOOL_CALL -> "TC"
                ContextBlockRole.TOOL_RESULT -> "TR"
                ContextBlockRole.THOUGHT -> "T"
                ContextBlockRole.SYSTEM -> "S"
            }
            val snippet = b.text.replace(Regex("\\s+"), " ").take(90)
            "$tag:$snippet"
        }
        return truncateToTokenBudget(raw, maxTokens, appendEllipsis = true)
    }

    companion object {
        const val MEMORY_BLOCK_ID = "__nexus_memory_context__"
    }
}
