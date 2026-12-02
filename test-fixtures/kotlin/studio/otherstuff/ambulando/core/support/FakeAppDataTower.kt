package studio.otherstuff.ambulando.core.support

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerJson
import java.net.URI

/**
 * A synthetic NStack App Data v5 server for the Stage-1 personal families, with the documented semantics the client relies
 * on: CAS row versions (decimal strings), tombstones, immutable mutation receipts (replay, `mutation_id_reused`), per-actor
 * unique columns (422), keyset queries, bounded snapshot / delta sync with resets, atomic batches, and the neutral 404.
 * It records every request so tests can prove what was (and was not) sent. Not evidence of live Tower behaviour.
 */
class FakeAppDataTower(
    val workspaceId: String,
    val appNpub: String,
    val actorId: String = "a942733d-a8b4-44d2-b18f-6a1ef8c1f4d9",
    /** False answers every v5 route with the neutral 404 (not registered / no approved manifest). */
    var active: Boolean = true,
    var advertised: Boolean = true,
    var origin: String = "https://tower.example.com",
    var snapshotRowLimit: Int = 2000,
    /** Whether the atomic batch route exists (an older server answers it like a missing route). */
    var batchSupported: Boolean = true,
    var inboxProfile2: Boolean = false,
    val inboxIdentity: studio.otherstuff.ambulando.core.appdata.InboxProfiles.Identity = studio.otherstuff.ambulando.core.appdata.InboxProfiles.profile2,
    /** Storage manifest when it differs from the read profile (an additive storage upgrade); null reports the read identity. */
    var storageIdentity: studio.otherstuff.ambulando.core.appdata.InboxProfiles.Identity? = null,
) : HttpTransport {
    class Row(val table: String, val key: String, var data: JsonObject, var actor: String, var version: Long, var deletedAt: String?, val createdAt: String, var updatedAt: String)

    /** Tables whose binding the capabilities route reports as not active/verified. */
    val unverifiedTables = HashSet<String>()
    /** Tables absent from the approved manifest. */
    val missingTables = HashSet<String>()
    val rows = LinkedHashMap<String, Row>()
    private val receipts = HashMap<String, Pair<String, JsonObject>>()
    private val journal = ArrayList<Pair<Long, Row>>()
    private var position = 0L
    var epoch = 1
    val requests = ArrayList<HttpRequest>()
    private val snapshots = HashMap<String, List<Row>>()
    private val cursors = HashMap<String, Cursor>()
    private var counter = 0
    private var clock = 0
    /** Queue of forced failures: the next matching request answers this status and code instead. */
    val failures = ArrayDeque<Triple<(HttpRequest) -> Boolean, Int, String>>()
    /** Hide the next lost reply: the write commits, the client sees a transport failure. */
    var dropNextReplyFor: ((HttpRequest) -> Boolean)? = null
    /** Runs once before the next matching request is handled: a concurrent device writing in between. */
    var beforeHandle: Pair<(HttpRequest) -> Boolean, () -> Unit>? = null

    private data class Cursor(val kind: String, val position: Long, val epoch: Int, val snapshot: String?, val offset: Int, val query: String?, val after: String?)

    fun v5(request: HttpRequest) = URI(request.url).path.startsWith("/api/v5/")
    fun v5Requests() = requests.filter(::v5)
    fun typedRequests() = requests.filter { URI(it.url).path.startsWith("/api/v4/") }

    private fun now(): String = "2026-11-30T10:%02d:%02d.000000+00:00".format(clock / 60 % 60, clock++ % 60)

    /** Seeds a stored row as a previous device/migration would have written it. */
    fun seed(table: String, key: String, data: JsonObject, actor: String = actorId, version: Long = 1, deletedAt: String? = null): Row {
        val row = Row(table, key, data, actor, version, deletedAt, now(), now())
        rows[actor + "/" + table + "/" + key] = row
        record(row)
        return row
    }

    private fun record(row: Row) { journal.add(++position to snapshotOf(row)) }

    private fun snapshotOf(row: Row) = Row(row.table, row.key, row.data, row.actor, row.version, row.deletedAt, row.createdAt, row.updatedAt)

    private fun render(row: Row): JsonObject {
        val m = LinkedHashMap<String, JsonElement>(row.data)
        m["id"] = JsonPrimitive(row.key)
        m["workspace_id"] = JsonPrimitive(workspaceId)
        m["row_version"] = JsonPrimitive(row.version.toString())
        m["created_at"] = JsonPrimitive(row.createdAt)
        m["created_by_actor_id"] = JsonPrimitive(row.actor)
        m["updated_at"] = JsonPrimitive(row.updatedAt)
        m["updated_by_actor_id"] = JsonPrimitive(row.actor)
        m["deleted_at"] = row.deletedAt?.let { JsonPrimitive(it) } ?: JsonNull
        m["container_id"] = JsonNull
        return JsonObject(m)
    }

    private fun json(status: Int, body: Map<String, JsonElement>) = HttpResponse(status, JsonObject(body).toString().toByteArray())
    private fun code(status: Int, code: String) = json(status, mapOf("code" to JsonPrimitive(code)))
    private fun str(v: String) = JsonPrimitive(v)

    override suspend fun send(request: HttpRequest): HttpResponse {
        synchronized(requests) { requests.add(request) }
        val path = URI(request.url).path
        if (path == "/.well-known/nstack.json") return descriptor()
        if (!path.startsWith("/api/v5/")) return code(404, "unavailable")
        failures.firstOrNull { it.first(request) }?.let { failures.remove(it); return code(it.second, it.third) }
        beforeHandle?.let { (matches, action) -> if (matches(request)) { beforeHandle = null; action() } }
        val response = handle(request, path)
        if (dropNextReplyFor?.invoke(request) == true) { dropNextReplyFor = null; throw java.io.IOException("reply lost") }
        return response
    }

    private fun descriptor(): HttpResponse {
        val capabilities = mutableListOf<JsonElement>(str("flightdeck.pg"))
        if (advertised) capabilities.add(str("app-data.v5"))
        val tower = JsonObject(mapOf(
            "id" to str("tower"), "kind" to str("tower"), "endpoint" to str(origin), "version" to str("0.1.0"),
            "protocols" to JsonArray(listOf(str("https"), str("nip-98"))), "capabilities" to JsonArray(capabilities),
        ))
        return json(200, mapOf("schema" to str("org.wingman.nstack.services"), "schema_version" to JsonPrimitive(1), "services" to JsonArray(listOf(tower))))
    }

    private fun handle(request: HttpRequest, path: String): HttpResponse {
        val parts = path.removePrefix("/api/v5/workspaces/").split('/')
        // A member of a workspace this fake does not serve gets the real server's `not_installed` (no registration), not the neutral denial.
        if (parts.drop(3) == listOf("capabilities") && (!active || !parts[0].equals(workspaceId, ignoreCase = true))) return code(404, "not_installed")
        if (!active || !parts[0].equals(workspaceId, ignoreCase = true) || parts[2] != appNpub) return code(404, "unavailable")
        val rest = parts.drop(3)
        val body = request.body?.let { TowerJson.parseToJsonElement(String(it)) as JsonObject }
        return when {
            rest == listOf("capabilities") -> capabilities()
            rest == listOf("sync") -> sync(body!!)
            rest == listOf("batch") -> if (batchSupported) batch(body!!) else code(404, "unavailable")
            rest.size == 3 && rest[0] == "tables" && rest[2] == "query" -> query(rest[1], body!!)
            rest.size == 4 && rest[0] == "tables" && rest[2] == "rows" -> mutateOrRead(request, rest[1], rest[3], body)
            else -> code(404, "unavailable")
        }
    }

    private fun capabilities(): HttpResponse {
        val tables = (listOf("personal_pins", "resource_view_states", "scope_orders") + if (inboxProfile2) listOf("file_resource_view_states") else emptyList()).filter { it !in missingTables }.map { name ->
            val ok = name !in unverifiedTables
            JsonObject(mapOf(
                "name" to str(name), "profile" to str("MR"), "key_scope" to str("actor"), "policy_mode" to str("owner_only"),
                "binding" to JsonObject(mapOf("state" to str(if (ok) "active" else "missing"), "verified" to JsonPrimitive(ok))),
            ))
        }
        return json(200, (if (inboxProfile2) mapOf(
            "storage_manifest_version" to str((storageIdentity ?: inboxIdentity).version), "storage_manifest_sha256" to str((storageIdentity ?: inboxIdentity).checksum),
            "read_profile" to JsonObject(mapOf("version" to str(inboxIdentity.version), "verified" to JsonPrimitive(true))),
        ) else emptyMap()) + mapOf(
            "contract" to str("app-data-v5"), "app_slug" to str("ambulando"), "manifest_version" to str(if (inboxProfile2) inboxIdentity.version else "1"), "manifest_sha256" to str(if (inboxProfile2) inboxIdentity.checksum else "0".repeat(64)),
            "ready" to JsonPrimitive(unverifiedTables.isEmpty() && missingTables.isEmpty()), "tables" to JsonArray(tables),
            "limits" to JsonObject(mapOf("snapshot" to JsonObject(mapOf("max_rows" to JsonPrimitive(snapshotRowLimit), "max_bytes" to JsonPrimitive(8_000_000))))),
            "features" to JsonArray(listOf(str("atomic_batch"))),
        ))
    }

    private fun own(table: String) = rows.values.filter { it.table == table && it.actor == actorId }

    private fun mutateOrRead(request: HttpRequest, table: String, key: String, body: JsonObject?): HttpResponse {
        if (request.method == "GET") {
            val row = rows["$actorId/$table/$key"]?.takeIf { it.deletedAt == null } ?: return code(404, "unavailable")
            return json(200, mapOf("row" to render(row)))
        }
        val kind = when (request.method) { "POST" -> "insert"; "PATCH" -> "update"; else -> "delete" }
        body!!
        val mutation = (body["client_mutation_id"] as JsonPrimitive).content
        val hash = request.method + path(request) + body.toString()
        receipts[mutation]?.let { (h, result) ->
            if (h != hash) return code(409, "mutation_id_reused")
            val current = rows["$actorId/$table/$key"]
            return if (current == null) json(200, result + mapOf("replayed" to JsonPrimitive(true), "unavailable" to JsonPrimitive(true)) - "row")
            else json(200, result + mapOf("replayed" to JsonPrimitive(true)))
        }
        return when (val done = apply(table, key, kind, body)) {
            is Applied.Conflict -> json(409, mapOf("conflict" to JsonPrimitive(true), "row_version" to str(done.version), "row" to (done.row ?: JsonNull)))
            is Applied.Error -> code(done.status, done.code)
            is Applied.Ok -> {
                val result = mapOf("status" to str("committed"), "client_mutation_id" to str(mutation), "row" to done.row, "replayed" to JsonPrimitive(false))
                receipts[mutation] = hash to JsonObject(result)
                json(200, result)
            }
        }
    }

    private fun path(request: HttpRequest) = URI(request.url).path

    private sealed class Applied {
        data class Ok(val row: JsonObject) : Applied()
        data class Conflict(val version: String, val row: JsonObject?) : Applied()
        data class Error(val status: Int, val code: String) : Applied()
    }

    private fun apply(table: String, key: String, kind: String, input: JsonObject): Applied {
        val id = "$actorId/$table/$key"
        val current = rows[id]
        val expected = (input["expected_row_version"] as JsonPrimitive).content
        if ((current?.version ?: 0L).toString() != expected || (kind == "insert" && current != null) || (kind != "insert" && (current == null || current.deletedAt != null))) {
            return Applied.Conflict((current?.version ?: 0L).toString(), current?.let { render(it) })
        }
        val data = (input["data"] as? JsonObject) ?: JsonObject(emptyMap())
        if (kind == "insert") {
            // UNIQUE(created_by_actor_id, natural key): a second row for the same resource is a constraint violation.
            val natural = naturalKey(table, data)
            if (natural != null && own(table).any { naturalKey(table, it.data) == natural }) return Applied.Error(422, "constraint_violation")
            if (table == "personal_pins" && (data["resource_type"] as? JsonPrimitive)?.content == "file") return Applied.Error(400, "bad_text")
            val row = Row(table, key, data, actorId, 1, null, now(), now())
            rows[id] = row; record(row)
            return Applied.Ok(render(row))
        }
        current!!
        if (kind == "update") current.data = JsonObject(current.data + data) else current.deletedAt = now()
        current.version += 1; current.updatedAt = now(); record(current)
        return Applied.Ok(render(current))
    }

    private fun naturalKey(table: String, data: JsonObject): String? = when (table) {
        "personal_pins", "resource_view_states" -> "${(data["resource_type"] as? JsonPrimitive)?.content}:${(data["resource_id"] as? JsonPrimitive)?.content}"
        "scope_orders" -> "one"
        else -> null
    }

    private fun batch(body: JsonObject): HttpResponse {
        val mutation = (body["client_mutation_id"] as JsonPrimitive).content
        val hash = "batch" + body.toString()
        receipts[mutation]?.let { (h, result) -> return if (h != hash) code(409, "mutation_id_reused") else json(200, result + mapOf("replayed" to JsonPrimitive(true))) }
        val snapshotRows = rows.mapValues { Row(it.value.table, it.value.key, it.value.data, it.value.actor, it.value.version, it.value.deletedAt, it.value.createdAt, it.value.updatedAt) }
        val savedPosition = position; val savedJournal = journal.size
        val results = ArrayList<JsonElement>()
        for ((index, op) in (body["ops"] as JsonArray).withIndex()) {
            op as JsonObject
            val table = (op["table"] as JsonPrimitive).content
            val key = (op["key"] as JsonPrimitive).content
            when (val done = apply(table, key, (op["kind"] as JsonPrimitive).content, op)) {
                is Applied.Ok -> results.add(JsonObject(mapOf("table" to str(table), "key" to str(key), "row" to done.row)))
                is Applied.Conflict -> {
                    rows.clear(); rows.putAll(snapshotRows); position = savedPosition; while (journal.size > savedJournal) journal.removeLast()
                    return json(409, mapOf("conflict" to JsonPrimitive(true), "failed_index" to JsonPrimitive(index), "table" to str(table), "key" to str(key),
                        "row_version" to str(done.version), "row" to (done.row ?: JsonNull)))
                }
                is Applied.Error -> {
                    rows.clear(); rows.putAll(snapshotRows); position = savedPosition; while (journal.size > savedJournal) journal.removeLast()
                    return code(done.status, done.code)
                }
            }
        }
        val result = mapOf("status" to str("committed"), "client_mutation_id" to str(mutation), "results" to JsonArray(results), "replayed" to JsonPrimitive(false))
        receipts[mutation] = hash to JsonObject(result)
        return json(200, result)
    }

    private fun query(table: String, body: JsonObject): HttpResponse {
        if (table !in (setOf("personal_pins", "resource_view_states", "scope_orders") + if (inboxProfile2) setOf("file_resource_view_states") else emptySet())) return code(404, "unavailable")
        val limit = (body["limit"] as JsonPrimitive).content.toInt()
        val filters = (body["where"] as? JsonArray)?.map { it as JsonObject } ?: emptyList()
        var list = own(table).filter { it.deletedAt == null }.filter { row ->
            filters.all { f ->
                val column = (f["column"] as JsonPrimitive).content
                val expected = f["value"]
                val actual = row.data[column] ?: if (column == "id") JsonPrimitive(row.key) else JsonNull
                (f["op"] as JsonPrimitive).content == "eq" && actual == expected
            }
        }.sortedBy { it.key }
        (body["after"] as? JsonPrimitive)?.content?.let { after ->
            val c = cursors[after] ?: return code(409, "reset_required")
            list = list.filter { it.key > c.after!! }
        }
        val page = list.take(limit)
        val more = list.size > limit
        val after = if (more) "q${++counter}".also { cursors[it] = Cursor("query", 0, epoch, null, 0, null, page.last().key) } else null
        return json(200, mapOf("rows" to JsonArray(page.map { render(it) }), "after" to (after?.let { str(it) } ?: JsonNull), "has_more" to JsonPrimitive(more)))
    }

    private fun sync(body: JsonObject): HttpResponse {
        val limit = (body["limit"] as JsonPrimitive).content.toInt()
        val cursor = (body["cursor"] as? JsonPrimitive)?.content
        val state = if (cursor == null) null else cursors[cursor] ?: return code(409, "reset_required")
        if (state != null && state.epoch != epoch) return code(409, "reset_required")
        val ownRows = rows.values.filter { it.actor == actorId }
        if (state == null || state.kind == "snapshot") {
            val id: String
            val offset: Int
            val atPosition: Long
            if (state == null) {
                val all = ownRows.sortedWith(compareBy({ it.table }, { it.key })).map { snapshotOf(it) }
                if (all.size > snapshotRowLimit) return json(413, mapOf("code" to str("snapshot_limit"), "limits" to JsonObject(mapOf("max_rows" to JsonPrimitive(snapshotRowLimit), "max_bytes" to JsonPrimitive(8_000_000))),
                    "observed" to JsonObject(mapOf("rows_at_least" to JsonPrimitive(all.size))), "reason" to str("rows")))
                id = "s${++counter}"; snapshots[id] = all; offset = 0; atPosition = position
            } else { id = state.snapshot!!; offset = state.offset; atPosition = state.position }
            val all = snapshots[id] ?: return code(409, "reset_required")
            val page = all.drop(offset).take(limit)
            val more = offset + page.size < all.size
            val next = "c${++counter}"
            cursors[next] = if (more) Cursor("snapshot", atPosition, epoch, id, offset + page.size, null, null) else Cursor("delta", atPosition, epoch, null, 0, null, null)
            return json(200, mapOf("phase" to str("snapshot"), "rows" to JsonArray(page.map { entry(it, null, null) }), "has_more" to JsonPrimitive(more), "cursor" to str(next)))
        }
        val pending = journal.filter { it.first > state.position && it.second.actor == actorId }
        val page = pending.take(limit)
        val more = pending.size > limit
        val next = "c${++counter}"
        cursors[next] = Cursor("delta", if (more) page.last().first else position, epoch, null, 0, null, null)
        return json(200, mapOf("phase" to str("delta"), "rows" to JsonArray(page.map { entry(it.second, it.first, if (it.second.deletedAt != null) "delete" else "upsert") }),
            "has_more" to JsonPrimitive(more), "cursor" to str(next)))
    }

    private fun entry(row: Row, position: Long?, operation: String?): JsonObject {
        val m = linkedMapOf<String, JsonElement>("logical_table" to str(row.table), "id" to str("${row.actor}/${row.key}"), "row" to render(row))
        if (position != null) m["position"] = str(position.toString())
        if (operation != null) m["operation"] = str(operation)
        return JsonObject(m)
    }

    /** Server-side change made by another device, visible to the next sync. */
    fun otherDevice(table: String, key: String, patch: JsonObject) {
        val row = rows["$actorId/$table/$key"]!!
        row.data = JsonObject(row.data + patch); row.version += 1; row.updatedAt = now(); record(row)
    }

    fun rowsOf(table: String) = own(table)
}
