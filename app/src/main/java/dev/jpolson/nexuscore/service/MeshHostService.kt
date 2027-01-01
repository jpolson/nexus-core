package dev.jpolson.nexuscore.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Always-available foreground service (`FOREGROUND_SERVICE_TYPE_SPECIAL_USE`, §B2) keeping
 * the Reverse MCP server (`:8765`), Arch proot bridge client (`:8766`), remote MCP sessions,
 * and Cyber-HUD overlay alive.
 *
 * Uses `specialUse` (never `dataSync` which hits Android 15's 6h/24h cap) and is permitted
 * to start from `BOOT_COMPLETED`. Never starts microphone/camera FGS from background.
 */
class MeshHostService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        promoteForeground()
        _isRunning.value = true
        serviceScope.launch {
            runCatching { ServicePortRegistry.currentMeshHostPort()?.onMeshHostStarted() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_ENSURE_RUNNING -> {
                promoteForeground()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        _isRunning.value = false
        serviceScope.launch {
            runCatching { ServicePortRegistry.currentMeshHostPort()?.onMeshHostStopped() }
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun promoteForeground() {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pi = launchIntent?.let {
            PendingIntent.getActivity(
                this,
                0,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("NEXUS // MESH HOST ACTIVE")
            .setContentText("Reverse MCP (:8765) & OS Agent Mesh online")
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .apply { if (pi != null) setContentIntent(pi) }
            .build()

        startForeground(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "NEXUS // Mesh Host Service",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps local MCP mesh server and Arch bridge active"
        }
        nm.createNotificationChannel(channel)
    }

    companion object {
        const val ACTION_ENSURE_RUNNING = "dev.jpolson.nexuscore.action.MESH_START"
        const val ACTION_STOP = "dev.jpolson.nexuscore.action.MESH_STOP"
        private const val CHANNEL_ID = "nexus_mesh_host_channel"
        private const val NOTIFICATION_ID = 7701

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, MeshHostService::class.java).apply {
                action = ACTION_ENSURE_RUNNING
            }
            runCatching { context.startForegroundService(intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, MeshHostService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
