package dev.jpolson.nexuscore.service

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.View
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import dev.jpolson.nexuscore.core.contract.HitlResolution
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Translucent [FragmentActivity] hosting `androidx.biometric.BiometricPrompt` for
 * `BIOMETRIC_LOCK` firewall tools (P0 finding #7) and fallback notification HITL approvals (§B5).
 *
 * Completes [BiometricGateBridge] on authentication success, cancel, error, or destruction so
 * callers awaiting the `CompletableDeferred<Boolean>` never hang.
 */
class BiometricGateActivity : FragmentActivity() {

    private val completed = AtomicBoolean(false)
    private var promptStarted = false
    private var notificationHitlRequestId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)

        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        setContentView(View(this))

        val fromNotification = intent?.getBooleanExtra(EXTRA_NOTIFICATION_HITL_APPROVE, false) == true
        if (fromNotification) {
            notificationHitlRequestId = intent?.getStringExtra(EXTRA_REQUEST_ID)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!promptStarted) {
            promptStarted = true
            launchBiometricPrompt()
        }
    }

    override fun onDestroy() {
        if (completed.compareAndSet(false, true)) {
            resolveAndFinish(approved = false, finishActivity = false)
        }
        super.onDestroy()
    }

    private fun launchBiometricPrompt() {
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL

        val canAuth = BiometricManager.from(this).canAuthenticate(authenticators)
        if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) {
            resolveAndFinish(approved = false)
            return
        }

        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    resolveAndFinish(approved = true)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    resolveAndFinish(approved = false)
                }

                override fun onAuthenticationFailed() {
                    super.onAuthenticationFailed()
                    // Keep prompt open for retry until error/cancel
                }
            }
        )

        val meta = BiometricGateBridge.activeRequestMeta
        val titleOverride = intent?.getStringExtra(EXTRA_TITLE_OVERRIDE)
        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle(titleOverride ?: meta.title)
            .setSubtitle(meta.subtitle)
            .setDescription(meta.description)
            .setAllowedAuthenticators(authenticators)
            .setConfirmationRequired(true)
            .build()

        runCatching { prompt.authenticate(promptInfo) }
            .onFailure { resolveAndFinish(approved = false) }
    }

    private fun resolveAndFinish(approved: Boolean, finishActivity: Boolean = true) {
        completed.set(true)
        BiometricGateBridge.completeResult(approved)

        val reqId = notificationHitlRequestId
        if (reqId != null) {
            ServiceEventBus.emit(
                ServiceEvent.HitlActionFromNotification(requestId = reqId, approved = approved)
            )
            val resolution = if (approved) {
                HitlResolution.Approved()
            } else {
                HitlResolution.Denied("Biometric verification denied")
            }
            ServicePortRegistry.currentCoordinatorPort()?.resolveHitl(reqId, resolution)
        }

        if (finishActivity && !isFinishing && !isDestroyed) {
            finish()
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }
    }

    companion object {
        const val EXTRA_REQUEST_ID = "extra_request_id"
        const val EXTRA_NOTIFICATION_HITL_APPROVE = "extra_notification_hitl_approve"
        const val EXTRA_TITLE_OVERRIDE = "extra_title_override"
    }
}
