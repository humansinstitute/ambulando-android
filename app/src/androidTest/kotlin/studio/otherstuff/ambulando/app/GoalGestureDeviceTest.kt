package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.goals.*
import studio.otherstuff.ambulando.core.transport.FileRecord

class GoalGestureDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun switchOutcomeExpandAndReturnToBoard() {
        fun id(n: Int) = java.util.UUID(0, n.toLong()).toString()
        fun item(n: Int, name: String, tree: GoalTree) = GoalDocument(
            FileRecord(id(100), id(n), null, id(101), null, null, "$n.goal.json",
                contentType = Goal.MIME, sizeBytes = null, sha256 = null, createdAt = "", updatedAt = ""),
            "v1", tree.write(Goal.create(name, "Example")))
        val docs = listOf(
            item(1, "Film", GoalTree(deliverable = true)),
            item(2, "Release", GoalTree(deliverable = true, before = setOf(id(3), id(4), id(5)))),
            item(3, "Service", GoalTree(before = setOf(id(6), id(7)))),
            item(4, "Store", GoalTree(phase = GoalPhase.BLOCK, blocker = "Approval")),
            item(5, "Policy", GoalTree(phase = GoalPhase.DONE)),
            item(6, "Testing", GoalTree(phase = GoalPhase.WORK, before = setOf(id(5)))),
            item(7, "Review", GoalTree()),
            item(8, "Camera", GoalTree(parents = setOf(id(1)))),
            item(9, "Record", GoalTree(parents = setOf(id(1)), before = setOf(id(8)))))
        val live = mutableStateOf(docs)
        assertEquals(listOf(docs[0], docs[6], docs[7]), PlanFilter.READY.applyTo(docs, graphOf(docs)))
        var opened: String? = null
        compose.setContent {
            AmbulandoTheme {
                GoalsOverview(GoalsController.State(loaded = true, goals = live.value), false, {}, {}, {}, { opened = it }, setup = {})
            }
        }
        compose.onNodeWithText("Waiting for Service, Store").assertExists()
        compose.onNodeWithText("Ready to work on · Testing, Review").performScrollTo().assertExists()
        compose.onNodeWithText("Expand branch").performScrollTo().performClick()
        compose.onNodeWithText("Ready · Underway").performScrollTo().performClick()
        assertEquals(id(6), opened)
        compose.onNodeWithText("Hide completed").performClick()
        compose.onNodeWithText("Show completed").performClick()
        compose.onNodeWithText("Film").performClick()
        compose.onNodeWithText("Expand branch").performScrollTo().performClick()
        compose.onAllNodesWithText("Camera").assertCountEquals(2)
        compose.onNodeWithText("Full board").performClick()
        compose.onNodeWithTag("goal.board").assertExists()
        compose.onNodeWithText("+").performScrollTo().performClick()
        val zoom = compose.onNodeWithText("%", substring = true).fetchSemanticsNode()
            .config[androidx.compose.ui.semantics.SemanticsProperties.Text].single().text
        val board = compose.onNodeWithTag("goal.board")
        board.performTouchInput { swipe(center, center + Offset(25f, 30f)) }
        val before = compose.onNodeWithText("Record").fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { live.value = docs.dropLast(1) }
        compose.waitForIdle()
        compose.runOnIdle { live.value = docs }
        compose.onNodeWithText(zoom).assertExists()
        assertEquals(before, compose.onNodeWithText("Record").fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithText("Focus").performClick()
        compose.onAllNodesWithText("Camera").assertCountEquals(2)
        compose.onNodeWithText("Full board").performClick()
        compose.onNodeWithText(zoom).assertExists()
    }

