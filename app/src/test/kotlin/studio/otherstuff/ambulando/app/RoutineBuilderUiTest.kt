package studio.otherstuff.ambulando.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import kotlinx.serialization.json.JsonObject
import studio.otherstuff.ambulando.core.routines.RoutineDraftBase
import studio.otherstuff.ambulando.core.routines.RoutineLibrary
import studio.otherstuff.ambulando.core.routines.RoutineProposal
import studio.otherstuff.ambulando.core.routines.RoutineRecord
import studio.otherstuff.ambulando.core.routines.RoutineVersionRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.routines.RoutineDraft
import studio.otherstuff.ambulando.core.routines.RoutinePlanResult
import studio.otherstuff.ambulando.core.routines.RoutineSchedule
import studio.otherstuff.ambulando.core.routines.RoutineStepKind
import studio.otherstuff.ambulando.core.routines.RoutineValidator

@RunWith(RobolectricTestRunner::class)
class RoutineBuilderUiTest {
    @get:Rule val compose = createComposeRule()

    // Synthetic agents (public keys of throwaway fixtures, never real accounts).
    private val socrates = RoutineAgentOption("npub10xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqpkge6d", "Socrates")
    private val rick = RoutineAgentOption("npub1ccz8l9zpa47k6vz9gphftsrumpw80rjt3nhnefat4symjhrsnmjs38mnyd", "Rick")
    private val channel = "00000000-0000-4000-8000-000000000001"

    @Test fun editorTestsSavedVersionWithoutChangingSwitch() {
        val raw = JsonObject(emptyMap())
        val draft = RoutineDraft(channelId = channel, deviceId = "mac")
        val routine = RoutineRecord("r", channel, "Security Review", "", "paused", "mac", 1, "skip", 1, "", raw)
        val version = RoutineVersionRecord("v", "r", channel, 1, null, "", "mac", "digest", "", 0, 0,
            "proposed", "agent", "", raw)
        val edition = RoutineProposal("r", "v", 1, channel, "digest", raw, draft, "agent", null, null, null)
        val library = RoutineLibrary("workspace", "viewer", listOf(routine), mapOf("r" to listOf(version)),
            mapOf("v" to edition), emptyMap(), emptyList(), emptyMap(), emptyList(), emptyMap(), mapOf("r" to null))
        val device = studio.otherstuff.ambulando.core.routines.WorkspaceRoutineDevice("mac", "Mac", "", "", emptySet(), false)
        val head = studio.otherstuff.ambulando.core.routines.RoutineAssignmentHead("event", "assign", java.util.UUID.randomUUID().toString(), "v", "mac", raw)
        var state by mutableStateOf("paused")
        val requests = mutableListOf<String>()
        compose.setContent {
            AmbulandoTheme {
                val current = library.copy(routines = listOf(routine.copy(state = state)),
                    devices = listOf(device), assignmentHeads = mapOf("r" to head))
                RoutineBuilder(draft.copy(base = RoutineDraftBase("r", "v", 1, 1, channel)),
                    emptyList(), current, listOf(channel to "Channel"), true, {}, {}, {},
                    onTest = { _, saved, _ -> requests.add(saved.state) })
            }
        }
        for (value in listOf("paused", "active")) {
            compose.runOnIdle { state = value }
            compose.onNodeWithTag("routines.testRun").performClick()
            compose.onNodeWithText("Start test").performClick()
        }
        compose.runOnIdle { assertEquals(listOf("paused", "active"), requests) }
    }

    private fun start(): RoutineDraft = RoutineValidator.addAgentStep(
        RoutineDraft(channelId = channel, deviceId = "00000000-0000-4000-8000-000000000002", schedule = RoutineSchedule(hour = 6, minute = 0, timezone = "Australia/Perth")),
        socrates.npub,
    )

    private var saved: Boolean? = null

    private fun show(initial: RoutineDraft): () -> RoutineDraft {
        var draft by mutableStateOf(initial)
        compose.setContent {
            AmbulandoTheme {
                RoutineBuilder(
                    draft = draft,
                    agents = listOf(socrates, rick),
                    library = null,
                    channels = listOf(channel to "General"),
                    enabled = true,
                    onChange = { draft = it },
                    onCancel = {},
                    onSave = { saved = it },
                )
            }
        }
        return { draft }
    }

