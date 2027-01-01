package dev.jpolson.nexuscore.ui.decks

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.jpolson.nexuscore.core.contract.FirewallAction
import dev.jpolson.nexuscore.ui.components.ChamferPanel
import dev.jpolson.nexuscore.ui.components.CipherSectionHeader
import dev.jpolson.nexuscore.ui.components.TacticalToggleLed
import dev.jpolson.nexuscore.ui.state.AuditLogRowUi
import dev.jpolson.nexuscore.ui.state.CockpitActions
import dev.jpolson.nexuscore.ui.state.CockpitUiState
import dev.jpolson.nexuscore.ui.theme.LocalActiveSignal
import dev.jpolson.nexuscore.ui.theme.Nx
import dev.jpolson.nexuscore.ui.theme.NxShapes
import dev.jpolson.nexuscore.ui.theme.NxType

/**
 * 06 // FIREWALL, AUDIT CHAIN & AUTOMATIONS (§A8.6)
 * Interactive Tool × Policy LED matrix, Session Taint indicator & reset,
 * live PII Redaction Proxy Test Bench, Keystore-HMAC hash-chained Audit Log
 * with fracture rendering, Event & Cron Trigger Builder, and BYOK Vault Sheet.
 */
@Composable
fun Deck06Shield(
    state: CockpitUiState,
    actions: CockpitActions,
    modifier: Modifier = Modifier
) {
    val activeSignal = LocalActiveSignal.current
    var showVaultSheet by remember { mutableStateOf(false) }
    var showTriggerForm by remember { mutableStateOf(false) }

    var trigName by remember { mutableStateOf("") }
    var trigType by remember { mutableStateOf("NOTIFICATION") }
    var trigFilter by remember { mutableStateOf("") }
    var trigCron by remember { mutableStateOf("") }
    var trigPrompt by remember { mutableStateOf("") }

    var redactionInput by remember(state.redactionPreviewInput) {
        mutableStateOf(state.redactionPreviewInput)
    }

    var geminiDraft by remember { mutableStateOf("") }
    var grokDraft by remember { mutableStateOf("") }
    var anthropicDraft by remember { mutableStateOf("") }
    var openRouterDraft by remember { mutableStateOf("") }
    var ollamaUrlDraft by remember(state.vaultSettings.tailscaleOllamaUrl) {
        mutableStateOf(state.vaultSettings.tailscaleOllamaUrl)
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Header
        item(key = "shd_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "06 // SHIELD & AUDIT",
                        style = NxType.L0,
                        color = Nx.accentText(if (state.isSessionTainted) Nx.Threat else activeSignal).copy(alpha = 0.85f)
                    )
                    Text(
                        text = if (state.isSessionTainted) {
                            "TAINTED · ${state.taintSource ?: "UNTRUSTED"}"
                        } else {
                            "CLEAN SESSION · ${state.auditEntries.size} AUDIT ROWS"
                        },
                        style = NxType.L4,
                        color = if (state.isSessionTainted) Nx.Threat.core else Nx.TextLo
                    )
                }
                NxActionButton(
                    label = if (showVaultSheet) "CLOSE VAULT" else "BYOK VAULT",
                    signal = Nx.Cloud,
                    filled = showVaultSheet,
                    onClick = { showVaultSheet = !showVaultSheet }
                )
            }
        }

        // Session Taint Alert Card
        if (state.isSessionTainted) {
            item(key = "taint_banner") {
                ChamferPanel(
                    focused = true,
                    focusSignal = Nx.Threat,
                    containerColor = Nx.Threat.ghost,
                    borderColor = Nx.Threat.core,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "SESSION TAINT ACTIVE",
                                style = NxType.L1,
                                color = Nx.Threat.core
                            )
                            Text(
                                text = "Non-READ_ONLY tools escalated to ALWAYS_CONFIRM. Source: ${state.taintSource ?: "untrusted"}",
                                style = NxType.L4,
                                color = Nx.TextMid
                            )
                        }
                        NxActionButton(
                            label = "RESET",
                            signal = Nx.Threat,
                            onClick = actions::onResetSessionTaint
                        )
                    }
                }
            }
        }

        // BYOK Keystore Vault Settings Sheet
        item(key = "byok_vault") {
            AnimatedVisibility(visible = showVaultSheet) {
                ChamferPanel(
                    focused = true,
                    focusSignal = Nx.Cloud,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    CipherSectionHeader(index = "KEY", title = "BYOK KEYSTORE VAULT", signal = Nx.Cloud)
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Stored in hardware-backed AES-256-GCM EncryptedSharedPreferences.",
                        style = NxType.L4,
                        color = Nx.TextLo
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    VaultSecretInputRow(
                        label = "GEMINI_API_KEY",
                        isConfigured = state.vaultSettings.geminiKeySet,
                        value = geminiDraft,
                        onValueChange = { geminiDraft = it },
                        onSave = { actions.onSaveVaultSecret("geminiApiKey", geminiDraft); geminiDraft = "" }
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    VaultSecretInputRow(
                        label = "XAI GROK KEY",
                        isConfigured = state.vaultSettings.grokKeySet,
                        value = grokDraft,
                        onValueChange = { grokDraft = it },
                        onSave = { actions.onSaveVaultSecret("grokApiKey", grokDraft); grokDraft = "" }
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    VaultSecretInputRow(
                        label = "ANTHROPIC KEY",
                        isConfigured = state.vaultSettings.anthropicKeySet,
                        value = anthropicDraft,
                        onValueChange = { anthropicDraft = it },
                        onSave = { actions.onSaveVaultSecret("anthropicApiKey", anthropicDraft); anthropicDraft = "" }
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    VaultSecretInputRow(
                        label = "OPENROUTER KEY",
                        isConfigured = state.vaultSettings.openRouterKeySet,
                        value = openRouterDraft,
                        onValueChange = { openRouterDraft = it },
                        onSave = { actions.onSaveVaultSecret("openRouterApiKey", openRouterDraft); openRouterDraft = "" }
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    VaultSecretInputRow(
                        label = "TAILSCALE / ARCH OLLAMA URL",
                        isConfigured = state.vaultSettings.tailscaleOllamaUrl.isNotBlank(),
                        value = ollamaUrlDraft,
                        onValueChange = { ollamaUrlDraft = it },
                        placeholder = "http://127.0.0.1:11434/v1",
                        onSave = { actions.onSaveVaultSecret("openaiCompatBaseUrl", ollamaUrlDraft) }
                    )
                }
            }
        }

        // Interactive Tool × Policy LED Matrix
        item(key = "policy_matrix") {
            ChamferPanel(modifier = Modifier.fillMaxWidth()) {
                CipherSectionHeader(index = "06", title = "FIREWALL POLICY MATRIX", signal = activeSignal)
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("TOOL / PATTERN", style = NxType.L4, color = Nx.TextLo, modifier = Modifier.weight(1f))
                    Text("AUTO · ONCE · CNF · BIO · DRY · BLK", style = NxType.L4, color = Nx.TextLo)
                }
                Spacer(modifier = Modifier.height(6.dp))

                if (state.firewallRules.isEmpty()) {
                    Text("NO CUSTOM RULES · RISK-TIER DEFAULTS ACTIVE", style = NxType.L4, color = Nx.TextOff)
                } else {
                    state.firewallRules.forEachIndexed { idx, rule ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = rule.displayLabel,
                                style = NxType.L3.copy(color = Nx.TextHi),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            FirewallAction.entries.forEach { action ->
                                val selected = rule.action == action
                                val sig = firewallActionSignal(action)
                                Box(
                                    modifier = Modifier
                                        .size(width = 24.dp, height = 22.dp)
                                        .clip(NxShapes.ChamferXs)
                                        .background(if (selected) sig.wash else Nx.Void)
                                        .border(
                                            Dp.Hairline,
                                            if (selected) sig.core else Nx.Hairline,
                                            NxShapes.ChamferXs
                                        )
                                        .clickable {
                                            actions.onUpdateFirewallRule(rule.ruleId, rule.toolNamePattern, action)
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(6.dp)
                                            .background(if (selected) sig.core else Nx.TextOff)
                                    )
                                }
                            }
                        }
                        if (idx < state.firewallRules.lastIndex) NxRowDivider()
                    }
                }
            }
        }

        // Interactive PII Redaction Proxy Test Bench
        item(key = "pii_bench") {
            ChamferPanel(modifier = Modifier.fillMaxWidth()) {
                CipherSectionHeader(index = "PII", title = "REDACTION PROXY BENCH", signal = Nx.Cloud)
                Spacer(modifier = Modifier.height(6.dp))
                NxTerminalField(
                    value = redactionInput,
                    onValueChange = {
                        redactionInput = it
                        actions.onRedactionPreviewChanged(it)
                    },
                    placeholder = "Paste sample phone, email, JWT, IP, or card…",
                    singleLine = false,
                    maxLines = 3,
                    accentColor = Nx.Cloud.core
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "CLOUD-SAFE OUTPUT · ${state.redactionTokenCount} TOKENS REDACTED",
                    style = NxType.L4,
                    color = Nx.TextLo
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = state.redactionPreviewOutput.ifBlank { "—" },
                    style = NxType.L3.copy(color = Nx.Bone),
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Nx.Void)
                        .border(Dp.Hairline, Nx.Hairline)
                        .padding(8.dp)
                )
            }
        }

        // Event & Cron Trigger Builder
        item(key = "automations") {
            ChamferPanel(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    CipherSectionHeader(
                        index = "AUT",
                        title = "TRIGGERS & CRON",
                        signal = activeSignal,
                        modifier = Modifier.weight(1f)
                    )
                    NxTagChip(
                        label = if (showTriggerForm) "CLOSE" else "+ TRIGGER",
                        signal = activeSignal,
                        selected = showTriggerForm,
                        onClick = { showTriggerForm = !showTriggerForm }
                    )
                }

                AnimatedVisibility(visible = showTriggerForm) {
                    Column(
                        modifier = Modifier.padding(top = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            listOf("NOTIFICATION", "SMS", "CHARGING", "CLIPBOARD", "CRON").forEach { t ->
                                NxTagChip(
                                    label = t,
                                    signal = activeSignal,
                                    selected = trigType == t,
                                    onClick = { trigType = t }
                                )
                            }
                        }
                        NxTerminalField(
                            value = trigName,
                            onValueChange = { trigName = it },
                            placeholder = "Trigger name"
                        )
                        if (trigType == "CRON") {
                            NxTerminalField(
                                value = trigCron,
                                onValueChange = { trigCron = it },
                                placeholder = "Cron expression (e.g. 0 9 * * *)"
                            )
                        } else {
                            NxTerminalField(
                                value = trigFilter,
                                onValueChange = { trigFilter = it },
                                placeholder = "Filter pattern (regex/package)"
                            )
                        }
                        NxTerminalField(
                            value = trigPrompt,
                            onValueChange = { trigPrompt = it },
                            placeholder = "Agent prompt template",
                            singleLine = false,
                            maxLines = 2
                        )
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            NxActionButton(
                                label = "CREATE TRIGGER",
                                signal = Nx.Ok,
                                filled = true,
                                enabled = trigName.isNotBlank() && trigPrompt.isNotBlank(),
                                onClick = {
                                    actions.onCreateAutomationTrigger(
                                        trigName.trim(),
                                        trigType,
                                        trigFilter.trim(),
                                        trigCron.trim(),
                                        trigPrompt.trim()
                                    )
                                    trigName = ""
                                    trigFilter = ""
                                    trigCron = ""
                                    trigPrompt = ""
                                    showTriggerForm = false
                                }
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))
                if (state.automationTriggers.isEmpty()) {
                    Text("NO TRIGGERS CONFIGURED", style = NxType.L4, color = Nx.TextOff)
                } else {
                    state.automationTriggers.forEachIndexed { idx, trig ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            TacticalToggleLed(
                                checked = trig.enabled,
                                onCheckedChange = { actions.onToggleAutomationTrigger(trig.triggerId, it) },
                                label = trig.name,
                                sublabel = "${trig.triggerType} · ${if (trig.cronExpr.isNotBlank()) trig.cronExpr else trig.filterPattern.ifBlank { "*" }}",
                                signal = activeSignal,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = "DEL",
                                style = NxType.L4.copy(color = Nx.Threat.core),
                                modifier = Modifier.clickable { actions.onDeleteAutomationTrigger(trig.triggerId) }
                            )
                        }
                        if (idx < state.automationTriggers.lastIndex) NxRowDivider()
                    }
                }
            }
        }

        // Keystore-HMAC Hash-Chained Audit Log
        item(key = "audit_header") {
            ChamferPanel(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        CipherSectionHeader(
                            index = "LOG",
                            title = "KEYSTORE-HMAC AUDIT CHAIN",
                            signal = if (state.auditVerification.checked && !state.auditVerification.isValid) {
                                Nx.Threat
                            } else {
                                Nx.Ok
                            }
                        )
                        val v = state.auditVerification
                        Text(
                            text = when {
                                !v.checked -> "UNVERIFIED · ${state.auditEntries.size} ENTRIES"
                                v.isValid -> "CHAIN INTACT · ${v.totalEntries} ENTRIES VERIFIED"
                                else -> "FRACTURE AT SEQ #${v.brokenAtSeqId ?: "?"} · ${v.detail}"
                            },
                            style = NxType.L4,
                            color = when {
                                !v.checked -> Nx.TextLo
                                v.isValid -> Nx.Ok.core
                                else -> Nx.Threat.core
                            }
                        )
                    }
                    NxActionButton(
                        label = "VERIFY CHAIN",
                        signal = if (state.auditVerification.checked && !state.auditVerification.isValid) {
                            Nx.Threat
                        } else {
                            Nx.Ok
                        },
                        filled = true,
                        onClick = actions::onVerifyAuditChain
                    )
                }
            }
        }

        if (state.auditEntries.isEmpty()) {
            item(key = "audit_empty") {
                ChamferPanel(modifier = Modifier.fillMaxWidth()) {
                    Text("AUDIT LOG EMPTY · NO SIGNAL", style = NxType.L4, color = Nx.TextLo)
                }
            }
        } else {
            items(items = state.auditEntries, key = { it.seqId }) { row ->
                val fractured = row.isFractured ||
                    (state.auditVerification.checked && !state.auditVerification.isValid &&
                        state.auditVerification.brokenAtSeqId == row.seqId)
                AuditChainRow(row = row, fractured = fractured)
            }
        }
    }
}

