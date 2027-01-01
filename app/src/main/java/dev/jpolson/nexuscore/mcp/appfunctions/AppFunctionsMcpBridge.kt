package dev.jpolson.nexuscore.mcp.appfunctions

import android.content.Context
import android.content.pm.PackageManager
import androidx.appfunctions.AppFunctionData
import androidx.appfunctions.AppFunctionException
import androidx.appfunctions.AppFunctionManager
import androidx.appfunctions.AppFunctionPermissionRequiredException
import androidx.appfunctions.AppFunctionSearchSpec
import androidx.appfunctions.ExecuteAppFunctionRequest
import androidx.appfunctions.ExecuteAppFunctionResponse
import androidx.appfunctions.metadata.AppFunctionBooleanTypeMetadata
import androidx.appfunctions.metadata.AppFunctionDataTypeMetadata
import androidx.appfunctions.metadata.AppFunctionDoubleTypeMetadata
import androidx.appfunctions.metadata.AppFunctionFloatTypeMetadata
import androidx.appfunctions.metadata.AppFunctionIntTypeMetadata
import androidx.appfunctions.metadata.AppFunctionLongTypeMetadata
import androidx.appfunctions.metadata.AppFunctionMetadata
import androidx.appfunctions.metadata.AppFunctionParameterMetadata
import androidx.appfunctions.metadata.AppFunctionStringTypeMetadata
import dev.jpolson.nexuscore.core.contract.McpLayerSource
import dev.jpolson.nexuscore.core.contract.McpParameterSpec
import dev.jpolson.nexuscore.core.contract.McpToolCall
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import dev.jpolson.nexuscore.core.contract.McpToolProvider
import dev.jpolson.nexuscore.core.contract.McpToolResult
import dev.jpolson.nexuscore.core.contract.RiskTier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.ConcurrentHashMap

data class AppFunctionsPrivilegeStatus(
    val apiSupported: Boolean = false,
    val executePermissionGranted: Boolean = false,
    val discoveredCount: Int = 0,
    val statusNote: String = "CHECKING"
)

data class DiscoveredAppFunction(
    val toolName: String,
    val packageName: String,
    val functionId: String,
    val description: String,
    val isSelfFunction: Boolean,
    val executableNow: Boolean,
    val metadata: AppFunctionMetadata
)

/**
 * Layer 2 MCP Provider: Android 17 `androidx.appfunctions:1.0.0` bridge.
 *
 * Implements §B8 design rule:
 * - Always discover AppFunctions across installed packages via [AppFunctionManager.searchAppFunctions].
 * - Execute when `android.permission.EXECUTE_APP_FUNCTIONS` is granted (or target is self),
 *   otherwise surface clear privilege status without crashing.
 */
class AppFunctionsMcpBridge(context: Context) : McpToolProvider {

    private val appContext: Context = context.applicationContext ?: context
    private val manager: AppFunctionManager? = runCatching {
        AppFunctionManager.getInstance(appContext)
    }.getOrNull()

    override val providerId: String = "android_appfunctions"
    override val displayName: String = "Android 17 AppFunctions"
    override val layer: McpLayerSource = McpLayerSource.ANDROID_APP_FUNCTIONS

    private val metadataByToolName = ConcurrentHashMap<String, AppFunctionMetadata>()

    private val _discoveredFlow = MutableStateFlow<List<DiscoveredAppFunction>>(emptyList())
    val discoveredFlow: StateFlow<List<DiscoveredAppFunction>> = _discoveredFlow.asStateFlow()

    private val _privilegeStatusFlow = MutableStateFlow(checkPrivilegeStatus(0))
    val privilegeStatusFlow: StateFlow<AppFunctionsPrivilegeStatus> = _privilegeStatusFlow.asStateFlow()

