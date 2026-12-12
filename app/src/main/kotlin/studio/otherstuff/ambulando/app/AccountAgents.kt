package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.app.ui.work.GroupedHeader
import studio.otherstuff.ambulando.app.ui.work.GroupedRow
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.sync.SyncPriority
import java.time.Instant
import java.text.DateFormat
import java.util.Date

internal class AccountAgents(val box: AgentMailbox, private val engine: studio.otherstuff.ambulando.core.sync.SyncEngine) {
    var rows by mutableStateOf<List<AgentRow>?>(null)
    var unavailable by mutableStateOf(false)
    private val jobKey = "account-agents:${box.id}"

    suspend fun reload() = withContext(Dispatchers.IO) { rows = box.read() }

    suspend fun refresh(visible: Boolean = true) {
        engine.enqueue(jobKey, if (visible) SyncPriority.VISIBLE else SyncPriority.BACKGROUND) {
            withContext(Dispatchers.IO) {
                try {
                    box.sync()
                    unavailable = false
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { unavailable = true }
                reload()
            }
        }
    }

    suspend fun stop() = engine.cancel(jobKey)
}

@Composable internal fun rememberAccountAgents(model: AppModel): AccountAgents? {
    val c = model.connection ?: return null
    val unlocked = model.identityState as? IdentityState.Unlocked ?: return null
    if (model.environment.isSample || BuildConfig.GRANDPARENT_CHAT || BuildConfig.TEST_FORK ||
        c.signerNpub != unlocked.npub || model.activeEntry?.enabled != true || model.workspace?.accessRemoved != false) return null
    val owner = NostrKeys.publicKeyHex(c.signerNpub) ?: return null
    val account = remember(model, c.origin, owner, unlocked) {
        AccountAgents(AgentMailbox(model.environment.baseDir, c.origin, owner, model.identity, model.transport) {
            model.identityState === unlocked && model.connection?.origin == c.origin &&
                model.connection?.signerNpub == c.signerNpub && model.activeEntry?.enabled == true &&
                model.workspace?.accessRemoved == false
        }, model.sharedEngine)
    }
    LaunchedEffect(account) {
        try {
            try { account.reload() } catch (e: CancellationException) { throw e }
            catch (_: Exception) { account.unavailable = true }
            while (isActive) {
                delay(15000)
                if (model.foreground && (model.section == AppSection.AGENTS || account.rows.orEmpty().any { it.queued })) account.refresh(model.section == AppSection.AGENTS)
            }
        } finally { withContext(NonCancellable) { account.stop() } }
    }
    LaunchedEffect(account, model.section) { if (model.section == AppSection.AGENTS) account.refresh() }
    return account
}

internal val AgentRow.selectionId get() = "account:$host:$agent"

@Composable internal fun AccountAgentList(account: AccountAgents, query: String, selected: String?, select: (String) -> Unit) {
    val rows = account.rows.orEmpty().filter {
        listOf(it.profile.name, it.profile.displayName, it.machine, it.agent, it.host).any { field -> field.contains(query, true) }
    }
    val colors = Amb.colors
    Column {
        GroupedHeader("My agents across machines")
        if (account.unavailable || rows.isEmpty()) {
            Text(when {
                account.unavailable -> "Sync unavailable. Saved edits stay on this device until reconnect."
                account.rows == null -> "Loading agents…"
                else -> if (query.isBlank()) "No linked agents found." else "No matching linked agents."
            }, Modifier.padding(horizontal = 32.dp, vertical = 8.dp), color = colors.mutedForeground, fontSize = AmbType.footnote)
        }
        var now by remember { mutableStateOf(Instant.now()) }
        LaunchedEffect(Unit) { while (isActive) { delay(5000); now = Instant.now() } }
        rows.forEachIndexed { i, row ->
            GroupedRow(i == 0, i == rows.lastIndex, onClick = { select(row.selectionId) }, chevron = true, tag = "agents.owned") {
                Column {
                    Text(row.profile.run { displayName.ifBlank { name } }, color = if (selected == row.selectionId) colors.primaryText else colors.foreground)
                    Text("${row.machine.ifBlank { "Host" }} · ${row.host.take(10)}", color = colors.mutedForeground)
                    val state = if (row.offline(now)) "Offline" else "Online"
                    val edit = if (row.status in listOf("offline", "online")) "" else " · ${row.status.replaceFirstChar { it.uppercase() }}"
                    Text(state + edit + if (row.queued && row.status == "pending") " (saved here)" else "", color = colors.foreground)
                    Text("Last seen " + DateFormat.getDateTimeInstance().format(Date.from(row.lastSeen)),
                        color = colors.mutedForeground, fontSize = AmbType.footnote)
                }
            }
        }
    }
}

@Composable internal fun AccountAgentDetail(account: AccountAgents, row: AgentRow) {
    var editing by remember { mutableStateOf<AgentRow?>(null) }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(row.profile.run { displayName.ifBlank { name } }, style = MaterialTheme.typography.headlineSmall)
        var now by remember { mutableStateOf(Instant.now()) }
        LaunchedEffect(Unit) { while (isActive) { delay(5000); now = Instant.now() } }
        Text(row.machine.ifBlank { "Linked host" } + if (row.offline(now)) " · Offline" else " · Online")
        if (row.status !in listOf("offline", "online")) Text(row.status.replaceFirstChar { it.uppercase() })
        Text("Last seen " + DateFormat.getDateTimeInstance().format(Date.from(row.lastSeen)))
        Button(onClick = { editing = row }) { Text("Review or edit profile") }
        Text("Overview", style = MaterialTheme.typography.titleMedium)
        Text(row.profile.about.ifBlank { "No description provided." })
        Text("Access", style = MaterialTheme.typography.titleMedium)
        Text("Manage inbox updates from the agent’s workspace entry where available.")
        var expanded by remember { mutableStateOf(false) }
        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide advanced details" else "Advanced details") }
        if (expanded) {
            Text("Host · " + row.host)
            Text("Agent · " + row.agent)
            Text(row.profile.instructions)
        }
    }
    editing?.let { AgentEditor(account, it) { editing = null } }
}

