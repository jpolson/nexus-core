package dev.jpolson.nexuscore.ui.state

import dev.jpolson.nexuscore.core.contract.AiCoreHardwareTelemetry
import dev.jpolson.nexuscore.core.contract.ComputeVenue
import dev.jpolson.nexuscore.core.contract.ContextBlock
import dev.jpolson.nexuscore.core.contract.ExecutionDagNode
import dev.jpolson.nexuscore.core.contract.FirewallAction
import dev.jpolson.nexuscore.core.contract.HitlResolution
import dev.jpolson.nexuscore.core.contract.McpLayerSource
import dev.jpolson.nexuscore.core.contract.McpToolCall
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import dev.jpolson.nexuscore.core.contract.McpToolResult
import dev.jpolson.nexuscore.core.contract.PendingHitlRequest
import dev.jpolson.nexuscore.core.contract.RiskTier
import dev.jpolson.nexuscore.core.contract.RoutingPolicyMode
import dev.jpolson.nexuscore.core.contract.SamplingParameters
import kotlinx.serialization.json.JsonObject

/**
 * Available venue/model selector pills on Deck 01 Command Deck.
 */
enum class ModelVenueOption(
    val id: String,
    val label: String,
    val venue: ComputeVenue,
    val isCloud: Boolean,
    val modelId: String
) {
    NANO_4_NPU("nano4", "NANO-4 NPU", ComputeVenue.LOCAL_AICORE_NPU, isCloud = false, modelId = "gemini-nano-4"),
    HELIUM("helium", "HELIUM", ComputeVenue.CLOUD_GEMINI, isCloud = true, modelId = "gemini-helium"),
    NEON_4("neon4", "4-NEON", ComputeVenue.CLOUD_GEMINI, isCloud = true, modelId = "gemini-4-neon"),
    CARBON_4("carbon4", "4-CARBON", ComputeVenue.CLOUD_GEMINI, isCloud = true, modelId = "gemini-4-carbon"),
    BANANA_3("banana3", "BANANA-3", ComputeVenue.CLOUD_GEMINI, isCloud = true, modelId = "gemini-nano-banana-3"),
    DUPLEX_1("duplex1", "DUPLEX-1", ComputeVenue.CLOUD_GEMINI_LIVE_DUPLEX, isCloud = true, modelId = "gemini-live-duplex-1"),
    MULTI_ARCH("multi_arch", "MULTI/ARCH", ComputeVenue.LOCAL_ARCH_PROOT, isCloud = false, modelId = "ollama/arch-local")
}

enum class VoiceEngineMode(val label: String) {
    LOCAL_OFFLINE("LOCAL OFFLINE"),
    GEMINI_LIVE_DUPLEX("GEMINI LIVE DUPLEX")
}

enum class AgentRunPhase {
    IDLE,
    LISTENING,
    THINKING,
    SPEAKING,
    EXECUTING_TOOL,
    HITL_HOLD,
    ERROR
}

enum class SoulViewMode {
    CONSTELLATION,
    SKILLS_STUDIO
}

enum class HudPillMode {
    COLLAPSED,
    EDGE_BLADE,
    EXPANDED
}

enum class PermissionCheckStatus {
    GRANTED,
    ACTION_REQUIRED,
    RESTRICTED_LOCKED,
    CHECKING,
    OPTIONAL
}

data class DuplexCaptionItem(
    val transcriptId: String,
    val source: String, // "YOU" or "LIVE"
    val text: String,
    val isFinal: Boolean = false,
    val timestampMs: Long = 0L
)

data class McpServerStatusUi(
    val serverId: String,
    val name: String,
    val layer: McpLayerSource,
    val endpointUrl: String,
    val enabled: Boolean,
    val status: String, // "ONLINE", "STANDBY", "OFFLINE", "DEGRADED", "LOCKED"
    val lastLatencyMs: Long?, // null -> show "—"
    val toolCount: Int,
    val latencyHistoryMs: List<Float> = emptyList(),
    val diagnosticNote: String = ""
)

data class ReverseMcpPanelState(
    val isRunning: Boolean = false,
    val bindLanTailscale: Boolean = false,
    val port: Int = 8765,
    val loopbackUrl: String = "http://127.0.0.1:8765/mcp",
    val lanUrl: String? = null,
    val bearerToken: String = "",
    val archHmacSecret: String = "",
    val connectedClients: Int = 0,
    val lastRequestNote: String = ""
)

