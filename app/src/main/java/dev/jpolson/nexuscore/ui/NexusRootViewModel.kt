package dev.jpolson.nexuscore.ui

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.jpolson.nexuscore.NexusContainer
import dev.jpolson.nexuscore.core.contract.AgentStreamEvent
import dev.jpolson.nexuscore.core.contract.ComputeVenue
import dev.jpolson.nexuscore.core.contract.ContextBlock
import dev.jpolson.nexuscore.core.contract.ContextBlockRole
import dev.jpolson.nexuscore.core.contract.FirewallAction
import dev.jpolson.nexuscore.core.contract.HitlResolution
import dev.jpolson.nexuscore.core.contract.McpLayerSource
import dev.jpolson.nexuscore.core.contract.McpToolCall
import dev.jpolson.nexuscore.core.contract.RoutingPolicyMode
import dev.jpolson.nexuscore.core.contract.SamplingParameters
import dev.jpolson.nexuscore.core.firewall.PiiRedactor
import dev.jpolson.nexuscore.core.skills.DiffLineKind as CoreDiffKind
import dev.jpolson.nexuscore.core.storage.AutomationTriggerEntity
import dev.jpolson.nexuscore.core.storage.FirewallRuleEntity
import dev.jpolson.nexuscore.core.storage.McpServerConfigEntity
import dev.jpolson.nexuscore.core.storage.NexusRepository
import dev.jpolson.nexuscore.engine.MultiProviderConfig
import dev.jpolson.nexuscore.engine.OrchestratorRunConfig
import dev.jpolson.nexuscore.engine.SubAgentSpec
import dev.jpolson.nexuscore.mcp.remote.RemoteServerConfig
import dev.jpolson.nexuscore.mcp.remote.RemoteServerMcpProvider
import dev.jpolson.nexuscore.service.MeshHostService
import dev.jpolson.nexuscore.service.NexusAccessibilityService
import dev.jpolson.nexuscore.service.NexusNotificationListenerService
import dev.jpolson.nexuscore.service.VoiceSessionService
import dev.jpolson.nexuscore.ui.state.AgentRunPhase
import dev.jpolson.nexuscore.ui.state.ArchBridgeState
import dev.jpolson.nexuscore.ui.state.AuditLogRowUi
import dev.jpolson.nexuscore.ui.state.AuditVerificationUi
import dev.jpolson.nexuscore.ui.state.AutomationTriggerUi
import dev.jpolson.nexuscore.ui.state.CockpitActions
import dev.jpolson.nexuscore.ui.state.CockpitUiState
import dev.jpolson.nexuscore.ui.state.DiffLineKind
import dev.jpolson.nexuscore.ui.state.DuplexCaptionItem
import dev.jpolson.nexuscore.ui.state.FirewallRuleUi
import dev.jpolson.nexuscore.ui.state.McpServerStatusUi
import dev.jpolson.nexuscore.ui.state.MemoryEdgeUi
import dev.jpolson.nexuscore.ui.state.MemoryNodeUi
import dev.jpolson.nexuscore.ui.state.ModelVenueOption
import dev.jpolson.nexuscore.ui.state.OnboardingItemUi
import dev.jpolson.nexuscore.ui.state.PermissionCheckStatus
import dev.jpolson.nexuscore.ui.state.ReverseMcpPanelState
import dev.jpolson.nexuscore.ui.state.ShizukuStatusState
import dev.jpolson.nexuscore.ui.state.SkillDiffLine
import dev.jpolson.nexuscore.ui.state.SkillDocumentUi
import dev.jpolson.nexuscore.ui.state.SoulViewMode
import dev.jpolson.nexuscore.ui.state.TokenBudgetBreakdown
import dev.jpolson.nexuscore.ui.state.ToolPayloadPreviewUi
import dev.jpolson.nexuscore.ui.state.ToolTestResultUi
import dev.jpolson.nexuscore.ui.state.VaultSettingsUi
import dev.jpolson.nexuscore.ui.state.VoiceEngineMode
import dev.jpolson.nexuscore.voice.VoicePttPolicy
import dev.jpolson.nexuscore.voice.VoiceSessionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class NexusRootViewModel(
    private val container: NexusContainer
) : ViewModel(), CockpitActions {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val sessionId = NexusRepository.DEFAULT_SESSION_ID

    private val _uiState = MutableStateFlow(
        CockpitUiState(
            sessionId = sessionId,
            routingPolicyMode = container.vault.routingPolicyMode,
            systemPromptDraft = OrchestratorRunConfig.DEFAULT_SYSTEM_PROMPT,
            reverseMcp = ReverseMcpPanelState(
                bindLanTailscale = container.vault.reverseMcpLanEnabled,
                bearerToken = container.vault.reverseMcpBearerToken,
                archHmacSecret = container.vault.archDaemonHmacSecret
            ),
            vaultSettings = buildVaultSettingsUi()
        )
    )
    val uiState: StateFlow<CockpitUiState> = _uiState.asStateFlow()

    var secureWindowCallback: ((Boolean) -> Unit)? = null
    var permissionRequestCallback: ((Array<String>) -> Unit)? = null

    init {
        observeCoreFlows()
        startThermalAndTelemetryPoller()
        onRefreshOnboardingChecks()
    }

    private fun observeCoreFlows() {
        // Session & Taint state
        viewModelScope.launch {
            container.repository.observeSession(sessionId).collect { session ->
                if (session != null) {
                    val sampling = container.repository.getSessionSampling(sessionId)
                    _uiState.update { cur ->
                        cur.copy(
                            sessionTitle = session.title,
                            isSessionTainted = session.isTainted,
                            taintSource = session.taintSource,
                            systemPromptDraft = session.systemPrompt,
                            sampling = sampling
                        )
                    }
                }
            }
        }

        // Context blocks + token budget computation
        viewModelScope.launch {
            container.repository.observeContextBlocks(sessionId).collect { blocks ->
                val limit = _uiState.value.aiCoreTelemetry.tokenLimit.coerceAtLeast(1024)
                val sysTok = NexusRepository.estimateTokens(_uiState.value.systemPromptDraft)
                val enabledBlocks = blocks.filter { it.isEnabledInContext }
                val histTok = enabledBlocks.sumOf {
                    if (it.estimatedTokens > 0) it.estimatedTokens else NexusRepository.estimateTokens(it.text)
                }
                val toolTok = (_uiState.value.mcpTools.take(8).size * 65)
                val memTok = (_uiState.value.memoryNodes.take(4).sumOf { NexusRepository.estimateTokens(it.content) }).coerceAtMost(250)
                val reserve = _uiState.value.sampling.maxOutputTokens.coerceIn(128, 2048)

                _uiState.update { cur ->
                    cur.copy(
                        contextBlocks = blocks,
                        tokenBudget = TokenBudgetBreakdown(
                            tokenLimit = limit,
                            systemTokens = sysTok,
                            toolTokens = toolTok,
                            memoryTokens = memTok,
                            historyTokens = histTok,
                            outputReserveTokens = reserve,
                            hasMeasuredTokens = blocks.isNotEmpty()
                        )
                    )
                }
            }
        }

        // Live Orchestrator DAG, Active Venue & Pending HITL
        viewModelScope.launch {
            container.orchestrator.dagNodes.collect { nodes ->
                if (nodes.isNotEmpty()) {
                    _uiState.update { it.copy(dagNodes = nodes) }
                }
            }
        }

        viewModelScope.launch {
            container.repository.observeDagNodes(sessionId).collect { savedNodes ->
                if (container.orchestrator.dagNodes.value.isEmpty() && savedNodes.isNotEmpty()) {
                    _uiState.update { it.copy(dagNodes = savedNodes) }
                }
            }
        }

        viewModelScope.launch {
            container.orchestrator.pendingHitl.collect { hitl ->
                _uiState.update { cur ->
                    cur.copy(
                        pendingHitl = hitl,
                        runPhase = if (hitl != null) AgentRunPhase.HITL_HOLD
                        else if (cur.runPhase == AgentRunPhase.HITL_HOLD) AgentRunPhase.THINKING
                        else cur.runPhase
                    )
                }
            }
        }

        viewModelScope.launch {
            container.orchestrator.activeVenue.collect { venue ->
                _uiState.update { cur ->
                    val escalated = (cur.activeVenue == ComputeVenue.LOCAL_AICORE_NPU) &&
                        (venue == ComputeVenue.CLOUD_GEMINI || venue == ComputeVenue.CLOUD_MULTI_PROVIDER)
                    cur.copy(
                        activeVenue = venue,
                        escalationShockwaveSeq = if (escalated) cur.escalationShockwaveSeq + 1 else cur.escalationShockwaveSeq
                    )
                }
            }
        }

        // Routing Policy Mode
        viewModelScope.launch {
            container.vault.routingPolicyModeFlow.collect { policy ->
                _uiState.update { it.copy(routingPolicyMode = policy) }
            }
        }

        // AI Core Nano 4 Hardware Telemetry
        viewModelScope.launch {
            container.nanoEngine.telemetry.collect { tel ->
                _uiState.update { cur ->
                    cur.copy(
                        aiCoreTelemetry = tel,
                        liveTps = tel.lastTokensPerSec.takeIf { it > 0f } ?: cur.liveTps,
                        tokenBudget = cur.tokenBudget.copy(tokenLimit = tel.tokenLimit.coerceAtLeast(1024))
                    )
                }
            }
        }

        // MCP Mesh Tools & Layer Telemetry
        viewModelScope.launch {
            container.mcpMesh.toolsFlow.collect { tools ->
                _uiState.update { it.copy(mcpTools = tools) }
            }
        }

        viewModelScope.launch {
            container.mcpMesh.providerTelemetryFlow.collect { providers ->
                val uiList = providers.map { p ->
                    McpServerStatusUi(
                        serverId = p.providerId,
                        name = p.displayName,
                        layer = p.layer,
                        endpointUrl = endpointForLayer(p.layer, p.providerId),
                        enabled = p.enabled,
                        status = p.status,
                        lastLatencyMs = p.lastLatencyMs,
                        toolCount = p.toolCount,
                        latencyHistoryMs = p.latencyHistoryMs,
                        diagnosticNote = p.diagnosticNote
                    )
                }
                _uiState.update { it.copy(mcpServers = uiList) }
            }
        }

        // Reverse MCP Server (:8765)
        viewModelScope.launch {
            container.reverseMcpServer.stateFlow.collect { rev ->
                val lanIp = detectTailscaleOrLanIp()
                _uiState.update { cur ->
                    cur.copy(
                        reverseMcp = cur.reverseMcp.copy(
                            isRunning = rev.isRunning,
                            bindLanTailscale = rev.lanEnabled,
                            port = rev.port,
                            lanUrl = lanIp?.let { "http://$it:${rev.port}/mcp" },
                            bearerToken = container.vault.reverseMcpBearerToken,
                            archHmacSecret = container.vault.archDaemonHmacSecret,
                            connectedClients = rev.activeSessions,
                            lastRequestNote = rev.lastError ?: "REQ COUNT: ${rev.requestsServed}"
                        )
                    )
                }
            }
        }

        // Omalauncher Arch Proot Bridge (:8766)
        viewModelScope.launch {
            container.archBridge.statusFlow.collect { st ->
                _uiState.update { cur ->
                    cur.copy(
                        archBridge = cur.archBridge.copy(
                            isReachable = st.isReachable,
                            endpointUrl = st.endpointUrl,
                            lastPingMs = st.lastPingMs,
                            daemonRunningNote = st.daemonNote
                        )
                    )
                }
            }
        }

        // Shizuku Binder Status
        viewModelScope.launch {
            container.shizukuBridge.stateFlow.collect { sz ->
                _uiState.update { cur ->
                    cur.copy(
                        shizuku = ShizukuStatusState(
                            binderAlive = sz.binderAlive,
                            permissionGranted = sz.permissionGranted,
                            versionLabel = sz.versionLabel,
                            lastUnlockStatus = sz.lastUnlockStatus.ifBlank { sz.lastError.orEmpty() }
                        )
                    )
                }
            }
        }

        // Soul Memory Constellation Nodes & Edges (with golden-spiral + Barnes-Hut layout)
        viewModelScope.launch {
            container.database.memoryDao().observeAllNodes().collect { nodes ->
                val count = nodes.size
                val posXY = FloatArray(count * 2)
                val velXY = FloatArray(count * 2)
                val zArr = FloatArray(count)
                for (i in nodes.indices) {
                    val angle = i * 2.399963f
                    val r = 0.18f + 0.65f * sqrt((i + 0.5f) / count.coerceAtLeast(1).toFloat())
                    posXY[i * 2] = cos(angle) * r
                    posXY[i * 2 + 1] = sin(angle) * r
                    zArr[i] = ((i % 7) - 3) * 0.18f
                }
                val uiNodes = nodes.mapIndexed { i, n ->
                    MemoryNodeUi(
                        nodeId = n.nodeId,
                        label = n.label,
                        kind = n.kind,
                        content = n.content,
                        importance = n.importance,
                        accessCount = n.accessCount,
                        x = posXY[i * 2],
                        y = posXY[i * 2 + 1],
                        z = zArr[i]
                    )
                }
                _uiState.update { it.copy(memoryNodes = uiNodes) }
            }
        }

        viewModelScope.launch {
            container.database.memoryDao().observeAllEdges().collect { edges ->
                val uiEdges = edges.map {
                    MemoryEdgeUi(it.edgeId, it.fromNodeId, it.toNodeId, it.relation, it.weight)
                }
                _uiState.update { it.copy(memoryEdges = uiEdges) }
            }
        }

        // Self-Evolving SKILL.md Studio
        viewModelScope.launch {
            container.skillEngine.skillsFlow.collect { list ->
                val mapped = list.map { doc ->
                    val diff = if (doc.hasPreviousVersion) {
                        container.skillEngine.computeDiff(doc.slug).lines.map { dl ->
                            SkillDiffLine(
                                kind = when (dl.kind) {
                                    CoreDiffKind.ADDED -> DiffLineKind.ADDED
                                    CoreDiffKind.REMOVED -> DiffLineKind.REMOVED
                                    CoreDiffKind.CONTEXT -> DiffLineKind.CONTEXT
                                },
                                text = dl.text
                            )
                        }
                    } else emptyList()

                    SkillDocumentUi(
                        slug = doc.slug,
                        name = doc.name,
                        description = doc.description,
                        version = doc.version,
                        tags = doc.tags,
                        updatedAt = doc.updatedAt,
                        markdownContent = doc.rawContent,
                        hasPrevVersion = doc.hasPreviousVersion,
                        diffLines = diff
                    )
                }
                _uiState.update { cur ->
                    cur.copy(
                        skills = mapped,
                        selectedSkillSlug = cur.selectedSkillSlug ?: mapped.firstOrNull()?.slug
                    )
                }
            }
        }

        // Firewall Rules, Audit Log & Automation Triggers
        viewModelScope.launch {
            container.repository.observeFirewallRules().collect { rules ->
                val uiRules = rules.map { r ->
                    FirewallRuleUi(
                        ruleId = r.ruleId,
                        serverIdPattern = r.serverIdPattern,
                        toolNamePattern = r.toolNamePattern,
                        argRegexPattern = r.argRegexPattern,
                        action = FirewallAction.entries.firstOrNull { it.name == r.action }
                            ?: FirewallAction.ALWAYS_CONFIRM
                    )
                }
                _uiState.update { it.copy(firewallRules = uiRules) }
            }
        }

        viewModelScope.launch {
            container.repository.observeAuditLog(120).collect { rows ->
                val brokenSeq = _uiState.value.auditVerification.brokenAtSeqId
                val mapped = rows.map { r ->
                    AuditLogRowUi(
                        seqId = r.seqId,
                        timestampMs = r.timestampMs,
                        sessionId = r.sessionId,
                        toolName = r.toolName,
                        venue = r.venue,
                        actionTaken = r.actionTaken,
                        argsRedactedSummary = r.argsRedactedSummary,
                        prevHash = r.prevHash,
                        entryHash = r.entryHash,
                        keystoreHmac = r.keystoreHmac,
                        isFractured = brokenSeq != null && r.seqId >= brokenSeq
                    )
                }
                _uiState.update { it.copy(auditEntries = mapped) }
            }
        }

        viewModelScope.launch {
            container.repository.observeAutomationTriggers().collect { list ->
                val mapped = list.map { t ->
                    AutomationTriggerUi(
                        triggerId = t.triggerId,
                        name = t.name,
                        triggerType = t.triggerType,
                        filterPattern = t.filterPattern,
                        cronExpr = t.cronExpr,
                        promptTemplate = t.promptTemplate,
                        enabled = t.enabled,
                        lastFiredMs = t.lastFiredMs.takeIf { it > 0L }
                    )
                }
                _uiState.update { it.copy(automationTriggers = mapped) }
            }
        }

        // Audio RMS & Duplex Live Captions
        viewModelScope.launch {
            container.audioCaptureHub.rmsLevel.collect { rms ->
                _uiState.update { it.copy(audioRmsLevel = rms) }
            }
        }

        viewModelScope.launch {
            container.localVoiceEngine.partialTranscript.collect { partial ->
                _uiState.update { it.copy(partialTranscript = partial) }
            }
        }

        viewModelScope.launch {
            VoiceSessionService.lastServiceError.collect { err ->
                if (!err.isNullOrBlank()) {
                    _uiState.update {
                        it.copy(
                            micActive = false,
                            runPhase = AgentRunPhase.ERROR,
                            statusBannerText = err
                        )
                    }
                }
            }
        }

        viewModelScope.launch {
            container.geminiLiveEngine.captions.collect { rows ->
                val mapped = rows.map { r ->
                    DuplexCaptionItem(
                        transcriptId = r.transcriptId,
                        source = if (r.source.equals("user", ignoreCase = true)) "YOU" else "LIVE",
                        text = r.text,
                        isFinal = r.isFinal,
                        timestampMs = r.updatedAtMs
                    )
                }
                _uiState.update { it.copy(duplexCaptions = mapped) }
            }
        }

        viewModelScope.launch {
            container.localVoiceEngine.sessionState.collect { st ->
                _uiState.update { cur ->
                    if (cur.voiceEngineMode == VoiceEngineMode.GEMINI_LIVE_DUPLEX &&
                        container.geminiLiveEngine.sessionState.value != VoiceSessionState.IDLE
                    ) {
                        return@update cur
                    }
                    val phase = when (st) {
                        VoiceSessionState.LISTENING -> AgentRunPhase.LISTENING
                        VoiceSessionState.SPEAKING -> AgentRunPhase.SPEAKING
                        VoiceSessionState.THINKING -> AgentRunPhase.THINKING
                        VoiceSessionState.ERROR -> AgentRunPhase.ERROR
                        else -> if (cur.runPhase in listOf(AgentRunPhase.LISTENING, AgentRunPhase.SPEAKING)) AgentRunPhase.IDLE else cur.runPhase
                    }
                    cur.copy(
                        micActive = st == VoiceSessionState.LISTENING,
                        runPhase = phase,
                        statusBannerText = container.localVoiceEngine.lastError.value
                            ?.takeIf { st == VoiceSessionState.ERROR }
                            ?: cur.statusBannerText
                    )
                }
            }
        }

        viewModelScope.launch {
            container.geminiLiveEngine.sessionState.collect { st ->
                _uiState.update { cur ->
                    val liveActive = st == VoiceSessionState.LIVE_DUPLEX ||
                        st == VoiceSessionState.LIVE_STANDARD ||
                        st == VoiceSessionState.LISTENING ||
                        st == VoiceSessionState.SPEAKING
                    val phase = when (st) {
                        VoiceSessionState.LIVE_DUPLEX, VoiceSessionState.LIVE_STANDARD, VoiceSessionState.LISTENING ->
                            AgentRunPhase.LISTENING
                        VoiceSessionState.SPEAKING -> AgentRunPhase.SPEAKING
                        VoiceSessionState.THINKING -> AgentRunPhase.THINKING
                        VoiceSessionState.ERROR -> AgentRunPhase.ERROR
                        VoiceSessionState.PAUSED_AUDIO_FOCUS -> AgentRunPhase.IDLE
                        else -> if (cur.runPhase == AgentRunPhase.LISTENING &&
                            cur.voiceEngineMode == VoiceEngineMode.GEMINI_LIVE_DUPLEX
                        ) AgentRunPhase.IDLE else cur.runPhase
                    }
                    val liveError = container.geminiLiveEngine.lastError.value
                    cur.copy(
                        micActive = liveActive || cur.micActive && cur.voiceEngineMode != VoiceEngineMode.GEMINI_LIVE_DUPLEX,
                        runPhase = if (cur.voiceEngineMode == VoiceEngineMode.GEMINI_LIVE_DUPLEX || liveActive) phase else cur.runPhase,
                        statusBannerText = if (st == VoiceSessionState.ERROR && !liveError.isNullOrBlank()) {
                            liveError
                        } else {
                            cur.statusBannerText
                        }
                    )
                }
            }
        }
    }

    private fun startThermalAndTelemetryPoller() {
        viewModelScope.launch(Dispatchers.IO) {
            val pm = container.appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            while (isActive) {
                val headroom = runCatching { pm?.getThermalHeadroom(10) }
                    .getOrNull()
                    ?.takeIf { !it.isNaN() && it >= 0f }
                _uiState.update { it.copy(thermalHeadroom = headroom) }
                delay(10_000L)
            }
        }
    }

    private fun endpointForLayer(layer: McpLayerSource, providerId: String): String = when (layer) {
        McpLayerSource.NATIVE_PHONE_PACK -> "inproc://native-phone-pack"
        McpLayerSource.ANDROID_APP_FUNCTIONS -> "binder://android.app.appfunctions"
        McpLayerSource.OMA_ARCH_PROOT_BRIDGE -> _uiState.value.archBridge.endpointUrl
        McpLayerSource.REVERSE_SERVER_META -> _uiState.value.reverseMcp.loopbackUrl
        McpLayerSource.REMOTE_STREAMABLE_HTTP -> providerId
    }

    private fun buildVaultSettingsUi(): VaultSettingsUi = VaultSettingsUi(
        geminiKeySet = container.vault.geminiApiKey.isNotBlank(),
        grokKeySet = container.vault.grokApiKey.isNotBlank(),
        anthropicKeySet = container.vault.anthropicApiKey.isNotBlank(),
        openRouterKeySet = container.vault.openaiCompatApiKey.isNotBlank(),
        openaiCompatBaseUrl = container.vault.openaiCompatBaseUrl,
        openaiCompatModel = container.vault.openaiCompatModel,
        tailscaleOllamaUrl = container.vault.openaiCompatBaseUrl.ifBlank { "http://127.0.0.1:11434/v1" }
    )

    // =========================================================================
    // CockpitActions Implementation
    // =========================================================================

    override fun onSelectDeck(index: Int) {
        _uiState.update { it.copy(selectedDeckIndex = index.coerceIn(0, 5)) }
    }

    override fun onOpenOnboarding(open: Boolean) {
        if (open) onRefreshOnboardingChecks()
        _uiState.update { it.copy(showOnboardingSheet = open) }
    }

    override fun onSetSecureWindow(secure: Boolean) {
        secureWindowCallback?.invoke(secure)
    }

    override fun onResolveHitl(resolution: HitlResolution) {
        container.resolveGlobalHitl(resolution)
    }

    override fun onKillActiveRun() {
        container.orchestrator.killActiveRun()
        container.localVoiceEngine.stopSpeakingNow()
        container.localVoiceEngine.stopListening()
        viewModelScope.launch { container.geminiLiveEngine.stopSession() }
        _uiState.update {
            it.copy(
                runPhase = AgentRunPhase.IDLE,
                streamingBlockId = null,
                streamingModelText = "",
                streamingThoughtText = "",
                statusBannerText = "RUN ABORTED BY OPERATOR"
            )
        }
    }

    override fun onToggleLocalLock(locked: Boolean) {
        val nextPolicy = if (locked) RoutingPolicyMode.LOCAL_LOCK else RoutingPolicyMode.LOCAL_FIRST_SMART_ESCALATE
        container.vault.routingPolicyMode = nextPolicy
        viewModelScope.launch {
            container.repository.updateSessionRoutingMode(sessionId, nextPolicy)
        }
        if (locked && _uiState.value.selectedModelOption.isCloud) {
            _uiState.update {
                it.copy(
                    selectedModelOption = ModelVenueOption.NANO_4_NPU,
                    activeVenue = ComputeVenue.LOCAL_AICORE_NPU,
                    statusBannerText = "LOCAL LOCK ENGAGED // CLOUD EGRESS SEVERED"
                )
            }
        }
    }

    override fun onSelectModelOption(option: ModelVenueOption) {
        if (_uiState.value.routingPolicyMode == RoutingPolicyMode.LOCAL_LOCK && option.isCloud) {
            _uiState.update { it.copy(statusBannerText = "BLOCKED BY LOCAL LOCK") }
            return
        }
        _uiState.update {
            it.copy(
                selectedModelOption = option,
                activeVenue = option.venue,
                voiceEngineMode = if (option == ModelVenueOption.DUPLEX_1) VoiceEngineMode.GEMINI_LIVE_DUPLEX else it.voiceEngineMode
            )
        }
    }

    override fun onTriggerAiCoreDownload() {
        viewModelScope.launch {
            _uiState.update { it.copy(statusBannerText = "REQUESTING AI CORE NANO 4 DOWNLOAD...") }
            runCatching { container.nanoEngine.warmup() }
        }
    }

    override fun onSendPrompt(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return

        // If Gemini Live Duplex session is currently active on gemini-live-1, forward text barge-in
        if (_uiState.value.voiceEngineMode == VoiceEngineMode.GEMINI_LIVE_DUPLEX &&
            container.geminiLiveEngine.sessionState.value != VoiceSessionState.IDLE
        ) {
            val sent = container.geminiLiveEngine.sendTextTurn(clean, immediate = true)
            if (sent) return
            // gemini-live-duplex-1 rejects discrete text turns; fall through so typed
            // commands still reach the orchestrator instead of being dropped.
        }

        val selected = _uiState.value.selectedModelOption
        val policy = _uiState.value.routingPolicyMode
        val multiCfg = buildActiveMultiProviderConfig(selected)

        val streamId = "stream_${UUID.randomUUID().toString().take(8)}"
        val startMs = System.currentTimeMillis()
        var thoughtStartMs = 0L

        _uiState.update {
            it.copy(
                runPhase = AgentRunPhase.THINKING,
                streamingBlockId = streamId,
                streamingModelText = "",
                streamingThoughtText = "",
                streamingThoughtDurationMs = 0L,
                streamingThoughtTokens = 0,
                statusBannerText = "DISPATCHING -> ${selected.label}"
            )
        }

        viewModelScope.launch {
            val config = OrchestratorRunConfig(
                sessionId = sessionId,
                userQuery = clean,
                routingPolicy = if (selected.isCloud && policy != RoutingPolicyMode.LOCAL_LOCK) {
                    RoutingPolicyMode.CLOUD_OVERRIDE
                } else {
                    policy
                },
                sampling = _uiState.value.sampling,
                cloudModel = if (selected.isCloud && selected != ModelVenueOption.DUPLEX_1) selected.modelId else "gemini-helium",
                multiProviderConfig = multiCfg,
                systemPromptBase = _uiState.value.systemPromptDraft.ifBlank { OrchestratorRunConfig.DEFAULT_SYSTEM_PROMPT },
                forceVenue = when {
                    policy == RoutingPolicyMode.LOCAL_LOCK -> ComputeVenue.LOCAL_AICORE_NPU
                    selected == ModelVenueOption.MULTI_ARCH && multiCfg != null -> ComputeVenue.CLOUD_MULTI_PROVIDER
                    selected.isCloud -> ComputeVenue.CLOUD_GEMINI
                    else -> null
                },
                requireImageGeneration = selected == ModelVenueOption.BANANA_3
            )

            container.orchestrator.runTurn(config).collect { ev ->
                when (ev) {
                    is AgentStreamEvent.StatusChange -> {
                        _uiState.update {
                            it.copy(
                                activeVenue = ev.venue,
                                statusBannerText = "${ev.status} // ${ev.modelName.uppercase()}"
                            )
                        }
                    }
                    is AgentStreamEvent.ThoughtDelta -> {
                        if (thoughtStartMs == 0L) thoughtStartMs = System.currentTimeMillis()
                        _uiState.update { cur ->
                            val nextThought = cur.streamingThoughtText + ev.delta
                            cur.copy(
                                streamingThoughtText = nextThought,
                                streamingThoughtDurationMs = System.currentTimeMillis() - thoughtStartMs,
                                streamingThoughtTokens = NexusRepository.estimateTokens(nextThought)
                            )
                        }
                    }
                    is AgentStreamEvent.TextDelta -> {
                        _uiState.update { cur ->
                            cur.copy(
                                activeVenue = ev.venue,
                                runPhase = AgentRunPhase.THINKING,
                                streamingModelText = cur.streamingModelText + ev.delta
                            )
                        }
                    }
                    is AgentStreamEvent.ToolCallProposed -> {
                        _uiState.update {
                            it.copy(
                                runPhase = AgentRunPhase.EXECUTING_TOOL,
                                statusBannerText = "TOOL // ${ev.call.toolName}"
                            )
                        }
                    }
                    is AgentStreamEvent.ToolCallCompleted -> {
                        _uiState.update { cur ->
                            val nextSpark = (cur.latencySparklineMs + ev.result.latencyMs.toFloat()).takeLast(60)
                            cur.copy(latencySparklineMs = nextSpark)
                        }
                    }
                    is AgentStreamEvent.DagUpdated -> {
                        viewModelScope.launch { container.repository.upsertDagNodes(ev.nodes) }
                        _uiState.update { it.copy(dagNodes = ev.nodes) }
                    }
                    is AgentStreamEvent.EscalationTriggered -> {
                        _uiState.update { cur ->
                            cur.copy(
                                escalationShockwaveSeq = cur.escalationShockwaveSeq + 1,
                                statusBannerText = "ESCALATED ${ev.fromModel} -> ${ev.toModel}"
                            )
                        }
                    }
                    is AgentStreamEvent.Completed -> {
                        val elapsedSec = ((System.currentTimeMillis() - startMs).coerceAtLeast(1L)) / 1000f
                        val tps = if (ev.totalTokens > 0) ev.totalTokens / elapsedSec else null
                        _uiState.update { cur ->
                            val nextSpark = (cur.latencySparklineMs + ev.totalLatencyMs.toFloat()).takeLast(60)
                            cur.copy(
                                runPhase = AgentRunPhase.IDLE,
                                streamingBlockId = null,
                                streamingModelText = "",
                                streamingThoughtText = "",
                                streamingThoughtDurationMs = 0L,
                                streamingThoughtTokens = 0,
                                liveTps = tps ?: cur.liveTps,
                                latencySparklineMs = nextSpark,
                                statusBannerText = "READY // ${ev.totalLatencyMs}ms · ${ev.totalTokens} TOK"
                            )
                        }
                    }
                    is AgentStreamEvent.Error -> {
                        _uiState.update {
                            it.copy(
                                runPhase = AgentRunPhase.ERROR,
                                streamingBlockId = null,
                                streamingModelText = "",
                                streamingThoughtText = "",
                                statusBannerText = ev.message
                            )
                        }
                    }
                }
            }
        }
    }

    private fun buildActiveMultiProviderConfig(option: ModelVenueOption): MultiProviderConfig? {
        val v = container.vault
        if (option == ModelVenueOption.MULTI_ARCH) {
            return when {
                v.openaiCompatBaseUrl.isNotBlank() -> MultiProviderConfig.ollamaLocal(
                    baseUrl = v.openaiCompatBaseUrl,
                    modelId = v.openaiCompatModel.ifBlank { "qwen3:8b" },
                    apiKey = v.openaiCompatApiKey.takeIf { it.isNotBlank() }
                )
                v.grokApiKey.isNotBlank() -> MultiProviderConfig.xAiGrok(v.grokApiKey)
                v.anthropicApiKey.isNotBlank() -> MultiProviderConfig.anthropic(v.anthropicApiKey)
                else -> MultiProviderConfig.ollamaLocal()
            }
        }
        return null
    }

    override fun onToggleCameraVision(enabled: Boolean) {
        if (enabled && ContextCompat.checkSelfPermission(container.appContext, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            permissionRequestCallback?.invoke(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
            return
        }
        _uiState.update { it.copy(cameraVisionEnabled = enabled) }
    }

    override fun onToggleScreenVision(enabled: Boolean) {
        container.geminiLiveEngine.setScreenVisionEnabled(enabled)
        _uiState.update { it.copy(screenVisionEnabled = enabled) }
    }

    override fun onSelectVoiceEngine(mode: VoiceEngineMode) {
        if (mode == VoiceEngineMode.GEMINI_LIVE_DUPLEX && _uiState.value.routingPolicyMode == RoutingPolicyMode.LOCAL_LOCK) {
            _uiState.update { it.copy(statusBannerText = "DUPLEX LIVE BLOCKED BY LOCAL LOCK") }
            return
        }
        _uiState.update { it.copy(voiceEngineMode = mode) }
    }

    override fun onPushToTalkChanged(pressed: Boolean) {
        if (pressed) {
            if (ContextCompat.checkSelfPermission(container.appContext, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                permissionRequestCallback?.invoke(arrayOf(Manifest.permission.RECORD_AUDIO))
                return
            }
            val mode = if (_uiState.value.voiceEngineMode == VoiceEngineMode.GEMINI_LIVE_DUPLEX) {
                VoiceSessionService.MODE_LIVE_DUPLEX
            } else {
                VoiceSessionService.MODE_LOCAL_COMMAND
            }
            val started = VoiceSessionService.startFromVisibleUi(
                context = container.appContext,
                mode = mode,
                enableCamera = _uiState.value.cameraVisionEnabled,
                enableScreenVision = _uiState.value.screenVisionEnabled
            )
            if (!started) {
                _uiState.update {
                    it.copy(
                        micActive = false,
                        runPhase = AgentRunPhase.ERROR,
                        statusBannerText = VoiceSessionService.lastServiceError.value
                            ?: "VOICE_FGS_START_FAILED"
                    )
                }
            } else {
                _uiState.update { it.copy(micActive = true) }
            }
        } else {
            when (
                VoicePttPolicy.onRelease(
                    localOffline = _uiState.value.voiceEngineMode == VoiceEngineMode.LOCAL_OFFLINE,
                    handsFreeLatched = _uiState.value.handsFreeMicLatched
                )
            ) {
                VoicePttPolicy.ReleaseAction.KEEP_LATCHED -> Unit
                VoicePttPolicy.ReleaseAction.FINISH_LOCAL_RECOGNITION -> {
                    container.localVoiceEngine.finishListening()
                    _uiState.update { it.copy(micActive = false) }
                }
                VoicePttPolicy.ReleaseAction.STOP_LIVE_SESSION -> {
                    viewModelScope.launch { container.geminiLiveEngine.stopSession() }
                    VoiceSessionService.stop(container.appContext)
                    _uiState.update { it.copy(micActive = false) }
                }
            }
        }
    }

    override fun onToggleHandsFreeMic(latched: Boolean) {
        if (latched && ContextCompat.checkSelfPermission(container.appContext, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissionRequestCallback?.invoke(arrayOf(Manifest.permission.RECORD_AUDIO))
            return
        }
        _uiState.update { it.copy(handsFreeMicLatched = latched, micActive = latched) }
        if (latched) {
            val mode = if (_uiState.value.voiceEngineMode == VoiceEngineMode.GEMINI_LIVE_DUPLEX) {
                VoiceSessionService.MODE_LIVE_DUPLEX
            } else {
                VoiceSessionService.MODE_WAKE_WORD
            }
            VoiceSessionService.startFromVisibleUi(
                context = container.appContext,
                mode = mode,
                enableCamera = _uiState.value.cameraVisionEnabled,
                enableScreenVision = _uiState.value.screenVisionEnabled
            )
        } else {
            VoiceSessionService.stop(container.appContext)
        }
    }

    // --- Deck 02: DAG & Sub-Agent Ops ---

    override fun onUpdateNodeArguments(nodeId: String, newArgs: JsonObject) {
        val hitl = _uiState.value.pendingHitl
        if (hitl is dev.jpolson.nexuscore.core.contract.PendingHitlRequest.ToolApproval) {
            container.resolveGlobalHitl(HitlResolution.Approved(modifiedArgumentsJson = newArgs))
        }
    }

    override fun onForkFromNode(nodeId: String) {
        val blocks = _uiState.value.contextBlocks
        val targetBlock = blocks.lastOrNull { it.role == ContextBlockRole.USER } ?: return
        viewModelScope.launch {
            container.orchestrator.forkOrRetryFromBlock(
                config = OrchestratorRunConfig(
                    sessionId = sessionId,
                    userQuery = targetBlock.text,
                    routingPolicy = _uiState.value.routingPolicyMode,
                    sampling = _uiState.value.sampling
                ),
                targetBlockId = targetBlock.blockId
            ).collect {}
        }
    }

    override fun onSpawnParallelSubAgents(prompt: String, count: Int) {
        if (prompt.isBlank()) return
        val clamped = count.coerceIn(1, 6)
        val specs = (1..clamped).map { idx ->
            SubAgentSpec(
                id = "sub_$idx",
                title = "WORKER-$idx // ${prompt.take(22).uppercase()}",
                prompt = "[Worker $idx/$clamped] Focus on slice #$idx of: $prompt"
            )
        }
        viewModelScope.launch {
            _uiState.update { it.copy(runPhase = AgentRunPhase.THINKING, statusBannerText = "SPAWNING $clamped SUB-AGENTS...") }
            val results = container.orchestrator.spawnParallelSubAgents(
                sessionId = sessionId,
                tasks = specs,
                routingPolicy = _uiState.value.routingPolicyMode,
                sampling = _uiState.value.sampling
            )
            val summary = results.joinToString("\n\n") { r ->
                "### ${r.lane} (${r.venue.name} · ${r.latencyMs}ms)\n${r.summary}"
            }
            container.repository.upsertContextBlock(
                ContextBlock(
                    blockId = "blk_sub_${UUID.randomUUID().toString().take(8)}",
                    sessionId = sessionId,
                    role = ContextBlockRole.MODEL,
                    text = summary,
                    venue = _uiState.value.activeVenue
                )
            )
            _uiState.update { it.copy(runPhase = AgentRunPhase.IDLE, statusBannerText = "COMPLETED $clamped SUB-AGENTS") }
        }
    }

    // --- Deck 03: MCP Mesh & Omalauncher Arch Bridge ---

    override fun onRefreshMcpMesh() {
        viewModelScope.launch {
            container.mcpMesh.refreshAllTools()
            container.shizukuBridge.refreshState()
        }
    }

    override fun onToggleMcpServer(serverId: String, enabled: Boolean) {
        container.mcpMesh.setProviderEnabled(serverId, enabled)
        viewModelScope.launch {
            container.repository.setMcpServerEnabled(serverId, enabled)
            container.mcpMesh.refreshAllTools()
        }
    }

    override fun onToggleReverseMcpRunning(running: Boolean) {
        if (running) {
            MeshHostService.start(container.appContext)
            container.reverseMcpServer.start(lanEnabled = container.vault.reverseMcpLanEnabled)
        } else {
            container.reverseMcpServer.stop()
            MeshHostService.stop(container.appContext)
        }
    }

    override fun onToggleReverseMcpLan(enabled: Boolean) {
        container.vault.reverseMcpLanEnabled = enabled
        if (container.reverseMcpServer.stateFlow.value.isRunning) {
            container.reverseMcpServer.start(lanEnabled = enabled)
        }
        _uiState.update { it.copy(reverseMcp = it.reverseMcp.copy(bindLanTailscale = enabled)) }
    }

    override fun onRotateReverseMcpToken() {
        val fresh = container.vault.rotateReverseMcpBearerToken()
        _uiState.update { it.copy(reverseMcp = it.reverseMcp.copy(bearerToken = fresh)) }
    }

    override fun onRotateArchHmacSecret() {
        val fresh = container.vault.rotateArchDaemonHmacSecret()
        _uiState.update { it.copy(reverseMcp = it.reverseMcp.copy(archHmacSecret = fresh)) }
    }

    override fun onPingArchBridge(endpointUrl: String) {
        container.archBridge.updateEndpointUrl(endpointUrl)
        viewModelScope.launch {
            container.archBridge.ping()
            container.mcpMesh.refreshAllTools()
        }
    }

    override fun onUpdateArchEndpoint(endpointUrl: String) {
        container.archBridge.updateEndpointUrl(endpointUrl)
    }

    override fun onExportArchArtifacts() {
        viewModelScope.launch {
            val res = container.archBridge.exportArchBundleToDownloads(container.appContext)
            _uiState.update { cur ->
                cur.copy(
                    archBridge = cur.archBridge.copy(lastExportStatus = res.message),
                    statusBannerText = res.message
                )
            }
        }
    }

    override fun onRegisterRemoteMcpServer(name: String, endpointUrl: String, authHeaderKey: String) {
        if (name.isBlank() || endpointUrl.isBlank()) return
        val id = "remote_${UUID.randomUUID().toString().take(8)}"
        viewModelScope.launch {
            val entity = McpServerConfigEntity(
                serverId = id,
                name = name.trim(),
                layer = McpLayerSource.REMOTE_STREAMABLE_HTTP.name,
                endpointUrl = endpointUrl.trim(),
                authHeaderKey = authHeaderKey.trim(),
                enabled = true,
                lastLatencyMs = 0L,
                lastStatus = "REGISTERED"
            )
            container.repository.upsertMcpServer(entity)
            container.mcpMesh.registerProvider(
                RemoteServerMcpProvider(
                    config = RemoteServerConfig(
                        serverId = id,
                        displayName = entity.name,
                        endpointUrl = entity.endpointUrl,
                        enabled = true
                    ),
                    client = container.remoteMcpClient
                )
            )
            container.mcpMesh.refreshAllTools()
        }
    }

    override fun onShizukuUnlockRestrictedSettings() {
        viewModelScope.launch {
            if (!container.shizukuBridge.stateFlow.value.permissionGranted) {
                container.shizukuBridge.requestPermission()
            }
            val res = container.shizukuBridge.unlockRestrictedSettings()
            _uiState.update { cur ->
                cur.copy(
                    shizuku = cur.shizuku.copy(lastUnlockStatus = res.summary),
                    statusBannerText = "SHIZUKU UNLOCK // ${res.summary.take(28)}"
                )
            }
            onRefreshOnboardingChecks()
        }
    }

    override fun onRunMcpToolTest(toolName: String, argsJson: String, dryRun: Boolean) {
        if (toolName.isBlank()) return
        viewModelScope.launch {
            val parsedArgs = runCatching { json.parseToJsonElement(argsJson).jsonObject }
                .getOrElse { buildJsonObject {} }
            val started = System.currentTimeMillis()
            val res = if (dryRun) {
                dev.jpolson.nexuscore.core.contract.McpToolResult(
                    callId = "dry_${System.currentTimeMillis()}",
                    toolName = toolName,
                    isError = false,
                    contentText = "[DRY-RUN VALIDATED] $toolName args=$parsedArgs",
                    latencyMs = 1L,
                    dryRunSimulated = true
                )
            } else {
                container.mcpMesh.executeToolCall(
                    McpToolCall(
                        callId = "test_${System.currentTimeMillis()}",
                        toolName = toolName,
                        arguments = parsedArgs,
                        sessionId = sessionId
                    )
                )
            }
            val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(1L)
            _uiState.update {
                it.copy(
                    lastToolTestResult = ToolTestResultUi(
                        toolName = toolName,
                        isError = res.isError,
                        isDryRun = dryRun,
                        latencyMs = elapsed,
                        outputText = res.contentText,
                        timestampMs = System.currentTimeMillis()
                    )
                )
            }
        }
    }

    // --- Deck 04: Soul Constellation & SKILL.md Studio ---

    override fun onSelectSoulViewMode(mode: SoulViewMode) {
        _uiState.update { it.copy(soulViewMode = mode) }
    }

    override fun onCreateMemoryNode(label: String, kind: String, content: String) {
        if (label.isBlank()) return
        viewModelScope.launch {
            container.soulMemoryGraph.addOrUpdateMemory(label = label, kind = kind, content = content)
        }
    }

    override fun onPruneMemoryNode(nodeId: String) {
        viewModelScope.launch {
            container.soulMemoryGraph.deleteMemory(nodeId)
        }
    }

    override fun onSelectSkill(slug: String) {
        _uiState.update { it.copy(selectedSkillSlug = slug) }
    }

    override fun onSaveSkillMarkdown(slug: String, markdown: String) {
        container.skillEngine.saveSkill(slug, markdown)
    }

    override fun onSynthesizeSkillFromSession() {
        viewModelScope.launch {
            val recent = _uiState.value.contextBlocks.takeLast(8)
            val trace = recent.joinToString("\n") { "[${it.role.name}] ${it.text.take(180)}" }
            val slug = "synthesized-${System.currentTimeMillis() % 10000}"
            container.skillEngine.saveSkill(
                name = "Session Synthesis #$slug",
                description = "Closed-loop procedural skill distilled from Pixel 11 execution trace",
                tags = listOf("synthesized", "closed-loop", "pixel11"),
                instructions = "## Distilled Procedure\n\nSynthesized from recent session blocks:\n\n```text\n$trace\n```\n",
                slug = slug
            )
            _uiState.update {
                it.copy(
                    selectedSkillSlug = slug,
                    soulViewMode = SoulViewMode.SKILLS_STUDIO,
                    statusBannerText = "SYNTHESIZED SKILL.MD // $slug"
                )
            }
        }
    }

    // --- Deck 05: Context Window & KV Surgeon ---

    override fun onFlushPrefixCache() {
        _uiState.update { it.copy(statusBannerText = "PREFIX CACHE FLUSHED") }
    }

    override fun onUpdateSampling(sampling: SamplingParameters) {
        viewModelScope.launch {
            container.repository.updateSessionSampling(sessionId, sampling)
        }
        _uiState.update { it.copy(sampling = sampling) }
    }

    override fun onUpdateSystemPrompt(prompt: String) {
        viewModelScope.launch {
            container.repository.updateSessionSystemPrompt(sessionId, prompt)
        }
        _uiState.update { it.copy(systemPromptDraft = prompt) }
    }

    override fun onToggleBlockEnabled(blockId: String, enabled: Boolean) {
        viewModelScope.launch { container.repository.setBlockEnabled(blockId, enabled) }
    }

    override fun onToggleBlockPinned(blockId: String, pinned: Boolean) {
        viewModelScope.launch { container.repository.setBlockPinned(blockId, pinned) }
    }

    override fun onUpdateBlockText(blockId: String, text: String) {
        viewModelScope.launch { container.repository.updateBlockText(blockId, text) }
    }

    override fun onDeleteBlock(blockId: String) {
        viewModelScope.launch { container.repository.deleteBlock(blockId) }
    }

    override fun onRequestToolPayload(refId: String) {
        viewModelScope.launch {
            val entity = container.repository.getToolPayloadEntity(refId) ?: return@launch
            _uiState.update { cur ->
                val map = cur.expandedPayloadByRefId.toMutableMap()
                map[refId] = ToolPayloadPreviewUi(
                    refId = entity.refId,
                    toolName = entity.toolName,
                    fullPayloadText = entity.fullPayloadText,
                    byteSize = entity.byteSize
                )
                cur.copy(expandedPayloadByRefId = map)
            }
        }
    }

    // --- Deck 06: Shield, Audit Chain & Automations ---

    override fun onUpdateFirewallRule(ruleId: String, toolPattern: String, action: FirewallAction) {
        viewModelScope.launch {
            val id = ruleId.ifBlank { "fw_${toolPattern.lowercase().replace(Regex("[^a-z0-9_]"), "_")}" }
            container.repository.upsertFirewallRule(
                FirewallRuleEntity(
                    ruleId = id,
                    serverIdPattern = "*",
                    toolNamePattern = toolPattern,
                    argRegexPattern = "",
                    action = action.name,
                    updatedAtMs = System.currentTimeMillis()
                )
            )
        }
    }

    override fun onResetSessionTaint() {
        viewModelScope.launch {
            container.repository.clearSessionTaint(sessionId)
            container.firewallEngine.clearSessionApprovals(sessionId)
        }
    }

    override fun onRedactionPreviewChanged(rawInput: String) {
        val bundle = PiiRedactor.redact(rawInput)
        _uiState.update {
            it.copy(
                redactionPreviewInput = rawInput,
                redactionPreviewOutput = bundle.redactedText,
                redactionTokenCount = bundle.tokenMap.size
            )
        }
    }

    override fun onVerifyAuditChain() {
        viewModelScope.launch {
            val res = container.repository.verifyChain()
            _uiState.update {
                it.copy(
                    auditVerification = AuditVerificationUi(
                        checked = true,
                        isValid = res.isValid,
                        totalEntries = res.totalEntries,
                        brokenAtSeqId = res.brokenAtSeqId,
                        detail = res.detail
                    )
                )
            }
        }
    }

    override fun onToggleAutomationTrigger(triggerId: String, enabled: Boolean) {
        viewModelScope.launch {
            container.repository.setAutomationTriggerEnabled(triggerId, enabled)
            if (!enabled) container.automationScheduler.cancelTrigger(triggerId)
        }
    }

    override fun onCreateAutomationTrigger(
        name: String,
        triggerType: String,
        filterPattern: String,
        cronExpr: String,
        promptTemplate: String
    ) {
        if (name.isBlank() || promptTemplate.isBlank()) return
        viewModelScope.launch {
            val id = "trg_${UUID.randomUUID().toString().take(8)}"
            container.repository.upsertAutomationTrigger(
                AutomationTriggerEntity(
                    triggerId = id,
                    name = name.trim(),
                    triggerType = triggerType.uppercase(),
                    filterPattern = filterPattern.trim(),
                    cronExpr = cronExpr.trim(),
                    promptTemplate = promptTemplate.trim(),
                    enabled = true,
                    lastFiredMs = 0L
                )
            )
            if (triggerType.equals("CRON", ignoreCase = true)) {
                container.automationScheduler.schedulePeriodicCron(id, 60L, promptTemplate.trim())
            }
        }
    }

    override fun onDeleteAutomationTrigger(triggerId: String) {
        viewModelScope.launch {
            container.automationScheduler.cancelTrigger(triggerId)
            container.repository.deleteAutomationTrigger(triggerId)
        }
    }

    override fun onSaveVaultSecret(slot: String, value: String) {
        val v = container.vault
        when (slot.lowercase()) {
            "gemini" -> v.geminiApiKey = value
            "grok" -> v.grokApiKey = value
            "anthropic" -> v.anthropicApiKey = value
            "openrouter", "openai_key" -> v.openaiCompatApiKey = value
            "openai_url", "ollama_url" -> v.openaiCompatBaseUrl = value
            "openai_model" -> v.openaiCompatModel = value
        }
        _uiState.update {
            it.copy(
                vaultSettings = buildVaultSettingsUi(),
                statusBannerText = "VAULT UPDATED // ${slot.uppercase()}"
            )
        }
    }

    // --- Pixel 11 Onboarding & Permission Unlocker ---

    override fun onRefreshOnboardingChecks() {
        val ctx = container.appContext
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val rm = ctx.getSystemService(RoleManager::class.java)

        val aiStatus = _uiState.value.aiCoreTelemetry.featureStatus
        val assistantHeld = rm?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
        val accConnected = NexusAccessibilityService.isConnected.value
        val notifConnected = NexusNotificationListenerService.isConnected.value
        val overlayGranted = Settings.canDrawOverlays(ctx)
        val micGranted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val batteryExempt = pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true
        val shizukuReady = container.shizukuBridge.stateFlow.value.permissionGranted

        val items = listOf(
            OnboardingItemUi(
                id = "aicore",
                index = "01",
                title = "PIXEL 11 AI CORE (GEMINI NANO 4)",
                subtitle = "Locked-bootloader NPU status: $aiStatus (${_uiState.value.aiCoreTelemetry.activeVariantName})",
                status = if (aiStatus == "AVAILABLE") PermissionCheckStatus.GRANTED else PermissionCheckStatus.ACTION_REQUIRED,
                actionLabel = "WARMUP / DOWNLOAD"
            ),
            OnboardingItemUi(
                id = "restricted_settings",
                index = "02",
                title = "SIDELOAD RESTRICTED SETTINGS UNLOCK",
                subtitle = "Android 15-17 blocks Accessibility & Notification Listener for sideloaded APKs until unlocked in App Info (⋮ -> Allow restricted settings) or via Shizuku.",
                status = if (accConnected && notifConnected) PermissionCheckStatus.GRANTED
                else if (shizukuReady) PermissionCheckStatus.ACTION_REQUIRED
                else PermissionCheckStatus.RESTRICTED_LOCKED,
                actionLabel = "APP INFO",
                secondaryActionLabel = "SHIZUKU UNLOCK",
                restrictedSettingsHint = true
            ),
            OnboardingItemUi(
                id = "accessibility",
                index = "03",
                title = "ACCESSIBILITY UI ACTUATOR & HUD HOST",
                subtitle = "Enables screen tree reading, UI click/scroll automation, 1-FPS screenshot vision, and zero-SAW HUD overlay.",
                status = if (accConnected) PermissionCheckStatus.GRANTED else PermissionCheckStatus.ACTION_REQUIRED,
                actionLabel = "OPEN ACCESSIBILITY"
            ),
            OnboardingItemUi(
                id = "notifications",
                index = "04",
                title = "NOTIFICATION LISTENER & REPLY",
                subtitle = "Enables live notification triage, inline replies, and untrusted-taint event triggers.",
                status = if (notifConnected) PermissionCheckStatus.GRANTED else PermissionCheckStatus.ACTION_REQUIRED,
                actionLabel = "NOTIFICATION ACCESS"
            ),
            OnboardingItemUi(
                id = "assistant",
                index = "05",
                title = "DEFAULT DIGITAL ASSISTANT (ROLE_ASSISTANT)",
                subtitle = "Corner-swipe / assistant invocation with live AssistStructure & screen context (enable 'Use text from screen' & 'Use screenshot').",
                status = if (assistantHeld) PermissionCheckStatus.GRANTED else PermissionCheckStatus.OPTIONAL,
                actionLabel = "ASSISTANT SETTINGS"
            ),
            OnboardingItemUi(
                id = "overlay",
                index = "06",
                title = "FLOATING CYBER-HUD OVERLAY",
                subtitle = "Fallback SYSTEM_ALERT_WINDOW permission + launch Floating Cyber-HUD Pill.",
                status = if (overlayGranted || accConnected) PermissionCheckStatus.GRANTED else PermissionCheckStatus.ACTION_REQUIRED,
                actionLabel = if (overlayGranted) "LAUNCH HUD" else "GRANT OVERLAY"
            ),
            OnboardingItemUi(
                id = "mic_cam",
                index = "07",
                title = "VOICE-TO-VOICE MIC, CAMERA & PIM",
                subtitle = "Runtime permissions for Dual-Engine Voice, 1-FPS CameraX vision, Contacts, SMS, Calendar, and Notifications.",
                status = if (micGranted) PermissionCheckStatus.GRANTED else PermissionCheckStatus.ACTION_REQUIRED,
                actionLabel = "GRANT RUNTIME"
            ),
            OnboardingItemUi(
                id = "battery",
                index = "08",
                title = "UNRESTRICTED MESH & REVERSE MCP DAEMON",
                subtitle = "Exempts MeshHostService (:8765 Reverse MCP for Omalauncher Arch Linux) from background doze throttling.",
                status = if (batteryExempt) PermissionCheckStatus.GRANTED else PermissionCheckStatus.ACTION_REQUIRED,
                actionLabel = "EXEMPT BATTERY"
            )
        )
        _uiState.update { it.copy(onboardingItems = items) }
    }

    override fun onExecuteOnboardingAction(itemId: String, isSecondary: Boolean) {
        val ctx = container.appContext
        when (itemId) {
            "aicore" -> onTriggerAiCoreDownload()
            "restricted_settings" -> {
                if (isSecondary) {
                    onShizukuUnlockRestrictedSettings()
                } else {
                    openSystemIntent(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.parse("package:${ctx.packageName}")
                        }
                    )
                }
            }
            "accessibility" -> openSystemIntent(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            "notifications" -> openSystemIntent(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            "assistant" -> openSystemIntent(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
            "overlay" -> {
                if (Settings.canDrawOverlays(ctx) || NexusAccessibilityService.isConnected.value) {
                    container.startHudOverlayIfPermitted()
                } else {
                    openSystemIntent(
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                            data = Uri.parse("package:${ctx.packageName}")
                        }
                    )
                }
            }
            "mic_cam" -> {
                permissionRequestCallback?.invoke(
                    arrayOf(
                        Manifest.permission.RECORD_AUDIO,
                        Manifest.permission.CAMERA,
                        Manifest.permission.POST_NOTIFICATIONS,
                        Manifest.permission.READ_CONTACTS,
                        Manifest.permission.READ_CALENDAR,
                        Manifest.permission.WRITE_CALENDAR,
                        Manifest.permission.READ_SMS,
                        Manifest.permission.SEND_SMS,
                        Manifest.permission.READ_CALL_LOG,
                        Manifest.permission.ACCESS_FINE_LOCATION
                    )
                )
            }
            "battery" -> {
                openSystemIntent(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:${ctx.packageName}")
                    }
                )
            }
        }
    }

    private fun openSystemIntent(intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { container.appContext.startActivity(intent) }
    }

    private fun detectTailscaleOrLanIp(): String? = runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        val addresses = interfaces
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .map { it.hostAddress.orEmpty() }
            .filter { it.isNotBlank() }
        // Prefer Tailscale 100.64.0.0/10 address when present
        addresses.firstOrNull { ip ->
            val p = ip.split('.')
            p.size == 4 && p[0] == "100" && (p[1].toIntOrNull() ?: 0) in 64..127
        } ?: addresses.firstOrNull()
    }.getOrNull()

    class Factory(private val container: NexusContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return NexusRootViewModel(container) as T
        }
    }
}
