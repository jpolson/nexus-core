package dev.jpolson.nexuscore

import android.content.Context
import dev.jpolson.nexuscore.core.memory.SoulMemoryGraph
import dev.jpolson.nexuscore.core.skills.SkillEngine
import dev.jpolson.nexuscore.core.storage.AutomationTriggerEntity
import dev.jpolson.nexuscore.core.storage.NexusRepository
import dev.jpolson.nexuscore.mcp.nativepack.AccessibilityBridgePort
import dev.jpolson.nexuscore.mcp.nativepack.ActiveNotificationInfo
import dev.jpolson.nexuscore.mcp.nativepack.AutomationInfo
import dev.jpolson.nexuscore.mcp.nativepack.MemoryHitInfo
import dev.jpolson.nexuscore.mcp.nativepack.NotificationBridgePort
import dev.jpolson.nexuscore.mcp.nativepack.ScreenActionResult
import dev.jpolson.nexuscore.mcp.nativepack.ScreenCaptureResult
import dev.jpolson.nexuscore.mcp.nativepack.ScreenDumpResult
import dev.jpolson.nexuscore.mcp.nativepack.ScreenNodeInfo
import dev.jpolson.nexuscore.mcp.nativepack.ScreenRect
import dev.jpolson.nexuscore.mcp.nativepack.SkillMemoryBridgePort
import dev.jpolson.nexuscore.mcp.nativepack.SkillSummaryInfo
import dev.jpolson.nexuscore.service.AccessibilityActionResult
import dev.jpolson.nexuscore.service.AutomationScheduler
import dev.jpolson.nexuscore.service.NexusAccessibilityService
import dev.jpolson.nexuscore.service.NexusNotificationListenerService
import dev.jpolson.nexuscore.service.ServicePortRegistry
import kotlinx.coroutines.flow.firstOrNull
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Native MCP bridge ports for accessibility, notifications, and skill/memory
 * tools. Kept out of [NexusContainer] so transcript routing is not mixed with
 * overlay snapshot wiring.
 */