data class ArchBridgeState(
    val isReachable: Boolean = false,
    val endpointUrl: String = "http://127.0.0.1:8766",
    val lastPingMs: Long? = null,
    val stdioProxyCommand: String = "python3 ~/.config/omalauncher/nexus_arch_daemon.py --port 8766",
    val lastExportStatus: String = "",
    val daemonRunningNote: String = "NO SIGNAL"
)

data class ShizukuStatusState(
    val binderAlive: Boolean = false,
    val permissionGranted: Boolean = false,
    val versionLabel: String = "—",
    val lastUnlockStatus: String = ""
)

data class ToolTestResultUi(
    val toolName: String,
    val isError: Boolean,
    val isDryRun: Boolean,
    val latencyMs: Long,
    val outputText: String,
    val timestampMs: Long
)

data class MemoryNodeUi(
    val nodeId: String,
    val label: String,
    val kind: String, // CONCEPT, PERSON, APP, SKILL, PREFERENCE, FACT
    val content: String,
    val importance: Float = 0.5f,
    val accessCount: Int = 0,
    val x: Float = 0f,
    val y: Float = 0f,
    val z: Float = 0f
)

data class MemoryEdgeUi(
    val edgeId: String,
    val fromNodeId: String,
    val toNodeId: String,
    val relation: String,
    val weight: Float = 0.7f
)

enum class DiffLineKind {
    CONTEXT,
    ADDED,
    REMOVED
}

data class SkillDiffLine(
    val kind: DiffLineKind,
    val text: String
)

data class SkillDocumentUi(
    val slug: String,
    val name: String,
    val description: String,
    val version: String,
    val tags: List<String> = emptyList(),
    val updatedAt: String = "—",
    val markdownContent: String,
    val hasPrevVersion: Boolean = false,
    val diffLines: List<SkillDiffLine> = emptyList()
)

data class TokenBudgetBreakdown(
    val tokenLimit: Int = 4096,
    val systemTokens: Int = 0,
    val toolTokens: Int = 0,
    val memoryTokens: Int = 0,
    val historyTokens: Int = 0,
    val outputReserveTokens: Int = 500,
    val hasMeasuredTokens: Boolean = false
) {
    val usedTokens: Int get() = systemTokens + toolTokens + memoryTokens + historyTokens
    val totalAllocated: Int get() = usedTokens + outputReserveTokens
}

data class FirewallRuleUi(
    val ruleId: String,
    val serverIdPattern: String,
    val toolNamePattern: String,
    val argRegexPattern: String,
    val action: FirewallAction,
    val riskTier: RiskTier? = null,
    val displayLabel: String = toolNamePattern
)

data class AuditLogRowUi(
    val seqId: Long,
    val timestampMs: Long,
    val sessionId: String,
    val toolName: String,
    val venue: String,
    val actionTaken: String,
    val argsRedactedSummary: String,
    val prevHash: String,
    val entryHash: String,
    val keystoreHmac: String,
    val isFractured: Boolean = false
)

data class AuditVerificationUi(
    val checked: Boolean = false,
    val isValid: Boolean = true,
    val totalEntries: Int = 0,
    val brokenAtSeqId: Long? = null,
    val detail: String = ""
)

data class AutomationTriggerUi(
    val triggerId: String,
    val name: String,
    val triggerType: String, // NOTIFICATION, SMS, CHARGING, CLIPBOARD, CRON
    val filterPattern: String,
    val cronExpr: String,
    val promptTemplate: String,
    val enabled: Boolean,
    val lastFiredMs: Long? = null
)

data class VaultSettingsUi(
    val geminiKeySet: Boolean = false,
    val grokKeySet: Boolean = false,
    val anthropicKeySet: Boolean = false,
    val openRouterKeySet: Boolean = false,
    val openaiCompatBaseUrl: String = "",
    val openaiCompatModel: String = "",
    val tailscaleOllamaUrl: String = ""
)

data class OnboardingItemUi(
    val id: String,
    val index: String,
    val title: String,
    val subtitle: String,
    val status: PermissionCheckStatus,
    val actionLabel: String,
    val secondaryActionLabel: String? = null,
    val restrictedSettingsHint: Boolean = false
)

data class ToolPayloadPreviewUi(
    val refId: String,
    val toolName: String,
    val fullPayloadText: String,
    val byteSize: Int
)

