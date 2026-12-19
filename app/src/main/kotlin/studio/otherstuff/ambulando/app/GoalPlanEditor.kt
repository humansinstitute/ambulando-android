package studio.otherstuff.ambulando.app

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.core.goals.*
import studio.otherstuff.ambulando.core.transport.string

private enum class Relation(val label: String) {
    CHILD("Child"), PARENT("Parent"), BEFORE("Predecessor"), AFTER("Dependant")
}

@Composable
internal fun GoalPlanEditor(goals: GoalsController, doc: GoalDocument, state: GoalsController.State, readOnly: Boolean) {
    val node = doc.goal.tree ?: return
    val docs = state.goals.filter { it.file.channelId == doc.file.channelId }
    val graph = remember(docs) { graphOf(docs) }
    var expanded by remember(doc.id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var error by remember(doc.id) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun save(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { action(); error = null }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                error = if (e is GoalError) e.message else "Save unconfirmed. Check access and refresh before retrying."
                goals.refresh()
            } finally { busy = false }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row {
            TextButton({ expanded = !expanded }) { Text(if (expanded) "Collapse plan" else "Edit plan & links") }
            PlanLabel(doc, graph)
        }
        Text(stepStatus(doc, graph, docs.associateBy { it.id }))
        val writable = !readOnly && (state.space as? GoalsSpaceState.Ready)?.channel?.id == doc.file.channelId
        if (writable && doc.finished() && doc.file.raw.string("goals_authority") == "relational")
            Text("Reopen this goal before adding a step.")
        if (writable && doc.canAddStep()) {
            var adding by remember(doc.id) { mutableStateOf<GoalDocument?>(null) }
            Button({ adding = doc }) { Text("Add step") }
            adding?.let { StepDialog(it, goals) { adding = null } }
        }
        if (!expanded) return@Column
        if (readOnly || (state.space as? GoalsSpaceState.Ready)?.channel?.id != doc.file.channelId ||
            doc.file.raw.string("goals_authority") != "relational") {
            Text("Tree editing is available in your writable native Goals channel.")
            return@Column
        }
        if (busy) LinearProgressIndicator()
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if ((node.parents + node.before).any { it !in graph.nodes }) {
            Text("Some linked goals are outside this channel or unavailable.")
        }
        InlineGoal(doc, goals, graph.canStart(doc.id), ::save)
        var title by remember(doc.id) { mutableStateOf("") }
        OutlinedTextField(title, { title = it }, Modifier.fillMaxWidth(), label = { Text("New goal name") }, singleLine = true)
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            for (relation in listOf(Relation.AFTER, Relation.CHILD)) {
                TextButton({
                    val name = title
                    save {
                        val tree = when (relation) {
                            Relation.CHILD -> GoalTree(parents = setOf(doc.id))
                            Relation.AFTER -> GoalTree(before = setOf(doc.id))
                            else -> GoalTree()
                        }
                        goals.changeTree(doc, node, tree.write(plannedGoal(name)), relation == Relation.BEFORE)
                        if (title == name) title = ""
                    }
                }, enabled = title.isNotBlank() && !busy) { Text("Add " + relation.label.lowercase()) }
            }
        }
        var linking by remember { mutableStateOf(false) }
        TextButton({ linking = !linking }) { Text(if (linking) "Hide choices" else "Link existing") }
        var query by remember(doc.id) { mutableStateOf("") }
        if (linking) OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(),
            label = { Text("Find a goal to link") }, singleLine = true)
        if (linking) Text("Reuse a goal in several plans. Child groups it here. Predecessor makes completion required.")
        val hints = remember(docs, graph) { duplicateGoalHints(docs, graph) }
        val allowed = remember(graph, doc.id, linking) {
            if (!linking) emptyMap() else Relation.entries.associateWith { relation ->
                graph.eligibleEndpoints(doc.id, relation == Relation.CHILD || relation == Relation.PARENT,
                    relation == Relation.PARENT || relation == Relation.BEFORE)
            }
        }
        val candidates = docs.filter { it.id != doc.id && it.id in graph.nodes && it.goal.status != GoalStatus.ARCHIVED }
        val options = if (linking) goalMatches(candidates, hints, query) else candidates
        if (linking && options.isEmpty()) Text("No matching goals")
        for (other in options) key(other.id) {
            val target = graph.nodes.getValue(other.id)
            val linked = mapOf(Relation.PARENT to (other.id in node.parents), Relation.CHILD to (doc.id in target.parents),
                Relation.BEFORE to (other.id in node.before), Relation.AFTER to (doc.id in target.before))
            val hint = hints[other.id]
            if (linking || true in linked.values) {
                Text(other.goal.name, style = MaterialTheme.typography.titleSmall)
                if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall)
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    for ((relation, active) in linked) {
                        if (!active && other.id !in allowed[relation].orEmpty()) continue
                        FilterChip(active, {
                            val reverse = relation == Relation.CHILD || relation == Relation.AFTER
                            val edge = GoalRelation(if (reverse) doc else other, if (reverse) other else doc,
                                relation == Relation.CHILD || relation == Relation.PARENT)
                            save {
                                if (active) goals.replaceRelation(edge, null) else goals.addRelation(edge)
                            }
                        }, { Text(if (active) "Remove " + relation.label.lowercase() else relation.label) }, enabled = !busy)
                        Spacer(Modifier.width(6.dp))
                    }
                }
                if (linked[Relation.CHILD] == true || linked[Relation.BEFORE] == true) InlineGoal(other, goals, graph.canStart(other.id), ::save)
            }
        }
    }
}

