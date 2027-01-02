package dev.jpolson.nexuscore.engine.orchestrator

import android.os.SystemClock
import dev.jpolson.nexuscore.core.contract.AgentStreamEvent
import dev.jpolson.nexuscore.core.contract.ComputeVenue
import dev.jpolson.nexuscore.core.contract.ContextBlock
import dev.jpolson.nexuscore.core.contract.ContextBlockRole
import dev.jpolson.nexuscore.core.contract.DagNodeState
import dev.jpolson.nexuscore.core.contract.ExecutionDagNode
import dev.jpolson.nexuscore.core.contract.FirewallAction
import dev.jpolson.nexuscore.core.contract.HitlResolution
import dev.jpolson.nexuscore.core.contract.McpLayerSource
import dev.jpolson.nexuscore.core.contract.McpMeshRegistry
import dev.jpolson.nexuscore.core.contract.McpParameterSpec
import dev.jpolson.nexuscore.core.contract.McpToolCall
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import dev.jpolson.nexuscore.core.contract.McpToolResult
import dev.jpolson.nexuscore.core.contract.PendingHitlRequest
import dev.jpolson.nexuscore.core.contract.RiskTier
import dev.jpolson.nexuscore.core.contract.RoutingPolicyMode
import dev.jpolson.nexuscore.core.contract.SamplingParameters
import dev.jpolson.nexuscore.engine.ContextPersistenceAdapter
import dev.jpolson.nexuscore.engine.EngineTurnEvent
import dev.jpolson.nexuscore.engine.EngineTurnResult
import dev.jpolson.nexuscore.engine.FirewallEvaluator
import dev.jpolson.nexuscore.engine.HitlPrompter
import dev.jpolson.nexuscore.engine.InferenceException
import dev.jpolson.nexuscore.engine.MultiProviderConfig
import dev.jpolson.nexuscore.engine.OrchestratorRunConfig
import dev.jpolson.nexuscore.engine.ParsedToolCall
import dev.jpolson.nexuscore.engine.SubAgentResult
import dev.jpolson.nexuscore.engine.SubAgentSpec
import dev.jpolson.nexuscore.engine.UntrustedContentTag
import dev.jpolson.nexuscore.engine.aicore.AiCoreNanoEngine
import dev.jpolson.nexuscore.engine.aicore.ToolSchemaMapper
import dev.jpolson.nexuscore.engine.cloud.GeminiCloudEngine
import dev.jpolson.nexuscore.engine.cloud.MultiProviderEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Central multi-turn cognitive loop uniting:
 * - Pixel 11 AI Core Gemini Nano 4 (`AiCoreNanoEngine`)
 * - Cloud Gemini Interactions API & Decision 2 (`GeminiCloudEngine`)
 * - Multi-provider OpenAI-compatible & Anthropic (`MultiProviderEngine`)
 * - MCP tool mesh (`McpMeshRegistry`) with Firewall + Taint Tracking + HITL approvals
 * - Parallel sub-agent DAG lanes (`SUB_AGENT_1..N`)
 */
