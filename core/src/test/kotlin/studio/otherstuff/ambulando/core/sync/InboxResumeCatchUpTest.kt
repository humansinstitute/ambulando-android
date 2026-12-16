package studio.otherstuff.ambulando.core.sync

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.transport.*
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground resume and network return re-read the viewer's read/unread state, because another device's change may never
 * arrive as a live `resource_view_state` hint. The catch-up must not wait out a stale failure backoff, must keep reads and
 * Mark unread made on this phone that the server has not confirmed yet, and must leave cached state intact while offline.
 */
class InboxResumeCatchUpTest {
    private val w = Fixtures.WORKSPACE_ID
    private val readThread = Fixtures.newId()
    private val unreadThread = Fixtures.newId()

    private fun state(id: String, activity: Long, viewed: Long, inboxVersion: Long, unreadOverride: Long? = null) =
        ViewStateRecord(w, ViewStateRecord.ResourceType.THREAD, id, Fixtures.SCOPE_A, null, activity, viewed,
            updatedAt = "2026-12-16T00:00:00Z", inboxVersion = inboxVersion, inboxUnreadActivityVersion = unreadOverride)

    private fun wire(id: String, activity: Long, viewed: Long, inboxVersion: Long, unreadOverride: Long? = null) = mapOf(
        "workspace_id" to w, "resource_type" to "thread", "resource_id" to id, "scope_id" to Fixtures.SCOPE_A,
        "activity_version" to activity, "viewed_activity_version" to viewed, "row_version" to inboxVersion,
        "inbox_version" to inboxVersion, "inbox_unread_activity_version" to unreadOverride, "inbox_dismissed" to false,
    )

