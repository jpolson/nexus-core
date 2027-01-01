package dev.jpolson.nexuscore.bridge.omalauncher

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@Serializable
data class ArchBridgeStatus(
    val isReachable: Boolean = false,
    val endpointUrl: String = DEFAULT_ENDPOINT_URL,
    val lastPingMs: Long? = null,
    val daemonVersion: String = "—",
    val kernelInfo: String = "—",
    val lastExportStatus: String = "",
    val daemonNote: String = "NO SIGNAL"
) {
    companion object {
        const val DEFAULT_ENDPOINT_URL = "http://127.0.0.1:8766"
    }
}

data class ArchExecResult(
    val isError: Boolean,
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val latencyMs: Long,
    val rawJson: JsonObject? = null
)

data class ExportBundleResult(
    val success: Boolean,
    val exportedFiles: List<String>,
    val targetDirectory: String,
    val message: String
)

/**
 * Authenticated HTTP loopback bridge to Omalauncher's proot Arch Linux ARM daemon (`127.0.0.1:8766`).
 *
 * Security (P0 #4):
 * - Enforces loopback-only endpoint (`127.0.0.1` / `localhost`) by default.
 * - Signs every request with HMAC-SHA256 over `timestamp + "." + nonce + "." + body`
 *   using `X-Nexus-Timestamp`, `X-Nexus-Nonce`, and `X-Nexus-Signature` headers.
 */
