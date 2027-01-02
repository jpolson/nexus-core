package dev.jpolson.nexuscore.mcp.python

import dev.jpolson.nexuscore.core.contract.McpLayerSource
import dev.jpolson.nexuscore.core.contract.McpParameterSpec
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import dev.jpolson.nexuscore.core.contract.RiskTier
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class PythonToolParameter(
    val name: String,
    val type: String = "string",
    val description: String = "",
    val required: Boolean = false,
    val enumValues: List<String> = emptyList()
)

@Serializable
data class PythonToolManifest(
    val name: String,
    val title: String,
    val description: String,
    val script: String,
    val riskTier: String = "READ_ONLY",
    val timeoutMs: Long = 15_000,
    val parameters: List<PythonToolParameter> = emptyList()
)

@Serializable
data class PythonToolCatalogFile(
    val tools: List<PythonToolManifest> = emptyList()
)

data class PythonCatalogTool(
    val manifest: PythonToolManifest,
    val scriptFile: File
) {
    val name: String get() = manifest.name
}

/**
 * Loads `catalog.json` plus scripts from a python_tools directory.
 * Rejects path traversal, missing scripts, and names that are not `py_*`.
 */
class PythonToolCatalog(
    val rootDir: File,
    val tools: List<PythonCatalogTool>
) {
    fun find(toolName: String): PythonCatalogTool? =
        tools.firstOrNull { it.name == toolName }

    fun toToolDefinitions(): List<McpToolDefinition> = tools.map { tool ->
        McpToolDefinition(
            id = "python:${tool.name}",
            name = tool.name,
            title = tool.manifest.title,
            description = tool.manifest.description,
            layer = McpLayerSource.NATIVE_PHONE_PACK,
            serverId = SERVER_ID,
            category = CATEGORY,
            riskTier = parseRisk(tool.manifest.riskTier),
            parameters = tool.manifest.parameters.map { param ->
                McpParameterSpec(
                    name = param.name,
                    type = param.type,
                    description = param.description,
                    required = param.required,
                    enumValues = param.enumValues
                )
            }
        )
    }

    companion object {
        const val SERVER_ID = "python_scripts"
        const val CATEGORY = "python_tools"
        const val ASSET_ROOT = "python_tools"
        const val CATALOG_FILE = "catalog.json"

        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }
        private val SAFE_TOOL_NAME = Regex("^py_[a-z][a-z0-9_]{1,46}$")
        private val SAFE_SCRIPT_PATH = Regex("^scripts/[A-Za-z0-9._-]+\\.py$")

        fun load(rootDir: File): PythonToolCatalog {
            val catalogFile = File(rootDir, CATALOG_FILE)
            if (!catalogFile.isFile) {
                return PythonToolCatalog(rootDir, emptyList())
            }
            val parsed = json.decodeFromString<PythonToolCatalogFile>(catalogFile.readText(Charsets.UTF_8))
            val loaded = parsed.tools.mapNotNull { manifest ->
                resolveTool(rootDir, manifest)
            }.distinctBy { it.name }
            return PythonToolCatalog(rootDir, loaded)
        }

        internal fun resolveTool(rootDir: File, manifest: PythonToolManifest): PythonCatalogTool? {
            if (!SAFE_TOOL_NAME.matches(manifest.name)) return null
            if (!SAFE_SCRIPT_PATH.matches(manifest.script)) return null
            val script = File(rootDir, manifest.script).canonicalFile
            val root = rootDir.canonicalFile
            if (!script.path.startsWith(root.path + File.separator) || !script.isFile) return null
            return PythonCatalogTool(manifest, script)
        }

        fun parseRisk(raw: String): RiskTier =
            RiskTier.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
                ?: RiskTier.PRIVILEGED_SHELL_OR_UI
    }
}