/**
 * Single immutable snapshot consumed by all 6 Tactical Neural OS Cockpit Decks.
 * Fields with no telemetry yet default to null / 0 / empty so the UI renders "—" / "NO SIGNAL".
 */
data class CockpitUiState(
    // Global / Session
    val sessionId: String = "default",
    val sessionTitle: String = "SESSION 01",
    val selectedDeckIndex: Int = 0,
    val routingPolicyMode: RoutingPolicyMode = RoutingPolicyMode.LOCAL_FIRST_SMART_ESCALATE,
    val activeVenue: ComputeVenue = ComputeVenue.LOCAL_AICORE_NPU,
    val selectedModelOption: ModelVenueOption = ModelVenueOption.NANO_4_NPU,
    val runPhase: AgentRunPhase = AgentRunPhase.IDLE,
    val statusBannerText: String = "",
    val isSessionTainted: Boolean = false,
    val taintSource: String? = null,
    val pendingHitl: PendingHitlRequest? = null,
    val thermalHeadroom: Float? = null, // null -> "—"
    val showOnboardingSheet: Boolean = false,

    // Hardware & Voice
    val aiCoreTelemetry: AiCoreHardwareTelemetry = AiCoreHardwareTelemetry(),
    val voiceEngineMode: VoiceEngineMode = VoiceEngineMode.LOCAL_OFFLINE,
    val micActive: Boolean = false,
    val handsFreeMicLatched: Boolean = false,
    val cameraVisionEnabled: Boolean = false,
    val screenVisionEnabled: Boolean = false,
    val audioRmsLevel: Float = 0f,
    val liveTps: Float? = null, // null -> "—"
    val escalationShockwaveSeq: Int = 0,
    val streamingBlockId: String? = null,
    val streamingModelText: String = "",
    val streamingThoughtText: String = "",
    val streamingThoughtDurationMs: Long = 0L,
    val streamingThoughtTokens: Int = 0,
    val partialTranscript: String = "",
    val duplexCaptions: List<DuplexCaptionItem> = emptyList(),

    // Deck 01 & 05 shared context tape
    val contextBlocks: List<ContextBlock> = emptyList(),
    val expandedPayloadByRefId: Map<String, ToolPayloadPreviewUi> = emptyMap(),
    val sampling: SamplingParameters = SamplingParameters(),
    val tokenBudget: TokenBudgetBreakdown = TokenBudgetBreakdown(),
    val systemPromptDraft: String = "",

    // Deck 02 DAG & Sub-Agent Ops
    val dagNodes: List<ExecutionDagNode> = emptyList(),
    val latencySparklineMs: List<Float> = emptyList(),

    // Deck 03 MCP Mesh & Omalauncher Bridge
    val mcpServers: List<McpServerStatusUi> = emptyList(),
    val mcpTools: List<McpToolDefinition> = emptyList(),
    val reverseMcp: ReverseMcpPanelState = ReverseMcpPanelState(),
    val archBridge: ArchBridgeState = ArchBridgeState(),
    val shizuku: ShizukuStatusState = ShizukuStatusState(),
    val lastToolTestResult: ToolTestResultUi? = null,

    // Deck 04 Soul Constellation & Skill.md Studio
    val soulViewMode: SoulViewMode = SoulViewMode.CONSTELLATION,
    val memoryNodes: List<MemoryNodeUi> = emptyList(),
    val memoryEdges: List<MemoryEdgeUi> = emptyList(),
    val skills: List<SkillDocumentUi> = emptyList(),
    val selectedSkillSlug: String? = null,

    // Deck 06 Shield, Audit Chain & Automations
    val firewallRules: List<FirewallRuleUi> = emptyList(),
    val auditEntries: List<AuditLogRowUi> = emptyList(),
    val auditVerification: AuditVerificationUi = AuditVerificationUi(),
    val redactionPreviewInput: String = "",
    val redactionPreviewOutput: String = "",
    val redactionTokenCount: Int = 0,
    val automationTriggers: List<AutomationTriggerUi> = emptyList(),
    val vaultSettings: VaultSettingsUi = VaultSettingsUi(),

    // Onboarding checklist
    val onboardingItems: List<OnboardingItemUi> = emptyList()
)

