package dev.jpolson.nexuscore.service

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings Tile (`BIND_QUICK_SETTINGS_TILE`, §B3).
 *
 * Uses `startActivityAndCollapse(PendingIntent)` (targetSdk 34+ requires the `PendingIntent`
 * overload; the `Intent` overload throws `UnsupportedOperationException`).
 */
class NexusQuickSettingsTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTileAppearance()
    }

    override fun onClick() {
        super.onClick()
        val overlayVisible = ServicePortRegistry.overlayVisible.value
        val voiceRunning = VoiceSessionService.isRunning.value

        if (!overlayVisible) {
            runCatching {
                startService(
                    Intent(this, CyberHudOverlayService::class.java).apply {
                        action = CyberHudOverlayService.ACTION_SHOW_HUD
                    }
                )
            }
        }

        ServiceEventBus.emit(
            ServiceEvent.VoiceActivationRequested(
                source = "TILE",
                mode = if (voiceRunning) "STOP" else "LOCAL"
            )
        )

        val launchIntent = (packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(this, NanoHostActivity::class.java)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(EXTRA_LAUNCHED_FROM_QS_TILE, true)
        }
        val pi = PendingIntent.getActivity(
            this,
            REQUEST_CODE_TILE_LAUNCH,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        runCatching { startActivityAndCollapse(pi) }
        updateTileAppearance()
    }

    private fun updateTileAppearance() {
        val tile = qsTile ?: return
        val isActive = VoiceSessionService.isRunning.value ||
            ServicePortRegistry.overlayVisible.value ||
            MeshHostService.isRunning.value

        tile.state = if (isActive) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "NEXUS // CORE"
        tile.subtitle = when {
            VoiceSessionService.isRunning.value -> "VOICE ACTIVE"
            ServicePortRegistry.overlayVisible.value -> "HUD ARMED"
            else -> "STANDBY"
        }
        runCatching { tile.updateTile() }
    }

    companion object {
        const val EXTRA_LAUNCHED_FROM_QS_TILE = "extra_launched_from_qs_tile"
        private const val REQUEST_CODE_TILE_LAUNCH = 4401
    }
}
