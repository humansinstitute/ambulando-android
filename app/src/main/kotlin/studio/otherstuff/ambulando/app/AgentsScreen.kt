package studio.otherstuff.ambulando.app

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AltRoute
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.app.ui.chat.ChatProfileAvatar
import studio.otherstuff.ambulando.app.ui.chat.ChatTime
import studio.otherstuff.ambulando.app.ui.nav.LocalAppServices
import studio.otherstuff.ambulando.app.ui.nav.WorkRoute
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.app.ui.work.*
import studio.otherstuff.ambulando.core.chat.refreshDirectory
import studio.otherstuff.ambulando.core.deck.PersonalAgentLauncher
import studio.otherstuff.ambulando.core.deck.refreshPersonalAgentLaunchers
import studio.otherstuff.ambulando.core.profiles.PersonDisplay
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.surfaces.*
import studio.otherstuff.ambulando.core.agentconfig.RemoteAgent

/** Source badges shown under an agent's name. */
internal fun AgentEntry.badges() = listOfNotNull("Mine".takeIf { mine }, "Workspace".takeIf { inWorkspace },
    "This device".takeIf { onDevice }, "Autopilot".takeIf { autopilot }, "Edit saved here".takeIf { savedHere }).joinToString(" · ")

/** Android hosts no agents and has no verified local host key, so This device is not offered. */
internal val agentFilters = AgentDirectory.filters(canHost = false)

/** All / Mine / Workspace (and This device on clients that host agents). */
@Composable internal fun AgentFilterChips(filter: AgentFilter, select: (AgentFilter) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        agentFilters.forEach { f ->
            FilterChip(filter == f, { select(f) }, label = { Text(f.label) }, modifier = Modifier.testTag("agents.filter.${f.name.lowercase()}"))
        }
    }
}

/**
 * Agents: one merged list of the account's own agents (verified host bindings) and this workspace's installations and
 * members, with an indicator for edits saved on this device; then workspace activity (iOS `AgentsView`). Everything renders from local
 * state; network refreshes run in the sync scheduler.
 */
