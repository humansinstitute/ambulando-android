package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import studio.otherstuff.ambulando.core.support.FakeAppDataTower
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.support.makeIdentity
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerError
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.string

/** The generic transport against a synthetic App Data server with the documented v5 semantics. Not evidence about a live Tower. */
class AppDataApiTest {
    private val ws = "00000000-0000-4000-8000-0000000000a1"
    private val app = TestKeys.NPUB
    private fun u(n: Int) = "00000000-0000-4000-8000-%012d".format(n)

    private fun pinData(resource: Int, pinned: Boolean = true, order: Int? = null) = JsonObject(linkedMapOf(
        "resource_type" to JsonPrimitive("task"), "resource_id" to JsonPrimitive(u(resource)), "thread_id" to JsonNull, "channel_id" to JsonNull,
        "scope_id" to JsonNull, "root_record_id" to JsonNull, "pinned" to JsonPrimitive(pinned), "pinned_at" to JsonNull,
        "order_position" to (order?.let { JsonPrimitive(it) } ?: JsonNull),
    ))

    private fun insert(key: Int, resource: Int, mutation: String = "m-$key") =
        AppDataPlan(AppDataPlan.Op.INSERT, AppDataFamily.PERSONAL_PIN, u(key), "0", pinData(resource), mutation)

    private fun <T> run(tower: FakeAppDataTower = FakeAppDataTower(ws, app), block: suspend (AppDataApi, FakeAppDataTower) -> T): T = runBlocking {
        block(AppDataApi(TowerClient(TowerOrigin(tower.origin), tower, makeIdentity()), ws, app), tower)
    }

    @Test fun createUpdateReadAndCasConflictCarryTheCurrentRow() = run { api, tower ->
        val created = api.mutate(insert(1, 40)) as AppDataMutation.Committed
        assertEquals("1", created.row!!.rowVersionText)
        val updated = api.mutate(AppDataPlan(AppDataPlan.Op.UPDATE, AppDataFamily.PERSONAL_PIN, u(1), "1", JsonObject(mapOf("pinned" to JsonPrimitive(false))), "m-up")) as AppDataMutation.Committed
        assertEquals(2L, updated.row!!.rowVersion)
        assertFalse(AppDataCodecs.pinFromRow(api.read(AppDataFamily.PERSONAL_PIN, u(1))!!).pinned)
        // A stale writer: the version it saw (1) is behind. The server answers with the current row and changes nothing.
        val stale = api.mutate(AppDataPlan(AppDataPlan.Op.UPDATE, AppDataFamily.PERSONAL_PIN, u(1), "1", JsonObject(mapOf("pinned" to JsonPrimitive(true))), "m-stale"))
        stale as AppDataMutation.Conflict
        assertEquals("2", stale.currentRowVersion)
        assertEquals("2", stale.current!!.rowVersionText)
        assertEquals(2L, tower.rowsOf("personal_pins").single().version)
        // Insert over an existing key is a conflict too (the row exists), not an overwrite.
        val duplicate = api.mutate(insert(1, 40, "m-dup"))
        assertTrue(duplicate is AppDataMutation.Conflict)
    }

    @Test fun receiptReplayReturnsTheOriginalAcknowledgementAndAppliesOnce() = run { api, tower ->
        val plan = insert(1, 40, "same-id")
        val first = api.mutate(plan) as AppDataMutation.Committed
        assertFalse(first.replayed)
        val again = api.mutate(plan) as AppDataMutation.Committed
        assertTrue(again.replayed)
        assertEquals(1L, tower.rowsOf("personal_pins").single().version)
        // The same id with a different body is refused, never applied.
        val reused = api.mutate(plan.copy(data = pinData(41)))
        reused as AppDataMutation.Failed
        assertEquals(FailureKind.REFUSED, reused.kind)
        assertEquals("mutation_id_reused", reused.code)
        // A replay of a row that is no longer readable acknowledges without a payload.
        tower.rows.clear()
        val gone = api.mutate(plan) as AppDataMutation.Committed
        assertTrue(gone.replayed)
        assertNull(gone.row)
    }

