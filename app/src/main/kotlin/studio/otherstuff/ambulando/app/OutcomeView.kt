package studio.otherstuff.ambulando.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.core.goals.*
import studio.otherstuff.ambulando.core.transport.string

internal fun GoalDocument.finished() = goal.status == GoalStatus.COMPLETED || goal.tree?.phase == GoalPhase.DONE

internal fun rankedOutputs(all: List<GoalDocument>, graph: GoalGraph): List<GoalDocument> {
    val inferred = PlanFilter.OUTPUT.applyTo(all, graph).mapTo(hashSetOf()) { it.id }
    return all.filter { doc ->
        doc.goal.status != GoalStatus.ARCHIVED && (graph.nodes[doc.id]?.deliverable == true ||
            (doc.id in inferred && graph.predecessors(doc.id).isNotEmpty()))
    }
        .sortedWith(compareBy<GoalDocument> { it.finished() }
            .thenByDescending { graph.nodes[it.id]?.deliverable }
            .thenByDescending { graph.predecessors(it.id).size }
            .thenBy { it.id })
}

internal fun initialOutcome(outputs: List<GoalDocument>, graph: GoalGraph): GoalDocument? {
    val marked = outputs.filter { it.goal.status == GoalStatus.ACTIVE && graph.nodes[it.id]?.deliverable == true }
    val best = marked.maxOfOrNull { graph.predecessors(it.id).size } ?: return null
    return marked.singleOrNull { graph.predecessors(it.id).size == best }
}

private fun GoalDocument.actionable(graph: GoalGraph) = goal.status == GoalStatus.ACTIVE &&
    graph.nodes[id]?.phase in listOf(GoalPhase.WAIT, GoalPhase.WORK) && graph.canStart(id)

internal fun stepStatus(doc: GoalDocument, graph: GoalGraph, rows: Map<String, GoalDocument>): String {
    val node = graph.nodes.getValue(doc.id)
    val waiting = node.before.filterNot { graph.nodes[it]?.phase == GoalPhase.DONE && graph.canStart(it) }
    return buildList {
        if (doc.goal.status == GoalStatus.ARCHIVED) add("Archived")
        if (doc.finished()) add("Done")
        if (node.phase == GoalPhase.BLOCK) add("Blocked · " + node.blocker.ifBlank { "No reason given" })
        if (waiting.isNotEmpty()) add("Waiting for " + waiting.joinToString { rows[it]?.goal?.name ?: "unavailable goal" })
        if (doc.actionable(graph)) add(if (node.phase == GoalPhase.WORK) "Ready · Underway" else "Ready")
    }.joinToString("\n")
}

@Composable
internal fun AddStep(doc: GoalDocument, goals: GoalsController) {
    val node = doc.goal.tree ?: return
    if (doc.file.raw.string("goals_authority") != "relational" || doc.goal.status != GoalStatus.ACTIVE || doc.finished()) return
    var adding by remember(doc.id) { mutableStateOf(false) }
    Button({ adding = true }) { Text("Add step") }
    if (adding) GoalEditorDialog(null, { adding = false }, prerequisiteFor = doc.goal.name) { name, description, start, target ->
        goals.changeTree(doc, node, GoalTree().write(plannedGoal(name, description, start, target)), predecessor = true)
        adding = false
    }
}

private data class Step(val doc: GoalDocument, val depth: Int, val children: Boolean, val grouped: Boolean, val summary: String)

private class OutcomePlan(docs: List<GoalDocument>, val hide: Boolean) {
    val graph = graphOf(docs)
    val rows = docs.associateBy { it.id }
    private val groups = graph.nodes.flatMap { (id, node) -> node.parents.map { it to id } }
        .groupBy({ it.first }, { it.second })

    private fun children(id: String) = (graph.predecessors(id) + groups[id].orEmpty())
        .mapNotNull(rows::get).filter { it.id in graph.nodes && !(hide && it.finished()) }

    private fun summary(id: String): String {
        val visited = mutableSetOf(id)
        val pending = ArrayDeque(children(id))
        val ready = mutableListOf<String>()
        val blocked = mutableListOf<String>()
        while (pending.isNotEmpty()) {
            val doc = pending.removeFirst()
            if (!visited.add(doc.id)) continue
            if (doc.actionable(graph)) ready.add(doc.goal.name)
            if (graph.nodes[doc.id]?.phase == GoalPhase.BLOCK) blocked.add(doc.goal.name)
            pending.addAll(children(doc.id))
        }
        return buildList {
            if (ready.isNotEmpty()) add("Ready to work on · " + ready.joinToString())
            if (blocked.isNotEmpty()) add("Blocked · " + blocked.joinToString())
        }.joinToString("\n")
    }

    fun steps(root: String, expanded: List<String>) = buildList {
        val seen = mutableSetOf(root)
        val gates = children(root)
        val direct = gates.mapTo(hashSetOf()) { it.id }
        val pending = ArrayDeque(gates.map { Triple(it, 0, root) })
        while (pending.isNotEmpty()) {
            val (doc, depth, parent) = pending.removeFirst()
            if (depth > 0 && doc.id in direct || !seen.add(doc.id)) continue
            val next = children(doc.id)
            add(Step(doc, depth, next.isNotEmpty(), doc.id !in graph.predecessors(parent), if (depth == 0) summary(doc.id) else ""))
            if (doc.id in expanded) next.asReversed().forEach { pending.addFirst(Triple(it, depth + 1, doc.id)) }
        }
    }
}

@Composable
internal fun OutcomeView(outputs: List<GoalDocument>, all: List<GoalDocument>, hide: Boolean, focusKey: String?,
                         controller: GoalsController?, writable: String?, open: (String) -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("goal-focus", 0) }
    var selected by rememberSaveable { mutableStateOf(focusKey?.let { prefs.getString(it, null) }) }
    val root = outputs.firstOrNull { it.id == selected } ?: outputs.first()
    val plan = remember(all, root.file.channelId, hide) { OutcomePlan(all.filter { it.file.channelId == root.file.channelId }, hide) }
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        outputs.forEach { output ->
            FilterChip(root.id == output.id, {
                selected = output.id
                if (focusKey != null) prefs.edit().putString(focusKey, output.id).apply()
            }, { Text(output.goal.name) })
        }
    }
    key(root.id) {
        var expanded by rememberSaveable { mutableStateOf(listOf<String>()) }
        val steps = remember(plan, root.id, expanded) { plan.steps(root.id, expanded) }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    TextButton({ open(root.id) }) { Text(root.goal.name, style = MaterialTheme.typography.titleLarge) }
                    Text(stepStatus(root, plan.graph, plan.rows))
                    if (controller != null && writable == root.file.channelId) AddStep(root, controller)
                }
            }
            items(steps, key = { it.doc.id }) { step ->
                val doc = step.doc
                OutlinedCard(Modifier.padding(start = (step.depth.coerceAtMost(5) * 12).dp).fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth().clickable { open(doc.id) }.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (step.grouped) Text("Grouped step", style = MaterialTheme.typography.labelSmall)
                        Text(doc.goal.name, style = MaterialTheme.typography.titleMedium)
                        Text(stepStatus(doc, plan.graph, plan.rows))
                        if (step.summary.isNotEmpty()) Text(step.summary, style = MaterialTheme.typography.bodyMedium)
                    }
                    if (step.children) TextButton({
                        expanded = if (doc.id in expanded) expanded - doc.id else expanded + doc.id
                    }) { Text(if (doc.id in expanded) "Collapse branch" else "Expand branch") }
                }
            }
        }
    }
}
