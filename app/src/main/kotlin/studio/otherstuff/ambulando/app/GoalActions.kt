package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.core.goals.*
import studio.otherstuff.ambulando.core.transport.string

internal fun goalMatches(docs: List<GoalDocument>, hints: Map<String, String>, query: String): List<GoalDocument> {
    val q = query.trim()
    if (q.isEmpty()) return docs
    return docs.filter { it.goal.name.contains(q, true) || hints[it.id]?.contains(q, true) == true }
        .sortedBy { !it.goal.name.startsWith(q, true) }
}

@Composable
internal fun GoalSearch(docs: List<GoalDocument>, dismiss: () -> Unit, create: (() -> Unit)? = null,
                        choose: (GoalDocument) -> Unit) {
    var query by remember { mutableStateOf("") }
    val hints = remember(docs) { duplicateGoalHints(docs, graphOf(docs)) }
    val results = remember(docs, query) { goalMatches(docs, hints, query) }
    AlertDialog(onDismissRequest = dismiss, confirmButton = { TextButton(dismiss) { Text("Cancel") } },
        text = {
            Column {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().testTag("goal.search"),
                    label = { Text("Find a goal") }, singleLine = true)
                if (create != null) TextButton(create) { Text("Create new goal") }
                if (results.isEmpty()) Text("No matching goals")
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(results, key = { it.id }) { item ->
                        DropdownMenuItem(text = {
                            Column {
                                Text(item.goal.name)
                                hints[item.id]?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                            }
                        }, onClick = { choose(item) })
                    }
                }
            }
        })
}

@Composable
internal fun GoalActions(doc: GoalDocument, goals: GoalsController, enabled: Boolean, showEdit: Boolean = false, deleted: () -> Unit = {}) {
    var menu by remember(doc.id) { mutableStateOf(false) }
    var editing by remember(doc.id) { mutableStateOf<GoalDocument?>(null) }
    var deleting by remember(doc.id) { mutableStateOf<GoalDocument?>(null) }
    val editable = enabled && doc.goal.status != GoalStatus.ARCHIVED
    if (showEdit) TextButton({ editing = doc }, enabled = editable, modifier = Modifier.testTag("goal.edit.details")) { Text("Edit") }
    Box {
        IconButton({ menu = true }, modifier = Modifier.testTag("goal.edit"), enabled = editable) {
            Icon(Icons.Outlined.MoreVert, "Goal options for ${doc.goal.name}")
        }
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem({ Text("Edit goal") }, { menu = false; editing = doc })
            DropdownMenuItem({ Text("Delete goal") }, { menu = false; deleting = doc },
                enabled = doc.file.raw.string("goals_authority") == "relational")
        }
    }
    if (editable) editing?.let { base ->
        GoalEditorDialog(base.goal, { editing = null }) { name, description, start, target, status ->
            goals.saveDetails(base, GoalEdit.Details(base.goal, name, description, start, target), status)
            editing = null
        }
    }
    deleting?.let { base ->
        val goal = base.goal
        PlanDialog("Delete “${goal.name}”?", { deleting = null }, goals, { deleting = null; deleted() }) { busy, submit ->
            Text("This removes the goal and its ${goal.checkpoints.size} checkpoints from Goals. History, ${goal.links.size + goal.pinnedRefs.size} explicit links and pins, and all automatically associated work stay intact. You cannot undo this here.")
            Text("Remove plan links first. Goals connected to promoted checkpoints cannot be deleted.")
            Button({ submit { goals.delete(base) } }, enabled = !busy) { Text("Delete goal") }
        }
    }
}

@Composable
private fun PlanDialog(title: String, dismiss: () -> Unit, goals: GoalsController, saved: () -> Unit = dismiss,
                       content: @Composable (Boolean, (suspend () -> Unit) -> Unit) -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = { if (!busy) dismiss() }, title = { Text(title) },
        confirmButton = { TextButton(dismiss, enabled = !busy) { Text("Cancel") } }, text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                content(busy) { action ->
                    if (!busy) {
                        busy = true
                        scope.launch {
                            try { action(); saved() }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) {
                                error = if (e is GoalError) e.message else "Could not confirm this change. Check the refreshed plan."
                                goals.refresh()
                            } finally { busy = false }
                        }
                    }
                }
            }
        })
}

@Composable
internal fun RelationEditor(links: List<GoalRelation>, docs: List<GoalDocument>, goals: GoalsController?,
                            writable: String?, dismiss: () -> Unit) {
    var link by remember(links) { mutableStateOf(links.singleOrNull()) }
    fun label(doc: GoalDocument) = "${doc.goal.name} · #${doc.id.take(6)}"
    val original = link
    if (original == null) {
        AlertDialog(onDismissRequest = dismiss, title = { Text("Choose a link") },
            text = { LazyColumn { items(links) { item ->
                TextButton({ link = item }) {
                    Text((if (item.parent) "Parent" else "Dependency") + " · " + label(item.source) + " → " + label(item.target))
                }
            } } }, confirmButton = { TextButton(dismiss) { Text("Cancel") } })
        return
    }
    var draft by remember(original) { mutableStateOf(original) }
    var source by remember { mutableStateOf<Boolean?>(null) }
    val eligible = remember(docs, writable) {
        docs.filter { it.file.channelId == writable && it.goal.status != GoalStatus.ARCHIVED &&
            it.goal.tree != null && it.file.raw.string("goals_authority") == "relational" }
    }
    if (goals == null || listOf(original.source, original.target).any { endpoint -> eligible.none { it.id == endpoint.id } }) {
        AlertDialog(onDismissRequest = dismiss, text = { Text("This link requires two editable goals in your native Goals channel.") },
            confirmButton = { TextButton(dismiss) { Text("Close") } })
        return
    }
    PlanDialog(if (original.parent) "Edit parent link" else "Edit dependency", dismiss, goals) { busy, submit ->
        Text(if (original.parent) "Parent" else "Predecessor")
        TextButton({ source = true }, enabled = !busy) { Text(label(draft.source)) }
        Text(if (original.parent) "Child" else "Dependent goal")
        TextButton({ source = false }, enabled = !busy) { Text(label(draft.target)) }
        Button({ submit { goals.replaceRelation(original, draft) } }, enabled = !busy && draft != original) { Text("Save link") }
        TextButton({ submit { goals.replaceRelation(original, null) } }, enabled = !busy && draft == original) { Text("Remove link") }
    }
    source?.let { first ->
        fun replace(item: GoalDocument) = if (first) draft.copy(source = item) else draft.copy(target = item)
        val options = remember(docs, draft, first, writable) {
            val graph = graphOf(docs.filter { it.file.channelId == writable })
            val fixed = if (first) draft.target.id else draft.source.id
            val allowed = graph.eligibleEndpoints(fixed, original.parent, first, original)
            eligible.filter { it.id in allowed }
        }
        GoalSearch(options, { source = null }) { draft = replace(it); source = null }
    }
}
