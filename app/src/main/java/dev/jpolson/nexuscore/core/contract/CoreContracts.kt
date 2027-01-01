package dev.jpolson.nexuscore.core.contract

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Shared immutable domain contracts across all NEXUS // CORE subsystems:
 * - Slice A (`core.storage`, `core.memory`, `core.skills`, `core.firewall`)
 * - Slice B (`engine.aicore`, `engine.cloud`, `engine.router`, `engine.orchestrator`)
 * - Slice C (`mcp.*`, `bridge.omalauncher`, `bridge.shizuku`)
 * - Slice D (`voice.*`, `service.*`)
 * - Slice E (`ui.*`)
 */

@Serializable
enum class ComputeVenue {
    LOCAL_AICORE_NPU,
    CLOUD_GEMINI,
    CLOUD_GEMINI_LIVE_DUPLEX,
    CLOUD_MULTI_PROVIDER,
    LOCAL_ARCH_PROOT
}

@Serializable
enum class RoutingPolicyMode {
    LOCAL_LOCK,
    LOCAL_FIRST_SMART_ESCALATE,
    HYBRID_PLANNER_EXECUTOR,
    CLOUD_OVERRIDE
}

@Serializable
enum class FirewallAction {
    AUTO_ALLOW,
    ASK_ONCE_SESSION,
    ALWAYS_CONFIRM,
    BIOMETRIC_LOCK,
    DRY_RUN,
    BLOCK
}

@Serializable
enum class McpLayerSource {
    NATIVE_PHONE_PACK,
    ANDROID_APP_FUNCTIONS,
    OMA_ARCH_PROOT_BRIDGE,
    REMOTE_STREAMABLE_HTTP,
    REVERSE_SERVER_META
}

@Serializable
enum class RiskTier {
    READ_ONLY,
    LOCAL_MUTATION,
    EXTERNAL_NETWORK,
    PRIVILEGED_SHELL_OR_UI,
    DESTRUCTIVE_OR_SENSITIVE
}

@Serializable
data class McpParameterSpec(
    val name: String,
    val type: String, // "string", "integer", "number", "boolean", "object", "array"
    val description: String,
    val required: Boolean = false,
    val enumValues: List<String> = emptyList()
)

@Serializable
data class McpToolDefinition(
    val id: String, // e.g. "phone.screen_click" or "arch.exec_bash"
    val name: String, // camelCase / snake_case tool name for LLM function calling
    val title: String,
    val description: String,
    val layer: McpLayerSource,
    val serverId: String,
    val category: String,
    val riskTier: RiskTier = RiskTier.READ_ONLY,
    val parameters: List<McpParameterSpec> = emptyList(),
    val rawJsonSchema: JsonObject? = null,
    val enabled: Boolean = true
)

@Serializable
data class McpToolCall(
    val callId: String,
    val toolName: String,
    val arguments: JsonObject,
    val requestedByVenue: ComputeVenue = ComputeVenue.LOCAL_AICORE_NPU,
    val sessionId: String = "default",
    val timestampMs: Long = System.currentTimeMillis()
)

@Serializable
data class McpToolResult(
    val callId: String,
    val toolName: String,
    val isError: Boolean = false,
    val contentText: String,
    val structuredJson: JsonElement? = null,
    val latencyMs: Long = 0L,
    val dryRunSimulated: Boolean = false
)

interface McpToolProvider {
    val providerId: String
    val displayName: String
    val layer: McpLayerSource
    suspend fun listTools(): List<McpToolDefinition>
    suspend fun invokeTool(call: McpToolCall): McpToolResult
}

interface McpMeshRegistry {
    val toolsFlow: StateFlow<List<McpToolDefinition>>
    fun registerProvider(provider: McpToolProvider)
    fun unregisterProvider(providerId: String)
    suspend fun refreshAllTools(): List<McpToolDefinition>
    suspend fun selectToolsForPrompt(userQuery: String, maxTools: Int = 12): List<McpToolDefinition>
    suspend fun executeToolCall(call: McpToolCall): McpToolResult
}

@Serializable
enum class ContextBlockRole {
    SYSTEM,
    USER,
    MODEL,
    THOUGHT,
    TOOL_CALL,
    TOOL_RESULT
}

