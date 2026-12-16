package studio.otherstuff.ambulando.core.chiefofstaff

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.TypedChiefOfStaffPackage
import studio.otherstuff.ambulando.core.crypto.IdentityService
import studio.otherstuff.ambulando.core.crypto.VaultSecretStore
import studio.otherstuff.ambulando.core.nostr.Bech32
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerAPI
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.state
import studio.otherstuff.ambulando.core.store.setState
import studio.otherstuff.ambulando.core.appdata.AppSchemaInstallationStatus
import studio.otherstuff.ambulando.core.appdata.TypedChiefOfStaffState
import java.net.URI
import java.nio.file.Files

/**
 * The Android reader of the Chief of Staff topic index tables, against rows written by scripts/chief-of-staff (the fixture is
 * produced by that code's own tests): keyset reads, the cutover gates, correction rows, and the Files fallbacks.
 */
class ChiefOfStaffTablesTest {
    private val pkg = TypedChiefOfStaffPackage.bundled()
    private val profile = pkg.profiles.maxByOrNull { it.version }!!
    private val ws = "11111111-1111-4111-8111-111111111111"
    private val scopeId = "33333333-3333-4333-8333-333333333333"
    private val channelId = "66666666-6666-4666-8666-666666666661"
    private val ownerActor = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1"
    private val agentActor = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2"
    private val ownerNpub = Bech32.encode("npub", ByteArray(32) { 1 })
    private val agentNpub = Bech32.encode("npub", ByteArray(32) { 2 })
    private val appNpub = Bech32.encode("npub", ByteArray(32) { 4 })
    private val cohortId = ChiefOfStaffContract.cohortId(ownerNpub, agentNpub, 1)
    private val fixture = TowerJson.parseToJsonElement(java.io.File("../scripts/chief-of-staff/fixtures/table-rows.v1.json").readText()).jsonObject

    private class MemoryVault : VaultSecretStore {
        private var stored: ByteArray? = null
        override fun read() = stored?.copyOf()
        override fun write(data: ByteArray) { stored = data.copyOf() }
    }

    private fun identity(): IdentityService {
        val id = IdentityService(java.io.File(Files.createTempDirectory("cos-tables-id").toFile(), "vault"), MemoryVault())
        runBlocking { id.importIdentity(Bech32.encode("nsec", ByteArray(32) { 1 }), "123456") }
        return id
    }

    private fun swap(text: String) = text.replace("COHORT", cohortId).replace("OWNER", ownerNpub).replace("AGENT", agentNpub).replace("CHANNEL", channelId)

    /** One stored row: the writer's data plus the system fields the server adds. */
    private fun stored(table: String, logical: String, data: JsonObject, version: Int = 1): JsonObject {
        val withCohort = TowerJson.parseToJsonElement(swap(data.toString())).jsonObject
        return JsonObject(withCohort + mapOf(
            "id" to JsonPrimitive(ChiefOfStaffTables.rowId(cohortId, swap(logical))), "row_version" to JsonPrimitive(version.toString()),
            "container_id" to JsonPrimitive(channelId), "deleted_at" to kotlinx.serialization.json.JsonNull,
            "changed_at" to JsonPrimitive("2026-12-04T00:00:%02d+00:00".format(version)),
        ))
    }

    private fun fixtureRows(key: String): List<JsonObject> =
        fixture.getValue(key).jsonArray.map { stored(key, it.jsonObject.getValue("logical").jsonPrimitive.content, it.jsonObject.getValue("data").jsonObject) }

    private fun statusRow(phase: String): JsonObject = JsonObject(stored("cos_job_status", "current", fixture.getValue("status").jsonObject).let { row ->
        TowerJson.parseToJsonElement(swap(row.toString())).jsonObject + mapOf(
            "id" to JsonPrimitive(ChiefOfStaffTables.rowId(cohortId, "current")), "storage_phase" to JsonPrimitive(phase),
            "bound_agent_npub" to JsonPrimitive(agentNpub), "epoch" to JsonPrimitive(1),
        )
    })

