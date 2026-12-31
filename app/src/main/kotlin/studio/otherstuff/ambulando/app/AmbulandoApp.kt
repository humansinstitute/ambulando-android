package studio.otherstuff.ambulando.app

import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.collectLatest
import studio.otherstuff.ambulando.core.sync.attentionPreference
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import studio.otherstuff.ambulando.app.browser.*
import studio.otherstuff.ambulando.core.browser.NIP07SitePersistence
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.ui.onboarding.*
import studio.otherstuff.ambulando.app.ui.nav.*
import studio.otherstuff.ambulando.app.ui.rich.RichBlocks
import studio.otherstuff.ambulando.app.ui.shell.*
import studio.otherstuff.ambulando.app.ui.tasks.*
import studio.otherstuff.ambulando.core.transport.message
import studio.otherstuff.ambulando.core.transport.string
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.*
import studio.otherstuff.ambulando.core.docs.DocumentRender

@Composable fun AmbulandoApp(model: AppModel, encryptedTransport: studio.otherstuff.ambulando.core.transport.HttpTransport? = null) {
    if (BuildConfig.TEST_FORK) ProvideEncryptedWorkspace(model, encryptedTransport) { AppNavigation(model) }
    else AppNavigation(model)
}

@Composable private fun AppNavigation(model: AppModel) {
    val encrypted = LocalEncryptedWorkspace.current
    if (encrypted?.chooser == true) {
        studio.otherstuff.ambulando.app.ui.workspaces.WorkspaceChooser(model, openOrdinary = { entry ->
            model.openWorkspace(entry)
            encrypted.select(false)
            encrypted.setChooser(false)
        }) { encrypted.setChooser(false) }
        return
    }
    if (encrypted?.active == true) {
        EncryptedWorkspace(model, encrypted.session, openOrdinary = { entry ->
            model.openWorkspace(entry)
            encrypted.select(false)
        }, exit = { encrypted.setChooser(true) })
        return
    }
    when (val identity = model.identityState) {
        null -> CircularProgressIndicator()
        IdentityState.None -> ImportIdentityScreen(model.notice, model::import, model::createIdentity, model::recoverIdentity)
        IdentityState.Unavailable -> IdentityUnavailableScreen(false) { model.identity.refreshAvailability() }
        is IdentityState.Locked -> LockScreen(identity.npub, model.notice, model::unlock)
        is IdentityState.Unlocked -> if (model.connections.isEmpty()) {
            DiscoveryConnectScreen(model)
        } else if (model.activeBoundaryId == null) {
            studio.otherstuff.ambulando.app.ui.workspaces.WorkspaceSelectionEmptyState(model)
        } else if (model.active == null) {
            CircularProgressIndicator()
        } else {
            // Everything below is rebuilt for the workspace in front, so no remembered state, query or editor can follow a switch
            // into another workspace (identical workspace ids on two Towers included).
            androidx.compose.runtime.key(model.activeBoundaryId) { ConnectedApp(model) }
        }
    }
}

