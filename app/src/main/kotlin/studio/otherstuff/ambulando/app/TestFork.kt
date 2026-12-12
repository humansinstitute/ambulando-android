package studio.otherstuff.ambulando.app

import studio.otherstuff.ambulando.app.ui.shell.*
import studio.otherstuff.ambulando.core.store.state
import studio.otherstuff.ambulando.core.store.setState
import studio.otherstuff.ambulando.core.store.connections
import studio.otherstuff.ambulando.core.context.NavChannel
import studio.otherstuff.ambulando.app.ui.nav.WorkRoute
import androidx.compose.foundation.clickable
import studio.otherstuff.ambulando.app.ui.chat.*
import studio.otherstuff.ambulando.app.ui.tasks.*
import studio.otherstuff.ambulando.core.transport.TaskRecord
import studio.otherstuff.ambulando.core.transport.DocRecord
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import studio.otherstuff.ambulando.app.web.EditorWebHost
import studio.otherstuff.ambulando.core.docs.DocumentBody

import androidx.compose.ui.unit.dp
import java.io.File
import okhttp3.HttpUrl.Companion.toHttpUrl
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.TowerError
import kotlinx.coroutines.*
import studio.otherstuff.ambulando.app.security.*
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.e1.*
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.transport.ChannelRecord

// Public routing for the isolated pilot. The application npub is the web pilot's namespace.
internal const val E1_ORIGIN = "https://mild-jam-gate.rick.runwingman.com"
private const val APP = "npub1dkpn5rdxj54ns7jnml8yqrhwu43z6q8qmazr66zl0s0c9jz3638s9ujwwg"

/** Ordinary onboarding must never connect directly to the encrypted pilot. */
internal class OrdinaryForkTransport(private val delegate: HttpTransport) : HttpTransport {
    override suspend fun send(request: HttpRequest): studio.otherstuff.ambulando.core.transport.HttpResponse {
        if (request.url.startsWith("https:", true) &&
            request.url.toHttpUrl().host.trimEnd('.') == E1_ORIGIN.toHttpUrl().host) throw TowerError.UnsafePath
        return delegate.send(request)
    }
}

internal class EncryptedWorkspaceSelection(
    val session: E1Pilot,
    val available: Boolean,
    val active: Boolean,
    val chooser: Boolean,
    val setChooser: (Boolean) -> Unit,
    val select: (Boolean) -> Unit,
    val join: suspend (String) -> Unit,
) {
    fun open() { setChooser(false); select(true) }
}
internal val LocalEncryptedWorkspace = staticCompositionLocalOf<EncryptedWorkspaceSelection?> { null }

