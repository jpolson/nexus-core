package dev.jpolson.nexuscore.mcp

import dev.jpolson.nexuscore.bridge.omalauncher.OmaArchProotBridge
import dev.jpolson.nexuscore.core.contract.McpLayerSource
import dev.jpolson.nexuscore.core.contract.McpMeshRegistry
import dev.jpolson.nexuscore.core.contract.McpParameterSpec
import dev.jpolson.nexuscore.core.contract.McpToolCall
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import dev.jpolson.nexuscore.core.contract.McpToolProvider
import dev.jpolson.nexuscore.core.contract.McpToolResult
import dev.jpolson.nexuscore.core.contract.RiskTier
import dev.jpolson.nexuscore.mcp.reverseserver.ReverseServerState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class LayerTelemetry(
    val layer: McpLayerSource,
    val providerCount: Int = 0,
    val toolCount: Int = 0,
    val status: String = "STANDBY",
    val lastLatencyMs: Long? = null,
    val latencyHistoryMs: List<Float> = emptyList(),
    val errorCount: Int = 0,
    val lastDiagnostic: String = ""
)

data class ProviderTelemetry(
    val providerId: String,
    val displayName: String,
    val layer: McpLayerSource,
    val enabled: Boolean = true,
    val status: String = "STANDBY",
    val toolCount: Int = 0,
    val lastLatencyMs: Long? = null,
    val latencyHistoryMs: List<Float> = emptyList(),
    val diagnosticNote: String = ""
)

/**
 * Layer 3 [McpToolProvider] exposing Omalauncher proot Arch Linux bridge tools directly
 * so Layer 3 appears as a live independent MCP layer on the MSH patch-bay oscilloscope.
 */
