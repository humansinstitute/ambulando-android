package studio.otherstuff.ambulando.app

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import studio.otherstuff.ambulando.app.ui.theme.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.ui.chat.ChatTime
import studio.otherstuff.ambulando.app.ui.chat.ChatProfileAvatar
import studio.otherstuff.ambulando.app.ui.nav.LocalAppServices
import studio.otherstuff.ambulando.app.ui.nav.WorkRoute
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.app.ui.work.*
import studio.otherstuff.ambulando.core.chat.refreshDirectory
import studio.otherstuff.ambulando.core.deck.refreshPersonalAgentLaunchers
import studio.otherstuff.ambulando.core.sync.refreshFiles
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.surfaces.*
import studio.otherstuff.ambulando.core.transport.DocRecord
import studio.otherstuff.ambulando.core.transport.obj

// The Docs, Toolbox, Agents and Context lists, drawn as the iPhone's inset-grouped lists (see docs/visual-parity.md).

/** Artefacts: one primary creation entry for documents, whiteboards and HTML, above the shared list. */
@Composable internal fun DocsList(model: AppModel) {
    val w = model.workspace ?: return
    val c = model.connection
    val services = LocalAppServices.current
    val filterKey = listOf(c?.id, w.id, model.context.scopeId, model.context.channelId).joinToString(":")
    var filter by remember(filterKey) { mutableStateOf(model.artefactFilters[filterKey]?.first ?: "") }
    var typeFilter by remember(filterKey) { mutableStateOf(model.artefactFilters[filterKey]?.second ?: "all") }
    SideEffect { model.artefactFilters[filterKey] = filter to typeFilter }
    val files by remember(w.id, model.context) { model.store.liveQuery(ScreenInvalidation.files(w.id)) { model.store.reader.files(w.id, model.context) } }.collectAsState(emptyList())
    LaunchedEffect(c?.id, w.id, model.context) { c?.let { model.sync.refreshFiles(it, w, model.context.scopeId) } }
    val rows by remember(w.id, model.context) { model.store.liveQuery(ScreenInvalidation.docs(w.id)) { model.store.reader.docs(w.id, model.context) } }.collectAsState(null)
    val creating by remember(c?.id, w.id, model.context, model.channels) { model.store.liveQuery({ it.table == StoreTable.WRITES }) {
        if (c == null) emptyList() else model.store.reader.workspaceWrites(c.id, w.id).filter {
            (it.kind == WriteKind.DOC_CREATE || (it.kind == WriteKind.FILE_UPLOAD && it.payloadObject.obj("metadata")?.obj("artefact") != null)) &&
                (model.context.channelId == null || it.string("channel_id") == model.context.channelId) &&
                (model.context.scopeId == null || model.channels.any { row -> row.id == it.string("channel_id") && row.scopeId == model.context.scopeId })
        }
    } }.collectAsState(emptyList())
    val drafts by remember(c?.id, w.id) { model.store.liveQuery({ it.table == StoreTable.DOC_DRAFTS }) {
        if (c == null) emptySet() else model.store.reader.docDraftIds(c.id, w.id)
    } }.collectAsState(emptySet())
    val channelNames = channelLabels(model)
    val actions = rememberWriteActions(model)
    var renaming by remember(filterKey, model.active, services.unlocked) { mutableStateOf<ArtefactEntry?>(null) }
    if (services.unlocked && c != null && !w.accessRemoved) {
        renaming?.let { entry -> RenameArtefactDialog(model, entry) { renaming = null } }
    }
    DocsListContent(w.id, rows, files, creating, drafts, channelNames, actions, filter, { filter = it },
        typeFilter, { typeFilter = it }, true, services.unlocked,
        openDoc = { services.open(WorkRoute.Doc(w.id, it.id)) }, openFile = { services.open(WorkRoute.File(w.id, it.id)) },
        rename = if (services.unlocked && c != null && !w.accessRemoved) ({ renaming = it }) else null,
        filePin = { RecordPin(model, PinRecord.ResourceType.FILE, it.id, enabled = !it.accessRemoved) }, create = {
            CreateArtefact(model) { open, enabled -> IconButton(onClick = open, enabled = enabled, modifier = Modifier.testTag("artefacts.new")) {
                Icon(Icons.Filled.AddCircle, "New artefact", Modifier.size(28.dp), tint = Amb.colors.primary)
            } }
        })
}

