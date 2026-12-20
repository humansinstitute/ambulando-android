package studio.otherstuff.ambulando.core.sync

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.transport.*

/** File controls use the same exact profile-2 CAS, durable queue and file partition as every other kind; no source history. */
class GenericFileInboxWritesTest {
    private val w = Fixtures.WORKSPACE_ID
    private val app = Fixtures.APP_NPUB
    private fun u(n: Int) = "00000000-0000-4000-8000-%012d".format(n)
    private inner class Rig : AutoCloseable {
        val store = LocalStore(tempDir())
        val tower = FakeAppDataTower(w, app, inboxProfile2 = true)
        val client = TowerClient(TowerOrigin(tower.origin), tower, runBlocking { makeIdentity() })
        val connection = runBlocking { store.writer.saveConnection(ConnectionRecord.create(TowerOrigin(tower.origin), TestKeys.NPUB, null)) }
        val file = FileRecord(w, u(1), u(2), u(3), null, null, "File", contentType = "text/plain", sizeBytes = 1, sha256 = null,
            rowVersion = 4, createdAt = "2026-12-02T00:00:00Z", updatedAt = "2026-12-02T00:00:00Z")
        suspend fun state(stored: Boolean = true) {
            if (stored) store.writer.upsertFiles(w, listOf(file))
            store.writer.upsertViewStates(w, listOf(ViewStateRecord(w, ViewStateRecord.ResourceType.FILE, file.id, file.scopeId, file.channelId,
                10, 10, updatedAt = file.updatedAt, inboxVersion = 7, inboxUnreadActivityVersion = 10)))
            tower.seed("file_resource_view_states", u(9), buildJsonObject {
                put("resource_type", "file"); put("resource_id", file.id); put("scope_id", u(2)); put("channel_id", u(3))
                put("viewed_activity_version", "10"); put("inbox_version", 7); put("inbox_dismissed_activity_version", JsonNull); put("inbox_unread_activity_version", "10")
            })
        }
        suspend fun view(): WriteItem = store.writer.enqueueWrite(connection, w, app, WriteIntent(WriteKind.VIEW_MARK, file.id, buildJsonObject {
            put("resources", buildJsonArray { add(buildJsonObject {
                put("resource_type", "file"); put("resource_id", file.id); put("viewed_activity_version", "10"); put("expected_inbox_version", 7)
            }) })
        }))
        suspend fun dismiss(): WriteItem = store.writer.enqueueWrite(connection, w, app, WriteIntent(WriteKind.INBOX_STATE, file.id, buildJsonObject {
            put("resource_type", "file"); put("resource_id", file.id); put("activity_version", "10"); put("expected_inbox_version", 7)
            put("dismissed_activity_version", "10")
        }))
        fun mutations() = tower.requests.filter { it.url.contains("/rows/") && it.method != "GET" }
        override fun close() { store.close() }
    }

    @Test fun actualViewClearsOverrideAtSameCursorInFilePartition() = runBlocking { Rig().use { r ->
        r.state()
        assertTrue(GenericInboxWrites(r.store).send(r.view(), r.client) is WriteOutcome.Done)
        val canonical = r.tower.rowsOf("file_resource_view_states").single().data
        assertEquals(JsonPrimitive("10"), canonical["viewed_activity_version"])
        assertEquals(JsonNull, canonical["inbox_unread_activity_version"])
        assertEquals(JsonPrimitive(8), canonical["inbox_version"])
        assertTrue(r.tower.rowsOf("resource_view_states").isEmpty())
        assertTrue(r.mutations().all { it.header(AppDataApi.PROFILE_HEADER) == "2" })
        assertTrue(r.tower.typedRequests().isEmpty())
    } }

    @Test fun dismissRecordsTheObservedSourceActivityInTheFilePartition() = runBlocking { Rig().use { r ->
        r.state()
        assertTrue(GenericInboxWrites(r.store).send(r.dismiss(), r.client) is WriteOutcome.Done)
        val canonical = r.tower.rowsOf("file_resource_view_states").single().data
        assertEquals(JsonPrimitive("10"), canonical["inbox_dismissed_activity_version"])
        assertTrue(r.tower.rowsOf("resource_view_states").isEmpty())
        assertTrue(r.tower.typedRequests().isEmpty())
    } }

