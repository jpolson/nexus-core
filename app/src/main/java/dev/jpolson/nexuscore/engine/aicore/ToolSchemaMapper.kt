package dev.jpolson.nexuscore.engine.aicore

import com.google.mlkit.genai.common.FunctionArgValue
import com.google.mlkit.genai.common.FunctionCall
import com.google.mlkit.genai.schema.tools.FunctionDeclaration
import com.google.mlkit.genai.schema.tools.FunctionSchema
import com.google.mlkit.genai.schema.tools.FunctionType
import dev.jpolson.nexuscore.core.contract.McpParameterSpec
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import dev.jpolson.nexuscore.engine.ParsedToolCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.UUID
import kotlin.math.min

/**
 * Maps `McpToolDefinition` into verified `com.google.mlkit.genai.schema.tools.FunctionDeclaration`
 * instances under §B6 4K-context constraints:
 * - max 8 tools per Nano turn
 * - sorted deterministically by name so AI Core implicit Prefix Cache stays byte-identical
 * - compact descriptions (<= 12 words), enums <= 6 short values, flattened object params
 * - JSON-mode fallback catalog + fuzzy tool-name recovery for Nano 4 unconstrained decoding
 */
object ToolSchemaMapper {

    const val MAX_NANO_TOOLS = 8
    private const val MAX_DESCRIPTION_WORDS = 12
    private const val MAX_ENUM_VALUES = 6

    private val lenientJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    /**
     * Select up to [maxTools] enabled tools sorted alphabetically by `name` for cache stability.
     */
    fun selectAndSortCompact(
        tools: List<McpToolDefinition>,
        maxTools: Int = MAX_NANO_TOOLS
    ): List<McpToolDefinition> =
        tools.filter { it.enabled }
            .distinctBy { it.name }
            .sortedBy { it.name }
            .take(maxTools.coerceIn(1, MAX_NANO_TOOLS))

