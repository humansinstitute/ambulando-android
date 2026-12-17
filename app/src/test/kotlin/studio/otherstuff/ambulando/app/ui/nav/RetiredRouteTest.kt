package studio.otherstuff.ambulando.app.ui.nav

import org.junit.Assert.*
import org.junit.Test

class RetiredRouteTest {
    @Test fun staleTopReturnsHomeOnlyForItsOwnWorkspace() {
        val old = """{"section":"deck","stacks":{"deck":[{"w":"w","t":"task","a":"1"},{"w":"w","t":"reminders"}]}}"""
        val saved = requireNotNull(RouteState.decode(old, "w"))
        assertTrue(saved.restoreHome)
        assertTrue(saved.stacks.isEmpty())
        assertFalse(requireNotNull(RouteState.decode(old, "other")).restoreHome)
    }

    @Test fun aTaskOpenedFromTheRetiredListStillRestoresWithoutTheList() {
        val old = """{"section":"deck","stacks":{"deck":[{"w":"w","t":"reminders"},{"w":"w","t":"task","a":"1"}]}}"""
        val saved = requireNotNull(RouteState.decode(old, "w"))
        assertFalse(saved.restoreHome)
        assertEquals(listOf(WorkRoute.Task("w", "1")), saved.stacks["deck"])
    }
}
