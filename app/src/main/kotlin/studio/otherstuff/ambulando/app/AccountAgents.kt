package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.app.ui.work.GroupedHeader
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.sync.SyncPriority
import studio.otherstuff.ambulando.core.agentcontrol.AgentControlState
import studio.otherstuff.ambulando.core.agentcontrol.AgentControlUiState
import java.text.DateFormat
import java.time.Instant
import java.util.Date

/** The account's own agents at the selected NStack origin (v2 owner profiles with the v1 fallback). */
internal class AccountAgents(val ownerNpub: String, val agents: OwnedAgents, private val engine: studio.otherstuff.ambulando.core.sync.SyncEngine) {
    var rows by mutableStateOf<List<OwnedAgent>?>(null)
    var unavailable by mutableStateOf(false)
    private val jobKey = "account-agents:${agents.id}"

    suspend fun reload() = withContext(Dispatchers.IO) { rows = agents.read() }

    suspend fun refresh(visible: Boolean = true) {
        engine.enqueue(jobKey, if (visible) SyncPriority.VISIBLE else SyncPriority.BACKGROUND) {
            withContext(Dispatchers.IO) {
                try {
                    agents.sync()
                    unavailable = false
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { unavailable = true }
                reload()
            }
        }
    }

    suspend fun stop() = engine.cancel(jobKey)
}

/**
 * Account-scoped: one mailbox per canonical origin and unlocked direct signer, shared by that account's workspaces.
 * Losing access to one workspace hides only that workspace's rows; switching account or origin rebuilds this state.
 */
@Composable internal fun rememberAccountAgents(model: AppModel): AccountAgents? {
    val c = model.connection ?: return null
    val unlocked = model.identityState as? IdentityState.Unlocked ?: return null
    if (model.environment.isSample || BuildConfig.GRANDPARENT_CHAT || BuildConfig.TEST_FORK ||
        c.signerNpub != unlocked.npub || model.activeEntry?.enabled != true) return null
    val owner = NostrKeys.publicKeyHex(c.signerNpub) ?: return null
    val account = remember(model, c.origin, owner, unlocked) {
        AccountAgents(c.signerNpub, OwnedAgents(model.environment.baseDir, c.origin, owner, model.identity, model.transport,
            scopes = {
                model.entries.filter { it.enabled && !it.workspace.accessRemoved && it.connection.id == c.id }
                    .map { it.workspace.id to it.workspace.appNpub }.toSet()
            }) {
            model.identityState === unlocked && model.connection?.origin == c.origin &&
                model.connection?.signerNpub == c.signerNpub && model.activeEntry?.enabled == true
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

internal fun ProfileState.label() = when (this) {
    ProfileState.UP_TO_DATE -> "Up to date"
    ProfileState.PENDING -> "Pending"
    ProfileState.CONFLICT -> "Conflict"
    ProfileState.FAILED -> "Failed"
}

/** Host presence and edit state are reported separately; "(saved here)" marks an undelivered edit on this device. */
internal fun OwnedAgent.statusLine(now: Instant): String {
    val presence = if (online(now)) "Online" else "Offline"
    val edit = when {
        held -> " · Waiting for review"
        runtimeState == ProfileState.PENDING -> " · Host change pending"
        state == ProfileState.UP_TO_DATE && !queued -> ""
        else -> " · " + state.label()
    }
    return presence + edit + if (queued) " (saved here)" else ""
}

internal fun OwnedAgent.lastSeen() = hosts.maxOfOrNull { it.lastSeen }

@Composable internal fun rememberNow(): Instant {
    var now by remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(Unit) { while (isActive) { delay(5000); now = Instant.now() } }
    return now
}

/** Overview body for an account-owned agent: presence, edit state and the owner-only editor. */
@Composable internal fun OwnedAgentOverview(account: AccountAgents, agent: OwnedAgent) {
    var editing by remember { mutableStateOf(false) }
    val now = rememberNow()
    val colors = Amb.colors
    Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(agent.statusLine(now), color = colors.foreground, modifier = Modifier.testTag("agents.owned.status"))
        Text((if (!agent.signedManagement && agent.current?.spendingChange == true) "Spending request " else "Profile ") + agent.state.label().lowercase() + if (agent.migrated) "" else " · older host", color = colors.mutedForeground, fontSize = AmbType.footnote)
        agent.lastSeen()?.let { Text("Last seen " + DateFormat.getDateTimeInstance().format(Date.from(it)), color = colors.mutedForeground, fontSize = AmbType.footnote) }
        if (account.unavailable) Text("Sync unavailable. Saved edits stay on this device until reconnect.", color = colors.mutedForeground, fontSize = AmbType.footnote)
        Text(agent.profile?.about?.ifBlank { null } ?: "No description provided.", color = colors.foreground)
        Button(onClick = { editing = true }, modifier = Modifier.testTag("agents.owned.edit")) { Text("Review or edit profile") }
    }
    if (editing) OwnedAgentEditor(account, agent) { editing = false }
}

private fun EditBlock.message() = when (this) {
    EditBlock.NONE -> null
    EditBlock.NO_HOST -> "No verified host reports this agent yet."
    EditBlock.SEVERAL_HOSTS -> "This agent reports from more than one machine. Edit it on the host that should own its profile."
    EditBlock.PENDING -> "Waiting for the host to acknowledge the edit."
    EditBlock.COLLISION -> "Another device saved an edit first. Discard this local draft to see that edit."
    EditBlock.LEGACY_HOST -> "This host runs an older version. Update it to edit this profile here."
}

@Composable internal fun OwnedAgentEditor(account: AccountAgents, agent: OwnedAgent, close: () -> Unit) {
    // A refresh may replace the host or revision while the owner is typing.
    val opened = remember { agent }
    val stale = !opened.sameEditBase(agent)
    val original = remember { opened.draft ?: opened.profile }
    var name by remember { mutableStateOf(original?.name.orEmpty()) }
    var display by remember { mutableStateOf(original?.displayName.orEmpty()) }
    var about by remember { mutableStateOf(original?.about.orEmpty()) }
    var picture by remember { mutableStateOf(opened.picture.orEmpty()) }
    var instructions by remember { mutableStateOf(original?.instructions.orEmpty()) }
    var error by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val block = agent.block
    val editable = block == EditBlock.NONE && !saving && !stale
    fun act(action: suspend () -> Unit) {
        saving = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                account.reload()
                account.refresh()
                close()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = true; saving = false }
        }
    }
    AlertDialog(onDismissRequest = { if (!saving) close() }, title = { Text("Agent profile") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                agent.hosts.forEach { Text("${it.machine.ifBlank { "Host" }} · ${it.host.take(12)}") }
                Text("Agent ${agent.agent.take(16)}")
                opened.managementWorkspace?.let { Text("Enrolled workspace $it") }
                if (stale) Text("The host or profile changed. Copy any unsaved text and reopen to review the current values.")
                if (agent.signedManagement && opened.picture == null) {
                    Text("Signed settings unavailable. Check the enrolled workspace and verified home host.")
                } else block.message()?.let { Text(it) }
                if (agent.legacyOutstanding.isNotEmpty()) Text(if (agent.migrated)
                    "An edit saved by an earlier version has not been applied. Its values are loaded below; saving replaces it."
                    else "An edit saved by an earlier version is kept on this device for review. It is not sent. Its values are shown below.")
                if (agent.state == ProfileState.CONFLICT || agent.state == ProfileState.FAILED) {
                    Text("Previous edit ${agent.state.label().lowercase()}. Current host values:")
                    Text(agent.hostProfile?.run { listOf(name, displayName, about, instructions).joinToString("\n") }.orEmpty())
                }
                if (opened.picture != null) {
                    Text("Save signs these values for the verified host. Keep credentials out of the profile.")
                    OutlinedTextField(picture, { picture = it }, enabled = editable, label = { Text("Public picture URL (HTTPS)") })
                } else Text("Only name, display name, about and instructions change here. Avatar and host settings are kept. Keep credentials out of these fields.")
                OutlinedTextField(name, { name = it }, enabled = editable, label = { Text("Name") })
                OutlinedTextField(display, { display = it }, enabled = editable, label = { Text("Display name") })
                OutlinedTextField(about, { about = it }, enabled = editable, label = { Text("About") })
                OutlinedTextField(instructions, { instructions = it }, enabled = editable, label = { Text("Instructions") }, minLines = 4)
                if (error) Text("Couldn’t save. Check field lengths and remove secrets. Reopen if the host changed.")
            }
        }, confirmButton = {
            Row {
                if (!stale && agent.discardable) TextButton(enabled = !saving, onClick = { act { account.agents.discard(agent) } }) { Text("Discard local edit") }
                if (!stale && agent.migrated && agent.legacyOutstanding.isNotEmpty()) TextButton(enabled = !saving, onClick = { act { account.agents.resolveLegacy(agent) } }) { Text("Keep host values") }
                if (block == EditBlock.NONE) TextButton(enabled = editable && name.isNotBlank(), modifier = Modifier.testTag("agents.owned.save"), onClick = {
                    act { account.agents.save(opened, opened.edit(name, display, about, instructions), picture) }
                }) { Text("Save edit") }
            }
        }, dismissButton = { TextButton(enabled = !saving, onClick = close) { Text("Close") } })
}

/** Advanced details for an account-owned agent: verified bindings, format and instructions. */
@Composable internal fun OwnedAgentAdvanced(agent: OwnedAgent) {
    val now = rememberNow()
    Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Agent · " + agent.agent)
        Text(if (agent.migrated) "Owner profile (v2)" else "Per-host profile (v1, older host)")
        agent.hosts.forEach { h ->
            Text("${h.machine.ifBlank { "Host" }} · ${if (h.offline(now)) "Offline" else "Online"} · v${h.protocol}\nHost · ${h.host}", fontSize = AmbType.footnote)
        }
        agent.profile?.instructions?.takeIf { it.isNotBlank() }?.let { Text("Instructions\n$it", fontSize = AmbType.footnote) }
    }
}

