package studio.otherstuff.ambulando.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import studio.otherstuff.ambulando.app.ui.deck.DeckInboxRow
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.deck.DeckActivity

@RunWith(AndroidJUnit4::class)
class ConversationLifecycleDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val legacy = DeckActivity.Item(DeckActivity.Kind.CHAT, "message", "channel", "scope", "A first message", "A first message", "1 message",
        "2026-12-01T05:30:00Z", false, false, false, null, isThread = false, searchText = "message")

    @Test fun firstMessageHasExplicitThreadActionAndConfirmedDelete() {
        var opened = 0; var deleted = 0; var channelOpened = 0
        compose.setContent { AmbulandoTheme {
            DeckInboxRow(legacy, mapOf("channel" to "general"), false, false, null, null, null,
                convertConversation = { opened++ }, deleteConversation = { deleted++ }, onOpen = { channelOpened++ })
        } }
        compose.onNodeWithTag("deck.inbox.openThread").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(1, opened); assertEquals(0, channelOpened)
        compose.onNodeWithTag("deck.inbox.deleteMessage").performClick()
        assertEquals(0, deleted)
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(0, deleted)
        compose.onNodeWithTag("deck.inbox.deleteMessage").performClick()
        compose.onNodeWithText("Delete", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals(1, deleted)
    }

    @Test fun failedConversionKeepsRetryAndDeleteAvailable() {
        var attempts = 0
        compose.setContent { AmbulandoTheme {
            DeckInboxRow(legacy, emptyMap(), false, false, null, null, null,
                convertConversation = { attempts++; error("Connection needs an update") }, deleteConversation = {}, onOpen = {})
        } }
        compose.onNodeWithTag("deck.inbox.item").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("deck.inbox.conversationError").assertTextEquals("Connection needs an update")
        compose.onNodeWithTag("deck.inbox.openThread").assertIsEnabled().performClick()
        compose.waitForIdle()
        assertEquals(2, attempts)
        compose.onNodeWithTag("deck.inbox.deleteMessage").assertIsEnabled()
    }
}
