package studio.otherstuff.ambulando.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.routines.RoutineDraft
import studio.otherstuff.ambulando.core.routines.RoutineReadiness
import studio.otherstuff.ambulando.core.routines.RoutineRunRecord
import studio.otherstuff.ambulando.core.routines.RoutineStepResultRecord
import studio.otherstuff.ambulando.core.routines.RoutineValidator

class RoutineRunRowsTest {
    private val a = "npub10xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqpkge6d"
    private val b = "npub1ccz8l9zpa47k6vz9gphftsrumpw80rjt3nhnefat4symjhrsnmjs38mnyd"

    // step_1 -> (step_2, step_3) -> step_4, with step_4 declared first.
    private val draft: RoutineDraft = run {
        var d = RoutineValidator.addAgentStep(RoutineDraft(name = "n", channelId = "00000000-0000-4000-8000-000000000001", deviceId = "00000000-0000-4000-8000-000000000002"), a)
        d = RoutineValidator.addAgentStep(d, b, upstreamStepKey = "step_1")
        d = RoutineValidator.addAgentStep(d, b, upstreamStepKey = "step_1")
        d = RoutineValidator.addAgentStep(d, a, upstreamStepKey = "step_2")
        d = RoutineValidator.bindFinalReply(d, "step_4", "step_3")
        RoutineValidator.reorderStep(d.copy(steps = d.steps.map { it.copy(prompt = "p", title = it.key.uppercase()) }), "step_4", -3)
    }

    private fun rec(key: String, state: String, agent: String? = null) =
        RoutineStepResultRecord("o:$key", "o", key, 1, state, if (state == "succeeded") "ok" else "", null, if (state == "failed") "boom" else null, "", null, agentNpub = agent)

    private fun run(state: String, vararg steps: RoutineStepResultRecord) =
        RoutineRunRecord("o", "r", "v", "c", null, "o", null, "schedule", state, "2026-12-16T22:00", null, null, "", null, steps.toList(), true)

    @Test fun failedRunListsStepsInExecutionOrderAndMarksUnreachedSteps() {
        val rows = runStepRows(run("failed", rec("step_1", "succeeded", b), rec("step_2", "succeeded"), rec("step_3", "failed")), draft)
        assertEquals(listOf("step_1", "step_2", "step_3", "step_4"), rows.map { it.key })
        assertEquals(b, rows[0].agentNpub) // the agent the engine recorded wins over the current definition
        assertNull(rows[3].record) // the join never started: shown as "Not run"
    }

    @Test fun runningRunShowsOnlyRecordedStepsAndUnknownKeysFollow() {
        val rows = runStepRows(run("claimed", rec("step_1", "succeeded"), rec("old_step", "succeeded")), draft)
        assertEquals(listOf("step_1", "old_step"), rows.map { it.key })
        assertEquals("Running", runStateLabel("claimed"))
        assertEquals("Succeeded", runStateLabel("succeeded"))
    }

    private fun readiness(stage: RoutineReadiness.Stage, active: Boolean = true, scheduled: Boolean = true) =
        RoutineReadiness(stage, active, scheduled, edition = null, assignedVersionNo = null, deviceName = "Studio Mac",
            lastScheduledRunAt = if (stage == RoutineReadiness.Stage.ARMED) "2026-12-16T22:00:00Z" else null)

    @Test
    fun activeAndArmedAreReportedSeparately() {
        assertEquals("Active · not confirmed armed: no scheduled run recorded yet", readinessHeadline(readiness(RoutineReadiness.Stage.AWAITING_MAC_SCHEDULE)))
        assertEquals("Not armed", readinessBadge(readiness(RoutineReadiness.Stage.AWAITING_MAC_SCHEDULE)))
        assertEquals("Active · armed on Studio Mac", readinessHeadline(readiness(RoutineReadiness.Stage.ARMED)))
        assertEquals("Armed", readinessBadge(readiness(RoutineReadiness.Stage.ARMED)))
        assertEquals("Paused · armed on Studio Mac, scheduled runs are skipped", readinessHeadline(readiness(RoutineReadiness.Stage.ARMED, active = false)))
        assertEquals("Paused", readinessBadge(readiness(RoutineReadiness.Stage.ARMED, active = false)))
        assertEquals("Active · not armed: version not assigned to Studio Mac", readinessHeadline(readiness(RoutineReadiness.Stage.AWAITING_ASSIGNMENT)))
    }

    @Test
    fun checklistOrdersVersionAssignmentMacScheduleThenPauseResume() {
        val steps = readinessSteps(readiness(RoutineReadiness.Stage.AWAITING_MAC_SCHEDULE))
        assertEquals(listOf("1. Version saved", "2. Assigned to Studio Mac by a channel custodian",
            "3. Schedule turned on on Studio Mac", "4. Active or paused here"), steps.map { it.title })
        assertEquals(listOf(false, true, false, null), steps.map { it.done }) // edition = null in this fixture
        assertTrue(steps[2].detail.contains("Enable Agent Host schedule"))
        assertEquals(true, readinessSteps(readiness(RoutineReadiness.Stage.ARMED))[2].done)
        assertEquals(null, readinessSteps(readiness(RoutineReadiness.Stage.ASSIGNMENT_UNKNOWN))[1].done)
        assertEquals(3, readinessSteps(readiness(RoutineReadiness.Stage.ON_DEMAND, scheduled = false)).size)
    }

    @Test fun exactRunRestoresOnlyInItsWorkspace() {
        fun id(n: Int) = "00000000-0000-4000-8000-00000000000$n"
        val target = studio.otherstuff.ambulando.core.routines.RoutineLink(id(2), id(3), id(4), id(5), id(6))
        val route = studio.otherstuff.ambulando.app.ui.nav.WorkRoute.Loops(id(1), id(4), target, "run")
        val codec = studio.otherstuff.ambulando.app.ui.nav.RouteState
        val state = codec.encode("loops", mapOf("loops" to listOf(route)))
        assertEquals(route, codec.decode(state, id(1))!!.stacks["loops"]!!.single())
        assertTrue(codec.decode(state, id(7))!!.stacks.getValue("loops").isEmpty())
    }

    @Test fun dismissalRequiresCompletionAndTracksOutcomeDeviceAndEdition() {
        val pending = run("claimed")
        assertNull(pending.dismissalToken(false))
        assertNull(pending.copy(state = "failed").dismissalToken(false))
        val failed = pending.copy(state = "failed", completion = "receipt", deviceId = "mac-a")
        val token = requireNotNull(failed.dismissalToken(false))
        assertEquals(token, failed.copy().dismissalToken(false))
        assertTrue(token != failed.copy(deviceId = "mac-b").dismissalToken(false))
        assertTrue(token != failed.copy(versionId = "v2").dismissalToken(false))
        assertTrue(token != failed.copy(state = "succeeded").dismissalToken(false))
        assertTrue(token != failed.dismissalToken(true))
        assertNull(failed.copy(state = "running").dismissalToken(false))
        assertTrue(executionLabel(pending).contains("unconfirmed"))
    }
}
