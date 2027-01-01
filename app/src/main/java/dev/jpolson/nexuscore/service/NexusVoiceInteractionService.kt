package dev.jpolson.nexuscore.service

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Default Digital Assistant entry service (`ROLE_ASSISTANT`, §B4).
 *
 * Notice: Third-party apps cannot access `AlwaysOnHotwordDetector` / `HotwordDetectionService`
 * (`CAPTURE_AUDIO_HOTWORD`). Wake-phrase detection ("hey nexus") runs inside [VoiceSessionService]
 * while the user-initiated microphone foreground service is active.
 */
class NexusVoiceInteractionService : VoiceInteractionService() {

    override fun onReady() {
        super.onReady()
        instance = this
        _isAssistantReady.value = true
    }

    override fun onShutdown() {
        _isAssistantReady.value = false
        if (instance === this) {
            instance = null
        }
        super.onShutdown()
    }

    override fun onGetSupportedVoiceActions(voiceActions: MutableSet<String>): MutableSet<String> {
        // Advertise local assistant voice actions cleanly
        return voiceActions
    }

    fun triggerAssistantSession(args: Bundle = Bundle()) {
        showSession(args, 0)
    }

    companion object {
        @Volatile
        var instance: NexusVoiceInteractionService? = null
            private set

        private val _isAssistantReady = MutableStateFlow(false)
        val isAssistantReady: StateFlow<Boolean> = _isAssistantReady.asStateFlow()

        fun isConfiguredAsDefaultAssistant(context: Context): Boolean {
            return runCatching {
                isActiveService(
                    context,
                    ComponentName(context, NexusVoiceInteractionService::class.java)
                )
            }.getOrDefault(false)
        }
    }
}