@Composable internal fun ConnectedAgents(
    model: AppModel,
    account: AccountAgents?,
    selection: MutableState<String?>,
    agentControl: AgentControlHost? = null,
) {
    val acpScope = rememberCoroutineScope()
    val acpState = agentControl?.controller?.state?.collectAsState()?.value
    var acpEditTarget by remember(agentControl) { mutableStateOf<Pair<studio.otherstuff.ambulando.core.agentcontrol.DecryptedDevice?, studio.otherstuff.ambulando.core.agentcontrol.DecryptedAgent?>?>(null) }
    var acpManageOpen by remember(agentControl) { mutableStateOf(false) }
    var acpActionError by remember(agentControl) { mutableStateOf<String?>(null) }
    val amb = Amb.colors
    fun LazyListScope.controls(query: String) {
        if (agentControl != null && acpState != null) {
            acpActionError?.let { msg ->
                item(key = "acp:action-error") {
                    Text(msg, fontSize = AmbType.footnote, color = amb.warning, modifier = Modifier.padding(horizontal = 32.dp, vertical = 4.dp))
                }
            }
            agentControlSection(
                state = acpState.filteredBy(query),
                onInit = {
                    acpActionError = null
                    acpScope.launch {
                        runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { agentControl.controller.ensureInitialized() } }
                            .onFailure { acpActionError = it.message ?: "Could not initialize encrypted agent control." }
                    }
                },
                onRefresh = {
                    acpActionError = null
                    acpScope.launch { agentControl.refresh(visible = true) }
                },
                onManageDevicesDelegates = { acpManageOpen = true },
                onCreateAgent = { device -> acpEditTarget = device to null },
                onEditAgent = { agent ->
                    val view = (acpState as? studio.otherstuff.ambulando.core.agentcontrol.AgentControlUiState.Ready)?.view
                        ?: (acpState as? studio.otherstuff.ambulando.core.agentcontrol.AgentControlUiState.Unavailable)?.cached
                    val device = view?.devices?.firstOrNull { it.deviceNpub == agent.deviceNpub }
                    acpEditTarget = device to agent
                },
                onApproveAgent = { agent ->
                    acpActionError = null
                    acpScope.launch {
                        runCatching {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                agentControl.controller.approvePendingAgent(
                                    agentId = agent.agentId,
                                    expectedProposalId = agent.desiredSigId,
                                )
                            }
                        }.onFailure { acpActionError = it.message ?: "Approval failed." }
                    }
                },
                onRejectAgent = { agent ->
                    acpActionError = null
                    acpScope.launch {
                        runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { agentControl.controller.rejectPendingAgent(agent.agentId, agent.desiredSigId) } }
                            .onFailure { acpActionError = it.message ?: "Rejection failed." }
                    }
                },
            )
        }
    }
    if (agentControl != null) {
        acpEditTarget?.let { (device, agent) ->
            AgentControlEditorDialog(
                controller = agentControl.controller,
                device = device,
                existing = agent,
                workspaceChoices = agentControl.workspaceChoices(),
                onClose = { acpEditTarget = null },
            )
        }
        val readyView = (acpState as? studio.otherstuff.ambulando.core.agentcontrol.AgentControlUiState.Ready)?.view
            ?: (acpState as? studio.otherstuff.ambulando.core.agentcontrol.AgentControlUiState.Unavailable)?.cached
        if (acpManageOpen && readyView != null) {
            DevicesAndDelegatesDialog(
                controller = agentControl.controller,
                view = readyView,
                onClose = { acpManageOpen = false },
            )
        }
    }
    if (model.workspace == null) {
        var query by rememberSaveable(agentControl) { mutableStateOf("") }
        LazyColumn(Modifier.fillMaxSize()) {
            item { OutlinedTextField(query, { query = it }, label = { Text("Find agent") }) }
            controls(query)
        }
        return
    }
    val w = model.workspace ?: return
    val c = model.connection ?: return
    val store = model.store
    val boundary = model.activeBoundaryId
    val services = LocalAppServices.current
    val ids = model.channels.filter { model.context.scopeId == null || it.scopeId == model.context.scopeId }.filter { model.context.channelId == null || it.id == model.context.channelId }.map { it.id }
    val roster by remember(store, boundary, w.id) {
        store.liveQuery(ScreenInvalidation.people(w.id)) {
            Triple(store.reader.workspaceAgents(w.id), store.reader.members(w.id).filter { it.isAgent },
                store.reader.profiles(c.id).associateBy { it.npub })
        }
    }.collectAsState(null)
    val installations = roster?.first
    val profiles = roster?.third.orEmpty()
    val launchers = rememberShownQuery(store, emptyList<PersonalAgentLauncher>(), c.id, w.id,
        matches = { it.table == StoreTable.ACCESS || it.table == StoreTable.APP_STATE }) {
        PersonalAgentLauncher.decodeList(store.reader.state(PersonalAgentLauncher.stateKey(c.id, w.id)))
    }
    val activity by remember(store, boundary, w.id, ids) {
        store.liveQuery(ScreenInvalidation.agents(w.id)) { store.reader.agentActivities(w.id, ids) }
    }.collectAsState(emptyList())
    LaunchedEffect(boundary, w.id) {
        if (w.accessRemoved) return@LaunchedEffect
        model.sync.refreshDirectory(c, w)
        if (!model.environment.isSample) model.active?.profileSync?.refresh(c, w.id)
    }
    LaunchedEffect(boundary, w.id, ids) { if (!w.accessRemoved) model.sync.refreshAgents(c, w, ids) }
    val editorActive = studio.otherstuff.ambulando.app.ui.shell.LocalEditorActive.current
    AppDiscoveryEffect(editorActive && services.unlocked && !w.accessRemoved, c.id, w.id, "agent-launchers") { model.sync.refreshPersonalAgentLaunchers(c, w) }
    val channelNames = channelLabels(model)
    var activityNow by remember(w.id) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(w.id) { while (true) { kotlinx.coroutines.delay(1000); activityNow = System.currentTimeMillis() } }
    val current = currentAgentProgress(activity, activityNow)
    val live = activity.filter { it.id in current && !it.isTerminal && it.progressStatus(activityNow) != "Stopped responding" }
    val stale = activity.filter { !it.isTerminal && it !in live }
    val recent = activity.filter { it.isTerminal }.take(30)
    val working = live.map { it.agentNpub }.toSet()
    val directory = peopleDirectory(model)
    fun agentPerson(npub: String, label: String? = null) = directory?.person(npub, label) ?: PersonDisplay.unknown(npub)
    val entries = remember(account?.rows, installations, roster?.second, launchers, w.accessRemoved) {
        AgentDirectory.merge(account?.rows.orEmpty(), installations.orEmpty(), roster?.second.orEmpty().map { it.npub to it.label },
            workspaceAvailable = !w.accessRemoved, launchers = launchers.filter { it.safeURL != null }.map { it.npub }.toSet())
    }
    fun title(e: AgentEntry) = if (e.mine) e.name else agentPerson(e.npub, e.installation?.displayName ?: e.memberLabel).name
    fun agentName(npub: String) = entries.firstOrNull { it.npub == npub }?.let(::title) ?: agentPerson(npub).name
    val open: (AgentActivityRecord) -> Unit = { item -> item.threadId?.let { services.open(WorkRoute.Thread(w.id, item.channelId, it)) } }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    var query by rememberSaveable(boundary, w.id) { mutableStateOf("") }
    var filterName by rememberSaveable(boundary, w.id) { mutableStateOf(AgentFilter.ALL.name) }
    val filter = agentFilters.firstOrNull { it.name == filterName } ?: AgentFilter.ALL
    var selected by selection
    val now = rememberNow()
    val entry = entries.firstOrNull { it.id == selected }
    val remote = rememberRemoteAgents(model)
    val remoteSnapshot = rememberRemoteAgentSnapshot(model, remote)
    var remoteForm by remember(boundary, w.id) { mutableStateOf<Pair<RemoteAgent?, RemoteAgentForm>?>(null) }
    var removal by remember(boundary, w.id) { mutableStateOf<String?>(null) }
    val manage = services.unlocked && !w.accessRemoved && !model.environment.isSample && model.active?.canSend == true
    if (manage) removal?.let { target ->
        key(boundary, w.id, target) { AgentRemoval(model, target.ifEmpty { null }, ids, ::agentName) { removal = null } }
    }
    val shown = AgentDirectory.visible(entries, filter, query)
    GroupedSurface(Modifier.fillMaxSize()) {
        PreferencePanes(selected != null, { selected = null }, index = {
            LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(bottom = 24.dp)) {
                item(key = "search") {
                    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(16.dp).testTag("agents.search"),
                        singleLine = true, label = { Text("Find agent") })
                }
                item(key = "filters") { AgentFilterChips(filter) { filterName = it.name } }
                if (filter == AgentFilter.ALL || filter == AgentFilter.MINE) controls(query)
                if (manage) item(key = "agent-removal") {
                    androidx.compose.material3.TextButton(onClick = { removal = "" }) { Text("Remove workspace agents…") }
                }
                item(key = "account-notice") { AccountAgentsNotice(account, acpState, c.origin) }
                item(key = "h:agents") { GroupedHeader(filter.label + " agents") }
                if (!w.accessRemoved) item(key = "agent-connect") { AgentEnrollment(model) }
                if (remote != null && remote.localOwner && remoteSnapshot != null)
                    approvalItems(remoteSnapshot, remote.sync)
                if (remote != null) remoteAgentsSection(remoteSnapshot, remote.localOwner,
                    open = { a -> remoteForm = a to RemoteAgentForm.of(a) },
                    create = { remoteForm = null to RemoteAgentForm() })
                if (shown.isEmpty()) item(key = "agents-empty") {
                    Text(when {
                        installations == null && account?.rows == null -> "Loading…"
                        query.isNotBlank() -> "No matching agents."
                        filter == AgentFilter.MINE -> "No agents linked to your account yet."
                        filter == AgentFilter.WORKSPACE && w.accessRemoved -> "You no longer have access to this workspace."
                        else -> "No agents are installed in this workspace."
                    }, fontSize = AmbType.footnote, color = amb.mutedForeground, modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 8.dp))
                }
                shown.forEachIndexed { index, e ->
                    item(key = e.id) {
                        GroupedRow(index == 0, index == shown.lastIndex, onClick = { selected = e.id }, chevron = true,
                            tag = if (e.mine) "agents.owned" else "agents.row") {
                            ChatProfileAvatar(agentPerson(e.npub, title(e)), "$boundary:${w.id}", profiles[e.npub], openUrl = services.openUrl)
                            val busy = e.npub in working
                            val status = e.owned?.statusLine(now)?.let { if (busy) "$it · Working" else it }
                                ?: if (busy) "Working" else "Status unknown"
                            AgentRowBody(title(e), status, e.badges(), selected == e.id)
                        }
                    }
                }
                if (filter == AgentFilter.ALL || filter == AgentFilter.WORKSPACE) {
                    activityGroup("Working now", live, null, ::agentName, channelNames, open) { it.progressStatus(activityNow) }
                    activityGroup("Not responding", stale, "These agents stopped reporting before finishing.", ::agentName, channelNames, open) {
                        if (it.id !in current) "Earlier · status unconfirmed" else it.progressStatus(activityNow)
                    }
                    activityGroup("Recently finished", recent, null, ::agentName, channelNames, open)
                }
                item(key = "h:unavailable") { GroupedHeader("Not available on this device") }
                item(key = "unavailable") {
                    GroupedRow(first = true, last = true) {
                        Icon(Icons.Outlined.AltRoute, null, Modifier.size(18.dp), tint = amb.mutedForeground)
                        Text("Pipeline runs and session control need their supported runtime interfaces. Agent connections use explicit owner approval over HTTPS or shared FIPS.", fontSize = AmbType.footnote, color = amb.mutedForeground)
                    }
                }
            }
        }) {
            key(selected) {
                if (entry == null) Text(if (roster == null) "Loading…" else "Agent unavailable", Modifier.padding(24.dp))
                else LazyColumn(Modifier.fillMaxSize().testTag("agents.detail"), contentPadding = PaddingValues(bottom = 24.dp)) {
                    val npub = entry.npub
                    item(key = "header") {
                        Row(Modifier.padding(20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            ChatProfileAvatar(agentPerson(npub, title(entry)), "$boundary:${w.id}", profiles[npub], openUrl = services.openUrl)
                            Column {
                                Text(title(entry), style = MaterialTheme.typography.titleLarge)
                                Text(entry.owned?.statusLine(now) ?: if (npub in working) "Working" else "Status unknown", color = amb.primaryText)
                                Text(entry.badges(), color = amb.mutedForeground, fontSize = AmbType.footnote)
                            }
                        }
                    }
                    if (manage && entry.inWorkspace) item(key = "agent-remove") {
                        androidx.compose.material3.TextButton(onClick = { removal = npub }) { Text("Remove from workspace…") }
                    }
                    agentSections(model, entry, launchers.firstOrNull { it.npub == entry.npub }?.safeURL?.toString(), account, ids, activity, live, stale, current, activityNow, ::agentName, channelNames, open)
                }
            }
        }
    }
    val people = rememberRemoteAgentPeople(model, w.id)
    val snap = remoteSnapshot
    val backupTargets = rememberRemoteAgentBackupTargets(model, remote)
    if (remote != null && snap != null) {
        remoteForm?.let { (agent, form) ->
            RemoteAgentEditor(remote, snap, agent, form, people, backupTargets, close = { remoteForm = null },
                copy = { a -> remoteForm = null to RemoteAgentForm.copyOf(a) })
        }
    }
}

