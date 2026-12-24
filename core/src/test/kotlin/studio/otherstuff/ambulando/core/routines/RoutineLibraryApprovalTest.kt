package studio.otherstuff.ambulando.core.routines

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking
import studio.otherstuff.ambulando.core.appdata.RoutinesSchema
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.transport.*

/** v6 editions remain usable with and without historical review rows. */
class RoutineLibraryApprovalTest {
    private val fixture = TowerJson.parseToJsonElement(
        checkNotNull(javaClass.classLoader!!.getResourceAsStream("routines/routine-v6-canonical.json")).use { it.readBytes().decodeToString() },
    ).jsonObject
    private val ws = "0f000000-0000-4000-8000-000000000001"
    private val channel = fixture.string("channel_id")!!
    private val author = "a1000000-0000-4000-8000-000000000001"
    private val reviewer = "b2000000-0000-4000-8000-000000000002"
    private val grant = "c3000000-0000-4000-8000-000000000003"
    private val c = fixture.getValue("simple_daily_v1").jsonObject
    private val payload = c.getValue("payload").jsonObject
    private val routineId = payload.string("routine_id")!!
    private val versionId = payload.string("version_id")!!

    private fun row(id: String, vararg fields: Pair<String, JsonElement>, by: String = author) = JsonObject(
        linkedMapOf<String, JsonElement>("id" to JsonPrimitive(id), "workspace_id" to JsonPrimitive(ws), "container_id" to JsonPrimitive(channel),
            "created_by_actor_id" to JsonPrimitive(by), "deleted_at" to JsonNull, "row_version" to JsonPrimitive(1)) + fields,
    )

    private fun tables(decided: Boolean): Map<String, List<JsonObject>> {
        val header = row(versionId, *listOf("version_no", "summary", "assigned_device_id", "inputs_json", "outputs_json").map { it to payload.getValue(it) }.toTypedArray(),
            "routine_id" to JsonPrimitive(routineId), "state" to JsonPrimitive("proposed"),
            "definition_sha256" to JsonPrimitive(c.string("definition_sha256")), "permissions_sha256" to JsonPrimitive(c.string("permissions_sha256")))
        return mapOf(
            "routines" to listOf(row(routineId, "name" to payload.getValue("name"), "state" to JsonPrimitive("active"))),
            "routine_versions" to listOf(header),
            "routine_editions" to listOf(row(versionId, "payload" to payload)),
            "routine_assignments" to listOf(row(grant, "grantee_id" to JsonPrimitive(reviewer))),
            "routine_decisions" to if (decided) listOf(row("d4000000-0000-4000-8000-000000000004", "grant_id" to JsonPrimitive(grant),
                "version_id" to JsonPrimitive(versionId), "payload_sha256" to JsonPrimitive(c.string("definition_sha256")), by = reviewer)) else emptyList(),
        )
    }

    private val device = WorkspaceRoutineDevice(payload.string("assigned_device_id")!!, "Mac", "", "", emptySet(), false)

    @Test fun pendingEditionNeedsNoReviewAndHistoricalDecisionsRemainReadable() {
        val pending = tables(false) - "routine_assignments"
        for (viewer in listOf(author, reviewer, null)) {
            val lib = RoutineLibrary.build(ws, pending, viewer)
            val edition = lib.assignable(routineId)!!
            assertEquals(versionId, edition.versionId)
            assertNull(edition.decisionId)
            assertFalse(RoutineReadiness.of(lib, lib.routines.single()).assigned)
        }
        val decided = RoutineLibrary.build(ws, tables(true), author).assignable(routineId)!!
        assertEquals(reviewer, decided.decisionActorId)
        assertEquals(decision, decided.decisionId)
    }

    @Test fun deletedParentsDraftsAndTamperedPermissionsCannotBeAssigned() {
        for ((table, field) in listOf("routines" to "state", "routine_versions" to "state",
            "routine_versions" to "permissions_sha256")) {
            val t = tables(false).toMutableMap()
            t[table] = listOf(JsonObject(t.getValue(table).single() + (field to JsonPrimitive(if (table == "routines") "archived" else "draft"))))
            assertNull(RoutineLibrary.build(ws, t, author).assignable(routineId))
        }
    }

