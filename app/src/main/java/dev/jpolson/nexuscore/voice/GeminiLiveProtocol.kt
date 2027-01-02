package dev.jpolson.nexuscore.voice

import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Live Interactions REST/WebSocket payload builders, kept out of the session
 * engine so audio_config and interaction.connect stay easy to audit.
 */
object GeminiLiveProtocol {
    const val INTERACTIONS_REST_URL = "https://generativelanguage.googleapis.com/v1beta/interactions"
    const val INTERACTIONS_WS_URL = "wss://generativelanguage.googleapis.com/v1beta/interactions/live"

    fun createInteractionBody(
        mode: LiveModelMode,
        systemInstruction: String,
        voiceName: String,
        languageCode: String,
        thinkingLevel: String,
        tools: List<McpToolDefinition>,
        enableGoogleSearch: Boolean,
        silentSeedContext: String?
    ): String = buildJsonObject {
        put("model", mode.modelId)
        put("store", false)
        put("system_instruction", systemInstruction)

        if (!silentSeedContext.isNullOrBlank()) {
            put("input", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("input_mode", "silent")
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", silentSeedContext)
                        })
                    })
                })
            })
        }

        put("generation_config", buildJsonObject {
            put("thinking_level", thinkingLevel)
            put("speech_config", buildJsonArray {
                add(buildJsonObject {
                    put("voice", voiceName)
                    put("language", languageCode)
                })
            })
            put("audio_config", buildJsonObject {
                put("input_stream", "audio/pcm;rate=16000")
                if (mode == LiveModelMode.LIVE_1) {
                    put("vad_mode", "auto")
                }
            })
        })

        val toolsArray = buildToolsJsonArray(tools, enableGoogleSearch)
        if (toolsArray.isNotEmpty()) {
            put("tools", toolsArray)
        }
    }.toString()

    fun connectPayload(interactionId: String): String = buildJsonObject {
        put("event_type", "interaction.connect")
        put("id", interactionId)
        put("interaction_id", interactionId)
    }.toString()

    fun functionResultPayload(
        callId: String,
        name: String,
        isError: Boolean,
        resultText: String
    ): String = buildJsonObject {
        put("event_type", "function_result")
        put("call_id", callId)
        put("name", name)
        put("is_error", isError)
        put("result", resultText)
    }.toString()

    fun buildToolsJsonArray(
        tools: List<McpToolDefinition>,
        enableGoogleSearch: Boolean
    ): JsonArray = buildJsonArray {
        if (enableGoogleSearch) {
            add(buildJsonObject {
                put("type", "google_search")
            })
        }
        tools.filter { it.enabled }.take(16).forEach { tool ->
            add(buildJsonObject {
                put("type", "function")
                put("name", tool.name)
                put("description", tool.description.take(240))
                put("parameters", tool.rawJsonSchema ?: buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        tool.parameters.forEach { param ->
                            put(param.name, buildJsonObject {
                                put("type", param.type)
                                if (param.description.isNotBlank()) {
                                    put("description", param.description.take(120))
                                }
                                if (param.enumValues.isNotEmpty()) {
                                    put("enum", buildJsonArray {
                                        param.enumValues.forEach { add(JsonPrimitive(it)) }
                                    })
                                }
                            })
                        }
                    })
                    val required = tool.parameters.filter { it.required }.map { it.name }
                    if (required.isNotEmpty()) {
                        put("required", buildJsonArray {
                            required.forEach { add(JsonPrimitive(it)) }
                        })
                    }
                })
            })
        }
    }
}
