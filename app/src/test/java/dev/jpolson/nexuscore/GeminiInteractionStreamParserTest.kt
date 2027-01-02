package dev.jpolson.nexuscore

import dev.jpolson.nexuscore.engine.EngineTurnEvent
import dev.jpolson.nexuscore.engine.cloud.GeminiInteractionStreamParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiInteractionStreamParserTest {

    @Test
    fun parsesMay2026FunctionCallStreamWithArgumentsDelta() {
        val parser = GeminiInteractionStreamParser()
        val events = mutableListOf<EngineTurnEvent>()

        events += parser.onSseEvent(
            "interaction.created",
            """{"interaction":{"id":"v1_turn1","status":"in_progress"},"event_type":"interaction.created"}"""
        )
        events += parser.onSseEvent(
            "step.start",
            """{"index":0,"step":{"type":"function_call","id":"un6k8t18","name":"get_weather","arguments":{}},"event_type":"step.start"}"""
        )
        events += parser.onSseEvent(
            "step.delta",
            """{"index":0,"delta":{"type":"arguments_delta","arguments":"{\"city\":"},"event_type":"step.delta"}"""
        )
        events += parser.onSseEvent(
            "step.delta",
            """{"index":0,"delta":{"type":"arguments_delta","arguments":"\"Berlin\"}"},"event_type":"step.delta"}"""
        )
        events += parser.onSseEvent(
            "step.stop",
            """{"index":0,"event_type":"step.stop"}"""
        )

        val toolEvents = events.filterIsInstance<EngineTurnEvent.ToolCallEmitted>()
        assertEquals(1, toolEvents.size)
        assertEquals("un6k8t18", toolEvents[0].call.callId)
        assertEquals("get_weather", toolEvents[0].call.toolName)
        assertEquals("Berlin", toolEvents[0].call.arguments["city"]?.toString()?.trim('"'))
        assertEquals("v1_turn1", parser.interactionId)
        assertEquals(1, parser.parsedToolCalls.size)
    }

    @Test
    fun parsesThoughtSummaryFromNestedContentText() {
        val parser = GeminiInteractionStreamParser()
        val events = parser.onSseEvent(
            "step.delta",
            """{"index":0,"delta":{"type":"thought_summary","content":{"type":"text","text":"Need the GCD of 1071 and 462."}},"event_type":"step.delta"}"""
        )
        val thoughts = events.filterIsInstance<EngineTurnEvent.ThoughtDelta>()
        assertEquals(1, thoughts.size)
        assertEquals("Need the GCD of 1071 and 462.", thoughts[0].delta)
        assertEquals("Need the GCD of 1071 and 462.", parser.thought)
    }

    @Test
    fun completedStepsFallbackEmitsFunctionCallWhenStreamMissedStop() {
        val parser = GeminiInteractionStreamParser()
        val events = parser.onSseEvent(
            "interaction.completed",
            """
            {"interaction":{"id":"v1_done","status":"requires_action","usage":{"total_input_tokens":7,"total_output_tokens":12,"total_tokens":19},"steps":[{"type":"function_call","id":"call_9","name":"phone.battery","arguments":{"detail":true}}]},"event_type":"interaction.completed"}
            """.trimIndent()
        )
        val toolEvents = events.filterIsInstance<EngineTurnEvent.ToolCallEmitted>()
        assertEquals(1, toolEvents.size)
        assertEquals("phone.battery", toolEvents[0].call.toolName)
        assertTrue(toolEvents[0].call.arguments["detail"].toString().contains("true"))
        assertEquals(7, parser.promptTokens)
        assertEquals(19, parser.totalTokens)
        assertEquals("v1_done", parser.interactionId)
    }

    @Test
    fun textDeltasAccumulateModelOutput() {
        val parser = GeminiInteractionStreamParser()
        parser.onSseEvent(
            "step.delta",
            """{"index":1,"delta":{"type":"text","text":"Hello"},"event_type":"step.delta"}"""
        )
        parser.onSseEvent(
            "step.delta",
            """{"index":1,"delta":{"type":"text","text":" world"},"event_type":"step.delta"}"""
        )
        assertEquals("Hello world", parser.text)
    }
}
