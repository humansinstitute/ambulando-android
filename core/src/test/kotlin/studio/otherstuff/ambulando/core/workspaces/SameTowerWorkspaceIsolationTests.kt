package studio.otherstuff.ambulando.core.workspaces

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.crypto.IdentityService
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.sample.SampleTower
import studio.otherstuff.ambulando.core.store.ChatTarget
import studio.otherstuff.ambulando.core.store.ConnectionRecord
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.WorkspaceStorePool
import studio.otherstuff.ambulando.core.store.eventCursor
import studio.otherstuff.ambulando.core.store.latestMessages
import studio.otherstuff.ambulando.core.store.outbox
import studio.otherstuff.ambulando.core.store.waitFor
import studio.otherstuff.ambulando.core.store.workspaces
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.support.makeIdentity
import studio.otherstuff.ambulando.core.support.tempDir
import studio.otherstuff.ambulando.core.sync.SyncEngine
import studio.otherstuff.ambulando.core.sync.SyncPriority
import studio.otherstuff.ambulando.core.sync.WorkspaceSync
import studio.otherstuff.ambulando.core.transport.EventChunks
import studio.otherstuff.ambulando.core.transport.EventStreamTransport
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpResponseHead
import studio.otherstuff.ambulando.core.transport.HttpTransport
import java.io.File
import java.net.URI
import java.util.Collections

/**
 * One synthetic Tower, one identity and one application namespace serving TWO workspaces (a Home and a second workspace
 * that holds copies of the same record ids, as a migrated copy would). The two share the connection but must never share a
 * partition, cache directory, queue, cursor or write. Nothing here is evidence of live Tower behaviour.
 */
