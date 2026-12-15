package studio.otherstuff.ambulando.core.sync

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.transport.*
import java.net.URI

/** Synthetic signed transport/queue checks, never live inbox proof. */
class GenericInboxWritesTest {
    private val ws = Fixtures.WORKSPACE_ID
    private val app = Fixtures.APP_NPUB
    private fun u(n: Int) = "00000000-0000-4000-8000-%012d".format(n)
    private inner class Rig : AutoCloseable {
        val tower = FakeAppDataTower(ws, app, inboxProfile2 = true)
        val identity = runBlocking { makeIdentity() }
        val directory = tempDir()
        var store = LocalStore(directory)
        val connection = runBlocking { store.writer.saveConnection(ConnectionRecord.create(TowerOrigin(tower.origin), TestKeys.NPUB, null)) }
        val client = TowerClient(TowerOrigin(tower.origin), tower, identity)
        val writes get() = GenericInboxWrites(store)
        fun reopen() { store.close(); store = LocalStore(directory) }
        suspend fun known() { store.writer.upsertViewStates(ws, listOf(ViewStateRecord(ws, ViewStateRecord.ResourceType.TASK, u(40), u(30), u(20), 99, 99, 99, 1, "2026-12-02T00:00:00Z", inboxVersion = 0))) }
        suspend fun queue(intent: String = "dismiss", observed: Int = 0, activity: String = "99"): WriteItem {
            known()
            return store.writer.enqueueWrite(connection, ws, app, WriteIntent(WriteKind.INBOX_STATE, u(40), buildJsonObject {
                put("resource_type", "task"); put("resource_id", u(40)); put("activity_version", activity); put("expected_inbox_version", observed)
                when (intent) { "dismiss" -> put("dismissed_activity_version", activity); "restore" -> put("dismissed_activity_version", JsonNull); "unread" -> put("unread", true) }
            }))
        }
        fun rowData(token: Int = 0, viewed: String = "99", unread: String? = null) = buildJsonObject {
            put("resource_type", "task"); put("resource_id", u(40)); put("scope_id", u(30)); put("channel_id", u(20)); put("viewed_activity_version", viewed)
            put("inbox_version", token); put("inbox_dismissed_activity_version", JsonNull); put("inbox_unread_activity_version", unread?.let(::JsonPrimitive) ?: JsonNull)
            put("future_field", "preserve")
        }
        fun mutations() = tower.requests.filter { URI(it.url).path.contains("/rows/") && it.method != "GET" }
        override fun close() { store.close() }
    }
    @Test fun chatDoneReplaysOneAtomicMutationAfterRestartWithoutConsumingNewReply() = runBlocking {
        Rig().use { r ->
            val type = ViewStateRecord.ResourceType.THREAD
            r.store.writer.upsertViewStates(ws, listOf(ViewStateRecord(ws, type, u(40), u(30), u(20),
                100, 1, updatedAt = "", inboxVersion = 0)))
            val item = r.store.writer.enqueueWrite(r.connection, ws, app, WriteIntent(WriteKind.INBOX_STATE, u(40), buildJsonObject {
                put("resource_type", "thread"); put("resource_id", u(40)); put("activity_version", "99")
                put("expected_inbox_version", 0); put("dismissed_activity_version", 99)
                put("viewed_activity_version", 99); put("unread", false)
            }))
            r.tower.dropNextReplyFor = { it.method == "POST" && it.url.contains("/rows/") }
            try { r.writes.send(item, r.client); fail("expected lost reply") } catch (_: java.io.IOException) { }
            r.reopen()
            val done = r.writes.send(r.store.reader.writeItem(item.id)!!, r.client) as WriteOutcome.Done
            val confirmed = done.ack.viewStates.single()
            assertEquals(99L, confirmed.viewedActivityVersion)
            assertEquals(99L, confirmed.inboxDismissedActivityVersion)
            assertTrue(confirmed.unread)
            assertEquals(1, r.tower.rowsOf("resource_view_states").size)
            val requests = r.mutations()
            assertEquals(2, requests.size)
            assertArrayEquals(requests.first().body, requests.last().body)
        }
    }
    @Test fun lostReplyRetriesExactBytesAndIdAfterQueueReload() = runBlocking {
        Rig().use { r ->
            val item = r.queue()
            r.tower.dropNextReplyFor = { it.method == "POST" && it.url.contains("/rows/") }
            try { r.writes.send(item, r.client); fail("expected lost reply") } catch (_: java.io.IOException) { }
            assertNotNull(r.store.reader.writeItem(item.id)!!.payloadObject["generic_inbox_attempt_0"])
            assertEquals(JsonPrimitive("2"), r.store.reader.writeItem(item.id)!!.payloadObject["generic_inbox_attempt_0"]!!.jsonObject["profile"])
            r.reopen()
            assertTrue(r.writes.send(r.store.reader.writeItem(item.id)!!, r.client) is WriteOutcome.Done)
            val requests = r.mutations()
            assertEquals(2, requests.size); assertArrayEquals(requests[0].body, requests[1].body)
            assertEquals(requests[0].url, requests[1].url)
            assertEquals(1, r.tower.rowsOf("resource_view_states").size)
            assertTrue(requests.all { it.header(AppDataApi.PROFILE_HEADER) == "2" })
            assertTrue(r.tower.typedRequests().isEmpty())
        }
    }
    @Test fun frozenProfile2AttemptSurvivesAdditiveStorage3WithIdenticalBytesAndHeader() = runBlocking {
        Rig().use { r ->
            val item = r.queue()
            r.tower.dropNextReplyFor = { it.method == "POST" && it.url.contains("/rows/") }
            try { r.writes.send(item, r.client); fail("expected lost reply") } catch (_: java.io.IOException) { }
            val frozen = r.store.reader.writeItem(item.id)!!.payloadObject["generic_inbox_attempt_0"]!!.jsonObject
            // Server storage moves additively 2 -> 3 while the read profile stays the immutable profile 2.
            r.tower.storageIdentity = InboxProfiles.storage3
            r.reopen()
            assertTrue(r.writes.send(r.store.reader.writeItem(item.id)!!, r.client) is WriteOutcome.Done)
            assertEquals(frozen, r.store.reader.writeItem(item.id)!!.payloadObject["generic_inbox_attempt_0"]!!.jsonObject)
            val requests = r.mutations()
            assertEquals(2, requests.size)
            assertArrayEquals(requests[0].body, requests[1].body)
            assertEquals(requests[0].url, requests[1].url)
            assertEquals(frozen.string("body"), requests[1].body!!.decodeToString())
            assertEquals(1, r.tower.rowsOf("resource_view_states").size)
            assertTrue(requests.all { it.header(AppDataApi.PROFILE_HEADER) == "2" })
            assertTrue(r.tower.requests.none { it.header(AppDataApi.PROFILE_HEADER) == "3" })
            assertTrue(r.tower.typedRequests().isEmpty())
        }
    }
    @Test fun newPlanOnAdditiveStorage3StillUsesProfile2Header() = runBlocking {
        Rig().use { r ->
            r.tower.storageIdentity = InboxProfiles.storage3
            val item = r.queue()
            assertTrue(r.writes.send(item, r.client) is WriteOutcome.Done)
            assertEquals("2", r.store.reader.writeItem(item.id)!!.payloadObject["generic_inbox_attempt_0"]!!.jsonObject.string("profile"))
            assertTrue(r.tower.requests.filter { it.header(AppDataApi.PROFILE_HEADER) != null }.all { it.header(AppDataApi.PROFILE_HEADER) == "2" })
        }
    }
    @Test fun unknownStorageDigestHoldsQueuedAttemptWithoutSending() = runBlocking {
        Rig().use { r ->
            val item = r.queue()
            r.tower.storageIdentity = InboxProfiles.Identity("3", "0".repeat(64))
            val outcome = runCatching { r.writes.send(item, r.client) }
            assertTrue(outcome.isFailure || outcome.getOrNull() !is WriteOutcome.Done)
            assertTrue(r.mutations().isEmpty())
            assertTrue(r.tower.typedRequests().isEmpty())
        }
    }
    @Test fun unrelatedWatermarkConflictRebasesWithNewIdAndKeepsUnknownFields() = runBlocking {
        Rig().use { r ->
            r.tower.seed("resource_view_states", u(900), r.rowData())
            val item = r.queue()
            r.tower.beforeHandle = ({ q: HttpRequest -> q.method == "PATCH" }) to {
                r.tower.otherDevice("resource_view_states", u(900), buildJsonObject { put("viewed_activity_version", "100") })
            }
            assertTrue(r.writes.send(item, r.client) is WriteOutcome.Done)
            val bodies = r.mutations().map { Json.parseToJsonElement(it.body!!.decodeToString()).jsonObject }
            assertEquals(2, bodies.size)
            assertNotEquals(bodies[0]["client_mutation_id"], bodies[1]["client_mutation_id"])
            assertEquals(JsonPrimitive("2"), bodies[1]["expected_row_version"])
            val row = r.tower.rowsOf("resource_view_states").single().data
            assertEquals(JsonPrimitive("100"), row["viewed_activity_version"]); assertEquals(JsonPrimitive("preserve"), row["future_field"])
        }
    }
    @Test fun changedDomainTokenConflictsWithoutReplayingDecision() = runBlocking {
        Rig().use { r ->
            r.tower.seed("resource_view_states", u(900), r.rowData())
            val item = r.queue()
            r.tower.beforeHandle = ({ q: HttpRequest -> q.method == "PATCH" }) to {
                r.tower.otherDevice("resource_view_states", u(900), buildJsonObject { put("inbox_version", 1); put("inbox_unread_activity_version", "99") })
            }
            assertTrue(r.writes.send(item, r.client) is WriteOutcome.Conflict)
            assertEquals(1, r.mutations().size)
            assertEquals(JsonNull, r.tower.rowsOf("resource_view_states").single().data["inbox_dismissed_activity_version"])
        }
    }
    @Test fun naturalKeyInsertRaceKeepsImportedIdentity() = runBlocking {
        Rig().use { r ->
            val item = r.queue()
            r.tower.beforeHandle = ({ q: HttpRequest -> q.method == "POST" && q.url.contains("/rows/") }) to {
                r.tower.seed("resource_view_states", u(900), r.rowData())
            }
            assertTrue(r.writes.send(item, r.client) is WriteOutcome.Done)
            assertEquals(u(900), r.tower.rowsOf("resource_view_states").single().key)
            assertEquals(2, r.mutations().size)
        }
    }
    @Test fun noOpRestoreDoesNotWrite() = runBlocking {
        Rig().use { r ->
            val item = r.queue("restore")
            assertTrue(r.writes.send(item, r.client) is WriteOutcome.Done)
            assertTrue(r.mutations().isEmpty())
        }
    }
    @Test fun actualViewClearsOverrideAtUnchangedWatermark() = runBlocking {
        Rig().use { r ->
            r.known(); r.tower.seed("resource_view_states", u(900), r.rowData(unread = "99"))
            val item = r.store.writer.enqueueWrite(r.connection, ws, app, WriteIntent(WriteKind.VIEW_MARK, u(40), buildJsonObject {
                put("resources", buildJsonArray { add(buildJsonObject { put("resource_type", "task"); put("resource_id", u(40)); put("viewed_activity_version", "99"); put("expected_inbox_version", 0) }) })
            }))
            assertTrue(r.writes.send(item, r.client) is WriteOutcome.Done)
            val row = r.tower.rowsOf("resource_view_states").single().data
            assertEquals(JsonNull, row["inbox_unread_activity_version"]); assertEquals(JsonPrimitive(1), row["inbox_version"])
            assertEquals(JsonPrimitive("99"), row["viewed_activity_version"])
        }
    }
    @Test fun unavailableBindingNeverWritesOrCallsTyped() = runBlocking {
        Rig().use { r ->
            val item = r.queue(); r.tower.unverifiedTables.add("file_resource_view_states")
            try { r.writes.send(item, r.client); fail("must hold") } catch (_: AppDataError.Unresolved) { }
            assertTrue(r.mutations().isEmpty()); assertTrue(r.tower.typedRequests().isEmpty())
        }
    }
    @Test fun existingWriteSenderRoutesGenericInboxWithoutTypedPut() = runBlocking {
        Rig().use { r ->
            val boundary = studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary(r.tower.origin, TestKeys.NPUB, app, ws)
            val caps = AppDataCapabilities(boundary)
            val api = TowerAPI(r.client).also { it.appData = caps }
            caps.resolve(api, force = true)
            val item = r.queue()
            val engine = SyncEngine()
            try {
                val sender = WriteSender(r.store, engine, r.identity, r.tower, tempDir(), boundary = boundary, appData = caps)
                sender.drain(r.connection)
                assertEquals(null, r.store.reader.writeItem(item.id))
                assertEquals(1, r.tower.rowsOf("resource_view_states").size)
                assertTrue(r.tower.typedRequests().isEmpty())
            } finally { engine.close() }
        }
    }
    @Test fun failedProfileKeepsDurableQueueAndNeverFallsBack() = runBlocking {
        Rig().use { r ->
            val boundary = studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary(r.tower.origin, TestKeys.NPUB, app, ws)
            val caps = AppDataCapabilities(boundary)
            caps.resolve(TowerAPI(r.client), force = true)
            val item = r.queue(); r.tower.unverifiedTables.add("file_resource_view_states")
            val engine = SyncEngine()
            try {
                WriteSender(r.store, engine, r.identity, r.tower, tempDir(), boundary = boundary, appData = caps).drain(r.connection)
                assertEquals(WriteState.RETRYING, r.store.reader.writeItem(item.id)!!.state)
                assertTrue(r.mutations().isEmpty()); assertTrue(r.tower.typedRequests().isEmpty())
            } finally { engine.close() }
        }
    }

