package studio.otherstuff.ambulando.core.workspaces

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.AppDataCapabilities
import studio.otherstuff.ambulando.core.appdata.AppDataFamily
import studio.otherstuff.ambulando.core.appdata.AppDataRoute
import studio.otherstuff.ambulando.core.store.ConnectionRecord
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.WriteIntent
import studio.otherstuff.ambulando.core.store.WriteKind
import studio.otherstuff.ambulando.core.store.enqueueWrite
import studio.otherstuff.ambulando.core.store.pin
import studio.otherstuff.ambulando.core.store.saveConnection
import studio.otherstuff.ambulando.core.store.workspaceWrites
import studio.otherstuff.ambulando.core.support.FakeAppDataTower
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.support.makeIdentity
import studio.otherstuff.ambulando.core.support.tempDir
import studio.otherstuff.ambulando.core.surfaces.PinRecord
import studio.otherstuff.ambulando.core.sync.SyncEngine
import studio.otherstuff.ambulando.core.sync.WriteSender
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerAPI
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.WorkspaceRecord
import studio.otherstuff.ambulando.core.transport.toJsonElement
import java.net.URI
import java.util.Collections

/**
 * One signer and one application namespace connected to TWO Towers: the original (typed Home, no App Data) and a candidate
 * (App Data Winns). The two share nothing: not a partition, queue, cursor, route or request. Synthetic transports only.
 */
class TwoTowerAppDataIsolationTests {
    private val homeWs = "2e5caefd-dd65-45d2-b747-ee874e8e5fc9"
    private val winnsWs = "7f1c0d3e-5a44-4b90-9d2a-6c1b2e8f9a10"
    private val app = TestKeys.NPUB
    private val task = "00000000-0000-4000-8000-000000000040" // the same record id exists in both workspaces, as after a copy

    /** A typed Home Tower: records every request by host and answers pins the old way. */
    private class HomeTower(val origin: String) : HttpTransport {
        val seen = Collections.synchronizedList(ArrayList<Pair<String, String>>())
        override suspend fun send(request: HttpRequest): HttpResponse {
            val uri = URI(request.url)
            seen.add(request.method to uri.path)
            if (uri.path == "/.well-known/nstack.json") {
                val tower = mapOf("id" to "tower", "kind" to "tower", "endpoint" to origin, "protocols" to listOf("https", "nip-98"), "capabilities" to listOf("flightdeck.pg"))
                return HttpResponse(200, toJsonElement(mapOf("schema" to "org.wingman.nstack.services", "schema_version" to 1, "services" to listOf(tower))).toString().toByteArray())
            }
            if (uri.path.contains("/me/pins/")) {
                val pin = mapOf("id" to "00000000-0000-4000-8000-0000000000e1", "workspace_id" to "2e5caefd-dd65-45d2-b747-ee874e8e5fc9", "resource_type" to "task",
                    "resource_id" to uri.path.substringAfterLast('/'), "pinned" to true, "row_version" to 1, "updated_at" to "2026-11-30T00:00:00Z")
                return HttpResponse(200, toJsonElement(mapOf("pin" to pin)).toString().toByteArray())
            }
            return HttpResponse(404, "{}".toByteArray())
        }
    }

    private class Side(val origin: String, val ws: String, val app: String, val transport: HttpTransport) {
        val identity = runBlocking { makeIdentity() }
        val store = LocalStore(tempDir())
        val engine = SyncEngine()
        val boundary = WorkspaceBoundary(TowerOrigin(origin).url, TestKeys.NPUB, app, ws)
        val caps = AppDataCapabilities(boundary)
        val guarded = BoundaryGuardTransport(transport, boundary)
        val connection: ConnectionRecord = runBlocking { store.writer.saveConnection(ConnectionRecord.create(TowerOrigin(origin), TestKeys.NPUB, null)) }
        val sender = WriteSender(store, engine, identity, guarded, tempDir(), boundary = boundary, appData = caps)
        val record: WorkspaceRecord = WorkspaceRecord.parse(studio.otherstuff.ambulando.core.support.Fixtures.workspace(ws, "w").let { m ->
            @Suppress("UNCHECKED_CAST") toJsonElement(m + ("identity" to ((m["identity"] as Map<String, Any?>) + ("app_npub" to app)))) as JsonObject
        })
        suspend fun resolve() = caps.resolve(TowerAPI(TowerClient(TowerOrigin(origin), guarded, identity)), force = true)
        fun close() { engine.close(); store.close() }
    }

    private fun pin(pinned: Boolean = true) = buildJsonObject {
        put("resource_type", "task"); put("pinned", pinned); put("expected_row_version", 0); put("mutation_id", java.util.UUID.randomUUID().toString())
    }

    private fun <T> sides(block: suspend (home: Side, winns: Side, homeTower: HomeTower, winnsTower: FakeAppDataTower) -> T): T = runBlocking {
        val homeTower = HomeTower("https://home.example.com")
        val winnsTower = FakeAppDataTower(winnsWs, app, origin = "https://winns.example.com")
        val home = Side("https://home.example.com", homeWs, app, homeTower)
        val winns = Side("https://winns.example.com", winnsWs, app, winnsTower)
        try {
            home.resolve(); winns.resolve()
            block(home, winns, homeTower, winnsTower)
        } finally { home.close(); winns.close() }
    }

