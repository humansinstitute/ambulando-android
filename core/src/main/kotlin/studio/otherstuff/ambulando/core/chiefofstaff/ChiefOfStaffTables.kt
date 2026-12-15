package studio.otherstuff.ambulando.core.chiefofstaff

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import studio.otherstuff.ambulando.core.appdata.TypedChiefOfStaffInstaller
import studio.otherstuff.ambulando.core.appdata.TypedChiefOfStaffPackage
import studio.otherstuff.ambulando.core.appdata.TypedChiefOfStaffState
import studio.otherstuff.ambulando.core.appdata.TypedInboxInstaller
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.bool
import studio.otherstuff.ambulando.core.transport.jsonBody
import studio.otherstuff.ambulando.core.transport.obj
import studio.otherstuff.ambulando.core.transport.objects
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import studio.otherstuff.ambulando.core.transport.string

/** Why the topic index cannot be shown. Never answered by reading a File: the index lives only in the NStack tables. */
enum class IndexUnavailableReason {
    /** The reviewed Chief of Staff tables are not installed yet; the workspace owner approves them in NStack Schema. */
    NEEDS_APPROVAL,
    /** Ambulando App Data is not installed (or not at the version the tables extend) on this workspace. */
    NOT_INSTALLED,
    /** The workspace runs a manifest this build has no reviewed tables for. */
    UNSUPPORTED,
    /** The cohort's one-off migration from the old index File was not finished (an operator step). */
    NOT_MIGRATED,
    /** The server could not be reached or refused; nothing was concluded. Retry. */
    UNAVAILABLE,
}

/**
 * The Chief of Staff topic index as NStack App Data tables, read by keyset query (docs/chief-of-staff-tables.md). This is the only
 * place a topic index is read from: when the tables are not ready the result says why ([Read.Unavailable]) and no File is read.
 * The rows are assembled into the documents the parser, correction replay and UI work with.
 */
internal object ChiefOfStaffTables {
    private const val PAGE = 200
    private const val MAX_PAGES = 400

    sealed interface Read {
        /** The tables are ready and this cohort has no status row yet: the hourly job has not run since setup. */
        data object NoIndexYet : Read
        /** The tables cannot serve this cohort right now, for [reason] (and server [code] when there is one). */
        data class Unavailable(val reason: IndexUnavailableReason, val code: String? = null) : Read
        data class Active(
            val profileVersion: Long,
            val jobStatus: JsonObject,
            val jobStatusVersion: String,
            val ontology: JsonObject,
            val ontologyVersion: String,
            val corrections: JsonObject,
            val correctionsVersion: String,
            val identity: TypedChiefOfStaffState.Ready? = null,
        ) : Read
    }

    /** `<first 10 hex of sha256(cohort id)>.<logical id>`: row ids are global per table, so they carry the cohort. */
    fun rowId(cohortId: String, logicalId: String): String = Sha256Hex.of(cohortId).take(10) + "." + logicalId

    private fun base(workspaceId: String, appNpub: String) = "/api/v5/workspaces/${workspaceId.lowercase()}/apps/$appNpub"

    private fun headers(profileVersion: Long) = mapOf(TypedInboxInstaller.PROFILE_HEADER to profileVersion.toString())

    /** A full read of every table also picks up deletions a `changed_at` delta may not carry; one is made at least this often. */
    private const val FULL_REFRESH_MILLIS = 24L * 60 * 60 * 1000

