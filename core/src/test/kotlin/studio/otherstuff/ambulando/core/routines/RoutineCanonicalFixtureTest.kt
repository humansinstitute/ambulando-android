package studio.otherstuff.ambulando.core.routines

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import studio.otherstuff.ambulando.core.appdata.RoutinesSchema
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.string
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cross-client parity against the shared canonical Routines v6 fixture used by the agent CLI and Mac
 * (`ambulando-skills/test/fixtures/routine-v6-canonical.json`): identical digests, waves, edit round trips and
 * preserved unknown configuration.
 */
class RoutineCanonicalFixtureTest {
    private val fixture: JsonObject = TowerJson.parseToJsonElement(
        checkNotNull(javaClass.classLoader!!.getResourceAsStream("routines/routine-v6-canonical.json")).use { it.readBytes().decodeToString() },
    ).jsonObject
    private val channel = fixture.string("channel_id")!!

    private fun case(name: String) = fixture.getValue(name).jsonObject
    private fun payload(name: String) = case(name).getValue("payload").jsonObject

    @Test fun fixturePinsTheBundledManifest() {
        assertEquals(RoutinesSchema.VERSION, fixture.getValue("manifest_version").jsonPrimitive.content.toLong())
        assertEquals(RoutinesSchema.SHA256, fixture.string("manifest_sha256"))
    }

    @Test fun everyFixtureDecodesAndReencodesToTheSameDigests() {
        for (name in listOf("simple_daily_v1", "branch_join_v1", "branch_join_edited_v2")) {
            val c = case(name)
            val p = payload(name)
            assertEquals(name, c.string("definition_sha256"), RoutineCodec.definitionSha256(p))
            val draft = RoutineCodec.decodeEditionPayload(p, channel, expectedDigest = c.string("definition_sha256"))
            val again = RoutineCodec.encodeEditionPayload(draft, p.string("routine_id")!!, p.string("version_id")!!, draft.base!!.versionNo)
            assertEquals(name, p, again)
            assertEquals(name, c.string("definition_sha256"), RoutineCodec.definitionSha256(again))
            assertEquals(name, c.string("permissions_sha256"), RoutineCodec.permissionsSha256(draft.steps))
        }
    }

    @Test fun branchJoinWavesMatchTheSharedLayout() {
        val draft = RoutineCodec.decodeEditionPayload(payload("branch_join_v1"), channel)
        val plan = (RoutineValidator.validate(draft) as RoutinePlanResult.Valid).plan
        val expected = case("branch_join_v1").getValue("waves").jsonArray.map { w ->
            w.jsonObject.getValue("steps").jsonArray.map { it.jsonPrimitive.content }
        }
        assertEquals(expected, plan.waves.map { w -> w.steps.map { it.key } })
        assertTrue(plan.hasBranches)
        assertTrue(plan.hasJoins)
        val preview = RoutineValidator.buildPreview(draft)
        assertEquals(listOf("1", "2A", "2B", "3"), preview.map { it.displayNumber })
        val ada = preview.single { it.step.key == "ada" }
        assertTrue(ada.isJoin)
        assertEquals(listOf("rick.result", "brick.result").sorted(), ada.resolvedInputs.map { it.reference }.sorted())
        assertTrue(ada.resolvedInputs.all { it.friendlyLabel.contains("Final reply") })
    }

