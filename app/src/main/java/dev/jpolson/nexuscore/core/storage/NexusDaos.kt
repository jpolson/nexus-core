package dev.jpolson.nexuscore.core.storage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface SessionDao {
    @Query("SELECT * FROM sessions ORDER BY updatedAtMs DESC")
    fun observeAll(): Flow<List<SessionEntity>>

    @Query("SELECT * FROM sessions WHERE sessionId = :sessionId LIMIT 1")
    fun observeById(sessionId: String): Flow<SessionEntity?>

    @Query("SELECT * FROM sessions WHERE sessionId = :sessionId LIMIT 1")
    suspend fun getById(sessionId: String): SessionEntity?

    @Upsert
    suspend fun upsert(session: SessionEntity)

    @Query("UPDATE sessions SET isTainted = :isTainted, taintSource = :taintSource, updatedAtMs = :updatedAtMs WHERE sessionId = :sessionId")
    suspend fun updateTaint(sessionId: String, isTainted: Boolean, taintSource: String?, updatedAtMs: Long)

    @Query("UPDATE sessions SET routingMode = :routingMode, updatedAtMs = :updatedAtMs WHERE sessionId = :sessionId")
    suspend fun updateRoutingMode(sessionId: String, routingMode: String, updatedAtMs: Long)

    @Query("UPDATE sessions SET systemPrompt = :systemPrompt, updatedAtMs = :updatedAtMs WHERE sessionId = :sessionId")
    suspend fun updateSystemPrompt(sessionId: String, systemPrompt: String, updatedAtMs: Long)

    @Query("UPDATE sessions SET samplingJson = :samplingJson, updatedAtMs = :updatedAtMs WHERE sessionId = :sessionId")
    suspend fun updateSamplingJson(sessionId: String, samplingJson: String, updatedAtMs: Long)

    @Query("UPDATE sessions SET title = :title, updatedAtMs = :updatedAtMs WHERE sessionId = :sessionId")
    suspend fun updateTitle(sessionId: String, title: String, updatedAtMs: Long)

    @Query("DELETE FROM sessions WHERE sessionId = :sessionId")
    suspend fun deleteById(sessionId: String)
}

@Dao
interface ContextBlockDao {
    @Query("SELECT * FROM context_blocks WHERE sessionId = :sessionId ORDER BY createdAtMs ASC")
    fun observeBySession(sessionId: String): Flow<List<ContextBlockEntity>>

    @Query("SELECT * FROM context_blocks WHERE sessionId = :sessionId ORDER BY createdAtMs ASC")
    suspend fun getBySession(sessionId: String): List<ContextBlockEntity>

    @Query("SELECT * FROM context_blocks WHERE blockId = :blockId LIMIT 1")
    suspend fun getById(blockId: String): ContextBlockEntity?

    @Upsert
    suspend fun upsert(block: ContextBlockEntity)

    @Upsert
    suspend fun upsertAll(blocks: List<ContextBlockEntity>)

    @Query("UPDATE context_blocks SET isEnabledInContext = :enabled WHERE blockId = :blockId")
    suspend fun setEnabled(blockId: String, enabled: Boolean)

    @Query("UPDATE context_blocks SET isPinned = :pinned WHERE blockId = :blockId")
    suspend fun setPinned(blockId: String, pinned: Boolean)

    @Query("UPDATE context_blocks SET text = :newText, estimatedTokens = :estimatedTokens WHERE blockId = :blockId")
    suspend fun updateText(blockId: String, newText: String, estimatedTokens: Int)

    @Query("DELETE FROM context_blocks WHERE blockId = :blockId")
    suspend fun deleteById(blockId: String)

    @Query("DELETE FROM context_blocks WHERE sessionId = :sessionId")
    suspend fun deleteBySession(sessionId: String)
}

@Dao
interface ToolPayloadDao {
    @Query("SELECT * FROM tool_payloads WHERE refId = :refId LIMIT 1")
    suspend fun getByRefId(refId: String): ToolPayloadEntity?

    @Query("SELECT * FROM tool_payloads WHERE sessionId = :sessionId ORDER BY createdAtMs DESC")
    fun observeBySession(sessionId: String): Flow<List<ToolPayloadEntity>>

    @Upsert
    suspend fun upsert(payload: ToolPayloadEntity)

    @Query("DELETE FROM tool_payloads WHERE sessionId = :sessionId")
    suspend fun deleteBySession(sessionId: String)
}

@Dao
interface DagNodeDao {
    @Query("SELECT * FROM dag_nodes WHERE sessionId = :sessionId ORDER BY startedAtMs ASC")
    fun observeBySession(sessionId: String): Flow<List<DagNodeEntity>>

    @Query("SELECT * FROM dag_nodes WHERE sessionId = :sessionId ORDER BY startedAtMs ASC")
    suspend fun getBySession(sessionId: String): List<DagNodeEntity>

    @Upsert
    suspend fun upsert(node: DagNodeEntity)

    @Upsert
    suspend fun upsertAll(nodes: List<DagNodeEntity>)

    @Query("DELETE FROM dag_nodes WHERE sessionId = :sessionId")
    suspend fun deleteBySession(sessionId: String)
}

@Dao
interface McpServerConfigDao {
    @Query("SELECT * FROM mcp_server_configs ORDER BY layer ASC, name ASC")
    fun observeAll(): Flow<List<McpServerConfigEntity>>

    @Query("SELECT * FROM mcp_server_configs ORDER BY layer ASC, name ASC")
    suspend fun getAll(): List<McpServerConfigEntity>

    @Query("SELECT * FROM mcp_server_configs WHERE serverId = :serverId LIMIT 1")
    suspend fun getById(serverId: String): McpServerConfigEntity?

