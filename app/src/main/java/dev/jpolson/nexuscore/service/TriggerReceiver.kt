package dev.jpolson.nexuscore.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony

/**
 * System & Automation Trigger Receiver (§B2 / §B3 / P0 #5 / P0 #8).
 *
 * CRITICAL ANDROID 14–17 CONSTRAINTS:
 * - On `BOOT_COMPLETED`, starts ONLY [MeshHostService] (`FOREGROUND_SERVICE_TYPE_SPECIAL_USE`).
 * - NEVER starts [VoiceSessionService] (microphone/camera FGS) from `BOOT_COMPLETED`,
 *   `ACTION_POWER_CONNECTED`, or alarm receivers (`ForegroundServiceStartNotAllowedException`, P0 #8).
 * - All external SMS payloads are wrapped in `<untrusted src="sms">` tags (P0 #5).
 */
class TriggerReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) return
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                // Allowed: specialUse FGS on boot (never mic/camera FGS)
                MeshHostService.start(context.applicationContext)
            }

            ACTION_EXACT_ALARM_TRIGGER -> {
                val triggerId = intent.getStringExtra(AutomationScheduler.KEY_TRIGGER_ID)
                val prompt = intent.getStringExtra(AutomationScheduler.KEY_PROMPT_TEMPLATE)
                    ?: "Scheduled alarm trigger fired"
                ServiceEventBus.emit(
                    ServiceEvent.TriggerFired(
                        triggerType = "CRON",
                        triggerId = triggerId,
                        promptTemplate = prompt,
                        untrustedPayload = ServiceEventBus.wrapUntrusted("exact_alarm", prompt)
                    )
                )
            }

            Intent.ACTION_POWER_CONNECTED -> {
                // Emit charging trigger event only — do NOT cold-start microphone FGS here (P0 #8)
                ServiceEventBus.emit(
                    ServiceEvent.TriggerFired(
                        triggerType = "CHARGING",
                        triggerId = "power_connected",
                        promptTemplate = "Device connected to power",
                        untrustedPayload = ServiceEventBus.wrapUntrusted("system_power", "POWER_CONNECTED")
                    )
                )
            }

            Intent.ACTION_POWER_DISCONNECTED -> {
                ServiceEventBus.emit(
                    ServiceEvent.TriggerFired(
                        triggerType = "CHARGING",
                        triggerId = "power_disconnected",
                        promptTemplate = "Device disconnected from power",
                        untrustedPayload = ServiceEventBus.wrapUntrusted("system_power", "POWER_DISCONNECTED")
                    )
                )
            }

            Telephony.Sms.Intents.SMS_RECEIVED_ACTION -> {
                val messages = runCatching {
                    Telephony.Sms.Intents.getMessagesFromIntent(intent)
                }.getOrNull().orEmpty()
                if (messages.isNotEmpty()) {
                    val sender = messages.firstOrNull()?.displayOriginatingAddress ?: "unknown"
                    val body = messages.joinToString(separator = "") { it.messageBody.orEmpty() }
                    val wrapped = ServiceEventBus.wrapUntrusted("sms", "FROM: $sender\nBODY: $body")
                    ServiceEventBus.emit(
                        ServiceEvent.TriggerFired(
                            triggerType = "SMS",
                            triggerId = null,
                            promptTemplate = "Incoming SMS from $sender",
                            untrustedPayload = wrapped
                        )
                    )
                }
            }

            ACTION_HITL_DENY -> {
                val requestId = intent.getStringExtra(EXTRA_HITL_REQUEST_ID) ?: return
                ServiceEventBus.emit(
                    ServiceEvent.HitlActionFromNotification(requestId = requestId, approved = false)
                )
                ServicePortRegistry.currentCoordinatorPort()?.resolveHitl(
                    requestId = requestId,
                    resolution = dev.jpolson.nexuscore.core.contract.HitlResolution.Denied("Denied from notification")
                )
            }
        }
    }

    companion object {
        const val ACTION_EXACT_ALARM_TRIGGER = "dev.jpolson.nexuscore.action.EXACT_ALARM_TRIGGER"
        const val ACTION_HITL_DENY = "dev.jpolson.nexuscore.action.HITL_DENY"
        const val EXTRA_HITL_REQUEST_ID = "extra_hitl_request_id"
    }
}