    @Test fun multiResourcePartialSuccessRetainsEachExactAttemptAcrossRestart() = runBlocking {
        Rig().use { r ->
            r.known()
            r.store.writer.upsertViewStates(ws, listOf(ViewStateRecord(ws, ViewStateRecord.ResourceType.DOCUMENT, u(41), u(30), u(20), 88, 0, 88, 1, "2026-12-02T00:00:00Z", inboxVersion = 0)))
            val item = r.store.writer.enqueueWrite(r.connection, ws, app, WriteIntent(WriteKind.VIEW_MARK, null, buildJsonObject {
                put("resources", buildJsonArray {
                    for ((type, id, activity) in listOf(Triple("task", u(40), "99"), Triple("document", u(41), "88"))) add(buildJsonObject {
                        put("resource_type", type); put("resource_id", id); put("viewed_activity_version", activity); put("expected_inbox_version", 0)
                    })
                })
            }))
            var sends = 0
            r.tower.dropNextReplyFor = { q -> q.url.contains("/rows/") && q.method == "POST" && ++sends == 2 }
            try { r.writes.send(item, r.client); fail("second reply lost") } catch (_: java.io.IOException) { }
            assertEquals(2, r.tower.rowsOf("resource_view_states").size)
            r.reopen()
            assertTrue(r.writes.send(r.store.reader.writeItem(item.id)!!, r.client) is WriteOutcome.Done)
            val all = r.mutations()
            assertEquals(4, all.size)
            assertArrayEquals(all[0].body, all[2].body); assertArrayEquals(all[1].body, all[3].body)
            assertTrue(r.tower.rowsOf("resource_view_states").all { it.version == 1L })
        }
    }
    @Test fun noOpAcknowledgementRetiresQueueWithoutOptimisticVersionBump() = runBlocking {
        Rig().use { r ->
            val item = r.queue("restore")
            r.store.writer.applyInboxLocally(ws, ViewStateRecord.ResourceType.TASK, u(40), InboxChange.Restore, 99, 0)
            assertEquals(0L, r.store.reader.viewState(ws, ViewStateRecord.ResourceType.TASK, u(40))!!.inboxVersion)
            val boundary = studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary(r.tower.origin, TestKeys.NPUB, app, ws)
            val caps = AppDataCapabilities(boundary); caps.resolve(TowerAPI(r.client), force = true)
            val engine = SyncEngine()
            try { WriteSender(r.store, engine, r.identity, r.tower, tempDir(), boundary = boundary, appData = caps).drain(r.connection) } finally { engine.close() }
            assertNull(r.store.reader.writeItem(item.id))
            assertFalse(r.store.reader.viewState(ws, ViewStateRecord.ResourceType.TASK, u(40))!!.inboxLocal)
            assertTrue(r.mutations().isEmpty())
        }
    }
    @Test fun anotherWorkspaceCannotUseTheActorQueueTransport() = runBlocking {
        Rig().use { r ->
            val item = r.queue()
            val other = studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary(r.tower.origin, TestKeys.NPUB, app, u(80))
            val guarded = studio.otherstuff.ambulando.core.workspaces.BoundaryGuardTransport(r.tower, other)
            try {
                r.writes.send(item, TowerClient(TowerOrigin(r.tower.origin), guarded, r.identity)); fail("foreign boundary")
            } catch (_: studio.otherstuff.ambulando.core.workspaces.BoundaryViolation) { }
            assertNotNull(r.store.reader.writeItem(item.id)); assertTrue(r.mutations().isEmpty())
        }
    }