/** Both storage backends present documents through this list; the backend supplies the supported creation and row actions. */
@Composable internal fun DocsListContent(preferenceKey: String, rows: List<DocRecord>?, files: List<studio.otherstuff.ambulando.core.transport.FileRecord>,
    creating: List<WriteItem>, drafts: Set<String>, channelNames: Map<String, String>, actions: WriteActions?,
    filter: String, setFilter: (String) -> Unit, typeFilter: String, setTypeFilter: (String) -> Unit,
    includeArtefacts: Boolean, unlocked: Boolean, openDoc: (DocRecord) -> Unit,
    openFile: (studio.otherstuff.ambulando.core.transport.FileRecord) -> Unit = {},
    rename: ((ArtefactEntry) -> Unit)? = null,
    filePin: @Composable (studio.otherstuff.ambulando.core.transport.FileRecord) -> Unit = {}, create: @Composable () -> Unit) {
    val query = filter.trim()
    val visible = rows?.filter { (typeFilter == "all" || typeFilter == "document") && (query.isEmpty() || it.title.contains(query, ignoreCase = true)) } ?: emptyList()
    val artefacts = files.filter { val type = ArtefactType.of(it); type != null && !it.archived && (typeFilter == "all" || type.wire == typeFilter) && (query.isEmpty() || it.displayName.contains(query, true)) }
    GroupedSurface(Modifier.fillMaxSize()) {
        ListHeaderBar {
            FilterField(filter, setFilter, "Search docs and artefacts", Modifier.weight(1f), tag = "docs.filter")
            create()
        }
        if (includeArtefacts) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf("all" to "All", "document" to "Docs", "excalidraw" to "Whiteboards", "html" to "HTML", "system-flow" to "Flows").forEach { (value, label) ->
                androidx.compose.material3.FilterChip(typeFilter == value, { setTypeFilter(value) }, label = { Text(label) }, modifier = Modifier.testTag("artefacts.filter.$value"))
            }
        }
        var sortWire by rememberListPref(ListPrefs.key(preferenceKey, "docs", "sort"), DocSort.UPDATED.wire)
        var groupWire by rememberListPref(ListPrefs.key(preferenceKey, "docs", "group"), DocGroup.NONE.wire)
        val sort = DocSort.from(sortWire)
        val group = DocGroup.from(groupWire)
        val sections = remember(visible, artefacts, sort, group, channelNames) {
            ArtefactListing.sections(visible.map { ArtefactEntry.Document(it) } + artefacts.map { ArtefactEntry.Artefact(it) }, sort, group,
                { channelNames[it] ?: "channel" }, java.time.Instant.now(), java.time.ZoneId.systemDefault())
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ListMenuButton("Sort", DocSort.entries.map { it.wire to it.label }, sort.wire, { sortWire = it }, "docs.sort")
            ListMenuButton("Group", DocGroup.entries.map { it.wire to it.label }, group.wire, { groupWire = it }, "docs.group")
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 24.dp)) {
            groupedSection(null, creating, key = { "creating:${it.id}" }) { item, first, last ->
                GroupedRow(first, last) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(item.string("title") ?: item.string("display_name") ?: "Artefact", fontSize = AmbType.subheadline, fontWeight = FontWeight.SemiBold, color = Amb.colors.foreground)
                        if (actions != null) WriteStatusLine(item, if (item.kind == WriteKind.DOC_CREATE) "New document" else "New artefact", actions)
                    }
                }
            }
            item(key = "creating-gap") { if (creating.isNotEmpty() && visible.isNotEmpty()) Spacer(Modifier.height(12.dp)) }
            sections.forEach { section ->
                groupedSection(section.header, section.entries, key = { it.id }) { entry, first, last ->
                    when (entry) {
                        is ArtefactEntry.Document -> DocRow(entry.doc, channelNames[entry.doc.channelId], entry.doc.id in drafts, first, last, { RenameMenu(entry, rename) }) { openDoc(entry.doc) }
                        is ArtefactEntry.Artefact -> { val file = entry.file
                            GroupedRow(first, last, onClick = { openFile(file) }, chevron = true, tag = "artefacts.row") {
                                Column(Modifier.weight(1f)) {
                                    Text(file.displayName, fontSize = AmbType.subheadline, fontWeight = FontWeight.SemiBold)
                                    Text(listOfNotNull(ArtefactType.of(file)?.label, channelNames[file.channelId]?.let { "#$it" }, ChatTime.label(file.updatedAt).takeIf { it.isNotBlank() }).joinToString(" · "), fontSize = AmbType.caption)
                                    if (file.accessRemoved) AccessRemovedNote()
                                }
                                filePin(file)
                                RenameMenu(entry, rename)
                            }
                        }
                    }
                }
            }
            if (rows != null && visible.isEmpty() && artefacts.isEmpty() && creating.isEmpty()) item(key = "empty") {
                EmptyNote(if (query.isEmpty()) "No artefacts" else "No matches", Icons.Outlined.Description,
                    if (query.isNotEmpty()) "No artefact title contains “$query”." else if (unlocked) "Artefacts in this scope appear here." else "Unlock to load artefacts.")
            }
        }
    }
}

