package dev.jpolson.nexuscore.ui.theme

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.spring
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.jpolson.nexuscore.R
import dev.jpolson.nexuscore.core.contract.ComputeVenue

/**
 * Semantic 5-step signal ramp per Tactical Neural OS §A2.
 * Full-strength [core] is reserved for elements < 48dp^2 or 1-2px strokes;
 * large surface fills must not exceed [wash] (12% alpha).
 */
@Immutable
class Signal(val core: Color) {
    val glow: Color = core.copy(alpha = 0.55f)
    val line: Color = core.copy(alpha = 0.28f)
    val wash: Color = core.copy(alpha = 0.12f)
    val ghost: Color = core.copy(alpha = 0.05f)

    override fun equals(other: Any?): Boolean =
        this === other || (other is Signal && core == other.core)

    override fun hashCode(): Int = core.hashCode()
}

fun Signal(argb: Long): Signal = Signal(Color(argb))

/**
 * Core surface, text, and semantic accent tokens (§A2).
 */
object Nx {
    // Surfaces — near-black Void avoids OLED black smear on 120Hz scroll
    val Void: Color = Color(0xFF030508)
    val Abyss: Color = Color(0xFF000000)       // Cutout / status-bar band only
    val Panel: Color = Color(0xFF0A0F15)       // Opaque primary card
    val PanelRaised: Color = Color(0xFF0F161E) // Opaque elevated card
    val Glass: Color = Color(0xCC0B1017)       // Overlays over live content ONLY
    val Hairline: Color = Color(0xFF1C2833)    // 1 physical px structure line
    val Grid: Color = Color(0x0AE6F7FF)        // 4% telemetry grid

    // Text — never pure #FFFFFF
    val TextHi: Color = Color(0xFFE6F7FF)      // Body / primary (~17:1 on Void)
    val TextMid: Color = Color(0xFF8FA3B3)     // Secondary (~7.5:1)
    val TextLo: Color = Color(0xFF4F6070)      // Labels >= 10sp caps only (~3.3:1)
    val TextOff: Color = Color(0xFF26313B)     // Disabled
    val Bone: Color = Color(0xFFD8E3E8)        // JSON strings / neutral data

    // Semantic signals
    val Local: Signal = Signal(0xFF00F0FF)     // LOCAL NPU / AI CORE
    val Cloud: Signal = Signal(0xFFFFB800)     // CLOUD ESCALATION
    val Live: Signal = Signal(0xFFBD00FF)      // DUPLEX LIVE AV
    val LiveText: Color = Color(0xFFD37CFF)    // Accessible text variant for Live (>= 4.5:1)
    val Threat: Signal = Signal(0xFFFF2A54)    // FIREWALL / HITL
    val Ok: Signal = Signal(0xFF3DFFA8)        // Tool success LED only — never a theme accent

    /**
     * Returns an accessible foreground color for small text (>= 4.5:1 on Void/Panel).
     * Automatically swaps raw [Live] violet for [LiveText] (`#D37CFF`).
     */
    fun accentText(signal: Signal): Color {
        val dr = signal.core.red - Live.core.red
        val dg = signal.core.green - Live.core.green
        val db = signal.core.blue - Live.core.blue
        return if (dr * dr + dg * dg + db * db < 0.04f) LiveText else signal.core
    }
}

/**
 * Maps active compute venue and lock/intercept overrides to the canonical [Signal].
 */
fun routeSignal(
    venue: ComputeVenue,
    localLocked: Boolean
): Signal = routeSignal(venue = venue, localLocked = localLocked, hitlActive = false)

fun routeSignal(
    venue: ComputeVenue,
    localLocked: Boolean,
    hitlActive: Boolean
): Signal = when {
    hitlActive -> Nx.Threat
    localLocked -> Nx.Local
    venue == ComputeVenue.CLOUD_GEMINI_LIVE_DUPLEX -> Nx.Live
    venue == ComputeVenue.CLOUD_GEMINI || venue == ComputeVenue.CLOUD_MULTI_PROVIDER -> Nx.Cloud
    else -> Nx.Local
}

