package studio.otherstuff.ambulando.app.ui.tasks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.transport.TaskRecord
import studio.otherstuff.ambulando.core.transport.TaskState

class TaskListingTest {
    private val w = "00000000-0000-4000-8000-000000000001"
    private fun id(n: Int) = "00000000-0000-4000-8000-%012d".format(n)

    private fun row(
        n: Int, title: String = "Task $n", state: String = "new", priority: String = "sand", assignee: String? = null,
        channel: String = id(900), updated: Int = n, description: String? = null,
    ): TaskRow = TaskRow.of(
        TaskRecord(w, id(n), null, channel, null, title, description, state, priority, assignee, null, 1, 0,
            "2026-10-01T10:00:00.000Z", "2026-10-01T10:00:%02d.000Z".format(updated)), emptyList())

    private val names = mapOf("npub1ana" to "Ana", "npub1bo" to "Bo")
    private fun who(npub: String?) = names[npub] ?: "Someone"
    private fun chan(id: String) = if (id == this.id(901)) "design" else "general"

    @Test fun archivedTasksAreNotListed() {
        val rows = listOf(row(1), row(2, state = "archive"), row(3, state = "archived"), row(4, state = "done"))
        assertEquals(listOf(id(1), id(4)), TaskListing.listed(rows).map { it.id })
    }

    @Test fun searchMatchesEveryWordAcrossTitleDescriptionPeopleChannelAndSize() {
        val r = row(1, title = "Ship the beta", description = "Needs QA", priority = "rock", assignee = "npub1ana")
        assertTrue(TaskListing.matches(r, "", null, null))
        assertTrue(TaskListing.matches(r, "ship BETA", null, null))
        assertTrue(TaskListing.matches(r, "qa", null, null))
        assertTrue(TaskListing.matches(r, "ana", "Ana", "general"))
        assertTrue(TaskListing.matches(r, "general rock", "Ana", "general"))
        assertFalse(TaskListing.matches(r, "ship gamma", null, null))
        assertFalse(TaskListing.matches(r, "design", "Ana", "general"))
    }

    @Test fun sortByUpdatedIsNewestFirstSizeRunsRockToSandAndTitleIsAlphabetical() {
        val rows = listOf(row(1, "b", priority = "sand", updated = 10), row(2, "A", priority = "rock", updated = 20), row(3, "c", priority = "pebble", updated = 30))
        assertEquals(listOf(id(3), id(2), id(1)), TaskListing.sorted(rows, TaskSort.UPDATED).map { it.id })
        assertEquals(listOf(id(2), id(3), id(1)), TaskListing.sorted(rows, TaskSort.SIZE).map { it.id })
        assertEquals(listOf(id(2), id(1), id(3)), TaskListing.sorted(rows, TaskSort.TITLE).map { it.id })
    }

    @Test fun statusGroupsFollowTheBoardWithBacklogFirstOnlyWhenPresent() {
        val rows = listOf(row(1, state = "done"), row(2, state = "in_progress"), row(3, state = "new"), row(4, state = "bogus"))
        val sections = TaskListing.sections(rows, TaskGroup.STATUS, TaskSort.UPDATED, ::who, ::chan)
        assertEquals(listOf("New", "In progress", "Done"), sections.map { it.label })
        assertEquals(setOf(id(3), id(4)), sections[0].rows.map { it.id }.toSet())
        assertEquals(TaskState.NEW, sections[0].state)
        val withBacklog = TaskListing.sections(rows + row(5, state = "backlog"), TaskGroup.STATUS, TaskSort.UPDATED, ::who, ::chan)
        assertEquals("Backlog", withBacklog.first().label)
    }

    @Test fun sizeGroupsRunRockToSandAndAssigneeGroupsEndWithUnassigned() {
        val rows = listOf(row(1, priority = "sand", assignee = "npub1bo"), row(2, priority = "rock"), row(3, priority = "pebble", assignee = "npub1ana"))
        assertEquals(listOf("Rock", "Pebble", "Sand"), TaskListing.sections(rows, TaskGroup.SIZE, TaskSort.UPDATED, ::who, ::chan).map { it.label })
        assertEquals(listOf("Ana", "Bo", "Unassigned"), TaskListing.sections(rows, TaskGroup.ASSIGNEE, TaskSort.UPDATED, ::who, ::chan).map { it.label })
    }

    @Test fun channelGroupsAreNamedAndOrderedAndNoneIsOneSection() {
        val rows = listOf(row(1, channel = id(900)), row(2, channel = id(901)))
        assertEquals(listOf("#design", "#general"), TaskListing.sections(rows, TaskGroup.CHANNEL, TaskSort.UPDATED, ::who, ::chan).map { it.label })
        assertEquals(1, TaskListing.sections(rows, TaskGroup.NONE, TaskSort.UPDATED, ::who, ::chan).size)
        assertTrue(TaskListing.sections(emptyList(), TaskGroup.NONE, TaskSort.UPDATED, ::who, ::chan).isEmpty())
    }

    @Test fun unknownPersistedValuesFallBackToTheDefaults() {
        assertEquals(TaskSort.UPDATED, TaskSort.from("nonsense"))
        assertEquals(TaskGroup.STATUS, TaskGroup.from(null))
        assertEquals(TaskGroup.CHANNEL, TaskGroup.from("channel"))
    }
}
