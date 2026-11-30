package studio.otherstuff.ambulando.core.sync

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.AppDataCapabilities
import studio.otherstuff.ambulando.core.store.ConnectionRecord
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.WriteIntent
import studio.otherstuff.ambulando.core.store.WriteKind
import studio.otherstuff.ambulando.core.store.WriteState
import studio.otherstuff.ambulando.core.store.enqueueWrite
import studio.otherstuff.ambulando.core.store.pin
import studio.otherstuff.ambulando.core.store.saveConnection
import studio.otherstuff.ambulando.core.store.upsertViewStates
import studio.otherstuff.ambulando.core.store.viewState
import studio.otherstuff.ambulando.core.store.workspaceWrites
import studio.otherstuff.ambulando.core.support.FakeAppDataTower
import studio.otherstuff.ambulando.core.support.Fixtures
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.support.makeIdentity
import studio.otherstuff.ambulando.core.support.tempDir
import studio.otherstuff.ambulando.core.surfaces.PinRecord
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerAPI
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.ViewStateRecord
import studio.otherstuff.ambulando.core.workspaces.BoundaryGuardTransport
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.net.URI

/**
 * The queued personal writes (pin, pin order, read position) against a synthetic App Data workspace, through the real
 * [WriteSender] queue and the runtime's boundary guard. Not evidence about a live Tower.
 */
class GenericPersonalWritesTest {
    private val ws = Fixtures.WORKSPACE_ID
    private val app = Fixtures.APP_NPUB
    private fun u(n: Int) = "00000000-0000-4000-8000-%012d".format(n)

    private class Rig(val tower: FakeAppDataTower, val ws: String, val app: String, val resolve: Boolean) {
        val identity = runBlocking { makeIdentity() }
        val store = LocalStore(tempDir())
        val engine = SyncEngine()
        val origin = TowerOrigin(tower.origin)
        val boundary = WorkspaceBoundary(origin.url, TestKeys.NPUB, app, ws)
        val caps = AppDataCapabilities(boundary)
        val guarded: HttpTransport = BoundaryGuardTransport(tower, boundary)
        val connection: ConnectionRecord = runBlocking { store.writer.saveConnection(ConnectionRecord.create(origin, TestKeys.NPUB, null)) }
        val sender = WriteSender(store, engine, identity, guarded, tempDir(), boundary = boundary, appData = caps)

        init { if (resolve) runBlocking { caps.resolve(TowerAPI(TowerClient(origin, guarded, identity)), force = true) } }

        suspend fun queue(kind: WriteKind, target: String?, payload: JsonObject) = store.writer.enqueueWrite(connection, ws, app, WriteIntent(kind, target, payload))
        suspend fun drain() = sender.drain(connection)
        suspend fun writes() = store.reader.workspaceWrites(connection.id, ws)
        fun close() { engine.close(); store.close() }
    }

    private fun <T> rig(
        tower: FakeAppDataTower = FakeAppDataTower(ws, app), resolve: Boolean = true, block: suspend Rig.() -> T,
    ): T = runBlocking { Rig(tower, ws, app, resolve).let { r -> try { r.block() } finally { r.close() } } }

    private fun pinPayload(type: String, pinned: Boolean, mutation: String = "11111111-1111-4111-8111-111111111111", expected: Int = 0) = buildJsonObject {
        put("resource_type", type); put("pinned", pinned); put("expected_row_version", expected); put("mutation_id", mutation)
    }

    private fun pinData(resource: Int, pinned: Boolean = true, order: Int? = null, type: String = "task") = JsonObject(linkedMapOf(
        "resource_type" to JsonPrimitive(type), "resource_id" to JsonPrimitive(u(resource)), "thread_id" to (if (type == "thread") JsonPrimitive(u(resource)) else JsonNull),
        "channel_id" to JsonNull, "scope_id" to JsonNull, "root_record_id" to JsonNull, "pinned" to JsonPrimitive(pinned), "pinned_at" to JsonNull,
        "order_position" to (order?.let { JsonPrimitive(it) } ?: JsonNull),
    ))