/**
 * Terse uppercase route badge text for the Annunciator Strip and HUD.
 */
fun routeShortLabel(
    venue: ComputeVenue,
    localLocked: Boolean,
    hitlActive: Boolean = false
): String = when {
    hitlActive -> "HITL HOLD"
    localLocked -> "LOCAL·LOCK"
    venue == ComputeVenue.LOCAL_AICORE_NPU -> "LOCAL·NPU"
    venue == ComputeVenue.LOCAL_ARCH_PROOT -> "LOCAL·ARCH"
    venue == ComputeVenue.CLOUD_GEMINI -> "CLOUD·GEM"
    venue == ComputeVenue.CLOUD_MULTI_PROVIDER -> "CLOUD·MP"
    venue == ComputeVenue.CLOUD_GEMINI_LIVE_DUPLEX -> "DUPLEX·LIVE"
    else -> "LOCAL·NPU"
}

/**
 * Offline bundled font families (zero network/downloadable fonts).
 */
object NxFonts {
    val MichromaFamily: FontFamily = FontFamily(
        Font(R.font.michroma_regular, FontWeight.Normal)
    )

    val JetBrainsMonoFamily: FontFamily = FontFamily(
        Font(R.font.jetbrains_mono_light, FontWeight.Light),
        Font(R.font.jetbrains_mono_regular, FontWeight.Normal),
        Font(R.font.jetbrains_mono_medium, FontWeight.Medium)
    )

    val IbmPlexCondensedFamily: FontFamily = FontFamily(
        Font(R.font.ibm_plex_sans_condensed_regular, FontWeight.Normal),
        Font(R.font.ibm_plex_sans_condensed_medium, FontWeight.Medium)
    )
}

/**
 * Typography scale per Tactical Neural OS §A3.
 */
object NxType {
    const val MONO_FEATURES: String = "tnum, zero"

    /** L0 Deck title — Michroma wide face, strictly <= 16sp, uppercase, 0.20em tracking. */
    val L0: TextStyle = TextStyle(
        fontFamily = NxFonts.MichromaFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 2.6.sp,
        color = Nx.Local.core.copy(alpha = 0.80f)
    )

    /** L1 Section label — JetBrains Mono Medium, 10sp uppercase, 0.14em tracking. */
    val L1: TextStyle = TextStyle(
        fontFamily = NxFonts.JetBrainsMonoFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 10.sp,
        lineHeight = 14.sp,
        letterSpacing = 1.4.sp,
        fontFeatureSettings = MONO_FEATURES,
        color = Nx.TextLo
    )

    /** L2 Body / chat — IBM Plex Sans Condensed, sentence case, never monospace/caps. */
    val L2: TextStyle = TextStyle(
        fontFamily = NxFonts.IbmPlexCondensedFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
        color = Nx.TextHi
    )

    val L2Medium: TextStyle = L2.copy(fontWeight = FontWeight.Medium)

    /** L3 Data / JSON / tool args — JetBrains Mono tabular slashed zero. */
    val L3: TextStyle = TextStyle(
        fontFamily = NxFonts.JetBrainsMonoFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontFeatureSettings = MONO_FEATURES,
        color = Nx.TextHi
    )

    val L3Medium: TextStyle = L3.copy(fontWeight = FontWeight.Medium)

    /** L4 Micro telemetry — 9sp floor; clamp display fontScale <= 1.3 in chrome. */
    val L4: TextStyle = TextStyle(
        fontFamily = NxFonts.JetBrainsMonoFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 9.sp,
        lineHeight = 12.sp,
        letterSpacing = 0.6.sp,
        fontFeatureSettings = MONO_FEATURES,
        color = Nx.TextMid
    )

