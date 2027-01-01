package dev.jpolson.nexuscore.engine.cloud

import android.os.SystemClock
import dev.jpolson.nexuscore.core.contract.ComputeVenue
import dev.jpolson.nexuscore.core.contract.ContextBlock
import dev.jpolson.nexuscore.core.contract.ContextBlockRole
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import dev.jpolson.nexuscore.core.contract.SamplingParameters
import dev.jpolson.nexuscore.engine.EngineTurnEvent
import dev.jpolson.nexuscore.engine.EngineTurnResult
import dev.jpolson.nexuscore.engine.InferenceException
import dev.jpolson.nexuscore.engine.MultiProviderConfig
import dev.jpolson.nexuscore.engine.ParsedToolCall
import dev.jpolson.nexuscore.engine.ProviderKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Multi-provider streaming client supporting:
 * 1. **OpenAI-compatible Chat Completions** (`POST {baseUrl}/chat/completions`) for:
 *    - xAI Grok (`https://api.x.ai/v1`)
 *    - OpenRouter (`https://openrouter.ai/api/v1`)
 *    - Ollama / vLLM on Tailscale/LAN/Arch (`http://127.0.0.1:11434/v1`)
 * 2. **Anthropic Messages API** (`POST {baseUrl}/messages`, `anthropic-version: 2023-06-01`,
 *    native `tool_use` / `tool_result` SSE streaming).
 */
