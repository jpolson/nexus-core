package dev.jpolson.nexuscore.engine.aicore

import android.content.Context
import android.os.SystemClock
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.ExperimentalGenAiApi
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.FunctionCall
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.common.StreamingCallback
import com.google.mlkit.genai.prompt.Content
import com.google.mlkit.genai.prompt.Feature
import com.google.mlkit.genai.prompt.FunctionCallPart
import com.google.mlkit.genai.prompt.FunctionResponsePart
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.genai.prompt.ModelPreference
import com.google.mlkit.genai.prompt.ModelReleaseStage
import com.google.mlkit.genai.prompt.PromptPrefix
import com.google.mlkit.genai.prompt.SystemInstruction
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.content
import com.google.mlkit.genai.prompt.generationConfig
import com.google.mlkit.genai.prompt.modelConfig
import dev.jpolson.nexuscore.core.contract.AiCoreHardwareTelemetry
import dev.jpolson.nexuscore.core.contract.ComputeVenue
import dev.jpolson.nexuscore.core.contract.ContextBlock
import dev.jpolson.nexuscore.core.contract.ContextBlockRole
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import dev.jpolson.nexuscore.core.contract.SamplingParameters
import dev.jpolson.nexuscore.engine.EngineTurnEvent
import dev.jpolson.nexuscore.engine.EngineTurnResult
import dev.jpolson.nexuscore.engine.ForegroundActivityGate
import dev.jpolson.nexuscore.engine.InferenceException
import dev.jpolson.nexuscore.engine.MediaAttachment
import dev.jpolson.nexuscore.engine.ParsedToolCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/**
 * On-device Pixel 11 AI Core engine wrapping ML Kit GenAI Prompt & Schema 1.0.0.
 *
 * Key guarantees:
 * - Single-lane `Dispatchers.IO.limitedParallelism(1)` so HUD / Accessibility never stall.
 * - Targets Gemini Nano 4 (`ModelReleaseStage.PREVIEW` + `ModelPreference.FAST`) with
 *   graceful fallback to `Generation.getClient()` default model if unavailable.
 * - Enforces byte-stable `[SystemPrompt + Sorted Tool Schemas]` Prefix Cache discipline.
 * - Gates inference with `countTokens(...)` and §B6 eviction hierarchy.
 * - Handles `GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED` via `ForegroundActivityGate`
 *   single retry or structured `E-AIC-07`.
 * - Falls back to strict JSON-mode tool calling if `Feature.FUNCTION_CALLING` is absent.
 */