    // MARK: Pin / unpin

    @Test fun pinCreatesAGenericRowAndNeverTouchesTypedRoutes() = rig {
        queue(WriteKind.PIN_SET, u(40), pinPayload("task", true))
        drain()
        val row = tower.rowsOf("personal_pins").single()
        assertEquals(JsonPrimitive(true), row.data["pinned"])
        assertEquals(JsonPrimitive(u(40)), row.data["resource_id"])
        assertTrue(writes().isEmpty())
        assertTrue(tower.typedRequests().isEmpty())
        assertTrue(tower.v5Requests().none { it.url.contains("/me/") })
        // The acknowledgement is stored as the typed pin the screens read.
        val stored = store.reader.pin(connection.id, ws, PinRecord.ResourceType.TASK, u(40))!!
        assertTrue(stored.pinned)
        assertEquals(1L, stored.rowVersion)
    }

    @Test fun unpinKeepsThePermanentRowAndRepinStartsUnordered() = rig {
        queue(WriteKind.PIN_SET, u(40), pinPayload("task", true)); drain()
        queue(WriteKind.PIN_SET, u(40), pinPayload("task", false, "22222222-2222-4222-8222-222222222222")); drain()
        val row = tower.rowsOf("personal_pins").single()
        assertEquals(JsonPrimitive(false), row.data["pinned"])
        assertNull(row.deletedAt) // never a generic delete: the unpinned row is the tombstone a stale device cannot resurrect
        tower.otherDevice("personal_pins", row.key, JsonObject(mapOf("order_position" to JsonPrimitive(4))))
        queue(WriteKind.PIN_SET, u(40), pinPayload("task", true, "33333333-3333-4333-8333-333333333333")); drain()
        val again = tower.rowsOf("personal_pins").single()
        assertEquals(JsonPrimitive(true), again.data["pinned"])
        assertEquals(JsonNull, again.data["order_position"])
        assertEquals(1, tower.rowsOf("personal_pins").size)
        assertTrue(writes().isEmpty())
    }

    @Test fun anExistingServerRowIsUpdatedNotDuplicated() = rig {
        // A row copied from the typed data under another id; this device has never seen it.
        tower.seed("personal_pins", u(900), pinData(40, pinned = false))
        queue(WriteKind.PIN_SET, u(40), pinPayload("task", true)); drain()
        val rows = tower.rowsOf("personal_pins")
        assertEquals(1, rows.size)
        assertEquals(u(900), rows.single().key)
        assertEquals(JsonPrimitive(true), rows.single().data["pinned"])
        assertTrue(writes().isEmpty())
    }

    @Test fun aCasConflictIsReplannedAgainstTheRowTheServerReturned() = rig {
        tower.seed("personal_pins", u(900), pinData(40, pinned = false))
        // Another device touches the row between this device's read and its write.
        tower.beforeHandle = ({ r: HttpRequest -> r.method == "PATCH" }) to { tower.otherDevice("personal_pins", u(900), JsonObject(mapOf("order_position" to JsonPrimitive(5)))) }
        queue(WriteKind.PIN_SET, u(40), pinPayload("task", true)); drain()
        val row = tower.rowsOf("personal_pins").single()
        assertEquals(3L, row.version) // seed 1, other device 2, this write on top of it 3
        assertEquals(JsonPrimitive(true), row.data["pinned"])
        assertEquals(2, tower.requests.count { it.method == "PATCH" })
        assertTrue(writes().isEmpty())
    }

    @Test fun aConflictThatAlreadySatisfiesTheIntentSendsNothingMore() = rig {
        tower.seed("personal_pins", u(900), pinData(40, pinned = false))
        tower.beforeHandle = ({ r: HttpRequest -> r.method == "PATCH" }) to { tower.otherDevice("personal_pins", u(900), JsonObject(mapOf("pinned" to JsonPrimitive(true)))) }
        queue(WriteKind.PIN_SET, u(40), pinPayload("task", true)); drain()
        assertEquals(1, tower.requests.count { it.method == "PATCH" })
        assertEquals(2L, tower.rowsOf("personal_pins").single().version)
        assertTrue(writes().isEmpty())
    }

