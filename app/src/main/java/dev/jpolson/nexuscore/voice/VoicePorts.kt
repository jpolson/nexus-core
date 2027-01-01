package dev.jpolson.nexuscore.voice

import dev.jpolson.nexuscore.core.contract.McpToolCall
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import dev.jpolson.nexuscore.core.contract.McpToolResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * High-level voice pipeline state exposed to the Orb shader, Annunciator Strip, and HUD Pill.
 */
enum class VoiceSessionState {
    IDLE,
    LISTENING,
    THINKING,
    SPEAKING,
    LIVE_DUPLEX,
    LIVE_STANDARD,
    PAUSED_AUDIO_FOCUS,
    ERROR
}

/**
 * Single rolling caption row for overlapping full-duplex speech (keyed by [transcriptId] + [source]).
 * Spec §A8 / Gemini Live Duplex 1: 3-row rolling captions with `YOU ›` (`"user"`) and `LIVE ‹` (`"model"`).
 */
data class DuplexCaptionRow(
    val transcriptId: String,
    val source: String, // "user" | "model"
    val text: String,
    val isFinal: Boolean = false,
    val updatedAtMs: Long = System.currentTimeMillis()
)

/**
 * Decoupled port implemented by `engine.orchestrator` / `NexusContainer` so `voice.*`
 * can dispatch finalized transcripts and execute MCP tools through the security firewall
 * without circular package dependencies.
 */
interface VoiceOrchestratorPort {
    suspend fun onTranscriptFinalized(
        transcript: String,
        isVoiceMode: Boolean,
        fromWakeWord: Boolean = false
    )

    suspend fun listLiveTools(): List<McpToolDefinition>

    suspend fun executeToolCall(call: McpToolCall): McpToolResult

    fun onLiveTurnCompleted(userText: String?, modelText: String?) {}

    fun markContextTainted(source: String) {}
}

/**
 * Thread-safe registry allowing services and voice engines to resolve the active
 * [VoiceOrchestratorPort] once `NexusContainer` initializes.
 */
object VoicePortRegistry {
    private val _orchestratorPort = MutableStateFlow<VoiceOrchestratorPort?>(null)
    val orchestratorPort: StateFlow<VoiceOrchestratorPort?> = _orchestratorPort.asStateFlow()

    fun register(port: VoiceOrchestratorPort) {
        _orchestratorPort.value = port
    }

    fun unregister(port: VoiceOrchestratorPort) {
        if (_orchestratorPort.value === port) {
            _orchestratorPort.value = null
        }
    }

    fun current(): VoiceOrchestratorPort? = _orchestratorPort.value
}
