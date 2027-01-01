package dev.jpolson.nexuscore.ui.decks

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.jpolson.nexuscore.core.contract.McpLayerSource
import dev.jpolson.nexuscore.ui.components.ChamferPanel
import dev.jpolson.nexuscore.ui.components.CipherSectionHeader
import dev.jpolson.nexuscore.ui.components.SyntaxJsonBlock
import dev.jpolson.nexuscore.ui.components.TacticalToggleLed
import dev.jpolson.nexuscore.ui.state.CockpitActions
import dev.jpolson.nexuscore.ui.state.CockpitUiState
import dev.jpolson.nexuscore.ui.state.McpServerStatusUi
import dev.jpolson.nexuscore.ui.theme.LocalActiveSignal
import dev.jpolson.nexuscore.ui.theme.Nx
import dev.jpolson.nexuscore.ui.theme.NxShapes
import dev.jpolson.nexuscore.ui.theme.NxType

/**
 * 03 // MCP MESH & OMALAUNCHER BRIDGE (§A8.3)
 * 5-Layer Patch Bay with latency micro-oscilloscopes, Reverse MCP Server (:8765)
 * with pure-Kotlin Canvas QR + FLAG_SECURE hold-to-reveal tokens,
 * Omalauncher + proot Arch Linux bridge (:8766), Remote MCP registration,
 * Shizuku binder status & Restricted Settings unlocker, and Live Tool Test Bench.
 */
