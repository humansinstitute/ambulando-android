package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.otherstuff.ambulando.app.ui.deck.*
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.deck.DeckActivity
import studio.otherstuff.ambulando.core.store.InboxChange
import studio.otherstuff.ambulando.core.store.WriteKind
import studio.otherstuff.ambulando.core.transport.ViewStateRecord

@RunWith(RobolectricTestRunner::class)
class DeckSelectionTest {
    @get:Rule val compose = createComposeRule()
    private val rows = DeckActivity.Kind.entries.map { kind ->
        DeckActivity.Item(kind, "id", "channel", "scope", kind.name, "Ready", "Updated",
            "2026-12-03T01:00:00Z", false, false, false, "ready", searchText = "update")
    }

    @Test fun selectBelowDatesSuppressesNavigationAndCancelRestoresIt() {
        val selection = DeckSelection()
        var opens = 0
        compose.setContent {
            AmbulandoTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DeckFilterDropdownButton(DeckActivity.Kind.entries.toSet(), true, emptyMap(), {}, {}, false,
                        onSelect = { selection.selecting = true })
                    if (selection.selecting) DeckSelectionBar(selection, selection.ids.size) {}
                    rows.forEach { row ->
                        UnifiedActivityRow(row, emptyMap(), false, false, PinsSnapshot(), false,
                            { fail("expanded") }, null, null, null, { fail("dismissed") }, null,
                            checked = if (selection.selecting) row.id in selection.ids else null,
                            onCheck = { selection.toggle(row.id) }, onOpen = { opens++ })
                    }
                }
            }
        }
        compose.onNodeWithTag("deck.filter.button").performClick()
        val all = compose.onNodeWithTag("deck.filter.window.all").fetchSemanticsNode().boundsInRoot
        val select = compose.onNodeWithText("Select [ ]")
        assertTrue(select.fetchSemanticsNode().boundsInRoot.top >= all.bottom)
        select.performClick()
        rows.forEach { compose.onNodeWithText(it.title).performScrollTo().performClick().assertIsOn() }
        compose.onNodeWithText("4 selected").assertExists()
        DeckAction.entries.forEach { compose.onNodeWithText(it.label).assertIsEnabled() }
        compose.onNodeWithText(rows.first().title).performScrollTo().performClick().assertIsOff()
        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        compose.onNodeWithText(rows.first().title).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, opens); assertTrue(selection.ids.isEmpty()) }
    }

    @Test fun filterAndRefreshPruneHiddenRowsAndOnlyFailuresRetry() = runBlocking {
        val selection = DeckSelection()
        selection.selecting = true
        rows.forEach { selection.toggle(it.id) }
        selection.retain(rows.dropLast(1).map { it.id }.toSet())
        val task = rows.single { it.kind == DeckActivity.Kind.TASK }
        selection.apply(rows + rows) { batch ->
            assertEquals(rows.dropLast(1), batch)
            selection.apply(rows) { error("duplicate submission") }
            setOf(task.id)
        }
        assertEquals(setOf(task.id), selection.ids)
        assertTrue(selection.message!!.contains("1 of 3"))
        selection.apply(rows) { assertEquals(listOf(task), it); emptySet() }
        assertFalse(selection.selecting)
    }

    @Test fun taskDoneNeverDismissesAndFeedActionsRequireConfirmedVersions() {
        val v = ViewStateRecord("w", ViewStateRecord.ResourceType.FILE, "id", null, "channel", 4, 1,
            updatedAt = "", inboxVersion = 7)
        for (row in rows) {
            val done = DeckAction.DONE.write(row, v)!!
            if (row.kind == DeckActivity.Kind.TASK) {
                assertEquals(WriteKind.TASK_STATE, done.kind)
                assertEquals(JsonPrimitive("done"), done.payload["state"])
                assertEquals(done, DeckAction.DONE.write(row, null))
                assertTrue(DeckAction.DONE.satisfied(row.copy(taskState = "done")))
            } else {
                assertEquals(WriteKind.INBOX_STATE, done.kind)
                assertEquals(JsonPrimitive(4), done.payload["dismissed_activity_version"])
                assertNull(DeckAction.DONE.write(row, v.copy(inboxVersion = -1)))
            }
            assertEquals(WriteKind.VIEW_MARK, DeckAction.READ.write(row, v)!!.kind)
            assertEquals(JsonPrimitive(true), DeckAction.UNREAD.write(row, v)!!.payload["unread"])
        }
        assertFalse(DeckAction.DONE.confirmed(v, v))
        assertTrue(DeckAction.DONE.confirmed(v, v.copy(inboxDismissedActivityVersion = 4)))
        assertTrue(DeckAction.READ.confirmed(v, v.copy(viewedActivityVersion = 4)))
        assertTrue(DeckAction.UNREAD.confirmed(v, v.copy(inboxUnreadActivityVersion = 4)))
    }

    @Test fun channelChatDoneUsesDisplayedVersionAndRequiresBothConfirmations() {
        val chat = rows.single { it.kind == DeckActivity.Kind.CHAT }
        val shown = ViewStateRecord("w", ViewStateRecord.ResourceType.THREAD, "id", "scope", "channel",
            4, 1, updatedAt = "", inboxVersion = 7, inboxUnreadActivityVersion = 4)
        val snapshot = DeckInboxSnapshot(listOf(chat), mapOf("thread:id" to shown))
        val changes = mutableListOf<InboxChange>()
        for (channel in listOf(false, true)) {
            InboxRowActions(snapshot, { _, change -> changes.add(change) }, channel) {}.done(chat)!!.invoke()
            assertEquals(InboxChange.Dismiss(4, channel), changes.last())
        }
        val payload = DeckAction.DONE.write(chat, shown)!!.payload
        assertEquals(JsonPrimitive(false), payload["unread"])
        assertEquals(JsonPrimitive(4), payload["viewed_activity_version"])
        assertEquals(JsonPrimitive(4), payload["dismissed_activity_version"])
        val dismissed = shown.copy(inboxDismissedActivityVersion = 4)
        assertFalse(DeckAction.DONE.confirmed(shown, dismissed))
        assertFalse(DeckAction.DONE.confirmed(shown, dismissed.copy(viewedActivityVersion = 4)))
        val newer = dismissed.copy(activityVersion = 5, viewedActivityVersion = 4, inboxUnreadActivityVersion = 5)
        assertTrue(DeckAction.DONE.confirmed(shown, newer))
        assertTrue(newer.unread)
        assertFalse(DeckAction.DONE.confirmed(shown, newer.copy(inboxLocal = true)))
    }
}
