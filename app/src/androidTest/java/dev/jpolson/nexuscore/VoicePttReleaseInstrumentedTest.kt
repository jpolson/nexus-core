package dev.jpolson.nexuscore

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.jpolson.nexuscore.voice.VoicePttPolicy
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device-side lock that local PTT release finishes recognition rather than
 * cancelling it. The command ViewModel maps this action onto
 * LocalVoiceEngine.finishListening().
 */
@RunWith(AndroidJUnit4::class)
class VoicePttReleaseInstrumentedTest {

    @Test
    fun localPttReleaseFinishesListeningInsteadOfStopping() {
        assertEquals(
            VoicePttPolicy.ReleaseAction.FINISH_LOCAL_RECOGNITION,
            VoicePttPolicy.onRelease(localOffline = true, handsFreeLatched = false)
        )
    }
}
