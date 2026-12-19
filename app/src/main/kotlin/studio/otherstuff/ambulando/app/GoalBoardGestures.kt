package studio.otherstuff.ambulando.app

import androidx.compose.foundation.gestures.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.*
import kotlin.math.pow

/** Work in viewport pixels. A second finger permanently disarms the move for this gesture. */
internal fun Modifier.boardGestures(
    cameraKey: Any, layout: Map<String, Offset>, editable: Set<String>, density: Float, fit: BoardCamera,
    camera: () -> BoardCamera, update: (BoardCamera) -> Unit,
    preview: (Pair<String, Offset>?) -> Unit, commit: (String, Offset) -> Unit,
    tap: (Offset, Float) -> Unit = { _, _ -> },
) = pointerInput(cameraKey, layout, editable, density, fit) {
    awaitEachGesture {
        val first = awaitPointerEvent(PointerEventPass.Initial)
        val down = first.changes.first()
        if (first.type == PointerEventType.Scroll) {
            val ticks = down.scrollDelta.y
            if (ticks.isFinite() && ticks != 0f) {
                update(camera().transform(down.position, Offset.Zero, 1.3f.pow(-ticks), fit.zoom))
                down.consume()
            }
            return@awaitEachGesture
        }
        if (!down.changedToDownIgnoreConsumed()) return@awaitEachGesture
        val initial = camera()
        val scale = initial.zoom * density
        val point = (down.position - initial.pan) / scale
        val hit = layout.entries.firstOrNull { (_, pos) ->
            val delta = point - pos
            delta.x in 0f..cardWidth && delta.y in 0f..cardHeight
        }?.key
        if (hit == null) down.consume()
        val draggable = hit?.takeIf { it in editable }
        var multi = false
        var moved = false
        var target: Offset? = null
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Scroll) { multi = true; continue }
                val fingers = event.changes.count { it.pressed }
                if (fingers > 1) {
                    multi = true
                    preview(null)
                }
                val delta = event.changes.first().position - down.position
                if (!moved && delta.getDistance() > viewConfiguration.touchSlop) moved = true
                if (multi || moved) {
                    when {
                        multi && fingers > 1 -> update(camera().transform(event.calculateCentroid(useCurrent = false),
                            event.calculatePan(), event.calculateZoom(), fit.zoom))
                        multi -> Unit
                        draggable != null -> {
                            target = layout.getValue(draggable) + delta / scale
                            preview(draggable to target)
                        }
                        else -> update(initial.copy(pan = initial.pan + delta))
                    }
                    event.changes.forEach { it.consume() }
                }
                if (fingers == 0) break
            }
            if (!multi && draggable != null && target != null) commit(draggable, target)
            if (!multi && !moved && hit == null) tap(point, initial.zoom)
        } finally {
            preview(null)
        }
    }
}
