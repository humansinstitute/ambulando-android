package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import studio.otherstuff.ambulando.core.workspaces.WorkspaceRuntime
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.app.ui.work.GroupedHeader
import studio.otherstuff.ambulando.app.ui.work.GroupedRow
import studio.otherstuff.ambulando.core.agentconfig.AgentConfigClient
import studio.otherstuff.ambulando.core.agentconfig.AgentConfigException
import studio.otherstuff.ambulando.core.agentconfig.AgentConfigProfile
import studio.otherstuff.ambulando.core.agentconfig.AgentConfigSnapshot
import studio.otherstuff.ambulando.core.agentconfig.AgentConfigStore
import studio.otherstuff.ambulando.core.agentconfig.AgentConfigSync
import studio.otherstuff.ambulando.core.agentconfig.AgentEdition
import studio.otherstuff.ambulando.core.agentconfig.AgentGrant
import studio.otherstuff.ambulando.core.agentconfig.AgentFolder
import studio.otherstuff.ambulando.core.agentconfig.AgentFolderMode
import studio.otherstuff.ambulando.core.agentconfig.AgentHarness
import studio.otherstuff.ambulando.core.agentconfig.AgentInternet
import studio.otherstuff.ambulando.core.agentconfig.AgentMachine
import studio.otherstuff.ambulando.core.agentconfig.AgentModels
import studio.otherstuff.ambulando.core.agentconfig.AgentSettings
import studio.otherstuff.ambulando.core.agentconfig.RemoteAgent
import studio.otherstuff.ambulando.core.appdata.TypedWrite
import studio.otherstuff.ambulando.core.routines.RoutineClient
import studio.otherstuff.ambulando.core.store.ScreenInvalidation
import studio.otherstuff.ambulando.core.store.liveQuery
import studio.otherstuff.ambulando.core.store.members
import studio.otherstuff.ambulando.core.sync.SyncPriority
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/** A person who can be named as an instructor or Chief of Staff. */
internal data class RemoteAgentPerson(val actorId: String, val npub: String, val label: String)

/**
 * The create/edit form. Pure state and rules so they are unit-tested apart from Compose. The machine re-checks
 * everything; this only stops saves the contract would refuse. [modelId] `""` is the harness CLI default.
 */
internal data class RemoteAgentForm(
    val name: String = "",
    val machineId: String? = null,
    val modelId: String? = null,
    val harness: AgentHarness = AgentHarness.CLAUDE_CODE,
    val instructors: List<String> = emptyList(),
    val internet: AgentInternet = AgentInternet.OFF,
    val folders: List<AgentFolder> = emptyList(),
    val templateVersion: String = AgentEdition.TEMPLATE_VERSION,
) {
    fun machine(machines: List<AgentMachine>) = machines.firstOrNull { it.bindingId == machineId }

    /** `modelChoices` for the machine and harness: only what it reported as usable now, never a built-in list. */
    fun models(machines: List<AgentMachine>): List<Pair<String, String>> = AgentModels.choices(machine(machines)?.modelIds, harness)

    fun modelNote(machines: List<AgentMachine>): String? {
        val m = machine(machines) ?: return "Choose a machine first."
        return when {
            m.modelIds == null -> "${m.name} hasn't reported its models yet. Open Ambulando Agents on it."
            models(machines).isEmpty() -> "${m.name} reports no usable model for ${harness.label}. Install or sign in to it there."
            else -> null
        }
    }

    fun settings() = AgentSettings(name.trim(), harness, modelId.orEmpty(), instructors, internet, folders, templateVersion)

    /**
     * Why Save is unavailable, or null when the form can be saved. [editing] keeps an unchanged model the machine no
     * longer lists. A [delegate]'s edit may not widen folders, internet or instructors beyond the owner's [baseline].
     */
    fun problem(machines: List<AgentMachine>, editing: RemoteAgent? = null, delegate: Boolean = false): String? {
        val m = machine(machines)
        val base = editing?.current?.settings
        val unchangedModel = base != null && base.harness == harness && base.modelId == modelId
        return when {
            name.isBlank() -> "Name the agent."
            name.trim().length > 80 -> "Use at most 80 characters for the name."
            editing == null && m == null -> "Choose a machine."
            m?.revoked == true -> "That machine is no longer enrolled."
            modelId == null -> modelNote(machines) ?: "Choose a model."
            !unchangedModel && !AgentModels.usable(m?.modelIds, harness, modelId) -> "Choose a model this machine reports."
            folders.map { it.path }.toSet().size != folders.size -> "Each folder can appear once."
            delegate && editing != null && (editing.chain.baseline == null || settings().widens(editing.chain.baseline!!.settings).isNotEmpty()) ->
                "Only the workspace owner can add folders, internet access or instructors."
            else -> runCatching { settings().validate(); null }.getOrElse { "Check the settings (${(it as? AgentConfigException)?.code ?: "invalid"})." }
        }
    }

    companion object {
        fun of(agent: RemoteAgent): RemoteAgentForm {
            val s = agent.current!!.settings
            return RemoteAgentForm(s.name, agent.machineBindingId, s.modelId, s.harness, s.instructors, s.internet, s.folders, s.templateVersion)
        }

        /** Semantic copy: same portable settings for a new agent on another machine, with a fresh identity made there. */
        fun copyOf(agent: RemoteAgent): RemoteAgentForm {
            val s = agent.current!!.settings
            return RemoteAgentForm("Copy of ${s.name}".take(80), null, null, s.harness, s.instructors, s.internet, s.folders)
        }
    }
}