@Composable internal fun DocRow(doc: DocRecord, channel: String?, unsaved: Boolean, first: Boolean, last: Boolean, menu: @Composable () -> Unit = {}, onOpen: () -> Unit) {
    val amb = Amb.colors
    GroupedRow(first, last, onClick = onOpen, chevron = true, tag = "docs.row") {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Description, null, Modifier.size(18.dp), tint = amb.mutedForeground)
                Text(doc.title, fontSize = AmbType.subheadline, fontWeight = FontWeight.SemiBold, color = amb.foreground, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                val caption = listOfNotNull(channel?.let { "#$it" }, ChatTime.label(doc.updatedAt).takeIf { it.isNotBlank() }).joinToString(" · ")
                if (caption.isNotEmpty()) Text(caption, fontSize = AmbType.caption, color = amb.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (unsaved) Row(Modifier.testTag("docs.unsaved"), horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.EditNote, null, Modifier.size(14.dp), tint = amb.warning)
                    Text("Unsaved edits", fontSize = AmbType.caption, color = amb.warning, maxLines = 1)
                }
            }
            if (doc.accessRemoved) AccessRemovedNote()
        }
        menu()
    }
}

/** Queued-write actions for the status lines in the lists (retry, apply mine, discard). */
@Composable internal fun rememberWriteActions(model: AppModel): WriteActions = remember(model) {
    object : WriteActions {
        override fun validationIssue(item: WriteItem) = model.runtimeMap.values.firstOrNull {
            it.connection.id == item.connectionId && it.workspace.id == item.workspaceId
        }?.validationIssue
        override fun retryWrite(item: WriteItem) { model.connection?.let { c -> model.act { model.writes.retry(item.id, c) } } }
        override fun applyMine(item: WriteItem) { model.connection?.let { c -> model.act { model.writes.retry(item.id, c, force = true) } } }
        override fun discardWrite(item: WriteItem) {
            val owner=model.runtimeMap.values.firstOrNull { it.connection.id==item.connectionId && it.workspace.id==item.workspaceId } ?: return
            model.act { owner.writes.discard(item) }
        }
    }
}

