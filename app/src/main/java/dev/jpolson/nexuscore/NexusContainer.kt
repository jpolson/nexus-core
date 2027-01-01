package dev.jpolson.nexuscore

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import dev.jpolson.nexuscore.bridge.omalauncher.OmaArchProotBridge
import dev.jpolson.nexuscore.bridge.shizuku.ShizukuBridge
import dev.jpolson.nexuscore.core.contract.ComputeVenue
import dev.jpolson.nexuscore.core.contract.ContextBlock
import dev.jpolson.nexuscore.core.contract.ContextBlockRole
import dev.jpolson.nexuscore.core.contract.FirewallAction
import dev.jpolson.nexuscore.core.contract.HitlResolution
import dev.jpolson.nexuscore.core.contract.McpLayerSource
import dev.jpolson.nexuscore.core.contract.McpToolCall
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import dev.jpolson.nexuscore.core.contract.McpToolResult
import dev.jpolson.nexuscore.core.contract.PendingHitlRequest
import dev.jpolson.nexuscore.core.contract.RoutingPolicyMode
import dev.jpolson.nexuscore.core.firewall.FirewallAndTaintEngine
import dev.jpolson.nexuscore.core.firewall.PiiRedactor
import dev.jpolson.nexuscore.core.memory.SoulMemoryGraph
import dev.jpolson.nexuscore.core.security.KeystoreVault
import dev.jpolson.nexuscore.core.skills.SkillEngine
import dev.jpolson.nexuscore.core.storage.AutomationTriggerEntity
import dev.jpolson.nexuscore.core.storage.NexusDatabase
import dev.jpolson.nexuscore.core.storage.NexusRepository
import dev.jpolson.nexuscore.engine.ContextPersistenceAdapter
import dev.jpolson.nexuscore.engine.FirewallDecision
import dev.jpolson.nexuscore.engine.FirewallEvaluator
import dev.jpolson.nexuscore.engine.ForegroundActivityGate
import dev.jpolson.nexuscore.engine.HitlPrompter
import dev.jpolson.nexuscore.engine.OrchestratorRunConfig
import dev.jpolson.nexuscore.engine.aicore.AiCoreNanoEngine
import dev.jpolson.nexuscore.engine.cloud.GeminiCloudEngine
import dev.jpolson.nexuscore.engine.cloud.MultiProviderEngine
import dev.jpolson.nexuscore.engine.orchestrator.CognitiveOrchestrator
import dev.jpolson.nexuscore.mcp.OmaArchMcpProvider
import dev.jpolson.nexuscore.mcp.ReverseServerMetaMcpProvider
import dev.jpolson.nexuscore.mcp.UnifiedMcpMesh
import dev.jpolson.nexuscore.mcp.appfunctions.AgentSkillItem
import dev.jpolson.nexuscore.mcp.appfunctions.AgentSkillListResult
import dev.jpolson.nexuscore.mcp.appfunctions.AiCoreQueryResult
import dev.jpolson.nexuscore.mcp.appfunctions.AppFunctionsMcpBridge
import dev.jpolson.nexuscore.mcp.appfunctions.MemoryNoteSaveResult
import dev.jpolson.nexuscore.mcp.appfunctions.NexusAppFunctionHooks
import dev.jpolson.nexuscore.mcp.nativepack.AccessibilityBridgePort
import dev.jpolson.nexuscore.mcp.nativepack.ActiveNotificationInfo
import dev.jpolson.nexuscore.mcp.nativepack.AutomationInfo
import dev.jpolson.nexuscore.mcp.nativepack.MemoryHitInfo
import dev.jpolson.nexuscore.mcp.nativepack.NativePhoneMcpProvider
import dev.jpolson.nexuscore.mcp.nativepack.NotificationBridgePort
import dev.jpolson.nexuscore.mcp.nativepack.ScreenActionResult
import dev.jpolson.nexuscore.mcp.nativepack.ScreenCaptureResult
import dev.jpolson.nexuscore.mcp.nativepack.ScreenDumpResult
import dev.jpolson.nexuscore.mcp.nativepack.ScreenNodeInfo
import dev.jpolson.nexuscore.mcp.nativepack.ScreenRect
import dev.jpolson.nexuscore.mcp.nativepack.SkillMemoryBridgePort
import dev.jpolson.nexuscore.mcp.nativepack.SkillSummaryInfo
import dev.jpolson.nexuscore.mcp.remote.RemoteMcpClient
import dev.jpolson.nexuscore.mcp.remote.RemoteServerConfig
import dev.jpolson.nexuscore.mcp.remote.RemoteServerMcpProvider
import dev.jpolson.nexuscore.mcp.reverseserver.ReverseMcpHttpServer
import dev.jpolson.nexuscore.mcp.reverseserver.ReverseServerTelemetrySnapshot
import dev.jpolson.nexuscore.service.AccessibilityActionResult
import dev.jpolson.nexuscore.service.AutomationScheduler
import dev.jpolson.nexuscore.service.BiometricGateBridge
import dev.jpolson.nexuscore.service.CyberHudOverlayService
import dev.jpolson.nexuscore.service.HudOverlaySnapshot
import dev.jpolson.nexuscore.service.MeshHostPort
import dev.jpolson.nexuscore.service.NanoForegroundGate
import dev.jpolson.nexuscore.service.NexusAccessibilityService
import dev.jpolson.nexuscore.service.NexusNotificationListenerService
import dev.jpolson.nexuscore.service.OverlayContentFactory
import dev.jpolson.nexuscore.service.ServiceCoordinatorPort
import dev.jpolson.nexuscore.service.ServiceEvent
import dev.jpolson.nexuscore.service.ServiceEventBus
import dev.jpolson.nexuscore.service.ServicePortRegistry
import dev.jpolson.nexuscore.service.VoiceSessionService
import dev.jpolson.nexuscore.ui.hud.CyberHudPillComposable
import dev.jpolson.nexuscore.ui.state.AgentRunPhase
import dev.jpolson.nexuscore.ui.state.HudPillMode
import dev.jpolson.nexuscore.ui.state.HudPillUiState
import dev.jpolson.nexuscore.ui.theme.NexusTheme
import dev.jpolson.nexuscore.voice.AudioCaptureHub
import dev.jpolson.nexuscore.voice.GeminiLiveDuplexEngine
import dev.jpolson.nexuscore.voice.LocalVoiceEngine
import dev.jpolson.nexuscore.voice.VoiceOrchestratorPort
import dev.jpolson.nexuscore.voice.VoicePortRegistry
import dev.jpolson.nexuscore.voice.VoiceSessionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Root dependency injection container wiring all 6 NEXUS // CORE slices cleanly:
 * - Core Storage, Keystore Vault, Soul Memory Constellation, SKILL.md Engine & Firewall/Taint/Audit
 * - Pixel 11 AI Core Gemini Nano 4, Cloud Gemini Interactions & Decision 2, Multi-Provider & Orchestrator
 * - 5-Layer Unified MCP Mesh + Omalauncher Arch Linux Bridge + Shizuku Privileged Shell
 * - Dual-Engine Voice (Local Offline AEC + Gemini Live Duplex 1) & Android 17 System Services
 * - Floating Tactical Cyber-HUD Pill Composable
 */
