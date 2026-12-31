package studio.otherstuff.ambulando.app

import studio.otherstuff.ambulando.app.voice.VoiceDraft
import studio.otherstuff.ambulando.app.voice.VoicePhase
import studio.otherstuff.ambulando.core.appdata.PART_BYTES
import studio.otherstuff.ambulando.core.transport.connectionWorkspace
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

import androidx.compose.runtime.*
import kotlinx.coroutines.*
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.store.markViewedLocally
import studio.otherstuff.ambulando.core.store.clearInboxUnreadLocally
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.*
import studio.otherstuff.ambulando.core.chat.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.context.WorkContext
import studio.otherstuff.ambulando.core.sample.SampleTower
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.core.workspaces.*
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Retained session owner. UI observes SQLite; all requests use the bounded sync engine. */
class AppModel(val environment: AppEnvironment, private val androidContext: android.content.Context, private val dependencies: AppSessionDependencies? = null, private val restoreInteractiveIdentity: Boolean = true) : studio.otherstuff.ambulando.app.background.BackgroundEntryPoint {
    internal val androidPush get() = if (BuildConfig.GRANDPARENT_CHAT) null else (androidContext.applicationContext as? AmbulandoApplication)?.push
    internal var pendingPushTap by mutableStateOf<Triple<String, String, Long>?>(null)
    /** Boundary id whose Manage Workspace > NStack Schema screen was asked for by the load pop-up or an Inbox / Chief of Staff card. */
    internal var nstackSchemaRequest by mutableStateOf<String?>(null)
    internal fun requestNStackSchema() { nstackSchemaRequest = activeBoundaryId }
    internal var pushDestination by mutableStateOf<Pair<String, studio.otherstuff.ambulando.core.notifications.NotificationDestination>?>(null)
    internal var pendingQuickCapture by mutableStateOf(false)
    internal fun quickCaptureIntent(intent: android.content.Intent?) {
        if (intent?.action == "studio.otherstuff.ambulando.QUICK_CAPTURE") pendingQuickCapture = true
    }
    internal fun pushTap(intent: android.content.Intent?) {
        if (environment.isSample || intent?.action != studio.otherstuff.ambulando.app.push.AndroidPush.TAP) return
        androidPush?.acceptFcmTap(intent)?.let { tap ->
            pendingPushTap = tap
            act { resolvePushTap() }
            return
        }
        val instance = intent.getStringExtra(studio.otherstuff.ambulando.app.push.AndroidPush.INSTANCE) ?: return
        val item = intent.getStringExtra(studio.otherstuff.ambulando.app.push.AndroidPush.ITEM) ?: return
        val seq = intent.getLongExtra(studio.otherstuff.ambulando.app.push.AndroidPush.SEQUENCE, 0)
        if (!isUUID(instance) || !isUUID(item) || seq <= 0) return
        // Only a pending intent issued for a locally accepted push can route. External activity intents confer no authority.
        val row = androidPush?.state?.all()?.firstOrNull { it.instance == instance && it.enabled && (it.seen[item] ?: 0) >= seq } ?: return
        pendingPushTap = Triple(row.instance, item, seq)
        act { resolvePushTap() }
    }
    private val pushTapLock = kotlinx.coroutines.sync.Mutex()
    private suspend fun resolvePushTap() { pushTapLock.withLock {
        val tap = pendingPushTap ?: return
        if (identityState !is IdentityState.Unlocked) return
        val row = androidPush?.state?.all()?.firstOrNull { it.instance == tap.first && it.enabled && it.signerNpub == identityState?.npub } ?: run { pendingPushTap = null; return }
        val entry = entries.firstOrNull { it.connection.id == row.connectionId && it.connection.origin == row.origin && it.connection.towerNpub == row.towerNpub && it.connection.signerNpub == row.signerNpub && it.workspace.id == row.workspaceId && it.workspace.appNpub == row.appNpub && !it.workspace.accessRemoved } ?: return
        try {
            // A fresh server read recomputes access. Never route directly from push channel/task/doc ids.
            val item = (towerAPI(entry.connection).notificationItem(row.workspaceId, row.appNpub, tap.second) as? NotificationChange.Upsert)?.item
            if (!entry.enabled) { entry.enabled = true; preferences = preferences.withEnabled(entry.id, true); WorkspaceCatalog.save(catalog, preferences) }
            activate(entry)
            if (activeBoundaryId != entry.id || pendingPushTap != tap) return
            val destination = item?.takeIf { it.accessible && it.status == "active" &&
                (it.expiresAt == null || runCatching { java.time.Instant.parse(it.expiresAt).isAfter(java.time.Instant.now()) }.getOrDefault(false))
            }?.let(studio.otherstuff.ambulando.core.notifications.NotificationRouting::destination)
                ?: studio.otherstuff.ambulando.core.notifications.NotificationDestination.Unavailable
            pushDestination = entry.id to destination
            pendingPushTap = null
            // Opening the alert does not change inbox read state; viewing the subject follows normal read bookkeeping.
        } catch (e: CancellationException) { throw e } catch (_: Exception) { showNotificationMessage("Could not verify this alert. Unlock and reconnect to retry.") }
    } }
    private val viewModelScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Work that must finish even though the screen that asked for it is already gone (a recreated activity, for example). */
    fun launchDetached(block: suspend () -> Unit) { viewModelScope.launch(kotlinx.coroutines.NonCancellable) { block() } }
    val garmin by lazy { studio.otherstuff.ambulando.app.garmin.GarminRemote(androidContext, this) }
    val voice by lazy { studio.otherstuff.ambulando.app.voice.VoiceRecorder(androidContext, File(environment.baseDir, "voice-recording"), environment.isSample) }
    val family by lazy { FamilyCoordinator(this) }
    val browser by lazy { studio.otherstuff.ambulando.app.browser.BrowserModel(androidContext) }
    val identity = dependencies?.identity ?: environment.identityService()
    /** Invited onboarding (existing signer only). Not available in sample data or the family build. */
    val onboarding by lazy { OnboardingHost(identity, transport, File(environment.baseDir, "onboarding")) }
    private val privateIndexRelay = dependencies?.indexRelay ?: studio.otherstuff.ambulando.core.discovery.OkHttpPrivateIndexRelay()
    var discoveredTowers by mutableStateOf(emptyList<studio.otherstuff.ambulando.core.discovery.DiscoveredTower>()); private set
    var towerDiscoveryBusy by mutableStateOf(false); private set
    var towerDiscoveryMessage by mutableStateOf(""); private set
    private var towerDiscoveryJob: Job? = null
    fun discoverTowers() {
        if (environment.isSample || BuildConfig.GRANDPARENT_CHAT || towerDiscoveryJob?.isActive == true || identityState !is IdentityState.Unlocked) return
        val expected = identityState?.npub
        discoveredTowers = emptyList()
        towerDiscoveryBusy = true
        towerDiscoveryMessage = "Discovering your NStacks…"
        towerDiscoveryJob = viewModelScope.launch {
            try {
                val result = studio.otherstuff.ambulando.core.discovery.TowerIndexDiscovery(identity, transport, privateIndexRelay).discover()
                if (identityState?.npub == expected && identityState is IdentityState.Unlocked) {
                    discoveredTowers = result.towers
                    towerDiscoveryMessage = "${result.towers.size} NStacks found. Choose a NStack, then explicitly enable a workspace." +
                        (if (result.skipped > 0) " Stale or inaccessible connections were skipped." else "") +
                        (if (result.partial) " Some relays were unavailable; retry to check again." else "")
                }
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                towerDiscoveryMessage = "NStack discovery timed out. Retry or enter an address."
            } catch (_: Exception) { towerDiscoveryMessage = "NStack discovery failed. Unlock and retry, or enter an address." }
            finally { towerDiscoveryBusy = false }
        }
    }
    private fun clearTowerDiscovery() {
        towerDiscoveryJob?.cancel(); towerDiscoveryJob = null
        discoveredTowers = emptyList(); towerDiscoveryBusy = false; towerDiscoveryMessage = ""
        indexPublicationJobs.values.forEach { it.cancel() }; indexPublicationJobs.clear()
        privateIndexMessages = emptyMap(); pendingIndexPublications = emptySet()
    }
    suspend fun connectDiscoveredTower(tower: studio.otherstuff.ambulando.core.discovery.DiscoveredTower) = connectTower(tower.origin, tower.towerNpub)

    var privateIndexMessages by mutableStateOf(emptyMap<String,String>()); private set
    var pendingIndexPublications by mutableStateOf(emptySet<String>()); private set
    private val indexPublicationJobs = HashMap<String,Job>()
    private fun indexPendingKey(entry: WorkspaceEntry) = studio.otherstuff.ambulando.core.discovery.NativeIndexOutbox.pendingKey(entry.id)
    fun retryPrivateWorkspaceIndex(entry: WorkspaceEntry) {
        if (environment.isSample || BuildConfig.GRANDPARENT_CHAT || identityState !is IdentityState.Unlocked || identityState?.npub != entry.connection.signerNpub || entries.none { it.id == entry.id } || !entry.enabled || entry.workspace.accessRemoved || indexPublicationJobs[entry.id]?.isActive == true) return
        indexPublicationJobs[entry.id] = viewModelScope.launch {
            val thisJob = currentCoroutineContext()[Job]
            try {
                val locator = studio.otherstuff.ambulando.core.discovery.privateLocator(entry.connection.origin,entry.workspace,entry.connection.towerNpub)
                identity.requireSigner(entry.connection.signerNpub)
                pendingIndexPublications = pendingIndexPublications + entry.id
                privateIndexMessages = privateIndexMessages + (entry.id to "Sharing your private workspace connection…")
                val publisher = studio.otherstuff.ambulando.core.discovery.NativeWorkspacePublisher(identity,transport,privateIndexRelay)
                studio.otherstuff.ambulando.core.discovery.NativeIndexOutbox(catalog,publisher).send(locator,entry.boundary)
                if (identityState is IdentityState.Unlocked && identityState?.npub == entry.connection.signerNpub && entries.any { it.id == entry.id } && entry.enabled) {
                    pendingIndexPublications = pendingIndexPublications - entry.id
                    privateIndexMessages = privateIndexMessages + (entry.id to "Private workspace connection verified on a relay.")
                }
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                privateIndexMessages = privateIndexMessages + (entry.id to "Workspace announcement pending. Connection is usable; retry publication.")
            } catch (_: Exception) {
                catalog.writer.setState(indexPendingKey(entry),catalog.reader.state(indexPendingKey(entry)) ?: "pending")
                pendingIndexPublications = pendingIndexPublications + entry.id
                privateIndexMessages = privateIndexMessages + (entry.id to "Workspace announcement pending. Connection is usable; retry publication.")
            } finally { if (indexPublicationJobs[entry.id] === thisJob) indexPublicationJobs.remove(entry.id) }
        }
    }

