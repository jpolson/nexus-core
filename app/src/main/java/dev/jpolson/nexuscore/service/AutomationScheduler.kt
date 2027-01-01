package dev.jpolson.nexuscore.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.TimeUnit

/**
 * Background automation & cron scheduler (§B3 / P0 #1 / P0 #8).
 *
 * - Uses `WorkManager` (>= 15 min periodic) for recurring cron schedules.
 * - Uses `AlarmManager.setExactAndAllowWhileIdle` when `canScheduleExactAlarms()` is granted,
 *   otherwise falls back gracefully to `WorkManager` `OneTimeWorkRequest`.
 * - Clipboard monitor helper emits untrusted clipboard events when active in foreground.
 */
class AutomationScheduler(context: Context) {

    private val appContext: Context = context.applicationContext ?: context
    private val workManager: WorkManager = WorkManager.getInstance(appContext)
    private val alarmManager: AlarmManager? =
        appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

    private var clipboardListener: ClipboardManager.OnPrimaryClipChangedListener? = null

    fun canScheduleExactAlarms(): Boolean {
        return alarmManager?.canScheduleExactAlarms() == true
    }

    /**
     * Schedules a periodic cron task via `WorkManager` (Android enforces minimum 15-minute period).
     */
    fun schedulePeriodicCron(
        triggerId: String,
        intervalMinutes: Long,
        promptTemplate: String
    ) {
        val safeInterval = intervalMinutes.coerceAtLeast(15L)
        val input = Data.Builder()
            .putString(KEY_TRIGGER_ID, triggerId)
            .putString(KEY_TRIGGER_TYPE, "CRON")
            .putString(KEY_PROMPT_TEMPLATE, promptTemplate)
            .build()

        val request = PeriodicWorkRequestBuilder<AutomationWorker>(safeInterval, TimeUnit.MINUTES)
            .setInputData(input)
            .addTag(workTagFor(triggerId))
            .build()

        workManager.enqueueUniquePeriodicWork(
            uniqueWorkName(triggerId),
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
    }

    /**
     * Schedules a one-shot trigger at [triggerAtEpochMs]. Uses `setExactAndAllowWhileIdle` when
     * `canScheduleExactAlarms()` is true; otherwise schedules a delayed `WorkManager` task.
     */
    fun scheduleExactOrDeferredTrigger(
        triggerId: String,
        triggerAtEpochMs: Long,
        promptTemplate: String
    ): Boolean {
        val now = System.currentTimeMillis()
        val delayMs = (triggerAtEpochMs - now).coerceAtLeast(0L)

        if (canScheduleExactAlarms() && alarmManager != null) {
            val intent = Intent(appContext, TriggerReceiver::class.java).apply {
                action = TriggerReceiver.ACTION_EXACT_ALARM_TRIGGER
                putExtra(KEY_TRIGGER_ID, triggerId)
                putExtra(KEY_PROMPT_TEMPLATE, promptTemplate)
            }
            val pi = PendingIntent.getBroadcast(
                appContext,
                triggerId.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            return runCatching {
                val am = alarmManager ?: return@runCatching false
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtEpochMs, pi)
                true
            }.getOrElse {
                enqueueWorkManagerOneShot(triggerId, delayMs, promptTemplate)
                false
            }
        }

        enqueueWorkManagerOneShot(triggerId, delayMs, promptTemplate)
        return false
    }

    private fun enqueueWorkManagerOneShot(
        triggerId: String,
        delayMs: Long,
        promptTemplate: String
    ) {
        val input = Data.Builder()
            .putString(KEY_TRIGGER_ID, triggerId)
            .putString(KEY_TRIGGER_TYPE, "CRON")
            .putString(KEY_PROMPT_TEMPLATE, promptTemplate)
            .build()

        val req = OneTimeWorkRequestBuilder<AutomationWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setInputData(input)
            .addTag(workTagFor(triggerId))
            .build()

        workManager.enqueueUniqueWork(
            uniqueWorkName(triggerId),
            ExistingWorkPolicy.REPLACE,
            req
        )
    }

    fun cancelTrigger(triggerId: String) {
        workManager.cancelUniqueWork(uniqueWorkName(triggerId))
        workManager.cancelAllWorkByTag(workTagFor(triggerId))
        val intent = Intent(appContext, TriggerReceiver::class.java).apply {
            action = TriggerReceiver.ACTION_EXACT_ALARM_TRIGGER
        }
        val pi = PendingIntent.getBroadcast(
            appContext,
            triggerId.hashCode(),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (pi != null) {
            runCatching { alarmManager?.cancel(pi) }
        }
    }

    fun startClipboardTriggerMonitor() {
        if (clipboardListener != null) return
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            val clipText = runCatching {
                cm.primaryClip?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)
                    ?.coerceToText(appContext)
                    ?.toString()
            }.getOrNull().orEmpty()

            if (clipText.isNotBlank()) {
                val wrapped = ServiceEventBus.wrapUntrusted("clipboard", clipText)
                _lastClipboardTimestampMs.value = System.currentTimeMillis()
                ServiceEventBus.emit(
                    ServiceEvent.TriggerFired(
                        triggerType = "CLIPBOARD",
                        triggerId = null,
                        promptTemplate = "Clipboard updated",
                        untrustedPayload = wrapped
                    )
                )
            }
        }
        clipboardListener = listener
        runCatching { cm.addPrimaryClipChangedListener(listener) }
    }

    fun stopClipboardTriggerMonitor() {
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboardListener?.let { listener ->
            runCatching { cm.removePrimaryClipChangedListener(listener) }
        }
        clipboardListener = null
    }

    companion object {
        const val KEY_TRIGGER_ID = "trigger_id"
        const val KEY_TRIGGER_TYPE = "trigger_type"
        const val KEY_PROMPT_TEMPLATE = "prompt_template"

        private val _lastClipboardTimestampMs = MutableStateFlow(0L)
        val lastClipboardTimestampMs: StateFlow<Long> = _lastClipboardTimestampMs.asStateFlow()

        private fun uniqueWorkName(triggerId: String) = "nexus_cron_$triggerId"
        private fun workTagFor(triggerId: String) = "nexus_trigger_$triggerId"
    }
}

class AutomationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val triggerId = inputData.getString(AutomationScheduler.KEY_TRIGGER_ID)
        val triggerType = inputData.getString(AutomationScheduler.KEY_TRIGGER_TYPE) ?: "CRON"
        val promptTemplate = inputData.getString(AutomationScheduler.KEY_PROMPT_TEMPLATE)
            ?: "Execute scheduled automation check"

        val wrappedPayload = ServiceEventBus.wrapUntrusted(
            "automation_${triggerType.lowercase()}",
            promptTemplate
        )
        ServiceEventBus.emit(
            ServiceEvent.TriggerFired(
                triggerType = triggerType,
                triggerId = triggerId,
                promptTemplate = promptTemplate,
                untrustedPayload = wrappedPayload
            )
        )
        return Result.success()
    }
}
