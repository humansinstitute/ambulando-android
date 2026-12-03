package studio.otherstuff.ambulando.core.context

import org.junit.Assert.*
import org.junit.Test

class SidebarActivityTests {
    private val hour = 3_600_000L
    private val now = 100 * hour
    private val dm = NavScope("dm", "DMs", "dm")
    private fun ch(id: String) = NavChannel(id, dm.id, id, "dm")

    @Test fun rollingBoundaryIncludesExactly72HoursAndExcludesFutureUnknownAndMetadataOnly() {
        val channels = listOf("edge", "expired", "new", "future", "unknown").map(::ch)
        val groups = listOf(SidebarGroup(dm, channels + channels, true))
        val activity = mapOf("edge" to now - 72 * hour, "expired" to now - 72 * hour - 1, "new" to now, "future" to now + 1)
        assertEquals(listOf("new", "edge"), SidebarNavigation.recentDirectMessages(groups, activity, now).map { it.id })
        assertEquals(listOf("future", "new"), SidebarNavigation.recentDirectMessages(groups, activity, now + 1).map { it.id })
        assertTrue(SidebarNavigation.recentDirectMessages(groups, emptyMap(), now).isEmpty())
    }

    @Test fun accordionDefaultsCollapsedAndDoesNotOpenNewScopesOrTreatDmAsScope() {
        val groups = listOf(SidebarGroup(dm, emptyList(), true)) + listOf("a", "b", "new").map { SidebarGroup(NavScope(it, it), emptyList(), false) }
        assertEquals(setOf("a", "b", "new"), SidebarNavigation.collapsedScopes(groups, null))
        assertEquals(setOf("b", "new"), SidebarNavigation.collapsedScopes(groups, "a"))
        assertEquals(setOf("a", "new"), SidebarNavigation.collapsedScopes(groups, "b"))
        assertEquals(setOf("a", "b", "new"), SidebarNavigation.collapsedScopes(groups, "removed"))
    }
}
