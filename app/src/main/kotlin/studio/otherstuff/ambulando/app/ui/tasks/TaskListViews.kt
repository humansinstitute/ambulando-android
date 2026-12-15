package studio.otherstuff.ambulando.app.ui.tasks

import studio.otherstuff.ambulando.app.IdentitySearch
import studio.otherstuff.ambulando.app.option

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowCircleUp
import androidx.compose.material.icons.outlined.CheckBoxOutlineBlank
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.ui.chat.ChatTime
import studio.otherstuff.ambulando.app.ui.nav.LocalAppServices
import studio.otherstuff.ambulando.app.ui.nav.ScreenScope
import studio.otherstuff.ambulando.app.ui.nav.WorkRoute
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.app.ui.theme.IconButton
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import studio.otherstuff.ambulando.app.ui.work.AccessRemovedNote
import studio.otherstuff.ambulando.app.ui.work.EmptyNote
import studio.otherstuff.ambulando.app.ui.work.WriteStatusLine
import studio.otherstuff.ambulando.app.ui.work.displayName
import studio.otherstuff.ambulando.core.store.LiveQueryState
import studio.otherstuff.ambulando.core.transport.MemberRecord
import studio.otherstuff.ambulando.core.transport.TaskPriority
import studio.otherstuff.ambulando.core.transport.TaskState

/** What a task's menu can ask the screen to do that needs a sheet or a confirmation. */
internal enum class TaskRowAction { EDIT, SUBTASK, SELECT, ARCHIVE }

/** The status mark: open for not started, half for in progress and review, full for done. Neutral, never the accent. */
@Composable
internal fun TaskStatusRing(state: TaskState?, modifier: Modifier = Modifier, diameter: Dp = 18.dp) {
    val colour = Amb.colors.mutedForeground
    val label = "Status: " + (state?.label ?: "New")
    Canvas(modifier.size(diameter).semantics { contentDescription = label }) {
        val stroke = 1.5.dp.toPx()
        val inner = Size(size.width - 4 * stroke, size.height - 4 * stroke)
        val corner = Offset(2 * stroke, 2 * stroke)
        drawCircle(colour, radius = (size.minDimension - stroke) / 2, style = Stroke(stroke))
        when (state) {
            TaskState.IN_PROGRESS, TaskState.REVIEW -> drawArc(colour, startAngle = 90f, sweepAngle = 180f, useCenter = true, topLeft = corner, size = inner)
            TaskState.DONE, TaskState.ARCHIVE, TaskState.ARCHIVED -> drawArc(colour, startAngle = 0f, sweepAngle = 360f, useCenter = true, topLeft = corner, size = inner)
            else -> Unit
        }
    }
}