    private class Harness(val store: LocalStore, val engine: SyncEngine, val sync: WorkspaceSync, val dir: java.io.File) {
        val connection = ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, null)
        val workspace = WorkspaceRecord(Fixtures.WORKSPACE_ID, TestKeys.NPUB, "Synthetic", null, null, null, null, kotlinx.serialization.json.JsonObject(emptyMap()))
        suspend fun close() { engine.cancelAll(); engine.close(); store.close(); dir.deleteRecursively() }
    }

    private suspend fun harness(transport: StubTransport, retryDelay: (Int) -> Long, unlocked: Boolean = true): Harness {
        val dir = tempDir()
        val store = LocalStore(dir)
        val engine = SyncEngine(retryDelay = retryDelay)
        return Harness(store, engine, WorkspaceSync(store, engine, makeIdentity(unlocked = unlocked), transport), dir)
    }

    private fun StubTransport.listings() = recorded.count { java.net.URI(it.url).path.endsWith("/resource-view-states") }

    private suspend fun Harness.byId() = store.reader.viewStates(w).associateBy { it.resourceId }

    @Test fun resumeReadsPastStaleBackoffAndShowsOtherDeviceReadAndMarkUnread() = runBlocking {
        var server: Pair<Int, Any?> = 500 to mapOf("error" to "unavailable")
        val reads = AtomicInteger()
        val transport = StubTransport { request ->
            if (!java.net.URI(request.url).path.endsWith("/resource-view-states")) error("unexpected ${request.url}")
            reads.incrementAndGet(); server
        }
        val h = harness(transport, retryDelay = { 600_000 })
        try {
            h.store.writer.upsertViewStates(w, listOf(state(readThread, 3, 1, 4), state(unreadThread, 2, 2, 1)), complete = true)
            // An earlier refresh failed, leaving a ten-minute backoff on the inbox read.
            h.sync.refreshInbox(h.connection, h.workspace)
            withTimeout(3000) { while (h.engine.failureCount(WorkspaceSync.inboxKey(w)) == 0) delay(5) }
            // Meanwhile the Mac read one conversation and marked the other unread, without a live hint reaching this phone.
            server = 200 to mapOf("states" to listOf(wire(readThread, 3, 3, 5), wire(unreadThread, 2, 2, 2, unreadOverride = 2)))
            // An ordinary refresh waits out the backoff, so the inbox stays stale.
            h.sync.refreshInbox(h.connection, h.workspace)
            delay(200)
            assertTrue(h.byId().getValue(readThread).inboxUnread)
            assertFalse(h.byId().getValue(unreadThread).inboxUnread)

            h.sync.catchUpInboxAfterResume(h.connection, h.workspace, visible = true)
            withTimeout(3000) { while (h.byId().getValue(readThread).inboxUnread) delay(5) }
            val after = h.byId()
            assertFalse("read on the other device shows read here", after.getValue(readThread).inboxUnread)
            assertTrue("marked unread on the other device shows unread here", after.getValue(unreadThread).inboxUnread)
            assertEquals(0, h.engine.failureCount(WorkspaceSync.inboxKey(w)))
        } finally { h.close() }
    }

    @Test fun resumeKeepsUnconfirmedLocalReadAndMarkUnread() = runBlocking {
        val transport = StubTransport {
            // The server has not yet received this phone's read or Mark unread.
            200 to mapOf("states" to listOf(wire(readThread, 3, 1, 4), wire(unreadThread, 2, 2, 1)))
        }
        val h = harness(transport, retryDelay = { 1 })
        try {
            h.store.writer.upsertViewStates(w, listOf(state(readThread, 3, 1, 4), state(unreadThread, 2, 2, 1)), complete = true)
            h.store.writer.markViewedLocally(w, listOf(ViewedResource(ViewStateRecord.ResourceType.THREAD, readThread, 3)))
            h.store.writer.applyInboxLocally(w, ViewStateRecord.ResourceType.THREAD, unreadThread, InboxChange.MarkUnread)

            h.sync.catchUpInboxAfterResume(h.connection, h.workspace, visible = true)
            withTimeout(3000) { h.engine.waitUntilIdle() }
            assertEquals(1, transport.listings())
            val after = h.byId()
            assertFalse("a pending local read is not undone by an older snapshot", after.getValue(readThread).inboxUnread)
            val marked = after.getValue(unreadThread)
            assertTrue("a pending Mark unread is not undone by an older snapshot", marked.inboxUnread)
            assertTrue(marked.inboxLocal)
            assertEquals(2L, marked.inboxVersion)
        } finally { h.close() }
    }

    @Test fun offlineResumeKeepsCachedStateAndReconnectCatchesUp() = runBlocking {
        var online = false
        val transport = StubTransport {
            if (!online) throw SocketTimeoutException()
            200 to mapOf("states" to listOf(wire(readThread, 3, 3, 5), wire(unreadThread, 2, 2, 1)))
        }
        val h = harness(transport, retryDelay = { 1 })
        try {
            val cached = listOf(state(readThread, 3, 1, 4), state(unreadThread, 2, 2, 1))
            h.store.writer.upsertViewStates(w, cached, complete = true)
            h.sync.catchUpInboxAfterResume(h.connection, h.workspace, visible = true, nowMillis = 1_000)
            withTimeout(3000) { h.engine.waitUntilIdle() }
            assertEquals(cached.toSet(), h.store.reader.viewStates(w).toSet())
            assertTrue(h.engine.failureCount(WorkspaceSync.inboxKey(w)) > 0)

            // The network returns within the spacing window: a failed catch-up is never suppressed.
            online = true
            h.sync.catchUpInboxAfterResume(h.connection, h.workspace, visible = true, nowMillis = 1_500)
            withTimeout(3000) { h.engine.waitUntilIdle() }
            assertFalse(h.byId().getValue(readThread).inboxUnread)
            assertEquals(0, h.engine.failureCount(WorkspaceSync.inboxKey(w)))
        } finally { h.close() }
    }

    @Test fun repeatedResumeSignalsShareOneReadUntilTheSpacingPasses() = runBlocking {
        val transport = StubTransport { 200 to mapOf("states" to listOf(wire(readThread, 3, 1, 4))) }
        val h = harness(transport, retryDelay = { 1 })
        try {
            // Foreground start and the immediate network callback arrive together.
            h.sync.catchUpInboxAfterResume(h.connection, h.workspace, visible = true, nowMillis = 10_000)
            h.sync.catchUpInboxAfterResume(h.connection, h.workspace, visible = false, nowMillis = 10_750)
            withTimeout(3000) { h.engine.waitUntilIdle() }
            assertEquals(1, transport.listings())
            h.sync.catchUpInboxAfterResume(h.connection, h.workspace, visible = true, nowMillis = 10_000 + WorkspaceSync.INBOX_RESUME_SPACING_MILLIS)
            withTimeout(3000) { h.engine.waitUntilIdle() }
            assertEquals(2, transport.listings())
        } finally { h.close() }
    }

    @Test fun resumeSkipsWorkspaceWhoseAccessWasRemoved() = runBlocking {
        val transport = StubTransport { error("no read for a removed workspace") }
        val h = harness(transport, retryDelay = { 1 })
        try {
            h.sync.catchUpInboxAfterResume(h.connection, h.workspace.copy(accessRemoved = true), visible = true)
            withTimeout(3000) { h.engine.waitUntilIdle() }
            assertTrue(transport.recorded.isEmpty())
        } finally { h.close() }
    }

    @Test fun resumeSkipsLockedIdentity() = runBlocking {
        val transport = StubTransport { error("no read while the identity cannot read") }
        val h = harness(transport, retryDelay = { 1 }, unlocked = false)
        try {
            h.sync.catchUpInboxAfterResume(h.connection, h.workspace, visible = true)
            withTimeout(3000) { h.engine.waitUntilIdle() }
            assertTrue(transport.recorded.isEmpty())
            assertTrue(h.engine.snapshot().errors.isEmpty())
        } finally { h.close() }
    }
}
