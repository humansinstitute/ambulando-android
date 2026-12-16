package studio.otherstuff.ambulando.core.workspaces

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.AppDataFamily
import studio.otherstuff.ambulando.core.appdata.AppDataRoute
import studio.otherstuff.ambulando.core.crypto.IdentityService
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.sample.SampleTower
import studio.otherstuff.ambulando.core.store.ConnectionRecord
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.WorkspaceStorePool
import studio.otherstuff.ambulando.core.store.WriteIntent
import studio.otherstuff.ambulando.core.store.WriteKind
import studio.otherstuff.ambulando.core.store.ChatTarget
import studio.otherstuff.ambulando.core.store.sentMessage
import studio.otherstuff.ambulando.core.store.pin
import studio.otherstuff.ambulando.core.store.waitFor
import studio.otherstuff.ambulando.core.store.workspaces
import studio.otherstuff.ambulando.core.support.FakeAppDataTower
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.support.makeIdentity
import studio.otherstuff.ambulando.core.support.tempDir
import studio.otherstuff.ambulando.core.surfaces.PinRecord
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
 * Two workspaces of one synthetic Tower and signer, one of which also answers NStack App Data: the per-workspace
 * capability negotiation, the routing of queued personal writes, and the guarantee that Home's typed traffic and
 * partitions are untouched by the other workspace's generic activity. Not evidence about a live Tower.
 */
class AppDataRuntimeTests {
    private val home = SampleIds.STUDIO
    private val second = SampleIds.LAB
    private fun u(n: Int) = "00000000-0000-4000-8000-%012d".format(n)

    private class World(val identity: IdentityService, val tower: SampleTower, val appData: FakeAppDataTower?) {
        val typedPins = Collections.synchronizedList(ArrayList<String>())
        val http = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val path = URI(request.url).path
                if (appData != null && (path.startsWith("/api/v5/") || path == "/.well-known/nstack.json")) return appData.send(request)
                if (path.contains("/me/pins/")) typedPins.add(path)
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
            RuntimeEnvironment(engine, identity, http, events, null, tempDir(), tempDir(), tempDir(), null, Dispatchers.Unconfined, hook, fileCacheRoot = tempDir())
        }
        val catalogSync = WorkspaceSync(catalog, engine, identity, http)

