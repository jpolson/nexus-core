package dev.jpolson.nexuscore.ui.decks

/**
 * Command-deck chat presentation rules locked by unit tests:
 * thinking traces stay collapsed until the operator expands them, and the
 * transcript always pins to the newest visible row while content streams.
 */
object CommandChatUiPolicy {
    const val LIVE_THOUGHT_KEY = "live_thought_stream"
    const val STREAMING_MODEL_KEY = "streaming_model_text"
    const val PARTIAL_TRANSCRIPT_KEY = "partial_stt_transcript"

    fun thoughtExpanded(stored: Boolean?): Boolean = stored == true

    fun latestItemIndex(
        visibleBlockCount: Int,
        hasLiveThought: Boolean,
        hasStreamingModelText: Boolean,
        showingEmptyStandby: Boolean,
        hasPartialTranscript: Boolean = false
    ): Int {
        if (showingEmptyStandby) return 0
        var count = visibleBlockCount
        if (hasPartialTranscript) count += 1
        if (hasLiveThought) count += 1
        if (hasStreamingModelText) count += 1
        return (count - 1).coerceAtLeast(0)
    }
}