internal fun needsLegacyNotice(
    state: AgentControlUiState?, origin: String, owner: String, legacyKeys: List<String>,
): Boolean {
    if (legacyKeys.isEmpty()) return false
    val view = when (state) {
        is AgentControlUiState.Ready -> state.view
        is AgentControlUiState.Unavailable -> state.cached
        else -> null
    } ?: return true
    if (!view.initialized || view.origin != origin || view.ownerNpub != owner || view.signerNpub != owner) return true
    val activeDevices = view.activeDevices.mapTo(mutableSetOf()) { it.deviceNpub }
    val adopted = view.agents.asSequence()
        .filter { it.deviceNpub in activeDevices && it.controlState != AgentControlState.REMOVED }
        .mapNotNull { it.resolvedAgentNpub?.let { key -> NostrKeys.publicKeyHex(key) } }
        .toSet()
    return legacyKeys.any { it !in adopted }
}

@Composable internal fun AccountAgentsNotice(account: AccountAgents?, state: AgentControlUiState?, origin: String) {
    if (account == null || !account.unavailable) return
    val rows = account.rows.orEmpty()
    if (!remember(rows, state, origin, account.ownerNpub) {
            needsLegacyNotice(state, origin, account.ownerNpub, rows.map { it.agent })
        }) return
    val text = "Account agents: sync unavailable. Saved edits stay on this device until reconnect."
    GroupedHeader("My agents across machines")
    Text(text, Modifier.padding(horizontal = 32.dp, vertical = 8.dp), color = Amb.colors.mutedForeground, fontSize = AmbType.footnote)
}

@Composable internal fun AgentRowBody(title: String, status: String, badges: String, selected: Boolean) {
    val colors = Amb.colors
    Column {
        Text(title, color = if (selected) colors.primaryText else colors.foreground)
        Text(status, color = colors.foreground, fontSize = AmbType.caption)
        if (badges.isNotBlank()) Text(badges, color = colors.mutedForeground, fontSize = AmbType.footnote)
    }
}
