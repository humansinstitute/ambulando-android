package studio.otherstuff.ambulando.core.chat

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.store.StoreFixtures
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.transport.*

class ConversationAdoptionTests {
    @Test fun explicitConversionUsesObservedRevisionAndKeepsTheOriginalMessage() = runBlocking {
        val id = Fixtures.newId(); val tid = Fixtures.newId()
        val source = MessageRecord.parse(Fixtures.obj(Fixtures.message(id, body = "Original message")))
        val thread = mapOf("id" to tid, "workspace_id" to source.workspaceId, "channel_id" to source.channelId, "source_message_id" to id, "row_version" to 1)
        val moved = Fixtures.message(id, body = source.body, thread = tid) + mapOf("row_version" to 2)
        val transport = StubTransport { r -> if (pathOf(r.url).endsWith("/descriptor")) 200 to mapOf("capabilities" to listOf("pg_thread_source_adoption_v1")) else 201 to mapOf("thread" to thread, "message" to moved) }
        val api = TowerAPI(TowerClient(TowerOrigin(Fixtures.ORIGIN), transport, makeIdentity()))
        val result = api.adoptConversation(StoreFixtures.workspace(source.workspaceId, "Workspace"), source)
        assertEquals(tid, result.message.threadId)
        val request = transport.recorded.last()
        val body = parseJsonObject(request.body!!, "test")
        assertEquals("true", body["adopt_source_message"].toString())
        assertEquals("1", body["source_row_version"].toString())
        assertEquals(id, body.string("source_message_id"))
        assertFalse("No copied or re-signed message body is sent", body.containsKey("body") || body.containsKey("message_signature"))
    }

    @Test fun olderOrMismatchedServerAnswersNeverClaimCanonicalConversion() = runBlocking {
        val id = Fixtures.newId(); val tid = Fixtures.newId()
        val source = MessageRecord.parse(Fixtures.obj(Fixtures.message(id, body = "Original")))
        val thread = mapOf("id" to tid, "workspace_id" to source.workspaceId, "channel_id" to source.channelId, "source_message_id" to id)
        val transport = StubTransport { 200 to mapOf("capabilities" to emptyList<String>()) }
        val api = TowerAPI(TowerClient(TowerOrigin(Fixtures.ORIGIN), transport, makeIdentity()))
        val workspace = StoreFixtures.workspace(source.workspaceId, "Workspace")
        try { api.adoptConversation(workspace, source); fail("accepted unsupported server") } catch (_: IllegalStateException) {}
        assertEquals("Unsupported servers are never mutated", listOf("GET"), transport.recorded.map { it.method })
        transport.setHandler { r -> if (pathOf(r.url).endsWith("/descriptor")) 200 to mapOf("capabilities" to listOf("pg_thread_source_adoption_v1")) else 201 to mapOf("thread" to thread, "message" to (Fixtures.message(id, body = "changed", thread = tid) + mapOf("row_version" to 2))) }
        try { api.adoptConversation(workspace, source); fail("accepted changed content") } catch (_: TowerError.Malformed) {}
    }
}