    @Test fun aLostReplyIsReconciledWithoutApplyingTwice() = rig {
        tower.dropNextReplyFor = { r: HttpRequest -> r.method == "POST" && r.url.contains("/rows/") }
        queue(WriteKind.PIN_SET, u(40), pinPayload("task", true))
        drain()
        // The write committed but the client never saw the answer: it stays queued, marked ambiguous.
        assertEquals(1, tower.rowsOf("personal_pins").size)
        val pending = writes().single()
        assertTrue(pending.state == WriteState.RETRYING || pending.state == WriteState.QUEUED)
        drain()
        assertEquals(1, tower.rowsOf("personal_pins").size)
        assertEquals(1L, tower.rowsOf("personal_pins").single().version)
        assertTrue(writes().isEmpty())
    }

    @Test fun aFilePinHasNoGenericColumnValueAndFailsClearlyWithoutASend() = rig {
        queue(WriteKind.PIN_SET, u(50), pinPayload("file", true)); drain()
        val failed = writes().single()
        assertEquals(WriteState.FAILED, failed.state)
        assertEquals("unsupported_pin_type", failed.lastCode)
        assertTrue(tower.rowsOf("personal_pins").isEmpty())
        assertTrue(tower.requests.none { it.url.contains("/rows/") })
    }

    @Test fun hostingExhaustedBlocksTheWriteWithAReasonAndSucceedsAfterRetry() = rig {
        tower.failures.addLast(Triple({ r: HttpRequest -> r.method == "POST" && r.url.contains("/rows/") }, 402, "hosting_exhausted"))
        queue(WriteKind.PIN_SET, u(40), pinPayload("task", true)); drain()
        val blocked = writes().single()
        assertEquals(WriteState.FAILED, blocked.state)
        assertEquals(402, blocked.lastStatus)
        assertTrue(blocked.lastError!!.contains("hosting"))
        assertTrue(tower.rowsOf("personal_pins").isEmpty())
        sender.retry(blocked.id, connection)
        drain()
        assertEquals(1, tower.rowsOf("personal_pins").size)
        assertTrue(writes().isEmpty())
    }

    @Test fun deniedAndUnavailableAreFailedNotRetriedForever() = rig {
        tower.failures.addLast(Triple({ r: HttpRequest -> r.url.contains("/query") }, 403, "forbidden"))
        queue(WriteKind.PIN_SET, u(40), pinPayload("task", true)); drain()
        assertEquals(WriteState.FAILED, writes().single().state)
        assertEquals(403, writes().single().lastStatus)
    }

    @Test fun throttlingAndServerFaultsAreRetriedLater() = rig {
        tower.failures.addLast(Triple({ r: HttpRequest -> r.url.contains("/query") }, 429, "slow_down"))
        queue(WriteKind.PIN_SET, u(40), pinPayload("task", true)); drain()
        assertEquals(WriteState.RETRYING, writes().single().state)
        tower.failures.addLast(Triple({ r: HttpRequest -> r.url.contains("/rows/") }, 503, "app_data_unavailable"))
        drain()
        assertEquals(WriteState.RETRYING, writes().single().state)
        drain()
        assertTrue(writes().isEmpty())
        assertEquals(1, tower.rowsOf("personal_pins").size)
    }

    // MARK: Pin order

    private fun orderPayload(move: Int, before: Int?, versions: Map<Int, Long>, mutation: String = "44444444-4444-4444-8444-444444444444") = buildJsonObject {
        put("resource_type", "task"); put("resource_id", u(move)); put("expected_row_version", versions.getValue(move))
        if (before == null) put("before", JsonNull) else put("before", buildJsonObject { put("resource_type", "task"); put("resource_id", u(before)); put("expected_row_version", versions.getValue(before)) })
        put("mutation_id", mutation)
    }

