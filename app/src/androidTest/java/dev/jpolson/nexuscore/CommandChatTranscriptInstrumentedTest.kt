package dev.jpolson.nexuscore

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.jpolson.nexuscore.core.contract.ContextBlock
import dev.jpolson.nexuscore.core.contract.ContextBlockRole
import dev.jpolson.nexuscore.ui.decks.COMMAND_CHAT_PARTIAL_STT_TAG
import dev.jpolson.nexuscore.ui.decks.COMMAND_CHAT_THOUGHT_TAG
import dev.jpolson.nexuscore.ui.decks.COMMAND_CHAT_TRANSCRIPT_TAG
import dev.jpolson.nexuscore.ui.decks.CommandChatTranscript
import dev.jpolson.nexuscore.ui.state.CockpitUiState
import dev.jpolson.nexuscore.ui.theme.NexusTheme
import dev.jpolson.nexuscore.ui.theme.Nx
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CommandChatTranscriptInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun thoughtTracesStartCollapsed() {
        composeRule.setContent {
            NexusTheme {
                CommandChatTranscript(
                    state = CockpitUiState(
                        contextBlocks = listOf(
                            ContextBlock(
                                blockId = "thought_1",
                                sessionId = "default",
                                role = ContextBlockRole.THOUGHT,
                                text = "secret chain of thought"
                            )
                        )
                    ),
                    listState = rememberLazyListState(),
                    activeSignal = Nx.Local,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        composeRule.onNodeWithTag(COMMAND_CHAT_TRANSCRIPT_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag("$COMMAND_CHAT_THOUGHT_TAG:thought_1").assertIsDisplayed()
        composeRule.onNodeWithText("secret chain of thought").assertDoesNotExist()
        composeRule.onNodeWithText("THINKING", substring = true).assertIsDisplayed()
    }

    @Test
    fun streamingTranscriptPinsLatestRowAndShowsPartialStt() {
        val blocks = (1..12).map { idx ->
            ContextBlock(
                blockId = "user_$idx",
                sessionId = "default",
                role = ContextBlockRole.USER,
                text = "prompt $idx"
            )
        }
        composeRule.setContent {
            NexusTheme {
                CommandChatTranscript(
                    state = CockpitUiState(
                        contextBlocks = blocks,
                        streamingModelText = "latest streamed answer",
                        partialTranscript = "open the camera"
                    ),
                    listState = rememberLazyListState(),
                    activeSignal = Nx.Local,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag(COMMAND_CHAT_PARTIAL_STT_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("open the camera").assertIsDisplayed()
        composeRule.onNodeWithText("latest streamed answer").assertIsDisplayed()
        composeRule.onNodeWithText("prompt 1").assertDoesNotExist()
    }
}
