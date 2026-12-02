package studio.otherstuff.ambulando.app

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.otherstuff.ambulando.app.ui.deck.*
import studio.otherstuff.ambulando.app.ui.nav.AppServices
import studio.otherstuff.ambulando.app.ui.nav.LocalAppServices
import studio.otherstuff.ambulando.app.ui.nav.ScreenScope
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.context.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.surfaces.PinRecord
import studio.otherstuff.ambulando.core.transport.ChannelRecord
import studio.otherstuff.ambulando.core.transport.TaskRecord
import studio.otherstuff.ambulando.core.transport.ViewStateRecord
import java.nio.file.Files
import java.time.Instant

/**
 * Done, the Dismissed view, Undo, Mark unread and resurfacing on the Deck Inbox, against the real store (no network): the
 * controls act on the viewer's own inbox state only and exist only where Tower keeps that state.
 */
@RunWith(RobolectricTestRunner::class)
class DeckInboxDismissalTest {
    @get:Rule val compose = createComposeRule()
    private val w = "11111111-1111-4111-8111-111111111111"
    private val s = "22222222-2222-4222-8222-222222222222"
    private val c = "33333333-3333-4333-8333-333333333333"
    private val recent = "44444444-4444-4444-8444-444444444444"
    private val old = "55555555-5555-4555-8555-555555555555"
    private val store = LocalStore(Files.createTempDirectory("deck-dismiss").toFile(), 10)
    @After fun close() = store.close()

    private val changes = mutableListOf<InboxChange>()
    private val intents = object : DeckIntents {
        override fun setPinned(pinned: Boolean, type: PinRecord.ResourceType, id: String) {}
        override fun retryPinWrite(writeId: String) {}
        override fun discardPinWrite(writeId: String) {}
        override fun refreshInbox(context: WorkContext) {}
        override fun markRead(resources: List<ViewStateRecord>) {}
        override fun markDone(taskId: String) {}
        override fun changeInbox(state: ViewStateRecord, change: InboxChange) {
            changes.add(change)
            runBlocking { store.writer.applyInboxLocally(w, state.resourceType, state.resourceId, change) }
        }
        override fun openInChat(channelId: String, threadId: String?) {}
        override fun refreshCanvases(force: Boolean) {}
        override suspend fun createCanvas(title: String): Result<String> = Result.failure(IllegalStateException())
        override fun refreshLaunchers(force: Boolean) {}
        override fun launchApp(url: String) {}
        override fun showToolbox() {}
    }

    private val context = WorkContext(s)
    private val navigation = WorkNavigation(listOf(SidebarGroup(NavScope(s, "Scope"), listOf(NavChannel(c, s, "general")), false)), emptyMap(), context)

    private fun task(id: String, title: String, updated: Instant) =
        TaskRecord(w, id, s, c, null, title, null, "ready", "sand", null, null, 1, 0, updated.toString(), updated.toString())

    private fun viewState(id: String, activity: Long = 3, inbox: Boolean = true) = ViewStateRecord(
        w, ViewStateRecord.ResourceType.TASK, id, s, c, activity, 3, null, 1, Instant.now().toString(), if (inbox) 0L else null,
    )

    private fun show(inbox: Boolean = true, history: Boolean = false) {
        runBlocking {
            store.writer.upsertChannels(w, s, listOf(ChannelRecord(w, c, s, "general", updatedAt = Instant.now().toString())), complete = true)
            store.writer.upsertTasks(w, listOf(task(recent, "Fresh task", Instant.now().minusSeconds(3_600)), task(old, "Stale task", Instant.now().minusSeconds(6L * 24 * 3600))))
            store.writer.upsertViewStates(w, listOf(viewState(recent, inbox = inbox), viewState(old, inbox = inbox)))
        }
        val screen = ScreenScope("conn", w, "npub1app", "npub1me", s, null)
        val services = AppServices(null, {}, {}, {}, { _, _ -> }, unlocked = true, sample = false)
        compose.setContent {
            AmbulandoTheme { CompositionLocalProvider(LocalAppServices provides services) {
                DeckInboxCard(store, screen, navigation, PinsSnapshot(), intents, SurfaceStatusLookup.NONE, visible = true, history = history)
            } }
        }
        compose.waitForIdle()
    }

