package studio.otherstuff.ambulando.app

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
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
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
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
    val selected = docs.find { it.id == focus } ?: docs.firstOrNull()
    val component = remember(selected?.id, graph) { selected?.let { graph.component(it.id) }.orEmpty() }
    val visible = docs.filter { it.id in component && (!collapsed || it.id == selected?.id || graph.nodes[it.id]?.parents.isNullOrEmpty()) }
    val layout = remember(visible, levels) {
        val columns = mutableMapOf<Int, Int>()
        visible.sortedBy { it.id }.map { doc ->
            val row = levels?.get(doc.id) ?: 0
            val column = columns.getOrDefault(row, 0)
            columns[row] = column + 1
            val tree = graph.nodes[doc.id]
            doc.id to Offset(tree?.x ?: (12f + column * 192), tree?.y ?: (12f + row * 140))
        }.toMap()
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
            Box {
                TextButton({ choosing = true }) { Text("Choose goal") }
                DropdownMenu(choosing, { choosing = false }) {
                    for (item in docs) DropdownMenuItem(text = { Text(item.goal.name) }, onClick = {
                        focus = item.id
                        pan = Offset.Zero
                        choosing = false
                    })
                }
            }
            selected?.let { TextButton({ open(it.id) }) { Text("Edit selected") } }
            if (graph.nodes.values.any { it.parents.isNotEmpty() }) {
                TextButton({ collapsed = !collapsed }) { Text(if (collapsed) "Expand" else "Collapse") }
            }
            TextButton({ zoom = (zoom / 1.2f).coerceAtLeast(.25f) }) { Text("−") }
            TextButton({ zoom = 1f; pan = Offset.Zero }) { Text("${(100 * zoom).roundToInt()}% · Reset") }
            TextButton({ zoom = (zoom * 1.2f).coerceAtMost(2f) }) { Text("+") }
            TextButton({ val m = undo.last(); move(Move(m.id, m.to, m.from), -1) }, enabled = undo.isNotEmpty() && !saving) { Text("Undo") }
            TextButton({ move(redo.last(), 1) }, enabled = redo.isNotEmpty() && !saving) { Text("Redo") }
        }
        if (levels == null) Text("Dependency cycle detected. Remove a link to continue.")
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val scale = zoom * density
        fun point(id: String) = (drag?.takeIf { it.first == id }?.second ?: layout.getValue(id)) * scale + pan
        Box(Modifier.fillMaxSize().clipToBounds().background(Color(0xffeef2f8))
            .pointerInput(Unit) {
                detectTransformGestures { center, delta, factor, _ ->
                    val next = (zoom * factor).coerceIn(.25f, 2f)
                    pan = center - (center - pan) * (next / zoom) + delta
                    zoom = next
                }
            }) {
            Canvas(Modifier.matchParentSize()) {
                for ((id, node) in graph.nodes) {
                    if (id !in layout) continue
                    for (source in node.before) {
                        if (source !in layout) continue
                        val start = point(source) + Offset(76f, 46f) * scale
                        val end = point(id) + Offset(76f, 46f) * scale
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
            for (doc in visible.filter { it.id in graph.nodes }) key(doc.id) {
                val node = graph.nodes.getValue(doc.id)
                val pos = point(doc.id)
                val shape = RoundedCornerShape(10.dp)
                val editable = doc.file.raw.string("goals_authority") == "relational" && writable == doc.file.channelId && !saving && doc.goal.status != GoalStatus.ARCHIVED
                Column(Modifier.offset { IntOffset(pos.x.roundToInt(), pos.y.roundToInt()) }
                    .size((152 * zoom).dp, (92 * zoom).dp)
                    .background(node.phase.fill(), shape)
                    .border(if (doc.id == selected?.id) 4.dp else 2.dp, if (node.deliverable) Color(0xff205fce) else Color(0xff8995a4), shape)
                    .then(if (!editable) Modifier else Modifier.pointerInput(doc.versionId, scale, layout) {
                        detectDragGestures(onDragStart = { drag = doc.id to layout.getValue(doc.id) },
                            onDragCancel = { drag = null }, onDragEnd = {
                                drag?.second?.let { move(Move(doc.id, node, node.copy(x = it.x, y = it.y)), 0) }
                            }) { change, amount ->
                            change.consume()
                            drag = doc.id to ((drag?.second ?: layout.getValue(doc.id)) + amount / scale)
                        }
                    }).clickable { focus = doc.id }.padding((9 * zoom).dp)) {
                    Text(doc.goal.name, color = Color.Black, fontSize = (14 * zoom).sp, lineHeight = (17 * zoom).sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(if (graph.ready(doc.id)) "◆ Ready" else node.phase.label, color = Color(0xff153f46),
                        fontSize = (12 * zoom).sp, lineHeight = (15 * zoom).sp)
                }
            }
        }
    }
}