    @Test fun cancelledRevokedAndReassignedSchedulesDoNotInheritEarlierRunEvidence() {
        val fresh = "d9000000-0000-4000-8000-000000000009"
        assertEquals(RoutineReadiness.Stage.AWAITING_MAC_SCHEDULE,
            readiness(false, mapOf(routineId to head("assign", fresh)), scheduledRun("schedule")).stage)
        val revoked = RoutineLibrary.build(ws, tables(false), author, listOf(device.copy(revoked = true)),
            emptyMap(), mapOf(routineId to head("assign")))
        assertFalse(RoutineReadiness.of(revoked, revoked.routines.single()).assigned)
        assertFalse(readiness(false, mapOf(routineId to head("cancel")), scheduledRun("schedule")).assigned)
    }

    @Test fun aTamperedEditionIsNotAssignable() {
        val t = tables(false).toMutableMap()
        val tampered = JsonObject(payload + mapOf("name" to JsonPrimitive("Something else")))
        t["routine_editions"] = listOf(row(versionId, "payload" to tampered))
        assertNull(RoutineLibrary.build(ws, t, viewerActorId = reviewer).proposals[versionId])
    }

    @Test fun ledgerHistoryKeepsPerStepResultsAndTheFailingStepError() {
        val result = TowerJson.parseToJsonElement(
            """{"error":"Agent session timed out","error_code":"step_timeout","failed_step":"rick","outputs":{},"state":"failed",
               "steps":{"socrates":{"result":"3 repos changed","state":"succeeded"},"rick":{"error":"Agent session timed out","error_code":"step_timeout","state":"failed"}}}""",
        ).jsonObject
        val occurrence = "99999999-9999-4999-8999-999999999999"
        val admission = JsonObject(mapOf("occurrence_id" to occurrence, "workspace_id" to ws, "channel_id" to channel, "app_npub" to "npub1app",
            "subject_id" to routineId, "version_id" to versionId, "binding_id" to device.id, "decision_id" to "d4000000-0000-4000-8000-000000000004", "kind" to "schedule",
            "recorded_at" to "2026-12-16T22:00:00Z").mapValues { JsonPrimitive(it.value) })
        val intent = JsonObject(mapOf("action" to "complete", "channel_id" to channel, "subject_id" to routineId, "version_id" to versionId, "binding_id" to device.id,
            "decision_id" to "d4000000-0000-4000-8000-000000000004", "occurrence_id" to occurrence,
            "result_sha256" to RoutineCanonicalJson.sha256(result)).mapValues { JsonPrimitive(it.value) })
        val item = JsonObject(mapOf("admission" to admission, "intent" to intent, "result" to result, "completion" to JsonPrimitive("88888888-8888-4888-8888-888888888888")))
        val parsed = parseLedgerHistoryItem(ws, "npub1app", channel, item)
        assertEquals("failed", parsed.state)
        assertEquals("Agent session timed out", parsed.error)
        assertEquals("3 repos changed", parsed.steps.single { it.stepKey == "socrates" }.result)
        assertEquals("failed", parsed.steps.single { it.stepKey == "rick" }.state)
        // A result that does not match its signed digest is refused, not shown.
        val forged = JsonObject(item + mapOf("result" to JsonObject(result + mapOf("state" to JsonPrimitive("succeeded")))))
        assertThrows(RoutineClientException::class.java) { parseLedgerHistoryItem(ws, "npub1app", channel, forged) }
    }

    private val decision = "d4000000-0000-4000-8000-000000000004"

    private fun head(action: String, decisionId: String? = decision) = RoutineAssignmentHead.parse(
        JsonObject(mapOf("id" to JsonPrimitive("e7000000-0000-4000-8000-000000000007"), "intent" to JsonObject(listOfNotNull(
            "action" to action, "channel_id" to channel, "subject_id" to routineId, "version_id" to versionId, "binding_id" to device.id,
            decisionId?.let { "decision_id" to it }).toMap().mapValues { JsonPrimitive(it.value) }))),
        channel, routineId,
    )