@Serializable
data class ContextBlock(
    val blockId: String,
    val sessionId: String,
    val role: ContextBlockRole,
    val text: String,
    val toolCall: McpToolCall? = null,
    val toolResult: McpToolResult? = null,
    val mediaUri: String? = null,
    val mediaMimeType: String? = null,
    val venue: ComputeVenue = ComputeVenue.LOCAL_AICORE_NPU,
    val modelId: String = "gemini-nano-4",
    val estimatedTokens: Int = 0,
    val latencyMs: Long = 0L,
    val isEnabledInContext: Boolean = true,
    val isPinned: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis()
)

@Serializable
data class SamplingParameters(
    val temperature: Float = 0.2f,
    val topK: Int = 20,
    val maxOutputTokens: Int = 1024,
    val thinkingLevel: String = "medium",
    val compactionStrategy: String = "SUMMARIZATION", // SUMMARIZATION | SLIDING_WINDOW | MANUAL
    val maxTurns: Int = 10
)

@Serializable
enum class DagNodeState {
    PENDING,
    RUNNING,
    AWAITING_APPROVAL,
    AWAITING_BIOMETRIC,
    COMPLETED,
    FAILED,
    SKIPPED
}

@Serializable
data class ExecutionDagNode(
    val nodeId: String,
    val sessionId: String,
    val parentNodeId: String? = null,
    val lane: String = "PRIMARY", // PRIMARY or SUB_AGENT_<N>
    val title: String,
    val detail: String = "",
    val venue: ComputeVenue = ComputeVenue.LOCAL_AICORE_NPU,
    val state: DagNodeState = DagNodeState.PENDING,
    val toolCall: McpToolCall? = null,
    val toolResult: McpToolResult? = null,
    val startedAtMs: Long = System.currentTimeMillis(),
    val durationMs: Long = 0L,
    val tokensUsed: Int = 0
)

sealed interface PendingHitlRequest {
    val requestId: String
    val sessionId: String
    val summary: String
    val requiresBiometric: Boolean

    data class ToolApproval(
        override val requestId: String,
        override val sessionId: String,
        override val summary: String,
        override val requiresBiometric: Boolean,
        val call: McpToolCall,
        val toolDefinition: McpToolDefinition?
    ) : PendingHitlRequest

    data class CloudEscalationApproval(
        override val requestId: String,
        override val sessionId: String,
        override val summary: String,
        override val requiresBiometric: Boolean = false,
        val targetModel: String,
        val redactedPreview: String,
        val reason: String
    ) : PendingHitlRequest
}

sealed interface HitlResolution {
    data class Approved(val modifiedArgumentsJson: JsonObject? = null, val rememberForSession: Boolean = false) : HitlResolution
    data object DryRunOnly : HitlResolution
    data class Denied(val reason: String = "Blocked by operator") : HitlResolution
}

sealed interface AgentStreamEvent {
    data class StatusChange(val status: String, val venue: ComputeVenue, val modelName: String) : AgentStreamEvent
    data class ThoughtDelta(val delta: String) : AgentStreamEvent
    data class TextDelta(val delta: String, val venue: ComputeVenue) : AgentStreamEvent
    data class ToolCallProposed(val call: McpToolCall) : AgentStreamEvent
    data class ToolCallCompleted(val result: McpToolResult) : AgentStreamEvent
    data class DagUpdated(val nodes: List<ExecutionDagNode>) : AgentStreamEvent
    data class EscalationTriggered(val fromModel: String, val toModel: String, val reason: String) : AgentStreamEvent
    data class Completed(val totalTokens: Int, val totalLatencyMs: Long, val finalVenue: ComputeVenue) : AgentStreamEvent
    data class Error(val message: String, val recoverable: Boolean = true) : AgentStreamEvent
}

@Serializable
data class AiCoreHardwareTelemetry(
    val featureStatus: String = "CHECKING", // AVAILABLE, DOWNLOADABLE, DOWNLOADING, UNAVAILABLE
    val activeVariantName: String = "gemini-nano-4",
    val functionCallingSupported: Boolean = true,
    val tokenLimit: Int = 4096,
    val downloadProgressBytes: Long = 0L,
    val prefixCacheWarm: Boolean = false,
    val lastTokensPerSec: Float = 0f,
    val diagnosticNote: String = ""
)