/** Shared section order; each appears only with matching authority or capability. */
private fun LazyListScope.agentSections(
    model: AppModel, entry: AgentEntry, launcher: String?, account: AccountAgents?, channels: List<String>,
    activity: List<AgentActivityRecord>, live: List<AgentActivityRecord>, stale: List<AgentActivityRecord>, current: Set<String>, now: Long,
    name: (String) -> String, channelNames: Map<String, String>, open: (AgentActivityRecord) -> Unit,
) = entry.sections().forEach { section ->
    when (section) {
        AgentSection.OVERVIEW -> item(key = "overview") {
            GroupedHeader(section.label)
            AgentRuntimeControls(account, entry.owned, section)
            val owned = entry.owned
            if (owned != null && account != null) {
                key(account, model.workspace?.id, model.workspace?.appNpub, owned.agent) { OwnedAgentOverview(account, owned) }
                key(account, owned.agent) {
                    ManagedAiCreditSettings(model, account.ownerNpub, agentControls = { AgentSpendingControls(account, owned) })
                }
            } else GroupedRow(true, true) { Text("Mention this agent in a shared channel.") }
        }
        AgentSection.ACCESS -> item(key = "access") {
            GroupedHeader(section.label)
            val w = model.workspace
            val candidates = if (w != null && !w.accessRemoved && entry.owned?.managementWorkspace == w.id)
                rememberRemoteAgentPeople(model, w.id) else emptyList()
            val destination = w?.takeIf { !it.accessRemoved && it.appNpub == entry.owned?.managementApp }
            key(account, entry.owned?.agent, destination?.id) {
                val labels = model.entries.filter {
                    it.enabled && !it.workspace.accessRemoved && it.connection.id == model.connection?.id &&
                        it.workspace.appNpub == entry.owned?.managementApp
                }.associate { it.workspace.id to it.workspace.label }
                AgentRuntimeControls(account, entry.owned, section, candidates, destination?.id, destination?.label, labels, model)
            }
            if (entry.owned != null) GroupedRow(true, !entry.inWorkspace) {
                Text("Owned by your account. Profile edits apply through its verified host.")
            }
            val installation = entry.installation
            if (installation != null && model.active?.freshDocumentBegin != null) GroupedRow(entry.owned == null, true) {
                Text("Allow inbox updates", Modifier.weight(1f))
                AgentInboxPermission(model, installation, channels)
            } else if (entry.inWorkspace) GroupedRow(entry.owned == null, true) {
                Text((if (installation == null) "Workspace member · " else "Workspace agent · ") + (w?.label ?: ""))
            }
        }
        AgentSection.ACTIVITY -> {
            val mine = activity.filter { it.agentNpub == entry.npub }
            item(key = "activity") {
                GroupedHeader(section.label)
                AgentRuntimeControls(account, entry.owned, section)
                if (mine.isEmpty()) GroupedRow(true, true) { Text("No recent activity in this scope.") }
            }
            activityGroup("Working now", live.filter { it.agentNpub == entry.npub }, null, name, channelNames, open) { it.progressStatus(now) }
            activityGroup("Not responding", stale.filter { it.agentNpub == entry.npub }, "These agents stopped reporting before finishing.", name, channelNames, open) {
                if (it.id !in current) "Earlier · status unconfirmed" else it.progressStatus(now)
            }
            activityGroup("Recently finished", mine.filter { it.isTerminal }.take(30), null, name, channelNames, open)
        }
        AgentSection.AUTOPILOT -> item(key = "autopilot") {
            GroupedHeader(section.label)
            val services = LocalAppServices.current
            val caps = entry.installation?.capabilities.orEmpty()
            if (caps.isNotEmpty()) GroupedRow(true, launcher == null) { Text(caps.joinToString(" · ")) }
            if (launcher != null) GroupedRow(caps.isEmpty(), true, onClick = { services.openUrl(launcher) }, chevron = true, tag = "agents.autopilot") {
                Text("Open in Autopilot")
            }
        }
        AgentSection.ADVANCED -> item(key = "advanced") {
            var expanded by remember { mutableStateOf(false) }
            GroupedHeader(section.label)
            AgentRuntimeControls(account, entry.owned, section)
            GroupedRow(true, true, onClick = { expanded = !expanded }, tag = "agents.advanced") {
                Text(if (expanded) entry.npub else "Show public key and hosts")
            }
            if (expanded) entry.owned?.let { OwnedAgentAdvanced(it) }
        }
    }
}

