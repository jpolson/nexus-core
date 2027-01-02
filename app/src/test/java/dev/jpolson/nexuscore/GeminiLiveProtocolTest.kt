package dev.jpolson.nexuscore

import dev.jpolson.nexuscore.voice.GeminiLiveProtocol
import dev.jpolson.nexuscore.voice.LiveModelMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiLiveProtocolTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun createBodyIncludesPcmAudioConfigAndLiveVadOnlyForLive1() {
        val duplex = json.parseToJsonElement(
            GeminiLiveProtocol.createInteractionBody(
                mode = LiveModelMode.DUPLEX_1,
                systemInstruction = "sys",
                voiceName = "Fola",
                languageCode = "en-US",
                thinkingLevel = "low",
                tools = emptyList(),
                enableGoogleSearch = false,
                silentSeedContext = null
            )
        ).jsonObject
        val duplexAudio = duplex["generation_config"]!!.jsonObject["audio_config"]!!.jsonObject
        assertEquals("audio/pcm;rate=16000", duplexAudio["input_stream"]!!.jsonPrimitive.content)
        assertFalse(duplexAudio.containsKey("vad_mode"))

        val live = json.parseToJsonElement(
            GeminiLiveProtocol.createInteractionBody(
                mode = LiveModelMode.LIVE_1,
                systemInstruction = "sys",
                voiceName = "Fola",
                languageCode = "en-US",
                thinkingLevel = "low",
                tools = emptyList(),
                enableGoogleSearch = false,
                silentSeedContext = null
            )
        ).jsonObject
        val liveAudio = live["generation_config"]!!.jsonObject["audio_config"]!!.jsonObject
        assertEquals("auto", liveAudio["vad_mode"]!!.jsonPrimitive.content)
    }

    @Test
    fun connectPayloadCarriesInteractionIdOnBothKeys() {
        val payload = json.parseToJsonElement(GeminiLiveProtocol.connectPayload("ix_123")).jsonObject
        assertEquals("interaction.connect", payload["event_type"]!!.jsonPrimitive.content)
        assertEquals("ix_123", payload["id"]!!.jsonPrimitive.content)
        assertEquals("ix_123", payload["interaction_id"]!!.jsonPrimitive.content)
        assertTrue(GeminiLiveProtocol.INTERACTIONS_WS_URL.endsWith("/interactions/live"))
    }
}