class NexusContainer(context: Context) {

    val appContext: Context = context.applicationContext ?: context
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    // --- Slice A: Security, Storage, Skills, Memory, Firewall ---
    val vault = KeystoreVault(appContext)
    val database = NexusDatabase.getInstance(appContext)
    val repository = NexusRepository(database, vault)
    val skillEngine = SkillEngine(appContext)
    val soulMemoryGraph = SoulMemoryGraph(appContext, database)
    val firewallEngine = FirewallAndTaintEngine(vault, repository)
    val automationScheduler = AutomationScheduler(appContext)

    // --- Slice C: Bridges & 5-Layer MCP Mesh ---
    val shizukuBridge = ShizukuBridge(appContext)
    val archBridge = OmaArchProotBridge(
        okHttpClient = okHttpClient,
        secretProvider = { vault.archDaemonHmacSecret }
    )
    val remoteMcpClient = RemoteMcpClient(okHttpClient)
    val mcpMesh = UnifiedMcpMesh()

    private fun AccessibilityActionResult.toScreenResult(): ScreenActionResult = when (this) {
        is AccessibilityActionResult.Success -> ScreenActionResult(true, detail)
        is AccessibilityActionResult.Rejected -> ScreenActionResult(false, "[$code] $reason")
        is AccessibilityActionResult.Failed -> ScreenActionResult(false, reason)
    }