@Composable
fun Deck03Mesh(
    state: CockpitUiState,
    actions: CockpitActions,
    modifier: Modifier = Modifier
) {
    val activeSignal = LocalActiveSignal.current
    var showAddRemoteModal by remember { mutableStateOf(false) }
    var remoteName by remember { mutableStateOf("") }
    var remoteUrl by remember { mutableStateOf("http://") }
    var remoteAuthHeader by remember { mutableStateOf("Authorization") }

    var archUrlDraft by remember(state.archBridge.endpointUrl) {
        mutableStateOf(state.archBridge.endpointUrl)
    }

    var selectedToolName by remember(state.mcpTools) {
        mutableStateOf(state.mcpTools.firstOrNull()?.name ?: "")
    }
    var testArgsDraft by remember { mutableStateOf("{}") }

    var bearerRevealed by remember { mutableStateOf(false) }
    var hmacRevealed by remember { mutableStateOf(false) }

    // Ensure FLAG_SECURE is cleared if Deck 03 leaves composition while token held
    DisposableEffect(Unit) {
        onDispose {
            actions.onSetSecureWindow(false)
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Header
        item(key = "mesh_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "03 // MCP MESH",
                        style = NxType.L0,
                        color = Nx.accentText(activeSignal).copy(alpha = 0.85f)
                    )
                    Text(
                        text = "${state.mcpTools.size} TOOLS INDEXED · 5 LAYERS",
                        style = NxType.L4,
                        color = Nx.TextLo
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    NxActionButton(
                        label = "REFRESH",
                        signal = activeSignal,
                        onClick = actions::onRefreshMcpMesh
                    )
                    NxActionButton(
                        label = "+ REMOTE",
                        signal = Nx.Cloud,
                        filled = showAddRemoteModal,
                        onClick = { showAddRemoteModal = !showAddRemoteModal }
                    )
                }
            }
        }

        // Remote MCP Server Registration Panel
        item(key = "remote_register") {
            AnimatedVisibility(
                visible = showAddRemoteModal,
                enter = expandVertically(),
                exit = shrinkVertically()
            ) {
                ChamferPanel(
                    focused = true,
                    focusSignal = Nx.Cloud,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    CipherSectionHeader(index = "L4+", title = "REGISTER REMOTE MCP", signal = Nx.Cloud)
                    Spacer(modifier = Modifier.height(6.dp))
                    NxTerminalField(
                        value = remoteName,
                        onValueChange = { remoteName = it },
                        placeholder = "Server name (e.g. home-lab-mcp)",
                        accentColor = Nx.Cloud.core
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    NxTerminalField(
                        value = remoteUrl,
                        onValueChange = { remoteUrl = it },
                        placeholder = "https://host/mcp (Streamable-HTTP)",
                        accentColor = Nx.Cloud.core
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    NxTerminalField(
                        value = remoteAuthHeader,
                        onValueChange = { remoteAuthHeader = it },
                        placeholder = "Auth header key (optional)",
                        accentColor = Nx.Cloud.core
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                    ) {
                        NxActionButton(
                            label = "CANCEL",
                            signal = Nx.Cloud,
                            onClick = { showAddRemoteModal = false }
                        )
                        NxActionButton(
                            label = "REGISTER",
                            signal = Nx.Cloud,
                            filled = true,
                            enabled = remoteName.isNotBlank() && remoteUrl.startsWith("http"),
                            onClick = {
                                actions.onRegisterRemoteMcpServer(
                                    remoteName.trim(),
                                    remoteUrl.trim(),
                                    remoteAuthHeader.trim()
                                )
                                remoteName = ""
                                remoteUrl = "http://"
                                showAddRemoteModal = false
                            }
                        )
                    }
                }
            }
        }

        // 5-Layer Patch Bay
        item(key = "patch_bay") {
            ChamferPanel(modifier = Modifier.fillMaxWidth()) {
                CipherSectionHeader(index = "03", title = "5-LAYER PATCH BAY", signal = activeSignal)
                Spacer(modifier = Modifier.height(8.dp))
                val layers = listOf(
                    McpLayerSource.NATIVE_PHONE_PACK to "L1 NATIVE PHONE 45+",
                    McpLayerSource.ANDROID_APP_FUNCTIONS to "L2 ANDROID 17 APPFUNCTIONS",
                    McpLayerSource.OMA_ARCH_PROOT_BRIDGE to "L3 OMALAUNCHER ARCH :8766",
                    McpLayerSource.REMOTE_STREAMABLE_HTTP to "L4 REMOTE STREAMABLE-HTTP",
                    McpLayerSource.REVERSE_SERVER_META to "L5 REVERSE PHONE MCP :8765"
                )
                layers.forEachIndexed { idx, (layer, title) ->
                    val matchingServers = state.mcpServers.filter { it.layer == layer }
                    if (matchingServers.isEmpty()) {
                        PatchBayRow(
                            title = title,
                            subtitle = "NO SIGNAL",
                            status = if (layer == McpLayerSource.REVERSE_SERVER_META && state.reverseMcp.isRunning) "ONLINE" else "STANDBY",
                            latencyMs = null,
                            toolCount = state.mcpTools.count { it.layer == layer },
                            latencyHistory = emptyList(),
                            enabled = layer == McpLayerSource.REVERSE_SERVER_META && state.reverseMcp.isRunning,
                            onToggle = null
                        )
                    } else {
                        matchingServers.forEach { srv ->
                            PatchBayRow(
                                title = title,
                                subtitle = "${srv.name} · ${srv.endpointUrl}",
                                status = srv.status,
                                latencyMs = srv.lastLatencyMs,
                                toolCount = srv.toolCount,
                                latencyHistory = srv.latencyHistoryMs,
                                enabled = srv.enabled,
                                onToggle = { actions.onToggleMcpServer(srv.serverId, !srv.enabled) }
                            )
                        }
                    }
                    if (idx < layers.lastIndex) {
                        Spacer(modifier = Modifier.height(6.dp))
                        NxRowDivider()
                        Spacer(modifier = Modifier.height(6.dp))
                    }
                }
            }
        }

        // Reverse Phone MCP Server Control Panel (:8765) + Pure-Kotlin QR Matrix
        item(key = "reverse_mcp") {
            val rev = state.reverseMcp
            val displayUrl = if (rev.bindLanTailscale && !rev.lanUrl.isNullOrBlank()) {
                rev.lanUrl
            } else {
                rev.loopbackUrl
            }
            val qrMatrix = remember(displayUrl) { PureQrMatrix.encode(displayUrl) }

            ChamferPanel(
                focused = rev.isRunning,
                focusSignal = Nx.Local,
                modifier = Modifier.fillMaxWidth()
            ) {
                CipherSectionHeader(
                    index = "L5",
                    title = "REVERSE PHONE MCP :${rev.port}",
                    signal = if (rev.isRunning) Nx.Ok else Nx.Local
                )
                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TacticalToggleLed(
                        checked = rev.isRunning,
                        onCheckedChange = actions::onToggleReverseMcpRunning,
                        label = "SERVER",
                        sublabel = if (rev.isRunning) "CLIENTS: ${rev.connectedClients}" else "STOPPED",
                        signal = Nx.Ok,
                        modifier = Modifier.weight(1f)
                    )
                    TacticalToggleLed(
                        checked = rev.bindLanTailscale,
                        onCheckedChange = actions::onToggleReverseMcpLan,
                        label = "LAN / TS",
                        sublabel = if (rev.bindLanTailscale) "TAILSCALE" else "LOOPBACK",
                        signal = Nx.Cloud,
                        modifier = Modifier.weight(1f)
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    // Pure-Kotlin QR Matrix inside 12dp HUD brackets
                    Box(
                        modifier = Modifier
                            .size(118.dp)
                            .background(Nx.Void)
                            .border(Dp.Hairline, Nx.Local.line, NxShapes.ChamferXs)
                            .padding(8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val n = qrMatrix.size
                            val cell = size.minDimension / n
                            for (r in 0 until n) {
                                for (c in 0 until n) {
                                    if (qrMatrix[r][c]) {
                                        drawRect(
                                            color = Nx.TextHi,
                                            topLeft = Offset(c * cell, r * cell),
                                            size = Size(cell + 0.35f, cell + 0.35f)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(text = "ENDPOINT (AUTH MANDATORY)", style = NxType.L4, color = Nx.TextLo)
                        Text(
                            text = displayUrl,
                            style = NxType.L3.copy(color = Nx.Local.core),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        // Masked Bearer Token (hold-to-reveal with FLAG_SECURE)
                        HoldToRevealSecretRow(
                            label = "BEARER TOKEN",
                            secret = rev.bearerToken,
                            revealed = bearerRevealed,
                            onHoldChanged = { held ->
                                bearerRevealed = held
                                actions.onSetSecureWindow(held || hmacRevealed)
                            },
                            onRotate = actions::onRotateReverseMcpToken
                        )
                        // Masked Arch HMAC Secret (hold-to-reveal with FLAG_SECURE)
                        HoldToRevealSecretRow(
                            label = "ARCH HMAC SECRET",
                            secret = rev.archHmacSecret,
                            revealed = hmacRevealed,
                            onHoldChanged = { held ->
                                hmacRevealed = held
                                actions.onSetSecureWindow(held || bearerRevealed)
                            },
                            onRotate = actions::onRotateArchHmacSecret
                        )
                    }
                }
            }
        }

        // Omalauncher + proot Arch Linux Bridge Card (:8766)
        item(key = "arch_bridge") {
            val arch = state.archBridge
            ChamferPanel(
                focused = arch.isReachable,
                focusSignal = if (arch.isReachable) Nx.Ok else Nx.Local,
                modifier = Modifier.fillMaxWidth()
            ) {
                CipherSectionHeader(
                    index = "L3",
                    title = "OMALAUNCHER ARCH BRIDGE",
                    signal = if (arch.isReachable) Nx.Ok else null
                )
                Spacer(modifier = Modifier.height(6.dp))
                NxLabeledRow(
                    label = "LOOPBACK :8766",
                    value = if (arch.isReachable) {
                        "ONLINE · ${arch.lastPingMs?.let { "${it}ms" } ?: "—"}"
                    } else {
                        arch.daemonRunningNote.ifBlank { "NO SIGNAL" }
                    },
                    valueColor = if (arch.isReachable) Nx.Ok.core else Nx.TextMid
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    NxTerminalField(
                        value = archUrlDraft,
                        onValueChange = {
                            archUrlDraft = it
                            actions.onUpdateArchEndpoint(it)
                        },
                        placeholder = "http://127.0.0.1:8766",
                        modifier = Modifier.weight(1f)
                    )
                    NxActionButton(
                        label = "PING",
                        signal = Nx.Local,
                        onClick = { actions.onPingArchBridge(archUrlDraft.trim()) }
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(text = "STDIO-MCP PROXY CMD", style = NxType.L4, color = Nx.TextLo)
                Text(
                    text = arch.stdioProxyCommand,
                    style = NxType.L3.copy(color = Nx.Bone),
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Nx.Void)
                        .border(Dp.Hairline, Nx.Hairline)
                        .padding(8.dp)
                )
                Spacer(modifier = Modifier.height(8.dp))
                NxActionButton(
                    label = "EXPORT ARCH DAEMON + .OWL WIDGET + AGENTS.MD",
                    signal = Nx.Local,
                    filled = true,
                    onClick = actions::onExportArchArtifacts,
                    modifier = Modifier.fillMaxWidth()
                )
                if (arch.lastExportStatus.isNotBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = arch.lastExportStatus,
                        style = NxType.L4.copy(color = Nx.Ok.core)
                    )
                }
            }
        }

        // Shizuku Wireless-ADB Binder Status + Restricted Settings Unlocker
        item(key = "shizuku_card") {
            val sz = state.shizuku
            ChamferPanel(modifier = Modifier.fillMaxWidth()) {
                CipherSectionHeader(
                    index = "ADB",
                    title = "SHIZUKU BINDER",
                    signal = if (sz.binderAlive && sz.permissionGranted) Nx.Ok else Nx.Cloud
                )
                Spacer(modifier = Modifier.height(6.dp))
                NxLabeledRow(
                    label = "BINDER STATE",
                    value = when {
                        sz.binderAlive && sz.permissionGranted -> "ONLINE (${sz.versionLabel})"
                        sz.binderAlive -> "ALIVE · PERM NEEDED"
                        else -> "OFFLINE / REBOOTED"
                    },
                    valueColor = when {
                        sz.binderAlive && sz.permissionGranted -> Nx.Ok.core
                        sz.binderAlive -> Nx.Cloud.core
                        else -> Nx.Threat.core
                    }
                )
                Spacer(modifier = Modifier.height(8.dp))
                NxActionButton(
                    label = "UNLOCK RESTRICTED SETTINGS (APPOPS)",
                    signal = Nx.Cloud,
                    enabled = sz.binderAlive && sz.permissionGranted,
                    onClick = actions::onShizukuUnlockRestrictedSettings,
                    modifier = Modifier.fillMaxWidth()
                )
                if (sz.lastUnlockStatus.isNotBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(text = sz.lastUnlockStatus, style = NxType.L4, color = Nx.TextMid)
                }
            }
        }

        // Interactive Live MCP Tool Test Bench
        item(key = "tool_test_bench") {
            ChamferPanel(modifier = Modifier.fillMaxWidth()) {
                CipherSectionHeader(index = "TB", title = "LIVE MCP TOOL TEST BENCH", signal = activeSignal)
                Spacer(modifier = Modifier.height(6.dp))
                if (state.mcpTools.isEmpty()) {
                    Text(text = "NO TOOLS LOADED · REFRESH MESH", style = NxType.L4, color = Nx.TextLo)
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        state.mcpTools.take(24).forEach { tool ->
                            NxTagChip(
                                label = tool.name,
                                signal = riskTierSignal(tool.riskTier),
                                selected = tool.name == selectedToolName,
                                onClick = { selectedToolName = tool.name }
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    NxTerminalField(
                        value = testArgsDraft,
                        onValueChange = { testArgsDraft = it },
                        placeholder = "{\"arg\": \"value\"}",
                        singleLine = false,
                        maxLines = 4,
                        accentColor = activeSignal.core
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        NxActionButton(
                            label = "DRY-RUN",
                            signal = Nx.Live,
                            enabled = selectedToolName.isNotBlank(),
                            onClick = { actions.onRunMcpToolTest(selectedToolName, testArgsDraft, dryRun = true) },
                            modifier = Modifier.weight(1f)
                        )
                        NxActionButton(
                            label = "EXECUTE",
                            signal = activeSignal,
                            filled = true,
                            enabled = selectedToolName.isNotBlank(),
                            onClick = { actions.onRunMcpToolTest(selectedToolName, testArgsDraft, dryRun = false) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                state.lastToolTestResult?.let { res ->
                    Spacer(modifier = Modifier.height(8.dp))
                    NxRowDivider()
                    Spacer(modifier = Modifier.height(6.dp))
                    NxLabeledRow(
                        label = "${res.toolName} ${if (res.isDryRun) "(DRY)" else ""}",
                        value = "${if (res.isError) "ERR" else "OK"} · ${formatDurationMs(res.latencyMs)}",
                        valueColor = if (res.isError) Nx.Threat.core else Nx.Ok.core
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    val isJson = res.outputText.trimStart().let { it.startsWith("{") || it.startsWith("[") }
                    if (isJson) {
                        SyntaxJsonBlock(jsonText = res.outputText, maxLines = 10)
                    } else {
                        Text(
                            text = res.outputText,
                            style = NxType.L3.copy(color = Nx.Bone),
                            maxLines = 10,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PatchBayRow(
    title: String,
    subtitle: String,
    status: String,
    latencyMs: Long?,
    toolCount: Int,
    latencyHistory: List<Float>,
    enabled: Boolean,
    onToggle: (() -> Unit)?
) {
    val ledColor = when (status.uppercase()) {
        "ONLINE" -> Nx.Ok.core
        "DEGRADED" -> Nx.Cloud.core
        "OFFLINE", "LOCKED", "ERROR" -> Nx.Threat.core
        else -> Nx.TextLo
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onToggle != null) Modifier.clickable(onClick = onToggle) else Modifier),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        NxLedDot(color = ledColor, size = 7.dp, glow = status.equals("ONLINE", ignoreCase = true))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = NxType.L3.copy(color = if (enabled) Nx.TextHi else Nx.TextMid),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "$subtitle · $toolCount TOOLS",
                style = NxType.L4.copy(color = Nx.TextLo),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        NxMicroOscilloscope(
            samplesMs = latencyHistory,
            color = ledColor,
            modifier = Modifier
                .width(56.dp)
                .height(20.dp)
        )
        Text(
            text = latencyMs?.let { "${it}ms" } ?: "—",
            style = NxType.L4.copy(color = Nx.TextMid),
            modifier = Modifier.width(42.dp)
        )
    }
}

@Composable
private fun HoldToRevealSecretRow(
    label: String,
    secret: String,
    revealed: Boolean,
    onHoldChanged: (Boolean) -> Unit,
    onRotate: () -> Unit
) {
    val display = when {
        secret.isBlank() -> "—"
        revealed -> secret
        else -> "••••••••••••${secret.takeLast(4)}"
    }

    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = label, style = NxType.L4, color = Nx.TextLo)
            Text(
                text = "ROTATE",
                style = NxType.L4.copy(color = Nx.Cloud.core),
                modifier = Modifier.clickable(onClick = onRotate)
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(NxShapes.ChamferXs)
                .background(Nx.Void)
                .border(
                    Dp.Hairline,
                    if (revealed) Nx.Threat.core else Nx.Hairline,
                    NxShapes.ChamferXs
                )
                .pointerInput(secret) {
                    detectTapGestures(
                        onPress = {
                            if (secret.isNotBlank()) {
                                onHoldChanged(true)
                                tryAwaitRelease()
                                onHoldChanged(false)
                            }
                        }
                    )
                }
                .padding(horizontal = 8.dp, vertical = 5.dp)
        ) {
            Text(
                text = if (revealed) display else "$display  [HOLD]",
                style = NxType.L4.copy(color = if (revealed) Nx.Threat.core else Nx.Bone),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
