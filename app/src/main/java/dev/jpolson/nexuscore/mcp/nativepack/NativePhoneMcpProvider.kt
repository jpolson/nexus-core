package dev.jpolson.nexuscore.mcp.nativepack

import android.content.Context
import dev.jpolson.nexuscore.bridge.omalauncher.OmaArchProotBridge
import dev.jpolson.nexuscore.bridge.shizuku.ShizukuBridge
import dev.jpolson.nexuscore.core.contract.McpLayerSource
import dev.jpolson.nexuscore.core.contract.McpParameterSpec
import dev.jpolson.nexuscore.core.contract.McpToolCall
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import dev.jpolson.nexuscore.core.contract.McpToolProvider
import dev.jpolson.nexuscore.core.contract.McpToolResult
import dev.jpolson.nexuscore.core.contract.RiskTier
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Layer 1 Native Phone MCP Provider implementing 16 Token-Compact Macro-Tools (§B6)
 * wrapping 45+ real Android capabilities, with P0 #3 Anti-Self-Approval guard and
 * <= 600-token accessibility tree compression.
 */
class NativePhoneMcpProvider(
    private val context: Context,
    private val shizukuBridge: ShizukuBridge,
    private val archBridge: OmaArchProotBridge,
    @Volatile var accessibilityPort: AccessibilityBridgePort = AccessibilityBridgePort.NO_OP,
    @Volatile var notificationPort: NotificationBridgePort = NotificationBridgePort.NO_OP,
    @Volatile var skillMemoryPort: SkillMemoryBridgePort = SkillMemoryBridgePort.NO_OP,
    @Volatile var cameraCapturePort: CameraCapturePort = CameraCapturePort.NO_OP,
    @Volatile var cloudEscalationPort: CloudEscalationPort = CloudEscalationPort.DEFAULT,
    @Volatile var allMeshToolsProvider: () -> List<McpToolDefinition> = { emptyList() },
    @Volatile var meshCallDelegate: suspend (McpToolCall) -> McpToolResult = { call ->
        McpToolResult(
            callId = call.callId,
            toolName = call.toolName,
            isError = true,
            contentText = "Mesh delegate not wired"
        )
    }
) : McpToolProvider {

    override val providerId: String = "native_phone"
    override val displayName: String = "Native Phone Pack (L1)"
    override val layer: McpLayerSource = McpLayerSource.NATIVE_PHONE_PACK

    private val healthTools = HealthConnectTools(context)
    private val pimTools = PimTools(context)
    private val deviceTools = DeviceSystemTools(context)
    private val fileMediaTools by lazy { FileMediaTools(context, cameraCapturePort) }
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    // Cache of last screen dump nodes by index for P0 #3 Anti-Self-Approval verification
    private val lastScreenNodes = ConcurrentHashMap<Int, ScreenNodeInfo>()

    override suspend fun listTools(): List<McpToolDefinition> = MACRO_TOOLS

    override suspend fun invokeTool(call: McpToolCall): McpToolResult {
        val started = System.currentTimeMillis()
        val args = call.arguments
        val (isError, text) = try {
            when (call.toolName) {
                "screen" -> handleScreen(args)
                "pim" -> pimTools.execute(
                    kind = argStr(args, "kind").orEmpty(),
                    op = argStr(args, "op").orEmpty(),
                    query = argStr(args, "query"),
                    recipient = argStr(args, "recipient"),
                    body = argStr(args, "body"),
                    title = argStr(args, "title"),
                    startEpochMs = argLong(args, "startEpochMs"),
                    endEpochMs = argLong(args, "endEpochMs")
                )
                "notif" -> handleNotif(args)
                "fs" -> fileMediaTools.handleFs(
                    op = argStr(args, "op").orEmpty(),
                    path = argStr(args, "path"),
                    content = argStr(args, "content"),
                    pattern = argStr(args, "pattern")
                )
                "health" -> healthTools.queryHealth(
                    metric = argStr(args, "metric") ?: "summary",
                    daysBack = argInt(args, "daysBack") ?: 1
                )
                "device" -> deviceTools.handleDevice(
                    op = argStr(args, "op") ?: "telemetry",
                    value = argStr(args, "value"),
                    minutes = argInt(args, "minutes"),
                    label = argStr(args, "label")
                )
                "apps" -> deviceTools.handleApps(
                    op = argStr(args, "op") ?: "list",
                    query = argStr(args, "query"),
                    packageName = argStr(args, "packageName"),
                    action = argStr(args, "action"),
                    uri = argStr(args, "uri")
                )
                "shizuku_shell" -> handleShizuku(args)
                "arch_linux" -> handleArchLinux(args)
                "skill_ops" -> handleSkillOps(args)
                "memory_ops" -> handleMemoryOps(args)
                "automation_ops" -> handleAutomationOps(args)
                "mcp_call" -> return handleMcpCall(call, args, started)
                "tool_search" -> false to searchFullCatalog(argStr(args, "query").orEmpty())
                "escalate_to_cloud_model" -> {
                    val reason = argStr(args, "reason") ?: "Task exceeds local capability"
                    val model = argStr(args, "preferredModel")
                    false to cloudEscalationPort.requestEscalation(reason, model)
                }
                "camera_snap" -> {
                    val facing = argStr(args, "facing") ?: "back"
                    val snap = fileMediaTools.snapCamera(facing)
                    (!snap.success) to buildString {
                        append(snap.message)
                        if (!snap.filePath.isNullOrBlank()) append(" path=${snap.filePath}")
                    }
                }
                else -> true to "Unknown native macro-tool '${call.toolName}'."
            }
        } catch (t: Throwable) {
            true to "Tool error (${call.toolName}): ${t.javaClass.simpleName}: ${t.message}"
        }

        return McpToolResult(
            callId = call.callId,
            toolName = call.toolName,
            isError = isError,
            contentText = text,
            structuredJson = JsonPrimitive(text),
            latencyMs = System.currentTimeMillis() - started
        )
    }

    private suspend fun handleScreen(args: JsonObject): Pair<Boolean, String> {
        val op = argStr(args, "op").orEmpty().lowercase(Locale.ROOT).trim()
        val target = argStr(args, "target")
        val text = argStr(args, "text")
        val x = argInt(args, "x")
        val y = argInt(args, "y")
        val endX = argInt(args, "endX")
        val endY = argInt(args, "endY")
        val port = accessibilityPort
        val overlayBounds = port.getNexusOverlayBounds()

        return when (op) {
            "dump" -> {
                val dump = port.dumpInteractiveTree(maxNodes = 48)
                if (dump.error != null) return true to dump.error
                val safeNodes = filterSafeNodes(dump.nodes, overlayBounds)
                lastScreenNodes.clear()
                safeNodes.forEach { lastScreenNodes[it.index] = it }
                false to formatCompactScreenDump(dump.activePackage, safeNodes)
            }

            "find" -> {
                val q = (text ?: target).orEmpty().trim()
                if (q.isEmpty()) return true to "screen find requires target or text query."
                val hits = filterSafeNodes(port.findNodes(q), overlayBounds)
                hits.forEach { lastScreenNodes[it.index] = it }
                if (hits.isEmpty()) {
                    false to "SCREEN_FIND '$q': 0 safe matches."
                } else {
                    false to formatCompactScreenDump("matches", hits)
                }
            }

            "click" -> {
                val idx = target?.toIntOrNull()
                if (idx != null) {
                    val node = lastScreenNodes[idx]
                    if (node != null && isSelfOrOverlayNode(node, overlayBounds)) {
                        return true to SELF_APPROVAL_BLOCKED_MSG
                    }
                    val res = port.clickNode(idx)
                    (!res.success) to res.message
                } else if (x != null && y != null) {
                    if (isPointInsideOverlay(x, y, overlayBounds)) {
                        return true to SELF_APPROVAL_BLOCKED_MSG
                    }
                    val res = port.clickAt(x, y)
                    (!res.success) to res.message
                } else {
                    true to "screen click requires target node index or (x, y)."
                }
            }

            "type" -> {
                val payload = text ?: return true to "screen type requires text."
                val idx = target?.toIntOrNull()
                if (idx != null) {
                    val node = lastScreenNodes[idx]
                    if (node != null && isSelfOrOverlayNode(node, overlayBounds)) {
                        return true to SELF_APPROVAL_BLOCKED_MSG
                    }
                }
                val res = port.inputText(idx, payload)
                (!res.success) to res.message
            }

            "scroll" -> {
                val dir = (target ?: text ?: "down").lowercase(Locale.ROOT)
                val res = port.scroll(dir)
                (!res.success) to res.message
            }

            "gesture" -> {
                val sx = x ?: return true to "screen gesture requires x, y, endX, endY."
                val sy = y ?: return true to "screen gesture requires x, y, endX, endY."
                val ex = endX ?: sx
                val ey = endY ?: sy
                if (isPointInsideOverlay(sx, sy, overlayBounds) || isPointInsideOverlay(ex, ey, overlayBounds)) {
                    return true to SELF_APPROVAL_BLOCKED_MSG
                }
                val res = port.performGesture(sx, sy, ex, ey)
                (!res.success) to res.message
            }

            "global" -> {
                val act = (target ?: text).orEmpty().trim()
                if (act.isEmpty()) return true to "screen global requires target (back|home|recents|notifications|quick_settings)."
                val res = port.performGlobalAction(act)
                (!res.success) to res.message
            }

            "capture" -> {
                val cap = port.captureScreen()
                (!cap.success) to buildString {
                    append(cap.message)
                    if (!cap.savedPath.isNullOrBlank()) append(" path=${cap.savedPath}")
                }
            }

            else -> true to "Unknown screen op '$op'. Use: dump|find|click|type|scroll|gesture|global|capture."
        }
    }

    private fun filterSafeNodes(
        nodes: List<ScreenNodeInfo>,
        overlayBounds: List<ScreenRect>
    ): List<ScreenNodeInfo> = nodes.filterNot { isSelfOrOverlayNode(it, overlayBounds) }

    private fun isSelfOrOverlayNode(
        node: ScreenNodeInfo,
        overlayBounds: List<ScreenRect>
    ): Boolean {
        if (node.packageName == NEXUS_PACKAGE_NAME) return true
        return overlayBounds.any { overlay -> node.bounds.intersects(overlay) }
    }

    private fun isPointInsideOverlay(
        x: Int,
        y: Int,
        overlayBounds: List<ScreenRect>
    ): Boolean = overlayBounds.any { it.contains(x, y) }

    /**
     * Compresses interactive accessibility nodes into `[12] Button "Send" (540,1820)` format
     * strictly capped <= 600 tokens (~2,000 characters).
     */
    private fun formatCompactScreenDump(activePackage: String, nodes: List<ScreenNodeInfo>): String {
        if (nodes.isEmpty()) return "SCREEN ($activePackage): 0 interactive nodes."
        val sb = StringBuilder()
        sb.append("SCREEN pkg=").append(activePackage.ifBlank { "?" }).append('\n')
        var shown = 0
        for (n in nodes) {
            val cleanLabel = n.label.replace('\n', ' ').trim().take(48)
            val line = "[${n.index}] ${n.role} \"$cleanLabel\" (${n.bounds.centerX},${n.bounds.centerY})\n"
            if (sb.length + line.length > SCREEN_DUMP_MAX_CHARS) {
                val remaining = nodes.size - shown
                if (remaining > 0) sb.append("...+$remaining more")
                break
            }
            sb.append(line)
            shown++
        }
        return sb.toString().trimEnd()
    }

    private suspend fun handleNotif(args: JsonObject): Pair<Boolean, String> {
        val op = argStr(args, "op").orEmpty().lowercase(Locale.ROOT).trim()
        val key = argStr(args, "key")
        val replyText = argStr(args, "replyText")
        val port = notificationPort

        if (!port.isConnected()) {
            return true to "NotificationListener not connected. Enable NEXUS in Notification Access Settings."
        }
        return when (op) {
            "list" -> {
                val items = port.listActiveNotifications(20)
                if (items.isEmpty()) {
                    false to "NOTIFS: 0 active notifications."
                } else {
                    val text = items.joinToString("\n") { n ->
                        val replyTag = if (n.canReply) " [REPLYABLE]" else ""
                        "[${n.key}] ${n.appLabel}$replyTag: ${n.title} — ${n.text.take(120)}"
                    }
                    false to text.take(SCREEN_DUMP_MAX_CHARS)
                }
            }
            "reply" -> {
                if (key.isNullOrBlank() || replyText.isNullOrBlank()) {
                    return true to "notif reply requires key and replyText."
                }
                val ok = port.replyToNotification(key, replyText)
                (!ok) to if (ok) "Replied to notification $key." else "Failed to reply to $key."
            }
            "click" -> {
                if (key.isNullOrBlank()) return true to "notif click requires key."
                val ok = port.clickNotification(key)
                (!ok) to if (ok) "Clicked notification $key." else "Failed to click $key."
            }
            "dismiss" -> {
                if (key.isNullOrBlank()) return true to "notif dismiss requires key."
                val ok = port.dismissNotification(key)
                (!ok) to if (ok) "Dismissed notification $key." else "Failed to dismiss $key."
            }
            else -> true to "Unknown notif op '$op'. Use: list|reply|click|dismiss."
        }
    }

    private suspend fun handleShizuku(args: JsonObject): Pair<Boolean, String> {
        val op = argStr(args, "op").orEmpty().lowercase(Locale.ROOT).trim()
        val command = argStr(args, "command")
        val permission = argStr(args, "permission")
        return when (op) {
            "status" -> {
                val st = shizukuBridge.refreshState()
                false to "SHIZUKU: alive=${st.binderAlive} | granted=${st.permissionGranted} | version=${st.versionLabel} | selinux=${st.seLinuxContext ?: "—"}"
            }
            "exec" -> {
                val cmd = command.orEmpty().trim()
                if (cmd.isEmpty()) return true to "shizuku_shell exec requires command."
                val res = shizukuBridge.executeShell(cmd)
                val out = buildString {
                    if (res.errorMessage != null) appendLine(res.errorMessage)
                    if (res.stdout.isNotBlank()) appendLine(res.stdout)
                    if (res.stderr.isNotBlank()) appendLine("STDERR: ${res.stderr}")
                    if (isEmpty()) append("exit=${res.exitCode}")
                }.trim()
                (!res.isSuccess) to out.take(3000)
            }
            "unlock_restricted" -> {
                val res = shizukuBridge.unlockRestrictedSettings(enableAccessibility = true)
                (!res.restrictedSettingsUnlocked) to res.summary
            }
            "grant_perm" -> {
                val perm = permission.orEmpty().trim()
                if (perm.isEmpty()) return true to "shizuku_shell grant_perm requires permission."
                val res = shizukuBridge.grantRuntimePermission(perm)
                (!res.isSuccess) to (res.errorMessage ?: res.stdout.ifBlank { "Granted $perm (exit=${res.exitCode})" })
            }
            else -> true to "Unknown shizuku_shell op '$op'. Use: status|exec|unlock_restricted|grant_perm."
        }
    }

    private suspend fun handleArchLinux(args: JsonObject): Pair<Boolean, String> {
        val op = argStr(args, "op").orEmpty().lowercase(Locale.ROOT).trim()
        val command = argStr(args, "command")
        val mcpServer = argStr(args, "mcpServer")
        val mcpTool = argStr(args, "mcpTool")
        val mcpArgsJson = argStr(args, "mcpArgsJson")

        return when (op) {
            "ping", "status" -> {
                archBridge.ping().fold(
                    onSuccess = { st -> false to "ARCH_PROOT ONLINE (${st.lastPingMs}ms): ${st.kernelInfo}" },
                    onFailure = { err -> true to "ARCH_PROOT OFFLINE: ${err.message}" }
                )
            }
            "exec" -> {
                val cmd = command.orEmpty().trim()
                if (cmd.isEmpty()) return true to "arch_linux exec requires command."
                val res = archBridge.execBash(cmd)
                res.isError to formatArchExec(res.exitCode, res.stdout, res.stderr)
            }
            "pacman" -> {
                val res = archBridge.listPackages(command)
                res.isError to formatArchExec(res.exitCode, res.stdout, res.stderr)
            }
            "omalauncher" -> {
                val res = archBridge.omalauncherCli(command.orEmpty())
                res.isError to formatArchExec(res.exitCode, res.stdout, res.stderr)
            }
            "stdio_list" -> {
                val res = archBridge.listStdioMcpServers()
                res.isError to formatArchExec(res.exitCode, res.stdout, res.stderr)
            }
            "stdio_call" -> {
                val srv = mcpServer.orEmpty().trim()
                val tool = mcpTool.orEmpty().trim()
                if (srv.isEmpty() || tool.isEmpty()) {
                    return true to "arch_linux stdio_call requires mcpServer and mcpTool."
                }
                val parsedArgs = if (!mcpArgsJson.isNullOrBlank()) {
                    runCatching { json.parseToJsonElement(mcpArgsJson) }.getOrElse { buildJsonObject { } }
                } else {
                    buildJsonObject { }
                }
                val res = archBridge.callStdioMcp(srv, tool, parsedArgs)
                res.isError to formatArchExec(res.exitCode, res.stdout, res.stderr)
            }
            else -> true to "Unknown arch_linux op '$op'. Use: ping|exec|pacman|omalauncher|stdio_list|stdio_call."
        }
    }

    private fun formatArchExec(exitCode: Int, stdout: String, stderr: String): String = buildString {
        if (stdout.isNotBlank()) appendLine(stdout.trimEnd())
        if (stderr.isNotBlank()) appendLine("STDERR: ${stderr.trimEnd()}")
        if (isEmpty()) append("exit=$exitCode")
    }.trim().take(3200)

    private suspend fun handleSkillOps(args: JsonObject): Pair<Boolean, String> {
        val op = argStr(args, "op").orEmpty().lowercase(Locale.ROOT).trim()
        val slug = argStr(args, "slug").orEmpty().trim()
        val title = argStr(args, "title").orEmpty().trim()
        val content = argStr(args, "content").orEmpty()
        return when (op) {
            "list" -> {
                val list = skillMemoryPort.listSkills()
                false to if (list.isEmpty()) {
                    "SKILLS: none."
                } else {
                    list.joinToString("\n") { "[${it.slug}@${it.version}] ${it.name}: ${it.description}" }
                }
            }
            "read" -> {
                if (slug.isEmpty()) return true to "skill_ops read requires slug."
                val body = skillMemoryPort.readSkill(slug)
                if (body == null) true to "Skill '$slug' not found." else false to body.take(2400)
            }
            "save" -> {
                if (slug.isEmpty() || content.isBlank()) {
                    return true to "skill_ops save requires slug and content."
                }
                false to skillMemoryPort.saveSkill(slug, title.ifEmpty { slug }, content)
            }
            "revert" -> {
                if (slug.isEmpty()) return true to "skill_ops revert requires slug."
                val reverted = skillMemoryPort.revertSkill(slug)
                if (reverted == null) true to "No previous revision for '$slug'." else false to "Reverted '$slug':\n${reverted.take(800)}"
            }
            else -> true to "Unknown skill_ops op '$op'. Use: list|read|save|revert."
        }
    }

    private suspend fun handleMemoryOps(args: JsonObject): Pair<Boolean, String> {
        val op = argStr(args, "op").orEmpty().lowercase(Locale.ROOT).trim()
        val query = argStr(args, "query").orEmpty()
        val label = argStr(args, "label").orEmpty().trim()
        val kind = argStr(args, "kind").orEmpty().ifBlank { "FACT" }
        val content = argStr(args, "content").orEmpty()
        val relation = argStr(args, "relation").orEmpty().ifBlank { "RELATED_TO" }
        val targetLabel = argStr(args, "targetLabel").orEmpty().trim()

        return when (op) {
            "query" -> {
                val hits = skillMemoryPort.queryMemories(query, limit = 6)
                false to if (hits.isEmpty()) {
                    "MEMORY: 0 hits."
                } else {
                    hits.joinToString("\n") { "[${it.kind}] ${it.label}: ${it.content}" }
                }
            }
            "save" -> {
                if (label.isEmpty() || content.isBlank()) {
                    return true to "memory_ops save requires label and content."
                }
                val saved = skillMemoryPort.saveMemory(label, kind, content)
                false to "Saved memory node ${saved.nodeId} [${saved.kind}] ${saved.label}"
            }
            "link" -> {
                if (label.isEmpty() || targetLabel.isEmpty()) {
                    return true to "memory_ops link requires label and targetLabel."
                }
                false to skillMemoryPort.linkMemories(label, relation, targetLabel)
            }
            else -> true to "Unknown memory_ops op '$op'. Use: query|save|link."
        }
    }

    private suspend fun handleAutomationOps(args: JsonObject): Pair<Boolean, String> {
        val op = argStr(args, "op").orEmpty().lowercase(Locale.ROOT).trim()
        val name = argStr(args, "name").orEmpty().trim()
        val triggerType = argStr(args, "triggerType").orEmpty().ifBlank { "CRON" }
        val filter = argStr(args, "filter").orEmpty()
        val cron = argStr(args, "cron").orEmpty()
        val prompt = argStr(args, "prompt").orEmpty()

        return when (op) {
            "list" -> {
                val items = skillMemoryPort.listAutomations()
                false to if (items.isEmpty()) {
                    "AUTOMATIONS: 0 triggers."
                } else {
                    items.joinToString("\n") {
                        "[${it.triggerId}] ${it.name} (${it.triggerType}, enabled=${it.enabled}) cron='${it.cronExpr}' filter='${it.filterPattern}'"
                    }
                }
            }
            "create" -> {
                if (name.isEmpty() || prompt.isBlank()) {
                    return true to "automation_ops create requires name and prompt."
                }
                val created = skillMemoryPort.createAutomation(name, triggerType, filter, cron, prompt)
                false to "Created trigger ${created.triggerId}: ${created.name} (${created.triggerType})"
            }
            "enable", "disable" -> {
                if (name.isEmpty()) return true to "automation_ops $op requires name."
                val ok = skillMemoryPort.toggleAutomation(name, enabled = (op == "enable"))
                (!ok) to if (ok) "Trigger '$name' ${op}d." else "Trigger '$name' not found."
            }
            "delete" -> {
                if (name.isEmpty()) return true to "automation_ops delete requires name."
                val ok = skillMemoryPort.deleteAutomation(name)
                (!ok) to if (ok) "Deleted trigger '$name'." else "Trigger '$name' not found."
            }
            else -> true to "Unknown automation_ops op '$op'. Use: list|create|enable|disable|delete."
        }
    }

    private suspend fun handleMcpCall(
        outerCall: McpToolCall,
        args: JsonObject,
        started: Long
    ): McpToolResult {
        val serverId = argStr(args, "serverId").orEmpty().trim()
        val toolName = argStr(args, "toolName").orEmpty().trim()
        val argsJsonStr = argStr(args, "argsJson")
        if (toolName.isEmpty()) {
            return McpToolResult(
                callId = outerCall.callId,
                toolName = outerCall.toolName,
                isError = true,
                contentText = "mcp_call requires toolName.",
                latencyMs = System.currentTimeMillis() - started
            )
        }
        val innerArgs = if (!argsJsonStr.isNullOrBlank()) {
            runCatching { json.parseToJsonElement(argsJsonStr).jsonObject }.getOrElse { buildJsonObject { } }
        } else {
            buildJsonObject { }
        }
        val resolvedName = if (serverId.isNotBlank() && !toolName.startsWith("${serverId}_")) {
            val meshTools = allMeshToolsProvider()
            val match = meshTools.firstOrNull {
                it.serverId == serverId && (it.name == toolName || it.id.endsWith(":$toolName"))
            }
            match?.name ?: toolName
        } else {
            toolName
        }
        return meshCallDelegate(
            McpToolCall(
                callId = "mesh_${UUID.randomUUID().toString().take(8)}",
                toolName = resolvedName,
                arguments = innerArgs,
                requestedByVenue = outerCall.requestedByVenue,
                sessionId = outerCall.sessionId
            )
        )
    }

    /**
     * Searches both the full 45+ Layer 1 capability catalog and live L2–L4 tools,
     * returning compact `server:tool(arg1,arg2)` signatures.
     */
    fun searchFullCatalog(query: String): String {
        val tokens = query.lowercase(Locale.ROOT)
            .split(Regex("[^a-z0-9_]+"))
            .filter { it.length >= 2 }

        val entries = mutableListOf<Pair<Int, String>>()

        for (cap in FULL_45_CAPABILITIES) {
            val score = scoreMatch(tokens, "${cap.server}:${cap.signature} ${cap.hint}")
            if (tokens.isEmpty() || score > 0) {
                entries.add(score to "${cap.server}:${cap.signature} -> ${cap.hint}")
            }
        }

        for (tool in allMeshToolsProvider()) {
            if (tool.layer == McpLayerSource.NATIVE_PHONE_PACK) continue
            val params = tool.parameters.joinToString(",") { it.name }
            val sig = "${tool.serverId}:${tool.name}($params)"
            val score = scoreMatch(tokens, "$sig ${tool.description} ${tool.category}")
            if (tokens.isEmpty() || score > 0) {
                entries.add(score to "$sig — ${tool.description.take(60)}")
            }
        }

        val top = entries.sortedByDescending { it.first }.take(15).map { it.second }
        return if (top.isEmpty()) {
            "No matching capabilities for '$query'."
        } else {
            top.joinToString("\n")
        }
    }

    private fun scoreMatch(tokens: List<String>, haystack: String): Int {
        if (tokens.isEmpty()) return 1
        val lower = haystack.lowercase(Locale.ROOT)
        return tokens.count { lower.contains(it) }
    }

    private fun argStr(obj: JsonObject, key: String): String? =
        obj[key]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }

    private fun argInt(obj: JsonObject, key: String): Int? =
        obj[key]?.let { runCatching { it.jsonPrimitive.intOrNull }.getOrNull() }

    private fun argLong(obj: JsonObject, key: String): Long? =
        obj[key]?.let { runCatching { it.jsonPrimitive.longOrNull }.getOrNull() }

    private data class CapabilityCatalogEntry(
        val server: String,
        val signature: String,
        val hint: String
    )

    companion object {
        const val NEXUS_PACKAGE_NAME = "dev.jpolson.nexuscore"
        private const val SCREEN_DUMP_MAX_CHARS = 2000
        private const val SELF_APPROVAL_BLOCKED_MSG =
            "BLOCKED: P0 #3 Anti-Self-Approval forbids targeting dev.jpolson.nexuscore or NEXUS overlay bounds."

        private fun p(
            name: String,
            type: String,
            desc: String,
            req: Boolean = false,
            enums: List<String> = emptyList()
        ) = McpParameterSpec(name = name, type = type, description = desc, required = req, enumValues = enums)

        /**
         * 16 Token-Compact Macro-Tools (§B6: descriptions <= 12 words, flat primitive args).
         */
        val MACRO_TOOLS: List<McpToolDefinition> = listOf(
            McpToolDefinition(
                id = "native:screen",
                name = "screen",
                title = "Screen UI",
                description = "Inspect and automate Android screen UI safely.",
                layer = McpLayerSource.NATIVE_PHONE_PACK,
                serverId = "native_phone",
                category = "screen_ui",
                riskTier = RiskTier.PRIVILEGED_SHELL_OR_UI,
                parameters = listOf(
                    p("op", "string", "Action", true, listOf("dump", "find", "click", "type", "scroll", "gesture")),
                    p("target", "string", "Node index or global action"),
                    p("text", "string", "Input or search text"),
                    p("x", "integer", "Start X coordinate"),
                    p("y", "integer", "Start Y coordinate"),
                    p("endX", "integer", "End X coordinate"),
                    p("endY", "integer", "End Y coordinate")
                )
            ),
            McpToolDefinition(
                id = "native:pim",
                name = "pim",
                title = "PIM & Comms",
                description = "Read or act on contacts, SMS, calls, and calendar.",
                layer = McpLayerSource.NATIVE_PHONE_PACK,
                serverId = "native_phone",
                category = "pim_comms",
                riskTier = RiskTier.LOCAL_MUTATION,
                parameters = listOf(
                    p("kind", "string", "PIM domain", true, listOf("contacts", "sms", "calls", "calendar")),
                    p("op", "string", "Operation", true, listOf("read", "search", "send", "dial", "call", "create")),
                    p("query", "string", "Search filter"),
                    p("recipient", "string", "Phone number"),
                    p("body", "string", "Message or notes"),
                    p("title", "string", "Calendar event title"),
                    p("startEpochMs", "integer", "Start epoch ms"),
                    p("endEpochMs", "integer", "End epoch ms")
                )
            ),
            McpToolDefinition(
                id = "native:notif",
                name = "notif",
                title = "Notifications",
                description = "List, reply, click, or dismiss active notifications.",
                layer = McpLayerSource.NATIVE_PHONE_PACK,
                serverId = "native_phone",
                category = "notifications",
                riskTier = RiskTier.LOCAL_MUTATION,
                parameters = listOf(
                    p("op", "string", "Operation", true, listOf("list", "reply", "click", "dismiss")),
                    p("key", "string", "Notification key"),
                    p("replyText", "string", "Direct reply text")
                )
            ),
            McpToolDefinition(
                id = "native:fs",
                name = "fs",
                title = "Filesystem",
                description = "List, read, write, or search local files.",
                layer = McpLayerSource.NATIVE_PHONE_PACK,
                serverId = "native_phone",
                category = "files_media",
                riskTier = RiskTier.LOCAL_MUTATION,
                parameters = listOf(
                    p("op", "string", "Operation", true, listOf("list", "read", "write", "search")),
                    p("path", "string", "File or folder path"),
                    p("content", "string", "Text content to write"),
                    p("pattern", "string", "Filename or grep pattern")
                )
            ),
            McpToolDefinition(
                id = "native:health",
                name = "health",
                title = "Health Connect",
                description = "Read steps, sleep, heart rate from Health Connect.",
                layer = McpLayerSource.NATIVE_PHONE_PACK,
                serverId = "native_phone",
                category = "health",
                riskTier = RiskTier.READ_ONLY,
                parameters = listOf(
                    p("metric", "string", "Metric", true, listOf("steps", "sleep", "heart_rate", "resting_hr", "summary")),
                    p("daysBack", "integer", "Lookback days")
                )
            ),
            McpToolDefinition(
                id = "native:device",
                name = "device",
                title = "Device Controls",
                description = "Read telemetry, location, sensors or control torch, volume, alarms.",
                layer = McpLayerSource.NATIVE_PHONE_PACK,
                serverId = "native_phone",
                category = "device_sys",
                riskTier = RiskTier.LOCAL_MUTATION,
                parameters = listOf(
                    p("op", "string", "Operation", true, listOf("telemetry", "location", "sensors", "flashlight", "volume", "alarm")),
                    p("value", "string", "Value or setting key"),
                    p("minutes", "integer", "Timer minutes"),
                    p("label", "string", "Alarm or stream label")
                )
            ),
            McpToolDefinition(
                id = "native:apps",
                name = "apps",
                title = "Apps & Intents",
                description = "List installed apps, launch packages, or fire intents.",
                layer = McpLayerSource.NATIVE_PHONE_PACK,
                serverId = "native_phone",
                category = "apps_intents",
                riskTier = RiskTier.LOCAL_MUTATION,
                parameters = listOf(
                    p("op", "string", "Operation", true, listOf("list", "launch", "intent", "share")),
                    p("query", "string", "Search or share text"),
                    p("packageName", "string", "Android package name"),
                    p("action", "string", "Intent action"),
                    p("uri", "string", "Intent data URI")
                )
            ),
            McpToolDefinition(
                id = "native:shizuku_shell",
                name = "shizuku_shell",
                title = "Shizuku ADB Shell",
                description = "Run privileged ADB shell commands or unlock sideload settings.",
                layer = McpLayerSource.NATIVE_PHONE_PACK,
                serverId = "native_phone",
                category = "shizuku",
                riskTier = RiskTier.PRIVILEGED_SHELL_OR_UI,
                parameters = listOf(
                    p("op", "string", "Operation", true, listOf("status", "exec", "unlock_restricted", "grant_perm")),
                    p("command", "string", "Shell command"),
                    p("permission", "string", "Android runtime permission")
                )
            ),
            McpToolDefinition(
                id = "native:arch_linux",
                name = "arch_linux",
                title = "Arch Linux Proot",
                description = "Execute bash, pacman, omalauncher, or stdio MCP in Arch.",
                layer = McpLayerSource.NATIVE_PHONE_PACK,
                serverId = "native_phone",
                category = "arch_linux",
                riskTier = RiskTier.PRIVILEGED_SHELL_OR_UI,
                parameters = listOf(
                    p("op", "string", "Operation", true, listOf("ping", "exec", "pacman", "omalauncher", "stdio_list", "stdio_call")),
                    p("command", "string", "Bash command or query"),
                    p("mcpServer", "string", "Stdio MCP command"),
                    p("mcpTool", "string", "Stdio MCP tool"),
                    p("mcpArgsJson", "string", "JSON args string")
                )
            ),
            McpToolDefinition(
                id = "native:skill_ops",
                name = "skill_ops",
                title = "Agent Skills",
                description = "List, read, save, or revert SKILL.md agent instructions.",
                layer = McpLayerSource.NATIVE_PHONE_PACK,
                serverId = "native_phone",
                category = "memory_skills",
                riskTier = RiskTier.LOCAL_MUTATION,
                parameters = listOf(
                    p("op", "string", "Operation", true, listOf("list", "read", "save", "revert")),
                    p("slug", "string", "Skill slug"),
                    p("title", "string", "Skill title"),
                    p("content", "string", "Markdown skill body")
                )
            ),
            McpToolDefinition(
                id = "native:memory_ops",
                name = "memory_ops",
                title = "Soul Memory",
                description = "Query, save, or link Soul graph memory nodes.",
                layer = McpLayerSource.NATIVE_PHONE_PACK,
                serverId = "native_phone",
                category = "memory_skills",
                riskTier = RiskTier.LOCAL_MUTATION,
                parameters = listOf(
                    p("op", "string", "Operation", true, listOf("query", "save", "link")),
                    p("query", "string", "Semantic search query"),
                    p("label", "string", "Node label"),
                    p("kind", "string", "FACT|CONCEPT|PERSON|SKILL"),
                    p("content", "string", "Memory content"),
                    p("relation", "string", "Graph edge relation"),
                    p("targetLabel", "string", "Target node label")
                )
            ),
            McpToolDefinition(
                id = "native:automation_ops",
                name = "automation_ops",
                title = "Automations",
                description = "List, create, toggle, or delete reactive automation triggers.",
                layer = McpLayerSource.NATIVE_PHONE_PACK,
                serverId = "native_phone",
                category = "memory_skills",
                riskTier = RiskTier.LOCAL_MUTATION,
                parameters = listOf(
                    p("op", "string", "Operation", true, listOf("list", "create", "enable", "disable", "delete")),
                    p("name", "string", "Trigger name or ID"),
                    p("triggerType", "string", "CRON|NOTIFICATION|SMS|CHARGING"),
                    p("filter", "string", "Event filter pattern"),
                    p("cron", "string", "Cron schedule expression"),
                    p("prompt", "string", "Prompt template")
                )
            ),
            McpToolDefinition(
                id = "native:mcp_call",
                name = "mcp_call",
                title = "MCP Mesh Call",
                description = "Invoke any discovered L2 AppFunction or L4 remote tool.",
                layer = McpLayerSource.NATIVE_PHONE_PACK,
                serverId = "native_phone",
                category = "mesh_meta",
                riskTier = RiskTier.EXTERNAL_NETWORK,
                parameters = listOf(
                    p("serverId", "string", "Target MCP server ID"),
                    p("toolName", "string", "Target tool name", true),
                    p("argsJson", "string", "JSON arguments object")
                )
            ),
            McpToolDefinition(
                id = "native:tool_search",
                name = "tool_search",
                title = "Tool Search",
                description = "Search all L1-L4 capabilities returning compact tool signatures.",
                layer = McpLayerSource.NATIVE_PHONE_PACK,
                serverId = "native_phone",
                category = "mesh_meta",
                riskTier = RiskTier.READ_ONLY,
                parameters = listOf(
                    p("query", "string", "Capability search keywords", true)
                )
            ),
            McpToolDefinition(
                id = "native:escalate_to_cloud_model",
                name = "escalate_to_cloud_model",
                title = "Escalate to Cloud",
                description = "Request cloud Gemini escalation when task exceeds local Nano.",
                layer = McpLayerSource.NATIVE_PHONE_PACK,
                serverId = "native_phone",
                category = "mesh_meta",
                riskTier = RiskTier.EXTERNAL_NETWORK,
                parameters = listOf(
                    p("reason", "string", "Why local Nano is insufficient", true),
                    p("preferredModel", "string", "Optional target model")
                )
            ),
            McpToolDefinition(
                id = "native:camera_snap",
                name = "camera_snap",
                title = "Camera Snap",
                description = "Capture a still photo from front or back camera.",
                layer = McpLayerSource.NATIVE_PHONE_PACK,
                serverId = "native_phone",
                category = "files_media",
                riskTier = RiskTier.LOCAL_MUTATION,
                parameters = listOf(
                    p("facing", "string", "Camera lens", false, listOf("back", "front"))
                )
            )
        )

        // Full 45+ capability index backing `tool_search`
        private val FULL_45_CAPABILITIES = listOf(
            CapabilityCatalogEntry("native_phone", "screen_dump()", "screen(op='dump')"),
            CapabilityCatalogEntry("native_phone", "screen_find(text)", "screen(op='find',text=...)"),
            CapabilityCatalogEntry("native_phone", "screen_click(index|x,y)", "screen(op='click',target='12')"),
            CapabilityCatalogEntry("native_phone", "screen_type(index,text)", "screen(op='type',target='12',text=...)"),
            CapabilityCatalogEntry("native_phone", "screen_scroll(dir)", "screen(op='scroll',target='down|up')"),
            CapabilityCatalogEntry("native_phone", "screen_gesture(x,y,endX,endY)", "screen(op='gesture',x=...,y=...,endX=...,endY=...)"),
            CapabilityCatalogEntry("native_phone", "screen_global(action)", "screen(op='global',target='back|home|recents')"),
            CapabilityCatalogEntry("native_phone", "screen_capture()", "screen(op='capture')"),
            CapabilityCatalogEntry("native_phone", "contacts_search(query)", "pim(kind='contacts',op='search',query=...)"),
            CapabilityCatalogEntry("native_phone", "sms_read(query)", "pim(kind='sms',op='read',query=...)"),
            CapabilityCatalogEntry("native_phone", "sms_send(recipient,body)", "pim(kind='sms',op='send',recipient=...,body=...)"),
            CapabilityCatalogEntry("native_phone", "calls_read(query)", "pim(kind='calls',op='read',query=...)"),
            CapabilityCatalogEntry("native_phone", "phone_dial(recipient)", "pim(kind='calls',op='dial',recipient=...)"),
            CapabilityCatalogEntry("native_phone", "phone_call(recipient)", "pim(kind='calls',op='call',recipient=...)"),
            CapabilityCatalogEntry("native_phone", "calendar_read(query,startEpochMs,endEpochMs)", "pim(kind='calendar',op='read',...)"),
            CapabilityCatalogEntry("native_phone", "calendar_create(title,startEpochMs,endEpochMs,body)", "pim(kind='calendar',op='create',...)"),
            CapabilityCatalogEntry("native_phone", "notif_list()", "notif(op='list')"),
            CapabilityCatalogEntry("native_phone", "notif_reply(key,replyText)", "notif(op='reply',key=...,replyText=...)"),
            CapabilityCatalogEntry("native_phone", "notif_click(key)", "notif(op='click',key=...)"),
            CapabilityCatalogEntry("native_phone", "notif_dismiss(key)", "notif(op='dismiss',key=...)"),
            CapabilityCatalogEntry("native_phone", "fs_list(path)", "fs(op='list',path=...)"),
            CapabilityCatalogEntry("native_phone", "fs_read(path)", "fs(op='read',path=...)"),
            CapabilityCatalogEntry("native_phone", "fs_write(path,content)", "fs(op='write',path=...,content=...)"),
            CapabilityCatalogEntry("native_phone", "fs_search(path,pattern)", "fs(op='search',path=...,pattern=...)"),
            CapabilityCatalogEntry("native_phone", "health_steps(daysBack)", "health(metric='steps',daysBack=1)"),
            CapabilityCatalogEntry("native_phone", "health_sleep(daysBack)", "health(metric='sleep',daysBack=1)"),
            CapabilityCatalogEntry("native_phone", "health_heart_rate(daysBack)", "health(metric='heart_rate',daysBack=1)"),
            CapabilityCatalogEntry("native_phone", "health_resting_hr(daysBack)", "health(metric='resting_hr',daysBack=7)"),
            CapabilityCatalogEntry("native_phone", "device_telemetry()", "device(op='telemetry')"),
            CapabilityCatalogEntry("native_phone", "device_location()", "device(op='location')"),
            CapabilityCatalogEntry("native_phone", "device_sensors()", "device(op='sensors')"),
            CapabilityCatalogEntry("native_phone", "device_flashlight(on|off)", "device(op='flashlight',value='on')"),
            CapabilityCatalogEntry("native_phone", "device_volume(pct,stream)", "device(op='volume',value='50',label='music')"),
            CapabilityCatalogEntry("native_phone", "device_alarm(hhmm,label)", "device(op='alarm',value='07:30',label=...)"),
            CapabilityCatalogEntry("native_phone", "device_timer(minutes,label)", "device(op='timer',minutes=5,label=...)"),
            CapabilityCatalogEntry("native_phone", "device_clipboard(value?)", "device(op='clipboard',value=...)"),
            CapabilityCatalogEntry("native_phone", "device_settings_read(ns:key)", "device(op='settings_read',value='secure:...')"),
            CapabilityCatalogEntry("native_phone", "apps_list(query)", "apps(op='list',query=...)"),
            CapabilityCatalogEntry("native_phone", "apps_launch(packageName)", "apps(op='launch',packageName=...)"),
            CapabilityCatalogEntry("native_phone", "apps_intent(action,uri,packageName)", "apps(op='intent',action=...,uri=...)"),
            CapabilityCatalogEntry("native_phone", "apps_share(query)", "apps(op='share',query=...)"),
            CapabilityCatalogEntry("native_phone", "shizuku_status()", "shizuku_shell(op='status')"),
            CapabilityCatalogEntry("native_phone", "shizuku_exec(command)", "shizuku_shell(op='exec',command=...)"),
            CapabilityCatalogEntry("native_phone", "shizuku_unlock_restricted()", "shizuku_shell(op='unlock_restricted')"),
            CapabilityCatalogEntry("native_phone", "shizuku_grant_perm(permission)", "shizuku_shell(op='grant_perm',permission=...)"),
            CapabilityCatalogEntry("native_phone", "arch_ping()", "arch_linux(op='ping')"),
            CapabilityCatalogEntry("native_phone", "arch_exec_bash(command)", "arch_linux(op='exec',command=...)"),
            CapabilityCatalogEntry("native_phone", "arch_pacman(query)", "arch_linux(op='pacman',command=...)"),
            CapabilityCatalogEntry("native_phone", "arch_omalauncher_cli(args)", "arch_linux(op='omalauncher',command=...)"),
            CapabilityCatalogEntry("native_phone", "arch_stdio_mcp(mcpServer,mcpTool,mcpArgsJson)", "arch_linux(op='stdio_call',...)"),
            CapabilityCatalogEntry("native_phone", "skill_manage(op,slug,title,content)", "skill_ops(op='list|read|save|revert',...)"),
            CapabilityCatalogEntry("native_phone", "memory_graph(op,query,label,kind,content)", "memory_ops(op='query|save|link',...)"),
            CapabilityCatalogEntry("native_phone", "automation_triggers(op,name,triggerType,cron,prompt)", "automation_ops(op='list|create|enable|disable|delete',...)"),
            CapabilityCatalogEntry("native_phone", "camera_snap(facing)", "camera_snap(facing='back|front')")
        )
    }
}
