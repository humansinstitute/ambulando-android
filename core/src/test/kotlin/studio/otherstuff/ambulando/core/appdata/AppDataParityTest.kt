package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import studio.otherstuff.ambulando.core.support.StubTransport
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.support.makeIdentity
import studio.otherstuff.ambulando.core.support.pathOf
import studio.otherstuff.ambulando.core.surfaces.PinRecord
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.ViewStateRecord
import studio.otherstuff.ambulando.core.transport.string

/**
 * Serializer parity with the schema worker's reference implementation (`ambulando/sol` `src/app-data`). The fixture is
 * generated from that code by a read-only script (derived keys, typed -> generic data, generic row -> typed shape,
 * request paths and bodies), so any drift in the Kotlin codecs fails here.
 */
class AppDataParityTest {
    private val fixture = TowerJson.parseToJsonElement(javaClass.getResource("/appdata/parity.json")!!.readText()).jsonObject
    private val ctx = fixture["ctx"]!!.jsonObject
    private val workspace = ctx.string("workspaceId")!!
    private val app = ctx.string("appNpub")!!
    private val cases = fixture["cases"]!!.jsonArray.map { it.jsonObject }

    private fun family(name: String) = AppDataFamily.entries.first { it.wire == name }

    @Test fun pinnedManifestMatchesTheSchemaWorkersArtefact() {
        assertEquals(fixture["artefact"]!!.jsonObject.string("checksum"), AppDataFamily.MANIFEST_CHECKSUM)
        assertEquals(1, AppDataFamily.MANIFEST_VERSION)
    }

    @Test fun derivedRowKeysAreByteIdenticalToTheReference() {
        for (d in fixture["derived"]!!.jsonArray.map { it.jsonObject }) {
            val parts = d["parts"]!!.jsonArray.map { (it as JsonPrimitive).content }.toTypedArray()
            assertEquals("${d.string("family")} ${parts.toList()}", d.string("id"), AppDataKeys.derivedRowId(family(d.string("family")!!), *parts))
        }
    }

    @Test fun typedToGenericDataMatchesTheReferenceForEveryFixture() {
        for (c in cases) {
            val typed = c["typed"]!!.jsonObject
            val data = c["data"]!!.jsonObject
            when (c.string("family")) {
                "personal_pin" -> {
                    val type = PinRecord.ResourceType.from(typed.string("resource_type"))!!
                    val built = AppDataCodecs.pinData(type, typed.string("resource_id")!!, typed.string("channel_id"), typed.string("scope_id"), typed.string("root_record_id"),
                        (typed["pinned"] as JsonPrimitive).content == "true", typed.string("pinned_at"), (typed["order_position"] as? JsonPrimitive)?.content?.toIntOrNull())
                    assertEquals(data, built)
                    // Copied typed pins keep their own id; only a pin first created by a client takes the derived key.
                    assertEquals(typed.string("id"), c.string("key"))
                }
                "resource_view_state" -> {
                    val type = ViewStateRecord.ResourceType.from(typed.string("resource_type"))!!
                    val viewed = (typed["viewed_activity_version"] as JsonPrimitive).content.toLong()
                    assertEquals(data, AppDataCodecs.viewStateData(type, typed.string("resource_id")!!, typed.string("scope_id")!!, typed.string("channel_id")!!, viewed))
                    assertEquals(c.string("key"), AppDataCodecs.newViewStateKey(type, typed.string("resource_id")!!))
                }
                "scope_order" -> {
                    assertEquals(data, AppDataCodecs.scopeOrderData(typed["scope_ids"]!!.jsonArray.map { (it as JsonPrimitive).content }))
                    assertEquals(c.string("key"), AppDataCodecs.newScopeOrderKey())
                }
            }
        }
    }

