package studio.otherstuff.ambulando.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.ui.nav.*
import studio.otherstuff.ambulando.app.ui.tasks.*
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.work.scopeChoice
import studio.otherstuff.ambulando.app.ui.work.WriteStatusLine
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.*

/** Entry only reads the personal channel. Workspace discovery belongs to the existing runtime. */
@Composable internal fun ReminderListScreen(model: AppModel, screen: ScreenScope, intents: TasksIntents) {
    val runtime = model.active ?: return
    val workspace = model.workspace ?: return
    val store = runtime.store
    val services = LocalAppServices.current
    val metadata by remember(runtime) { store.liveQuery({ key ->
        key.table == StoreTable.PROFILES || ((key.workspaceId == null || key.workspaceId == workspace.id) &&
            key.table in setOf(StoreTable.ACCESS, StoreTable.SCOPES, StoreTable.CHANNELS, StoreTable.APP_STATE,
                StoreTable.MEMBERS, StoreTable.AGENTS, StoreTable.WORKSPACES))
    }) {
        TasksSnapshot(choice = scopeChoice(store, workspace.id), members = store.reader.directoryMembers(workspace.id), people = store.reader.people(screen.connectionId, workspace.id))
    } }.collectAsState(null)
    val channel = metadata?.let { ReminderSelection.personalChannel(workspace.id, screen.signerNpub, it.members, it.choice.scopes, it.choice.channels) }
    val rows by remember(runtime, channel?.id) { store.liveQuery({ key ->
        (key.workspaceId == null || key.workspaceId == workspace.id) &&
            (key.table == StoreTable.ACCESS || key.table == StoreTable.WRITES ||
                key.table == StoreTable.TASKS)
    }) {
        if (channel == null) emptyList() else {
            val writes = store.reader.workspaceWrites(screen.connectionId, workspace.id).groupBy { it.targetId }
            store.reader.tasks(workspace.id, channelId = channel.id, limit = Int.MAX_VALUE).map { TaskRow.of(it, writes[it.id].orEmpty()) }
        }
    } }.collectAsState(null)
    var showCompleted by rememberSaveable(workspace.id, screen.signerNpub) { mutableStateOf(false) }
    val list = metadata?.let { ReminderSelection.select(workspace.id, screen.signerNpub, it.members, it.choice.scopes, it.choice.channels, rows.orEmpty(), showCompleted) }
    val readable = !workspace.accessRemoved && services.unlocked
    val taskKey = channel?.let { WorkspaceSync.tasksKey(workspace.id, it.id) }
    val sync by runtime.engine.status.collectAsState()
    LaunchedEffect(runtime, channel?.id, readable) {
        if (readable && channel != null) model.refreshPersonalTasks(runtime, channel.id)
    }
    val error = taskKey?.let { sync.errors[it] }
    val updating = taskKey != null && (taskKey in sync.running || taskKey in sync.queued)
    Column(Modifier.fillMaxSize().background(Amb.colors.canvas).testTag("reminders.list")) {
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Note to Self", style = MaterialTheme.typography.headlineMedium)
            TextButton(enabled = readable && channel != null, onClick = { channel?.let { model.act { model.refreshPersonalTasks(runtime, it.id, force = true) } } }) { Text("Refresh") }
        }
        Text(when {
            error != null -> "Updates unavailable · Showing saved tasks. Refresh to retry."
            updating -> "Updating · Saved tasks are available"
            else -> "Your Note to Self task list"
        }, modifier = Modifier.padding(horizontal = 16.dp).testTag("reminders.sync"), style = MaterialTheme.typography.bodySmall)
        Row(Modifier.padding(horizontal = 16.dp)) {
            Checkbox(checked = showCompleted, onCheckedChange = { showCompleted = it }, modifier = Modifier.testTag("reminders.completed"))
            Text("Show completed", modifier = Modifier.padding(top = 12.dp))
        }
        if (metadata == null || (channel != null && rows == null)) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("reminders.loading"))
        when {
            !readable -> Text("Unlock the original account and workspace to view Note to Self.", modifier = Modifier.padding(16.dp))
            metadata != null && list?.viewer == null -> Text("Reminders require a verified human account in this workspace. Connect to refresh membership.", modifier = Modifier.padding(16.dp))
            metadata != null && channel == null -> Text("Your private Note to Self list is unavailable. Open your existing Note to Self conversation to refresh it.", modifier = Modifier.padding(16.dp))
        }
        LazyColumn(Modifier.fillMaxSize().testTag("reminders.rows"), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (readable && channel != null && rows != null && list?.self.isNullOrEmpty()) item { Text(if (showCompleted) "No saved tasks in Note to Self." else "No saved open tasks in Note to Self.", style = MaterialTheme.typography.bodySmall) }
            if (readable) items(list?.self.orEmpty(), key = { it.id }) { row -> ReminderRow(row, metadata!!, screen, intents) }
        }
    }
}

@Composable private fun ReminderRow(row: TaskRow, snapshot: TasksSnapshot, scope: ScreenScope, intents: TasksIntents) {
    val services = LocalAppServices.current
    Card(onClick = { services.open(WorkRoute.Task(scope.workspaceId, row.id)) }, modifier = Modifier.fillMaxWidth().testTag("reminder.${row.id}")) {
        Column(Modifier.padding(12.dp)) {
            TaskRowView(row, snapshot, scope.signerNpub)
            Text(row.taskState?.label ?: row.state, style = MaterialTheme.typography.labelSmall)
            row.pending.filter { !it.isPending }.forEach { WriteStatusLine(it, "Task change", intents) }
        }
    }
}