    @Test fun switchingActorLeavesTheOriginalQueueUnsent() = runBlocking {
        Rig().use { r ->
            val item = r.queue()
            val engine = SyncEngine()
            try {
                WriteSender(r.store, engine, r.identity, r.tower, tempDir()).drain(r.connection.copy(signerNpub = "npub1" + "q".repeat(58)))
                assertEquals(WriteState.QUEUED, r.store.reader.writeItem(item.id)!!.state)
                assertTrue(r.tower.requests.isEmpty())
            } finally { engine.close() }
        }
    }

    @Test fun transientProfileOrUnavailableResponseRetainsExactAttempt() = runBlocking {
        for ((status, code) in listOf(409 to "unsupported_read_profile", 404 to "unavailable")) Rig().use { r ->
            val item = r.queue()
            r.tower.failures.add(Triple({ q: HttpRequest -> q.url.contains("/rows/") }, status, code))
            assertTrue(r.writes.send(item, r.client) is WriteOutcome.Retryable)
            assertNotNull(r.store.reader.writeItem(item.id)!!.payloadObject["generic_inbox_attempt_0"])
            r.reopen()
            assertTrue(r.writes.send(r.store.reader.writeItem(item.id)!!, r.client) is WriteOutcome.Done)
            val sent = r.mutations()
            assertEquals(2, sent.size); assertArrayEquals(sent[0].body, sent[1].body)
            assertEquals(sent[0].header(AppDataApi.PROFILE_HEADER), sent[1].header(AppDataApi.PROFILE_HEADER))
            assertTrue(r.tower.typedRequests().isEmpty())
        }
    }

}
