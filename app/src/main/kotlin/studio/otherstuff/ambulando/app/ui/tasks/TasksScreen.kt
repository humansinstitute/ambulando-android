package studio.otherstuff.ambulando.app.ui.tasks

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.outlined.ArrowCircleUp
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.ViewColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.OutlinedTextField
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import studio.otherstuff.ambulando.app.ui.work.FilterField
import studio.otherstuff.ambulando.app.ui.work.ListMenuButton
import studio.otherstuff.ambulando.app.ui.work.ListPrefs
import studio.otherstuff.ambulando.app.ui.work.rememberListPref
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import studio.otherstuff.ambulando.app.ui.theme.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.ui.nav.LocalAppServices
import studio.otherstuff.ambulando.app.ui.nav.ScreenScope
import studio.otherstuff.ambulando.app.ui.nav.WorkRoute
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.work.AccessRemovedNote
import studio.otherstuff.ambulando.app.ui.work.EmptyNote
import studio.otherstuff.ambulando.app.ui.work.ListHeaderBar
import studio.otherstuff.ambulando.app.ui.work.WriteStatusLine
import studio.otherstuff.ambulando.app.ui.work.displayName
import studio.otherstuff.ambulando.core.context.WorkContext
import studio.otherstuff.ambulando.core.store.LiveQueryState
import studio.otherstuff.ambulando.core.transport.TaskPriority
import studio.otherstuff.ambulando.core.transport.TaskState

/** The Tasks section: tasks of the shared context as a list grouped by state, or as board columns. */
@Composable
fun TasksScreen(state: TasksScreenState, scope: ScreenScope, intents: TasksIntents, boardRequest: Int = 0) {
    val snapshot by state.snapshot.collectAsState()
    val unlocked = LocalAppServices.current.unlocked
    LaunchedEffect(state.context) { intents.refresh(force = false) }
    LaunchedEffect(unlocked) { if (unlocked) intents.refresh(force = false) }
    TasksContent(snapshot, state.context, scope, intents, boardRequest = boardRequest)
}

