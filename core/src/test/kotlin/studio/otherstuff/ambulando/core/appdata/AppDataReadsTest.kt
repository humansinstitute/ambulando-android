package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import studio.otherstuff.ambulando.core.transport.ViewStateRecord
import studio.otherstuff.ambulando.core.chat.scopeOrder
import studio.otherstuff.ambulando.core.management.ManagementError
import studio.otherstuff.ambulando.core.management.ScopeChannelApi
import studio.otherstuff.ambulando.core.support.FakeAppDataTower
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.support.makeIdentity
import studio.otherstuff.ambulando.core.surfaces.PinRecord
import studio.otherstuff.ambulando.core.surfaces.personalPins
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerAPI
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.WorkspaceRecord
import studio.otherstuff.ambulando.core.transport.viewStates
import studio.otherstuff.ambulando.core.workspaces.BoundaryGuardTransport
import studio.otherstuff.ambulando.core.workspaces.BoundaryViolation
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.net.URI

/** Whole-set reads and the scope-order save through the capability-routed typed/generic seam, and the boundary guard's v5 rules. */
class AppDataReadsTest {
    private val ws = "00000000-0000-4000-8000-0000000000a1"
    private val app = TestKeys.NPUB
    private fun u(n: Int) = "00000000-0000-4000-8000-%012d".format(n)
    private val boundary = WorkspaceBoundary("https://tower.example.com", TestKeys.NPUB, app, ws)

    private fun pin(resource: Int, pinned: Boolean = true, order: Int? = null) = JsonObject(linkedMapOf(
        "resource_type" to JsonPrimitive("task"), "resource_id" to JsonPrimitive(u(resource)), "thread_id" to JsonNull, "channel_id" to JsonPrimitive(u(20)),
        "scope_id" to JsonPrimitive(u(30)), "root_record_id" to JsonNull, "pinned" to JsonPrimitive(pinned), "pinned_at" to JsonPrimitive("2026-10-05T00:00:00Z"),
        "order_position" to (order?.let { JsonPrimitive(it) } ?: JsonNull),
    ))

