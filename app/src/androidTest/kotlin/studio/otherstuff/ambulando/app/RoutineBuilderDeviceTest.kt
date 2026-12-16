package studio.otherstuff.ambulando.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.routines.RoutineDraft
import studio.otherstuff.ambulando.core.routines.RoutinePlanResult
import studio.otherstuff.ambulando.core.routines.RoutineSchedule
import studio.otherstuff.ambulando.core.routines.RoutineValidator

/** The visual Routine builder on a real device: Add step chooser, final-reply branching and a join, live validation, save. */
@RunWith(AndroidJUnit4::class)
class RoutineBuilderDeviceTest {
    @get:Rule val compose = createComposeRule()

    private val socrates = RoutineAgentOption("npub10xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqpkge6d", "Socrates")
    private val rick = RoutineAgentOption("npub1ccz8l9zpa47k6vz9gphftsrumpw80rjt3nhnefat4symjhrsnmjs38mnyd", "Rick")
    private val brick = RoutineAgentOption("npub1lycg5qvjtrp3qjf5f7zl382j9x6nrjz9sdhenvyxq8c3808qxmus6gq266", "Brick")
    private val channel = "00000000-0000-4000-8000-000000000001"

    @Test fun buildsABranchAndJoinRoutineFromTheChooser() {
        var draft by mutableStateOf(
            RoutineValidator.addAgentStep(
                RoutineDraft(channelId = channel, deviceId = "00000000-0000-4000-8000-000000000002", schedule = RoutineSchedule(hour = 6, minute = 0, timezone = "Australia/Perth")),
                socrates.npub,
            ),
        )
        var saved: Boolean? = null
        compose.setContent {
            AmbulandoTheme {
                RoutineBuilder(draft, listOf(socrates, rick, brick), null, listOf(channel to "General"), true, { draft = it }, {}, { saved = it })
            }
        }
        compose.onNodeWithTag("routines.name").performTextReplacement("Daily repo review and risk briefing")
        compose.onNodeWithTag("routines.step.step_1.prompt").performScrollTo().performTextReplacement("Review activity across all repositories in ~/code since yesterday.")
        compose.onNodeWithTag("routines.step.step_1.title").performScrollTo().performTextReplacement("Repo review")
        // Two agents each use Socrates' final reply (parallel), a third joins both.
        repeat(3) {
            compose.onNodeWithTag("routines.addStep").performScrollTo().performClick()
            compose.onNodeWithText("Coming soon").assertIsDisplayed()
            compose.onNodeWithTag("routines.chooser.agent").performClick()
        }
        compose.runOnIdle {
            draft = draft.copy(steps = draft.steps.map {
                when (it.key) {
                    "step_2" -> it.copy(agentNpub = rick.npub, title = "Briefing", prompt = "Write a morning briefing.")
                    "step_3" -> it.copy(agentNpub = brick.npub, title = "Risks", prompt = "Identify release risks.", dependencies = listOf("step_1"), inputs = mapOf("step_1_reply" to "step_1.result"))
                    "step_4" -> it.copy(title = "Action note", prompt = "Combine into one note.", dependencies = listOf("step_2"), inputs = mapOf("step_2_reply" to "step_2.result"))
                    else -> it
                }
            })
        }
        compose.onNodeWithTag("routines.step.step_4.use").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.step_4.use.option.step_3").performClick()
        compose.onNodeWithText("Runs in parallel").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Waits for 2 replies").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            val plan = (RoutineValidator.validate(draft.copy(summary = defaultSummary(draft))) as RoutinePlanResult.Valid).plan
            assertEquals(listOf(listOf("step_1"), listOf("step_2", "step_3"), listOf("step_4")), plan.waves.map { w -> w.steps.map { it.key } })
            assertTrue(plan.hasBranches && plan.hasJoins)
        }
        compose.onNodeWithTag("routines.saveAndPropose").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(true, saved) }
    }
}