    /**
     * Reads the cohort's rows. With a [cache] the rows already held are kept and only rows changed since the last read are fetched
     * (`changed_at`/`authored_at` >= the cached high-water mark, merged by id); without one, or on [forceFull], every page is read.
     * A failed read leaves the cache untouched.
     */
    suspend fun read(
        client: TowerClient, workspaceId: String, appNpub: String, ownerNpub: String, agentNpub: String, assignmentEpoch: Int, channelId: String,
        pkg: TypedChiefOfStaffPackage,
        cache: CosRowStore? = null, channelRaw: JsonObject = JsonObject(emptyMap()), forceFull: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): Read {
        val state = TypedChiefOfStaffInstaller(client, workspaceId, appNpub, pkg).state()
        val profileVersion = when (state) {
            is TypedChiefOfStaffState.Ready -> state.profileVersion
            is TypedChiefOfStaffState.NeedsApproval -> return Read.Unavailable(IndexUnavailableReason.NEEDS_APPROVAL)
            TypedChiefOfStaffState.NotInstalled -> return Read.Unavailable(IndexUnavailableReason.NOT_INSTALLED)
            is TypedChiefOfStaffState.Unsupported -> return Read.Unavailable(IndexUnavailableReason.UNSUPPORTED)
            is TypedChiefOfStaffState.Unavailable -> return Read.Unavailable(IndexUnavailableReason.UNAVAILABLE, state.code)
        }
        val cohortId = ChiefOfStaffContract.cohortId(ownerNpub, agentNpub, assignmentEpoch)
        val statusKey = rowId(cohortId, "current")
        val statusResponse = client.exchange("GET", "${base(workspaceId, appNpub)}/tables/cos_job_status/rows/$statusKey", null, null, extraHeaders = headers(profileVersion))
        if (statusResponse.status == 404) return Read.NoIndexYet
        if (statusResponse.status !in 200..299) return Read.Unavailable(IndexUnavailableReason.UNAVAILABLE, "http_${statusResponse.status}")
        val status = parseJsonObjectOrNull(statusResponse.body)?.obj("row") ?: return Read.Unavailable(IndexUnavailableReason.UNAVAILABLE, "malformed_status_row")
        if (status.string("deleted_at") != null) return Read.NoIndexYet
        if (status.string("container_id") != channelId) return Read.Unavailable(IndexUnavailableReason.UNAVAILABLE, "status_row_boundary")
        // A row still on `files`/`imported` means the one-off migration from the old index File was started but not finished.
        if (status.string("storage_phase") != "active") return Read.Unavailable(IndexUnavailableReason.NOT_MIGRATED)

        val held = cache?.load()?.takeIf { it.identity == state && it.profileVersion == profileVersion && it.channelId == channelId && it.cohortId == cohortId }
        val delta = held != null && !forceFull && now >= held.fullAt && now - held.fullAt < FULL_REFRESH_MILLIS
        val merged = LinkedHashMap<String, Map<String, JsonObject>>()
        val high = LinkedHashMap<String, String>()
        var changed = held == null || !delta
        for ((table, order) in DELTA_TABLES) {
            val heldRows = held?.tables?.get(table).orEmpty()
            val since = if (delta) held?.high?.get(table) else null
            // A delta needs a high-water mark; a table that holds rows but has none is read in full.
            val incremental = delta && (since != null || heldRows.isEmpty())
            val fetched = queryRows(client, workspaceId, appNpub, profileVersion, table, channelId, order, if (incremental) since else null)
            val byId = LinkedHashMap<String, JsonObject>(if (incremental) heldRows else emptyMap())
            for (row in fetched) {
                val id = row.string("id") ?: continue
                if (row.string("deleted_at") != null) { if (byId.remove(id) != null) changed = true }
                else if (byId.put(id, row) != row) changed = true
            }
            merged[table] = byId
            (fetched.mapNotNull { it.text(order) } + listOfNotNull(if (incremental) since else null)).maxOrNull()?.let { high[table] = it }
        }
        val coverage = queryAll(client, workspaceId, appNpub, profileVersion, "cos_coverage", channelId, "section")
        merged["cos_coverage"] = coverage.mapNotNull { r -> r.string("id")?.let { it to r } }.toMap()
        if (held != null && (held.tables["cos_coverage"] != merged["cos_coverage"] || held.status != status || held.channel != channelRaw)) changed = true
        // The status row is read first and again last: a phase change mid-read must not mix two states of the index.
        val after = client.exchange("GET", "${base(workspaceId, appNpub)}/tables/cos_job_status/rows/$statusKey", null, null, extraHeaders = headers(profileVersion))
        val statusAfter = parseJsonObjectOrNull(after.body)?.obj("row")
        if (after.status !in 200..299 || statusAfter?.string("storage_phase") != "active") return Read.Unavailable(IndexUnavailableReason.UNAVAILABLE, "storage_changed_during_read")

        // Nothing changed since the last read: the stored copy is already right (it can be megabytes, so it is not rewritten).
        if (changed) cache?.save(CosRowSnapshot(profileVersion, cohortId, channelId, channelRaw, if (delta) held!!.fullAt else now, status, merged, high, state))
        return assemble(
            profileVersion, status, merged.getValue("cos_topics").values, merged.getValue("cos_evidence").values,
            merged.getValue("cos_corrections").values, coverage, workspaceId, ownerNpub, appNpub, agentNpub, cohortId, assignmentEpoch,
        ).copy(identity = state)
    }

