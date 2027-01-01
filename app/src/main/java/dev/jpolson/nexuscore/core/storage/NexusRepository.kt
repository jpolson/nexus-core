package dev.jpolson.nexuscore.core.storage

import android.content.Context
import dev.jpolson.nexuscore.core.contract.ComputeVenue
import dev.jpolson.nexuscore.core.contract.ContextBlock
import dev.jpolson.nexuscore.core.contract.ExecutionDagNode
import dev.jpolson.nexuscore.core.contract.McpLayerSource
import dev.jpolson.nexuscore.core.contract.RoutingPolicyMode
import dev.jpolson.nexuscore.core.contract.SamplingParameters
import dev.jpolson.nexuscore.core.security.KeystoreVault
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Single repository facade over [NexusDatabase] and [KeystoreVault].
 *
 * Guarantees serialized, Keystore-HMAC-anchored audit chain writes and clean mapping
 * between Room entities and immutable `core.contract` domain models.
 */
class NexusRepository(
    val db: NexusDatabase,
    private val vault: KeystoreVault
) {
    private val auditMutex = Mutex()
    private val payloadRefCounter = AtomicInteger(1)

    // -------------------------------------------------------------------------
    // Sessions
    // -------------------------------------------------------------------------

    fun observeSessions(): Flow<List<SessionEntity>> = db.sessionDao().observeAll()

    fun observeSession(sessionId: String): Flow<SessionEntity?> = db.sessionDao().observeById(sessionId)

    suspend fun getSession(sessionId: String): SessionEntity? = db.sessionDao().getById(sessionId)

    suspend fun ensureSession(
        sessionId: String = DEFAULT_SESSION_ID,
        title: String = "PRIMARY // CMD",
        routingMode: RoutingPolicyMode = vault.routingPolicyMode
    ): SessionEntity {
        db.sessionDao().getById(sessionId)?.let { return it }
        val now = System.currentTimeMillis()
        val entity = SessionEntity(
            sessionId = sessionId,
            title = title,
            routingMode = routingMode.name,
            isTainted = false,
            taintSource = null,
            systemPrompt = SessionEntity.DEFAULT_SYSTEM_PROMPT,
            samplingJson = StorageJson.encodeToString(
                SamplingParameters.serializer(),
                SamplingParameters()
            ),
            createdAtMs = now,
            updatedAtMs = now
        )
        db.sessionDao().upsert(entity)
        return entity
    }

    suspend fun upsertSession(session: SessionEntity) {
        db.sessionDao().upsert(session.copy(updatedAtMs = System.currentTimeMillis()))
    }

    suspend fun updateSessionTitle(sessionId: String, title: String) {
        ensureSession(sessionId)
        db.sessionDao().updateTitle(sessionId, title, System.currentTimeMillis())
    }

    suspend fun updateSessionRoutingMode(sessionId: String, mode: RoutingPolicyMode) {
        ensureSession(sessionId)
        db.sessionDao().updateRoutingMode(sessionId, mode.name, System.currentTimeMillis())
    }

    suspend fun updateSessionSystemPrompt(sessionId: String, systemPrompt: String) {
        ensureSession(sessionId)
        db.sessionDao().updateSystemPrompt(sessionId, systemPrompt, System.currentTimeMillis())
    }

    suspend fun updateSessionSampling(sessionId: String, params: SamplingParameters) {
        ensureSession(sessionId)
        val json = StorageJson.encodeToString(SamplingParameters.serializer(), params)
        db.sessionDao().updateSamplingJson(sessionId, json, System.currentTimeMillis())
    }

    suspend fun getSessionSampling(sessionId: String): SamplingParameters {
        val raw = db.sessionDao().getById(sessionId)?.samplingJson ?: return SamplingParameters()
        return runCatching {
            StorageJson.decodeFromString(SamplingParameters.serializer(), raw)
        }.getOrDefault(SamplingParameters())
    }

    suspend fun markSessionTainted(sessionId: String, taintSource: String) {
        ensureSession(sessionId)
        db.sessionDao().updateTaint(
            sessionId = sessionId,
            isTainted = true,
            taintSource = taintSource,
            updatedAtMs = System.currentTimeMillis()
        )
    }

    suspend fun clearSessionTaint(sessionId: String) {
        ensureSession(sessionId)
        db.sessionDao().updateTaint(
            sessionId = sessionId,
            isTainted = false,
            taintSource = null,
            updatedAtMs = System.currentTimeMillis()
        )
    }

    suspend fun deleteSession(sessionId: String) {
        db.contextBlockDao().deleteBySession(sessionId)
        db.toolPayloadDao().deleteBySession(sessionId)
        db.dagNodeDao().deleteBySession(sessionId)
        db.sessionDao().deleteById(sessionId)
    }

    // -------------------------------------------------------------------------
    // Context Surgeon (Blocks + Full Tool Payloads)
    // -------------------------------------------------------------------------

    fun observeContextBlocks(sessionId: String): Flow<List<ContextBlock>> =
        db.contextBlockDao().observeBySession(sessionId).map { list -> list.map { it.toDomain() } }

    fun observeContextBlockEntities(sessionId: String): Flow<List<ContextBlockEntity>> =
        db.contextBlockDao().observeBySession(sessionId)

    suspend fun getContextBlocks(sessionId: String): List<ContextBlock> =
        db.contextBlockDao().getBySession(sessionId).map { it.toDomain() }

    suspend fun upsertContextBlock(block: ContextBlock) {
        val tokens = if (block.estimatedTokens > 0) block.estimatedTokens else estimateTokens(block.text)
        db.contextBlockDao().upsert(ContextBlockEntity.fromDomain(block.copy(estimatedTokens = tokens)))
    }

    suspend fun upsertContextBlocks(blocks: List<ContextBlock>) {
        val entities = blocks.map { block ->
            val tokens = if (block.estimatedTokens > 0) block.estimatedTokens else estimateTokens(block.text)
            ContextBlockEntity.fromDomain(block.copy(estimatedTokens = tokens))
        }
        db.contextBlockDao().upsertAll(entities)
    }

    suspend fun toggleBlockEnabled(blockId: String): Boolean {
        val current = db.contextBlockDao().getById(blockId) ?: return false
        val next = !current.isEnabledInContext
        db.contextBlockDao().setEnabled(blockId, next)
        return next
    }

    suspend fun setBlockEnabled(blockId: String, enabled: Boolean) {
        db.contextBlockDao().setEnabled(blockId, enabled)
    }

    suspend fun toggleBlockPinned(blockId: String): Boolean {
        val current = db.contextBlockDao().getById(blockId) ?: return false
        val next = !current.isPinned
        db.contextBlockDao().setPinned(blockId, next)
        return next
    }

    suspend fun setBlockPinned(blockId: String, pinned: Boolean) {
        db.contextBlockDao().setPinned(blockId, pinned)
    }

    suspend fun updateBlockText(blockId: String, newText: String) {
        db.contextBlockDao().updateText(blockId, newText, estimateTokens(newText))
    }

    suspend fun deleteBlock(blockId: String) {
        db.contextBlockDao().deleteById(blockId)
    }

    suspend fun clearSessionBlocks(sessionId: String) {
        db.contextBlockDao().deleteBySession(sessionId)
    }

    /**
     * Stores an uncompressed tool output payload so Nano 4 context only holds a compact summary
     * referencing [refId] (e.g. `r1`, `#r1`), while Deck 05 Context Surgeon can inspect the full payload.
     */
    suspend fun storeFullToolPayload(
        sessionId: String,
        callId: String,
        toolName: String,
        fullPayloadText: String,
        refId: String = "r${payloadRefCounter.getAndIncrement()}_${UUID.randomUUID().toString().take(4)}"
    ): String {
        val cleanRef = refId.removePrefix("#")
        val entity = ToolPayloadEntity(
            refId = cleanRef,
            sessionId = sessionId,
            callId = callId,
            toolName = toolName,
            fullPayloadText = fullPayloadText,
            byteSize = fullPayloadText.toByteArray(Charsets.UTF_8).size,
            createdAtMs = System.currentTimeMillis()
        )
        db.toolPayloadDao().upsert(entity)
        return cleanRef
    }

    suspend fun getFullToolPayload(refId: String): String? {
        val cleanRef = refId.removePrefix("#")
        return db.toolPayloadDao().getByRefId(cleanRef)?.fullPayloadText
    }

    suspend fun getToolPayloadEntity(refId: String): ToolPayloadEntity? {
        val cleanRef = refId.removePrefix("#")
        return db.toolPayloadDao().getByRefId(cleanRef)
    }

    fun observeToolPayloads(sessionId: String): Flow<List<ToolPayloadEntity>> =
        db.toolPayloadDao().observeBySession(sessionId)

    // -------------------------------------------------------------------------
    // Execution DAG (Deck 02 OPS)
    // -------------------------------------------------------------------------

    fun observeDagNodes(sessionId: String): Flow<List<ExecutionDagNode>> =
        db.dagNodeDao().observeBySession(sessionId).map { list -> list.map { it.toDomain() } }

    suspend fun getDagNodes(sessionId: String): List<ExecutionDagNode> =
        db.dagNodeDao().getBySession(sessionId).map { it.toDomain() }

    suspend fun upsertDagNode(node: ExecutionDagNode) {
        db.dagNodeDao().upsert(DagNodeEntity.fromDomain(node))
    }

    suspend fun upsertDagNodes(nodes: List<ExecutionDagNode>) {
        db.dagNodeDao().upsertAll(nodes.map { DagNodeEntity.fromDomain(it) })
    }

    suspend fun clearDagForSession(sessionId: String) {
        db.dagNodeDao().deleteBySession(sessionId)
    }

    // -------------------------------------------------------------------------
    // MCP Server Configs (Deck 03 MSH)
    // -------------------------------------------------------------------------

    fun observeMcpServers(): Flow<List<McpServerConfigEntity>> =
        db.mcpServerConfigDao().observeAll()

    suspend fun getMcpServers(): List<McpServerConfigEntity> =
        db.mcpServerConfigDao().getAll()

    suspend fun upsertMcpServer(config: McpServerConfigEntity) {
        db.mcpServerConfigDao().upsert(config)
    }

    suspend fun setMcpServerEnabled(serverId: String, enabled: Boolean) {
        db.mcpServerConfigDao().setEnabled(serverId, enabled)
    }

    suspend fun updateMcpServerStatus(serverId: String, latencyMs: Long, status: String) {
        db.mcpServerConfigDao().updateStatus(serverId, latencyMs, status)
    }

    suspend fun deleteMcpServer(serverId: String) {
        db.mcpServerConfigDao().deleteById(serverId)
    }

    // -------------------------------------------------------------------------
    // Firewall Rules (Deck 06 SHD)
    // -------------------------------------------------------------------------

    fun observeFirewallRules(): Flow<List<FirewallRuleEntity>> =
        db.firewallRuleDao().observeAll()

    suspend fun getFirewallRules(): List<FirewallRuleEntity> =
        db.firewallRuleDao().getAll()

    suspend fun upsertFirewallRule(rule: FirewallRuleEntity) {
        db.firewallRuleDao().upsert(rule.copy(updatedAtMs = System.currentTimeMillis()))
    }

    suspend fun deleteFirewallRule(ruleId: String) {
        db.firewallRuleDao().deleteById(ruleId)
    }

    // -------------------------------------------------------------------------
    // Automation Triggers
    // -------------------------------------------------------------------------

    fun observeAutomationTriggers(): Flow<List<AutomationTriggerEntity>> =
        db.automationTriggerDao().observeAll()

    suspend fun getEnabledTriggers(): List<AutomationTriggerEntity> =
        db.automationTriggerDao().getEnabled()

    suspend fun getEnabledTriggersByType(triggerType: String): List<AutomationTriggerEntity> =
        db.automationTriggerDao().getEnabledByType(triggerType.uppercase())

    suspend fun upsertAutomationTrigger(trigger: AutomationTriggerEntity) {
        db.automationTriggerDao().upsert(trigger)
    }

    suspend fun setAutomationTriggerEnabled(triggerId: String, enabled: Boolean) {
        db.automationTriggerDao().setEnabled(triggerId, enabled)
    }

    suspend fun recordAutomationTriggerFired(triggerId: String, firedAtMs: Long = System.currentTimeMillis()) {
        db.automationTriggerDao().updateLastFired(triggerId, firedAtMs)
    }

    suspend fun deleteAutomationTrigger(triggerId: String) {
        db.automationTriggerDao().deleteById(triggerId)
    }

    // -------------------------------------------------------------------------
    // Hardware-Anchored Hash-Chained Audit Log (Deck 06 SHD, Finding §B8)
    // -------------------------------------------------------------------------

    fun observeAuditLog(limit: Int = 200): Flow<List<AuditLogEntity>> =
        db.auditLogDao().observeRecent(limit)

    suspend fun getLatestAuditHash(): String =
        db.auditLogDao().getLatest()?.entryHash ?: KeystoreVault.GENESIS_HASH

    suspend fun appendAuditEntry(
        sessionId: String,
        toolName: String,
        venue: ComputeVenue,
        actionTaken: String,
        argsRedactedSummary: String,
        timestampMs: Long = System.currentTimeMillis()
    ): AuditLogEntity = appendAuditEntry(
        sessionId = sessionId,
        toolName = toolName,
        venue = venue.name,
        actionTaken = actionTaken,
        argsRedactedSummary = argsRedactedSummary,
        timestampMs = timestampMs
    )

    suspend fun appendAuditEntry(
        sessionId: String,
        toolName: String,
        venue: String,
        actionTaken: String,
        argsRedactedSummary: String,
        timestampMs: Long = System.currentTimeMillis()
    ): AuditLogEntity = auditMutex.withLock {
        val latest = db.auditLogDao().getLatest()
        val prevHash = latest?.entryHash ?: KeystoreVault.GENESIS_HASH
        val canonical = canonicalAuditPayload(
            timestampMs = timestampMs,
            sessionId = sessionId,
            toolName = toolName,
            venue = venue,
            actionTaken = actionTaken,
            argsRedactedSummary = argsRedactedSummary,
            prevHash = prevHash
        )
        val entryHash = KeystoreVault.sha256Hex(canonical)
        val keystoreHmac = vault.hmacSha256(KeystoreVault.AUDIT_HMAC_KEY_ALIAS, entryHash)
        val draft = AuditLogEntity(
            seqId = 0L,
            timestampMs = timestampMs,
            sessionId = sessionId,
            toolName = toolName,
            venue = venue,
            actionTaken = actionTaken,
            argsRedactedSummary = argsRedactedSummary,
            prevHash = prevHash,
            entryHash = entryHash,
            keystoreHmac = keystoreHmac
        )
        val assignedSeqId = db.auditLogDao().insert(draft)
        val newCount = db.auditLogDao().count()
        vault.auditHeadHash = entryHash
        vault.auditHeadCount = newCount
        draft.copy(seqId = assignedSeqId)
    }

    /**
     * Verifies the complete audit log SHA-256 hash chain, per-row Android Keystore HMAC
     * anchor, and head-hash/count anchor (detects edits, deletions, full DB rewrites, and
     * tail truncation).
     */
    suspend fun verifyChain(): AuditVerificationResult = auditMutex.withLock {
        val entries = db.auditLogDao().getAllOrderedAsc()
        val expectedCount = vault.auditHeadCount
        val expectedHeadHash = vault.auditHeadHash

        if (entries.isEmpty()) {
            return@withLock if (expectedCount > 0) {
                AuditVerificationResult(
                    isValid = false,
                    totalEntries = 0,
                    brokenAtSeqId = 0L,
                    detail = "Audit table empty but Keystore anchor expects $expectedCount entries"
                )
            } else {
                AuditVerificationResult(
                    isValid = true,
                    totalEntries = 0,
                    brokenAtSeqId = null,
                    detail = "GENESIS INTACT"
                )
            }
        }

        var expectedPrev = KeystoreVault.GENESIS_HASH
        for (entry in entries) {
            if (entry.prevHash != expectedPrev) {
                return@withLock AuditVerificationResult(
                    isValid = false,
                    totalEntries = entries.size,
                    brokenAtSeqId = entry.seqId,
                    detail = "Chain break at #${entry.seqId}: prevHash mismatch"
                )
            }
            val recomputed = KeystoreVault.sha256Hex(
                canonicalAuditPayload(
                    timestampMs = entry.timestampMs,
                    sessionId = entry.sessionId,
                    toolName = entry.toolName,
                    venue = entry.venue,
                    actionTaken = entry.actionTaken,
                    argsRedactedSummary = entry.argsRedactedSummary,
                    prevHash = entry.prevHash
                )
            )
            if (recomputed != entry.entryHash) {
                return@withLock AuditVerificationResult(
                    isValid = false,
                    totalEntries = entries.size,
                    brokenAtSeqId = entry.seqId,
                    detail = "Payload tamper at #${entry.seqId}: entryHash mismatch"
                )
            }
            if (!vault.verifyHmacSha256(
                    KeystoreVault.AUDIT_HMAC_KEY_ALIAS,
                    entry.entryHash,
                    entry.keystoreHmac
                )
            ) {
                return@withLock AuditVerificationResult(
                    isValid = false,
                    totalEntries = entries.size,
                    brokenAtSeqId = entry.seqId,
                    detail = "Keystore HMAC verification failed at #${entry.seqId}"
                )
            }
            expectedPrev = entry.entryHash
        }

        val lastEntry = entries.last()
        if (expectedCount > 0 && (entries.size < expectedCount || expectedHeadHash != lastEntry.entryHash)) {
            return@withLock AuditVerificationResult(
                isValid = false,
                totalEntries = entries.size,
                brokenAtSeqId = lastEntry.seqId,
                detail = "Tail truncation or head anchor mismatch (db=${entries.size}, anchor=$expectedCount)"
            )
        }

        AuditVerificationResult(
            isValid = true,
            totalEntries = entries.size,
            brokenAtSeqId = null,
            detail = "CHAIN VERIFIED (${entries.size} ENTRIES)"
        )
    }

    // -------------------------------------------------------------------------
    // Initial Seeding
    // -------------------------------------------------------------------------

    suspend fun seedDefaultsIfEmpty() {
        ensureSession(DEFAULT_SESSION_ID, "PRIMARY // CMD")

        if (db.mcpServerConfigDao().count() == 0) {
            db.mcpServerConfigDao().upsertAll(
                listOf(
                    McpServerConfigEntity(
                        serverId = "native-phone-pack",
                        name = "L1 Native Phone Pack",
                        layer = McpLayerSource.NATIVE_PHONE_PACK.name,
                        endpointUrl = "inproc://native-phone-pack",
                        authHeaderKey = "",
                        enabled = true,
                        lastLatencyMs = 0L,
                        lastStatus = "ONLINE"
                    ),
                    McpServerConfigEntity(
                        serverId = "android-app-functions",
                        name = "L2 Android AppFunctions",
                        layer = McpLayerSource.ANDROID_APP_FUNCTIONS.name,
                        endpointUrl = "binder://appfunctions",
                        authHeaderKey = "",
                        enabled = true,
                        lastLatencyMs = 0L,
                        lastStatus = "DISCOVER"
                    ),
                    McpServerConfigEntity(
                        serverId = "omalauncher-arch-bridge",
                        name = "L3 Omalauncher Arch Proot",
                        layer = McpLayerSource.OMA_ARCH_PROOT_BRIDGE.name,
                        endpointUrl = "http://127.0.0.1:8766",
                        authHeaderKey = "X-Nexus-Signature",
                        enabled = true,
                        lastLatencyMs = 0L,
                        lastStatus = "STANDBY"
                    ),
                    McpServerConfigEntity(
                        serverId = "reverse-phone-mcp",
                        name = "L5 Reverse Phone MCP",
                        layer = McpLayerSource.REVERSE_SERVER_META.name,
                        endpointUrl = "http://127.0.0.1:8765/mcp",
                        authHeaderKey = "Authorization",
                        enabled = true,
                        lastLatencyMs = 0L,
                        lastStatus = "ARMED"
                    )
                )
            )
        }

        if (db.automationTriggerDao().count() == 0) {
            db.automationTriggerDao().upsertAll(
                listOf(
                    AutomationTriggerEntity(
                        triggerId = "trg_morning_health",
                        name = "Morning Health Brief",
                        triggerType = "CRON",
                        filterPattern = "",
                        cronExpr = "0 7 * * *",
                        promptTemplate = "Run health-daily-brief skill and summarize sleep, steps, and recovery posture.",
                        enabled = false,
                        lastFiredMs = 0L
                    ),
                    AutomationTriggerEntity(
                        triggerId = "trg_notif_priority",
                        name = "Priority Notification Triage",
                        triggerType = "NOTIFICATION",
                        filterPattern = "otp|urgent|alert|server down",
                        cronExpr = "",
                        promptTemplate = "Summarize the incoming untrusted notification and suggest safe next actions without executing mutations.",
                        enabled = false,
                        lastFiredMs = 0L
                    ),
                    AutomationTriggerEntity(
                        triggerId = "trg_charging_ops",
                        name = "Dock Charging Sync",
                        triggerType = "CHARGING",
                        filterPattern = "AC",
                        cronExpr = "",
                        promptTemplate = "Run pixel-ops-triage check and verify Omalauncher Arch bridge status.",
                        enabled = false,
                        lastFiredMs = 0L
                    )
                )
            )
        }
    }

    private fun canonicalAuditPayload(
        timestampMs: Long,
        sessionId: String,
        toolName: String,
        venue: String,
        actionTaken: String,
        argsRedactedSummary: String,
        prevHash: String
    ): String = "$timestampMs|$sessionId|$toolName|$venue|$actionTaken|$argsRedactedSummary|$prevHash"

    companion object {
        const val DEFAULT_SESSION_ID = "default"

        fun estimateTokens(text: String): Int {
            if (text.isEmpty()) return 0
            return ((text.length + 3) / 4).coerceAtLeast(1)
        }

        fun create(
            context: Context,
            vault: KeystoreVault = KeystoreVault(context)
        ): NexusRepository = NexusRepository(
            db = NexusDatabase.getInstance(context),
            vault = vault
        )
    }
}