    private inner class Tower(
        var phase: String? = "active", var installedVersion: Long = profile.version, var installedSha: String = profile.sha256,
        var capabilitiesStatus: Int = 200, var evidenceExtra: List<JsonObject> = emptyList(),
    ) : HttpTransport {
        val requests = mutableListOf<String>()
        /** `table` to the `gte` lower bound sent with the query, when any. */
        val sinceSent = mutableListOf<Pair<String, String?>>()
        var fault = ""
        var storage: AppSchemaInstallationStatus? = null
        var account = ownerNpub
        var workspace = ws
        var channel = channelId
        fun current() = account == ownerNpub && workspace == ws && channel == channelId
        val attempts = mutableListOf<HttpRequest>()
        val inserts = mutableListOf<JsonObject>()
        val rows = mutableMapOf<String, MutableList<JsonObject>>()
        init {
            rows["cos_topics"] = fixtureRows("topics").toMutableList()
            rows["cos_evidence"] = fixtureRows("evidence").toMutableList()
            rows["cos_corrections"] = fixtureRows("corrections").toMutableList()
            rows["cos_coverage"] = fixtureRows("coverage").toMutableList()
        }
        private fun json(status: Int, o: JsonObject) = HttpResponse(status, o.toString().toByteArray())
        private fun grant(id: String, perms: List<String>) = buildJsonObject { put("principal_type", "actor"); put("principal_id", id); put("permissions", JsonArray(perms.map(::JsonPrimitive))) }

        override suspend fun send(request: HttpRequest): HttpResponse {
            val path = URI(request.url).path
            requests += "${request.method} ${path.substringAfter("/workspaces/")}"
            val sub = path.substringAfter("/apps/$appNpub/", "")
            return when {
                path.endsWith("/scopes") -> json(200, buildJsonObject { put("scopes", buildJsonArray { add(buildJsonObject { put("id", scopeId); put("workspace_id", ws); put("name", "Home"); put("kind", "scope") }) }) })
                path.endsWith("/scopes/$scopeId/channels") -> json(200, buildJsonObject { put("channels", buildJsonArray { add(buildJsonObject {
                    put("id", channelId); put("scope_id", scopeId); put("workspace_id", ws); put("name", "Chief of Staff Index"); put("kind", "channel")
                    put("metadata", ChiefOfStaffContract.cohortChannelMetadata(ws, appNpub, ownerNpub, agentNpub, 1))
                }) }) })
                path.endsWith("/channels/$channelId/grants") -> json(200, buildJsonObject { put("complete", true); put("grants", buildJsonArray {
                    add(grant(ownerActor, listOf("channel.read", "file.read", "file.write", "channel.manage", "channel.grants.manage")))
                    add(grant(agentActor, listOf("channel.read", "file.read", "file.write")))
                }) })
                path.endsWith("/members") -> json(200, buildJsonObject { put("members", buildJsonArray {
                    add(buildJsonObject { put("actor", buildJsonObject { put("actor_id", ownerActor); put("npub", ownerNpub); put("kind", "human"); put("display_name", "Pete") }) })
                    add(buildJsonObject { put("actor", buildJsonObject { put("actor_id", agentActor); put("npub", agentNpub); put("kind", "agent"); put("display_name", "Rick") }) })
                }) })
                sub == "capabilities" -> if (capabilitiesStatus != 200) json(capabilitiesStatus, buildJsonObject { put("code", "app_data_unavailable") }) else json(200, buildJsonObject {
                    put("app_slug", "ambulando")
                    put("manifest_version", installedVersion.toString())
                    put("manifest_sha256", installedSha)
                    put("read_profile", buildJsonObject { put("version", installedVersion.toString()); put("verified", true) })
                    put("contract", "app-data-v5"); put("storage_manifest_version", (storage?.version ?: installedVersion).toString()); put("storage_manifest_sha256", storage?.sha256 ?: installedSha); put("ready", true)
                    put("tables", buildJsonArray { pkg.tables.forEach { add(buildJsonObject { put("name", it); put("binding", buildJsonObject { put("state", "active"); put("verified", true) }) }) } })
                })
                sub.startsWith("tables/cos_job_status/rows/") -> if (phase == null) json(404, buildJsonObject { put("code", "unavailable") }) else json(200, buildJsonObject { put("row", statusRow(phase!!)) })
                Regex("tables/(cos_[a-z_]+)/query").matchEntire(sub) != null -> {
                    val table = Regex("tables/(cos_[a-z_]+)/query").matchEntire(sub)!!.groupValues[1]
                    val body = TowerJson.parseToJsonElement(request.body!!.toString(Charsets.UTF_8)).jsonObject
                    assertEquals(profile.version.toString(), request.headers["x-nstack-app-data-manifest-version"])
                    val wheres = body.getValue("where").jsonArray.map { it.jsonObject }
                    val where = wheres.first()
                    assertEquals("container_id", where.getValue("column").jsonPrimitive.content)
                    assertEquals(channelId, where.getValue("value").jsonPrimitive.content)
                    assertEquals(200, body.getValue("limit").jsonPrimitive.content.toInt())
                    val gte = wheres.getOrNull(1)
                    if (gte != null) assertEquals("gte", gte.getValue("op").jsonPrimitive.content)
                    sinceSent += table to gte?.getValue("value")?.jsonPrimitive?.content
                    val all = (rows[table].orEmpty() + if (table == "cos_evidence") evidenceExtra else emptyList())
                        .filter { r -> gte == null || (r[gte.getValue("column").jsonPrimitive.content]?.jsonPrimitive?.content ?: "") >= gte.getValue("value").jsonPrimitive.content }
                    val start = body["after"]?.jsonPrimitive?.content?.toInt() ?: 0
                    val page = all.drop(start).take(200)
                    val more = start + 200 < all.size
                    json(200, buildJsonObject { put("rows", JsonArray(page)); put("has_more", more); if (more) put("after", (start + 200).toString()) })
                }
                request.method == "POST" && sub.startsWith("tables/cos_corrections/rows/") -> {
                    val body = TowerJson.parseToJsonElement(request.body!!.toString(Charsets.UTF_8)).jsonObject
                    attempts += request
                    if (fault == "offline") throw java.io.IOException()
                    val key = sub.substringAfterLast('/')
                    if (rows.getValue("cos_corrections").any { it.getValue("id").jsonPrimitive.content == key }) json(409, buildJsonObject { put("code", "conflict") })
                    else {
                        inserts += body
                        rows.getValue("cos_corrections") += JsonObject(body.getValue("data").jsonObject + mapOf("id" to JsonPrimitive(key), "row_version" to JsonPrimitive("1"), "container_id" to JsonPrimitive(channelId),
                            "workspace_id" to JsonPrimitive(ws)))
                        if (fault == "conflict" || fault == "historical") {
                            val saved = rows.getValue("cos_corrections")
                            val receipt = saved.last()
                            saved[saved.lastIndex] = JsonObject(receipt + mapOf("payload_json" to JsonPrimitive("{}"), "row_version" to JsonPrimitive("2")))
                            if (fault == "historical") return json(200, buildJsonObject { put("replayed", true); put("row", receipt) })
                            return json(409, buildJsonObject {})
                        }
                        if (fault == "lost") throw java.io.IOException()
                        when (fault) {
                            "account" -> account = agentNpub
                            "workspace" -> workspace = scopeId
                            "channel" -> channel = scopeId
                        }
                        json(201, buildJsonObject { put("row", buildJsonObject { put("id", key) }) })
                    }
                }
                request.method == "GET" && sub.startsWith("tables/cos_corrections/rows/") -> {
                    val key = sub.substringAfterLast('/')
                    rows.getValue("cos_corrections").firstOrNull { it.getValue("id").jsonPrimitive.content == key }?.let { json(200, buildJsonObject { put("row", it) }) } ?: json(404, buildJsonObject { put("code", "unavailable") })
                }
                else -> json(404, buildJsonObject { })
            }
        }
    }