/** One workspace-scoped launcher surface; all navigation uses the existing browser or native host. */
@Composable internal fun ConnectedToolbox(model: AppModel) {
    val w = model.workspace ?: return; val c = model.connection ?: return
    val services = LocalAppServices.current
    val rows = rememberShownQuery(model.store, emptyList<PersonalWappRecord>(), c.id, w.id,
        matches = { it.table == StoreTable.ACCESS || it.table == StoreTable.APP_STATE || (it.workspaceId == w.id && it.table == StoreTable.TOOLBOX) }) {
        model.store.reader.personalWapps(c.id, w.id).distinctBy { it.id }
    }
    val active = studio.otherstuff.ambulando.app.ui.shell.LocalEditorActive.current
    AppDiscoveryEffect(active && services.unlocked && !w.accessRemoved, c.id, w.id) { model.sync.refreshToolbox(c, w) }
    val agents = rememberShownQuery(model.store, emptyList<studio.otherstuff.ambulando.core.deck.PersonalAgentLauncher>(), c.id, w.id,
        matches = { it.table == StoreTable.ACCESS || it.table == StoreTable.APP_STATE }) {
        studio.otherstuff.ambulando.core.deck.PersonalAgentLauncher.decodeList(model.store.reader.state(studio.otherstuff.ambulando.core.deck.PersonalAgentLauncher.stateKey(c.id, w.id)))
    }
    val people = rememberShownQuery(model.store, studio.otherstuff.ambulando.core.profiles.PeopleDirectory(), c.id, w.id, matches = ScreenInvalidation.people(w.id)) { model.store.reader.people(c.id, w.id) }
    AppDiscoveryEffect(active && services.unlocked && !w.accessRemoved, c.id, w.id, "agent-launchers") { model.sync.refreshPersonalAgentLaunchers(c, w) }
    var managing by remember(c.id, w.id) { mutableStateOf(false) }
    val enabled = services.unlocked && !w.accessRemoved
    val context = androidx.compose.ui.platform.LocalContext.current
    var legacyScreening by remember { mutableStateOf(LegacyScreeningRoom.enabled(context)) }
    GroupedSurface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Apps", style = androidx.compose.material3.MaterialTheme.typography.headlineMedium, color = Amb.colors.foreground)
            Text("Your web apps and native Napplets", color = Amb.colors.mutedForeground)
            studio.otherstuff.ambulando.app.ui.theme.TextButton(onClick = { managing = !managing }, modifier = Modifier.testTag("apps.manage")) { Text(if (managing) "Done managing apps" else "Manage apps") }
            CompositionLocalProvider(LocalAppsManaging provides managing) {
                GenericApps(model) { fileCards, fileManagement ->
                    NappletRuntimeApps(model) { runtimeCards, runtimeManagement ->
                        AppsGrid {
                            AppsCard("Goals", "Your aims, checkpoints and linked work", "Personal", "apps.goals", enabled, icon = "⚑", onOpen = { services.open(WorkRoute.Goals(w.id)) })
                            AppsCard("Workspace Report", "Your accessible workspace activity", "Napplet", "apps.workspaceReport", enabled, icon = "▤", onOpen = { services.open(WorkRoute.WorkspaceReport(w.id)) })
                            AppsCard("Daily Metrics", "Your private daily tracker", "Napplet", "apps.dailyMetrics", enabled, icon = "◷", onOpen = { services.open(WorkRoute.DailyMetrics(w.id)) })
                            // Pilot users get one entry: the installed napplet. The built-in route stays for validation only.
                            if (legacyScreening) AppsCard("Screening Room (legacy)", "Built-in test route for comparison", "Test", "apps.screeningRoom", enabled, icon = "🎬", onOpen = { services.open(WorkRoute.ScreeningRoom(w.id)) })
                            rows.forEach { app -> key("wapp:${app.id}") {
                                val url = app.safeLaunchURL
                                AppsCard(app.title, app.description, if (url == null) "Unavailable: address must be HTTPS" else "Web app", "toolbox.app", enabled && url != null,
                                    logos = app.logoCandidates, onOpen = { url?.let { services.openUrl(it.toString()) } })
                            } }
                            agents.distinctBy { it.npub }.forEach { agent -> key("agent:${agent.npub}") {
                                val name = people.name(agent.npub)
                                AppsCard(name, "Open your personal agent in the browser", if (agent.safeURL == null) "Unavailable: address must be HTTPS" else "Personal agent", "apps.agent", enabled && agent.safeURL != null,
                                    onOpen = { agent.safeURL?.let { services.openUrl(it.toString()) } })
                            } }
                            runtimeCards()
                            fileCards()
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            fileManagement(); runtimeManagement()
                            if (managing) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                androidx.compose.material3.Switch(legacyScreening, { legacyScreening = it; LegacyScreeningRoom.set(context, it) }, Modifier.testTag("apps.legacyScreening"))
                                Text("Show the legacy built-in Screening Room (test)", color = Amb.colors.foreground)
                            }
                        }
                    }
                }
            }
            Text("Web apps open in the browser; Napplets open here. Manage apps to add or remove Napplets. Add or edit web apps in the web app.", color = Amb.colors.mutedForeground, style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
        }
    }
}

