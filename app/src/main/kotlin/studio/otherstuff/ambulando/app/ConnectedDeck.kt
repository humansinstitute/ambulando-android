package studio.otherstuff.ambulando.app

import androidx.compose.runtime.*
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.app.ui.deck.*
import studio.otherstuff.ambulando.app.ui.nav.*
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.core.context.*
import studio.otherstuff.ambulando.core.deck.refreshPersonalAgentLaunchers
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.surfaces.*
import studio.otherstuff.ambulando.core.sync.*
import studio.otherstuff.ambulando.core.transport.ViewStateRecord

@Composable internal fun ConnectedDeck(model: AppModel, onChannelOptions: (String) -> Unit) {
    val w = model.workspace ?: return; val c = model.connection ?: return
    val services = LocalAppServices.current
    val scope = rememberCoroutineScope()
    val screen = ScreenScope(c.id, w.id, w.appNpub, c.signerNpub, model.context.scopeId, model.context.channelId)
    val navigation = WorkNavigation(model.scopes.map { s -> SidebarGroup(NavScope(s.id, s.name, s.kind), model.channels.filter { it.scopeId == s.id }.map { NavChannel(it.id, it.scopeId, it.name, it.kind, it.position, it.raw) }, SidebarNavigation.isDirectMessageScope(NavScope(s.id, s.name, s.kind))) }, channelLabels(model), model.context)
    val pinsState = remember(c.id, w.id) { PinsState(model.store, c.id, w.id, scope) }
    DisposableEffect(pinsState) { pinsState.start(); onDispose { pinsState.stop() } }
    val pins by pinsState.state.collectAsState()
    val intents = remember(screen) { object : DeckIntents {
        override suspend fun movePin(target: PinRecord, before: PinRecord?): Result<Unit> = runCatching {
            model.engine.perform("pin-order:${w.id}", SyncPriority.USER) {
                check(model.store.reader.workspaceWrites(c.id, w.id).none { it.kind == WriteKind.PIN_SET || it.kind == WriteKind.PIN_ORDER }) { "Wait for pending pin changes to synchronize (or discard a failed move)." }
                check(model.towerAPI(c).supportsPinOrdering(w.id, w.appNpub)) { "Pin ordering needs an updated Tower connection." }
                fun ref(pin: PinRecord) = buildJsonObject {
                    put("resource_type", pin.resourceType.wire); put("resource_id", pin.resourceId); put("expected_row_version", pin.rowVersion)
                }
                model.writes.submit(WriteIntent(WriteKind.PIN_ORDER, null, buildJsonObject {
                    ref(target).forEach { (key, value) -> put(key, value) }
                    put("before", before?.let(::ref) ?: JsonNull); put("mutation_id", java.util.UUID.randomUUID().toString())
                }), c, w)
            }
        }
        override fun refreshInbox(context: WorkContext) { model.refresh() }
        override fun markRead(resources: List<ViewStateRecord>) = model.markViewed(resources)
        override fun changeInbox(state: ViewStateRecord, change: InboxChange) = model.changeInbox(state, change)
        override fun markDone(taskId: String) { model.submit(WriteIntent(WriteKind.TASK_STATE, taskId, buildJsonObject { put("state", "done") })) }
        override fun openInChat(channelId: String, threadId: String?) {
            services.open(threadId?.let { WorkRoute.Thread(w.id, channelId, it) }
                ?: WorkRoute.Channel(w.id, channelId))
        }
        override fun refreshCanvases(force: Boolean) { model.act { model.sync.refreshCanvases(c, w, force = force) } }
        override suspend fun createCanvas(title: String): Result<String> = runCatching {
            model.engine.perform("canvas-create:${w.id}", SyncPriority.USER) {
                StoreCanvasEditBackend(model.store, model.identity, model.workspaceTransport, c, w,
                    { model.sync.refreshCanvases(c, w, force = true) }, { model.sync.refreshCanvas(c, w, it) }).editor().createCanvas(title).id
            }
        }
        override fun refreshLaunchers(force: Boolean) { model.act { model.sync.refreshToolbox(c, w, force = force); model.sync.refreshPersonalAgentLaunchers(c, w, force) } }
        override fun launchApp(url: String) { services.openUrl(url) }
        override fun openGoals() { services.open(WorkRoute.Goals(w.id)) }
        override fun showToolbox() { model.section = AppSection.TOOLBOX }
        override fun setPinned(pinned: Boolean, type: PinRecord.ResourceType, id: String) {
            model.act {
                val old = model.store.reader.pin(c.id, w.id, type, id)
                model.writes.submit(WriteIntent(WriteKind.PIN_SET, id, buildJsonObject {
                    put("resource_type", type.wire); put("pinned", pinned); put("expected_row_version", old?.rowVersion ?: 0); put("mutation_id", java.util.UUID.randomUUID().toString())
                }), c, w)
            }
        }
        override fun retryPinWrite(writeId: String) { model.act { model.writes.retry(writeId, c) } }
        override fun discardPinWrite(writeId: String) { model.act { model.store.writer.discardWrite(writeId) } }
    } }
    LaunchedEffect(c.id, w.id) { model.sync.refreshPins(c, w) }
    // The Inbox channel must still belong to the active context and be available; cached history is not access.
    val inboxChannel = model.channels.firstOrNull {
        it.id == model.context.channelId && it.scopeId == model.context.scopeId && !it.accessRemoved
    }?.takeIf { channel -> !w.accessRemoved && model.scopes.any { it.id == channel.scopeId && !it.accessRemoved } }
    DeckScreen(model.store, screen, navigation, pins.value, intents, active = model.section == AppSection.DECK,
        onChannelOptions = inboxChannel?.let { channel -> { onChannelOptions(channel.id) } },
        newThread = { opened, current, close ->
            DeckNewThread(model.store, opened, current, navigation, close, onRetry = { id -> model.act { model.outbox.retry(id, c) } }, onCreated = { channelId, threadId -> intents.openInChat(channelId, threadId) },
                composer = { channelId, onEnqueued -> ConnectedChat(model, null, ComposeOnly(channelId, onEnqueued)) })
        })
}

