package dev.jpolson.nexuscore

import dev.jpolson.nexuscore.ui.decks.CommandChatUiPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandChatUiPolicyTest {

    @Test
    fun thoughtTracesStayCollapsedUntilOperatorExpands() {
        assertFalse(CommandChatUiPolicy.thoughtExpanded(null))
        assertFalse(CommandChatUiPolicy.thoughtExpanded(false))
        assertTrue(CommandChatUiPolicy.thoughtExpanded(true))
    }

    @Test
    fun latestItemIndexPinsToNewestStreamingRow() {
        assertEquals(
            0,
            CommandChatUiPolicy.latestItemIndex(
                visibleBlockCount = 0,
                hasLiveThought = false,
                hasStreamingModelText = false,
                showingEmptyStandby = true
            )
        )
        assertEquals(
            2,
            CommandChatUiPolicy.latestItemIndex(
                visibleBlockCount = 3,
                hasLiveThought = false,
                hasStreamingModelText = false,
                showingEmptyStandby = false
            )
        )
        assertEquals(
            4,
            CommandChatUiPolicy.latestItemIndex(
                visibleBlockCount = 3,
                hasLiveThought = true,
                hasStreamingModelText = true,
                showingEmptyStandby = false
            )
        )
        assertEquals(
            0,
            CommandChatUiPolicy.latestItemIndex(
                visibleBlockCount = 0,
                hasLiveThought = true,
                hasStreamingModelText = false,
                showingEmptyStandby = false
            )
        )
        assertEquals(
            3,
            CommandChatUiPolicy.latestItemIndex(
                visibleBlockCount = 3,
                hasLiveThought = false,
                hasStreamingModelText = false,
                showingEmptyStandby = false,
                hasPartialTranscript = true
            )
        )
    }
}
