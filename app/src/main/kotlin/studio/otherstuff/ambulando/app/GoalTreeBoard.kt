package studio.otherstuff.ambulando.app

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.core.goals.*
import studio.otherstuff.ambulando.core.transport.string
import kotlin.math.roundToInt

private fun GoalPhase.fill() = when (this) {
    GoalPhase.WAIT -> Color.White
    GoalPhase.BLOCK -> Color(0xffffc1bb)
    GoalPhase.WORK -> Color(0xffffd19c)
    GoalPhase.DONE -> Color(0xffb4e7c3)
}

@Composable
internal fun PlanLabel(doc: GoalDocument, graph: GoalGraph) {
    val node = graph.nodes[doc.id] ?: return
    val ready = graph.ready(doc.id)
    Text(if (ready) "◆ Ready" else node.phase.label, color = Color.Black, fontSize = 12.sp,
        modifier = Modifier.background(node.phase.fill(), RoundedCornerShape(6.dp))
            .border(1.dp, if (ready) Color(0xff087f80) else Color.LightGray, RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp, vertical = 2.dp))
}

internal fun graphOf(docs: List<GoalDocument>) = GoalGraph(docs.mapNotNull { doc ->
    doc.goal.tree?.let { doc.id to it }
}.toMap())

private data class Move(val id: String, val from: GoalTree, val to: GoalTree)