    @Test fun genericRowsDecodeToTheReferenceTypedShape() {
        for (c in cases) {
            val row = AppDataRow(c["stored"]!!.jsonObject)
            val back = c["back"]!!.jsonObject
            when (c.string("family")) {
                "personal_pin" -> {
                    val pin = AppDataCodecs.pinFromRow(row)
                    assertEquals(back.string("id"), pin.id)
                    assertEquals(back.string("resource_type"), pin.resourceType.wire)
                    assertEquals(back.string("resource_id"), pin.resourceId)
                    assertEquals(back.string("channel_id"), pin.channelId)
                    assertEquals(back.string("scope_id"), pin.scopeId)
                    assertEquals((back["pinned"] as JsonPrimitive).content == "true", pin.pinned)
                    assertEquals((back["order_position"] as? JsonPrimitive)?.content?.toIntOrNull(), pin.orderPosition)
                    assertEquals((back["row_version"] as JsonPrimitive).content.toLong(), pin.rowVersion)
                    assertEquals(back.string("workspace_id"), pin.workspaceId)
                    // The raw record keeps the typed fields the rest of the app reads (root record, actor, thread routing).
                    assertEquals(back.string("root_record_id"), pin.raw.string("root_record_id"))
                    assertEquals(back.string("actor_id"), pin.raw.string("actor_id"))
                }
                "resource_view_state" -> {
                    val state = AppDataCodecs.viewStateFromRow(row)
                    assertEquals(back.string("resource_type"), state.resourceType.wire)
                    assertEquals(back.string("resource_id"), state.resourceId)
                    assertEquals((back["viewed_activity_version"] as JsonPrimitive).content.toLong(), state.viewedActivityVersion)
                    assertEquals((back["row_version"] as JsonPrimitive).content.toLong(), state.rowVersion)
                    // Counters are server facts a generic row does not carry; they are never invented.
                    assertEquals(0L, state.activityVersion)
                    assertEquals(null, state.attentionActivityVersion)
                }
                "scope_order" -> {
                    val order = AppDataCodecs.scopeOrderFromRow(row)
                    assertEquals(back["scope_ids"]!!.jsonArray.map { (it as JsonPrimitive).content }, order.scopeIds)
                    assertEquals((back["row_version"] as JsonPrimitive).content.toLong(), order.rowVersion)
                }
            }
        }
    }

    @Test fun bigintWatermarksStayExactBeyondTwoToTheFiftyThird() {
        val big = cases.first { it.string("family") == "resource_view_state" && (it["typed"]!!.jsonObject["viewed_activity_version"] as JsonPrimitive).content.length > 16 }
        assertEquals("9223372036854775806", (big["data"]!!.jsonObject["viewed_activity_version"] as JsonPrimitive).content)
        assertEquals(9223372036854775806L, AppDataCodecs.viewStateFromRow(AppDataRow(big["stored"]!!.jsonObject)).viewedActivityVersion)
    }

    @Test fun refusesWhatTheTypedProjectionCannotHoldExactly() {
        val stored = cases.first { it.string("family") == "personal_pin" }["stored"]!!.jsonObject
        for (bad in listOf("9007199254740993", "0", "-1", "1.5")) {
            try {
                AppDataCodecs.pinFromRow(AppDataRow(JsonObject(stored + ("row_version" to JsonPrimitive(bad)))))
                fail("accepted row_version $bad")
            } catch (e: AppDataFormatError) { assertEquals("bad_row_version", e.code) }
        }
        try {
            AppDataCodecs.pinFromRow(AppDataRow(JsonObject(stored + ("deleted_at" to JsonPrimitive("2026-11-03T00:00:00+00:00")))))
            fail("tombstone decoded as a pin")
        } catch (e: AppDataFormatError) { assertEquals("tombstone_has_no_typed_row", e.code) }
    }