/** [localOwner]: this account signs as the workspace owner, known locally before any agent settings are read. */
internal class RemoteAgentsHost(val sync: AgentConfigSync, val boundary: WorkspaceBoundary, val signerNpub: String, val localOwner: Boolean)

/** The agent settings job for one open workspace runtime; every boundary keeps its own snapshot, queue and job key. */
private fun remoteAgentSync(model: AppModel, runtime: WorkspaceRuntime): AgentConfigSync {
    val boundary = runtime.boundary
    val session = model.typedSession(boundary)
    val signer = model.typedSigner(boundary)
    val transport = model.coreSetupTransport()
    return AgentConfigSync(runtime.store, runtime.engine, boundary.id, boundary.workspaceId, AgentConfigStore.key(boundary), boundary.signerNpub, {
        val tower = TowerClient(TowerOrigin(boundary.origin), transport, signer).guardedBy(session)
        AgentConfigClient(tower, boundary.workspaceId, boundary.appNpub, runtime.workspace.ownerNpub, AgentConfigProfile.bundled,
            RoutineClient(tower, boundary.workspaceId, boundary.appNpub, boundary.signerNpub), boundary.signerNpub)
    })
}

/**
 * Remote agent configuration in the active boundary. What each signer may see and do comes from the owner-private rows
 * NStack returns to them (owner, or an explicit owner grant). Null for sample data and when this build carries no
 * reviewed agent profile.
 */
@Composable internal fun rememberRemoteAgents(model: AppModel): RemoteAgentsHost? {
    val runtime = model.active ?: return null
    val w = runtime.workspace
    if (model.environment.isSample || AgentConfigProfile.bundled == null || w.accessRemoved) return null
    val boundary = runtime.boundary
    return remember(runtime, boundary) { RemoteAgentsHost(remoteAgentSync(model, runtime), boundary, boundary.signerNpub, w.ownerNpub != null && w.ownerNpub == boundary.signerNpub) }
}

/** Observes the stored snapshot only; the network refresh replaces it in the background. */
@Composable internal fun rememberRemoteAgentSnapshot(model: AppModel, host: RemoteAgentsHost?): AgentConfigSnapshot? {
    host ?: return null
    val store = model.active?.store ?: return null
    val snapshot by remember(host, store) {
        store.liveQuery(ScreenInvalidation.agents(host.boundary.workspaceId)) { host.sync.snapshot() }
    }.collectAsState(null)
    LaunchedEffect(host) { host.sync.refresh(SyncPriority.VISIBLE) }
    return snapshot
}

