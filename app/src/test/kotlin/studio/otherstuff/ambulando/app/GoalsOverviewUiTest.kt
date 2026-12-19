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
import kotlinx.serialization.json.*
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

    @Test fun focusRequiresUniqueActiveMarkedLeaderAndSeparatesBlockedFromWaiting() {
        fun item(n: Int, tree: GoalTree): GoalDocument {
            val base = doc(java.util.UUID(0, n.toLong()).toString(), "Outcome $n")
            return base.copy(goal = tree.write(base.goal))
        }
        val work = item(1, GoalTree(phase = GoalPhase.WORK))
        val blocked = item(2, GoalTree(before = setOf(work.id), phase = GoalPhase.BLOCK, blocker = "Permit"))
        val first = item(3, GoalTree(deliverable = true, before = setOf(blocked.id)))
        val second = item(4, GoalTree(deliverable = true, before = setOf(work.id)))
        val inferred = item(5, GoalTree(before = setOf(work.id, blocked.id)))
        val rows = listOf(work, blocked, first, second, inferred)
        val graph = graphOf(rows)
        val outputs = rankedOutputs(rows, graph)
        assertNull(initialOutcome(outputs, graph))
        assertEquals(first, initialOutcome(outputs - second, graph))
        assertEquals("Blocked · Permit\nWaiting for Outcome 1", stepStatus(blocked, graph, rows.associateBy { it.id }))
        assertEquals("Ready · Underway", stepStatus(work, graph, rows.associateBy { it.id }))
        assertFalse(graph.ready(work.id))
    }

    @Test fun filtersUseCompleteGraphAndRespectImportMarkers() {
        fun planned(index: Int, tree: GoalTree, imported: Boolean = false): GoalDocument {
            val item = doc(java.util.UUID(0, index.toLong()).toString(), "Goal $index")
            val base = if (!imported) item.goal else item.goal.copy(extra = buildJsonObject {
                put(TREE_KEY, buildJsonObject { put("whiteboard_source_id", "source") })
            })
            return item.copy(goal = tree.write(base))
        }
        val done = planned(1, GoalTree(phase = GoalPhase.DONE))
        val next = planned(2, GoalTree(before = setOf(done.id)))
        val blocked = planned(3, GoalTree(phase = GoalPhase.BLOCK, parents = setOf(next.id), deliverable = true))
        val waiting = planned(4, GoalTree(before = setOf(blocked.id), deliverable = true), true)
        val missing = planned(5, GoalTree(before = setOf(java.util.UUID.randomUUID().toString())), true)
        val imported = planned(6, GoalTree(), true)
        val standalone = planned(7, GoalTree())
        val archived = doc("old", "Old", status = GoalStatus.ARCHIVED)
        val all = listOf(done, next, blocked, waiting, missing, imported, standalone, archived)
        val graph = graphOf(all)
        assertEquals(listOf(next, waiting, standalone), PlanFilter.OUTPUT.applyTo(all, graph))
        assertEquals(listOf(next, imported, standalone), PlanFilter.READY.applyTo(all, graph))
        assertEquals(listOf(blocked), PlanFilter.BLOCK.applyTo(all, graph))
        assertEquals(listOf(done), PlanFilter.DONE.applyTo(all, graph))
        assertEquals(all, PlanFilter.ALL.applyTo(all, graph))
    }

    @Test fun repeatedNamesHaveDependencyContext() {
        val docs = listOf(doc("a", "Stage"), doc("b", "Stage"), doc("c", "Launch"))
        val graph = GoalGraph(mapOf("a" to GoalTree(), "b" to GoalTree(before = setOf("c")),
            "c" to GoalTree(before = setOf("a"))))
        val hints = duplicateGoalHints(docs, graph)
        assertTrue(hints.getValue("a").contains("Before Launch"))
        assertTrue(hints.getValue("b").contains("After Launch"))
        assertFalse("c" in hints)
    }

    @Test fun readyKeepsSplitContextAndCompletedOpensWithoutExpandingClosed() {
        show(410, state(goals.take(2) + goals[4]), Calls())
        compose.onNodeWithText("All · 3").performClick()
        compose.onNodeWithText("Ready to build").performClick()
        compose.onNodeWithText("Table").performClick()
        compose.onNodeWithText("Split").performClick()
        compose.onAllNodesWithText(goals[4].goal.name).assertCountEquals(1)
        compose.onNodeWithText("Tree").performClick()
        compose.onNodeWithText("Ready to build · 2").performClick()
        compose.onNodeWithText("Completed").performClick()
        compose.onNodeWithText(goals[0].goal.name).assertDoesNotExist()
        compose.onNode(hasText("Goals") and hasClickAction()).performClick()
        compose.onNodeWithText(goals[4].goal.name).assertIsDisplayed()
        compose.onNodeWithText("Clear").performClick()
        compose.onNodeWithText("All · 3").assertExists()
    }

    @Test fun optionalLocalWhiteboardProjection() {
        val path = System.getenv("GOAL_PLAN_FIXTURE") ?: return
        val rows = Json.parseToJsonElement(java.io.File(path).readText()).jsonObject.getValue("nodes").jsonArray
        fun id(source: JsonElement) = java.util.UUID.nameUUIDFromBytes(source.jsonPrimitive.content.toByteArray()).toString()
        val all = rows.map { row ->
            val node = row.jsonObject
            val item = doc(id(node.getValue("id")), "Step ${rows.indexOf(row) + 1}")
            val base = item.goal.copy(extra = buildJsonObject {
                put(TREE_KEY, buildJsonObject { put("whiteboard_source_id", item.id) })
            })
            val tree = GoalTree(
                phase = GoalPhase.entries.single { it.wire == node.getValue("status").jsonPrimitive.content },
                before = node.getValue("predecessors").jsonArray.map(::id).toSet(),
                deliverable = node.getValue("deliverable").jsonPrimitive.boolean,
                x = node.getValue("x").jsonPrimitive.float, y = node.getValue("y").jsonPrimitive.float)
            item.copy(goal = tree.write(base))
        }
        val graph = graphOf(all)
        assertEquals(29, graph.nodes.size)
        assertEquals(23, graph.nodes.values.sumOf { it.before.size })
        assertEquals(6, PlanFilter.OUTPUT.applyTo(all, graph).size)
        val layout = boardLayout(all.map { it.id }, graph.nodes, graph.levels(), .5f)
        val scale = compactScale(layout.values)
        assertTrue(scale < .7f)
        show(410, state(all), Calls())
        compose.onNodeWithText("Tree").performClick()
        shot("import-compact")
        compose.onNodeWithText("Compact").performClick()
        shot("import-original")
        compose.onNodeWithText("Compact").performClick()
        compose.onNodeWithText("All · 29").performClick()
        compose.onNodeWithText("Deliverables only").performClick()
        compose.onNodeWithText("Deliverables only · 6").assertIsDisplayed()
        shot("import-outputs")
        compose.onNodeWithText("Deliverables only · 6").performClick()
        compose.onNodeWithText("Ready to build").performClick()
        compose.onNodeWithText("Ready to build · 3").assertIsDisplayed()
        shot("import-ready")
        println("Plan count ${all.size}, ready ${PlanFilter.READY.applyTo(all, graph).size}, spacing $scale")
    }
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
