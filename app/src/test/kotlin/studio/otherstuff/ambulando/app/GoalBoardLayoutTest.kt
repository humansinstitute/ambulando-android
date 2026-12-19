package studio.otherstuff.ambulando.app

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.goals.GoalTree
import kotlin.math.abs

class GoalBoardLayoutTest {
    @Test fun horizontalMoveOfDisplacedCardPreservesSavedHeight() {
        val node = GoalTree(x = 20f, y = 40f)
        val displayed = Offset(400f, 240f)
        assertEquals(Offset(60f, 40f), savedPosition(node, displayed, Offset(220f, 120f), .5f))
    }

    @Test fun everyCardFitsWithNegativeCoordinatesOutliersCollisionsAndMissingMetadata() {
        val nodes = mapOf("a" to GoalTree(x = -100000f, y = -500f),
            "b" to GoalTree(x = 100000f, y = 400f),
            "c" to GoalTree(x = 100000f, y = 400f), "d" to GoalTree())
        val ids = nodes.keys.toList() + "unknown"
        val layout = boardLayout(ids, nodes, emptyMap(), .5f)
        assertEquals(ids.toSet(), layout.keys)
        assertEquals(Offset(-100000f, -500f), layout["a"])
        assertEquals(Offset(100000f, 400f), layout["b"])
        for ((id, pos) in layout) for ((other, next) in layout) if (id != other) {
            assertTrue(abs(pos.x - next.x) >= cardWidth || abs(pos.y - next.y) >= cardHeight)
        }
        val viewport = IntSize(600, 320)
        val (zoom, pan) = fitBoard(layout.values, viewport, 2f)
        for (pos in layout.values) {
            val top = pos * (zoom * 2) + pan
            val bottom = top + cardCenter * (zoom * 4)
            assertTrue(top.x >= 0 && top.y >= 0)
            assertTrue(bottom.x <= viewport.width && bottom.y <= viewport.height)
        }
    }
}