class TaskTextActions(val create: () -> Unit, val open: (TaskRow) -> Unit, val refresh: () -> Unit)

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun TasksContent(snapshot: LiveQueryState<TasksSnapshot>, context: WorkContext, scope: ScreenScope, intents: TasksIntents?, textActions: TaskTextActions? = null, boardRequest: Int = 0) {
    require(intents != null || textActions != null)
    var board by rememberSaveable { mutableStateOf(boardRequest > 0) }
    LaunchedEffect(boardRequest) { if (boardRequest > 0) board = true }
    var creating by remember { mutableStateOf(false) }
    var createIn by remember { mutableStateOf<TaskState?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var sortWire by rememberListPref(ListPrefs.key(scope.workspaceId, "tasks", "sort"), TaskSort.UPDATED.wire)
    var groupWire by rememberListPref(ListPrefs.key(scope.workspaceId, "tasks", "group"), TaskGroup.STATUS.wire)
    var foldedKeys by rememberListPref(ListPrefs.key(scope.workspaceId, "tasks", "folded"), "")
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var selecting by remember { mutableStateOf(false) }
    var action by remember { mutableStateOf<Pair<TaskRow, TaskRowAction>?>(null) }
    var archiveRows by remember { mutableStateOf<List<TaskRow>?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    val amb = Amb.colors
    val value = snapshot.value
    val sort = TaskSort.from(sortWire)
    val group = TaskGroup.from(groupWire)
    val folded = remember(foldedKeys) { foldedKeys.split('\n').filter { it.isNotEmpty() }.toSet() }
    val visible = remember(value.rows, query, value.names, value.choice) {
        TaskListing.listed(value.rows).filter { row ->
            TaskListing.matches(row, query, row.assignee?.let { displayName(it, value.names, scope.signerNpub) }, value.choice.channelName(row.task.channelId))
        }
    }
    val sections = remember(visible, group, sort, value.names, value.choice) {
        TaskListing.sections(visible, group, sort, { displayName(it, value.names, scope.signerNpub) }, { value.choice.channelName(it) ?: "channel" })
    }
    val byId = remember(value.rows) { value.rows.associateBy { it.id } }
    // A task that leaves the list (archived, access removed or deleted) cannot stay ticked.
    val ticked = remember(selected, byId) { selected.filter { it in byId }.toSet() }
    val isSelecting = selecting || ticked.isNotEmpty()
    fun editableTicked() = ticked.mapNotNull { byId[it] }.filter { !it.task.accessRemoved }
    // Each ticked task is its own write with its own version check, so some can fail while others are sent: the failures stay ticked.
    fun bulk(rows: List<TaskRow>, change: (TaskRow) -> Boolean?) {
        val failed = rows.filter { change(it) == false }.map { it.id }.toSet()
        selected = failed; selecting = failed.isNotEmpty()
        val sent = rows.size - failed.size
        notice = if (failed.isEmpty()) "Sent $sent change${if (sent == 1) "" else "s"}, one at a time. A failed change is marked on its task."
        else "$sent sent, ${failed.size} not queued and still selected. Changes are sent one at a time, not all or nothing."
    }
    Column(Modifier.fillMaxSize().background(amb.background)) {
        ListHeaderBar {
            FilterField(query, { query = it }, "Search tasks", Modifier.weight(1f), tag = "tasks.search")
            IconButton(onClick = textActions?.create ?: { createIn = null; creating = true }, modifier = Modifier.testTag("tasks.new").semantics { contentDescription = "New task" }) {
                Icon(Icons.Filled.AddCircle, contentDescription = null, tint = amb.primary, modifier = Modifier.size(30.dp))
            }
        }
        ListHeaderBar {
            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                if (!board) {
                    ListMenuButton("Sort", TaskSort.entries.map { it.wire to it.label }, sort.wire, { sortWire = it }, "tasks.sort")
                    ListMenuButton("Group", TaskGroup.entries.map { it.wire to it.label }, group.wire, { groupWire = it }, "tasks.group")
                }
                Row(Modifier.testTag("tasks.layout").background(amb.muted, RoundedCornerShape(Amb.radiusControl)).padding(2.dp)) {
                    LayoutSegment(Icons.AutoMirrored.Outlined.List, "List", !board, "tasks.layout.list") { board = false }
                    LayoutSegment(Icons.Outlined.ViewColumn, "Board", board, "tasks.layout.board") { board = true }
                }
            }
        }
        notice?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = amb.secondaryForeground,
                modifier = Modifier.fillMaxWidth().background(amb.canvas).clickable { notice = null }.padding(horizontal = 16.dp, vertical = 8.dp).testTag("tasks.notice"))
        }
        var refreshing by remember { mutableStateOf(false) }
        PullToRefreshBox(isRefreshing = refreshing, onRefresh = { if (textActions != null) textActions.refresh() else intents?.refresh(force = true) }, modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (board) TaskBoard(value.copy(rows = visible), scope, intents, textActions?.open)
            else TaskListBody(
                snapshot, sections, group, query, hideChannel = context.channelId != null, scope = scope, intents = intents,
                openTask = textActions?.open, collapsed = folded, onToggleGroup = { key -> foldedKeys = (if (key in folded) folded - key else folded + key).joinToString("\n") },
                onAddIn = { state -> createIn = state; creating = true },
                selected = ticked, selecting = isSelecting,
                onToggleSelect = { id -> selected = if (id in ticked) ticked - id else ticked + id; selecting = true },
                onRowAction = { row, what ->
                    when (what) {
                        TaskRowAction.SELECT -> { selected = ticked + row.id; selecting = true }
                        TaskRowAction.ARCHIVE -> archiveRows = listOf(row)
                        else -> action = row to what
                    }
                },
            )
        }
        if (isSelecting && !board && intents != null) TaskBulkBar(
            count = ticked.size, members = value.members,
            onStatus = { s -> bulk(editableTicked()) { if (it.taskState == s) null else intents.setState(it, s) } },
            onSize = { p -> bulk(editableTicked()) { if (it.priority == p.wire) null else intents.setPriority(it, p) } },
            onAssignee = { npub -> bulk(editableTicked()) { if (it.assignee == npub) null else intents.assign(it, npub) } },
            onArchive = { archiveRows = editableTicked().takeIf { it.isNotEmpty() } },
            onClose = { selected = emptySet(); selecting = false },
        )
    }
    if (intents == null) return
    if (creating) TaskCreateSheet(value.choice, value.members, context, intents, initialState = createIn, onDismiss = { creating = false })
    action?.let { (row, what) ->
        val current = byId[row.id] ?: row
        when (what) {
            TaskRowAction.EDIT -> TaskEditSheet(current, intents, onDismiss = { action = null })
            TaskRowAction.SUBTASK -> AddSubtaskDialog(current, intents, onDismiss = { action = null })
            else -> action = null
        }
    }
    archiveRows?.let { rows ->
        AlertDialog(
            onDismissRequest = { archiveRows = null },
            title = { Text(if (rows.size == 1) "Archive this task?" else "Archive ${rows.size} tasks?") },
            text = { Text("They are marked archived and leave the list and the board.") },
            confirmButton = { TextButton(onClick = {
                val toArchive = rows.filter { !it.task.accessRemoved }
                archiveRows = null
                bulk(toArchive) { intents.setState(it, TaskState.ARCHIVE) }
            }, modifier = Modifier.testTag("tasks.archive.confirm")) { Text("Archive", color = amb.destructive) } },
            dismissButton = { TextButton(onClick = { archiveRows = null }, modifier = Modifier.testTag("tasks.archive.cancel")) { Text("Cancel") } },
        )
    }
}

