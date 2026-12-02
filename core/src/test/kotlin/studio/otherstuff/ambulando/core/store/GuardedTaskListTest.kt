package studio.otherstuff.ambulando.core.store

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.transport.TaskRecord
import studio.otherstuff.ambulando.core.transport.jsonObjectOf
import studio.otherstuff.ambulando.core.store.StoreFixtures.W

class GuardedTaskListTest {
    private fun task(version: Long = 1) = TaskRecord(W, "task", "scope", "personal", title = "Saved task", description = null,
        state = "ready", priority = "sand", assignedToNpub = null, rowVersion = version, createdAt = "", updatedAt = "",
        raw = jsonObjectOf("id" to "task", "title" to "Saved task", "row_version" to version))

    @Test fun revocationAfterReadValidationCannotBeRestoredByTheQueuedWrite() = runBlocking {
        StoreFixtures.store().use { store ->
            store.writer.upsertTasks(W, listOf(task()))
            val accessRevision = store.changes.revisions.value(TaskListReadGuard.tables)
            store.writer.markAccessRemoved(W, AccessTarget.Task("task"))
            assertFalse(store.writer.upsertTaskListIfAccessUnchanged(W, "personal", listOf(task(2)), accessRevision))
            assertTrue("A stale task list restored a revoked record", store.reader.task(W, "task")!!.accessRemoved)
        }
    }
    @Test fun matchingReadRetainsCanonicalDataAndWrongChannelIsRejectedBeforeWriting() = runBlocking {
        StoreFixtures.store().use { store ->
            val revision = store.changes.revisions.value(TaskListReadGuard.tables)
            assertTrue(store.writer.upsertTaskListIfAccessUnchanged(W, "personal", listOf(task()), revision))
            assertEquals("Saved task", store.reader.task(W, "task")!!.title)
            try {
                store.writer.upsertTaskListIfAccessUnchanged(W, "other", listOf(task(2)), revision)
                fail("Foreign channel accepted")
            } catch (_: IllegalArgumentException) { }
            assertEquals(1L, store.reader.task(W, "task")!!.rowVersion)
        }
    }
}
