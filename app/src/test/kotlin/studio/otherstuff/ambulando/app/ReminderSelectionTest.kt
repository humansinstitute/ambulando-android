package studio.otherstuff.ambulando.app

import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.app.ui.tasks.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*

class ReminderSelectionTest {
    private val member = MemberRecord("w", "human", "me", "human", "Me")
    private val scope = ScopeRecord("w", "s", "Scope", updatedAt = "")
    private val self = ChannelRecord("w", "self", "s", "Any title", kind = "dm", updatedAt = "", raw = jsonObjectOf("participant_npubs" to listOf("me")))
    private fun row(id: String, state: String = "ready", assigned: String? = null, channelId: String = "self", raw: kotlinx.serialization.json.JsonObject = jsonObjectOf()) =
        TaskRow.of(TaskRecord("w", id, "s", channelId, title = id, description = null, state = state, priority = "sand", assignedToNpub = assigned, rowVersion = 1, createdAt = "", updatedAt = "", raw = raw), emptyList())
    private fun pick(rows: List<TaskRow>, channels: List<ChannelRecord> = listOf(self), scopes: List<ScopeRecord> = listOf(scope), members: List<MemberRecord> = listOf(member), completed: Boolean = false) =
        ReminderSelection.select("w", "me", members, scopes, channels, rows, completed)

    @Test fun personalListIncludesUnassignedAndAllOpenStatesWithoutOtherChannels() {
        val rows = listOf("new", "backlog", "ready", "in_progress", "review", "blocked").map { row(it, it) } +
            listOf(row("mine", assigned = "me"), row("assigned", assigned = "other"), row("outside", channelId = "team"), row("done", "done"), row("archive", "archive"))
        assertEquals(listOf("new", "backlog", "ready", "in_progress", "review", "blocked", "mine", "assigned"), pick(rows + rows).self.map { it.id })
        assertTrue(pick(rows, completed = true).self.any { it.id == "done" })
        assertFalse(pick(rows, completed = true).self.any { it.id == "archive" })
    }
    @Test fun boundariesRevocationsDeletionAndAgentsNeverLeakRows() {
        val task = row("task")
        assertTrue(pick(listOf(task.copy(task = task.task.copy(workspaceId = "other")))).self.isEmpty())
        assertTrue(pick(listOf(task.copy(task = task.task.copy(accessRemoved = true)))).self.isEmpty())
        assertTrue(pick(listOf(task), channels = listOf(self.copy(accessRemoved = true))).self.isEmpty())
        assertTrue(pick(listOf(task), scopes = listOf(scope.copy(accessRemoved = true))).self.isEmpty())
        for (flag in listOf(jsonObjectOf("deleted_at" to "now"), jsonObjectOf("record_state" to "deleted"), jsonObjectOf("is_archived" to true), jsonObjectOf("deleted" to true), jsonObjectOf("record_state" to "revoked"))) assertTrue(pick(listOf(row("deleted", raw = flag))).self.isEmpty())
        assertNull(pick(listOf(task), members = listOf(member.copy(kind = "agent"))).viewer)
        assertNull(pick(listOf(task), members = listOf(member.copy(npub = "owner"))).viewer)
        assertNull(pick(listOf(task), channels = listOf(self.copy(raw = jsonObjectOf("participant_npubs" to listOf("me", "other"))))).channelId)
        assertNull(pick(listOf(task), channels = listOf(self, self.copy(id = "ambiguous"))).channelId)
        assertNull(pick(listOf(task), channels = listOf(self.copy(kind = "channel", name = "Note to Self"))).channelId)
    }
    @Test fun pendingCompletionHidesTaskAndFailureRestoresItWithoutChangingIdentityOrSchedule() {
        val row = row("task", raw = jsonObjectOf("scheduled_at" to "2026-12-03T01:00:00Z"))
        fun write(state: WriteState) = WriteItem("write", "c", "origin", "me", "w", "app", WriteKind.TASK_STATE, "task", "group", jsonObjectOf("state" to "done").toString().toByteArray(), null, state, 1, null, null, "Failed", "")
        assertTrue(pick(listOf(TaskRow.of(row.task, listOf(write(WriteState.QUEUED))))).self.isEmpty())
        val restored = pick(listOf(TaskRow.of(row.task, listOf(write(WriteState.FAILED))))).self.single()
        assertEquals(row.task, restored.task)
        assertEquals("task", restored.id)
    }
}
