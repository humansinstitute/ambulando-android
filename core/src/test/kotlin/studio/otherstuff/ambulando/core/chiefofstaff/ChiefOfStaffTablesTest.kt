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
import java.net.URI
import java.nio.file.Files

/**
 * The Android reader of the Chief of Staff topic index tables, against rows written by scripts/chief-of-staff (the fixture is
 * produced by that code's own tests): keyset reads, the cutover gates, correction rows, and the Files fallbacks.
 */
class ChiefOfStaffTablesTest {
    private val pkg = TypedChiefOfStaffPackage.bundled()
    private val profile = pkg.profiles.single()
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
        var capabilitiesStatus: Int = 200, var evidenceExtra: List<JsonObject> = emptyList(), var filesMarkerTables: Boolean = false,
    ) : HttpTransport {
        val requests = mutableListOf<String>()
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
        private fun cohortFiles(): JsonObject = buildJsonObject {
            val marker = buildJsonObject {
                put("schema", ChiefOfStaffContract.SCHEMA_JOB_STATUS); put("schema_version", 1); put("workspace_id", ws); put("workspace_owner_npub", ownerNpub); put("app_npub", appNpub)
                put("bound_agent_npub", agentNpub); put("assignment_revision_seen", 1); put("schedule_state", "healthy"); put("updated_at", "2026-12-04T00:00:00Z")
                if (filesMarkerTables) put("storage", buildJsonObject { put("mode", "tables") })
            }
            put("marker", marker)
        }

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
                    put("contract", "app-data-v5"); put("storage_manifest_version", installedVersion.toString()); put("storage_manifest_sha256", installedSha); put("ready", true)
                    put("tables", buildJsonArray { pkg.tables.forEach { add(buildJsonObject { put("name", it); put("binding", buildJsonObject { put("state", "active"); put("verified", true) }) }) } })
                })
                sub.startsWith("tables/cos_job_status/rows/") -> if (phase == null) json(404, buildJsonObject { put("code", "unavailable") }) else json(200, buildJsonObject { put("row", statusRow(phase!!)) })
                Regex("tables/(cos_[a-z_]+)/query").matchEntire(sub) != null -> {
                    val table = Regex("tables/(cos_[a-z_]+)/query").matchEntire(sub)!!.groupValues[1]
                    val body = TowerJson.parseToJsonElement(request.body!!.toString(Charsets.UTF_8)).jsonObject
                    assertEquals(profile.version.toString(), request.headers["x-nstack-app-data-manifest-version"])
                    val where = body.getValue("where").jsonArray.single().jsonObject
                    assertEquals("container_id", where.getValue("column").jsonPrimitive.content)
                    assertEquals(channelId, where.getValue("value").jsonPrimitive.content)
                    assertEquals(200, body.getValue("limit").jsonPrimitive.content.toInt())
                    val all = (rows[table].orEmpty() + if (table == "cos_evidence") evidenceExtra else emptyList())
                    val start = body["after"]?.jsonPrimitive?.content?.toInt() ?: 0
                    val page = all.drop(start).take(200)
                    val more = start + 200 < all.size
                    json(200, buildJsonObject { put("rows", JsonArray(page)); put("has_more", more); if (more) put("after", (start + 200).toString()) })
                }
                request.method == "POST" && sub.startsWith("tables/cos_corrections/rows/") -> {
                    val body = TowerJson.parseToJsonElement(request.body!!.toString(Charsets.UTF_8)).jsonObject
                    val key = sub.substringAfterLast('/')
                    if (rows.getValue("cos_corrections").any { it.getValue("id").jsonPrimitive.content == key }) json(409, buildJsonObject { put("code", "conflict") })
                    else {
                        inserts += body
                        rows.getValue("cos_corrections") += JsonObject(body.getValue("data").jsonObject + mapOf("id" to JsonPrimitive(key), "row_version" to JsonPrimitive("1"), "container_id" to JsonPrimitive(channelId)))
                        json(201, buildJsonObject { put("row", buildJsonObject { put("id", key) }) })
                    }
                }
                request.method == "GET" && sub.startsWith("tables/cos_corrections/rows/") -> {
                    val key = sub.substringAfterLast('/')
                    rows.getValue("cos_corrections").firstOrNull { it.getValue("id").jsonPrimitive.content == key }?.let { json(200, buildJsonObject { put("row", it) }) } ?: json(404, buildJsonObject { put("code", "unavailable") })
                }
                path.endsWith("/channels/$channelId/files") -> json(200, buildJsonObject { put("files", buildJsonArray {
                    // Only the cutover marker matters for the fallback tests; the files list must still be complete to be read at all.
                    listOf("job_status" to ChiefOfStaffContract.MIME_JOB_STATUS, "ontology" to ChiefOfStaffContract.MIME_ONTOLOGY, "corrections" to ChiefOfStaffContract.MIME_CORRECTIONS).forEachIndexed { i, (kind, mime) ->
                        add(fileJson("77777777-7777-4777-8777-77777777777$i", mime, ChiefOfStaffContract.cohortFileMetadata(kind, ws, appNpub, ownerNpub, agentNpub, 1), bytesFor(kind)))
                    }
                }) })
                Regex(".*/files/(77777777-7777-4777-8777-77777777777\\d)$").matches(path) -> {
                    val i = path.last().digitToInt()
                    val (kind, mime) = listOf("job_status" to ChiefOfStaffContract.MIME_JOB_STATUS, "ontology" to ChiefOfStaffContract.MIME_ONTOLOGY, "corrections" to ChiefOfStaffContract.MIME_CORRECTIONS)[i]
                    json(200, buildJsonObject { put("file", fileJson("77777777-7777-4777-8777-77777777777$i", mime, ChiefOfStaffContract.cohortFileMetadata(kind, ws, appNpub, ownerNpub, agentNpub, 1), bytesFor(kind))) })
                }
                path.contains("/versions/") && path.endsWith("/object") -> {
                    val i = path.substringAfter("/files/77777777-7777-4777-8777-77777777777").first().digitToInt()
                    HttpResponse(200, bytesFor(listOf("job_status", "ontology", "corrections")[i]))
                }
                else -> json(404, buildJsonObject { })
            }
        }

        fun bytesFor(kind: String): ByteArray = ChiefOfStaffEnvelope.encode(when (kind) {
            "job_status" -> cohortFiles().getValue("marker").jsonObject
            "ontology" -> buildJsonObject {
                put("schema", ChiefOfStaffContract.SCHEMA_ONTOLOGY); put("schema_version", 1); put("workspace_id", ws); put("workspace_owner_npub", ownerNpub); put("app_npub", appNpub)
                put("cohort_id", cohortId); put("agent_npub", agentNpub); put("snapshot_revision", 1); put("assignment_revision_seen", 1); put("generated_at", "2026-12-04T00:00:00Z")
                put("coverage", buildJsonObject {}); put("topics", buildJsonArray {}); put("evidence", buildJsonArray {})
            }
            else -> buildJsonObject {
                put("schema", ChiefOfStaffContract.SCHEMA_CORRECTIONS); put("schema_version", 1); put("workspace_id", ws); put("workspace_owner_npub", ownerNpub); put("app_npub", appNpub)
                put("cohort_id", cohortId); put("corrections", buildJsonArray {}); put("updated_at", "2026-12-04T00:00:00Z")
            }
        })

        private fun fileJson(id: String, mime: String, metadata: JsonObject, bytes: ByteArray) = buildJsonObject {
            put("id", id); put("workspace_id", ws); put("channel_id", channelId); put("display_name", "x"); put("content_type", mime)
            put("current_version_id", "88888888-8888-4888-8888-888888888881"); put("created_by_actor_id", ownerActor); put("created_by_actor_npub", ownerNpub)
            put("current_version", buildJsonObject { put("id", "88888888-8888-4888-8888-888888888881"); put("created_by_actor_id", ownerActor); put("created_by_actor_npub", ownerNpub) })
            put("metadata", metadata)
            put("object", buildJsonObject { put("storage_object", buildJsonObject { put("sha256_hex", Sha256Hex.of(bytes)); put("size_bytes", bytes.size); put("is_public", false) }) })
        }
    }

    private fun api(tower: Tower) = TowerAPI(TowerClient(TowerOrigin("https://tower.invalid"), tower, identity()))
    private suspend fun TowerAPI.read(viewer: String = ownerNpub, tables: TypedChiefOfStaffPackage? = pkg) =
        readChiefOfStaffCohort(ws, ownerNpub, appNpub, viewer, agentNpub, 1, tablesPackage = tables)

    @Test fun anActiveCohortReadsFromTablesAndAssemblesTheDocumentsTheFilesHold() = runBlocking {
        val tower = Tower()
        val ready = api(tower).read() as CohortLoadResult.Ready
        assertEquals(CohortStorage.TABLES, ready.storage)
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

    @Test fun tablesAreNotUsedUntilTheOwnerApprovedAndTheCohortWasSwitched() = runBlocking {
        for (gate in listOf(
            "not cut over" to Tower(phase = "imported"),
            "never imported" to Tower(phase = null),
            "manifest not v4" to Tower(installedVersion = 3, installedSha = "a".repeat(64)),
            "wrong digest" to Tower(installedSha = "b".repeat(64)),
        )) {
            val ready = api(gate.second).read() as CohortLoadResult.Ready
            assertEquals(gate.first, CohortStorage.FILES, ready.storage)
            assertTrue(gate.first, gate.second.requests.none { "tables/cos_topics/query" in it || "tables/cos_evidence/query" in it })
        }
        // A caller that does not pass the reviewed package (every existing caller) is unchanged: no App Data request at all.
        val plain = Tower()
        assertEquals(CohortStorage.FILES, (api(plain).read(tables = null) as CohortLoadResult.Ready).storage)
        assertTrue(plain.requests.none { "/api/v5/" in it })
    }

    @Test fun afterCutoverAFilesFallbackNeverPassesAsCurrent() {
        // The marker in the last job-status File says the index moved; unconfirmable tables must not show the frozen snapshot.
        for (tower in listOf(Tower(capabilitiesStatus = 503, filesMarkerTables = true), Tower(installedVersion = 3, installedSha = "a".repeat(64), filesMarkerTables = true))) {
            val failure = runCatching { runBlocking { api(tower).read() } }.exceptionOrNull()
            assertTrue("$failure", failure is ChiefOfStaffError.Offline)
        }
        // Before cutover the same transient failure simply reads the Files.
        val before = runBlocking { api(Tower(capabilitiesStatus = 503)).read() } as CohortLoadResult.Ready
        assertEquals(CohortStorage.FILES, before.storage)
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
        val saved = api.appendChiefOfStaffCorrection(ws, ownerNpub, appNpub, ownerNpub, agentNpub, 1, correction, tablesPackage = pkg)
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
        val again = api.appendChiefOfStaffCorrection(ws, ownerNpub, appNpub, ownerNpub, agentNpub, 1, correction, tablesPackage = pkg)
        assertEquals(3, again.corrections.size)
        assertEquals(1, tower.inserts.size)
        // And nothing touched the frozen Files.
        assertTrue(tower.requests.none { it.startsWith("POST") && "/files" in it })
    }
}