    /** The documents the parser and UI work with, from a local row copy only (no network). */
    fun assembleCached(snapshot: CosRowSnapshot, workspaceId: String, ownerNpub: String, appNpub: String, agentNpub: String, assignmentEpoch: Int): Read.Active =
        assemble(
            snapshot.profileVersion, snapshot.status, snapshot.rows("cos_topics"), snapshot.rows("cos_evidence"), snapshot.rows("cos_corrections"),
            snapshot.rows("cos_coverage"), workspaceId, ownerNpub, appNpub, agentNpub, snapshot.cohortId, assignmentEpoch,
        ).copy(identity = snapshot.identity)

    private val DELTA_TABLES = listOf("cos_topics" to "changed_at", "cos_evidence" to "changed_at", "cos_corrections" to "authored_at")

    private fun assemble(
        profileVersion: Long, status: JsonObject, topicRows: Collection<JsonObject>, evidenceRows: Collection<JsonObject>,
        correctionRows: Collection<JsonObject>, coverageRows: Collection<JsonObject>,
        workspaceId: String, ownerNpub: String, appNpub: String, agentNpub: String, cohortId: String, assignmentEpoch: Int,
    ): Read.Active {
        val topics = topicRows.sortedWith(compareBy({ it.text("changed_at") ?: "" }, { it.string("id") ?: "" }))
        val evidence = evidenceRows.sortedWith(compareBy({ it.text("changed_at") ?: "" }, { it.string("id") ?: "" }))
        val corrections = correctionRows.sortedWith(compareBy({ it.text("authored_at") ?: "" }, { it.string("id") ?: "" }))
        val coverage = coverageRows.toList()
        val coverageDoc = coverageDocument(coverage)
        val jobStatus = jobStatusDocument(status, coverageDoc, workspaceId, ownerNpub, appNpub, cohortId)
        val ontology = ontologyDocument(topics, evidence, status, coverageDoc, workspaceId, ownerNpub, appNpub, agentNpub, cohortId, assignmentEpoch, jobStatus)
        val correctionDoc = correctionsDocument(corrections, workspaceId, ownerNpub, appNpub, cohortId, assignmentEpoch)
        return Read.Active(
            profileVersion, jobStatus, "row:${status.string("row_version")}",
            ontology, token(topics + evidence), correctionDoc, token(corrections),
        )
    }

    private fun token(rows: List<JsonObject>): String =
        Sha256Hex.of(rows.map { "${it.string("id")}@${it.string("row_version")}" }.sorted().joinToString("\n")).take(32)

    /** Every visible row of [table] in this cohort channel, by keyset pages of 200 (not snapshot sync, which caps at 10,000 rows). */
    suspend fun queryAll(client: TowerClient, workspaceId: String, appNpub: String, profileVersion: Long, table: String, channelId: String, order: String): List<JsonObject> =
        queryRows(client, workspaceId, appNpub, profileVersion, table, channelId, order, null).filter { it.string("deleted_at") == null }