/** The list: collapsible groups (a status group can start a new task in that status) of tasks that open on tap. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TaskListBody(
    snapshot: LiveQueryState<TasksSnapshot>, sections: List<TaskSection>, group: TaskGroup, query: String, hideChannel: Boolean,
    scope: ScreenScope, intents: TasksIntents?, collapsed: Set<String>, onToggleGroup: (String) -> Unit, onAddIn: (TaskState) -> Unit,
    selected: Set<String>, selecting: Boolean, onToggleSelect: (String) -> Unit, onRowAction: (TaskRow, TaskRowAction) -> Unit,
    openTask: ((TaskRow) -> Unit)? = null,
) {
    val amb = Amb.colors
    val value = snapshot.value
    val services = if (openTask == null) LocalAppServices.current else null
    if (snapshot.loaded && sections.isEmpty() && value.creating.isEmpty()) {
        if (query.isNotBlank()) EmptyNote("No matches", Icons.Outlined.Checklist, "No task matches “${query.trim()}”.")
        else EmptyNote("No tasks", Icons.Outlined.Checklist, if (services?.unlocked != false) "Tasks in this scope appear here. Tap + to add one." else "Unlock to load tasks.")
        return
    }
    LazyColumn(Modifier.fillMaxSize().background(amb.background).testTag("tasks.list")) {
        if (value.creating.isNotEmpty() && query.isBlank()) {
            item(key = "creating.header") { GroupHeader("Creating", value.creating.size, null, false, null, {}, null) }
            items(value.creating, key = { "creating." + it.id }) { item ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(item.string("title") ?: "Task", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = amb.foreground)
                    if (intents != null) WriteStatusLine(item, "New task", intents)
                }
                HorizontalDivider(Modifier.padding(start = 16.dp), thickness = 0.5.dp, color = amb.border)
            }
        }
        sections.forEach { section ->
            val open = section.key !in collapsed
            item(key = "header." + section.key) {
                GroupHeader(section.label, section.rows.size, if (group == TaskGroup.STATUS) section.state else null, open, section.key, { onToggleGroup(section.key) },
                    section.state?.takeIf { group == TaskGroup.STATUS && intents != null }?.let { s -> { onAddIn(s) } })
            }
            if (open) items(section.rows, key = { it.id }) { row ->
                TaskListRow(row, value, scope, intents, group, hideChannel, row.id in selected, selecting, onToggleSelect, onRowAction, openTask)
                HorizontalDivider(Modifier.padding(start = 16.dp), thickness = 0.5.dp, color = amb.border)
            }
        }
    }
}

@Composable
private fun GroupHeader(
    label: String, count: Int, state: TaskState?, open: Boolean, key: String?, onToggle: () -> Unit, onAdd: (() -> Unit)?,
) {
    val amb = Amb.colors
    Row(
        Modifier.fillMaxWidth().background(amb.canvas).heightIn(min = Amb.touchTarget)
            .then(if (key != null) Modifier.clickable(onClick = onToggle) else Modifier)
            .padding(start = 16.dp, end = if (onAdd != null) 0.dp else 16.dp)
            .semantics { contentDescription = "$label, $count" + if (key != null) (if (open) ", expanded" else ", collapsed") else "" }
            .testTag("tasks.section." + (key ?: "creating")),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (key != null) Icon(if (open) Icons.Outlined.ExpandMore else Icons.Outlined.ChevronRight, null, Modifier.size(18.dp), tint = amb.mutedForeground)
        if (state != null) TaskStatusRing(state)
        Text(label, fontSize = AmbType.subheadline, fontWeight = FontWeight.SemiBold, color = amb.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false))
        Text("$count", fontSize = AmbType.footnote, color = amb.mutedForeground)
        Spacer(Modifier.weight(1f))
        if (onAdd != null) IconButton(onClick = onAdd, modifier = Modifier.testTag("tasks.section.add." + key)) {
            Icon(Icons.Outlined.Add, contentDescription = "New task in $label", Modifier.size(20.dp), tint = amb.secondaryForeground)
        }
    }
}

/** A list row: opens the task; a long press opens everything the task can do. In select mode a tap ticks it. */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun TaskListRow(
    row: TaskRow, snapshot: TasksSnapshot, scope: ScreenScope, intents: TasksIntents?, group: TaskGroup, hideChannel: Boolean,
    ticked: Boolean, selecting: Boolean, onToggleSelect: (String) -> Unit, onRowAction: (TaskRow, TaskRowAction) -> Unit,
    openTask: ((TaskRow) -> Unit)?,
) {
    val amb = Amb.colors
    val services = if (openTask == null) LocalAppServices.current else null
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.fillMaxWidth().background(if (ticked) amb.selectedFill else amb.background)
                .combinedClickable(
                    onClick = { if (selecting) onToggleSelect(row.id) else if (openTask != null) openTask(row) else services?.open(WorkRoute.Task(scope.workspaceId, row.id)) },
                    onLongClick = if (intents == null) null else { { if (selecting) onToggleSelect(row.id) else menu = true } },
                )
                .heightIn(min = Amb.touchTarget).padding(horizontal = 16.dp, vertical = 10.dp)
                .semantics { if (selecting) selected = ticked }.testTag("task.${row.title}"),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top,
        ) {
            if (selecting) Icon(
                if (ticked) Icons.Filled.CheckBox else Icons.Outlined.CheckBoxOutlineBlank,
                contentDescription = if (ticked) "Selected" else "Not selected", Modifier.size(22.dp), tint = if (ticked) amb.primary else amb.mutedForeground,
            )
            TaskStatusRing(row.taskState, Modifier.padding(top = 2.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(row.title, fontSize = AmbType.subheadline, fontWeight = FontWeight.Medium, maxLines = 3, overflow = TextOverflow.Ellipsis,
                    color = if (row.task.accessRemoved || row.taskState == TaskState.DONE) amb.mutedForeground else amb.foreground)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    PriorityBadge(row.priority)
                    if (!hideChannel && group != TaskGroup.CHANNEL) snapshot.choice.channelName(row.task.channelId)?.let {
                        Text("#$it", fontSize = AmbType.caption, color = amb.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (group != TaskGroup.ASSIGNEE) row.assignee?.let {
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.Person, contentDescription = "Assigned to", tint = amb.mutedForeground, modifier = Modifier.size(12.dp))
                            Text(displayName(it, snapshot.names, scope.signerNpub), fontSize = AmbType.caption, color = amb.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    ChatTime.label(row.task.updatedAt).takeIf { it.isNotBlank() }?.let {
                        Text(it, fontSize = AmbType.caption, color = amb.mutedForeground, maxLines = 1, modifier = Modifier.testTag("task.updated"))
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
        if (intents != null) TaskRowMenu(row, snapshot.members, snapshot.names, scope.signerNpub, intents, menu, { menu = false }, { onRowAction(row, it) },
            open = { services?.open(WorkRoute.Task(scope.workspaceId, row.id)) })
    }
}

private enum class MenuPage { ROOT, STATUS, SIZE, ASSIGNEE }

/** Everything a task offers: open, edit, change status, size or assignee, add a subtask, select, archive. A locked task only opens. */
@Composable
internal fun TaskRowMenu(
    row: TaskRow, members: List<MemberRecord>, names: Map<String, String>, me: String?, intents: TasksIntents,
    expanded: Boolean, onDismiss: () -> Unit, onAction: (TaskRowAction) -> Unit, open: () -> Unit,
) {
    var page by remember(expanded) { mutableStateOf(MenuPage.ROOT) }
    val editable = !row.task.accessRemoved
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        when (page) {
            MenuPage.ROOT -> {
                DropdownMenuItem(text = { Text("Open") }, onClick = { onDismiss(); open() }, modifier = Modifier.testTag("task.menu.open"))
                if (editable) {
                    DropdownMenuItem(text = { Text("Edit title and description…") }, onClick = { onDismiss(); onAction(TaskRowAction.EDIT) }, modifier = Modifier.testTag("task.menu.edit"))
                    DropdownMenuItem(text = { Text("Status: " + (row.taskState?.label ?: row.state)) }, onClick = { page = MenuPage.STATUS }, modifier = Modifier.testTag("task.menu.status"))
                    DropdownMenuItem(text = { Text("Size: " + TaskListing.sizeLabel(row.priority)) }, onClick = { page = MenuPage.SIZE }, modifier = Modifier.testTag("task.menu.size"))
                    DropdownMenuItem(text = { Text("Assignee: " + assigneeLabel(row.assignee, names, me)) }, onClick = { page = MenuPage.ASSIGNEE }, modifier = Modifier.testTag("task.menu.assignee"))
                    DropdownMenuItem(text = { Text("Add subtask…") }, onClick = { onDismiss(); onAction(TaskRowAction.SUBTASK) }, modifier = Modifier.testTag("task.menu.subtask"))
                    DropdownMenuItem(text = { Text("Select") }, onClick = { onDismiss(); onAction(TaskRowAction.SELECT) }, modifier = Modifier.testTag("task.menu.select"))
                    DropdownMenuItem(text = { Text("Archive…", color = Amb.colors.destructive) }, onClick = { onDismiss(); onAction(TaskRowAction.ARCHIVE) }, modifier = Modifier.testTag("task.menu.archive"))
                }
            }
            MenuPage.STATUS -> {
                BackItem { page = MenuPage.ROOT }
                (TaskState.board + TaskState.BACKLOG).forEach { s ->
                    DropdownMenuItem(text = { Text(s.label + if (s == row.taskState) "  ✓" else "") }, onClick = { onDismiss(); if (s != row.taskState) intents.setState(row, s) },
                        modifier = Modifier.testTag("task.menu.status.${s.wire}"))
                }
            }
            MenuPage.SIZE -> {
                BackItem { page = MenuPage.ROOT }
                TaskPriority.editable.forEach { p ->
                    DropdownMenuItem(text = { Text(p.label + if (p.wire == row.priority) "  ✓" else "") }, onClick = { onDismiss(); if (p.wire != row.priority) intents.setPriority(row, p) },
                        modifier = Modifier.testTag("task.menu.size.${p.wire}"))
                }
            }
            MenuPage.ASSIGNEE -> {
                BackItem { page = MenuPage.ROOT }
                DropdownMenuItem(text = { Text("Unassigned" + if (row.assignee == null) "  ✓" else "") }, onClick = { onDismiss(); if (row.assignee != null) intents.assign(row, null) })
                IdentitySearch("Assign task", members.map { it.option() } + studio.otherstuff.ambulando.app.PickOption("", "Unassigned"), { page = MenuPage.ROOT }) {
                    onDismiss()
                    if (it != row.assignee) intents.assign(row, it.ifEmpty { null })
                }
            }
        }
    }
}

@Composable
private fun BackItem(onClick: () -> Unit) {
    DropdownMenuItem(text = { Text("‹ Back") }, onClick = onClick, modifier = Modifier.testTag("task.menu.back"))
}

private fun assigneeLabel(npub: String?, names: Map<String, String>, me: String?): String = if (npub == null) "Unassigned" else displayName(npub, names, me)

/** The bar over the list while tasks are ticked: count, then Status, Size, Assignee, Archive and Close. */
@Composable
internal fun TaskBulkBar(
    count: Int, members: List<MemberRecord>, onStatus: (TaskState) -> Unit, onSize: (TaskPriority) -> Unit, onAssignee: (String?) -> Unit,
    onArchive: () -> Unit, onClose: () -> Unit,
) {
    val amb = Amb.colors
    Row(
        Modifier.fillMaxWidth().background(amb.raised).padding(horizontal = 8.dp).testTag("tasks.bulk"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        IconButton(onClick = onClose, modifier = Modifier.testTag("tasks.bulk.close")) { Icon(Icons.Outlined.Close, contentDescription = "Clear selection", tint = amb.secondaryForeground) }
        Text("$count selected", fontSize = AmbType.footnote, fontWeight = FontWeight.SemiBold, color = amb.foreground, modifier = Modifier.padding(end = 8.dp).testTag("tasks.bulk.count"))
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            BulkMenu("Status", "tasks.bulk.status") { done ->
                (TaskState.board + TaskState.BACKLOG).forEach { s -> DropdownMenuItem(text = { Text(s.label) }, onClick = { done(); onStatus(s) }) }
            }
            BulkMenu("Size", "tasks.bulk.size") { done ->
                TaskPriority.editable.forEach { p -> DropdownMenuItem(text = { Text(p.label) }, onClick = { done(); onSize(p) }) }
            }
            BulkMenu("Assignee", "tasks.bulk.assignee") { done ->
                DropdownMenuItem(text = { Text("Unassigned") }, onClick = { done(); onAssignee(null) })
                IdentitySearch("Assign tasks", members.map { it.option() } + studio.otherstuff.ambulando.app.PickOption("", "Unassigned"), done) { done(); onAssignee(it.ifEmpty { null }) }
            }
            TextButton(onClick = onArchive, modifier = Modifier.testTag("tasks.bulk.archive")) { Text("Archive", color = amb.destructive) }
        }
    }
}

@Composable
private fun BulkMenu(label: String, tag: String, items: @Composable (done: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }, modifier = Modifier.testTag(tag)) { Text(label) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) { items { open = false } }
    }
}
