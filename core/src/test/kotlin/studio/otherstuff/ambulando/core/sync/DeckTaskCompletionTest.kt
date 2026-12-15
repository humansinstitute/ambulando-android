package studio.otherstuff.ambulando.core.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.transport.*

class DeckTaskCompletionTest {
    @Test fun deniedCompletionRemainsRetryableThenRefreshesTheStoredTaskWithoutDismissal() = runBlocking {
        val store = LocalStore(tempDir())
        val engine = SyncEngine()
        try {
            val w = Fixtures.WORKSPACE_ID
            val id = Fixtures.newId()
            val channel = Fixtures.newId()
            val c = store.writer.saveConnection(ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, null))
            val original = jsonObjectOf("workspace_id" to w, "id" to id, "channel_id" to channel,
                "row_version" to 1, "state" to "in_progress")
            store.writer.upsertTasks(w, listOf(TaskRecord.parse(original)))
            val transport = StubTransport { 403 to mapOf("code" to "access_denied") }
            val sender = WriteSender(store, engine, makeIdentity(), transport, tempDir())
            val write = store.writer.enqueueWrite(c, w, TestKeys.NPUB,
                WriteIntent(WriteKind.TASK_STATE, id, jsonObjectOf("state" to "done")))
            sender.drain(c)
            assertEquals(WriteState.FAILED, store.reader.writeItem(write.id)?.state)
            assertEquals("in_progress", store.reader.task(w, id)?.state)
            val post = transport.recorded.single { it.method == "POST" }
            assertTrue(pathOf(post.url).endsWith("/tasks/$id/state"))
            assertEquals("done", parseJsonObject(post.body!!, "body").string("state"))
            transport.setHandler { 200 to mapOf("task" to mapOf("workspace_id" to w, "id" to id,
                "channel_id" to channel, "state" to "done", "row_version" to 2)) }
            store.writer.retryWrite(write.id)
            sender.drain(c)
            assertNull(store.reader.writeItem(write.id))
            store.writer.upsertTasks(w, listOf(TaskRecord.parse(original)))
            assertEquals("done", store.reader.task(w, id)?.state)
            assertEquals(2L, store.reader.channelTasks(w, channel).single().rowVersion)
            assertTrue(transport.recorded.none { it.url.toString().contains("/inbox") })
        } finally {
            engine.close()
            store.close()
        }
    }
}