    @Query("SELECT COUNT(*) FROM mcp_server_configs")
    suspend fun count(): Int

    @Upsert
    suspend fun upsert(config: McpServerConfigEntity)

    @Upsert
    suspend fun upsertAll(configs: List<McpServerConfigEntity>)

    @Query("UPDATE mcp_server_configs SET enabled = :enabled WHERE serverId = :serverId")
    suspend fun setEnabled(serverId: String, enabled: Boolean)

    @Query("UPDATE mcp_server_configs SET lastLatencyMs = :latencyMs, lastStatus = :status WHERE serverId = :serverId")
    suspend fun updateStatus(serverId: String, latencyMs: Long, status: String)

    @Query("DELETE FROM mcp_server_configs WHERE serverId = :serverId")
    suspend fun deleteById(serverId: String)
}

@Dao
interface FirewallRuleDao {
    @Query("SELECT * FROM firewall_rules ORDER BY updatedAtMs DESC")
    fun observeAll(): Flow<List<FirewallRuleEntity>>

    @Query("SELECT * FROM firewall_rules ORDER BY updatedAtMs DESC")
    suspend fun getAll(): List<FirewallRuleEntity>

    @Upsert
    suspend fun upsert(rule: FirewallRuleEntity)

    @Query("DELETE FROM firewall_rules WHERE ruleId = :ruleId")
    suspend fun deleteById(ruleId: String)
}

@Dao
interface AutomationTriggerDao {
    @Query("SELECT * FROM automation_triggers ORDER BY triggerType ASC, name ASC")
    fun observeAll(): Flow<List<AutomationTriggerEntity>>

    @Query("SELECT * FROM automation_triggers WHERE enabled = 1")
    suspend fun getEnabled(): List<AutomationTriggerEntity>

    @Query("SELECT * FROM automation_triggers WHERE triggerType = :type AND enabled = 1")
    suspend fun getEnabledByType(type: String): List<AutomationTriggerEntity>

    @Query("SELECT COUNT(*) FROM automation_triggers")
    suspend fun count(): Int

    @Upsert
    suspend fun upsert(trigger: AutomationTriggerEntity)

    @Upsert
    suspend fun upsertAll(triggers: List<AutomationTriggerEntity>)

    @Query("UPDATE automation_triggers SET enabled = :enabled WHERE triggerId = :triggerId")
    suspend fun setEnabled(triggerId: String, enabled: Boolean)

    @Query("UPDATE automation_triggers SET lastFiredMs = :firedAtMs WHERE triggerId = :triggerId")
    suspend fun updateLastFired(triggerId: String, firedAtMs: Long)

    @Query("DELETE FROM automation_triggers WHERE triggerId = :triggerId")
    suspend fun deleteById(triggerId: String)
}

@Dao
interface AuditLogDao {
    @Query("SELECT * FROM audit_log ORDER BY seqId DESC LIMIT :limit")
    fun observeRecent(limit: Int = 200): Flow<List<AuditLogEntity>>

    @Query("SELECT * FROM audit_log ORDER BY seqId ASC")
    suspend fun getAllOrderedAsc(): List<AuditLogEntity>

    @Query("SELECT * FROM audit_log ORDER BY seqId DESC LIMIT 1")
    suspend fun getLatest(): AuditLogEntity?

    @Query("SELECT COUNT(*) FROM audit_log")
    suspend fun count(): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entry: AuditLogEntity): Long
}

@Dao
interface MemoryDao {
    @Query("SELECT * FROM memory_nodes ORDER BY importance DESC, accessCount DESC")
    fun observeAllNodes(): Flow<List<MemoryNodeEntity>>

    @Query("SELECT * FROM memory_nodes ORDER BY importance DESC, accessCount DESC")
    suspend fun getAllNodes(): List<MemoryNodeEntity>

    @Query("SELECT * FROM memory_nodes WHERE nodeId = :nodeId LIMIT 1")
    suspend fun getNodeById(nodeId: String): MemoryNodeEntity?

    @Query("SELECT * FROM memory_nodes WHERE label LIKE '%' || :term || '%' OR content LIKE '%' || :term || '%' LIMIT :limit")
    suspend fun searchNodesLike(term: String, limit: Int = 64): List<MemoryNodeEntity>

    @Query("SELECT COUNT(*) FROM memory_nodes")
    suspend fun countNodes(): Int

    @Upsert
    suspend fun upsertNode(node: MemoryNodeEntity)

    @Upsert
    suspend fun upsertNodes(nodes: List<MemoryNodeEntity>)

    @Query("UPDATE memory_nodes SET accessCount = accessCount + 1 WHERE nodeId = :nodeId")
    suspend fun incrementAccessCount(nodeId: String)

    @Query("DELETE FROM memory_nodes WHERE nodeId = :nodeId")
    suspend fun deleteNodeById(nodeId: String)

    @Query("SELECT * FROM memory_edges")
    fun observeAllEdges(): Flow<List<MemoryEdgeEntity>>

    @Query("SELECT * FROM memory_edges")
    suspend fun getAllEdges(): List<MemoryEdgeEntity>

    @Upsert
    suspend fun upsertEdge(edge: MemoryEdgeEntity)

    @Upsert
    suspend fun upsertEdges(edges: List<MemoryEdgeEntity>)

    @Query("DELETE FROM memory_edges WHERE fromNodeId = :nodeId OR toNodeId = :nodeId")
    suspend fun deleteEdgesForNode(nodeId: String)

    @Query("DELETE FROM memory_edges WHERE edgeId = :edgeId")
    suspend fun deleteEdgeById(edgeId: String)
}
