package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.core.management.*
import studio.otherstuff.ambulando.core.store.directoryMembers
import studio.otherstuff.ambulando.core.store.StoreTable
import studio.otherstuff.ambulando.core.store.liveQuery
import studio.otherstuff.ambulando.core.sync.SyncPriority

/** Where Manage Workspace opens and, when named, which workspace it must be for (it waits until that one is in front). */
internal data class ManagementTarget(val route: AdminRoute, val boundaryId: String? = null, val manageId: String? = null)

/**
 * Manage Workspace for the workspace in front. The administration session is bound to that exact boundary (Tower origin,
 * signer, application and workspace): it is closed when this screen leaves, and a screen opened for one workspace never
 * reports into another.
 */
@Composable internal fun WorkspaceManagement(
    model: AppModel,
    target: ManagementTarget = ManagementTarget(AdminRoute.Home),
    openChiefOfStaffTopics: () -> Unit = {},
    done: () -> Unit,
) {
    // This route replaces the shell. Own and consume safe/IME insets once for every management page.
    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
        WorkspaceManagementContent(model, target, openChiefOfStaffTopics, done)
    }
}

@Composable private fun WorkspaceManagementContent(
    model: AppModel,
    target: ManagementTarget,
    openChiefOfStaffTopics: () -> Unit,
    done: () -> Unit,
) {
    val initial = target.route
    // Opened for a named workspace that is still being brought to the front: nothing is bound until it is the one in front.
    if (target.boundaryId != null && model.activeBoundaryId != target.boundaryId) {
        Column(Modifier.fillMaxSize().padding(16.dp).testTag("admin.opening")) {
            TextButton(onClick = done, modifier = Modifier.testTag("admin.back")) { Text("Back") }
            Text("Opening the workspace…")
        }
        return
    }
    val runtime = model.active ?: return
    val w = model.workspace ?: return
    val boundaryId = runtime.boundary.id
    val scope = rememberCoroutineScope()
    val session = remember(boundaryId) { AdministrationSession(runtime.administrator { model.activeBoundaryId == boundaryId }, w.label, { model.activeBoundaryId }, scope) }
    val directory = peopleDirectory(model)
    SideEffect { session.people = directory }
    DisposableEffect(session) { onDispose { session.close() } }
    // Everything below (navigation stack, forms, remembered managers) belongs to this boundary and is rebuilt for another one.
    androidx.compose.runtime.key(boundaryId) {
        AdministrationHost(
            session = session, workspace = w, scopes = model.scopes, channels = model.channels, done = done, initial = initial,
            scopeChannelContent = { back, openChannelAccess, openScopeAccess -> ScopeChannelManagement(model, session, target.manageId, back, openChannelAccess, openScopeAccess) },
            chiefOfStaffContent = { back -> ChiefOfStaffAdminPage(model, session, w, openTopics = { done(); openChiefOfStaffTopics() }, back = back) },
            nstackSchemaContent = { back -> NStackSchemaPage(model, session, w, back) },
        )
    }
}