    @Test fun editRoundTripProducesTheSharedSuccessorAndKeepsUnknownFields() {
        val v1 = payload("branch_join_v1")
        val edited = case("branch_join_edited_v2")
        val base = RoutineCodec.decodeEditionPayload(v1, channel, routineRowVersion = 3)
        val target = edited.getValue("payload").jsonObject
        val newPrompt = TowerJson.parseToJsonElement(target.getValue("steps").jsonArray[0].jsonObject.string("config_json")!!).jsonObject.string("prompt")!!
        val draft = base.copy(
            summary = target.string("summary")!!,
            steps = base.steps.map { if (it.key == "socrates") it.copy(prompt = newPrompt) else it },
        )
        val batch = RoutineCodec.buildSaveOperations(draft, proposed = true, versionId = target.string("version_id")!!)
        assertEquals(2, batch.versionNo)
        assertEquals(edited.string("definition_sha256"), batch.definitionSha256)
        assertEquals(edited.string("permissions_sha256"), batch.permissionsSha256)
        assertEquals(target, batch.editionPayload)
        val header = batch.ops.single { it.table == "routine_versions" }
        assertEquals(edited.string("supersedes_version_id"), header.data.string("supersedes_version_id"))
        assertEquals("proposed", header.data.string("state"))
        // The existing routine row is updated (CAS), never re-inserted; its current enabled state is preserved.
        assertTrue("state" !in batch.ops.single { it.table == "routines" }.data)
        assertEquals("update", batch.ops.single { it.table == "routines" }.kind)
        assertEquals("3", batch.ops.single { it.table == "routines" }.expectedRowVersion)
        assertTrue(batch.ops.none { it.table == "routine_decisions" || it.table == "routine_assignments" })
        val socrates = batch.ops.first { it.table == "routine_steps" && it.data.string("step_key") == "socrates" }
        assertTrue(socrates.data.string("config_json")!!.contains("\"x_preserved_hint\""))
        val schedule = batch.ops.single { it.table == "routine_triggers" && it.data.string("kind") == "schedule" }
        assertTrue(schedule.data.string("config_json")!!.contains("\"x_preserved_schedule_tag\":\"morning-window\""))
    }

    @Test fun draftsSaveWithoutAnEditionAndReconstructFromAuthoringTables() {
        val draft = RoutineCodec.decodeEditionPayload(payload("branch_join_v1"), channel).copy(base = null)
        var n = 0
        val batch = RoutineCodec.buildSaveOperations(draft, proposed = false, routineId = "33333333-3333-4333-8333-333333333333",
            versionId = "66666666-6666-4666-8666-666666666666") { "aaaaaaaa-aaaa-4aaa-8aaa-%012d".format(++n) }
        assertEquals("paused", batch.ops.single { it.table == "routines" }.data.string("state"))
        assertTrue(batch.ops.none { it.table == "routine_editions" })
        val routineRow = JsonObject(batch.ops.single { it.table == "routines" }.data + mapOf("id" to JsonPrimitive(batch.routineId), "container_id" to JsonPrimitive(channel), "row_version" to JsonPrimitive(1)))
        val versionOp = batch.ops.single { it.table == "routine_versions" }
        val versionRow = JsonObject(versionOp.data + mapOf("id" to JsonPrimitive(versionOp.key), "container_id" to JsonPrimitive(channel)))
        val steps = batch.ops.filter { it.table == "routine_steps" }.map { it.data }
        val triggers = batch.ops.filter { it.table == "routine_triggers" }.map { it.data }
        val rebuilt = RoutineCodec.decodeDraftTables(routineRow, versionRow, steps, triggers)
        val reencoded = RoutineCodec.encodeEditionPayload(rebuilt, batch.routineId, batch.versionId, 1)
        assertEquals(batch.editionPayload, reencoded)
    }

    @Test fun unsupportedKindsAndTamperedDigestsFailClosed() {
        val p = payload("simple_daily_v1")
        assertThrows(RoutineCodecException::class.java) { RoutineCodec.decodeEditionPayload(p, channel, expectedDigest = "0".repeat(64)) }
        val steps = p.getValue("steps").jsonArray
        val badStep = JsonObject(steps[0].jsonObject + mapOf("kind" to JsonPrimitive("read_resource")))
        assertThrows(RoutineCodecException::class.java) {
            RoutineCodec.decodeEditionPayload(JsonObject(p + mapOf("steps" to JsonArray(listOf(badStep)))), channel)
        }
        val badTrigger = JsonObject(mapOf("trigger_key" to JsonPrimitive("webhook"), "kind" to JsonPrimitive("webhook"), "config_json" to JsonPrimitive("{}")))
        assertThrows(RoutineCodecException::class.java) {
            RoutineCodec.decodeEditionPayload(JsonObject(p + mapOf("triggers" to JsonArray(p.getValue("triggers").jsonArray + badTrigger))), channel)
        }
    }

