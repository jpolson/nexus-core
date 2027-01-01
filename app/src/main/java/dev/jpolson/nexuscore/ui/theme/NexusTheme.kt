package dev.jpolson.nexuscore.ui.theme

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import dev.jpolson.nexuscore.core.contract.ComputeVenue

/**
 * Active semantic route signal provided down the entire UI tree.
 * Automatically animates over 400ms ([NxMotion.Emph]) when compute route,
 * LOCAL LOCK, or HITL intercept state changes.
 */
val LocalActiveSignal = compositionLocalOf { Nx.Local }

/**
 * Whether operator LOCAL LOCK is currently engaged.
 */
val LocalLocalLocked = compositionLocalOf { false }

/**
 * Whether a HITL intercept overlay is active across the workspace.
 */
val LocalHitlActive = compositionLocalOf { false }

/**
 * Whether system animator duration scale is 0 (reduced motion).
 */
val LocalReducedMotion = compositionLocalOf { false }

private fun buildNexusColorScheme(active: Signal): ColorScheme = darkColorScheme(
    primary = active.core,
    onPrimary = Nx.Abyss,
    primaryContainer = active.wash,
    onPrimaryContainer = Nx.TextHi,
    secondary = Nx.TextMid,
    onSecondary = Nx.Abyss,
    secondaryContainer = Nx.PanelRaised,
    onSecondaryContainer = Nx.TextHi,
    tertiary = Nx.Cloud.core,
    onTertiary = Nx.Abyss,
    background = Nx.Void,
    onBackground = Nx.TextHi,
    surface = Nx.Panel,
    onSurface = Nx.TextHi,
    surfaceVariant = Nx.PanelRaised,
    onSurfaceVariant = Nx.TextMid,
    surfaceContainerLowest = Nx.Abyss,
    surfaceContainerLow = Nx.Void,
    surfaceContainer = Nx.Panel,
    surfaceContainerHigh = Nx.PanelRaised,
    surfaceContainerHighest = Nx.PanelRaised,
    outline = Nx.Hairline,
    outlineVariant = active.line,
    error = Nx.Threat.core,
    onError = Nx.Abyss,
    errorContainer = Nx.Threat.wash,
    onErrorContainer = Nx.TextHi,
    scrim = Nx.Abyss.copy(alpha = 0.78f)
)

private val NexusMaterialShapes = Shapes(
    extraSmall = NxShapes.ChamferXs,
    small = NxShapes.ChamferSm,
    medium = NxShapes.ChamferMd,
    large = NxShapes.ChamferLg,
    extraLarge = NxShapes.ChamferLg
)

private val NexusMaterialTypography = Typography(
    displaySmall = NxType.HeroNumeral,
    headlineSmall = NxType.L0,
    titleSmall = NxType.L1,
    bodyLarge = NxType.L2,
    bodyMedium = NxType.L2,
    bodySmall = NxType.L3,
    labelLarge = NxType.L3Medium,
    labelMedium = NxType.L1,
    labelSmall = NxType.L4
)

/**
 * Root theme for NEXUS // CORE.
 * Re-tints all active UI chrome smoothly over 400ms whenever [venue],
 * [localLocked], or [hitlActive] switches.
 */
@Composable
fun NexusTheme(
    venue: ComputeVenue = ComputeVenue.LOCAL_AICORE_NPU,
    localLocked: Boolean = false,
    hitlActive: Boolean = false,
    content: @Composable () -> Unit
) {
    val targetSignal = remember(venue, localLocked, hitlActive) {
        routeSignal(venue = venue, localLocked = localLocked, hitlActive = hitlActive)
    }
    NexusTheme(
        activeSignal = targetSignal,
        localLocked = localLocked,
        hitlActive = hitlActive,
        content = content
    )
}

@Composable
fun NexusTheme(
    activeSignal: Signal,
    localLocked: Boolean = false,
    hitlActive: Boolean = false,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val reducedMotion = remember(context) { NxMotion.isReducedMotionEnabled(context) }

    val animatedCore by animateColorAsState(
        targetValue = activeSignal.core,
        animationSpec = if (reducedMotion) {
            tween(durationMillis = 0)
        } else {
            tween(durationMillis = NxMotion.T_SLOW, easing = NxMotion.Emph)
        },
        label = "nexusRouteSignalCore"
    )
    val animatedSignal = remember(animatedCore) { Signal(animatedCore) }
    val colorScheme = remember(animatedSignal) { buildNexusColorScheme(animatedSignal) }

    CompositionLocalProvider(
        LocalActiveSignal provides animatedSignal,
        LocalLocalLocked provides localLocked,
        LocalHitlActive provides hitlActive,
        LocalReducedMotion provides reducedMotion
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = NexusMaterialTypography,
            shapes = NexusMaterialShapes,
            content = content
        )
    }
}

/**
 * Clamps display `fontScale` to [maxScale] (default 1.3f) inside fixed-height
 * chrome bars (Annunciator Strip, Deck Rail, HUD Pill) without restricting
 * accessibility font scaling on chat/body content.
 */
@Composable
fun WithClampedFontScale(
    maxScale: Float = NxMotion.MAX_CHROME_FONT_SCALE,
    content: @Composable () -> Unit
) {
    val density = LocalDensity.current
    val clamped = remember(density.density, density.fontScale, maxScale) {
        Density(
            density = density.density,
            fontScale = density.fontScale.coerceAtMost(maxScale)
        )
    }
    CompositionLocalProvider(LocalDensity provides clamped, content = content)
}
