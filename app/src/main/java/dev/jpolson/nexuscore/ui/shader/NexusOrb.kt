package dev.jpolson.nexuscore.ui.shader

import android.content.Context
import android.graphics.RuntimeShader
import android.os.PowerManager
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.jpolson.nexuscore.ui.theme.LocalReducedMotion
import dev.jpolson.nexuscore.ui.theme.Nx
import dev.jpolson.nexuscore.ui.theme.NxMotion
import dev.jpolson.nexuscore.ui.theme.Signal
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Exact AGSL plasma orb shader per Tactical Neural OS §A6.
 * Premultiplied output rendered transparently over Void.
 * Includes:
 * - 3 counter-rotating plasma rings with 1/x natural bloom falloff
 * - Inner plasma core
 * - Orbiting thinking sparks proportional to uSpin
 * - Escalation shockwave ring driven by uShock
 * - Reinhard tonemapping + per-pixel OLED dithering
 */
const val ORB_AGSL: String = """
uniform float2 uRes;
uniform float  uTime;
uniform float  uLevel;
uniform float  uSpin;
uniform float  uShock;
layout(color) uniform half4 uCore;
layout(color) uniform half4 uEdge;

float hash(float2 p){ return fract(sin(dot(p, float2(127.1, 311.7))) * 43758.5453); }
float noise(float2 p){
  float2 i = floor(p), f = fract(p);
  float2 u = f * f * (3.0 - 2.0 * f);
  return mix(
    mix(hash(i), hash(i + float2(1.0, 0.0)), u.x),
    mix(hash(i + float2(0.0, 1.0)), hash(i + float2(1.0, 1.0)), u.x),
    u.y
  );
}
half4 main(float2 fc){
  float2 p = (fc - 0.5 * uRes) / max(min(uRes.x, uRes.y), 1.0) * 2.0;
  float r = length(p);
  float2 dir = p / max(r, 1e-4);
  half3 col = half3(0.0);
  for (int i = 0; i < 3; i++) {
    float fi = float(i);
    float sgn = (i == 1) ? -1.0 : 1.0;
    float n = noise(dir * (2.0 + fi) + float2(uTime * (0.5 + 0.3 * fi) * sgn, -uTime * 0.35));
    float ringR = 0.42 + fi * 0.16 + (n - 0.5) * (0.04 + 0.24 * uLevel);
    float w = 0.006 + 0.004 * fi;
    float g = w / (abs(r - ringR) + 0.5 * w);
    half3 ringTint = half3(mix(float3(uCore.rgb), float3(uEdge.rgb), fi * 0.5));
    col += ringTint * half(g * g * 0.30);
  }
  float core = smoothstep(0.40, 0.0, r) * (0.30 + 0.70 * noise(p * 3.0 + uTime * 0.8) * (0.4 + uLevel));
  col += half3(uCore.rgb) * half(core);
  float ang = atan(p.y, p.x) - uTime * (1.0 + 6.0 * uSpin);
  float ca = max(0.0, cos(ang * 5.0));
  float spark = (ca > 0.0 ? pow(ca, 40.0) : 0.0) * exp(-abs(r - 0.42) * 60.0) * uSpin;
  col += half3(uCore.rgb) * half(spark * 1.5);
  float wave = exp(-abs(r - uShock * 1.6) * 40.0) * (1.0 - uShock) * step(0.001, uShock);
  col += half3(uCore.rgb) * half(wave);
  col = col / (half3(1.0) + col);
  col += half3((hash(fc + uTime) - 0.5) / 255.0);
  half a = half(clamp(float(max(col.r, max(col.g, col.b))), 0.0, 1.0));
  return half4(col, a);
}
"""

@Immutable
enum class OrbVisualMode {
    IDLE,
    LISTEN,
    THINK,
    SPEAK,
    CLOUD,
    LIVE,
    HITL
}

/**
 * Resolves the canonical accent [Signal] for an [OrbVisualMode].
 */
