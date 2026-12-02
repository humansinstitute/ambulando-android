package studio.otherstuff.ambulando.core.sync

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.transport.*

/** Injected draft 3 only; the production source allowlist remains empty. */
class GenericFileInboxWritesTest {
    private val w = Fixtures.WORKSPACE_ID
    private val app = Fixtures.APP_NPUB
    private fun u(n: Int) = "00000000-0000-4000-8000-%012d".format(n)
    private val profile = InboxProfiles.Identity("3", "835d0fa72e64f168213251594d6dfe12c0a6b0e94b7f4a9290cda34617adadbc")
    private val selection = SourceSnapshots.Selection("file_revisions", "3", profile.checksum, "ambulando-file-revisions", 1,
        "04e5accc75afd9e7fcf88a8277ef3a3f97e0a2f5f0fc482d8f4e857c2d663b19")
    private val policy = InboxInstallation(listOf(InboxProfiles.Pair(profile, profile)), listOf(selection))
    private inner class Rig : AutoCloseable {
        val store = LocalStore(tempDir())
        val tower = FakeAppDataTower(w, app, inboxProfile2 = true, inboxIdentity = profile)
        val client = TowerClient(TowerOrigin(tower.origin), tower, runBlocking { makeIdentity() })
        val connection = runBlocking { store.writer.saveConnection(ConnectionRecord.create(TowerOrigin(tower.origin), TestKeys.NPUB, null)) }
        val file = FileRecord(w, u(1), u(2), u(3), null, null, "File", contentType = "text/plain", sizeBytes = 1, sha256 = null,
            rowVersion = 4, createdAt = "2026-12-02T00:00:00Z", updatedAt = "2026-12-02T00:00:00Z")
        suspend fun capture(activity: String = "10") {
            store.writer.upsertFiles(w, listOf(file))
            val row = buildJsonObject { put("source_role", "parent"); put("source_id", file.id); put("parent_id", file.id); put("revision", "4"); put("deleted", false) }
            FileInboxSources.commit(store, w, app, file, SourceSnapshots.Capture("head-$activity", file.id, listOf(row), activity, false), selection,
                FileInboxSources.fence(store, w), ViewStateRecord(w, ViewStateRecord.ResourceType.FILE, file.id, file.scopeId, file.channelId,
                    activity.toLong(), 10, updatedAt = file.updatedAt, inboxVersion = 7, inboxUnreadActivityVersion = 10))
        }
        suspend fun queue(): WriteItem {
            capture()
            tower.seed("file_resource_view_states", u(9), buildJsonObject {
                put("resource_type", "file"); put("resource_id", file.id); put("scope_id", u(2)); put("channel_id", u(3))
                put("viewed_activity_version", "10"); put("inbox_version", 7); put("inbox_dismissed_activity_version", JsonNull); put("inbox_unread_activity_version", "10")
            })
            return store.writer.enqueueWrite(connection, w, app, WriteIntent(WriteKind.VIEW_MARK, file.id, buildJsonObject {
                put("resources", buildJsonArray { add(buildJsonObject {
                    put("resource_type", "file"); put("resource_id", file.id); put("viewed_activity_version", "10"); put("expected_inbox_version", 7)
                    put("file_observation", FileInboxSources.fresh(store, w, file)!!)
                }) })
            }))
        }
        fun mutations() = tower.requests.filter { it.url.contains("/rows/") && it.method != "GET" }
        override fun close() { store.close() }
    }
    @Test fun actualViewClearsOverrideAtSameCursorInFilePartition() = runBlocking { Rig().use { r ->
        val queued = r.queue()
        assertTrue(GenericInboxWrites(r.store, policy).send(queued, r.client) is WriteOutcome.Done)
        val canonical = r.tower.rowsOf("file_resource_view_states").single().data
        assertEquals(JsonPrimitive("10"), canonical["viewed_activity_version"])
        assertEquals(JsonNull, canonical["inbox_unread_activity_version"])
        assertEquals(JsonPrimitive(8), canonical["inbox_version"])
        assertTrue(r.tower.rowsOf("resource_view_states").isEmpty())
        assertTrue(r.mutations().all { it.header(AppDataApi.PROFILE_HEADER) == "3" })
        assertTrue(r.tower.typedRequests().isEmpty())
    } }
    @Test fun hintBeforeFirstPlanHoldsOriginalObservedTokenAndActivity() = runBlocking { Rig().use { r ->
        val queued = r.queue()
        FileInboxSources.invalidate(r.store, w)
        assertTrue(GenericInboxWrites(r.store, policy).send(queued, r.client) is WriteOutcome.Retryable)
        assertTrue(r.mutations().isEmpty())
        assertArrayEquals(queued.payload, r.store.reader.writeItem(queued.id)!!.payload)
    } }
    @Test fun lostReplyAndHeldCapturePreserveFrozenBytesThenReplayExactProfile() = runBlocking { Rig().use { r ->
        val queued = r.queue()
        r.tower.dropNextReplyFor = { it.url.contains("/rows/") }
        try { GenericInboxWrites(r.store, policy).send(queued, r.client); fail("lost reply") } catch (_: java.io.IOException) { }
        val frozen = r.store.reader.writeItem(queued.id)!!
        FileInboxSources.invalidate(r.store, w)
        assertTrue(GenericInboxWrites(r.store, policy).send(frozen, r.client) is WriteOutcome.Retryable)
        assertArrayEquals(frozen.payload, r.store.reader.writeItem(queued.id)!!.payload)
        assertEquals(1, r.mutations().size)
        r.capture("11") // Retry the original seen activity 10; never recompute the uncertain command.
        assertTrue(GenericInboxWrites(r.store, policy).send(r.store.reader.writeItem(queued.id)!!, r.client) is WriteOutcome.Done)
        val sent = r.mutations()
        assertEquals(2, sent.size); assertArrayEquals(sent[0].body, sent[1].body); assertEquals(sent[0].url, sent[1].url)
        assertEquals("3", sent[1].header(AppDataApi.PROFILE_HEADER))
    } }
    @Test fun fileBulkHoldHasSeparateQueueGroupFromResourceReads() {
        fun intent(type: String) = WriteIntent(WriteKind.VIEW_MARK, null, buildJsonObject {
            put("resources", buildJsonArray { add(buildJsonObject { put("resource_type", type) }) })
        })
        assertNotEquals(intent("file").groupKey, intent("task").groupKey)
    }
    @Test fun invalidationDuringCanonicalReadCannotPlanOrSend() = runBlocking { Rig().use { r ->
        val queued = r.queue()
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val transport = object : HttpTransport { override suspend fun send(request: HttpRequest): HttpResponse {
            if (request.url.endsWith("/tables/file_resource_view_states/query")) { entered.complete(Unit); release.await() }
            return r.tower.send(request)
        } }
        kotlinx.coroutines.coroutineScope {
            val job = async(Dispatchers.Default) {
                GenericInboxWrites(r.store, policy).send(queued, TowerClient(TowerOrigin(r.tower.origin), transport, makeIdentity()))
            }
            entered.await(); FileInboxSources.invalidate(r.store, w); release.complete(Unit)
            assertTrue(job.await() is WriteOutcome.Retryable)
        }
        assertTrue(r.mutations().isEmpty())
        assertNull(r.store.reader.writeItem(queued.id)!!.payloadObject["generic_inbox_attempt_0"])
    } }

}
