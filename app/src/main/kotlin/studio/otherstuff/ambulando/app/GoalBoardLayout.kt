package studio.otherstuff.ambulando.app

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import studio.otherstuff.ambulando.core.goals.GoalTree
import kotlin.math.*

internal const val cardWidth = 164f
internal const val cardHeight = 100f
internal val cardCenter = Offset(cardWidth / 2, cardHeight / 2)
internal data class BoardCamera(val zoom: Float, val pan: Offset)

internal fun fitBoard(points: Collection<Offset>, size: IntSize, density: Float): BoardCamera {
    if (points.isEmpty() || size.width == 0 || size.height == 0) return BoardCamera(1f, Offset.Zero)
    val left = points.minOf { it.x }
    val top = points.minOf { it.y }
    val width = points.maxOf { it.x } + cardWidth - left
    val height = points.maxOf { it.y } + cardHeight - top
    val scale = minOf(size.width / (width + 24), size.height / (height + 24), density)
    val center = Offset(left + width / 2, top + height / 2)
    return BoardCamera(scale / density, Offset(size.width / 2f, size.height / 2f) - center * scale)
}

/** Reserve shared positions first. Resolve overlaps only for display, without writing inferred positions. */
internal fun boardLayout(ids: List<String>, nodes: Map<String, GoalTree>, levels: Map<String, Int>,
                         aspect: Float): Map<String, Offset> {
    val positions = mutableMapOf<String, Offset>()
    val stepX = cardWidth + 36
    val stepY = cardHeight + 44
    val columns = ceil(sqrt(ids.size * aspect * stepY / stepX)).toInt().coerceAtLeast(1)
    val occupied = mutableSetOf<Pair<Int, Int>>()
    fun place(id: String, pos: Offset): Boolean {
        // Each card reserves the grid cells touched by its padded rectangle.
        val xs = floor(pos.x / 16).toInt()..floor((pos.x + cardWidth + 6) / 16).toInt()
        val ys = floor(pos.y / 16).toInt()..floor((pos.y + cardHeight + 6) / 16).toInt()
        for (x in xs) for (y in ys) if (x to y in occupied) return false
        for (x in xs) for (y in ys) occupied.add(x to y)
        positions[id] = pos
        return true
    }
    for (id in ids.sorted()) {
        val node = nodes[id] ?: continue
        val x = node.x ?: continue
        val y = node.y ?: continue
        place(id, Offset(x, y))
    }
    val origin = Offset(positions.values.minOfOrNull { it.x } ?: 0f, positions.values.minOfOrNull { it.y } ?: 0f)
    var row = 0
    for (layer in ids.filterNot { it in positions }.groupBy { levels[it] ?: 0 }.toSortedMap().values) {
        var slot = 0
        for (id in layer.sorted()) {
            while (true) {
                val point = origin + Offset(slot % columns * stepX, (row + slot / columns) * stepY)
                slot++
                if (place(id, point)) break
            }
        }
        row += (slot + columns - 1) / columns
    }
    return positions
}
