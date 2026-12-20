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

internal fun GoalDocument.canAddStep() = file.raw.string("goals_authority") == "relational" &&
    goal.status == GoalStatus.ACTIVE && goal.tree != null && !finished()

@Composable
internal fun StepDialog(doc: GoalDocument, goals: GoalsController, dismiss: () -> Unit) {
    GoalEditorDialog(null, dismiss, prerequisiteFor = doc.goal.name) { name, description, start, target, _ ->
        goals.changeTree(doc, requireNotNull(doc.goal.tree), GoalTree().write(plannedGoal(name, description, start, target)), predecessor = true)
        dismiss()
    }
}

private data class Step(val key: String, val doc: GoalDocument, val depth: Int, val children: Boolean, val grouped: Boolean, val summary: String)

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
        // A shared prerequisite belongs under every expanded path, even when it is also a grouped sibling.
        val pending = ArrayDeque(children(root).map { it to listOf(root) })
        while (pending.isNotEmpty()) {
            val (doc, ancestors) = pending.removeFirst()
            if (doc.id in ancestors) continue
            val path = ancestors + doc.id
            val key = path.joinToString("/")
            val next = children(doc.id).filterNot { it.id in path }
            val depth = ancestors.size - 1
            add(Step(key, doc, depth, next.isNotEmpty(), doc.id !in graph.predecessors(ancestors.last()),
                if (depth == 0) summary(doc.id) else ""))
            if (key in expanded) next.asReversed().forEach { pending.addFirst(it to path) }
        }
    }
}

@Composable
internal fun OutcomeView(outputs: List<GoalDocument>, all: List<GoalDocument>, hide: Boolean, focusKey: String?,
                         writable: String?, addStep: (GoalDocument) -> Unit, open: (String) -> Unit) {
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
                    if (writable == root.file.channelId && root.canAddStep()) Button({ addStep(root) }) { Text("Add step") }
                }
            }
            items(steps, key = { it.key }) { step ->
                val doc = step.doc
                OutlinedCard(Modifier.padding(start = (step.depth.coerceAtMost(5) * 12).dp).fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth().clickable { open(doc.id) }.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (step.grouped) Text("Grouped step", style = MaterialTheme.typography.labelSmall)
                        Text(doc.goal.name, style = MaterialTheme.typography.titleMedium)
                        Text(stepStatus(doc, plan.graph, plan.rows))
                        if (step.summary.isNotEmpty()) Text(step.summary, style = MaterialTheme.typography.bodyMedium)
                    }
                    if (step.children) TextButton({
                        expanded = if (step.key in expanded) expanded - step.key else expanded + step.key
                    }) { Text(if (step.key in expanded) "Collapse branch" else "Expand branch") }
                }
            }
        }
    }
}