/** A one-line dialog for a subtask title, queued as an ordinary task create under the parent. */
@Composable
private fun AddSubtaskDialog(parent: TaskRow, intents: TasksIntents, onDismiss: () -> Unit) {
    var title by rememberSaveable(parent.id) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add subtask") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Under “${parent.title}”", style = MaterialTheme.typography.bodySmall, color = Amb.colors.mutedForeground)
                OutlinedTextField(title, { title = it }, label = { Text("Title") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("subtask.title"))
            }
        },
        confirmButton = { TextButton(onClick = { if (intents.addSubtask(parent, title)) onDismiss() }, enabled = title.isNotBlank(), modifier = Modifier.testTag("subtask.add")) { Text("Add") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun LayoutSegment(icon: ImageVector, label: String, active: Boolean, tag: String, onClick: () -> Unit) {
    val amb = Amb.colors
    Box(
        Modifier.width(52.dp).background(if (active) amb.card else amb.muted, RoundedCornerShape(Amb.radiusControl))
            .combinedClickable(onClick = onClick).padding(vertical = 4.dp)
            .semantics { contentDescription = label; selected = active }.testTag(tag),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, contentDescription = null, tint = if (active) amb.primary else amb.mutedForeground, modifier = Modifier.size(18.dp)) }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TaskBoard(snapshot: TasksSnapshot, scope: ScreenScope, intents: TasksIntents?, openTask: ((TaskRow) -> Unit)?) {
    val amb = Amb.colors
    val services = if (openTask == null) LocalAppServices.current else null
    Row(Modifier.fillMaxSize().horizontalScroll(rememberScrollState()).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        snapshot.columns.forEach { (state, rows) ->
            Column(
                Modifier.width(280.dp).fillMaxHeight().background(amb.muted.copy(alpha = 0.6f), RoundedCornerShape(Amb.radiusPanel)).padding(10.dp)
                    .testTag("board.${state.wire}"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("${state.label} · ${rows.size}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = amb.foreground)
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    rows.forEach { row ->
                        var menu by remember(row.id) { mutableStateOf(false) }
                        Box {
                            Box(
                                Modifier.fillMaxWidth().background(amb.card, RoundedCornerShape(Amb.radiusPanel))
                                    .combinedClickable(onClick = { if (openTask == null) services?.open(WorkRoute.Task(scope.workspaceId, row.id)) else openTask(row) }, onLongClick = if (intents == null) null else { { menu = true } })
                                    .padding(10.dp).testTag("task.${row.title}"),
                            ) { TaskRowView(row, snapshot, scope.signerNpub) }
                            if (intents != null) DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                if (!row.task.accessRemoved) TaskState.board.filter { it.wire != row.state }.forEach { target ->
                                    DropdownMenuItem(text = { Text("Move to ${target.label}") }, onClick = { menu = false; intents.setState(row, target) })
                                }
                            }
                        }
                    }
                    if (rows.isEmpty()) Text("Nothing here", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground, modifier = Modifier.padding(vertical = 20.dp))
                }
            }
        }
    }
}

/** Title, priority, channel, assignee and the unsent / not-saved marks. */
@Composable
fun TaskRowView(row: TaskRow, snapshot: TasksSnapshot, me: String?) {
    val amb = Amb.colors
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(row.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
            color = if (row.task.accessRemoved) amb.mutedForeground else amb.foreground, maxLines = 3, overflow = TextOverflow.Ellipsis)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            PriorityBadge(row.priority)
            val caption = MaterialTheme.typography.labelSmall
            snapshot.choice.channelName(row.task.channelId)?.let { Text("#$it", style = caption, color = amb.mutedForeground, maxLines = 1) }
            row.assignee?.let {
                Icon(Icons.Outlined.Person, contentDescription = null, tint = amb.mutedForeground, modifier = Modifier.size(12.dp))
                Text(displayName(it, snapshot.names, me), style = caption, color = amb.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (row.pending.any { it.isPending }) {
                Icon(Icons.Outlined.ArrowCircleUp, contentDescription = "Change not sent yet", tint = amb.mutedForeground, modifier = Modifier.size(14.dp))
            }
            if (row.pending.any { !it.isPending }) {
                Icon(Icons.Outlined.ErrorOutline, contentDescription = "Change not saved", tint = amb.destructive, modifier = Modifier.size(14.dp))
            }
        }
        if (row.task.accessRemoved) AccessRemovedNote()
    }
}

@Composable
fun PriorityBadge(priority: String) {
    val amb = Amb.colors
    val strong = priority == "rock" || priority == "urgent" || priority == "high"
    Text(
        (TaskPriority.from(priority)?.label ?: priority).uppercase(), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold,
        color = if (strong) amb.warning else amb.monogramForeground,
        modifier = Modifier.background(if (strong) amb.warningBackground else amb.monogram, CircleShape).padding(horizontal = 6.dp, vertical = 2.dp),
    )
}
