package studio.otherstuff.ambulando.app.ui

import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.app.destination
import studio.otherstuff.ambulando.core.store.SearchHit
import studio.otherstuff.ambulando.app.ui.nav.RouteState
import studio.otherstuff.ambulando.app.ui.nav.WorkRoute
import studio.otherstuff.ambulando.app.ui.shell.*

class ChatEntryNavigationTest {
    private val thread = WorkRoute.Thread("workspace", "channel", "thread", "older-message")

    @Test fun hiddenChatStillRestoresItsConversationAndExplicitEntry() {
        val saved = RouteState.decode(RouteState.encode("chat", mapOf("chat" to listOf(thread))), "workspace")!!
        val stacks = SectionStacks().apply { restore(saved.stacks) }
        assertFalse(AppSection.CHAT in AppSection.visible(false, false, showChat = false))
        assertEquals(AppSection.CHAT, AppSection.fromKey(saved.section))
        assertEquals(listOf(thread), stacks.of(AppSection.CHAT).toList())
        assertEquals(AppSection.CHAT, chatEntrySection(null))
        assertEquals(AppSection.DECK, chatEntrySection(AppSection.DECK))
        assertEquals(listOf(thread), stacks.of(AppSection.CHAT).toList())
    }

    @Test fun deckEntryLeavesExistingChatStackAloneAndCannotLoop() {
        val stacks = SectionStacks()
        val prior = thread.copy(threadId = "prior")
        stacks.push(AppSection.CHAT, prior)
        repeat(3) {
            val section = chatEntrySection(AppSection.DECK)
            stacks.push(section, thread)
            assertEquals(AppSection.DECK, section)
            assertTrue(stacks.pop(section))
            assertFalse(stacks.pop(section))
            assertEquals(listOf(prior), stacks.of(AppSection.CHAT).toList())
        }
    }

    @Test fun eachOriginKeepsChatOnItsOwnStack() {
        AppSection.entries.filter { it != AppSection.DECK && it != AppSection.HOME }.forEach { origin ->
            val stacks = SectionStacks()
            val section = chatEntrySection(origin)
            assertEquals(origin, section)
            stacks.push(section, thread)
            assertTrue(stacks.pop(section))
            assertFalse(stacks.pop(section))
        }
    }

    @Test fun externalChatUsesChatFallback() {
        assertEquals(AppSection.CHAT, chatEntrySection(null))
    }

    @Test fun deckThreadAndChannelParentSurviveNavigationPersistence() {
        val routes = listOf(WorkRoute.Channel("workspace", "channel"), thread)
        val saved = RouteState.decode(RouteState.encode("deck", mapOf("deck" to routes)), "workspace")!!
        val stacks = SectionStacks().apply { restore(saved.stacks) }
        assertEquals("deck", saved.section)
        assertTrue(stacks.pop(AppSection.DECK))
        assertEquals(routes.first(), stacks.of(AppSection.DECK).single())
        assertTrue(stacks.pop(AppSection.DECK))
        assertFalse(stacks.pop(AppSection.DECK))
    }

    @Test fun nestedLinksPreserveSearchAndRejectOtherWorkspacesAndStaleVisits() {
        val stacks = SectionStacks()
        val section = AppSection.TASKS
        val path = listOf(WorkRoute.Search("workspace"), thread, WorkRoute.Task("workspace", "a"),
            WorkRoute.Task("workspace", "b"), WorkRoute.Doc("workspace", "doc"), WorkRoute.File("workspace", "file"))
        val pending = stacks.beginLink()
        path.forEach { stacks.openLink(section, "workspace", it) }
        stacks.openLink(section, "workspace", thread.copy(workspaceId = "other"))
        stacks.openLink(section, "workspace", path.last())
        assertEquals(path, stacks.of(section).toList())
        assertFalse(stacks.currentLink(pending))
        val delayed = stacks.beginLink()
        path.reversed().forEach {
            assertEquals(it, stacks.of(section).last())
            assertTrue(stacks.pop(section))
        }
        assertFalse(stacks.currentLink(delayed))
        assertTrue(stacks.snapshot().values.all { it.isEmpty() })
    }

    @Test fun searchPreservesMessageIdentityAndRejectsLostAccess() {
        val hit = SearchHit(SearchHit.Kind.MESSAGE, "older-message", "", "", "channel", "thread")
        assertEquals(thread, hit.destination("workspace"))
        assertEquals(WorkRoute.Channel("workspace", "channel", "older-message"),
            hit.copy(threadId = null).destination("workspace"))
        assertNull(hit.copy(accessRemoved = true).destination("workspace"))
    }
}
