package dev.jpolson.nexuscore.engine.cloud

import android.os.SystemClock
import dev.jpolson.nexuscore.core.contract.ComputeVenue
import dev.jpolson.nexuscore.core.contract.ContextBlock
import dev.jpolson.nexuscore.core.contract.ContextBlockRole
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import dev.jpolson.nexuscore.core.contract.SamplingParameters
import dev.jpolson.nexuscore.engine.EngineTurnEvent
import dev.jpolson.nexuscore.engine.EngineTurnResult
import dev.jpolson.nexuscore.engine.EscalationDecision
import dev.jpolson.nexuscore.engine.GeneratedMedia
import dev.jpolson.nexuscore.engine.InferenceException
import dev.jpolson.nexuscore.engine.MediaAttachment
import dev.jpolson.nexuscore.engine.ParsedToolCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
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
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Modern Gemini Cloud engine using:
 * - **Gemini Interactions API**: `POST https://generativelanguage.googleapis.com/v1beta/interactions`
 *   with `x-goog-api-key`, SSE streaming (`interaction.created`, `step.start`, `step.delta`,
 *   `step.stop`, `interaction.completed`), `previous_interaction_id`, and `function_call` / `function_result`.
 * - **Gemini Decision 2**: `POST https://generativelanguage.googleapis.com/v1beta/decisions`
 *   (`model: "gemini-decision-2"`) returning calibrated `noul` probability `[0, 1]` + confidence,
 *   plus a zero-latency offline heuristic scorer.
 */
