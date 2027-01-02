package dev.jpolson.nexuscore.engine.orchestrator

import dev.jpolson.nexuscore.engine.EngineTurnResult
import dev.jpolson.nexuscore.engine.ParsedToolCall

/**
 * If a provider emits [ParsedToolCall]s during the stream but drops them from the
 * completed result, keep the streamed calls so the orchestrator tool loop still runs.
 */
object StreamedToolCallFallback {
    fun resolve(
        completed: EngineTurnResult,
        streamed: List<ParsedToolCall>
    ): EngineTurnResult {
        if (completed.toolCalls.isNotEmpty() || streamed.isEmpty()) return completed
        return completed.copy(toolCalls = streamed.distinctBy { it.callId })
    }
}