    /** Connections, discovered workspace lists and presentation preferences. Never content, drafts or queues (those live in partitions). */
    internal val selfNoteMutex = kotlinx.coroutines.sync.Mutex()
    val catalog = LocalStore(environment.storeFile.parentFile!!)
    val diagnostics = DiagnosticsLog(file = File(environment.baseDir, "diagnostics/connection.json"))
    /** The one bounded scheduler every workspace runtime shares (through its own scoped view). */
    val sharedEngine = SyncEngine(maxConcurrent = 4, reservedForeground = 1, maxPerGroup = 3, retryEvent = diagnostics::retry)
    private val sample = if (environment.isSample) SampleTower(File(environment.baseDir, "tower")) else null
    /** Sample data also has a second synthetic Tower serving the same workspace ids, so adding a Tower can be exercised on a device. */
    private val secondSample = if (environment.isSample) SampleTower(File(environment.baseDir, "tower2"), originUrl = "https://second.sample.invalid") else null
    private val sampleRouter = if (sample != null && secondSample != null) studio.otherstuff.ambulando.core.sample.SampleTowerRouter(listOf(sample, secondSample)) else null
    private val sharedFips = studio.otherstuff.ambulando.app.fips.FipsTransport(androidContext) { (identityState as? IdentityState.Unlocked)?.npub }
    private val sessionTransport = dependencies?.transport ?: sampleRouter ?: sharedFips
    val transport = ObservedTransport(if (BuildConfig.GRANDPARENT_CHAT) FamilyGuardTransport(sessionTransport, catalog, identity) else if (BuildConfig.TEST_FORK) OrdinaryForkTransport(sessionTransport) else sessionTransport, diagnostics)
    internal val secondSampleTower: SampleTower? get() = secondSample
    /** The in-process synthetic Tower of sample-data mode (null otherwise); connected tests move its documents as "someone else". */
    internal val sampleTower: SampleTower? get() = sample
    val transfers = if (environment.isSample) null else File(environment.baseDir, "Transfers").let { directory ->
        BackgroundTransfers(directory, studio.otherstuff.ambulando.app.background.WorkTransferBackend(androidContext, directory)).also { it.activate() }
    }
    /** Descriptor reads and connecting a Tower use the catalog; workspace content never does. */
    val catalogSync = WorkspaceSync(catalog, sharedEngine, identity, transport, transfers = transfers)
    private val streamTransport = dependencies?.streams ?: sampleRouter?.events ?: sharedFips
    private val storePool = WorkspaceStorePool(catalog, File(environment.storeFile.parentFile!!, "Workspaces"))
    val runtimes = WorkspaceRuntimes(catalog, storePool) { hook ->
        RuntimeEnvironment(
            sharedEngine, identity, transport, streamTransport, transfers, File(environment.baseDir, "attachments"),
            File(environment.baseDir, "uploads"), File(environment.baseDir, "composer-uploads"),
            studio.otherstuff.ambulando.core.profiles.RelayProfileSource(), Dispatchers.Main.immediate, hook,
            afterWikiCreate = { runtime, c, item, created -> bindCreatedWikiPage(runtime, c, item, created) },
            fileCacheRoot = File(androidContext.cacheDir, "AmbulandoFiles"),
            configureTransfers = if(environment.isSample) null else { boundary,panel -> transferPreferences(boundary.id,panel) },
            applicationRuntime = { connection, workspace, store -> coreApplicationRuntime(connection, workspace, store) },
            applicationDiscovery = { connection -> coreApplicationDiscovery(connection) },
            combinedDiscovery = { connection, typed -> combinedHostListing(connection, typed) },
            inboxInstallation = (dependencies?.inboxInstallation ?: studio.otherstuff.ambulando.core.appdata.InboxInstallation()).copy(cardNow = { if (environment.isSample) studio.otherstuff.ambulando.core.sample.SampleClock.NOW_MILLIS else System.currentTimeMillis() }),
        )
    }
    internal var inboxRecoveryGeneration by mutableStateOf(0L); private set
    private val networkReturn = NetworkReturn(androidContext, viewModelScope) {
        if (foreground && identityState is IdentityState.Unlocked) { resumeEnabled(force = true); refresh(); inboxRecoveryGeneration++ }
    }
    var foreground = true; private set
    fun foreground(active: Boolean) = act {
        foreground = active
        if (active && !environment.isSample) { androidPush?.launch { reconcile(this@AppModel) }; viewModelScope.launch { resolvePushTap() } }
        browser.updateLocked(!active || identityState !is IdentityState.Unlocked)
        browser.tabs.forEach { if (active) it.webView.onResume() else it.webView.onPause() }
        runStructureTicker(active)
        updateRuntimeVisibility()
        if (active) { networkReturn.start(); resumeEnabled(); refresh(); inboxRecoveryGeneration++ } else { networkReturn.stop() }
    }
    private var watchDelivery: studio.otherstuff.ambulando.app.voice.VoiceDestination? = null
    /** A watch recording keeps only its original workspace stream alive for the server acknowledgement. */
    fun watchDelivery(destination: studio.otherstuff.ambulando.app.voice.VoiceDestination?) = act {
        watchDelivery = destination
        updateRuntimeVisibility()
    }
    private suspend fun updateRuntimeVisibility() {
        runtimes.setForeground(foreground)
        if (!foreground) runtimeMap.values.firstOrNull { watchDelivery?.matches(it.connection, it.workspace) == true }?.setForeground(true)
    }
    private var structureTicker: kotlinx.coroutines.Job? = null
    /**
     * While the app is in front, the sidebar's scopes and channels of the workspace in view are re-read every minute even when
     * the event stream looks healthy, so a missed hint (a grant change, an archived channel) cannot leave the sidebar stale
     * until restart. Other enabled workspaces rely on their own streams; nothing else polls.
     */
    private suspend fun refreshPersonalApps(rt: studio.otherstuff.ambulando.core.workspaces.WorkspaceRuntime) {
        val connection = rt.connection
        if (!foreground || !connection.origin.startsWith("https://") || rt.workspace.accessRemoved || identityState?.npub != connection.signerNpub) return
        val library = studio.otherstuff.ambulando.core.crypto.AppsSync(environment.baseDir,catalog,connection.origin,
            connection.signerNpub,identity,transport) {
            active === rt && !viewLocked && identityState?.npub == connection.signerNpub
        }
        catalogSync.engine.enqueue(library.cacheKey,SyncPriority.BACKGROUND) { library.refresh() }
    }

