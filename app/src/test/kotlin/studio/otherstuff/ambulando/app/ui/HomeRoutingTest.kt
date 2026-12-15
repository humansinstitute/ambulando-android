package studio.otherstuff.ambulando.app.ui

import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.app.ui.nav.RouteState
import studio.otherstuff.ambulando.app.ui.nav.WorkRoute
import studio.otherstuff.ambulando.app.ui.shell.*
import studio.otherstuff.ambulando.core.context.WorkContext

/** Home resolves to Workspace Deck: every workspace and channel opens on Deck, and saved "home" routes migrate seamlessly. */
class HomeRoutingTest {
    @Test fun unfilteredWorkspaceAndChosenContextBothLandOnDeck() {
        assertEquals(AppSection.DECK, AppSection.landing(WorkContext.HOME))
        assertEquals(AppSection.DECK, AppSection.landing(WorkContext("scope", null)))
        assertEquals(AppSection.DECK, AppSection.landing(WorkContext("scope", "channel")))
    }

    @Test fun homeIsNotASeparateTabAndLegacyHomeKeyMigratesToDeck() {
        assertFalse(AppSection.HOME in AppSection.visible(true, true, true))
        assertTrue(AppSection.DECK in AppSection.visible(false, false))
        assertEquals(AppSection.DECK, AppSection.fromKey("home"))
        assertEquals("Artefacts", AppSection.DOCS.title)
    }

    @Test fun chatOpenedFromDeckOrLegacyHomeStaysOnDecksStackAndRestores() {
        val thread = WorkRoute.Thread("w", "c", "t")
        assertEquals(AppSection.DECK, chatEntrySection(AppSection.DECK))
        assertEquals(AppSection.DECK, chatEntrySection(AppSection.HOME))
        assertEquals(AppSection.CHAT, chatEntrySection(null))
        val stacks = SectionStacks().apply { push(AppSection.DECK, WorkRoute.Goal("w", "goal")); push(AppSection.DECK, thread) }
        val saved = RouteState.decode(RouteState.encode("deck", stacks.snapshot()), "w")!!
        assertEquals(AppSection.DECK, AppSection.fromKey(saved.section))
        assertEquals(listOf(WorkRoute.Goal("w", "goal"), thread), SectionStacks().apply { restore(saved.stacks) }.of(AppSection.DECK).toList())
    }

    @Test fun olderSavedHomeAndDeckSnapshotsBothOpenDeck() {
        val savedHome = RouteState.decode(RouteState.encode("home", emptyMap()), "w")!!
        assertEquals(AppSection.DECK, AppSection.fromKey(savedHome.section))
        val savedDeck = RouteState.decode(RouteState.encode("deck", emptyMap()), "w")!!
        assertEquals(AppSection.DECK, AppSection.fromKey(savedDeck.section))
    }
}