/** Another open workspace where this signer may save agent settings, to hold a passive backup. */
internal class RemoteAgentBackupTarget(val label: String, val sync: AgentConfigSync)

/** Read from local partitions only; a target appears once that workspace's own sync has confirmed the signer may save. */
@Composable internal fun rememberRemoteAgentBackupTargets(model: AppModel, host: RemoteAgentsHost?): List<RemoteAgentBackupTarget> {
    if (host == null) return emptyList()
    val others = model.runtimeMap.values.filter {
        it.boundary != host.boundary && !it.workspace.accessRemoved && it.boundary.signerNpub == host.signerNpub
    }.sortedBy { it.workspace.label }
    val targets by produceState(emptyList<RemoteAgentBackupTarget>(), others) {
        value = others.mapNotNull { r ->
            val sync = remoteAgentSync(model, r)
            val s = sync.snapshot()
            RemoteAgentBackupTarget(r.workspace.label, sync).takeIf { s.availability == "ready" && (s.isOwner || s.selfIsDelegate) }
        }
    }
    return targets
}

internal fun availabilityNote(code: String?): String? = when (code) {
    null, "ready" -> null
    "not_bundled" -> "This build can't set up agents remotely."
    "needs_schema_update" -> "This workspace needs the agent settings schema update. The owner approves it from the Mac app once every machine reports its models."
    "encrypted_workspace" -> "Remote agent setup is available in standard (unencrypted) workspaces."
    else -> "Agent settings are unavailable right now ($code)."
}

internal fun LazyListScope.remoteAgentsSection(
    snapshot: AgentConfigSnapshot?,
    localOwner: Boolean,
    open: (RemoteAgent) -> Unit,
    create: () -> Unit,
    delegates: () -> Unit,
) {
    // Someone who is neither the owner nor explicitly granted sees nothing here. The owner also sees why it is
    // unavailable (for example the storage 7 update), before any agent settings can be read.
    // Saves still on this device stay visible with their reason (for example after a revoked grant) so they can be discarded.
    // Before the local state loads, only the workspace owner (known from the signing identity) sees the section.
    if (snapshot == null && !localOwner) return
    if (snapshot != null && !snapshot.isOwner && !snapshot.selfIsDelegate && !(localOwner && snapshot.availability != "ready") && snapshot.pending.isEmpty()) return
    item(key = "h:remote-agents") { GroupedHeader("Set up from here") }
    val agents = snapshot?.agents().orEmpty()
    val note = availabilityNote(snapshot?.availability)
    item(key = "remote-agents-note") {
        if (note != null || snapshot == null) Text(note ?: "Loading…", fontSize = AmbType.footnote, color = Amb.colors.mutedForeground,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 8.dp).testTag("agents.remote.note"))
    }
    agents.forEachIndexed { i, a ->
        item(key = "remote:${a.agentId}") {
            val machine = snapshot?.choosableMachines?.firstOrNull { it.bindingId == a.machineBindingId }?.name ?: if (a.isBackupOnly) "Another workspace" else "Machine"
            GroupedRow(i == 0, false, onClick = { open(a) }, chevron = true, tag = "agents.remote.row") {
                Column(Modifier.weight(1f)) {
                    Text(a.name)
                    Text("$machine · ${a.statusLine()}", fontSize = AmbType.footnote, color = Amb.colors.mutedForeground)
                    val notes = listOfNotNull(
                        "${a.chain.conflicts.size} superseded".takeIf { a.chain.conflicts.isNotEmpty() },
                        "${a.chain.rejected.size} not authorised".takeIf { a.chain.rejected.isNotEmpty() },
                        "${a.chain.ignored.size} ignored".takeIf { a.chain.ignored.isNotEmpty() })
                    if (notes.isNotEmpty()) Text(notes.joinToString(" · "), fontSize = AmbType.footnote, color = Amb.colors.mutedForeground)
                }
            }
        }
    }
    val owner = snapshot?.isOwner == true
    item(key = "remote-agents-create") {
        GroupedRow(agents.isEmpty(), !owner, onClick = create, enabled = snapshot?.availability == "ready" && (snapshot.isOwner || snapshot.selfIsDelegate), tag = "agents.remote.create") { Text("Create agent on a machine") }
    }
    if (owner) item(key = "remote-agents-delegates") {
        GroupedRow(false, true, onClick = delegates, enabled = snapshot.availability == "ready", tag = "agents.remote.delegates") { Text("Chief of Staff for agent settings") }
    }
}

