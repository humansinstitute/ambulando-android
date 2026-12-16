package studio.otherstuff.ambulando.core.routines

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.string
import java.security.MessageDigest

/**
 * Exact history items written by the Mac engine tests (`RoutineEngineTests.runBranchJoin`, `ROUTINE_SAMPLE_DIR`):
 * admission, completion id and the inline result the engine committed, serialised by Swift `routineJSON`.
 * Tower adds the completion `intent` (with the engine's `result_sha256`) and `recorded_at`; Android verifies the
 * digest against the Swift bytes before showing any result.
 */
class RoutineMacSampleCompatTest {
    private fun sampleText(name: String) =
        checkNotNull(javaClass.classLoader!!.getResourceAsStream("routines/mac-samples/$name")).use { it.readBytes().decodeToString() }

    /** The engine's own bytes for `result`: the last key of the sorted item, so everything after `"result":`. */
    private fun swiftResultBytes(text: String): String {
        val completion = TowerJson.parseToJsonElement(text).jsonObject.string("completion")!!
        val anchor = "\"completion\":\"$completion\",\"result\":"
        assertTrue(text.contains(anchor))
        return text.substringAfter(anchor).removeSuffix("}")
    }

    private fun sha256(text: String) = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).joinToString("") { "%02x".format(it) }

    /** The sample as Tower's history route delivers it. */
    private fun towerItem(name: String): Triple<JsonObject, String, String> {
        val text = sampleText(name)
        val sample = TowerJson.parseToJsonElement(text).jsonObject
        val admission = sample.getValue("admission").jsonObject
        val intent = JsonObject(listOf("channel_id", "subject_id", "version_id", "decision_id", "occurrence_id").associateWith { admission.getValue(it) } +
            mapOf("action" to JsonPrimitive("complete"), "result_sha256" to JsonPrimitive(sha256(swiftResultBytes(text)))))
        val item = JsonObject(sample + mapOf(
            "admission" to JsonObject(admission + ("recorded_at" to JsonPrimitive("2026-12-15T22:00:00.000Z"))),
            "claim_id" to JsonPrimitive("77777777-7777-4777-8777-777777777777"),
            "intent" to intent,
        ))
        return Triple(item, admission.string("workspace_id")!!, admission.string("channel_id")!!)
    }

    private fun parse(name: String): RoutineLedgerHistoryItem {
        val (item, ws, channel) = towerItem(name)
        return parseLedgerHistoryItem(ws, item.getValue("admission").jsonObject.string("app_npub")!!, channel, item)
    }

    @Test fun androidCanonicalBytesEqualTheSwiftSamples() {
        for (name in listOf("routine-run-failed-step.json", "routine-run-scheduled-success.json")) {
            val text = sampleText(name)
            assertEquals(name, text, RoutineCanonicalJson.encode(TowerJson.parseToJsonElement(text)))
            val result = swiftResultBytes(text)
            assertEquals(name, sha256(result), RoutineCanonicalJson.sha256(TowerJson.parseToJsonElement(result).jsonObject))
        }
    }

    @Test fun failedStepSampleShowsTheFailureAndKeepsCompletedBranches() {
        val h = parse("routine-run-failed-step.json")
        assertEquals("manual", h.triggerKind)
        assertEquals("failed", h.state)
        assertEquals("Repository unreadable", h.error)
        assertEquals("cli_exit_2", h.errorCode)
        assertEquals("brick", h.failedStep)
        assertEquals(listOf("brick", "rick", "socrates"), h.steps.map { it.stepKey })
        val brick = h.steps.first { it.stepKey == "brick" }
        assertEquals("failed", brick.state)
        assertEquals("cli_exit_2", brick.errorCode)
        assertEquals("npub1psxqcrqvpsxqcrqvpsxqcrqvpsxqcrqvpsxqcrqvpsxqcrqvpsxqhk065t", brick.agentNpub)
        assertEquals("RICK reply", h.steps.first { it.stepKey == "rick" }.result)
        assertTrue(h.steps.none { it.stepKey == "ada" }) // the join never started
        val run = h.toRunRecord()
        assertEquals("failed", run.state)
        assertEquals("brick", run.failedStep)
    }

    @Test fun scheduledSuccessSampleIsAScheduledRunWithAllFourSteps() {
        val h = parse("routine-run-scheduled-success.json")
        assertEquals("schedule", h.triggerKind)
        assertEquals("succeeded", h.state)
        assertNull(h.error)
        assertEquals(listOf("ada", "brick", "rick", "socrates"), h.steps.map { it.stepKey })
        assertTrue(h.steps.all { it.state == "succeeded" && it.agentNpub!!.startsWith("npub1") && it.dataJson == null && it.files.isEmpty() })
        assertEquals("ADA reply", h.steps.first { it.stepKey == "ada" }.result)
        assertEquals("ADA reply", (h.rawResult!!["outputs"] as JsonObject).string("final"))
    }

    @Test fun aResultWithoutTowerCompletionIntentOrWithAnotherDigestIsRejected() {
        val (item, ws, channel) = towerItem("routine-run-failed-step.json")
        val app = item.getValue("admission").jsonObject.string("app_npub")!!
        assertThrows(RoutineClientException::class.java) { parseLedgerHistoryItem(ws, app, channel, JsonObject(item - "intent")) }
        val wrong = JsonObject(item.getValue("intent").jsonObject + ("result_sha256" to JsonPrimitive("0".repeat(64))))
        assertThrows(RoutineClientException::class.java) { parseLedgerHistoryItem(ws, app, channel, JsonObject(item + ("intent" to wrong))) }
        assertThrows(RoutineClientException::class.java) { parseLedgerHistoryItem(ws, app, "00000000-0000-4000-8000-000000000009", item) }
    }
}