    @Test fun tombstonesAreInvisibleToReadsAndQueriesAndAppearInDeltas() = run { api, tower ->
        api.mutate(insert(1, 40)); api.mutate(insert(2, 41))
        val start = api.syncAll(null) as AppDataSyncResult.Complete
        assertTrue(start.snapshot)
        assertEquals(2, start.changes.size)
        val deleted = api.mutate(AppDataPlan(AppDataPlan.Op.DELETE, AppDataFamily.PERSONAL_PIN, u(1), "1", JsonObject(emptyMap()), "m-del")) as AppDataMutation.Committed
        assertNotNull(deleted.row!!.deletedAt)
        assertNull(api.read(AppDataFamily.PERSONAL_PIN, u(1)))
        assertEquals(listOf(u(2)), api.queryAll(AppDataFamily.PERSONAL_PIN).map { it.id })
        val delta = api.syncAll(start.cursor) as AppDataSyncResult.Complete
        assertFalse(delta.snapshot)
        val change = delta.changes.single()
        assertEquals("delete", change.operation)
        assertTrue(change.row.tombstone)
        // A tombstone is not a typed row: the decoder refuses it, so no code path can pin from one.
        try { AppDataCodecs.pinFromRow(change.row); fail() } catch (e: AppDataFormatError) { assertEquals("tombstone_has_no_typed_row", e.code) }
        // A deleted row cannot be updated or deleted again at its old version.
        assertTrue(api.mutate(AppDataPlan(AppDataPlan.Op.DELETE, AppDataFamily.PERSONAL_PIN, u(1), "2", JsonObject(emptyMap()), "m-del2")) is AppDataMutation.Conflict)
    }

    @Test fun keysetPagingReadsEveryRowWithoutAnOffset() = run { api, tower ->
        for (i in 1..450) tower.seed("personal_pins", u(i), pinData(1000 + i))
        val rows = api.queryAll(AppDataFamily.PERSONAL_PIN)
        assertEquals(450, rows.size)
        assertEquals(450, rows.map { it.id }.toSet().size)
        val queries = tower.requests.filter { it.url.endsWith("/query") }
        assertEquals(3, queries.size) // 200 + 200 + 50
        assertTrue(queries.drop(1).all { String(it.body!!).contains("\"after\"") })
        assertTrue(queries.none { String(it.body!!).contains("offset") })
    }

    @Test fun snapshotOverItsBoundIsReportedNeverTrimmedAndKeysetReadsStillComplete() = run(FakeAppDataTower(ws, app, snapshotRowLimit = 3)) { api, tower ->
        for (i in 1..5) tower.seed("personal_pins", u(i), pinData(100 + i))
        try { api.syncAll(null); fail("a snapshot over its bound must not be trimmed") } catch (e: AppDataError.SnapshotTooLarge) { assertEquals(3L, e.maxRows); assertEquals(5L, e.observedRows); assertEquals("rows", e.reason) }
        assertEquals(5, api.queryAll(AppDataFamily.PERSONAL_PIN).size)
    }

    @Test fun multiPageSnapshotThenDeltaRecoversChangesMadeDuringAndAfter() = run { api, tower ->
        for (i in 1..5) tower.seed("personal_pins", u(i), pinData(100 + i))
        val first = api.sync(null, limit = 2) as AppDataSyncPage.Rows
        assertEquals("snapshot", first.phase)
        assertTrue(first.hasMore)
        // A write lands between snapshot pages: the snapshot stays at its fixed point, the delta recovers it.
        tower.otherDevice("personal_pins", u(3), JsonObject(mapOf("pinned" to JsonPrimitive(false))))
        val full = api.syncAll(first.cursor) as AppDataSyncResult.Complete
        assertEquals(3, full.changes.size)
        val delta = api.syncAll(full.cursor) as AppDataSyncResult.Complete
        assertFalse(delta.snapshot)
        assertEquals(listOf(u(3)), delta.changes.map { it.row.id })
        assertEquals(JsonPrimitive(false), delta.changes.single().row.raw["pinned"])
    }

