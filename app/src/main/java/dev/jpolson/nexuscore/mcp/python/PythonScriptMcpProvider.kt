package dev.jpolson.nexuscore.mcp.python

import dev.jpolson.nexuscore.core.contract.McpLayerSource
import dev.jpolson.nexuscore.core.contract.McpToolCall
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import dev.jpolson.nexuscore.core.contract.McpToolProvider
import dev.jpolson.nexuscore.core.contract.McpToolResult

/**
 * MCP provider that turns catalogued Python scripts into mesh tools.
 * CognitiveOrchestrator still firewalls every call before [invokeTool].
 */
class PythonScriptMcpProvider(
    private val catalogLoader: () -> PythonToolCatalog,
    private val executor: PythonExecutor
) : McpToolProvider {
    override val providerId: String = PythonToolCatalog.SERVER_ID
    override val displayName: String = "Python Script Tools"
    override val layer: McpLayerSource = McpLayerSource.NATIVE_PHONE_PACK

    override suspend fun listTools(): List<McpToolDefinition> =
        catalogLoader().toToolDefinitions()

    override suspend fun invokeTool(call: McpToolCall): McpToolResult {
        val started = System.currentTimeMillis()
        val catalog = catalogLoader()
        val tool = catalog.find(call.toolName)
            ?: return McpToolResult(
                callId = call.callId,
                toolName = call.toolName,
                isError = true,
                contentText = "Unknown Python tool '${call.toolName}'",
                latencyMs = System.currentTimeMillis() - started
            )
        val result = executor.run(
            scriptFile = tool.scriptFile,
            argsJson = call.arguments.toString(),
            timeoutMs = tool.manifest.timeoutMs
        )
        val body = buildString {
            if (result.stdout.isNotBlank()) append(result.stdout.trim())
            if (result.stderr.isNotBlank()) {
                if (isNotEmpty()) append('\n')
                append("STDERR: ").append(result.stderr.trim())
            }
            if (isEmpty()) append(if (result.isError) "Python tool failed" else "(empty output)")
            append("\n[runtime=").append(result.runtime).append("]")
        }
        return McpToolResult(
            callId = call.callId,
            toolName = call.toolName,
            isError = result.isError,
            contentText = body,
            latencyMs = System.currentTimeMillis() - started
        )
    }
}
