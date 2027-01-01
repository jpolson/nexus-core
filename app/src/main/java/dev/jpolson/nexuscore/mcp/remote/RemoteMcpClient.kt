package dev.jpolson.nexuscore.mcp.remote

import dev.jpolson.nexuscore.core.contract.McpLayerSource
import dev.jpolson.nexuscore.core.contract.McpParameterSpec
import dev.jpolson.nexuscore.core.contract.McpToolCall
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import dev.jpolson.nexuscore.core.contract.McpToolProvider
import dev.jpolson.nexuscore.core.contract.McpToolResult
import dev.jpolson.nexuscore.core.contract.RiskTier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

@Serializable
data class RemoteMcpToolDescriptor(
    val name: String,
    val title: String = "",
    val description: String = "",
    val inputSchema: JsonObject? = null
)

@Serializable
data class RemoteMcpResourceDescriptor(
    val uri: String,
    val name: String = "",
    val description: String = "",
    val mimeType: String = ""
)

@Serializable
data class RemoteServerConfig(
    val serverId: String,
    val displayName: String,
    val endpointUrl: String,
    val bearerToken: String = "",
    val extraHeaders: Map<String, String> = emptyMap(),
    val enabled: Boolean = true
)

/**
 * Layer 4 MCP Client: Full JSON-RPC 2.0 MCP Streamable-HTTP (`2025-06-18`) + SSE fallback.
 *
 * Supports:
 * - `initialize`, `notifications/initialized`
 * - `tools/list`, `tools/call`
 * - `resources/list`, `resources/read`
 * - `Mcp-Session-Id` tracking per endpoint
 * - Custom Bearer / OAuth headers
 */