    private fun waitFor(text: String, present: Boolean = true) = compose.waitUntil(5_000) {
        compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() == present
    }

    private fun waitForTag(tag: String, present: Boolean = true) = compose.waitUntil(5_000) {
        compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() == present
    }

    @Test fun onlyTheLatestFiveDaysAreOnTheInboxAndActivityKeepsTheHistory() {
        show()
        waitFor("Fresh task")
        compose.onNodeWithText("Stale task").assertDoesNotExistCompat()
    }

    @Test fun activityShowsFullHistoryWithNoDoneControls() {
        show(history = true)
        waitFor("Fresh task"); waitFor("Stale task")
        compose.onAllNodesWithTag("deck.inbox.more").assertCountEquals(0)
    }

    @Test fun doneHidesTheCardAndTheDismissedViewMarkUnreadBringsItBack() {
        show()
        waitFor("Fresh task")
        compose.onNodeWithTag("deck.inbox.more").performClick()
        compose.onNodeWithTag("deck.inbox.done.update").performClick()
        waitFor("Fresh task", present = false)
        assertEquals(listOf<InboxChange>(InboxChange.Dismiss(3)), changes)
        waitForTag("deck.inbox.undoBar"); waitForTag("deck.inbox.dismissedToggle")
        compose.onNodeWithText("Dismissed (1)").performClick()
        waitFor("Fresh task")
        compose.onNodeWithTag("deck.inbox.more").performClick()
        compose.onNodeWithTag("deck.inbox.markUnread").performClick()
        assertEquals(InboxChange.MarkUnread, changes.last())
        waitForTag("deck.inbox.dismissedToggle", present = false)
        waitForTag("deck.inbox.undoBar", present = false) // the Undo offer does not outlive the dismissal it undoes
        waitFor("Fresh task")
        assertTrue("the record itself was never touched", runBlocking { store.reader.viewState(w, ViewStateRecord.ResourceType.TASK, recent)!!.viewedActivityVersion == 3L })
    }

    @Test fun undoRestoresWithoutChangingReadState() {
        show()
        waitFor("Fresh task")
        compose.onNodeWithTag("deck.inbox.more").performClick()
        compose.onNodeWithTag("deck.inbox.done.update").performClick()
        waitForTag("deck.inbox.undo")
        compose.onNodeWithTag("deck.inbox.undo").performClick()
        assertEquals(InboxChange.Restore, changes.last())
        waitForTag("deck.inbox.dismissedToggle", present = false)
        waitFor("Fresh task")
    }

    @Test fun newActivityAfterADismissalBringsTheCardBack() {
        show()
        waitFor("Fresh task")
        compose.onNodeWithTag("deck.inbox.more").performClick()
        compose.onNodeWithTag("deck.inbox.done.update").performClick()
        waitFor("Fresh task", present = false)
        runBlocking {
            store.writer.upsertTasks(w, listOf(task(recent, "Fresh task", Instant.now())))
            store.writer.upsertViewStates(w, listOf(viewState(recent, activity = 4).copy(inboxVersion = 2, inboxDismissedActivityVersion = 3, inboxDismissed = true)), authoritative = true)
        }
        waitFor("Fresh task")
        waitForTag("deck.inbox.dismissedToggle", present = false)
    }

    @Test fun aTowerWithoutInboxStateOffersNoDoneOrMarkUnread() {
        show(inbox = false)
        waitFor("Fresh task")
        compose.onAllNodesWithTag("deck.inbox.more").assertCountEquals(0)
        assertFalse(changes.isNotEmpty())
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteraction.assertDoesNotExistCompat() = assertDoesNotExist()
}
