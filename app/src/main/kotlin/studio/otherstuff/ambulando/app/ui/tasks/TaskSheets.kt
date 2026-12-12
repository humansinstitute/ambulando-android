package studio.otherstuff.ambulando.app.ui.tasks

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.ui.nav.LocalAppServices
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.work.ContentTextEntry
import studio.otherstuff.ambulando.app.ui.work.DEVICE_NAME
import studio.otherstuff.ambulando.app.ui.work.FormDivider
import studio.otherstuff.ambulando.app.ui.work.FormGroup
import studio.otherstuff.ambulando.app.ui.work.PickerRow
import studio.otherstuff.ambulando.app.ui.work.ScopeChoice
import studio.otherstuff.ambulando.app.ui.work.WorkSheet
import studio.otherstuff.ambulando.core.context.WorkContext
import studio.otherstuff.ambulando.core.transport.MemberRecord
import studio.otherstuff.ambulando.core.transport.TaskPriority
import studio.otherstuff.ambulando.core.transport.TaskState

/**
 * New task as a compact composer: a large title, the description, then Status, Size, Assignee and Channel as chips that each
 * open a menu. A status group's + starts it in that status. "Create more" keeps the chips and clears the text.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TaskCreateSheet(
    choice: ScopeChoice, members: List<MemberRecord>, context: WorkContext, intents: TasksIntents, initialState: TaskState? = null, onDismiss: () -> Unit,
) {
    val services = LocalAppServices.current
    val amb = Amb.colors
    val channels = remember(choice, context) { choice.channels(context) }
    var title by rememberSaveable { mutableStateOf("") }
    var detail by rememberSaveable { mutableStateOf("") }
    var channelId by rememberSaveable { mutableStateOf(context.channelId ?: channels.firstOrNull()?.id) }
    var state by rememberSaveable { mutableStateOf(initialState ?: TaskState.NEW) }
    var priority by rememberSaveable { mutableStateOf(TaskPriority.SAND) }
    var assignee by rememberSaveable { mutableStateOf<String?>(null) }
    var createMore by rememberSaveable { mutableStateOf(false) }
    var made by rememberSaveable { mutableStateOf(0) }
    LaunchedEffect(channels) { if (channelId == null || channels.none { it.id == channelId }) channelId = channels.firstOrNull()?.id }
    val place = listOfNotNull(choice.scopeName(channelId?.let { choice.scopeOfChannel(it) }), channelId?.let { choice.channelName(it)?.let { n -> "#$n" } }).joinToString(" › ")

    WorkSheet(
        "New task", onDismiss, confirmLabel = "Create", confirmTag = "newtask.add",
        confirmEnabled = title.isNotBlank() && channelId != null,
        onConfirm = {
            val channel = channelId ?: return@WorkSheet
            if (intents.createTask(channel, title.trim(), detail, state, priority, assignee)) {
                if (createMore) { title = ""; detail = ""; made += 1 } else onDismiss()
            }
        },
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).imePadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (place.isNotEmpty()) Text(place, style = MaterialTheme.typography.labelMedium, color = amb.mutedForeground, modifier = Modifier.testTag("newtask.place"))
            ContentTextEntry(title, { title = it }, "Task title", Modifier.fillMaxWidth().testTag("newtask.title"), maxLines = 3, textStyle = MaterialTheme.typography.titleLarge)
            ContentTextEntry(detail, { detail = it }, "Add a description", Modifier.fillMaxWidth().testTag("newtask.description"), minLines = 3, maxLines = 10)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ChipMenu("Status", state.label, TaskState.board.map { it.label to it }, { state = it }, "newtask.state")
                ChipMenu("Size", priority.label, TaskPriority.editable.map { it.label to it }, { priority = it }, "newtask.priority")
                ChipMenu("Assignee", members.firstOrNull { it.npub == assignee }?.label ?: "Unassigned",
                    listOf<Pair<String, String?>>("Unassigned" to null) + members.map { it.label to it.npub }, { assignee = it }, "newtask.assignee")
                ChipMenu("Channel", channels.firstOrNull { it.id == channelId }?.let { "#${choice.channelName(it.id)}" } ?: "Choose",
                    channels.map { "#${choice.channelName(it.id)} · ${choice.scopeName(it.scopeId) ?: ""}" to it.id }, { channelId = it }, "newtask.channel")
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(createMore, role = Role.Switch) { createMore = it }.testTag("newtask.more"), verticalAlignment = Alignment.CenterVertically) {
                Text("Create more", Modifier.weight(1f), color = amb.foreground)
                Switch(createMore, null)
            }
            if (made > 0) Text("$made created", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground, modifier = Modifier.testTag("newtask.made"))
            if (!services.unlocked) {
                Text("Saved on this $DEVICE_NAME and sent after you unlock.", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
            }
        }
    }
}

/** A property chip: "Status: New" opening a menu of the choices, 48dp tall for touch. */
@Composable
private fun <T> ChipMenu(label: String, value: String, options: List<Pair<String, T>>, onSelect: (T) -> Unit, tag: String) {
    val amb = Amb.colors
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.heightIn(min = 48.dp).background(amb.muted, RoundedCornerShape(Amb.radiusControl)).clickable(role = Role.DropdownList) { open = true }
                .padding(horizontal = 12.dp).testTag(tag).semantics { contentDescription = "$label: $value" },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("$label: $value", style = MaterialTheme.typography.labelLarge, color = amb.secondaryForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Outlined.ExpandMore, null, Modifier.size(16.dp), tint = amb.secondaryForeground)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEachIndexed { i, (text, v) -> DropdownMenuItem(text = { Text(text) }, onClick = { open = false; onSelect(v) }, modifier = Modifier.testTag("$tag.$i")) }
        }
    }
}

/** Edit a task's title and description; only changed fields are sent, with the version they were made on. */
@Composable
fun TaskEditSheet(row: TaskRow, intents: TasksIntents, onDismiss: () -> Unit) {
    var title by rememberSaveable(row.id) { mutableStateOf(row.title) }
    var detail by rememberSaveable(row.id) { mutableStateOf(row.task.description ?: "") }
    TaskTextSheet("Edit task", title, { title = it }, detail, { detail = it }, onDismiss, title.isNotBlank()) {
        if (intents.edit(row, title, detail)) onDismiss()
    }
}

@Composable
internal fun TaskTextSheet(heading: String, title: String, setTitle: (String) -> Unit, detail: String,
    setDetail: (String) -> Unit, onDismiss: () -> Unit, canSave: Boolean, onSave: () -> Unit) {
    WorkSheet(heading, onDismiss, confirmLabel = "Save", confirmTag = "edittask.save", confirmEnabled = canSave, onConfirm = onSave) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            FormGroup(header = "Title") {
                ContentTextEntry(title, setTitle, "Title", Modifier.fillMaxWidth().padding(16.dp).testTag("edittask.title"), maxLines = 4)
            }
            FormGroup(header = "Description") {
                ContentTextEntry(detail, setDetail, "Description",
                    Modifier.fillMaxWidth().heightIn(min = 160.dp).padding(16.dp).testTag("edittask.description"), minLines = 6, maxLines = 30)
            }
        }
    }
}