    private class MemoryRows : CosRowStore {
        var snapshot: CosRowSnapshot? = null
        override suspend fun load() = snapshot
        override suspend fun save(snapshot: CosRowSnapshot) { this.snapshot = CosRowSnapshot.decode(snapshot.encode()) } // through the wire form, as the store does
        override suspend fun clear() { snapshot = null }
    }
    private suspend fun TowerAPI.readCached(cache: CosRowStore, forceFull: Boolean = false) =
        readChiefOfStaffCohort(ws, ownerNpub, appNpub, ownerNpub, agentNpub, 1, tablesPackage = pkg, rowCache = cache, forceFull = forceFull)

    @Test fun aRefreshWithTheRowCopyFetchesOnlyRowsChangedSinceAndMergesThemByIdIncludingDeletions() = runBlocking {
        val tower = Tower(); val cache = MemoryRows(); val client = api(tower)
        val first = client.readCached(cache) as CohortLoadResult.Ready
        assertTrue("the first read is full", tower.sinceSent.all { it.second == null })
        assertEquals(2, first.ontology.topics.size)
        // The row copy alone renders the same index, with no network.
        val offline = cohortFromSnapshot(cache.snapshot!!, ws, ownerNpub, appNpub, agentNpub, 1) as CohortLoadResult.Ready
        assertEquals(first.ontology.topics, offline.ontology.topics)
        assertEquals(first.ontology.evidence, offline.ontology.evidence)
        assertEquals(first.corrections.corrections, offline.corrections.corrections)
        assertEquals(first.channel.id, offline.channel.id)
        assertEquals(first.identity, offline.identity)
        assertNotNull(offline.identity)
        val legacy = TowerJson.parseToJsonElement(cache.snapshot!!.encode()).jsonObject - "identity"
        val oldSnapshot = CosRowSnapshot.decode(JsonObject(legacy).toString())!!
        assertNull(cohortFromSnapshot(oldSnapshot, ws, ownerNpub, appNpub, agentNpub, 1)!!.identity)

        // The server renames one topic and adds another (both with a newer changed_at).
        tower.sinceSent.clear()
        val topics = tower.rows.getValue("cos_topics")
        val changed = JsonObject(topics[0] + mapOf("name" to JsonPrimitive("Renamed By Delta"), "changed_at" to JsonPrimitive("2026-12-09T00:00:00+00:00"), "row_version" to JsonPrimitive("2")))
        val added = JsonObject(topics[1] + mapOf("id" to JsonPrimitive("added.topic"), "topic_key" to JsonPrimitive("added-topic"), "name" to JsonPrimitive("Added By Delta"), "changed_at" to JsonPrimitive("2026-12-09T00:00:01+00:00")))
        topics[0] = changed; topics += added
        val second = client.readCached(cache) as CohortLoadResult.Ready
        val topicQuery = tower.sinceSent.filter { it.first == "cos_topics" }
        assertEquals("the delta starts at the cached high-water mark", listOf<String?>("2026-12-04T00:00:01+00:00"), topicQuery.map { it.second })
        assertTrue(tower.sinceSent.filter { it.first != "cos_coverage" }.all { it.second != null })
        assertEquals(setOf("Renamed By Delta", "Platform Suite Architecture", "Added By Delta"), second.ontology.topics.map { it.name }.toSet())
        // A soft-deleted row leaves the copy.
        tower.rows.getValue("cos_topics")[topics.indexOf(added)] = JsonObject(added + mapOf("deleted_at" to JsonPrimitive("2026-12-09T01:00:00+00:00"), "changed_at" to JsonPrimitive("2026-12-09T01:00:00+00:00")))
        val third = client.readCached(cache) as CohortLoadResult.Ready
        assertEquals(setOf("Renamed By Delta", "Platform Suite Architecture"), third.ontology.topics.map { it.name }.toSet())
        // An explicit retry reads everything again.
        tower.sinceSent.clear()
        client.readCached(cache, forceFull = true)
        assertTrue(tower.sinceSent.filter { it.first != "cos_coverage" }.all { it.second == null })
    }

