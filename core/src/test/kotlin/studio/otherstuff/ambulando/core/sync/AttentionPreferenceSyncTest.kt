package studio.otherstuff.ambulando.core.sync

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.preferences.AttentionTypes
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.transport.*
import java.net.SocketTimeoutException

class AttentionPreferenceSyncTest {
    private val w = Fixtures.WORKSPACE_ID
    private fun row(version: Int, disabled: List<String> = emptyList()) = Fixtures.obj(mapOf("workspace_id" to w, "actor_id" to NotificationFixtures.RECIPIENT,
        "preference_key" to AttentionTypes.KEY, "row_version" to version, "value" to buildJsonObject { put("version", 1); put("disabled", JsonArray(disabled.map(::JsonPrimitive))) }.toString()))

    @Test fun offlineMutationSurvivesReopenAndUncertainRetryUsesIdenticalBody() = runBlocking {
        val dir = tempDir(); var store = LocalStore(dir); val identity = makeIdentity(); val engine = SyncEngine(retryDelay = { 60_000 })
        val connection = ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, null)
        val workspace = WorkspaceRecord(w, TestKeys.NPUB, "Synthetic", null, null, null, null, JsonObject(emptyMap()))
        var server: JsonObject? = null; var drop = false
        val writes = mutableListOf<String>()
        val transport = StubTransport { req ->
            if (req.method == "PUT") {
                writes.add(req.body!!.decodeToString())
                server = row(1, listOf("task"))
                if (drop) { drop = false; throw SocketTimeoutException() }
            }
            200 to mapOf("identity" to mapOf("workspace_id" to w), "preference" to server)
        }
        try {
            var sync = WorkspaceSync(store, engine, identity, transport)
            sync.runAttentionPreference(connection, workspace)
            assertTrue(store.reader.attentionPreference(connection.id, w).editable)
            drop = true
            sync.setAttentionType(connection, workspace, "task", false)
            withTimeout(3000) { while (writes.isEmpty()) delay(10) }
            engine.cancelAll()
            assertNotNull(store.reader.attentionPreference(connection.id, w).pending)
            store.close(); store = LocalStore(dir)
            sync = WorkspaceSync(store, engine, identity, transport)
            sync.runAttentionPreference(connection, workspace)
            assertEquals(2, writes.size)
            assertEquals(writes.first(), writes.last())
            assertNull(store.reader.attentionPreference(connection.id, w).pending)
            assertFalse(store.reader.attentionPreference(connection.id, w).types.includes("task"))
            assertTrue(store.reader.attentionPreference(connection.id, Fixtures.WORKSPACE_ID_2).types.includes("task"))
            assertTrue(store.reader.attentionPreference("other-connection", w).types.includes("task"))
        } finally { engine.cancelAll(); engine.close(); store.close() }
    }

    @Test fun staleWriteKeepsOtherDeviceChoiceAndFilteringDoesNotTouchViewStates() = runBlocking {
        val store = LocalStore(tempDir()); val identity = makeIdentity(); val engine = SyncEngine(retryDelay = { 60_000 })
        val connection = ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, null)
        val workspace = WorkspaceRecord(w, TestKeys.NPUB, "Synthetic", null, null, null, null, JsonObject(emptyMap()))
        var server = row(1)
        val transport = StubTransport { req ->
            if (req.method == "PUT") 409 to mapOf("code" to "preference_conflict")
            else 200 to mapOf("identity" to mapOf("workspace_id" to w), "preference" to server)
        }
        try {
            val sync = WorkspaceSync(store, engine, identity, transport)
            sync.runAttentionPreference(connection, workspace)
            val original = ViewStateRecord(w, ViewStateRecord.ResourceType.TASK, w, Fixtures.CHANNEL_1, null, 2, 0, updatedAt = "now")
            store.writer.upsertViewStates(w, listOf(original), complete = true)
            server = row(2, listOf("document"))
            sync.setAttentionType(connection, workspace, "task", false)
            withTimeout(3000) { engine.waitUntilIdle() }
            val saved = store.reader.attentionPreference(connection.id, w)
            assertNull(saved.pending)
            assertFalse(saved.types.includes("document"))
            assertTrue(saved.types.includes("task"))
            assertNotNull(saved.message)
            assertEquals(listOf(original), store.reader.viewStates(w))
        } finally { engine.cancelAll(); engine.close(); store.close() }
    }
    @Test fun sequentialOfflineSwitchesCoalesceBehindImmutableIntentAndNullResetsCache() = runBlocking {
        val store = LocalStore(tempDir()); val identity = makeIdentity(); val engine = SyncEngine(retryDelay = { 60_000 })
        val c = ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, null)
        val workspace = WorkspaceRecord(w, TestKeys.NPUB, "Synthetic", null, null, null, null, JsonObject(emptyMap()))
        var server: JsonObject? = row(1); var offline = false
        var version = 1
        val transport = StubTransport { req ->
            if (offline) throw SocketTimeoutException()
            if (req.method == "PUT") {
                val body = Json.parseToJsonElement(req.body!!.decodeToString()).jsonObject
                server = JsonObject(row(++version) + ("value" to body["value"]!!))
            }
            200 to mapOf("identity" to mapOf("workspace_id" to w), "preference" to server)
        }
        try {
            val sync = WorkspaceSync(store, engine, identity, transport)
            sync.runAttentionPreference(c, workspace)
            offline = true
            sync.setAttentionType(c, workspace, "task", false)
            val pending = store.reader.attentionPreference(c.id, w).pending
            sync.setAttentionType(c, workspace, "file", false)
            sync.setAttentionType(c, workspace, "other", false)
            val local = store.reader.attentionPreference(c.id, w)
            assertEquals(pending, local.pending)
            assertEquals(setOf("task", "file", "other"), local.types.disabled)
            engine.cancelAll()
            offline = false
            sync.runAttentionPreference(c, workspace)
            withTimeout(3000) { engine.waitUntilIdle() }
            val saved = store.reader.attentionPreference(c.id, w)
            assertNull(saved.pending); assertNull(saved.desired)
            assertEquals(setOf("task", "file", "other"), saved.types.disabled)
            server = null
            sync.runAttentionPreference(c, workspace)
            assertTrue(store.reader.attentionPreference(c.id, w).types.disabled.isEmpty())
            assertNull(store.reader.attentionPreference(c.id, w).row)
        } finally { engine.cancelAll(); engine.close(); store.close() }
    }

    @Test fun personalChiefIsActorScopedAndClearPersists() = runBlocking {
        val dir = tempDir()
        var store = LocalStore(dir)
        val engine = SyncEngine(retryDelay = { 60_000 })
        val c = ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, null)
        val workspace = WorkspaceRecord(w, TestKeys.NPUB, "Synthetic", null, null, null, null, JsonObject(emptyMap()))
        val me = MemberRecord(w, NotificationFixtures.RECIPIENT, TestKeys.NPUB, "person", "Member")
        val agent = MemberRecord(w, "11111111-1111-4111-8111-111111111111", "chosen", "agent", "Agent")
        var server: JsonObject? = null
        var version = 0
        val transport = StubTransport { req ->
            if (req.method == "PUT") {
                val body = Json.parseToJsonElement(req.body!!.decodeToString()).jsonObject
                assertEquals(version, body.getValue("expected_row_version").jsonPrimitive.int)
                server = Fixtures.obj(mapOf("workspace_id" to w, "actor_id" to me.actorId,
                    "preference_key" to "ambulando.chief-of-staff.v1", "row_version" to ++version,
                    "value" to body.getValue("value").jsonPrimitive.content))
            }
            200 to mapOf("identity" to mapOf("workspace_id" to w), "preference" to server)
        }
        try {
            val second = MemberRecord(w, "22222222-2222-4222-8222-222222222222", "second", "agent", "Second")
            store.writer.replaceMembers(w, listOf(me, agent, second))
            val sync = WorkspaceSync(store, engine, makeIdentity(), transport)
            sync.refreshPersonalChief(c, workspace)
            withTimeout(5000) { engine.waitUntilIdle() }
            assertNull(store.reader.personalAgent(c, workspace))
            sync.setPersonalChief(c, workspace, agent.npub, 0)
            withTimeout(5000) { engine.waitUntilIdle() }
            assertEquals(agent.npub, store.reader.personalAgent(c, workspace)?.npub)
            assertNull(store.reader.personalAgent(c.copy(signerNpub = "other"), workspace))
            assertNull(store.reader.personalAgent(c, workspace.copy(id = Fixtures.WORKSPACE_ID_2)))
            val client = TowerClient(TowerOrigin(Fixtures.ORIGIN), transport, makeIdentity())
            store.reader.verifyPersonalChoice(client, c, workspace, agent.npub)
            val saved = server!!
            for (stale in listOf(null, JsonObject(saved + ("actor_id" to JsonPrimitive("foreign"))),
                JsonObject(saved + ("value" to JsonPrimitive(second.npub))),
                JsonObject(saved + ("row_version" to JsonPrimitive(2))))) {
                server = stale
                assertTrue(runCatching { store.reader.verifyPersonalChoice(client, c, workspace, agent.npub) }.isFailure)
            }
            server = saved
            sync.setPersonalChief(c, workspace, second.npub, 1)
            withTimeout(5000) { engine.waitUntilIdle() }
            store.close()
            store = LocalStore(dir)
            assertEquals(second.npub, store.reader.personalAgent(c, workspace)?.npub)
            val resumed = WorkspaceSync(store, engine, makeIdentity(), transport)
            resumed.setPersonalChief(c, workspace, null, 2)
            withTimeout(5000) { engine.waitUntilIdle() }
            assertNull(store.reader.personalAgent(c, workspace))
            assertEquals("", server?.get("value")?.jsonPrimitive?.content)
            store.close()
            store = LocalStore(dir)
            assertEquals(3L, store.reader.personalChief(c, workspace).version)
            assertNull(store.reader.personalAgent(c, workspace))
        } finally { engine.cancelAll(); engine.close(); store.close() }
    }
}