    private fun scheduledRun(kind: String, version: String = versionId) = RoutineLedgerHistoryItem(
        "99999999-9999-4999-8999-99999999999${kind.length % 10}", channel, routineId, version, decision, kind, "2026-12-16T22:00:00Z",
        null, null, null, "admitted", null, emptyList(), null,
    )

    private fun readiness(decided: Boolean, heads: Map<String, RoutineAssignmentHead?>?, vararg runs: RoutineLedgerHistoryItem) =
        RoutineReadiness.of(
            RoutineLibrary.build(ws, tables(decided), reviewer, listOf(device),
                mapOf(channel to RoutineHistoryPage(channel, runs.toList(), null)), heads ?: emptyMap()),
            RoutineLibrary.build(ws, tables(decided), reviewer).routines.single(),
        )

    @Test fun activeIsNotArmedUntilTheAssignedVersionHasAScheduledRun() {
        assertEquals(RoutineReadiness.Stage.AWAITING_ASSIGNMENT, readiness(false, mapOf(routineId to null)).stage)
        assertEquals(RoutineReadiness.Stage.ASSIGNMENT_UNKNOWN, readiness(true, null).stage)
        assertEquals(RoutineReadiness.Stage.AWAITING_ASSIGNMENT, readiness(true, mapOf(routineId to null)).stage)
        assertEquals(RoutineReadiness.Stage.AWAITING_ASSIGNMENT, readiness(true, mapOf(routineId to head("cancel"))).stage)
        assertEquals(RoutineReadiness.Stage.AWAITING_MAC_SCHEDULE,
            readiness(true, mapOf(routineId to head("assign", "d9000000-0000-4000-8000-000000000009"))).stage)
        val assigned = readiness(true, mapOf(routineId to head("assign")), scheduledRun("manual"))
        assertTrue(assigned.active)
        assertTrue(assigned.scheduled)
        assertEquals(RoutineReadiness.Stage.AWAITING_MAC_SCHEDULE, assigned.stage)
        assertFalse(assigned.isArmed)
        // A scheduled run of another version is no evidence for this one.
        assertEquals(RoutineReadiness.Stage.AWAITING_MAC_SCHEDULE,
            readiness(true, mapOf(routineId to head("complete")), scheduledRun("schedule", "f0000000-0000-4000-8000-00000000000f")).stage)
        val armed = readiness(true, mapOf(routineId to head("complete")), scheduledRun("schedule"))
        assertEquals(RoutineReadiness.Stage.ARMED, armed.stage)
        assertEquals("2026-12-16T22:00:00Z", armed.lastScheduledRunAt)
    }

    @Test fun anInspectedHeadForAnotherRoutineIsRefused() {
        assertThrows(RoutineClientException::class.java) {
            RoutineAssignmentHead.parse(JsonObject(mapOf("id" to JsonPrimitive("e7000000-0000-4000-8000-000000000007"),
                "intent" to JsonObject(mapOf("action" to JsonPrimitive("assign"), "subject_id" to JsonPrimitive("e8000000-0000-4000-8000-000000000008"))))),
                channel, routineId)
        }
        assertNull(RoutineAssignmentHead.parse(JsonNull, channel, routineId))
    }