@OptIn(ExperimentalGenAiApi::class)
class AiCoreNanoEngine(
    @Suppress("unused") private val context: Context,
    private val foregroundGate: ForegroundActivityGate = ForegroundActivityGate.NO_OP,
    val tokenBudgetManager: TokenBudgetManager = TokenBudgetManager()
) {
    private val aiCoreExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "nexus-aicore-npu").apply { isDaemon = true }
    }
    private val aiCoreDispatcher = Dispatchers.IO.limitedParallelism(1)

    private val _telemetry = MutableStateFlow(AiCoreHardwareTelemetry())
    val telemetry: StateFlow<AiCoreHardwareTelemetry> = _telemetry.asStateFlow()

    @Volatile
    private var activeClient: GenerativeModel? = null

    @Volatile
    private var usingFallbackDefaultClient: Boolean = false

    @Volatile
    private var availableFeaturesCache: Set<Int> = emptySet()

    @Volatile
    private var lastSystemPrefixHash: Int = 0

    private fun getOrCreateClientLocked(forceDefaultFallback: Boolean = false): GenerativeModel {
        if (!forceDefaultFallback) {
            activeClient?.let { return it }
        }
        val old = activeClient
        val next = if (!forceDefaultFallback) {
            runCatching {
                Generation.getClient(
                    generationConfig {
                        workerExecutor = aiCoreExecutor
                        modelConfig = modelConfig {
                            releaseStage = ModelReleaseStage.PREVIEW
                            preference = ModelPreference.FAST
                        }
                    }
                )
            }.onSuccess {
                usingFallbackDefaultClient = false
            }.getOrElse {
                usingFallbackDefaultClient = true
                Generation.getClient()
            }
        } else {
            usingFallbackDefaultClient = true
            Generation.getClient()
        }
        if (old != null && old !== next) {
            runCatching { old.close() }
        }
        activeClient = next
        return next
    }

    suspend fun refreshTelemetry(): AiCoreHardwareTelemetry = withContext(aiCoreDispatcher) {
        val result = runCatching {
            var client = getOrCreateClientLocked(forceDefaultFallback = false)
            var status = client.checkStatus()

            if (status == FeatureStatus.UNAVAILABLE && !usingFallbackDefaultClient) {
                client = getOrCreateClientLocked(forceDefaultFallback = true)
                status = client.checkStatus()
            }

            val modelName = runCatching { client.getBaseModelName() }
                .getOrDefault(if (usingFallbackDefaultClient) "gemini-nano-default" else "gemini-nano-4")
            val tokenLimit = runCatching { client.getTokenLimit() }
                .getOrDefault(4096)
                .takeIf { it > 0 } ?: 4096
            val features = runCatching { client.getAvailableFeatures().toSet() }
                .getOrDefault(emptySet())
            availableFeaturesCache = features

            val fnSupported = if (features.isNotEmpty()) {
                Feature.FUNCTION_CALLING in features
            } else {
                status == FeatureStatus.AVAILABLE && !usingFallbackDefaultClient
            }

            val statusLabel = when (status) {
                FeatureStatus.AVAILABLE -> "AVAILABLE"
                FeatureStatus.DOWNLOADABLE -> "DOWNLOADABLE"
                FeatureStatus.DOWNLOADING -> "DOWNLOADING"
                else -> "UNAVAILABLE"
            }

            val note = buildString {
                if (usingFallbackDefaultClient) append("Fallback default client. ")
                if (features.isNotEmpty()) {
                    val names = features.mapNotNull { code ->
                        when (code) {
                            Feature.SYSTEM_PROMPT -> "SYS"
                            Feature.THINKING_MODE -> "THINK"
                            Feature.PREFIX_CACHING -> "CACHE"
                            Feature.STRUCTURED_OUTPUT -> "SCHEMA"
                            Feature.FUNCTION_CALLING -> "FC"
                            else -> null
                        }
                    }
                    append("Features: ${names.joinToString(",")}")
                }
            }.trim()

            _telemetry.update { prev ->
                prev.copy(
                    featureStatus = statusLabel,
                    activeVariantName = modelName.ifBlank { "gemini-nano-4" },
                    functionCallingSupported = fnSupported,
                    tokenLimit = tokenLimit,
                    diagnosticNote = note
                )
            }
            _telemetry.value
        }.getOrElse { err ->
            val note = if (isBackgroundBlocked(err)) {
                "${InferenceException.CODE_BACKGROUND_BLOCKED} BACKGROUND_USE_BLOCKED"
            } else {
                err.message ?: "AICore status check failed"
            }
            _telemetry.update {
                it.copy(
                    featureStatus = "UNAVAILABLE",
                    diagnosticNote = note
                )
            }
            _telemetry.value
        }
        result
    }

    fun downloadModel(): Flow<DownloadStatus> = callbackFlow {
        val client = withContext(aiCoreDispatcher) { getOrCreateClientLocked() }
        client.download().collect { status ->
            when (status) {
                is DownloadStatus.DownloadStarted -> {
                    _telemetry.update {
                        it.copy(
                            featureStatus = "DOWNLOADING",
                            downloadProgressBytes = 0L,
                            diagnosticNote = "Downloading ${status.bytesToDownload / (1024 * 1024)} MB"
                        )
                    }
                }
                is DownloadStatus.DownloadProgress -> {
                    _telemetry.update {
                        it.copy(
                            featureStatus = "DOWNLOADING",
                            downloadProgressBytes = status.totalBytesDownloaded
                        )
                    }
                }
                is DownloadStatus.DownloadCompleted -> {
                    _telemetry.update {
                        it.copy(
                            featureStatus = "AVAILABLE",
                            diagnosticNote = "Download complete"
                        )
                    }
                }
                is DownloadStatus.DownloadFailed -> {
                    _telemetry.update {
                        it.copy(
                            featureStatus = "UNAVAILABLE",
                            diagnosticNote = status.e.message ?: "Download failed"
                        )
                    }
                }
            }
            trySend(status)
        }
        close()
        awaitClose { }
    }.flowOn(aiCoreDispatcher)

    suspend fun warmup(): Boolean = withContext(aiCoreDispatcher) {
        val client = getOrCreateClientLocked()
        runWithBackgroundRetry {
            client.warmup()
        }.onSuccess {
            _telemetry.update { it.copy(prefixCacheWarm = true, diagnosticNote = "Warm") }
        }.onFailure { err ->
            _telemetry.update {
                it.copy(
                    prefixCacheWarm = false,
                    diagnosticNote = formatErrorDiagnostic(err)
                )
            }
        }.isSuccess
    }

    suspend fun clearCaches() = withContext(aiCoreDispatcher) {
        runCatching {
            val client = getOrCreateClientLocked()
            client.clearImplicitCaches()
            lastSystemPrefixHash = 0
            _telemetry.update { it.copy(prefixCacheWarm = false) }
        }
    }

    suspend fun countTokensForRequest(request: GenerateContentRequest): Int =
        withContext(aiCoreDispatcher) {
            val client = getOrCreateClientLocked()
            runCatching { client.countTokens(request).totalTokens }.getOrDefault(-1)
        }

    /**
     * Execute a single streaming agentic turn on Pixel 11 AI Core Gemini Nano 4.
     * Enforces:
     * - §B6 4K-scaled token budget + real `countTokens(...)` verification loop
     * - Prefix cache stability (sorted tools + timestamp-free system prompt)
     * - Native `FUNCTION_CALLING` OR strict JSON-mode fallback
     * - P0 #1 `BACKGROUND_USE_BLOCKED` single retry via `foregroundGate`
     */
    fun generateTurnStream(
        sessionId: String,
        rawSystemPrompt: String,
        historyBlocks: List<ContextBlock>,
        tools: List<McpToolDefinition>,
        memorySnippet: String,
        sampling: SamplingParameters,
        mediaAttachments: List<MediaAttachment> = emptyList()
    ): Flow<EngineTurnEvent> = callbackFlow {
        val startMs = SystemClock.elapsedRealtime()
        val client = getOrCreateClientLocked()

        // Ensure telemetry / feature flags are populated at least once.
        if (_telemetry.value.featureStatus == "CHECKING") {
            refreshTelemetry()
        }
        val status = runCatching { client.checkStatus() }.getOrDefault(FeatureStatus.UNAVAILABLE)
        if (status == FeatureStatus.UNAVAILABLE) {
            throw InferenceException(
                code = InferenceException.CODE_AICORE_UNAVAILABLE,
                message = "${InferenceException.CODE_AICORE_UNAVAILABLE} AICore unavailable (status=$status)",
                recoverable = true,
                requiresForegroundOrEscalation = true
            )
        }

        val tokenLimit = _telemetry.value.tokenLimit.coerceAtLeast(1024)
        val compactTools = ToolSchemaMapper.selectAndSortCompact(tools, ToolSchemaMapper.MAX_NANO_TOOLS)
        val allowedToolNames = compactTools.map { it.name }.toSet()
        val nativeFnCalling = _telemetry.value.functionCallingSupported && compactTools.isNotEmpty()
        val cachingAvailable = runCatching { client.isCachingFeatureAvailable() }.getOrDefault(false)
        val thinkingAvailable = runCatching { client.isThinkingModeAvailable() }.getOrDefault(false)
        val sysPromptAvailable = runCatching { client.isSystemPromptAvailable() }.getOrDefault(true)

        val effectiveSystemBase = if (!nativeFnCalling && compactTools.isNotEmpty()) {
            rawSystemPrompt.trim() + "\n\n" + ToolSchemaMapper.buildJsonFallbackInstruction(compactTools)
        } else {
            rawSystemPrompt.trim()
        }

        val declarations = if (nativeFnCalling) {
            ToolSchemaMapper.toFunctionDeclarations(compactTools)
        } else {
            emptyList()
        }

        // Token budget + real `countTokens(...)` gating loop (up to 4 compaction passes).
        var chosenRequest: GenerateContentRequest? = null
        var budgeted = tokenBudgetManager.applyBudget(
            rawSystemPrompt = effectiveSystemBase,
            tools = compactTools,
            memorySnippet = memorySnippet,
            blocks = historyBlocks,
            tokenLimit = tokenLimit,
            extraEvictionStep = 0
        )

        for (step in 0..3) {
            budgeted = tokenBudgetManager.applyBudget(
                rawSystemPrompt = effectiveSystemBase,
                tools = compactTools,
                memorySnippet = memorySnippet,
                blocks = historyBlocks,
                tokenLimit = tokenLimit,
                extraEvictionStep = step
            )
            val candidateReq = buildRequest(
                sessionId = sessionId,
                systemPrompt = budgeted.systemPrompt,
                blocks = budgeted.historyBlocks,
                declarations = declarations,
                sampling = sampling,
                maxOutputTokens = budgeted.budget.outputReserve.coerceAtMost(sampling.maxOutputTokens),
                mediaAttachments = mediaAttachments,
                useCaching = cachingAvailable,
                useSystemInstruction = sysPromptAvailable,
                useThinking = thinkingAvailable && sampling.thinkingLevel != "none" && sampling.thinkingLevel != "off"
            )
            val exactTokens = runCatching { client.countTokens(candidateReq).totalTokens }.getOrDefault(-1)
            val effectiveCount = if (exactTokens >= 0) exactTokens else budgeted.estimatedInputTokens
            if (effectiveCount <= budgeted.budget.maxInputTokens) {
                chosenRequest = candidateReq
                break
            }
            if (step == 3) {
                throw InferenceException(
                    code = InferenceException.CODE_CONTEXT_EXHAUSTED,
                    message = "${InferenceException.CODE_CONTEXT_EXHAUSTED} CONTEXT_EXHAUSTED: " +
                        "$effectiveCount tok exceeds Nano budget ${budgeted.budget.maxInputTokens} tok",
                    recoverable = true,
                    requiresForegroundOrEscalation = true
                )
            }
        }

        val request = chosenRequest ?: throw InferenceException(
            code = InferenceException.CODE_CONTEXT_EXHAUSTED,
            message = "${InferenceException.CODE_CONTEXT_EXHAUSTED} CONTEXT_EXHAUSTED: Unable to fit request",
            recoverable = true,
            requiresForegroundOrEscalation = true
        )

        val prefixHash = (budgeted.systemPrompt + "|" + compactTools.joinToString(",") { it.name }).hashCode()
        val prefixWarm = prefixHash == lastSystemPrefixHash && prefixHash != 0
        lastSystemPrefixHash = prefixHash

        val textBuf = StringBuilder()
        val thoughtBuf = StringBuilder()
        val emittedToolCalls = mutableListOf<ParsedToolCall>()

        val callback = object : StreamingCallback {
            override fun onNewText(text: String) {
                if (text.isEmpty()) return
                textBuf.append(text)
                if (nativeFnCalling || compactTools.isEmpty()) {
                    trySend(EngineTurnEvent.TextDelta(text))
                }
            }

            override fun onNewThought(thought: String) {
                if (thought.isEmpty()) return
                thoughtBuf.append(thought)
                trySend(EngineTurnEvent.ThoughtDelta(thought))
            }

            override fun onNewFunctionCall(functionCall: FunctionCall) {
                val parsed = ToolSchemaMapper.fromMlKitFunctionCall(functionCall, allowedToolNames)
                emittedToolCalls.add(parsed)
                trySend(EngineTurnEvent.ToolCallEmitted(parsed))
            }
        }

        val response = runWithBackgroundRetry {
            client.generateContent(request, callback)
        }.getOrElse { err ->
            if (isBackgroundBlocked(err)) {
                throw InferenceException(
                    code = InferenceException.CODE_BACKGROUND_BLOCKED,
                    message = "${InferenceException.CODE_BACKGROUND_BLOCKED} BACKGROUND_USE_BLOCKED: " +
                        (err.message ?: "AICore blocked inference while app is backgrounded"),
                    recoverable = true,
                    requiresForegroundOrEscalation = true,
                    cause = err
                )
            }
            if (err is GenAiException && err.errorCode == GenAiException.ErrorCode.REQUEST_TOO_LARGE) {
                throw InferenceException(
                    code = InferenceException.CODE_CONTEXT_EXHAUSTED,
                    message = "${InferenceException.CODE_CONTEXT_EXHAUSTED} CONTEXT_EXHAUSTED: ${err.message}",
                    recoverable = true,
                    requiresForegroundOrEscalation = true,
                    cause = err
                )
            }
            throw InferenceException(
                code = InferenceException.CODE_AICORE_UNAVAILABLE,
                message = formatErrorDiagnostic(err),
                recoverable = true,
                cause = err
            )
        }

        // Reconcile any non-streamed candidates or function calls.
        val firstCandidate = response.candidates.firstOrNull()
        if (textBuf.isEmpty() && !firstCandidate?.text.isNullOrEmpty()) {
            val txt = firstCandidate!!.text.orEmpty()
            textBuf.append(txt)
            if (nativeFnCalling || compactTools.isEmpty()) {
                trySend(EngineTurnEvent.TextDelta(txt))
            }
        }
        if (thoughtBuf.isEmpty()) {
            val thoughtText = response.thoughtProcess.mapNotNull { it.text }.joinToString("")
            if (thoughtText.isNotEmpty()) {
                thoughtBuf.append(thoughtText)
                trySend(EngineTurnEvent.ThoughtDelta(thoughtText))
            }
        }
        if (emittedToolCalls.isEmpty() && !firstCandidate?.functionCalls.isNullOrEmpty()) {
            for (fc in firstCandidate!!.functionCalls.orEmpty()) {
                val parsed = ToolSchemaMapper.fromMlKitFunctionCall(fc, allowedToolNames)
                emittedToolCalls.add(parsed)
                trySend(EngineTurnEvent.ToolCallEmitted(parsed))
            }
        }

        var finalText = textBuf.toString()
        var finalThought = thoughtBuf.toString()

        // JSON-mode fallback decoding when native FUNCTION_CALLING is unavailable.
        if (!nativeFnCalling && compactTools.isNotEmpty() && emittedToolCalls.isEmpty() && finalText.isNotBlank()) {
            val parsedFallback = ToolSchemaMapper.parseJsonFallbackOutput(finalText, allowedToolNames)
            if (!parsedFallback.thought.isNullOrBlank() && finalThought.isBlank()) {
                finalThought = parsedFallback.thought
                trySend(EngineTurnEvent.ThoughtDelta(finalThought))
            }
            if (parsedFallback.toolCall != null) {
                emittedToolCalls.add(parsedFallback.toolCall)
                trySend(EngineTurnEvent.ToolCallEmitted(parsedFallback.toolCall))
                finalText = ""
            } else {
                finalText = parsedFallback.text ?: finalText
                trySend(EngineTurnEvent.TextDelta(finalText))
            }
        }

        val latencyMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
        val usage = response.usageMetadata
        val outputTokens = usage?.candidatesTokenCount?.takeIf { it > 0 }
            ?: tokenBudgetManager.estimateTokens(finalText + finalThought)
        val promptTokens = usage?.promptTokenCount?.takeIf { it > 0 }
            ?: budgeted.estimatedInputTokens
        val totalTokens = usage?.totalTokenCount?.takeIf { it > 0 }
            ?: (promptTokens + outputTokens)
        val tps = (outputTokens * 1000f / latencyMs).coerceAtLeast(0f)

        _telemetry.update {
            it.copy(
                prefixCacheWarm = prefixWarm || cachingAvailable,
                lastTokensPerSec = tps,
                diagnosticNote = if (prefixWarm) "Prefix cache hit" else "Active"
            )
        }

        trySend(
            EngineTurnEvent.Completed(
                EngineTurnResult(
                    text = finalText,
                    thought = finalThought,
                    toolCalls = emittedToolCalls,
                    promptTokens = promptTokens,
                    outputTokens = outputTokens,
                    totalTokens = totalTokens,
                    latencyMs = latencyMs,
                    tokensPerSec = tps,
                    modelName = _telemetry.value.activeVariantName,
                    venue = ComputeVenue.LOCAL_AICORE_NPU
                )
            )
        )
        close()
        awaitClose { }
    }.flowOn(aiCoreDispatcher)

    suspend fun summarizeForCompaction(text: String, maxTokens: Int = 120): String =
        withContext(aiCoreDispatcher) {
            val client = getOrCreateClientLocked()
            val prompt = "Summarize these prior agent turns into <= 3 terse bullet lines " +
                "keeping only facts, IDs, and pending actions:\n" +
                tokenBudgetManager.truncateToTokenBudget(text, 1200)
            val request = GenerateContentRequest.Builder(
                TextPart(prompt)
            ).apply {
                temperature = 0.1f
                this.maxOutputTokens = maxTokens
            }.build()

            runWithBackgroundRetry {
                client.generateContent(request)
            }.mapCatching { resp ->
                resp.candidates.firstOrNull()?.text.orEmpty().trim()
            }.getOrElse {
                tokenBudgetManager.truncateToTokenBudget(text.replace(Regex("\\s+"), " "), maxTokens)
            }
        }

    fun close() {
        runCatching { activeClient?.close() }
        activeClient = null
        aiCoreExecutor.shutdownNow()
    }

    private fun buildRequest(
        sessionId: String,
        systemPrompt: String,
        blocks: List<ContextBlock>,
        declarations: List<com.google.mlkit.genai.schema.tools.FunctionDeclaration>,
        sampling: SamplingParameters,
        maxOutputTokens: Int,
        mediaAttachments: List<MediaAttachment>,
        useCaching: Boolean,
        useSystemInstruction: Boolean,
        useThinking: Boolean
    ): GenerateContentRequest {
        val contents = mutableListOf<Content>()
        for (block in blocks) {
            when (block.role) {
                ContextBlockRole.SYSTEM -> Unit
                ContextBlockRole.USER -> {
                    contents.add(
                        content(Content.Role.USER) {
                            addPart(TextPart(block.text))
                        }
                    )
                }
                ContextBlockRole.MODEL -> {
                    if (block.text.isNotBlank()) {
                        contents.add(
                            content(Content.Role.MODEL) {
                                addPart(TextPart(block.text))
                            }
                        )
                    }
                }
                ContextBlockRole.THOUGHT -> Unit // Keep thoughts out of replay turns to save 4K budget
                ContextBlockRole.TOOL_CALL -> {
                    val tc = block.toolCall
                    if (tc != null) {
                        val argMap = tc.arguments.mapValues { (_, v) ->
                            com.google.mlkit.genai.common.FunctionArgValue.StringValue(v.toString())
                        }
                        contents.add(
                            content(Content.Role.MODEL) {
                                addPart(
                                    FunctionCallPart(
                                        FunctionCall(
                                            name = tc.toolName,
                                            arguments = argMap,
                                            id = tc.callId
                                        )
                                    )
                                )
                            }
                        )
                    }
                }
                ContextBlockRole.TOOL_RESULT -> {
                    val tr = block.toolResult
                    if (tr != null && declarations.isNotEmpty()) {
                        contents.add(
                            content(Content.Role.USER) {
                                addPart(
                                    FunctionResponsePart(
                                        id = tr.callId,
                                        name = tr.toolName,
                                        response = mapOf(
                                            "ok" to (!tr.isError),
                                            "output" to block.text
                                        )
                                    )
                                )
                            }
                        )
                    } else {
                        contents.add(
                            content(Content.Role.USER) {
                                addPart(TextPart("TOOL_RESULT(${tr?.toolName ?: "tool"}): ${block.text}"))
                            }
                        )
                    }
                }
            }
        }

        // Attach inline images to the last user message when present.
        if (mediaAttachments.isNotEmpty()) {
            val imageParts = mediaAttachments.mapNotNull { media ->
                if (media.mimeType.startsWith("image/")) {
                    runCatching { ImagePart(media.bytes) }.getOrNull()
                } else {
                    null
                }
            }
            if (imageParts.isNotEmpty()) {
                contents.add(
                    content(Content.Role.USER) {
                        imageParts.forEach { addPart(it) }
                        addPart(TextPart("Attached visual context."))
                    }
                )
            }
        }

        if (contents.isEmpty()) {
            contents.add(
                content(Content.Role.USER) {
                    addPart(TextPart("Ready."))
                }
            )
        }

        val builder = GenerateContentRequest.Builder(contents)
        if (useSystemInstruction && systemPrompt.isNotBlank()) {
            builder.systemInstruction = SystemInstruction(systemPrompt)
        }
        if (useCaching && systemPrompt.isNotBlank()) {
            builder.promptPrefix = PromptPrefix(systemPrompt)
        }
        if (declarations.isNotEmpty()) {
            builder.setTools(declarations)
        }
        builder.temperature = sampling.temperature.coerceIn(0f, 1.5f)
        builder.topK = sampling.topK.coerceIn(1, 64)
        builder.maxOutputTokens = maxOutputTokens.coerceAtLeast(64)
        builder.enableThinking = useThinking
        builder.sessionId = sessionId
        builder.enableSessionCacheWrite = useCaching
        return builder.build()
    }

    private suspend fun <T> runWithBackgroundRetry(block: suspend () -> T): Result<T> {
        val first = runCatching { block() }
        if (first.isSuccess) return first
        val err = first.exceptionOrNull() ?: return first
        if (!isBackgroundBlocked(err)) return first

        val acquired = runCatching { foregroundGate.ensureForegroundWindow() }.getOrDefault(false)
        if (!acquired) return first
        return runCatching { block() }
    }

    private fun isBackgroundBlocked(err: Throwable): Boolean {
        if (err is GenAiException && err.errorCode == GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED) {
            return true
        }
        val msg = err.message.orEmpty()
        return msg.contains("BACKGROUND_USE_BLOCKED", ignoreCase = true) ||
            msg.contains("background use", ignoreCase = true) ||
            msg.contains("not in foreground", ignoreCase = true)
    }

    private fun formatErrorDiagnostic(err: Throwable): String {
        if (err is GenAiException) {
            return if (err.errorCode == GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED) {
                "${InferenceException.CODE_BACKGROUND_BLOCKED} BACKGROUND_USE_BLOCKED"
            } else {
                "E-AIC-${err.errorCode}: ${err.message ?: "GenAiException"}"
            }
        }
        return err.message ?: err.javaClass.simpleName
    }
}