@Composable private fun ConnectedApp(model: AppModel) {
    val accountAgents = rememberAccountAgents(model)
    val agentControl = rememberAgentControlHost(model)
    // Keep the directory selection when Settings or a thread temporarily replaces the shell.
    val agentSelection = key(model.activeBoundaryId, model.workspace?.id, accountAgents?.agents?.id) {
        androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    }
    val coroutineScope = rememberCoroutineScope()
    val androidContext = LocalContext.current
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val browser = remember(model) { model.browser }
    val avatars = remember(model) { studio.otherstuff.ambulando.app.media.AvatarStore(java.io.File(androidContext.cacheDir, if (model.environment.isSample) "SampleAvatars" else "AmbulandoAvatars"), if (model.environment.isSample) studio.otherstuff.ambulando.app.media.AvatarTransport { _, _ -> throw java.io.IOException("Sample avatars are offline") } else studio.otherstuff.ambulando.app.media.OkHttpAvatarTransport()) }
    // Navigating to a document makes it eligible to open in the editor again when Edit is the default opening mode.
    val stacks = remember(model.activeBoundaryId, model.workspace?.id) { SectionStacks().also { it.onNavigate = { route -> if (route is WorkRoute.Doc) model.autoEditedDoc = null } } }
    // Keep in-session section stacks; an ordinary cold launch skips the previous session once and starts at Home.
    val navKey = model.workspace?.let { "nav-stacks:${model.connection?.id}:${it.id}" }
    // This composition's own partition: a late write after a switch must land in the workspace it belongs to.
    val navStore = remember(navKey) { model.store }
    var navRestored by remember(navKey) { mutableStateOf(false) }
    LaunchedEffect(navKey) {
        val workspace = model.workspace
        val restoreSavedRoutes = model.takeRestoreSavedRoutes(model.activeBoundaryId)
        if (navKey != null && workspace != null && restoreSavedRoutes) {
            studio.otherstuff.ambulando.app.ui.nav.RouteState.decode(navStore.reader.state(navKey), workspace.id)?.let { saved ->
                if (stacks.snapshot().values.all { it.isEmpty() }) {
                    if (saved.restoreHome) {
                        model.selectContext(null, null)
                        model.section = AppSection.DECK
                    }
                    val migrated = saved.stacks.toMutableMap()
                    val legacyHome = migrated.remove(AppSection.HOME.key).orEmpty()
                    if (legacyHome.isNotEmpty() && migrated[AppSection.DECK.key].isNullOrEmpty()) migrated[AppSection.DECK.key] = legacyHome
                    stacks.restore(migrated)
                    AppSection.fromKey(saved.section)?.takeIf { model.section == AppSection.landing(model.context) }?.let { model.section = it }
                }
            }
        }
        navRestored = true
    }
    // The newest route state of THIS workspace. It is only taken while this workspace is still the one in front, so the reset that
    // comes with a switch (section back to Deck) is never saved as where this workspace was left.
    val boundaryHere = remember(navKey) { model.activeBoundaryId }
    val latestRoute = remember(navKey) { arrayOfNulls<String>(1) }
    LaunchedEffect(navKey, navRestored) {
        if (navKey != null && navRestored) androidx.compose.runtime.snapshotFlow {
            if (model.activeBoundaryId == boundaryHere) studio.otherstuff.ambulando.app.ui.nav.RouteState.encode(model.section.key, stacks.snapshot()) else null
        }.filterNotNull().distinctUntilChanged().collectLatest { encoded -> latestRoute[0] = encoded; kotlinx.coroutines.delay(400); navStore.writer.setState(navKey, encoded) }
    }
    // Leaving a workspace (a switch, a pause, lock) saves where its sections were left, without waiting for the debounce.
    DisposableEffect(navKey, navRestored) {
        onDispose {
            val encoded = latestRoute[0]
            if (navKey != null && navRestored && encoded != null) model.launchDetached { runCatching { navStore.writer.setState(navKey, encoded) } }
        }
    }
    var sidebar by remember { mutableStateOf(false) }
    var settings by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var management by remember { mutableStateOf<ManagementTarget?>(null) }
    DisposableEffect(stacks) { onDispose { stacks.invalidateLinks() } }
    var notifications by remember { mutableStateOf(false) }
    LaunchedEffect(settings, management, notifications, model.editorDoc, model.editorBoard, browser.presented, sidebar) {
        stacks.invalidateLinks()
    }
    LaunchedEffect(model.pushDestination, navRestored) {
        val pending = model.pushDestination ?: return@LaunchedEffect
        if (!navRestored || pending.first != model.activeBoundaryId) return@LaunchedEffect
        val workspace = model.workspace ?: return@LaunchedEffect
        when (val d = pending.second) {
            is studio.otherstuff.ambulando.core.notifications.NotificationDestination.Thread -> { model.section = chatEntrySection(null); stacks.push(model.section, WorkRoute.Thread(workspace.id, d.channelId, d.threadId)) }
            is studio.otherstuff.ambulando.core.notifications.NotificationDestination.Channel -> { model.section = chatEntrySection(null); stacks.push(model.section, WorkRoute.Channel(workspace.id, d.channelId)) }
            is studio.otherstuff.ambulando.core.notifications.NotificationDestination.Task -> { model.section = AppSection.TASKS; stacks.push(AppSection.TASKS, WorkRoute.Task(workspace.id, d.taskId)) }
            is studio.otherstuff.ambulando.core.notifications.NotificationDestination.Doc -> { model.section = AppSection.DOCS; stacks.push(AppSection.DOCS, WorkRoute.Doc(workspace.id, d.docId)) }
            else -> notifications = true
        }
        model.pushDestination = null
    }
    LaunchedEffect(model.nstackSchemaRequest) {
        val id = model.nstackSchemaRequest ?: return@LaunchedEffect
        model.nstackSchemaRequest = null
        if (id == model.activeBoundaryId) { settings = false; management = ManagementTarget(AdminRoute.Section(AdminSection.NSTACK_SCHEMA), id) }
    }
    var person by remember { mutableStateOf<String?>(null) }
    var viewingImage by remember(model.workspace?.id) { mutableStateOf<Pair<String, String>?>(null) }
    var chooser by remember { mutableStateOf(false) }
    val c = model.connection ?: return
    val w = model.workspace
    ObserveSites(model)
    val activeScheduler = model.engine
    val syncStatus by activeScheduler.status.collectAsState()
    val directoryHost = rememberRemoteAgents(model)
    LaunchedEffect(directoryHost) {
        if (directoryHost?.localOwner == true) directoryHost.sync.refresh()
    }
    LaunchedEffect(activeScheduler, syncStatus) { activeScheduler.observeActiveFailures(syncStatus) }
    val profilesEnabled by remember(model) { model.catalog.liveQuery({ it.table == StoreTable.APP_STATE }) { studio.otherstuff.ambulando.core.profiles.ProfileSync.isEnabled(model.catalog) } }.collectAsState(false)
    LaunchedEffect(profilesEnabled) { avatars.setEnabled(profilesEnabled && !model.environment.isSample) }
    LaunchedEffect(model.identityState) {
        val key = "${studio.otherstuff.ambulando.core.browser.NIP07Sites.STATE_KEY}:${c.signerNpub}"
        val consent = studio.otherstuff.ambulando.app.browser.BrowserConsentPersistence(androidContext, c.signerNpub)
        browser.configure(false, studio.otherstuff.ambulando.core.browser.NIP07Sites.decode(model.catalog.reader.state(key)), { model.identity.publicKeyHex() }, { model.identity.sign(it) }, NIP07SitePersistence { sites -> model.act { model.catalog.writer.setState(key, studio.otherstuff.ambulando.core.browser.NIP07Sites.encode(sites)) } }, cipher = { own, peer, text, decrypt -> model.identity.nip44(own, peer, text, decrypt) }, grants = consent.load(), persistGrants = consent::save, accountSigner = { own, template -> model.identity.signForBrowser(own, template) })
        browser.configureFavourites(studio.otherstuff.ambulando.app.browser.StoreFavouritesPersistence(model.catalog))
    }
    DisposableEffect(browser) { onDispose { browser.updateLocked(true) } }
    /** Hands a stored attachment to Android's share sheet (downloading it into the private cache first). */
    fun shareStorage(objectId: String) {
        if (w == null || w.accessRemoved) return
        model.act {
            val cache = model.fileCache()
            val known = model.store.reader.files(w.id).firstOrNull { it.storageObjectId == objectId }
            if (known?.accessRemoved == true) throw IllegalStateException("No longer available to you")
            model.sync.downloadAttachment(c, w, objectId, cache)
            var file: java.io.File? = null
            repeat(60) {
                if (file == null) { file = cache.attachment(w.id, objectId); if (file == null) kotlinx.coroutines.delay(500) }
            }
            val local = file ?: throw IllegalStateException("Attachment is not cached; retry when connected")
            val uri = androidx.core.content.FileProvider.getUriForFile(androidContext, "${androidContext.packageName}.files", local)
            androidContext.startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND).setType(known?.contentType ?: "application/octet-stream").putExtra(android.content.Intent.EXTRA_STREAM, uri).addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share attachment"))
        }
    }
    fun beginNavigation(): () -> Boolean {
        val ticket = stacks.beginLink()
        val section = model.section
        val context = model.context
        return {
            stacks.currentLink(ticket) && section == model.section && context == model.context &&
                model.activeBoundaryId == boundaryHere && model.editorDoc == null && model.editorBoard == null &&
                model.identityState is IdentityState.Unlocked && model.workspace?.accessRemoved == false
        }
    }
    fun openRecord(route: WorkRoute) {
        if (w == null || model.activeBoundaryId != boundaryHere || model.workspace?.accessRemoved != false) return
        stacks.openLink(model.section, w.id, route)
    }
    fun openUrl(url: String) {
        val appRoute = if (w != null && c != null && !w.accessRemoved) (dailyMetricsLink(url, c.origin, w.id) ?: workspaceReportLink(url, c.origin, w.id) ?: runCatching { WorkRoute.File(w.id, genericFileId(url,c.origin,w.id)) }.getOrNull()) else null
        if (appRoute != null) {
            openRecord(appRoute)
            return
        }
        val objectId = studio.otherstuff.ambulando.app.ui.rich.RichLinks.storageObjectId(url)
        if (objectId != null && w != null && !w.accessRemoved) model.act {
            // A stored image opens in the image overlay (as on the web), not as a file; other files go to the share sheet.
            val known = model.store.reader.files(w.id).firstOrNull { it.storageObjectId == objectId }
            if (known?.contentType?.startsWith("image/") == true && !known.accessRemoved) viewingImage = objectId to known.displayName
            else shareStorage(objectId)
        } else if (!browser.handleLink(url)) {
            val decision = runCatching { studio.otherstuff.ambulando.core.browser.BrowserURLPolicy.decide(java.net.URI(url), true) }.getOrNull()
            if (decision is studio.otherstuff.ambulando.core.browser.BrowserURLPolicy.Decision.External) runCatching { androidContext.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
        }
    }
    val services = AppServices(avatars, ::openUrl, ::openRecord, { focus ->
        openRecord(WorkRoute.Thread(focus.workspaceId, focus.channelId, focus.threadId))
    }, { kind, id ->
        if (w != null && model.activeBoundaryId == boundaryHere && model.workspace?.accessRemoved == false) when (kind) {
            "task" -> openRecord(WorkRoute.Task(w.id, id))
            "document", "doc" -> openRecord(WorkRoute.Doc(w.id, id))
            "file" -> openRecord(WorkRoute.File(w.id, id))
            "routine" -> if (studio.otherstuff.ambulando.core.transport.isUUID(id)) openRecord(WorkRoute.Loops(w.id, id.lowercase()))
                else model.act { error("This Routine reference is not valid.") }
            "thread" -> openRecord(WorkRoute.Thread(w.id, null, id))
            // The web's thread reference: `chat:<channelId>#<messageId>` opens that message's conversation.
            "chat", "message", "chat_message" -> model.act {
                val captured = model.activeEntry ?: error("Open the original workspace first.")
                val current = beginNavigation()
                val parsed = studio.otherstuff.ambulando.core.store.MentionSearch.parseThreadId(id)
                val messageId = parsed?.second ?: if (kind != "chat") id else null
                val message = messageId?.let { model.store.reader.message(w.id, it)
                    ?: model.towerAPI(captured.connection).message(w.id, w.appNpub, it) }
                if (!current() || model.activeEntry !== captured) return@act
                check(model.activeEntry === captured && model.identityState is IdentityState.Unlocked && model.identityState?.npub == captured.connection.signerNpub && !w.accessRemoved) { "The workspace changed." }
                if (messageId != null) check(message != null && message.id == messageId && message.workspaceId == w.id && !message.deleted && !message.accessRemoved) { "This message is no longer available to you." }
                val channelId = message?.channelId ?: parsed?.first ?: id
                val channelRow = model.channels.firstOrNull { it.id == channelId && !it.accessRemoved } ?: error("This conversation is not available to you.")
                val threadId = message?.effectiveThreadId ?: message?.threadId
                openRecord(if (threadId != null) WorkRoute.Thread(w.id, channelRow.id, threadId, message?.id)
                    else WorkRoute.Channel(w.id, channelRow.id, message?.id))
            }
            "channel" -> model.channels.firstOrNull { it.id == id && !it.accessRemoved }?.let { openRecord(WorkRoute.Channel(w.id, it.id)) }
                ?: model.act { error("This channel is not available to you.") }
            "scope" -> model.scopes.firstOrNull { it.id == id && !it.accessRemoved }?.let { openRecord(WorkRoute.Scope(w.id, id)) }
                ?: model.act { error("This scope is not available to you.") }
            "person", "agent" -> person = id
            else -> model.act { error("This reference cannot be opened in the native app.") }
        }
    }, true, model.environment.isSample, viewImage = { id, title -> viewingImage = id to title }, beginNavigation = ::beginNavigation)
    val shellState = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    model.editorBoard?.let { (board, title) -> BoardEditor(model, board, title) { model.editorBoard = null }; return }
    model.editorDoc?.let { id -> DocumentEditor(model, id) { model.editorDoc = null }; return }
    if (browser.presented) { BrowserScreen(browser); return }
    // A page opened from the document editor (the editor is shown outside the services provider and leaves its draft stored).
    LaunchedEffect(model.pendingRecordOpen) { model.pendingRecordOpen?.let { (kind, id) -> model.pendingRecordOpen = null; services.openMention(kind, id) } }
    val storageLogos = remember(model.activeBoundaryId, w?.id, w?.accessRemoved) {
        w?.takeIf { !it.accessRemoved }?.let { ws ->
            val cache = model.fileCache()
            studio.otherstuff.ambulando.app.ui.deck.StorageLogoLoader { objectId ->
                val existing = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { cache.attachment(ws.id, objectId) }
                if (existing != null) return@StorageLogoLoader kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { decodeSampled(existing, 256) }
                if (model.workspace?.id != ws.id || model.workspace?.accessRemoved != false) return@StorageLogoLoader null
                runCatching { model.sync.downloadAttachment(c, ws, objectId, cache) }
                val changes = model.store.changes.subscribe()
                try {
                    kotlinx.coroutines.withTimeoutOrNull(15_000) {
                        var file = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { cache.attachment(ws.id, objectId) }
                        if (file == null) {
                            for (batch in changes) {
                                if (batch.any { it.table == StoreTable.FILES && (it.workspaceId == null || it.workspaceId == ws.id) }) {
                                    file = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { cache.attachment(ws.id, objectId) }
                                    if (file != null) break
                                }
                            }
                        }
                        file?.let { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { decodeSampled(it, 256) } }
                    }
                } finally {
                    changes.cancel()
                }
            }
        }
    }
    CompositionLocalProvider(LocalAppServices provides services, LocalAvatars provides avatars, studio.otherstuff.ambulando.app.ui.deck.LocalStorageLogoLoader provides storageLogos) {
        NStackSchemaPromptHost(model, suppressed = management != null || settings || chooser, openScreen = model::requestNStackSchema)
        model.notice?.let { message -> AlertDialog(onDismissRequest = model::clearNotice, title = { Text("Not completed") }, text = { Text(message) }, confirmButton = { TextButton(onClick = model::clearNotice) { Text("Dismiss") } }) }
        viewingImage?.let { (id, title) -> StoredImageViewer(model, id, title, onShare = { shareStorage(id) }) { viewingImage = null } }
        if (chooser) { studio.otherstuff.ambulando.app.ui.workspaces.WorkspaceChooser(model) { chooser = false }; return@CompositionLocalProvider }
        if (settings) { NativeSettings(model, onManage = { settings = false; model.workspace?.let { ws -> management = ManagementTarget(AdminRoute.Home, model.activeBoundaryId) } }) { settings = false }; return@CompositionLocalProvider }
        management?.let { target ->
            WorkspaceManagement(
                model,
                target,
                openChiefOfStaffTopics = { w?.let { ws -> services.open(WorkRoute.ChiefOfStaff(ws.id)) } },
            ) { management = null }
            return@CompositionLocalProvider
        }
        if (notifications) { NativeNotifications(model) { notifications = false }; return@CompositionLocalProvider }
        val notificationUnread by remember(model.activeBoundaryId, c.id, w?.id) { model.store.liveQuery({ it.table == StoreTable.NOTIFICATIONS || it.table == StoreTable.APP_STATE }) { w?.let { ws -> val types = model.store.reader.attentionPreference(c.id, ws.id).types; model.store.reader.notificationRows(c.id, ws.id, studio.otherstuff.ambulando.core.transport.NotificationView.ALL, limit = Int.MAX_VALUE).count { it.unread && types.includes(studio.otherstuff.ambulando.core.preferences.AttentionTypes.notificationType(it.item.target?.kind)) } } ?: 0 } }.collectAsState(0)
        val unread by remember(model.activeBoundaryId, c.id, w?.id) {
            val reader = model.store.reader
            model.store.liveQuery({ key -> w != null && ScreenInvalidation.unread(w.id)(key) }) {
                w?.let { ws -> reader.unreadChannelIds(ws.id, reader.attentionPreference(c.id, ws.id).types) } ?: emptySet()
            }
        }.collectAsState(emptySet())
        val people by remember(c.id, w?.id) { model.store.liveQuery({ key -> w != null && ScreenInvalidation.people(w.id)(key) }) { w?.let { model.store.reader.people(c.id, it.id) } } }.collectAsState(null)
        person?.let { npub ->
            AlertDialog(onDismissRequest = { person = null }, title = { Text(people?.name(npub) ?: "Workspace member") }, text = { Column { people?.person(npub)?.let { PersonAvatar(it) }; Text(npub) } }, confirmButton = { TextButton(onClick = { person = null }) { Text("Done") } })
        }
        val labels = model.channels.associate { row -> row.id to studio.otherstuff.ambulando.core.context.SidebarNavigation.label(studio.otherstuff.ambulando.core.context.NavChannel(row.id, row.scopeId, row.name, row.kind, row.position, row.raw), c.signerNpub, people?.names ?: emptyMap()) }
        val groups = model.activeEntry?.nav?.groups ?: emptyList()
        fun choose(scopeId: String?, channelId: String?) { if (!model.viewLocked) { stacks.resetContextBound(); model.section = AppSection.DECK; model.selectContext(scopeId, channelId) }; sidebar = false }
        // Home resolves to the Workspace Deck (AppSection.DECK at WorkContext.HOME).
        fun goHome() { if (!model.viewLocked) { stacks.popToRoot(AppSection.DECK); stacks.resetContextBound(); model.section = AppSection.DECK; model.selectContext(null, null); model.refresh() }; sidebar = false }
        fun destinationHere(name: String) {
            val entry = model.activeEntry ?: return
            when (name) {
                "home", "reminders" -> goHome()
                "inbox" -> {
                    stacks.resetContextBound()
                    model.section = AppSection.DECK
                    stacks.popToRoot(AppSection.DECK)
                    services.open(WorkRoute.PersonalInbox(entry.workspace.id))
                    sidebar = false
                }
                "agents" -> {
                    stacks.popToRoot(AppSection.AGENTS)
                    model.section = AppSection.AGENTS
                    sidebar = false
                }
                "apps" -> { stacks.popToRoot(AppSection.TOOLBOX); model.section = AppSection.TOOLBOX; sidebar = false }
                "goals", "loops" -> {
                    model.selectContext(null, null); model.section = AppSection.DECK
                    stacks.popToRoot(AppSection.DECK)
                    services.open(if (name == "goals") WorkRoute.Goals(entry.workspace.id) else WorkRoute.Loops(entry.workspace.id))
                    sidebar = false
                }
            }
        }
        LaunchedEffect(model.activeBoundaryId, model.sidebarDestination, navRestored) {
            if (!navRestored) return@LaunchedEffect
            model.sidebarDestination?.takeIf { it.first == model.activeBoundaryId }?.let {
                model.sidebarDestination = null; destinationHere(it.second)
            }
        }
        LaunchedEffect(model.pendingQuickCapture, w?.id) {
            val ws = w ?: return@LaunchedEffect
            if (model.pendingQuickCapture) {
                model.pendingQuickCapture = false
                stacks.resetContextBound()
                model.section = AppSection.DECK
                stacks.popToRoot(AppSection.DECK)
                services.open(WorkRoute.PersonalInbox(ws.id, openCapture = true))
                sidebar = false
            }
        }
        val actions = object : ShellActions {
            override fun select(section: AppSection) { stacks.invalidateLinks(); focusManager.clearFocus(force = true); keyboard?.hide(); model.section = section; model.refresh() }
            override fun reselect(section: AppSection) { stacks.popToRoot(section) }
            override fun openSidebar() { focusManager.clearFocus(force = true); keyboard?.hide(); sidebar = true }
            override fun closeSidebar() { sidebar = false }
            override fun workspaceHome() {
                focusManager.clearFocus(force = true); keyboard?.hide()
                model.viewLocked = false
                goHome()
            }
            override fun chooseHome() { goHome() }
            override fun toggleViewLock() { model.viewLocked = !model.viewLocked }
            override fun refresh() { model.refresh(force = true) }
            override fun search() { focusManager.clearFocus(force = true); keyboard?.hide(); w?.let { openRecord(WorkRoute.Search(it.id)) } }
            override fun notifications() { focusManager.clearFocus(force = true); keyboard?.hide(); notifications = true }
            override fun showBrowser() { focusManager.clearFocus(force = true); keyboard?.hide(); browser.show() }
            override fun settings() { focusManager.clearFocus(force = true); keyboard?.hide(); settings = true }
            override val manageCurrentWorkspace: (() -> Unit)? = model.activeEntry
                ?.takeIf { it.id == boundaryHere && !it.workspace.accessRemoved && model.identityState is IdentityState.Unlocked }
                ?.let { entry ->
                    {
                        if (model.activeEntry === entry && model.identityState is IdentityState.Unlocked && !entry.workspace.accessRemoved) {
                            focusManager.clearFocus(force = true)
                            keyboard?.hide()
                            management = ManagementTarget(AdminRoute.Home, entry.id)
                        }
                    }
                }
            override fun unlock() { model.lock() }
        }
        val workspaceAvatarUrl = w?.raw?.string("avatar_url")?.trim()?.takeIf { it.isNotEmpty() }
        val chrome = ShellChromeState(model.section, AppSection.visible(model.showAgents, model.showContext, model.showChat), w?.label ?: "Workspaces",
            model.scopes.firstOrNull { it.id == model.context.scopeId }?.name, labels[model.context.channelId],
            model.context.isHome, model.viewLocked, !syncStatus.isIdle, browser.tabs.size, people?.person(c.signerNpub), false, model.environment.isSample, sidebar, syncStatus.errors.values.firstOrNull()?.let { "Stored content is available. Update failed: $it" }, studio.otherstuff.ambulando.core.notifications.NotificationInboxLogic.badge(notificationUnread),
            if (model.enabledEntries.size > 1) model.activeEntry?.let { studio.otherstuff.ambulando.app.ui.shell.WorkspaceTint.swatch(it.colour) } else null,
            listOf(model.activeBoundaryId, model.context.scopeId, model.context.channelId),
            workspaceAvatarUrl = workspaceAvatarUrl)
        val screen = w?.let { ScreenScope(c.id, it.id, it.appNpub, c.signerNpub, model.context.scopeId, model.context.channelId) }
        val intents = remember(screen) { object : TasksIntents {
            override fun submit(intent: WriteIntent) = model.submit(intent)
            override fun refresh(force: Boolean) { model.refresh() }
            override fun openTask(taskId: String, force: Boolean, markViewed: Boolean) { if (w != null) model.act { model.sync.refreshTask(c, w, taskId, force = force); if (markViewed) model.markViewed(studio.otherstuff.ambulando.core.transport.ViewStateRecord.ResourceType.TASK, taskId) } }
            override val readEpoch: Any? get() = model.identityState
            override suspend fun loadRelationships(taskId: String): studio.otherstuff.ambulando.app.ui.tasks.RelationshipStatus {
                if (w == null || w.accessRemoved || model.identityState !is studio.otherstuff.ambulando.core.crypto.IdentityState.Unlocked) return studio.otherstuff.ambulando.app.ui.tasks.RelationshipStatus.OFFLINE
                return try {
                    val outcome = model.engine.perform(studio.otherstuff.ambulando.core.sync.WorkspaceSync.taskRelationshipsKey(w.id, taskId), studio.otherstuff.ambulando.core.sync.SyncPriority.VISIBLE) {
                        studio.otherstuff.ambulando.core.surfaces.TaskTreeWrites(model.store, model.identity, model.workspaceTransport).loadRelationships(c, w, taskId)
                    }
                    when (outcome) {
                        studio.otherstuff.ambulando.core.surfaces.TaskRelationshipOutcome.COMPLETE -> studio.otherstuff.ambulando.app.ui.tasks.RelationshipStatus.COMPLETE
                        else -> studio.otherstuff.ambulando.app.ui.tasks.RelationshipStatus.PARTIAL
                    }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e
                } catch (e: studio.otherstuff.ambulando.core.surfaces.TaskTreeError.Unavailable) { studio.otherstuff.ambulando.app.ui.tasks.RelationshipStatus.RESTRICTED
                } catch (e: Exception) { studio.otherstuff.ambulando.app.ui.tasks.RelationshipStatus.OFFLINE }
            }
            override suspend fun localMentionCandidates(query: String) = if (w == null) emptyList() else model.commentMentionCandidates(query,local=true)
            override suspend fun mentionCandidates(query: String) = if (w == null) emptyList() else model.commentMentionCandidates(query)
            override fun retryWrite(item: WriteItem) { model.act { model.writes.retry(item.id, c) } }
            override fun applyMine(item: WriteItem) { model.act { model.writes.retry(item.id, c, true) } }
            override fun discardWrite(item: WriteItem) { model.act { model.store.writer.discardWrite(item.id) } }
        } }
        Column {
        if(!model.viewLocked) TransferIndicator(model)
        Box(Modifier.weight(1f)) {
        shellState.SaveableStateProvider("workspace") { WorkspaceShell(chrome, actions, stacks, pinControl = { route ->
            val target = when (route) {
                is WorkRoute.Task -> studio.otherstuff.ambulando.core.surfaces.PinRecord.ResourceType.TASK to route.taskId
                is WorkRoute.Doc -> studio.otherstuff.ambulando.core.surfaces.PinRecord.ResourceType.DOCUMENT to route.docId
                is WorkRoute.File -> studio.otherstuff.ambulando.core.surfaces.PinRecord.ResourceType.FILE to route.fileId
                is WorkRoute.Thread -> studio.otherstuff.ambulando.core.surfaces.PinRecord.ResourceType.THREAD to route.threadId
                is WorkRoute.Channel -> studio.otherstuff.ambulando.core.surfaces.PinRecord.ResourceType.CHANNEL to route.channelId
                null -> if (model.section == AppSection.CHAT) model.context.channelId?.let { studio.otherstuff.ambulando.core.surfaces.PinRecord.ResourceType.CHANNEL to it } else null
                else -> null
            }
            target?.let { (type, id) -> RecordPin(model, type, id) }
        }, sidebar = {
            val enabled = model.enabledEntries
            val stacked = if (enabled.size > 1) enabled.map { e ->
                SidebarWorkspace(e.id, e.workspace.label, e.connection.origin.removePrefix("https://"), e.colour, e.collapsed, e.id == model.activeBoundaryId,
                    e.workspace.accessRemoved, e.nav.groups, e.nav.collapsed, e.nav.unread, e.nav.labels, e.nav.loaded)
            } else emptyList()
            val personalAgent = rememberPersonalChief(model)
            val cosLabel = personalAgent?.let { a ->
                val npub = a.npub
                a.displayName?.takeIf { it.isNotBlank() }
                    ?: people?.name(npub)
                    ?: studio.otherstuff.ambulando.core.transport.shortLabel(npub)
            }
            SidebarContent(SidebarState(w?.label ?: "Workspaces", w?.id, model.workspaces.map { it.id to it.label }, true, groups, unread, model.activeEntry?.nav?.collapsed ?: emptySet(), model.context,
                labels, model.scopes.filter { !it.accessRemoved }.map { it.id }.toSet(),
                if (w == null) studio.otherstuff.ambulando.core.context.NavigationLoadState.FindingWorkspaces else studio.otherstuff.ambulando.core.context.NavigationLoadState.Ready(model.notice), false, stacked, cosLabel,
                when (stacks.of(model.section).lastOrNull()) {
                    is WorkRoute.PersonalInbox -> "inbox"
                    is WorkRoute.Goals, is WorkRoute.Goal -> "goals"
                    is WorkRoute.Loops -> "loops"
                    else -> if (model.section == AppSection.AGENTS) "agents" else if (model.section == AppSection.TOOLBOX) "apps" else if ((model.section == AppSection.DECK || model.section == AppSection.HOME) && model.context.isHome) "home" else ""
                }, boundaryId = model.activeBoundaryId,
                // The permanent tablet sidebar already renders chrome.sections.
                showAgentsShortcut = model.showAgents && androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp < TabletMinWidth,
                conversationActivity = model.activeEntry?.nav?.conversationActivity ?: emptyMap(),
                chiefOfStaffUnread = personalAgent?.npub?.let { agent ->
                    studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffOntologyLogic.hasUnreadDeckChannel(
                        w!!.id, model.scopes, model.channels, c.signerNpub, agent, unread)
                } ?: false,
                now = { if (model.environment.isSample) studio.otherstuff.ambulando.core.sample.SampleClock.NOW_MILLIS else System.currentTimeMillis() },
                workspaceAvatarUrl = workspaceAvatarUrl), object : SidebarActions {
                override fun destination(workspaceId: String?, name: String) {
                    if (model.viewLocked) return
                    val entry = model.entries.firstOrNull { it.id == workspaceId } ?: model.activeEntry ?: return
                    if (entry.workspace.accessRemoved) return
                    model.sidebarDestination = null
                    if (model.activeEntry?.id != entry.id) {
                        model.sidebarDestination = entry.id to name; model.openWorkspace(entry, null, null)
                    } else destinationHere(name)
                }
                override fun openChiefOfStaffDm() {
                    if (model.viewLocked) return
                    if (personalAgent == null) {
                        sidebar = false
                        w?.let { services.open(WorkRoute.ChiefOfStaff(it.id, setup = true)) }
                        return
                    }
                    val entry = model.activeEntry ?: return
                    model.act {
                        val channel = model.existingChiefOfStaffDeck(entry)
                        stacks.resetContextBound()
                        model.openSoloDeck(entry, channel)
                        sidebar = false
                    }
                }
                override fun openNoteToSelf() {
                    if (model.viewLocked) return
                    val entry = model.activeEntry ?: return
                    if (!model.selfNoteMutex.tryLock()) return
                    model.act {
                        try {
                            val result = model.openPersonalConversation(entry)
                            stacks.resetContextBound()
                            model.openSoloDeck(entry, result.channel)
                            sidebar = false
                        } finally { model.selfNoteMutex.unlock() }
                    }
                }
                override fun openChiefOfStaffTopics() {
                    if (model.viewLocked) return
                    val ws = w ?: return
                    sidebar = false
                    services.open(WorkRoute.ChiefOfStaff(ws.id))
                }
                override fun chooseHome() { goHome() }
                override fun chooseScope(scopeId: String) { choose(scopeId, null) }
                override fun chooseChannel(scopeId: String, channelId: String) { choose(scopeId, channelId) }
                override fun toggleCollapsed(scopeId: String) { model.activeEntry?.let { model.toggleScopeCollapsed(it, scopeId) } }
                override fun newChannel(scope: studio.otherstuff.ambulando.core.context.NavScope) { model.selectContext(scope.id, null); management = ManagementTarget(AdminRoute.Section(AdminSection.SCOPES)) }
                override fun channelSettings(channel: studio.otherstuff.ambulando.core.context.NavChannel) { model.selectContext(channel.scopeId, channel.id); management = ManagementTarget(AdminRoute.Section(AdminSection.SCOPES), model.activeBoundaryId, channel.id) }
                override fun manageScopes() { management = ManagementTarget(AdminRoute.Home) }
                override fun manageWorkspace(id: String) { model.entries.firstOrNull { it.id == id }?.let { stacks.resetContextBound(); model.openWorkspace(it, null, null); management = ManagementTarget(AdminRoute.Home, it.id); sidebar = false } }
                override fun selectWorkspace(workspaceId: String) { model.workspaces.firstOrNull { it.id == workspaceId }?.let { model.selectWorkspace(it) }; sidebar = false }
                override fun retry() { model.retryConnection() }
                override fun close() { sidebar = false }
                override fun chooseWorkspaces() { sidebar = false; chooser = true }
                override fun openIn(id: String, scopeId: String?, channelId: String?) { model.entries.firstOrNull { it.id == id }?.let { stacks.resetContextBound(); model.section = AppSection.DECK; model.openWorkspace(it, scopeId, channelId) } }
                override fun toggleWorkspaceCollapsed(id: String) { model.entries.firstOrNull { it.id == id }?.let(model::toggleWorkspaceCollapsed) }
                override fun toggleScopeIn(id: String, scopeId: String) { model.entries.firstOrNull { it.id == id }?.let { model.toggleScopeCollapsed(it, scopeId) } }
                override fun moveWorkspace(id: String, offset: Int) { model.entries.firstOrNull { it.id == id }?.let { model.moveWorkspace(it, offset) } }
                override fun pauseWorkspace(id: String) { model.entries.firstOrNull { it.id == id }?.let { model.setWorkspaceEnabled(it, false) } }
            })
        }, sectionRoot = { section ->
            if (section == AppSection.AGENTS && w == null) ConnectedAgents(model, accountAgents, agentSelection, agentControl)
            else if (w == null || screen == null) Text("Discovering workspaces…") else when (section) {
                AppSection.TASKS -> TasksScreen(remember(screen) { TasksScreenState(model.store, screen, coroutineScope) }, screen, intents, boardRequest = model.tasksBoardRequest)
                AppSection.CHAT -> ConversationInbox(model)
                AppSection.DOCS -> ConnectedDocuments(model, null)
                AppSection.FILES -> NativeFiles(model)
                AppSection.HOME, AppSection.DECK -> ConnectedDeck(model) { channelId ->
                    // Recheck the exact context at invocation, including a delayed menu click after access/context changed.
                    val channel = model.channels.firstOrNull { it.id == channelId && it.id == model.context.channelId && it.scopeId == model.context.scopeId && !it.accessRemoved }
                    if (channel != null && !w.accessRemoved && model.scopes.any { it.id == channel.scopeId && !it.accessRemoved }) {
                        management = ManagementTarget(AdminRoute.Section(AdminSection.SCOPES), model.activeBoundaryId, channel.id)
                    }
                }
                AppSection.TOOLBOX -> ConnectedToolbox(model)
                AppSection.AGENTS -> ConnectedAgents(model, accountAgents, agentSelection, agentControl)
                AppSection.CONTEXT -> ConnectedContext(model)
            }
        }, routeScreen = { _, route ->
            if (screen != null) when (route) {
                is WorkRoute.Search -> NativeSearch(model)
                is WorkRoute.Scope -> {
                    val scope = model.scopes.firstOrNull { it.id == route.scopeId && !it.accessRemoved }
                    if (scope == null) Text("This scope is unavailable.") else LazyColumn {
                        item { Text(scope.name, Modifier.padding(16.dp)) }
                        items(model.channels.filter { it.scopeId == scope.id && !it.accessRemoved }, key = { it.id }) { channel ->
                            TextButton(onClick = { openRecord(WorkRoute.Channel(route.workspaceId, channel.id)) }) {
                                Text(labels[channel.id] ?: channel.name)
                            }
                        }
                    }
                }
                is WorkRoute.Task -> Column { Box(Modifier.weight(1f)) { TaskDetailScreen(remember(screen, route.taskId) { TaskDetailState(model.store, screen, route.taskId, coroutineScope) }, screen, intents) }; AddToGoalButton(model, studio.otherstuff.ambulando.core.goals.GoalLinkType.TASK, route.taskId) }
                is WorkRoute.WorkspaceReport -> WorkspaceReportScreen(model)
                is WorkRoute.DailyMetrics -> DailyMetricsScreen(model)
                is WorkRoute.ScreeningRoom -> ScreeningRoomScreen(model)
                is WorkRoute.PersonalInbox -> ConnectedPersonalInboxScreen(model, screen, openCaptureInitial = route.openCapture)
                is WorkRoute.Loops -> RoutinesScreen(model, screen, route.routineId, route.link, route.action)
                is WorkRoute.Goals -> GoalsScreen(model)
                is WorkRoute.Goal -> GoalScreen(model, route.fileId)
                is WorkRoute.ChiefOfStaff -> if (route.setup) { androidx.compose.foundation.lazy.LazyColumn { item { PersonalChiefSettings(model) } } } else ConnectedChiefOfStaffScreen(model)
                is WorkRoute.File -> NativeFiles(model, route.fileId)
                is WorkRoute.Doc -> ConnectedDocuments(model, route.docId)
                is WorkRoute.Thread -> ConnectedChat(model, route.threadId, channelOverride = route.channelId, hitMessageId = route.messageId)
                is WorkRoute.Channel -> ConnectedChat(model, null, channelOverride = route.channelId, hitMessageId = route.messageId)
                is WorkRoute.Canvas -> ConnectedCanvas(model, route.canvasId)
                is WorkRoute.HtmlArtefact -> ConnectedHtml(model, route)
                else -> Text("This record has no native detail view")
            }
        }) }
        }
        }
    }
}