fun orbModeSignal(mode: OrbVisualMode, fallback: Signal = Nx.Local): Signal = when (mode) {
    OrbVisualMode.CLOUD -> Nx.Cloud
    OrbVisualMode.LIVE -> Nx.Live
    OrbVisualMode.HITL -> Nx.Threat
    OrbVisualMode.IDLE,
    OrbVisualMode.LISTEN,
    OrbVisualMode.THINK,
    OrbVisualMode.SPEAK -> fallback
}

/**
 * Holds [State]<Float> providers for `level`, `spin`, and `shock`.
 * All float states are read **exclusively inside the Canvas draw phase**,
 * preventing per-frame Compose recomposition.
 */
@Stable
class OrbState(
    val mode: OrbVisualMode = OrbVisualMode.IDLE,
    val level: State<Float> = ZERO_STATE,
    val spin: State<Float> = ZERO_STATE,
    val shock: State<Float> = ZERO_STATE,
    val coreSignal: Signal = orbModeSignal(mode),
    val edgeColor: Color = if (mode == OrbVisualMode.LIVE) Nx.Local.core else Nx.Bone,
    val isAnimating: Boolean = mode != OrbVisualMode.HITL
) {
    companion object {
        val ZERO_STATE: State<Float> = mutableFloatStateOf(0f)
    }
}

/**
 * Remembers an [OrbState] whose animated floats are updated externally without recomposing.
 */
@Composable
fun rememberOrbState(
    mode: OrbVisualMode,
    level: State<Float> = OrbState.ZERO_STATE,
    spin: State<Float> = OrbState.ZERO_STATE,
    shock: State<Float> = OrbState.ZERO_STATE,
    coreSignal: Signal = orbModeSignal(mode),
    edgeColor: Color = if (mode == OrbVisualMode.LIVE) Nx.Local.core else Nx.Bone
): OrbState = remember(mode, level, spin, shock, coreSignal, edgeColor) {
    OrbState(
        mode = mode,
        level = level,
        spin = spin,
        shock = shock,
        coreSignal = coreSignal,
        edgeColor = edgeColor,
        isAnimating = mode != OrbVisualMode.HITL
    )
}

@Composable
private fun rememberThermalStatus(): Int {
    val context = LocalContext.current
    var status by remember {
        mutableIntStateOf(readInitialThermalStatus(context))
    }
    DisposableEffect(context) {
        val pm = context.getSystemService(PowerManager::class.java)
        if (pm == null) {
            onDispose { }
        } else {
            val listener = PowerManager.OnThermalStatusChangedListener { newStatus ->
                status = newStatus
            }
            try {
                pm.addThermalStatusListener(context.mainExecutor, listener)
            } catch (_: Throwable) {
                // Keep default status if device restricts thermal listener
            }
            onDispose {
                try {
                    pm.removeThermalStatusListener(listener)
                } catch (_: Throwable) {
                    // Ignore teardown errors
                }
            }
        }
    }
    return status
}

private fun readInitialThermalStatus(context: Context): Int = try {
    context.getSystemService(PowerManager::class.java)?.currentThermalStatus
        ?: PowerManager.THERMAL_STATUS_NONE
} catch (_: Throwable) {
    PowerManager.THERMAL_STATUS_NONE
}

@Composable
private fun rememberIsResumed(): Boolean {
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, _ ->
            resumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    return resumed
}

/**
 * Full-fidelity AGSL plasma orb (§A6) with LTPO & thermal discipline (P1 #12):
 * - Auto-freezes `uTime` after 10s in [OrbVisualMode.IDLE]
 * - Freezes `uTime` during [OrbVisualMode.HITL] and draws a 1Hz pulsing segmented crimson reticle
 * - Thermal MODERATE -> caps at 30fps via frame skip; SEVERE+ -> static radial gradient
 * - Pauses whenever lifecycle < RESUMED
 * - Honors reduced motion (`ANIMATOR_DURATION_SCALE == 0`)
 * - All continuous reads occur in Canvas draw phase -> zero per-frame recomposition
 */
