package dev.jpolson.nexuscore.ui.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.jpolson.nexuscore.ui.components.ChamferPanel
import dev.jpolson.nexuscore.ui.components.CipherSectionHeader
import dev.jpolson.nexuscore.ui.components.NxCloseIcon
import dev.jpolson.nexuscore.ui.decks.NxActionButton
import dev.jpolson.nexuscore.ui.decks.NxLedDot
import dev.jpolson.nexuscore.ui.decks.NxTagChip
import dev.jpolson.nexuscore.ui.state.CockpitActions
import dev.jpolson.nexuscore.ui.state.CockpitUiState
import dev.jpolson.nexuscore.ui.state.OnboardingItemUi
import dev.jpolson.nexuscore.ui.state.PermissionCheckStatus
import dev.jpolson.nexuscore.ui.theme.LocalActiveSignal
import dev.jpolson.nexuscore.ui.theme.Nx
import dev.jpolson.nexuscore.ui.theme.NxShapes
import dev.jpolson.nexuscore.ui.theme.NxType

/**
 * Pixel 11 Onboarding & Permission Matrix Sheet (P0 #6, §B3, §B4):
 * Covers AI Core Nano 4, Default Digital Assistant (`ROLE_ASSISTANT` + "Use text from screen" /
 * "Use screenshot"), Accessibility & Notification Listener (with explicit sideload
 * "App Info -> ⋮ -> Allow restricted settings" walkthrough + one-tap Shizuku auto-unlocker),
 * Overlay, Mic/Camera, Health Connect, and Battery Optimization exemption.
 */
@Composable
fun PixelOnboardingSheet(
    state: CockpitUiState,
    actions: CockpitActions,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeSignal = LocalActiveSignal.current
    val items = state.onboardingItems
    val grantedCount = items.count { it.status == PermissionCheckStatus.GRANTED }
    val totalCount = items.size.coerceAtLeast(1)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Nx.Abyss.copy(alpha = 0.88f))
            .padding(12.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .clip(NxShapes.ChamferLg)
                .background(Nx.Void)
                .border(Dp.Hairline, activeSignal.line, NxShapes.ChamferLg)
        ) {
            // Sheet Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Nx.Panel)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "PIXEL 11 // BOOT MATRIX",
                        style = NxType.L0,
                        color = Nx.accentText(activeSignal)
                    )
                    Text(
                        text = "CAPABILITIES ONLINE: $grantedCount / ${items.size} · SHIZUKU: ${if (state.shizuku.binderAlive) "ALIVE" else "OFFLINE"}",
                        style = NxType.L4,
                        color = Nx.TextMid
                    )
                }
                NxTagChip(
                    label = "RECHECK",
                    signal = activeSignal,
                    onClick = actions::onRefreshOnboardingChecks
                )
                Box(modifier = Modifier.clickable(onClick = onDismiss).padding(4.dp)) {
                    NxCloseIcon(tint = Nx.TextMid, size = 18.dp)
                }
            }

            // Progress Line
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp)
                    .background(Nx.Hairline)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction = (grantedCount.toFloat() / totalCount.toFloat()).coerceIn(0f, 1f))
                        .height(2.dp)
                        .background(if (grantedCount == items.size && items.isNotEmpty()) Nx.Ok.core else activeSignal.core)
                )
            }

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Pixel 11 Sideload Restricted Settings Callout + One-Tap Shizuku Unlocker
                item(key = "restricted_callout") {
                    ChamferPanel(
                        focused = true,
                        focusSignal = Nx.Cloud,
                        containerColor = Nx.Cloud.ghost,
                        borderColor = Nx.Cloud.line,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        CipherSectionHeader(index = "P0", title = "SIDELOAD RESTRICTED SETTINGS", signal = Nx.Cloud)
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "On Pixel 11 sideloaded APKs, Android greys out Accessibility and Notification Listener toggles until unlocked:\n" +
                                "1. Tap OPEN APP INFO below.\n" +
                                "2. Tap the top-right overflow menu (⋮).\n" +
                                "3. Select \"Allow restricted settings\" and verify biometric.\n" +
                                "Or use Shizuku wireless ADB for one-tap appops unlock.",
                            style = NxType.L2.copy(color = Nx.TextHi)
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            NxActionButton(
                                label = "OPEN APP INFO",
                                signal = Nx.Cloud,
                                onClick = { actions.onExecuteOnboardingAction("restricted_app_info") },
                                modifier = Modifier.weight(1f)
                            )
                            NxActionButton(
                                label = "SHIZUKU UNLOCK",
                                signal = Nx.Ok,
                                filled = state.shizuku.binderAlive && state.shizuku.permissionGranted,
                                enabled = state.shizuku.binderAlive && state.shizuku.permissionGranted,
                                onClick = actions::onShizukuUnlockRestrictedSettings,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        if (state.shizuku.lastUnlockStatus.isNotBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = state.shizuku.lastUnlockStatus,
                                style = NxType.L4.copy(color = Nx.Ok.core)
                            )
                        }
                    }
                }

                // Live Checklist Rows
                items(items = items, key = { it.id }) { item ->
                    OnboardingChecklistCard(
                        item = item,
                        onPrimary = { actions.onExecuteOnboardingAction(item.id, isSecondary = false) },
                        onSecondary = { actions.onExecuteOnboardingAction(item.id, isSecondary = true) }
                    )
                }

                // Digital Assistant Note
                item(key = "assistant_note") {
                    ChamferPanel(modifier = Modifier.fillMaxWidth()) {
                        CipherSectionHeader(index = "TIP", title = "PIXEL POWER BUTTON NOTE", signal = Nx.Local)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "After selecting NEXUS // CORE as Digital assistant app, enable both \"Use text from screen\" and \"Use screenshot\" in Digital assistant settings so VoiceInteractionSession receives live screen context.",
                            style = NxType.L4.copy(color = Nx.TextMid)
                        )
                    }
                }
            }

            // Footer
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Nx.Panel)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.End
            ) {
                NxActionButton(
                    label = "ENTER COCKPIT",
                    signal = activeSignal,
                    filled = true,
                    onClick = onDismiss
                )
            }
        }
    }
}

