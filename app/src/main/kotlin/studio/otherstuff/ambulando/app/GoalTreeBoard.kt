package studio.otherstuff.ambulando.app

import androidx.compose.foundation.*
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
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
    val ready = doc.goal.status == GoalStatus.ACTIVE && graph.ready(doc.id)
    Text(if (ready) "◆ Ready" else node.phase.label, color = Color.Black, fontSize = 12.sp,
        modifier = Modifier.background(node.phase.fill(), RoundedCornerShape(6.dp))
            .border(1.dp, if (ready) Color(0xff087f80) else Color.LightGray, RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp, vertical = 2.dp))
}

internal fun graphOf(docs: List<GoalDocument>) = GoalGraph(docs.mapNotNull { doc ->
    doc.goal.tree?.let { doc.id to it }
}.toMap())

private fun linkAnchor(parent: Boolean) = if (parent) cardCenter + Offset(16f, 16f) else cardCenter

internal fun lineDistance(point: Offset, start: Offset, end: Offset): Float {
    val v = end - start
    val d = point - start
    val t = ((d.x * v.x + d.y * v.y) / v.getDistanceSquared().coerceAtLeast(.001f)).coerceIn(0f, 1f)
    return (d - v * t).getDistance()
}

private val cameraSaver = listSaver<MutableState<BoardCamera?>, Float>(
    save = { state -> state.value?.let { listOf(it.zoom, it.pan.x, it.pan.y) }.orEmpty() },
    restore = { mutableStateOf(if (it.isEmpty()) null else BoardCamera(it[0], Offset(it[1], it[2]))) }
)

private data class Move(val id: String, val from: GoalTree, val to: GoalTree)