@Composable
fun NexusOrb(
    state: OrbState,
    modifier: Modifier = Modifier,
    maxFps: Int = 60,
    idleFreezeAfterMs: Long = IDLE_FREEZE_MS
) {
    val reducedMotion = LocalReducedMotion.current
    val thermalStatus = rememberThermalStatus()
    val isResumed = rememberIsResumed()

    val severeThermal = thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
    val moderateThermal = thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
    val useStaticGradient = reducedMotion || severeThermal

    val effectiveFps = remember(maxFps, moderateThermal) {
        if (moderateThermal) min(maxFps, 30) else maxFps
    }

    val coreState = animateColorAsState(
        targetValue = state.coreSignal.core,
        animationSpec = if (reducedMotion) tween(0) else tween(NxMotion.T_SLOW, easing = NxMotion.Emph),
        label = "orbCoreColor"
    )
    val edgeState = animateColorAsState(
        targetValue = state.edgeColor,
        animationSpec = if (reducedMotion) tween(0) else tween(NxMotion.T_SLOW, easing = NxMotion.Emph),
        label = "orbEdgeColor"
    )

    val shader = remember(useStaticGradient) {
        if (useStaticGradient) null else RuntimeShader(ORB_AGSL)
    }
    val shaderBrush = remember(shader) {
        shader?.let { ShaderBrush(it) }
    }

    // Read ONLY inside Canvas draw scope -> zero recomposition per frame
    val time = remember { mutableFloatStateOf(0f) }
    val reticlePulse = remember { mutableFloatStateOf(1f) }
    val idleFrozen = remember(state.mode) { mutableStateOf(false) }

    val shouldStepShader = !useStaticGradient &&
        isResumed &&
        state.isAnimating &&
        state.mode != OrbVisualMode.HITL &&
        !(state.mode == OrbVisualMode.IDLE && idleFrozen.value)

    // Shader time loop with 10s IDLE auto-freeze & frame-skip FPS cap
    LaunchedEffect(shouldStepShader, state.mode, effectiveFps, idleFreezeAfterMs) {
        if (!shouldStepShader) return@LaunchedEffect
        val minFrameNanos = 1_000_000_000L / effectiveFps.coerceAtLeast(1)
        val startTime = time.floatValue
        val idleStartNanos = withFrameNanos { it }
        var lastDrawNanos = idleStartNanos
        while (true) {
            val frameNanos = withFrameNanos { it }
            if (frameNanos - lastDrawNanos < minFrameNanos) continue
            lastDrawNanos = frameNanos
            val elapsedSec = (frameNanos - idleStartNanos) / 1_000_000_000f
            val speedScale = if (state.mode == OrbVisualMode.IDLE) 0.25f else 1.0f
            time.floatValue = startTime + elapsedSec * speedScale
            if (state.mode == OrbVisualMode.IDLE &&
                (frameNanos - idleStartNanos) >= idleFreezeAfterMs * 1_000_000L
            ) {
                idleFrozen.value = true
                break
            }
        }
    }

    // 1Hz segmented crimson reticle pulse while in HITL intercept mode (uTime remains frozen)
    val shouldPulseReticle = state.mode == OrbVisualMode.HITL && isResumed && !reducedMotion
    LaunchedEffect(shouldPulseReticle) {
        if (!shouldPulseReticle) {
            reticlePulse.floatValue = 1f
            return@LaunchedEffect
        }
        val t0 = withFrameNanos { it }
        var lastNanos = t0
        val minFrameNanos = 1_000_000_000L / 30L
        while (true) {
            val now = withFrameNanos { it }
            if (now - lastNanos < minFrameNanos) continue
            lastNanos = now
            val sec = (now - t0) / 1_000_000_000f
            reticlePulse.floatValue = 0.45f + 0.55f * (0.5f + 0.5f * cos(sec * 2f * PI.toFloat()))
        }
    }

    Canvas(modifier = modifier) {
        val coreColor = coreState.value
        val edgeColor = edgeState.value

        if (shader != null && shaderBrush != null) {
            shader.setFloatUniform("uRes", size.width, size.height)
            shader.setFloatUniform("uTime", time.floatValue)
            shader.setFloatUniform("uLevel", state.level.value.coerceIn(0f, 1f))
            shader.setFloatUniform("uSpin", state.spin.value.coerceIn(0f, 1f))
            shader.setFloatUniform("uShock", state.shock.value.coerceIn(0f, 1f))
            shader.setColorUniform("uCore", coreColor.toArgb())
            shader.setColorUniform("uEdge", edgeColor.toArgb())
            drawRect(shaderBrush)
        } else {
            // Static radial gradient fallback for severe thermal or reduced motion
            val radius = min(size.width, size.height) * 0.46f
            val center = Offset(size.width * 0.5f, size.height * 0.5f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        coreColor.copy(alpha = 0.65f),
                        coreColor.copy(alpha = 0.22f),
                        edgeColor.copy(alpha = 0.08f),
                        Color.Transparent
                    ),
                    center = center,
                    radius = radius.coerceAtLeast(1f)
                ),
                radius = radius,
                center = center
            )
            drawCircle(
                color = coreColor.copy(alpha = 0.45f),
                radius = radius * 0.52f,
                center = center,
                style = Stroke(width = 1f)
            )
            drawCircle(
                color = edgeColor.copy(alpha = 0.28f),
                radius = radius * 0.72f,
                center = center,
                style = Stroke(width = 1f)
            )
        }

        // HITL overlay: pulsing 1Hz segmented crimson tactical reticle while shader uTime is frozen
        if (state.mode == OrbVisualMode.HITL) {
            val pulseAlpha = reticlePulse.floatValue
            val d = min(size.width, size.height)
            val reticleR = d * 0.44f
            val topLeft = Offset((size.width - reticleR * 2f) * 0.5f, (size.height - reticleR * 2f) * 0.5f)
            val arcSize = Size(reticleR * 2f, reticleR * 2f)
            val reticleColor = Nx.Threat.core.copy(alpha = pulseAlpha)
            for (seg in 0 until 8) {
                drawArc(
                    color = reticleColor,
                    startAngle = seg * 45f + 6f,
                    sweepAngle = 33f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = 2f, cap = StrokeCap.Butt)
                )
            }
            // Inner cardinal ticks
            val center = Offset(size.width * 0.5f, size.height * 0.5f)
            for (i in 0 until 4) {
                val rad = (i * PI / 2.0)
                val inner = Offset(
                    center.x + (cos(rad) * (reticleR - 8f)).toFloat(),
                    center.y + (sin(rad) * (reticleR - 8f)).toFloat()
                )
                val outer = Offset(
                    center.x + (cos(rad) * (reticleR + 6f)).toFloat(),
                    center.y + (sin(rad) * (reticleR + 6f)).toFloat()
                )
                drawLine(color = reticleColor, start = inner, end = outer, strokeWidth = 1.5f)
            }
        }
    }
}

/**
 * Compact plasma orb for the Annunciator Strip (20–24dp) and Floating HUD Pill (28dp).
 * Strictly capped at 30fps, freezes after 10s idle, respects thermal & reduced motion.
 */
@Composable
fun MiniNexusOrb(
    mode: OrbVisualMode,
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    level: State<Float> = OrbState.ZERO_STATE,
    spin: State<Float> = OrbState.ZERO_STATE,
    accentOverride: Signal? = null
) {
    val state = rememberOrbState(
        mode = mode,
        level = level,
        spin = spin,
        shock = OrbState.ZERO_STATE,
        coreSignal = accentOverride ?: orbModeSignal(mode)
    )
    NexusOrb(
        state = state,
        modifier = modifier.size(size),
        maxFps = 30
    )
}

const val IDLE_FREEZE_MS: Long = 10_000L
