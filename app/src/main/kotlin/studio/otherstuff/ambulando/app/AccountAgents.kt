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

@Composable internal fun AccountAgentList(account: AccountAgents) {
    val rows = account.rows.orEmpty()
    val colors = Amb.colors
    var selected by remember(account) { mutableStateOf<AgentRow?>(null) }
    Column {
        GroupedHeader("My agents across machines")
        if (account.unavailable || rows.isEmpty()) {
            Text(when {
                account.unavailable -> "Sync unavailable. Saved edits stay on this device until reconnect."
                account.rows == null -> "Loading agents…"
                else -> "No linked agents found."
            }, Modifier.padding(horizontal = 32.dp, vertical = 8.dp), color = colors.mutedForeground, fontSize = AmbType.footnote)
        }
        var now by remember { mutableStateOf(Instant.now()) }
        LaunchedEffect(Unit) { while (isActive) { delay(5000); now = Instant.now() } }
        rows.forEachIndexed { i, row ->
            GroupedRow(i == 0, i == rows.lastIndex, onClick = { selected = row }, chevron = true, tag = "agents.owned") {
                Column {
                    Text(row.profile.run { displayName.ifBlank { name } }, color = colors.foreground)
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
    selected?.let { AgentEditor(account, it) { selected = null } }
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