    @Test fun twoConnectionsOfOneSignerAndApplicationShareNoBoundaryPartitionOrRoute() = sides { home, winns, _, _ ->
        assertEquals(home.boundary.signerNpub, winns.boundary.signerNpub)
        assertEquals(home.boundary.appNpub, winns.boundary.appNpub)
        assertNotEquals(home.boundary.id, winns.boundary.id)
        assertNotEquals(home.boundary.connectionNamespace, winns.boundary.connectionNamespace)
        assertNotEquals(home.store.path, winns.store.path)
        for (f in AppDataFamily.entries) {
            assertEquals(AppDataRoute.TYPED, home.caps.route(f, homeWs, app))
            assertEquals(AppDataRoute.GENERIC, winns.caps.route(f, winnsWs, app))
            // Each side answers only for its own workspace.
            assertEquals(AppDataRoute.TYPED, winns.caps.route(f, homeWs, app))
            assertEquals(AppDataRoute.TYPED, home.caps.route(f, winnsWs, app))
        }
    }

    @Test fun theSamePinQueuedInBothFlushesOnlyToItsOwnTowerAndRoute() = sides { home, winns, homeTower, winnsTower ->
        home.store.writer.enqueueWrite(home.connection, homeWs, app, WriteIntent(WriteKind.PIN_SET, task, pin()))
        winns.store.writer.enqueueWrite(winns.connection, winnsWs, app, WriteIntent(WriteKind.PIN_SET, task, pin()))
        home.sender.drain(home.connection)
        winns.sender.drain(winns.connection)
        // Home: its typed route, on its origin, for its workspace, and not one v5 request.
        assertEquals(listOf("PUT" to "/api/v4/flightdeck-pg/workspaces/$homeWs/me/pins/task/$task"), homeTower.seen.filter { it.second.contains("/me/pins/") })
        assertTrue(homeTower.seen.none { it.second.startsWith("/api/v5/") })
        // Winns: only v5 on its own origin and workspace, and not one typed pin write.
        assertTrue(winnsTower.typedRequests().isEmpty())
        assertTrue(winnsTower.v5Requests().all { it.url.startsWith("https://winns.example.com/api/v5/workspaces/$winnsWs/apps/$app/") })
        assertEquals(1, winnsTower.rowsOf("personal_pins").size)
        assertTrue(home.store.reader.workspaceWrites(home.connection.id, homeWs).isEmpty())
        assertTrue(winns.store.reader.workspaceWrites(winns.connection.id, winnsWs).isEmpty())
        // Each partition holds only its own pin, even though the resource id is identical.
        assertTrue(home.store.reader.pin(home.connection.id, homeWs, PinRecord.ResourceType.TASK, task)!!.pinned)
        assertNull(home.store.reader.pin(home.connection.id, winnsWs, PinRecord.ResourceType.TASK, task))
        assertTrue(winns.store.reader.pin(winns.connection.id, winnsWs, PinRecord.ResourceType.TASK, task)!!.pinned)
        assertNull(winns.store.reader.pin(winns.connection.id, homeWs, PinRecord.ResourceType.TASK, task))
    }

    @Test fun anOutageOrFailureOfOneTowerNeverBlocksOrMovesTheOthersQueue() = sides { home, winns, homeTower, winnsTower ->
        winnsTower.failures.addLast(Triple({ r: HttpRequest -> true }, 503, "app_data_unavailable"))
        home.store.writer.enqueueWrite(home.connection, homeWs, app, WriteIntent(WriteKind.PIN_SET, task, pin()))
        winns.store.writer.enqueueWrite(winns.connection, winnsWs, app, WriteIntent(WriteKind.PIN_SET, task, pin()))
        winns.sender.drain(winns.connection)
        home.sender.drain(home.connection)
        assertTrue(home.store.reader.workspaceWrites(home.connection.id, homeWs).isEmpty())
        assertEquals(1, winns.store.reader.workspaceWrites(winns.connection.id, winnsWs).size) // still queued, retrying
        assertTrue(winnsTower.rowsOf("personal_pins").isEmpty())
        winns.sender.drain(winns.connection)
        assertEquals(1, winnsTower.rowsOf("personal_pins").size)
        assertEquals(1, homeTower.seen.count { it.second.contains("/me/pins/") })
    }

    @Test fun aWriteOfOneBoundaryCannotBeQueuedOrSentThroughTheOther() = sides { home, winns, homeTower, winnsTower ->
        try {
            home.sender.submit(WriteIntent(WriteKind.PIN_SET, task, pin()), winns.connection, winns.record)
            fail("queued Winns work in Home's queue")
        } catch (e: BoundaryViolation) { }
        // Even a request built for the other boundary is refused before it is sent.
        val homeGuard = BoundaryGuardTransport(homeTower, home.boundary)
        try {
            homeGuard.send(HttpRequest("POST", "https://winns.example.com/api/v5/workspaces/$winnsWs/apps/$app/sync", emptyMap(), null))
            fail("Home's boundary reached Winns")
        } catch (e: BoundaryViolation) { }
        for (url in listOf(
            "https://winns.example.com/api/v4/flightdeck-pg/workspaces/$homeWs/me/pins/task/$task", // Home's workspace on the other origin
            "https://home.example.com/api/v5/workspaces/$winnsWs/apps/$app/sync", // Winns' workspace on Home's origin
            "https://home.example.com/api/v4/flightdeck-pg/workspaces/$winnsWs/me/pins/task/$task",
        )) try { homeGuard.send(HttpRequest("PUT", url, emptyMap(), null)); fail("passed $url") } catch (e: BoundaryViolation) { }
        assertTrue(winnsTower.requests.isEmpty() || winnsTower.requests.all { it.url.contains("nstack.json") || it.url.contains("/api/v5/workspaces/$winnsWs/") })
        assertFalse(home.store.reader.workspaceWrites(home.connection.id, winns.ws).isNotEmpty())
    }
}