class NexusMcpBridgePorts(
    private val appContext: Context,
    private val skillEngine: SkillEngine,
    private val soulMemoryGraph: SoulMemoryGraph,
    private val repository: NexusRepository,
    private val automationScheduler: AutomationScheduler
) {
    private fun AccessibilityActionResult.toScreenResult(): ScreenActionResult = when (this) {
        is AccessibilityActionResult.Success -> ScreenActionResult(true, detail)
        is AccessibilityActionResult.Rejected -> ScreenActionResult(false, "[$code] $reason")
        is AccessibilityActionResult.Failed -> ScreenActionResult(false, reason)
    }

    val accessibilityBridgePort = object : AccessibilityBridgePort {
        override fun isConnected(): Boolean = NexusAccessibilityService.isConnected.value

        override fun getNexusOverlayBounds(): List<ScreenRect> {
            val r = ServicePortRegistry.overlayBounds.value ?: return emptyList()
            return listOf(ScreenRect(r.left, r.top, r.right, r.bottom))
        }

        override suspend fun dumpInteractiveTree(maxNodes: Int): ScreenDumpResult {
            val svc = NexusAccessibilityService.instance
                ?: return AccessibilityBridgePort.NO_OP.dumpInteractiveTree(maxNodes)
            val snap = svc.dumpScreenTree()
            val mapped = snap.interactiveNodes.take(maxNodes).map { node ->
                ScreenNodeInfo(
                    index = node.index,
                    role = node.className.substringAfterLast('.'),
                    label = node.text.orEmpty().ifBlank { node.contentDescription.orEmpty() },
                    viewId = node.viewId.orEmpty(),
                    packageName = node.packageName,
                    bounds = ScreenRect(
                        node.boundsInScreen.left,
                        node.boundsInScreen.top,
                        node.boundsInScreen.right,
                        node.boundsInScreen.bottom
                    ),
                    clickable = node.clickable,
                    editable = node.editable,
                    scrollable = node.scrollable
                )
            }
            return ScreenDumpResult(activePackage = snap.activePackage.orEmpty(), nodes = mapped)
        }

        override suspend fun findNodes(query: String): List<ScreenNodeInfo> {
            val q = query.trim().lowercase()
            return dumpInteractiveTree(96).nodes.filter {
                it.label.lowercase().contains(q) ||
                    it.viewId.lowercase().contains(q) ||
                    it.role.lowercase().contains(q)
            }
        }

        override suspend fun clickNode(index: Int): ScreenActionResult {
            val svc = NexusAccessibilityService.instance
                ?: return ScreenActionResult(false, "AccessibilityService not connected")
            return svc.performClick(index.toString()).toScreenResult()
        }

        override suspend fun clickAt(x: Int, y: Int): ScreenActionResult {
            val svc = NexusAccessibilityService.instance
                ?: return ScreenActionResult(false, "AccessibilityService not connected")
            return svc.performClick("$x,$y").toScreenResult()
        }

        override suspend fun inputText(index: Int?, text: String): ScreenActionResult {
            val svc = NexusAccessibilityService.instance
                ?: return ScreenActionResult(false, "AccessibilityService not connected")
            val target = index?.toString() ?: "focused"
            return svc.performType(target, text).toScreenResult()
        }

        override suspend fun scroll(direction: String): ScreenActionResult {
            val svc = NexusAccessibilityService.instance
                ?: return ScreenActionResult(false, "AccessibilityService not connected")
            return svc.performScroll(direction = direction).toScreenResult()
        }

        override suspend fun performGesture(
            startX: Int,
            startY: Int,
            endX: Int,
            endY: Int,
            durationMs: Long
        ): ScreenActionResult {
            val svc = NexusAccessibilityService.instance
                ?: return ScreenActionResult(false, "AccessibilityService not connected")
            return svc.performGesture(
                startX = startX.toFloat(),
                startY = startY.toFloat(),
                endX = endX.toFloat(),
                endY = endY.toFloat(),
                durationMs = durationMs
            ).toScreenResult()
        }

        override suspend fun performGlobalAction(action: String): ScreenActionResult {
            val svc = NexusAccessibilityService.instance
                ?: return ScreenActionResult(false, "AccessibilityService not connected")
            return svc.performGlobalActionByName(action).toScreenResult()
        }

        override suspend fun captureScreen(): ScreenCaptureResult {
            val svc = NexusAccessibilityService.instance
                ?: return ScreenCaptureResult(false, message = "AccessibilityService not connected")
            val bmp = svc.captureScreenBitmap(hideHudTemporarily = true)
                ?: return ScreenCaptureResult(false, message = "Screenshot capture unavailable or throttled")
            val outDir = File(appContext.cacheDir, "captures").apply { mkdirs() }
            val outFile = File(outDir, "screen_${System.currentTimeMillis()}.jpg")
            FileOutputStream(outFile).use { fos ->
                bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, fos)
            }
            return ScreenCaptureResult(
                success = true,
                width = bmp.width,
                height = bmp.height,
                savedPath = outFile.absolutePath,
                message = "Captured ${bmp.width}x${bmp.height} -> ${outFile.name}"
            )
        }
    }

    val notificationBridgePort = object : NotificationBridgePort {
        override fun isConnected(): Boolean = NexusNotificationListenerService.isConnected.value

        override suspend fun listActiveNotifications(limit: Int): List<ActiveNotificationInfo> {
            return NexusNotificationListenerService.activeNotificationsFlow.value
                .take(limit)
                .map { n ->
                    ActiveNotificationInfo(
                        key = n.key,
                        packageName = n.packageName,
                        appLabel = n.packageName.substringAfterLast('.'),
                        title = n.title,
                        text = n.text,
                        postTimeMs = n.postTimeMs,
                        canReply = n.hasReplyAction
                    )
                }
        }

        override suspend fun replyToNotification(key: String, replyText: String): Boolean =
            NexusNotificationListenerService.instance?.replyToNotification(key, replyText) ?: false

        override suspend fun clickNotification(key: String): Boolean =
            NexusNotificationListenerService.instance?.triggerNotificationAction(key, 0) ?: false

        override suspend fun dismissNotification(key: String): Boolean =
            NexusNotificationListenerService.instance?.dismissNotification(key) ?: false
    }

    val skillMemoryBridgePort = object : SkillMemoryBridgePort {
        override suspend fun listSkills(): List<SkillSummaryInfo> =
            skillEngine.listSkills().map {
                SkillSummaryInfo(it.slug, it.name, it.description, it.version)
            }

        override suspend fun readSkill(slug: String): String? =
            skillEngine.getSkill(slug)?.rawContent

        override suspend fun saveSkill(slug: String, title: String, content: String): String {
            val doc = skillEngine.saveSkill(
                name = title.ifBlank { slug },
                description = "Agent-authored procedural skill",
                tags = listOf("self-evolved", "agent"),
                instructions = content,
                slug = slug
            )
            return "Saved SKILL.md '${doc.slug}' v${doc.version}"
        }

        override suspend fun revertSkill(slug: String): String? =
            skillEngine.revertToPrevious(slug)?.let { "Reverted '${it.slug}' to v${it.version}" }

        override suspend fun queryMemories(query: String, limit: Int): List<MemoryHitInfo> =
            soulMemoryGraph.queryRelevantMemoriesScored(query, limit).map { hit ->
                MemoryHitInfo(
                    nodeId = hit.node.nodeId,
                    label = hit.node.label,
                    kind = hit.node.kind,
                    content = hit.node.content,
                    score = hit.score
                )
            }

        override suspend fun saveMemory(label: String, kind: String, content: String): MemoryHitInfo {
            val node = soulMemoryGraph.addOrUpdateMemory(label = label, kind = kind, content = content)
            return MemoryHitInfo(node.nodeId, node.label, node.kind, node.content, 1f)
        }

        override suspend fun linkMemories(fromLabel: String, relation: String, targetLabel: String): String {
            val nodes = soulMemoryGraph.getAllNodes()
            val from = nodes.firstOrNull { it.label.equals(fromLabel, ignoreCase = true) }
                ?: soulMemoryGraph.addOrUpdateMemory(fromLabel, "CONCEPT", fromLabel)
            val to = nodes.firstOrNull { it.label.equals(targetLabel, ignoreCase = true) }
                ?: soulMemoryGraph.addOrUpdateMemory(targetLabel, "CONCEPT", targetLabel)
            val edge = soulMemoryGraph.linkMemories(from.nodeId, to.nodeId, relation)
            return "Linked '${from.label}' -[${edge.relation}]-> '${to.label}'"
        }

        override suspend fun listAutomations(): List<AutomationInfo> =
            repository.observeAutomationTriggers().firstOrNull().orEmpty().map {
                AutomationInfo(
                    triggerId = it.triggerId,
                    name = it.name,
                    triggerType = it.triggerType,
                    filterPattern = it.filterPattern,
                    cronExpr = it.cronExpr,
                    promptTemplate = it.promptTemplate,
                    enabled = it.enabled
                )
            }

        override suspend fun createAutomation(
            name: String,
            triggerType: String,
            filter: String,
            cron: String,
            prompt: String
        ): AutomationInfo {
            val id = "trg_${UUID.randomUUID().toString().take(8)}"
            val entity = AutomationTriggerEntity(
                triggerId = id,
                name = name,
                triggerType = triggerType.uppercase(),
                filterPattern = filter,
                cronExpr = cron,
                promptTemplate = prompt,
                enabled = true,
                lastFiredMs = 0L
            )
            repository.upsertAutomationTrigger(entity)
            if (entity.triggerType == "CRON") {
                automationScheduler.schedulePeriodicCron(id, 60L, prompt)
            }
            return AutomationInfo(id, name, entity.triggerType, filter, cron, prompt, true)
        }

        override suspend fun toggleAutomation(nameOrId: String, enabled: Boolean): Boolean {
            val all = repository.observeAutomationTriggers().firstOrNull().orEmpty()
            val target = all.firstOrNull {
                it.triggerId.equals(nameOrId, ignoreCase = true) ||
                    it.name.equals(nameOrId, ignoreCase = true)
            } ?: return false
            repository.setAutomationTriggerEnabled(target.triggerId, enabled)
            if (!enabled) automationScheduler.cancelTrigger(target.triggerId)
            return true
        }

        override suspend fun deleteAutomation(nameOrId: String): Boolean {
            val all = repository.observeAutomationTriggers().firstOrNull().orEmpty()
            val target = all.firstOrNull {
                it.triggerId.equals(nameOrId, ignoreCase = true) ||
                    it.name.equals(nameOrId, ignoreCase = true)
            } ?: return false
            automationScheduler.cancelTrigger(target.triggerId)
            repository.deleteAutomationTrigger(target.triggerId)
            return true
        }
    }
}