    @Test fun resetRestartsOneFreshSnapshotAndASecondResetIsReported() = run { api, tower ->
        for (i in 1..3) tower.seed("personal_pins", u(i), pinData(100 + i))
        val start = api.syncAll(null) as AppDataSyncResult.Complete
        tower.epoch += 1 // the record clock moved to a new epoch: every old cursor is invalid
        val recovered = api.syncAll(start.cursor) as AppDataSyncResult.Complete
        assertTrue(recovered.restarted)
        assertTrue(recovered.snapshot)
        assertEquals(3, recovered.changes.size)
        // A server that keeps resetting is surfaced instead of looping.
        tower.failures.addLast(Triple({ r: studio.otherstuff.ambulando.core.transport.HttpRequest -> r.url.endsWith("/sync") }, 409, "reset_required"))
        tower.failures.addLast(Triple({ r: studio.otherstuff.ambulando.core.transport.HttpRequest -> r.url.endsWith("/sync") }, 409, "reset_required"))
        assertTrue(api.syncAll(recovered.cursor) is AppDataSyncResult.Reset)
    }

    @Test fun accessChangedDropsTheCursorAndResetsLikeAnExpiredOne() = run { _, _ ->
        // A 200 with an access_changed body is the contract's form (the fake's failure queue only does error codes), so parse it directly.
        val stub = studio.otherstuff.ambulando.core.support.StubTransport { 200 to mapOf("access_changed" to mapOf("access_revision" to "9"), "reset_required" to true, "rows" to emptyList<Any>(), "cursor" to null) }
        val direct = AppDataApi(TowerClient(TowerOrigin("https://tower.example.com"), stub, makeIdentity()), ws, app)
        val page = direct.sync("old") as AppDataSyncPage.Reset
        assertEquals("9", page.accessRevision)
    }

    @Test fun statusSemanticsAreClassifiedNotCollapsed() = run { api, tower ->
        fun fail(status: Int, code: String) = tower.failures.addLast(Triple({ r: studio.otherstuff.ambulando.core.transport.HttpRequest -> r.method == "POST" }, status, code))
        val expected = listOf(
            Triple(402, "hosting_exhausted", FailureKind.PAYMENT_REQUIRED), Triple(403, "forbidden", FailureKind.DENIED), Triple(404, "unavailable", FailureKind.UNAVAILABLE),
            Triple(409, "manifest_not_active", FailureKind.REFUSED), Triple(413, "row_too_large", FailureKind.TOO_LARGE), Triple(422, "constraint_violation", FailureKind.CONSTRAINT),
            Triple(429, "snapshot_quota", FailureKind.RATE_LIMITED), Triple(503, "app_data_unavailable", FailureKind.TRANSIENT), Triple(400, "bad_batch", FailureKind.INVALID),
        )
        for ((status, code, kind) in expected) {
            fail(status, code)
            val result = api.mutate(insert(1, 40, "m-$status")) as AppDataMutation.Failed
            assertEquals(status, result.status); assertEquals(code, result.code); assertEquals(kind, result.kind)
            assertEquals(kind == FailureKind.TRANSIENT || kind == FailureKind.RATE_LIMITED, result.retryable)
        }
        assertTrue(tower.rowsOf("personal_pins").isEmpty())
        // Reads and queries surface the same refusals as exceptions carrying the classification.
        fail(402, "x")
        try { api.query(AppDataFamily.PERSONAL_PIN); org.junit.Assert.fail() } catch (e: AppDataError.Http) { assertEquals(FailureKind.PAYMENT_REQUIRED, e.failure.kind) }
    }