    /** Hero numerals (TPS, tokens, latency) — JetBrains Mono Light 28sp. */
    val HeroNumeral: TextStyle = TextStyle(
        fontFamily = NxFonts.JetBrainsMonoFamily,
        fontWeight = FontWeight.Light,
        fontSize = 28.sp,
        lineHeight = 32.sp,
        letterSpacing = (-0.5).sp,
        fontFeatureSettings = MONO_FEATURES,
        color = Nx.TextHi
    )
}

/**
 * Opposing-corner chamfer geometry ONLY (§A4).
 * Two cut corners (top-start + bottom-end); zero RoundedCornerShape anywhere.
 */
object NxShapes {
    val ChamferXs: CutCornerShape = CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp)
    val ChamferSm: CutCornerShape = CutCornerShape(topStart = 6.dp, bottomEnd = 6.dp)
    val ChamferMd: CutCornerShape = CutCornerShape(topStart = 10.dp, bottomEnd = 10.dp)
    val ChamferLg: CutCornerShape = CutCornerShape(topStart = 16.dp, bottomEnd = 16.dp)

    /**
     * Builds a clockwise closed path matching [CutCornerShape] with two opposing cuts.
     * Useful for 1-physical-px DrawScope borders and PathMeasure boot-in traces.
     */
    fun chamferPath(size: Size, cutPx: Float, insetPx: Float = 0.5f): Path {
        val w = size.width
        val h = size.height
        val l = insetPx
        val t = insetPx
        val r = (w - insetPx).coerceAtLeast(l)
        val b = (h - insetPx).coerceAtLeast(t)
        val c = cutPx.coerceIn(0f, (minOf(r - l, b - t) * 0.45f).coerceAtLeast(0f))
        return Path().apply {
            moveTo(l + c, t)
            lineTo(r, t)
            lineTo(r, b - c)
            lineTo(r - c, b)
            lineTo(l, b)
            lineTo(l, t + c)
            close()
        }
    }
}

/**
 * 4dp grid / 8dp rhythm spacing constants (§A4).
 */
object NxSpacing {
    val Xs = 4.dp
    val Sm = 8.dp
    val Md = 12.dp
    val Lg = 16.dp
    val Xl = 24.dp
    val AnnunciatorHeight = 28.dp
    val DeckRailHeight = 44.dp
}

/**
 * Motion tokens & reduced-motion utilities (§A5).
 */
object NxMotion {
    val Emph = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val Exit = CubicBezierEasing(0.3f, 0f, 1f, 1f)

    const val T_MICRO: Int = 90
    const val T_FAST: Int = 160
    const val T_BASE: Int = 240
    const val T_SLOW: Int = 400

    val Ui = spring<Float>(dampingRatio = 0.82f, stiffness = 700f)
    val Magnet = spring<Float>(dampingRatio = 0.60f, stiffness = 300f)

    const val MAX_CHROME_FONT_SCALE: Float = 1.3f

    fun isReducedMotionEnabled(context: Context): Boolean = try {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        ) == 0f
    } catch (_: Throwable) {
        false
    }
}

/**
 * Canonical 6-deck registry shared by AnnunciatorStrip, TacticalDeckRail, and Pager.
 */
@Immutable
data class NxDeckSpec(
    val index: Int,
    val code: String,
    val label: String,
    val title: String
)

object NxDecks {
    const val CMD = 0
    const val OPS = 1
    const val MSH = 2
    const val SOL = 3
    const val SRG = 4
    const val SHD = 5

    val All: List<NxDeckSpec> = listOf(
        NxDeckSpec(CMD, "01", "CMD", "COMMAND"),
        NxDeckSpec(OPS, "02", "OPS", "OPERATIONS"),
        NxDeckSpec(MSH, "03", "MSH", "MESH LAYERS"),
        NxDeckSpec(SOL, "04", "SOL", "SOUL MATRIX"),
        NxDeckSpec(SRG, "05", "SRG", "SURGEON"),
        NxDeckSpec(SHD, "06", "SHD", "SHIELD")
    )
}