class RemoteMcpClient(
    private val okHttpClient: OkHttpClient
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }
    private val nextRequestId = AtomicLong(1L)
    private val sessionIdsByUrl = ConcurrentHashMap<String, String>()
    private val legacyPostUrlsBySseUrl = ConcurrentHashMap<String, String>()
    private val initializedEndpoints = ConcurrentHashMap.newKeySet<String>()

    suspend fun initialize(
        endpointUrl: String,
        headers: Map<String, String> = emptyMap()
    ): Result<JsonObject> {
        val params = buildJsonObject {
            put("protocolVersion", JsonPrimitive(MCP_PROTOCOL_VERSION))
            put("capabilities", buildJsonObject { })
            put(
                "clientInfo",
                buildJsonObject {
                    put("name", JsonPrimitive("nexus-core"))
                    put("version", JsonPrimitive("1.0.0"))
                }
            )
        }
        val res = sendJsonRpc(endpointUrl, "initialize", params, headers)
        if (res.isSuccess) {
            initializedEndpoints.add(endpointUrl.trimEnd('/'))
            sendNotification(endpointUrl, "notifications/initialized", buildJsonObject { }, headers)
        }
        return res
    }

    suspend fun sendNotification(
        endpointUrl: String,
        method: String,
        params: JsonObject = buildJsonObject { },
        headers: Map<String, String> = emptyMap()
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildJsonObject {
                put("jsonrpc", JsonPrimitive("2.0"))
                put("method", JsonPrimitive(method))
                put("params", params)
            }
            val targetUrl = resolveTargetPostUrl(endpointUrl)
            val req = buildPostRequest(targetUrl, endpointUrl, payload.toString(), headers)
            okHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 202 && resp.code != 204) {
                    throw IllegalStateException("Notification HTTP ${resp.code}")
                }
            }
        }
    }

    suspend fun listTools(
        endpointUrl: String,
        headers: Map<String, String> = emptyMap()
    ): Result<List<RemoteMcpToolDescriptor>> {
        ensureInitialized(endpointUrl, headers)
        return sendJsonRpc(endpointUrl, "tools/list", buildJsonObject { }, headers).map { result ->
            val toolsArr = result["tools"]?.jsonArray ?: JsonArray(emptyList())
            toolsArr.mapNotNull { el ->
                runCatching {
                    val obj = el.jsonObject
                    RemoteMcpToolDescriptor(
                        name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
                        title = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        description = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        inputSchema = obj["inputSchema"]?.let { runCatching { it.jsonObject }.getOrNull() }
                    )
                }.getOrNull()
            }
        }
    }

    suspend fun callTool(
        endpointUrl: String,
        toolName: String,
        arguments: JsonObject = buildJsonObject { },
        headers: Map<String, String> = emptyMap()
    ): Result<JsonObject> {
        ensureInitialized(endpointUrl, headers)
        val params = buildJsonObject {
            put("name", JsonPrimitive(toolName))
            put("arguments", arguments)
        }
        return sendJsonRpc(endpointUrl, "tools/call", params, headers)
    }

    suspend fun listResources(
        endpointUrl: String,
        headers: Map<String, String> = emptyMap()
    ): Result<List<RemoteMcpResourceDescriptor>> {
        ensureInitialized(endpointUrl, headers)
        return sendJsonRpc(endpointUrl, "resources/list", buildJsonObject { }, headers).map { result ->
            val arr = result["resources"]?.jsonArray ?: JsonArray(emptyList())
            arr.mapNotNull { el ->
                runCatching {
                    val obj = el.jsonObject
                    RemoteMcpResourceDescriptor(
                        uri = obj["uri"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
                        name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        description = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        mimeType = obj["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    )
                }.getOrNull()
            }
        }
    }

    suspend fun readResource(
        endpointUrl: String,
        uri: String,
        headers: Map<String, String> = emptyMap()
    ): Result<JsonObject> {
        ensureInitialized(endpointUrl, headers)
        val params = buildJsonObject { put("uri", JsonPrimitive(uri)) }
        return sendJsonRpc(endpointUrl, "resources/read", params, headers)
    }

    private suspend fun ensureInitialized(endpointUrl: String, headers: Map<String, String>) {
        val key = endpointUrl.trimEnd('/')
        if (key !in initializedEndpoints) {
            initialize(endpointUrl, headers)
        }
    }

    private suspend fun sendJsonRpc(
        endpointUrl: String,
        method: String,
        params: JsonObject,
        headers: Map<String, String>
    ): Result<JsonObject> = withContext(Dispatchers.IO) {
        runCatching {
            val reqId = nextRequestId.getAndIncrement()
            val payload = buildJsonObject {
                put("jsonrpc", JsonPrimitive("2.0"))
                put("id", JsonPrimitive(reqId))
                put("method", JsonPrimitive(method))
                put("params", params)
            }.toString()

            val targetUrl = resolveTargetPostUrl(endpointUrl)
            val request = buildPostRequest(targetUrl, endpointUrl, payload, headers)

            okHttpClient.newCall(request).execute().use { response ->
                val sessionHeader = response.header("Mcp-Session-Id")
                if (!sessionHeader.isNullOrBlank()) {
                    sessionIdsByUrl[endpointUrl.trimEnd('/')] = sessionHeader
                }

                // Legacy SSE fallback if POST returns 405 Method Not Allowed on an /sse endpoint
                if (response.code == 405 && legacyPostUrlsBySseUrl[endpointUrl.trimEnd('/')] == null) {
                    val discoveredPostUrl = discoverLegacySseEndpoint(endpointUrl, headers)
                    if (discoveredPostUrl != null) {
                        legacyPostUrlsBySseUrl[endpointUrl.trimEnd('/')] = discoveredPostUrl
                        return@runCatching sendOverLegacySse(
                            sseUrl = endpointUrl,
                            postUrl = discoveredPostUrl,
                            reqId = reqId,
                            payload = payload,
                            headers = headers
                        )
                    }
                }

                if (!response.isSuccessful) {
                    val errBody = response.body?.string().orEmpty().take(300)
                    throw IllegalStateException("MCP HTTP ${response.code} on $method: $errBody")
                }

                val contentType = response.header("Content-Type").orEmpty().lowercase()
                val rpcObj = if (contentType.contains("text/event-stream")) {
                    parseFirstMatchingSseRpc(response, reqId)
                        ?: throw IllegalStateException("SSE stream ended without JSON-RPC response for id=$reqId")
                } else {
                    val bodyText = response.body?.string().orEmpty()
                    if (bodyText.isBlank()) {
                        throw IllegalStateException("Empty JSON-RPC body on $method")
                    }
                    json.parseToJsonElement(bodyText).jsonObject
                }

                rpcObj["error"]?.let { errEl ->
                    throw IllegalStateException("MCP JSON-RPC error: $errEl")
                }

                rpcObj["result"]?.let { resEl ->
                    runCatching { resEl.jsonObject }.getOrElse {
                        buildJsonObject { put("value", resEl) }
                    }
                } ?: buildJsonObject { }
            }
        }
    }

    private fun parseFirstMatchingSseRpc(response: Response, reqId: Long): JsonObject? {
        val stream = response.body?.byteStream() ?: return null
        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
            val dataLines = mutableListOf<String>()
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val raw = line ?: break
                if (raw.isEmpty()) {
                    if (dataLines.isNotEmpty()) {
                        val combined = dataLines.joinToString("\n").trim()
                        dataLines.clear()
                        val parsed = runCatching { json.parseToJsonElement(combined).jsonObject }.getOrNull()
                        if (parsed != null) {
                            val respId = parsed["id"]?.jsonPrimitive?.contentOrNull
                            if (respId == null || respId == reqId.toString()) {
                                return parsed
                            }
                        }
                    }
                } else if (raw.startsWith("data:")) {
                    dataLines.add(raw.removePrefix("data:").trimStart())
                }
            }
            if (dataLines.isNotEmpty()) {
                val combined = dataLines.joinToString("\n").trim()
                return runCatching { json.parseToJsonElement(combined).jsonObject }.getOrNull()
            }
        }
        return null
    }

    private suspend fun discoverLegacySseEndpoint(
        sseUrl: String,
        headers: Map<String, String>
    ): String? {
        val endpointDeferred = CompletableDeferred<String?>()
        val reqBuilder = Request.Builder()
            .url(sseUrl)
            .get()
            .header("Accept", "text/event-stream")
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }

        val eventSource = EventSources.createFactory(okHttpClient).newEventSource(
            reqBuilder.build(),
            object : EventSourceListener() {
                override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                    if (type == "endpoint" || data.startsWith("/")) {
                        val base = sseUrl.toHttpUrlOrNull()
                        val resolved = if (base != null) base.resolve(data.trim())?.toString() else data.trim()
                        endpointDeferred.complete(resolved)
                        eventSource.cancel()
                    }
                }

                override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                    if (!endpointDeferred.isCompleted) endpointDeferred.complete(null)
                    eventSource.cancel()
                }
            }
        )
        val result = withTimeoutOrNull(4_000L) { endpointDeferred.await() }
        eventSource.cancel()
        return result
    }

    private suspend fun sendOverLegacySse(
        sseUrl: String,
        postUrl: String,
        reqId: Long,
        payload: String,
        headers: Map<String, String>
    ): JsonObject {
        val responseDeferred = CompletableDeferred<JsonObject?>()
        val sseReqBuilder = Request.Builder()
            .url(sseUrl)
            .get()
            .header("Accept", "text/event-stream")
        headers.forEach { (k, v) -> sseReqBuilder.header(k, v) }

        val eventSource = EventSources.createFactory(okHttpClient).newEventSource(
            sseReqBuilder.build(),
            object : EventSourceListener() {
                override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                    val obj = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: return
                    if (obj["id"]?.jsonPrimitive?.contentOrNull == reqId.toString()) {
                        responseDeferred.complete(obj)
                        eventSource.cancel()
                    }
                }

                override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                    if (!responseDeferred.isCompleted) responseDeferred.complete(null)
                    eventSource.cancel()
                }
            }
        )

        try {
            val postReq = buildPostRequest(postUrl, sseUrl, payload, headers)
            okHttpClient.newCall(postReq).execute().use { resp ->
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                if (resp.isSuccessful && ct.contains("application/json")) {
                    val body = resp.body?.string().orEmpty()
                    val direct = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                    if (direct != null) {
                        return direct["result"]?.jsonObject ?: buildJsonObject { }
                    }
                }
            }
            val rpcObj = withTimeoutOrNull(12_000L) { responseDeferred.await() }
                ?: throw IllegalStateException("Legacy SSE timeout waiting for id=$reqId")
            rpcObj["error"]?.let { throw IllegalStateException("MCP error: $it") }
            return rpcObj["result"]?.jsonObject ?: buildJsonObject { }
        } finally {
            eventSource.cancel()
        }
    }

    private fun resolveTargetPostUrl(endpointUrl: String): String =
        legacyPostUrlsBySseUrl[endpointUrl.trimEnd('/')] ?: endpointUrl

    private fun buildPostRequest(
        postUrl: String,
        sessionKeyUrl: String,
        body: String,
        headers: Map<String, String>
    ): Request {
        val builder = Request.Builder()
            .url(postUrl)
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", MCP_PROTOCOL_VERSION)

        sessionIdsByUrl[sessionKeyUrl.trimEnd('/')]?.let { sid ->
            builder.header("Mcp-Session-Id", sid)
        }
        headers.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) builder.header(k, v)
        }
        return builder.build()
    }

    companion object {
        const val MCP_PROTOCOL_VERSION = "2025-06-18"
    }
}