/** Context: a scope picker, then the scope's components as an outline with its linked records (iOS `ContextTreeView`). */
@Composable internal fun ConnectedContext(model: AppModel) {
    val w = model.workspace ?: return
    val amb = Amb.colors
    val s = model.context.scopeId
    if (s == null) {
        GroupedSurface(Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                item(key = "h") { GroupedHeader("Each scope has its own Context Tree. Choose one.") }
                val scopes = model.scopes.filter { !it.accessRemoved }
                scopes.forEachIndexed { index, scope ->
                    item(key = scope.id) {
                        GroupedRow(index == 0, index == scopes.lastIndex, onClick = { model.selectContext(scope.id, null) }, chevron = true, tag = "context.scope") {
                            Icon(Icons.Outlined.AccountTree, null, Modifier.size(20.dp), tint = amb.mutedForeground)
                            Text(scope.name, fontSize = AmbType.body, color = amb.foreground)
                        }
                    }
                }
            }
        }
        return
    }
    val rows by remember(w.id, s) { model.store.liveQuery({ it.workspaceId == w.id }) { model.store.reader.contextTree(w.id, s) } }.collectAsState(null)
    LaunchedEffect(w.id, s) { model.sync.refreshContextTree(model.connection!!, w, s) }
    var filter by remember(s) { mutableStateOf("") }
    val tree = rows?.let { filterContext(it, filter.trim()) } ?: emptyList()
    GroupedSurface(Modifier.fillMaxSize()) {
        ListHeaderBar { FilterField(filter, { filter = it }, "Find component", Modifier.weight(1f), tag = "context.filter"); ContextEditing(model,s) }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (tree.isNotEmpty()) {
                item(key = "tree") { GroupedCard { tree.forEachIndexed { i, node -> ContextBranch(model, node, 0, filter.isNotBlank(), i == tree.lastIndex) } } }
                if(model.active?.freshDocumentBegin==null) item(key = "footer") { GroupedFooter("Creating, renaming, moving and linking components is done in the web app for now.") }
            } else if (rows != null) item(key = "empty") {
                EmptyNote(if (filter.isBlank()) "No components" else "No matches", Icons.Outlined.AccountTree,
                    if (filter.isBlank()) "This scope's Context Tree is empty." else "No component title contains “${filter.trim()}”.")
            }
        }
    }
}

/** Keeps matching components with their ancestors (iOS `filtered`); an empty query keeps everything. */
private fun filterContext(nodes: List<ContextNode>, query: String): List<ContextNode> {
    if (query.isEmpty()) return nodes
    return nodes.mapNotNull { node ->
        val kids = filterContext(node.children, query)
        if (node.component.title.contains(query, ignoreCase = true)) node.copy(children = if (kids.isEmpty()) node.children else kids)
        else if (kids.isNotEmpty()) node.copy(children = kids) else null
    }
}

