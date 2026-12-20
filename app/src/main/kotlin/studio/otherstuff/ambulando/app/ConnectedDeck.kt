package studio.otherstuff.ambulando.app

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import studio.otherstuff.ambulando.core.deck.DeckActivity
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.app.ui.deck.*
import studio.otherstuff.ambulando.app.ui.nav.*
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.core.context.*
import studio.otherstuff.ambulando.core.deck.refreshPersonalAgentLaunchers
import studio.otherstuff.ambulando.core.goals.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.surfaces.*
import studio.otherstuff.ambulando.core.sync.*
import studio.otherstuff.ambulando.core.transport.ViewStateRecord
import studio.otherstuff.ambulando.core.chat.catchUpChannel
import studio.otherstuff.ambulando.core.workspaces.WorkspaceFeatureFlags
import studio.otherstuff.ambulando.core.workspaces.featureEnabled

@Composable internal fun ConnectedDeck(model: AppModel, onChannelOptions: (String) -> Unit) {
    val w = model.workspace ?: return; val c = model.connection ?: return
    val services = LocalAppServices.current
    val scope = rememberCoroutineScope()
    val screen = ScreenScope(c.id, w.id, w.appNpub, c.signerNpub, model.context.scopeId, model.context.channelId)
    val navigation = WorkNavigation(model.scopes.filter { !w.accessRemoved && !it.accessRemoved }.map { s -> SidebarGroup(NavScope(s.id, s.name, s.kind), model.channels.filter { it.scopeId == s.id && !it.accessRemoved }.map { NavChannel(it.id, it.scopeId, it.name, it.kind, it.position, it.raw) }, SidebarNavigation.isDirectMessageScope(NavScope(s.id, s.name, s.kind))) }, channelLabels(model), model.context)
    val pinsState = remember(c.id, w.id) { PinsState(model.store, c.id, w.id, scope) }
    DisposableEffect(pinsState) { pinsState.start(); onDispose { pinsState.stop() } }
    val pins by pinsState.state.collectAsState()

    // Personal Daily Briefing and Goals belong strictly to Workspace Deck (never shown or refreshed on Channel Deck).
    val briefing = if (model.context.isHome) rememberPersonalBriefing(model) else null
    val goalsController = if (model.context.isHome) rememberGoals(model) else null
    val goalsState = goalsController?.state?.collectAsState()
    if (goalsController != null && model.context.isHome) DeckGoalsRefresh(model, goalsController)
    var creatingGoal by remember(goalsController) { mutableStateOf(false) }
    var goalMoveError by remember(goalsController) { mutableStateOf<String?>(null) }
    var goalMoving by remember(goalsController) { mutableStateOf(false) }

    val goalsModel = if (goalsController != null && goalsState != null && model.context.isHome) {
        val state = goalsState.value
        val focus = GoalFocus.order(state.goals.filter { it.goal.status == GoalStatus.ACTIVE })
        val ready = state.space is GoalsSpaceState.Ready
        val setupBanner: (@Composable () -> Unit)? = when (val space = state.space) {
            is GoalsSpaceState.NeedsSetup -> ({ GoalsSetupCard(goalsController, space) })
            is GoalsSpaceState.Unsafe -> ({ Text(space.reason, color = Amb.colors.destructive) })
            else -> null
        }
        DeckGoalsModel(
            focus = focus,
            loaded = state.loaded,
            ready = ready,
            error = state.error,
            moveError = goalMoveError,
            moving = goalMoving,
            canCreate = services.unlocked && !w.accessRemoved,
            setupBanner = setupBanner,
            onNewGoal = { creatingGoal = true },
            onAllGoals = { services.open(WorkRoute.Goals(w.id)) },
            onOpenGoal = { id -> services.open(WorkRoute.Goal(w.id, id)) },
            onMoveGoal = { fileId, toIndex ->
                if (!goalMoving) {
                    goalMoving = true
                    scope.launch {
                        goalMoveError = try { goalsController.move(focus, fileId, toIndex); null }
                        catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (e: GoalMoveIncomplete) { e.message }
                        catch (e: Exception) { (e as? GoalError)?.message ?: studio.otherstuff.ambulando.core.transport.ConnectionFailure.userMessage(e) ?: "The order could not be saved." }
                        finally { goalMoving = false }
                    }
                }
            },
        )
    } else null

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
        override suspend fun openConversation(messageId: String) { model.openChannelConversation(messageId, services) }
        override suspend fun deleteConversation(messageId: String, observedRowVersion: Long?) { model.deleteChannelConversation(messageId, observedRowVersion) }
        override fun refreshInbox(context: WorkContext) {
            val runtime = model.active?.takeIf {
                it.connection.id == c.id && it.connection.signerNpub == c.signerNpub &&
                    it.workspace.id == w.id && it.workspace.appNpub == w.appNpub
            } ?: return
            val channel = context.channelId
            model.act {
                if (model.active !== runtime || model.context != context || model.viewLocked) return@act
                if (context.isHome) {
                    runtime.sync.refreshInbox(c, w)
                } else if (channel != null) {
                    // Refresh the personal inbox baseline, but hydrate content only for the selected channel.
                    runtime.sync.refreshInbox(c, w, hydrationChannelId = channel)
                    runtime.sync.catchUpChannel(c, w, channel)
                    runtime.sync.refreshTasks(c, w, context.scopeId, failedJobKeys = setOf(WorkspaceSync.tasksKey(w.id, channel)))
                    runtime.sync.refreshDocs(c, w, context.scopeId, failedJobKeys = setOf(WorkspaceSync.docsKey(w.id, channel)))
                    runtime.sync.refreshFiles(c, w, context.scopeId, failedJobKeys = setOf(WorkspaceSync.filesKey(w.id, channel)))
                } else {
                    runtime.sync.refreshTasks(c, w, context.scopeId)
                    runtime.sync.refreshDocs(c, w, context.scopeId)
                    runtime.sync.refreshFiles(c, w, context.scopeId)
                }
            }
        }
        override suspend fun applySelection(
            action: DeckAction, rows: List<DeckActivity.Item>, snapshot: DeckInboxSnapshot,
        ): Set<String> {
            val runtime = model.active ?: error("Workspace closed")
            val store = runtime.store
            val writes = runtime.writes
            val failed = rows.mapTo(mutableSetOf()) { it.id }
            val submitted = mutableMapOf<String, DeckActivity.Item>()
            val existing = store.reader.workspaceWrites(c.id, w.id).filter {
                it.signerNpub == c.signerNpub && it.origin == c.origin && it.appNpub == w.appNpub
            }
            for (row in rows) {
                if (model.active !== runtime || runtime.connection.id != c.id ||
                    runtime.connection.signerNpub != c.signerNpub || runtime.connection.origin != c.origin ||
                    runtime.workspace.id != w.id ||
                    runtime.workspace.appNpub != w.appNpub || runtime.workspace.accessRemoved || model.viewLocked ||
                    model.identityState !is studio.otherstuff.ambulando.core.crypto.IdentityState.Unlocked) break
                if (screen.channelId == null || row.channelId != screen.channelId || row.id in snapshot.removed ||
                    store.reader.isChannelAccessRemoved(w.id, screen.channelId)) continue
                if (action.satisfied(row)) {
                    failed.remove(row.id)
                    continue
                }
                val intent = action.write(row, snapshot.viewState(row)) ?: continue
                try {
                    val prior = existing.lastOrNull { item ->
                        item.kind == intent.kind && item.targetId == intent.targetId &&
                            intent.payload.all { (key, value) -> item.payloadObject[key] == value }
                    }
                    val id = if (prior == null) writes.submit(intent, c, w).id else {
                        if (prior.state == WriteState.FAILED || prior.state == WriteState.RETRYING) writes.retry(prior.id, c)
                        prior.id
                    }
                    submitted[id] = row
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Keep this row selected. Other records are independent.
                }
            }
            if (submitted.isEmpty()) return failed

            // Wait once for the batch. Offline changes stay durable and a retry rejoins the same writes.
            withTimeoutOrNull(20_000L) {
                store.liveQuery({ it.table == StoreTable.WRITES }) {
                    store.reader.workspaceWrites(c.id, w.id).any {
                        it.id in submitted && (it.state == WriteState.SENDING || it.state == WriteState.QUEUED)
                    }
                }.first { pending -> !pending }
            }
            val feed = mutableMapOf<String, ViewStateRecord>()
            for ((id, row) in submitted) {
                if (store.reader.writeItem(id) != null) continue
                // A retired inbox command may also mean rejection or a stale version. Check the committed record.
                if (action == DeckAction.DONE && row.kind == DeckActivity.Kind.TASK) {
                    if (store.reader.task(w.id, row.recordId)?.state == "done") failed.remove(row.id)
                    runtime.sync.refreshTask(c, w, row.recordId, force = true)
                } else {
                    feed[row.id] = snapshot.viewState(row) ?: continue
                }
            }
            // View state is committed immediately after queue retirement, in a separate transaction.
            if (feed.isNotEmpty()) {
                var confirmed = emptySet<String>()
                withTimeoutOrNull(1_000L) {
                    store.liveQuery({ it.table == StoreTable.VIEW_STATES }) {
                        feed.filterValues { observed ->
                            action.confirmed(observed, store.reader.viewState(w.id, observed.resourceType, observed.resourceId))
                        }.keys
                    }.first { ids ->
                        confirmed = ids
                        ids.size == feed.size
                    }
                }
                failed.removeAll(confirmed)
            }
            return failed
        }
        override fun markAllRead(snapshot: DeckInboxSnapshot) {
            val runtime = model.active ?: return
            if (runtime.connection.id != c.id || runtime.connection.origin != c.origin ||
                runtime.connection.signerNpub != c.signerNpub || runtime.workspace.id != w.id ||
                runtime.workspace.appNpub != w.appNpub || runtime.workspace.accessRemoved ||
                model.viewLocked || model.identityState !is studio.otherstuff.ambulando.core.crypto.IdentityState.Unlocked) return
            model.act {
                val targets = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    snapshot.unreadFor(w.id, screen.scopeId, screen.channelId)
                }
                if (model.active === runtime) model.showDeckReadNotice(targets.size)
                val existing = runtime.store.reader.workspaceWrites(c.id, w.id).filter {
                    it.kind == WriteKind.VIEW_MARK && it.signerNpub == c.signerNpub &&
                        it.origin == c.origin && it.appNpub == w.appNpub
                }.associateBy { it.payloadObject["resources"] }
                // Typed multi-resource POST discards versions. Single PUT and generic view commands
                // both honour the observed position. Only confirmed writes change dots and badges.
                val failed = enqueueDeckReads(targets) { row ->
                    val intent = DeckAction.READ.personalWrite(row, bulk = true)
                    val prior = existing[intent.payload["resources"]]
                    if (prior == null) runtime.writes.submit(intent, c, w)
                    else if (prior.state in setOf(WriteState.FAILED, WriteState.RETRYING, WriteState.CONFLICT))
                        runtime.writes.retry(prior.id, c)
                }
                if (failed > 0 && model.active === runtime) model.showDeckReadNotice(targets.size, failed)
            }
        }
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
        override fun openTasksBoard() { model.openTasksBoard() }
        override fun showToolbox() { model.section = AppSection.TOOLBOX }
        override fun setPinned(pinned: Boolean, type: PinRecord.ResourceType, id: String) {
            model.setUpdatePinned(pinned, type, id)
        }
        override fun retryPinWrite(writeId: String) { model.act { model.writes.retry(writeId, c) } }
        override fun discardPinWrite(writeId: String) { model.act { model.store.writer.discardWrite(writeId) } }
    } }
    LaunchedEffect(c.id, w.id) { model.sync.refreshPins(c, w) }
    // The Inbox channel must still belong to the active context and be available; cached history is not access.
    val inboxChannel = model.channels.firstOrNull {
        it.id == model.context.channelId && it.scopeId == model.context.scopeId && !it.accessRemoved
    }?.takeIf { channel -> !w.accessRemoved && model.scopes.any { it.id == channel.scopeId && !it.accessRemoved } }
    DeckScreen(
        store = model.store,
        screen = screen,
        navigation = navigation,
        pins = pins.value,
        intents = intents,
        active = model.section == AppSection.DECK || model.section == AppSection.HOME,
        canvasEnabled = w.featureEnabled(WorkspaceFeatureFlags.CANVAS),
        onChannelOptions = inboxChannel?.let { channel -> { onChannelOptions(channel.id) } },
        newThread = { opened, current, close ->
            val gate = model.active?.writeActivity?.state?.collectAsState()
            DeckNewThread(model.store, opened, current, navigation, close, canSend = gate?.value?.open == true, channelError = channelLoadFailed(model, w.id), onRetry = model::retrySavedSend, onRemove = model::removeSavedSend, onCreated = { channelId, threadId -> intents.openInChat(channelId, threadId) },
                composer = { channelId, unsent, consumed, onEnqueued -> ConnectedChat(model, null, ComposeOnly(channelId, unsent, consumed, onEnqueued)) })
        },
        briefing = briefing,
        goals = goalsModel,
    )
    if (creatingGoal && goalsController != null) {
        GoalEditorDialog(null, onDismiss = { creatingGoal = false }) { name, description, start, target, _ ->
            val created = goalsController.create(Goal.create(name, description, start, target))
            creatingGoal = false
            services.open(WorkRoute.Goal(w.id, created.id))
        }
    }
}