    @Test fun aFailedRefreshLeavesTheRowCopyAndALossOfAccessDropsIt() = runBlocking {
        val tower = Tower(); val cache = MemoryRows(); val client = api(tower)
        client.readCached(cache)
        val before = cache.snapshot!!.encode()
        tower.rows["cos_topics"] = mutableListOf()
        tower.phase = "imported"
        assertEquals(CohortLoadResult.IndexUnavailable(IndexUnavailableReason.NOT_MIGRATED), client.readCached(cache))
        assertEquals("only an active read replaces the copy", before, cache.snapshot!!.encode())
        // Another viewer never gets the owner+agent copy.
        val store = studio.otherstuff.ambulando.core.store.LocalStore(Files.createTempDirectory("cos-rows").toFile())
        ChiefOfStaffRowCache.store(store, "c1", ws, appNpub).save(cache.snapshot!!)
        assertNotNull(ChiefOfStaffRowCache.cachedCohort(store, "c1", ws, appNpub, ownerNpub, ownerNpub, agentNpub, 1))
        assertNull(ChiefOfStaffRowCache.cachedCohort(store, "c1", ws, appNpub, ownerNpub, Bech32.encode("npub", ByteArray(32) { 9 }), agentNpub, 1))
        assertNull("another epoch is another cohort", ChiefOfStaffRowCache.cachedCohort(store, "c1", ws, appNpub, ownerNpub, ownerNpub, agentNpub, 2))
        ChiefOfStaffRowCache.clear(store, "c1", ws, appNpub)
        assertNull(ChiefOfStaffRowCache.cachedCohort(store, "c1", ws, appNpub, ownerNpub, ownerNpub, agentNpub, 1))
    }