    private inner class Server : HttpTransport {
        val app = TestKeys.syntheticNpub(0x33)
        val key = NostrKeys.publicKeyHex(app)!!
        val signer = EventSigner { NostrKeys.sign(it, TestKeys.SECRET_HEX.chunked(2).map { h -> h.toInt(16).toByte() }.toByteArray()) }
        val client = RoutineClient(TowerClient(TowerOrigin("https://typed.example"), this, signer), ws, app, app)
        val events = mutableListOf<JsonObject>()
        var deny = false
        var conflict = false
        var attempts = 0
        var explicitCancel = false
        var state = "active"
        var current: JsonObject? = null

        override suspend fun send(request: HttpRequest): HttpResponse {
            val path = request.url.substringBefore('?')
            val body = request.body?.let { parseJsonObjectOrNull(it) }
            fun reply(data: JsonObject, status: Int = 200) = HttpResponse(status, data.toString().encodeToByteArray())
            val denied = reply(jsonObjectOf("code" to "forbidden"), 403)
            return when {
                path.endsWith("/encryption/state") -> reply(jsonObjectOf("workspace_id" to ws, "mode" to "standard"))
                path.endsWith("/capabilities") -> reply(jsonObjectOf(
                    "contract" to "app-data-v5", "app_slug" to "ambulando", "ready" to true,
                    "manifest_version" to "6", "storage_manifest_version" to "6",
                    "manifest_sha256" to RoutinesSchema.SHA256, "storage_manifest_sha256" to RoutinesSchema.SHA256,
                    "read_profile" to mapOf("version" to "6", "verified" to true),
                    "tables" to RoutineLibrary.TABLE_NAMES.map { mapOf("name" to it, "binding" to mapOf("verified" to true, "state" to "active")) },
                ))
                path.endsWith("/execution/devices") -> reply(jsonObjectOf("devices" to listOf(jsonObjectOf(
                    "binding_id" to device.id, "executor_id" to device.id, "device_suite" to "nostr-v1", "name" to "Mac",
                    "public_key" to key, "signer_npub" to app, "revoked" to false, "group_ids" to emptyList<String>(),
                    "verified_fingerprint" to Sha256Hex.of(key.chunked(2).map { it.toInt(16).toByte() }.toByteArray()),
                ))))
                path.endsWith("/query") -> reply(jsonObjectOf("rows" to tables(false)[path.substringBeforeLast('/').substringAfterLast('/')].orEmpty()))
                path.endsWith("/batch") -> {
                    attempts++
                    assertEquals("POST", request.method)
                    val op = (body!!.getValue("ops") as kotlinx.serialization.json.JsonArray).single().jsonObject
                    assertEquals(jsonObjectOf("table" to "routines", "key" to routineId, "kind" to "update",
                        "expected_row_version" to "1", "data" to mapOf("state" to "archived")), op)
                    if (deny) return denied
                    if (conflict) return reply(jsonObjectOf("code" to "row_version_conflict"), 409)
                    state = "archived"
                    reply(jsonObjectOf("status" to "committed"))
                }
                path.endsWith("/rows/$routineId") -> {
                    assertTrue(request.method in setOf("GET", "PATCH"))
                    if (request.method == "PATCH") {
                        if (deny) return denied
                        assertEquals("1", body!!.string("expected_row_version"))
                        assertEquals(setOf("state"), body.getValue("data").jsonObject.keys)
                        state = body.getValue("data").jsonObject.string("state")!!
                    }
                    reply(jsonObjectOf("row" to row(routineId, "state" to JsonPrimitive(state))))
                }
                path.endsWith("/execution") -> {
                    assertTrue(request.headers["Authorization"]!!.startsWith("Nostr "))
                    val intent = body!!.getValue("intent").jsonObject
                    if (intent.string("action") == "inspect") return reply(jsonObjectOf("head" to (current ?: JsonNull)))
                    if (deny) return denied
                    if (intent.string("action") == "cancel") {
                        assertTrue(explicitCancel)
                        assertEquals(jsonObjectOf("action" to "cancel", "channel_id" to channel,
                            "subject_id" to routineId, "previous_id" to current!!.string("id")), intent)
                    }
                    events += intent
                    current = jsonObjectOf("id" to java.util.UUID.randomUUID().toString(), "intent" to intent)
                    reply(current!!)
                }
                else -> denied
            }
        }
    }

    @Test fun manualTestsReachTriggerSelectionEvenWhenOff() = runBlocking {
        val server = Server()
        val lib = RoutineLibrary.build(ws, tables(false), author, listOf(device),
            emptyMap(), mapOf(routineId to head("assign")))
        for (state in listOf("paused", "active")) {
            val row = lib.routines.single().copy(state = state)
            val current = lib.copy(routines = listOf(row))
            assertTrue(server.client.requestTestRun(current, row, current.assignable(routineId))
                is RoutineTestRunResult.RequiresEnrolledDevice)
        }
    }