@Composable
private fun VaultSecretInputRow(
    label: String,
    isConfigured: Boolean,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String = "Enter secret (stored encrypted)…",
    onSave: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = label, style = NxType.L4, color = Nx.TextMid)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                NxLedDot(color = if (isConfigured) Nx.Ok.core else Nx.TextOff, size = 5.dp)
                Text(
                    text = if (isConfigured) "SET" else "EMPTY",
                    style = NxType.L4,
                    color = if (isConfigured) Nx.Ok.core else Nx.TextLo
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            NxTerminalField(
                value = value,
                onValueChange = onValueChange,
                placeholder = placeholder,
                accentColor = Nx.Cloud.core,
                modifier = Modifier.weight(1f)
            )
            NxActionButton(
                label = "SET",
                signal = Nx.Cloud,
                enabled = value.isNotBlank(),
                onClick = onSave
            )
        }
    }
}

@Composable
private fun AuditChainRow(row: AuditLogRowUi, fractured: Boolean) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (fractured) {
            // Crimson fracture break indicator between rows (§A8.6)
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(14.dp)
            ) {
                val p = Path().apply {
                    moveTo(0f, size.height * 0.5f)
                    val segs = 12
                    val step = size.width / segs
                    for (i in 1..segs) {
                        val x = i * step
                        val y = if (i % 2 == 0) size.height * 0.15f else size.height * 0.85f
                        lineTo(x, y)
                    }
                }
                drawPath(p, Nx.Threat.core, style = Stroke(width = 1.75f))
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(NxShapes.ChamferXs)
                .background(if (fractured) Nx.Threat.ghost else Nx.Panel)
                .border(
                    Dp.Hairline,
                    if (fractured) Nx.Threat.core else Nx.Hairline,
                    NxShapes.ChamferXs
                )
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            NxLedDot(
                color = when {
                    fractured -> Nx.Threat.core
                    row.actionTaken.contains("BLOCK", true) || row.actionTaken.contains("DENY", true) -> Nx.Threat.core
                    row.actionTaken.contains("ALLOW", true) -> Nx.Ok.core
                    else -> Nx.Cloud.core
                },
                size = 6.dp
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "#${row.seqId} · ${row.toolName} · ${row.actionTaken}",
                    style = NxType.L3.copy(color = Nx.TextHi),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${formatShortHash(row.prevHash)} → ${formatShortHash(row.entryHash)}  ${row.argsRedactedSummary.take(36)}",
                    style = NxType.L4.copy(color = if (fractured) Nx.Threat.core else Nx.TextLo),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