    @Test fun anUnavailableSourceFileHoldsTheExactRequestUntilAccessReturns() = runBlocking { Rig().use { r ->
        r.state(stored = false)
        val item = r.dismiss()
        val held = GenericInboxWrites(r.store).send(item, r.client)
        assertTrue(held is WriteOutcome.Retryable && held.code == "file_source_held")
        assertTrue(r.mutations().isEmpty())
        r.store.writer.upsertFiles(w, listOf(r.file))
        assertTrue(GenericInboxWrites(r.store).send(r.store.reader.writeItem(item.id)!!, r.client) is WriteOutcome.Done)
        assertEquals(1, r.mutations().size)
    } }

    @Test fun theFileTokenIsTheRecordRowVersionNotTheSourceActivityAndANewRevisionResurfaces() = runBlocking { Rig().use { r ->
        r.state() // source projection activity 10, file row_version 4
        val shown = r.store.reader.viewState(w, ViewStateRecord.ResourceType.FILE, r.file.id)!!
        assertEquals(4L, shown.activityVersion); assertEquals(4L, shown.attentionActivityVersion)
        val dismissItem = r.store.writer.enqueueWrite(r.connection, w, app, WriteIntent(WriteKind.INBOX_STATE, r.file.id, buildJsonObject {
            put("resource_type", "file"); put("resource_id", r.file.id); put("activity_version", shown.activityVersion.toString())
            put("expected_inbox_version", shown.inboxVersion!!); put("dismissed_activity_version", shown.activityVersion)
        }))
        r.store.writer.applyInboxLocally(w, ViewStateRecord.ResourceType.FILE, r.file.id, InboxChange.Dismiss(shown.activityVersion), shown.activityVersion, shown.inboxVersion)
        assertTrue(r.store.reader.viewState(w, ViewStateRecord.ResourceType.FILE, r.file.id)!!.inboxDismissed)
        assertTrue(GenericInboxWrites(r.store).send(dismissItem, r.client) is WriteOutcome.Done)
        assertEquals(JsonPrimitive("4"), r.tower.rowsOf("file_resource_view_states").single().data["inbox_dismissed_activity_version"])
        // Comment-only source activity moves the projection but not the file record: the card stays dismissed.
        r.store.writer.upsertViewStates(w, listOf(ViewStateRecord(w, ViewStateRecord.ResourceType.FILE, r.file.id, r.file.scopeId, r.file.channelId,
            11, 4, 11, updatedAt = r.file.updatedAt, inboxVersion = 9, inboxDismissedActivityVersion = 4, inboxDismissed = true)), authoritative = true)
        val afterComment = r.store.reader.viewState(w, ViewStateRecord.ResourceType.FILE, r.file.id)!!
        assertEquals(4L, afterComment.activityVersion); assertTrue(afterComment.inboxDismissed); assertFalse(afterComment.inboxUnread)
        // A new revision raises the record's row_version and resurfaces it.
        r.store.writer.upsertFiles(w, listOf(r.file.copy(rowVersion = 5, updatedAt = "2026-12-02T01:00:00Z", raw = buildJsonObject { put("row_version", 5) })))
        val edited = r.store.reader.viewState(w, ViewStateRecord.ResourceType.FILE, r.file.id)!!
        assertEquals(5L, edited.activityVersion); assertFalse(edited.inboxDismissed)
        // A read position written under an older, larger projection token (10 > 5) still hides unread; the data is kept, only newer revisions pass it.
        assertFalse(edited.inboxUnread)
    } }

    @Test fun aSeededFileStateReadsAtItsRowVersionAndANewRevisionMakesItUnreadAgain() = runBlocking { Rig().use { r ->
        r.store.writer.upsertFiles(w, listOf(r.file)) // no source projection and no private row exist
        val seeded = r.store.reader.viewState(w, ViewStateRecord.ResourceType.FILE, r.file.id)!!
        assertEquals(4L, seeded.activityVersion); assertEquals(0L, seeded.inboxVersion); assertTrue(seeded.supportsInbox); assertTrue(seeded.inboxUnread)
        r.store.writer.markViewedLocally(w, listOf(ViewedResource(ViewStateRecord.ResourceType.FILE, r.file.id, seeded.activityVersion)))
        assertFalse(r.store.reader.viewState(w, ViewStateRecord.ResourceType.FILE, r.file.id)!!.inboxUnread)
        r.store.writer.upsertFiles(w, listOf(r.file.copy(rowVersion = 5, updatedAt = "2026-12-02T01:00:00Z", raw = buildJsonObject { put("row_version", 5) })))
        assertTrue(r.store.reader.viewState(w, ViewStateRecord.ResourceType.FILE, r.file.id)!!.inboxUnread)
    } }

