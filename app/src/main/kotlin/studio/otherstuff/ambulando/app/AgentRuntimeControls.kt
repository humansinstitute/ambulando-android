package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.surfaces.AgentSection
import java.time.Instant

@Composable
internal fun AgentRuntimeControls(account: AccountAgents?, owned: OwnedAgent?, section: AgentSection, members: List<RemoteAgentPerson> = emptyList(),
                                  workspace: String? = null, label: String? = null, labels: Map<String, String> = emptyMap()) {
    val state = owned?.runtime ?: return
    if (account == null) return
    val scope = rememberCoroutineScope()
    var pending by remember(account, owned.agent) { mutableStateOf<Pair<OwnedAgent, AgentControl>?>(null) }
    var failure by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val timestamp = owned.runtimeTimestamp ?: return
    val stale = rememberNow().epochSecond - timestamp > 180
    val enabled = !saving && owned.runtimeEditable && !stale
    fun send(row: OwnedAgent, action: AgentControl?) {
        saving = true
        failure = false
        scope.launch {
            try {
                withContext(Dispatchers.IO) { account.agents.control(row, action) }
                account.reload()
                account.refresh()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failure = true }
            finally { saving = false }
        }
    }
    @Composable fun option(label: String, action: String, argument: String = "", subject: String = "") {
        val control = runCatching { AgentControl(action, argument, subject) }.getOrNull() ?: return
        TextButton(enabled = enabled, onClick = { pending = owned to control }) { Text(label) }
    }
    Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (section == AgentSection.OVERVIEW) {
            Text("Host · ${state.connection} · ${state.desired} · ${state.enrolled} enrolments")
            Text("Helper ${state.version} (${state.build}) · ${Instant.ofEpochSecond(timestamp)}")
            Text("${state.provider} · ${state.model} · ${state.cli}")
            if (state.trusted.isEmpty()) Text("Owner binding unavailable. Controls paused.")
            if (stale) Text("Host offline or last report expired. Controls paused.")
            owned.runtimeState?.let { Text("Host settings · ${it.label()}") }
            if (owned.runtimeState != ProfileState.UP_TO_DATE) owned.runtimeCommand?.let {
                Text(listOf(it.action, it.argument, it.subject).filter(String::isNotBlank).joinToString(" · "))
            }
            if (owned.runtimeDiscardable) TextButton(enabled = !saving, onClick = { send(owned, null) }) {
                Text("Discard unsent command")
            }
            Row { option("Start", "start"); option("Stop", "stop") }
        }
        if (section == AgentSection.ACCESS) {
            Text("Workspace subscriptions")
            val subscriptions = state.workspaces
            subscriptions?.forEach { id ->
                val name = labels[id]?.let { "$it · $id" } ?: id
                Text(if (id == owned.managementWorkspace) "Management home · $name" else name)
            }
            when {
                subscriptions == null -> Text("Update the host to manage workspace subscriptions.")
                workspace == null -> Text("This workspace is unavailable for this host.")
                workspace == owned.managementWorkspace -> Text("Keep the management home connected.")
                workspace in subscriptions -> {
                    Text("Stopping notifications keeps workspace membership.")
                    option("Stop notifications in $label", "revokeWorkspace", workspace)
                }
                else -> option("Enrol in $label", "enrolWorkspace", workspace)
            }
            owned.runtimeState?.let { Text("Host settings · ${it.label()}") }
            var candidate by remember(account, owned.agent, owned.managementWorkspace) { mutableStateOf("") }
            OutlinedTextField(candidate, { candidate = it }, enabled = enabled, label = { Text("Find workspace member") })
            if (candidate.isNotBlank()) members.asSequence().filter {
                it.npub !in state.trusted && it.npub != account.ownerNpub &&
                    studio.otherstuff.ambulando.core.nostr.NostrKeys.publicKeyHex(it.npub) != owned.agent &&
                    (it.label.contains(candidate, true) || it.npub == candidate)
            }.take(8).toList().forEach { option("Trust ${it.label} · ${it.npub.take(14)}", "addAuthor", it.npub) }
            var folder by remember(account, owned.agent, owned.managementWorkspace) { mutableStateOf("") }
            OutlinedTextField(folder, { folder = it }, enabled = enabled, label = { Text("Exact folder path on host") })
            if (folder.isNotBlank() && folder !in state.folders) {
                Text("The host checks this directory is accessible and inside its home folder.")
                option("Grant read-only", "folder", "read_only", folder)
                option("Grant read and write", "folder", "read_write", folder)
            }
            Text("Internet · ${state.internet}")
            if (state.expires > 0) Text("Expires ${Instant.ofEpochSecond(state.expires)}")
            listOf("off", "24h", "7d", "always").forEach { option("Set internet · $it", "internet", it) }
            state.trusted.forEach {
                Text(it)
                if (it != account.ownerNpub) option("Remove trusted author", "removeAuthor", it)
            }
            state.folders.forEach { (path, mode) ->
                Text("$path · $mode")
                if (mode != "read_write") option("Allow read and write", "folder", "read_write", path)
                option("Make read-only", "folder", "read_only", path)
                option("Remove folder access", "folder", "remove", path)
            }
        }
        if (section == AgentSection.ACTIVITY) state.activity.forEach { Text(it) }
        if (section == AgentSection.ADVANCED) {
            Text("Default agent directory", style = MaterialTheme.typography.titleMedium)
            Text(state.defaultDirectory ?: "Update the host to view and change this directory.")
            if (state.defaultDirectory != null) {
                Text("New jobs use this folder and its AGENTS.md. Grant read and write access in Access to add a choice.")
                state.folders.filter { (path, mode) -> mode == "read_write" && path != state.defaultDirectory }
                    .keys.sorted().forEach { option("Use $it", "defaultDirectory", subject = it) }
            }
            Text("Router available · ${state.routerAvailable}   Claude · ${state.claudeAvailable}   Pi · ${state.piAvailable}")
            Text("Manage credentials, operating system permissions and helper installation on the host.")
            if (state.automatic) option("Require approval", "ask") else Text("Approval required")
            if (!state.automatic) state.installed.forEach { option("Use $it", "cli", it) }
            if (state.provider == "managed_tinfoil") state.models.forEach { option("Use model $it", "model", it) }
        }
        if (failure) Text("Couldn’t queue this change. Review the current host settings and try again.")
    }
    pending?.let { (row, action) ->
        AlertDialog(onDismissRequest = { pending = null }, title = { Text("Sign host change?") },
            text = { Text(listOf(row.agent, row.hosts.single().host, "Via ${row.managementWorkspace.orEmpty()}",
                when (action.action) {
                    "defaultDirectory" -> "Change the default agent directory for new jobs"
                    "enrolWorkspace" -> "Enrol in $label and enable notifications"
                    "revokeWorkspace" -> "Stop notifications in $label and keep membership"
                    else -> action.action
                }, action.argument, action.subject,
                "This command expires after three minutes.").filter(String::isNotBlank).joinToString("\n")) },
            confirmButton = { TextButton(enabled = enabled && (action.action != "addAuthor" || members.any { it.npub == action.argument }), onClick = { pending = null; send(row, action) }) { Text("Sign and queue") } },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Cancel") } })
    }
}