@Composable internal fun ProvideEncryptedWorkspace(model: AppModel, transport: HttpTransport?, content: @Composable () -> Unit) {
    val identity = model.identityState as? IdentityState.Unlocked
    if (identity == null || model.environment.isSample) { content(); return }
    key(identity.npub) {
        val session = remember { pilot(model, identity.npub, transport ?: studio.otherstuff.ambulando.core.transport.OkHttpTransport()) }
        val scope = rememberCoroutineScope()
        val selectionKey = "e1.selected:${identity.npub}:$E1_ORIGIN:$APP"
        var available by remember { mutableStateOf(false) }
        var selected by remember { mutableStateOf(false) }
        var chooser by remember { mutableStateOf(false) }
        var ready by remember { mutableStateOf(false) }
        var restoreError by remember { mutableStateOf(false) }
        var retry by remember { mutableIntStateOf(0) }
        fun select(value: Boolean) {
            selected = value
            scope.launch { model.catalog.writer.setState(selectionKey, value.toString()) }
        }
        DisposableEffect(session) { onDispose { session.close() } }
        LaunchedEffect(session, retry) {
            try {
                available = session.resume()
                selected = available && (model.catalog.reader.state(selectionKey)?.toBooleanStrictOrNull()
                    ?: model.catalog.reader.connections().none { it.signerNpub == identity.npub })
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { restoreError = true }
            finally { ready = true }
        }
        val selection = EncryptedWorkspaceSelection(session, available, selected, chooser, { chooser = it }, ::select) { link ->
            check(ready && !available && !restoreError)
            session.join(link)
            available = true
            select(true)
            chooser = false
        }
        CompositionLocalProvider(LocalEncryptedWorkspace provides selection) {
            if (restoreError) Column(Modifier.fillMaxSize()) {
                TextButton(onClick = { restoreError = false; retry++ }) { Text("Couldn’t unlock your encrypted workspace. Retry") }
                content()
            } else content()
        }
    }
}

internal fun pilot(model: AppModel, npub: String, transport: HttpTransport = studio.otherstuff.ambulando.core.transport.OkHttpTransport()): E1Pilot {
    val actor = requireNotNull(NostrKeys.publicKeyHex(npub))
    val directory = File(model.environment.baseDir, "E1/$actor")
    val alias = "ambulando.testfork.e1.$actor"
    val vault = object : PilotVault {
        private val sealed by lazy {
            SealedFile(File(directory, "workspace.sealed"), KeystoreBox(alias, true), "$alias|$E1_ORIGIN|$APP")
        }
        override fun read() = sealed.read()
        override fun write(bytes: ByteArray) = sealed.write(bytes)
    }
    return E1Pilot(model.identity, actor, E1_ORIGIN, APP, vault, directory, transport)
}

@Composable internal fun EncryptedWorkspace(model: AppModel, session: E1Pilot, openOrdinary: (WorkspaceEntry) -> Unit, exit: () -> Unit) {
    val window = (LocalView.current.context as? android.app.Activity)?.window
    DisposableEffect(session) {
        val wasSecure = window?.attributes?.flags?.and(WindowManager.LayoutParams.FLAG_SECURE) != 0
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            if (!wasSecure) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
    var status by remember { mutableStateOf("") }
    var channels by remember { mutableStateOf(emptyList<ChannelRecord>()) }
    var names by remember { mutableStateOf(emptyMap<String, String>()) }
    var collapsed by remember { mutableStateOf(emptySet<String>()) }
    var channel by remember { mutableStateOf<ChannelRecord?>(null) }
    val stacks = remember { SectionStacks() }
    var section by remember { mutableStateOf(PilotSection.Chat) }
    val sections = listOf(AppSection.CHAT, AppSection.TASKS, AppSection.DOCS)
    val current = sections[section.ordinal]
    val route = stacks.of(current).lastOrNull()
    val thread = (route as? WorkRoute.Thread)?.threadId
    var rows by remember(channel?.id, section, thread) { mutableStateOf(emptyList<PilotItem>()) }
    var refresh by remember { mutableIntStateOf(0) }
    var queued by remember { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf(false) }
    val opened = remember { mutableStateMapOf<WorkRoute, PilotItem>() }
    val original = route?.let(opened::get)

    val context = LocalContext.current
    val networkScope = rememberCoroutineScope()
    androidx.lifecycle.compose.LifecycleStartEffect(session) {
        val network = NetworkReturn(context, networkScope) { refresh++ }
        network.start()
        onStopOrDispose { network.stop() }
    }

    LaunchedEffect(session, refresh) {
        fun select(list: List<ChannelRecord>) {
            names = session.scopeNames
            channels = list
            if (channel != null && list.none { it.id == channel?.id }) {
                editing = false
                opened.clear()
                stacks.clearAll()
            }
            channel = list.find { it.id == channel?.id } ?: list.firstOrNull()
        }
        try {
            queued = session.pending()
            if (channels.isEmpty()) select(session.channels(true))
            select(session.channels(false))
            if (queued > 0) {
                session.flush()
                queued = session.pending()
                status = ""
                refresh++
            }
        } catch (e: CancellationException) { throw e }
        catch (e: TowerError.Http) {
            status = when (e.status) {
                401, 403 -> "The server denied access. Pending encrypted edits remain on this device."
                409 -> "The server rejected the saved revision. Your encrypted edit is still queued."
                else -> "Sync paused. Retry to check the connection."
            }
            if (session.channels(true).isEmpty()) { channels = emptyList(); channel = null; rows = emptyList(); editing = false; opened.clear(); stacks.clearAll() }
        }
        catch (_: Exception) { status = "Sync paused. Cached content and pending edits remain on this device." }
    }
    LaunchedEffect(channel, section, thread, refresh) {
        val selected = channel ?: return@LaunchedEffect
        try {
            val local = session.read(selected, section, true, thread)
            rows = local
            session.catchUp()
            val fresh = session.read(selected, section, false, thread)
            rows = fresh
        } catch (e: CancellationException) { throw e }
        catch (e: TowerError.Http) {
            if (e.status in listOf(401, 403, 404)) {
                rows = emptyList(); editing = false; opened.clear(); stacks.clearAll()
                status = "You no longer have access to this content."
            } else status = "Couldn’t refresh this section. Cached content is available."
        }
        catch (_: Exception) { status = "Couldn’t verify the latest content. Showing available local data." }
    }

    var sidebar by remember { mutableStateOf(false) }
    var viewLocked by remember { mutableStateOf(false) }
    val actions = object : ShellNavigation {
        override fun select(sectionId: AppSection) {
            val next = PilotSection.entries[sections.indexOf(sectionId)]
            if (next != section) {
                section = next
                rows = emptyList()
                editing = false
            }
        }
        override fun reselect(section: AppSection) { stacks.popToRoot(section); editing = false }
        override fun openSidebar() { sidebar = true }
        override fun closeSidebar() { sidebar = false }
        override fun chooseHome() { exit() }
        override fun toggleViewLock() { viewLocked = !viewLocked }

    }
    fun closeThread() { rows = emptyList(); stacks.pop(AppSection.CHAT) }
    val chrome = ShellChromeState(current, sections, "Encrypted workspace", names[channel?.scopeId], channel?.name,
        false, viewLocked, false, 0, null, false, false, sidebar, syncError = status.ifEmpty { null },
        navigationContext = channel?.id, workspaceTools = {
            TextButton(onClick = { status = ""; refresh++ }) { Text(if (queued > 0) "Retry ($queued)" else "Refresh") }
            TextButton(onClick = { model.lock() }) { Text("Lock") }
        })
    val content: @Composable (AppSection) -> Unit = { active ->
        if (active == current) Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 12.dp)) {
            val selected = channel
            if ((editing || route is WorkRoute.Doc) && selected != null) {
                fun closeEditor() {
                    if (route is WorkRoute.Doc) { opened.remove(route); stacks.pop(current) }
                    editing = false
                }
                BackHandler { closeEditor() }
                EncryptedEditor(section, original, ::closeEditor) { title, text, snapshot ->
                    session.enqueue(selected, section, title, text, original, thread, snapshot)
                    queued = session.pending()
                    closeEditor()
                    status = ""
                    refresh++
                }
            } else if (section == PilotSection.Documents && selected != null) {
                var filter by remember(selected.id) { mutableStateOf("") }
                val docs = remember(rows, selected) { rows.map { item ->
                    DocRecord(selected.workspaceId, item.id, selected.scopeId, selected.id, null, item.title, null,
                        rowVersion = item.version.toLongOrNull() ?: 0, createdAt = "", updatedAt = item.updatedAt)
                } }
                DocsListContent("e1/$APP/${model.identityState?.npub}/${selected.workspaceId}", docs, emptyList(), emptyList(), emptySet(),
                    mapOf(selected.id to selected.name), null, filter, { filter = it }, "document", {}, false, true,
                    openDoc = { doc -> val destination = WorkRoute.Doc(selected.workspaceId, doc.id)
                        opened[destination] = rows.single { it.id == doc.id }
                        stacks.push(current, destination) },
                    create = { TextButton(onClick = { editing = true }) { Text("New document") } })
            } else if (section == PilotSection.Tasks && selected != null) {
                val tasks = remember(rows, selected) { rows.map { item ->
                    val record = TaskRecord(selected.workspaceId, item.id, selected.scopeId, selected.id,
                        title = item.title, description = item.body, state = item.state, priority = item.priority,
                        assignedToNpub = null, rowVersion = item.version.toLongOrNull() ?: 0, createdAt = "", updatedAt = item.updatedAt)
                    TaskRow.of(record, emptyList())
                } }
                val scope = studio.otherstuff.ambulando.app.ui.nav.ScreenScope(E1_ORIGIN, selected.workspaceId, APP,
                    requireNotNull(model.identityState?.npub), selected.scopeId, selected.id)
                if (route is WorkRoute.Task) {
                    val detail = tasks.firstOrNull { it.id == route.taskId }
                    TaskDetailContent(studio.otherstuff.ambulando.core.store.LiveQueryState(TaskDetailSnapshot(row = detail), true),
                        route.taskId, scope, null, onEdit = if (original?.supportsEditing == true && detail != null) { {
                            opened[route] = rows.single { it.id == route.taskId }
                            editing = true
                        } } else null)
                } else TasksContent(studio.otherstuff.ambulando.core.store.LiveQueryState(TasksSnapshot(tasks), true),
                    studio.otherstuff.ambulando.core.context.WorkContext(selected.scopeId, selected.id), scope, null,
                    TaskTextActions({ editing = true }, { row ->
                        val destination = WorkRoute.Task(selected.workspaceId, row.id)
                        opened[destination] = rows.single { it.id == row.id }
                        stacks.push(current, destination)
                    }, { refresh++ }))
            } else if (selected != null && section == PilotSection.Chat) {
                key(selected.id, thread) {
                    var draft by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue()) }
                    var sending by remember { mutableStateOf(false) }
                    val sender = rememberCoroutineScope()
                    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
                    ChatComposerLayout(header = {
                        if (thread != null) TextButton(onClick = ::closeThread) { Text("Back to channel") }
                    }, messages = {
                        ConversationMessages(true, rows.isEmpty(), thread != null, listState) {
                            items(rows, key = { it.id }) { item ->
                                val open = item.threadId?.takeIf { thread == null }
                                val own = item.authorNpub == model.identityState?.npub
                                MessageSurface(thread != null, own, Modifier.testTag("chat.message.${item.id}")
                                    .clickable(enabled = open != null, onClickLabel = "Open conversation") {
                                        rows = emptyList()
                                        if (open != null) stacks.push(current, WorkRoute.Thread(selected.workspaceId, selected.id, open))
                                    }) {
                                    val person = studio.otherstuff.ambulando.core.profiles.PersonDisplay(item.authorNpub,
                                        studio.otherstuff.ambulando.core.transport.shortLabel(item.authorNpub), null,
                                        studio.otherstuff.ambulando.core.profiles.PersonDisplay.NameSource.NPUB)
                                    MessageRowLayout(person, ChatTime.label(item.updatedAt), own = thread != null && own,
                                        avatar = { InitialsAvatar(person.initials, 34.dp) }) { Text(item.body) }
                                }
                            }
                        }
                    }, details = {}, composer = {
                        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = androidx.compose.ui.Alignment.Bottom) {
                            Box(Modifier.weight(1f)) {
                                ConversationInput(draft, { draft = it }, !sending, 8, androidx.compose.ui.text.input.VisualTransformation.None,
                                    if (thread == null) "Message #${selected.name}" else "Reply")
                            }
                            SendButton(!sending && draft.text.isNotBlank()) {
                                val text = draft.text
                                val target = thread
                                sending = true
                                sender.launch {
                                    try {
                                        session.enqueue(selected, PilotSection.Chat, "", text, null, target)
                                        draft = androidx.compose.ui.text.input.TextFieldValue()
                                        queued = session.pending()
                                        refresh++
                                    } catch (e: CancellationException) { throw e }
                                    catch (_: Exception) { status = "Couldn’t save this message securely. Your draft is still open." }
                                    finally { sending = false }
                                }
                            }
                        }
                    })
                }
            } else {
                Text(if (channels.isEmpty()) "No channels available" else "Select a channel")
            }
        }
    }
    CompositionLocalProvider(androidx.compose.runtime.saveable.LocalSaveableStateRegistry provides null,
        studio.otherstuff.ambulando.app.ui.work.LocalPersistentListPreferences provides false) {
    WorkspaceShell(chrome, actions, stacks, sidebar = {
        Surface {
            Column(Modifier.widthIn(max = 340.dp).fillMaxHeight()) {
            LazyColumn(Modifier.weight(1f)) {
                val groups = channels.groupBy { it.scopeId }.map { (id, entries) ->
                    studio.otherstuff.ambulando.core.context.SidebarGroup(
                        studio.otherstuff.ambulando.core.context.NavScope(id, names[id] ?: "Scope"),
                        entries.map { NavChannel(it.id, it.scopeId, it.name) }, false)
                }
                fun selectChannel(entry: ChannelRecord) {
                    if (channel?.id != entry.id) {
                        rows = emptyList()
                        editing = false
                        opened.clear()
                        stacks.clearAll()
                        channel = entry
                        if (!viewLocked) section = PilotSection.Chat
                    }
                    sidebar = false
                }
                scopeDirectory(groups, collapsed, emptySet(), emptyMap(), emptySet(),
                    studio.otherstuff.ambulando.core.context.WorkContext(channel?.scopeId, channel?.id),
                    toggleCollapsed = { id -> collapsed = if (id in collapsed) collapsed - id else collapsed + id },
                    chooseScope = { id -> channels.firstOrNull { it.scopeId == id }?.let(::selectChannel) },
                    chooseChannel = { scope, id -> channels.firstOrNull { it.scopeId == scope && it.id == id }?.let(::selectChannel) })

            }
            val entries = model.enabledEntries.map { entry ->
                WorkspaceMenuEntry(entry.id, entry.workspace.label, entry.connection.origin, false, entry.workspace.accessRemoved) {
                    openOrdinary(entry)
                }
            } + WorkspaceMenuEntry("encrypted", "Encrypted workspace", E1_ORIGIN, true, false) { sidebar = false }
            WorkspaceFooter("Encrypted workspace", "encrypted", entries.size, compact = false) { expanded, dismiss ->
                WorkspaceSwitchMenu(entries, expanded, dismiss, exit)
            }
            }
        }
    }, sectionRoot = content, routeScreen = { active, _ -> content(active) })
    }
}