    private fun seedOrdered(tower: FakeAppDataTower) { for (i in 1..3) tower.seed("personal_pins", u(900 + i), pinData(40 + i, order = i - 1)) }

    private fun order(tower: FakeAppDataTower) = tower.rowsOf("personal_pins").sortedBy { (it.data["order_position"] as JsonPrimitive).content.toInt() }.map { (it.data["resource_id"] as JsonPrimitive).content }

    @Test fun reorderWritesEveryChangedPositionInOneAtomicBatch() = rig {
        seedOrdered(tower)
        queue(WriteKind.PIN_ORDER, null, orderPayload(43, 41, mapOf(41 to 1, 43 to 1))); drain()
        assertEquals(listOf(u(43), u(41), u(42)), order(tower))
        assertEquals(1, tower.requests.count { it.url.endsWith("/batch") })
        assertEquals(0, tower.requests.count { it.method == "PATCH" })
        assertTrue(writes().isEmpty())
        val stored = store.reader.pin(connection.id, ws, PinRecord.ResourceType.TASK, u(43))!!
        assertEquals(0, stored.orderPosition)
    }

    @Test fun moveToTheEndAndAServerWithoutBatchFallsBackToOneRowAtATime() = rig(FakeAppDataTower(ws, app, batchSupported = false)) {
        seedOrdered(tower)
        queue(WriteKind.PIN_ORDER, null, orderPayload(41, null, mapOf(41 to 1))); drain()
        assertEquals(listOf(u(42), u(43), u(41)), order(tower))
        assertEquals(3, tower.requests.count { it.method == "PATCH" })
        assertTrue(writes().isEmpty())
    }

    @Test fun aMoveMadeAgainstStaleVersionsIsAConflictThatKeepsTheNewerOrder() = rig {
        seedOrdered(tower)
        tower.otherDevice("personal_pins", u(901), JsonObject(mapOf("order_position" to JsonPrimitive(2))))
        tower.otherDevice("personal_pins", u(903), JsonObject(mapOf("order_position" to JsonPrimitive(0))))
        queue(WriteKind.PIN_ORDER, null, orderPayload(43, 41, mapOf(41 to 1, 43 to 1))); drain()
        assertEquals(WriteState.CONFLICT, writes().single().state)
        assertEquals(0, tower.requests.count { it.url.endsWith("/batch") || it.method == "PATCH" })
        // The server's order is what the device now holds.
        assertEquals(2, store.reader.pin(connection.id, ws, PinRecord.ResourceType.TASK, u(41))!!.orderPosition)
    }

    @Test fun aLostBatchReplyFindsTheMoveAlreadyApplied() = rig {
        seedOrdered(tower)
        tower.dropNextReplyFor = { r: HttpRequest -> r.url.endsWith("/batch") }
        queue(WriteKind.PIN_ORDER, null, orderPayload(43, 41, mapOf(41 to 1, 43 to 1))); drain()
        assertEquals(listOf(u(43), u(41), u(42)), order(tower))
        drain()
        assertTrue(writes().isEmpty())
        assertEquals(1, tower.requests.count { it.url.endsWith("/batch") })
    }

    // MARK: Read position

    private suspend fun Rig.known(type: ViewStateRecord.ResourceType, id: Int, activity: Long, viewed: Long = 0) = store.writer.upsertViewStates(ws, listOf(ViewStateRecord(
        workspaceId = ws, resourceType = type, resourceId = u(id), scopeId = Fixtures.SCOPE_A, channelId = Fixtures.CHANNEL_1,
        activityVersion = activity, viewedActivityVersion = viewed, rowVersion = 1, updatedAt = "2026-11-30T00:00:00Z",
    )))

    private fun marks(vararg entries: Triple<String, Int, Long>) = buildJsonObject {
        put("resources", kotlinx.serialization.json.JsonArray(entries.map { (t, i, v) -> buildJsonObject { put("resource_type", t); put("resource_id", u(i)); put("viewed_activity_version", v) } }))
    }

