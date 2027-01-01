package dev.jpolson.nexuscore.mcp.nativepack

import kotlinx.serialization.Serializable

@Serializable
data class ScreenRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2

    fun contains(x: Int, y: Int): Boolean = x in left..right && y in top..bottom

    fun intersects(other: ScreenRect): Boolean =
        left < other.right && right > other.left && top < other.bottom && bottom > other.top
}

@Serializable
data class ScreenNodeInfo(
    val index: Int,
    val role: String,
    val label: String,
    val viewId: String = "",
    val packageName: String = "",
    val bounds: ScreenRect = ScreenRect(0, 0, 0, 0),
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false
)

data class ScreenDumpResult(
    val activePackage: String = "",
    val nodes: List<ScreenNodeInfo> = emptyList(),
    val error: String? = null
)

data class ScreenActionResult(
    val success: Boolean,
    val message: String
)

data class ScreenCaptureResult(
    val success: Boolean,
    val width: Int = 0,
    val height: Int = 0,
    val savedPath: String? = null,
    val message: String = ""
)

/**
 * Decoupled port implemented by `service.NexusAccessibilityService` and wired in `NexusContainer`.
 */
interface AccessibilityBridgePort {
    fun isConnected(): Boolean
    fun getNexusOverlayBounds(): List<ScreenRect> = emptyList()
    suspend fun dumpInteractiveTree(maxNodes: Int = 48): ScreenDumpResult
    suspend fun findNodes(query: String): List<ScreenNodeInfo>
    suspend fun clickNode(index: Int): ScreenActionResult
    suspend fun clickAt(x: Int, y: Int): ScreenActionResult
    suspend fun inputText(index: Int?, text: String): ScreenActionResult
    suspend fun scroll(direction: String): ScreenActionResult
    suspend fun performGesture(
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
        durationMs: Long = 320L
    ): ScreenActionResult
    suspend fun performGlobalAction(action: String): ScreenActionResult
    suspend fun captureScreen(): ScreenCaptureResult

    companion object {
        val NO_OP = object : AccessibilityBridgePort {
            override fun isConnected(): Boolean = false
            override suspend fun dumpInteractiveTree(maxNodes: Int) = ScreenDumpResult(
                error = "AccessibilityService not connected. Enable NEXUS Accessibility in Android Settings or via Shizuku."
            )
            override suspend fun findNodes(query: String) = emptyList<ScreenNodeInfo>()
            override suspend fun clickNode(index: Int) =
                ScreenActionResult(false, "AccessibilityService not connected")
            override suspend fun clickAt(x: Int, y: Int) =
                ScreenActionResult(false, "AccessibilityService not connected")
            override suspend fun inputText(index: Int?, text: String) =
                ScreenActionResult(false, "AccessibilityService not connected")
            override suspend fun scroll(direction: String) =
                ScreenActionResult(false, "AccessibilityService not connected")
            override suspend fun performGesture(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Long) =
                ScreenActionResult(false, "AccessibilityService not connected")
            override suspend fun performGlobalAction(action: String) =
                ScreenActionResult(false, "AccessibilityService not connected")
            override suspend fun captureScreen() =
                ScreenCaptureResult(false, message = "AccessibilityService not connected")
        }
    }
}

@Serializable
data class ActiveNotificationInfo(
    val key: String,
    val packageName: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val postTimeMs: Long,
    val canReply: Boolean = false
)

/**
 * Decoupled port implemented by `service.NexusNotificationListener` and wired in `NexusContainer`.
 */
interface NotificationBridgePort {
    fun isConnected(): Boolean
    suspend fun listActiveNotifications(limit: Int = 20): List<ActiveNotificationInfo>
    suspend fun replyToNotification(key: String, replyText: String): Boolean
    suspend fun clickNotification(key: String): Boolean
    suspend fun dismissNotification(key: String): Boolean