    @Test fun addStepOffersAgentAndADisabledFunction() {
        val draft = show(start())
        compose.onNodeWithTag("routines.addStep").performScrollTo().performClick()
        compose.onNodeWithTag("routines.chooser.function").assertIsDisplayed()
        compose.onNodeWithText("Coming soon").assertIsDisplayed()
        compose.onNodeWithTag("routines.chooser.function").performClick()
        compose.onNodeWithTag("routines.chooser.agent").assertIsDisplayed() // the dialog stays open: Function does nothing
        compose.onNodeWithTag("routines.chooser.agent").performClick()
        val steps = draft().steps
        assertEquals(2, steps.size)
        assertTrue(steps.all { it.kind == RoutineStepKind.AGENT })
        // A new step uses the previous step's final reply by default.
        assertEquals(mapOf("step_1_reply" to "step_1.result"), steps[1].inputs)
        assertEquals(listOf("step_1"), steps[1].dependencies)
    }

    @Test fun initialPromptNameAndSaveFollowLiveValidation() {
        val draft = show(start())
        compose.onNodeWithTag("routines.step.step_1.prompt").performScrollTo()
        compose.onNodeWithText("Initial prompt", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("routines.saveAndPropose").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("routines.name").performScrollTo().performTextReplacement("Daily repo review")
        compose.onNodeWithTag("routines.step.step_1.title").performScrollTo().performTextReplacement("Review repos")
        compose.onNodeWithTag("routines.step.step_1.prompt").performScrollTo().performTextReplacement("Review activity across all repositories in ~/code since yesterday.")
        // Summary is derived at save time; a blank summary is the only remaining issue.
        val issues = (RoutineValidator.validate(draft()) as? RoutinePlanResult.Invalid)?.issues.orEmpty().map { it.code }
        assertEquals(listOf("invalid_summary"), issues)
        assertTrue(RoutineValidator.validate(draft().copy(summary = defaultSummary(draft()))) is RoutinePlanResult.Valid)
        compose.onNodeWithText("Daily at 6:00 am").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("routines.saveAndPropose").performScrollTo().assertIsEnabled().performClick()
        assertEquals(true, saved)
    }

    @Test fun parallelBranchesAndJoinsAreBuiltFromFinalReplies() {
        var d = start()
        d = RoutineValidator.addAgentStep(d, rick.npub, upstreamStepKey = "step_1")
        d = RoutineValidator.addAgentStep(d, rick.npub, upstreamStepKey = "step_1")
        d = RoutineValidator.addAgentStep(d, socrates.npub, upstreamStepKey = "step_2")
        val draft = show(d)
        // Join: step 4 also uses step 3's final reply through the picker.
        compose.onNodeWithTag("routines.step.step_4.use").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.step_4.use.option.step_3").performClick()
        val join = draft().steps.single { it.key == "step_4" }
        assertEquals(listOf("step_2", "step_3"), join.dependencies)
        assertEquals(setOf("step_2.result", "step_3.result"), join.inputs.values.toSet())
        val plan = (RoutineValidator.validate(draft().copy(name = "x", summary = "x", steps = draft().steps.map { it.copy(prompt = "p") })) as RoutinePlanResult.Valid).plan
        assertEquals(listOf(listOf("step_1"), listOf("step_2", "step_3"), listOf("step_4")), plan.waves.map { w -> w.steps.map { it.key } })
        compose.onNodeWithTag("routines.flowStep.step_2").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Runs in parallel").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Waits for 2 replies").performScrollTo().assertIsDisplayed()
        // Preview of resolved inputs names the upstream agent's Final reply.
        compose.onNodeWithTag("routines.step.step_4.previewToggle").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.step_4.preview").performScrollTo().assertIsDisplayed()
    }

    @Test fun reorderAndRemoveKeepDependenciesConsistent() {
        var d = start()
        d = RoutineValidator.addAgentStep(d, rick.npub, upstreamStepKey = "step_1")
        val draft = show(d)
        compose.onNodeWithTag("routines.step.step_2.up").performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("step_2", "step_1"), draft().steps.map { it.key })
        compose.onNodeWithTag("routines.step.step_1.remove").performScrollTo().performClick()
        val only = draft().steps.single()
        assertEquals("step_2", only.key)
        assertTrue(only.inputs.isEmpty() && only.dependencies.isEmpty())
        compose.onNodeWithTag("routines.step.step_2.remove").performScrollTo().assertIsNotEnabled()
    }
}
