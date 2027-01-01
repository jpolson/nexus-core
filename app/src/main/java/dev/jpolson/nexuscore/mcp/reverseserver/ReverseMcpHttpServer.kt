package dev.jpolson.nexuscore.mcp.reverseserver

import dev.jpolson.nexuscore.core.contract.ComputeVenue
import dev.jpolson.nexuscore.core.contract.McpLayerSource
import dev.jpolson.nexuscore.core.contract.McpToolCall
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import dev.jpolson.nexuscore.core.contract.McpToolResult
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class ReverseServerState(
    val isRunning: Boolean = false,
    val bindHost: String = "127.0.0.1",
    val port: Int = 8765,
    val lanEnabled: Boolean = false,
    val requestsServed: Long = 0L,
    val activeSessions: Int = 0,
    val lastRequestNote: String = "",
    val lastError: String? = null
)

data class ReverseServerTelemetrySnapshot(
    val aiCoreStatus: String = "AVAILABLE",
    val localLock: Boolean = false,
    val thermalHeadroom: Float? = null,
    val activeToolsCount: Int = 0
)

/**
 * Layer 5 Reverse Phone MCP Server (Ktor CIO engine on `:8765`).
 *
 * Allows Omalauncher proot Arch Linux CLI agents (`claude`, `codex`, `opencode`) or Tailscale
 * desktop clients to call Pixel 11 capabilities and local Gemini Nano 4 inference (`pixel_aicore_prompt`).
 *
 * P0 #4 Security Hardening:
 * - Binds strictly to `127.0.0.1` by default (`0.0.0.0` ONLY when LAN/Tailscale mode is explicitly enabled).
 * - Rejects ANY request containing an `Origin` header (`403 Forbidden`) to prevent browser DNS-rebinding.
 * - Requires constant-time `Authorization: Bearer <token>` check EVEN on `127.0.0.1`.
 */