class CognitiveOrchestrator(
    private val nanoEngine: AiCoreNanoEngine,
    private val geminiCloudEngine: GeminiCloudEngine,
    private val multiProviderEngine: MultiProviderEngine,
    private val mcpRegistry: McpMeshRegistry,
    private val firewallEvaluator: FirewallEvaluator = FirewallEvaluator.DEFAULT_ALLOW,
    private val persistence: ContextPersistenceAdapter = ContextPersistenceAdapter.IN_MEMORY,
    private val hitlPrompter: HitlPrompter? = null
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val _dagNodes = MutableStateFlow<List<ExecutionDagNode>>(emptyList())
    val dagNodes: StateFlow<List<ExecutionDagNode>> = _dagNodes.asStateFlow()

    private val _pendingHitl = MutableStateFlow<PendingHitlRequest?>(null)
    val pendingHitl: StateFlow<PendingHitlRequest?> = _pendingHitl.asStateFlow()

    private val _activeVenue = MutableStateFlow(ComputeVenue.LOCAL_AICORE_NPU)
    val activeVenue: StateFlow<ComputeVenue> = _activeVenue.asStateFlow()

    private val _activeRunId = MutableStateFlow<String?>(null)
    val activeRunId: StateFlow<String?> = _activeRunId.asStateFlow()

    private val _isTainted = MutableStateFlow(false)
    val isTainted: StateFlow<Boolean> = _isTainted.asStateFlow()

    private val activeJob = AtomicReference<Job?>(null)
    private val activeHitlDeferred = AtomicReference<CompletableDeferred<HitlResolution>?>(null)
    private val killedFlag = AtomicBoolean(false)

    /**
     * Resolve an in-flight HITL request from the HUD, Deck UI, or Notification action.
     */
    fun resolvePendingHitl(resolution: HitlResolution) {
        activeHitlDeferred.getAndSet(null)?.complete(resolution)
        _pendingHitl.value = null
    }

    /**
     * Immediately aborts the active cognitive run, cancels all in-flight HTTP calls,
     * and denies any pending HITL prompt (target latency < 20 ms).
     */
    fun killActiveRun() {
        killedFlag.set(true)
        geminiCloudEngine.cancelAllActiveCalls()
        multiProviderEngine.cancelAllActiveCalls()
        activeHitlDeferred.getAndSet(null)?.complete(HitlResolution.Denied("Run killed by operator"))
        _pendingHitl.value = null
        activeJob.getAndSet(null)?.cancel(CancellationException("NEXUS run killed by operator"))
        _activeRunId.value = null
    }

    fun clearDag() {
        _dagNodes.value = emptyList()
    }

    /**
     * Fork or retry from a specific `ContextBlock`: truncates everything after [targetBlockId]
     * and re-executes the turn stream.
     */
    fun forkOrRetryFromBlock(
        config: OrchestratorRunConfig,
        targetBlockId: String
    ): Flow<AgentStreamEvent> = channelFlow {
        persistence.deleteBlocksAfter(config.sessionId, targetBlockId)
        runTurn(config).collect { send(it) }
    }

    /**
     * Execute the full multi-turn agentic loop for [config], emitting live [AgentStreamEvent]s
     * and maintaining [dagNodes] and [pendingHitl].
     */
    fun runTurn(config: OrchestratorRunConfig): Flow<AgentStreamEvent> = channelFlow {
        killedFlag.set(false)
        val runId = "run_${UUID.randomUUID().toString().take(8)}"
        _activeRunId.value = runId
        activeJob.set(currentCoroutineContext()[Job])
        val runStartMs = SystemClock.elapsedRealtime()

        val initialTaint = config.untrustedInputSource != null
        _isTainted.value = initialTaint

        var totalTokens = 0
        var toolFailureStreak = 0
        var cloudInteractionId: String? = null
        var currentVenue = resolveInitialVenue(config)
        var currentCloudModel = config.cloudModel
        var currentMultiProvider = config.multiProviderConfig
        _activeVenue.value = currentVenue

        try {
            // Load session history and persist the incoming user turn.
            val history = persistence.loadSessionBlocks(config.sessionId).toMutableList()
            val userText = if (config.untrustedInputSource != null) {
                UntrustedContentTag.wrap(config.untrustedInputSource, config.userQuery)
            } else {
                config.userQuery
            }
            val userBlock = ContextBlock(
                blockId = "blk_${UUID.randomUUID().toString().take(8)}",
                sessionId = config.sessionId,
                role = ContextBlockRole.USER,
                text = userText,
                mediaUri = config.mediaAttachments.firstOrNull()?.uriString,
                mediaMimeType = config.mediaAttachments.firstOrNull()?.mimeType,
                venue = currentVenue,
                modelId = modelLabelFor(currentVenue, currentCloudModel, currentMultiProvider),
                estimatedTokens = nanoEngine.tokenBudgetManager.estimateTokens(userText)
            )
            history.add(userBlock)
            persistence.appendContextBlock(userBlock)

            // Retrieve compact relevant memory snippet (kept outside system prompt for Prefix Cache).
            val memorySnippet = runCatching {
                persistence.loadRelevantMemories(config.userQuery, maxTokens = 250)
            }.getOrDefault("")

            // Hybrid Planner -> Local Executor path.
            if (config.routingPolicy == RoutingPolicyMode.HYBRID_PLANNER_EXECUTOR &&
                config.forceVenue == null
            ) {
                val plannedSteps = runHybridPlanner(
                    config = config,
                    history = history,
                    memorySnippet = memorySnippet,
                    emit = { send(it) }
                )
                if (plannedSteps.isNotEmpty()) {
                    // Nano 4 executes the private local plan steps without leaking raw local PII.
                    val hybridHint = buildString {
                        appendLine("Execute this step plan using local tools where appropriate, then answer concisely:")
                        plannedSteps.forEachIndexed { idx, s -> appendLine("${idx + 1}. $s") }
                    }
                    val planBlock = ContextBlock(
                        blockId = "plan_${UUID.randomUUID().toString().take(8)}",
                        sessionId = config.sessionId,
                        role = ContextBlockRole.USER,
                        text = hybridHint,
                        venue = ComputeVenue.LOCAL_AICORE_NPU,
                        modelId = "hybrid-plan"
                    )
                    history.add(planBlock)
                    currentVenue = ComputeVenue.LOCAL_AICORE_NPU
                    _activeVenue.value = currentVenue
                }
            }

            // Smart pre-flight escalation check when using LOCAL_FIRST_SMART_ESCALATE.
            if (config.routingPolicy == RoutingPolicyMode.LOCAL_FIRST_SMART_ESCALATE &&
                currentVenue == ComputeVenue.LOCAL_AICORE_NPU
            ) {
                val postCompressionEstimate = nanoEngine.tokenBudgetManager.applyBudget(
                    rawSystemPrompt = config.systemPromptBase,
                    tools = emptyList(),
                    memorySnippet = memorySnippet,
                    blocks = history,
                    tokenLimit = nanoEngine.telemetry.value.tokenLimit
                ).estimatedInputTokens
                val decision = geminiCloudEngine.evaluateEscalationDecision(
                    userQuery = config.userQuery,
                    postCompressionTokens = postCompressionEstimate,
                    nanoTokenLimit = nanoEngine.telemetry.value.tokenLimit,
                    toolFailureStreak = toolFailureStreak,
                    needsMultimodalGen = config.requireImageGeneration,
                    onlineEnabled = config.enableDecision2Routing
                )
                if (decision.shouldEscalate) {
                    val approved = requestEscalationIfNeeded(
                        config = config,
                        history = history,
                        targetModel = decision.recommendedModel,
                        reason = decision.reason,
                        emit = { send(it) }
                    )
                    if (approved) {
                        send(
                            AgentStreamEvent.EscalationTriggered(
                                fromModel = nanoEngine.telemetry.value.activeVariantName,
                                toModel = decision.recommendedModel,
                                reason = "${decision.reason} (${decision.source}, p=${"%.2f".format(decision.probability)})"
                            )
                        )
                        currentVenue = ComputeVenue.CLOUD_GEMINI
                        currentCloudModel = decision.recommendedModel
                        _activeVenue.value = currentVenue
                    }
                }
            }

            val maxTurns = config.sampling.maxTurns.coerceIn(1, 20)
            var activeToolSubset: List<McpToolDefinition> = selectToolsForVenue(
                userQuery = config.userQuery,
                venue = currentVenue
            )

            for (turnIndex in 0 until maxTurns) {
                if (killedFlag.get()) {
                    throw CancellationException("Run killed")
                }

                // Hard invariant: LOCAL_LOCK never touches a cloud venue.
                enforceLocalLock(config.routingPolicy, currentVenue, currentMultiProvider)

                val activeModelName = modelLabelFor(currentVenue, currentCloudModel, currentMultiProvider)
                val turnNodeId = "turn_${runId}_$turnIndex"
                upsertDagNode(
                    ExecutionDagNode(
                        nodeId = turnNodeId,
                        sessionId = config.sessionId,
                        lane = "PRIMARY",
                        title = "TURN ${turnIndex + 1} · ${currentVenue.shortLabel()}",
                        detail = activeModelName,
                        venue = currentVenue,
                        state = DagNodeState.RUNNING
                    )
                ) { send(AgentStreamEvent.DagUpdated(it)) }

                send(AgentStreamEvent.StatusChange("THINKING", currentVenue, activeModelName))

                val turnStartMs = SystemClock.elapsedRealtime()
                val turnResult: EngineTurnResult = try {
                    executeSingleModelTurn(
                        config = config,
                        venue = currentVenue,
                        cloudModel = currentCloudModel,
                        multiProvider = currentMultiProvider,
                        history = history,
                        tools = activeToolSubset,
                        memorySnippet = memorySnippet,
                        previousInteractionId = cloudInteractionId,
                        onThought = { send(AgentStreamEvent.ThoughtDelta(it)) },
                        onText = { send(AgentStreamEvent.TextDelta(it, currentVenue)) }
                    )
                } catch (e: InferenceException) {
                    val escalated = handleInferenceFailure(
                        err = e,
                        config = config,
                        history = history,
                        currentVenue = currentVenue,
                        emit = { send(it) }
                    )
                    if (escalated != null) {
                        upsertDagNode(
                            ExecutionDagNode(
                                nodeId = turnNodeId,
                                sessionId = config.sessionId,
                                lane = "PRIMARY",
                                title = "TURN ${turnIndex + 1} · ESCALATED",
                                detail = e.code,
                                venue = currentVenue,
                                state = DagNodeState.SKIPPED,
                                durationMs = SystemClock.elapsedRealtime() - turnStartMs
                            )
                        ) { send(AgentStreamEvent.DagUpdated(it)) }
                        currentVenue = escalated.first
                        currentCloudModel = escalated.second
                        _activeVenue.value = currentVenue
                        activeToolSubset = selectToolsForVenue(config.userQuery, currentVenue)
                        continue
                    } else {
                        upsertDagNode(
                            ExecutionDagNode(
                                nodeId = turnNodeId,
                                sessionId = config.sessionId,
                                lane = "PRIMARY",
                                title = "TURN ${turnIndex + 1} · ${e.code}",
                                detail = e.message,
                                venue = currentVenue,
                                state = DagNodeState.FAILED,
                                durationMs = SystemClock.elapsedRealtime() - turnStartMs
                            )
                        ) { send(AgentStreamEvent.DagUpdated(it)) }
                        send(AgentStreamEvent.Error(e.message, recoverable = e.recoverable))
                        break
                    }
                }

                totalTokens += turnResult.totalTokens
                if (!turnResult.interactionId.isNullOrBlank()) {
                    cloudInteractionId = turnResult.interactionId
                }

                if (turnResult.thought.isNotBlank()) {
                    val thoughtBlock = ContextBlock(
                        blockId = "th_${UUID.randomUUID().toString().take(8)}",
                        sessionId = config.sessionId,
                        role = ContextBlockRole.THOUGHT,
                        text = turnResult.thought,
                        venue = currentVenue,
                        modelId = turnResult.modelName,
                        estimatedTokens = nanoEngine.tokenBudgetManager.estimateTokens(turnResult.thought),
                        latencyMs = turnResult.latencyMs
                    )
                    history.add(thoughtBlock)
                    persistence.appendContextBlock(thoughtBlock)
                }

                if (turnResult.text.isNotBlank() || turnResult.generatedMedia.isNotEmpty()) {
                    val firstMedia = turnResult.generatedMedia.firstOrNull()
                    val modelBlock = ContextBlock(
                        blockId = "mdl_${UUID.randomUUID().toString().take(8)}",
                        sessionId = config.sessionId,
                        role = ContextBlockRole.MODEL,
                        text = turnResult.text,
                        mediaUri = firstMedia?.let { "data:${it.mimeType};base64,${it.base64Data}" },
                        mediaMimeType = firstMedia?.mimeType,
                        venue = currentVenue,
                        modelId = turnResult.modelName,
                        estimatedTokens = turnResult.outputTokens,
                        latencyMs = turnResult.latencyMs
                    )
                    history.add(modelBlock)
                    persistence.appendContextBlock(modelBlock)
                }

                upsertDagNode(
                    ExecutionDagNode(
                        nodeId = turnNodeId,
                        sessionId = config.sessionId,
                        lane = "PRIMARY",
                        title = "TURN ${turnIndex + 1} · ${currentVenue.shortLabel()}",
                        detail = "${turnResult.totalTokens} tok · ${"%.1f".format(turnResult.tokensPerSec)} t/s",
                        venue = currentVenue,
                        state = DagNodeState.COMPLETED,
                        durationMs = turnResult.latencyMs,
                        tokensUsed = turnResult.totalTokens
                    )
                ) { send(AgentStreamEvent.DagUpdated(it)) }

                // If no tool calls emitted, we are done!
                if (turnResult.toolCalls.isEmpty()) {
                    break
                }

                var shouldBreakAfterTools = false
                var escalatedMidTurn = false

                for (parsedCall in turnResult.toolCalls) {
                    if (killedFlag.get()) throw CancellationException("Run killed")

                    // Built-in meta tools
                    when (parsedCall.toolName) {
                        META_FINISH -> {
                            val summary = parsedCall.arguments["summary"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            if (summary.isNotBlank() && turnResult.text.isBlank()) {
                                send(AgentStreamEvent.TextDelta(summary, currentVenue))
                            }
                            shouldBreakAfterTools = true
                            continue
                        }
                        META_TOOL_SEARCH -> {
                            val q = parsedCall.arguments["query"]?.jsonPrimitive?.contentOrNull ?: config.userQuery
                            val found = mcpRegistry.selectToolsForPrompt(q, maxTools = 8)
                            activeToolSubset = (found + builtInMetaTools()).distinctBy { it.name }.take(8)
                            val catalog = ToolSchemaMapper.buildCompactCatalog(found)
                            val callObj = McpToolCall(parsedCall.callId, parsedCall.toolName, parsedCall.arguments, currentVenue, config.sessionId)
                            val resObj = McpToolResult(parsedCall.callId, parsedCall.toolName, false, catalog)
                            appendToolExchange(config.sessionId, history, callObj, resObj, currentVenue, turnResult.modelName)
                            send(AgentStreamEvent.ToolCallCompleted(resObj))
                            continue
                        }
                        META_ESCALATE -> {
                            val reason = parsedCall.arguments["reason"]?.jsonPrimitive?.contentOrNull
                                ?: "Requested escalation from local model"
                            val target = parsedCall.arguments["target_model"]?.jsonPrimitive?.contentOrNull
                                ?: GeminiCloudEngine.MODEL_NEON
                            if (config.routingPolicy == RoutingPolicyMode.LOCAL_LOCK) {
                                val resObj = McpToolResult(
                                    callId = parsedCall.callId,
                                    toolName = META_ESCALATE,
                                    isError = true,
                                    contentText = "${InferenceException.CODE_LOCAL_LOCK_BLOCKED} LOCAL_LOCK active — cloud escalation denied."
                                )
                                val callObj = McpToolCall(parsedCall.callId, parsedCall.toolName, parsedCall.arguments, currentVenue, config.sessionId)
                                appendToolExchange(config.sessionId, history, callObj, resObj, currentVenue, turnResult.modelName)
                                send(AgentStreamEvent.ToolCallCompleted(resObj))
                                send(AgentStreamEvent.Error(resObj.contentText, recoverable = true))
                                continue
                            }
                            val approved = requestEscalationIfNeeded(config, history, target, reason) { send(it) }
                            if (approved) {
                                send(
                                    AgentStreamEvent.EscalationTriggered(
                                        fromModel = turnResult.modelName,
                                        toModel = target,
                                        reason = reason
                                    )
                                )
                                currentVenue = ComputeVenue.CLOUD_GEMINI
                                currentCloudModel = target
                                _activeVenue.value = currentVenue
                                activeToolSubset = selectToolsForVenue(config.userQuery, currentVenue)
                                escalatedMidTurn = true
                                break
                            } else {
                                val resObj = McpToolResult(
                                    callId = parsedCall.callId,
                                    toolName = META_ESCALATE,
                                    isError = true,
                                    contentText = "Cloud escalation denied by operator."
                                )
                                val callObj = McpToolCall(parsedCall.callId, parsedCall.toolName, parsedCall.arguments, currentVenue, config.sessionId)
                                appendToolExchange(config.sessionId, history, callObj, resObj, currentVenue, turnResult.modelName)
                                send(AgentStreamEvent.ToolCallCompleted(resObj))
                                continue
                            }
                        }
                    }

                    // Normal MCP tool execution with Firewall + Taint Tracking + HITL
                    val toolOutcome = executeToolWithFirewall(
                        config = config,
                        parentNodeId = turnNodeId,
                        lane = "PRIMARY",
                        parsedCall = parsedCall,
                        venue = currentVenue,
                        modelName = turnResult.modelName,
                        history = history,
                        emit = { send(it) }
                    )
                    if (toolOutcome.isError) toolFailureStreak++ else toolFailureStreak = 0
                }

                if (shouldBreakAfterTools) break
                if (escalatedMidTurn) continue
            }

            val totalLatency = (SystemClock.elapsedRealtime() - runStartMs).coerceAtLeast(1L)
            send(AgentStreamEvent.Completed(totalTokens, totalLatency, currentVenue))
        } catch (ce: CancellationException) {
            send(AgentStreamEvent.Error("Run cancelled", recoverable = true))
            throw ce
        } catch (e: Throwable) {
            send(AgentStreamEvent.Error(e.message ?: "Orchestrator error", recoverable = true))
        } finally {
            activeHitlDeferred.getAndSet(null)?.cancel()
            _pendingHitl.value = null
            activeJob.compareAndSet(currentCoroutineContext()[Job], null)
            _activeRunId.value = null
        }
    }

    /**
     * Spawn concurrent sub-agent DAG lanes (`SUB_AGENT_1..N`) executing under `supervisorScope`.
     * Updates [dagNodes] in real time and respects `LOCAL_LOCK`.
     */
    suspend fun spawnParallelSubAgents(
        sessionId: String,
        tasks: List<SubAgentSpec>,
        routingPolicy: RoutingPolicyMode = RoutingPolicyMode.LOCAL_FIRST_SMART_ESCALATE,
        sampling: SamplingParameters = SamplingParameters(maxTurns = 4),
        cloudModel: String = GeminiCloudEngine.MODEL_HELIUM,
        multiProviderConfig: MultiProviderConfig? = null
    ): List<SubAgentResult> = supervisorScope {
        tasks.mapIndexed { index, spec ->
            val lane = "SUB_AGENT_${index + 1}"
            val nodeId = "sub_${spec.id}_${UUID.randomUUID().toString().take(6)}"
            val venue = when {
                routingPolicy == RoutingPolicyMode.LOCAL_LOCK -> ComputeVenue.LOCAL_AICORE_NPU
                spec.venueOverride != null -> spec.venueOverride
                routingPolicy == RoutingPolicyMode.CLOUD_OVERRIDE -> {
                    if (multiProviderConfig != null) ComputeVenue.CLOUD_MULTI_PROVIDER
                    else ComputeVenue.CLOUD_GEMINI
                }
                else -> ComputeVenue.LOCAL_AICORE_NPU
            }

            async(Dispatchers.IO) {
                val started = SystemClock.elapsedRealtime()
                upsertDagNode(
                    ExecutionDagNode(
                        nodeId = nodeId,
                        sessionId = sessionId,
                        lane = lane,
                        title = spec.title.take(40),
                        detail = "Running on ${venue.shortLabel()}",
                        venue = venue,
                        state = DagNodeState.RUNNING
                    )
                )

                val subSessionId = "${sessionId}__$lane"
                val subConfig = OrchestratorRunConfig(
                    sessionId = subSessionId,
                    userQuery = spec.prompt,
                    routingPolicy = routingPolicy,
                    sampling = sampling.copy(maxTurns = spec.maxTurns.coerceIn(1, 8)),
                    cloudModel = cloudModel,
                    multiProviderConfig = multiProviderConfig,
                    enableDecision2Routing = routingPolicy != RoutingPolicyMode.LOCAL_LOCK,
                    requireEscalationApproval = false,
                    forceVenue = venue
                )

                val textBuf = StringBuilder()
                var tokens = 0
                var failed = false
                var errorMsg: String? = null

                runCatching {
                    val subHistory = listOf(
                        ContextBlock(
                            blockId = "subu_${UUID.randomUUID().toString().take(8)}",
                            sessionId = subSessionId,
                            role = ContextBlockRole.USER,
                            text = spec.prompt,
                            venue = venue
                        )
                    )
                    val availableTools = if (spec.toolNames.isNotEmpty()) {
                        mcpRegistry.toolsFlow.value.filter { it.name in spec.toolNames }
                    } else {
                        selectToolsForVenue(spec.prompt, venue)
                    }
                    val result = executeSingleModelTurn(
                        config = subConfig,
                        venue = venue,
                        cloudModel = cloudModel,
                        multiProvider = multiProviderConfig,
                        history = subHistory,
                        tools = availableTools,
                        memorySnippet = "",
                        previousInteractionId = null,
                        onThought = {},
                        onText = { textBuf.append(it) }
                    )
                    tokens = result.totalTokens
                    if (textBuf.isEmpty()) textBuf.append(result.text)
                }.onFailure { err ->
                    failed = true
                    errorMsg = err.message ?: err.javaClass.simpleName
                }

                val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
                upsertDagNode(
                    ExecutionDagNode(
                        nodeId = nodeId,
                        sessionId = sessionId,
                        lane = lane,
                        title = spec.title.take(40),
                        detail = if (failed) (errorMsg ?: "FAILED") else "$tokens tok · ${elapsed}ms",
                        venue = venue,
                        state = if (failed) DagNodeState.FAILED else DagNodeState.COMPLETED,
                        durationMs = elapsed,
                        tokensUsed = tokens
                    )
                )

                SubAgentResult(
                    specId = spec.id,
                    lane = lane,
                    success = !failed,
                    summary = if (failed) "FAILED: $errorMsg" else textBuf.toString().trim(),
                    tokensUsed = tokens,
                    latencyMs = elapsed,
                    venue = venue
                )
            }
        }.awaitAll()
    }

    private suspend fun executeSingleModelTurn(
        config: OrchestratorRunConfig,
        venue: ComputeVenue,
        cloudModel: String,
        multiProvider: MultiProviderConfig?,
        history: List<ContextBlock>,
        tools: List<McpToolDefinition>,
        memorySnippet: String,
        previousInteractionId: String?,
        onThought: suspend (String) -> Unit,
        onText: suspend (String) -> Unit
    ): EngineTurnResult {
        enforceLocalLock(config.routingPolicy, venue, multiProvider)

        var completed: EngineTurnResult? = null
        val streamedToolCalls = mutableListOf<ParsedToolCall>()
        val flow = when (venue) {
            ComputeVenue.LOCAL_AICORE_NPU -> nanoEngine.generateTurnStream(
                sessionId = config.sessionId,
                rawSystemPrompt = config.systemPromptBase,
                historyBlocks = history,
                tools = tools,
                memorySnippet = memorySnippet,
                sampling = config.sampling,
                mediaAttachments = config.mediaAttachments
            )
            ComputeVenue.CLOUD_GEMINI, ComputeVenue.CLOUD_GEMINI_LIVE_DUPLEX ->
                geminiCloudEngine.generateInteractionStream(
                    model = cloudModel,
                    systemPrompt = buildCloudSystemPrompt(config.systemPromptBase, memorySnippet),
                    historyBlocks = history,
                    tools = tools,
                    sampling = config.sampling,
                    previousInteractionId = previousInteractionId,
                    mediaAttachments = config.mediaAttachments,
                    requestImageOutput = config.requireImageGeneration
                )
            ComputeVenue.CLOUD_MULTI_PROVIDER, ComputeVenue.LOCAL_ARCH_PROOT -> {
                val mp = multiProvider ?: MultiProviderConfig.ollamaLocal()
                enforceLocalLock(config.routingPolicy, venue, mp)
                multiProviderEngine.generateTurnStream(
                    config = mp,
                    systemPrompt = buildCloudSystemPrompt(config.systemPromptBase, memorySnippet),
                    historyBlocks = history,
                    tools = tools,
                    sampling = config.sampling
                )
            }
        }

        flow.collect { ev ->
            when (ev) {
                is EngineTurnEvent.ThoughtDelta -> onThought(ev.delta)
                is EngineTurnEvent.TextDelta -> onText(ev.delta)
                is EngineTurnEvent.MediaGenerated -> Unit
                is EngineTurnEvent.ToolCallEmitted -> streamedToolCalls += ev.call
                is EngineTurnEvent.Completed -> completed = ev.result
            }
        }
        val result = completed ?: throw InferenceException(
            code = InferenceException.CODE_CLOUD_HTTP_ERROR,
            message = "Model stream ended without completion event",
            recoverable = true
        )
        return StreamedToolCallFallback.resolve(result, streamedToolCalls)
    }

    private suspend fun executeToolWithFirewall(
        config: OrchestratorRunConfig,
        parentNodeId: String,
        lane: String,
        parsedCall: ParsedToolCall,
        venue: ComputeVenue,
        modelName: String,
        history: MutableList<ContextBlock>,
        emit: suspend (AgentStreamEvent) -> Unit
    ): McpToolResult {
        val toolDef = mcpRegistry.toolsFlow.value.firstOrNull { it.name == parsedCall.toolName }
        var effectiveCall = McpToolCall(
            callId = parsedCall.callId,
            toolName = parsedCall.toolName,
            arguments = parsedCall.arguments,
            requestedByVenue = venue,
            sessionId = config.sessionId
        )
        emit(AgentStreamEvent.ToolCallProposed(effectiveCall))

        val nodeId = "tool_${parsedCall.callId}_${UUID.randomUUID().toString().take(4)}"
        val startMs = SystemClock.elapsedRealtime()
        val decision = firewallEvaluator.evaluate(effectiveCall, toolDef, _isTainted.value)

        var dryRunOnly = false
        val deniedResult: McpToolResult? = when (decision.action) {
            FirewallAction.BLOCK -> {
                persistence.recordAuditEvent("TOOL_BLOCKED", decision.reason, effectiveCall.toolName)
                McpToolResult(
                    callId = effectiveCall.callId,
                    toolName = effectiveCall.toolName,
                    isError = true,
                    contentText = "BLOCKED by Firewall: ${decision.reason.ifBlank { effectiveCall.toolName }}"
                )
            }
            FirewallAction.DRY_RUN -> {
                dryRunOnly = true
                null
            }
            FirewallAction.AUTO_ALLOW -> null
            FirewallAction.ASK_ONCE_SESSION,
            FirewallAction.ALWAYS_CONFIRM,
            FirewallAction.BIOMETRIC_LOCK -> {
                val requiresBio = decision.requiresBiometric || decision.action == FirewallAction.BIOMETRIC_LOCK
                upsertDagNode(
                    ExecutionDagNode(
                        nodeId = nodeId,
                        sessionId = config.sessionId,
                        parentNodeId = parentNodeId,
                        lane = lane,
                        title = effectiveCall.toolName,
                        detail = if (requiresBio) "AWAITING BIOMETRIC" else "AWAITING APPROVAL",
                        venue = venue,
                        state = if (requiresBio) DagNodeState.AWAITING_BIOMETRIC else DagNodeState.AWAITING_APPROVAL,
                        toolCall = effectiveCall
                    )
                ) { emit(AgentStreamEvent.DagUpdated(it)) }

                val req = PendingHitlRequest.ToolApproval(
                    requestId = "hitl_${UUID.randomUUID().toString().take(8)}",
                    sessionId = config.sessionId,
                    summary = decision.reason.ifBlank { "Approve tool ${effectiveCall.toolName}" },
                    requiresBiometric = requiresBio,
                    call = effectiveCall,
                    toolDefinition = toolDef
                )
                val resolution = awaitHitlResolution(req)
                when (resolution) {
                    is HitlResolution.Approved -> {
                        if (resolution.modifiedArgumentsJson != null) {
                            effectiveCall = effectiveCall.copy(arguments = resolution.modifiedArgumentsJson)
                        }
                        if (resolution.rememberForSession) {
                            firewallEvaluator.recordSessionApproval(effectiveCall.toolName)
                        }
                        null
                    }
                    HitlResolution.DryRunOnly -> {
                        dryRunOnly = true
                        null
                    }
                    is HitlResolution.Denied -> {
                        McpToolResult(
                            callId = effectiveCall.callId,
                            toolName = effectiveCall.toolName,
                            isError = true,
                            contentText = "DENIED: ${resolution.reason}"
                        )
                    }
                }
            }
        }

        val result = if (deniedResult != null) {
            deniedResult
        } else if (dryRunOnly) {
            McpToolResult(
                callId = effectiveCall.callId,
                toolName = effectiveCall.toolName,
                isError = false,
                contentText = "[DRY_RUN] Would invoke ${effectiveCall.toolName} with ${effectiveCall.arguments}",
                dryRunSimulated = true
            )
        } else {
            upsertDagNode(
                ExecutionDagNode(
                    nodeId = nodeId,
                    sessionId = config.sessionId,
                    parentNodeId = parentNodeId,
                    lane = lane,
                    title = effectiveCall.toolName,
                    detail = effectiveCall.arguments.toString().take(80),
                    venue = venue,
                    state = DagNodeState.RUNNING,
                    toolCall = effectiveCall
                )
            ) { emit(AgentStreamEvent.DagUpdated(it)) }

            runCatching {
                mcpRegistry.executeToolCall(effectiveCall)
            }.getOrElse { err ->
                McpToolResult(
                    callId = effectiveCall.callId,
                    toolName = effectiveCall.toolName,
                    isError = true,
                    contentText = "Tool execution failed: ${err.message ?: err.javaClass.simpleName}"
                )
            }
        }

        // P0 #5 Taint Tracking: untrusted tool results taint the rest of the turn!
        val isUntrusted = UntrustedContentTag.isUntrustedSource(
            toolName = effectiveCall.toolName,
            serverId = toolDef?.serverId,
            layerIsRemote = toolDef?.layer == McpLayerSource.REMOTE_STREAMABLE_HTTP
        )
        val safeContent = if (isUntrusted && !result.isError && !result.dryRunSimulated) {
            _isTainted.value = true
            UntrustedContentTag.wrap(toolDef?.serverId ?: effectiveCall.toolName, result.contentText)
        } else {
            result.contentText
        }
        val wrappedResult = result.copy(
            contentText = safeContent,
            latencyMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(result.latencyMs)
        )

        appendToolExchange(config.sessionId, history, effectiveCall, wrappedResult, venue, modelName)
        persistence.recordAuditEvent(
            eventType = if (wrappedResult.isError) "TOOL_ERROR" else "TOOL_OK",
            detail = "latency=${wrappedResult.latencyMs}ms dryRun=${wrappedResult.dryRunSimulated} tainted=${_isTainted.value}",
            toolName = effectiveCall.toolName
        )

        upsertDagNode(
            ExecutionDagNode(
                nodeId = nodeId,
                sessionId = config.sessionId,
                parentNodeId = parentNodeId,
                lane = lane,
                title = effectiveCall.toolName,
                detail = if (wrappedResult.isError) "ERR" else "${wrappedResult.latencyMs}ms",
                venue = venue,
                state = if (wrappedResult.isError) DagNodeState.FAILED else DagNodeState.COMPLETED,
                toolCall = effectiveCall,
                toolResult = wrappedResult,
                durationMs = wrappedResult.latencyMs
            )
        ) { emit(AgentStreamEvent.DagUpdated(it)) }

        emit(AgentStreamEvent.ToolCallCompleted(wrappedResult))
        return wrappedResult
    }

    private suspend fun runHybridPlanner(
        config: OrchestratorRunConfig,
        history: List<ContextBlock>,
        memorySnippet: String,
        emit: suspend (AgentStreamEvent) -> Unit
    ): List<String> {
        val nodeId = "plan_${UUID.randomUUID().toString().take(8)}"
        upsertDagNode(
            ExecutionDagNode(
                nodeId = nodeId,
                sessionId = config.sessionId,
                lane = "PRIMARY",
                title = "HYBRID PLANNER",
                detail = config.cloudModel,
                venue = ComputeVenue.CLOUD_GEMINI,
                state = DagNodeState.RUNNING
            )
        ) { emit(AgentStreamEvent.DagUpdated(it)) }

        val redactedQuery = persistence.redactPii(config.userQuery)
        val plannerPrompt = "Decompose the following user goal into 2 to 5 terse imperative steps " +
            "for an on-device Android agent. Return ONLY a JSON array of strings.\nGoal: $redactedQuery"
        val planHistory = listOf(
            ContextBlock(
                blockId = "hp_${UUID.randomUUID().toString().take(6)}",
                sessionId = config.sessionId,
                role = ContextBlockRole.USER,
                text = plannerPrompt
            )
        )

        val steps = runCatching {
            val res = executeSingleModelTurn(
                config = config.copy(requireImageGeneration = false),
                venue = ComputeVenue.CLOUD_GEMINI,
                cloudModel = config.cloudModel,
                multiProvider = null,
                history = planHistory,
                tools = emptyList(),
                memorySnippet = persistence.redactPii(memorySnippet),
                previousInteractionId = null,
                onThought = { emit(AgentStreamEvent.ThoughtDelta(it)) },
                onText = {}
            )
            parsePlanSteps(res.text)
        }.getOrDefault(emptyList())

        upsertDagNode(
            ExecutionDagNode(
                nodeId = nodeId,
                sessionId = config.sessionId,
                lane = "PRIMARY",
                title = "HYBRID PLANNER",
                detail = "${steps.size} steps -> NANO 4",
                venue = ComputeVenue.CLOUD_GEMINI,
                state = if (steps.isNotEmpty()) DagNodeState.COMPLETED else DagNodeState.SKIPPED
            )
        ) { emit(AgentStreamEvent.DagUpdated(it)) }

        return steps
    }

    private fun parsePlanSteps(raw: String): List<String> {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val arrStart = cleaned.indexOf('[')
        val arrEnd = cleaned.lastIndexOf(']')
        if (arrStart >= 0 && arrEnd > arrStart) {
            val parsed = runCatching {
                json.parseToJsonElement(cleaned.substring(arrStart, arrEnd + 1)).jsonArray
                    .mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                    .filter { it.isNotEmpty() }
            }.getOrNull()
            if (!parsed.isNullOrEmpty()) return parsed.take(6)
        }
        return cleaned.lines()
            .map { it.trim().removePrefix("-").removePrefix("*").replace(Regex("^\\d+\\.\\s*"), "").trim() }
            .filter { it.length > 4 }
            .take(5)
    }

    private suspend fun handleInferenceFailure(
        err: InferenceException,
        config: OrchestratorRunConfig,
        history: List<ContextBlock>,
        currentVenue: ComputeVenue,
        emit: suspend (AgentStreamEvent) -> Unit
    ): Pair<ComputeVenue, String>? {
        val canEscalate = currentVenue == ComputeVenue.LOCAL_AICORE_NPU &&
            err.requiresForegroundOrEscalation &&
            config.routingPolicy != RoutingPolicyMode.LOCAL_LOCK

        if (!canEscalate) return null

        val target = if (config.requireImageGeneration) {
            GeminiCloudEngine.MODEL_NANO_BANANA
        } else {
            config.cloudModel
        }
        val approved = requestEscalationIfNeeded(config, history, target, err.message, emit)
        if (!approved) return null

        emit(
            AgentStreamEvent.EscalationTriggered(
                fromModel = nanoEngine.telemetry.value.activeVariantName,
                toModel = target,
                reason = err.code
            )
        )
        return ComputeVenue.CLOUD_GEMINI to target
    }

    private suspend fun requestEscalationIfNeeded(
        config: OrchestratorRunConfig,
        history: List<ContextBlock>,
        targetModel: String,
        reason: String,
        emit: suspend (AgentStreamEvent) -> Unit
    ): Boolean {
        if (config.routingPolicy == RoutingPolicyMode.LOCAL_LOCK) return false
        if (!config.requireEscalationApproval) return true
        val redactedPreview = persistence.redactPii(
            history.lastOrNull { it.role == ContextBlockRole.USER }?.text ?: config.userQuery
        ).take(220)
        val req = PendingHitlRequest.CloudEscalationApproval(
            requestId = "esc_${UUID.randomUUID().toString().take(8)}",
            sessionId = config.sessionId,
            summary = "Escalate to $targetModel",
            requiresBiometric = false,
            targetModel = targetModel,
            redactedPreview = redactedPreview,
            reason = reason
        )
        val resolution = awaitHitlResolution(req)
        return resolution is HitlResolution.Approved
    }

    private suspend fun awaitHitlResolution(request: PendingHitlRequest): HitlResolution {
        val deferred = CompletableDeferred<HitlResolution>()
        activeHitlDeferred.set(deferred)
        _pendingHitl.value = request

        return try {
            if (hitlPrompter != null) {
                val res = hitlPrompter.requestApproval(request)
                activeHitlDeferred.compareAndSet(deferred, null)
                deferred.complete(res)
                res
            } else {
                deferred.await()
            }
        } finally {
            activeHitlDeferred.compareAndSet(deferred, null)
            if (_pendingHitl.value?.requestId == request.requestId) {
                _pendingHitl.value = null
            }
        }
    }

    private suspend fun appendToolExchange(
        sessionId: String,
        history: MutableList<ContextBlock>,
        call: McpToolCall,
        result: McpToolResult,
        venue: ComputeVenue,
        modelName: String
    ) {
        val callBlock = ContextBlock(
            blockId = "tc_${call.callId}_${UUID.randomUUID().toString().take(4)}",
            sessionId = sessionId,
            role = ContextBlockRole.TOOL_CALL,
            text = "${call.toolName}(${call.arguments})",
            toolCall = call,
            venue = venue,
            modelId = modelName,
            estimatedTokens = nanoEngine.tokenBudgetManager.estimateTokens(call.arguments.toString())
        )
        val resBlock = ContextBlock(
            blockId = "tr_${result.callId}_${UUID.randomUUID().toString().take(4)}",
            sessionId = sessionId,
            role = ContextBlockRole.TOOL_RESULT,
            text = result.contentText,
            toolResult = result,
            venue = venue,
            modelId = modelName,
            estimatedTokens = nanoEngine.tokenBudgetManager.estimateTokens(result.contentText),
            latencyMs = result.latencyMs
        )
        history.add(callBlock)
        history.add(resBlock)
        persistence.appendContextBlock(callBlock)
        persistence.appendContextBlock(resBlock)
    }

    private suspend fun selectToolsForVenue(
        userQuery: String,
        venue: ComputeVenue
    ): List<McpToolDefinition> {
        val meta = builtInMetaTools()
        val maxFromMesh = if (venue == ComputeVenue.LOCAL_AICORE_NPU) {
            (ToolSchemaMapper.MAX_NANO_TOOLS - meta.size).coerceAtLeast(1)
        } else {
            16
        }
        val selected = runCatching {
            mcpRegistry.selectToolsForPrompt(userQuery, maxTools = maxFromMesh)
        }.getOrDefault(emptyList())
        return (selected + meta).distinctBy { it.name }.sortedBy { it.name }
    }

    private fun builtInMetaTools(): List<McpToolDefinition> = listOf(
        McpToolDefinition(
            id = "meta.tool_search",
            name = META_TOOL_SEARCH,
            title = "Search Tools",
            description = "Load tools matching a capability keyword.",
            layer = McpLayerSource.REVERSE_SERVER_META,
            serverId = "nexus_meta",
            category = "meta",
            riskTier = RiskTier.READ_ONLY,
            parameters = listOf(
                McpParameterSpec("query", "string", "Capability query", required = true)
            )
        ),
        McpToolDefinition(
            id = "meta.escalate_to_cloud_model",
            name = META_ESCALATE,
            title = "Escalate to Cloud",
            description = "Escalate complex task to Cloud Gemini.",
            layer = McpLayerSource.REVERSE_SERVER_META,
            serverId = "nexus_meta",
            category = "meta",
            riskTier = RiskTier.EXTERNAL_NETWORK,
            parameters = listOf(
                McpParameterSpec("reason", "string", "Escalation reason", required = true),
                McpParameterSpec("target_model", "string", "Cloud model id", required = false, enumValues = listOf(
                    GeminiCloudEngine.MODEL_HELIUM,
                    GeminiCloudEngine.MODEL_NEON,
                    GeminiCloudEngine.MODEL_CARBON,
                    GeminiCloudEngine.MODEL_NANO_BANANA
                ))
            )
        ),
        McpToolDefinition(
            id = "meta.finish",
            name = META_FINISH,
            title = "Finish",
            description = "End turn with final summary.",
            layer = McpLayerSource.REVERSE_SERVER_META,
            serverId = "nexus_meta",
            category = "meta",
            riskTier = RiskTier.READ_ONLY,
            parameters = listOf(
                McpParameterSpec("summary", "string", "Final answer", required = true)
            )
        )
    )

    private fun resolveInitialVenue(config: OrchestratorRunConfig): ComputeVenue = when {
        config.routingPolicy == RoutingPolicyMode.LOCAL_LOCK -> ComputeVenue.LOCAL_AICORE_NPU
        config.forceVenue != null -> config.forceVenue
        config.routingPolicy == RoutingPolicyMode.CLOUD_OVERRIDE -> {
            if (config.multiProviderConfig != null) {
                if (config.multiProviderConfig.isLocalLoopback) ComputeVenue.LOCAL_ARCH_PROOT
                else ComputeVenue.CLOUD_MULTI_PROVIDER
            } else {
                ComputeVenue.CLOUD_GEMINI
            }
        }
        else -> ComputeVenue.LOCAL_AICORE_NPU
    }

    private fun enforceLocalLock(
        policy: RoutingPolicyMode,
        venue: ComputeVenue,
        multiProvider: MultiProviderConfig?
    ) {
        if (policy != RoutingPolicyMode.LOCAL_LOCK) return
        val isCloudVenue = venue == ComputeVenue.CLOUD_GEMINI ||
            venue == ComputeVenue.CLOUD_GEMINI_LIVE_DUPLEX ||
            (venue == ComputeVenue.CLOUD_MULTI_PROVIDER && multiProvider?.isLocalLoopback != true)
        if (isCloudVenue) {
            throw InferenceException(
                code = InferenceException.CODE_LOCAL_LOCK_BLOCKED,
                message = "${InferenceException.CODE_LOCAL_LOCK_BLOCKED} LOCAL_LOCK hard-blocked outbound cloud call ($venue).",
                recoverable = false
            )
        }
    }

    private fun buildCloudSystemPrompt(base: String, memorySnippet: String): String =
        if (memorySnippet.isBlank()) base else "$base\n\n[MEMORY]\n$memorySnippet"

    private fun modelLabelFor(
        venue: ComputeVenue,
        cloudModel: String,
        multiProvider: MultiProviderConfig?
    ): String = when (venue) {
        ComputeVenue.LOCAL_AICORE_NPU -> nanoEngine.telemetry.value.activeVariantName
        ComputeVenue.CLOUD_GEMINI, ComputeVenue.CLOUD_GEMINI_LIVE_DUPLEX -> cloudModel
        ComputeVenue.CLOUD_MULTI_PROVIDER, ComputeVenue.LOCAL_ARCH_PROOT ->
            multiProvider?.let { "${it.providerId}:${it.modelId}" } ?: "ollama_local"
    }

    private suspend fun upsertDagNode(
        node: ExecutionDagNode,
        onUpdate: (suspend (List<ExecutionDagNode>) -> Unit)? = null
    ) {
        var snapshot: List<ExecutionDagNode> = emptyList()
        _dagNodes.update { prev ->
            val mutable = prev.toMutableList()
            val idx = mutable.indexOfFirst { it.nodeId == node.nodeId }
            if (idx >= 0) mutable[idx] = node else mutable.add(node)
            snapshot = mutable.toList()
            snapshot
        }
        onUpdate?.invoke(snapshot)
    }

    private fun ComputeVenue.shortLabel(): String = when (this) {
        ComputeVenue.LOCAL_AICORE_NPU -> "NPU"
        ComputeVenue.CLOUD_GEMINI -> "GEMINI"
        ComputeVenue.CLOUD_GEMINI_LIVE_DUPLEX -> "LIVE"
        ComputeVenue.CLOUD_MULTI_PROVIDER -> "CLOUD"
        ComputeVenue.LOCAL_ARCH_PROOT -> "ARCH"
    }

    companion object {
        const val META_TOOL_SEARCH = "tool_search"
        const val META_ESCALATE = "escalate_to_cloud_model"
        const val META_FINISH = "finish"
    }
}
