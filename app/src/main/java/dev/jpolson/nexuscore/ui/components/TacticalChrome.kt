package dev.jpolson.nexuscore.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.jpolson.nexuscore.core.contract.ComputeVenue
import dev.jpolson.nexuscore.ui.haptics.rememberNxHaptics
import dev.jpolson.nexuscore.ui.shader.MiniNexusOrb
import dev.jpolson.nexuscore.ui.shader.OrbVisualMode
import dev.jpolson.nexuscore.ui.theme.LocalActiveSignal
import dev.jpolson.nexuscore.ui.theme.LocalReducedMotion
import dev.jpolson.nexuscore.ui.theme.Nx
import dev.jpolson.nexuscore.ui.theme.NxDeckSpec
import dev.jpolson.nexuscore.ui.theme.NxDecks
import dev.jpolson.nexuscore.ui.theme.NxMotion
import dev.jpolson.nexuscore.ui.theme.NxShapes
import dev.jpolson.nexuscore.ui.theme.NxSpacing
import dev.jpolson.nexuscore.ui.theme.NxType
import dev.jpolson.nexuscore.ui.theme.WithClampedFontScale
import dev.jpolson.nexuscore.ui.theme.routeShortLabel
import java.util.Locale

/**
 * Persistent 28dp top telemetry Annunciator Strip across all 6 decks (§A4).
 * Displays:
 * - Collapsed optional 20dp [MiniNexusOrb] + `ROUTE: LOCAL·NPU` pill
 * - Thermal headroom readout (real value or `—`)
 * - 4K token mini-bar
 * - Taint / firewall badge
 * - 5 MCP layer LEDs (L1–L5)
 * - Shizuku link dot
 * Tapping any indicator calls [onJumpToDeck] with the relevant deck index.
 */