    @Test fun readPositionsRaiseWatermarksAndNeverLowerThem() = rig {
        known(ViewStateRecord.ResourceType.TASK, 40, 9); known(ViewStateRecord.ResourceType.THREAD, 41, 5)
        queue(WriteKind.VIEW_MARK, null, marks(Triple("task", 40, 9L), Triple("thread", 41, 5L))); drain()
        assertEquals(2, tower.rowsOf("resource_view_states").size)
        assertTrue(writes().isEmpty())
        assertTrue(tower.typedRequests().isEmpty())
        // An older mark (this device was behind) leaves the server's watermark alone.
        queue(WriteKind.VIEW_MARK, null, marks(Triple("task", 40, 3L))); drain()
        assertEquals(1L, tower.rowsOf("resource_view_states").first { (it.data["resource_id"] as JsonPrimitive).content == u(40) }.version)
        // A newer one updates in place, as decimal text on the wire.
        queue(WriteKind.VIEW_MARK, null, marks(Triple("task", 40, 12L))); drain()
        val row = tower.rowsOf("resource_view_states").first { (it.data["resource_id"] as JsonPrimitive).content == u(40) }
        assertEquals(JsonPrimitive("12"), row.data["viewed_activity_version"])
        assertEquals(2L, row.version)
        // The typed counters the device already stored are untouched by the acknowledgement.
        assertEquals(9L, store.reader.viewState(ws, ViewStateRecord.ResourceType.TASK, u(40))!!.activityVersion)
    }

    @Test fun aResourceTheDeviceHasNoLocationForYetIsSkippedNotInvented() = rig {
        queue(WriteKind.VIEW_MARK, null, marks(Triple("task", 77, 3L))); drain()
        assertTrue(tower.rowsOf("resource_view_states").isEmpty())
        assertTrue(writes().isEmpty())
    }

    @Test fun aWatermarkConflictTakesTheHigherVersionAndNeverLowersIt() = rig {
        known(ViewStateRecord.ResourceType.TASK, 40, 9)
        tower.seed("resource_view_states", u(901), JsonObject(linkedMapOf(
            "resource_type" to JsonPrimitive("task"), "resource_id" to JsonPrimitive(u(40)), "scope_id" to JsonPrimitive(Fixtures.SCOPE_A),
            "channel_id" to JsonPrimitive(Fixtures.CHANNEL_1), "viewed_activity_version" to JsonPrimitive("4"))))
        tower.beforeHandle = ({ r: HttpRequest -> r.method == "PATCH" }) to { tower.otherDevice("resource_view_states", u(901), JsonObject(mapOf("viewed_activity_version" to JsonPrimitive("20")))) }
        queue(WriteKind.VIEW_MARK, null, marks(Triple("task", 40, 9L))); drain()
        assertEquals(JsonPrimitive("20"), tower.rowsOf("resource_view_states").single().data["viewed_activity_version"])
        assertTrue(writes().isEmpty())
    }

    private fun viewData(resource: Int, viewed: Long) = buildJsonObject {
        put("resource_type", "task"); put("resource_id", u(resource)); put("scope_id", Fixtures.SCOPE_A)
        put("channel_id", Fixtures.CHANNEL_1); put("viewed_activity_version", viewed.toString())
    }