/** Home and Deck use the same existing pin command and durable queue. */
internal fun AppModel.setUpdatePinned(pinned: Boolean, type: PinRecord.ResourceType, id: String) {
    val c = connection ?: return
    val w = workspace ?: return
    act {
        val old = store.reader.pin(c.id, w.id, type, id)
        writes.submit(WriteIntent(WriteKind.PIN_SET, id, buildJsonObject {
            put("resource_type", type.wire); put("pinned", pinned); put("expected_row_version", old?.rowVersion ?: 0); put("mutation_id", java.util.UUID.randomUUID().toString())
        }), c, w)
    }
}

/** Marks records read (Deck and Home share it): shown read at once, then the viewed positions are written in batches of up to 500. */
internal fun AppModel.markViewed(resources: List<ViewStateRecord>) {
    // A negative token is an explicitly unconfirmed cache, not a command observation.
    enqueueViewed(resources.filter { it.inboxVersion == null || it.supportsInbox })
}

private fun AppModel.enqueueViewed(observed: List<ViewStateRecord>) {
    // Files and the other kinds are written through different stores, so they are queued as separate writes.
    observed.partition { it.resourceType == ViewStateRecord.ResourceType.FILE }.toList().filter { it.isNotEmpty() }.forEach { kind -> kind.chunked(500).forEach { batch -> submit(WriteIntent(WriteKind.VIEW_MARK, null, buildJsonObject {
        put("resources", JsonArray(batch.map { row -> buildJsonObject { put("resource_type", row.resourceType.wire); put("resource_id", row.resourceId); put("viewed_activity_version", row.activityVersion.toString()); put("expected_inbox_version", row.inboxVersion ?: 0) } }))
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
    enqueueInboxChange(state, change)
}

private fun AppModel.enqueueInboxChange(state: ViewStateRecord, change: InboxChange) {
    if (!state.supportsInbox) return
    val version = state.inboxVersion ?: return
    val id = workspace?.id ?: return
    val sent = submit(WriteIntent(WriteKind.INBOX_STATE, state.resourceId, buildJsonObject {
        put("resource_type", state.resourceType.wire); put("resource_id", state.resourceId); put("activity_version", state.activityVersion.toString()); put("expected_inbox_version", maxOf(0L, version))
        when (change) {
            is InboxChange.Dismiss -> {
                dismissThrough(change.throughActivityVersion, change.markRead)
                if (change.markRead) put("optimistic_chat_done", true)
            }
            InboxChange.Restore -> put("dismissed_activity_version", JsonNull)
            InboxChange.MarkUnread -> put("unread", true)
        }
    }))
    if (sent && !(change is InboxChange.Dismiss && change.markRead)) act { store.writer.applyInboxLocally(id, state.resourceType, state.resourceId, change, state.activityVersion, state.inboxVersion) }
}

/** Called by a successfully rendered current preview, never by listing, download, or navigation. */
internal fun AppModel.filePreviewShown(displayed: studio.otherstuff.ambulando.core.transport.FileRecord) = act {
    val w = workspace ?: return@act
    if (w.accessRemoved || displayed.workspaceId != w.id) return@act
    val current = store.reader.file(w.id, displayed.id) ?: return@act
    if (current.rowVersion != displayed.rowVersion || current.sha256 != displayed.sha256 || current.accessRemoved) return@act
    val state = store.reader.viewState(w.id, ViewStateRecord.ResourceType.FILE, displayed.id) ?: return@act
    if (state.supportsInbox && (state.activityVersion > state.viewedActivityVersion || state.inboxUnreadActivityVersion != null)) markViewed(listOf(state))
}

@Composable
internal fun channelLoadFailed(model: AppModel, workspace: String): Boolean {
    val status by model.engine.status.collectAsState()
    val scope = model.context.scopeId
    return status.errors.keys.any {
        it.endsWith(WorkspaceSync.scopesKey(workspace)) ||
            (scope != null && it.endsWith(WorkspaceSync.channelsKey(workspace, scope)))
    }
}

internal fun AppModel.canStartThread(target: ChatTarget): Boolean {
    if (connection?.id != target.connectionId || workspace?.id != target.workspaceId || workspace?.accessRemoved != false) return false
    val row = channels.firstOrNull { it.id == target.channelId && !it.accessRemoved } ?: return false
    return scopes.any { it.id == row.scopeId && !it.accessRemoved } &&
        (context.scopeId == null || context.scopeId == row.scopeId) &&
        (context.channelId == null || context.channelId == row.id)
}

/**
 * Workspace Deck goals lifecycle: hydrates locally from SQLite immediately and on relevant store updates,
 * and schedules online refreshes through the workspace sync engine so they remain coordinated and cancellable.
 */
@Composable
private fun DeckGoalsRefresh(model: AppModel, goals: GoalsController) {
    val w = model.workspace ?: return
    val runtime = model.active ?: return
    LaunchedEffect(goals, runtime) {
        var lastGeneration = -1L
        runtime.activity.state.collect { snap ->
            if (snap.open && snap.generation != lastGeneration) {
                lastGeneration = snap.generation
                runCatching {
                    runtime.engine.perform("deck-goals", SyncPriority.VISIBLE) { goals.refresh() }
                }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            } else if (!snap.open) {
                goals.hydrate()
            }
        }
    }
    LaunchedEffect(goals, w.id) {
        model.store.changes.stream().collect { changes ->
            val relevant = changes.filter { it.workspaceId == null || it.workspaceId == w.id }
            if (relevant.any { it.table in setOf(StoreTable.FILES, StoreTable.CHANNELS, StoreTable.ACCESS, StoreTable.WORKSPACES) }) {
                goals.hydrate()
            }
            if (relevant.any { it.table == StoreTable.FILES } && runtime.activity.isOpen) {
                runCatching {
                    runtime.engine.perform("deck-goals", SyncPriority.BACKGROUND) { goals.refresh() }
                }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            }
        }
    }
}

// One local enqueue failure must not strand the rest of the user's selection.
internal suspend fun enqueueDeckReads(
    targets: List<ViewStateRecord>, enqueue: suspend (ViewStateRecord) -> Unit,
): Int {
    var failed = 0
    for (row in targets) {
        try {
            enqueue(row)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed++
        }
    }
    return failed
}