/**
 * Layer 4 [McpToolProvider] wrapping one configured remote Streamable-HTTP/SSE MCP server.
 */
class RemoteServerMcpProvider(
    private val config: RemoteServerConfig,
    private val client: RemoteMcpClient
) : McpToolProvider {

    override val providerId: String = config.serverId
    override val displayName: String = config.displayName
    override val layer: McpLayerSource = McpLayerSource.REMOTE_STREAMABLE_HTTP

    private fun effectiveHeaders(): Map<String, String> = buildMap {
        putAll(config.extraHeaders)
        if (config.bearerToken.isNotBlank() && !containsKey("Authorization")) {
            put("Authorization", "Bearer ${config.bearerToken}")
        }
    }

    override suspend fun listTools(): List<McpToolDefinition> {
        if (!config.enabled) return emptyList()
        val remoteTools = client.listTools(config.endpointUrl, effectiveHeaders()).getOrElse {
            return emptyList()
        }
        return remoteTools.map { desc ->
            val sanitizedName = "${config.serverId}_${desc.name}"
                .lowercase()
                .replace(Regex("[^a-z0-9_]+"), "_")
                .trim('_')
            McpToolDefinition(
                id = "${config.serverId}:${desc.name}",
                name = sanitizedName,
                title = desc.title.ifBlank { desc.name },
                description = desc.description.ifBlank { "Remote tool ${desc.name} on ${config.displayName}" },
                layer = McpLayerSource.REMOTE_STREAMABLE_HTTP,
                serverId = config.serverId,
                category = "remote",
                riskTier = RiskTier.EXTERNAL_NETWORK,
                parameters = parseInputSchema(desc.inputSchema),
                rawJsonSchema = desc.inputSchema,
                enabled = config.enabled
            )
        }
    }

    override suspend fun invokeTool(call: McpToolCall): McpToolResult {
        val started = System.currentTimeMillis()
        val remoteToolName = call.toolName.removePrefix("${config.serverId}_")
        val res = client.callTool(
            endpointUrl = config.endpointUrl,
            toolName = remoteToolName,
            arguments = call.arguments,
            headers = effectiveHeaders()
        )
        val latency = System.currentTimeMillis() - started
        return res.fold(
            onSuccess = { obj ->
                val isError = obj["isError"]?.jsonPrimitive?.booleanOrNull ?: false
                val contentText = extractContentText(obj)
                McpToolResult(
                    callId = call.callId,
                    toolName = call.toolName,
                    isError = isError,
                    contentText = contentText,
                    structuredJson = obj,
                    latencyMs = latency
                )
            },
            onFailure = { err ->
                McpToolResult(
                    callId = call.callId,
                    toolName = call.toolName,
                    isError = true,
                    contentText = "Remote MCP call failed (${config.displayName}): ${err.message}",
                    latencyMs = latency
                )
            }
        )
    }

    private fun extractContentText(obj: JsonObject): String {
        val contentArr = obj["content"]?.let { runCatching { it.jsonArray }.getOrNull() }
        if (contentArr != null && contentArr.isNotEmpty()) {
            return contentArr.mapNotNull { item ->
                val itemObj = runCatching { item.jsonObject }.getOrNull() ?: return@mapNotNull item.toString()
                itemObj["text"]?.jsonPrimitive?.contentOrNull ?: itemObj.toString()
            }.joinToString("\n")
        }
        return obj.toString()
    }

    private fun parseInputSchema(schema: JsonObject?): List<McpParameterSpec> {
        if (schema == null) return emptyList()
        val props = schema["properties"]?.let { runCatching { it.jsonObject }.getOrNull() } ?: return emptyList()
        val required = schema["required"]?.let { runCatching { it.jsonArray }.getOrNull() }
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet().orEmpty()
        return props.entries.map { (name, el) ->
            val propObj = runCatching { el.jsonObject }.getOrNull()
            val type = propObj?.get("type")?.jsonPrimitive?.contentOrNull ?: "string"
            val desc = propObj?.get("description")?.jsonPrimitive?.contentOrNull ?: name
            val enums = propObj?.get("enum")?.let { runCatching { it.jsonArray }.getOrNull() }
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            McpParameterSpec(
                name = name,
                type = type,
                description = desc,
                required = name in required,
                enumValues = enums
            )
        }
    }
}