class MultiProviderEngine(
    private val okHttpClient: OkHttpClient
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = false
    }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val activeCalls = CopyOnWriteArraySet<Call>()

    fun cancelAllActiveCalls() {
        activeCalls.forEach { runCatching { it.cancel() } }
        activeCalls.clear()
    }

    fun generateTurnStream(
        config: MultiProviderConfig,
        systemPrompt: String,
        historyBlocks: List<ContextBlock>,
        tools: List<McpToolDefinition>,
        sampling: SamplingParameters
    ): Flow<EngineTurnEvent> = when (config.kind) {
        ProviderKind.OPENAI_COMPATIBLE -> streamOpenAiCompatible(
            config = config,
            systemPrompt = systemPrompt,
            historyBlocks = historyBlocks,
            tools = tools,
            sampling = sampling
        )
        ProviderKind.ANTHROPIC_MESSAGES -> streamAnthropicMessages(
            config = config,
            systemPrompt = systemPrompt,
            historyBlocks = historyBlocks,
            tools = tools,
            sampling = sampling
        )
    }

    private fun streamOpenAiCompatible(
        config: MultiProviderConfig,
        systemPrompt: String,
        historyBlocks: List<ContextBlock>,
        tools: List<McpToolDefinition>,
        sampling: SamplingParameters
    ): Flow<EngineTurnEvent> = callbackFlow {
        val startMs = SystemClock.elapsedRealtime()
        val payload = buildJsonObject {
            put("model", config.modelId)
            put("stream", true)
            put("temperature", sampling.temperature.toDouble())
            put("max_tokens", sampling.maxOutputTokens)
            putJsonObject("stream_options") { put("include_usage", true) }

            putJsonArray("messages") {
                if (systemPrompt.isNotBlank()) {
                    addJsonObject {
                        put("role", "system")
                        put("content", systemPrompt)
                    }
                }
                for (b in historyBlocks.filter { it.isEnabledInContext && it.role != ContextBlockRole.SYSTEM && it.role != ContextBlockRole.THOUGHT }) {
                    when (b.role) {
                        ContextBlockRole.USER -> addJsonObject {
                            put("role", "user")
                            put("content", b.text)
                        }
                        ContextBlockRole.MODEL -> if (b.text.isNotBlank()) {
                            addJsonObject {
                                put("role", "assistant")
                                put("content", b.text)
                            }
                        }
                        ContextBlockRole.TOOL_CALL -> b.toolCall?.let { tc ->
                            addJsonObject {
                                put("role", "assistant")
                                put("content", "")
                                putJsonArray("tool_calls") {
                                    addJsonObject {
                                        put("id", tc.callId)
                                        put("type", "function")
                                        putJsonObject("function") {
                                            put("name", tc.toolName)
                                            put("arguments", tc.arguments.toString())
                                        }
                                    }
                                }
                            }
                        }
                        ContextBlockRole.TOOL_RESULT -> b.toolResult?.let { tr ->
                            addJsonObject {
                                put("role", "tool")
                                put("tool_call_id", tr.callId)
                                put("content", b.text)
                            }
                        }
                        ContextBlockRole.THOUGHT, ContextBlockRole.SYSTEM -> Unit
                    }
                }
            }

            if (tools.isNotEmpty()) {
                putJsonArray("tools") {
                    for (tool in tools.filter { it.enabled }) {
                        addJsonObject {
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", tool.name)
                                put("description", tool.description)
                                put("parameters", tool.rawJsonSchema ?: buildJsonSchemaObject(tool))
                            }
                        }
                    }
                }
            }
        }

        val url = "${config.baseUrl.trimEnd('/')}/chat/completions"
        val reqBuilder = Request.Builder()
            .url(url)
            .addHeader("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody(jsonMediaType))

        config.apiKey?.trim()?.takeIf { it.isNotEmpty() }?.let {
            reqBuilder.addHeader("Authorization", "Bearer $it")
        }
        config.extraHeaders.forEach { (k, v) -> reqBuilder.addHeader(k, v) }

        val call = okHttpClient.newCall(reqBuilder.build())
        activeCalls.add(call)

        val textBuf = StringBuilder()
        val thoughtBuf = StringBuilder()
        val toolCallAccum = LinkedHashMap<Int, Triple<StringBuilder, StringBuilder, StringBuilder>>()
        var promptTokens = 0
        var outputTokens = 0
        var totalTokens = 0

        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = resp.body?.string().orEmpty().take(500)
                    throw InferenceException(
                        code = InferenceException.CODE_CLOUD_HTTP_ERROR,
                        message = "${config.displayName} HTTP ${resp.code}: $err",
                        recoverable = resp.code >= 500 || resp.code == 429
                    )
                }
                val body = resp.body ?: throw IOException("Empty response body from ${config.displayName}")
                val contentType = resp.header("Content-Type").orEmpty()

                if (!contentType.contains("event-stream", ignoreCase = true)) {
                    // Non-streaming JSON fallback for local servers that ignore stream:true
                    val obj = json.parseToJsonElement(body.string()) as? JsonObject ?: JsonObject(emptyMap())
                    val choice = (obj["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
                    val msg = choice?.get("message") as? JsonObject
                    val content = (msg?.get("content") as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (content.isNotEmpty()) {
                        textBuf.append(content)
                        trySend(EngineTurnEvent.TextDelta(content))
                    }
                    (msg?.get("tool_calls") as? JsonArray)?.forEachIndexed { idx, el ->
                        val tc = el as? JsonObject ?: return@forEachIndexed
                        val id = (tc["id"] as? JsonPrimitive)?.contentOrNull ?: "oai_$idx"
                        val fn = tc["function"] as? JsonObject
                        val name = (fn?.get("name") as? JsonPrimitive)?.contentOrNull.orEmpty()
                        val rawArgs = (fn?.get("arguments") as? JsonPrimitive)?.contentOrNull.orEmpty()
                        val acc = toolCallAccum.getOrPut(idx) {
                            Triple(StringBuilder(), StringBuilder(), StringBuilder())
                        }
                        acc.first.append(id)
                        acc.second.append(name)
                        acc.third.append(rawArgs)
                    }
                    (obj["usage"] as? JsonObject)?.let { u ->
                        promptTokens = (u["prompt_tokens"] as? JsonPrimitive)?.intOrNull ?: 0
                        outputTokens = (u["completion_tokens"] as? JsonPrimitive)?.intOrNull ?: 0
                        totalTokens = (u["total_tokens"] as? JsonPrimitive)?.intOrNull ?: (promptTokens + outputTokens)
                    }
                } else {
                    val source = body.source()
                    while (!source.exhausted()) {
                        val line = source.readUtf8Line() ?: break
                        if (!line.startsWith("data:")) continue
                        val raw = line.removePrefix("data:").trim()
                        if (raw.isEmpty() || raw == "[DONE]") break

                        val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: continue
                        (obj["usage"] as? JsonObject)?.let { u ->
                            promptTokens = (u["prompt_tokens"] as? JsonPrimitive)?.intOrNull ?: promptTokens
                            outputTokens = (u["completion_tokens"] as? JsonPrimitive)?.intOrNull ?: outputTokens
                            totalTokens = (u["total_tokens"] as? JsonPrimitive)?.intOrNull ?: (promptTokens + outputTokens)
                        }
                        val firstChoice = (obj["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
                        val delta = firstChoice?.get("delta") as? JsonObject ?: continue

                        (delta["reasoning_content"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }?.let { r ->
                            thoughtBuf.append(r)
                            trySend(EngineTurnEvent.ThoughtDelta(r))
                        }
                        (delta["content"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }?.let { t ->
                            textBuf.append(t)
                            trySend(EngineTurnEvent.TextDelta(t))
                        }
                        (delta["tool_calls"] as? JsonArray)?.forEach { tcEl ->
                            val tcObj = tcEl as? JsonObject ?: return@forEach
                            val idx = (tcObj["index"] as? JsonPrimitive)?.intOrNull ?: 0
                            val acc = toolCallAccum.getOrPut(idx) {
                                Triple(StringBuilder(), StringBuilder(), StringBuilder())
                            }
                            (tcObj["id"] as? JsonPrimitive)?.contentOrNull?.let { acc.first.append(it) }
                            val fnObj = tcObj["function"] as? JsonObject
                            (fnObj?.get("name") as? JsonPrimitive)?.contentOrNull?.let { acc.second.append(it) }
                            (fnObj?.get("arguments") as? JsonPrimitive)?.contentOrNull?.let { acc.third.append(it) }
                        }
                    }
                }
            }
        } catch (e: IOException) {
            if (call.isCanceled()) {
                throw InferenceException(
                    code = InferenceException.CODE_CANCELLED,
                    message = "${config.displayName} call cancelled",
                    recoverable = true,
                    cause = e
                )
            }
            throw InferenceException(
                code = InferenceException.CODE_CLOUD_HTTP_ERROR,
                message = "${config.displayName} network error: ${e.message}",
                recoverable = true,
                cause = e
            )
        } finally {
            activeCalls.remove(call)
        }

        val parsedCalls = toolCallAccum.values.mapNotNull { (idBuf, nameBuf, argsBuf) ->
            val name = nameBuf.toString().trim()
            if (name.isEmpty()) return@mapNotNull null
            val cid = idBuf.toString().ifBlank { "oai_${UUID.randomUUID().toString().take(8)}" }
            val args = runCatching {
                val s = argsBuf.toString().trim()
                if (s.isEmpty()) JsonObject(emptyMap()) else json.parseToJsonElement(s).jsonObject
            }.getOrDefault(JsonObject(emptyMap()))
            ParsedToolCall(cid, name, args).also {
                trySend(EngineTurnEvent.ToolCallEmitted(it))
            }
        }

        val latencyMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
        if (totalTokens == 0) {
            outputTokens = ((textBuf.length + thoughtBuf.length) / 3.8).toInt().coerceAtLeast(1)
            totalTokens = promptTokens + outputTokens
        }
        val tps = (outputTokens * 1000f / latencyMs).coerceAtLeast(0f)

        trySend(
            EngineTurnEvent.Completed(
                EngineTurnResult(
                    text = textBuf.toString(),
                    thought = thoughtBuf.toString(),
                    toolCalls = parsedCalls,
                    promptTokens = promptTokens,
                    outputTokens = outputTokens,
                    totalTokens = totalTokens,
                    latencyMs = latencyMs,
                    tokensPerSec = tps,
                    modelName = "${config.providerId}:${config.modelId}",
                    venue = if (config.isLocalLoopback) ComputeVenue.LOCAL_ARCH_PROOT else ComputeVenue.CLOUD_MULTI_PROVIDER
                )
            )
        )
        close()
        awaitClose {
            activeCalls.remove(call)
            runCatching { call.cancel() }
        }
    }.flowOn(Dispatchers.IO)

    private fun streamAnthropicMessages(
        config: MultiProviderConfig,
        systemPrompt: String,
        historyBlocks: List<ContextBlock>,
        tools: List<McpToolDefinition>,
        sampling: SamplingParameters
    ): Flow<EngineTurnEvent> = callbackFlow {
        val apiKey = config.apiKey?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            throw InferenceException(
                code = InferenceException.CODE_CLOUD_AUTH_MISSING,
                message = "${InferenceException.CODE_CLOUD_AUTH_MISSING} Missing Anthropic API key",
                recoverable = false
            )
        }
        val startMs = SystemClock.elapsedRealtime()

        val payload = buildJsonObject {
            put("model", config.modelId)
            put("max_tokens", sampling.maxOutputTokens.coerceAtLeast(128))
            put("stream", true)
            if (systemPrompt.isNotBlank()) put("system", systemPrompt)

            putJsonArray("messages") {
                for (b in historyBlocks.filter { it.isEnabledInContext && it.role != ContextBlockRole.SYSTEM && it.role != ContextBlockRole.THOUGHT }) {
                    when (b.role) {
                        ContextBlockRole.USER -> addJsonObject {
                            put("role", "user")
                            put("content", b.text)
                        }
                        ContextBlockRole.MODEL -> if (b.text.isNotBlank()) {
                            addJsonObject {
                                put("role", "assistant")
                                put("content", b.text)
                            }
                        }
                        ContextBlockRole.TOOL_CALL -> b.toolCall?.let { tc ->
                            addJsonObject {
                                put("role", "assistant")
                                putJsonArray("content") {
                                    addJsonObject {
                                        put("type", "tool_use")
                                        put("id", tc.callId)
                                        put("name", tc.toolName)
                                        put("input", tc.arguments)
                                    }
                                }
                            }
                        }
                        ContextBlockRole.TOOL_RESULT -> b.toolResult?.let { tr ->
                            addJsonObject {
                                put("role", "user")
                                putJsonArray("content") {
                                    addJsonObject {
                                        put("type", "tool_result")
                                        put("tool_use_id", tr.callId)
                                        put("is_error", tr.isError)
                                        put("content", b.text)
                                    }
                                }
                            }
                        }
                        ContextBlockRole.THOUGHT, ContextBlockRole.SYSTEM -> Unit
                    }
                }
            }

            if (tools.isNotEmpty()) {
                putJsonArray("tools") {
                    for (tool in tools.filter { it.enabled }) {
                        addJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            put("input_schema", tool.rawJsonSchema ?: buildJsonSchemaObject(tool))
                        }
                    }
                }
            }
        }

        val reqBuilder = Request.Builder()
            .url("${config.baseUrl.trimEnd('/')}/messages")
            .addHeader("x-api-key", apiKey)
            .addHeader("anthropic-version", ANTHROPIC_VERSION)
            .addHeader("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody(jsonMediaType))
        config.extraHeaders.forEach { (k, v) -> reqBuilder.addHeader(k, v) }

        val call = okHttpClient.newCall(reqBuilder.build())
        activeCalls.add(call)

        val textBuf = StringBuilder()
        val thoughtBuf = StringBuilder()
        val toolBlocks = LinkedHashMap<Int, Triple<String, String, StringBuilder>>()
        val parsedCalls = mutableListOf<ParsedToolCall>()
        var promptTokens = 0
        var outputTokens = 0

        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = resp.body?.string().orEmpty().take(500)
                    throw InferenceException(
                        code = InferenceException.CODE_CLOUD_HTTP_ERROR,
                        message = "Anthropic HTTP ${resp.code}: $err",
                        recoverable = resp.code >= 500 || resp.code == 429
                    )
                }
                val source = resp.body?.source() ?: throw IOException("Empty response body from Anthropic")
                var currentEvent = ""
                val dataBuf = StringBuilder()

                fun dispatch() {
                    val raw = dataBuf.toString().trim()
                    dataBuf.clear()
                    val ev = currentEvent
                    currentEvent = ""
                    if (raw.isEmpty()) return
                    val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return
                    val type = ev.ifBlank { (obj["type"] as? JsonPrimitive)?.contentOrNull.orEmpty() }

                    when (type) {
                        "message_start" -> {
                            ((obj["message"] as? JsonObject)?.get("usage") as? JsonObject)?.let { u ->
                                promptTokens = (u["input_tokens"] as? JsonPrimitive)?.intOrNull ?: promptTokens
                            }
                        }
                        "content_block_start" -> {
                            val idx = (obj["index"] as? JsonPrimitive)?.intOrNull ?: 0
                            val cb = obj["content_block"] as? JsonObject ?: return
                            if ((cb["type"] as? JsonPrimitive)?.contentOrNull == "tool_use") {
                                val id = (cb["id"] as? JsonPrimitive)?.contentOrNull
                                    ?: "ant_${UUID.randomUUID().toString().take(8)}"
                                val name = (cb["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                                toolBlocks[idx] = Triple(id, name, StringBuilder())
                            }
                        }
                        "content_block_delta" -> {
                            val idx = (obj["index"] as? JsonPrimitive)?.intOrNull ?: 0
                            val delta = obj["delta"] as? JsonObject ?: return
                            when ((delta["type"] as? JsonPrimitive)?.contentOrNull) {
                                "text_delta" -> {
                                    (delta["text"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }?.let { t ->
                                        textBuf.append(t)
                                        trySend(EngineTurnEvent.TextDelta(t))
                                    }
                                }
                                "thinking_delta" -> {
                                    (delta["thinking"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }?.let { r ->
                                        thoughtBuf.append(r)
                                        trySend(EngineTurnEvent.ThoughtDelta(r))
                                    }
                                }
                                "input_json_delta" -> {
                                    (delta["partial_json"] as? JsonPrimitive)?.contentOrNull?.let { part ->
                                        toolBlocks[idx]?.third?.append(part)
                                    }
                                }
                            }
                        }
                        "content_block_stop" -> {
                            val idx = (obj["index"] as? JsonPrimitive)?.intOrNull ?: 0
                            val tb = toolBlocks.remove(idx) ?: return
                            val rawArgs = tb.third.toString().trim()
                            val args = runCatching {
                                if (rawArgs.isEmpty()) JsonObject(emptyMap())
                                else (json.parseToJsonElement(rawArgs) as? JsonObject) ?: JsonObject(emptyMap())
                            }.getOrDefault(JsonObject(emptyMap()))
                            val parsed = ParsedToolCall(tb.first, tb.second, args)
                            parsedCalls.add(parsed)
                            trySend(EngineTurnEvent.ToolCallEmitted(parsed))
                        }
                        "message_delta" -> {
                            (obj["usage"] as? JsonObject)?.let { u ->
                                outputTokens = (u["output_tokens"] as? JsonPrimitive)?.intOrNull ?: outputTokens
                            }
                        }
                        "error" -> {
                            val msg = ((obj["error"] as? JsonObject)?.get("message") as? JsonPrimitive)?.contentOrNull ?: raw
                            throw InferenceException(
                                code = InferenceException.CODE_CLOUD_HTTP_ERROR,
                                message = "Anthropic stream error: $msg",
                                recoverable = true
                            )
                        }
                    }
                }

                while (!source.exhausted()) {
                    val line = source.readUtf8Line() ?: break
                    when {
                        line.isEmpty() -> dispatch()
                        line.startsWith("event:") -> currentEvent = line.removePrefix("event:").trim()
                        line.startsWith("data:") -> {
                            if (dataBuf.isNotEmpty()) dataBuf.append('\n')
                            dataBuf.append(line.removePrefix("data:").trim())
                        }
                    }
                }
                if (dataBuf.isNotEmpty()) dispatch()
            }
        } catch (e: IOException) {
            if (call.isCanceled()) {
                throw InferenceException(
                    code = InferenceException.CODE_CANCELLED,
                    message = "Anthropic call cancelled",
                    recoverable = true,
                    cause = e
                )
            }
            throw InferenceException(
                code = InferenceException.CODE_CLOUD_HTTP_ERROR,
                message = "Anthropic network error: ${e.message}",
                recoverable = true,
                cause = e
            )
        } finally {
            activeCalls.remove(call)
        }

        val latencyMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
        if (outputTokens == 0) {
            outputTokens = ((textBuf.length + thoughtBuf.length) / 3.8).toInt().coerceAtLeast(1)
        }
        val totalTokens = promptTokens + outputTokens
        val tps = (outputTokens * 1000f / latencyMs).coerceAtLeast(0f)

        trySend(
            EngineTurnEvent.Completed(
                EngineTurnResult(
                    text = textBuf.toString(),
                    thought = thoughtBuf.toString(),
                    toolCalls = parsedCalls,
                    promptTokens = promptTokens,
                    outputTokens = outputTokens,
                    totalTokens = totalTokens,
                    latencyMs = latencyMs,
                    tokensPerSec = tps,
                    modelName = "anthropic:${config.modelId}",
                    venue = ComputeVenue.CLOUD_MULTI_PROVIDER
                )
            )
        )
        close()
        awaitClose {
            activeCalls.remove(call)
            runCatching { call.cancel() }
        }
    }.flowOn(Dispatchers.IO)

    private fun buildJsonSchemaObject(tool: McpToolDefinition): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            for (p in tool.parameters) {
                putJsonObject(p.name) {
                    put("type", p.type)
                    put("description", p.description)
                    if (p.enumValues.isNotEmpty()) {
                        put("enum", buildJsonArray {
                            p.enumValues.forEach { add(JsonPrimitive(it)) }
                        })
                    }
                }
            }
        }
        val req = tool.parameters.filter { it.required }.map { it.name }
        if (req.isNotEmpty()) {
            put("required", buildJsonArray { req.forEach { add(JsonPrimitive(it)) } })
        }
    }

    companion object {
        const val ANTHROPIC_VERSION = "2023-06-01"
    }
}