@Composable
internal fun GoalBoard(docs: List<GoalDocument>, goals: GoalsController?, writable: String?,
                       open: (String) -> Unit, modifier: Modifier) {
    val graph = remember(docs) { graphOf(docs) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current.density
    val undo = remember(goals) { mutableStateListOf<Move>() }
    val redo = remember(goals) { mutableStateListOf<Move>() }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var drag by remember { mutableStateOf<Pair<String, Offset>?>(null) }
    val levels = remember(graph) { runCatching { graph.levels() }.getOrNull() }
    var collapsed by remember(goals) { mutableStateOf(false) }
    var focus by remember(goals) { mutableStateOf<String?>(null) }
    val selected = docs.find { it.id == focus }
    val visible = docs.filter { !collapsed || it.id == selected?.id || graph.nodes[it.id]?.parents.isNullOrEmpty() }
    val fullLayout = remember(docs, levels, viewport) {
        boardLayout(docs.map { it.id }, graph.nodes, levels.orEmpty(), viewport.width.toFloat() / viewport.height.coerceAtLeast(1))
    }
    val layout = remember(visible, fullLayout) { visible.associate { it.id to fullLayout.getValue(it.id) } }
    val fitted = remember(layout, viewport, density) { fitBoard(layout.values, viewport, density) }
    var camera by remember(goals, viewport, fullLayout.keys) { mutableStateOf<BoardCamera?>(null) }
    val (zoom, pan) = camera ?: fitted
    val center = Offset(viewport.width / 2f, viewport.height / 2f)
    fun select(id: String) {
        focus = id
        collapsed = false
        camera = BoardCamera(1f, center - (fullLayout.getValue(id) + cardCenter) * density)
    }
    fun magnify(factor: Float) {
        val next = (zoom * factor).coerceIn(minOf(.25f, fitted.zoom), 2f)
        camera = BoardCamera(next, center - (center - pan) * (next / zoom))
    }
    fun move(m: Move, history: Int) {
        val doc = docs.find { it.id == m.id } ?: return
        if (saving || goals == null || writable != doc.file.channelId) return
        if (doc.goal.tree != m.from) {
            error = "Goal changed elsewhere. Move it again."
            return
        }
        saving = true
        scope.launch {
            try {
                goals.changeTree(doc, m.to)
                when (history) {
                    -1 -> redo.add(undo.removeAt(undo.lastIndex))
                    1 -> undo.add(redo.removeAt(redo.lastIndex))
                    else -> { undo.add(m); redo.clear() }
                }
                error = null
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                error = "Move could not be confirmed. Check the refreshed position."
                goals.refresh()
            }
            finally { saving = false; drag = null }
        }
    }
    Column(modifier) {
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            var choosing by remember { mutableStateOf(false) }
            TextButton({ collapsed = false; camera = null; focus = null }) { Text("Fit all") }
            Box {
                TextButton({ choosing = true }) { Text("Choose goal") }
                DropdownMenu(choosing, { choosing = false }) {
                    for (item in docs) DropdownMenuItem(text = { Text(item.goal.name) }, onClick = {
                        select(item.id)
                        choosing = false
                    })
                }
            }
            selected?.let { TextButton({ open(it.id) }) { Text("Edit selected") } }
            if (graph.nodes.values.any { it.parents.isNotEmpty() }) {
                TextButton({ collapsed = !collapsed; camera = null }) { Text(if (collapsed) "Expand" else "Collapse") }
            }
            TextButton({ magnify(1 / 1.2f) }) { Text("−") }
            TextButton({ magnify(1 / zoom) }) { Text("${(100 * zoom).roundToInt()}%") }
            TextButton({ magnify(1.2f) }) { Text("+") }
            TextButton({ val m = undo.last(); move(Move(m.id, m.to, m.from), -1) }, enabled = undo.isNotEmpty() && !saving) { Text("Undo") }
            TextButton({ move(redo.last(), 1) }, enabled = redo.isNotEmpty() && !saving) { Text("Redo") }
        }
        if (levels == null) Text("Dependency cycle detected. Remove a link to continue.")
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val scale = zoom * density
        fun point(id: String) = (drag?.takeIf { it.first == id }?.second ?: layout.getValue(id)) * scale + pan
        Box(Modifier.fillMaxSize().onSizeChanged { viewport = it }.clipToBounds().background(Color(0xffeef2f8))
            .pointerInput(fitted, viewport) {
                detectTransformGestures { center, delta, factor, _ ->
                    val current = camera ?: fitted
                    val next = (current.zoom * factor).coerceIn(minOf(.25f, fitted.zoom), 2f)
                    camera = BoardCamera(next, center - (center - current.pan) * (next / current.zoom) + delta)
                }
            }) {
            Canvas(Modifier.matchParentSize()) {
                for ((id, node) in graph.nodes) {
                    if (id !in layout) continue
                    for (parent in node.parents) {
                        if (parent !in layout) continue
                        val anchor = (cardCenter + Offset(16f, 16f)) * scale
                        drawLine(Color(0xff5268ab), point(parent) + anchor, point(id) + anchor,
                            2 * scale, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f * scale, 4f * scale)))
                    }
                    for (source in node.before) {
                        if (source !in layout) continue
                        val start = point(source) + cardCenter * scale
                        val end = point(id) + cardCenter * scale
                        val color = Color(0xff236758)
                        drawLine(color, start, end, 2 * scale)
                        val delta = end - start
                        if (delta.getDistance() < 1f) continue
                        val unit = delta / delta.getDistance()
                        val middle = start + delta / 2f
                        for (sign in listOf(-1f, 1f)) drawLine(color, middle,
                            middle - unit * (9 * scale) + Offset(-unit.y, unit.x) * (sign * 6 * scale), 2 * scale)
                    }
                }
            }
            for (doc in visible) key(doc.id) {
                val node = graph.nodes[doc.id] ?: GoalTree()
                val pos = point(doc.id)
                val shape = RoundedCornerShape(10.dp)
                val editable = doc.id in graph.nodes && doc.file.raw.string("goals_authority") == "relational" && writable == doc.file.channelId && !saving && doc.goal.status != GoalStatus.ARCHIVED
                Column(Modifier.offset { IntOffset(pos.x.roundToInt(), pos.y.roundToInt()) }
                    .size((cardWidth * zoom).dp, (cardHeight * zoom).dp)
                    .wrapContentSize(androidx.compose.ui.Alignment.TopStart, unbounded = true)
                    .requiredSize(cardWidth.dp, cardHeight.dp)
                    .graphicsLayer { scaleX = zoom; scaleY = zoom; transformOrigin = TransformOrigin(0f, 0f) }
                    .background(node.phase.fill(), shape)
                    .border(if (doc.id == selected?.id) 4.dp else 2.dp, if (node.deliverable) Color(0xff205fce) else Color(0xff8995a4), shape)
                    .then(if (!editable) Modifier else Modifier.pointerInput(doc.versionId, scale, layout) {
                        detectDragGestures(onDragStart = { drag = doc.id to layout.getValue(doc.id) },
                            onDragCancel = { drag = null }, onDragEnd = {
                                drag?.second?.let { move(Move(doc.id, node, node.copy(x = it.x, y = it.y)), 0) }
                            }) { change, amount ->
                            change.consume()
                            drag = doc.id to ((drag?.second ?: layout.getValue(doc.id)) + amount / density)
                        }
                    }).clickable { select(doc.id) }.padding(9.dp)) {
                    Text(doc.goal.name, color = Color.Black, fontSize = 14.sp, lineHeight = 17.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(when {
                        doc.goal.status == GoalStatus.ARCHIVED -> "Archived"
                        doc.id !in graph.nodes -> "Plan unavailable"
                        graph.ready(doc.id) -> "◆ Ready"
                        else -> node.phase.label
                    }, color = Color(0xff153f46),
                        fontSize = 12.sp, lineHeight = 15.sp)
                }
            }
        }
    }
}
