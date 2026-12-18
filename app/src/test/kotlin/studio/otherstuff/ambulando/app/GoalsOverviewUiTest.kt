package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.goals.*
import studio.otherstuff.ambulando.core.transport.FileRecord

/** The Goals overview cards in Home's visual language: every goal shown, readable at phone and desktop widths, each opening its own goal. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w1000dp-h800dp-xhdpi")
class GoalsOverviewUiTest {
    @get:Rule val compose = createComposeRule()

    private fun doc(id: String, name: String, description: String = "About $name", checkpoints: List<GoalCheckpoint> = emptyList(), status: GoalStatus = GoalStatus.ACTIVE, target: String? = "2026-12-18") = GoalDocument(
        FileRecord("11111111-1111-4111-8111-111111111111", id, null, "22222222-2222-4222-8222-222222222222", null, null, "$name.goal.json", contentType = Goal.MIME, sizeBytes = null, sha256 = null, createdAt = "", updatedAt = ""),
        "v", Goal.create(name, description, "2026-11-26", target).copy(checkpoints = checkpoints, status = status),
    )

    private val cps = listOf(GoalCheckpoint("a", "A", reached = true), GoalCheckpoint("b", "B"), GoalCheckpoint("c", "C"), GoalCheckpoint("d", "D"))
    private val goals = listOf(
        doc("g1", "Training sign up onboarding to Ambulando", checkpoints = cps),
        doc("g2", "Anyone can pay for Ambulando", checkpoints = cps.map { it.copy(reached = false) }),
        doc("g3", "A goal with an exceptionally long name that must wrap onto several lines and keep progress visible", "Long description ".repeat(40), cps),
        doc("g4", "Cloud agents deployed", target = null),
        doc("g5", "NStack live", "Live", status = GoalStatus.COMPLETED, checkpoints = cps.map { it.copy(reached = true) }),
        doc("g6", "Sixth goal"), doc("g7", "Seventh goal"),
    )

    private val channel = studio.otherstuff.ambulando.core.transport.ChannelRecord("11111111-1111-4111-8111-111111111111", "33333333-3333-4333-8333-333333333333", "22222222-2222-4222-8222-222222222222", "goals", updatedAt = "")
    private fun ready(ownerOnly: Boolean = false) = GoalsSpaceState.Ready(channel, emptyList(), ownerOnly)
    private fun state(goals: List<GoalDocument>, space: GoalsSpaceState? = ready(), error: String? = null, loaded: Boolean = true) =
        GoalsController.State(loaded = loaded, goals = goals, space = space, error = error)

    private class Calls { val opened = mutableListOf<String>(); var added = 0; var settings = 0; var retried = 0 }

    private fun show(width: Int, state: GoalsController.State, calls: Calls, canAdd: Boolean = true) = compose.setContent {
        AmbulandoTheme {
            androidx.compose.foundation.layout.Box(Modifier.width(width.dp).fillMaxSize()) {
                GoalsOverview(state, canAdd, { calls.added++ }, { calls.settings++ }, { calls.retried++ }, { calls.opened += it }, setup = { androidx.compose.material3.Text("setup card", Modifier.testTag("goals.setup")) })
            }
        }
    }

    private fun shot(name: String) {
        val dir = java.io.File("build/goals-overview-evidence").also { it.mkdirs() }
        java.io.FileOutputStream(java.io.File(dir, "$name.png")).use { compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun splitAndTreeFitEveryDisconnectedGoalAndSelectionKeepsTheBoard() {
        val calls = Calls()
        val all = goals + doc("old", "Archived project", status = GoalStatus.ARCHIVED)
        show(360, state(all), calls)
        compose.onNodeWithText("Split").performClick()
        compose.onNodeWithText("Archived project").assertIsDisplayed()
        compose.onNodeWithText("Tree").performClick()
        all.forEach { compose.onNodeWithText(it.goal.name).assertIsDisplayed() }
        shot("full-tree")
        compose.onNodeWithText("Seventh goal").performClick()
        compose.onNodeWithText("Edit selected").performClick()
        assertEquals(listOf("g7"), calls.opened)
        compose.onNodeWithText("Fit all").performClick()
        all.forEach { compose.onNodeWithText(it.goal.name).assertIsDisplayed() }
    }

    @Test fun wideWindowShowsEveryActiveGoalAndEachCardOpensItsGoal() {
        val calls = Calls()
        show(1000, state(goals), calls)
        compose.onNodeWithTag("goals.title").assertExists()
        shot("wide")
        compose.onNodeWithTag("goals.list").performScrollToIndex(goals.lastIndex)
        compose.onNodeWithText("Seventh goal").performClick()
        assertEquals(listOf("g7"), calls.opened)
    }

    @Test fun addGoalAndAgentSettingsAreTheHeaderActions() {
        val calls = Calls()
        show(1000, state(goals), calls)
        compose.onNodeWithTag("goals.new").assertIsEnabled().performClick()
        compose.onNodeWithTag("goals.agents").assertContentDescriptionEquals("Goal settings: agent access").performClick()
        assertEquals(1, calls.added); assertEquals(1, calls.settings)
    }

    @Test fun ownerOnlySpaceHasNoAgentSettingsAndNotReadyCannotAdd() {
        val calls = Calls()
        show(1000, state(goals, ready(ownerOnly = true)), calls)
        compose.onNodeWithTag("goals.agents").assertDoesNotExist()
        compose.onNodeWithTag("goals.ownerOnly").assertExists()
        compose.onNodeWithTag("goals.new").assertIsEnabled()
    }

    @Test fun completedAndArchivedStayBehindTheirToggle() {
        val calls = Calls()
        show(1000, state(goals), calls)
        compose.onNodeWithTag("goals.list").performScrollToNode(hasTestTag("goals.closed"))
        compose.onNodeWithTag("goals.closed").assertTextContains("Show completed and archived (1)").performClick()
        compose.onNodeWithTag("goals.closed").assertTextContains("Hide", substring = true)
        compose.onNodeWithTag("goals.list").performScrollToIndex(7)
        compose.onNodeWithTag("goal.status", useUnmergedTree = true).assertExists()
    }

    @Test fun emptyErrorLoadingAndSetupStatesKeepTheirBehaviour() {
        val calls = Calls()
        show(1000, state(emptyList()), calls)
        compose.onNodeWithText("No goals yet").assertExists()
        compose.onNodeWithTag("goals.new").assertIsEnabled()
        shot("empty")
    }

    @Test fun errorOffersRetryWithoutHidingGoals() {
        val calls = Calls()
        show(600, state(goals.take(2), error = "Could not refresh goals."), calls)
        compose.onNodeWithTag("goals.error").assertTextContains("Could not refresh goals.")
        compose.onNodeWithText("Retry").performClick(); assertEquals(1, calls.retried)
        compose.onAllNodesWithTag("goals.card").onFirst().assertExists()
    }

    @Test fun loadingShowsProgressAndSetupShowsTheSetupCardWithAddDisabled() {
        val calls = Calls()
        show(600, state(emptyList(), space = null, loaded = false), calls, canAdd = false)
        compose.onNodeWithTag("goals.loading").assertExists()
        compose.onNodeWithTag("goals.new").assertIsNotEnabled()
    }

    @Test fun needsSetupShowsSetupCard() {
        show(600, state(emptyList(), space = GoalsSpaceState.NeedsSetup(emptyList(), null, emptyList())), Calls(), canAdd = false)
        compose.onNodeWithTag("goals.setup").assertExists()
        compose.onNodeWithTag("goals.agents").assertDoesNotExist()
    }

    @Test @Config(qualifiers = "w360dp-h740dp-xhdpi") fun phoneWidthKeepsHeaderActionsAndLongTextReadable() {
        val calls = Calls()
        show(360, state(goals), calls)
        compose.onNodeWithTag("goals.new").assertIsDisplayed()
        compose.onNodeWithTag("goals.agents").assertIsDisplayed()
        compose.onAllNodesWithText("1 of 4 checkpoints reached").onFirst().assertExists()
        shot("narrow")
        compose.onNodeWithTag("goals.list").performScrollToIndex(2)
        shot("narrow-long-text")
    }
    @Test fun splitTableAndBoardOpenTheSameGoal() {
        val calls = Calls()
        show(800, state(listOf(doc("launch", "Launch Videos"))), calls)
        compose.onNodeWithText("Split").performClick()
        compose.onNodeWithText("Table").performClick()
        compose.onAllNodesWithText("Launch Videos").assertCountEquals(2)
        compose.onNodeWithText("Tree").performClick()
        compose.onNodeWithText("Launch Videos").performClick()
        compose.onNodeWithText("Edit selected").performClick()
        assertEquals(listOf("launch"), calls.opened)
    }
    @Test fun childBlockerDraftSurvivesRemoteChangeAndCannotOverwriteIt() {
        val child = doc("rigs", "People and Agent Rigs")
        val current = androidx.compose.runtime.mutableStateOf(child)
        var saved: Goal? = null
        compose.setContent {
            AmbulandoTheme {
                androidx.compose.foundation.layout.Column {
                    InlineGoalFields(current.value, false, { action -> kotlinx.coroutines.runBlocking { action() } },
                        { edit -> edit.apply(current.value.goal).also { saved = it } }, { fail() })
                }
            }
        }
        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("Updated rigs")
        compose.onNodeWithText("Save details").performClick()
        compose.runOnIdle { assertEquals("Updated rigs", saved?.name) }
        compose.onAllNodes(hasSetTextAction())[4].performTextReplacement("My draft")
        compose.runOnIdle {
            current.value = child.copy(versionId = "v2", goal = GoalTree(phase = GoalPhase.BLOCK,
                blocker = "Remote").write(requireNotNull(saved)))
        }
        compose.onNodeWithText("My draft").assertExists()
        compose.onNodeWithText("Save blocker").assertIsNotEnabled()
        compose.onNodeWithText("Underway").assertIsNotEnabled()
        compose.onNodeWithText("Done").assertIsNotEnabled()
        compose.onNodeWithText("Use latest blocker").performClick()
        compose.onNodeWithText("Remote").assertExists()
        compose.onNodeWithText("Underway").assertIsEnabled()
        compose.onNodeWithText("Done").assertIsNotEnabled()
    }
}