@Composable
private fun OnboardingChecklistCard(
    item: OnboardingItemUi,
    onPrimary: () -> Unit,
    onSecondary: () -> Unit
) {
    val (ledColor, statusLabel, sig) = when (item.status) {
        PermissionCheckStatus.GRANTED -> Triple(Nx.Ok.core, "GRANTED", Nx.Ok)
        PermissionCheckStatus.RESTRICTED_LOCKED -> Triple(Nx.Threat.core, "RESTRICTED", Nx.Threat)
        PermissionCheckStatus.ACTION_REQUIRED -> Triple(Nx.Cloud.core, "ACTION REQ", Nx.Cloud)
        PermissionCheckStatus.CHECKING -> Triple(Nx.Local.core, "CHECKING", Nx.Local)
        PermissionCheckStatus.OPTIONAL -> Triple(Nx.TextLo, "OPTIONAL", Nx.Local)
    }

    ChamferPanel(
        focused = item.status == PermissionCheckStatus.RESTRICTED_LOCKED,
        focusSignal = Nx.Threat,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            NxLedDot(
                color = ledColor,
                size = 7.dp,
                glow = item.status == PermissionCheckStatus.GRANTED
            )
            Text(
                text = "${item.index} // ${item.title.uppercase()}",
                style = NxType.L1.copy(color = Nx.TextHi),
                modifier = Modifier.weight(1f)
            )
            Text(
                text = statusLabel,
                style = NxType.L4.copy(color = ledColor)
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = item.subtitle,
            style = NxType.L4.copy(color = Nx.TextMid)
        )
        if (item.restrictedSettingsHint && item.status != PermissionCheckStatus.GRANTED) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "HINT: App Info -> ⋮ -> Allow restricted settings (or Shizuku auto-unlock)",
                style = NxType.L4.copy(color = Nx.Cloud.core)
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            NxActionButton(
                label = item.actionLabel.uppercase(),
                signal = sig,
                filled = item.status != PermissionCheckStatus.GRANTED,
                onClick = onPrimary,
                modifier = Modifier.weight(1f)
            )
            item.secondaryActionLabel?.let { sec ->
                NxActionButton(
                    label = sec.uppercase(),
                    signal = Nx.Local,
                    onClick = onSecondary,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}