/** Chips wrap onto further lines, so long harness, model and machine names are never clipped off-screen. */
@OptIn(ExperimentalLayoutApi::class)
@Composable private fun <T> ChoiceRow(options: List<T>, selected: T?, label: (T) -> String, enabled: Boolean = true, tag: String, pick: (T) -> Unit) {
    FlowRow(Modifier.fillMaxWidth().testTag(tag), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { o -> FilterChip(selected = o == selected, onClick = { pick(o) }, enabled = enabled, label = { Text(label(o)) }) }
    }
}

/** Create (agent == null) or edit one agent. Save queues locally and closes; sending happens in the background. */
@Composable internal fun RemoteAgentEditor(
    host: RemoteAgentsHost,
    snapshot: AgentConfigSnapshot,
    agent: RemoteAgent?,
    initial: RemoteAgentForm,
    people: List<RemoteAgentPerson>,
    backupTargets: List<RemoteAgentBackupTarget>,
    close: () -> Unit,
    copy: (RemoteAgent) -> Unit,
) {
    var form by remember(agent?.agentId, initial) { mutableStateOf(initial) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var newFolder by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val owner = snapshot.isOwner
    val machines = snapshot.choosableMachines.filter { !it.revoked || it.bindingId == agent?.machineBindingId }
    val backupOnly = agent?.isBackupOnly == true
    val problem = if (backupOnly) null else form.problem(machines, agent, !owner)
    fun act(block: suspend () -> Unit) {
        saving = true
        scope.launch {
            try { block(); close() } catch (e: CancellationException) { throw e }
            catch (e: AgentConfigException) { error = "Couldn't save: ${RemoteAgent.reasonLabel(e.code)}."; saving = false }
        }
    }
    AlertDialog(onDismissRequest = { if (!saving) close() }, title = { Text(if (agent == null) "Create agent" else form.name.ifBlank { "Agent" }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).testTag("agents.remote.editor"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (agent != null) Text(agent.statusLine(), fontSize = AmbType.footnote, color = Amb.colors.mutedForeground)
                agent?.chain?.conflicts?.takeIf { it.isNotEmpty() }?.let { lost ->
                    Text(lost.joinToString("\n") { c -> "A save of revision ${c.edition.revisionNo} was superseded by another save of the same revision and was not applied." } +
                        " Save again to apply those settings on top of the current revision.",
                        fontSize = AmbType.footnote, color = Amb.colors.mutedForeground, modifier = Modifier.testTag("agents.remote.superseded"))
                }
                // Creating sets up nothing by itself: the machine's owner approves the setup there. An edit is an authorised save.
                Text(if (agent == null) "The machine owner approves setup on the selected machine. Files, memory and keys stay there."
                    else "Purpose, personality and AGENTS.md stay on the machine, as do memory, files and keys. Saving is your approval; the machine checks it before applying.",
                    fontSize = AmbType.footnote, color = Amb.colors.mutedForeground, modifier = Modifier.testTag("agents.remote.approval"))
                if (backupOnly) {
                    Text("A backup of an agent based in another workspace. It isn't applied unless the owner makes this workspace its home.",
                        modifier = Modifier.testTag("agents.remote.backup"))
                    if (owner) {
                        Text("Machine in this workspace")
                        ChoiceRow(machines, form.machine(machines), { it.name }, tag = "agents.remote.promote.machine") { form = form.copy(machineId = it.bindingId) }
                    }
                    (error)?.let { Text(it, color = Amb.colors.mutedForeground) }
                    return@Column
                }
                OutlinedTextField(form.name, { form = form.copy(name = it) }, Modifier.fillMaxWidth().testTag("agents.remote.name"), label = { Text("Name") }, singleLine = true)
                if (agent == null) {
                    Text(if (owner) "Machine (permanent)" else "Machine the owner offers (permanent)")
                    ChoiceRow(machines, form.machine(machines), { it.name }, tag = "agents.remote.machine") { form = form.copy(machineId = it.bindingId, modelId = null) }
                } else Text("Machine: ${form.machine(machines)?.name ?: "Unknown"} (permanent)")
                Text("Harness")
                ChoiceRow(AgentHarness.entries, form.harness, { it.label }, tag = "agents.remote.harness") { h ->
                    val keep = agent?.current?.settings?.takeIf { it.harness == h }?.modelId
                    form = form.copy(harness = h, modelId = keep ?: AgentModels.choices(form.machine(machines)?.modelIds, h).singleOrNull()?.first)
                }
                Text("Model")
                val unchanged = agent?.current?.settings?.takeIf { it.harness == form.harness }?.modelId
                val models = (form.models(machines) + listOfNotNull(unchanged?.let { it to it.ifEmpty { "default" } })).distinctBy { it.first }
                form.modelNote(machines)?.let { Text(it, fontSize = AmbType.footnote, color = Amb.colors.mutedForeground) }
                ChoiceRow(models, models.firstOrNull { it.first == form.modelId }, { it.second }, tag = "agents.remote.model") { form = form.copy(modelId = it.first) }
                Text("Instructors")
                ChoiceRow(people, null, { p -> (if (p.npub in form.instructors) "✓ " else "") + p.label }, tag = "agents.remote.instructors") { p ->
                    form = form.copy(instructors = if (p.npub in form.instructors) form.instructors - p.npub else form.instructors + p.npub)
                }
                Text("Internet")
                ChoiceRow(AgentInternet.entries, form.internet, { it.label }, tag = "agents.remote.internet") { form = form.copy(internet = it) }
                Text("Folders on the machine")
                form.folders.forEachIndexed { i, f ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(f.path, Modifier.weight(1f))
                        TextButton(onClick = {
                            form = form.copy(folders = form.folders.toMutableList().also { it[i] = f.copy(mode = if (f.mode == AgentFolderMode.READ_ONLY) AgentFolderMode.READ_WRITE else AgentFolderMode.READ_ONLY) })
                        }) { Text(f.mode.label) }
                        TextButton(onClick = { form = form.copy(folders = form.folders.filterIndexed { j, _ -> j != i }) }) { Text("Remove") }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(newFolder, { newFolder = it }, Modifier.weight(1f).testTag("agents.remote.folder"), label = { Text("Folder path") }, singleLine = true)
                    TextButton(enabled = newFolder.isNotBlank(), onClick = {
                        val f = runCatching { AgentFolder.of(newFolder.trim(), AgentFolderMode.READ_ONLY) }.getOrNull()
                        if (f == null) error = "Use an absolute folder path without . or .. parts." else { form = form.copy(folders = form.folders + f); newFolder = ""; error = null }
                    }) { Text("Add") }
                }
                if (agent?.requested != null && agent.pending == null && backupTargets.isNotEmpty()) {
                    Text("Back up to another workspace (not applied there)")
                    ChoiceRow(backupTargets, null, { it.label }, enabled = !saving, tag = "agents.remote.backup.targets") { t ->
                        act { t.sync.backup(agent.applied() ?: agent.requested!!) }
                    }
                }
                // The owner's save authorises whatever it carries over from a delegate's pending widening.
                val widening = if (owner && agent != null) form.settings().widens(agent.chain.baseline?.settings) else emptyList()
                if (widening.isNotEmpty()) Text("Saving approves wider ${widening.joinToString(", ")} than the last approved settings.",
                    fontSize = AmbType.footnote, modifier = Modifier.testTag("agents.remote.widening"))
                (error ?: problem)?.let { Text(it, color = Amb.colors.mutedForeground, modifier = Modifier.testTag("agents.remote.problem")) }
            }
        },
        confirmButton = {
            Row {
                if (agent?.pending != null) TextButton(enabled = !saving, onClick = { scope.launch { host.sync.discard(agent); close() } }) { Text("Discard local edit") }
                if (backupOnly) {
                    val m = form.machine(machines)
                    if (owner) TextButton(enabled = !saving && m != null, modifier = Modifier.testTag("agents.remote.promote"), onClick = { act { host.sync.promote(agent, m!!) } }) { Text("Make this workspace its home") }
                } else {
                    if (agent?.current != null) TextButton(enabled = !saving, onClick = { copy(agent) }) { Text("Copy to another machine") }
                    TextButton(enabled = !saving && problem == null, modifier = Modifier.testTag("agents.remote.save"), onClick = {
                        act { if (agent == null) host.sync.create(form.settings(), form.machine(machines)!!) else host.sync.edit(agent, form.settings()) }
                    }) { Text(if (agent == null) "Create" else "Save") }
                }
            }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = close) { Text("Close") } })
}

