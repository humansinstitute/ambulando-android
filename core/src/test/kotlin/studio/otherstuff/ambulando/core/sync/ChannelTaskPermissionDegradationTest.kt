package studio.otherstuff.ambulando.core.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.chat.ComposerUploadJob
import studio.otherstuff.ambulando.core.chat.ComposerUploadTransfer
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.sample.SampleTower
import studio.otherstuff.ambulando.core.store.ChatTarget
import studio.otherstuff.ambulando.core.store.ConnectionRecord
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.WorkspaceStorePool
import studio.otherstuff.ambulando.core.store.channelTasks
import studio.otherstuff.ambulando.core.store.isChannelAccessRemoved
import studio.otherstuff.ambulando.core.store.saveEventCursor
import studio.otherstuff.ambulando.core.store.upsertChannels
import studio.otherstuff.ambulando.core.store.upsertScopes
import studio.otherstuff.ambulando.core.store.upsertTasks
import studio.otherstuff.ambulando.core.store.workspaces
import studio.otherstuff.ambulando.core.support.Fixtures
import studio.otherstuff.ambulando.core.support.StubTransport
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.support.makeIdentity
import studio.otherstuff.ambulando.core.support.pathOf
import studio.otherstuff.ambulando.core.support.tempDir
import studio.otherstuff.ambulando.core.transport.ChannelRecord
import studio.otherstuff.ambulando.core.transport.ConnectionIssue
import studio.otherstuff.ambulando.core.transport.EventChunks
import studio.otherstuff.ambulando.core.transport.EventStreamTransport
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpResponseHead
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.ScopeRecord
import studio.otherstuff.ambulando.core.transport.SharedConnectionException
import studio.otherstuff.ambulando.core.transport.TaskRecord
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.WorkspaceRecord
import studio.otherstuff.ambulando.core.transport.jsonObjectOf
import studio.otherstuff.ambulando.core.workspaces.RuntimeEnvironment
import studio.otherstuff.ambulando.core.workspaces.WorkspaceRuntimes
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class ChannelTaskPermissionDegradationTest {
    private val scopeId = "00000000-0000-4000-8000-0000000000a1"
    private val restrictedChannel = "00000000-0000-4000-8000-0000000000c1"
    private val healthyChannel = "00000000-0000-4000-8000-0000000000c2"
    private val inboxChannel = "00000000-0000-4000-8000-0000000000c3"
    private val cachedTaskId = "00000000-0000-4000-8000-0000000000d1"
    private val healthyTaskId = "00000000-0000-4000-8000-0000000000d2"

    @Test fun taskList403DegradesOnlyThatChannelsTasksWithoutGlobalErrorOrBlockingOtherChannels() = runBlocking {
        val identity = makeIdentity()
        val dir = tempDir()
        val store = LocalStore(dir)
        val engine = SyncEngine()
        val w = Fixtures.WORKSPACE_ID
        val connection = ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, null)
        val workspace = WorkspaceRecord(w, Fixtures.APP_NPUB, "Synthetic", null, null, null, null, JsonObject(emptyMap()))
        var denyRestricted = true
        val restrictedHits = AtomicInteger(0)
        val inboxHits = AtomicInteger(0)
        val transport = StubTransport { request ->
            val path = pathOf(request.url)
            when {
                path.endsWith("/channels/$inboxChannel/tasks") -> {
                    inboxHits.incrementAndGet()
                    403 to mapOf("code" to "permission_denied")
                }
                path.endsWith("/channels/$restrictedChannel/tasks") -> {
                    restrictedHits.incrementAndGet()
                    if (denyRestricted) 403 to mapOf("code" to "permission_denied")
                    else 200 to mapOf(
                        "tasks" to listOf(
                            mapOf(
                                "id" to cachedTaskId, "workspace_id" to w, "channel_id" to restrictedChannel,
                                "title" to "Restored task", "state" to "open", "priority" to "normal", "row_version" to 2,
                                "created_at" to "2026-12-08T00:00:00Z", "updated_at" to "2026-12-08T00:00:01Z",
                            ),
                        ),
                    )
                }
                path.endsWith("/channels/$healthyChannel/tasks") -> 200 to mapOf(
                    "tasks" to listOf(
                        mapOf(
                            "id" to healthyTaskId, "workspace_id" to w, "channel_id" to healthyChannel,
                            "title" to "Healthy task", "state" to "open", "priority" to "normal", "row_version" to 1,
                            "created_at" to "2026-12-08T00:00:00Z", "updated_at" to "2026-12-08T00:00:00Z",
                        ),
                    ),
                )
                else -> error("Unexpected route $path")
            }
        }
        try {
            store.writer.upsertScopes(
                w,
                listOf(ScopeRecord(workspaceId = w, id = scopeId, name = "Work", kind = "project", updatedAt = "2026-12-08T00:00:00Z")),
                complete = true,
            )
            store.writer.upsertChannels(
                w, scopeId,
                listOf(
                    ChannelRecord(workspaceId = w, id = restrictedChannel, scopeId = scopeId, name = "Briefing", kind = "channel", position = 0.0, updatedAt = "2026-12-08T00:00:00Z"),
                    ChannelRecord(workspaceId = w, id = healthyChannel, scopeId = scopeId, name = "General", kind = "channel", position = 1.0, updatedAt = "2026-12-08T00:00:00Z"),
                    ChannelRecord(
                        workspaceId = w, id = inboxChannel, scopeId = scopeId, name = "Inbox", kind = "channel", position = 2.0,
                        updatedAt = "2026-12-08T00:00:00Z",
                        raw = jsonObjectOf("metadata" to jsonObjectOf("system_key" to "ambulando.inbox")),
                    ),
                ),
                complete = true,
            )
            store.writer.upsertTasks(
                w,
                listOf(
                    TaskRecord(
                        workspaceId = w, id = cachedTaskId, scopeId = scopeId, channelId = restrictedChannel,
                        title = "Cached task", description = null, state = "open", priority = "normal",
                        assignedToNpub = null, rowVersion = 1, createdAt = "2026-12-08T00:00:00Z", updatedAt = "2026-12-08T00:00:00Z",
                    ),
                ),
            )
            val sync = WorkspaceSync(store, engine, identity, transport)
            sync.refreshTasks(connection, workspace)
            withTimeout(10_000) { engine.waitUntilIdle() }

            assertTrue("403 on narrow-grant channel must not raise global error", engine.snapshot().errors.isEmpty())
            assertEquals("Inbox system channel is skipped for v4 task polling", 0, inboxHits.get())
            assertEquals(1, restrictedHits.get())
            assertFalse("channel itself must stay usable for chat/files", store.reader.isChannelAccessRemoved(w, restrictedChannel))
            assertTrue("cached task in restricted channel is flagged non-destructively", store.reader.channelTasks(w, restrictedChannel).single().accessRemoved)
            assertEquals(listOf(healthyTaskId), store.reader.channelTasks(w, healthyChannel).map { it.id })

            // Routine non-forced refresh skips the already-denied channel list without spamming Tower.
            sync.refreshTasks(connection, workspace, force = false)
            withTimeout(10_000) { engine.waitUntilIdle() }
            assertEquals(1, restrictedHits.get())

            // Forced refresh re-checks and recovers if permission is granted later.
            denyRestricted = false
            sync.refreshTasks(connection, workspace, force = true)
            withTimeout(10_000) { engine.waitUntilIdle() }
            assertEquals(2, restrictedHits.get())
            val recovered = store.reader.channelTasks(w, restrictedChannel).single()
            assertFalse(recovered.accessRemoved)
            assertEquals("Restored task", recovered.title)
        } finally {
            engine.close()
            store.close()
            dir.deleteRecursively()
        }
    }

    @Test fun eventCatchUpWithChannelTask403StillValidatesRuntimeAndAllowsUploads() = runBlocking {
        val identity = makeIdentity()
        val tower = SampleTower(tempDir(), originUrl = "https://one.sample.invalid").also { it.prepare(TestKeys.NPUB) }
        val w = SampleIds.STUDIO
        val deniedChannel = SampleIds.DESIGN
        val uploadChannel = SampleIds.GENERAL
        val http = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val path = pathOf(request.url)
                if (request.method == "GET" && path.endsWith("/channels/$deniedChannel/tasks")) {
                    return HttpResponse(403, """{"code":"permission_denied"}""".toByteArray())
                }
                if (request.method == "GET" && path.endsWith("/events")) {
                    // task_comment without parent_id forces EventPlan.Refresh.ChannelTasks(deniedChannel).
                    val body = """{"events":[{"row_version":5,"cursor":"5","workspace_id":"$w","entity_type":"task_comment","entity_id":"00000000-0000-4000-8000-0000000000f1","channel_id":"$deniedChannel","operation":"created"}],"next_cursor":"5"}"""
                    return HttpResponse(200, body.toByteArray())
                }
                return tower.send(request)
            }
        }
        val events = object : EventStreamTransport {
            override suspend fun open(request: HttpRequest): Pair<HttpResponseHead, EventChunks> = tower.events.open(request)
        }
        val engine = SyncEngine(maxConcurrent = 4, maxPerGroup = 3)
        val catalog = LocalStore(tempDir())
        val pool = WorkspaceStorePool(catalog, File(tempDir(), "Workspaces"))
        val runtimes = WorkspaceRuntimes(catalog, pool) { hook ->
            RuntimeEnvironment(engine, identity, http, events, null, tempDir(), tempDir(), tempDir(), null, Dispatchers.Unconfined, hook)
        }
        val catalogSync = WorkspaceSync(catalog, engine, identity, http)
        val stagedDir = tempDir()
        try {
            val c = catalogSync.connect(tower.origin)
            runtimes.discover(c, SyncPriority.USER, true)
            withTimeout(15_000) { engine.waitUntilIdle() }
            val studio = catalog.reader.workspaces(c.id).first { it.id == w }
            // Seed an existing event cursor so start() replays the events page with the 403 channel task refresh.
            val partition = pool.store(c, studio)
            partition.writer.saveEventCursor(c.id, w, "4")

            val runtime = runtimes.enable(c, studio)
            withTimeout(15_000) { runtime.awaitStarted(); engine.waitUntilIdle() }

            assertTrue("runtime must validate despite one channel's task-list 403", runtime.validated)
            assertTrue("write gate must open so uploads are not blocked", runtime.canSend)
            assertTrue("no global banner error from 403 channel task refresh", runtime.engine.snapshot().errors.isEmpty())

            // Verify an upload through the runtime's write-gated ComposerUploadTransfer succeeds.
            val bytes = "hello upload".toByteArray()
            val staged = File(stagedDir, "paste.txt").also { it.writeBytes(bytes) }
            val transfer = ComposerUploadTransfer(runtime.engine, identity, runtime.directTransport, null)
            val objectId = transfer.upload(
                ComposerUploadJob(
                    id = "00000000-0000-4000-8000-0000000000e1",
                    target = ChatTarget(c.id, w, uploadChannel),
                    appNpub = studio.appNpub,
                    staged = staged,
                    mimeType = "text/plain",
                    filename = "paste.txt",
                    sha256 = Sha256Hex.of(bytes),
                    prepared = null,
                    onPrepared = {},
                ),
                c,
            )
            assertTrue("upload returned storage object id", objectId.isNotBlank())
        } finally {
            runCatching { runtimes.close() }
            engine.close()
            stagedDir.deleteRecursively()
        }
    }

    @Test fun applicationDiscoveryFipsGrantFailureRunsInSchedulerWithoutThrowingToCaller() = runBlocking {
        val identity = makeIdentity()
        val tower = SampleTower(tempDir(), originUrl = "https://one.sample.invalid").also { it.prepare(TestKeys.NPUB) }
        val engine = SyncEngine(maxConcurrent = 4, maxPerGroup = 3)
        val catalog = LocalStore(tempDir())
        val pool = WorkspaceStorePool(catalog, File(tempDir(), "Workspaces"))
        val runtimes = WorkspaceRuntimes(catalog, pool) { hook ->
            RuntimeEnvironment(
                engine, identity, tower, tower.events, null, tempDir(), tempDir(), tempDir(), null, Dispatchers.Unconfined, hook,
                applicationDiscovery = {
                    throw SharedConnectionException(ConnectionIssue.GRANT, "synthetic cold-start FIPS grant unavailable")
                },
            )
        }
        val catalogSync = WorkspaceSync(catalog, engine, identity, tower)
        try {
            val c = catalogSync.connect(tower.origin)
            // Must return cleanly (scheduled on SyncEngine) rather than throwing synchronously into AppModel.init/restore().
            runtimes.discover(c, SyncPriority.VISIBLE, force = false)
            withTimeout(10_000) { engine.waitUntilIdle() }
            assertEquals(
                ConnectionIssue.GRANT.userMessage,
                engine.snapshot().errors[WorkspaceSync.discoverKey(c.id)],
            )
        } finally {
            runCatching { runtimes.close() }
            engine.close()
        }
    }
}