data class HudPillUiState(
    val mode: HudPillMode = HudPillMode.COLLAPSED,
    val activeVenue: ComputeVenue = ComputeVenue.LOCAL_AICORE_NPU,
    val runPhase: AgentRunPhase = AgentRunPhase.IDLE,
    val tickerText: String = "STANDBY",
    val audioRmsLevel: Float = 0f,
    val isListening: Boolean = false,
    val localLocked: Boolean = false,
    val isEditorFocused: Boolean = false,
    val pendingHitl: PendingHitlRequest? = null,
    val dockedRight: Boolean = true
)

/**
 * Callback interface separating all 6 decks, HUD pill, and Onboarding sheet
 * from ViewModel / Service wiring.
 */
interface CockpitActions {
    // Navigation & Global
    fun onSelectDeck(index: Int) {}
    fun onOpenOnboarding(open: Boolean) {}
    fun onSetSecureWindow(secure: Boolean) {}
    fun onResolveHitl(resolution: HitlResolution) {}
    fun onKillActiveRun() {}

    // Deck 01: Command
    fun onToggleLocalLock(locked: Boolean) {}
    fun onSelectModelOption(option: ModelVenueOption) {}
    fun onTriggerAiCoreDownload() {}
    fun onSendPrompt(text: String) {}
    fun onToggleCameraVision(enabled: Boolean) {}
    fun onToggleScreenVision(enabled: Boolean) {}
    fun onSelectVoiceEngine(mode: VoiceEngineMode) {}
    fun onPushToTalkChanged(pressed: Boolean) {}
    fun onToggleHandsFreeMic(latched: Boolean) {}

    // Deck 02: DAG & Sub-Agent Ops
    fun onUpdateNodeArguments(nodeId: String, newArgs: JsonObject) {}
    fun onForkFromNode(nodeId: String) {}
    fun onSpawnParallelSubAgents(prompt: String, count: Int) {}

    // Deck 03: MCP Mesh & Omalauncher Bridge
    fun onRefreshMcpMesh() {}
    fun onToggleMcpServer(serverId: String, enabled: Boolean) {}
    fun onToggleReverseMcpRunning(running: Boolean) {}
    fun onToggleReverseMcpLan(enabled: Boolean) {}
    fun onRotateReverseMcpToken() {}
    fun onRotateArchHmacSecret() {}
    fun onPingArchBridge(endpointUrl: String) {}
    fun onUpdateArchEndpoint(endpointUrl: String) {}
    fun onExportArchArtifacts() {}
    fun onRegisterRemoteMcpServer(name: String, endpointUrl: String, authHeaderKey: String) {}
    fun onShizukuUnlockRestrictedSettings() {}
    fun onRunMcpToolTest(toolName: String, argsJson: String, dryRun: Boolean) {}

    // Deck 04: Soul Constellation & Skill Studio
    fun onSelectSoulViewMode(mode: SoulViewMode) {}
    fun onCreateMemoryNode(label: String, kind: String, content: String) {}
    fun onPruneMemoryNode(nodeId: String) {}
    fun onSelectSkill(slug: String) {}
    fun onSaveSkillMarkdown(slug: String, markdown: String) {}
    fun onSynthesizeSkillFromSession() {}

    // Deck 05: Context Surgeon
    fun onFlushPrefixCache() {}
    fun onUpdateSampling(sampling: SamplingParameters) {}
    fun onUpdateSystemPrompt(prompt: String) {}
    fun onToggleBlockEnabled(blockId: String, enabled: Boolean) {}
    fun onToggleBlockPinned(blockId: String, pinned: Boolean) {}
    fun onUpdateBlockText(blockId: String, text: String) {}
    fun onDeleteBlock(blockId: String) {}
    fun onRequestToolPayload(refId: String) {}

    // Deck 06: Firewall, Audit Chain & Automations
    fun onUpdateFirewallRule(ruleId: String, toolPattern: String, action: FirewallAction) {}
    fun onResetSessionTaint() {}
    fun onRedactionPreviewChanged(rawInput: String) {}
    fun onVerifyAuditChain() {}
    fun onToggleAutomationTrigger(triggerId: String, enabled: Boolean) {}
    fun onCreateAutomationTrigger(
        name: String,
        triggerType: String,
        filterPattern: String,
        cronExpr: String,
        promptTemplate: String
    ) {}
    fun onDeleteAutomationTrigger(triggerId: String) {}
    fun onSaveVaultSecret(slot: String, value: String) {}

    // Onboarding
    fun onExecuteOnboardingAction(itemId: String, isSecondary: Boolean = false) {}
    fun onRefreshOnboardingChecks() {}
}