    private fun api(tower: Tower) = TowerAPI(TowerClient(TowerOrigin("https://tower.invalid"), tower, identity()))
    private suspend fun TowerAPI.read(viewer: String = ownerNpub) =
        readChiefOfStaffCohort(ws, ownerNpub, appNpub, viewer, agentNpub, 1, tablesPackage = pkg)

    @Test fun anActiveCohortReadsFromTablesAndAssemblesTheDocumentsTheFilesHold() = runBlocking {
        val tower = Tower()
        val ready = api(tower).read() as CohortLoadResult.Ready
        assertEquals(profile.version, ready.tableProfileVersion)
        val expected = fixture.getValue("expected").jsonObject
        assertEquals(2, ready.ontology.topics.size)
        assertEquals(setOf("Chief of Staff", "Platform Suite Architecture"), ready.ontology.topics.map { it.name }.toSet())
        // The cross-language contract: every field of every record survives, including the unknown ones and the exact timestamps.
        val cos = ready.ontology.topics.first { it.name == "Chief of Staff" }
        assertEquals(expected.getValue("topics").jsonArray.first { it.jsonObject.getValue("name").jsonPrimitive.content == "Chief of Staff" }, cos.raw)
        assertEquals("2026-12-01T01:02:03.000Z", cos.updatedAt)
        assertEquals("Keep a living index", cos.purpose)
        assertEquals(2, ready.ontology.evidence.size)
        assertEquals(0.9399, ready.ontology.evidence.first { it.id == "ev_aaaaaaaaaaaaaaaa" }.score, 1e-9)
        assertTrue(ready.ontology.hasCorrectionReplay)
        // The replay overlay is the visible records plus the sparse raw ones the correction replay needs (merged topic, rejected link).
        assertEquals(setOf("Chief of Staff", "Platform Suite Architecture", "Canopy Relay Sync"), ready.ontology.correctionReplayTopics!!.map { it.name }.toSet())
        assertEquals(3, ready.ontology.correctionReplayEvidence!!.size)
        assertEquals(2, ready.corrections.corrections.size)
        // The merge correction is replayed over the preserved raw topic exactly as for the Files.
        assertEquals(setOf("Platform Suite Architecture", "Chief of Staff"), ready.applied.topics.map { it.name }.toSet())
        assertEquals("healthy", ready.jobStatus.scheduleState)
        assertEquals(3, ready.jobStatus.coverage.unsupportedInputs.size)
        assertEquals(listOf("message", "thread"), ready.jobStatus.coverage.supportedTypes)
        // Keyset pages only: never the snapshot sync (10,000-row cap) and never a Files read.
        assertTrue(tower.requests.none { "/sync" in it || "/files" in it })
        assertTrue(tower.requests.any { "tables/cos_evidence/query" in it })
    }

