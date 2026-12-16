package studio.otherstuff.ambulando.app.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import studio.otherstuff.ambulando.app.ui.chat.OutboxActions
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.store.OutboxItem
import studio.otherstuff.ambulando.core.store.OutboxState

class OutboxActionsTest {
    @get:Rule val compose = createComposeRule()

    private val removed = mutableListOf<String>()

    private fun show(request: ByteArray?, state: OutboxState) {
        val item = OutboxItem("id", "connection", "https://sample.invalid", "signer", "workspace", "app",
            "channel", null, true, "pending", emptyList(), request, state, 0, null, null, null, "now")
        compose.setContent {
            AmbulandoTheme {
                OutboxActions(item, canSend = false, onRetry = {}, onEdit = {}, onCancel = { removed.add(it.id) })
            }
        }
        compose.onNodeWithText("Message actions").performClick()
        compose.onNodeWithText("Copy text").assertExists()
    }

    @Test fun signedWhileOfflineRequiresExplicitLocalRemoval() {
        show(byteArrayOf(1), OutboxState.QUEUED)
        compose.onNodeWithText("Return to draft").assertDoesNotExist()
        compose.onNodeWithText("Remove from local queue").performClick()
        compose.onNodeWithText("may already have been delivered", substring = true).assertExists()
        compose.onNodeWithText("Keep message").performClick()
        compose.runOnIdle { assertEquals(0, removed.size) }
        compose.onNodeWithText("Message actions").performClick()
        compose.onNodeWithText("Remove from local queue").performClick()
        compose.onNodeWithTag("chat.outbox.id.confirmCancel").performClick()
        compose.runOnIdle { assertEquals(listOf("id"), removed) }
    }

    @Test fun inFlightHasNoRemoval() {
        show(byteArrayOf(1), OutboxState.SENDING)
        compose.onNodeWithTag("chat.outbox.id.cancel").assertDoesNotExist()
    }

    @Test fun unsignedKeepsDraftAndCancel() {
        show(null, OutboxState.AWAITING_SIGNATURE)
        compose.onNodeWithText("Return to draft").assertExists()
        compose.onNodeWithText("Cancel send").assertExists()
        compose.onNodeWithText("Remove from local queue").assertDoesNotExist()
    }
}
