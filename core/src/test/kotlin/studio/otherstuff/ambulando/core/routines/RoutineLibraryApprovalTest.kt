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
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.string

/** v6 `channel_approval_v1` on Android: only a separate human with the channel grant can approve; history keeps step errors. */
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

    @Test fun theAuthorCannotApproveTheirOwnVersion() {
        val p = RoutineLibrary.build(ws, tables(false), viewerActorId = author).proposals.getValue(versionId)
        assertFalse(p.canApprove)
        assertThrows(RoutineClientException::class.java) { p.decisionOperation("e5000000-0000-4000-8000-000000000005") }
    }

    @Test fun aMemberWithoutTheChannelGrantCannotApprove() {
        val other = "f6000000-0000-4000-8000-000000000006"
        assertFalse(RoutineLibrary.build(ws, tables(false), viewerActorId = other).proposals.getValue(versionId).canApprove)
    }

    @Test fun aSeparateGrantedReviewerApprovesTheExactDigestOnce() {
        val p = RoutineLibrary.build(ws, tables(false), viewerActorId = reviewer).proposals.getValue(versionId)
        assertTrue(p.canApprove)
        val op = p.decisionOperation("e5000000-0000-4000-8000-000000000005")
        assertEquals("routine_decisions", op.table)
        assertEquals(c.string("definition_sha256"), op.data.string("payload_sha256"))
        assertEquals(grant, op.data.string("grant_id"))
        val decided = RoutineLibrary.build(ws, tables(true), viewerActorId = reviewer).proposals.getValue(versionId)
        assertFalse(decided.canApprove)
        assertEquals(reviewer, decided.decisionActorId)
    }

    @Test fun aTamperedEditionIsNotOfferedForApproval() {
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
            "subject_id" to routineId, "version_id" to versionId, "decision_id" to "d4000000-0000-4000-8000-000000000004", "kind" to "schedule",
            "recorded_at" to "2026-12-16T22:00:00Z").mapValues { JsonPrimitive(it.value) })
        val intent = JsonObject(mapOf("action" to "complete", "channel_id" to channel, "subject_id" to routineId, "version_id" to versionId,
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
            "action" to action, "channel_id" to channel, "subject_id" to routineId, "version_id" to versionId,
            decisionId?.let { "decision_id" to it }).toMap().mapValues { JsonPrimitive(it.value) }))),
        channel, routineId,
    )

    private fun scheduledRun(kind: String, version: String = versionId) = RoutineLedgerHistoryItem(
        "99999999-9999-4999-8999-99999999999${kind.length % 10}", channel, routineId, version, decision, kind, "2026-12-16T22:00:00Z",
        null, null, null, "admitted", null, emptyList(), null,
    )

    private fun readiness(decided: Boolean, heads: Map<String, RoutineAssignmentHead?>?, vararg runs: RoutineLedgerHistoryItem) =
        RoutineReadiness.of(
            RoutineLibrary.build(ws, tables(decided), reviewer, emptyList(),
                mapOf(channel to RoutineHistoryPage(channel, runs.toList(), null)), heads ?: emptyMap()),
            RoutineLibrary.build(ws, tables(decided), reviewer).routines.single(),
        )

    @Test fun activeIsNotArmedUntilTheAssignedVersionHasAScheduledRun() {
        assertEquals(RoutineReadiness.Stage.AWAITING_APPROVAL, readiness(false, mapOf(routineId to null)).stage)
        assertEquals(RoutineReadiness.Stage.ASSIGNMENT_UNKNOWN, readiness(true, null).stage)
        assertEquals(RoutineReadiness.Stage.AWAITING_ASSIGNMENT, readiness(true, mapOf(routineId to null)).stage)
        assertEquals(RoutineReadiness.Stage.AWAITING_ASSIGNMENT, readiness(true, mapOf(routineId to head("cancel"))).stage)
        assertEquals(RoutineReadiness.Stage.OLDER_VERSION_ASSIGNED,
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
}