    @Test fun renderedBoardFocusPinchClearAndOpen() {
        val docs = (1..9).map { i ->
            val file = FileRecord("11111111-1111-4111-8111-111111111111", "g$i", null,
                "22222222-2222-4222-8222-222222222222", null, null, "$i.goal.json",
                contentType = Goal.MIME, sizeBytes = null, sha256 = null, createdAt = "", updatedAt = "")
            GoalDocument(file, "v1", Goal.create("Step $i", "Example"))
        }
        var opened: String? = null
        val showing = mutableStateOf(true)
        compose.setContent {
            AmbulandoTheme {
                val holder = rememberSaveableStateHolder()
                if (showing.value) holder.SaveableStateProvider("goals") {
                    GoalsOverview(GoalsController.State(loaded = true, goals = docs), false, {}, {}, {},
                        { opened = it; showing.value = false }, setup = {})
                }
            }
        }
        compose.onNodeWithText("Tree").performClick()
        val board = compose.onNodeWithTag("goal.board")
        val node = compose.onNodeWithText("Step 5")
        val start = node.fetchSemanticsNode().boundsInRoot
        val origin = board.fetchSemanticsNode().boundsInRoot.topLeft
        board.performTouchInput { click(start.center - origin) }
        board.assertDoesNotExist()
        compose.runOnIdle { assertEquals("g5", opened); opened = null; showing.value = true }
        compose.onNodeWithText("Edit & links").assertIsDisplayed()
        val before = node.fetchSemanticsNode().boundsInRoot
        board.performTouchInput {
            down(0, center - Offset(50f, 0f))
            down(1, center + Offset(50f, 0f))
            updatePointerTo(0, center - Offset(75f, 0f))
            updatePointerTo(1, center + Offset(75f, 0f))
            move()
            up(1)
            up(0)
        }
        assertTrue(node.fetchSemanticsNode().boundsInRoot.width > before.width * 1.3f)
        compose.onNodeWithText("All · 9").performClick()
        compose.onNodeWithText("Ready to build").performClick()
        compose.onNodeWithText("Clear").performClick()
        compose.runOnIdle { assertNull(opened) }
        val zoomed = node.fetchSemanticsNode().boundsInRoot
        board.performTouchInput { click(zoomed.center - origin) }
        board.assertDoesNotExist()
        compose.runOnIdle { assertEquals("g5", opened); opened = null; showing.value = true }
        assertEquals(zoomed, node.fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithText("Fit all").performClick()
        compose.onNodeWithText("Edit & links").assertDoesNotExist()
        assertEquals(start.width, node.fetchSemanticsNode().boundsInRoot.width, 1f)
    }

    @Test fun compactOverlappingLinksAfterPanAndZoom() {
        val ids = listOf("11111111-1111-4111-8111-111111111111", "22222222-2222-4222-8222-222222222222")
        val docs = ids.mapIndexed { i, id ->
            val file = FileRecord(ids.first(), id, null, ids.last(), null, null, "$i.goal.json",
                contentType = Goal.MIME, sizeBytes = null, sha256 = null, createdAt = "", updatedAt = "")
            val inputs = ids.take(i).toSet()
            GoalDocument(file, "v1", GoalTree(inputs, inputs, x = 0f, y = i * 420f).write(plannedGoal("Step $i")))
        }
        var opened: String? = null
        compose.setContent { AmbulandoTheme {
            GoalBoard(docs, docs, graphOf(docs), PlanFilter.ALL, null, null, { opened = it }, Modifier.fillMaxSize())
        } }
        val board = compose.onNodeWithTag("goal.board")
        board.performTouchInput {
            down(0, center - Offset(80f, 0f))
            down(1, center + Offset(80f, 0f))
            updatePointerTo(0, center - Offset(70f, 0f))
            updatePointerTo(1, center + Offset(70f, 0f))
            move(); up(1); up(0)
        }
        board.performTouchInput { swipe(center, center + Offset(42f, 0f)) }
        compose.onNodeWithText("Choose a link").assertDoesNotExist()
        val first = compose.onNodeWithText("Step 0").fetchSemanticsNode().boundsInRoot
        val last = compose.onNodeWithText("Step 1").fetchSemanticsNode().boundsInRoot
        val origin = board.fetchSemanticsNode().boundsInRoot.topLeft
        val midpoint = (first.center + last.center) / 2f - origin
        board.performTouchInput { click(midpoint + Offset(first.width * 8 / cardWidth, 0f)) }
        compose.onNodeWithText("Choose a link").assertIsDisplayed()
        compose.onNodeWithText("Dependency", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Parent", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertNull(opened) }
    }

    @Test fun liveGoalSearchDisambiguatesAndCancels() {
        val docs = listOf("Swarming", "Swarming", "Launch").mapIndexed { i, name ->
            val file = FileRecord("11111111-1111-4111-8111-111111111111", "g$i", null,
                "22222222-2222-4222-8222-222222222222", null, null, "$i.goal.json",
                contentType = Goal.MIME, sizeBytes = null, sha256 = null, createdAt = "", updatedAt = "")
            GoalDocument(file, "v1", Goal.create(name, "Example"))
        }
        var selected: String? = null
        compose.setContent { AmbulandoTheme { GoalSearch(docs, { selected = "cancel" }) { selected = it.id } } }
        compose.onNodeWithText("Launch").assertIsDisplayed()
        val search = compose.onNodeWithTag("goal.search")
        search.performTextInput("sWa")
        compose.onNodeWithText("Launch").assertDoesNotExist()
        compose.onAllNodesWithText("Swarming").assertCountEquals(2)
        compose.onNodeWithText("#g1").performClick()
        compose.runOnIdle { assertEquals("g1", selected) }
        search.performTextReplacement("missing")
        compose.onNodeWithText("No matching goals").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals("cancel", selected) }
    }

    @Test fun panWheelDragAndPinchDuringDrag() {
        val fit = BoardCamera(.5f, Offset.Zero)
        var camera = fit
        val saves = mutableListOf<Offset>()
        var preview: Offset? = null
        compose.setContent {
            Box(Modifier.fillMaxSize().testTag("board").boardGestures(
                Unit, mapOf("a" to Offset.Zero), setOf("a"), 2f, fit,
                { camera }, { camera = it }, { preview = it?.second }, { _, pos -> saves.add(pos) }))
        }
        val board = compose.onNodeWithTag("board")
        board.performTouchInput { swipe(Offset(220f, 230f), Offset(180f, 170f)) }
        compose.runOnIdle {
            assertEquals(Offset(-40f, -60f), camera.pan)
            assertTrue(saves.isEmpty())
            camera = BoardCamera(1f, Offset.Zero)
        }
        board.performTouchInput { swipe(Offset(40f, 50f), Offset(140f, 110f)) }
        compose.runOnIdle { assertEquals(Offset(50f, 30f), saves.single()) }
        board.performTouchInput {
            down(0, Offset(40f, 60f))
            moveTo(0, Offset(80f, 60f))
            down(1, Offset(180f, 60f))
            updatePointerTo(0, Offset(30f, 60f))
            updatePointerTo(1, Offset(230f, 60f))
            move()
            up(1)
            up(0)
        }
        compose.runOnIdle {
            assertEquals(2f, camera.zoom, .01f)
            assertEquals(Offset(-130f, -60f), camera.pan)
            assertNull(preview)
            assertEquals(1, saves.size)
        }
        board.performMouseInput { moveTo(Offset(100f, 100f)); scroll(-1f) }
        compose.runOnIdle {
            assertTrue(camera.zoom > 2f)
            assertEquals(115f, (100f - camera.pan.x) / camera.zoom, .01f)
            assertEquals(1, saves.size)
        }
    }
}