    /** Rows of this cohort channel including soft-deleted ones, optionally only those whose [order] column is >= [since]. */
    suspend fun queryRows(client: TowerClient, workspaceId: String, appNpub: String, profileVersion: Long, table: String, channelId: String, order: String, since: String?): List<JsonObject> {
        val out = ArrayList<JsonObject>()
        var after: String? = null
        val seen = HashSet<String>()
        for (page in 0 until MAX_PAGES) {
            val body = linkedMapOf<String, JsonElement>(
                "where" to JsonArray(listOfNotNull(
                    JsonObject(linkedMapOf("column" to JsonPrimitive("container_id"), "op" to JsonPrimitive("eq"), "value" to JsonPrimitive(channelId))),
                    since?.let { JsonObject(linkedMapOf("column" to JsonPrimitive(order), "op" to JsonPrimitive("gte"), "value" to JsonPrimitive(it))) },
                )),
                "order" to JsonArray(listOf(JsonObject(linkedMapOf("column" to JsonPrimitive(order), "direction" to JsonPrimitive("asc"))))),
                "limit" to JsonPrimitive(PAGE),
            )
            after?.let { body["after"] = JsonPrimitive(it) }
            val r = client.exchange("POST", "${base(workspaceId, appNpub)}/tables/$table/query", null, jsonBody(JsonObject(body)), extraHeaders = headers(profileVersion))
            val o = parseJsonObjectOrNull(r.body)
            if (r.status !in 200..299 || o == null) throw ChiefOfStaffError.Offline("Topic index table $table could not be read (HTTP ${r.status}).")
            val rows = o.objects("rows") ?: throw ChiefOfStaffError.Integrity("Topic index table $table returned no rows list.")
            out += rows.filter { it.string("container_id") == channelId }
            if (o.bool("has_more") != true) return out
            val next = o.string("after") ?: throw ChiefOfStaffError.Integrity("Topic index table $table has an invalid cursor.")
            if (!seen.add(next) || rows.isEmpty()) throw ChiefOfStaffError.Integrity("Topic index table $table has a repeating cursor.")
            after = next
        }
        throw ChiefOfStaffError.Integrity("Topic index table $table is larger than this build reads.")
    }

    // --- Rows to documents (the inverse of scripts/chief-of-staff/tables.mjs) ---

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull == true
    private fun parseObject(text: String?): JsonObject = text?.takeIf { it.isNotBlank() }?.let { TowerJson.parseToJsonElement(it) as? JsonObject } ?: JsonObject(emptyMap())
    private fun parseArray(text: String?): JsonArray = text?.takeIf { it.isNotBlank() }?.let { TowerJson.parseToJsonElement(it) as? JsonArray } ?: JsonArray(emptyList())