    @Test fun pinInvariantsMatchTheReference() {
        val u = { n: Int -> "00000000-0000-4000-8000-%012d".format(n) }
        val thread = AppDataCodecs.pinData(PinRecord.ResourceType.THREAD, u(10), null, null, null, true, null, null)
        assertEquals(u(10), thread.string("thread_id"))
        assertEquals(null, AppDataCodecs.pinData(PinRecord.ResourceType.TASK, u(10), null, null, null, true, null, null).string("thread_id"))
        // A typed file pin has no generic column value; it is refused rather than stored as something else.
        try { AppDataCodecs.pinData(PinRecord.ResourceType.FILE, u(1), null, null, null, true, null, null); fail() } catch (e: AppDataFormatError) { assertEquals("bad_pin_type", e.code) }
        assertTrue(!AppDataCodecs.canPin(PinRecord.ResourceType.FILE) && AppDataCodecs.canPin(PinRecord.ResourceType.CHANNEL))
        try { AppDataCodecs.scopeOrderData(listOf(u(1), u(1))); fail() } catch (e: AppDataFormatError) { assertEquals("bad_scope_order", e.code) }
        try { AppDataCodecs.viewStateData(ViewStateRecord.ResourceType.TASK, u(1), u(2), u(3), -1); fail() } catch (e: AppDataFormatError) { assertEquals("bad_counter", e.code) }
    }

    @Test fun requestsMatchTheReferenceBuilders() = runBlocking {
        val stub = StubTransport { 200 to mapOf("rows" to emptyList<Any>(), "has_more" to false, "after" to null) }
        val api = AppDataApi(TowerClient(TowerOrigin("https://tower.example.com"), stub, makeIdentity()), workspace, app)
        val requests = fixture["requests"]!!.jsonArray.map { it.jsonObject }.associateBy { it.string("name") }
        fun expected(name: String) = requests[name]!!["request"]!!.jsonObject

        fun check(name: String, sent: studio.otherstuff.ambulando.core.transport.HttpRequest) {
            val e = expected(name)
            assertEquals(name, e.string("method"), sent.method)
            assertEquals(name, e.string("path"), pathOf(sent.url))
            assertEquals(name, e["body"], sent.body?.let { TowerJson.parseToJsonElement(String(it)) } ?: kotlinx.serialization.json.JsonNull)
        }
        val pin = cases.first { it.string("family") == "personal_pin" }
        stub.setHandler { 200 to mapOf("status" to "committed", "client_mutation_id" to "x", "replayed" to false, "row" to pin["stored"]) }
        api.mutate(AppDataPlan(AppDataPlan.Op.INSERT, AppDataFamily.PERSONAL_PIN, pin.string("key")!!, "0", pin["data"]!!.jsonObject, "mut-1"))
        check("insert-pin", stub.recorded.last())
        api.mutate(AppDataPlan(AppDataPlan.Op.UPDATE, AppDataFamily.PERSONAL_PIN, pin.string("key")!!, "3", JsonObject(mapOf("pinned" to JsonPrimitive(false))), "mut-2"))
        check("update-pin", stub.recorded.last())
        stub.setHandler { 200 to mapOf("status" to "committed", "client_mutation_id" to "x", "replayed" to false, "row" to cases.first { it.string("family") == "resource_view_state" }["stored"]) }
        val viewKey = "00000000-0000-4000-8000-000000000008"
        api.mutate(AppDataPlan(AppDataPlan.Op.DELETE, AppDataFamily.RESOURCE_VIEW_STATE, viewKey, "6", JsonObject(emptyMap()), "mut-3"))
        check("delete-view", stub.recorded.last())
        stub.setHandler { 200 to mapOf("rows" to emptyList<Any>(), "has_more" to false, "after" to null) }
        api.query(AppDataFamily.PERSONAL_PIN, listOf(AppDataApi.Filter.eq("resource_type", "task"), AppDataApi.Filter.eq("resource_id", "00000000-0000-4000-8000-000000000040")), limit = 5)
        check("query-pins", stub.recorded.last())
        stub.setHandler { 200 to mapOf("rows" to emptyList<Any>(), "has_more" to false, "after" to null) }
        api.query(AppDataFamily.SCOPE_ORDER, after = "cur-1", limit = 200)
        check("query-orders-after", stub.recorded.last())
        stub.setHandler { 200 to mapOf("phase" to "snapshot", "rows" to emptyList<Any>(), "has_more" to false, "cursor" to "c") }
        api.sync(null, 100)
        check("sync-first", stub.recorded.last())
        api.sync("c", 50)
        check("sync-next", stub.recorded.last())
    }
}
