package dev.jpolson.nexuscore

import dev.jpolson.nexuscore.voice.VoicePttPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class VoicePttPolicyTest {

    @Test
    fun localOfflineReleaseFinishesRecognition() {
        assertEquals(
            VoicePttPolicy.ReleaseAction.FINISH_LOCAL_RECOGNITION,
            VoicePttPolicy.onRelease(localOffline = true, handsFreeLatched = false)
        )
    }

    @Test
    fun liveDuplexReleaseStopsSession() {
        assertEquals(
            VoicePttPolicy.ReleaseAction.STOP_LIVE_SESSION,
            VoicePttPolicy.onRelease(localOffline = false, handsFreeLatched = false)
        )
    }

    @Test
    fun handsFreeLatchKeepsMicOpen() {
        assertEquals(
            VoicePttPolicy.ReleaseAction.KEEP_LATCHED,
            VoicePttPolicy.onRelease(localOffline = true, handsFreeLatched = true)
        )
        assertEquals(
            VoicePttPolicy.ReleaseAction.KEEP_LATCHED,
            VoicePttPolicy.onRelease(localOffline = false, handsFreeLatched = true)
        )
    }
}