    @Test fun manualTriggerConfigAndRunLimitsSurviveWithoutASchedule() {
        val p = payload("simple_daily_v1")
        val manual = JsonObject(mapOf("trigger_key" to JsonPrimitive("manual"), "kind" to JsonPrimitive("manual"), "config_json" to JsonPrimitive("{\"x_note\":\"keep\"}")))
        val noSchedule = JsonObject(p + mapOf("triggers" to JsonArray(listOf(manual)), "max_concurrent_runs" to JsonPrimitive(3), "missed_schedule" to JsonPrimitive("skip")))
        val draft = RoutineCodec.decodeEditionPayload(noSchedule, channel)
        assertNull(draft.schedule)
        assertEquals(noSchedule, RoutineCodec.encodeEditionPayload(draft, p.string("routine_id")!!, p.string("version_id")!!, 1))
    }

    @Test fun validatorRejectsCyclesBrokenReferencesAndMissingAgents() {
        val draft = RoutineCodec.decodeEditionPayload(payload("branch_join_v1"), channel)
        fun codes(d: RoutineDraft) = (RoutineValidator.validate(d) as RoutinePlanResult.Invalid).issues.map { it.code }
        val cycle = draft.copy(steps = draft.steps.map { if (it.key == "socrates") it.copy(dependencies = listOf("ada")) else it })
        assertTrue("dependency_cycle" in codes(cycle))
        val broken = draft.copy(steps = draft.steps.map { if (it.key == "ada") it.copy(inputs = mapOf("x" to "socrates.result")) else it })
        assertTrue("invalid_input_mapping" in codes(broken))
        val noAgent = draft.copy(steps = draft.steps.map { if (it.key == "rick") it.copy(agentNpub = "") else it })
        assertTrue("invalid_step_agent" in codes(noAgent))
        val missing = RoutineValidator.removeStep(draft, "rick")
        val ada = missing.steps.single { it.key == "ada" }
        assertEquals(listOf("brick"), ada.dependencies)
        assertEquals(mapOf("risks" to "brick.result"), ada.inputs)
        assertTrue(RoutineValidator.validate(missing) is RoutinePlanResult.Valid)
    }

    @Test fun builderHelpersBindFriendlyFinalRepliesAndPreventCycles() {
        val draft = RoutineCodec.decodeEditionPayload(payload("branch_join_v1"), channel)
        assertEquals(listOf("socrates", "rick", "brick"), RoutineValidator.availableUpstreamSteps(draft, "ada").map { it.key })
        assertEquals(emptyList<String>(), RoutineValidator.availableUpstreamSteps(draft, "socrates").map { it.key })
        val added = RoutineValidator.addAgentStep(draft, case("branch_join_v1").let { fixture.getValue("agents").jsonObject.string("ada")!! }, upstreamStepKey = "ada")
        val step = added.steps.last()
        assertEquals(listOf("ada"), step.dependencies)
        assertEquals("ada.result", step.inputs.values.single())
        val joined = RoutineValidator.bindFinalReply(added, step.key, "socrates")
        assertEquals(listOf("ada", "socrates"), joined.steps.last().dependencies)
        val unbound = RoutineValidator.unbindInput(joined, step.key, joined.steps.last().inputs.entries.first { it.value == "socrates.result" }.key)
        assertEquals(listOf("ada"), unbound.steps.last().dependencies)
        val reordered = RoutineValidator.reorderStep(draft, "ada", -3)
        assertEquals("ada", reordered.steps.first().key)
        // Declaration order does not change execution order: waves still follow dependencies.
        assertEquals(listOf("socrates"), (RoutineValidator.validate(reordered) as RoutinePlanResult.Valid).plan.waves.first().steps.map { it.key })
    }

    @Test fun nativeReferenceMatchesTheSharedMention() {
        val c = case("simple_daily_v1")
        val p = payload("simple_daily_v1")
        assertEquals(c.string("mention"), RoutineReference.token(p.string("name")!!, p.string("routine_id")!!))
        assertEquals(p.string("routine_id"), RoutineReference.parse(c.string("mention")!!))
        assertNull(RoutineReference.parse("@[x](mention:doc:11111111-1111-4111-8111-111111111111)"))
    }
}
