package studio.otherstuff.ambulando.app

import android.content.ClipboardManager
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import studio.otherstuff.ambulando.app.ui.chat.OutboxActions
import studio.otherstuff.ambulando.app.ui.chat.statusLabel
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.store.OutboxItem
import studio.otherstuff.ambulando.core.store.OutboxState

@RunWith(RobolectricTestRunner::class)
class OutboxActionsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun savedRowsExposeActionsAndOnlyConfirmationCancelsTheSelectedRow() {
        val queued = row("first", OutboxState.QUEUED)
        val unsigned = row("second", OutboxState.AWAITING_SIGNATURE)
        val cancelled = mutableListOf<String>()
        val edited = mutableListOf<String>()
        compose.setContent {
            AmbulandoTheme {
                Column {
                    for (item in listOf(queued, unsigned)) {
                        Text(item.statusLabel(canSend = false))
                        OutboxActions(item, canSend = false, onRetry = { error("Workspace gate is closed") },
                            onEdit = { edited += it.id }, onCancel = { cancelled += it.id })
                    }
                }
            }
        }
        assertEquals(2, compose.onAllNodesWithText("Waiting for workspace connection and verification").fetchSemanticsNodes().size)
        compose.onNodeWithTag("chat.outbox.first.actions").performClick()
        compose.onNodeWithTag("chat.outbox.first.copy").performClick()
        compose.runOnIdle {
            val clipboard = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)
            assertEquals("Message first", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertEquals(emptyList<String>(), cancelled)
            assertEquals(emptyList<String>(), edited)
        }
        compose.onNodeWithTag("chat.outbox.first.actions").performClick()
        compose.onNodeWithTag("chat.outbox.retry.first").assertDoesNotExist()
        compose.onNodeWithTag("chat.outbox.first.edit").assertDoesNotExist()
        compose.onNodeWithText("Remove from local queue").performClick()
        compose.onNodeWithText("may already have been delivered", substring = true).assertExists()
        compose.onNodeWithText("Keep message").performClick()
        compose.runOnIdle { assertEquals(emptyList<String>(), cancelled) }
        compose.onNodeWithTag("chat.outbox.first.actions").performClick()
        compose.onNodeWithTag("chat.outbox.first.cancel").performClick()
        compose.onNodeWithTag("chat.outbox.first.confirmCancel").performClick()
        compose.runOnIdle { assertEquals(listOf("first"), cancelled) }

        compose.onNodeWithTag("chat.outbox.second.actions").performClick()
        compose.onNodeWithTag("chat.outbox.second.edit").performClick()
        compose.onNodeWithTag("chat.outbox.second.actions").performClick()
        compose.onNodeWithTag("chat.outbox.second.cancel").performClick()
        compose.runOnIdle { assertEquals(listOf("first"), cancelled) }
        compose.onNodeWithText("Keep message").performClick()
        compose.onNodeWithTag("chat.outbox.second.actions").performClick()
        compose.onNodeWithTag("chat.outbox.second.cancel").performClick()
        compose.runOnIdle { assertEquals(listOf("first"), cancelled) }
        compose.onNodeWithTag("chat.outbox.second.confirmCancel").performClick()
        compose.runOnIdle {
            assertEquals(listOf("first", "second"), cancelled)
            assertEquals(listOf("second"), edited)
        }
    }

    @Test fun retryDispatchesOriginalRowOnceAndSendingDisablesMutations() {
        var item by mutableStateOf(row("first", OutboxState.QUEUED))
        val retried = mutableListOf<OutboxItem>()
        val release = CompletableDeferred<Unit>()
        val original = item
        compose.setContent {
            AmbulandoTheme {
                OutboxActions(item, canSend = true, onRetry = { retried += it; release.await() },
                    onEdit = { error("Unexpected edit") }, onCancel = { error("Unexpected cancellation") })
            }
        }
        compose.onNodeWithTag("chat.outbox.first.actions").performClick()
        compose.onNodeWithTag("chat.outbox.retry.first").performClick()
        compose.onNodeWithTag("chat.outbox.first.actions").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(1, retried.size)
            assertSame(original, retried.single())
            item = row("first", OutboxState.SENDING)
            release.complete(Unit)
        }
        compose.onNodeWithTag("chat.outbox.first.actions").performClick()
        compose.onNodeWithTag("chat.outbox.first.copy").assertExists()
        compose.onNodeWithTag("chat.outbox.retry.first").assertDoesNotExist()
        compose.onNodeWithTag("chat.outbox.first.cancel").assertDoesNotExist()
        compose.onNodeWithTag("chat.outbox.first.edit").assertDoesNotExist()
    }

    @Test fun confirmationClosesWhenTheSelectedSendStarts() {
        var item by mutableStateOf(row("original", OutboxState.AWAITING_SIGNATURE))
        compose.setContent {
            AmbulandoTheme {
                OutboxActions(item, canSend = true, onRetry = {}, onEdit = null,
                    onCancel = { error("A send in progress must survive") })
            }
        }
        compose.onNodeWithTag("chat.outbox.original.actions").performClick()
        compose.onNodeWithTag("chat.outbox.original.cancel").performClick()
        compose.onNodeWithTag("chat.outbox.original.confirmCancel").assertExists()
        compose.runOnIdle { item = row("original", OutboxState.SENDING) }
        compose.onNodeWithTag("chat.outbox.original.confirmCancel").assertDoesNotExist()
    }

    private fun row(id: String, state: OutboxState) = OutboxItem(
        id, "connection", "https://example.invalid", "signer", "workspace", "app", "channel", "thread",
        false, "Message $id", emptyList(), if (state == OutboxState.AWAITING_SIGNATURE) null else byteArrayOf(1),
        state, 0, null, null, null, "2026-01-01T00:00:00Z",
    )
}
