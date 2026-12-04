package studio.otherstuff.ambulando.core.sync

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.support.*
import java.net.SocketTimeoutException

class InboxRecoveryTest {
    @Test fun channelDeckRefreshesCompleteBaselineButHydratesOnlySelectedChannel() = runBlocking {
        val identity = makeIdentity()
        val directory = tempDir()
        val store = LocalStore(directory)
        val engine = SyncEngine()
        val w = Fixtures.WORKSPACE_ID
        val channel = Fixtures.newId()
        val other = Fixtures.newId()
        val task = Fixtures.newId()
        val otherTask = Fixtures.newId()
        val reads = mutableListOf<String>()
        val transport = StubTransport { request ->
            val path = java.net.URI(request.url).path
            reads.add(path)
            when {
                path.endsWith("/resource-view-states") -> 200 to mapOf("states" to listOf(task to channel, otherTask to other).map { (id, target) ->
                    mapOf("workspace_id" to w, "resource_type" to "task", "resource_id" to id, "channel_id" to target, "activity_version" to 2, "viewed_activity_version" to 0)
                })
                path.endsWith("/tasks/$task") -> 200 to mapOf("task" to mapOf("id" to task, "workspace_id" to w, "scope_id" to Fixtures.SCOPE_A, "channel_id" to channel, "title" to "Updated channel card", "state" to "ready"))
                else -> error("Unrelated channel hydration: $path")
            }
        }
        try {
            val connection = ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, null)
            val workspace = WorkspaceRecord(w, TestKeys.NPUB, "Synthetic", null, null, null, null, kotlinx.serialization.json.JsonObject(emptyMap()))
            WorkspaceSync(store, engine, identity, transport).refreshInbox(connection, workspace, hydrationChannelId = channel)
            engine.waitUntilIdle()
            assertTrue(engine.snapshot().errors.isEmpty())
            assertEquals(setOf(task, otherTask), store.reader.viewStates(w).map { it.resourceId }.toSet())
            assertEquals("Updated channel card", store.reader.task(w, task)?.title)
            assertNull(store.reader.task(w, otherTask))
            assertEquals(2, reads.size)
        } finally { engine.close(); store.close(); directory.deleteRecursively() }
    }

    @Test fun failedLaterPagePreservesCompleteSnapshotAndEventRefreshClearsFailure() = runBlocking {
        val identity = makeIdentity()
        val store = LocalStore(tempDir())
        val engine = SyncEngine(retryDelay = { 1 })
        val w = Fixtures.WORKSPACE_ID
        val oldId = Fixtures.WORKSPACE_ID_2
        var failing = true
        val transport = StubTransport { request ->
            if (queryOf(request.url).containsKey("cursor")) throw SocketTimeoutException()
            200 to mapOf("states" to listOf(mapOf("workspace_id" to w, "resource_id" to w, "resource_type" to "task")), "next_cursor" to if (failing) "next" else null)
        }
        try {
            val connection = ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, null)
            val workspace = WorkspaceRecord(w, TestKeys.NPUB, "Synthetic", null, null, null, null, kotlinx.serialization.json.JsonObject(emptyMap()))
            val original = ViewStateRecord(w, ViewStateRecord.ResourceType.TASK, oldId, null, null, 2, 0, updatedAt = "2026-01-01T00:00:00Z")
            store.writer.upsertViewStates(w, listOf(original), complete = true)
            val sync = WorkspaceSync(store, engine, identity, transport)
            sync.refreshInbox(connection, workspace)
            withTimeout(3000) { engine.waitUntilIdle() }
            assertEquals(listOf(original), store.reader.viewStates(w))
            assertTrue(WorkspaceSync.inboxKey(w) in engine.snapshot().connectionFailures)
            failing = false
            sync.applyEvents(listOf(TowerEvent(1, "1", w, "resource_view_state", null, "updated")), connection, workspace)
            assertTrue(engine.snapshot().connectionFailures.isEmpty())
            assertTrue(engine.snapshot().errors.isEmpty())
            assertEquals(w, store.reader.viewStates(w).single().resourceId)
        } finally { engine.cancelAll(); engine.close(); store.close() }
    }
}