    private fun boundedReadMark(conflictWatermark: Long?) = rig {
        repeat(4121) { i -> tower.seed("resource_view_states", u(10000 + i), viewData(1000 + i, 4)) }
        // A different actor's row for the same natural key must never become the update target.
        tower.seed("resource_view_states", u(900000), viewData(1000, 99), actor = u(800000))
        store.writer.upsertViewStates(ws, (0 until 4121).map { i -> ViewStateRecord(ws, ViewStateRecord.ResourceType.TASK,
            u(1000 + i), Fixtures.SCOPE_A, Fixtures.CHANNEL_1, 9, 0, updatedAt = "2026-11-30T00:00:00Z") })
        var localRows = 0
        store.reader.read { queryWorkObserver = { sql, n -> if (sql.contains("FROM view_states")) localRows += n } }
        if (conflictWatermark != null) {
            tower.beforeHandle = ({ r: HttpRequest -> r.method == "PATCH" }) to {
                tower.otherDevice("resource_view_states", u(10000), buildJsonObject { put("viewed_activity_version", conflictWatermark.toString()) })
            }
        }
        val began = System.nanoTime()
        queue(WriteKind.VIEW_MARK, null, marks(Triple("task", 1000, 9L))); drain()
        val queries = tower.requests.filter { URI(it.url).path.endsWith("/tables/resource_view_states/query") }
        store.reader.read { queryWorkObserver = null }
        println("ReadMark ownRows=4121 conflict=$conflictWatermark queries=${queries.size} localReadRows=$localRows elapsedMs=${(System.nanoTime()-began)/1e6}")
        assertTrue(writes().isEmpty())
        assertTrue("A single read-mark acknowledgement must not hydrate unrelated local states: $localRows", localRows <= 1)
        assertEquals("Lookup cost depends on the marked resource, not the inbox size", if (conflictWatermark == null) 1 else 2, queries.size)
        for (request in queries) {
            val body = studio.otherstuff.ambulando.core.transport.TowerJson.parseToJsonElement(String(request.body!!)) as JsonObject
            assertEquals(JsonPrimitive(5), body["limit"])
            assertFalse(body.containsKey("after"))
            val where = body["where"] as kotlinx.serialization.json.JsonArray
            assertEquals(2, where.size)
            assertTrue(where.any { it == buildJsonObject { put("column", "resource_type"); put("op", "eq"); put("value", "task") } })
            assertTrue(where.any { it == buildJsonObject { put("column", "resource_id"); put("op", "eq"); put("value", u(1000)) } })
        }
        val own = tower.rowsOf("resource_view_states")
        assertEquals(4121, own.size)
        assertEquals(JsonPrimitive(maxOf(9L, conflictWatermark ?: 0).toString()), own.single { it.key == u(10000) }.data["viewed_activity_version"])
        assertEquals(JsonPrimitive("99"), tower.rows.values.single { it.actor == u(800000) }.data["viewed_activity_version"])
        assertTrue(tower.typedRequests().isEmpty())
    }

    @Test fun oneReadMarkDoesNotScanFourThousandUnrelatedRows() = boundedReadMark(null)
    @Test fun conflictingReadMarkOnlyRechecksItsNaturalKey() {
        boundedReadMark(5)
        boundedReadMark(20)
    }

    @Test fun bulkReadMarksKeepTheFullSnapshotBudgetIncludingAConflict() {
        for (count in listOf(100, 500)) for (conflict in listOf(false, true)) rig {
            repeat(4121) { i -> tower.seed("resource_view_states", u(10000 + i), viewData(1000 + i, 4)) }
            if (conflict) tower.beforeHandle = ({ r: HttpRequest -> r.url.endsWith("/batch") }) to {
                tower.otherDevice("resource_view_states", u(10000), buildJsonObject { put("viewed_activity_version", "5") })
            }
            queue(WriteKind.VIEW_MARK, null, marks(*(0 until count).map { Triple("task", 1000 + it, 9L) }.toTypedArray()))
            drain()
            assertTrue(writes().isEmpty())
            val queries = tower.requests.filter { URI(it.url).path.endsWith("/tables/resource_view_states/query") }
            println("BulkReadMark resources=$count conflict=$conflict queries=${queries.size}")
            assertEquals(if (conflict) 42 else 21, queries.size)
            assertEquals(count, tower.rowsOf("resource_view_states").count { it.data["viewed_activity_version"] == JsonPrimitive("9") })
        }
    }

