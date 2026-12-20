package studio.otherstuff.ambulando.core.routines

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.string

/**
 * The Mac engine's committed `execution_results` payloads (LedgerRoutineDriver.complete/fail) read on Android.
 * `engine-ledger-results.json` holds each payload with the canonical bytes and SHA-256 produced by the engine's own
 * `routineJSON` (Swift), so Android must reproduce the digest the engine signs into `intent.result_sha256`.
 */
class RoutineEngineLedgerCompatTest {
    private val fixture = TowerJson.parseToJsonElement(
        checkNotNull(javaClass.classLoader!!.getResourceAsStream("routines/engine-ledger-results.json")).use { it.readBytes().decodeToString() },
    ).jsonObject
    private val ws = "0f000000-0000-4000-8000-000000000001"
    private val channel = "00000000-0000-4000-8000-000000000001"
    private val app = "npub1app"
    private val routine = "33333333-3333-4333-8333-333333333333"
    private val version = "44444444-4444-4444-8444-444444444444"
    private val decision = "d4000000-0000-4000-8000-000000000004"
    private val occurrence = "99999999-9999-4999-8999-999999999999"

    private fun case(name: String) = fixture.getValue(name).jsonObject
    /** Tower returns the stored jsonb re-serialised; parse the engine's canonical text as the wire would deliver it. */
    private fun wireResult(name: String) = TowerJson.parseToJsonElement(case(name).string("canonical")!!).jsonObject

    private fun item(name: String, kind: String = "manual"): JsonObject {
        val admission = JsonObject(mapOf("occurrence_id" to occurrence, "workspace_id" to ws, "channel_id" to channel, "app_npub" to app,
            "subject_id" to routine, "version_id" to version, "decision_id" to decision, "kind" to kind,
            "recorded_at" to "2026-12-16T22:00:00Z").mapValues { JsonPrimitive(it.value) })
        val intent = JsonObject(mapOf("action" to "complete", "channel_id" to channel, "subject_id" to routine, "version_id" to version,
            "decision_id" to decision, "occurrence_id" to occurrence, "result_sha256" to case(name).string("sha256")!!).mapValues { JsonPrimitive(it.value) })
        return JsonObject(mapOf("admission" to admission, "claim_id" to JsonPrimitive("77777777-7777-4777-8777-777777777777"),
            "completion" to JsonPrimitive("88888888-8888-4888-8888-888888888888"), "intent" to intent, "result" to wireResult(name)))
    }

    @Test fun androidReproducesTheEngineCanonicalBytesAndDigest() {
        for (name in fixture.keys) {
            assertEquals(name, case(name).string("canonical"), RoutineCanonicalJson.encode(wireResult(name)))
            assertEquals(name, case(name).string("sha256"), RoutineCanonicalJson.sha256(wireResult(name)))
        }
    }

    @Test fun successfulBranchJoinShowsEveryStepWithItsRecordedAgent() {
        val h = parseLedgerHistoryItem(ws, app, channel, item("branch_join_succeeded"))
        assertEquals("succeeded", h.state)
        assertNull(h.error)
        assertEquals(setOf("socrates", "rick", "brick", "ada"), h.steps.map { it.stepKey }.toSet())
        assertTrue(h.steps.all { it.state == "succeeded" && it.agentNpub!!.startsWith("npub1") })
        val socrates = h.steps.single { it.stepKey == "socrates" }
        assertTrue(socrates.result.contains("https://example.invalid/pr/12\nAll tests green ✓"))
        assertEquals("""{"count":3,"ok":true,"ratio":0.5,"repos":["app","core"]}""", socrates.dataJson)
        assertEquals(listOf("report.md"), h.steps.single { it.stepKey == "brick" }.files)
    }

    @Test fun partialFailureKeepsCompletedStepsAndTheFailedStepError() {
        val h = parseLedgerHistoryItem(ws, app, channel, item("branch_join_failed_partial"))
        assertEquals("failed", h.state)
        assertEquals("Repository unreadable", h.error)
        assertEquals("cli_exit_2", h.errorCode)
        assertEquals("brick", h.failedStep)
        val brick = h.steps.single { it.stepKey == "brick" }
        assertEquals("failed", brick.state)
        assertEquals("cli_exit_2", brick.errorCode)
        assertEquals("", brick.result)
        assertEquals("succeeded", h.steps.single { it.stepKey == "rick" }.state)
        assertTrue(h.steps.none { it.stepKey == "ada" })
        val run = h.toRunRecord()
        assertEquals("brick", run.failedStep)
        assertEquals("cli_exit_2", run.errorCode)
    }

    @Test fun compactFailureWithoutAgentOrDataStillReads() {
        val h = parseLedgerHistoryItem(ws, app, channel, item("failed_compact"))
        assertEquals("failed", h.state)
        assertEquals("ada", h.failedStep)
        assertNull(h.steps.single { it.stepKey == "socrates" }.dataJson)
        assertNull(h.steps.single { it.stepKey == "ada" }.agentNpub)
    }