    private fun runStructureTicker(active: Boolean) {
        structureTicker?.cancel(); structureTicker = null
        if (!active) return
        structureTicker = viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(STRUCTURE_RECONCILE_MILLIS)
                val rt = this@AppModel.active; val w = workspace
                if (foreground && rt != null && w != null && !w.accessRemoved && identityState is IdentityState.Unlocked) {
                    try { refreshPersonalApps(rt); rt.sync.refreshWorkspace(rt.connection, w, SyncPriority.BACKGROUND) } catch (e: CancellationException) { throw e } catch (_: Exception) { /* the next tick tries again */ }
                }
            }
        }
    }

    private val refresher = studio.otherstuff.ambulando.app.background.BackgroundRefresher(catalog, runtimes, identity)
    /** Opportunistic background window: enabled workspaces take turns (the start rotates each window), each within a share of the budget. */
    override suspend fun backgroundRefresh(budgetMillis: Long): Boolean = if (foreground) false else refresher.refresh(budgetMillis)
    override suspend fun finishSending(budgetMillis: Long): Boolean = refresher.finishSending(budgetMillis)

    // MARK: The workspace in front. Every property below delegates to its runtime; nothing here is workspace-qualified by hand.

    /** Runtimes that exist, mirrored into snapshot state for the UI. */
    var runtimeMap by mutableStateOf(emptyMap<String, WorkspaceRuntime>()); private set
    /** The boundary id of the workspace in front (persisted; empty selection is an explicit state). */
    var activeBoundaryId by mutableStateOf<String?>(null); private set
    val active: WorkspaceRuntime? get() = activeBoundaryId?.let { runtimeMap[it] }
    val activeEntry: WorkspaceEntry? get() = activeBoundaryId?.let { id -> entries.firstOrNull { it.id == id } }
    private val unattached: LocalStore by lazy { LocalStore(File(androidContext.cacheDir, "unattached-store-${java.util.UUID.randomUUID()}")) }
    /** The partition of the workspace in front (an empty store when none is: the catalog's frozen legacy content is never shown). */
    val store: LocalStore get() = active?.store ?: unattached
    /** The scoped scheduler of the workspace in front (its status and keys are its own); the shared engine when none is. */
    val engine: SyncScheduler get() = active?.engine ?: sharedEngine
    val sync: WorkspaceSync get() = active?.sync ?: catalogSync
    val outbox: OutboxSender get() = requireNotNull(active) { "No workspace is open" }.outbox
    val writes: WriteSender get() = requireNotNull(active) { "No workspace is open" }.writes
    val uploads: ComposerUploads get() = requireNotNull(active) { "No workspace is open" }.uploads
    val profileSync: studio.otherstuff.ambulando.core.profiles.ProfileSync get() = requireNotNull(active?.profileSync) { "No workspace is open" }
    /** Edit leases and document saves for every open editor of the workspace in front. */
    val documents: studio.otherstuff.ambulando.core.docs.DocumentSaveRunner get() = requireNotNull(active) { "No workspace is open" }.documents
    /** Downloaded files of the workspace in front: a cache rooted at its boundary, so equal ids elsewhere never share bytes. */
    fun fileCache(): FileCache = requireNotNull(requireNotNull(active) { "No workspace is open" }.fileCache)
    /** Unsaved board edits of the workspace in front, in its boundary's own directory. */
    fun boardDrafts(): studio.otherstuff.ambulando.core.surfaces.BoardDraftStore = studio.otherstuff.ambulando.core.surfaces.BoardDraftStore(boardDraftDirectory(requireNotNull(active) { "No workspace is open" }))
    fun htmlDraftFile(fileId: String): File {
        require(studio.otherstuff.ambulando.core.transport.isUUID(fileId))
        return File(boardDraftDirectory(requireNotNull(active) { "No workspace is open" }), "html-$fileId.json")
    }
    private fun boardDraftDirectory(runtime: WorkspaceRuntime) = File(File(environment.baseDir, "board-drafts"), runtime.boundary.id)
    /** Direct writes from screens (canvas, board, scopes, task tree): the workspace's own guarded, write-gated transport. */
    val workspaceTransport: HttpTransport get() = active?.directTransport ?: transport
    /** The workspace's own guarded read transport. */
    val readTransport: HttpTransport get() = active?.readTransport ?: transport
    /** Sent text attachments: version history, offline cache and durable local edits (connection- and workspace-qualified files). */
    private val textEdits = TextEditStore(File(environment.baseDir, "text-edits"))
    private val textServices = mutableMapOf<String, TextAttachmentService>()
    fun textAttachments(c: ConnectionRecord, workspaceId: String): TextAttachmentService {
        val key = TextCache.scopeKey(c.id, c.origin, c.signerNpub, workspaceId)
        return textServices.getOrPut(key) { TextAttachmentService(textEdits, TextCache(File(File(environment.baseDir, "text-cache-v2"), key)), c.signerNpub, c.id) }
    }
    val textAttachments: TextAttachmentService get() = textAttachments(requireNotNull(connection), requireNotNull(workspace).id)
    /** A Tower API for direct reads and writes of the workspace in front: its own guarded, write-gated transport only. */
    fun towerAPI(c: ConnectionRecord) = bindGoals(TowerAPI(TowerClient(TowerOrigin(c.origin), workspaceTransport, identity), transfers).also { it.appData = active?.appData }, c)
    /** Bumped whenever the account or workspace in front changes, so a slow wiki step cannot act in the wrong place. */
    var wikiContextEpoch = 0; private set

    /**
     * A page made by "create and link" exists on Tower: its id goes into the document that asked for it, before the creation write
     * is retired. An open editor on that document (of this account) receives the link itself and stores it as a durable draft;
     * otherwise the link goes through the draft-first save path. Anything that leaves the link unrecorded throws, which keeps the
     * write queued with the page's location; the retry finds the page already made and never makes a second one.
     */
    private suspend fun bindCreatedWikiPage(runtime: WorkspaceRuntime, c: ConnectionRecord, item: WriteItem, created: DocRecord) {
        val epoch = wikiContextEpoch
        if (item.connectionId != c.id || item.origin != c.origin || item.signerNpub != c.signerNpub || created.workspaceId != item.workspaceId) {
            throw studio.otherstuff.ambulando.core.docs.WikiBindError.NotReady
        }
        val source = item.string(studio.otherstuff.ambulando.core.docs.WikiCreate.SOURCE_KEY) ?: return
        val title = item.string(studio.otherstuff.ambulando.core.docs.WikiCreate.TITLE_KEY) ?: return
        val store = runtime.store
        if (runtime.connection.id != c.id) throw studio.otherstuff.ambulando.core.docs.WikiBindError.NotReady
        val workspace = store.reader.workspaces(c.id).firstOrNull { it.id == item.workspaceId && it.appNpub == item.appNpub }
            ?: throw studio.otherstuff.ambulando.core.docs.WikiBindError.NotReady
        val payload = item.payloadObject
        var changedBySomeoneElse = false
        val editor = studio.otherstuff.ambulando.core.docs.WikiEditors.editor(c.id, workspace.id, source)
        if (editor != null) {
            // The editor's own thread owns its text; the binding runs there.
            val outcome = withContext(Dispatchers.Main.immediate) {
                editor.bindWiki(title, created.id, payload.flexInt(studio.otherstuff.ambulando.core.docs.WikiCreate.OCCURRENCE_KEY),
                    payload.flexInt(studio.otherstuff.ambulando.core.docs.WikiCreate.EXPECTED_COUNT_KEY))
            }
            when (outcome) {
                studio.otherstuff.ambulando.core.docs.WikiEditorBinding.BOUND, studio.otherstuff.ambulando.core.docs.WikiEditorBinding.NOTHING_TO_BIND -> {}
                studio.otherstuff.ambulando.core.docs.WikiEditorBinding.NO_LONGER_REQUESTED -> changedBySomeoneElse = true
                studio.otherstuff.ambulando.core.docs.WikiEditorBinding.FAILED -> throw studio.otherstuff.ambulando.core.docs.WikiBindError.NotReady
            }
        } else {
            changedBySomeoneElse = studio.otherstuff.ambulando.core.docs.WikiBinder.complete(item, created, c, workspace, store,
                studio.otherstuff.ambulando.core.docs.RunnerAuthority(runtime.documents, c, workspace)) == studio.otherstuff.ambulando.core.docs.WikiBindOutcome.NoLongerRequested
        }
        // An offscreen workspace may finish its durable binding, but cannot navigate or show notices in another.
        if (epoch != wikiContextEpoch || activeBoundaryId != runtime.boundary.id) return
        if (changedBySomeoneElse) {
            notice = "“$title” was created, but the text changed while it was being made, so the link was not changed automatically. Link it from the document."
            return
        }
        // The request registry and the sheet it opens belong to the main thread; the write drain runs elsewhere.
        withContext(Dispatchers.Main.immediate) {
            studio.otherstuff.ambulando.core.docs.WikiRequests.created(payload.stringOrNull(studio.otherstuff.ambulando.core.docs.WikiCreate.REQUEST_KEY), created, c.id)
        }
    }

    private fun kotlinx.serialization.json.JsonObject.flexInt(key: String): Int? = flexibleInt(this[key])
    private fun kotlinx.serialization.json.JsonObject.stringOrNull(key: String): String? = (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
    var identityState by mutableStateOf<IdentityState?>(null); private set
    /** Every connection of this identity (one per Tower). */
    var connections by mutableStateOf(emptyList<ConnectionRecord>()); private set
    /** Every workspace any of those connections lists, in the saved order, with its presentation and runtime. */
    var entries by mutableStateOf(emptyList<WorkspaceEntry>()); private set
    var preferences by mutableStateOf(WorkspacePreferences()); private set
    val enabledEntries: List<WorkspaceEntry> get() = entries.filter { it.enabled }
    /** The connection and workspace in front (null while every workspace is paused). */
    val connection: ConnectionRecord? get() = activeEntry?.connection
    val workspace: WorkspaceRecord? get() = activeEntry?.workspace
    /** Workspaces of the connection in front, for callers that only choose among a Tower's workspaces. */
    val workspaces: List<WorkspaceRecord> get() = connection?.let { c -> entries.filter { it.connection.id == c.id }.map { it.workspace } } ?: emptyList()
    var scopes by mutableStateOf(emptyList<ScopeRecord>()); private set
    var channels by mutableStateOf(emptyList<ChannelRecord>()); private set
    /** Active workspace's Chief of Staff assignment (local-first, cleared on every workspace switch). */
    var chiefOfStaffAssignment by mutableStateOf<studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffAssignment?>(null); internal set
    internal val artefactFilters = mutableStateMapOf<String, Pair<String, String>>()
    var context by mutableStateOf(WorkContext.HOME); private set
    var section by mutableStateOf(AppSection.DECK)
    /** Incremented when Deck's "View all" asks Tasks to open directly on the Kanban board. */
    var tasksBoardRequest by mutableStateOf(0)
        private set

    fun openTasksBoard() {
        section = AppSection.TASKS
        tasksBoardRequest++
        refresh()
    }
    var notice by mutableStateOf<String?>(null); private set
    val canvasViewports = mutableStateMapOf<String, studio.otherstuff.ambulando.core.surfaces.CanvasViewport>()
    /** Where each conversation was left (by draft key) while the app runs, so returning to it keeps the reading position. */
    val chatPositions = HashMap<String, ChatPosition>()
    /** Last rows of recently left screens (see [ScreenSnapshots]); cleared on lock and workspace switch. */
    internal val screenSnapshots = ScreenSnapshots()
    var editorBoard by mutableStateOf<Pair<studio.otherstuff.ambulando.core.surfaces.BoardReference, String>?>(null)
    var editorDoc by mutableStateOf<String?>(null)
    /** A record the document editor asked to open on leaving (kind, id), consumed by the connected screen. */
    var pendingRecordOpen by mutableStateOf<Pair<String, String>?>(null)
    /** Sidebar intent survives the workspace-keyed shell being recreated. Bound to one exact runtime. */
    internal var sidebarDestination by mutableStateOf<Pair<String, String>?>(null)
    var showChat by mutableStateOf(true)
    var showAgents by mutableStateOf(true)
    /** Debug sample opt-in only; ordinary production cold startup opens Home. */
    var restoreNavigation = false
    private var hasActivatedWorkspace = false
    private var startupHomeBoundary: String? = null

    /** Skip old stacks exactly once, so Activity recreation and later workspace switches still restore normally. */
    internal fun takeRestoreSavedRoutes(boundaryId: String?): Boolean {
        if (boundaryId == null || startupHomeBoundary != boundaryId) return true
        startupHomeBoundary = null
        return false
    }
    /** The person's default for existing documents: View (the default) or Edit, which starts editing when one opens. */
    var documentOpensInEdit by mutableStateOf(false)
    /** The document whose automatic Edit already ran, so leaving the editor returns to its reader instead of re-entering. */
    var autoEditedDoc: String? = null
    var showContext by mutableStateOf(false)
    var viewLocked by mutableStateOf(false)
    var appearance by mutableStateOf(studio.otherstuff.ambulando.app.ui.theme.AppearancePreference.SYSTEM)
    private var observation: Job? = null
    private var chiefOfStaffObservation: Job? = null
    internal val threadArtefacts = mutableMapOf<String, ThreadArtefacts>()

    // Draft persistence and enqueue are ordered per conversation target, so a late draft cannot resurrect already-sent
    // text. Each target (and each edited message) has its own local lane: remote work never runs inside a lane, and one
    // conversation's commands never wait behind another's.
    private val composerLanes = HashMap<String, kotlinx.coroutines.channels.Channel<suspend () -> Unit>>()
    private fun composerLane(key: String, command: suspend () -> Unit) {
        val lane = composerLanes.getOrPut(key) {
            kotlinx.coroutines.channels.Channel<suspend () -> Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED).also { commands ->
                viewModelScope.launch {
                    // A command's own cancellation (a closed store, a cancelled Send) ends that command, never the lane.
                    for (next in commands) try { next() } catch (e: CancellationException) { currentCoroutineContext().ensureActive() } catch (e: Exception) { notice = ConnectionFailure.userMessage(e) }
                }
            }
        }
        lane.trySend(command)
    }
    private fun messageLane(connectionId: String, workspaceId: String, messageId: String) = "message:$connectionId:$workspaceId:$messageId"
    /** Runs [block] on [key]'s lane and returns its result to the caller (who may wait without holding the lane). */
    private suspend fun <T> inLane(key: String, block: suspend () -> T): T {
        val result = CompletableDeferred<T>()
        composerLane(key) { try { result.complete(block()) } catch (e: Throwable) { result.completeExceptionally(e) } }
        return result.await()
    }
    /** The runtime that owns a target's connection and workspace, however the screen has moved since (never "whatever is in front"). */
    private fun runtimeFor(connectionId: String, workspaceId: String): WorkspaceRuntime? =
        runtimeMap.values.firstOrNull { it.connection.id == connectionId && it.workspace.id == workspaceId }
    private fun ownerOf(target: ChatTarget): WorkspaceRuntime = runtimeFor(target.connectionId, target.workspaceId) ?: error("That workspace is not open on this device")
    fun saveDraft(target: ChatTarget, text: String, mentions: List<Mention> = emptyList()) {
        composerLane(target.draftKey) { ownerOf(target).store.writer.saveDraft(target, Draft(text, mentions)) }
    }
    /** An edit leaves the composer only after its canonical update is durably queued. */
    fun enqueueMessageEdit(target: ChatTarget, message: MessageRecord, encoded: studio.otherstuff.ambulando.core.chat.EncodedMentions, done: (Boolean) -> Unit) {
        composerLane(messageLane(target.connectionId, target.workspaceId, message.id)) {
            try {
                val owner = ownerOf(target)
                check(identityState is IdentityState.Unlocked && identityState?.npub == owner.connection.signerNpub) { "Unlock the original account to save." }
                val current = owner.store.reader.message(target.workspaceId, message.id) ?: error("This message is no longer available.")
                check(!owner.workspace.accessRemoved && !current.readOnly && !current.accessRemoved && !current.deleted && current.senderNpub == owner.connection.signerNpub) { "This message cannot be edited." }
                check(!owner.store.reader.isAccessRemoved(target.workspaceId, FlaggedTable.CHANNELS, target.channelId) &&
                    (target.threadId?.let { !owner.store.reader.isAccessRemoved(target.workspaceId, FlaggedTable.THREADS, it) } ?: true)) { "This conversation is no longer available." }
                check(owner.store.reader.workspaceWrites(target.connectionId, target.workspaceId, message.id).none { it.kind == WriteKind.MESSAGE_EDIT }) { "Resolve the queued edit before editing this message again." }
                owner.writes.submit(messageEditIntent(message, encoded), owner.connection, owner.workspace)
                done(true)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { notice = ConnectionFailure.userMessage(e); done(false) }
        }
    }
    /**
     * Resolves the fresh assignment and message remotely (outside any composer lane, so a slow read holds no draft or
     * send), then re-checks and makes the append-only edit on the message's lane, ordered with its composer edits.
     */
    internal fun tagChiefOfStaff(message: MessageRecord, npub: String, done: (String?) -> Unit) {
        val entry = activeEntry ?: return done("Workspace is not open.")
        val runtime = entry.runtime ?: return done("Workspace is not open.")
        val c = entry.connection; val w = entry.workspace
        val lane = messageLane(c.id, w.id, message.id)
        suspend fun checkAccess(current: MessageRecord) {
            check(activeEntry === entry && entry.enabled && !w.accessRemoved && identityState is IdentityState.Unlocked && identityState?.npub == c.signerNpub) { "Unlock the original workspace to save." }
            check(message.workspaceId == w.id && current.workspaceId == w.id && current.channelId == message.channelId &&
                canTagChiefMessage(message, c.signerNpub) && canTagChiefMessage(current, c.signerNpub)) { "This message cannot be edited." }
            check(!runtime.store.reader.isAccessRemoved(w.id, FlaggedTable.CHANNELS, current.channelId) && (message.effectiveThreadId ?: message.threadId)?.let { !runtime.store.reader.isAccessRemoved(w.id, FlaggedTable.THREADS, it) } != false) { "This conversation is no longer available." }
        }
        suspend fun noQueuedEdit() = check(runtime.store.reader.workspaceWrites(c.id, w.id, message.id).none { it.kind == WriteKind.MESSAGE_EDIT }) { "Resolve the queued edit before tagging this message again." }
        viewModelScope.launch {
            try {
                inLane(lane) { checkAccess(message); noQueuedEdit() }
                val assignment = runtime.store.reader.personalAgent(c, w)
                check(assignment != null && assignment.npub == npub) { "Your Chief of Staff changed. Reopen the message menu." }
                val current = withContext(Dispatchers.IO) { towerAPI(c).message(w.id, w.appNpub, message.id) } ?: error("This message is no longer available.")
                inLane(lane) {
                    // Identity, access and the edit queue may have changed during the remote reads.
                    checkAccess(current); noQueuedEdit()
                    val label = chiefTagName(npub, runtime.store.reader.people(c.id, w.id).person(npub), assignment.displayName)
                    runtime.store.writer.upsertMessages(listOf(current))
                    check(runtime.store.reader.personalAgent(c, w)?.npub == npub) { "Your Chief of Staff changed. Reopen the message menu." }
                    chiefTagIntent(current, Mention(MentionType.AGENT, npub, label))?.let { runtime.writes.submit(it, c, w) }
                }
                done(null)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { done(e.message ?: "Could not save the tag. The original message is unchanged.") }
        }
    }
    /**
     * One Send of one exact target. It is [Phase.PREPARING] while remote artefact context is read; [cancel] can stop it
     * only then. Committing (the local authority re-check and the durable enqueue) starts on the target's lane by claiming
     * [Phase.COMMITTING], so a cancel either wins before that (nothing is ever queued) or is refused (the message is queued).
     */
    class PendingSend internal constructor(val target: ChatTarget) {
        enum class Phase { PREPARING, COMMITTING, ENQUEUED, CANCELLED, FAILED }
        private val state = java.util.concurrent.atomic.AtomicReference(Phase.PREPARING)
        /** The observable phase (the atomic state is the authority). */
        var phase by mutableStateOf(Phase.PREPARING); private set
        internal var job: Job? = null
        /** Completes with the final phase: [Phase.ENQUEUED], [Phase.CANCELLED] or [Phase.FAILED]. */
        val outcome = CompletableDeferred<Phase>()
        /** True when this Send is stopped and nothing will be queued; false when it is already committing or finished. */
        fun cancel(): Boolean {
            if (!state.compareAndSet(Phase.PREPARING, Phase.CANCELLED)) return false
            phase = Phase.CANCELLED
            job?.cancel()
            return true
        }
        internal fun beginCommit(): Boolean = state.compareAndSet(Phase.PREPARING, Phase.COMMITTING).also { if (it) phase = Phase.COMMITTING }
        internal fun finish(final: Phase) {
            // A claimed commit that ends without enqueueing (its transaction did not complete) failed; it was not cancelled.
            val result = if (final == Phase.CANCELLED && state.get() == Phase.COMMITTING) Phase.FAILED else final
            state.set(result); phase = result
            outcome.complete(result)
        }
    }

    /** At most one Send per exact target (full boundary and conversation), whichever composer started it. */
    private val pendingSends = mutableStateMapOf<String, PendingSend>()
    private fun sendKey(boundary: WorkspaceBoundary, target: ChatTarget) = "${boundary.id}|${target.draftKey}"
    fun pendingSend(target: ChatTarget, connection: ConnectionRecord, workspace: WorkspaceRecord): PendingSend? =
        pendingSends[sendKey(WorkspaceBoundary.of(connection, workspace), target)]
    /** Cancels [pending] if it has not started committing, and says truthfully whether anything will be sent. */
    fun cancelSend(pending: PendingSend): Boolean = pending.cancel().also { stopped ->
        notice = if (stopped) "Send cancelled. Nothing was sent; your draft is kept." else "Can't cancel now: this message is being queued. If it can't be queued, your draft is kept and you'll see why."
    }
    private fun outboxOwner(item: OutboxItem): WorkspaceRuntime {
        val owner = ownerOf(item.target)
        check(owner === active && identityState is IdentityState.Unlocked &&
            item.signerNpub == identityState?.npub && item.signerNpub == owner.connection.signerNpub &&
            item.origin == owner.connection.origin && item.appNpub == owner.workspace.appNpub) {
            "Open the original workspace with its account to manage this send."
        }
        return owner
    }

    internal suspend fun retrySavedSend(item: OutboxItem) {
        try {
            val owner = outboxOwner(item)
            check(owner.canSend) { "Waiting for workspace connection and verification" }
            val current = owner.store.reader.outboxItem(item.id)?.takeIf { it.target == item.target } ?: return
            when (current.state) {
                OutboxState.FAILED, OutboxState.RETRYING -> owner.outbox.retry(current.id, owner.connection)
                OutboxState.AWAITING_SIGNATURE, OutboxState.QUEUED -> owner.outbox.kick(owner.connection)
                OutboxState.SENDING -> Unit
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            notice = ConnectionFailure.userMessage(e)
        }
    }

    internal suspend fun removeSavedSend(item: OutboxItem, restoreDraft: Boolean): OutboxRemoval.Removed? {
        return try {
            val result = inLane(item.target.draftKey) {
                val owner = outboxOwner(item)
                val removal = owner.outbox.discard(item.id, restoreDraft, item.request)
                // A delayed retry may have been holding later messages in this conversation.
                if (removal is OutboxRemoval.Removed && owner.canSend) owner.outbox.kick(owner.connection)
                removal
            }
            notice = when (result) {
                is OutboxRemoval.Removed -> return result
                OutboxRemoval.Missing -> "This send is no longer in the queue."
                OutboxRemoval.SendMayHaveStarted -> "This message may already be sending or delivered. The saved send is kept."
                OutboxRemoval.DraftOccupied -> "Finish your current draft first. Both messages are kept."
                OutboxRemoval.CannotRestore -> "This message’s attachments or context could not be restored. The saved send is kept."
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            notice = ConnectionFailure.userMessage(e)
            null
        }
    }

    /** Removes one queued/stalled send from any accessible workspace of the active unlocked account (See queue). */
    internal suspend fun removeQueuedSend(item: OutboxItem): OutboxRemoval {
        return try {
            val result = inLane(item.target.draftKey) {
                val owner = ownerOf(item.target)
                check(identityState is IdentityState.Unlocked &&
                    item.signerNpub == identityState?.npub && item.signerNpub == owner.connection.signerNpub &&
                    item.origin == owner.connection.origin && item.appNpub == owner.workspace.appNpub &&
                    !owner.workspace.accessRemoved) {
                    "Unlock the original account to manage this queued send."
                }
                val removal = owner.outbox.discard(item.id, restoreDraft = false, confirmedRequest = item.request)
                if (removal is OutboxRemoval.Removed && owner.canSend) owner.outbox.kick(owner.connection)
                removal
            }
            when (result) {
                is OutboxRemoval.Removed -> Unit
                OutboxRemoval.Missing -> notice = "This send is no longer in the queue."
                OutboxRemoval.SendMayHaveStarted -> notice = "This message may already be sending or delivered. The saved send is kept."
                OutboxRemoval.DraftOccupied -> notice = "Finish your current draft first. Both messages are kept."
                OutboxRemoval.CannotRestore -> notice = "This message’s attachments or context could not be restored. The saved send is kept."
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            notice = ConnectionFailure.userMessage(e)
            OutboxRemoval.SendMayHaveStarted
        }
    }

    /** Removes one non-active failed/interrupted composer upload while preserving surrounding draft text. */
    internal fun removeQueuedComposerUpload(upload: ComposerUpload): Boolean {
        if (upload.isActive) return false
        val owner = runtimeFor(upload.target.connectionId, upload.target.workspaceId) ?: return false
        if (identityState !is IdentityState.Unlocked || identityState?.npub != owner.connection.signerNpub || owner.workspace.accessRemoved) return false
        if (upload.appNpub != owner.workspace.appNpub) return false
        return owner.uploads.removeFailedOrPersisted(upload.id, upload.target, upload.token)
    }

    /** Removes one non-active queued/failed file upload write for the active unlocked account. */
    internal suspend fun removeQueuedFileUpload(item: WriteItem): Boolean {
        return try {
            val owner = runtimeFor(item.connectionId, item.workspaceId) ?: return false
            check(identityState is IdentityState.Unlocked &&
                item.signerNpub == identityState?.npub && item.signerNpub == owner.connection.signerNpub &&
                item.origin == owner.connection.origin && item.appNpub == owner.workspace.appNpub &&
                !owner.workspace.accessRemoved) {
                "Unlock the original account to manage this queued upload."
            }
            val current = owner.store.reader.writeItem(item.id) ?: return false
            if (current.kind != WriteKind.FILE_UPLOAD || current.state == WriteState.SENDING) {
                notice = "This upload is active right now and cannot be removed."
                return false
            }
            owner.writes.discard(current)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            notice = ConnectionFailure.userMessage(e)
            false
        }
    }

    /** The target's stored draft once every composer command queued before this call has been applied. */
    internal suspend fun settledDraft(target: ChatTarget): Draft? = inLane(target.draftKey) { ownerOf(target).store.reader.draft(target) }
    /** Test seam: runs on the lane after a Send has claimed its commit and before its authority re-check and enqueue. */
    internal var sendCommitProbe: (suspend (ChatTarget) -> Unit)? = null

    /**
     * Sends in three steps. On the target's lane, the composer's text is saved exactly as pressed and captured with its
     * draft revision and staged attachments. Remote artefact preparation then runs outside every lane (cancellable), so
     * drafts and sends here and in any other conversation keep flowing. Back on the lane, the Send claims its commit,
     * re-checks the original identity, workspace and conversation authority, and enqueues exactly the captured message and
     * attachments; a draft composed after Send keeps its text and later attachments. A refused re-check queues nothing and
     * keeps the draft. While one Send of a target is pending, another for the same target is refused (returned unchanged).
     */
    fun send(target: ChatTarget, text: String, connection: ConnectionRecord, workspace: WorkspaceRecord, mentions: List<Mention> = emptyList(), prepareArtefacts: suspend () -> String? = { null }, sendFinished: () -> Unit = {}, sendFailed: ((Exception) -> Unit)? = null, enqueued: (String) -> Unit = {}, accepted: () -> Unit): PendingSend {
        val boundary = WorkspaceBoundary.of(connection, workspace)
        val key = sendKey(boundary, target)
        pendingSends[key]?.let { existing ->
            notice = "A Send is still in progress in this conversation. Your draft is kept."
            return existing
        }
        fun owner() = runtimeMap.values.firstOrNull { it.boundary == boundary } ?: error("That workspace is not open on this device")
        /** The original target's local authority, never whichever workspace is in front now. */
        suspend fun authorised(): WorkspaceRuntime {
            check(target.connectionId == connection.id && target.workspaceId == workspace.id) { "This conversation belongs to another workspace." }
            val entry = entries.firstOrNull { it.boundary == boundary } ?: error("That workspace was removed from this device. Nothing was sent; your draft is kept.")
            val owner = owner()
            val unlocked = identityState as? IdentityState.Unlocked
            check(unlocked != null && unlocked.npub == connection.signerNpub && entry.connection.signerNpub == connection.signerNpub) { "Unlock the original account to send. Nothing was sent; your draft is kept." }
            check(entry.enabled) { "That workspace is paused. Nothing was sent; your draft is kept." }
            check(!entry.workspace.accessRemoved && !owner.workspace.accessRemoved) { "You no longer have access to that workspace. Nothing was sent; your draft is kept." }
            check(!owner.store.reader.isAccessRemoved(workspace.id, FlaggedTable.CHANNELS, target.channelId) &&
                target.threadId?.let { !owner.store.reader.isAccessRemoved(workspace.id, FlaggedTable.THREADS, it) } != false) { "This conversation is no longer available. Nothing was sent; your draft is kept." }
            return owner
        }
        val pending = PendingSend(target)
        pendingSends[key] = pending
        pending.job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var final = PendingSend.Phase.FAILED
            try {
                // Nothing stored at Send means any draft found at enqueue is newer (revision -1 never matches a row).
                val snapshot = inLane(target.draftKey) { owner().store.writer.captureDraft(target, Draft(text, mentions)) }
                    ?: Draft("", emptyList(), revision = -1)
                val context = prepareArtefacts()
                // Once claimed on the lane the commit always finishes there (never cancelled midway), so a Send is
                // never reported cancelled after its message was queued, and a cancel before the claim queues nothing.
                val item = withContext(kotlinx.coroutines.NonCancellable) {
                    inLane(target.draftKey) {
                        if (!pending.beginCommit()) throw CancellationException("Send cancelled")
                        sendCommitProbe?.invoke(target)
                        val owner = authorised()
                        // Attachments are the captured ones still staged now (one removed meanwhile is not sent).
                        val staged = owner.store.reader.draft(target)?.attachments.orEmpty()
                        val attachments = snapshot.attachments.mapNotNull { sent -> staged.firstOrNull { it.id == sent.id } }
                        owner.outbox.send(text, mentions, target, connection, workspace, attachments, artefactContext = context, expectedDraft = snapshot)
                    }
                }
                final = PendingSend.Phase.ENQUEUED
                accepted()
                // The durable row owns the exact request id and captured context across every retry.
                item?.let { enqueued(it.id) }
            } catch (e: CancellationException) { final = PendingSend.Phase.CANCELLED; throw e }
            catch (e: Exception) { if (sendFailed != null) sendFailed(e) else notice = ConnectionFailure.userMessage(e) }
            finally {
                if (pendingSends[key] === pending) pendingSends.remove(key)
                pending.finish(final)
                sendFinished()
            }
        }
        pending.job!!.start()
        return pending
    }
    private var backupJob: Job? = null
    var voiceBackupWaiting by mutableStateOf(false)
        private set

    private fun voiceOwner(draft: VoiceDraft) = runtimeMap.values.firstOrNull {
        draft.destination.matches(it.connection, it.workspace) &&
            identityState is IdentityState.Unlocked && identityState?.npub == draft.destination.signerNpub
    }

    private suspend fun rememberSession(draft: VoiceDraft, session: String) = withContext(Dispatchers.Main.immediate) {
        val current = requireNotNull(voice.state.value)
        check(current.id == draft.id && current.liveBackup)
        if (current.backupSession != session) voice.drafts.save(current.copy(backupSession = session, backedUp = 0))
    }

    // No network slot is held waiting for the microphone. Each pass reconciles
    // the original mutation and snapshots the full parts available at that point.
    internal fun beginVoiceBackup() {
        val draft = voice.state.value?.takeIf { it.liveBackup } ?: return
        backupJob?.cancel()
        voiceBackupWaiting = false
        backupJob = viewModelScope.launch {
            val file = voice.drafts.audio(draft)
            while (isActive) {
                delay(5000)
                val current = voice.state.value ?: break
                if (current.id != draft.id || current.phase != VoicePhase.RECORDING) break
                if (file.length() - current.backedUp < PART_BYTES + 8192) continue
                try {
                    val owner = requireNotNull(voiceOwner(current))
                    val client = requireNotNull(owner.largeTransfers)
                    if (client.panel.wifiOnly.value && !client.panel.onWifi()) {
                        voiceBackupWaiting = true
                        continue
                    }
                    owner.engine.perform("backup:${draft.id}", SyncPriority.BACKGROUND) {
                        client.backupRecording(draft.destination.channelId, draft.id, file,
                            { rememberSession(draft, it) }) { bytes ->
                            withContext(Dispatchers.Main.immediate) {
                                voice.state.value?.takeIf { it.id == draft.id && it.backedUp < bytes }?.let {
                                    voice.drafts.save(it.copy(backedUp = bytes))
                                }
                            }
                        }
                    }
                    voiceBackupWaiting = false
                } catch (_: Exception) {
                    ensureActive()
                    voiceBackupWaiting = true
                    delay(25000)
                }
            }
        }
    }

    fun discardVoice() {
        val draft = voice.state.value
        backupJob?.cancel()
        voice.cancel()
        if (draft == null || !draft.liveBackup) return
        val session = draft.backupSession ?: return
        val owner = voiceOwner(draft) ?: return
        viewModelScope.launch {
            try {
                owner.engine.perform("abort:${draft.id}", SyncPriority.USER) {
                    owner.largeTransfers?.abortRecording(draft.destination.channelId, session)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Offline or revoked. NStack expires abandoned sessions. */ }
        }
    }

    private var voiceSendJob: Job? = null
    /** All upload and message authority comes from the original recording, never the active navigation. */
    var savedVoiceNote by mutableStateOf<Pair<String,FileRecord>?>(null)
        private set
    fun dismissVoiceNote() { savedVoiceNote=null }
    fun sendVoice(enqueued: (String) -> Unit = {}) = submitVoice(false,enqueued)
    fun saveVoiceNote() = submitVoice(true) {}
    private fun submitVoice(asNote:Boolean,enqueued:(String)->Unit) {
        if (voiceSendJob?.isActive == true) return
        val currentDraft=voice.state.value ?: return
        if((currentDraft.publishAsNote || currentDraft.liveBackup) && !asNote) return
        val draft=currentDraft.copy(publishAsNote=asNote)
        if (draft.phase != studio.otherstuff.ambulando.app.voice.VoicePhase.REVIEW && draft.phase != studio.otherstuff.ambulando.app.voice.VoicePhase.INTERRUPTED) return
        // Reserve synchronously before metadata IO; observers must not mistake preparation for upload failure.
        voice.drafts.save(draft.copy(phase = studio.otherstuff.ambulando.app.voice.VoicePhase.SENDING, error = null))
        voiceSendJob = viewModelScope.launch {
            try {
                if (draft.liveBackup) backupJob?.cancelAndJoin()
                val destination = draft.destination
                val owner = runtimeMap.values.firstOrNull { destination.matches(it.connection, it.workspace) }
                    ?: error("Open the original account and workspace to send this recording.")
                check(identityState is IdentityState.Unlocked && identityState?.npub == destination.signerNpub) { "Unlock the original account to send." }
                if (owner.store.reader.state("outbox.producer.${draft.id}") != null) {
                    voice.drafts.clear(); owner.outbox.kick(owner.connection); enqueued(draft.id); return@launch
                }
                val file = voice.drafts.audio(draft)
                check(file.isFile && file.length() in 1..(32L * 1024 * 1024)) { "Recording is missing or too large. Cancel and record again." }
                val duration = withContext(Dispatchers.IO) {
                    if (draft.liveBackup) return@withContext studio.otherstuff.ambulando.app.voice.recoverAdts(file)
                    val metadata = android.media.MediaMetadataRetriever()
                    try {
                        metadata.setDataSource(file.absolutePath)
                        check((metadata.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0) > 0) { "Audio could not be recovered. Cancel and record again." }
                    } finally { metadata.release() }
                    draft.elapsedMillis
                }
                owner.engine.perform("voice:${draft.id}", SyncPriority.USER) {
                    if(asNote) {
                        val client=requireNotNull(owner.largeTransfers)
                        val note=client.publishRecording(destination.channelId,destination.threadId,draft.replacementMutation ?: draft.id,file,duration,draft.liveBackup) {
                            rememberSession(draft, it)
                        }
                        check(voice.state.value?.id==draft.id)
                        voice.drafts.clear()
                        savedVoiceNote=owner.boundary.id to note
                        return@perform
                    }
                    val api = TowerAPI(TowerClient(TowerOrigin(destination.origin), owner.directTransport, identity), transfers)
                    // Tower authorizes the message attachment in the original channel; do not pre-register a File.
                    val bytes = withContext(Dispatchers.IO) { file.readBytes() }
                    val previous = draft.objectId?.let { id -> draft.uploadURL?.let { PreparedObject(id, it) } }
                    val uploadContext = studio.otherstuff.ambulando.core.appdata.FreshCoreMessagingContext(
                        studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary(destination.origin,destination.signerNpub,destination.appNpub,destination.workspaceId), destination.channelId,draft.id)
                    val objectId = withContext(uploadContext) {
                        val large=owner.largeTransfers
                        if(large!=null && bytes.size>8_388_608 && previous==null) {
                            large.uploadChat(studio.otherstuff.ambulando.core.chat.ComposerUploadJob(draft.id,destination.target,destination.appNpub,
                                file,"audio/mp4",draft.filename,studio.otherstuff.ambulando.core.nostr.Sha256Hex.of(bytes),null) {})
                        } else api.store(destination.workspaceId, destination.appNpub, bytes, "audio/mp4", draft.filename, previous) { prepared ->
                            voice.drafts.save(requireNotNull(voice.state.value).copy(objectId = prepared.objectId, uploadURL = prepared.uploadURL, fileId = null))
                        }
                    }
                    // Atomic producer receipt prevents a crash between enqueue and clearing the audio from creating another message.
                    owner.store.writer.enqueueSend(destination.target, destination.origin, destination.signerNpub, destination.appNpub,
                        studio.otherstuff.ambulando.app.voice.voiceMessageBody(draft, objectId), emptyList(), attachments = listOf(owner.outbox.retainUploadedAudio(draft.id, bytes, draft.filename, objectId)),
                        id = draft.id, preserveDraft = true, once = true)
                    voice.drafts.clear()
                    owner.outbox.kick(owner.connection)
                    enqueued(draft.id)
                }
            } catch (e: CancellationException) { voice.fail("Send interrupted. Recording kept; retry when the original workspace is ready."); throw e }
            catch (e: Exception) {
                if (draft.liveBackup && e is studio.otherstuff.ambulando.core.appdata.RecordingExpired && voice.state.value?.id == draft.id) {
                    voice.drafts.save(draft.copy(phase = VoicePhase.REVIEW, backupSession = null, backedUp = 0,
                        replacementMutation = java.util.UUID.randomUUID().toString(),
                        error = "Backup expired. Retry to upload from this phone."))
                } else voice.fail("Recording kept. " + (e.message ?: "Send failed. Retry when connected."))
            }
        }
    }
    /** Pasted text becomes a staged `.txt` attachment (ordered with draft saves and sends). */
    fun addPastedText(target: ChatTarget, text: String, added: (PendingAttachment) -> Unit) {
        composerLane(target.draftKey) { added(ownerOf(target).outbox.addDraftText(target, text)) }
    }
    fun removeDraftAttachment(target: ChatTarget, id: String) { composerLane(target.draftKey) { ownerOf(target).outbox.removeDraftText(target, id) } }
    fun saveDraftAttachment(target: ChatTarget, id: String, text: String, filename: String, done: (Boolean) -> Unit) {
        composerLane(target.draftKey) {
            try { done(ownerOf(target).outbox.replaceDraftText(target, id, text, filename) != null) }
            catch (e: CancellationException) { throw e } catch (e: Exception) { done(false) }
        }
    }
    /** Finishes a saved local edit of a sent attachment and reports its stored state. */
    fun saveSentEdit(editId: String, done: (TextEdit) -> Unit) {
        val c = connection ?: return
        viewModelScope.launch {
            try {
                val edit = textEdits.get(editId) ?: return@launch
                require(edit.connectionId == c.id && edit.backendOrigin == c.origin) { "Connection changed" }
                done(textAttachments(c, edit.workspaceId).save(towerAPI(c), editId))
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                notice = ConnectionFailure.userMessage(e)
                textEdits.get(editId)?.let { done(it.copy(message = "Could not persist this save. Your previous local copy is kept; retry.")) }
            }
        }
    }
    private suspend fun resumeTextEdits(c: ConnectionRecord) {
        for (edit in textEdits.list()) if (edit.connectionId == c.id && edit.backendOrigin == c.origin && !edit.localOnly && edit.state == TextEditState.PENDING) textAttachments(c, edit.workspaceId).save(towerAPI(c), edit.id)
    }

    init {
        File(androidContext.cacheDir, "diagnostics/connection.txt").delete()
        // Every runtime that appears gets its notification-notice collector; only the one in front may show a notice.
        viewModelScope.launch {
            runtimes.runtimes.collect { map ->
                runtimeMap = map
                for (entry in entries) entry.runtime = map[entry.id]
                for (runtime in map.values) watchNotices(runtime)
            }
        }
        act {
            if (restoreInteractiveIdentity) identity.resumeSession()
            identityState = identity.state()
            if (sample != null) {
                if (identityState == IdentityState.None) {
                    val secret = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
                    try { identityState = identity.importIdentity(studio.otherstuff.ambulando.core.nostr.Bech32.encode("nsec", secret), "123456") }
                    finally { secret.fill(0) }
                } else if (identityState is IdentityState.Locked) identityState = identity.unlock("123456")
                sample.prepare(identityState!!.npub!!)
                secondSample?.prepare(identityState!!.npub!!)
            }
            restore()
            if (sample != null && connections.isEmpty()) connect(sample.origin.url)
        }
    }

    private val noticeWatchers = HashSet<String>()
    private fun watchNotices(runtime: WorkspaceRuntime) {
        if (!noticeWatchers.add(runtime.boundary.id + "|" + runtime.store.path)) return
        viewModelScope.launch {
            runtime.writes.notificationNotices.collect { n ->
                if (activeBoundaryId != runtime.boundary.id || n.connectionId != runtime.connection.id) return@collect
                notificationMessage = when (n.kind) {
                    NotificationNotice.Kind.CHANGED_ELSEWHERE -> "That notification had new activity, so your change was not applied. It is unread again."
                    NotificationNotice.Kind.REJECTED -> "NStack rejected that change and the notifications were reloaded."
                }
                if (identityState is IdentityState.Unlocked) act { runtime.sync.refreshNotifications(runtime.connection, runtime.workspace, SyncPriority.USER, force = true) }
            }
        }
    }

    /** Feedback about a notification action that did not apply as tapped (shown in the inbox until dismissed). */
    var notificationMessage by mutableStateOf<String?>(null); private set
    fun dismissNotificationMessage() { notificationMessage = null }
    fun showNotificationMessage(text: String) { notificationMessage = text }
    /** Reloads the inbox now (the refresh button, or opening it). */
    fun refreshNotifications(force: Boolean = true) {
        val rt = active ?: return; val w = workspace ?: return
        if (identityState !is IdentityState.Unlocked || w.accessRemoved) return
        act { rt.sync.refreshNotifications(rt.connection, w, SyncPriority.USER, force) }
    }
    /** Queues a read / dismiss / archive change for one notification, checked against the version the user saw. Needs the identity unlocked (signed write). */
    fun changeNotification(id: String, patch: studio.otherstuff.ambulando.core.transport.NotificationPatch, observed: ObservedNotification): Boolean {
        val rt = active ?: return false; val w = workspace ?: return false
        if (identityState !is IdentityState.Unlocked || w.accessRemoved) return false
        act { rt.writes.submitNotificationState(rt.connection, w, id, patch, observed) }; return true
    }
    /** Applies one bulk change to what the user has seen (up to the observed sequence); newer arrivals are untouched. */
    fun bulkNotifications(op: studio.otherstuff.ambulando.core.transport.NotificationBulkOp, upToSeq: Long, category: String? = null): Boolean {
        val rt = active ?: return false; val w = workspace ?: return false
        if (identityState !is IdentityState.Unlocked || w.accessRemoved) return false
        act { rt.writes.submitNotificationBulk(rt.connection, w, op, upToSeq, category) }; return true
    }
    fun loadArchivedNotifications() {
        val rt = active ?: return; val w = workspace ?: return
        if (identityState !is IdentityState.Unlocked || w.accessRemoved) return
        act { rt.sync.loadArchivedNotifications(rt.connection, w) }
    }

    internal fun showDeckReadNotice(count: Int, failed: Int = 0) {
        notice = if (failed > 0) "Couldn’t queue $failed of $count read updates. Try Mark all as read again."
            else if (count == 0) "No synced unread activity here."
            else "Marking activity as read. Unconfirmed items stay unread. Check Sync for failed changes."
    }
    /** Reports a failed background action that outlived the screen which started it. */
    fun showNotice(text: String) { notice = text }
    fun clearNotice() { notice = null }

    // MARK: sync encryption (nstack-sync-v1) setup and key custody. Every action needs the unlocked identity and sends only wraps and structure.
    /** The newest secret invitation code made on this device, shown once to be shared out of band. Never stored or sent anywhere. */
    var syncInviteCode by mutableStateOf<String?>(null); private set
    fun clearSyncInvite() { syncInviteCode = null }
    private suspend fun <T> syncAdmin(c: ConnectionRecord, block: suspend (TowerClient, studio.otherstuff.ambulando.core.wsenc.Nip44) -> T): T {
        val nip44 = studio.otherstuff.ambulando.core.wsenc.unlockedNip44(identity, c.signerNpub) ?: throw IdentityError.Locked
        return block(towerAPI(c).client, nip44)
    }
    /** A fresh workspace whose private fields and files are encrypted on this device. Existing workspaces are never converted. */
    fun createEncryptedWorkspace(c: ConnectionRecord) = act {
        syncAdmin(c) { client, nip44 -> studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryptionAdmin.create(client, c.signerNpub, nip44) }
        notice = "Encrypted workspace created."
        retryConnection()
    }
    fun joinEncryptedWorkspace(c: ConnectionRecord, code: String) = act {
        syncAdmin(c) { client, nip44 -> studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryptionAdmin.redeemInvite(client, code, c.signerNpub, nip44) }
        notice = "Joined the encrypted workspace."
        retryConnection()
    }
    fun publishSyncKeys(e: WorkspaceEntry) = act {
        val served = syncAdmin(e.connection) { client, nip44 -> studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryptionAdmin.publishMissing(client, e.workspace.id, e.connection.signerNpub, nip44) }
        notice = if (served.isEmpty()) "Everyone already has the workspace key." else "Shared the workspace key with ${served.size} member${if (served.size == 1) "" else "s"}."
    }
    fun rotateSyncKeys(e: WorkspaceEntry) = act {
        syncAdmin(e.connection) { client, nip44 -> studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryptionAdmin.rotateToCurrentMembers(client, e.workspace.id, e.workspace.appNpub, e.connection.signerNpub, nip44) }
        notice = "Workspace key rotated. People who were removed cannot read new content."
    }
    fun createSyncInvite(e: WorkspaceEntry) = act {
        syncInviteCode = syncAdmin(e.connection) { client, nip44 -> studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryptionAdmin.createInvite(client, e.workspace.id, e.connection.signerNpub, nip44) }.code
    }
    fun act(block: suspend () -> Unit) = viewModelScope.launch {
        try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { notice = ConnectionFailure.userMessage(e) }
    }
    suspend fun import(nsec: String, pin: String) { onboarding.abandonNewIdentity(); identityState = identity.importIdentity(nsec, pin); restore() }
    suspend fun createIdentity(pin: String) {
        // A missing vault must never let a new identity take over retained Tower accounts.
        if (catalog.reader.connections().isNotEmpty()) throw IdentityError.AccountMismatch
        // The "generated here" mark is durable before the key exists, so a crash cannot leave a new key that looks imported.
        onboarding.beginNewIdentity()
        val created = try { identity.createIdentity(pin) } catch (e: Exception) { onboarding.abandonNewIdentity(); throw e }
        identityState = created
        onboarding.completeNewIdentity(created)
        restore()
    }
    /** Restores an identity from a hosted ncryptsec backup (username + password); never replaces an existing identity. */
    suspend fun recoverIdentity(address: String, username: String, password: String, pin: String) {
        if (catalog.reader.connections().isNotEmpty()) throw IdentityError.AccountMismatch
        val origin = studio.otherstuff.ambulando.core.transport.TowerOrigin(address)
        val state = onboarding.recovery().recover(origin, username, password, pin)
        onboarding.abandonNewIdentity()
        identityState = state
        restore()
    }
    suspend fun unlock(pin: String) { identityState = identity.unlock(pin); restore(); resumeEnabled(force = true); refresh(); androidPush?.launch { reconcile(this@AppModel) }; resolvePushTap() }
    suspend fun connectInstanceQr(envelope: String, mode: String) {
        val qr = withContext(Dispatchers.Default) { studio.otherstuff.ambulando.core.transport.InstanceConnection.parse(envelope) }
        val signer = (identity.state() as? IdentityState.Unlocked)?.npub ?: throw IdentityError.Locked
        val epoch = wikiContextEpoch
        val attemptJob = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        val origin = qr.origin(mode)
        fun current() = attemptJob?.isActive != false && (identityState as? IdentityState.Unlocked)?.npub == signer && wikiContextEpoch == epoch
        suspend fun pins() {
            check(catalog.reader.connections().filter { it.origin == origin.url }.none { it.towerNpub != null && it.towerNpub != qr.serviceNpub }) { "Stored backend identity differs from this QR" }
        }
        pins()
        check(current()) { "Connection context changed; review again" }
        sharedFips.selectConsentOrigin(origin.url)
        try {
            TowerClient(origin, transport, identity).verifyInstance(qr, mode)
            check(current()) { "Connection context changed; review again" }
            val descriptor = catalogSync.checkDescriptor(origin)
            check(current()) { "Connection context changed; review again" }
            pins()
            check(current()) { "Connection context changed; review again" }
            check(descriptor.stack?.towerNpub == qr.serviceNpub) { "NStack service identity mismatch" }
            check("workspaces.core.v1" in descriptor.tower?.capabilities.orEmpty()) { "This NStack does not support workspace setup" }
            beginCoreConnection(origin, descriptor, qr.serviceNpub, ::current)
        } catch (e: studio.otherstuff.ambulando.app.fips.FipsConsentRequired) {
            throw studio.otherstuff.ambulando.app.fips.FipsConsentRequired(handoff = { resumed ->
                if (!current()) { e.abandonConsent(); error("Connection context changed; review again") }
                e.takeConsent(resumed)
            }, abandon = e::abandonConsent)
        }
    }
    /** Locking pauses every runtime (jobs, streams, leases); the enabled set is kept, so unlocking resumes exactly it. */
    fun lock() = act { coreConnectionFlow = null; studio.otherstuff.ambulando.app.ui.rich.MarkdownCache.clear(); screenSnapshots.clear(); StoredBitmapCache.clear(); sidebarDestination = null; sharedFips.releaseAll(); clearTowerDiscovery(); browser.updateLocked(true); browser.hide(); runtimes.pauseAll(); sharedEngine.cancelAll(); wikiContextEpoch++; identityState = identity.lock() }
    suspend fun connectWorkspaceQr(envelope: String, mode: String) {
        val qr = studio.otherstuff.ambulando.core.transport.WorkspaceConnection.parse(envelope)
        val signer = (identity.state() as? IdentityState.Unlocked)?.npub ?: throw IdentityError.Locked
        val origin = qr.origin(mode)
        val pinned = catalog.reader.connections().filter { it.origin == origin.toString() }
        check(pinned.none { it.towerNpub != null && it.towerNpub != qr.serviceNpub }) { "Existing NStack identity differs from this QR" }
        for (c in pinned.filter { it.signerNpub == signer }) {
            for (w in catalog.reader.workspaces(c.id).filter { it.id == qr.workspaceId }) {
                val oldAuthority = w.raw["identity"]?.jsonObject?.get("workspace_service_npub")?.jsonPrimitive?.content
                check(oldAuthority == null || oldAuthority == qr.authority) { "Existing workspace authority differs from this QR" }
            }
        }
        sharedFips.selectConsentOrigin(origin.toString())
        val api = catalogSync.api(origin)
        val consentEpoch = wikiContextEpoch
        val attemptJob = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        val proofRuntime = active?.takeIf { activeEntry?.enabled == true && it.connection.origin == origin.toString() && it.workspace.id == qr.workspaceId }
        val proofLease = proofRuntime?.activity?.lease()
        val workspace = try { api.connectionWorkspace(qr) }
        catch (e: studio.otherstuff.ambulando.app.fips.FipsConsentRequired) {
            // The transport never launches UI. Keep the explicit confirmation's account/revision fence at handoff.
            throw studio.otherstuff.ambulando.app.fips.FipsConsentRequired(handoff = { isResumed ->
                if (attemptJob?.isActive == false || (identityState as? IdentityState.Unlocked)?.npub != signer || wikiContextEpoch != consentEpoch) {
                    e.abandonConsent()
                    throw studio.otherstuff.ambulando.core.transport.SharedConnectionException(studio.otherstuff.ambulando.core.transport.ConnectionIssue.CONSENT)
                }
                e.takeConsent(isResumed)
            }, abandon = e::abandonConsent)
        }
        check(attemptJob?.isActive != false && (identity.state() as? IdentityState.Unlocked)?.npub == signer && wikiContextEpoch == consentEpoch) { "Connection context changed; preview again" }
        if (!origin.isFips) {
            val descriptor = catalogSync.checkDescriptor(origin)
            check(descriptor.stack?.towerNpub == qr.serviceNpub) { "NStack service identity mismatch" }
        }
        check(attemptJob?.isActive != false && (identity.state() as? IdentityState.Unlocked)?.npub == signer && wikiContextEpoch == consentEpoch) { "Connection context changed; preview again" }
        if (!environment.isSample) WorkspaceCatalog.prepareExplicitConnection(catalog)
        val c = catalog.writer.saveConnection(ConnectionRecord.create(origin, signer, qr.serviceNpub))
        val existing = catalog.reader.workspaces(c.id)
        catalog.writer.replaceWorkspaces(c.id, existing.filterNot { it.id == workspace.id && it.appNpub == workspace.appNpub } + workspace)
        runtimes.retryFailedDiscovery(c)
        startCatalogObserver()
        applyListings()
        val entry = entries.single { it.connection.id == c.id && it.workspace.id == workspace.id && it.workspace.appNpub == workspace.appNpub }
        if (!entry.enabled) { entry.enabled = true; preferences = preferences.withEnabled(entry.id, true); WorkspaceCatalog.save(catalog, preferences) }
        activate(entry)
        // activate deliberately does nothing for the already observed entry. Explicit proof recovery
        // must still revisit its failed scoped reads without refreshing every read or changing screens.
        if (proofRuntime != null && proofLease != null && entry.runtime === proofRuntime) {
            proofRuntime.awaitStarted()
            proofRuntime.retryFailedReadsAfterProof(c, workspace, proofLease) {
                wikiContextEpoch == consentEpoch && activeBoundaryId == entry.id && entry.enabled &&
                    entry.runtime === proofRuntime && (identityState as? IdentityState.Unlocked)?.npub == signer
            }
        }
    }

    suspend fun descriptor(origin: String) = catalogSync.checkDescriptor(TowerOrigin(origin))

    /** Connects a Tower for the unlocked identity (the first one, or another: each is its own connection and boundary set). */
    var coreConnectionFlow by mutableStateOf<studio.otherstuff.ambulando.core.appdata.CoreConnectionFlow?>(null); internal set
    internal fun transferPreferences(boundary:String,panel:studio.otherstuff.ambulando.core.appdata.TransferPanel) = configureTransfers(androidContext,boundary,panel)
    internal fun coreSetupTransport(): HttpTransport = transport
    internal fun agentControlStreamTransport(): EventStreamTransport = streamTransport
    private val agentControlCache by lazy<studio.otherstuff.ambulando.core.agentcontrol.AgentControlCacheStore> {
        if (environment.isSample) studio.otherstuff.ambulando.core.agentcontrol.MemoryAgentControlCache()
        else studio.otherstuff.ambulando.app.security.KeystoreAgentControlCache(File(environment.baseDir, "agent-control-cache"))
    }
    internal fun agentControlCacheStore(): studio.otherstuff.ambulando.core.agentcontrol.AgentControlCacheStore = agentControlCache
    /** Counts workspaces opened by a finished connection setup, so the Add workspace screen can leave even after its panel is gone. */
    var coreConnectionOpenCount by mutableStateOf(0); private set
    fun closeCoreConnection() { coreConnectionFlow = null }
    /** Unfinished setups of the unlocked account, read from local state only. */
    suspend fun coreConnectionDrafts(): List<studio.otherstuff.ambulando.core.store.CoreConnectionDraftSummary> {
        val signer = (identityState as? IdentityState.Unlocked)?.npub ?: return emptyList()
        return catalog.reader.coreConnectionDrafts(signer)
    }
    internal suspend fun completeCoreConnection(origin: TowerOrigin, signer: String, service: String, workspace: WorkspaceRecord, app: studio.otherstuff.ambulando.core.appdata.CoreAppPackage) {
        check((identityState as? IdentityState.Unlocked)?.npub == signer) { "Identity changed" }
        check(app.runtimeEnabled) { "Fresh-core runtime has not passed its data journey checks" }
        val boundary = WorkspaceBoundary(origin.url, signer, app.appNpub, workspace.id)
        catalog.writer.setState("ambulando.core.mode:" + boundary.id, workspace.raw.getValue("ambulando_core").toString())
        catalog.writer.setState("ambulando.core.backend:" + boundary.connectionNamespace, service)
        if (!environment.isSample) WorkspaceCatalog.prepareExplicitConnection(catalog)
        val existing = catalog.reader.connections().firstOrNull { it.origin == origin.url && it.signerNpub == signer }
        check(existing?.towerNpub == null || existing.towerNpub == service) { "Stored backend identity differs" }
        val c = existing ?: catalog.writer.saveConnection(ConnectionRecord.create(origin, signer, service))
        val old = catalog.reader.workspaces(c.id)
        catalog.writer.replaceWorkspaces(c.id, old.filterNot { it.id == workspace.id && it.appNpub == workspace.appNpub } + workspace)
        connections = connections.filterNot { it.id == c.id } + c
        runtimes.invalidateApplication(boundary)
        startCatalogObserver(); applyListings()
        val entry = entries.single { it.connection.id == c.id && it.workspace.id == workspace.id && it.workspace.appNpub == workspace.appNpub }
        if (!entry.enabled) { entry.enabled = true; preferences = preferences.withEnabled(entry.id, true); WorkspaceCatalog.save(catalog, preferences) }
        activate(entry)
        // An activation that silently did nothing must not count as opened; the setup screen then offers Try again.
        check(activeBoundaryId == entry.id) { "Workspace could not be started" }
        coreConnectionOpenCount++
        coreConnectionFlow = null
    }
    suspend fun connect(origin: String) = connectTower(origin, null)
    /** Continues an unfinished setup. The NStack must still present the server identity saved with it; nothing is approved. */
    suspend fun resumeCoreConnection(draft: studio.otherstuff.ambulando.core.store.CoreConnectionDraftSummary) = connectTower(draft.origin, draft.service)
    private suspend fun connectTower(origin: String, expectedTowerNpub: String?) {
        val selectedOrigin = TowerOrigin(origin)
        val descriptor = catalogSync.checkDescriptor(selectedOrigin)
        val capabilities = descriptor.tower?.capabilities.orEmpty()
        if ("workspaces.core.v1" in capabilities && "flightdeck.pg" !in capabilities) {
            beginCoreConnection(selectedOrigin, descriptor, expectedTowerNpub)
            return
        }
        coreConnectionFlow = null
        // Existing installations retain their original discovery path.
        if (!environment.isSample) WorkspaceCatalog.prepareExplicitConnection(catalog)
        val c = catalogSync.connect(selectedOrigin, expectedTowerNpub)
        connections = (connections.filter { it.id != c.id } + c)
        startCatalogObserver()
        runtimes.discover(c, SyncPriority.USER, true)
    }

    /** Disconnects every Tower of this identity and removes the identity. Local recovery copies are deleted with it. */
    fun removeIdentity() = act {
        sharedFips.releaseAll()
        clearTowerDiscovery()
        voiceSendJob?.cancelAndJoin(); discardVoice()
        browser.reset()
        runtimes.pauseAll(); sharedEngine.cancelAll(); wikiContextEpoch++
        for (c in catalog.reader.connections()) clearConnection(c)
        withContext(Dispatchers.IO) {
            File(environment.storeFile.parentFile!!, "Workspaces").deleteRecursively()
            // Unsaved drawings of this identity (the flat folder of earlier builds and every boundary's own folder).
            File(environment.baseDir, "board-drafts").deleteRecursively()
            File(environment.baseDir, "napplet-approvals").deleteRecursively()
            File(environment.baseDir, "agent-control-cache").deleteRecursively()
        }
        catalog.writer.setState(WorkspacePreferences.STATE_KEY, null); catalog.writer.setState(WorkspaceCatalog.SELECTED_KEY, null)
        if (!environment.isSample) androidPush?.removeIdentity()
        pendingPushTap = null; pushDestination = null; sidebarDestination = null
        withContext(Dispatchers.IO) { onboarding.wipe() }
        identityState = identity.remove()
        stopAllEntries(); entries = emptyList(); connections = emptyList(); activeBoundaryId = null; preferences = WorkspacePreferences()
        catalogObservation?.cancel(); catalogObservation = null
    }
    /** Disconnects the Tower of the workspace in front (Settings). */
    fun disconnect() = act {
        val c = connection ?: return@act
        disconnect(c)
    }
    /** Disconnects one Tower: its jobs, observers and leases stop first, its partitions are retired, a reconnect starts fresh. */
    suspend fun disconnect(c: ConnectionRecord) {
        sharedFips.releaseOrigin(c.origin)
        browser.reset()
        clearConnection(c)
        identity.disableBackgroundRead()
        connections = connections.filter { it.id != c.id }
        val removedIds = entries.filter { it.connection.id == c.id }.map { it.id }.toSet()
        entries.filter { it.id in removedIds }.forEach { stopEntry(it) }
        entries = entries.filter { it.id !in removedIds }
        preferences = removedIds.fold(preferences) { p, id -> p.withEnabled(id, false).copy(order = p.order - id, collapsed = p.collapsed - id, colours = p.colours - id) }
        WorkspaceCatalog.save(catalog, preferences)
        if (activeBoundaryId in removedIds) { activeBoundaryId = null; chooseFallbackActive() }
    }

    /** Deletes what is outside SQLite for a connection (staged bytes, text caches, file caches), then retires its runtimes and partitions. */
    private suspend fun clearConnection(c: ConnectionRecord) {
        val indexIds = entries.filter { it.connection.id == c.id }.map { it.id }.toSet()
        for (id in indexIds) indexPublicationJobs.remove(id)?.cancelAndJoin()
        privateIndexMessages = privateIndexMessages - indexIds
        pendingIndexPublications = pendingIndexPublications - indexIds
        if (voice.state.value?.destination?.connectionId == c.id) {
            voiceSendJob?.cancelAndJoin(); voice.stop()
            voice.fail("Original connection was disconnected. Audio is kept locally; cancel it to discard. It cannot be sent through another connection.")
        }
        if (!environment.isSample) androidPush?.disable(this, c.id)
        val listed = storeWorkspaces(c)
        val stagedWrites = ArrayList<String>(); val attachments = ArrayList<String>()
        for (w in listed) {
            // Names of staged files live in the partition's rows; read them before the partition is retired.
            val partition = runCatching { storePool.store(c, w) }.getOrNull() ?: continue
            stagedWrites += partition.reader.writes(c.id, c.signerNpub).mapNotNull { it.string("staged") }
            attachments += (partition.reader.outbox(c.id, c.signerNpub).flatMap { it.attachments } + partition.reader.draftAttachments(c.id)).map { it.staged }
        }
        runtimeMap.values.filter { it.connection.id == c.id }.forEach { rt -> rt.uploads.items.value.forEach { rt.uploads.remove(it.id) } }
        androidx.work.WorkManager.getInstance(androidContext).cancelAllWorkByTag("ambulando.transfers")
        runtimes.removeConnection(c)
        textEdits.removeConnection(c.id)
        val boundaries = listed.map { WorkspaceBoundary.of(c, it) }
        for (boundary in boundaries) {
            catalog.writer.setState(studio.otherstuff.ambulando.core.discovery.NativeIndexOutbox.pendingKey(boundary.id),null)
            catalog.writer.setState(studio.otherstuff.ambulando.core.discovery.NativeIndexOutbox.publishedKey(boundary.id),null)
        }
        listed.forEach { w ->
            val key = TextCache.scopeKey(c.id, c.origin, c.signerNpub, w.id)
            textServices.remove(key)?.cache?.clear()
            File(File(environment.baseDir, "text-cache-v2"), key).deleteRecursively()
        }
        withContext(Dispatchers.IO) {
            boundaries.forEach {
                File(File(androidContext.cacheDir, "AmbulandoFiles"), it.id).deleteRecursively()
                File(File(environment.baseDir, "board-drafts"), it.id).deleteRecursively()
            }
            val writeStaging = File(environment.baseDir, "uploads")
            stagedWrites.forEach { name -> File(writeStaging, name).takeIf { it.canonicalFile.parentFile == writeStaging.canonicalFile }?.delete() }
            val chatStaging = File(environment.baseDir, "attachments")
            attachments.forEach { name -> File(chatStaging, name).takeIf { it.canonicalFile.parentFile == chatStaging.canonicalFile }?.delete() }
        }
    }
    private suspend fun storeWorkspaces(c: ConnectionRecord): List<WorkspaceRecord> = catalog.reader.workspaces(c.id)

    // MARK: Catalog → entries, preferences and runtimes

    private var catalogObservation: Job? = null
    private val listingLock = kotlinx.coroutines.sync.Mutex()
    private var restoredPreferences = false

    private suspend fun restore() {
        showChat = catalog.reader.state("settings.chat") != "false"
        showAgents = catalog.reader.state("settings.agents") != "false"
        showContext = catalog.reader.state("settings.context") == "true"
        documentOpensInEdit = catalog.reader.state("settings.documentOpening") == "edit"
        appearance = runCatching { studio.otherstuff.ambulando.app.ui.theme.AppearancePreference.valueOf(catalog.reader.state("settings.appearance") ?: "SYSTEM") }.getOrDefault(studio.otherstuff.ambulando.app.ui.theme.AppearancePreference.SYSTEM)
        val signer = identityState?.npub
        studio.otherstuff.ambulando.app.fips.FipsRouteSelection.preserveExisting(androidContext, catalog.reader.connections().map { it.origin })
        connections = catalog.reader.connections().filter { it.signerNpub == signer }
        if (connections.isNotEmpty()) {
            startCatalogObserver()
            if (identityState is IdentityState.Unlocked) connections.forEach { runtimes.discover(it, SyncPriority.VISIBLE, false) }
        }
        discoverTowers()
    }

    /** The catalog (connections, workspace lists, preferences) drives the entries; changes are applied one at a time. */
    private fun startCatalogObserver() {
        if (catalogObservation?.isActive == true) return
        catalogObservation = viewModelScope.launch {
            // The value is the listing itself: a query that returns an unchanged constant would never publish a change.
            catalog.liveQuery(matches = { it.table == StoreTable.WORKSPACES || it.table == StoreTable.CONNECTIONS }) { WorkspaceCatalog.listings(catalog, identityState?.npub) }.collect {
                try { applyListings(); resolvePushTap() } catch (e: CancellationException) { throw e } catch (e: Exception) { notice = "Could not open a workspace safely: ${ConnectionFailure.userMessage(e) ?: "try again"}" }
            }
        }
    }

    private suspend fun applyListings() = listingLock.withLock {
        val signer = identityState?.npub ?: return@withLock
        val listings = WorkspaceCatalog.listings(catalog, signer)
        studio.otherstuff.ambulando.app.fips.FipsRouteSelection.preserveExisting(androidContext, catalog.reader.connections().map { it.origin })
        connections = catalog.reader.connections().filter { it.signerNpub == signer }
        val existing = entries.associateBy { it.id }
        val next = ArrayList<WorkspaceEntry>()
        for (l in listings) {
            val entry = existing[l.id]?.also { it.connection = l.connection; it.workspace = l.workspace } ?: WorkspaceEntry(l.boundary, l.connection, l.workspace)
            next.add(entry)
        }
        for (gone in entries) if (next.none { it.id == gone.id }) stopEntry(gone)
        var prefs = WorkspaceCatalog.preferences(catalog)
        if (prefs == null && listings.isNotEmpty()) {
            prefs = WorkspaceCatalog.initialPreferences(catalog, listings)
            WorkspaceCatalog.save(catalog, prefs)
        }
        preferences = prefs ?: WorkspacePreferences()
        val ordered = preferences.sorted(next.map { it.id }).mapNotNull { id -> next.firstOrNull { it.id == id } }
        for (entry in ordered) {
            entry.enabled = entry.id in preferences.enabled
            entry.collapsed = entry.id in preferences.collapsed
            entry.colour = preferences.colour(entry.id)
        }
        entries = ordered
        for (entry in ordered) {
            if (entry.enabled) ensureRuntime(entry)
            if (catalog.reader.state(indexPendingKey(entry)) != null) {
                pendingIndexPublications = pendingIndexPublications + entry.id
                privateIndexMessages = privateIndexMessages + (entry.id to "Workspace announcement pending. Connection is usable; retry publication.")
                if (entry.enabled) retryPrivateWorkspaceIndex(entry)
            }
        }
        if (activeEntry?.enabled != true) chooseFallbackActive()
    }

    /** Opens (never fails over to the legacy catalog) the entry's partition and starts its runtime; read-only until unlocked. */
    private suspend fun ensureRuntime(entry: WorkspaceEntry, force: Boolean = false) {
        if (!entry.enabled) return
        try {
            val runtime = runtimes.enable(entry.connection, entry.workspace, force)
            entry.runtime = runtime
            startNav(entry, runtime)
            viewModelScope.launch { runCatching { studio.otherstuff.ambulando.core.surfaces.BoardDraftRestore.restore(runtime.store, File(environment.baseDir, "board-drafts"), boardDraftDirectory(runtime)) } }
            // The person's public-profile choice applies to every partition.
            runtime.profileSync?.let { runtime.store.writer.setState(studio.otherstuff.ambulando.core.profiles.ProfileSync.PREFERENCE_KEY, if (publicProfilesOn()) null else "off") }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            notice = "Could not open ${entry.workspace.label} safely: ${ConnectionFailure.userMessage(e) ?: "try again"}"
        }
    }

    private suspend fun publicProfilesOn() = studio.otherstuff.ambulando.core.profiles.ProfileSync.isEnabled(catalog)

    private fun startNav(entry: WorkspaceEntry, runtime: WorkspaceRuntime) {
        if (entry.navJob?.isActive == true && entry.navStorePath == runtime.store.path) return
        entry.navJob?.cancel()
        entry.navStorePath = runtime.store.path
        val navChanges = ScreenInvalidation.navSnapshot(runtime.workspace.id)
        entry.navJob = viewModelScope.launch {
            try {
                runtime.store.liveQuery(navChanges) { NavSnapshot.load(runtime.store, runtime.connection, runtime.workspace) }.collect { entry.nav = it }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { /* a retired store ends its own observation */ }
        }
    }

    private suspend fun stopEntry(entry: WorkspaceEntry) {
        entry.enabled = false
        entry.navJob?.cancel(); entry.navJob = null
        entry.runtime?.pause()
        entry.runtime = null
    }
    private suspend fun stopAllEntries() { entries.forEach { stopEntry(it) } }

    private suspend fun chooseFallbackActive() {
        val saved = WorkspaceCatalog.selected(catalog)
        val next = enabledEntries.firstOrNull { it.id == saved } ?: enabledEntries.firstOrNull()
        if (next != null) activate(next) else clearActive()
    }

    private fun clearActive() {
        observation?.cancel(); observation = null
        activeBoundaryId = null; scopes = emptyList(); channels = emptyList(); context = WorkContext.HOME
        wikiContextEpoch++
    }

    /**
     * Resumes every enabled runtime (unlock, foreground, network return). Validation and catch-up precede any send. In front,
     * each also re-reads its read/unread state, since another device's change may not have arrived as a live hint; the
     * workspace in view goes first, and the network callback that follows a foreground start shares the same read.
     */
    fun resumeEnabled(force: Boolean = false) {
        if (identityState == null) return
        viewModelScope.launch {
            val front = activeEntry
            for (entry in listOfNotNull(front?.takeIf { it.enabled }) + enabledEntries.filter { it !== front }) {
                try {
                    ensureRuntime(entry, force); entry.runtime?.resumeWrites(); kickTypedInboxDrain(entry)
                    if (foreground) entry.runtime?.catchUpInboxAfterResume(visible = entry === front)
                } catch (e: CancellationException) { throw e } catch (_: Exception) { }
            }
        }
    }

    // MARK: Workspace choices

    private val toggleLock = kotlinx.coroutines.sync.Mutex()

    fun setWorkspaceEnabled(entry: WorkspaceEntry, enabled: Boolean) {
        if (entry.enabled == enabled || entries.none { it === entry }) return
        entry.enabled = enabled
        preferences = preferences.withEnabled(entry.id, enabled)
        // The synchronous gates close before anything else, so a click can never be outrun by a request already on its way.
        if (!enabled) {
            entry.runtime?.closeGates()
            indexPublicationJobs.remove(entry.id)?.cancel()
            if (entry.id in pendingIndexPublications) privateIndexMessages = privateIndexMessages + (entry.id to "Workspace announcement pending while paused. Enable the workspace to retry.")
        }
        act {
            // One change at a time, and the latest choice wins: a quick off then on (or the reverse) ends in what the person last
            // asked for, never in the earlier request's pause or start landing after the later one.
            toggleLock.withLock {
                WorkspaceCatalog.save(catalog, preferences)
                if (entry.enabled) {
                    ensureRuntime(entry, force = true)
                    if (activeEntry?.enabled != true) activate(entry)
                    retryPrivateWorkspaceIndex(entry)
                } else {
                    entry.navJob?.cancel(); entry.navJob = null
                    entry.runtime?.pause()
                    if (activeBoundaryId == entry.id) chooseFallbackActive()
                }
            }
        }
    }

    fun toggleWorkspaceCollapsed(entry: WorkspaceEntry) {
        entry.collapsed = !entry.collapsed
        preferences = preferences.withCollapsed(entry.id, entry.collapsed)
        act { WorkspaceCatalog.save(catalog, preferences) }
    }

    fun moveWorkspace(entry: WorkspaceEntry, offset: Int) {
        val index = entries.indexOfFirst { it === entry }
        if (index < 0) return
        val destination = (index + offset).coerceIn(0, entries.size - 1)
        val reordered = entries.toMutableList().also { java.util.Collections.swap(it, index, destination) }
        entries = reordered
        preferences = preferences.withOrder(reordered.map { it.id })
        act { WorkspaceCatalog.save(catalog, preferences) }
    }

    fun setWorkspaceColour(entry: WorkspaceEntry, colour: WorkspaceColour) {
        entry.colour = colour
        preferences = preferences.withColour(entry.id, colour)
        act { WorkspaceCatalog.save(catalog, preferences) }
    }

    /** Scope collapse inside one workspace; stored in that workspace's own partition. */
    fun toggleScopeCollapsed(entry: WorkspaceEntry, scopeId: String) {
        val runtime = entry.runtime ?: return
        if (entry.nav.groups.none { it.id == scopeId && !it.isDirectMessages }) return
        val openScope = scopeId.takeIf { it in entry.nav.collapsed }
        entry.nav = entry.nav.copy(collapsed = studio.otherstuff.ambulando.core.context.SidebarNavigation.collapsedScopes(entry.nav.groups, openScope))
        act { runtime.store.writer.setState("sidebar.open-scope.v2:${runtime.connection.id}:${runtime.workspace.id}", openScope) }
    }

    /** The one switch for public Nostr profiles (Settings): the catalog keeps the choice, every partition follows it. */
    fun setPublicProfiles(on: Boolean) = act {
        catalog.writer.setState(studio.otherstuff.ambulando.core.profiles.ProfileSync.PREFERENCE_KEY, if (on) null else "off")
        for (runtime in runtimeMap.values) runtime.profileSync?.setEnabled(on, runtime.connection)
        if (on) refresh()
    }

    /** Brings a workspace in front (enabling it first when it is paused) and optionally opens a scope or channel in it. */
    fun openWorkspace(entry: WorkspaceEntry, scopeId: String? = null, channelId: String? = null) = act {
        if (!entry.enabled) { entry.enabled = true; preferences = preferences.withEnabled(entry.id, true); WorkspaceCatalog.save(catalog, preferences); ensureRuntime(entry, force = true) }
        activate(entry)
        retryPrivateWorkspaceIndex(entry)
        // An explicit open goes where it was asked to (Home when no scope or channel is named), as the old switcher did.
        if (activeBoundaryId == entry.id) selectContextNow(scopeId, channelId)
    }

    /** Compatibility entry point: choose a workspace of the Tower in front. */
    fun selectWorkspace(w: WorkspaceRecord) {
        val entry = entries.firstOrNull { it.connection.id == connection?.id && it.workspace.id == w.id && it.workspace.appNpub == w.appNpub } ?: return
        openWorkspace(entry)
    }

    /** Switches the content pane to [entry]'s runtime. Other enabled runtimes keep syncing; stale callbacks check [activeBoundaryId]. */
    private suspend fun activate(entry: WorkspaceEntry) {
        if (!entry.enabled) return
        ensureRuntime(entry)
        val runtime = entry.runtime ?: return
        if (activeBoundaryId == entry.id && observation?.isActive == true) return
        studio.otherstuff.ambulando.app.ui.rich.MarkdownCache.clear(); screenSnapshots.clear(); StoredBitmapCache.clear()
        // Open editors keep their drafts but lose authority; a slow wiki step cannot act in the workspace now in front.
        active?.documents?.forgetAll(); wikiContextEpoch++
        // Complete the local reads before publishing any destination state. A store read can suspend: publishing its channels
        // before the boundary changes would briefly route the previous workspace's UI through the destination's navigation.
        val (nextScopes, nextChannels) = loadNavigation(runtime)
        val nextAssignment = if (runtime.workspace.accessRemoved) {
            studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffStore.clearAssignment(
                runtime.store, runtime.connection.id, runtime.workspace.id, runtime.workspace.appNpub,
            )
            null
        } else {
            studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffStore.loadAssignment(
                runtime.store, runtime.connection.id, runtime.workspace.id, runtime.workspace.ownerNpub, runtime.workspace.appNpub,
            )
        }
        // This is a local launch decision, before publishing the workspace. Explicit navigation is applied afterwards.
        val startAtHome = !hasActivatedWorkspace && !restoreNavigation
        val nextContext = if (startAtHome) WorkContext.HOME else
            WorkContext.decode(runtime.store.reader.state(WorkContext.stateKey(runtime.connection.id, runtime.workspace.id))) ?: WorkContext.HOME
        if (startAtHome) startupHomeBoundary = entry.id
        hasActivatedWorkspace = true
        androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
            scopes = nextScopes; channels = nextChannels
            chiefOfStaffAssignment = nextAssignment
            context = nextContext
            activeBoundaryId = entry.id
            editorDoc = null; editorBoard = null; autoEditedDoc = null
            section = AppSection.landing(nextContext)
        }
        if (startAtHome) runtime.store.writer.setState(WorkContext.stateKey(runtime.connection.id, runtime.workspace.id), nextContext.encoded())
        WorkspaceCatalog.saveSelected(catalog, entry.id)
        catalog.writer.setState("workspace:${runtime.connection.id}", runtime.workspace.id)
        observeActive(runtime)
        refresh()
    }

    private suspend fun loadNavigation(runtime: WorkspaceRuntime): Pair<List<ScopeRecord>, List<ChannelRecord>> {
        val w = runtime.workspace
        val ordered = studio.otherstuff.ambulando.core.context.ScopeOrdering.apply(runtime.store.reader.scopes(w.id), studio.otherstuff.ambulando.core.context.ScopeOrdering.decode(runtime.store.reader.state("scope-order:${w.id}"))) { it.id }
        // Inbox has its own destination; its canonical scope and private channel are not ordinary navigation.
        return studio.otherstuff.ambulando.core.inbox.PersonalInboxProtocol.withoutInboxContainers(
            w.id, w.appNpub, ordered, runtime.store.reader.channels(w.id), { it.id }, { it.scopeId },
            isTypedInboxChannel = { c -> c.raw.obj("metadata")?.string("system_key") == studio.otherstuff.ambulando.core.inbox.TypedInboxSpace.CHANNEL_KEY },
            isTypedInboxScopeName = { sc -> studio.otherstuff.ambulando.core.inbox.TypedInboxSpace.isInboxScope(sc) })
    }

    private fun observeActive(runtime: WorkspaceRuntime) {
        observation?.cancel()
        observation = viewModelScope.launch {
            runtime.store.liveQuery(ScreenInvalidation.navigation(runtime.workspace.id)) { loadNavigation(runtime) }
                .collect { (s, c) -> if (activeBoundaryId == runtime.boundary.id) { scopes = s; channels = c } }
        }
        chiefOfStaffObservation?.cancel()
        chiefOfStaffObservation = viewModelScope.launch {
            runtime.store.changes.stream().collect { changes ->
                if (activeBoundaryId != runtime.boundary.id) return@collect
                val wsId = runtime.workspace.id
                val relevant = changes.filter { it.workspaceId == null || it.workspaceId == wsId }
                if (relevant.any { it.table in setOf(StoreTable.ACCESS, StoreTable.WORKSPACES, StoreTable.FILES, StoreTable.CHANNELS) }) {
                    kotlinx.coroutines.delay(1200)
                    if (activeBoundaryId == runtime.boundary.id) {
                        val currentWs = workspace ?: runtime.workspace
                        try {
                            refreshChiefOfStaffAssignment(runtime, currentWs, SyncPriority.BACKGROUND)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Next refresh or sync event retries.
                        }
                    }
                }
            }
        }
    }

    /** Cached Solo navigation does not trigger broad workspace hydration. */
    internal suspend fun openSoloDeck(entry: WorkspaceEntry, channel: studio.otherstuff.ambulando.core.transport.ChannelRecord) {
        if (activeEntry !== entry || viewLocked || entry.workspace.accessRemoved) return
        val rt = entry.runtime ?: return
        context = WorkContext(channel.scopeId, channel.id)
        section = AppSection.DECK
        rt.store.writer.setState(WorkContext.stateKey(rt.connection.id, rt.workspace.id), context.encoded())
        rt.sync.catchUpChannel(rt.connection, rt.workspace, channel.id)
        rt.sync.refreshTasks(rt.connection, rt.workspace, channel.scopeId, failedJobKeys = setOf(WorkspaceSync.tasksKey(rt.workspace.id, channel.id)))
        rt.sync.refreshDocs(rt.connection, rt.workspace, channel.scopeId, failedJobKeys = setOf(WorkspaceSync.docsKey(rt.workspace.id, channel.id)))
        rt.sync.refreshFiles(rt.connection, rt.workspace, channel.scopeId, failedJobKeys = setOf(WorkspaceSync.filesKey(rt.workspace.id, channel.id)))
    }

    fun selectContext(scopeId: String?, channelId: String?) = act {
        if (viewLocked) return@act
        selectContextNow(scopeId, channelId)
    }
    private suspend fun selectContextNow(scopeId: String?, channelId: String?) {
        val rt = active ?: return
        val boundary = rt.boundary
        context = WorkContext(scopeId, channelId)
        if (section == AppSection.HOME) section = AppSection.DECK
        rt.store.writer.setState(WorkContext.stateKey(rt.connection.id, rt.workspace.id), context.encoded())
        if (activeBoundaryId == boundary.id) refresh()
    }

    /** Foreground refresh of the workspace in front. Other workspaces are kept current by their own streams. */
    fun refresh(force: Boolean = false) {
        if (BuildConfig.GRANDPARENT_CHAT) act { FamilyBinding.decode(catalog.reader.state(FamilyBinding.KEY))?.let(family::verify) }
        val rt = active ?: return; val w = workspace ?: return
        val c = rt.connection
        if (identityState !is IdentityState.Unlocked || w.accessRemoved) return
        val boundary = rt.boundary
        act {
            refreshPersonalApps(rt)
            if (force && !rt.validated) {
                rt.start(foreground, force = true)
            } else {
                rt.resumeWrites()
                if (force) rt.retryAppDataRoutes()
            }
            val ctx = context
            rt.sync.refreshWorkspace(c, w, force = force)
            ctx.channelId?.let { rt.sync.catchUpChannel(c, w, it, force = force) }
            rt.sync.refreshTasks(c, w, ctx.scopeId, force = force); rt.sync.refreshDocs(c, w, ctx.scopeId, force = force)
            rt.sync.refreshFiles(c, w, ctx.scopeId, force = force); rt.sync.refreshInbox(c, w, force = force)
            rt.sync.refreshNotifications(c, w, force = force)
            if (!environment.isSample) rt.profileSync?.refresh(c, w.id)
            try {
                refreshChiefOfStaffAssignment(rt, w, SyncPriority.BACKGROUND)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Non-fatal during general workspace refresh; explicit screens surface errors.
            }
            if (activeBoundaryId == boundary.id) { rt.kickSenders() }
            runCatching { resumeTextEdits(c) }.onFailure { if (it is CancellationException) throw it }
        }
    }
    fun retryConnection() = act {
        val signer = (identityState as? IdentityState.Unlocked)?.npub ?: return@act
        WorkspaceCatalog.retryListings(catalog, signer, runtimes)
        resumeEnabled(force = true); refresh(force = true)
    }
    fun clearDiagnostics() = act {
        withContext(Dispatchers.IO) {
            diagnostics.clear()
            File(androidContext.cacheDir, "diagnostics/connection.txt").delete()
        }
    }
    fun exportDiagnostics() = act {
        val file = withContext(Dispatchers.IO) {
            File(androidContext.cacheDir, "diagnostics/connection.txt").also {
                it.parentFile!!.mkdirs()
                it.writeText(diagnostics.export(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, android.os.Build.VERSION.SDK_INT))
            }
        }
        val uri = androidx.core.content.FileProvider.getUriForFile(androidContext, "${BuildConfig.APPLICATION_ID}.files", file)
        val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            clipData = android.content.ClipData.newRawUri("Diagnostics", uri)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        androidContext.startActivity(android.content.Intent.createChooser(send, "Export diagnostics").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    fun markViewed(type: ViewStateRecord.ResourceType, id: String) = act {
        val rt = active ?: return@act; val w = workspace ?: return@act
        val state = rt.store.reader.viewState(w.id, type, id) ?: return@act
        if (state.inboxVersion?.let { it < 0 } == true) return@act
        val table = when (type.wire) { "task" -> FlaggedTable.TASKS; "document" -> FlaggedTable.DOCS; else -> FlaggedTable.THREADS }
        if (!(state.unread || state.inboxUnreadActivityVersion != null) || w.accessRemoved || rt.store.reader.isAccessRemoved(w.id, table, id)) return@act
        rt.writes.submit(WriteIntent(WriteKind.VIEW_MARK, id, kotlinx.serialization.json.buildJsonObject {
            put("resources", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.buildJsonObject {
                put("resource_type", kotlinx.serialization.json.JsonPrimitive(type.wire)); put("resource_id", kotlinx.serialization.json.JsonPrimitive(id)); put("viewed_activity_version", kotlinx.serialization.json.JsonPrimitive(state.activityVersion.toString())); put("expected_inbox_version", kotlinx.serialization.json.JsonPrimitive(state.inboxVersion ?: 0))
            })))
        }), rt.connection, w)
        rt.store.writer.markViewedLocally(w.id, listOf(studio.otherstuff.ambulando.core.store.ViewedResource(type, id, state.activityVersion)))
        rt.store.writer.clearInboxUnreadLocally(w.id, listOf(studio.otherstuff.ambulando.core.store.ViewedResource(type, id, state.activityVersion)))
    }
    fun submit(intent: WriteIntent): Boolean {
        val rt = active ?: return false; val w = workspace ?: return false
        if (identityState !is IdentityState.Unlocked || w.accessRemoved) return false
        act { rt.writes.submit(intent, rt.connection, w) }; return true
    }
}

/** How often the sidebar structure is re-read while the app is in front, whatever the event stream reports. */
private const val STRUCTURE_RECONCILE_MILLIS = 60_000L
private const val BACKGROUND_ROTATION_KEY = "background.rotation"

/** Constructor injection for isolated integration tests; no intent, setting or build mode can enable this seam. */
data class AppSessionDependencies(
    val identity: IdentityService, val transport: HttpTransport, val streams: EventStreamTransport,
    val indexRelay: studio.otherstuff.ambulando.core.discovery.PrivateIndexRelay = studio.otherstuff.ambulando.core.discovery.PrivateIndexRelay { _, _ -> emptyList() },
    val inboxInstallation: studio.otherstuff.ambulando.core.appdata.InboxInstallation = studio.otherstuff.ambulando.core.appdata.InboxInstallation(),
)
