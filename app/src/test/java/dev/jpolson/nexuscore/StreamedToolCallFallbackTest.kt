package dev.jpolson.nexuscore

import dev.jpolson.nexuscore.core.contract.ComputeVenue
import dev.jpolson.nexuscore.engine.EngineTurnResult
import dev.jpolson.nexuscore.engine.ParsedToolCall
import dev.jpolson.nexuscore.engine.orchestrator.StreamedToolCallFallback
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class StreamedToolCallFallbackTest {

    private fun call(id: String, name: String) = ParsedToolCall(
        callId = id,
        toolName = name,
        arguments = buildJsonObject { }
    )

    @Test
    fun usesStreamedCallsWhenCompletedResultDroppedThem() {
        val streamed = listOf(call("c1", "device"), call("c1", "device"), call("c2", "memory_ops"))
        val completed = EngineTurnResult(text = "", venue = ComputeVenue.CLOUD_GEMINI)
        val resolved = StreamedToolCallFallback.resolve(completed, streamed)
        assertEquals(listOf("c1", "c2"), resolved.toolCalls.map { it.callId })
    }

    @Test
    fun keepsCompletedCallsWhenPresent() {
        val completedCalls = listOf(call("done", "screen"))
        val completed = EngineTurnResult(text = "ok", toolCalls = completedCalls)
        val resolved = StreamedToolCallFallback.resolve(completed, listOf(call("stream", "device")))
        assertSame(completed, resolved)
        assertEquals(completedCalls, resolved.toolCalls)
    }
}