class SameTowerWorkspaceIsolationTests {
    private class World(val identity: IdentityService, val tower: SampleTower) {
        /** Paths of every message POST that reached the Tower. */
        val posts = Collections.synchronizedList(ArrayList<String>())
        val http = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                if (request.method == "POST" && request.url.substringBefore('?').endsWith("/messages")) posts.add(URI(request.url).path)
                return tower.send(request)
            }
        }
        val events = object : EventStreamTransport {
            override suspend fun open(request: HttpRequest): Pair<HttpResponseHead, EventChunks> = tower.events.open(request)
        }
        val engine = SyncEngine(maxConcurrent = 4, maxPerGroup = 3)
        val catalog: LocalStore = LocalStore(tempDir())
        val pool = WorkspaceStorePool(catalog, File(tempDir(), "Workspaces"))
        val cacheRoot = tempDir()
        val runtimes = WorkspaceRuntimes(catalog, pool) { hook ->
            RuntimeEnvironment(engine, identity, http, events, null, tempDir(), tempDir(), tempDir(), null, Dispatchers.Unconfined, hook, fileCacheRoot = cacheRoot)
        }
        val catalogSync = WorkspaceSync(catalog, engine, identity, http)

        suspend fun connect(): ConnectionRecord {
            val c = catalogSync.connect(tower.origin)
            runtimes.discover(c, SyncPriority.USER, true)
            withTimeout(15_000) { engine.waitUntilIdle() }
            return c
        }

        suspend fun workspace(c: ConnectionRecord, id: String) = catalog.reader.workspaces(c.id).first { it.id == id }
        suspend fun settle() { withTimeout(20_000) { engine.waitUntilIdle() } }
    }

    private fun <T> test(block: suspend World.() -> T): T = runBlocking {
        val identity = makeIdentity()
        val tower = SampleTower(tempDir(), originUrl = "https://one.sample.invalid").also { it.prepare(TestKeys.NPUB) }
        val w = World(identity, tower)
        try { withTimeout(60_000) { w.block() } } finally { runCatching { w.runtimes.close() }; w.engine.close() }
    }

    private val home = SampleIds.STUDIO
    private val second = SampleIds.LAB

    @Test fun twoWorkspacesOfOneTowerSignerAndApplicationGetDistinctBoundariesPartitionsAndFileCaches() = test {
        val c = connect()
        val wh = workspace(c, home); val ws = workspace(c, second)
        assertEquals("the premise: same Tower, signer and application namespace", wh.appNpub, ws.appNpub)
        val bh = WorkspaceBoundary.of(c, wh); val bs = WorkspaceBoundary.of(c, ws)
        assertEquals(bh.origin, bs.origin); assertEquals(bh.signerNpub, bs.signerNpub); assertEquals(bh.appNpub, bs.appNpub)
        assertNotEquals(bh.id, bs.id)
        assertEquals("one connection groups both", bh.connectionNamespace, bs.connectionNamespace)
        val rh = runtimes.enable(c, wh); val rs = runtimes.enable(c, ws)
        assertNotEquals(rh.store.path, rs.store.path)
        assertNotEquals(rh.fileCache!!.root.path, rs.fileCache!!.root.path)
        assertFalse(rh.fileCache!!.root.path.startsWith(rs.fileCache!!.root.path + File.separator))
        assertFalse(rs.fileCache!!.root.path.startsWith(rh.fileCache!!.root.path + File.separator))
        // Each partition holds exactly its own workspace row.
        assertEquals(listOf(home), rh.store.reader.workspaces(c.id).map { it.id })
        assertEquals(listOf(second), rs.store.reader.workspaces(c.id).map { it.id })
    }

    @Test fun contentSyncedIntoOneWorkspaceNeverAppearsInTheOther() = test {
        val c = connect()
        val rh = runtimes.enable(c, workspace(c, home)); val rs = runtimes.enable(c, workspace(c, second))
        waitFor(20_000) { rh.canSend && rs.canSend }; settle()
        assertTrue(rh.store.reader.latestMessages(home, SampleIds.GENERAL, 50).isNotEmpty())
        // The same channel id read through the other workspace's partition is empty: ids are scoped by partition and workspace.
        assertTrue(rs.store.reader.latestMessages(home, SampleIds.GENERAL, 50).isEmpty())
        assertTrue(rs.store.reader.latestMessages(second, SampleIds.GENERAL, 50).isEmpty())
        assertTrue(rh.store.reader.eventCursor(c.id, second) == null)
        assertTrue(rs.store.reader.eventCursor(c.id, home) == null)
    }

    @Test fun aWriteQueuedInOneWorkspaceThenSwitchedAwayFlushesOnlyToThatWorkspace() = test {
        val c = connect()
        val wh = workspace(c, home); val ws = workspace(c, second)
        val rh = runtimes.enable(c, wh)
        waitFor(20_000) { rh.canSend }; settle()
        // Compose while the Tower is unreachable, so the message is queued in Home's outbox, then switch to the second workspace.
        tower.offline = true
        rh.outbox.send("home only", emptyList(), ChatTarget(c.id, home, SampleIds.GENERAL), c, wh)
        tower.offline = false
        runtimes.disable(rh.boundary.id)
        val rs = runtimes.enable(c, ws)
        waitFor(20_000) { rs.canSend }; settle()
        // Switching must not flush Home's queue through the second workspace's gate, and the second queue stays empty.
        assertTrue("nothing reached the Tower while Home was paused: ${posts.toList()}", posts.isEmpty())
        assertEquals(1, rh.store.reader.outbox(c.id, c.signerNpub).size)
        assertTrue(rs.store.reader.outbox(c.id, c.signerNpub).isEmpty())
        // Switching back flushes to Home's own path, exactly once, and never to the second workspace.
        runtimes.enable(c, wh)
        waitFor(20_000) { posts.size == 1 }; settle()
        assertTrue(posts.single().contains("/workspaces/$home/"))
        assertTrue(posts.none { it.contains(second) })
        waitFor(20_000) { rh.store.reader.outbox(c.id, c.signerNpub).isEmpty() }
        assertTrue(rs.store.reader.outbox(c.id, c.signerNpub).isEmpty())
    }

    @Test fun identicalChannelIdsQueuedInBothWorkspacesStayInTheirOwnQueues() = test {
        val c = connect()
        val wh = workspace(c, home); val ws = workspace(c, second)
        val rh = runtimes.enable(c, wh); val rs = runtimes.enable(c, ws)
        waitFor(20_000) { rh.canSend && rs.canSend }; settle()
        // The same channel id exists in both workspaces (as after a migrated copy); the queues never mix.
        runtimes.disable(rs.boundary.id)
        rs.outbox.send("queued in second", emptyList(), ChatTarget(c.id, second, SampleIds.GENERAL), c, ws)
        rh.outbox.send("sent from home", emptyList(), ChatTarget(c.id, home, SampleIds.GENERAL), c, wh)
        settle()
        waitFor(20_000) { rh.store.reader.outbox(c.id, c.signerNpub).isEmpty() }
        assertEquals(listOf("queued in second"), rs.store.reader.outbox(c.id, c.signerNpub).map { it.body })
        assertTrue(posts.all { it.contains("/workspaces/$home/") })
        assertTrue(rs.store.reader.latestMessages(home, SampleIds.GENERAL, 500).none { it.body == "sent from home" })
        assertTrue(rh.store.reader.latestMessages(home, SampleIds.GENERAL, 500).none { it.body == "queued in second" })
    }

    @Test fun losingAccessToOneWorkspaceLeavesTheOtherSendingAndBothCachesIntact() = test {
        val c = connect()
        val wh = workspace(c, home); val ws = workspace(c, second)
        val rh = runtimes.enable(c, wh); val rs = runtimes.enable(c, ws)
        waitFor(20_000) { rh.canSend && rs.canSend }; settle()
        tower.revokedWorkspaces = setOf(second)
        runtimes.discover(c, SyncPriority.USER, true); settle()
        assertTrue(rs.workspace.accessRemoved); assertFalse(rs.canSend)
        assertFalse(rh.workspace.accessRemoved); assertTrue(rh.canSend)
        rh.outbox.send("home still sends", emptyList(), ChatTarget(c.id, home, SampleIds.GENERAL), c, wh); settle()
        assertEquals(1, posts.size)
        assertTrue(rh.store.reader.latestMessages(home, SampleIds.GENERAL, 500).any { it.body == "home still sends" })
        // The partition of the workspace that was lost is still present and was not touched by Home's activity.
        assertTrue(File(rs.store.path).exists())
        assertTrue(rs.store.reader.outbox(c.id, c.signerNpub).isEmpty())
    }

    @Test fun pausingAndEnablingByBoundaryChangesOnlyThatWorkspaceInThePreferences() {
        val h = WorkspaceBoundary("https://one.sample.invalid", TestKeys.NPUB, "npub1app", home).id
        val s = WorkspaceBoundary("https://one.sample.invalid", TestKeys.NPUB, "npub1app", second).id
        val prefs = WorkspacePreferences().withEnabled(h, true).withEnabled(s, true)
        val paused = prefs.withEnabled(s, false)
        assertEquals(listOf(h), paused.enabled)
        assertEquals(listOf(h, s), paused.order)
        assertEquals(setOf(h), paused.withCollapsed(h, true).collapsed)
        assertEquals(WorkspaceColour.BLUE, paused.colour(s))
    }
}
