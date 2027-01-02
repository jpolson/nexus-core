package dev.jpolson.nexuscore.engine.cloud

import dev.jpolson.nexuscore.engine.EngineTurnEvent
import dev.jpolson.nexuscore.engine.GeneratedMedia
import dev.jpolson.nexuscore.engine.ParsedToolCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

/**
 * Parses Gemini Interactions API SSE events (`v1beta/interactions`, May 2026 `steps` schema).
 *
 * Function calls arrive as:
 * - `step.start` with `step.type == "function_call"`, plus `id` / `name` / empty `arguments`
 * - `step.delta` with `delta.type == "arguments_delta"` carrying partial JSON argument strings
 * - `step.stop` for that step `index`
 *
 * The legacy nested `step.function_call` object is still accepted as a fallback.
 */
class GeminiInteractionStreamParser(
    initialInteractionId: String? = null
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    var interactionId: String? = initialInteractionId
        private set
    var promptTokens: Int = 0
        private set
    var outputTokens: Int = 0
        private set
    var totalTokens: Int = 0
        private set

    private val textBuf = StringBuilder()
    private val thoughtBuf = StringBuilder()
    private val toolCalls = mutableListOf<ParsedToolCall>()
    private val generatedMedia = mutableListOf<GeneratedMedia>()

    private val pendingByIndex = LinkedHashMap<Int, PendingFunctionCall>()
    private val pendingById = LinkedHashMap<String, PendingFunctionCall>()
    private var activeStepIndex: Int = -1

    val text: String get() = textBuf.toString()
    val thought: String get() = thoughtBuf.toString()
    val parsedToolCalls: List<ParsedToolCall> get() = toolCalls.toList()
    val media: List<GeneratedMedia> get() = generatedMedia.toList()

    fun onSseEvent(eventType: String, rawData: String): List<EngineTurnEvent> {
        val trimmed = rawData.trim()
        if (trimmed.isEmpty() || trimmed == "[DONE]") return emptyList()
        val obj = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
            ?: return emptyList()
        val resolvedType = eventType.ifBlank {
            obj.string("event_type") ?: obj.string("event") ?: obj.string("type").orEmpty()
        }

        captureInteractionId(obj)

        return when (resolvedType) {
            "interaction.created" -> emptyList()
            "interaction.status_update" -> emptyList()
            "step.start" -> handleStepStart(obj)
            "step.delta", "content.delta" -> handleStepDelta(obj)
            "step.stop" -> handleStepStop(obj)
            "interaction.completed", "interaction.complete" -> handleCompleted(obj)
            "error" -> {
                val errMsg = ((obj["error"] as? JsonObject)?.string("message"))
                    ?: obj.string("message")
                    ?: trimmed
                throw GeminiInteractionStreamException(errMsg)
            }
            else -> emptyList()
        }
    }

    fun finalizePendingToolCalls(): List<EngineTurnEvent> {
        val events = mutableListOf<EngineTurnEvent>()
        val pending = (pendingByIndex.values + pendingById.values).distinct()
        for (call in pending) {
            emitIfReady(call, force = true)?.let { events += it }
        }
        pendingByIndex.clear()
        pendingById.clear()
        return events
    }

    private fun handleStepStart(obj: JsonObject): List<EngineTurnEvent> {
        val step = (obj["step"] as? JsonObject) ?: obj
        val index = obj.int("index") ?: step.int("index") ?: (pendingByIndex.size)
        activeStepIndex = index
        val events = mutableListOf<EngineTurnEvent>()

        val nested = step["function_call"] as? JsonObject
        val type = step.string("type").orEmpty()
        if (type == "function_call" || nested != null) {
            val src = nested ?: step
            val id = src.string("id") ?: step.string("id") ?: "fn_$index"
            val name = src.string("name") ?: step.string("name").orEmpty()
            val pending = PendingFunctionCall(index = index, id = id, name = name)
            pendingByIndex[index] = pending
            pendingById[id] = pending
            val argsEl = src["arguments"] ?: step["arguments"]
            when (argsEl) {
                is JsonObject -> if (argsEl.isNotEmpty()) pending.argumentsJson = argsEl
                is JsonPrimitive -> pending.argBuf.append(argsEl.content)
                else -> Unit
            }
        }
        return events
    }

    private fun handleStepDelta(obj: JsonObject): List<EngineTurnEvent> {
        val delta = (obj["delta"] as? JsonObject) ?: obj
        val index = obj.int("index") ?: activeStepIndex
        val deltaType = delta.string("type").orEmpty()
        val events = mutableListOf<EngineTurnEvent>()

        when (deltaType) {
            "text" -> {
                val t = delta.string("text").orEmpty()
                if (t.isNotEmpty()) {
                    textBuf.append(t)
                    events += EngineTurnEvent.TextDelta(t)
                }
            }
            "thought_summary", "thought" -> {
                val t = extractThoughtText(delta)
                if (t.isNotEmpty()) {
                    thoughtBuf.append(t)
                    events += EngineTurnEvent.ThoughtDelta(t)
                }
            }
            "thought_signature" -> Unit
            "image" -> {
                val mime = delta.string("mime_type") ?: delta.string("mimeType") ?: "image/png"
                val b64 = delta.string("data") ?: delta.string("bytes").orEmpty()
                if (b64.isNotEmpty()) {
                    val media = GeneratedMedia(mime, b64)
                    generatedMedia.add(media)
                    events += EngineTurnEvent.MediaGenerated(media)
                }
            }
            "arguments_delta" -> {
                val chunk = delta.string("arguments")
                    ?: delta.string("partial_json")
                    ?: delta.string("text")
                    ?: ""
                pendingFor(index, delta.string("id"))?.argBuf?.append(chunk)
            }
            "function_call" -> {
                val id = delta.string("id") ?: "fn_${pendingById.size}"
                val pending = pendingFor(index, id) ?: PendingFunctionCall(
                    index = index,
                    id = id,
                    name = delta.string("name").orEmpty()
                ).also {
                    pendingByIndex[index] = it
                    pendingById[id] = it
                }
                delta.string("name")?.let { pending.name = it }
                when (val argsEl = delta["arguments"]) {
                    is JsonObject -> if (argsEl.isNotEmpty()) pending.argumentsJson = argsEl
                    is JsonPrimitive -> pending.argBuf.append(argsEl.content)
                    else -> Unit
                }
            }
            else -> {
                delta.string("text")?.takeIf { it.isNotEmpty() }?.let { t ->
                    textBuf.append(t)
                    events += EngineTurnEvent.TextDelta(t)
                }
            }
        }
        return events
    }

    private fun handleStepStop(obj: JsonObject): List<EngineTurnEvent> {
        val step = obj["step"] as? JsonObject
        val index = obj.int("index") ?: step?.int("index") ?: activeStepIndex
        val id = step?.string("id")
            ?: (step?.get("function_call") as? JsonObject)?.string("id")
        val pending = pendingFor(index, id) ?: return emptyList()
        val emitted = emitIfReady(pending, force = true)
        pendingByIndex.remove(pending.index)
        pendingById.remove(pending.id)
        return listOfNotNull(emitted)
    }

    private fun handleCompleted(obj: JsonObject): List<EngineTurnEvent> {
        val interaction = (obj["interaction"] as? JsonObject) ?: obj
        (interaction["usage"] as? JsonObject)?.let { u ->
            promptTokens = u.int("total_input_tokens") ?: u.int("input_tokens") ?: promptTokens
            outputTokens = u.int("total_output_tokens") ?: u.int("output_tokens") ?: outputTokens
            totalTokens = u.int("total_tokens") ?: (promptTokens + outputTokens)
        }

        val events = mutableListOf<EngineTurnEvent>()
        events += finalizePendingToolCalls()

        val steps = interaction["steps"] as? JsonArray
        if (steps != null) {
            for (item in steps) {
                val step = item as? JsonObject ?: continue
                events += ingestCompletedStep(step)
            }
        }

        // Legacy outputs fallback (pre-May 2026 schema).
        val outputsEl = interaction["outputs"]
        if (outputsEl is JsonArray) {
            for (item in outputsEl) {
                val outObj = item as? JsonObject ?: continue
                events += ingestCompletedStep(outObj)
            }
        }
        return events
    }

    private fun ingestCompletedStep(step: JsonObject): List<EngineTurnEvent> {
        val events = mutableListOf<EngineTurnEvent>()
        when (step.string("type")) {
            "function_call" -> {
                val cid = step.string("id") ?: "fn_${UUID.randomUUID().toString().take(8)}"
                val name = step.string("name").orEmpty()
                val args = (step["arguments"] as? JsonObject) ?: JsonObject(emptyMap())
                if (name.isNotBlank() && toolCalls.none { it.callId == cid }) {
                    val parsed = ParsedToolCall(cid, name, args)
                    toolCalls.add(parsed)
                    events += EngineTurnEvent.ToolCallEmitted(parsed)
                }
            }
            "image" -> {
                val b64 = step.string("data").orEmpty()
                val mime = step.string("mime_type") ?: "image/png"
                if (b64.isNotEmpty() && generatedMedia.none { it.base64Data == b64 }) {
                    val media = GeneratedMedia(mime, b64)
                    generatedMedia.add(media)
                    events += EngineTurnEvent.MediaGenerated(media)
                }
            }
            "text", "model_output" -> {
                if (textBuf.isEmpty()) {
                    val t = step.string("text")
                        ?: ((step["content"] as? JsonArray)?.firstOrNull() as? JsonObject)?.string("text")
                    if (!t.isNullOrEmpty()) {
                        textBuf.append(t)
                        events += EngineTurnEvent.TextDelta(t)
                    }
                }
            }
        }
        return events
    }

    private fun emitIfReady(pending: PendingFunctionCall, force: Boolean): EngineTurnEvent.ToolCallEmitted? {
        if (pending.emitted) return null
        if (pending.name.isBlank()) return null
        val args = pending.resolvedArguments() ?: if (force) JsonObject(emptyMap()) else return null
        pending.emitted = true
        val parsed = ParsedToolCall(pending.id, pending.name, args)
        if (toolCalls.none { it.callId == parsed.callId }) {
            toolCalls.add(parsed)
            return EngineTurnEvent.ToolCallEmitted(parsed)
        }
        return null
    }

    private fun pendingFor(index: Int, id: String?): PendingFunctionCall? {
        if (!id.isNullOrBlank()) pendingById[id]?.let { return it }
        return pendingByIndex[index]
    }

    private fun captureInteractionId(obj: JsonObject) {
        val id = obj.string("interaction_id")
            ?: (obj["interaction"] as? JsonObject)?.string("id")
        if (!id.isNullOrBlank()) interactionId = id
    }

    private fun extractThoughtText(delta: JsonObject): String {
        delta.string("text")?.takeIf { it.isNotEmpty() }?.let { return it }
        delta.string("summary")?.takeIf { it.isNotEmpty() }?.let { return it }
        delta.string("thought")?.takeIf { it.isNotEmpty() }?.let { return it }
        val content = delta["content"]
        if (content is JsonObject) {
            content.string("text")?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        if (content is JsonPrimitive) {
            content.contentOrNull?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return ""
    }

    private class PendingFunctionCall(
        val index: Int,
        var id: String,
        var name: String,
        val argBuf: StringBuilder = StringBuilder(),
        var argumentsJson: JsonObject? = null,
        var emitted: Boolean = false
    ) {
        fun resolvedArguments(): JsonObject? {
            argumentsJson?.let { return it }
            val raw = argBuf.toString().trim()
            if (raw.isEmpty()) return null
            return runCatching {
                Json.parseToJsonElement(raw) as? JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
        }
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull
}

class GeminiInteractionStreamException(message: String) : RuntimeException(message)