    @Test fun keysetPagingReadsEveryRowBeyondOnePageAndBeyondTheSnapshotCeilingByDesign() = runBlocking {
        val template = fixtureRows("evidence").first()
        val extra = (0 until 450).map { i ->
            JsonObject(template + mapOf("id" to JsonPrimitive("page.ev_%016d".format(i)), "evidence_key" to JsonPrimitive("ev_%016d".format(i)), "record_id" to JsonPrimitive("aaaaaaaa-0000-4000-8000-%012d".format(i))))
        }
        val tower = Tower(evidenceExtra = extra)
        val ready = api(tower).read() as CohortLoadResult.Ready
        assertEquals(452, ready.ontology.evidence.size)
        assertEquals(3, tower.requests.count { "tables/cos_evidence/query" in it })
    }

    @Test fun whenTheTablesAreNotReadyTheIndexIsUnavailableWithAReasonAndNoFileIsEverRead() = runBlocking {
        // Version 4 is itself readable (the keyword update is optional); the unapproved state is the Inbox base under version 4.
        val base = pkg.profiles.minByOrNull { it.version }!!.base
        for ((gate, expected) in listOf(
            Tower(phase = "imported") to CohortLoadResult.IndexUnavailable(IndexUnavailableReason.NOT_MIGRATED),
            Tower(installedVersion = base.version, installedSha = base.sha256!!) to CohortLoadResult.IndexUnavailable(IndexUnavailableReason.NEEDS_APPROVAL),
            Tower(installedVersion = 3, installedSha = "a".repeat(64)) to CohortLoadResult.IndexUnavailable(IndexUnavailableReason.UNSUPPORTED),
            Tower(installedSha = "b".repeat(64)) to CohortLoadResult.IndexUnavailable(IndexUnavailableReason.UNSUPPORTED),
            Tower(capabilitiesStatus = 503) to CohortLoadResult.IndexUnavailable(IndexUnavailableReason.UNAVAILABLE, "app_data_unavailable"),
        )) {
            assertEquals(expected, api(gate).read())
            assertTrue(gate.requests.none { "/files" in it || "tables/cos_topics/query" in it || "tables/cos_evidence/query" in it })
        }
        // A cohort whose job has never run has no status row: it is pending, not an error and not a File.
        val fresh = Tower(phase = null)
        assertEquals(CohortLoadResult.PendingSetup(1), api(fresh).read())
        assertTrue(fresh.requests.none { "/files" in it || "tables/cos_topics/query" in it })
    }

    @Test fun anotherAssignmentEpochHasItsOwnCohortAndReadsNothingFromThisOne() = runBlocking {
        val tower = Tower()
        // Only epoch 1's cohort channel exists: a later epoch is pending, never answered with epoch 1's rows.
        val result = api(tower).readChiefOfStaffCohort(ws, ownerNpub, appNpub, ownerNpub, agentNpub, 3, tablesPackage = pkg)
        assertEquals(CohortLoadResult.PendingSetup(3), result)
        assertTrue(tower.requests.none { "tables/" in it })
    }

    @Test fun anOutsiderIsRestrictedBeforeAnyTableIsRequested() = runBlocking {
        val tower = Tower()
        val member = Bech32.encode("npub", ByteArray(32) { 3 })
        assertEquals(CohortLoadResult.Restricted, api(tower).read(viewer = member))
        assertTrue(tower.requests.isEmpty())
    }