    @Test fun pendingAssignmentUsesFreshPinsPauseDoesNotReassignAndArchiveLeavesAssignmentIntact() = runBlocking {
        val server = Server()
        val lib = RoutineLibrary.build(ws, tables(false), author)
        val routine = lib.routines.single()
        val edition = lib.assignable(routineId)!!
        server.client.assignProposal(edition)
        val intent = server.events.single()
        assertEquals(versionId, intent.string("grant_id"))
        assertEquals(versionId, intent.string("version_id"))
        assertEquals(edition.digest, intent.string("payload_sha256"))
        assertTrue(isUUID(intent.string("decision_id")!!))
        assertFalse(versionId == intent.string("decision_id"))
        val paused = server.client.setRoutineEnabled(routine, false)
        assertFalse(paused.isEnabled)
        assertTrue(server.client.requestTestRun(lib, paused, edition) is RoutineTestRunResult.Blocked)
        assertEquals(1, server.events.size)
        val resumed = server.client.setRoutineEnabled(paused, true)
        assertTrue(resumed.isEnabled)
        assertEquals(listOf(intent), server.events)
        server.client.deleteRoutine(resumed)
        assertEquals(listOf("assign"), server.events.map { it.string("action") })
    }

    @Test fun explicitReassignmentAfterCancellationNeverReusesTheDecision() = runBlocking {
        val server = Server()
        val edition = RoutineLibrary.build(ws, tables(false), author).assignable(routineId)!!
        server.client.assignProposal(edition)
        val cancelled = head("cancel")!!
        server.current = cancelled.raw
        server.client.assignProposal(edition, cancelled.eventId)
        assertEquals(2, server.events.map { it.string("decision_id") }.distinct().size)
        assertEquals(cancelled.eventId, server.events.last().string("previous_id"))
        assertTrue(server.events.all { it.string("grant_id") == versionId })
    }

    @Test fun archiveWithoutALiveHeadOnlyPatchesState() = runBlocking {
        val routine = RoutineLibrary.build(ws, tables(false), author).routines.single()
        for (previous in listOf(null, head("cancel")!!.raw)) {
            val server = Server()
            server.current = previous
            server.client.deleteRoutine(routine)
            assertEquals("archived", server.state)
            assertEquals(previous, server.current)
            assertTrue(server.events.isEmpty())
        }
    }