    private val accessibilityBridgePort = object : AccessibilityBridgePort {
        override fun isConnected(): Boolean = NexusAccessibilityService.isConnected.value

        override fun getNexusOverlayBounds(): List<ScreenRect> {
            val r = ServicePortRegistry.overlayBounds.value ?: return emptyList()
            return listOf(ScreenRect(r.left, r.top, r.right, r.bottom))
        }

        override suspend fun dumpInteractiveTree(maxNodes: Int): ScreenDumpResult {
            val svc = NexusAccessibilityService.instance
                ?: return AccessibilityBridgePort.NO_OP.dumpInteractiveTree(maxNodes)
            val snap = svc.dumpScreenTree()
            val mapped = snap.interactiveNodes.take(maxNodes).map { node ->
                ScreenNodeInfo(
                    index = node.index,
                    role = node.className.substringAfterLast('.'),
                    label = node.text.orEmpty().ifBlank { node.contentDescription.orEmpty() },
                    viewId = node.viewId.orEmpty(),
                    packageName = node.packageName,
                    bounds = ScreenRect(
                        node.boundsInScreen.left,
                        node.boundsInScreen.top,
                        node.boundsInScreen.right,
                        node.boundsInScreen.bottom
                    ),
                    clickable = node.clickable,
                    editable = node.editable,
                    scrollable = node.scrollable
                )
            }
            return ScreenDumpResult(activePackage = snap.activePackage.orEmpty(), nodes = mapped)
        }

        override suspend fun findNodes(query: String): List<ScreenNodeInfo> {
            val q = query.trim().lowercase()
            return dumpInteractiveTree(96).nodes.filter {
                it.label.lowercase().contains(q) ||
                    it.viewId.lowercase().contains(q) ||
                    it.role.lowercase().contains(q)
            }
        }

        override suspend fun clickNode(index: Int): ScreenActionResult {
            val svc = NexusAccessibilityService.instance
                ?: return ScreenActionResult(false, "AccessibilityService not connected")
            return svc.performClick(index.toString()).toScreenResult()
        }

        override suspend fun clickAt(x: Int, y: Int): ScreenActionResult {
            val svc = NexusAccessibilityService.instance
                ?: return ScreenActionResult(false, "AccessibilityService not connected")
            return svc.performClick("$x,$y").toScreenResult()
        }

        override suspend fun inputText(index: Int?, text: String): ScreenActionResult {
            val svc = NexusAccessibilityService.instance
                ?: return ScreenActionResult(false, "AccessibilityService not connected")
            val target = index?.toString() ?: "focused"
            return svc.performType(target, text).toScreenResult()
        }

        override suspend fun scroll(direction: String): ScreenActionResult {
            val svc = NexusAccessibilityService.instance
                ?: return ScreenActionResult(false, "AccessibilityService not connected")
            return svc.performScroll(direction = direction).toScreenResult()
        }

        override suspend fun performGesture(
            startX: Int,
            startY: Int,
            endX: Int,
            endY: Int,
            durationMs: Long
        ): ScreenActionResult {
            val svc = NexusAccessibilityService.instance
                ?: return ScreenActionResult(false, "AccessibilityService not connected")
            return svc.performGesture(
                startX = startX.toFloat(),
                startY = startY.toFloat(),
                endX = endX.toFloat(),
                endY = endY.toFloat(),
                durationMs = durationMs
            ).toScreenResult()
        }

        override suspend fun performGlobalAction(action: String): ScreenActionResult {
            val svc = NexusAccessibilityService.instance
                ?: return ScreenActionResult(false, "AccessibilityService not connected")
            return svc.performGlobalActionByName(action).toScreenResult()
        }

        override suspend fun captureScreen(): ScreenCaptureResult {
            val svc = NexusAccessibilityService.instance
                ?: return ScreenCaptureResult(false, message = "AccessibilityService not connected")
            val bmp = svc.captureScreenBitmap(hideHudTemporarily = true)
                ?: return ScreenCaptureResult(false, message = "Screenshot capture unavailable or throttled")
            val outDir = File(appContext.cacheDir, "captures").apply { mkdirs() }
            val outFile = File(outDir, "screen_${System.currentTimeMillis()}.jpg")
            FileOutputStream(outFile).use { fos ->
                bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, fos)
            }
            return ScreenCaptureResult(
                success = true,
                width = bmp.width,
                height = bmp.height,
                savedPath = outFile.absolutePath,
                message = "Captured ${bmp.width}x${bmp.height} -> ${outFile.name}"
            )
        }
    }

    private val notificationBridgePort = object : NotificationBridgePort {
        override fun isConnected(): Boolean = NexusNotificationListenerService.isConnected.value

        override suspend fun listActiveNotifications(limit: Int): List<ActiveNotificationInfo> {
            return NexusNotificationListenerService.activeNotificationsFlow.value
                .take(limit)
                .map { n ->
                    ActiveNotificationInfo(
                        key = n.key,
                        packageName = n.packageName,
                        appLabel = n.packageName.substringAfterLast('.'),
                        title = n.title,
                        text = n.text,
                        postTimeMs = n.postTimeMs,
                        canReply = n.hasReplyAction
                    )
                }
        }

        override suspend fun replyToNotification(key: String, replyText: String): Boolean =
            NexusNotificationListenerService.instance?.replyToNotification(key, replyText) ?: false

        override suspend fun clickNotification(key: String): Boolean =
            NexusNotificationListenerService.instance?.triggerNotificationAction(key, 0) ?: false

        override suspend fun dismissNotification(key: String): Boolean =
            NexusNotificationListenerService.instance?.dismissNotification(key) ?: false
    }

    private val skillMemoryBridgePort = object : SkillMemoryBridgePort {
        override suspend fun listSkills(): List<SkillSummaryInfo> =
            skillEngine.listSkills().map {
                SkillSummaryInfo(it.slug, it.name, it.description, it.version)
            }

        override suspend fun readSkill(slug: String): String? =
            skillEngine.getSkill(slug)?.rawContent

        override suspend fun saveSkill(slug: String, title: String, content: String): String {
            val doc = skillEngine.saveSkill(
                name = title.ifBlank { slug },
                description = "Agent-authored procedural skill",
                tags = listOf("self-evolved", "agent"),
                instructions = content,
                slug = slug
            )
            return "Saved SKILL.md '${doc.slug}' v${doc.version}"
        }

        override suspend fun revertSkill(slug: String): String? =
            skillEngine.revertToPrevious(slug)?.let { "Reverted '${it.slug}' to v${it.version}" }

        override suspend fun queryMemories(query: String, limit: Int): List<MemoryHitInfo> =
            soulMemoryGraph.queryRelevantMemoriesScored(query, limit).map { hit ->
                MemoryHitInfo(
                    nodeId = hit.node.nodeId,
                    label = hit.node.label,
                    kind = hit.node.kind,
                    content = hit.node.content,
                    score = hit.score
                )
            }

        override suspend fun saveMemory(label: String, kind: String, content: String): MemoryHitInfo {
            val node = soulMemoryGraph.addOrUpdateMemory(label = label, kind = kind, content = content)
            return MemoryHitInfo(node.nodeId, node.label, node.kind, node.content, 1f)
        }

        override suspend fun linkMemories(fromLabel: String, relation: String, targetLabel: String): String {
            val nodes = soulMemoryGraph.getAllNodes()
            val from = nodes.firstOrNull { it.label.equals(fromLabel, ignoreCase = true) }
                ?: soulMemoryGraph.addOrUpdateMemory(fromLabel, "CONCEPT", fromLabel)
            val to = nodes.firstOrNull { it.label.equals(targetLabel, ignoreCase = true) }
                ?: soulMemoryGraph.addOrUpdateMemory(targetLabel, "CONCEPT", targetLabel)
            val edge = soulMemoryGraph.linkMemories(from.nodeId, to.nodeId, relation)
            return "Linked '${from.label}' -[${edge.relation}]-> '${to.label}'"
        }

        override suspend fun listAutomations(): List<AutomationInfo> =
            repository.observeAutomationTriggers().firstOrNull().orEmpty().map {
                AutomationInfo(
                    triggerId = it.triggerId,
                    name = it.name,
                    triggerType = it.triggerType,
                    filterPattern = it.filterPattern,
                    cronExpr = it.cronExpr,
                    promptTemplate = it.promptTemplate,
                    enabled = it.enabled
                )
            }

        override suspend fun createAutomation(
            name: String,
            triggerType: String,
            filter: String,
            cron: String,
            prompt: String
        ): AutomationInfo {
            val id = "trg_${UUID.randomUUID().toString().take(8)}"
            val entity = AutomationTriggerEntity(
                triggerId = id,
                name = name,
                triggerType = triggerType.uppercase(),
                filterPattern = filter,
                cronExpr = cron,
                promptTemplate = prompt,
                enabled = true,
                lastFiredMs = 0L
            )
            repository.upsertAutomationTrigger(entity)
            if (entity.triggerType == "CRON") {
                automationScheduler.schedulePeriodicCron(id, 60L, prompt)
            }
            return AutomationInfo(id, name, entity.triggerType, filter, cron, prompt, true)
        }

        override suspend fun toggleAutomation(nameOrId: String, enabled: Boolean): Boolean {
            val all = repository.observeAutomationTriggers().firstOrNull().orEmpty()
            val target = all.firstOrNull {
                it.triggerId.equals(nameOrId, ignoreCase = true) ||
                    it.name.equals(nameOrId, ignoreCase = true)
            } ?: return false
            repository.setAutomationTriggerEnabled(target.triggerId, enabled)
            if (!enabled) automationScheduler.cancelTrigger(target.triggerId)
            return true
        }

        override suspend fun deleteAutomation(nameOrId: String): Boolean {
            val all = repository.observeAutomationTriggers().firstOrNull().orEmpty()
            val target = all.firstOrNull {
                it.triggerId.equals(nameOrId, ignoreCase = true) ||
                    it.name.equals(nameOrId, ignoreCase = true)
            } ?: return false
            automationScheduler.cancelTrigger(target.triggerId)
            repository.deleteAutomationTrigger(target.triggerId)
            return true
        }
    }

    val nativePhoneMcpProvider = NativePhoneMcpProvider(
        context = appContext,
        shizukuBridge = shizukuBridge,
        archBridge = archBridge,
        accessibilityPort = accessibilityBridgePort,
        notificationPort = notificationBridgePort,
        skillMemoryPort = skillMemoryBridgePort,
        allMeshToolsProvider = { mcpMesh.toolsFlow.value },
        meshCallDelegate = { call -> mcpMesh.executeToolCall(call) }
    )

    val appFunctionsBridge = AppFunctionsMcpBridge(appContext)
    val omaArchMcpProvider = OmaArchMcpProvider(archBridge)

    // --- Slice B: Cognitive Engines & Orchestrator ---
    private val foregroundGate = ForegroundActivityGate {
        val ok = NanoForegroundGate.ensureForegroundForNano(appContext)
        if (ok) {
            appScope.launch {
                kotlinx.coroutines.delay(4_000L)
                NanoForegroundGate.releaseForegroundLease()
            }
        }
        ok
    }

    val nanoEngine = AiCoreNanoEngine(
        context = appContext,
        foregroundGate = foregroundGate
    )

    val geminiCloudEngine = GeminiCloudEngine(
        okHttpClient = okHttpClient,
        apiKeyProvider = { vault.geminiApiKey.takeIf { it.isNotBlank() } }
    )

    val multiProviderEngine = MultiProviderEngine(okHttpClient)

    private val externalHitlDeferred = AtomicReference<CompletableDeferred<HitlResolution>?>(null)

    private val hitlPrompter = HitlPrompter { request ->
        if (request.requiresBiometric) {
            val bioOk = BiometricGateBridge.requestBiometricApproval(
                context = appContext,
                title = "NEXUS // BIOMETRIC LOCK",
                subtitle = request.summary.take(64),
                description = "Hardware biometric confirmation required by firewall policy",
                requestId = request.requestId
            )
            if (!bioOk) {
                return@HitlPrompter HitlResolution.Denied("Biometric verification rejected")
            }
        }
        val deferred = CompletableDeferred<HitlResolution>()
        externalHitlDeferred.set(deferred)
        ServicePortRegistry.updateHudSnapshot { it.copy(activeHitl = request) }
        try {
            deferred.await()
        } finally {
            externalHitlDeferred.compareAndSet(deferred, null)
            ServicePortRegistry.updateHudSnapshot { it.copy(activeHitl = null) }
        }
    }

    fun resolveGlobalHitl(resolution: HitlResolution) {
        externalHitlDeferred.getAndSet(null)?.complete(resolution)
        orchestrator.resolvePendingHitl(resolution)
        ServicePortRegistry.updateHudSnapshot { it.copy(activeHitl = null) }
    }

    private val firewallEvaluator = object : FirewallEvaluator {
        override suspend fun evaluate(
            call: McpToolCall,
            tool: McpToolDefinition?,
            taintedContext: Boolean
        ): FirewallDecision {
            val d = firewallEngine.evaluateToolCallDetailed(call, tool, taintedContext)
            return FirewallDecision(
                action = d.action,
                reason = d.reason,
                requiresBiometric = d.action == FirewallAction.BIOMETRIC_LOCK
            )
        }

        override suspend fun recordSessionApproval(toolName: String) {
            firewallEngine.recordSessionApproval(NexusRepository.DEFAULT_SESSION_ID, toolName)
        }
    }

    private val persistenceAdapter = object : ContextPersistenceAdapter {
        override suspend fun appendContextBlock(block: ContextBlock) {
            repository.upsertContextBlock(block)
        }

        override suspend fun loadSessionBlocks(sessionId: String): List<ContextBlock> =
            repository.getContextBlocks(sessionId)

        override suspend fun deleteBlocksAfter(sessionId: String, blockId: String) {
            val blocks = repository.getContextBlocks(sessionId)
            val idx = blocks.indexOfFirst { it.blockId == blockId }
            if (idx >= 0 && idx + 1 < blocks.size) {
                blocks.subList(idx + 1, blocks.size).forEach { b ->
                    repository.deleteBlock(b.blockId)
                }
            }
        }

        override suspend fun redactPii(text: String): String =
            PiiRedactor.redact(text).redactedText

        override suspend fun loadRelevantMemories(query: String, maxTokens: Int): String {
            val memories = soulMemoryGraph.queryRelevantMemories(query, limit = 4)
            val skills = skillEngine.listSkills().take(2)
            val sb = StringBuilder()
            if (memories.isNotEmpty()) {
                sb.append("MEMORIES:\n")
                for (m in memories) {
                    sb.append("- [").append(m.kind).append("] ").append(m.label).append(": ")
                        .append(m.content.take(140)).append('\n')
                }
            }
            if (skills.isNotEmpty()) {
                sb.append("SKILLS: ").append(skills.joinToString(", ") { it.slug })
            }
            return sb.toString().take(maxTokens * 4)
        }

        override suspend fun recordAuditEvent(eventType: String, detail: String, toolName: String?) {
            val redacted = PiiRedactor.redact(detail).redactedText.take(240)
            repository.appendAuditEntry(
                sessionId = NexusRepository.DEFAULT_SESSION_ID,
                toolName = toolName ?: eventType,
                venue = orchestrator.activeVenue.value,
                actionTaken = eventType,
                argsRedactedSummary = redacted
            )
        }
    }

    val orchestrator: CognitiveOrchestrator = CognitiveOrchestrator(
        nanoEngine = nanoEngine,
        geminiCloudEngine = geminiCloudEngine,
        multiProviderEngine = multiProviderEngine,
        mcpRegistry = mcpMesh,
        firewallEvaluator = firewallEvaluator,
        persistence = persistenceAdapter,
        hitlPrompter = hitlPrompter
    )

    val reverseMcpServer = ReverseMcpHttpServer(
        port = ReverseMcpHttpServer.DEFAULT_PORT,
        bearerTokenProvider = { vault.reverseMcpBearerToken },
        toolsListProvider = { mcpMesh.toolsFlow.value },
        toolCallExecutor = { call ->
            val decision = firewallEngine.evaluateToolCallDetailed(
                call = call,
                toolDef = mcpMesh.toolsFlow.value.firstOrNull { it.name == call.toolName },
                isSessionTainted = true
            )
            if (decision.action == FirewallAction.BLOCK) {
                McpToolResult(
                    callId = call.callId,
                    toolName = call.toolName,
                    isError = true,
                    contentText = "BLOCKED by NEXUS Firewall: ${decision.reason}"
                )
            } else {
                val res = mcpMesh.executeToolCall(call)
                repository.appendAuditEntry(
                    sessionId = "reverse_mcp",
                    toolName = call.toolName,
                    venue = ComputeVenue.LOCAL_ARCH_PROOT,
                    actionTaken = "REVERSE_MCP_${decision.action.name}",
                    argsRedactedSummary = PiiRedactor.redact(call.arguments.toString()).redactedText.take(180)
                )
                res
            }
        },
        localAiCorePromptHandler = { prompt, sys ->
            runCatching {
                val out = StringBuilder()
                orchestrator.runTurn(
                    OrchestratorRunConfig(
                        sessionId = "reverse_aicore",
                        userQuery = prompt,
                        routingPolicy = RoutingPolicyMode.LOCAL_LOCK,
                        systemPromptBase = sys ?: OrchestratorRunConfig.DEFAULT_SYSTEM_PROMPT,
                        forceVenue = ComputeVenue.LOCAL_AICORE_NPU
                    )
                ).collect { ev ->
                    if (ev is dev.jpolson.nexuscore.core.contract.AgentStreamEvent.TextDelta) {
                        out.append(ev.delta)
                    }
                }
                out.toString().ifBlank { "AI Core executed with empty output." }
            }
        },
        telemetrySnapshotProvider = {
            val ai = nanoEngine.telemetry.value
            ReverseServerTelemetrySnapshot(
                aiCoreStatus = ai.featureStatus,
                localLock = vault.routingPolicyMode == RoutingPolicyMode.LOCAL_LOCK,
                activeToolsCount = mcpMesh.toolsFlow.value.size
            )
        }
    )

    val reverseServerMetaProvider = ReverseServerMetaMcpProvider { reverseMcpServer.stateFlow.value }

    // --- Slice D: Dual-Engine Voice & Service Bridges ---
    val audioCaptureHub = AudioCaptureHub(appContext)
    val localVoiceEngine = LocalVoiceEngine(appContext, audioCaptureHub)
    val geminiLiveEngine = GeminiLiveDuplexEngine(
        okHttpClient = okHttpClient,
        audioHub = audioCaptureHub,
        apiKeyProvider = { vault.geminiApiKey.takeIf { it.isNotBlank() } }
    )

    fun initialize() {
        // Register all 5 MCP layers
        mcpMesh.registerProvider(nativePhoneMcpProvider)
        mcpMesh.registerProvider(appFunctionsBridge)
        mcpMesh.registerProvider(omaArchMcpProvider)
        mcpMesh.registerProvider(reverseServerMetaProvider)

        // Register Android 17 AppFunctions runtime hooks
        NexusAppFunctionHooks.askLocalAiCoreHandler = { prompt ->
            val out = StringBuilder()
            var ok = true
            runCatching {
                orchestrator.runTurn(
                    OrchestratorRunConfig(
                        sessionId = "appfn_aicore",
                        userQuery = prompt,
                        routingPolicy = RoutingPolicyMode.LOCAL_LOCK
                    )
                ).collect { ev ->
                    if (ev is dev.jpolson.nexuscore.core.contract.AgentStreamEvent.TextDelta) {
                        out.append(ev.delta)
                    } else if (ev is dev.jpolson.nexuscore.core.contract.AgentStreamEvent.Error) {
                        ok = false
                        out.append(ev.message)
                    }
                }
            }.onFailure {
                ok = false
                out.append(it.message ?: "AI Core error")
            }
            AiCoreQueryResult(
                answer = out.toString(),
                modelId = nanoEngine.telemetry.value.activeVariantName,
                success = ok
            )
        }
        NexusAppFunctionHooks.saveMemoryNoteHandler = { label, kind, content ->
            val node = soulMemoryGraph.addOrUpdateMemory(label = label, kind = kind, content = content)
            MemoryNoteSaveResult(nodeId = node.nodeId, label = node.label, saved = true)
        }
        NexusAppFunctionHooks.listAgentSkillsHandler = { query ->
            val q = query?.trim()?.lowercase().orEmpty()
            val matched = skillEngine.listSkills()
                .filter { q.isEmpty() || it.name.lowercase().contains(q) || it.description.lowercase().contains(q) }
                .map { AgentSkillItem(it.slug, it.name, it.description) }
            AgentSkillListResult(skills = matched, count = matched.size)
        }

        // Share voice engines with VoiceSessionService
        VoiceSessionService.registerSharedEngines(audioCaptureHub, localVoiceEngine, geminiLiveEngine)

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
                        routingPolicy = vault.routingPolicyMode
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

        // Register MeshHostPort & ServiceCoordinatorPort
        ServicePortRegistry.registerMeshHostPort(object : MeshHostPort {
            override suspend fun onMeshHostStarted() {
                reverseMcpServer.start(lanEnabled = vault.reverseMcpLanEnabled)
                mcpMesh.refreshAllTools()
            }

            override suspend fun onMeshHostStopped() {
                reverseMcpServer.stop()
            }
        })

        ServicePortRegistry.registerCoordinatorPort(object : ServiceCoordinatorPort {
            override fun resolveHitl(requestId: String, resolution: HitlResolution) {
                resolveGlobalHitl(resolution)
            }

            override fun triggerKillSwitch() {
                orchestrator.killActiveRun()
                localVoiceEngine.stopSpeakingNow()
                localVoiceEngine.stopListening()
                appScope.launch { geminiLiveEngine.stopSession() }
            }

            override fun startVoiceTurn() {
                VoiceSessionService.startFromVisibleUi(appContext, VoiceSessionService.MODE_LOCAL_COMMAND)
            }

            override fun stopVoiceTurn() {
                localVoiceEngine.stopListening()
            }
        })

        // Register Tactical Cyber-HUD Pill Composable into Overlay Service
        ServicePortRegistry.registerOverlayContentFactory(OverlayContentFactory { controller ->
            val snap by controller.hudSnapshot.collectAsState()
            val isExpanded by controller.isExpanded.collectAsState()
            val isDocked by controller.isDocked.collectAsState()
            val isEditorFocused by controller.isEditorFocused.collectAsState()

            val mode = when {
                isExpanded -> HudPillMode.EXPANDED
                isDocked -> HudPillMode.EDGE_BLADE
                else -> HudPillMode.COLLAPSED
            }
            val runPhase = when {
                snap.activeHitl != null -> AgentRunPhase.HITL_HOLD
                snap.voiceState == VoiceSessionState.LISTENING -> AgentRunPhase.LISTENING
                snap.voiceState == VoiceSessionState.SPEAKING -> AgentRunPhase.SPEAKING
                snap.voiceState == VoiceSessionState.THINKING -> AgentRunPhase.THINKING
                else -> AgentRunPhase.IDLE
            }
            NexusTheme(
                venue = snap.activeVenue,
                localLocked = snap.isLocalLocked,
                hitlActive = snap.activeHitl != null
            ) {
                CyberHudPillComposable(
                    state = HudPillUiState(
                        mode = mode,
                        activeVenue = snap.activeVenue,
                        runPhase = runPhase,
                        tickerText = snap.tickerLabel,
                        audioRmsLevel = snap.orbRmsLevel,
                        isListening = snap.voiceState == VoiceSessionState.LISTENING,
                        localLocked = snap.isLocalLocked,
                        isEditorFocused = isEditorFocused,
                        pendingHitl = snap.activeHitl
                    ),
                    onSetMode = { targetMode ->
                        controller.notifyUserInteraction()
                        when (targetMode) {
                            HudPillMode.EXPANDED -> controller.setExpanded(true)
                            HudPillMode.EDGE_BLADE -> {
                                controller.setExpanded(false)
                                controller.setDocked(true)
                            }
                            HudPillMode.COLLAPSED -> {
                                controller.setExpanded(false)
                                controller.setDocked(false)
                            }
                        }
                    },
                    onOpenCockpit = { controller.openMainApp() },
                    onPushToTalkChanged = { pressed ->
                        if (pressed) controller.startHoldToTalk() else controller.stopHoldToTalk()
                    },
                    onResolveHitl = { resolution ->
                        val reqId = snap.activeHitl?.requestId ?: ""
                        controller.resolveHitl(reqId, resolution)
                    },
                    onKill = { controller.triggerKillSwitch() },
                    onEditorFocusChanged = { focused -> controller.setEditorFocused(focused) }
                )
            }
        })

        // Seed database, Soul memory constellation, remote MCP servers, and HUD sync flows
        appScope.launch {
            repository.seedDefaultsIfEmpty()
            soulMemoryGraph.ensureSeeded()
            skillEngine.ensureSeeded()

            // Register saved L4 Remote MCP servers
            repository.getMcpServers()
                .filter { it.layer == McpLayerSource.REMOTE_STREAMABLE_HTTP.name }
                .forEach { cfg ->
                    mcpMesh.registerProvider(
                        RemoteServerMcpProvider(
                            config = RemoteServerConfig(
                                serverId = cfg.serverId,
                                displayName = cfg.name,
                                endpointUrl = cfg.endpointUrl,
                                enabled = cfg.enabled
                            ),
                            client = remoteMcpClient
                        )
                    )
                }

            mcpMesh.refreshAllTools()
        }

        // Keep Floating HUD telemetry snapshot synchronized
        appScope.launch {
            combine(
                orchestrator.activeVenue,
                orchestrator.pendingHitl,
                vault.routingPolicyModeFlow,
                audioCaptureHub.rmsLevel,
                localVoiceEngine.sessionState
            ) { venue, hitl, policy, rms, localVoice ->
                HudOverlaySnapshot(
                    activeVenue = venue,
                    voiceState = if (geminiLiveEngine.sessionState.value != VoiceSessionState.IDLE) {
                        geminiLiveEngine.sessionState.value
                    } else {
                        localVoice
                    },
                    orbRmsLevel = rms,
                    tickerLabel = when {
                        hitl != null -> "HITL HOLD"
                        orchestrator.activeRunId.value != null -> "EXEC // ${venue.name.take(9)}"
                        else -> "STANDBY"
                    },
                    isLocalLocked = policy == RoutingPolicyMode.LOCAL_LOCK,
                    partialTranscript = localVoiceEngine.partialTranscript.value,
                    duplexCaptions = geminiLiveEngine.captions.value,
                    activeHitl = hitl
                )
            }.collect { snap ->
                ServicePortRegistry.setHudSnapshot(snap)
            }
        }

        // Listen for LocalVoiceEngine finalized utterances -> route through CognitiveOrchestrator -> speak reply
        appScope.launch {
            localVoiceEngine.finalTranscripts.collect { utterance ->
                if (utterance.isBlank()) return@collect
                orchestrator.runTurn(
                    OrchestratorRunConfig(
                        sessionId = NexusRepository.DEFAULT_SESSION_ID,
                        userQuery = utterance,
                        routingPolicy = vault.routingPolicyMode
                    )
                ).collect { ev ->
                    if (ev is dev.jpolson.nexuscore.core.contract.AgentStreamEvent.TextDelta) {
                        localVoiceEngine.speakStreamingDelta(ev.delta)
                    } else if (ev is dev.jpolson.nexuscore.core.contract.AgentStreamEvent.Completed) {
                        localVoiceEngine.flushStreamingSpeech()
                    }
                }
            }
        }

        // Listen to Android system ServiceEventBus (Assistant captures, Share/PROCESS_TEXT, Event Triggers, Kill Switch)
        appScope.launch {
            ServiceEventBus.events.collect { event ->
                when (event) {
                    is ServiceEvent.AssistCaptured -> {
                        repository.markSessionTainted(
                            NexusRepository.DEFAULT_SESSION_ID,
                            "assist_${event.packageName ?: "screen"}"
                        )
                        repository.upsertContextBlock(
                            ContextBlock(
                                blockId = "blk_ast_${UUID.randomUUID().toString().take(8)}",
                                sessionId = NexusRepository.DEFAULT_SESSION_ID,
                                role = ContextBlockRole.USER,
                                text = "[DIGITAL ASSISTANT CONTEXT // ${event.packageName ?: "SCREEN"}]\n${event.structureSummary}",
                                mediaUri = event.screenshotPath,
                                mediaMimeType = if (event.hasScreenshot) "image/jpeg" else null
                            )
                        )
                    }
                    is ServiceEvent.SharedInputReceived -> {
                        repository.markSessionTainted(NexusRepository.DEFAULT_SESSION_ID, event.sourceLabel)
                        val payload = event.taintedWrappedText ?: event.text.orEmpty()
                        if (payload.isNotBlank()) {
                            orchestrator.runTurn(
                                OrchestratorRunConfig(
                                    sessionId = NexusRepository.DEFAULT_SESSION_ID,
                                    userQuery = "Process shared input:\n$payload",
                                    routingPolicy = vault.routingPolicyMode,
                                    untrustedInputSource = event.sourceLabel
                                )
                            ).collect {}
                        }
                    }
                    is ServiceEvent.TriggerFired -> {
                        val matched = repository.getEnabledTriggersByType(event.triggerType)
                            .filter { trg ->
                                trg.filterPattern.isBlank() ||
                                    runCatching { Regex(trg.filterPattern, RegexOption.IGNORE_CASE).containsMatchIn(event.untrustedPayload) }
                                        .getOrDefault(false)
                            }
                        for (trg in matched) {
                            repository.recordAutomationTriggerFired(trg.triggerId)
                            repository.markSessionTainted(NexusRepository.DEFAULT_SESSION_ID, "trigger_${trg.triggerType}")
                            orchestrator.runTurn(
                                OrchestratorRunConfig(
                                    sessionId = NexusRepository.DEFAULT_SESSION_ID,
                                    userQuery = "${trg.promptTemplate}\n${event.untrustedPayload}",
                                    routingPolicy = vault.routingPolicyMode,
                                    untrustedInputSource = "trigger_${trg.triggerType}"
                                )
                            ).collect {}
                        }
                    }
                    is ServiceEvent.HitlActionFromNotification -> {
                        resolveGlobalHitl(
                            if (event.approved) HitlResolution.Approved()
                            else HitlResolution.Denied("Denied from notification")
                        )
                    }
                    is ServiceEvent.KillSwitchTriggered -> {
                        ServicePortRegistry.currentCoordinatorPort()?.triggerKillSwitch()
                    }
                    else -> Unit
                }
            }
        }
    }

    fun startHudOverlayIfPermitted() {
        val canDraw = android.provider.Settings.canDrawOverlays(appContext) ||
            NexusAccessibilityService.isConnected.value
        if (canDraw) {
            val intent = Intent(appContext, CyberHudOverlayService::class.java).apply {
                action = CyberHudOverlayService.ACTION_SHOW_HUD
            }
            runCatching { appContext.startForegroundService(intent) }
        }
    }
}