/** Owner only: explicit read-and-write grants for agent settings. Only the owner sees them. Needs a connection. */
@Composable internal fun RemoteAgentDelegates(host: RemoteAgentsHost, snapshot: AgentConfigSnapshot, people: List<RemoteAgentPerson>, close: () -> Unit) {
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val owner = snapshot.ownerActorId
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text("Chief of Staff for agent settings") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()).testTag("agents.remote.delegates.dialog"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("A Chief of Staff can see these agents, draft new ones on machines you offer, and make edits that don't widen access. Wider folders, internet access or new instructors still need your own save.",
                fontSize = AmbType.footnote, color = Amb.colors.mutedForeground)
            people.filter { it.actorId != owner }.forEach { p ->
                val row = snapshot.grants.firstOrNull { r ->
                    runCatching { AgentGrant.parse(r) }.getOrNull()?.let { it.granteeActorId == p.actorId && it.createdByActorId == owner && it.canRead && it.canWrite } == true
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(p.label, Modifier.weight(1f))
                    TextButton(enabled = !busy, onClick = {
                        busy = true
                        scope.launch {
                            message = try {
                                when (val r = if (row == null) host.sync.grant(p.actorId) else host.sync.revoke(row)) {
                                    is TypedWrite.Committed -> null
                                    is TypedWrite.Conflict -> "Changed elsewhere. Reopen and try again."
                                    is TypedWrite.Failed -> "Not changed (${r.code ?: r.status})."
                                }
                            } catch (e: CancellationException) { throw e } catch (_: Exception) { "Couldn't reach NStack. Try again when connected." }
                            busy = false
                        }
                    }) { Text(if (row == null) "Make Chief of Staff" else "Remove") }
                }
            }
            message?.let { Text(it) }
        }
    }, confirmButton = { TextButton(enabled = !busy, onClick = close) { Text("Done") } })
}

/** People in the workspace, for the instructor and Chief of Staff pickers. */
@Composable internal fun rememberRemoteAgentPeople(model: AppModel, workspaceId: String): List<RemoteAgentPerson> {
    val store = model.active?.store ?: return emptyList()
    val members by remember(store, workspaceId) {
        store.liveQuery(ScreenInvalidation.people(workspaceId)) { store.reader.members(workspaceId) }
    }.collectAsState(emptyList())
    return members.filter { it.workspaceId == workspaceId }.map { RemoteAgentPerson(it.actorId, it.npub, if (it.isAgent) "${it.label} (agent)" else it.label) }
}