@Composable
internal fun GoalBoard(all: List<GoalDocument>, matches: List<GoalDocument>, graph: GoalGraph, filter: PlanFilter, goals: GoalsController?, writable: String?,
                       open: (String) -> Unit, modifier: Modifier, hideCompleted: Boolean = false) {
    val docs = if (filter == PlanFilter.READY) all.filterNot { hideCompleted && it.finished() } else matches
    var compact by rememberSaveable(goals) { mutableStateOf(true) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current.density
    val undo = remember(goals) { mutableStateListOf<Move>() }
    val redo = remember(goals) { mutableStateListOf<Move>() }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var drag by remember { mutableStateOf<Pair<String, Offset>?>(null) }
    val levels = remember(graph) { runCatching { graph.levels() }.getOrNull() }
    var collapsed by rememberSaveable(goals, filter) { mutableStateOf(false) }
    var focus by rememberSaveable(goals) { mutableStateOf<String?>(null) }
    val selected = docs.find { it.id == focus }
    val visible = docs.filter { !collapsed || it.id == selected?.id || graph.nodes[it.id]?.parents.isNullOrEmpty() }
    val original = remember(all, levels, viewport) {
        boardLayout(all.map { it.id }, graph.nodes, levels.orEmpty(), viewport.width.toFloat() / viewport.height.coerceAtLeast(1))
    }
    val spacing = remember(original, compact) { if (compact) compactScale(original.values) else 1f }
    val fullLayout = remember(original, spacing) { original.mapValues { it.value * spacing } }
    val layout = remember(visible, fullLayout) { visible.associate { it.id to fullLayout.getValue(it.id) } }
    val fitted = remember(layout, viewport, density) { fitBoard(layout.values, viewport, density) }
    val cameraState = rememberSaveable(goals, fullLayout.keys, compact, saver = cameraSaver) { mutableStateOf<BoardCamera?>(null) }
    var camera by cameraState
    // Ready changes emphasis only. Fit a narrower subset, then keep the current
    // selection and camera when clearing it back to the full plan.
    var lastFilter by rememberSaveable { mutableStateOf(filter) }
    LaunchedEffect(filter) {
        if (lastFilter == filter) return@LaunchedEffect
        lastFilter = filter
        if (filter != PlanFilter.ALL && filter != PlanFilter.READY) camera = null
    }
    val (zoom, pan) = camera ?: fitted
    val center = Offset(viewport.width / 2f, viewport.height / 2f)
    fun select(id: String) {
        focus = id
        collapsed = false
        camera = BoardCamera(1f, center - (fullLayout.getValue(id) + cardCenter) * density)
    }
    fun magnify(factor: Float) {
        camera = (camera ?: fitted).transform(center, Offset.Zero, factor, fitted.zoom)
    }
    fun move(m: Move, history: Int) {
        val doc = all.find { it.id == m.id } ?: return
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
            selected?.let { TextButton({ open(it.id) }) { Text("Edit & links") } }
            FilterChip(compact, { compact = !compact }, { Text("Compact") })
            Box {
                TextButton({ choosing = true }) { Text("Choose goal") }
                if (choosing) GoalSearch(docs, { choosing = false }) { select(it.id); choosing = false }
            }
            if (filter != PlanFilter.READY && graph.nodes.values.any { it.parents.isNotEmpty() }) {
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
        if (docs.isEmpty()) Text("No matching goals")
        val editable = remember(docs, writable, saving, graph) {
            docs.filter { doc ->
                doc.id in graph.nodes && doc.file.raw.string("goals_authority") == "relational" &&
                    writable == doc.file.channelId && !saving && doc.goal.status != GoalStatus.ARCHIVED
            }.mapTo(hashSetOf()) { it.id }
        }
        val commit by rememberUpdatedState<(String, Offset) -> Unit> { id, position ->
            val node = graph.nodes.getValue(id)
            val saved = savedPosition(node, original.getValue(id), position, spacing)
            camera = camera ?: fitted
            move(Move(id, node, node.copy(x = saved.x, y = saved.y)), 0)
        }
        val readyIds = remember(filter, matches) {
            if (filter == PlanFilter.READY) matches.mapTo(hashSetOf()) { it.id }
            else emptySet()
        }
        fun faded(id: String) = filter == PlanFilter.READY && id !in readyIds
        var hits by remember(goals) { mutableStateOf(emptyList<GoalRelation>()) }
        if (hits.isNotEmpty()) RelationEditor(hits, all, goals, writable) { hits = emptyList() }
        val tap by rememberUpdatedState<(Offset, Float) -> Unit> { p, z ->
            val byId = visible.associateBy { it.id }
            hits = buildList {
                for (target in visible) {
                    val node = graph.nodes[target.id] ?: continue
                    for (parent in listOf(true, false)) {
                        val anchor = linkAnchor(parent)
                        for (id in if (parent) node.parents else node.before) {
                            val source = byId[id] ?: continue
                            val distance = lineDistance(p, layout.getValue(id) + anchor, layout.getValue(target.id) + anchor)
                            if (distance * z <= maxOf(12f, 6f * z)) add(GoalRelation(source, target, parent))
                        }
                    }
                }
            }
        }
        Box(Modifier.fillMaxSize().testTag("goal.board").onSizeChanged { viewport = it }.clipToBounds().background(Color(0xffeef2f8))
            .boardGestures(cameraState, layout, editable, density, fitted, { camera ?: fitted }, { camera = it },
                { drag = it }, { id, pos -> commit(id, pos) }, { p, z -> tap(p, z) })) {
            Canvas(Modifier.matchParentSize()) {
                for ((id, node) in graph.nodes) {
                    if (id !in layout) continue
                    for (parent in node.parents) {
                        if (parent !in layout) continue
                        val anchor = linkAnchor(true) * scale
                        drawLine(if (faded(id)) Color.LightGray else Color(0xff5268ab), point(parent) + anchor, point(id) + anchor,
                            2 * scale, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f * scale, 4f * scale)))
                    }
                    for (source in node.before) {
                        if (source !in layout) continue
                        val start = point(source) + linkAnchor(false) * scale
                        val end = point(id) + linkAnchor(false) * scale
                        val incident = selected?.id == id || selected?.id == source
                        val color = when {
                            incident -> Color(0xff087f80)
                            faded(id) -> Color(0xffadb5be)
                            else -> Color(0xff236758)
                        }
                        val stroke = (if (incident) 4 else 2) * scale
                        drawLine(color, start, end, stroke)
                        val delta = end - start
                        if (delta.getDistance() < 1f) continue
                        val unit = delta / delta.getDistance()
                        val middle = start + delta / 2f
                        for (sign in listOf(-1f, 1f)) drawLine(color, middle,
                            middle - unit * (9 * scale) + Offset(-unit.y, unit.x) * (sign * 6 * scale), stroke)
                    }
                }
            }
            for (doc in visible) key(doc.id) {
                val node = graph.nodes[doc.id] ?: GoalTree()
                val pos = point(doc.id)
                val shape = RoundedCornerShape(10.dp)
                val muted = faded(doc.id)
                val outline = when {
                    doc.id == selected?.id -> Color(0xff087f80)
                    muted -> Color.LightGray
                    node.deliverable -> Color(0xff205fce)
                    else -> Color(0xff8995a4)
                }
                Column(Modifier.offset { IntOffset(pos.x.roundToInt(), pos.y.roundToInt()) }
                    .size((cardWidth * zoom).dp, (cardHeight * zoom).dp)
                    .wrapContentSize(androidx.compose.ui.Alignment.TopStart, unbounded = true)
                    .requiredSize(cardWidth.dp, cardHeight.dp)
                    .graphicsLayer { scaleX = zoom; scaleY = zoom; transformOrigin = TransformOrigin(0f, 0f) }
                    .background(if (muted) Color(0xffe3e6ea) else node.phase.fill(), shape)
                    .border(if (doc.id == selected?.id) 4.dp else 2.dp, outline, shape)
                    .clickable(onClickLabel = "Open goal") { focus = doc.id; open(doc.id) }.padding(9.dp)) {
                    Row {
                        Text(doc.goal.name, Modifier.weight(1f), color = if (muted) Color.DarkGray else Color.Black, fontSize = 14.sp, lineHeight = 17.sp,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (goals != null) GoalActions(doc, goals, writable == doc.file.channelId)
                    }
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