internal fun LazyListScope.activityGroup(
    header: String, items: List<AgentActivityRecord>, footer: String?, name: (String) -> String, channels: Map<String, String>, open: (AgentActivityRecord) -> Unit,
    status: (AgentActivityRecord) -> String = ::activityState,
) = groupedSection(header, items, key = { "activity:$header:${it.id}" }, footer = footer?.takeIf { items.isNotEmpty() }) { item, first, last ->
    val amb = Amb.colors
    GroupedRow(first, last, onClick = if (item.threadId != null) ({ open(item) }) else null, tag = "agents.activity") {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(name(item.agentNpub), fontSize = AmbType.subheadline, fontWeight = FontWeight.SemiBold, color = amb.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = true))
                Text(ChatTime.label(item.updatedAt), fontSize = AmbType.caption, color = amb.mutedForeground, maxLines = 1)
            }
            Text(status(item), fontSize = AmbType.caption, fontWeight = FontWeight.SemiBold, color = activityColor(item))
            Text(item.label ?: item.summary ?: "Agent activity", fontSize = AmbType.footnote, color = amb.foreground, maxLines = 3, overflow = TextOverflow.Ellipsis)
            Text("#" + (channels[item.channelId] ?: "channel"), fontSize = AmbType.caption, color = amb.mutedForeground)
        }
    }
}

private fun activityState(item: AgentActivityRecord): String =
    if (item.state == "queued" && item.queuePosition != null) "Queued #${item.queuePosition}"
    else item.state.replace('_', ' ').replaceFirstChar { it.uppercase() }

@Composable private fun activityColor(item: AgentActivityRecord): Color = when (item.state) {
    "failed", "cancelled" -> Amb.colors.warning
    "completed" -> Amb.colors.mutedForeground
    else -> Amb.colors.primaryText
}
