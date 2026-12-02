package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.transport.Exchange
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.bool
import studio.otherstuff.ambulando.core.transport.flexibleLong
import studio.otherstuff.ambulando.core.transport.strings
import studio.otherstuff.ambulando.core.transport.isUUID
import studio.otherstuff.ambulando.core.transport.jsonBody
import studio.otherstuff.ambulando.core.transport.obj
import studio.otherstuff.ambulando.core.transport.objects
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import studio.otherstuff.ambulando.core.transport.string

/**
 * Signed client for NStack App Data v5 (`/api/v5/workspaces/{workspace}/apps/{app npub}/...`) for exactly one
 * workspace and application. It builds the request, sends it through [client] (so it inherits the boundary guard, gates
 * and NIP-98 payload hashing of the runtime's transport) and classifies the answer. It never chooses a route: whether a
 * family is generic here is [AppDataCapabilities]' decision, and a Tower that does not serve App Data is never asked.
 *
 * Reads and writes name only the three Stage-1 families Android handles. Registration and manifest management are
 * administrator operations and are deliberately not reachable from the client.
 */
class AppDataApi(
    private val client: TowerClient, val workspaceId: String, val appNpub: String,
    /**
     * The App Data read profile this client has verified against the workspace (the `x-nstack-app-data-manifest-version` value), or
     * null for the legacy profile, which sends no header. It is set only after discovery shows the profile approved and verified:
     * Tower refuses an unapproved profile explicitly, so it is never sent on a guess. When set it is on every request of this
     * client (capabilities, rows, batch, query, sync), retries included, because each call goes through [send].
     */
    val readProfile: String? = null,
) {
    init {
        require(isUUID(workspaceId)) { "workspace id" }
        require(AppDataKeys.isAppNpub(appNpub)) { "application npub" }
    }

    private val base = "/api/v5/workspaces/${workspaceId.lowercase()}/apps/$appNpub"

    private suspend fun send(method: String, path: String, body: ByteArray?): Exchange =
        client.exchange(method, path, null, body, extraHeaders = readProfile?.let { mapOf(PROFILE_HEADER to it) } ?: emptyMap())

    private fun rowPath(family: AppDataFamily, key: String): String {
        if (!AppDataKeys.SAFE_ID.matches(key)) throw AppDataFormatError("bad_key", key.take(16))
        return "$base/tables/${family.table}/rows/$key"
    }

    // MARK: Capabilities

    /** The workspace's App Data status, or null for 404 `not_installed` (typed); 404 `unavailable` and 503 throw [AppDataError.Http]. Read-only; it creates nothing. */
    suspend fun capabilities(): AppDataServerCapabilities? {
        val r = send("GET", "$base/capabilities", null)
        // Only the definite `not_installed` is typed. The neutral `unavailable` (not a member, app not enabled) is a refusal
        // that says nothing about installation, so it surfaces for the caller to treat as such.
        if (r.status == 404 && failure(r).code == "not_installed") return null
        if (r.status !in 200..299) throw AppDataError.Http(failure(r))
        val o = parse(r, "capabilities")
        if (o.string("contract") != "app-data-v5") throw AppDataError.Malformed("capabilities")
        val tables = (o.objects("tables") ?: throw AppDataError.Malformed("capabilities")).associate { t ->
            val name = t.string("name") ?: throw AppDataError.Malformed("capabilities")
            val binding = t.obj("binding")
            name to AppDataTableStatus(name, t.string("profile"), t.string("key_scope") ?: "global", t.string("policy_mode"),
                binding?.string("state") ?: "missing", binding?.bool("verified") == true)
        }
        val snapshot = o.obj("limits")?.obj("snapshot")
        return AppDataServerCapabilities(
            o.string("manifest_version") ?: throw AppDataError.Malformed("capabilities"), o.string("manifest_sha256"), o.bool("ready") == true, tables,
            flexibleLong(snapshot?.get("max_rows")), flexibleLong(snapshot?.get("max_bytes")), o.strings("features")?.toSet() ?: emptySet(),
        )
    }

    // MARK: Rows

    /** One of the caller's own rows, or null for the neutral 404 (missing, denied and foreign look the same). */
    suspend fun read(family: AppDataFamily, key: String): AppDataRow? {
        val r = send("GET", rowPath(family, key), null)
        if (r.status == 404) return null
        if (r.status !in 200..299) throw AppDataError.Http(failure(r))
        return row(parse(r, "row").obj("row"), family)
    }

    /**
     * Sends [plan] exactly as planned: the same plan always produces the same bytes, so a lost reply is answered from
     * the receipt (`replayed`) instead of applying twice. Conflicts and refusals are values, not exceptions; only a
     * transport failure or an unreadable 2xx throws.
     */
    suspend fun mutate(plan: AppDataPlan): AppDataMutation {
        val body = LinkedHashMap<String, JsonElement>()
        body["client_mutation_id"] = JsonPrimitive(plan.mutationId)
        body["expected_row_version"] = JsonPrimitive(plan.expectedRowVersion)
        when (plan.op) {
            AppDataPlan.Op.INSERT -> require(plan.expectedRowVersion == "0") { "an insert expects version 0" }
            AppDataPlan.Op.UPDATE, AppDataPlan.Op.DELETE -> require(plan.expectedRowVersion != "0") { "an update or delete needs the current row version" }
        }
        if (plan.op != AppDataPlan.Op.DELETE) body["data"] = plan.data
        val method = when (plan.op) { AppDataPlan.Op.INSERT -> "POST"; AppDataPlan.Op.UPDATE -> "PATCH"; AppDataPlan.Op.DELETE -> "DELETE" }
        val r = send(method, rowPath(plan.family, plan.key), jsonBody(JsonObject(body)))
        return mutation(r, plan.family)
    }

    /**
     * Atomic multi-row write (1-100 operations, one receipt). A CAS conflict rolls every operation back and names the
     * failed index with the current row; nothing is partially applied.
     */
    suspend fun batch(mutationId: String, plans: List<AppDataPlan>): AppDataBatch {
        require(plans.size in 1..MAX_BATCH) { "a batch holds 1 to $MAX_BATCH operations" }
        require(AppDataKeys.SAFE_ID.matches(mutationId)) { "mutation id" }
        require(plans.map { it.family to it.key }.toSet().size == plans.size) { "one operation per row" }
        val ops = JsonArray(plans.map { p ->
            val o = linkedMapOf<String, JsonElement>(
                "table" to JsonPrimitive(p.family.table), "key" to JsonPrimitive(p.key), "kind" to JsonPrimitive(p.op.wire),
                "expected_row_version" to JsonPrimitive(p.expectedRowVersion),
            )
            if (p.op != AppDataPlan.Op.DELETE) o["data"] = p.data
            JsonObject(o)
        })
        val r = send("POST", "$base/batch", jsonBody(JsonObject(linkedMapOf(
            "client_mutation_id" to JsonPrimitive(mutationId), "ops" to ops,
        ))))
        val o = parseJsonObjectOrNull(r.body)
        if (r.status == 409 && o?.bool("conflict") == true) {
            val current = o.obj("row")?.let { AppDataRow(it) }
            return AppDataBatch.Conflict(o.string("row_version") ?: "0", (o["failed_index"] as? JsonPrimitive)?.content?.toIntOrNull(), current)
        }
        if (r.status in 200..299) {
            if (o?.string("status") != "committed") throw AppDataError.Malformed("batch")
            val results = o.objects("results") ?: throw AppDataError.Malformed("batch")
            val rows = results.mapNotNull { it.obj("row")?.let(::AppDataRow) }
            return AppDataBatch.Committed(rows, o.bool("replayed") == true, unavailable = results.count { it.bool("unavailable") == true })
        }
        return AppDataBatch.Failed(failure(r))
    }

    // MARK: Queries

    /**
     * One keyset page. Filters must follow an index prefix the declaration provides; the server answers 400
     * `index_required` otherwise. A continuation (`after`) is bound to the query, the actor and the manifest version.
     */
    suspend fun query(family: AppDataFamily, where: List<Filter> = emptyList(), after: String? = null, limit: Int = PAGE_LIMIT): AppDataPage {
        require(limit in 1..PAGE_LIMIT) { "limit" }
        val body = linkedMapOf<String, JsonElement>(
            "where" to JsonArray(where.map { it.json() }),
            "order" to JsonArray(listOf(JsonObject(linkedMapOf("column" to JsonPrimitive("id"), "direction" to JsonPrimitive("asc"))))),
            "limit" to JsonPrimitive(limit),
        )
        if (after != null) body["after"] = JsonPrimitive(after)
        val r = send("POST", "$base/tables/${family.table}/query", jsonBody(JsonObject(body)))
        if (r.status !in 200..299) throw AppDataError.Http(failure(r))
        val o = parse(r, "query page")
        val rows = o.objects("rows")?.map { row(it, family) } ?: throw AppDataError.Malformed("query page")
        val hasMore = o.bool("has_more") == true
        val next = o.string("after")
        if (hasMore && next.isNullOrEmpty()) throw AppDataError.Malformed("query cursor")
        return AppDataPage(rows, next, hasMore)
    }

    /**
     * Every live row of [family] visible to the caller, by keyset paging. A reset (409 `reset_required`, e.g. a new
     * manifest version expired the continuation) restarts one fresh pass; a continuation that does not advance, or more
     * than [maxPages] pages, is reported rather than returned as if complete.
     */
    suspend fun queryAll(family: AppDataFamily, where: List<Filter> = emptyList(), maxPages: Int = 200): List<AppDataRow> {
        var restarted = false
        var rows = ArrayList<AppDataRow>()
        var after: String? = null
        val seen = HashSet<String>()
        var pages = 0
        while (true) {
            if (++pages > maxPages) throw AppDataError.TooManyPages
            val page = try {
                query(family, where, after)
            } catch (e: AppDataError.Http) {
                if (e.failure.status == 409 && e.failure.code == "reset_required" && !restarted) {
                    restarted = true; rows = ArrayList(); after = null; seen.clear(); continue
                }
                throw e
            }
            rows.addAll(page.rows)
            if (!page.hasMore) return rows
            val next = page.after ?: throw AppDataError.Malformed("query cursor")
            if (!seen.add(next)) throw AppDataError.Malformed("query cursor")
            after = next
        }
    }

    // MARK: Sync

    /** One sync call: a first call (no cursor) starts a bounded snapshot, a later one continues it or reads a delta. */
    suspend fun sync(cursor: String?, limit: Int = PAGE_LIMIT): AppDataSyncPage {
        require(limit in 1..PAGE_LIMIT) { "limit" }
        val body = linkedMapOf<String, JsonElement>("limit" to JsonPrimitive(limit))
        if (cursor != null) body["cursor"] = JsonPrimitive(cursor)
        val r = send("POST", "$base/sync", jsonBody(JsonObject(body)))
        val o = parseJsonObjectOrNull(r.body)
        if (r.status == 409 && o?.string("code") == "reset_required") return AppDataSyncPage.Reset(null)
        if (r.status == 413) {
            val limits = o?.obj("limits"); val observed = o?.obj("observed")
            throw AppDataError.SnapshotTooLarge(flexibleLong(limits?.get("max_rows")), flexibleLong(limits?.get("max_bytes")), flexibleLong(observed?.get("rows_at_least")), o?.string("reason"))
        }
        if (r.status !in 200..299) throw AppDataError.Http(failure(r))
        o ?: throw AppDataError.Malformed("sync page")
        if (o.bool("reset_required") == true || o.obj("access_changed") != null) {
            return AppDataSyncPage.Reset(o.obj("access_changed")?.string("access_revision"))
        }
        val entries = o.objects("rows") ?: throw AppDataError.Malformed("sync page")
        val changes = entries.mapNotNull { entry ->
            val table = entry.string("logical_table") ?: return@mapNotNull null
            // A table this client has no codec for is not an error (a newer manifest may add tables): it is skipped.
            if (AppDataFamily.forTable(table) == null) return@mapNotNull null
            val rowObject = entry.obj("row") ?: return@mapNotNull null
            AppDataChange(table, entry.string("id") ?: rowObject.string("id") ?: "", entry.string("operation"), AppDataRow(rowObject))
        }
        val hasMore = o.bool("has_more") == true
        val next = o.string("cursor")
        if (hasMore && next.isNullOrEmpty()) throw AppDataError.Malformed("sync cursor")
        return AppDataSyncPage.Rows(o.string("phase"), changes, hasMore, next)
    }

    /**
     * A full pass from [cursor] (null starts a snapshot) to its end. The result's cursor is the delta cursor to keep.
     * A reset in the middle discards what was collected and starts one fresh snapshot; a second reset is returned as such.
     * A snapshot over its bound throws [AppDataError.SnapshotTooLarge] - nothing is trimmed.
     */
    suspend fun syncAll(cursor: String?, maxPages: Int = 200): AppDataSyncResult {
        var restarted = false
        var current = cursor
        var changes = ArrayList<AppDataChange>()
        var snapshot = cursor == null
        var pages = 0
        while (true) {
            if (++pages > maxPages) throw AppDataError.TooManyPages
            when (val page = sync(current)) {
                is AppDataSyncPage.Reset -> {
                    if (restarted) return AppDataSyncResult.Reset(page.accessRevision)
                    restarted = true; current = null; changes = ArrayList(); snapshot = true
                }
                is AppDataSyncPage.Rows -> {
                    if (page.phase == "snapshot") snapshot = true
                    changes.addAll(page.changes)
                    val next = page.cursor
                    if (!page.hasMore) {
                        if (next.isNullOrEmpty()) throw AppDataError.Malformed("sync cursor")
                        return AppDataSyncResult.Complete(changes, next, snapshot, restarted)
                    }
                    if (next == null || next == current) throw AppDataError.Malformed("sync cursor")
                    current = next
                }
            }
        }
    }

    // MARK: Responses

    private fun row(o: JsonObject?, family: AppDataFamily): AppDataRow {
        o ?: throw AppDataError.Malformed(family.wire)
        val row = try { AppDataRow(o) } catch (e: AppDataFormatError) { throw AppDataError.Malformed(family.wire) }
        // Every row must be this workspace's own; a response naming another workspace is refused outright.
        if (row.workspaceId != null && row.workspaceId != workspaceId.lowercase()) throw AppDataError.Malformed(family.wire)
        return row
    }

    private fun parse(r: Exchange, what: String): JsonObject = parseJsonObjectOrNull(r.body) ?: throw AppDataError.Malformed(what)

    private fun mutation(r: Exchange, family: AppDataFamily): AppDataMutation {
        val o = parseJsonObjectOrNull(r.body)
        if (r.status == 409 && o?.bool("conflict") == true) {
            val current = o.obj("row")?.let { row(it, family) }
            return AppDataMutation.Conflict(o.string("row_version") ?: current?.rowVersionText ?: "0", current)
        }
        if (r.status in 200..299) {
            if (o?.string("status") != "committed") throw AppDataError.Malformed("mutation")
            val replayed = o.bool("replayed") == true
            if (o.bool("unavailable") == true) return AppDataMutation.Committed(null, replayed)
            return AppDataMutation.Committed(row(o.obj("row"), family), replayed)
        }
        return failure(r)
    }

    private fun failure(r: Exchange): AppDataMutation.Failed {
        val o = parseJsonObjectOrNull(r.body)
        val code = o?.string("code") ?: o?.string("error")
        return AppDataMutation.Failed(r.status, code, classify(r.status, code))
    }

    sealed class AppDataBatch {
        data class Committed(val rows: List<AppDataRow>, val replayed: Boolean, val unavailable: Int) : AppDataBatch()
        data class Conflict(val currentRowVersion: String, val failedIndex: Int?, val current: AppDataRow?) : AppDataBatch()
        data class Failed(val failure: AppDataMutation.Failed) : AppDataBatch()
    }

    /** A where-clause; operators and the index rule are the server's (`eq`, `neq`, `is_null`, `in`, `lt`, `lte`, `gt`, `gte`, `prefix`). */
    data class Filter(val column: String, val op: String, val value: JsonElement) {
        fun json() = JsonObject(linkedMapOf("column" to JsonPrimitive(column), "op" to JsonPrimitive(op), "value" to value))

        companion object {
            fun eq(column: String, value: String) = Filter(column, "eq", JsonPrimitive(value))
        }
    }

    companion object {
        /** Selects the App Data read profile on v5 calls. Legacy clients omit it and keep the manifest-1 view. */
        const val PROFILE_HEADER = "x-nstack-app-data-manifest-version"
        const val PAGE_LIMIT = 200
        const val MAX_BATCH = 100

        /** The single place a status becomes a kind; mirrors the documented 402/403/404/409/413/422/429/503 semantics. */
        fun classify(status: Int, code: String?): FailureKind = when {
            status == 401 || status == 403 -> FailureKind.DENIED
            status == 402 -> FailureKind.PAYMENT_REQUIRED
            status == 404 -> FailureKind.UNAVAILABLE
            status == 409 -> FailureKind.REFUSED
            status == 413 -> FailureKind.TOO_LARGE
            status == 422 -> FailureKind.CONSTRAINT
            status == 429 -> FailureKind.RATE_LIMITED
            status == 408 || status == 425 || status in 500..599 -> FailureKind.TRANSIENT
            else -> FailureKind.INVALID
        }
    }
}

/** The result of a complete sync pass. */
sealed class AppDataSyncResult {
    /** [snapshot] is true when the changes are the complete authorized set (a first pass), false for a delta. */
    data class Complete(val changes: List<AppDataChange>, val cursor: String, val snapshot: Boolean, val restarted: Boolean) : AppDataSyncResult()
    data class Reset(val accessRevision: String?) : AppDataSyncResult()
}