class GeminiCloudEngine(
    private val okHttpClient: OkHttpClient,
    private val apiKeyProvider: () -> String?,
    private val baseUrl: String = DEFAULT_BASE_URL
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

    /**
     * Stream an interaction turn over SSE from the Gemini Interactions API.
     */
    fun generateInteractionStream(
        model: String = MODEL_HELIUM,
        systemPrompt: String,
        historyBlocks: List<ContextBlock>,
        tools: List<McpToolDefinition>,
        sampling: SamplingParameters,
        previousInteractionId: String? = null,
        mediaAttachments: List<MediaAttachment> = emptyList(),
        requestImageOutput: Boolean = false
    ): Flow<EngineTurnEvent> = callbackFlow {
        val apiKey = apiKeyProvider()?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            throw InferenceException(
                code = InferenceException.CODE_CLOUD_AUTH_MISSING,
                message = "${InferenceException.CODE_CLOUD_AUTH_MISSING} Missing Gemini API key",
                recoverable = false
            )
        }

        val startMs = SystemClock.elapsedRealtime()
        val payload = buildInteractionPayload(
            model = model,
            systemPrompt = systemPrompt,
            historyBlocks = historyBlocks,
            tools = tools,
            sampling = sampling,
            previousInteractionId = previousInteractionId,
            mediaAttachments = mediaAttachments,
            requestImageOutput = requestImageOutput,
            stream = true
        )

        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/interactions")
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        val call = okHttpClient.newCall(request)
        activeCalls.add(call)

        var interactionId: String? = previousInteractionId
        val textBuf = StringBuilder()
        val thoughtBuf = StringBuilder()
        val toolCalls = mutableListOf<ParsedToolCall>()
        val generatedMedia = mutableListOf<GeneratedMedia>()
        var promptTokens = 0
        var outputTokens = 0
        var totalTokens = 0

        // Partial function call buffers keyed by step/call index
        val pendingFnName = LinkedHashMap<String, String>()
        val pendingFnArgs = LinkedHashMap<String, StringBuilder>()

        try {
            val response = call.execute()
            response.use { resp ->
                if (!resp.isSuccessful) {
                    val errBody = resp.body?.string().orEmpty().take(500)
                    throw InferenceException(
                        code = InferenceException.CODE_CLOUD_HTTP_ERROR,
                        message = "${InferenceException.CODE_CLOUD_HTTP_ERROR} HTTP ${resp.code}: $errBody",
                        recoverable = resp.code >= 500 || resp.code == 429
                    )
                }

                val body = resp.body ?: throw IOException("Empty response body from Interactions API")
                val source = body.source()
                var currentEvent = ""
                val dataLines = StringBuilder()

                fun dispatchEvent() {
                    val rawData = dataLines.toString().trim()
                    dataLines.clear()
                    val eventType = currentEvent
                    currentEvent = ""
                    if (rawData.isEmpty() || rawData == "[DONE]") return

                    val obj = runCatching { json.parseToJsonElement(rawData) as? JsonObject }.getOrNull() ?: return
                    val resolvedType = eventType.ifBlank {
                        (obj["event"] as? JsonPrimitive)?.contentOrNull
                            ?: (obj["type"] as? JsonPrimitive)?.contentOrNull
                            ?: ""
                    }

                    // Capture interaction_id whenever present
                    ((obj["interaction_id"] ?: obj["id"] ?: (obj["interaction"] as? JsonObject)?.get("id")) as? JsonPrimitive)
                        ?.contentOrNull
                        ?.takeIf { it.isNotBlank() }
                        ?.let { interactionId = it }

                    when (resolvedType) {
                        "interaction.created" -> Unit

                        "step.start" -> {
                            val step = (obj["step"] as? JsonObject) ?: obj
                            val stepId = (step["id"] as? JsonPrimitive)?.contentOrNull ?: "0"
                            val fnObj = step["function_call"] as? JsonObject
                            if (fnObj != null) {
                                val fnName = (fnObj["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                                val cid = (fnObj["id"] as? JsonPrimitive)?.contentOrNull ?: stepId
                                pendingFnName[cid] = fnName
                                pendingFnArgs.getOrPut(cid) { StringBuilder() }
                                val argsEl = fnObj["arguments"]
                                if (argsEl is JsonObject) {
                                    val parsed = ParsedToolCall(cid, fnName, argsEl)
                                    if (toolCalls.none { it.callId == cid }) {
                                        toolCalls.add(parsed)
                                        trySend(EngineTurnEvent.ToolCallEmitted(parsed))
                                    }
                                }
                            }
                        }

                        "step.delta", "content.delta" -> {
                            val delta = (obj["delta"] as? JsonObject) ?: obj
                            val deltaType = (delta["type"] as? JsonPrimitive)?.contentOrNull.orEmpty()

                            when (deltaType) {
                                "text" -> {
                                    val t = (delta["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                                    if (t.isNotEmpty()) {
                                        textBuf.append(t)
                                        trySend(EngineTurnEvent.TextDelta(t))
                                    }
                                }
                                "thought_summary", "thought" -> {
                                    val t = (delta["text"] as? JsonPrimitive)?.contentOrNull
                                        ?: (delta["summary"] as? JsonPrimitive)?.contentOrNull
                                        ?: (delta["thought"] as? JsonPrimitive)?.contentOrNull
                                        ?: ""
                                    if (t.isNotEmpty()) {
                                        thoughtBuf.append(t)
                                        trySend(EngineTurnEvent.ThoughtDelta(t))
                                    }
                                }
                                "image" -> {
                                    val mime = (delta["mime_type"] as? JsonPrimitive)?.contentOrNull
                                        ?: (delta["mimeType"] as? JsonPrimitive)?.contentOrNull
                                        ?: "image/png"
                                    val b64 = (delta["data"] as? JsonPrimitive)?.contentOrNull
                                        ?: (delta["bytes"] as? JsonPrimitive)?.contentOrNull
                                        ?: ""
                                    if (b64.isNotEmpty()) {
                                        val media = GeneratedMedia(mime, b64)
                                        generatedMedia.add(media)
                                        trySend(EngineTurnEvent.MediaGenerated(media))
                                    }
                                }
                                "function_call" -> {
                                    val cid = (delta["id"] as? JsonPrimitive)?.contentOrNull ?: "fn_${pendingFnName.size}"
                                    (delta["name"] as? JsonPrimitive)?.contentOrNull?.let { pendingFnName[cid] = it }
                                    val argsEl = delta["arguments"]
                                    if (argsEl is JsonObject) {
                                        val name = pendingFnName[cid].orEmpty()
                                        if (name.isNotBlank() && toolCalls.none { it.callId == cid }) {
                                            val parsed = ParsedToolCall(cid, name, argsEl)
                                            toolCalls.add(parsed)
                                            trySend(EngineTurnEvent.ToolCallEmitted(parsed))
                                        }
                                    } else if (argsEl is JsonPrimitive) {
                                        pendingFnArgs.getOrPut(cid) { StringBuilder() }.append(argsEl.content)
                                    }
                                }
                                else -> {
                                    (delta["text"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }?.let {
                                        textBuf.append(it)
                                        trySend(EngineTurnEvent.TextDelta(it))
                                    }
                                }
                            }
                        }

                        "step.stop" -> {
                            val step = (obj["step"] as? JsonObject) ?: obj
                            val cid = (step["id"] as? JsonPrimitive)?.contentOrNull
                                ?: ((step["function_call"] as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull
                            if (cid != null && pendingFnName.containsKey(cid) && toolCalls.none { it.callId == cid }) {
                                val rawArgs = pendingFnArgs[cid]?.toString().orEmpty()
                                val argsObj = runCatching {
                                    if (rawArgs.isBlank()) JsonObject(emptyMap())
                                    else (json.parseToJsonElement(rawArgs) as? JsonObject) ?: JsonObject(emptyMap())
                                }.getOrDefault(JsonObject(emptyMap()))
                                val parsed = ParsedToolCall(cid, pendingFnName[cid].orEmpty(), argsObj)
                                toolCalls.add(parsed)
                                trySend(EngineTurnEvent.ToolCallEmitted(parsed))
                            }
                        }

                        "interaction.completed", "interaction.complete" -> {
                            val interaction = (obj["interaction"] as? JsonObject) ?: obj
                            (interaction["usage"] as? JsonObject)?.let { u ->
                                promptTokens = (u["total_input_tokens"] as? JsonPrimitive)?.intOrNull
                                    ?: (u["input_tokens"] as? JsonPrimitive)?.intOrNull
                                    ?: promptTokens
                                outputTokens = (u["total_output_tokens"] as? JsonPrimitive)?.intOrNull
                                    ?: (u["output_tokens"] as? JsonPrimitive)?.intOrNull
                                    ?: outputTokens
                                totalTokens = (u["total_tokens"] as? JsonPrimitive)?.intOrNull
                                    ?: (promptTokens + outputTokens)
                            }
                            // Final outputs fallback (handles servers returning complete outputs at end)
                            val outputsEl = interaction["outputs"]
                            if (outputsEl is JsonArray) {
                                for (item in outputsEl) {
                                    val outObj = item as? JsonObject ?: continue
                                    when ((outObj["type"] as? JsonPrimitive)?.contentOrNull) {
                                        "function_call" -> {
                                            val cid = (outObj["id"] as? JsonPrimitive)?.contentOrNull
                                                ?: "fn_${UUID.randomUUID().toString().take(8)}"
                                            val name = (outObj["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                                            val args = outObj["arguments"] as? JsonObject ?: JsonObject(emptyMap())
                                            if (name.isNotBlank() && toolCalls.none { it.callId == cid }) {
                                                val parsed = ParsedToolCall(cid, name, args)
                                                toolCalls.add(parsed)
                                                trySend(EngineTurnEvent.ToolCallEmitted(parsed))
                                            }
                                        }
                                        "image" -> {
                                            val b64 = (outObj["data"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                                            val mime = (outObj["mime_type"] as? JsonPrimitive)?.contentOrNull ?: "image/png"
                                            if (b64.isNotEmpty() && generatedMedia.none { it.base64Data == b64 }) {
                                                val m = GeneratedMedia(mime, b64)
                                                generatedMedia.add(m)
                                                trySend(EngineTurnEvent.MediaGenerated(m))
                                            }
                                        }
                                        "text" -> {
                                            if (textBuf.isEmpty()) {
                                                (outObj["text"] as? JsonPrimitive)?.contentOrNull?.let {
                                                    textBuf.append(it)
                                                    trySend(EngineTurnEvent.TextDelta(it))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        "error" -> {
                            val errMsg = ((obj["error"] as? JsonObject)?.get("message") as? JsonPrimitive)?.contentOrNull
                                ?: (obj["message"] as? JsonPrimitive)?.contentOrNull
                                ?: rawData
                            throw InferenceException(
                                code = InferenceException.CODE_CLOUD_HTTP_ERROR,
                                message = "${InferenceException.CODE_CLOUD_HTTP_ERROR} Stream error: $errMsg",
                                recoverable = true
                            )
                        }
                    }
                }

                while (!source.exhausted()) {
                    val line = source.readUtf8Line() ?: break
                    when {
                        line.isEmpty() -> dispatchEvent()
                        line.startsWith("event:") -> currentEvent = line.removePrefix("event:").trim()
                        line.startsWith("data:") -> {
                            if (dataLines.isNotEmpty()) dataLines.append('\n')
                            dataLines.append(line.removePrefix("data:").trim())
                        }
                    }
                }
                if (dataLines.isNotEmpty()) dispatchEvent()
            }
        } catch (e: IOException) {
            if (call.isCanceled()) {
                throw InferenceException(
                    code = InferenceException.CODE_CANCELLED,
                    message = "Cloud interaction cancelled",
                    recoverable = true,
                    cause = e
                )
            }
            throw InferenceException(
                code = InferenceException.CODE_CLOUD_HTTP_ERROR,
                message = "${InferenceException.CODE_CLOUD_HTTP_ERROR} Network failure: ${e.message}",
                recoverable = true,
                cause = e
            )
        } finally {
            activeCalls.remove(call)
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
                    toolCalls = toolCalls,
                    generatedMedia = generatedMedia,
                    promptTokens = promptTokens,
                    outputTokens = outputTokens,
                    totalTokens = totalTokens,
                    latencyMs = latencyMs,
                    tokensPerSec = tps,
                    interactionId = interactionId,
                    modelName = model,
                    venue = ComputeVenue.CLOUD_GEMINI
                )
            )
        )
        close()
        awaitClose {
            activeCalls.remove(call)
            runCatching { call.cancel() }
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Convenience wrapper for multimodal image generation/editing via `gemini-nano-banana-3`.
     */
    suspend fun generateImage(
        prompt: String,
        referenceImages: List<MediaAttachment> = emptyList(),
        systemPrompt: String = "Generate or edit the requested image concisely."
    ): EngineTurnResult {
        var finalResult: EngineTurnResult? = null
        val userBlock = ContextBlock(
            blockId = "img_${UUID.randomUUID().toString().take(8)}",
            sessionId = "image",
            role = ContextBlockRole.USER,
            text = prompt
        )
        generateInteractionStream(
            model = MODEL_NANO_BANANA,
            systemPrompt = systemPrompt,
            historyBlocks = listOf(userBlock),
            tools = emptyList(),
            sampling = SamplingParameters(temperature = 0.7f, maxOutputTokens = 1024),
            mediaAttachments = referenceImages,
            requestImageOutput = true
        ).collect { event ->
            if (event is EngineTurnEvent.Completed) {
                finalResult = event.result
            }
        }
        return finalResult ?: EngineTurnResult(
            text = "",
            modelName = MODEL_NANO_BANANA,
            venue = ComputeVenue.CLOUD_GEMINI
        )
    }

    /**
     * Evaluates whether a turn should escalate from local AI Core Nano 4 to a Cloud Gemini model.
     * Uses **Gemini Decision 2** (`POST /v1beta/decisions`) when online & keyed, with instant
     * fallback to a zero-latency offline heuristic scorer.
     */
    suspend fun evaluateEscalationDecision(
        userQuery: String,
        postCompressionTokens: Int,
        nanoTokenLimit: Int,
        toolFailureStreak: Int = 0,
        needsMultimodalGen: Boolean = false,
        onlineEnabled: Boolean = true
    ): EscalationDecision {
        val heuristic = evaluateLocalHeuristic(
            userQuery = userQuery,
            postCompressionTokens = postCompressionTokens,
            nanoTokenLimit = nanoTokenLimit,
            toolFailureStreak = toolFailureStreak,
            needsMultimodalGen = needsMultimodalGen
        )
        val apiKey = apiKeyProvider()?.trim().orEmpty()
        if (!onlineEnabled || apiKey.isEmpty()) return heuristic

        return withContext(Dispatchers.IO) {
            runCatching {
                val payload = buildJsonObject {
                    put("model", MODEL_DECISION_2)
                    put(
                        "input",
                        buildJsonObject {
                            put("query", userQuery.take(800))
                            put("post_compression_tokens", postCompressionTokens)
                            put("nano_token_limit", nanoTokenLimit)
                            put("tool_failure_streak", toolFailureStreak)
                            put("needs_multimodal_gen", needsMultimodalGen)
                        }
                    )
                    put("question", "Should this Android agent task escalate from on-device Gemini Nano 4 to a cloud Gemini model?")
                    putJsonArray("criteria") {
                        add(JsonPrimitive("Token budget overflow or near-limit"))
                        add(JsonPrimitive("Multi-step code generation, deep research, or complex synthesis"))
                        add(JsonPrimitive("Image generation or editing requested"))
                        add(JsonPrimitive("Repeated local tool failures"))
                    }
                }
                val req = Request.Builder()
                    .url("${baseUrl.trimEnd('/')}/decisions")
                    .addHeader("x-goog-api-key", apiKey)
                    .post(payload.toString().toRequestBody(jsonMediaType))
                    .build()
                val call = okHttpClient.newCall(req)
                activeCalls.add(call)
                try {
                    call.execute().use { resp ->
                        if (!resp.isSuccessful) return@runCatching heuristic
                        val body = resp.body?.string().orEmpty()
                        val obj = json.parseToJsonElement(body).jsonObject
                        val noul = obj["noul"]?.jsonPrimitive?.floatOrNull
                            ?: obj["probability"]?.jsonPrimitive?.floatOrNull
                            ?: obj["score"]?.jsonPrimitive?.floatOrNull
                            ?: heuristic.probability
                        val confidence = obj["confidence"]?.jsonPrimitive?.floatOrNull ?: 0.75f
                        val shouldEscalate = noul >= 0.55f || needsMultimodalGen || postCompressionTokens > (nanoTokenLimit * 0.88f)
                        val recommended = obj["recommended_model"]?.jsonPrimitive?.contentOrNull
                            ?: when {
                                needsMultimodalGen -> MODEL_NANO_BANANA
                                noul >= 0.82f -> MODEL_CARBON
                                noul >= 0.65f -> MODEL_NEON
                                else -> MODEL_HELIUM
                            }
                        val rationale = obj["rationale"]?.jsonPrimitive?.contentOrNull
                            ?: "Decision 2 calibrated probability=${"%.2f".format(noul)}"
                        EscalationDecision(
                            shouldEscalate = shouldEscalate,
                            probability = noul.coerceIn(0f, 1f),
                            confidence = confidence.coerceIn(0f, 1f),
                            recommendedModel = recommended,
                            reason = rationale,
                            source = "decision-2-online"
                        )
                    }
                } finally {
                    activeCalls.remove(call)
                }
            }.getOrDefault(heuristic)
        }
    }

    /**
     * Zero-latency offline heuristic scorer used when `LOCAL_LOCK` is engaged, offline, or unkeyed.
     */
    fun evaluateLocalHeuristic(
        userQuery: String,
        postCompressionTokens: Int,
        nanoTokenLimit: Int,
        toolFailureStreak: Int = 0,
        needsMultimodalGen: Boolean = false
    ): EscalationDecision {
        val q = userQuery.lowercase()
        var score = 0.08f
        val reasons = mutableListOf<String>()

        if (needsMultimodalGen || IMAGE_GEN_KEYWORDS.any { q.contains(it) }) {
            score = maxOf(score, 0.96f)
            reasons.add("multimodal image generation")
        }
        val usageRatio = postCompressionTokens.toFloat() / nanoTokenLimit.coerceAtLeast(1024)
        if (usageRatio >= 0.88f) {
            score += 0.55f
            reasons.add("context ratio ${(usageRatio * 100).toInt()}%")
        } else if (usageRatio >= 0.70f) {
            score += 0.25f
            reasons.add("elevated context ${(usageRatio * 100).toInt()}%")
        }
        if (toolFailureStreak >= 2) {
            score += 0.35f
            reasons.add("$toolFailureStreak local tool failures")
        }
        val complexHits = COMPLEXITY_KEYWORDS.count { q.contains(it) }
        if (complexHits > 0) {
            score += (complexHits * 0.22f).coerceAtMost(0.55f)
            reasons.add("complex reasoning keywords")
        }

        val clamped = score.coerceIn(0f, 1f)
        val recommended = when {
            needsMultimodalGen || IMAGE_GEN_KEYWORDS.any { q.contains(it) } -> MODEL_NANO_BANANA
            clamped >= 0.82f -> MODEL_CARBON
            clamped >= 0.65f -> MODEL_NEON
            else -> MODEL_HELIUM
        }
        return EscalationDecision(
            shouldEscalate = clamped >= 0.55f,
            probability = clamped,
            confidence = 0.68f,
            recommendedModel = recommended,
            reason = if (reasons.isEmpty()) "Fits local Nano 4 budget" else reasons.joinToString("; "),
            source = "heuristic-offline"
        )
    }

    private fun buildInteractionPayload(
        model: String,
        systemPrompt: String,
        historyBlocks: List<ContextBlock>,
        tools: List<McpToolDefinition>,
        sampling: SamplingParameters,
        previousInteractionId: String?,
        mediaAttachments: List<MediaAttachment>,
        requestImageOutput: Boolean,
        stream: Boolean
    ): JsonObject = buildJsonObject {
        put("model", model)
        put("stream", stream)
        if (!previousInteractionId.isNullOrBlank()) {
            put("previous_interaction_id", previousInteractionId)
        }
        if (systemPrompt.isNotBlank()) {
            put("system_instruction", systemPrompt)
        }

        // Encode input items (only new tail items when chaining previousInteractionId).
        val inputItems = if (!previousInteractionId.isNullOrBlank()) {
            val lastModelIdx = historyBlocks.indexOfLast { it.role == ContextBlockRole.MODEL }
            val tail = if (lastModelIdx >= 0 && lastModelIdx + 1 < historyBlocks.size) {
                historyBlocks.subList(lastModelIdx + 1, historyBlocks.size)
            } else {
                historyBlocks.takeLast(2)
            }
            tail
        } else {
            historyBlocks.filter { it.isEnabledInContext && it.role != ContextBlockRole.SYSTEM && it.role != ContextBlockRole.THOUGHT }
        }

        putJsonArray("input") {
            for (b in inputItems) {
                when (b.role) {
                    ContextBlockRole.USER -> {
                        addJsonObject {
                            put("type", "text")
                            put("role", "user")
                            put("text", b.text)
                        }
                    }
                    ContextBlockRole.MODEL -> {
                        if (b.text.isNotBlank()) {
                            addJsonObject {
                                put("type", "text")
                                put("role", "model")
                                put("text", b.text)
                            }
                        }
                    }
                    ContextBlockRole.TOOL_CALL -> {
                        b.toolCall?.let { tc ->
                            addJsonObject {
                                put("type", "function_call")
                                put("id", tc.callId)
                                put("name", tc.toolName)
                                put("arguments", tc.arguments)
                            }
                        }
                    }
                    ContextBlockRole.TOOL_RESULT -> {
                        b.toolResult?.let { tr ->
                            addJsonObject {
                                put("type", "function_result")
                                put("call_id", tr.callId)
                                put("name", tr.toolName)
                                put(
                                    "result",
                                    buildJsonObject {
                                        put("is_error", tr.isError)
                                        put("content", b.text)
                                    }
                                )
                            }
                        }
                    }
                    ContextBlockRole.THOUGHT, ContextBlockRole.SYSTEM -> Unit
                }
            }
            for (media in mediaAttachments) {
                addJsonObject {
                    put("type", if (media.mimeType.startsWith("image/")) "image" else "data")
                    put("mime_type", media.mimeType)
                    put("data", Base64.getEncoder().encodeToString(media.bytes))
                }
            }
        }

        if (tools.isNotEmpty()) {
            putJsonArray("tools") {
                for (tool in tools.filter { it.enabled }) {
                    addJsonObject {
                        put("type", "function")
                        put("name", tool.name)
                        put("description", tool.description)
                        put("parameters", tool.rawJsonSchema ?: buildJsonSchemaObject(tool))
                    }
                }
            }
        }

        putJsonObject("generation_config") {
            put("temperature", sampling.temperature.toDouble())
            put("top_k", sampling.topK)
            put("max_output_tokens", sampling.maxOutputTokens)
            if (sampling.thinkingLevel.isNotBlank() && sampling.thinkingLevel != "off") {
                put("thinking_level", sampling.thinkingLevel)
            }
            if (requestImageOutput) {
                put("response_modalities", buildJsonArray {
                    add(JsonPrimitive("TEXT"))
                    add(JsonPrimitive("IMAGE"))
                })
            }
        }
    }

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
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        const val MODEL_HELIUM = "gemini-helium"
        const val MODEL_NEON = "gemini-4-neon"
        const val MODEL_CARBON = "gemini-4-carbon"
        const val MODEL_NANO_BANANA = "gemini-nano-banana-3"
        const val MODEL_DECISION_2 = "gemini-decision-2"

        private val IMAGE_GEN_KEYWORDS = listOf(
            "generate image", "create image", "draw ", "render image", "edit image",
            "nano banana", "make a picture", "generate a photo", "upscale image"
        )
        private val COMPLEXITY_KEYWORDS = listOf(
            "architect", "refactor", "prove", "derive", "deep research", "compare",
            "multi-file", "debug complex", "security audit", "write a full", "comprehensive"
        )
    }
}
