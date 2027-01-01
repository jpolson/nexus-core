package dev.jpolson.nexuscore.mcp.appfunctions

import androidx.appfunctions.AppFunctionDeclaration
import androidx.appfunctions.AppFunctionSerializable
import androidx.appfunctions.AppFunctionService
import androidx.appfunctions.AppFunctionServiceEntryPoint

/**
 * Runtime hooks populated by `NexusContainer` so KSP-generated [NexusAppFunctionService]
 * can execute local AI Core, Soul memory, and skill operations with zero circular dependencies.
 */
object NexusAppFunctionHooks {
    @Volatile
    var askLocalAiCoreHandler: suspend (prompt: String) -> AiCoreQueryResult = { prompt ->
        AiCoreQueryResult(
            answer = "NEXUS AI Core hook not initialized (prompt length=${prompt.length})",
            modelId = "gemini-nano-4",
            success = false
        )
    }

    @Volatile
    var saveMemoryNoteHandler: suspend (label: String, kind: String, content: String) -> MemoryNoteSaveResult =
        { label, _, _ ->
            MemoryNoteSaveResult(
                nodeId = "",
                label = label,
                saved = false
            )
        }

    @Volatile
    var listAgentSkillsHandler: suspend (query: String?) -> AgentSkillListResult = { _ ->
        AgentSkillListResult(skills = emptyList(), count = 0)
    }
}

/**
 * Result returned by local Pixel 11 Gemini Nano 4 inference via AppFunctions.
 */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class AiCoreQueryResult(
    /** Generated response text from local Gemini Nano 4. */
    val answer: String,
    /** Model identifier that served the response. */
    val modelId: String,
    /** True when local inference completed without error. */
    val success: Boolean
)

/**
 * Result returned after persisting a note into the NEXUS Soul memory graph.
 */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class MemoryNoteSaveResult(
    /** Assigned memory node identifier in Room storage. */
    val nodeId: String,
    /** Normalized memory node label. */
    val label: String,
    /** True when the memory node was saved successfully. */
    val saved: Boolean
)

/**
 * Compact descriptor for an installed NEXUS agent skill.
 */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class AgentSkillItem(
    /** Unique skill slug identifier. */
    val slug: String,
    /** Human-readable skill title. */
    val name: String,
    /** Concise description of what the skill teaches the agent. */
    val description: String
)

/**
 * List of agent skills returned by [NexusAppFunctionsEntryPoint.listAgentSkills].
 */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class AgentSkillListResult(
    /** Matching agent skill summaries. */
    val skills: List<AgentSkillItem>,
    /** Total number of matched skills returned. */
    val count: Int
)

/**
 * Android 17 AppFunctions service entry point for NEXUS // CORE.
 * KSP generates `NexusAppFunctionService` in this package extending this abstract class.
 */
@AppFunctionServiceEntryPoint(
    serviceName = "NexusAppFunctionService",
    appFunctionXmlFileName = "app_functions_v2"
)
abstract class NexusAppFunctionsEntryPoint : AppFunctionService() {

    /**
     * Run an on-device Pixel 11 Gemini Nano 4 prompt through NEXUS // CORE.
     *
     * @param prompt User or cross-app instruction to process locally on NPU.
     * @return Local inference result containing the answer, model ID, and success flag.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = true)
    suspend fun askLocalAiCore(prompt: String): AiCoreQueryResult =
        NexusAppFunctionHooks.askLocalAiCoreHandler(prompt)

    /**
     * Save a structured fact, preference, or note into the NEXUS Soul memory graph.
     *
     * @param label Short node title for the memory note.
     * @param kind Memory node category such as FACT, PREFERENCE, CONCEPT, or SKILL.
     * @param content Detailed memory text to index for semantic retrieval.
     * @return Persistence confirmation with generated nodeId and saved status.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = true)
    suspend fun saveMemoryNote(
        label: String,
        kind: String,
        content: String
    ): MemoryNoteSaveResult = NexusAppFunctionHooks.saveMemoryNoteHandler(label, kind, content)

    /**
     * List or filter installed NEXUS // CORE agent skills.
     *
     * @param query Optional keyword filter across skill slug, name, and description.
     * @return Matching list of NEXUS agent skills.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = true)
    suspend fun listAgentSkills(query: String? = null): AgentSkillListResult =
        NexusAppFunctionHooks.listAgentSkillsHandler(query)
}
