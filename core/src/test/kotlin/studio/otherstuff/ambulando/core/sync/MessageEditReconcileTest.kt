package studio.otherstuff.ambulando.core.sync

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.transport.*

class MessageEditReconcileTest {
    @Test fun staleEditRefreshesMessageAndDoesNotTreatMissingRoutingAsSuccess() = reconcile(false)
    @Test fun normalizedServerMentionConfirmsAnAlreadySavedEdit() = reconcile(true)
    private fun reconcile(hasMention: Boolean) = runBlocking {
        val store = LocalStore(tempDir()); val engine = SyncEngine(); val identity = makeIdentity()
        val c = store.writer.saveConnection(ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, null))
        val id = Fixtures.newId(); val channel = Fixtures.newId()
        val wanted = "Text @[Agent](mention:agent:${TestKeys.NPUB})"
        val current = mapOf("id" to id, "workspace_id" to Fixtures.WORKSPACE_ID, "channel_id" to channel,
            "body" to wanted, "row_version" to 8, "created_at" to "2026-12-01T00:00:00Z", "sender_npub" to TestKeys.NPUB,
            "mentions" to if (hasMention) listOf(mapOf("type" to "agent", "npub" to TestKeys.NPUB, "label" to "Agent", "actor_id" to Fixtures.newId())) else emptyList<Any>())
        val transport = StubTransport { request -> if (request.method == "PATCH") 409 to mapOf("error" to "stale_row_version") else 200 to mapOf("message" to current) }
        try {
            store.writer.enqueueWrite(c, Fixtures.WORKSPACE_ID, TestKeys.NPUB, WriteIntent(WriteKind.MESSAGE_EDIT, id, buildJsonObject {
                put("body", wanted); put("channel_id", channel); put("row_version", 1)
                put("mentions", buildJsonArray { add(buildJsonObject { put("type", "agent"); put("npub", TestKeys.NPUB); put("label", "Agent") }) })
            }))
            WriteSender(store, engine, identity, transport, tempDir()).drain(c)
            assertEquals(8L, store.reader.message(Fixtures.WORKSPACE_ID, id)!!.rowVersion)
            val writes = store.reader.workspaceWrites(c.id, Fixtures.WORKSPACE_ID, id)
            if (hasMention) assertTrue(writes.isEmpty()) else assertEquals(WriteState.CONFLICT, writes.single().state)
            val patch = transport.recorded.single { it.method == "PATCH" }
            val request = parseJsonObject(patch.body!!, "edit")
            assertEquals(wanted, request["body"]!!.jsonPrimitive.content)
            assertNotNull(request["message_signature"])
            assertEquals(1, request["mentions"]!!.jsonArray.size)
        } finally { engine.close(); store.close() }
    }
}