    fun hasExecuteAppFunctionsPermission(): Boolean =
        runCatching {
            appContext.checkSelfPermission(PERMISSION_EXECUTE_APP_FUNCTIONS) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

    private fun checkPrivilegeStatus(discoveredCount: Int): AppFunctionsPrivilegeStatus {
        val supported = manager != null
        val granted = hasExecuteAppFunctionsPermission()
        val note = when {
            !supported -> "UNAVAILABLE: AppFunctionManager unsupported on this device"
            granted -> "ONLINE: EXECUTE_APP_FUNCTIONS granted ($discoveredCount discovered)"
            else -> "DISCOVERY_ONLY: EXECUTE_APP_FUNCTIONS not granted (requires Assistant role/privileged grant)"
        }
        return AppFunctionsPrivilegeStatus(
            apiSupported = supported,
            executePermissionGranted = granted,
            discoveredCount = discoveredCount,
            statusNote = note
        )
    }

    override suspend fun listTools(): List<McpToolDefinition> {
        val mgr = manager
        if (mgr == null) {
            _privilegeStatusFlow.value = checkPrivilegeStatus(0)
            return emptyList()
        }

        val discovered = runCatching {
            mgr.searchAppFunctions(AppFunctionSearchSpec())
        }.getOrElse { err ->
            _privilegeStatusFlow.value = AppFunctionsPrivilegeStatus(
                apiSupported = true,
                executePermissionGranted = hasExecuteAppFunctionsPermission(),
                discoveredCount = 0,
                statusNote = "DISCOVERY_ERROR: ${err.message}"
            )
            return emptyList()
        }

        val canExecuteCrossApp = hasExecuteAppFunctionsPermission()
        metadataByToolName.clear()
        val discoveredItems = mutableListOf<DiscoveredAppFunction>()
        val tools = mutableListOf<McpToolDefinition>()

        for (meta in discovered) {
            val pkg = meta.packageName
            val shortPkg = pkg.substringAfterLast('.').replace(Regex("[^a-zA-Z0-9_]"), "_")
            val shortId = meta.id.substringAfterLast('#').substringAfterLast('.').replace(Regex("[^a-zA-Z0-9_]"), "_")
            val toolName = "af_${shortPkg}_${shortId}".lowercase()
            val isSelf = pkg == appContext.packageName
            val executableNow = isSelf || canExecuteCrossApp

            metadataByToolName[toolName] = meta
            val descBase = meta.description.ifBlank { "${meta.id} ($pkg)" }
            val desc = if (executableNow) {
                descBase.take(80)
            } else {
                "[LOCKED:EXECUTE_APP_FUNCTIONS] $descBase".take(80)
            }

            discoveredItems.add(
                DiscoveredAppFunction(
                    toolName = toolName,
                    packageName = pkg,
                    functionId = meta.id,
                    description = desc,
                    isSelfFunction = isSelf,
                    executableNow = executableNow,
                    metadata = meta
                )
            )

            tools.add(
                McpToolDefinition(
                    id = "appfunc:$pkg:${meta.id}",
                    name = toolName,
                    title = "$shortPkg::$shortId",
                    description = desc,
                    layer = McpLayerSource.ANDROID_APP_FUNCTIONS,
                    serverId = providerId,
                    category = "appfunctions",
                    riskTier = if (isSelf) RiskTier.LOCAL_MUTATION else RiskTier.PRIVILEGED_SHELL_OR_UI,
                    parameters = meta.parameters.map { paramToSpec(it) },
                    enabled = true
                )
            )
        }

        _discoveredFlow.value = discoveredItems
        _privilegeStatusFlow.value = checkPrivilegeStatus(discoveredItems.size)
        return tools
    }

    override suspend fun invokeTool(call: McpToolCall): McpToolResult {
        val started = System.currentTimeMillis()
        val mgr = manager ?: return McpToolResult(
            callId = call.callId,
            toolName = call.toolName,
            isError = true,
            contentText = "AppFunctionManager unavailable on this device.",
            latencyMs = System.currentTimeMillis() - started
        )

        var meta = metadataByToolName[call.toolName]
        if (meta == null) {
            listTools()
            meta = metadataByToolName[call.toolName]
        }
        if (meta == null) {
            return McpToolResult(
                callId = call.callId,
                toolName = call.toolName,
                isError = true,
                contentText = "Unknown AppFunction tool: ${call.toolName}",
                latencyMs = System.currentTimeMillis() - started
            )
        }

        val isSelf = meta.packageName == appContext.packageName
        if (!isSelf && !hasExecuteAppFunctionsPermission()) {
            return McpToolResult(
                callId = call.callId,
                toolName = call.toolName,
                isError = true,
                contentText = "PRIVILEGE_REQUIRED: android.permission.EXECUTE_APP_FUNCTIONS is not granted for cross-app execution of ${meta.packageName}/${meta.id}. Assign NEXUS // CORE as Digital Assistant or grant privileged permission.",
                latencyMs = System.currentTimeMillis() - started
            )
        }

        return try {
            val data = buildAppFunctionData(meta, call)
            val request = ExecuteAppFunctionRequest(
                targetPackageName = meta.packageName,
                functionIdentifier = meta.id,
                functionParameters = data
            )
            val response = mgr.executeAppFunction(request)
            val latency = System.currentTimeMillis() - started
            when (response) {
                is ExecuteAppFunctionResponse.Success -> {
                    val rv = response.returnValue
                    val text = rv.getStringOrNull(ExecuteAppFunctionResponse.Success.PROPERTY_RETURN_VALUE)
                        ?: rv.toString()
                    McpToolResult(
                        callId = call.callId,
                        toolName = call.toolName,
                        isError = false,
                        contentText = text,
                        structuredJson = JsonPrimitive(text),
                        latencyMs = latency
                    )
                }
                is ExecuteAppFunctionResponse.Error -> {
                    val err = response.error
                    val msg = if (err is AppFunctionPermissionRequiredException) {
                        "PRIVILEGE_REQUIRED (${err.errorMessage}): EXECUTE_APP_FUNCTIONS required."
                    } else {
                        "AppFunction error (${err.javaClass.simpleName}): ${err.errorMessage}"
                    }
                    McpToolResult(
                        callId = call.callId,
                        toolName = call.toolName,
                        isError = true,
                        contentText = msg,
                        latencyMs = latency
                    )
                }
                else -> McpToolResult(
                    callId = call.callId,
                    toolName = call.toolName,
                    isError = true,
                    contentText = "Unexpected AppFunction response type: ${response::class.java.simpleName}",
                    latencyMs = latency
                )
            }
        } catch (e: AppFunctionPermissionRequiredException) {
            McpToolResult(
                callId = call.callId,
                toolName = call.toolName,
                isError = true,
                contentText = "PRIVILEGE_REQUIRED: ${e.errorMessage}",
                latencyMs = System.currentTimeMillis() - started
            )
        } catch (e: AppFunctionException) {
            McpToolResult(
                callId = call.callId,
                toolName = call.toolName,
                isError = true,
                contentText = "AppFunctionException: ${e.errorMessage}",
                latencyMs = System.currentTimeMillis() - started
            )
        } catch (se: SecurityException) {
            McpToolResult(
                callId = call.callId,
                toolName = call.toolName,
                isError = true,
                contentText = "PRIVILEGE_REQUIRED (SecurityException): ${se.message}",
                latencyMs = System.currentTimeMillis() - started
            )
        } catch (t: Throwable) {
            McpToolResult(
                callId = call.callId,
                toolName = call.toolName,
                isError = true,
                contentText = "AppFunction call failed: ${t.javaClass.simpleName}: ${t.message}",
                latencyMs = System.currentTimeMillis() - started
            )
        }
    }

    private fun buildAppFunctionData(meta: AppFunctionMetadata, call: McpToolCall): AppFunctionData {
        if (meta.parameters.isEmpty()) return AppFunctionData.EMPTY
        val builder = AppFunctionData.Builder(meta.parameters, meta.components)
        for (param in meta.parameters) {
            val rawEl = call.arguments[param.name] ?: continue
            val prim = runCatching { rawEl.jsonPrimitive }.getOrNull() ?: continue
            when (param.dataType) {
                is AppFunctionStringTypeMetadata -> prim.contentOrNull?.let { builder.setString(param.name, it) }
                is AppFunctionBooleanTypeMetadata -> prim.booleanOrNull?.let { builder.setBoolean(param.name, it) }
                is AppFunctionIntTypeMetadata -> prim.intOrNull?.let { builder.setInt(param.name, it) }
                is AppFunctionLongTypeMetadata -> prim.longOrNull?.let { builder.setLong(param.name, it) }
                is AppFunctionDoubleTypeMetadata -> prim.doubleOrNull?.let { builder.setDouble(param.name, it) }
                is AppFunctionFloatTypeMetadata -> prim.floatOrNull?.let { builder.setFloat(param.name, it) }
                else -> prim.contentOrNull?.let { builder.setString(param.name, it) }
            }
        }
        return builder.build()
    }

    private fun paramToSpec(param: AppFunctionParameterMetadata): McpParameterSpec {
        val typeName = when (param.dataType) {
            is AppFunctionBooleanTypeMetadata -> "boolean"
            is AppFunctionIntTypeMetadata, is AppFunctionLongTypeMetadata -> "integer"
            is AppFunctionFloatTypeMetadata, is AppFunctionDoubleTypeMetadata -> "number"
            else -> "string"
        }
        return McpParameterSpec(
            name = param.name,
            type = typeName,
            description = param.description.ifBlank { param.name },
            required = param.isRequired
        )
    }

    companion object {
        const val PERMISSION_EXECUTE_APP_FUNCTIONS = "android.permission.EXECUTE_APP_FUNCTIONS"
    }
}