@Composable private fun AgentEditor(account: AccountAgents, row: AgentRow, close: () -> Unit) {
    val original = remember(row) { row.profile }
    var name by remember { mutableStateOf(original.name) }
    var display by remember { mutableStateOf(original.displayName) }
    var about by remember { mutableStateOf(original.about) }
    var instructions by remember { mutableStateOf(original.instructions) }
    var error by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val editable = row.status != "pending" && !row.collision && !saving
    AlertDialog(onDismissRequest = { if (!saving) close() }, title = { Text("Agent profile") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${row.machine} · ${row.host.take(12)}")
                Text("Agent ${row.agent.take(16)}")
                if (row.status == "pending") Text("Waiting for this host to acknowledge the edit.")
                if (row.status in listOf("conflict", "rejected")) {
                    Text("Previous edit ${row.status}. Review the current host values before saving again.")
                    Text(row.hostProfile.run { listOf(name, displayName, about, instructions).joinToString("\n") })
                }
                if (row.collision) Text("Another device saved an edit first. Discard this local draft to see that edit.")
                Text("Keep credentials out of these fields.")
                OutlinedTextField(name, { name = it }, enabled = editable, label = { Text("Name") })
                OutlinedTextField(display, { display = it }, enabled = editable, label = { Text("Display name") })
                OutlinedTextField(about, { about = it }, enabled = editable, label = { Text("About") })
                OutlinedTextField(instructions, { instructions = it }, enabled = editable, label = { Text("Instructions") }, minLines = 4)
                if (error) Text("Couldn’t save. Check field lengths and remove secrets. Reopen if the host changed.")
            }
        }, confirmButton = {
            if (row.queued && row.status == "conflict") TextButton(enabled = !saving, onClick = {
                saving = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { account.box.discardConflict(row) }
                        account.reload()
                        close()
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { error = true; saving = false }
                }
            }) { Text("Discard local edit") }
            if (row.status != "pending" && !row.collision) TextButton(enabled = editable && name.isNotBlank(), onClick = {
                saving = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            account.box.save(row, OwnedAgentEdit(row.host, row.agent, original.revision, name, display, about, instructions))
                        }
                        account.reload()
                        account.refresh()
                        close()
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { error = true; saving = false }
                }
            }) { Text("Save edit") }
        }, dismissButton = { TextButton(enabled = !saving, onClick = close) { Text("Close") } })
}