    @Test fun scheduledOccurrenceKeepsItsTriggerKindAndInterruptedRunsStayRunning() {
        val h = parseLedgerHistoryItem(ws, app, channel, item("simple_daily_scheduled", kind = "schedule"))
        assertEquals("schedule", h.triggerKind)
        assertEquals("succeeded", h.state)
        // Claimed but never completed (lease expired or still running): no result, no fabricated outcome.
        val claimed = JsonObject(item("simple_daily_scheduled", "schedule") - setOf("completion", "intent", "result"))
        val c = parseLedgerHistoryItem(ws, app, channel, claimed)
        assertEquals("claimed", c.state)
        assertTrue(c.steps.isEmpty())
    }

    @Test fun cachedHistoryReverifiesTheExactLedgerItemsAfterRestart() = kotlinx.coroutines.runBlocking {
        val file = java.io.File(java.nio.file.Files.createTempDirectory("routine-cache").toFile(), "p.sqlite").also { it.deleteOnExit() }
        val items = listOf(parseLedgerHistoryItem(ws, app, channel, item("branch_join_failed_partial")))
        val library = RoutineLibrary.build(ws, emptyMap(), null, emptyList(), mapOf(channel to RoutineHistoryPage(channel, items, null)))
        val store1 = studio.otherstuff.ambulando.core.store.LocalStore(file)
        RoutineStore.saveLibrary(store1, "conn", ws, app, library)
        store1.close()
        val store2 = studio.otherstuff.ambulando.core.store.LocalStore(file)
        val loaded = RoutineStore.loadLibrary(store2, "conn", ws, app)!!.ledgerHistory.getValue(channel).items.single()
        store2.close()
        assertEquals(items.single().copy(raw = null), loaded.copy(raw = null))
        assertEquals("brick", loaded.failedStep)
        // Another app's cache key never yields these items.
        val store3 = studio.otherstuff.ambulando.core.store.LocalStore(file)
        assertNull(RoutineStore.loadLibrary(store3, "conn", ws, "npub1other"))
        store3.close()
    }

    @Test fun signedTimingInputsAndExactChatReferenceStayScoped() {
        val base = item("branch_join_succeeded")
        val result = base.getValue("result").jsonObject
        val steps = result.getValue("steps").jsonObject
        val step = JsonObject(steps.getValue("rick").jsonObject + mapOf(
            "inputs" to JsonObject(mapOf("repo" to JsonPrimitive("android"))),
            "started_at" to JsonPrimitive("2026-12-16T22:01:00Z"),
            "finished_at" to JsonPrimitive("2026-12-16T22:02:00Z")))
        val updated = JsonObject(result + ("steps" to JsonObject(steps + ("rick" to step))))
        val intent = JsonObject(base.getValue("intent").jsonObject + ("result_sha256" to JsonPrimitive(RoutineCanonicalJson.sha256(updated))))
        val run = parseLedgerHistoryItem(ws, app, channel, JsonObject(base + mapOf("result" to updated, "intent" to intent))).toRunRecord()
        val record = run.steps.single { it.stepKey == "rick" }
        assertEquals("""{"repo":"android"}""", record.inputsJson)
        assertEquals("2026-12-16T22:01:00Z", record.startedAt)
        assertEquals("2026-12-16T22:02:00Z", record.finishedAt)
        val ids = JsonObject(mapOf("workspace_id" to ws, "scope_id" to decision, "channel_id" to channel,
            "routine_id" to routine, "version_id" to version, "run_id" to occurrence).mapValues { JsonPrimitive(it.value) })
        val message = studio.otherstuff.ambulando.core.transport.MessageRecord(ws, "id", channel, body = "ignored", createdAt = "",
            raw = JsonObject(mapOf("metadata" to JsonObject(mapOf("routine_run" to ids)))))
        val link = message.routineLink(decision)!!
        assertTrue(link.matches(run))
        assertTrue(!link.matches(run.copy(versionId = decision)))
        assertTrue(!link.matches(run.copy(occurrenceId = version)))
        assertNull(message.copy(accessRemoved = true).routineLink(decision))
        assertNull(message.copy(channelId = ws).routineLink(decision))
        assertNull(message.routineLink(channel))
    }

    @Test fun lateCompletionReplacesProvisionalAndDuplicateWithoutChangingHistory() {
        val result = parseLedgerHistoryItem(ws, app, channel, item("branch_join_succeeded"))
            .toRunRecord().copy(sourceId = "source")
        val local = result.copy(id = "source", occurrenceId = null, fromLedger = false,
            completion = null, sourceId = null, state = "queued", steps = emptyList(), deviceId = "local")
        val merged = reconcileRuns(listOf(local, result, result)).single()
        assertEquals(result.steps, merged.steps)
        assertEquals(result.occurrenceId, merged.occurrenceId)
        assertEquals("local", merged.deviceId)
        assertEquals("queued", local.state)
        assertNull(result.finishedAt)
        assertEquals(3, reconcileRuns(listOf(result, local.copy(versionId = "older"), result.copy(channelId = "other"))).size)
        assertEquals(3, reconcileRuns(listOf(local, result, result.copy(occurrenceId = "other"))).size)
    }
}
