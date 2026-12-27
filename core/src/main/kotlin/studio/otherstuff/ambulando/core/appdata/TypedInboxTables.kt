package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.bool
import studio.otherstuff.ambulando.core.transport.jsonBody
import studio.otherstuff.ambulando.core.transport.obj
import studio.otherstuff.ambulando.core.transport.objects
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import studio.otherstuff.ambulando.core.transport.string

/** One write to an Inbox table. [key] is the row id; [container] is the Inbox channel for an insert. */
data class TypedRowOp(val table: String, val key: String, val kind: String, val expectedRowVersion: String, val data: JsonObject, val container: String? = null)

sealed interface TypedWrite {
    data class Committed(val rows: List<JsonObject>, val replayed: Boolean) : TypedWrite
    /** CAS or unique-constraint conflict: nothing was applied; [current] is the row Tower holds when readable. */
    data class Conflict(val code: String?, val current: JsonObject?) : TypedWrite
    data class Failed(val status: Int, val code: String?) : TypedWrite {
        val transient: Boolean get() = status == 408 || status == 425 || status == 429 || status in 500..599
    }
}

/**
 * The Inbox tables of one typed workspace through App Data v5 (`/apps/{app}/tables/...`, `/batch`), always reading and
 * writing with the approved profile's `x-nstack-app-data-manifest-version`. A write is sent exactly as planned, so the
 * same mutation id always has the same bytes and a lost answer is answered from Tower's receipt.
 */
class TypedInboxTables(private val client: TowerClient, workspaceId: String, appNpub: String, private val profileVersion: Long) {
    private val base = "/api/v5/workspaces/${workspaceId.lowercase()}/apps/$appNpub"
    private val headers get() = mapOf(TypedInboxInstaller.PROFILE_HEADER to profileVersion.toString())

    suspend fun verifyQuickDataProfile() {
        require(profileVersion == 11L)
        val reply = client.exchange("GET", "$base/capabilities", null, null, extraHeaders = headers)
        require(reply.status == 200)
        val capabilities = requireNotNull(parseJsonObjectOrNull(reply.body))
        val tables = listOf("quick_data_values", "quick_data_responses")
        require(capabilities.matchesTypedProfile(11, RoutinesSchema.QUICK_SHA, 11, RoutinesSchema.QUICK_SHA, tables) ||
            capabilities.matchesTypedProfile(11, RoutinesSchema.QUICK_SHA, 12, RoutinesSchema.HISTORY_SHA, tables))
    }

    private fun safe(value: String) { require(AppDataKeys.SAFE_ID.matches(value)) { "unsafe id" } }

    private fun rowBody(op: TypedRowOp, mutationId: String): JsonObject {
        val body = linkedMapOf<String, JsonElement>("client_mutation_id" to JsonPrimitive(mutationId), "expected_row_version" to JsonPrimitive(op.expectedRowVersion))
        if (op.kind != "delete") body["data"] = op.data
        op.container?.let { body["container_id"] = JsonPrimitive(it) }
        return JsonObject(body)
    }

    internal data class Request(val method: String, val path: String, val body: String)

    internal fun prepare(op: TypedRowOp, mutationId: String): Request {
        safe(op.key); safe(mutationId)
        val method = when (op.kind) { "insert" -> "POST"; "update" -> "PATCH"; "delete" -> "DELETE"; else -> error("kind") }
        return Request(method, "$base/tables/${op.table}/rows/${op.key}", jsonBody(rowBody(op, mutationId)).decodeToString())
    }

    suspend fun write(op: TypedRowOp, mutationId: String): TypedWrite = send(prepare(op, mutationId))

    internal suspend fun send(request: Request): TypedWrite {
        val r = client.exchange(request.method, request.path, null, request.body.encodeToByteArray(), extraHeaders = headers)
        val o = parseJsonObjectOrNull(r.body)
        return when {
            r.status in 200..299 -> TypedWrite.Committed(listOfNotNull(o?.obj("row")), o?.bool("replayed") == true)
            r.status == 409 || r.status == 422 -> TypedWrite.Conflict(o?.string("code"), o?.obj("row"))
            else -> TypedWrite.Failed(r.status, o?.string("code"))
        }
    }

