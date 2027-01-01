package dev.jpolson.nexuscore

import dev.jpolson.nexuscore.core.contract.ContextBlock
import dev.jpolson.nexuscore.core.contract.ContextBlockRole
import dev.jpolson.nexuscore.core.contract.McpLayerSource
import dev.jpolson.nexuscore.core.contract.McpParameterSpec
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import dev.jpolson.nexuscore.core.contract.RiskTier
import dev.jpolson.nexuscore.core.firewall.PiiRedactor
import dev.jpolson.nexuscore.core.memory.HashedVectorEmbedder
import dev.jpolson.nexuscore.engine.aicore.TokenBudgetManager
import dev.jpolson.nexuscore.engine.aicore.ToolSchemaMapper
import dev.jpolson.nexuscore.ui.decks.PureQrMatrix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NexusCoreSecurityAndBudgetTest {

    @Test
    fun piiRedactor_roundTripsSecretsEmailsPhonesAndTailscaleIps() {
        val raw = "Send SMS to +1 (415) 555-0199 and email justin@example.com from 100.84.12.9 using AIzaSyD1234567890abcdefghijklmnopqrstuv on 127.0.0.1"
        val bundle = PiiRedactor.redact(raw)

        assertFalse(bundle.redactedText.contains("415"))
        assertFalse(bundle.redactedText.contains("justin@example.com"))
        assertFalse(bundle.redactedText.contains("100.84.12.9"))
        assertFalse(bundle.redactedText.contains("AIzaSyD"))
        // Loopback 127.0.0.1 must stay intact for local diagnostics
        assertTrue(bundle.redactedText.contains("127.0.0.1"))

        val rehydrated = PiiRedactor.rehydrate(bundle.redactedText, bundle.tokenMap)
        assertEquals(raw, rehydrated)
    }

    @Test
    fun tokenBudgetManager_enforcesNano4kBudgetAndStripsVolatilePrefix() {
        val mgr = TokenBudgetManager()
        val tools = (1..12).map { i ->
            McpToolDefinition(
                id = "phone.tool_$i",
                name = "tool_$i",
                title = "Tool $i",
                description = "Compact phone tool $i",
                layer = McpLayerSource.NATIVE_PHONE_PACK,
                serverId = "native_phone",
                category = "system",
                riskTier = RiskTier.READ_ONLY,
                parameters = listOf(
                    McpParameterSpec("query", "string", "query", required = true)
                )
            )
        }
        val mapped = ToolSchemaMapper.selectAndSortCompact(tools, maxTools = 8)
        assertEquals(8, mapped.size)
        assertEquals(mapped.map { it.name }.sorted(), mapped.map { it.name })

        val blocks = (1..40).map { idx ->
            ContextBlock(
                blockId = "b_$idx",
                sessionId = "default",
                role = if (idx % 2 == 0) ContextBlockRole.TOOL_RESULT else ContextBlockRole.USER,
                text = "Result block #$idx: " + "telemetry ".repeat(80),
                estimatedTokens = 220
            )
        }
        val plan = mgr.applyBudget(
            rawSystemPrompt = "You are NEXUS. Current time: 2027-01-01T11:36:00Z",
            tools = mapped,
            memorySnippet = "Operator uses Omalauncher + proot Arch Linux on Pixel 11.",
            blocks = blocks,
            tokenLimit = 4096
        )
        assertTrue(plan.estimatedInputTokens <= plan.budget.maxInputTokens)
        assertTrue(plan.evictedBlockCount > 0)
        assertFalse(plan.systemPrompt.contains("2027-01-01T11:36:00Z"))
    }

    @Test
    fun hashedVectorEmbedder_producesNormalized128DimCosineRanking() {
        val q = HashedVectorEmbedder.embed("Omalauncher Arch Linux proot bridge port 8766")
        val match = HashedVectorEmbedder.embed("Arch Linux proot daemon running on localhost 8766 in Omalauncher")
        val unrelated = HashedVectorEmbedder.embed("Heart rate sleep session resting bpm steps")

        assertEquals(128, q.size)
        val simMatch = HashedVectorEmbedder.cosineSimilarity(q, match)
        val simUnrelated = HashedVectorEmbedder.cosineSimilarity(q, unrelated)
        assertTrue("Expected match ($simMatch) > unrelated ($simUnrelated)", simMatch > simUnrelated)
    }

    @Test
    fun pureQrMatrix_encodesReverseMcpEndpointToValidQrGrid() {
        val qr = PureQrMatrix.encode("http://127.0.0.1:8765/mcp")
        assertNotNull(qr)
        assertTrue(qr.size >= 21)
        assertTrue(qr[0][0])
        assertTrue(qr[6][6])
    }
}