        suspend fun connect(): ConnectionRecord {
            val c = catalogSync.connect(tower.origin)
            runtimes.discover(c, SyncPriority.USER, true)
            withTimeout(15_000) { engine.waitUntilIdle() }
            return c
        }
        suspend fun workspace(c: ConnectionRecord, id: String) = catalog.reader.workspaces(c.id).first { it.id == id }
    }

    private fun <T> test(advertised: Boolean = true, block: suspend World.() -> T): T = runBlocking {
        val identity = makeIdentity()
        val tower = SampleTower(tempDir(), originUrl = "https://one.sample.invalid").also { it.prepare(TestKeys.NPUB) }
        // App Data answers only for the second workspace; the Home workspace of the same Tower (and signer, and application) does not.
        val app = SampleIds.APP
        val fake = FakeAppDataTower(second, app, origin = tower.origin.url, advertised = advertised)
        val w = World(identity, tower, fake)
        try { withTimeout(90_000) { w.block() } } finally { runCatching { w.runtimes.close() }; w.engine.close() }
    }

    @Test fun eachWorkspaceNegotiatesItsOwnRoutesAndHomeStaysTyped() = test {
        val c = connect()
        val wh = workspace(c, home); val ws = workspace(c, second)
        val rh = runtimes.enable(c, wh); val rs = runtimes.enable(c, ws)
        waitFor(30_000) { rh.canSend && rs.canSend }
        for (f in AppDataFamily.entries) {
            assertEquals(AppDataRoute.TYPED, rh.appData.route(f, home, wh.appNpub))
            assertEquals(AppDataRoute.GENERIC, rs.appData.route(f, second, ws.appNpub))
        }
        // A runtime's capabilities answer only for its own boundary, whatever the other workspace resolved.
        assertEquals(AppDataRoute.TYPED, rs.appData.route(AppDataFamily.PERSONAL_PIN, home, ws.appNpub))
        assertEquals(AppDataRoute.TYPED, rh.appData.route(AppDataFamily.PERSONAL_PIN, second, wh.appNpub))
        // Home's partition keeps its own routes record; nothing of the second workspace's is stored in it.
        assertTrue(rh.appData.decision(AppDataFamily.PERSONAL_PIN)!!.reason == "not installed")
        // Queued pins go to their own workspace's transport: generic rows for the second, the typed route for Home.
        rs.writes.submit(WriteIntent(WriteKind.PIN_SET, u(40), buildJsonObject {
            put("resource_type", "task"); put("pinned", true); put("expected_row_version", 0); put("mutation_id", "55555555-5555-4555-8555-555555555555")
        }), c, ws)
        rh.writes.submit(WriteIntent(WriteKind.PIN_SET, SampleIds.GENERAL, buildJsonObject {
            put("resource_type", "channel"); put("pinned", true); put("expected_row_version", 0); put("mutation_id", "66666666-6666-4666-8666-666666666666")
        }), c, wh)
        waitFor(30_000) { appData!!.rowsOf("personal_pins").size == 1 && typedPins.isNotEmpty() }
        engine.waitUntilIdle()
        assertEquals(JsonPrimitive(u(40)), appData!!.rowsOf("personal_pins").single().data["resource_id"])
        assertTrue("Home's pin used the typed route of Home only: $typedPins", typedPins.all { it.contains("/workspaces/$home/") })
        // Home was only ever probed (a query that the server refused); no v5 write or sync ever named it.
        assertTrue(appData.v5Requests().filter { it.url.contains("/workspaces/$home/") }.all { it.url.endsWith("/capabilities") })
        assertTrue(rs.store.reader.pin(c.id, second, PinRecord.ResourceType.TASK, u(40))!!.pinned)
        assertTrue(rs.store.reader.pin(c.id, home, PinRecord.ResourceType.CHANNEL, SampleIds.GENERAL) == null)
    }

    @Test fun aGenericWorkspaceThatLosesTheCapabilityHoldsItsPinWritesInsteadOfSendingThemTyped() = test {
        val c = connect()
        val ws = workspace(c, second)
        val rs = runtimes.enable(c, ws)
        waitFor(30_000) { rs.canSend }
        assertEquals(AppDataRoute.GENERIC, rs.appData.route(AppDataFamily.PERSONAL_PIN, second, ws.appNpub))
        appData!!.advertised = false
        rs.appData.resolve(rs.sync.api(c), force = true)
        assertEquals(AppDataRoute.HELD, rs.appData.route(AppDataFamily.PERSONAL_PIN, second, ws.appNpub))
        val v5Before = appData.v5Requests().size
        rs.writes.submit(WriteIntent(WriteKind.PIN_SET, u(41), buildJsonObject {
            put("resource_type", "task"); put("pinned", true); put("expected_row_version", 0); put("mutation_id", "77777777-7777-4777-8777-777777777777")
        }), c, ws)
        // The write is retryable, so the engine keeps it queued; give the sender time to try, then check what it sent.
        kotlinx.coroutines.delay(2_500)
        assertTrue("held pin must never use the typed route: $typedPins", typedPins.isEmpty())
        assertTrue("held pin must send no v5 write", appData.v5Requests().drop(v5Before).none { it.method != "GET" })
        assertTrue(appData.rowsOf("personal_pins").isEmpty())
    }

    @Test fun unresolvedRoutesHoldPinsButAllowVerifiedChat() = test {
        val c = connect()
        val ws = workspace(c, second)
        repeat(40) { appData!!.failures.addLast(Triple({ r: HttpRequest -> r.url.endsWith("/capabilities") }, 503, "app_data_unavailable")) }
        val rs = runtimes.enable(c, ws)
        waitFor(30_000) { rs.canSend }
        assertEquals(null, rs.validationIssue.value)
        assertEquals(AppDataRoute.HELD, rs.appData.route(AppDataFamily.PERSONAL_PIN, second, ws.appNpub))
        val file = rs.outbox.stage(byteArrayOf(1, 8, 3, 9), "test.png")
        val row = rs.outbox.send("verified chat", emptyList(), ChatTarget(c.id, second, SampleIds.NOTES), c, ws, listOf(file))!!
        waitFor(15_000) { rs.store.reader.sentMessage(second, row.id) != null }
        rs.writes.submit(WriteIntent(WriteKind.PIN_SET, u(42), buildJsonObject {
            put("resource_type", "task"); put("pinned", true); put("expected_row_version", 0); put("mutation_id", "88888888-8888-4888-8888-888888888888")
        }), c, ws)
        kotlinx.coroutines.delay(2_500)
        assertTrue("an unresolved workspace must not use the typed route: $typedPins", typedPins.isEmpty())
        assertTrue(appData!!.rowsOf("personal_pins").isEmpty())
        assertEquals(null, rs.appData.decision(AppDataFamily.PERSONAL_PIN))
    }

    @Test fun transientDiscoveryRecoversWithoutManualRefresh() = test {
        val c = connect()
        val ws = workspace(c, second)
        appData!!.failures.addLast(Triple({ r: HttpRequest -> r.url.endsWith("/capabilities") }, 503, "app_data_unavailable"))
        val rs = runtimes.enable(c, ws)
        waitFor(15_000) { rs.canSend && rs.appData.route(AppDataFamily.PERSONAL_PIN, second, ws.appNpub) == AppDataRoute.GENERIC }
        assertTrue(appData.v5Requests().count { it.url.endsWith("/capabilities") } >= 2)
    }

    @Test fun aTowerWithoutTheCapabilityIsNeverSentAnyV5RequestByEitherWorkspace() = test(advertised = false) {
        val c = connect()
        val rh = runtimes.enable(c, workspace(c, home)); val rs = runtimes.enable(c, workspace(c, second))
        waitFor(30_000) { rh.canSend && rs.canSend }
        assertTrue(appData!!.v5Requests().isEmpty())
        for (r in listOf(rh, rs)) for (f in AppDataFamily.entries) assertEquals(AppDataRoute.TYPED, r.appData.route(f, r.boundary.workspaceId, r.boundary.appNpub))
    }
}