/** Explicit online scope and channel management; Tower decides the actor's authority. */
@Composable private fun ScopeChannelManagement(model: AppModel, session: AdministrationSession, manageId: String?, done: () -> Unit, openChannelAccess: (String) -> Unit, openScopeAccess: (String) -> Unit) {
    androidx.activity.compose.BackHandler(onBack = done)
    val c = model.connection ?: return; val w = model.workspace ?: return
    val manager = remember(model, model.activeBoundaryId) { ScopeChannelManager(model.store, model.identity, model.workspaceTransport, model.active?.appData) }
    var name by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var participant by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<(() -> Unit)?>(null) }
    val scope = model.scopes.firstOrNull { it.id == model.context.scopeId }
    val channel = model.channels.firstOrNull { it.id == model.context.channelId }
    var working by remember { mutableStateOf(false) }
    var showSetup by remember { mutableStateOf(false) }
    if (showSetup) { ScopeSetupPage(model) { showSetup = false }; return }
    // Explicit audience for a new channel: nothing is chosen for the person, and an empty selection leaves the creator alone.
    val shares = remember(w.id, scope?.id) { mutableStateMapOf<String, String>() }
    val people by remember(model.store, w.id) { model.store.liveQuery({ it.table == StoreTable.ACCESS || it.table == StoreTable.PROFILES || (it.table == StoreTable.MEMBERS && it.workspaceId == w.id) }) { model.store.reader.directoryMembers(w.id) } }.collectAsState(emptyList())
    val groups = if (session.listState[AdministrationList.GROUPS] == ListRefresh.Fresh)
        session.displayRows(AdministrationList.GROUPS) else emptyList()
    var picking by remember { mutableStateOf(false) }
    var reviewing by remember(scope?.id) { mutableStateOf(false) }
    var details by remember { mutableStateOf(false) }
    var instructions by remember { mutableStateOf(false) }
    var dmSearch by remember { mutableStateOf(false) }
    // What the member may do (`GET /me`). Controls the web would hide are hidden; if it cannot be read, everything is
    // offered and Tower still decides each write.
    var membership by remember(w.id) { mutableStateOf<studio.otherstuff.ambulando.core.management.WorkspaceMembership?>(null) }
    var membershipKnown by remember(w.id) { mutableStateOf(false) }
    LaunchedEffect(w.id) { try { membership = model.engine.perform("manage:me:${w.id}", SyncPriority.USER) { manager.membership(c, w) }; membershipKnown = true } catch (_: Exception) { membershipKnown = false } }
    val permissions = studio.otherstuff.ambulando.core.management.ManagementPermissions
    val mayCreateScope = !membershipKnown || permissions.canCreateScope(membership)
    val dmScope = scope != null && studio.otherstuff.ambulando.core.context.SidebarNavigation.isDirectMessageScope(
        studio.otherstuff.ambulando.core.context.NavScope(scope.id, scope.name, scope.kind))
    val mayCreateChannel = scope?.let { !membershipKnown || permissions.canCreateChannel(it, membership) } ?: false
    val mayManageScope = scope?.let { !membershipKnown || permissions.canManage(it, membership) } ?: false
    val mayManageChannel = channel?.let { ch -> membershipKnown && permissions.canManage(ch, membership, studio.otherstuff.ambulando.core.context.SidebarNavigation.isDirectMessageChannel(
        studio.otherstuff.ambulando.core.context.NavChannel(ch.id, ch.scopeId, ch.name, ch.kind, ch.position, ch.raw))) } ?: false
    fun run(block: suspend () -> Unit) {
        working = true
        model.act { try { model.engine.perform("manage:${w.id}", SyncPriority.USER) { block() } } finally { working = false } }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).testTag("admin.scopesPage"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TextButton(onClick = done, modifier = Modifier.testTag("admin.back")) { Text("Back") }
        if (manageId != null && channel?.id != manageId) {
            Text("Channel unavailable. Reopen from the channel.")
            return@Column
        }
        Text(if (manageId != null) "Manage channel" else "Scopes & Channels", style = MaterialTheme.typography.titleLarge)
        Text(w.label + " · " + (scope?.name ?: "Home"), style = MaterialTheme.typography.labelLarge)
        if (manageId == null) {
            OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
            if (scope != null && !scope.accessRemoved && mayCreateChannel && !dmScope) {
                Text("Who has access?", style = MaterialTheme.typography.titleMedium)
                Text("You · Manage")
                if (shares.isEmpty()) Text("Private to you")
                val freshPeople = if (session.listState[AdministrationList.MEMBERS] == ListRefresh.Fresh)
                    session.displayRows(AdministrationList.MEMBERS).filter { it.id != membership?.actorId && it.fields["npub"] != c.signerNpub }
                        .map { it.option(false, "actor:" + it.id.lowercase()) } else null
                val options = (freshPeople ?: people.filter { it.actorId != membership?.actorId && it.npub != c.signerNpub }
                    .map { it.option("actor:" + it.actorId.lowercase()) }) + groups.map { it.option(true, "group:" + it.id.lowercase()) }
                val byKey = options.associateBy { it.id }
                shares.toMap().forEach { (id, level) ->
                    key(id) {
                        Text(byKey[id]?.let { it.title + " · " + it.detail } ?: "Recipient unavailable")
                        AccessLevel(level) { shares[id] = it }
                        TextButton(onClick = { shares.remove(id) }) { Text("Remove from draft") }
                    }
                }
                TextButton(onClick = { picking = true }, modifier = Modifier.testTag("management.add")) { Text("Add a person, agent or group") }
                if (picking) IdentitySearch("Who has access?", options.filterNot { it.id in shares }, { picking = false }) {
                    shares[it] = "view"
                    picking = false
                }
                ListStatus(session, AdministrationList.MEMBERS, "members", "management.members")
                ListStatus(session, AdministrationList.GROUPS, "groups", "management.groups")
                TextButton(onClick = { session.refresh(AdministrationList.MEMBERS, AdministrationList.GROUPS) }) { Text("Refresh directory") }
                TextButton(onClick = { details = !details }) { Text("Description") }
                if (details) OutlinedTextField(description, { description = it }, label = { Text("Description") })
                TextButton(onClick = { instructions = !instructions }) { Text("Agent instructions") }
                if (instructions) OutlinedTextField(prompt, { prompt = it }, label = { Text("Agent instructions") })
                TextButton(enabled = !working && name.isNotBlank() && shares.keys.all { it in byKey },
                    onClick = { reviewing = true }, modifier = Modifier.testTag("management.createChannel")) { Text("Create channel in ${scope.name}") }
                if (reviewing) {
                    val requested = shares.toMap()
                    ReviewAccess("Create #$name in ${scope.name}?", if (requested.isEmpty()) "Private to you" else
                        requested.entries.joinToString("\n") { (id, level) -> "${byKey[id]?.title} · $level" } +
                            if ("manage" in requested.values) "\nManagers can share this channel." else "",
                        "create", inspect = {
                            val me = session.admin.membership()
                            check(permissions.canCreateChannel(scope, me))
                            if (requested.keys.any { it.startsWith("actor:") }) {
                                check(session.admin.refresh(AdministrationList.MEMBERS) == ListRefresh.Fresh)
                                val actors = session.admin.cached(AdministrationList.MEMBERS).map { "actor:" + it.id.lowercase() }.toSet()
                                check(requested.keys.filter { it.startsWith("actor:") }.all { it in actors && it != "actor:" + me.actorId })
                            }
                            val directory = if (requested.keys.any { it.startsWith("group:") }) {
                                check(session.admin.refresh(AdministrationList.GROUPS) == ListRefresh.Fresh)
                                session.admin.cached(AdministrationList.GROUPS)
                            } else emptyList()
                            check(requested.keys.all { id -> id in byKey && (!id.startsWith("group:") || directory.any { "group:" + it.id == id }) })
                            AccessEvidence(directory, emptyMap(), directory.filter { "group:" + it.id in requested }.map { it.title + " · group" }, me)
                        }, dismiss = { reviewing = false }) {
                        reviewing = false
                        val grants = requested.map { (id, level) -> InitialChannelGrant(id.substringBefore(':'), id.substringAfter(':'), level) }
                        val title = name.trim()
                        val about = description
                        val agent = prompt
                        run {
                            if (title.lowercase() in manager.setupChannelNames(c, w, scope.id))
                                throw ManagementError.Duplicate("#$title already exists. Open its access settings to check the saved grants.")
                            if (!session.isCurrent) throw AdministrationSuperseded()
                            manager.createChannel(c, w, scope.id, title, about, agent, grants)
                            name = ""; shares.clear(); description = ""; prompt = ""
                        }
                    }
                }
            } else OutlinedTextField(description, { description = it }, label = { Text("Description") })
            if (mayCreateScope) TextButton(enabled = !working && name.isNotBlank(), onClick = { run { manager.createScope(c, w, name, description); name = "" } }) { Text("Create scope") }
            if (mayCreateScope) TextButton(enabled = !working, onClick = { showSetup = true }, modifier = Modifier.testTag("admin.scopeSetup.open")) { Text("New scope with starting channels") }
            if (membershipKnown && !mayCreateScope && !mayManageScope && !mayCreateChannel && !mayManageChannel) Text("Your role does not allow management changes here.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("management.noAuthority"))
            if (scope != null && !scope.accessRemoved) {
                if (dmScope) {
                    TextButton(onClick = { dmSearch = true }) { Text("Find a participant") }
                    if (dmSearch) IdentitySearch("Direct message", people.filter { it.npub != c.signerNpub }.map { it.option() }, { dmSearch = false }) {
                        participant = it
                        dmSearch = false
                    }
                    OutlinedTextField(participant, { participant = it.trim() }, label = { Text("Participant npub") })
                    TextButton(enabled = !working && studio.otherstuff.ambulando.core.nostr.NostrKeys.isValidNpub(participant), onClick = { run { manager.createDirectMessage(c, w, scope.id, participant) } }) { Text("Create direct message") }
                }
                if (mayManageScope) TextButton(enabled = !working && name.isNotBlank(), onClick = { run { manager.updateScope(c, w, scope.id, name, description) } }) { Text("Update scope") }
                if (mayManageScope) HierarchyMoveButton(model,scope.id,scope.name,true)
                if (mayManageScope) TextButton(enabled = !working, onClick = { confirm = { run { manager.archiveScope(c, w, scope.id) } } }) { Text("Archive scope") }
                // Reordering is personal (each member orders their own sidebar), so it needs no management authority.
                TextButton(enabled = !working, onClick = { run { manager.saveScopeOrder(c, w, listOf(scope.id) + model.scopes.filter { it.id != scope.id }.map { it.id }) } }) { Text("Move scope to top") }
                // Scope roles are decided by the exact scope's own authority, which the access page reads fresh.
                TextButton(onClick = { openScopeAccess(scope.id) }, modifier = Modifier.testTag("management.scopeAccess")) { Text("Scope access") }
            }
        }
        if (channel != null && !channel.accessRemoved) {
            Text("General · #${channel.name}", style = MaterialTheme.typography.titleMedium)
            Text(channel.channelDescription ?: "No description")
            if (mayManageChannel) {
                var renamed by remember(channel.id, channel.name) { mutableStateOf(channel.name) }
                OutlinedTextField(renamed, { renamed = it }, label = { Text("Channel name") })
                TextButton(enabled = !working && renamed.isNotBlank() && renamed != channel.name,
                    onClick = { run { manager.renameChannel(c, w, channel.id, renamed) } }) { Text("Rename channel") }
            }
            TextButton(onClick = { openChannelAccess(channel.id) }, modifier = Modifier.testTag("management.channelAccess")) { Text("Channel access") }
            if (mayManageChannel) {
                Text("Agents", style = MaterialTheme.typography.titleMedium)
                var context by remember(channel.id, channel.contextPrompt) { mutableStateOf(channel.contextPrompt) }
                OutlinedTextField(context, { context = it }, label = { Text("Agent instructions") })
                Text("Saving enables agent chat after a mention.")
                TextButton(enabled = !working, onClick = { run { manager.saveContextPrompt(c, w, channel, context) } }) { Text("Save context prompt") }
                Text("Advanced", style = MaterialTheme.typography.titleMedium)
                HierarchyMoveButton(model,channel.id,channel.name,false)
                TextButton(enabled = !working, onClick = { confirm = { run { manager.archiveChannel(c, w, channel) } } }) { Text("Archive channel") }
                TextButton(enabled = !working, onClick = { run { manager.moveChannel(c, w, channel, 0) } }) { Text("Move channel to top") }
            }
        }
        model.notice?.let { Text(it) }
    }
    confirm?.let { action -> AlertDialog(onDismissRequest = { confirm = null }, title = { Text("Archive this item?") }, text = { Text("Tower will update visibility. Previously downloaded history stays on this device.") }, confirmButton = { TextButton(onClick = { confirm = null; action() }) { Text("Archive") } }, dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } }) }
}
