package dev.jpolson.nexuscore.service

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/**
 * Translucent, zero-chrome foreground bridge activity ([NanoForegroundGate], P0 finding #1).
 *
 * ML Kit GenAI / AICore rejects inference when the app process is not top foreground with
 * `GenAiException(BACKGROUND_USE_BLOCKED)` (`E-AIC-07`). When cron triggers, overlay interactions,
 * QS tiles, or Reverse-MCP requests require Gemini Nano 4 while backgrounded, [NanoForegroundGate]
 * launches this `1x1` transparent `noHistory` / `excludeFromRecents` activity, awaits `onResume`,
 * holds the foreground window until inference finishes, and closes without transition animation.
 */
class NanoHostActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)

        window.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(1, 1)
            addFlags(
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            )
            setDimAmount(0f)
        }
        setContentView(View(this))
    }

    override fun onResume() {
        super.onResume()
        NanoForegroundGate.onHostResumed()
        lifecycleScope.launch {
            NanoForegroundGate.awaitReleaseSignal()
            if (!isFinishing && !isDestroyed) {
                finish()
                overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
            }
        }
    }

    override fun onDestroy() {
        NanoForegroundGate.onHostDestroyed()
        super.onDestroy()
    }
}