@Composable private fun ContextBranch(model: AppModel, node: ContextNode, depth: Int, forceOpen: Boolean, last: Boolean) {
    val services = LocalAppServices.current
    val amb = Amb.colors
    var expanded by remember(node.id) { mutableStateOf(false) }
    val references by remember(node.id) { model.store.liveQuery({ it.workspaceId == node.component.workspaceId }) { model.store.reader.contextReferences(node.component.workspaceId, node.id) } }.collectAsState(emptyList())
    Row(
        Modifier.fillMaxWidth().heightIn(min = Amb.touchTarget).testTag("context.node")
            .clickable { expanded = !expanded; if (expanded && !node.accessRemoved) model.act { model.sync.refreshContextReferences(model.connection!!, model.workspace!!, node.component.scopeId, node.id) } }
            .padding(start = (16 + depth * 20).dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(if (node.children.isEmpty()) Icons.Outlined.CropSquare else Icons.Outlined.Layers, null, Modifier.size(20.dp), tint = amb.mutedForeground)
        Text(node.component.title, fontSize = AmbType.body, color = amb.foreground, modifier = Modifier.weight(1f))
        ContextEditing(model,node.component.scopeId,node)
        if (node.children.isNotEmpty() || references.isNotEmpty()) Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, Modifier.size(18.dp), tint = amb.mutedForeground)
    }
    if (node.accessRemoved) AccessRemovedNote(Modifier.padding(start = (46 + depth * 20).dp, bottom = 6.dp))
    if (expanded) references.forEach { ref -> ContextReference(ref, depth + 1) {
        val w = node.component.workspaceId
        when (ref.targetType) {
            ContextReferenceRecord.TargetType.TASK -> ref.targetRecordId?.let { services.open(WorkRoute.Task(w, it)) }
            ContextReferenceRecord.TargetType.DOC -> ref.targetRecordId?.let { services.open(WorkRoute.Doc(w, it)) }
            ContextReferenceRecord.TargetType.FILE -> ref.targetRecordId?.let { services.open(WorkRoute.File(w, it)) }
            ContextReferenceRecord.TargetType.ARTIFACT -> ref.artifact?.takeIf { it.isHTTPS }?.let { services.openUrl(it.latestURL) }
            null -> Unit
        }
    } }
    node.children.forEachIndexed { i, child -> ContextBranch(model, child, depth + 1, forceOpen, last && i == node.children.lastIndex) }
    if (!(last && depth == 0)) androidx.compose.material3.HorizontalDivider(Modifier.padding(start = (46 + depth * 20).dp), thickness = 0.5.dp, color = amb.border)
}

@Composable private fun ContextReference(ref: ContextReferenceRecord, depth: Int, onOpen: () -> Unit) {
    val amb = Amb.colors
    val available = ref.resolution != ContextReferenceRecord.Resolution.UNAVAILABLE
    val icon = when (ref.targetType) {
        ContextReferenceRecord.TargetType.TASK -> Icons.Outlined.Checklist
        ContextReferenceRecord.TargetType.DOC -> Icons.Outlined.Description
        ContextReferenceRecord.TargetType.FILE -> Icons.Outlined.AttachFile
        ContextReferenceRecord.TargetType.ARTIFACT -> Icons.Outlined.Public
        null -> Icons.Outlined.HelpOutline
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = Amb.touchTarget).then(if (available) Modifier.clickable(onClick = onOpen) else Modifier)
            .padding(start = (16 + depth * 20).dp, end = 16.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(if (available) icon else Icons.Outlined.Lock, null, Modifier.size(18.dp), tint = if (available) amb.mutedForeground else amb.border)
        Text(if (available) ref.resolvedTitle ?: "Untitled" else "Not available to you", fontSize = AmbType.subheadline, color = if (available) amb.foreground else amb.mutedForeground)
    }
}

/** Device-local test flag for the pre-napplet Screening Room route; off by default. */
internal object LegacyScreeningRoom {
    private const val PREFS = "napplet-pilot"
    private const val KEY = "legacy_screening_room"
    fun enabled(context: android.content.Context) = context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).getBoolean(KEY, false)
    fun set(context: android.content.Context, value: Boolean) = context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit().putBoolean(KEY, value).apply()
}