    @Test fun archiveSurvivesOfflineRestartWithoutErasingAuditOrOtherPartitions() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("routine-archive").toFile()
        try {
            val lib = RoutineLibrary.build(ws, tables(true), author)
            val draft = lib.editableDraft(routineId)!!
            LocalStore(dir).use { store ->
                RoutineStore.saveLibrary(store, "conn", ws, "app", lib)
                RoutineStore.saveLibrary(store, "other", ws, "app", lib)
                RoutineStore.saveBuilderDraft(store, "conn", ws, "app", draft)
                RoutineStore.recordArchive(store, "conn", ws, "app", lib.routines.single())
            }
            LocalStore(dir).use { store ->
                val loaded = RoutineStore.loadLibrary(store, "conn", ws, "app")!!
                assertTrue(loaded.routines.isEmpty())
                assertNull(loaded.editableDraft(routineId))
                assertNull(loaded.assignable(routineId))
                val server = Server()
                val stale = lib.routines.single()
                assertTrue(server.client.requestTestRun(loaded, stale, lib.assignable(routineId)) is RoutineTestRunResult.Blocked)
                assertTrue(server.events.isEmpty())
                assertEquals(decision, loaded.proposals.getValue(versionId).decisionId)
                assertEquals(lib.rawTables - "routines", loaded.rawTables - "routines")
                assertEquals(draft.base, RoutineStore.loadBuilderDraft(store, "conn", ws, "app")!!.base)
                assertTrue(RoutineStore.loadLibrary(store, "other", ws, "app")!!.routines.single().isEnabled)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun savingANewScheduledEditionAlwaysOverridesTheActiveManifestDefault() {
        val draft = RoutineCodec.decodeEditionPayload(payload, channel).copy(base = null)
        assertTrue(draft.schedule != null)
        for (proposed in listOf(false, true)) {
            val batch = RoutineCodec.buildSaveOperations(draft, proposed)
            assertEquals("paused", batch.ops.single { it.table == "routines" }.data.string("state"))
            assertTrue(batch.ops.none { it.table == "routine_decisions" || it.table == "routine_assignments" })
        }
    }

    @Test fun forbiddenAndStaleDeletesDoNotRetryOrCancel() = runBlocking {
        val server = Server()
        val lib = RoutineLibrary.build(ws, tables(false), author)
        val routine = lib.routines.single()
        server.deny = true
        assertEquals("forbidden", (runCatching { server.client.assignProposal(lib.assignable(routineId)!!) }.exceptionOrNull() as RoutineClientException).code)
        assertTrue(runCatching { server.client.deleteRoutine(routine) }.isFailure)
        assertTrue(server.events.isEmpty())
        assertEquals("active", server.state)
        server.deny = false
        server.current = head("assign")!!.raw
        server.conflict = true
        assertTrue(runCatching { server.client.deleteRoutine(routine) }.isFailure)
        assertEquals(2, server.attempts)
        assertEquals("active", server.state)
        assertTrue(server.events.isEmpty())
    }

    @Test fun movePreservesIdentityPausesParentAndPinsDestinationInANewEdition() {
        val draft = RoutineCodec.decodeEditionPayload(payload, channel, routineRowVersion = 9)
        val moved = draft.copy(channelId = grant).pinContext(author)
        val batch = RoutineCodec.buildSaveOperations(moved, true)
        assertEquals(routineId, batch.routineId)
        assertEquals("9", batch.ops.first().expectedRowVersion)
        assertEquals("paused", batch.ops.first().data.string("state"))
        assertTrue(batch.ops.all { it.container == grant })
        val decoded = RoutineCodec.decodeEditionPayload(batch.editionPayload, grant)
        assertEquals(draft.steps, decoded.steps)
        assertEquals(JsonPrimitive(author), decoded.manualTriggerConfig["scope_id"])
        assertEquals(JsonPrimitive(grant), decoded.manualTriggerConfig["channel_id"])
        assertEquals(JsonPrimitive(true), decoded.manualTriggerConfig["post_to_chat"])
        val step = moved.steps.first()
        val parallel = draft.copy(steps = listOf(step, step.copy(key = "second")), manualTriggerConfig = emptyMap())
        assertThrows(RoutineCodecException::class.java) { parallel.pinContext(author) }
        val pinned = parallel.copy(manualTriggerConfig = mapOf("post_to_chat" to JsonPrimitive(false),
            "output_step_id" to JsonPrimitive("second"))).pinContext(author)
        assertEquals(JsonPrimitive(false), pinned.manualTriggerConfig["post_to_chat"])
        assertEquals(JsonPrimitive("second"), pinned.manualTriggerConfig["output_step_id"])
    }

    @Test fun saveNeverCancelsAndExplicitCancellationChecksHead() = runBlocking {
        val server = Server()
        val assigned = head("assign")!!
        server.current = assigned.raw
        val parent = RoutineLibrary.build(ws, tables(false), author).routines.single()
        val draft = RoutineCodec.decodeEditionPayload(payload, channel, routineRowVersion = 1)
        val moved = draft.copy(channelId = grant).pinContext(author)
        val failure = runCatching { server.client.saveRoutine(moved, true) }.exceptionOrNull()
        assertEquals("assignment_changed", (failure as RoutineClientException).code)
        assertTrue(server.events.isEmpty())
        assertEquals(assigned.raw, server.current)
        assertTrue(runCatching { server.client.cancelAssignment(parent, versionId) }.isFailure)
        assertTrue(server.events.isEmpty())
        server.explicitCancel = true
        server.client.cancelAssignment(parent, assigned.eventId)
        assertEquals(listOf("cancel"), server.events.map { it.string("action") })
        assertEquals("active", server.state)
        assertTrue(runCatching { server.client.saveRoutine(moved, true) }.isFailure)
        assertEquals(1, server.events.size)
    }
}