@Composable
private fun InlineGoal(doc: GoalDocument, goals: GoalsController, canStart: Boolean, save: (suspend () -> Unit) -> Unit) {
    InlineGoalFields(doc, canStart, save, { goals.edit(doc.id, it).goal }, { goals.changeTree(doc, it) })
}

@Composable
internal fun InlineGoalFields(doc: GoalDocument, canStart: Boolean, save: (suspend () -> Unit) -> Unit,
                              details: suspend (GoalEdit.Details) -> Goal, plan: suspend (GoalTree) -> Unit) {
    val node = doc.goal.tree ?: return
    var base by remember(doc.id) { mutableStateOf(doc.goal) }
    var name by remember(doc.id) { mutableStateOf(base.name) }
    var description by remember(doc.id) { mutableStateOf(base.displayDescription) }
    var start by remember(doc.id) { mutableStateOf(base.startDate.orEmpty()) }
    var deadline by remember(doc.id) { mutableStateOf(base.targetDate.orEmpty()) }
    var blockerBase by remember(doc.id) { mutableStateOf(node.blocker) }
    var reason by remember(doc.id) { mutableStateOf(node.blocker) }
    LaunchedEffect(node.blocker) {
        if (reason == blockerBase) {
            reason = node.blocker
            blockerBase = node.blocker
        }
    }
    LaunchedEffect(doc.versionId) {
        if (name == base.name && description == base.displayDescription &&
            start == base.startDate.orEmpty() && deadline == base.targetDate.orEmpty()) {
            base = doc.goal
            name = base.name
            description = base.displayDescription
            start = base.startDate.orEmpty()
            deadline = base.targetDate.orEmpty()
        }
    }
    OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true)
    OutlinedTextField(description, { description = it }, Modifier.fillMaxWidth(), label = { Text("Description · optional") })
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(start, { start = it }, Modifier.weight(1f), label = { Text("Start") }, placeholder = { Text("YYYY-MM-DD") })
        OutlinedTextField(deadline, { deadline = it }, Modifier.weight(1f), label = { Text("Hard deadline") }, placeholder = { Text("YYYY-MM-DD") })
    }
    TextButton({
        val edit = GoalEdit.Details(base, name, description, start.ifBlank { null }, deadline.ifBlank { null })
        save {
            val result = details(edit)
            base = result
            if (name == edit.name) name = result.name
            if (description == edit.description) description = result.displayDescription
            if (start == edit.start.orEmpty()) start = result.startDate.orEmpty()
            if (deadline == edit.target.orEmpty()) deadline = result.targetDate.orEmpty()
        }
    }, enabled = name.isNotBlank()) { Text("Save details") }
    BlockerEditor(reason, blockerBase, node.blocker, { reason = it }, {
        blockerBase = node.blocker
        reason = node.blocker
    }) {
        val draft = reason
        save {
            plan(node.copy(phase = GoalPhase.BLOCK, blocker = draft))
            blockerBase = draft
        }
    }
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        for (phase in GoalPhase.entries) {
            FilterChip(node.phase == phase, {
                val draft = if (phase == GoalPhase.BLOCK) reason else ""
                save {
                    plan(node.copy(phase = phase, blocker = draft))
                    blockerBase = draft
                    reason = draft
                }
            }, { Text(if (phase == GoalPhase.WAIT) "Not started" else phase.label) }, enabled = blockerBase == node.blocker && (canStart || phase != GoalPhase.DONE))
            Spacer(Modifier.width(6.dp))
        }
        FilterChip(node.deliverable, { save { plan(node.copy(deliverable = !node.deliverable)) } },
            { Text("Deliverable") })
    }
}

@Composable
internal fun BlockerEditor(reason: String, base: String, current: String, input: (String) -> Unit,
                           reload: () -> Unit, submit: () -> Unit) {
    OutlinedTextField(reason, input, Modifier.fillMaxWidth(), label = { Text("Blocker · optional") })
    if (base != current) {
        Text("Blocker changed elsewhere. Your draft is retained.")
        TextButton(reload) { Text("Use latest blocker") }
    }
    TextButton(submit, enabled = base == current) { Text("Save blocker") }
}

internal fun duplicateGoalHints(docs: List<GoalDocument>, graph: GoalGraph): Map<String, String> {
    val names = docs.associate { it.id to it.goal.name }
    val repeated = docs.groupBy { it.goal.name.trim().lowercase() }.values.filter { it.size > 1 }.flatten()
    return repeated.associate { doc ->
        val before = graph.predecessors(doc.id).mapNotNull(names::get)
        val after = graph.nodes.filterValues { doc.id in it.before }.keys.mapNotNull(names::get)
        val hint = buildList {
            if (before.isNotEmpty()) add("After " + before.joinToString())
            if (after.isNotEmpty()) add("Before " + after.joinToString())
            add("#" + doc.id.take(6))
        }
        doc.id to hint.joinToString(" · ")
    }
}