    /** Atomic: every operation or none. Used for the claim and the finish of a selection. */
    suspend fun batch(mutationId: String, ops: List<TypedRowOp>): TypedWrite {
        safe(mutationId); require(ops.size in 1..100)
        val array = JsonArray(ops.map { op ->
            val m = linkedMapOf<String, JsonElement>("table" to JsonPrimitive(op.table), "key" to JsonPrimitive(op.key), "kind" to JsonPrimitive(op.kind), "expected_row_version" to JsonPrimitive(op.expectedRowVersion))
            if (op.kind != "delete") m["data"] = op.data
            op.container?.let { m["container_id"] = JsonPrimitive(it) }
            JsonObject(m)
        })
        val r = client.exchange("POST", "$base/batch", null, jsonBody(JsonObject(linkedMapOf("client_mutation_id" to JsonPrimitive(mutationId), "ops" to array))), extraHeaders = headers)
        val o = parseJsonObjectOrNull(r.body)
        return when {
            r.status in 200..299 && o?.string("status") == "committed" -> TypedWrite.Committed(o.objects("results").orEmpty().mapNotNull { it.obj("row") }, o.bool("replayed") == true)
            r.status == 409 || r.status == 422 -> TypedWrite.Conflict(o?.string("code"), o?.obj("row"))
            else -> TypedWrite.Failed(r.status, o?.string("code"))
        }
    }

    /** One visible row, or null for the neutral 404. */
    suspend fun read(table: String, key: String): JsonObject? {
        safe(key)
        val r = client.exchange("GET", "$base/tables/$table/rows/$key", null, null, extraHeaders = headers)
        if (r.status == 404) return null
        if (r.status !in 200..299) throw TypedInboxTablesException(r.status, parseJsonObjectOrNull(r.body)?.string("code"))
        return parseJsonObjectOrNull(r.body)?.obj("row")
    }

    /** Every visible live row of [table] (the container policy already limits them to the Inbox channel), paged to its end. */
    suspend fun rows(table: String, maxPages: Int = 50, where: JsonArray = JsonArray(emptyList()), limit: Int = 200): List<JsonObject> {
        val out = ArrayList<JsonObject>(); var after: String? = null; var pages = 0
        while (true) {
            if (++pages > maxPages) throw TypedInboxTablesException(0, "too_many_pages")
            val body = linkedMapOf<String, JsonElement>(
                "where" to where,
                "order" to JsonArray(listOf(JsonObject(linkedMapOf("column" to JsonPrimitive("id"), "direction" to JsonPrimitive("asc"))))),
                "limit" to JsonPrimitive(limit),
            )
            after?.let { body["after"] = JsonPrimitive(it) }
            val r = client.exchange("POST", "$base/tables/$table/query", null, jsonBody(JsonObject(body)), extraHeaders = headers)
            val o = parseJsonObjectOrNull(r.body)
            if (r.status !in 200..299 || o == null) throw TypedInboxTablesException(r.status, o?.string("code"))
            val items = o.objects("rows")
            if (profileVersion == 11L && table in setOf("quick_data_values", "quick_data_responses")) {
                if (items == null || items.size > limit || o.bool("has_more") == null ||
                    o.bool("reset_required") == true || o.bool("access_changed") == true ||
                    (o.bool("has_more") == true && (items.isEmpty() || o.string("after") == after))) {
                    throw TypedInboxTablesException(0, "quick_data_refresh_required")
                }
            }
            out += items.orEmpty().filter { it.string("deleted_at") == null }
            if (o.bool("has_more") != true) return out
            after = o.string("after") ?: throw TypedInboxTablesException(r.status, "malformed_cursor")
        }
    }
}

class TypedInboxTablesException(val status: Int, val code: String?) : Exception("HTTP $status ${code ?: ""}".trim(), null, false, false)
