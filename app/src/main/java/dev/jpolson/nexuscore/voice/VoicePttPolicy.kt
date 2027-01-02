package dev.jpolson.nexuscore.voice

/**
 * Push-to-talk release rules. Local offline PTT must finish recognition so
 * SpeechRecognizer can deliver onResults; cancel/destroy drops the transcript.
 */
object VoicePttPolicy {
    enum class ReleaseAction {
        FINISH_LOCAL_RECOGNITION,
        STOP_LIVE_SESSION,
        KEEP_LATCHED
    }

    fun onRelease(localOffline: Boolean, handsFreeLatched: Boolean): ReleaseAction {
        if (handsFreeLatched) return ReleaseAction.KEEP_LATCHED
        return if (localOffline) {
            ReleaseAction.FINISH_LOCAL_RECOGNITION
        } else {
            ReleaseAction.STOP_LIVE_SESSION
        }
    }
}
