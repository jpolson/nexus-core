package dev.jpolson.nexuscore

import dev.jpolson.nexuscore.core.contract.McpLayerSource
import dev.jpolson.nexuscore.core.contract.McpToolCall
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import dev.jpolson.nexuscore.core.contract.McpToolProvider
import dev.jpolson.nexuscore.core.contract.McpToolResult
import dev.jpolson.nexuscore.mcp.UnifiedMcpMesh
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedMcpMeshBudgetTest {

    @Test
    fun clampKeepsNanoAtEightAndAllowsCloudSixteen() {
        assertEquals(8, UnifiedMcpMesh.clampToolBudget(8))
        assertEquals(2, UnifiedMcpMesh.clampToolBudget(2))
        assertEquals(16, UnifiedMcpMesh.clampToolBudget(16))
        assertEquals(16, UnifiedMcpMesh.clampToolBudget(32))
        assertEquals(2, UnifiedMcpMesh.clampToolBudget(1))
    }

    @Test
    fun cloudPromptSelectionCanExceedNanoCap() = runBlocking {
        val mesh = UnifiedMcpMesh()
        mesh.registerProvider(object : McpToolProvider {
            override val providerId: String = "budget_fake"
            override val displayName: String = "Budget Fake"
            override val layer: McpLayerSource = McpLayerSource.NATIVE_PHONE_PACK
            override suspend fun listTools(): List<McpToolDefinition> =
                (1..20).map { i ->
                    McpToolDefinition(
                        id = "fake.tool_$i",
                        name = "tool_$i",
                        title = "Tool $i",
                        description = "Budget test tool $i",
                        layer = McpLayerSource.NATIVE_PHONE_PACK,
                        serverId = "budget_fake",
                        category = "system"
                    )
                } + listOf(
                    McpToolDefinition(
                        id = "meta.tool_search",
                        name = "tool_search",
                        title = "Search",
                        description = "Search tools",
                        layer = McpLayerSource.REVERSE_SERVER_META,
                        serverId = "budget_fake",
                        category = "meta"
                    ),
                    McpToolDefinition(
                        id = "meta.escalate",
                        name = "escalate_to_cloud_model",
                        title = "Escalate",
                        description = "Escalate to cloud",
                        layer = McpLayerSource.REVERSE_SERVER_META,
                        serverId = "budget_fake",
                        category = "meta"
                    )
                )

            override suspend fun invokeTool(call: McpToolCall): McpToolResult =
                McpToolResult(call.callId, call.toolName, contentText = "ok")
        })
        mesh.refreshAllTools()

        val nano = mesh.selectToolsForPrompt("open camera", maxTools = 8)
        val cloud = mesh.selectToolsForPrompt("open camera", maxTools = 16)
        assertTrue(nano.size <= UnifiedMcpMesh.MAX_NANO_BUDGET)
        assertTrue(cloud.size <= UnifiedMcpMesh.MAX_CLOUD_BUDGET)
        assertTrue(cloud.size > nano.size)
    }
}