class OmaArchProotBridge(
    private val okHttpClient: OkHttpClient,
    private val secretProvider: () -> String,
    initialEndpointUrl: String = ArchBridgeStatus.DEFAULT_ENDPOINT_URL
) {
    private val secureRandom = SecureRandom()
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val _statusFlow = MutableStateFlow(ArchBridgeStatus(endpointUrl = initialEndpointUrl))
    val statusFlow: StateFlow<ArchBridgeStatus> = _statusFlow.asStateFlow()

    fun updateEndpointUrl(url: String) {
        val cleaned = url.trim().trimEnd('/')
        if (cleaned.isNotEmpty()) {
            _statusFlow.value = _statusFlow.value.copy(endpointUrl = cleaned)
        }
    }

    suspend fun ping(): Result<ArchBridgeStatus> = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val res = postSigned("/ping", buildJsonObject { })
        val latency = System.currentTimeMillis() - started
        res.map { obj ->
            val kernel = obj["uname"]?.jsonPrimitive?.contentOrNull ?: "Arch Linux ARM"
            val version = obj["version"]?.jsonPrimitive?.contentOrNull ?: "1.0"
            val updated = _statusFlow.value.copy(
                isReachable = true,
                lastPingMs = latency,
                daemonVersion = version,
                kernelInfo = kernel,
                daemonNote = "ONLINE (${latency}ms)"
            )
            _statusFlow.value = updated
            updated
        }.onFailure { err ->
            _statusFlow.value = _statusFlow.value.copy(
                isReachable = false,
                daemonNote = err.message ?: "UNREACHABLE"
            )
        }
    }

    suspend fun execBash(
        command: String,
        cwd: String? = null,
        timeoutSec: Int = 30
    ): ArchExecResult {
        val payload = buildJsonObject {
            put("command", JsonPrimitive(command))
            if (!cwd.isNullOrBlank()) put("cwd", JsonPrimitive(cwd))
            put("timeout", JsonPrimitive(timeoutSec.coerceIn(1, 120)))
        }
        return executeCommandEndpoint("/exec", payload)
    }

    suspend fun listPackages(query: String? = null): ArchExecResult {
        val payload = buildJsonObject {
            if (!query.isNullOrBlank()) put("query", JsonPrimitive(query))
        }
        return executeCommandEndpoint("/pacman", payload)
    }

    suspend fun omalauncherCli(args: String): ArchExecResult {
        val payload = buildJsonObject {
            put("args", JsonPrimitive(args))
        }
        return executeCommandEndpoint("/omalauncher", payload)
    }

    suspend fun listStdioMcpServers(): ArchExecResult {
        return executeCommandEndpoint("/mcp-stdio/list", buildJsonObject { })
    }

    suspend fun callStdioMcp(
        serverCommand: String,
        toolName: String,
        argsJson: JsonElement = buildJsonObject { }
    ): ArchExecResult {
        val payload = buildJsonObject {
            put("server_command", JsonPrimitive(serverCommand))
            put("tool_name", JsonPrimitive(toolName))
            put("arguments", argsJson)
        }
        return executeCommandEndpoint("/mcp-stdio", payload)
    }

    private suspend fun executeCommandEndpoint(path: String, payload: JsonObject): ArchExecResult {
        val started = System.currentTimeMillis()
        val result = postSigned(path, payload)
        val latency = System.currentTimeMillis() - started
        return result.fold(
            onSuccess = { obj ->
                val exitCode = obj["exit_code"]?.jsonPrimitive?.intOrNull ?: 0
                val stdout = obj["stdout"]?.jsonPrimitive?.contentOrNull
                    ?: obj["result"]?.toString()
                    ?: obj.toString()
                val stderr = obj["stderr"]?.jsonPrimitive?.contentOrNull ?: ""
                val ok = obj["ok"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: (exitCode == 0)
                _statusFlow.value = _statusFlow.value.copy(
                    isReachable = true,
                    lastPingMs = latency,
                    daemonNote = "ONLINE (${latency}ms)"
                )
                ArchExecResult(
                    isError = !ok || exitCode != 0,
                    exitCode = exitCode,
                    stdout = stdout,
                    stderr = stderr,
                    latencyMs = latency,
                    rawJson = obj
                )
            },
            onFailure = { err ->
                _statusFlow.value = _statusFlow.value.copy(
                    isReachable = false,
                    daemonNote = err.message ?: "ERR"
                )
                ArchExecResult(
                    isError = true,
                    exitCode = -1,
                    stdout = "",
                    stderr = err.message ?: "Bridge error",
                    latencyMs = latency
                )
            }
        )
    }

    private suspend fun postSigned(path: String, payload: JsonObject): Result<JsonObject> =
        withContext(Dispatchers.IO) {
            runCatching {
                val base = _statusFlow.value.endpointUrl.trimEnd('/')
                val parsedUrl = base.toHttpUrlOrNull()
                    ?: throw IllegalArgumentException("Invalid Arch bridge URL: $base")
                if (parsedUrl.host !in setOf("127.0.0.1", "localhost", "::1")) {
                    throw SecurityException("Refusing non-loopback Arch daemon URL: ${parsedUrl.host}")
                }

                val secret = secretProvider()
                if (secret.isBlank()) {
                    throw IllegalStateException("Arch daemon HMAC secret is empty")
                }

                val bodyString = payload.toString()
                val timestamp = System.currentTimeMillis().toString()
                val nonce = generateNonceHex()
                val signingPayload = "$timestamp.$nonce.$bodyString"
                val signature = hmacSha256Hex(secret, signingPayload)

                val request = Request.Builder()
                    .url("$base$path")
                    .post(bodyString.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .header("X-Nexus-Timestamp", timestamp)
                    .header("X-Nexus-Nonce", nonce)
                    .header("X-Nexus-Signature", signature)
                    .header("Accept", "application/json")
                    .build()

                okHttpClient.newCall(request).execute().use { response ->
                    val raw = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        throw IllegalStateException("HTTP ${response.code}: ${raw.take(240)}")
                    }
                    json.parseToJsonElement(raw).jsonObject
                }
            }
        }

    /**
     * Exports `nexus-arch-daemon.py`, `nexuscore.owl`, and `AGENTS_SNIPPET.md`
     * into public `Downloads/nexuscore/` (shared with Omalauncher Arch Linux `~/Downloads`)
     * plus an app-scoped fallback directory.
     */
    suspend fun exportArchBundleToDownloads(context: Context): ExportBundleResult =
        withContext(Dispatchers.IO) {
            val exported = mutableListOf<String>()
            val resolver = context.contentResolver
            val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/nexuscore"

            for (assetName in BUNDLE_ASSET_FILES) {
                val bytes = context.assets.open("omalauncher/$assetName").use { it.readBytes() }
                var writtenViaMediaStore = false

                runCatching {
                    val mimeType = when {
                        assetName.endsWith(".py") -> "text/x-python"
                        assetName.endsWith(".md") -> "text/markdown"
                        else -> "text/plain"
                    }
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, assetName)
                        put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        resolver.openOutputStream(uri)?.use { out ->
                            out.write(bytes)
                        }
                        values.clear()
                        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                        resolver.update(uri, values, null, null)
                        exported.add("$relativePath/$assetName")
                        writtenViaMediaStore = true
                    }
                }

                if (!writtenViaMediaStore) {
                    val fallbackDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "omalauncher")
                    if (!fallbackDir.exists()) fallbackDir.mkdirs()
                    val outFile = File(fallbackDir, assetName)
                    outFile.writeBytes(bytes)
                    exported.add(outFile.absolutePath)
                }
            }

            val ok = exported.size == BUNDLE_ASSET_FILES.size
            val msg = if (ok) {
                "Exported ${exported.size} Omalauncher Arch files to $relativePath"
            } else {
                "Partial export (${exported.size}/${BUNDLE_ASSET_FILES.size})"
            }
            _statusFlow.value = _statusFlow.value.copy(lastExportStatus = msg)
            ExportBundleResult(
                success = ok,
                exportedFiles = exported,
                targetDirectory = relativePath,
                message = msg
            )
        }

    private fun generateNonceHex(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        val BUNDLE_ASSET_FILES = listOf(
            "nexus-arch-daemon.py",
            "nexuscore.owl",
            "AGENTS_SNIPPET.md"
        )

        fun hmacSha256Hex(secret: String, data: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            return mac.doFinal(data.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
    }
}