    @Test fun refusedOrRevokedReadMarkLookupNeverFallsBackOrWrites() {
        for (status in listOf(403, 404)) rig {
            tower.failures.addLast(Triple({ r: HttpRequest -> r.url.contains("/tables/resource_view_states/query") }, status, "unavailable"))
            queue(WriteKind.VIEW_MARK, null, marks(Triple("task", 1000, 9L))); drain()
            assertEquals(WriteState.FAILED, writes().single().state)
            assertEquals(status, writes().single().lastStatus)
            assertEquals(1, tower.requests.count { it.url.contains("/tables/resource_view_states/query") })
            assertTrue(tower.requests.none { it.url.contains("/rows/") || it.url.endsWith("/batch") })
            assertTrue(tower.typedRequests().isEmpty())
        }
    }

    @Test fun duplicateNaturalKeyLookupFailsClosedWithoutPickingAnArbitraryRow() = rig {
        tower.seed("resource_view_states", u(10000), viewData(1000, 4))
        tower.seed("resource_view_states", u(10001), viewData(1000, 5))
        queue(WriteKind.VIEW_MARK, null, marks(Triple("task", 1000, 9L))); drain()
        assertEquals(WriteState.RETRYING, writes().single().state)
        assertTrue(tower.requests.none { it.url.contains("/rows/") || it.url.endsWith("/batch") })
        assertTrue(tower.rowsOf("resource_view_states").all { it.version == 1L })
    }

    // MARK: Typed fallback and Home

    @Test fun withoutTheCapabilityTheSameQueueSendsTypedRoutesOnly() = runBlocking {
        val tower = FakeAppDataTower(ws, app, advertised = false)
        val seen = ArrayList<Pair<String, String>>()
        val typed = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val path = URI(request.url).path
                if (path.startsWith("/api/v4/")) {
                    seen.add(request.method to path)
                    val body = mapOf("pin" to mapOf("id" to u(7), "workspace_id" to ws, "resource_type" to "task", "resource_id" to u(40), "pinned" to true, "row_version" to 1, "updated_at" to "2026-11-30T00:00:00Z"))
                    return HttpResponse(200, studio.otherstuff.ambulando.core.transport.toJsonElement(body).toString().toByteArray())
                }
                return tower.send(request)
            }
        }
        val rig = Rig(FakeAppDataTower(ws, app, advertised = false), ws, app, resolve = false)
        try {
            val sender = WriteSender(rig.store, rig.engine, rig.identity, BoundaryGuardTransport(typed, rig.boundary), tempDir(), boundary = rig.boundary, appData = rig.caps)
            rig.caps.resolve(TowerAPI(TowerClient(rig.origin, typed, rig.identity)), force = true)
            rig.queue(WriteKind.PIN_SET, u(40), pinPayload("task", true))
            sender.drain(rig.connection)
            assertEquals(listOf("PUT" to "/api/v4/flightdeck-pg/workspaces/$ws/me/pins/task/${u(40)}"), seen)
            assertTrue(tower.v5Requests().isEmpty())
            assertTrue(rig.tower.v5Requests().isEmpty())
        } finally { rig.close() }
    }

    @Test fun routesAreSettledBeforeTheFirstSendOrTheQueueGoesTyped() = rig(resolve = false) {
        // Before resolution a family is typed; the runtime resolves before it opens the write gate, so this state never sends.
        assertFalse(caps.route(studio.otherstuff.ambulando.core.appdata.AppDataFamily.PERSONAL_PIN, ws, app) == studio.otherstuff.ambulando.core.appdata.AppDataRoute.GENERIC)
        caps.resolve(TowerAPI(TowerClient(origin, guarded, identity)), force = true)
        assertNotNull(caps.decision(studio.otherstuff.ambulando.core.appdata.AppDataFamily.PERSONAL_PIN))
        assertEquals(studio.otherstuff.ambulando.core.appdata.AppDataRoute.GENERIC, caps.route(studio.otherstuff.ambulando.core.appdata.AppDataFamily.PERSONAL_PIN, ws, app))
    }
}