    /**
     * Convert compact sorted tools to ML Kit GenAI `FunctionDeclaration` list using exact
     * verified constructors from `genai-schema-1.0.0.jar`.
     */
    fun toFunctionDeclarations(
        tools: List<McpToolDefinition>,
        maxTools: Int = MAX_NANO_TOOLS
    ): List<FunctionDeclaration> = selectAndSortCompact(tools, maxTools).map { tool ->
        val props = linkedMapOf<String, FunctionSchema>()
        val required = mutableListOf<String>()

        for (param in tool.parameters.sortedBy { it.name }) {
            props[param.name] = paramToFunctionSchema(param)
            if (param.required) required.add(param.name)
        }

        val paramsSchema = if (props.isEmpty()) {
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                emptyMap<String, FunctionSchema>(),
                emptyList()
            )
        } else {
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                props,
                required.ifEmpty { null }
            )
        }

        FunctionDeclaration(
            tool.name,
            compactDescription(tool.description),
            paramsSchema
        )
    }

    private fun paramToFunctionSchema(param: McpParameterSpec): FunctionSchema {
        val type = when (param.type.lowercase()) {
            "integer", "int", "long" -> FunctionType.INTEGER
            "number", "float", "double" -> FunctionType.NUMBER
            "boolean", "bool" -> FunctionType.BOOLEAN
            "array", "list" -> FunctionType.ARRAY
            "object", "map" -> FunctionType.OBJECT
            else -> FunctionType.STRING
        }
        val compactEnum = param.enumValues
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(MAX_ENUM_VALUES)
            .takeIf { it.isNotEmpty() && type == FunctionType.STRING }

        // Omit redundant parameter descriptions when the parameter name is self-evident
        val desc = if (isSelfEvidentParam(param.name)) {
            null
        } else {
            compactDescription(param.description, maxWords = 8).ifBlank { null }
        }

        return FunctionSchema(
            type,
            desc,
            null,
            null,
            compactEnum
        )
    }

    private fun isSelfEvidentParam(name: String): Boolean = name.lowercase() in setOf(
        "id", "query", "text", "body", "to", "path", "cmd", "url", "title", "name", "limit", "op"
    )

    fun compactDescription(raw: String, maxWords: Int = MAX_DESCRIPTION_WORDS): String {
        val words = raw.trim().replace(Regex("\\s+"), " ").split(' ').filter { it.isNotEmpty() }
        return if (words.size <= maxWords) {
            words.joinToString(" ")
        } else {
            words.take(maxWords).joinToString(" ")
        }
    }

    /**
     * Compact one-line tool catalog for JSON-mode fallback when `Feature.FUNCTION_CALLING`
     * is unavailable on a fallback Nano variant, or for `tool_search` results.
     */
    fun buildCompactCatalog(tools: List<McpToolDefinition>): String {
        val sorted = selectAndSortCompact(tools, maxTools = MAX_NANO_TOOLS)
        if (sorted.isEmpty()) return "(no tools available)"
        return sorted.joinToString("\n") { tool ->
            val args = tool.parameters.sortedBy { it.name }.joinToString(",") { p ->
                val req = if (p.required) "" else "?"
                val enumTag = if (p.enumValues.isNotEmpty()) {
                    ":" + p.enumValues.take(MAX_ENUM_VALUES).joinToString("|")
                } else {
                    ""
                }
                "${p.name}$req$enumTag"
            }
            "- ${tool.name}($args): ${compactDescription(tool.description, 10)}"
        }
    }

    /**
     * Exact JSON-mode system instruction suffix when `Feature.FUNCTION_CALLING` is absent.
     */
    fun buildJsonFallbackInstruction(tools: List<McpToolDefinition>): String = buildString {
        appendLine("Respond ONLY with valid JSON matching one of:")
        appendLine("1) Tool call: {\"thought\":\"short\",\"tool\":\"<name>\",\"args\":{...}}")
        appendLine("2) Final reply: {\"thought\":\"short\",\"response\":\"<answer>\"}")
        appendLine("Available tools:")
        append(buildCompactCatalog(tools))
    }

    /**
     * Convert ML Kit `FunctionCall` into domain `ParsedToolCall`, fuzzy-matching near-miss
     * tool names emitted by unconstrained Nano 4 decoding.
     */
    fun fromMlKitFunctionCall(
        call: FunctionCall,
        allowedToolNames: Set<String>
    ): ParsedToolCall {
        val resolvedName = fuzzyMatchToolName(call.name, allowedToolNames) ?: call.name
        val argsJson = buildJsonObject {
            call.arguments.forEach { (k, v) ->
                put(k, argValueToJson(v))
            }
        }
        return ParsedToolCall(
            callId = call.id?.takeIf { it.isNotBlank() } ?: "nano_${UUID.randomUUID().toString().take(8)}",
            toolName = resolvedName,
            arguments = argsJson
        )
    }

    fun argValueToJson(value: FunctionArgValue): JsonElement = when (value) {
        is FunctionArgValue.StringValue -> JsonPrimitive(value.value)
        is FunctionArgValue.IntValue -> JsonPrimitive(value.value)
        is FunctionArgValue.LongValue -> JsonPrimitive(value.value)
        is FunctionArgValue.DoubleValue -> JsonPrimitive(value.value)
        is FunctionArgValue.BoolValue -> JsonPrimitive(value.value)
        is FunctionArgValue.ListValue -> JsonArray(value.values.map { argValueToJson(it) })
        is FunctionArgValue.MapValue -> JsonObject(value.map.mapValues { (_, v) -> argValueToJson(v) })
        else -> JsonNull
    }

    /**
     * Convert a `JsonObject` into a `Map<String, Any>` suitable for ML Kit `FunctionResponsePart`.
     */
    fun jsonObjectToAnyMap(json: JsonObject): Map<String, Any> = buildMap {
        json.forEach { (key, el) ->
            jsonElementToAny(el)?.let { put(key, it) }
        }
    }

    private fun jsonElementToAny(element: JsonElement): Any? = when (element) {
        is JsonNull -> null
        is JsonPrimitive -> {
            if (element.isString) {
                element.content
            } else {
                element.booleanOrNull
                    ?: element.longOrNull
                    ?: element.doubleOrNull
                    ?: element.content
            }
        }
        is JsonArray -> element.mapNotNull { jsonElementToAny(it) }
        is JsonObject -> jsonObjectToAnyMap(element)
    }

    /**
     * Parse JSON-mode fallback output (handles markdown code fences or stray wrapper text).
     * Returns pair of (optional final text, optional parsed tool call, optional thought).
     */
    data class JsonFallbackParseResult(
        val text: String? = null,
        val thought: String? = null,
        val toolCall: ParsedToolCall? = null
    )

    fun parseJsonFallbackOutput(
        raw: String,
        allowedToolNames: Set<String>
    ): JsonFallbackParseResult {
        val cleaned = extractJsonObjectString(raw) ?: return JsonFallbackParseResult(text = raw.trim())
        return runCatching {
            val obj = lenientJson.parseToJsonElement(cleaned).jsonObject
            val thought = obj["thought"]?.jsonPrimitive?.contentOrNull
            val toolRaw = obj["tool"]?.jsonPrimitive?.contentOrNull
                ?: obj["tool_name"]?.jsonPrimitive?.contentOrNull
                ?: obj["name"]?.jsonPrimitive?.contentOrNull
            if (!toolRaw.isNullOrBlank()) {
                val resolved = fuzzyMatchToolName(toolRaw, allowedToolNames)
                if (resolved != null) {
                    val args = (obj["args"] ?: obj["arguments"])?.let {
                        runCatching { it.jsonObject }.getOrNull()
                    } ?: JsonObject(emptyMap())
                    return JsonFallbackParseResult(
                        thought = thought,
                        toolCall = ParsedToolCall(
                            callId = "nano_json_${UUID.randomUUID().toString().take(8)}",
                            toolName = resolved,
                            arguments = args
                        )
                    )
                }
            }
            val response = obj["response"]?.jsonPrimitive?.contentOrNull
                ?: obj["answer"]?.jsonPrimitive?.contentOrNull
                ?: obj["text"]?.jsonPrimitive?.contentOrNull
                ?: raw.trim()
            JsonFallbackParseResult(text = response, thought = thought)
        }.getOrElse {
            JsonFallbackParseResult(text = raw.trim())
        }
    }

    private fun extractJsonObjectString(raw: String): String? {
        val trimmed = raw.trim()
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return trimmed.substring(start, end + 1)
    }

    /**
     * Fuzzy-match near-miss tool names (case, underscores/dots/hyphens, small edit distance,
     * unique prefix/suffix). Returns null if no confident match exists.
     */
    fun fuzzyMatchToolName(candidate: String, allowedNames: Set<String>): String? {
        if (candidate.isBlank() || allowedNames.isEmpty()) return null
        if (candidate in allowedNames) return candidate

        val norm = normalizeToolToken(candidate)
        allowedNames.firstOrNull { normalizeToolToken(it) == norm }?.let { return it }

        // Unique suffix match (e.g. "phone.sms_send" vs "sms_send")
        val suffixMatches = allowedNames.filter {
            val n = normalizeToolToken(it)
            n.endsWith(norm) || norm.endsWith(n)
        }
        if (suffixMatches.size == 1 && norm.length >= 3) return suffixMatches.first()

        // Levenshtein edit distance <= 2 (or <= 3 for longer names)
        val maxDist = if (norm.length >= 10) 3 else 2
        val ranked = allowedNames
            .map { name -> name to levenshtein(norm, normalizeToolToken(name)) }
            .filter { (_, d) -> d <= maxDist }
            .sortedBy { it.second }

        return if (ranked.isNotEmpty() && (ranked.size == 1 || ranked[0].second < ranked[1].second)) {
            ranked[0].first
        } else {
            null
        }
    }

    private fun normalizeToolToken(name: String): String =
        name.lowercase().replace(Regex("[^a-z0-9]"), "")

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in a.indices) {
            curr[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                curr[j + 1] = min(min(curr[j] + 1, prev[j + 1] + 1), prev[j] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }
}