/** Marks records read (Deck and Home share it): shown read at once, then the viewed positions are written in batches of up to 500. */
internal fun AppModel.markViewed(resources: List<ViewStateRecord>) {
    // A negative token is an explicitly unconfirmed cache, not a command observation.
    val observed = resources.filter { (it.inboxVersion == null || it.supportsInbox) &&
        (it.resourceType != ViewStateRecord.ResourceType.FILE || it.fileObservation != null || active?.appData?.decision(studio.otherstuff.ambulando.core.appdata.AppDataFamily.RESOURCE_VIEW_STATE)?.route == studio.otherstuff.ambulando.core.appdata.AppDataRoute.TYPED) }
    // Revalidate freshness before enqueueing, including bulk Home/Deck reads.
    if (observed.any { it.fileObservation != null }) {
        act {
            val valid = observed.filter { row -> row.fileObservation == null || store.reader.file(row.workspaceId, row.resourceId)?.let {
                studio.otherstuff.ambulando.core.appdata.FileInboxSources.isFresh(store, row.workspaceId, it, row.fileObservation)
            } == true }
            enqueueViewed(valid)
        }
        return
    }
    enqueueViewed(observed)
}

private fun AppModel.enqueueViewed(observed: List<ViewStateRecord>) {
    // Files and the other kinds are written through different stores, so they are queued as separate writes.
    observed.partition { it.resourceType == ViewStateRecord.ResourceType.FILE }.toList().filter { it.isNotEmpty() }.forEach { kind -> kind.chunked(500).forEach { batch -> submit(WriteIntent(WriteKind.VIEW_MARK, null, buildJsonObject {
        put("resources", JsonArray(batch.map { row -> buildJsonObject { put("resource_type", row.resourceType.wire); put("resource_id", row.resourceId); put("viewed_activity_version", row.activityVersion.toString()); put("expected_inbox_version", row.inboxVersion ?: 0); row.fileObservation?.let { put("file_observation", it) } } }))
    })) } }
    val seen = observed.map { ViewedResource(it.resourceType, it.resourceId, it.activityVersion) }
    val id = workspace?.id ?: return
    act { store.writer.markViewedLocally(id, seen); store.writer.clearInboxUnreadLocally(id, seen) }
}

/**
 * Done, Undo or Mark unread on a card: shown at once, then one compare-and-set write against the inbox version the card
 * showed. Without Tower's inbox state (an older Tower) nothing is changed, so a control can never act on nothing.
 */
internal fun AppModel.changeInbox(state: ViewStateRecord, change: InboxChange) {
    if (state.fileObservation != null) {
        act {
            val file = store.reader.file(state.workspaceId, state.resourceId) ?: return@act
            if (studio.otherstuff.ambulando.core.appdata.FileInboxSources.isFresh(store, state.workspaceId, file, state.fileObservation)) enqueueInboxChange(state, change)
        }
        return
    }
    enqueueInboxChange(state, change)
}

private fun AppModel.enqueueInboxChange(state: ViewStateRecord, change: InboxChange) {
    if (!state.supportsInbox) return
    if (state.resourceType == ViewStateRecord.ResourceType.FILE && state.fileObservation == null && active?.appData?.decision(studio.otherstuff.ambulando.core.appdata.AppDataFamily.RESOURCE_VIEW_STATE)?.route != studio.otherstuff.ambulando.core.appdata.AppDataRoute.TYPED) return
    val version = state.inboxVersion ?: return
    val id = workspace?.id ?: return
    val sent = submit(WriteIntent(WriteKind.INBOX_STATE, state.resourceId, buildJsonObject {
        put("resource_type", state.resourceType.wire); put("resource_id", state.resourceId); put("activity_version", state.activityVersion.toString()); put("expected_inbox_version", maxOf(0L, version)); state.fileObservation?.let { put("file_observation", it) }
        when (change) {
            is InboxChange.Dismiss -> put("dismissed_activity_version", change.throughActivityVersion)
            InboxChange.Restore -> put("dismissed_activity_version", JsonNull)
            InboxChange.MarkUnread -> put("unread", true)
        }
    }))
    if (sent) act { store.writer.applyInboxLocally(id, state.resourceType, state.resourceId, change, state.activityVersion, state.inboxVersion) }
}

/** Called by a successfully rendered current preview, never by listing, download, or navigation. */
internal fun AppModel.filePreviewShown(displayed: studio.otherstuff.ambulando.core.transport.FileRecord) = act {
    val w = workspace ?: return@act
    if (w.accessRemoved || displayed.workspaceId != w.id) return@act
    val current = store.reader.file(w.id, displayed.id) ?: return@act
    if (current.rowVersion != displayed.rowVersion || current.sha256 != displayed.sha256 || current.accessRemoved) return@act
    val observation = studio.otherstuff.ambulando.core.appdata.FileInboxSources.fresh(store, w.id, current) ?: return@act
    val state = store.reader.viewState(w.id, ViewStateRecord.ResourceType.FILE, displayed.id) ?: return@act
    val activity = (observation["activity"] as? JsonPrimitive)?.content?.toLongOrNull() ?: return@act
    if (state.supportsInbox && (activity > state.viewedActivityVersion || state.inboxUnreadActivityVersion != null))
        markViewed(listOf(state.copy(activityVersion = activity, fileObservation = observation)))
}
