package dev.jpolson.nexuscore.service

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

data class NotificationActionSnapshot(
    val index: Int,
    val title: String,
    val hasRemoteInput: Boolean
)

data class NotificationSnapshot(
    val key: String,
    val packageName: String,
    val title: String,
    val text: String,
    val postTimeMs: Long,
    val isOngoing: Boolean,
    val actions: List<NotificationActionSnapshot>
) {
    val hasReplyAction: Boolean
        get() = actions.any { it.hasRemoteInput }
}

/**
 * NEXUS // CORE Notification Listener Service (§B5).
 *
 * - Maintains an immutable active notification cache in [activeNotificationsFlow].
 * - Retains transient [Notification.Action] refs in memory so MCP tools can trigger
 *   inline `RemoteInput` replies or action intents.
 * - Automatically calls [requestRebind] on [onListenerDisconnected] (§B5).
 * - Dispatches incoming notifications to [ServiceEventBus] wrapped as untrusted (P0 #5).
 */
class NexusNotificationListenerService : NotificationListenerService() {

    private data class CachedActionEntry(
        val action: Notification.Action,
        val remoteInput: RemoteInput?
    )

    private val actionCache = ConcurrentHashMap<String, List<CachedActionEntry>>()

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        _isConnected.value = true
        refreshActiveCache()
    }

    override fun onListenerDisconnected() {
        _isConnected.value = false
        if (instance === this) {
            instance = null
        }
        // §B5: Rebind automatically if disconnected by system
        runCatching {
            requestRebind(ComponentName(this, NexusNotificationListenerService::class.java))
        }
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (sbn.packageName == applicationContext.packageName) return
        refreshActiveCache()

        val extras = sbn.notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val body = (extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras?.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        if (title.isNotBlank() || body.isNotBlank()) {
            val wrapped = ServiceEventBus.wrapUntrusted(
                "notif_${sbn.packageName}",
                "TITLE: $title\nBODY: $body"
            )
            ServiceEventBus.emit(
                ServiceEvent.TriggerFired(
                    triggerType = "NOTIFICATION",
                    triggerId = null,
                    promptTemplate = "Notification event received from ${sbn.packageName}",
                    untrustedPayload = wrapped,
                    sourcePackage = sbn.packageName
                )
            )
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn != null) {
            actionCache.remove(sbn.key)
        }
        refreshActiveCache()
    }

    fun refreshActiveCache() {
        val active = runCatching { activeNotifications }.getOrNull() ?: return
        val selfPkg = applicationContext.packageName
        val snapshots = mutableListOf<NotificationSnapshot>()

        val validKeys = HashSet<String>()
        for (sbn in active) {
            if (sbn.packageName == selfPkg) continue
            validKeys.add(sbn.key)

            val extras = sbn.notification.extras
            val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val text = (extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras?.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()

            val cachedActions = mutableListOf<CachedActionEntry>()
            val actionSnapshots = mutableListOf<NotificationActionSnapshot>()
            sbn.notification.actions?.forEachIndexed { idx, act ->
                val ri = act.remoteInputs?.firstOrNull()
                cachedActions.add(CachedActionEntry(act, ri))
                actionSnapshots.add(
                    NotificationActionSnapshot(
                        index = idx,
                        title = act.title?.toString().orEmpty(),
                        hasRemoteInput = ri != null
                    )
                )
            }
            actionCache[sbn.key] = cachedActions

            snapshots.add(
                NotificationSnapshot(
                    key = sbn.key,
                    packageName = sbn.packageName,
                    title = title,
                    text = text,
                    postTimeMs = sbn.postTime,
                    isOngoing = sbn.isOngoing,
                    actions = actionSnapshots
                )
            )
        }

        actionCache.keys.retainAll(validKeys)
        _activeNotificationsFlow.value = snapshots.sortedByDescending { it.postTimeMs }
    }

    /**
     * Triggers an inline `RemoteInput` reply on the notification identified by [key].
     */
    fun replyToNotification(key: String, replyText: String): Boolean {
        val actions = actionCache[key] ?: return false
        val replyEntry = actions.firstOrNull { it.remoteInput != null && it.action.actionIntent != null }
            ?: return false
        val remoteInput = replyEntry.remoteInput ?: return false
        val pendingIntent: PendingIntent = replyEntry.action.actionIntent ?: return false

        return try {
            val fillIn = Intent()
            val results = Bundle().apply {
                putCharSequence(remoteInput.resultKey, replyText)
            }
            RemoteInput.addResultsToIntent(arrayOf(remoteInput), fillIn, results)
            pendingIntent.send(this, 0, fillIn)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun triggerNotificationAction(key: String, actionIndex: Int): Boolean {
        val actions = actionCache[key] ?: return false
        val entry = actions.getOrNull(actionIndex) ?: return false
        val pi = entry.action.actionIntent ?: return false
        return try {
            pi.send()
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun dismissNotification(key: String): Boolean {
        return try {
            cancelNotification(key)
            true
        } catch (_: Throwable) {
            false
        }
    }

    companion object {
        @Volatile
        var instance: NexusNotificationListenerService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _activeNotificationsFlow = MutableStateFlow<List<NotificationSnapshot>>(emptyList())
        val activeNotificationsFlow: StateFlow<List<NotificationSnapshot>> =
            _activeNotificationsFlow.asStateFlow()
    }
}