    companion object {
        val NO_OP = object : NotificationBridgePort {
            override fun isConnected(): Boolean = false
            override suspend fun listActiveNotifications(limit: Int) = emptyList<ActiveNotificationInfo>()
            override suspend fun replyToNotification(key: String, replyText: String) = false
            override suspend fun clickNotification(key: String) = false
            override suspend fun dismissNotification(key: String) = false
        }
    }
}

data class SkillSummaryInfo(
    val slug: String,
    val name: String,
    val description: String,
    val version: String
)

data class MemoryHitInfo(
    val nodeId: String,
    val label: String,
    val kind: String,
    val content: String,
    val score: Float = 1f
)

data class AutomationInfo(
    val triggerId: String,
    val name: String,
    val triggerType: String,
    val filterPattern: String,
    val cronExpr: String,
    val promptTemplate: String,
    val enabled: Boolean
)

/**
 * Decoupled port bridging `core.skills.SkillEngine`, `core.memory.SoulMemoryGraph`,
 * and Room automation triggers into `NativePhoneMcpProvider`.
 */
interface SkillMemoryBridgePort {
    suspend fun listSkills(): List<SkillSummaryInfo>
    suspend fun readSkill(slug: String): String?
    suspend fun saveSkill(slug: String, title: String, content: String): String
    suspend fun revertSkill(slug: String): String?

    suspend fun queryMemories(query: String, limit: Int = 6): List<MemoryHitInfo>
    suspend fun saveMemory(label: String, kind: String, content: String): MemoryHitInfo
    suspend fun linkMemories(fromLabel: String, relation: String, targetLabel: String): String

    suspend fun listAutomations(): List<AutomationInfo>
    suspend fun createAutomation(
        name: String,
        triggerType: String,
        filter: String,
        cron: String,
        prompt: String
    ): AutomationInfo
    suspend fun toggleAutomation(nameOrId: String, enabled: Boolean): Boolean
    suspend fun deleteAutomation(nameOrId: String): Boolean

    companion object {
        val NO_OP = object : SkillMemoryBridgePort {
            override suspend fun listSkills() = emptyList<SkillSummaryInfo>()
            override suspend fun readSkill(slug: String): String? = null
            override suspend fun saveSkill(slug: String, title: String, content: String) =
                "Skill engine not wired"
            override suspend fun revertSkill(slug: String): String? = null
            override suspend fun queryMemories(query: String, limit: Int) = emptyList<MemoryHitInfo>()
            override suspend fun saveMemory(label: String, kind: String, content: String) =
                MemoryHitInfo("", label, kind, content, 0f)
            override suspend fun linkMemories(fromLabel: String, relation: String, targetLabel: String) =
                "Memory graph not wired"
            override suspend fun listAutomations() = emptyList<AutomationInfo>()
            override suspend fun createAutomation(
                name: String,
                triggerType: String,
                filter: String,
                cron: String,
                prompt: String
            ) = AutomationInfo("", name, triggerType, filter, cron, prompt, false)
            override suspend fun toggleAutomation(nameOrId: String, enabled: Boolean) = false
            override suspend fun deleteAutomation(nameOrId: String) = false
        }
    }
}

data class CameraSnapResult(
    val success: Boolean,
    val filePath: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val message: String
)

fun interface CameraCapturePort {
    suspend fun snapPhoto(facing: String): CameraSnapResult

    companion object {
        val NO_OP = CameraCapturePort { facing ->
            CameraSnapResult(
                success = false,
                message = "CameraX capture port not active for facing=$facing (requires active voice/camera session or CAMERA permission)."
            )
        }
    }
}

fun interface CloudEscalationPort {
    suspend fun requestEscalation(reason: String, preferredModel: String?): String

    companion object {
        val DEFAULT = CloudEscalationPort { reason, preferredModel ->
            val model = preferredModel?.takeIf { it.isNotBlank() } ?: "gemini-helium"
            "ESCALATION_SIGNAL: target=$model | reason=$reason"
        }
    }
}
