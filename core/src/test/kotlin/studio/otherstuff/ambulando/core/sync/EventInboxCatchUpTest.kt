package studio.otherstuff.ambulando.core.sync

import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.transport.*

/** Exercises the foreground-resume poll, including its durable cursor and paginated inbox reads. */
class EventInboxCatchUpTest {
    @Test fun oneInboxSnapshotForMultipleEventPages() = runBlocking {
        val identity = makeIdentity()
        val directory = tempDir()
        val store = LocalStore(directory)
        val engine = SyncEngine()
        val w = Fixtures.WORKSPACE_ID
        val connection = ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, null)
        val workspace = WorkspaceRecord(w, TestKeys.NPUB, "Synthetic", null, null, null, null, JsonObject(emptyMap()))
        var inboxRequests = 0
        val transport = StubTransport { request ->
            when {
                pathOf(request.url).endsWith("/events") -> {
                    val start = queryOf(request.url)["cursor"]!!.toInt()
                    val count = if (start < 400) 200 else 1
                    200 to mapOf("events" to (start + 1..start + count).map { n ->
                        mapOf("row_version" to n, "cursor" to "$n", "workspace_id" to w,
                            "entity_type" to if (n == start + 1) "resource_view_state" else "unsupported_fixture",
                            "operation" to "updated")
                    }, "next_cursor" to "${start + count}")
                }
                pathOf(request.url).endsWith("/resource-view-states") -> {
                    inboxRequests++
                    val page = queryOf(request.url)["cursor"]?.toInt() ?: 0
                    200 to mapOf("states" to listOf(mapOf("workspace_id" to w, "resource_type" to "thread",
                        "resource_id" to Fixtures.CHANNEL_1, "activity_version" to 3)),
                        "next_cursor" to if (page < 22) "${page + 1}" else null)
                }
                else -> error("Unexpected route ${pathOf(request.url)}")
            }
        }
        try {
            store.writer.saveEventCursor(connection.id, w, "0")
            val sync = WorkspaceSync(store, engine, identity, transport)
            val start = System.nanoTime()
            val result = sync.pollEvents(connection, workspace, 10)
            println("Event inbox catch-up: pages=${result.pages} events=${result.events} inboxRequests=$inboxRequests elapsedMs=${(System.nanoTime()-start)/1e6}")
            assertTrue(result.complete)
            assertEquals("401", store.reader.eventCursor(connection.id, w))
            assertEquals(3L, store.reader.viewStates(w).single().activityVersion)
            assertEquals("One complete snapshot per bounded poll, independent of event page count", 23, inboxRequests)
        } finally { engine.close(); store.close(); directory.deleteRecursively() }
    }

    private class ReplayFixture(val store: LocalStore) {
        val w = Fixtures.WORKSPACE_ID
        val messageId = Fixtures.WORKSPACE_ID_2
        val connection = ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, null)
        val workspace = WorkspaceRecord(w, TestKeys.NPUB, "Synthetic", null, null, null, null, JsonObject(emptyMap()))
        var inboxFailure: Int? = null
        var eventFailure = false
        var cancelInbox = false
        val inboxEntered = CompletableDeferred<Unit>()
        var messageFailure = false
        var allowReseed = false
        var rejectLaterCursor = false
        var includeHint = true
        var deleteMessage = false
        var hintOperation = "updated"
        var foreignTrailingHint = false
        var inboxRequests = 0
        val eventStarts = mutableListOf<String>()
        fun event(n: Int, type: String) = mapOf("row_version" to n, "cursor" to "$n", "workspace_id" to w,
            "entity_type" to type, "entity_id" to messageId, "channel_id" to Fixtures.CHANNEL_1,
            "operation" to if (type == "resource_view_state") hintOperation else if (type == "message" && deleteMessage) "deleted" else "updated")
        private val stub = StubTransport { request ->
            when {
                pathOf(request.url).endsWith("/events") -> {
                    val from = queryOf(request.url)["cursor"]!!
                    eventStarts += from
                    if (from == "200" && rejectLaterCursor) return@StubTransport 400 to mapOf("error" to "synthetic expired cursor")
                    if (from == "200" && eventFailure) throw java.net.SocketTimeoutException("synthetic later event page")
                    200 to when (from) {
                        "0" -> mapOf("events" to (1..200).map {
                            if (it == 200 && foreignTrailingHint) event(it, "resource_view_state") + ("workspace_id" to Fixtures.WORKSPACE_ID_2)
                            else event(it, if (it == 1 && includeHint) "resource_view_state" else "unsupported_fixture")
                        }, "next_cursor" to "200")
                        "200" -> mapOf("events" to listOf(event(201, "message")), "next_cursor" to "201")
                        else -> mapOf("events" to listOf(event(202, "resource_view_state")), "next_cursor" to "202")
                    }
                }
                pathOf(request.url).endsWith("/messages/$messageId") -> if (messageFailure) 500 to mapOf("error" to "synthetic message failure")
                    else 200 to mapOf("message" to Fixtures.message(messageId, body = "Unrelated update survives"))
                pathOf(request.url).endsWith("/sync") -> if (allowReseed) 200 to mapOf("through_cursor" to "head")
                    else throw java.net.SocketTimeoutException("synthetic reseed boundary")
                pathOf(request.url).endsWith("/resource-view-states") -> {
                    inboxRequests++
                    val later = queryOf(request.url).containsKey("cursor")
                    if (later && inboxFailure != null) inboxFailure!! to mapOf("error" to mapOf("code" to "synthetic_refusal"))
                    else 200 to mapOf("states" to listOf(mapOf("workspace_id" to w, "resource_type" to "thread",
                        "resource_id" to messageId, "activity_version" to 5)), "next_cursor" to if (later) null else "inbox2")
                }
                else -> error("Unexpected route ${pathOf(request.url)}")
            }
        }
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                if (cancelInbox && pathOf(request.url).endsWith("/resource-view-states") && queryOf(request.url).containsKey("cursor")) {
                    inboxEntered.complete(Unit)
                    awaitCancellation()
                }
                return stub.send(request)
            }
        }
        val queuedReads = mutableMapOf<String, SyncEngine.Work>()
    }

    private suspend fun replayFixture(block: suspend ReplayFixture.(WorkspaceSync) -> Unit) {
        val identity = makeIdentity()
        val directory = tempDir()
        val store = LocalStore(directory)
        val engine = SyncEngine()
        try {
            val f = ReplayFixture(store)
            store.writer.saveEventCursor(f.connection.id, f.w, "0")
            store.writer.upsertViewStates(f.w, listOf(ViewStateRecord(f.w, ViewStateRecord.ResourceType.TASK,
                Fixtures.CHANNEL_2, null, null, 2, 0, updatedAt = "2026-01-01T00:00:00Z")), complete = true)
            val scheduler = object : SyncScheduler by engine {
                override suspend fun enqueueRead(key: String, priority: SyncPriority, force: Boolean, delayMillis: Long?, work: SyncEngine.Work) {
                    f.queuedReads[key] = work
                }
            }
            f.block(WorkspaceSync(store, scheduler, identity, f.transport))
        } finally { engine.close(); store.close(); directory.deleteRecursively() }
    }

    @Test fun inboxRefusalsKeepSnapshotAndCursorReplayableWithoutLosingOtherUpdates() = runBlocking {
        for (status in listOf(400, 401, 403, 404, 500)) replayFixture { sync ->
            inboxFailure = status
            try { sync.pollEvents(connection, workspace, 10); fail("Expected $status") }
            catch (e: TowerError.Http) { assertEquals(status, e.status) }
            assertEquals("0", store.reader.eventCursor(connection.id, w))
            assertEquals("Unrelated update survives", store.reader.message(w, messageId)?.body)
            assertEquals(Fixtures.CHANNEL_2, store.reader.viewStates(w).single().resourceId)
            inboxFailure = null
            assertTrue(sync.pollEvents(connection, workspace, 10).complete)
            assertEquals(listOf("0", "200", "0", "200"), eventStarts)
            assertEquals("201", store.reader.eventCursor(connection.id, w))
            assertEquals(messageId, store.reader.viewStates(w).single().resourceId)
            // A later poll still refreshes new hints; the coalescing lifetime is exactly one poll.
            assertTrue(sync.pollEvents(connection, workspace, 10).complete)
            assertEquals(6, inboxRequests)
        }
    }

    @Test fun failedLaterEventPageReplaysDeferredHint() = runBlocking { replayFixture { sync ->
        eventFailure = true
        try { sync.pollEvents(connection, workspace, 10); fail("Expected timeout") }
        catch (_: java.net.SocketTimeoutException) { }
        assertEquals("0", store.reader.eventCursor(connection.id, w))
        assertEquals(0, inboxRequests)
        eventFailure = false
        assertTrue(sync.pollEvents(connection, workspace, 10).complete)
        assertEquals("201", store.reader.eventCursor(connection.id, w))
        assertEquals(2, inboxRequests)
    } }

    @Test fun cancellationDuringSnapshotNeverAcknowledgesHint() = runBlocking { replayFixture { sync ->
        cancelInbox = true
        coroutineScope {
            val poll = launch { sync.pollEvents(connection, workspace, 10) }
            withTimeout(3000) { inboxEntered.await() }
            poll.cancelAndJoin()
            assertTrue(poll.isCancelled)
        }
        assertEquals("0", store.reader.eventCursor(connection.id, w))
        assertEquals(Fixtures.CHANNEL_2, store.reader.viewStates(w).single().resourceId)
    } }

    @Test fun otherMaterializationFailureNeverAcknowledgesDeferredInbox() = runBlocking { replayFixture { sync ->
        messageFailure = true
        try { sync.pollEvents(connection, workspace, 10); fail("Expected message failure") }
        catch (e: TowerError.Http) { assertEquals(500, e.status) }
        assertEquals("0", store.reader.eventCursor(connection.id, w))
        assertEquals(0, inboxRequests)
        messageFailure = false
        assertTrue(sync.pollEvents(connection, workspace, 10).complete)
        assertEquals("Unrelated update survives", store.reader.message(w, messageId)?.body)
        assertEquals("201", store.reader.eventCursor(connection.id, w))
    } }

    @Test fun failedGapRecoveryDoesNotAcknowledgeDeferredInbox() = runBlocking { replayFixture { sync ->
        try { sync.pollEvents(connection, workspace, 1); fail("Expected reseed boundary") }
        catch (_: java.net.SocketTimeoutException) { }
        assertEquals(0, inboxRequests)
        assertEquals(Fixtures.CHANNEL_2, store.reader.viewStates(w).single().resourceId)
        assertEquals("0", store.reader.eventCursor(connection.id, w))
    } }

    @Test fun budgetAndRejectedCursorRecoveryScheduleExactlyOneRetryingInboxRead() = runBlocking {
        for (rejected in listOf(false, true)) replayFixture { sync ->
            allowReseed = true
            rejectLaterCursor = rejected
            val result = sync.pollEvents(connection, workspace, if (rejected) 10 else 1)
            assertTrue(result.gapRecovered)
            assertEquals("head", store.reader.eventCursor(connection.id, w))
            assertEquals("No redundant pre-reseed snapshot", 0, inboxRequests)
            val inbox = queuedReads[WorkspaceSync.inboxKey(w)] ?: error("Recovery must schedule the inbox")
            inbox.run()
            assertEquals(2, inboxRequests)
            assertEquals(messageId, store.reader.viewStates(w).single().resourceId)
        }
    }

    @Test fun pollsWithoutInboxHintsKeepPerPageProgress() = runBlocking { replayFixture { sync ->
        includeHint = false
        eventFailure = true
        try { sync.pollEvents(connection, workspace, 10); fail("Expected timeout") }
        catch (_: java.net.SocketTimeoutException) { }
        assertEquals("200", store.reader.eventCursor(connection.id, w))
        assertEquals(0, inboxRequests)
    } }

    @Test fun deletedInboxHintsStillRefreshAndOtherRecordTombstonesStillApply() = runBlocking { replayFixture { sync ->
        hintOperation = "deleted"
        deleteMessage = true
        store.writer.upsertMessages(listOf(MessageRecord.parse(Fixtures.obj(Fixtures.message(messageId, body = "Old cached body")))))
        assertTrue(sync.pollEvents(connection, workspace, 10).complete)
        assertNull(store.reader.message(w, messageId))
        assertEquals(messageId, store.reader.viewStates(w).single().resourceId)
        assertEquals(2, inboxRequests)
        assertEquals("201", store.reader.eventCursor(connection.id, w))
    } }

    @Test fun mixedWorkspacePageIsRejectedBeforeAnyHintOrCursorIsAccepted() = runBlocking { replayFixture { sync ->
        foreignTrailingHint = true
        try { sync.pollEvents(connection, workspace, 10); fail("Expected workspace validation failure") }
        catch (_: TowerError.Malformed) { }
        assertEquals("0", store.reader.eventCursor(connection.id, w))
        assertEquals(0, inboxRequests)
        assertEquals(Fixtures.CHANNEL_2, store.reader.viewStates(w).single().resourceId)
    } }
}