    /** A record's columns over its body, minus the fields the record never had (`_absent`), so nothing is added on the way back. */
    private fun restore(record: Map<String, JsonElement>, body: JsonObject): JsonObject {
        val absent = (body["_absent"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet().orEmpty()
        val merged = LinkedHashMap<String, JsonElement>()
        body.forEach { (k, v) -> if (k != "_absent" && k != "_orig") merged[k] = v }
        record.forEach { (k, v) -> merged[k] = v }
        // NStack normalises timestamps it stores; the exact text the document had travels in the body.
        (body["_orig"] as? JsonObject)?.forEach { (k, v) -> merged[k] = v }
        absent.forEach { merged.remove(it) }
        return JsonObject(merged)
    }

    fun topicOf(row: JsonObject): JsonObject = restore(
        linkedMapOf<String, JsonElement>(
            "id" to JsonPrimitive(row.text("topic_key").orEmpty()),
            "name" to JsonPrimitive(row.text("name").orEmpty()),
            "kind" to JsonPrimitive(row.text("kind").orEmpty()),
            "aliases" to parseArray(row.text("aliases_json")),
            "description" to JsonPrimitive(row.text("description").orEmpty()),
            "archived" to JsonPrimitive(row.flag("archived")),
            "source_origin" to JsonPrimitive(row.text("source_origin") ?: "discovered"),
        ).also { m -> row.text("topic_updated_at")?.let { m["updated_at"] = JsonPrimitive(it) } },
        parseObject(row.text("body_json")),
    )

    fun evidenceOf(row: JsonObject): JsonObject = restore(
        linkedMapOf<String, JsonElement>(
            "id" to JsonPrimitive(row.text("evidence_key").orEmpty()),
            "topic_id" to JsonPrimitive(row.text("topic_key").orEmpty()),
            "source_type" to JsonPrimitive(row.text("source_type").orEmpty()),
            "record_id" to JsonPrimitive(row.text("record_id").orEmpty()),
            "channel_id" to (row.text("channel_id")?.let(::JsonPrimitive) ?: JsonNull),
            "thread_id" to (row.text("thread_id")?.let(::JsonPrimitive) ?: JsonNull),
            "source_title" to JsonPrimitive(row.text("source_title").orEmpty()),
            "explanation" to JsonPrimitive(row.text("explanation").orEmpty()),
            "score" to JsonPrimitive((row["score_bp"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.div(10000.0) ?: 0.0),
            "status" to JsonPrimitive(row.text("status") ?: "active"),
            "pinned" to JsonPrimitive(row.flag("pinned")),
        ).also { m ->
            row.text("channel_name")?.let { m["channel_name"] = JsonPrimitive(it) }
            row.text("evidence_updated_at")?.let { m["updated_at"] = JsonPrimitive(it) }
        },
        parseObject(row.text("body_json")),
    )

    private fun coverageDocument(rows: List<JsonObject>): JsonObject {
        val summary = rows.firstOrNull { it.text("section") == "summary" }?.let { parseObject(it.text("payload_json")) } ?: JsonObject(emptyMap())
        val unsupported = rows.filter { it.text("section") == "unsupported" }
            .sortedBy { (it["seq"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0 }
            .flatMap { parseArray(it.text("payload_json")) }
        return JsonObject(LinkedHashMap(summary).also { it["unsupported_inputs"] = JsonArray(unsupported) })
    }

    private fun jobStatusDocument(row: JsonObject, coverage: JsonObject, workspaceId: String, ownerNpub: String, appNpub: String, cohortId: String): JsonObject {
        val body = parseObject(row.text("body_json"))
        fun nullable(key: String): JsonElement = row.text(key)?.let(::JsonPrimitive) ?: JsonNull
        return buildJsonObject {
            put("schema", ChiefOfStaffContract.SCHEMA_JOB_STATUS)
            put("schema_version", 1)
            put("workspace_id", workspaceId.lowercase())
            put("workspace_owner_npub", ownerNpub)
            put("app_npub", appNpub)
            put("cohort_id", cohortId)
            put("assignment_epoch", (row["epoch"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 1)
            put("bound_agent_npub", row.text("bound_agent_npub").orEmpty())
            put("assignment_revision_seen", (row["assignment_revision_seen"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0)
            put("schedule_state", row.text("schedule_state").orEmpty())
            put("autopilot_job_id", nullable("autopilot_job_id"))
            put("pipeline_definition_id", nullable("pipeline_definition_id"))
            put("cron_expression", nullable("cron_expression"))
            put("timezone", nullable("timezone"))
            put("last_run_at", nullable("last_run_at"))
            put("last_success_at", nullable("last_success_at"))
            put("last_error", nullable("last_error"))
            put("topic_count", (row["topic_count"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0)
            put("evidence_count", (row["evidence_count"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0)
            put("cursor_summary", nullable("cursor_summary"))
            put("coverage", coverage)
            put("updated_at", body.text("updated_at") ?: row.text("changed_at").orEmpty())
        }
    }

    private fun ontologyDocument(
        topicRows: List<JsonObject>, evidenceRows: List<JsonObject>, status: JsonObject, coverage: JsonObject,
        workspaceId: String, ownerNpub: String, appNpub: String, agentNpub: String, cohortId: String, assignmentEpoch: Int, jobStatus: JsonObject,
    ): JsonObject {
        val redirects = LinkedHashMap<String, JsonElement>()
        val topics = ArrayList<JsonObject>()
        val replayTopics = ArrayList<JsonElement>()
        for (row in topicRows) {
            row.text("merged_into")?.let { redirects[row.text("topic_key").orEmpty()] = JsonPrimitive(it) }
            if (row.flag("visible")) topics += topicOf(row)
            row.text("raw_json")?.let { replayTopics += parseObject(it) }
        }
        val evidence = ArrayList<JsonObject>()
        val replayEvidence = ArrayList<JsonElement>()
        for (row in evidenceRows) {
            if (row.flag("visible")) evidence += evidenceOf(row)
            row.text("raw_json")?.let { replayEvidence += parseObject(it) }
        }
        return buildJsonObject {
            put("schema", ChiefOfStaffContract.SCHEMA_ONTOLOGY)
            put("schema_version", 1)
            put("workspace_id", workspaceId.lowercase())
            put("workspace_owner_npub", ownerNpub)
            put("app_npub", appNpub)
            put("cohort_id", cohortId)
            put("assignment_epoch", assignmentEpoch)
            put("cohort_kind", "owner_agent_private")
            put("agent_npub", agentNpub)
            put("organisation_rules_version", 3)
            put("snapshot_revision", (status["snapshot_revision"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0)
            put("assignment_revision_seen", (jobStatus["assignment_revision_seen"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0)
            put("generated_at", jobStatus.text("last_success_at") ?: jobStatus.text("updated_at").orEmpty())
            put("coverage", coverage)
            put("topics", JsonArray(topics))
            put("evidence", JsonArray(evidence))
            put("topic_redirects", JsonObject(redirects))
            put("correction_replay", buildJsonObject {
                put("schema_version", 1)
                put("topics", JsonArray(replayTopics))
                put("evidence", JsonArray(replayEvidence))
            })
        }
    }

    private fun correctionsDocument(rows: List<JsonObject>, workspaceId: String, ownerNpub: String, appNpub: String, cohortId: String, assignmentEpoch: Int): JsonObject {
        val corrections = rows.map { row ->
            val full = parseObject(row.text("payload_json"))
            val payload = JsonObject(full.filterKeys { it != "_orig" })
            val originalCreatedAt = (full["_orig"] as? JsonObject)?.text("created_at")
            JsonObject(LinkedHashMap<String, JsonElement>().also { m ->
                m["id"] = JsonPrimitive(row.text("correction_key").orEmpty())
                m["kind"] = JsonPrimitive(row.text("kind").orEmpty())
                row.text("topic_key")?.let { m["topic_id"] = JsonPrimitive(it) }
                payload.forEach { (k, v) -> m[k] = v }
                m["created_by_npub"] = JsonPrimitive(row.text("author_npub").orEmpty())
                m["created_at"] = JsonPrimitive(originalCreatedAt ?: row.text("authored_at").orEmpty())
            })
        }
        return buildJsonObject {
            put("schema", ChiefOfStaffContract.SCHEMA_CORRECTIONS)
            put("schema_version", 1)
            put("workspace_id", workspaceId.lowercase())
            put("workspace_owner_npub", ownerNpub)
            put("app_npub", appNpub)
            put("cohort_id", cohortId)
            put("assignment_epoch", assignmentEpoch)
            put("corrections", JsonArray(corrections))
            put("updated_at", rows.mapNotNull { it.text("authored_at") }.maxOrNull() ?: "1970-01-01T00:00:00Z")
        }
    }

    /** The row an owner or the agent appends for one correction (insert-only, idempotent by its id). */
    fun correctionData(cohortId: String, epoch: Int, correction: ChiefOfStaffCorrection): JsonObject {
        val whole = correction.toJson()
        val payload = JsonObject(whole.filterKeys { it !in setOf("id", "kind", "topic_id", "created_by_npub", "created_at") } + ("_orig" to buildJsonObject { put("created_at", correction.createdAt) }))
        val payloadText = TowerJson.encodeToString(JsonObject.serializer(), payload)
        if (payloadText.length > 24576) throw ChiefOfStaffError.Invalid("This correction is too large to save.")
        return buildJsonObject {
            put("cohort_id", cohortId)
            put("epoch", epoch)
            put("correction_key", correction.id)
            put("kind", correction.kind)
            correction.topicId?.let { put("topic_key", it) }
            put("payload_json", payloadText)
            put("author_npub", correction.createdByNpub)
            put("authored_at", correction.createdAt)
        }
    }
}