    @Test fun aCorrectionIsAnAppendOnlyRowInTheCohortChannelAndReplayingItIsIdempotent() = runBlocking {
        val tower = Tower()
        val api = api(tower)
        val correction = ChiefOfStaffCorrection(id = "10000000-0000-4000-8000-0000000000b1", kind = "archive_topic", createdByNpub = ownerNpub, createdAt = "2026-12-07T00:00:00Z", topicId = "topic_x", archived = true)
        val ready = api.read() as CohortLoadResult.Ready
        val dir = Files.createTempDirectory("correction").toFile()
        try {
            suspend fun append(value: ChiefOfStaffCorrection) = LocalStore(dir).use { store ->
                api.appendChiefOfStaffCorrection(ws, ownerNpub, appNpub, ownerNpub, agentNpub, 1, value, pkg, store, ready, { true })
            }
            val saved = append(correction)
            assertEquals(3, saved.corrections.size)
            val insert = tower.inserts.single()
            assertEquals(channelId, insert.getValue("container_id").jsonPrimitive.content)
            assertEquals("0", insert.getValue("expected_row_version").jsonPrimitive.content)
            assertEquals("cos-correction-${correction.id}", insert.getValue("client_mutation_id").jsonPrimitive.content)
            val data = insert.getValue("data").jsonObject
            assertEquals(setOf("cohort_id", "epoch", "correction_key", "kind", "topic_key", "payload_json", "author_npub", "authored_at"), data.keys)
            assertEquals(cohortId, data.getValue("cohort_id").jsonPrimitive.content)
            assertEquals("2026-12-07T00:00:00Z", TowerJson.parseToJsonElement(data.getValue("payload_json").jsonPrimitive.content).jsonObject.getValue("_orig").jsonObject.getValue("created_at").jsonPrimitive.content)
            // The same id again (a retry after a lost answer) is already stored: no second insert, still a success.
            val again = append(correction)
            assertEquals(3, again.corrections.size)
            assertEquals(1, tower.inserts.size)
            val changed = runCatching {
                append(correction.copy(archived = false))
            }
            assertTrue(changed.exceptionOrNull() is ChiefOfStaffError.Conflict)
            // And nothing touched the frozen Files.
            assertTrue(tower.requests.none { it.startsWith("POST") && "/files" in it })
        } finally { dir.deleteRecursively() }
    }

    @Test fun independentStoragePinsSurviveUpgradeAndLegacyRecordsCannotSend() = runBlocking {
        val read = AppSchemaInstallationStatus(true, profile.version, profile.sha256)
        val newer = AppSchemaInstallationStatus(true, pkg.readPairs.maxOf { it.storageVersion } + 1, Sha256Hex.of("fixture storage"))
        val compatible = pkg.withSuccessor(TypedChiefOfStaffState.Ready(profile.version, profile.sha256, newer.version, newer.sha256!!))
        for (mode in listOf("upgrade", "different", "legacy", "legacyLost", "wrongStorage", "wrongRead", "wrongBody")) {
            val tower = Tower().apply {
                fault = if (mode == "legacyLost") "lost" else "offline"
                if (mode == "different") storage = newer
            }
            val api = api(tower)
            suspend fun load() = api.readChiefOfStaffCohort(ws, ownerNpub, appNpub, ownerNpub, agentNpub, 1,
                tablesPackage = compatible) as CohortLoadResult.Ready
            val correction = ChiefOfStaffCorrection(kind = "archive_topic", createdByNpub = ownerNpub,
                createdAt = "2026-12-07T00:00:00Z", topicId = "topic_x", archived = true)
            val key = "cos-attempt:${correction.id}"
            val dir = Files.createTempDirectory("paired-correction").toFile()
            suspend fun append(store: LocalStore, ready: CohortLoadResult.Ready) =
                api.appendChiefOfStaffCorrection(ws, ownerNpub, appNpub, ownerNpub, agentNpub, 1, correction,
                    compatible, store, ready, tower::current)
            try {
                val saved = LocalStore(dir).use { store ->
                    val ready = load()
                    assertTrue(runCatching { append(store, ready.copy(identity = null)) }.isFailure)
                    assertNull(store.reader.state(key))
                    assertTrue(runCatching { append(store, ready) }.isFailure)
                    val frozen = TowerJson.parseToJsonElement(store.reader.state(key)!!).jsonObject
                    val storage = tower.storage ?: read
                    assertEquals(JsonPrimitive(storage.version), frozen["storage_version"])
                    assertEquals(JsonPrimitive(storage.sha256), frozen["storage_sha256"])
                    assertEquals(JsonPrimitive(read.version), frozen["read_version"])
                    assertEquals(JsonPrimitive(read.sha256), frozen["read_sha256"])
                    val altered = when (mode) {
                        "legacy", "legacyLost" -> frozen - "format"
                        "wrongStorage" -> frozen + ("storage_sha256" to JsonPrimitive("0".repeat(64)))
                        "wrongRead" -> frozen + ("read_sha256" to JsonPrimitive(newer.sha256))
                        "wrongBody" -> frozen + ("body" to JsonPrimitive("{}"))
                        else -> frozen
                    }
                    JsonObject(altered).toString().also { store.writer.setState(key, it) }
                }
                tower.storage = newer
                tower.fault = ""
                LocalStore(dir).use { store ->
                    val result = runCatching { append(store, load()) }
                    if (mode in listOf("different", "upgrade", "legacyLost")) {
                        result.getOrThrow()
                        assertEquals("verified:" + Sha256Hex.of(saved), store.reader.state(key))
                    } else {
                        assertTrue(mode, result.exceptionOrNull() is ChiefOfStaffError.Conflict)
                        assertEquals(saved, store.reader.state(key))
                    }
                    assertEquals(mode, if (mode in listOf("different", "upgrade")) 2 else 1, tower.attempts.size)
                    assertArrayEquals(tower.attempts.first().body, tower.attempts.last().body)
                }
            } finally { dir.deleteRecursively() }
        }
    }