class ReverseMcpHttpServer(
    private val port: Int = DEFAULT_PORT,
    private val bearerTokenProvider: () -> String,
    private val toolsListProvider: suspend () -> List<McpToolDefinition>,
    private val toolCallExecutor: suspend (McpToolCall) -> McpToolResult,
    private val localAiCorePromptHandler: suspend (prompt: String, systemPrompt: String?) -> Result<String>,
    private val telemetrySnapshotProvider: () -> ReverseServerTelemetrySnapshot = { ReverseServerTelemetrySnapshot() }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val _stateFlow = MutableStateFlow(ReverseServerState(port = port))
    val stateFlow: StateFlow<ReverseServerState> = _stateFlow.asStateFlow()

    private val activeSessionIds = ConcurrentHashMap.newKeySet<String>()
    private val requestCounter = AtomicLong(0L)

    @Volatile
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    @Synchronized
    fun start(lanEnabled: Boolean = false) {
        if (server != null) {
            if (_stateFlow.value.lanEnabled == lanEnabled) return
            stop()
        }
        val bindHost = if (lanEnabled) "0.0.0.0" else "127.0.0.1"
        runCatching {
            val engine = embeddedServer(CIO, port = port, host = bindHost) {
                routing {
                    get("/status") {
                        handleStatus(call)
                    }
                    post("/mcp") {
                        handleMcpPost(call)
                    }
                    post("/") {
                        handleMcpPost(call)
                    }
                }
            }
            engine.start(wait = false)
            server = engine
            _stateFlow.value = ReverseServerState(
                isRunning = true,
                bindHost = bindHost,
                port = port,
                lanEnabled = lanEnabled,
                requestsServed = requestCounter.get(),
                activeSessions = activeSessionIds.size,
                lastRequestNote = "Listening on $bindHost:$port",
                lastError = null
            )
        }.onFailure { err ->
            server = null
            _stateFlow.value = _stateFlow.value.copy(
                isRunning = false,
                bindHost = bindHost,
                lanEnabled = lanEnabled,
                lastError = "Failed to start Reverse MCP: ${err.message}"
            )
        }
    }

    @Synchronized
    fun stop() {
        val current = server
        server = null
        if (current != null) {
            scope.launch {
                runCatching { current.stop(gracePeriodMillis = 250L, timeoutMillis = 1000L) }
            }
        }
        _stateFlow.value = _stateFlow.value.copy(
            isRunning = false,
            lastRequestNote = "Stopped"
        )
    }

    private suspend fun verifySecurity(call: ApplicationCall): Boolean {
        // P0 #4: Reject ANY request with a browser Origin header (403 Forbidden)
        if (call.request.headers["Origin"] != null) {
            recordEvent("403 Origin rejected")
            call.respondText(
                text = """{"error":"Forbidden: Origin header not permitted"}""",
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.Forbidden
            )
            return false
        }

        // P0 #4: Mandatory constant-time Bearer token check even on 127.0.0.1
        val expectedToken = bearerTokenProvider()
        val authHeader = call.request.headers["Authorization"].orEmpty()
        val presented = if (authHeader.startsWith("Bearer ", ignoreCase = true)) {
            authHeader.substring(7).trim()
        } else {
            ""
        }

        val authorized = expectedToken.isNotBlank() &&
            presented.isNotBlank() &&
            MessageDigest.isEqual(
                expectedToken.toByteArray(Charsets.UTF_8),
                presented.toByteArray(Charsets.UTF_8)
            )

        if (!authorized) {
            recordEvent("401 Unauthorized Bearer")
            call.respondText(
                text = """{"error":"Unauthorized: valid Bearer token required"}""",
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.Unauthorized
            )
            return false
        }
        return true
    }

    private suspend fun handleStatus(call: ApplicationCall) {
        if (!verifySecurity(call)) return
        val count = requestCounter.incrementAndGet()
        val snap = telemetrySnapshotProvider()
        val st = _stateFlow.value
        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("server", JsonPrimitive("nexus-core-reverse-mcp"))
            put("protocolVersion", JsonPrimitive(MCP_PROTOCOL_VERSION))
            put("bindHost", JsonPrimitive(st.bindHost))
            put("port", JsonPrimitive(st.port))
            put("lanEnabled", JsonPrimitive(st.lanEnabled))
            put("aiCoreStatus", JsonPrimitive(snap.aiCoreStatus))
            put("localLock", JsonPrimitive(snap.localLock))
            put("activeTools", JsonPrimitive(snap.activeToolsCount))
            snap.thermalHeadroom?.let { put("thermalHeadroom", JsonPrimitive(it)) }
            put("requestsServed", JsonPrimitive(count))
            put("activeSessions", JsonPrimitive(activeSessionIds.size))
        }
        recordEvent("GET /status -> 200")
        call.respondText(payload.toString(), ContentType.Application.Json, HttpStatusCode.OK)
    }

    private suspend fun handleMcpPost(call: ApplicationCall) {
        if (!verifySecurity(call)) return
        val count = requestCounter.incrementAndGet()
        val body = runCatching { call.receiveText() }.getOrDefault("")
        val rpc = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
        if (rpc == null) {
            call.respondText(
                jsonRpcError(JsonNull, -32700, "Parse error: invalid JSON-RPC 2.0 body"),
                ContentType.Application.Json,
                HttpStatusCode.BadRequest
            )
            return
        }

        val idEl: JsonElement = rpc["id"] ?: JsonNull
        val method = rpc["method"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val params = rpc["params"]?.let { runCatching { it.jsonObject }.getOrNull() } ?: buildJsonObject { }

        when (method) {
            "initialize" -> {
                val sid = call.request.headers["Mcp-Session-Id"]?.takeIf { it.isNotBlank() }
                    ?: "nexus_${UUID.randomUUID().toString().take(12)}"
                activeSessionIds.add(sid)
                call.response.header("Mcp-Session-Id", sid)
                val result = buildJsonObject {
                    put("protocolVersion", JsonPrimitive(MCP_PROTOCOL_VERSION))
                    put(
                        "capabilities",
                        buildJsonObject {
                            put("tools", buildJsonObject { put("listChanged", JsonPrimitive(false)) })
                        }
                    )
                    put(
                        "serverInfo",
                        buildJsonObject {
                            put("name", JsonPrimitive("nexus-core-phone-mcp"))
                            put("version", JsonPrimitive("1.0.0"))
                        }
                    )
                }
                recordEvent("initialize sid=${sid.take(10)} (#$count)")
                call.respondText(jsonRpcResult(idEl, result), ContentType.Application.Json, HttpStatusCode.OK)
            }

            "notifications/initialized" -> {
                recordEvent("notifications/initialized (#$count)")
                call.respondText("", ContentType.Application.Json, HttpStatusCode.Accepted)
            }

            "ping" -> {
                call.respondText(jsonRpcResult(idEl, buildJsonObject { }), ContentType.Application.Json, HttpStatusCode.OK)
            }

            "tools/list" -> {
                val meshTools = toolsListProvider()
                    .filter { it.enabled && it.layer != McpLayerSource.REVERSE_SERVER_META }
                val toolsJson = buildJsonArray {
                    add(buildPixelAiCoreToolJson())
                    for (tool in meshTools) {
                        add(toolDefToMcpJson(tool))
                    }
                }
                val result = buildJsonObject { put("tools", toolsJson) }
                recordEvent("tools/list (${toolsJson.size} tools, #$count)")
                call.respondText(jsonRpcResult(idEl, result), ContentType.Application.Json, HttpStatusCode.OK)
            }

            "tools/call" -> {
                val toolName = params["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val args = params["arguments"]?.let { runCatching { it.jsonObject }.getOrNull() }
                    ?: buildJsonObject { }

                if (toolName.isBlank()) {
                    call.respondText(
                        jsonRpcError(idEl, -32602, "Missing tool name in params.name"),
                        ContentType.Application.Json,
                        HttpStatusCode.OK
                    )
                    return
                }

                if (toolName == PIXEL_AICORE_TOOL_NAME) {
                    val prompt = args["prompt"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val sysPrompt = args["systemPrompt"]?.jsonPrimitive?.contentOrNull
                    if (prompt.isBlank()) {
                        val errRes = mcpToolCallResult(isError = true, text = "Missing required argument: prompt")
                        call.respondText(jsonRpcResult(idEl, errRes), ContentType.Application.Json, HttpStatusCode.OK)
                        return
                    }
                    val aiRes = localAiCorePromptHandler(prompt, sysPrompt)
                    val responseObj = aiRes.fold(
                        onSuccess = { txt -> mcpToolCallResult(isError = false, text = txt) },
                        onFailure = { err -> mcpToolCallResult(isError = true, text = "AI Core error: ${err.message}") }
                    )
                    recordEvent("tools/call pixel_aicore_prompt (#$count)")
                    call.respondText(jsonRpcResult(idEl, responseObj), ContentType.Application.Json, HttpStatusCode.OK)
                    return
                }

                val callObj = McpToolCall(
                    callId = "rev_${UUID.randomUUID().toString().take(8)}",
                    toolName = toolName,
                    arguments = args,
                    requestedByVenue = ComputeVenue.LOCAL_ARCH_PROOT,
                    sessionId = call.request.headers["Mcp-Session-Id"] ?: "reverse_mcp"
                )
                val execResult = toolCallExecutor(callObj)
                recordEvent("tools/call $toolName -> err=${execResult.isError} (#$count)")
                call.respondText(
                    jsonRpcResult(idEl, mcpToolCallResult(execResult.isError, execResult.contentText)),
                    ContentType.Application.Json,
                    HttpStatusCode.OK
                )
            }

            else -> {
                call.respondText(
                    jsonRpcError(idEl, -32601, "Method not found: $method"),
                    ContentType.Application.Json,
                    HttpStatusCode.OK
                )
            }
        }
    }

    private fun recordEvent(note: String) {
        _stateFlow.value = _stateFlow.value.copy(
            requestsServed = requestCounter.get(),
            activeSessions = activeSessionIds.size,
            lastRequestNote = note
        )
    }

    private fun buildPixelAiCoreToolJson(): JsonObject = buildJsonObject {
        put("name", JsonPrimitive(PIXEL_AICORE_TOOL_NAME))
        put("description", JsonPrimitive("Run local Pixel 11 Gemini Nano 4 NPU inference offline."))
        put(
            "inputSchema",
            buildJsonObject {
                put("type", JsonPrimitive("object"))
                put(
                    "properties",
                    buildJsonObject {
                        put(
                            "prompt",
                            buildJsonObject {
                                put("type", JsonPrimitive("string"))
                                put("description", JsonPrimitive("Prompt for Gemini Nano 4"))
                            }
                        )
                        put(
                            "systemPrompt",
                            buildJsonObject {
                                put("type", JsonPrimitive("string"))
                                put("description", JsonPrimitive("Optional system instruction"))
                            }
                        )
                    }
                )
                put("required", buildJsonArray { add(JsonPrimitive("prompt")) })
            }
        )
    }

    private fun toolDefToMcpJson(tool: McpToolDefinition): JsonObject = buildJsonObject {
        put("name", JsonPrimitive(tool.name))
        put("description", JsonPrimitive(tool.description))
        val schema = tool.rawJsonSchema ?: buildJsonObject {
            put("type", JsonPrimitive("object"))
            put(
                "properties",
                buildJsonObject {
                    for (p in tool.parameters) {
                        put(
                            p.name,
                            buildJsonObject {
                                put("type", JsonPrimitive(p.type))
                                put("description", JsonPrimitive(p.description))
                                if (p.enumValues.isNotEmpty()) {
                                    put(
                                        "enum",
                                        JsonArray(p.enumValues.map { JsonPrimitive(it) })
                                    )
                                }
                            }
                        )
                    }
                }
            )
            val req = tool.parameters.filter { it.required }.map { JsonPrimitive(it.name) }
            if (req.isNotEmpty()) put("required", JsonArray(req))
        }
        put("inputSchema", schema)
    }

    private fun mcpToolCallResult(isError: Boolean, text: String): JsonObject = buildJsonObject {
        put(
            "content",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("type", JsonPrimitive("text"))
                        put("text", JsonPrimitive(text))
                    }
                )
            }
        )
        put("isError", JsonPrimitive(isError))
    }

    private fun jsonRpcResult(id: JsonElement, result: JsonObject): String = buildJsonObject {
        put("jsonrpc", JsonPrimitive("2.0"))
        put("id", id)
        put("result", result)
    }.toString()

    private fun jsonRpcError(id: JsonElement, code: Int, message: String): String = buildJsonObject {
        put("jsonrpc", JsonPrimitive("2.0"))
        put("id", id)
        put(
            "error",
            buildJsonObject {
                put("code", JsonPrimitive(code))
                put("message", JsonPrimitive(message))
            }
        )
    }.toString()

    companion object {
        const val DEFAULT_PORT = 8765
        const val MCP_PROTOCOL_VERSION = "2025-06-18"
        const val PIXEL_AICORE_TOOL_NAME = "pixel_aicore_prompt"
    }
}