    private class Rig(val tower: FakeAppDataTower, val ws: String, val app: String, val boundary: WorkspaceBoundary, typedView: List<Map<String, Any?>> = emptyList(), typedPageSize: Int = Int.MAX_VALUE) {
        val typedRequests = ArrayList<String>()
        val identity = runBlocking { makeIdentity() }
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val path = URI(request.url).path
                if (path.startsWith("/api/v4/")) {
                    typedRequests.add(path)
                    val offset = studio.otherstuff.ambulando.core.support.queryOf(request.url)["cursor"]?.toInt() ?: 0
                    val rows = typedView.drop(offset).take(typedPageSize)
                    val more = offset + rows.size < typedView.size
                    val body = if (path.endsWith("/resource-view-states")) mapOf("states" to rows, "has_more" to more, "next_cursor" to if (more) "${offset + rows.size}" else null) else mapOf("changes" to emptyList<Any>(), "has_more" to false, "protocol_version" to 1)
                    return HttpResponse(200, studio.otherstuff.ambulando.core.transport.toJsonElement(body).toString().toByteArray())
                }
                return tower.send(request)
            }
        }
        val caps = AppDataCapabilities(boundary)
        val api = TowerAPI(TowerClient(TowerOrigin(tower.origin), BoundaryGuardTransport(transport, boundary), identity)).also { it.appData = caps }
        suspend fun resolve() = caps.resolve(api, force = true)
    }

    private fun <T> rig(tower: FakeAppDataTower = FakeAppDataTower(ws, app), typedView: List<Map<String, Any?>> = emptyList(), resolve: Boolean = true, block: suspend Rig.() -> T): T =
        runBlocking { Rig(tower, ws, app, boundary, typedView).also { if (resolve) it.resolve() }.block() }

    @Test fun genericPinsComeFromAppDataWithoutTheTypedRecordSyncFeed() = rig {
        tower.seed("personal_pins", u(1), pin(40, order = 1)); tower.seed("personal_pins", u(2), pin(41, order = 0)); tower.seed("personal_pins", u(3), pin(42, pinned = false))
        val result = api.personalPins(ws, app)
        assertEquals(setOf(u(1), u(2), u(3)), result.pins.map { it.id }.toSet())
        assertEquals(listOf(u(41), u(40)), result.pins.filter { it.pinned }.sortedWith(PinRecord.displayOrder).map { it.resourceId })
        assertTrue(typedRequests.isEmpty())
    }

    @Test fun withoutTheCapabilityPinsComeFromTheTypedFeedAndNoV5RequestIsMade() = rig(FakeAppDataTower(ws, app, advertised = false)) {
        val result = api.personalPins(ws, app)
        assertTrue(result.pins.isEmpty())
        assertEquals(1, typedRequests.size)
        assertTrue(typedRequests.single().endsWith("/record-sync/priority"))
        assertTrue(tower.v5Requests().isEmpty())
    }

    @Test fun anotherActorsPinsAreNotReturned() = rig {
        tower.seed("personal_pins", u(1), pin(40), actor = "ffffffff-ffff-4fff-8fff-ffffffffffff")
        tower.seed("personal_pins", u(2), pin(41))
        assertEquals(listOf(u(41)), api.personalPins(ws, app).pins.map { it.resourceId })
    }

    @Test fun viewedWatermarksAreMergedWithTheTypedCountersKeepingTheHigherWatermark() = rig(typedView = listOf(
        mapOf("workspace_id" to "00000000-0000-4000-8000-0000000000a1", "resource_type" to "task", "resource_id" to u(40), "scope_id" to u(30), "channel_id" to u(20), "activity_version" to 9, "viewed_activity_version" to 2, "attention_activity_version" to 8, "row_version" to 3, "updated_at" to "2026-11-30T00:00:00Z"),
        mapOf("workspace_id" to "00000000-0000-4000-8000-0000000000a1", "resource_type" to "task", "resource_id" to u(41), "scope_id" to u(30), "channel_id" to u(20), "activity_version" to 4, "viewed_activity_version" to 4, "row_version" to 1, "updated_at" to "2026-11-30T00:00:00Z"),
    )) {
        tower.seed("resource_view_states", u(901), JsonObject(linkedMapOf("resource_type" to JsonPrimitive("task"), "resource_id" to JsonPrimitive(u(40)), "scope_id" to JsonPrimitive(u(30)), "channel_id" to JsonPrimitive(u(20)), "viewed_activity_version" to JsonPrimitive("7"))), version = 5)
        tower.seed("resource_view_states", u(902), JsonObject(linkedMapOf("resource_type" to JsonPrimitive("thread"), "resource_id" to JsonPrimitive(u(43)), "scope_id" to JsonPrimitive(u(30)), "channel_id" to JsonPrimitive(u(20)), "viewed_activity_version" to JsonPrimitive("1"))))
        // A newer manifest adds a resource type this build does not know: skipped, the read still succeeds.
        tower.seed("resource_view_states", u(903), JsonObject(linkedMapOf("resource_type" to JsonPrimitive("widget"), "resource_id" to JsonPrimitive(u(44)), "scope_id" to JsonPrimitive(u(30)), "channel_id" to JsonPrimitive(u(20)), "viewed_activity_version" to JsonPrimitive("2"))))
        val states = api.viewStates(ws, app).associateBy { it.id }
        assertEquals(7L, states.getValue("task:${u(40)}").viewedActivityVersion) // generic watermark wins
        assertEquals(9L, states.getValue("task:${u(40)}").activityVersion) // typed counters kept
        assertEquals(8L, states.getValue("task:${u(40)}").attentionActivityVersion)
        assertEquals(4L, states.getValue("task:${u(41)}").viewedActivityVersion) // typed-only resource unchanged
        assertEquals(0L, states.getValue("thread:${u(43)}").activityVersion) // generic-only: counters are never invented
        assertEquals(3, states.size)
    }

    @Test fun anUnreadableCounterListingFailsTheRefreshInsteadOfReturningWatermarksAlone() = rig {
        tower.seed("resource_view_states", u(901), JsonObject(linkedMapOf("resource_type" to JsonPrimitive("task"), "resource_id" to JsonPrimitive(u(40)), "scope_id" to JsonPrimitive(u(30)), "channel_id" to JsonPrimitive(u(20)), "viewed_activity_version" to JsonPrimitive("7"))))
        val failing = Rig(tower, ws, app, boundary)
        val broken = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse =
                if (URI(request.url).path.endsWith("/resource-view-states")) HttpResponse(404, "{}".toByteArray()) else failing.transport.send(request)
        }
        val api = TowerAPI(TowerClient(TowerOrigin(tower.origin), BoundaryGuardTransport(broken, boundary), identity)).also { it.appData = caps }
        try { api.viewStates(ws, app); fail("a partial list would clear the stored unread counters") } catch (e: studio.otherstuff.ambulando.core.transport.TowerError.Http) { assertEquals(404, e.status) }
    }

    @Test fun fullInboxRefreshMeasuresBothWatermarkAndCounterPagination() = runBlocking {
        val tower = FakeAppDataTower(ws, app)
        val typed = (0 until 4121).map { i ->
            tower.seed("resource_view_states", u(10000 + i), JsonObject(linkedMapOf(
                "resource_type" to JsonPrimitive("task"), "resource_id" to JsonPrimitive(u(1000 + i)),
                "scope_id" to JsonPrimitive(u(30)), "channel_id" to JsonPrimitive(u(20)), "viewed_activity_version" to JsonPrimitive("7"))))
            mapOf<String, Any?>("workspace_id" to ws, "resource_type" to "task", "resource_id" to u(1000 + i),
                "activity_version" to 9, "attention_activity_version" to 8, "viewed_activity_version" to 2)
        }
        val r = Rig(tower, ws, app, boundary, typed, typedPageSize = 200)
        r.resolve()
        val began = System.nanoTime()
        val states = r.api.viewStates(ws, app)
        val genericQueries = tower.requests.count { URI(it.url).path.endsWith("/tables/resource_view_states/query") }
        println("Full inbox ownRows=4121 genericQueries=$genericQueries typedCounterPages=${r.typedRequests.size} elapsedMs=${(System.nanoTime()-began)/1e6}")
        assertEquals(4121, states.size)
        assertEquals(21, genericQueries)
        assertEquals(21, r.typedRequests.size)
        assertTrue(states.all { it.activityVersion == 9L && it.attentionActivityVersion == 8L && it.viewedActivityVersion == 7L })
    }

    @Test fun scopeOrderReadsTheCallersOwnRowOrNothing() = rig {
        assertEquals(emptyList<String>(), api.scopeOrder(ws, app))
        tower.seed("scope_orders", u(7), JsonObject(mapOf("scope_ids" to kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive(u(31)), JsonPrimitive(u(30)))))))
        tower.seed("scope_orders", u(8), JsonObject(mapOf("scope_ids" to kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive(u(99)))))), actor = "ffffffff-ffff-4fff-8fff-ffffffffffff")
        assertEquals(listOf(u(31), u(30)), api.scopeOrder(ws, app))
    }

    private fun scopeApi(r: Rig) = ScopeChannelApi(r.identity, TestKeys.NPUB, TowerClient(TowerOrigin(r.tower.origin), BoundaryGuardTransport(r.transport, boundary), r.identity),
        WorkspaceRecord.parse(studio.otherstuff.ambulando.core.support.Fixtures.workspace(ws, "Winns").let { m -> studio.otherstuff.ambulando.core.transport.toJsonElement(m) as JsonObject }), r.caps)

    @Test fun savingTheScopeOrderIsAnInsertThenCasUpdatesAndAnotherSessionsEditIsReportedNotOverwritten() = rig {
        val scopes = scopeApi(this)
        assertEquals(listOf(u(31), u(30)), scopes.saveScopeOrder(listOf(u(31), u(30))))
        assertEquals(1, tower.rowsOf("scope_orders").size)
        assertEquals(listOf(u(30), u(31)), scopes.saveScopeOrder(listOf(u(30), u(31))))
        assertEquals(2L, tower.rowsOf("scope_orders").single().version)
        // Another session saves between this one's read and its write.
        tower.beforeHandle = ({ r: HttpRequest -> r.method == "PATCH" }) to {
            tower.otherDevice("scope_orders", tower.rowsOf("scope_orders").single().key, JsonObject(mapOf("scope_ids" to kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive(u(32)))))))
        }
        var newer: List<String>? = null
        try { scopes.saveScopeOrder(listOf(u(31), u(30)), onConflict = { newer = it }); fail("an overwrite") } catch (e: ManagementError.Conflict) { }
        assertEquals(listOf(u(32)), newer)
        assertEquals(JsonPrimitive(u(32)), (tower.rowsOf("scope_orders").single().data["scope_ids"] as kotlinx.serialization.json.JsonArray).single())
        assertTrue(typedRequests.isEmpty())
    }

    // MARK: Boundary guard

    private fun guard() = BoundaryGuardTransport(object : HttpTransport { override suspend fun send(request: HttpRequest) = HttpResponse(200, "{}".toByteArray()) }, boundary)

    private fun request(url: String, method: String = "POST") = HttpRequest(method, url, emptyMap(), null)

    @Test fun theGuardPassesOnlyThisBoundarysAppDataRoutes() = runBlocking {
        val g = guard()
        val base = "https://tower.example.com/api/v5/workspaces/$ws/apps/$app"
        for (path in listOf("$base/sync", "$base/batch", "$base/capabilities", "$base/tables/personal_pins/query", "$base/tables/personal_pins/rows/${u(1)}")) g.send(request(path))
        val refused = listOf(
            "https://tower.example.com/api/v5/workspaces/${u(99)}/apps/$app/sync", // another workspace
            "https://tower.example.com/api/v5/workspaces/$ws/apps/${TestKeys.syntheticNpub(9)}/sync", // another application
            "https://evil.example.com/api/v5/workspaces/$ws/apps/$app/sync", // another origin
            "$base/registration", "$base/manifest", "$base/manifest/approve", // administrator operations
            "$base/tables/personal_pins/rows/..%2f..", "https://tower.example.com/api/v5/workspaces/$ws/apps/$app/other",
        )
        for (url in refused) try { g.send(request(url)); fail("passed $url") } catch (e: BoundaryViolation) { }
    }
    @Test fun profile2UsesCanonicalInboxFieldsAndJoinsFilesWithTheirAuthorizedSourceActivity() = rig(
        FakeAppDataTower(ws, app, inboxProfile2 = true), typedView = listOf(
            mapOf("workspace_id" to ws, "resource_type" to "task", "resource_id" to u(40), "scope_id" to u(30), "channel_id" to u(20), "activity_version" to 9, "viewed_activity_version" to 999,
                "attention_activity_version" to 8, "row_version" to 3, "updated_at" to "2026-11-30T00:00:00Z", "inbox_version" to 999, "inbox_dismissed_activity_version" to 999, "inbox_unread_activity_version" to 999, "inbox_dismissed" to true),
            mapOf("workspace_id" to ws, "resource_type" to "file", "resource_id" to u(41), "scope_id" to u(30), "channel_id" to u(20), "activity_version" to 5, "inbox_version" to 3),
        ),
    ) {
        fun state(id: String, type: String = "task") = JsonObject(mapOf(
            "resource_type" to JsonPrimitive(type), "resource_id" to JsonPrimitive(id), "scope_id" to JsonPrimitive(u(31)), "channel_id" to JsonPrimitive(u(21)),
            "viewed_activity_version" to JsonPrimitive("7"), "inbox_version" to JsonPrimitive(2),
            "inbox_dismissed_activity_version" to JsonPrimitive("8"), "inbox_unread_activity_version" to JsonNull,
        ))
        tower.seed("resource_view_states", u(900), state(u(40)))
        tower.seed("resource_view_states", u(901), state(u(42))) // No source authorization: never materialized.
        tower.seed("file_resource_view_states", u(902), state(u(41), "file"))
        val states = api.viewStates(ws, app)
        val file = states.single { it.resourceType == ViewStateRecord.ResourceType.FILE }
        // The file joins its authorized source row exactly like the other kinds: source activity and location, private flags.
        assertEquals(5L, file.activityVersion); assertEquals(2L, file.inboxVersion)
        assertEquals(7L, file.viewedActivityVersion); assertEquals(8L, file.inboxDismissedActivityVersion)
        assertEquals(u(30), file.scopeId); assertEquals(u(20), file.channelId) // Never the private row's own location.
        assertEquals(true, file.inboxDismissed) // Dismissed through 8 covers the source activity 5; newer activity would resurface it.
        val result = states.single { it.resourceType == ViewStateRecord.ResourceType.TASK }
        assertEquals("task:${u(40)}", result.id); assertEquals(2L, result.inboxVersion); assertEquals(7L, result.viewedActivityVersion)
        assertEquals(false, result.inboxDismissed); assertEquals(null, result.inboxUnreadActivityVersion)
        assertEquals(u(30), result.scopeId); assertEquals(u(20), result.channelId) // State is never source authority.
        assertEquals(1, typedRequests.size)
        assertEquals(setOf("resource_view_states", "file_resource_view_states"), tower.requests.filter { it.url.endsWith("/query") }.map { URI(it.url).path.split('/').let { parts -> parts[parts.size - 2] } }.toSet())
    }

}
