package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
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

    @Test fun renderedBoardFocusPinchClearAndOpen() {
        val docs = (1..9).map { i ->
            val file = FileRecord("11111111-1111-4111-8111-111111111111", "g$i", null,
                "22222222-2222-4222-8222-222222222222", null, null, "$i.goal.json",
                contentType = Goal.MIME, sizeBytes = null, sha256 = null, createdAt = "", updatedAt = "")
            GoalDocument(file, "v1", Goal.create("Step $i", "Example"))
        }
        var opened: String? = null
        compose.setContent {
            AmbulandoTheme {
                GoalsOverview(GoalsController.State(loaded = true, goals = docs), false, {}, {}, {},
                    { opened = it }, setup = {})
            }
        }
        compose.onNodeWithText("Tree").performClick()
        val board = compose.onNodeWithTag("goal.board")
        val node = compose.onNodeWithText("Step 1")
        val start = node.fetchSemanticsNode().boundsInRoot
        val origin = board.fetchSemanticsNode().boundsInRoot.topLeft
        board.performTouchInput { click(start.center - origin) }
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
        compose.onNodeWithText("Edit & links").performClick()
        compose.runOnIdle { assertEquals("g1", opened) }
        compose.onNodeWithText("Fit all").performClick()
        compose.onNodeWithText("Edit & links").assertDoesNotExist()
        assertEquals(start.width, node.fetchSemanticsNode().boundsInRoot.width, 1f)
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