    @Test fun atomicBatchAppliesAllOrNoneAndReplays() = run { api, tower ->
        for (i in 1..3) tower.seed("personal_pins", u(i), pinData(100 + i))
        val plans = (1..3).map { AppDataPlan(AppDataPlan.Op.UPDATE, AppDataFamily.PERSONAL_PIN, u(it), "1", JsonObject(mapOf("order_position" to JsonPrimitive(it))), "b.$it") }
        val ok = api.batch("batch-1", plans) as AppDataApi.AppDataBatch.Committed
        assertEquals(3, ok.rows.size)
        assertTrue(tower.rowsOf("personal_pins").all { it.version == 2L })
        assertTrue((api.batch("batch-1", plans) as AppDataApi.AppDataBatch.Committed).replayed)
        // One stale operation rolls back every other one and names its index.
        val stalePlans = listOf(
            plans[0].copy(expectedRowVersion = "2", data = JsonObject(mapOf("order_position" to JsonPrimitive(9)))),
            plans[1].copy(expectedRowVersion = "1"),
        )
        val conflict = api.batch("batch-2", stalePlans) as AppDataApi.AppDataBatch.Conflict
        assertEquals(1, conflict.failedIndex)
        assertEquals(2L, tower.rowsOf("personal_pins").first { it.key == u(1) }.version)
        assertEquals(JsonPrimitive(1), tower.rowsOf("personal_pins").first { it.key == u(1) }.data["order_position"])
    }

    @Test fun otherActorsRowsAreNeverReadOrCollide() = run { api, tower ->
        tower.seed("personal_pins", u(1), pinData(500), actor = "ffffffff-ffff-4fff-8fff-ffffffffffff")
        assertTrue(api.queryAll(AppDataFamily.PERSONAL_PIN).isEmpty())
        assertNull(api.read(AppDataFamily.PERSONAL_PIN, u(1)))
        // The same key and the same resource under this actor are independent rows (actor-qualified keys).
        assertTrue(api.mutate(insert(1, 500)) is AppDataMutation.Committed)
        assertEquals(1, tower.rowsOf("personal_pins").size)
    }

    @Test fun aSecondRowForTheSameResourceIsAConstraintViolationNotAnOverwrite() = run { api, _ ->
        api.mutate(insert(1, 40))
        val duplicate = api.mutate(insert(2, 40)) as AppDataMutation.Failed
        assertEquals(FailureKind.CONSTRAINT, duplicate.kind)
        assertFalse(duplicate.retryable)
    }

    @Test fun capabilitiesReportsTablesBindingsAndSnapshotLimitsOrNotInstalled() = run { api, tower ->
        val c = api.capabilities()!!
        assertTrue(c.ready)
        assertEquals(setOf("personal_pins", "resource_view_states", "scope_orders"), c.tables.keys)
        assertTrue(c.tables.getValue("personal_pins").usable)
        assertEquals("actor", c.tables.getValue("personal_pins").keyScope)
        assertEquals(2000L, c.snapshotMaxRows)
        tower.unverifiedTables.add("scope_orders")
        assertFalse(api.capabilities()!!.tables.getValue("scope_orders").usable)
        tower.active = false
        assertNull(api.capabilities())
    }

    @Test fun onlyTheClientRoutesAreSignable() = runBlocking {
        val client = TowerClient(TowerOrigin("https://tower.example.com"), FakeAppDataTower(ws, app), makeIdentity())
        for (path in listOf("/api/v5/workspaces/$ws/apps/$app/registration", "/api/v5/workspaces/$ws/apps/$app/manifest", "/api/v5/workspaces/$ws/apps/$app/manifest/approve",
            "/api/v5/workspaces/$ws/apps/$app/tables/personal_pins/rows/../x", "/api/v5/workspaces/not-a-uuid/apps/$app/sync")) {
            try { client.exchange("POST", path, null, "{}".toByteArray()); fail(path) } catch (e: TowerError) { assertEquals(TowerError.UnsafePath, e) }
        }
    }

    @Test fun aResponseNamingAnotherWorkspaceIsRefused() = run { api, tower ->
        tower.seed("personal_pins", u(1), pinData(40))
        // The server hands back the row with another workspace id: never materialised.
        val stub = studio.otherstuff.ambulando.core.support.StubTransport { 200 to mapOf("rows" to listOf(mapOf("id" to u(1), "workspace_id" to u(99), "row_version" to "1")), "has_more" to false, "after" to null) }
        val direct = AppDataApi(TowerClient(TowerOrigin("https://tower.example.com"), stub, makeIdentity()), ws, app)
        try { direct.query(AppDataFamily.PERSONAL_PIN); fail() } catch (e: AppDataError.Malformed) { }
    }
}
