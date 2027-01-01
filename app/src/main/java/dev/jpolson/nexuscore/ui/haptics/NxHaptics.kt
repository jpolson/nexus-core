package dev.jpolson.nexuscore.ui.haptics

import android.content.Context
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import java.util.concurrent.atomic.AtomicLong

/**
 * Tactical hardware haptics engine using Android 34+ [VibrationEffect.startComposition]
 * primitives with `arePrimitivesSupported` guard, graceful fallback to
 * [View.performHapticFeedback], and a strict 50ms debounce rate-limiter (§A7).
 */
class NxHaptics(
    context: Context,
    private val hostView: View? = null
) {
    private val vibrator: Vibrator? =
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator

    private val hasVibrator: Boolean = vibrator?.hasVibrator() == true
    private val lastFireMs = AtomicLong(0L)

    private val supportedPrimitives: Set<Int> = if (hasVibrator && vibrator != null) {
        val candidates = intArrayOf(
            VibrationEffect.Composition.PRIMITIVE_CLICK,
            VibrationEffect.Composition.PRIMITIVE_TICK,
            VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
            VibrationEffect.Composition.PRIMITIVE_THUD,
            VibrationEffect.Composition.PRIMITIVE_QUICK_RISE,
            VibrationEffect.Composition.PRIMITIVE_SLOW_RISE
        )
        try {
            val mask = vibrator.arePrimitivesSupported(*candidates)
            candidates.indices.mapNotNull { idx -> if (mask[idx]) candidates[idx] else null }.toSet()
        } catch (_: Throwable) {
            emptySet()
        }
    } else {
        emptySet()
    }

    private fun acquireRateLimit(minIntervalMs: Long = MIN_INTERVAL_MS): Boolean {
        val now = SystemClock.elapsedRealtime()
        while (true) {
            val prev = lastFireMs.get()
            if (now - prev < minIntervalMs) return false
            if (lastFireMs.compareAndSet(prev, now)) return true
        }
    }

    private fun playComposition(
        fallbackConstant: Int,
        minIntervalMs: Long = MIN_INTERVAL_MS,
        requiredPrimitives: IntArray,
        build: VibrationEffect.Composition.() -> Unit
    ) {
        if (!acquireRateLimit(minIntervalMs)) return
        val vib = vibrator
        if (hasVibrator && vib != null && requiredPrimitives.all { it in supportedPrimitives }) {
            try {
                val composition = VibrationEffect.startComposition()
                composition.build()
                vib.vibrate(composition.compose())
                return
            } catch (_: Throwable) {
                // Fall through to View haptic feedback
            }
        }
        hostView?.performHapticFeedback(fallbackConstant)
    }

    private fun playViewConstant(constant: Int, minIntervalMs: Long = MIN_INTERVAL_MS) {
        if (!acquireRateLimit(minIntervalMs)) return
        val fired = hostView?.performHapticFeedback(constant) == true
        if (!fired && hasVibrator && vibrator != null) {
            val fallbackPrim = when (constant) {
                HapticFeedbackConstants.CONFIRM -> VibrationEffect.Composition.PRIMITIVE_CLICK
                HapticFeedbackConstants.REJECT -> VibrationEffect.Composition.PRIMITIVE_LOW_TICK
                else -> VibrationEffect.Composition.PRIMITIVE_TICK
            }
            if (fallbackPrim in supportedPrimitives) {
                try {
                    vibrator.vibrate(
                        VibrationEffect.startComposition()
                            .addPrimitive(fallbackPrim, 0.55f)
                            .compose()
                    )
                } catch (_: Throwable) {
                    // No-op if hardware rejects vibration
                }
            }
        }
    }

    /** LOCAL LOCK engage: THUD 1.0 + 40ms + CLICK 0.6 (mechanical latch). */
    fun engageLocalLock() {
        playComposition(
            fallbackConstant = HapticFeedbackConstants.CONFIRM,
            requiredPrimitives = intArrayOf(
                VibrationEffect.Composition.PRIMITIVE_THUD,
                VibrationEffect.Composition.PRIMITIVE_CLICK
            )
        ) {
            addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 1.0f)
            addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.6f, 40)
        }
    }

    /** LOCAL LOCK release: QUICK_RISE 0.4 + TICK 0.3. */
    fun releaseLocalLock() {
        playComposition(
            fallbackConstant = HapticFeedbackConstants.CLOCK_TICK,
            requiredPrimitives = intArrayOf(
                VibrationEffect.Composition.PRIMITIVE_QUICK_RISE,
                VibrationEffect.Composition.PRIMITIVE_TICK
            )
        ) {
            addPrimitive(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, 0.4f)
            addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.3f, 20)
        }
    }

    /** Deck rail segment switch: SEGMENT_TICK. */
    fun deckSwitch() {
        playViewConstant(HapticFeedbackConstants.SEGMENT_TICK)
    }

    /** Tool call start: LOW_TICK 0.3. */
    fun toolStart() {
        playComposition(
            fallbackConstant = HapticFeedbackConstants.CLOCK_TICK,
            requiredPrimitives = intArrayOf(VibrationEffect.Composition.PRIMITIVE_LOW_TICK)
        ) {
            addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.3f)
        }
    }

    /** Tool call ok: TICK 0.5. */
    fun toolOk() {
        playComposition(
            fallbackConstant = HapticFeedbackConstants.CONFIRM,
            requiredPrimitives = intArrayOf(VibrationEffect.Composition.PRIMITIVE_TICK)
        ) {
            addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.5f)
        }
    }

    /** Tool call fail: REJECT. */
    fun toolFail() {
        playViewConstant(HapticFeedbackConstants.REJECT)
    }

    /** Cloud escalation shockwave: QUICK_RISE 0.6. */
    fun cloudEscalation() {
        playComposition(
            fallbackConstant = HapticFeedbackConstants.CONTEXT_CLICK,
            requiredPrimitives = intArrayOf(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE)
        ) {
            addPrimitive(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, 0.6f)
        }
    }

    /** HITL intercept: SLOW_RISE 0.7 -> CLICK 1.0. */
    fun hitlIntercept() {
        playComposition(
            fallbackConstant = HapticFeedbackConstants.LONG_PRESS,
            requiredPrimitives = intArrayOf(
                VibrationEffect.Composition.PRIMITIVE_SLOW_RISE,
                VibrationEffect.Composition.PRIMITIVE_CLICK
            )
        ) {
            addPrimitive(VibrationEffect.Composition.PRIMITIVE_SLOW_RISE, 0.7f)
            addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 1.0f, 35)
        }
    }

    /**
     * Progressive hold tick fired every ~100ms during 700ms approve or 1200ms kill hold.
     * Scales amplitude smoothly from 0.2 -> 0.8.
     */
    fun approveHoldTick(progress: Float) {
        val scale = (0.2f + 0.6f * progress.coerceIn(0f, 1f))
        playComposition(
            fallbackConstant = HapticFeedbackConstants.CLOCK_TICK,
            minIntervalMs = 80L,
            requiredPrimitives = intArrayOf(VibrationEffect.Composition.PRIMITIVE_TICK)
        ) {
            addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, scale)
        }
    }

    /** Final approve confirmation: CONFIRM. */
    fun approveConfirm() {
        playViewConstant(HapticFeedbackConstants.CONFIRM, minIntervalMs = 0L)
    }

    /** KILL switch confirmed: THUD 1.0 x2, 80ms apart. */
    fun killSwitch() {
        playComposition(
            fallbackConstant = HapticFeedbackConstants.REJECT,
            minIntervalMs = 0L,
            requiredPrimitives = intArrayOf(VibrationEffect.Composition.PRIMITIVE_THUD)
        ) {
            addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 1.0f)
            addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 1.0f, 80)
        }
    }

    /** Floating HUD pill magnetic edge snap: LOW_TICK 0.5. */
    fun pillSnap() {
        playComposition(
            fallbackConstant = HapticFeedbackConstants.CLOCK_TICK,
            requiredPrimitives = intArrayOf(VibrationEffect.Composition.PRIMITIVE_LOW_TICK)
        ) {
            addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.5f)
        }
    }

    companion object {
        const val MIN_INTERVAL_MS: Long = 50L
    }
}

@Composable
fun rememberNxHaptics(): NxHaptics {
    val context = LocalContext.current
    val view = LocalView.current
    return remember(context, view) { NxHaptics(context, view) }
}