    @Test fun liveAndOrdinaryGenericSnapshotsKeepFilePositionsAndRepairMissingSeeds() = runBlocking { Rig().use { r ->
        val boundary = studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary(r.tower.origin, TestKeys.NPUB, app, w)
        val caps = AppDataCapabilities(boundary)
        caps.resolve(TowerAPI(r.client), force = true)
        assertEquals(AppDataRoute.GENERIC, caps.route(AppDataFamily.RESOURCE_VIEW_STATE, w, app))
        val source = StubTransport { 200 to mapOf("states" to emptyList<Any>()) }
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse =
                if (pathOf(request.url).endsWith("/resource-view-states")) source.send(request) else r.tower.send(request)
        }
        val workspace = WorkspaceRecord(w, app, "Synthetic", null, null, null, null, JsonObject(emptyMap()))
        val engine = SyncEngine()
        try {
            val sync = WorkspaceSync(r.store, engine, makeIdentity(), transport, appData = caps)
            val files = (1..75).map { r.file.copy(id = u(it)) }
            r.store.writer.upsertFiles(w, files)
            r.store.writer.markViewedLocally(w, listOf(ViewedResource(ViewStateRecord.ResourceType.FILE, r.file.id, 4)))
            r.store.writer.upsertViewStates(w, listOf(ViewStateRecord(w, ViewStateRecord.ResourceType.TASK,
                u(100), u(2), u(3), 1, 0, updatedAt = r.file.updatedAt)))
            sync.applyEvents(listOf(TowerEvent(1, "1", w, "resource_view_state", null, "updated")), r.connection, workspace)
            assertEquals(1, source.recorded.size)
            val positions = r.store.reader.viewStates(w)
            assertEquals(files.map { it.id }.toSet(), positions.map { it.resourceId }.toSet())
            assertEquals(74, positions.count { it.inboxUnread })
            assertFalse(positions.single { it.resourceId == r.file.id }.inboxUnread)
            sync.refreshInbox(r.connection, workspace, force = true)
            engine.waitUntilIdle()
            assertEquals(2, source.recorded.size)
            assertEquals(positions.toSet(), r.store.reader.viewStates(w).toSet())
            // Reproduce a pre-upgrade complete replacement, then repair without listing files again.
            r.store.writer.upsertViewStates(w, emptyList(), complete = true)
            assertTrue(r.store.reader.viewStates(w).isEmpty())
            sync.applyEvents(listOf(TowerEvent(2, "2", w, "resource_view_state", null, "updated")), r.connection, workspace)
            assertEquals(75, r.store.reader.viewStates(w).count { it.inboxUnread })
        } finally { engine.close() }
    } }

    @Test fun movedFileUsesCurrentChannelAndRejectsOldDeckQueueEntry() = runBlocking { Rig().use { r ->
        r.store.writer.upsertFiles(w, listOf(r.file))
        val original = r.store.reader.viewStates(w).single()
        val item = r.store.writer.enqueueWrite(r.connection, w, app, WriteIntent(WriteKind.VIEW_MARK, r.file.id, buildJsonObject {
            put("deck_bulk", true); put("channel_id", r.file.channelId)
            put("resources", buildJsonArray { add(buildJsonObject {
                put("resource_type", "file"); put("resource_id", r.file.id); put("viewed_activity_version", "4"); put("expected_inbox_version", 0)
            }) })
        }))
        val moved = r.file.copy(scopeId = u(20), channelId = u(30), rowVersion = 5, raw = buildJsonObject { put("channel_id", u(30)); put("row_version", 5) })
        r.store.writer.upsertFiles(w, listOf(moved))
        r.store.writer.upsertFiles(w, listOf(r.file))
        r.store.writer.upsertViewStates(w, listOf(original.copy(rowVersion = 8, viewedActivityVersion = 4, inboxVersion = 3)))
        val current = r.store.reader.viewStates(w).single()
        assertEquals(moved.scopeId, current.scopeId)
        assertEquals(moved.channelId, current.channelId)
        assertEquals(5L, current.activityVersion)
        assertEquals(3L, current.inboxVersion)
        assertTrue(current.inboxUnread)
        val engine = SyncEngine()
        try {
            val sender = WriteSender(r.store, engine, makeIdentity(), r.tower, tempDir())
            sender.drain(r.connection)
            assertEquals(WriteState.CONFLICT, r.store.reader.writeItem(item.id)?.state)
            assertTrue(r.mutations().isEmpty())
        } finally { engine.close() }
    } }
}