    @Test fun frozenAttemptsReopenAndReconcileOnlyExactRows() = runBlocking {
        for (failure in listOf("offline", "lost", "account", "workspace", "channel", "conflict", "historical")) {
            val tower = Tower().apply { fault = failure }
            val api = api(tower)
            val original = api.read() as CohortLoadResult.Ready
            val dir = Files.createTempDirectory("pending-correction").toFile()
            val correction = ChiefOfStaffCorrection(kind = "archive_topic", createdByNpub = ownerNpub,
                createdAt = "2026-12-07T00:00:00Z", topicId = "topic_x", archived = true)
            try {
                suspend fun append(store: LocalStore, ready: CohortLoadResult.Ready, value: ChiefOfStaffCorrection) =
                    api.appendChiefOfStaffCorrection(ws, ownerNpub, appNpub, ownerNpub, agentNpub, 1, value, pkg,
                        store, ready, tower::current)
                LocalStore(dir).use { store ->
                    val error = runCatching { append(store, original, correction) }.exceptionOrNull()
                    assertNotNull(failure, error)
                    if (failure == "conflict" || failure == "historical") assertTrue(error is ChiefOfStaffError.Conflict)
                    if (!tower.current()) assertTrue(error is kotlinx.coroutines.CancellationException)
                }
                tower.account = ownerNpub
                tower.workspace = ws
                tower.channel = channelId
                tower.fault = ""
                LocalStore(dir).use { store ->
                    assertTrue(ChiefOfStaffStore.pendingCorrections(store, agentNpub, original).isEmpty())
                    val pending = ChiefOfStaffStore.pendingCorrections(store, ownerNpub, original).single()
                    assertEquals(correction.toJson(), pending.toJson())
                    for (drift in listOf(original.copy(tableProfileVersion = 4),
                        original.copy(channel = original.channel.copy(id = scopeId)))) {
                        assertTrue(runCatching { append(store, drift, pending) }.isFailure)
                    }
                    assertEquals(1, tower.attempts.size)
                    val retry = runCatching { append(store, original, pending) }
                    if (failure == "conflict" || failure == "historical") assertTrue(retry.isFailure) else {
                        retry.getOrThrow()
                        assertTrue(ChiefOfStaffStore.pendingCorrections(store, ownerNpub, original).isEmpty())
                    }
                    assertEquals(if (failure == "offline") 2 else 1, tower.attempts.size)
                    val first = tower.attempts.first()
                    assertEquals("POST", first.method)
                    assertEquals("5", first.header("x-nstack-app-data-manifest-version"))
                    assertEquals(first.url, tower.attempts.last().url)
                    assertArrayEquals(first.body, tower.attempts.last().body)
                }
            } finally { dir.deleteRecursively() }
        }
    }
}