@Composable private fun EncryptedEditor(section: PilotSection, item: PilotItem?, cancel: () -> Unit,
    save: suspend (String, String, String?) -> Unit) {
    var title by remember { mutableStateOf(item?.title.orEmpty()) }
    var body by remember { mutableStateOf(item?.body.orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var editor by remember { mutableStateOf<WebDocumentPage?>(null) }
    var documentChanged by remember { mutableStateOf(false) }
    fun submit() {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val snapshot = editor?.snapshot()
                check(!documentChanged || snapshot != null)
                save(title, body, snapshot)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { busy = false }
        }
    }
    if (failed) AlertDialog(onDismissRequest = { failed = false }, text = {
        Text("Couldn’t save securely. Your edits are still open.")
    }, confirmButton = { TextButton(onClick = { failed = false }) { Text("OK") } })
    when (section) {
        PilotSection.Tasks -> TaskTextSheet(if (item == null) "New task" else "Edit task",
            title, { title = it }, body, { body = it }, cancel, !busy && title.isNotBlank() && item?.supportsEditing != false, ::submit)
        PilotSection.Chat -> error("Messages use the conversation composer")
        PilotSection.Documents -> {
            val context = LocalContext.current
            val doc = remember(item) { item?.document ?: DocumentBody(DocumentBody.newDocument("").bytes, null) }
            var host by remember { mutableStateOf<EditorWebHost?>(null) }
            var issue by remember { mutableStateOf<String?>(null) }
            val editable = item?.supportsEditing != false
            DisposableEffect(doc) {
                val page = WebDocumentPage { host }
                val result = EditorWebHost.create(context, "document.html", setOf("document"), 45 * 1024 * 1024) { _, raw ->
                    val event = runCatching { org.json.JSONObject(raw) }.getOrNull()
                    when (event?.optString("type")) {
                        "ready" -> {
                            val state = doc.editorState
                            page.load(if (state == null) org.json.JSONObject().put("mode", "markdown").put("markdown", doc.markdown).toString()
                                else "{\"mode\":\"rich\",\"state\":" + state.serializedString() + "}")
                        }
                        "loaded" -> if (event.optBoolean("ok")) { page.setEditable(editable); editor = page }
                            else issue = "This document format could not be opened."
                        "change" -> documentChanged = true
                        "error" -> issue = "This operation is unavailable in the encrypted editor."
                    }
                }
                result.onSuccess {
                    host = it
                    it.webView.settings.domStorageEnabled = false
                    it.webView.isSaveEnabled = false
                    it.load()
                }.onFailure { issue = "The document editor needs a compatible Android System WebView." }
                onDispose { editor = null; result.getOrNull()?.destroy(); host = null }
            }
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = cancel) { Text("Close") }
                    TextButton(onClick = ::submit, enabled = editable && editor != null && issue == null && !busy && title.isNotBlank(),
                        modifier = Modifier.testTag("doc.save")) { Text("Save") }
                }
                OutlinedTextField(title, { title = it }, enabled = editable, label = { Text("Title") })
                issue?.let { Text(it) }
                if (!editable) Text("This document is read-only on this device.")
                host?.let { mounted -> AndroidView({ mounted.webView }, Modifier.fillMaxSize().testTag("doc.editor")) }
            }
        }
    }
}
