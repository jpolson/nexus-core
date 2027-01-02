package dev.jpolson.nexuscore

import dev.jpolson.nexuscore.core.contract.ComputeVenue
import dev.jpolson.nexuscore.core.contract.ContextBlock
import dev.jpolson.nexuscore.core.contract.ContextBlockRole
import dev.jpolson.nexuscore.core.contract.McpToolCall
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import dev.jpolson.nexuscore.core.contract.McpToolResult
import dev.jpolson.nexuscore.core.storage.NexusRepository
import dev.jpolson.nexuscore.engine.OrchestratorRunConfig
import dev.jpolson.nexuscore.engine.orchestrator.CognitiveOrchestrator
import dev.jpolson.nexuscore.mcp.UnifiedMcpMesh
import dev.jpolson.nexuscore.voice.GeminiLiveDuplexEngine
import dev.jpolson.nexuscore.voice.LocalVoiceEngine
import dev.jpolson.nexuscore.voice.VoiceOrchestratorPort
import dev.jpolson.nexuscore.voice.VoicePortRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Voice transcript routing into the orchestrator and Live tool execution.
 */
object NexusVoiceBinder {
    fun register(
        appScope: CoroutineScope,
        orchestrator: CognitiveOrchestrator,
        routingPolicyMode: () -> dev.jpolson.nexuscore.core.contract.RoutingPolicyMode,
        localVoiceEngine: LocalVoiceEngine,
        geminiLiveEngine: GeminiLiveDuplexEngine,
        mcpMesh: UnifiedMcpMesh,
        repository: NexusRepository
    ) {
        val voicePort = object : VoiceOrchestratorPort {
            override suspend fun onTranscriptFinalized(
                transcript: String,
                isVoiceMode: Boolean,
                fromWakeWord: Boolean
            ) {
                orchestrator.runTurn(
                    OrchestratorRunConfig(
                        sessionId = NexusRepository.DEFAULT_SESSION_ID,
                        userQuery = transcript,
                        routingPolicy = routingPolicyMode()
                    )
                ).collect { ev ->
                    if (isVoiceMode && ev is dev.jpolson.nexuscore.core.contract.AgentStreamEvent.TextDelta) {
                        localVoiceEngine.speakStreamingDelta(ev.delta)
                    } else if (isVoiceMode && ev is dev.jpolson.nexuscore.core.contract.AgentStreamEvent.Completed) {
                        localVoiceEngine.flushStreamingSpeech()
                    }
                }
            }

            override suspend fun listLiveTools(): List<McpToolDefinition> =
                mcpMesh.toolsFlow.value.take(16)

            override suspend fun executeToolCall(call: McpToolCall): McpToolResult =
                mcpMesh.executeToolCall(call)

            override fun onLiveTurnCompleted(userText: String?, modelText: String?) {
                appScope.launch {
                    if (!userText.isNullOrBlank()) {
                        repository.upsertContextBlock(
                            ContextBlock(
                                blockId = "blk_${UUID.randomUUID().toString().take(8)}",
                                sessionId = NexusRepository.DEFAULT_SESSION_ID,
                                role = ContextBlockRole.USER,
                                text = userText,
                                venue = ComputeVenue.CLOUD_GEMINI_LIVE_DUPLEX,
                                modelId = "gemini-live-duplex-1"
                            )
                        )
                    }
                    if (!modelText.isNullOrBlank()) {
                        repository.upsertContextBlock(
                            ContextBlock(
                                blockId = "blk_${UUID.randomUUID().toString().take(8)}",
                                sessionId = NexusRepository.DEFAULT_SESSION_ID,
                                role = ContextBlockRole.MODEL,
                                text = modelText,
                                venue = ComputeVenue.CLOUD_GEMINI_LIVE_DUPLEX,
                                modelId = "gemini-live-duplex-1"
                            )
                        )
                    }
                }
            }

            override fun markContextTainted(source: String) {
                appScope.launch {
                    repository.markSessionTainted(NexusRepository.DEFAULT_SESSION_ID, source)
                }
            }
        }
        VoicePortRegistry.register(voicePort)
        geminiLiveEngine.bindOrchestrator(voicePort)
    }
}
