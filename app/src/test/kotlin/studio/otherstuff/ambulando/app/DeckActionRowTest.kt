package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.otherstuff.ambulando.app.ui.deck.*
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.deck.DeckActivity
import studio.otherstuff.ambulando.core.surfaces.PinRecord

@RunWith(RobolectricTestRunner::class)
class DeckActionRowTest {
    @get:Rule val compose = createComposeRule()
    private val item = DeckActivity.Item(DeckActivity.Kind.TASK, "task", "channel", "scope",
        "A readable update title on a narrow card", "Ready", "Task updated", "2026-12-03T01:00:00Z",
        false, false, false, "ready", searchText = "update")

    @Test fun directActionsAreHorizontalWithFullTargetsAndIndependentClicksOnNarrowHomeCard() {
        var done = 0; var pinned = 0; var unread = 0; var opened = 0
        compose.setContent { AmbulandoTheme { CompositionLocalProvider(LocalDeckTagPrefix provides "home.latest", LocalDensity provides Density(1f, 2f)) {
            Box(Modifier.width(280.dp)) {
                DeckInboxRow(item, mapOf("channel" to "general"), false, true,
                    pin = { PinButton(PinRecord.ResourceType.TASK, "task", item.title, PinsSnapshot(), { pinned++ }) },
                    onMarkDone = {}, onMarkRead = {}, onDone = { done++ }, onMarkUnread = { unread++ }, onOpen = { opened++ })
            }
        } } }
        val tags = listOf("home.latest.done.update", "deck.pin", "home.latest.markUnread")
        val bounds = tags.map { tag ->
            compose.onNodeWithTag(tag).assertIsDisplayed().assertIsEnabled()
                .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).fetchSemanticsNode().boundsInRoot
        }
        assertEquals(bounds[0].top, bounds[1].top, 1f)
        assertEquals(bounds[1].top, bounds[2].top, 1f)
        assertTrue(bounds[0].right <= bounds[1].left)
        assertTrue(bounds[1].right <= bounds[2].left)
        val last = compose.onNodeWithTag("home.latest.read").assertIsDisplayed().assertWidthIsAtLeast(48.dp).fetchSemanticsNode().boundsInRoot
        val row = compose.onNodeWithTag("home.latest.actions").fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.first().left >= row.left)
        assertTrue(last.right <= row.right)
        val text = compose.onNodeWithTag("home.latest.item").fetchSemanticsNode().boundsInRoot
        assertTrue(text.bottom <= bounds[0].top)
        assertTrue(text.width > bounds.sumOf { it.width.toDouble() })
        tags.forEach { compose.onNodeWithTag(it).performClick() }
        assertEquals(listOf(1, 1, 1, 0), listOf(done, pinned, unread, opened))
        compose.onNodeWithTag("home.latest.more").assertDoesNotExist()
    }

    @Test fun alreadyUnreadRetainsDisabledUnreadAction() {
        compose.setContent { AmbulandoTheme {
            DeckInboxRow(item.copy(isUnread = true), emptyMap(), false, true, null, null, null,
                onDone = {}, onMarkUnread = null, onOpen = {})
        } }
        compose.onNodeWithTag("deck.inbox.done.update").assertIsEnabled()
        compose.onNodeWithTag("deck.inbox.markUnread").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithContentDescription("Mark unread").assertExists()
    }
    @Test fun dismissedUpdateRetainsDisabledDoneAndDirectRestore() {
        var unread = 0
        compose.setContent { AmbulandoTheme {
            DeckInboxRow(item.copy(isDismissed = true), emptyMap(), false, true, null, null, null,
                onDone = null, onMarkUnread = { unread++ }, onOpen = {})
        } }
        compose.onNodeWithTag("deck.inbox.done.update").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithTag("deck.inbox.markUnread").assertIsEnabled().performClick()
        assertEquals(1, unread)
    }

}