@Composable
fun AnnunciatorStrip(
    venue: ComputeVenue,
    localLocked: Boolean,
    hitlActive: Boolean = false,
    thermalHeadroom: Float? = null,
    usedTokens: Int = 0,
    maxTokens: Int = 4096,
    tainted: Boolean = false,
    firewallActive: Boolean = true,
    mcpLayerStates: List<Boolean> = listOf(false, false, false, false, false),
    shizukuActive: Boolean = false,
    showMiniOrb: Boolean = false,
    miniOrbMode: OrbVisualMode = OrbVisualMode.IDLE,
    onJumpToDeck: (Int) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val activeSignal = LocalActiveSignal.current
    val density = LocalDensity.current.density
    val routeText = remember(venue, localLocked, hitlActive) {
        routeShortLabel(venue, localLocked, hitlActive)
    }

    val thermalText = remember(thermalHeadroom) {
        if (thermalHeadroom == null || thermalHeadroom.isNaN()) "—"
        else String.format(Locale.US, "%.2f", thermalHeadroom.coerceIn(0f, 9.99f))
    }
    val thermalColor = when {
        thermalHeadroom == null || thermalHeadroom.isNaN() -> Nx.TextLo
        thermalHeadroom >= 0.90f -> Nx.Threat.core
        thermalHeadroom >= 0.70f -> Nx.Cloud.core
        else -> Nx.TextMid
    }

    val tokenFraction = if (maxTokens > 0) (usedTokens.toFloat() / maxTokens.toFloat()).coerceIn(0f, 1f) else 0f
    val tokenBarColor = when {
        tokenFraction >= 0.90f -> Nx.Threat.core
        tokenFraction >= 0.72f -> Nx.Cloud.core
        else -> activeSignal.core
    }

    WithClampedFontScale {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .height(NxSpacing.AnnunciatorHeight)
                .background(Nx.Abyss)
                .drawBehind {
                    drawLine(
                        color = activeSignal.line,
                        start = Offset(0f, size.height - 0.5f),
                        end = Offset(size.width, size.height - 0.5f),
                        strokeWidth = 1f
                    )
                }
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // Route pill (+ optional collapsed 20dp mini-orb)
            Row(
                modifier = Modifier
                    .clip(NxShapes.ChamferXs)
                    .background(activeSignal.ghost)
                    .border(1.dp.div(density), activeSignal.line, NxShapes.ChamferXs)
                    .clickable(role = Role.Button) { onJumpToDeck(NxDecks.CMD) }
                    .padding(horizontal = 5.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (showMiniOrb) {
                    MiniNexusOrb(
                        mode = if (hitlActive) OrbVisualMode.HITL else miniOrbMode,
                        size = 18.dp,
                        accentOverride = activeSignal
                    )
                } else {
                    Canvas(modifier = Modifier.size(5.dp)) {
                        drawRect(color = activeSignal.core)
                    }
                }
                Text(
                    text = routeText,
                    style = NxType.L4,
                    color = Nx.accentText(activeSignal),
                    maxLines = 1,
                    overflow = TextOverflow.Clip
                )
            }

            // Thermal headroom
            Row(
                modifier = Modifier
                    .clickable(role = Role.Button) { onJumpToDeck(NxDecks.OPS) }
                    .padding(horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text("THRM", style = NxType.L4, color = Nx.TextLo, maxLines = 1)
                Text(thermalText, style = NxType.L4, color = thermalColor, maxLines = 1)
            }

            // 4K context token mini-bar
            Column(
                modifier = Modifier
                    .width(34.dp)
                    .clickable(role = Role.Button) { onJumpToDeck(NxDecks.SRG) }
                    .semantics {
                        contentDescription = "Context usage $usedTokens of $maxTokens tokens"
                    },
                verticalArrangement = Arrangement.Center
            ) {
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                ) {
                    drawRect(color = Nx.PanelRaised, size = size)
                    drawRect(color = Nx.Hairline, size = size, style = Stroke(width = 1f))
                    if (tokenFraction > 0f) {
                        drawRect(
                            color = tokenBarColor,
                            size = Size(size.width * tokenFraction, size.height)
                        )
                    }
                    // Hard limit crimson tick at right edge
                    drawLine(
                        color = Nx.Threat.core.copy(alpha = 0.7f),
                        start = Offset(size.width - 1f, 0f),
                        end = Offset(size.width - 1f, size.height),
                        strokeWidth = 1f
                    )
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            // Taint / Firewall badge
            val badgeColor = when {
                tainted -> Nx.Threat.core
                firewallActive -> Nx.Ok.core
                else -> Nx.TextLo
            }
            val badgeText = when {
                tainted -> "TAINT"
                firewallActive -> "FW"
                else -> "FW·OFF"
            }
            Text(
                text = badgeText,
                style = NxType.L4,
                color = badgeColor,
                maxLines = 1,
                modifier = Modifier
                    .clickable(role = Role.Button) { onJumpToDeck(NxDecks.SHD) }
                    .padding(horizontal = 2.dp)
            )

            // 5 MCP Layer LEDs (L1-L5)
            Row(
                modifier = Modifier
                    .clickable(role = Role.Button) { onJumpToDeck(NxDecks.MSH) }
                    .semantics { contentDescription = "MCP layers status" }
                    .padding(horizontal = 2.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                for (i in 0 until 5) {
                    val active = mcpLayerStates.getOrNull(i) == true
                    Canvas(modifier = Modifier.size(width = 4.dp, height = 8.dp)) {
                        if (active) {
                            drawRect(color = Nx.Ok.core)
                        } else {
                            drawRect(color = Nx.Hairline, style = Stroke(width = 1f))
                        }
                    }
                }
            }

            // Shizuku status dot
            Canvas(
                modifier = Modifier
                    .size(10.dp)
                    .clickable(role = Role.Button) { onJumpToDeck(NxDecks.MSH) }
                    .semantics {
                        contentDescription = if (shizukuActive) "Shizuku active" else "Shizuku offline"
                    }
                    .padding(2.dp)
            ) {
                if (shizukuActive) {
                    drawRect(color = Nx.Local.core)
                } else {
                    drawRect(color = Nx.Threat.core.copy(alpha = 0.7f), style = Stroke(width = 1f))
                }
            }
        }
    }
}

/**
 * 6-segment hardware deck rail replacing Material NavigationBar (§A4):
 * `01 CMD · 02 OPS · 03 MSH · 04 SOL · 05 SRG · 06 SHD`
 * Spring-animated 2px active signal underline + `SEGMENT_TICK` haptics.
 */
@Composable
fun TacticalDeckRail(
    selectedIndex: Int,
    onSelectDeck: (Int) -> Unit,
    modifier: Modifier = Modifier,
    decks: List<NxDeckSpec> = NxDecks.All,
    badgeCounts: Map<Int, Int> = emptyMap()
) {
    val activeSignal = LocalActiveSignal.current
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberNxHaptics()

    val count = decks.size.coerceAtLeast(1)
    val clampedIndex = selectedIndex.coerceIn(0, count - 1)
    val indicatorPos by animateFloatAsState(
        targetValue = clampedIndex.toFloat(),
        animationSpec = if (reducedMotion) tween(0) else NxMotion.Ui,
        label = "deckRailUnderline"
    )

    WithClampedFontScale {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(NxSpacing.DeckRailHeight)
                .background(Nx.Abyss)
                .drawBehind {
                    // Top 1px hairline separator
                    drawLine(
                        color = Nx.Hairline,
                        start = Offset(0f, 0.5f),
                        end = Offset(size.width, 0.5f),
                        strokeWidth = 1f
                    )
                    // Segment vertical dividers
                    val segW = size.width / count.toFloat()
                    for (i in 1 until count) {
                        val x = segW * i
                        drawLine(
                            color = Nx.Hairline.copy(alpha = 0.65f),
                            start = Offset(x, 8f),
                            end = Offset(x, size.height - 8f),
                            strokeWidth = 1f
                        )
                    }
                    // Active 2px signal underline
                    val activeX = segW * indicatorPos
                    drawRect(
                        color = activeSignal.ghost,
                        topLeft = Offset(activeX, 1f),
                        size = Size(segW, size.height - 1f)
                    )
                    drawRect(
                        color = activeSignal.core,
                        topLeft = Offset(activeX, size.height - 3f),
                        size = Size(segW, 3f)
                    )
                }
        ) {
            Row(modifier = Modifier.fillMaxWidth().fillMaxHeight()) {
                decks.forEachIndexed { idx, deck ->
                    val selected = idx == clampedIndex
                    val badges = badgeCounts[deck.index] ?: 0
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clickable(
                                role = Role.Tab,
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) {
                                if (idx != clampedIndex) {
                                    haptics.deckSwitch()
                                    onSelectDeck(deck.index)
                                }
                            }
                            .semantics {
                                contentDescription = "Deck ${deck.code} ${deck.title}"
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = deck.code,
                                style = NxType.L4,
                                color = if (selected) Nx.accentText(activeSignal).copy(alpha = 0.85f) else Nx.TextLo,
                                maxLines = 1
                            )
                            Text(
                                text = deck.label,
                                style = NxType.L1,
                                color = if (selected) Nx.TextHi else Nx.TextMid,
                                maxLines = 1
                            )
                        }
                        if (badges > 0) {
                            Canvas(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(top = 6.dp, end = 6.dp)
                                    .size(5.dp)
                            ) {
                                drawRect(color = Nx.Threat.core)
                            }
                        }
                    }
                }
            }
        }
    }
}