class OmaArchMcpProvider(
    private val bridge: OmaArchProotBridge
) : McpToolProvider {

    override val providerId: String = "oma_arch_proot"
    override val displayName: String = "Omalauncher Arch Proot (L3)"
    override val layer: McpLayerSource = McpLayerSource.OMA_ARCH_PROOT_BRIDGE

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    override suspend fun listTools(): List<McpToolDefinition> = listOf(
        McpToolDefinition(
            id = "arch:ping",
            name = "arch_ping",
            title = "Arch Ping",
            description = "Check Omalauncher proot Arch daemon health.",
            layer = McpLayerSource.OMA_ARCH_PROOT_BRIDGE,
            serverId = providerId,
            category = "arch_linux",
            riskTier = RiskTier.READ_ONLY
        ),
        McpToolDefinition(
            id = "arch:exec",
            name = "arch_exec",
            title = "Arch Bash",
            description = "Run signed bash command inside Arch proot.",
            layer = McpLayerSource.OMA_ARCH_PROOT_BRIDGE,
            serverId = providerId,
            category = "arch_linux",
            riskTier = RiskTier.PRIVILEGED_SHELL_OR_UI,
            parameters = listOf(
                McpParameterSpec("command", "string", "Bash command", required = true)
            )
        ),
        McpToolDefinition(
            id = "arch:stdio_call",
            name = "arch_stdio_call",
            title = "Arch Stdio MCP",
            description = "Proxy a tool call to an Arch stdio MCP server.",
            layer = McpLayerSource.OMA_ARCH_PROOT_BRIDGE,
            serverId = providerId,
            category = "arch_linux",
            riskTier = RiskTier.PRIVILEGED_SHELL_OR_UI,
            parameters = listOf(
                McpParameterSpec("serverCommand", "string", "Stdio server cmd", required = true),
                McpParameterSpec("toolName", "string", "MCP tool name", required = true),
                McpParameterSpec("argsJson", "string", "JSON arguments")
            )
        )
    )

    override suspend fun invokeTool(call: McpToolCall): McpToolResult {
        val started = System.currentTimeMillis()
        val args = call.arguments
        return when (call.toolName) {
            "arch_ping" -> {
                val res = bridge.ping()
                res.fold(
                    onSuccess = { st ->
                        McpToolResult(call.callId, call.toolName, false, "ONLINE: ${st.kernelInfo}", latencyMs = System.currentTimeMillis() - started)
                    },
                    onFailure = { err ->
                        McpToolResult(call.callId, call.toolName, true, "OFFLINE: ${err.message}", latencyMs = System.currentTimeMillis() - started)
                    }
                )
            }
            "arch_exec" -> {
                val cmd = args["command"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val res = bridge.execBash(cmd)
                McpToolResult(
                    callId = call.callId,
                    toolName = call.toolName,
                    isError = res.isError,
                    contentText = (res.stdout + if (res.stderr.isNotBlank()) "\nSTDERR: ${res.stderr}" else "").trim(),
                    latencyMs = res.latencyMs
                )
            }
            "arch_stdio_call" -> {
                val srv = args["serverCommand"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val tool = args["toolName"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val rawArgs = args["argsJson"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val parsed = if (rawArgs.isNotBlank()) {
                    runCatching { json.parseToJsonElement(rawArgs) }.getOrNull()
                } else null
                val res = if (parsed != null) {
                    bridge.callStdioMcp(srv, tool, parsed)
                } else {
                    bridge.callStdioMcp(srv, tool)
                }
                McpToolResult(
                    callId = call.callId,
                    toolName = call.toolName,
                    isError = res.isError,
                    contentText = (res.stdout + if (res.stderr.isNotBlank()) "\nSTDERR: ${res.stderr}" else "").trim(),
                    latencyMs = res.latencyMs
                )
            }
            else -> McpToolResult(call.callId, call.toolName, true, "Unknown Arch tool ${call.toolName}")
        }
    }
}

/**
 * Layer 5 [McpToolProvider] exposing Reverse Phone MCP Server introspection to the mesh.
 */
class ReverseServerMetaMcpProvider(
    private val serverStateProvider: () -> ReverseServerState
) : McpToolProvider {
    override val providerId: String = "reverse_mcp_server"
    override val displayName: String = "Reverse Phone MCP (:8765)"
    override val layer: McpLayerSource = McpLayerSource.REVERSE_SERVER_META

    override suspend fun listTools(): List<McpToolDefinition> = listOf(
        McpToolDefinition(
            id = "reverse:status",
            name = "reverse_mcp_status",
            title = "Reverse MCP Status",
            description = "Inspect on-device Reverse Phone MCP HTTP server telemetry.",
            layer = McpLayerSource.REVERSE_SERVER_META,
            serverId = providerId,
            category = "mesh_meta",
            riskTier = RiskTier.READ_ONLY
        )
    )

    override suspend fun invokeTool(call: McpToolCall): McpToolResult {
        val started = System.currentTimeMillis()
        val st = serverStateProvider()
        val text = "REVERSE_MCP running=${st.isRunning} bind=${st.bindHost}:${st.port} " +
            "lan=${st.lanEnabled} reqs=${st.requestsServed} sessions=${st.activeSessions} note=${st.lastRequestNote}"
        return McpToolResult(
            callId = call.callId,
            toolName = call.toolName,
            isError = false,
            contentText = text,
            structuredJson = JsonPrimitive(text),
            latencyMs = System.currentTimeMillis() - started
        )
    }
}

/**
 * Central 5-Layer Unified MCP Mesh Registry ([McpMeshRegistry]).
 *
 * Aggregates:
 * - Layer 1: Native Phone Pack (16 compact macro-tools wrapping 45+ Android APIs)
 * - Layer 2: Android 17 AppFunctions (`AppFunctionsMcpBridge`)
 * - Layer 3: Omalauncher proot Arch Linux Bridge (`OmaArchMcpProvider`)
 * - Layer 4: Remote Streamable-HTTP / SSE MCP Servers (`RemoteServerMcpProvider`)
 * - Layer 5: Reverse Phone MCP Server Meta (`ReverseServerMetaMcpProvider`)
 *
 * Implements §B6 2-stage domain routing (`selectToolsForPrompt`) keeping <= 8 tools per Nano turn
 * sorted deterministically by name for Prefix Cache stability, and records rolling per-layer latency
 * telemetry for the Deck 03 MSH oscilloscope UI.
 */
class UnifiedMcpMesh : McpMeshRegistry {

    private val providers = ConcurrentHashMap<String, McpToolProvider>()
    private val disabledProviderIds = ConcurrentHashMap.newKeySet<String>()
    private val toolToProviderId = ConcurrentHashMap<String, String>()

    private val _toolsFlow = MutableStateFlow<List<McpToolDefinition>>(emptyList())
    override val toolsFlow: StateFlow<List<McpToolDefinition>> = _toolsFlow.asStateFlow()

    private val _layerTelemetryFlow = MutableStateFlow(initialLayerMap())
    val layerTelemetryFlow: StateFlow<Map<McpLayerSource, LayerTelemetry>> = _layerTelemetryFlow.asStateFlow()

    private val _providerTelemetryFlow = MutableStateFlow<List<ProviderTelemetry>>(emptyList())
    val providerTelemetryFlow: StateFlow<List<ProviderTelemetry>> = _providerTelemetryFlow.asStateFlow()

    private val providerTelemetryMap = ConcurrentHashMap<String, ProviderTelemetry>()

    override fun registerProvider(provider: McpToolProvider) {
        providers[provider.providerId] = provider
        providerTelemetryMap.putIfAbsent(
            provider.providerId,
            ProviderTelemetry(
                providerId = provider.providerId,
                displayName = provider.displayName,
                layer = provider.layer,
                enabled = provider.providerId !in disabledProviderIds,
                status = "REGISTERED"
            )
        )
        recomputeTelemetrySnapshots()
    }

    override fun unregisterProvider(providerId: String) {
        providers.remove(providerId)
        providerTelemetryMap.remove(providerId)
        disabledProviderIds.remove(providerId)
        recomputeTelemetrySnapshots()
    }

    fun setProviderEnabled(providerId: String, enabled: Boolean) {
        if (enabled) disabledProviderIds.remove(providerId) else disabledProviderIds.add(providerId)
        providerTelemetryMap[providerId]?.let { cur ->
            providerTelemetryMap[providerId] = cur.copy(
                enabled = enabled,
                status = if (enabled) "STANDBY" else "DISABLED"
            )
        }
        recomputeTelemetrySnapshots()
    }

    override suspend fun refreshAllTools(): List<McpToolDefinition> {
        val aggregated = mutableListOf<McpToolDefinition>()
        toolToProviderId.clear()

        for ((id, provider) in providers) {
            val enabled = id !in disabledProviderIds
            val started = System.currentTimeMillis()
            if (!enabled) {
                providerTelemetryMap[id] = ProviderTelemetry(
                    providerId = id,
                    displayName = provider.displayName,
                    layer = provider.layer,
                    enabled = false,
                    status = "DISABLED",
                    toolCount = 0,
                    lastLatencyMs = providerTelemetryMap[id]?.lastLatencyMs,
                    latencyHistoryMs = providerTelemetryMap[id]?.latencyHistoryMs.orEmpty()
                )
                continue
            }

            val result = runCatching { provider.listTools() }
            val latency = (System.currentTimeMillis() - started).coerceAtLeast(1L)
            result.fold(
                onSuccess = { list ->
                    for (tool in list) {
                        val effectiveTool = tool.copy(enabled = tool.enabled && enabled)
                        aggregated.add(effectiveTool)
                        toolToProviderId[effectiveTool.name] = id
                    }
                    val prevHist = providerTelemetryMap[id]?.latencyHistoryMs.orEmpty()
                    val nextHist = (prevHist + latency.toFloat()).takeLast(MAX_LATENCY_SAMPLES)
                    providerTelemetryMap[id] = ProviderTelemetry(
                        providerId = id,
                        displayName = provider.displayName,
                        layer = provider.layer,
                        enabled = true,
                        status = if (list.isNotEmpty()) "ONLINE" else "STANDBY",
                        toolCount = list.size,
                        lastLatencyMs = latency,
                        latencyHistoryMs = nextHist,
                        diagnosticNote = "${list.size} tools (${latency}ms)"
                    )
                    recordLayerSample(provider.layer, latency, isError = false, diagnostic = "refreshed ${list.size} tools")
                },
                onFailure = { err ->
                    providerTelemetryMap[id] = ProviderTelemetry(
                        providerId = id,
                        displayName = provider.displayName,
                        layer = provider.layer,
                        enabled = true,
                        status = "DEGRADED",
                        toolCount = 0,
                        lastLatencyMs = latency,
                        latencyHistoryMs = (providerTelemetryMap[id]?.latencyHistoryMs.orEmpty() + latency.toFloat()).takeLast(MAX_LATENCY_SAMPLES),
                        diagnosticNote = err.message ?: "Refresh error"
                    )
                    recordLayerSample(provider.layer, latency, isError = true, diagnostic = err.message ?: "error")
                }
            )
        }

        val sorted = aggregated.distinctBy { it.name }.sortedBy { it.name }
        _toolsFlow.value = sorted
        recomputeTelemetrySnapshots()
        return sorted
    }

    /**
     * 2-Stage Domain Routing (§B6 P0 #2):
     * Scores candidate tools across 10+ domain keyword buckets + tool descriptions,
     * guarantees `tool_search` and `escalate_to_cloud_model` stay present, caps at <= 8 tools,
     * and returns them sorted alphabetically by `name` for AI Core Prefix Cache stability.
     */
    override suspend fun selectToolsForPrompt(userQuery: String, maxTools: Int): List<McpToolDefinition> {
        val current = if (_toolsFlow.value.isEmpty()) refreshAllTools() else _toolsFlow.value
        val enabledTools = current.filter { it.enabled }
        if (enabledTools.isEmpty()) return emptyList()

        val budget = clampToolBudget(maxTools)
        val queryLower = userQuery.lowercase(Locale.ROOT)
        val queryTokens = queryLower.split(Regex("[^a-z0-9_]+")).filter { it.length >= 2 }

        // Always-available meta tools
        val alwaysKeep = enabledTools.filter { it.name in ALWAYS_ON_META_TOOLS }
        val remainingBudget = (budget - alwaysKeep.size).coerceAtLeast(0)

        // Stage 0: Match top domain hints
        val matchedDomains = DOMAIN_KEYWORDS.entries
            .filter { (_, keywords) -> keywords.any { kw -> queryLower.contains(kw) } }
            .map { it.key }
            .toSet()

        val scored = enabledTools
            .filter { it.name !in ALWAYS_ON_META_TOOLS }
            .map { tool ->
                var score = 0
                if (tool.name in matchedDomains || tool.category in matchedDomains) score += 20
                if (matchedDomains.isNotEmpty() && tool.layer == McpLayerSource.NATIVE_PHONE_PACK) score += 2

                val haystack = "${tool.name} ${tool.category} ${tool.description}".lowercase(Locale.ROOT)
                for (tok in queryTokens) {
                    if (tool.name.lowercase(Locale.ROOT).contains(tok)) score += 10
                    if (haystack.contains(tok)) score += 4
                }

                // Prefer compact Layer 1 macro-tools on ties so Nano stays well within 4K tokens
                if (tool.layer == McpLayerSource.NATIVE_PHONE_PACK) score += 1
                tool to score
            }
            .sortedWith(compareByDescending<Pair<McpToolDefinition, Int>> { it.second }.thenBy { it.first.name })

        val picked = if (scored.any { it.second > 2 }) {
            scored.take(remainingBudget).map { it.first }
        } else {
            // Default core phone slice when query is general
            val defaultPriority = scored.filter { it.first.name in DEFAULT_GENERAL_TOOLS }.map { it.first }
            val fallbackFill = scored.map { it.first }.filter { it !in defaultPriority }
            (defaultPriority + fallbackFill).take(remainingBudget)
        }

        // Byte-stable alphabetical sort for AI Core implicit Prefix Cache
        return (alwaysKeep + picked)
            .distinctBy { it.name }
            .sortedBy { it.name }
    }

    override suspend fun executeToolCall(call: McpToolCall): McpToolResult {
        val started = System.currentTimeMillis()
        var providerId = toolToProviderId[call.toolName]
        if (providerId == null) {
            refreshAllTools()
            providerId = toolToProviderId[call.toolName]
        }

        val provider = providerId?.let { providers[it] }
            ?: providers.values.firstOrNull { prov ->
                runCatching { call.toolName.startsWith("${prov.providerId}_") }.getOrDefault(false)
            }

        if (provider == null) {
            return McpToolResult(
                callId = call.callId,
                toolName = call.toolName,
                isError = true,
                contentText = "Tool '${call.toolName}' not found in 5-Layer MCP Mesh.",
                latencyMs = System.currentTimeMillis() - started
            )
        }

        if (provider.providerId in disabledProviderIds) {
            return McpToolResult(
                callId = call.callId,
                toolName = call.toolName,
                isError = true,
                contentText = "Provider '${provider.displayName}' is disabled.",
                latencyMs = System.currentTimeMillis() - started
            )
        }

        val result = try {
            provider.invokeTool(call)
        } catch (t: Throwable) {
            McpToolResult(
                callId = call.callId,
                toolName = call.toolName,
                isError = true,
                contentText = "Execution exception in ${provider.providerId}: ${t.javaClass.simpleName}: ${t.message}",
                latencyMs = System.currentTimeMillis() - started
            )
        }

        val latency = result.latencyMs.takeIf { it > 0L } ?: (System.currentTimeMillis() - started).coerceAtLeast(1L)
        val prevProv = providerTelemetryMap[provider.providerId]
        if (prevProv != null) {
            providerTelemetryMap[provider.providerId] = prevProv.copy(
                lastLatencyMs = latency,
                latencyHistoryMs = (prevProv.latencyHistoryMs + latency.toFloat()).takeLast(MAX_LATENCY_SAMPLES),
                status = if (result.isError) "DEGRADED" else "ONLINE",
                diagnosticNote = if (result.isError) result.contentText.take(80) else "OK (${latency}ms)"
            )
        }
        recordLayerSample(provider.layer, latency, result.isError, "${call.toolName} (${latency}ms)")
        recomputeTelemetrySnapshots()
        return result
    }

    private fun recordLayerSample(
        layer: McpLayerSource,
        latencyMs: Long,
        isError: Boolean,
        diagnostic: String
    ) {
        val currentMap = _layerTelemetryFlow.value.toMutableMap()
        val prev = currentMap[layer] ?: LayerTelemetry(layer = layer)
        val nextHistory = (prev.latencyHistoryMs + latencyMs.toFloat()).takeLast(MAX_LATENCY_SAMPLES)
        currentMap[layer] = prev.copy(
            lastLatencyMs = latencyMs,
            latencyHistoryMs = nextHistory,
            errorCount = prev.errorCount + if (isError) 1 else 0,
            status = if (isError) "DEGRADED" else "ONLINE",
            lastDiagnostic = diagnostic
        )
        _layerTelemetryFlow.value = currentMap
    }

    private fun recomputeTelemetrySnapshots() {
        val provList = providerTelemetryMap.values.sortedBy { it.layer.ordinal }
        _providerTelemetryFlow.value = provList

        val layerMap = _layerTelemetryFlow.value.toMutableMap()
        for (layer in McpLayerSource.entries) {
            val layerProvs = provList.filter { it.layer == layer }
            val existing = layerMap[layer] ?: LayerTelemetry(layer = layer)
            val totalTools = layerProvs.sumOf { it.toolCount }
            val derivedStatus = when {
                layerProvs.isEmpty() -> "STANDBY"
                layerProvs.all { !it.enabled } -> "DISABLED"
                layerProvs.any { it.status == "ONLINE" } -> "ONLINE"
                layerProvs.any { it.status == "DEGRADED" } -> "DEGRADED"
                else -> existing.status
            }
            layerMap[layer] = existing.copy(
                providerCount = layerProvs.size,
                toolCount = totalTools,
                status = derivedStatus
            )
        }
        _layerTelemetryFlow.value = layerMap
    }

    companion object {
        const val MAX_NANO_BUDGET = 8
        const val MAX_CLOUD_BUDGET = 16
        private const val MAX_LATENCY_SAMPLES = 32

        /**
         * Nano turns stay within the 4K / 8-tool Prefix Cache budget. Cloud callers
         * that request more than [MAX_NANO_BUDGET] may receive up to [MAX_CLOUD_BUDGET].
         */
        fun clampToolBudget(maxTools: Int): Int {
            val cap = if (maxTools > MAX_NANO_BUDGET) MAX_CLOUD_BUDGET else MAX_NANO_BUDGET
            return maxTools.coerceIn(2, cap)
        }

        private val ALWAYS_ON_META_TOOLS = setOf(
            "tool_search",
            "escalate_to_cloud_model"
        )

        private val DEFAULT_GENERAL_TOOLS = setOf(
            "device",
            "memory_ops",
            "skill_ops",
            "screen",
            "pim",
            "notif"
        )

        private val DOMAIN_KEYWORDS = mapOf(
            "screen" to listOf("screen", "tap", "click", "scroll", "ui", "button", "type", "swipe", "screenshot", "window", "app screen"),
            "pim" to listOf("contact", "sms", "text", "message", "call", "phone", "dial", "calendar", "meeting", "event", "schedule"),
            "notif" to listOf("notif", "notification", "alert", "reply", "dismiss"),
            "fs" to listOf("file", "folder", "dir", "read", "write", "download", "storage", "grep", "search file"),
            "health" to listOf("health", "step", "sleep", "heart", "bpm", "resting", "fitness", "workout", "recovery"),
            "device" to listOf("battery", "thermal", "ram", "wifi", "network", "location", "gps", "sensor", "light", "flashlight", "torch", "volume", "alarm", "timer", "clipboard", "setting"),
            "apps" to listOf("app", "launch", "open", "intent", "share", "package"),
            "shizuku_shell" to listOf("shizuku", "adb", "shell", "appops", "restricted", "pm grant", "rootless"),
            "arch_linux" to listOf("arch", "linux", "proot", "omalauncher", "pacman", "bash", "git", "python", "terminal", "stdio"),
            "skill_ops" to listOf("skill", "skill.md", "instruction", "protocol"),
            "memory_ops" to listOf("memory", "remember", "recall", "fact", "soul", "graph", "note"),
            "automation_ops" to listOf("automation", "trigger", "cron", "recurring", "rule"),
            "mcp_call" to listOf("mcp", "remote", "appfunction", "external tool", "server"),
            "camera_snap" to listOf("camera", "photo", "snap", "picture", "selfie"),
            "python_tools" to listOf("python", "script", "hash", "sha256", "json extract", "word count", "utc")
        )

        private fun initialLayerMap(): Map<McpLayerSource, LayerTelemetry> =
            McpLayerSource.entries.associateWith { LayerTelemetry(layer = it) }
    }
}
