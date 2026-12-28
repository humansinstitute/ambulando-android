package studio.otherstuff.ambulando.core.workspaces

import studio.otherstuff.ambulando.core.briefing.invalidateBriefingAuthority
import studio.otherstuff.ambulando.core.transport.obj

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import studio.otherstuff.ambulando.core.appdata.AppDataCapabilities
import studio.otherstuff.ambulando.core.appdata.AppDataFamily
import studio.otherstuff.ambulando.core.appdata.AppDataRouteStore
import studio.otherstuff.ambulando.core.chat.ComposerUploadTransfer
import studio.otherstuff.ambulando.core.chat.ComposerUploads
import studio.otherstuff.ambulando.core.chat.OutboxSender
import studio.otherstuff.ambulando.core.chat.refreshDirectory
import studio.otherstuff.ambulando.core.crypto.IdentityService
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.docs.DocumentSaveRunner
import studio.otherstuff.ambulando.core.profiles.ProfileSource
import studio.otherstuff.ambulando.core.profiles.ProfileSync
import studio.otherstuff.ambulando.core.store.ConnectionRecord
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.StoreStateKeys
import studio.otherstuff.ambulando.core.store.state
import studio.otherstuff.ambulando.core.store.setState
import studio.otherstuff.ambulando.core.store.markWorkspaceAccessRemoved
import studio.otherstuff.ambulando.core.store.resetInterruptedSends
import studio.otherstuff.ambulando.core.store.resetInterruptedWrites
import studio.otherstuff.ambulando.core.store.replaceWorkspaces
import studio.otherstuff.ambulando.core.sync.DiscoveryHook
import studio.otherstuff.ambulando.core.sync.LiveStream
import studio.otherstuff.ambulando.core.sync.ScopedSyncScheduler
import studio.otherstuff.ambulando.core.sync.SyncEngine
import studio.otherstuff.ambulando.core.sync.SyncPriority
import studio.otherstuff.ambulando.core.sync.SyncScheduler
import studio.otherstuff.ambulando.core.sync.WorkspaceActivity
import studio.otherstuff.ambulando.core.sync.WorkspaceEventStreamTransport
import studio.otherstuff.ambulando.core.sync.WorkspaceHttpTransport
import studio.otherstuff.ambulando.core.sync.WorkspaceSync
import studio.otherstuff.ambulando.core.sync.catchUpInboxAfterResume
import studio.otherstuff.ambulando.core.sync.WriteSender
import studio.otherstuff.ambulando.core.sync.catchUpEventsAndWait
import studio.otherstuff.ambulando.core.sync.refreshAttentionPreference
import studio.otherstuff.ambulando.core.sync.personalKey
import studio.otherstuff.ambulando.core.sync.refreshPersonalChief
import studio.otherstuff.ambulando.core.sync.refreshTasks
import studio.otherstuff.ambulando.core.sync.refreshDocs
import studio.otherstuff.ambulando.core.sync.refreshFiles
import studio.otherstuff.ambulando.core.sync.refreshInbox
import studio.otherstuff.ambulando.core.sync.refreshNotifications
import studio.otherstuff.ambulando.core.surfaces.refreshPins
import studio.otherstuff.ambulando.core.transport.EventChunks
import studio.otherstuff.ambulando.core.transport.EventStreamTransport
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpResponseHead
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.ObjectTransfers
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.WorkspaceRecord
import studio.otherstuff.ambulando.core.transport.LocalStages
import studio.otherstuff.ambulando.core.transport.LocalStages.Stage
import studio.otherstuff.ambulando.core.transport.ConnectionFailure
import java.io.File
import java.net.URI

/** A request that is not for this runtime's exact origin, workspace and application was refused before it was sent. */
class BoundaryViolation(detail: String) : Exception("Refused a request outside this workspace's boundary ($detail).")

/**
 * Last line of defence for "never send one workspace's request with another connection or signer": every Tower API request
 * a runtime makes must go to the boundary's own origin, name the boundary's own workspace in its path and carry the
 * boundary's own application header. Presigned object-store URLs (other hosts) are handled by the transfer policy.
 */
class BoundaryGuardTransport(private val base: HttpTransport, private val boundary: WorkspaceBoundary) : HttpTransport {
    private val origin = TowerOrigin(boundary.origin)

    override suspend fun send(request: HttpRequest): HttpResponse {
        check(request.url, request.header(TowerClient.APP_NPUB_HEADER), request.method)
        return base.send(request)
    }

    private fun matchesOrigin(uri: URI): Boolean {
        val scheme=if(origin.isFips) "http" else "https"
        val effectivePort=uri.port.takeIf { it>=0 } ?: if(uri.scheme=="https") 443 else 80
        return uri.scheme==scheme && uri.host?.lowercase()==origin.host && uri.rawUserInfo==null &&
            uri.rawFragment==null && effectivePort==(origin.port ?: 443)
    }

    internal fun check(url: String, appHeader: String?, method: String = "GET") {
        val uri = runCatching { URI(url) }.getOrNull() ?: throw BoundaryViolation("unreadable URL")
        val path = uri.rawPath ?: ""
        // The only Autopilot calls a runtime may make are the two exact activation operations; the host is checked by the activation guard,
        // which knows the origin the person confirmed. Any other path under /api/wapps/ is refused here.
        if (path.startsWith("/api/wapps/")) {
            val exact = (method == "GET" && path == "/api/wapps/activation-catalog") || (method == "POST" && path == "/api/wapps/install-intents/process")
            // Never over plain HTTP, never with credentials in the URL, and never carrying Tower's application header to another host.
            if (!exact || uri.rawQuery != null || uri.rawFragment != null || uri.scheme != "https" || uri.rawUserInfo != null || appHeader != null) throw BoundaryViolation("autopilot path")
            return
        }
        // Generic pinned Autopilot pipeline invocation (e.g. Chief of Staff schedule reconciliation):
        // strictly POST /api/pipelines/definitions/<safe-id>/runs over HTTPS with no query, fragment, userinfo, or Tower app header.
        // A delegated signer may invoke the same pinned run in the workspace owner's space; every other /api/owners/ path is refused.
        if (path.startsWith("/api/pipelines/") || path.startsWith("/api/owners/")) {
            val exact = method == "POST" && (PIPELINE_RUN_PATH.matches(path) || OWNER_PIPELINE_RUN_PATH.matches(path))
            if (!exact || uri.rawQuery != null || uri.rawFragment != null || uri.scheme != "https" || uri.rawUserInfo != null || appHeader != null) {
                throw BoundaryViolation("autopilot pipeline path")
            }
            return
        }
        if (path.startsWith("/api/v5/")) {
            // NStack App Data: the exact workspace and application of this boundary, on its own origin, and nothing but the
            // client routes (registration and manifest management never pass).
            if (!TowerOrigin.APP_DATA_PATH.matches(path)) throw BoundaryViolation("app data path")
            if (!matchesOrigin(uri)) throw BoundaryViolation("origin")
            val parts = path.removePrefix("/api/v5/workspaces/").split('/')
            if (!parts[0].equals(boundary.workspaceId, ignoreCase = true)) throw BoundaryViolation("workspace")
            if (parts[2] != boundary.appNpub) throw BoundaryViolation("application")
            return
        }
        if (!path.startsWith("/api/v4/")) return
        if (!matchesOrigin(uri)) throw BoundaryViolation("origin")
        // Revalidating access is the one read of the whole list; it names no other boundary and writes nothing.
        if (path == PREFIX && method != "GET") throw BoundaryViolation("workspace list")
        if (path.startsWith("$PREFIX/")) {
            val workspace = path.removePrefix("$PREFIX/").substringBefore('/')
            if (!workspace.equals(boundary.workspaceId, ignoreCase = true)) throw BoundaryViolation("workspace")
        }
        if (appHeader != null && appHeader != boundary.appNpub) throw BoundaryViolation("application")
    }

    private companion object {
        const val PREFIX = "/api/v4/flightdeck-pg/workspaces"
        val PIPELINE_RUN_PATH = Regex("^/api/pipelines/definitions/[A-Za-z0-9._-]{1,128}/runs$")
        val OWNER_PIPELINE_RUN_PATH = TowerOrigin.AUTOPILOT_OWNER_PIPELINE_RUN_PATH
    }
}

class BoundaryGuardEventTransport(private val base: EventStreamTransport, private val boundary: WorkspaceBoundary) : EventStreamTransport {
    private val guard = BoundaryGuardTransport(object : HttpTransport {
        override suspend fun send(request: HttpRequest): HttpResponse = throw UnsupportedOperationException()
    }, boundary)

    override suspend fun open(request: HttpRequest): Pair<HttpResponseHead, EventChunks> {
        guard.check(request.url, request.header(TowerClient.APP_NPUB_HEADER))
        return base.open(request)
    }
}

/** Transfer keys (storage object ids) are qualified by boundary, so equal ids on two Towers never share a transfer record. */
class BoundaryTransfers(private val base: ObjectTransfers, private val boundary: WorkspaceBoundary) : ObjectTransfers {
    override suspend fun upload(key: String, url: String, bytes: ByteArray, contentType: String, towerHost: String?) =
        base.upload("${boundary.id}:$key", url, bytes, contentType, towerHost)
}

/** What a runtime needs from the host app; one value shared by every runtime. */
/** An explicitly installed app supplies its transport and durable catch-up; legacy runtimes use none. */
interface WorkspaceApplicationRuntime {
    val transport: HttpTransport
    val largeTransfers: studio.otherstuff.ambulando.core.appdata.WorkspaceTransfers? get() = null
    suspend fun catchUp()
    /** Fresh app create allocation, called inside the durable write's explicit coroutine context. */
    suspend fun beginDocumentUpload(context: studio.otherstuff.ambulando.core.appdata.FreshCoreDocumentContext, item: studio.otherstuff.ambulando.core.store.WriteItem) {}
    suspend fun beginDocument(context: studio.otherstuff.ambulando.core.appdata.FreshCoreDocumentContext, channelId: String, name: String, contentType: String, metadata: kotlinx.serialization.json.JsonObject) {
        throw UnsupportedOperationException("Document allocation is unavailable")
    }
    /** Cheap local check for app-owned durable writes (for example the Personal Inbox outbox) waiting to be sent. */
    suspend fun hasPendingWrites(): Boolean = false
    /** Sends app-owned durable writes. Runs only through the runtime's scheduler while its write gate is open. */
    suspend fun drainPendingWrites() {}
}

class RuntimeEnvironment(
    val engine: SyncEngine,
    val identity: IdentityService,
    val transport: HttpTransport,
    val events: EventStreamTransport,
    val transfers: ObjectTransfers?,
    /** Staged chat attachments, staged write uploads and composer uploads (file names are unique ids; shared directories). */
    val attachmentsStaging: File,
    val uploadsStaging: File,
    val composerStaging: File,
    val profileSource: ProfileSource?,
    val mainDispatcher: CoroutineDispatcher,
    val discovery: DiscoveryHook,
    /** Called by a runtime's write queue when Tower accepted a "create and link" document (see [WriteSender.afterWikiCreate]). */
    val afterWikiCreate: (suspend (WorkspaceRuntime, ConnectionRecord, studio.otherstuff.ambulando.core.store.WriteItem, studio.otherstuff.ambulando.core.transport.DocRecord) -> Unit)? = null,
    /** Optional host display cache, partitioned below by the complete account/Tower/app/workspace boundary. */
    val fileCacheRoot: File? = null,
    val inboxInstallation: studio.otherstuff.ambulando.core.appdata.InboxInstallation = studio.otherstuff.ambulando.core.appdata.InboxInstallation(),
    val applicationRuntime: suspend (ConnectionRecord, WorkspaceRecord, LocalStore) -> WorkspaceApplicationRuntime? = { _, _, _ -> null },
    val applicationDiscovery: (suspend (ConnectionRecord) -> List<WorkspaceRecord>?)? = null,
    /** Merges verified core workspaces of a backend that also serves typed ones into the typed listing; never removes a typed workspace. */
    val combinedDiscovery: (suspend (ConnectionRecord, List<WorkspaceRecord>) -> List<WorkspaceRecord>)? = null,
    /** Wall clock (epoch milliseconds) for the lifetime of a remembered access confirmation. */
    val clock: () -> Long = System::currentTimeMillis,
    val configureTransfers: ((WorkspaceBoundary,studio.otherstuff.ambulando.core.appdata.TransferPanel)->Unit)?=null,
)

/**
 * One exact account/workspace/application boundary with its independently owned sync lifecycle: its store partition,
 * cursor and live feed, foreground stream, scoped scheduler, access state, outbox, write sender, document saver and
 * composer uploads. Selecting another workspace in the UI changes which runtime the screens read; it never stops the others.
 *
 * Two gates: [activity] covers reads and the stream, [writeActivity] covers everything that sends. Resume opens reads first,
 * revalidates access and catches up the saved cursor, and opens the write gate only afterwards, so queued work is never
 * sent before the boundary has been shown to still be this account's.
 */
class WorkspaceRuntime(
    val boundary: WorkspaceBoundary,
    val connection: ConnectionRecord,
    workspace: WorkspaceRecord,
    val store: LocalStore,
    private val env: RuntimeEnvironment,
    private val application: WorkspaceApplicationRuntime? = null,
) {
    @Volatile var workspace: WorkspaceRecord = workspace
        private set

    val activity = WorkspaceActivity(enabled = false)
    val writeActivity = WorkspaceActivity(enabled = false)
    val engine = ScopedSyncScheduler(env.engine, boundary.id, boundary.connectionNamespace, activity)

    /** Reads and everything signed for this boundary only; closed while the workspace is paused. */
    val readTransport: HttpTransport = WorkspaceHttpTransport(BoundaryGuardTransport(RetainedFileAccessTransport(application?.transport ?: env.transport, store, workspace.id), boundary), activity)
    /** Queue senders: also closed until access is revalidated; a closed gate cancels (the queued row waits). */
    private val writeTransport: HttpTransport = WorkspaceHttpTransport(readTransport, writeActivity)
    /** Direct writes from screens (canvas, board, scopes, task tree): same gates, but a closed one is a visible failure. */
    private val directWriteTransport: HttpTransport = WorkspaceHttpTransport(readTransport, writeActivity) { studio.otherstuff.ambulando.core.sync.WritesNotReady() }
    /** Pure reads (GET/HEAD and table queries) only need the read gate; they change nothing, and the server still enforces access. */
    val directTransport: HttpTransport = object : HttpTransport {
        override suspend fun send(request: HttpRequest): HttpResponse =
            if (AccessConfirmation.isRead(request)) readTransport.send(request) else directWriteTransport.send(request)
    }
    private val transfers: ObjectTransfers? = env.transfers?.let { BoundaryTransfers(it, boundary) }

    /**
     * Which of this boundary's families NStack App Data serves. Held until discovery establishes the route for this exact
     * workspace. The partition remembers the last answer across offline restarts.
     */
    val appData = AppDataCapabilities(boundary, object : AppDataRouteStore {
        override suspend fun load(): String? = store.reader.state(StoreStateKeys.appDataRoutes(boundary.workspaceId))
        override suspend fun save(value: String) { store.writer.setState(StoreStateKeys.appDataRoutes(boundary.workspaceId), value) }
    }, holdUntilResolved = application == null)

    val largeTransfers = (if(application!=null) application.largeTransfers else env.configureTransfers?.let {
        studio.otherstuff.ambulando.core.appdata.WorkspaceTransfers(boundary,
            TowerClient(TowerOrigin(boundary.origin),directTransport,env.identity)) {
            env.identity.requireSigner(boundary.signerNpub)
            check(activity.isOpen && !workspace.accessRemoved)
        }
    })?.also { env.configureTransfers?.invoke(boundary,it.panel) }
    private val deferredRecoveryArmed = java.util.concurrent.atomic.AtomicBoolean(true)
    val sync = WorkspaceSync(store, engine, env.identity, readTransport, transfers = transfers, discoveryHook = env.discovery, appData = appData, inboxInstallation = env.inboxInstallation, largeTransfers = largeTransfers, onAppDataDeferred = ::onAppDataDeferred, onAppDataRecovered = { deferredRecoveryArmed.set(true) })
    val stream = LiveStream(sync, WorkspaceEventStreamTransport(BoundaryGuardEventTransport(env.events, boundary), activity))
    val outbox = OutboxSender(store, engine, env.identity, writeTransport, env.attachmentsStaging, transfers, boundary = boundary)
    val writes = WriteSender(store, engine, env.identity, writeTransport, env.uploadsStaging, transfers, boundary = boundary, appData = appData, inboxInstallation = env.inboxInstallation,
        largeTransfers = largeTransfers,
        beginDocumentUpload = application?.let { app -> { context, item -> app.beginDocumentUpload(context, item) } })
    val freshDocumentBegin: studio.otherstuff.ambulando.core.appdata.FreshCoreDocumentBegin? = application?.let { app ->
        { context, channel, name, type, metadata -> app.beginDocument(context,channel,name,type,metadata) }
    }
    val documents = DocumentSaveRunner(store, engine, env.identity, writeTransport, transfers, freshBoundary = if(application != null) boundary else null)
    init {
        env.afterWikiCreate?.let { hook -> writes.afterWikiCreate = { c, item, created -> hook(this, c, item, created) } }
    }
    val profileSync: ProfileSync? = env.profileSource?.let { ProfileSync(store, engine, it) }
    private val uploadTransfer = ComposerUploadTransfer(engine, env.identity, writeTransport, transfers,largeTransfers)
    val fileCache = env.fileCacheRoot?.let { studio.otherstuff.ambulando.core.sync.FileCache(File(it, boundary.id)) }
    val uploads = ComposerUploads(store, env.composerStaging, env.mainDispatcher) { job ->
        require(job.target.workspaceId == boundary.workspaceId && job.appNpub == boundary.appNpub) { "Upload belongs to another workspace or application." }
        uploadTransfer.upload(job, connection) { objectId, bytes ->
            fileCache?.let { cache ->
                cache.storeAttachment(boundary.workspaceId, objectId, bytes)
                store.writer.touch(setOf(studio.otherstuff.ambulando.core.store.ChangeKey(studio.otherstuff.ambulando.core.store.StoreTable.FILES, boundary.workspaceId)))
            }
        }.also { objectId ->
            if(largeTransfers?.typed==true && job.staged.length()>8_388_608) {
                val attachment=studio.otherstuff.ambulando.core.transport.MessageAttachment("file",objectId,job.filename,
                    job.mimeType,job.staged.length(),job.sha256)
                store.writer.setState("transfer:${boundary.id}:${job.target.channelId}:$objectId",attachment.requestObject.toString())
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lifecycle = Mutex()
    /** Makes "close both gates and forget validation" and "validated, so open the write gate" one step each: neither can interleave. */
    private val gate = Any()
    private var starting: Job? = null
    private var applicationPoll: Job? = null
    /** One coalesced drain of the application's own durable writes; a kick while it runs asks for one more pass. */
    private var applicationWrites: Job? = null
    private var applicationWritesAgain = false
    private val _validationIssue = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val validationIssue: kotlinx.coroutines.flow.StateFlow<String?> = _validationIssue
    @Volatile var validated = false
        private set
    @Volatile var enabled = false
        private set
    /** True once this object ran its first validation; remembered confirmations apply to a cold runtime only, never to a resume. */
    @Volatile private var everStarted = false
    /** Set first by [close]; a runtime that was released for good (Disconnect, teardown) can never be started or opened again. */
    @Volatile private var closed = false

    /** Observable gate generations, including same-boundary pause/resume and validation failure.
     * Consumers must also check the live snapshot before publishing a suspended result. */
    data class Readiness(val reads: WorkspaceActivity.Snapshot, val writes: WorkspaceActivity.Snapshot, val issue: String?) {
        val ready: Boolean get() = reads.open && writes.open
    }
    fun readinessSnapshot() = Readiness(activity.snapshot(), writeActivity.snapshot(), validationIssue.value)
    val readiness = kotlinx.coroutines.flow.combine(activity.state, writeActivity.state, validationIssue) { reads, writes, issue ->
        Readiness(reads, writes, issue)
    }

    /** True once this runtime's access was confirmed after the latest resume (write gate open). */
    val canSend: Boolean get() = writeActivity.isOpen

    /**
     * Resume (or first start): open the read gate, revalidate access and catch the saved event cursor up, then open the
     * write gate and kick the senders. Returns immediately; [onValidated] runs when the write gate opens.
     */
    suspend fun start(foreground: Boolean, force: Boolean = false, onValidated: suspend () -> Unit = {}) = lifecycle.withLock {
        // A late enable can still hold this object after Disconnect closed it; it must not reopen any gate.
        if (closed) return@withLock
        // Repeated catalog changes must not restart a validation that is already under way.
        if (!force && enabled && activity.isOpen && starting?.isActive == true) return@withLock
        enabled = true
        if (workspace.accessRemoved) { activity.pause(); writeActivity.pause(); return@withLock }
        // Load persisted App Data routes before returning or opening remembered updates, so a cold
        // start with known routes never briefly sees HELD and a previously held workspace stays held.
        if (application == null) {
            try { appData.restore() } catch (c: CancellationException) { throw c } catch (_: Exception) {}
        }
        if (force) deferredRecoveryArmed.set(true)
        if (!activity.isOpen) synchronized(gate) { if (!closed) activity.resume() }
        val lease = activity.currentGeneration
        starting?.cancel()
        starting = scope.launch {
            _validationIssue.value = null
            try {
                LocalStages.trace(Stage.VALIDATION) validation@{
                    env.identity.requireReader(connection.signerNpub)
                    // A cold runtime whose access was confirmed within the last week (same identity, same boundary) opens from that
                    // confirmation at once and re-verifies in the background; it never outlives a revocation signal (see closeAccess).
                    val remembered = !validated && !everStarted && rememberedConfirmation()
                    everStarted = true
                    if (remembered) {
                        synchronized(gate) { if (!activity.isCurrent(lease)) return@validation; validated = true }
                        openWrites(lease)
                        onValidated()
                        if (foreground) startForegroundUpdates()
                    }
                    if (validated && !remembered && force && needsAppDataResolution) {
                        engine.enqueue("app-data-routes-retry", SyncPriority.BACKGROUND, force = true) {
                            resolveRoutes(lease, 0)
                        }
                    }
                    if (!validated || remembered) {
                        try {
                            // A cached membership is not enough on its own: the exact workspace and application must be listed now, and the saved
                            // cursor caught up, before anything durable is sent (unless a fresh confirmation already allowed it above).
                            val listed = engine.perform("resume-access", SyncPriority.VISIBLE) { LocalStages.trace(Stage.MEMBERSHIP) { sync.api(connection).workspaces() } }
                            activity.check(lease)
                            if (listed.none { it.id == workspace.id && it.appNpub == workspace.appNpub }) {
                                forgetConfirmation()
                                updateWorkspace(workspace.copy(accessRemoved = true))
                                env.discovery.discover(connection, SyncPriority.BACKGROUND, true)
                                return@validation
                            }
                            // Unknown families stay HELD. Chat and storage still require the full access check below.
                            if (application == null) engine.perform("app-data-routes", SyncPriority.VISIBLE) {
                                resolveRoutes(lease, 0)
                            }
                            activity.check(lease)
                            sync.refreshWorkspace(connection, workspace, SyncPriority.VISIBLE)
                            val caught = LocalStages.trace(Stage.CATCH_UP) {
                                if (application == null) sync.catchUpEventsAndWait(connection, workspace, priority = SyncPriority.VISIBLE)
                                else { application.catchUp(); null }
                            }
                            if (!activity.isCurrent(lease)) return@validation
                            if (caught?.accessLost == true) { forgetConfirmation(); closeAccess(); return@validation }
                            if (caught?.complete == false) {
                                if (!remembered) _validationIssue.value = "Connection catch-up is incomplete. Refresh to validate before sending."
                                return@validation
                            }
                            // A pause that landed after the checks above must not be undone by a stale "validated".
                            synchronized(gate) { if (!activity.isCurrent(lease)) return@validation; validated = true }
                            rememberConfirmation()
                        } catch (c: CancellationException) {
                            throw c
                        } catch (e: Exception) {
                            // Only being unreachable keeps a remembered confirmation; any other answer (401/403, an update requirement, a
                            // refusal) is a failed re-check: the write gate closes again and the confirmation is forgotten.
                            if (remembered && !ConnectionFailure.isTransient(e)) {
                                forgetConfirmation()
                                synchronized(gate) { if (activity.isCurrent(lease)) { validated = false; writeActivity.pause() } }
                                if (activity.isCurrent(lease)) _validationIssue.value = ConnectionFailure.validationMessage(e)
                                return@validation
                            }
                            if (remembered) return@validation
                            throw e
                        }
                    }
                    if (!remembered) {
                        openWrites(lease)
                        onValidated()
                        if (foreground) startForegroundUpdates()
                    } else if (validated) {
                        // Re-verified: refresh the senders and catch up now that the listing and cursor are current.
                        kickSenders()
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                if (activity.isCurrent(lease)) _validationIssue.value = ConnectionFailure.validationMessage(e)
                // Offline or locked: cached navigation stays usable; queued sends wait for validation, which a later
                // resume, refresh or network return repeats.
            }
        }
    }

    /**
     * A successful explicit QR proof for the already active entry may retry only these failed reads.
     * Never resumes a runtime or replays a pending preference mutation. The proof's UI context and
     * original activity generation must survive scheduling, signing and every network request.
     */
    suspend fun retryFailedReadsAfterProof(
        verifiedConnection: ConnectionRecord, verifiedWorkspace: WorkspaceRecord, lease: Long,
        stillCurrent: () -> Boolean,
    ) {
        fun current() = stillCurrent() && !closed && enabled && validated &&
            !workspace.accessRemoved && activity.isCurrent(lease) && connection == verifiedConnection &&
            boundary == WorkspaceBoundary.of(verifiedConnection, verifiedWorkspace) && !verifiedWorkspace.accessRemoved
        suspend fun checkProof() {
            val owner = env.identity.state() as? IdentityState.Unlocked
            if (owner?.npub != connection.signerNpub || !current()) throw studio.otherstuff.ambulando.core.sync.WorkspacePaused()
        }
        if (!current()) return
        checkProof()
        val failed = engine.snapshot().errors.keys
        // The transport fence also runs after NIP-98 signing, including each paginated notification request.
        val proofScheduler = object : SyncScheduler by engine {
            override suspend fun enqueueRead(key: String, priority: SyncPriority, force: Boolean, delayMillis: Long?, work: SyncEngine.Work) {
                engine.enqueueRead(key, priority, force, delayMillis) {
                    checkProof() // Before any signing, including jobs resumed from a page budget.
                    work.run()
                    checkProof()
                }
            }
        }
        val reads = WorkspaceSync(store, proofScheduler, env.identity, object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                checkProof()
                if (request.method != "GET") throw BoundaryViolation("proof recovery read")
                val response = readTransport.send(request)
                checkProof()
                return response
            }
        })
        // Do not interpret failed key suffixes as channel or scope IDs. Existing readers enumerate
        // syncable stored channels, then filter exact keys before enqueueing (third argument is scope).
        if (WorkspaceSync.scopesKey(workspace.id) in failed) reads.refreshWorkspace(connection, workspace, SyncPriority.USER, force = true, refreshChildren = false)
        reads.refreshTasks(connection, workspace, priority = SyncPriority.USER, force = true, failedJobKeys = failed, recoveryReadOnly = true)
        reads.refreshDocs(connection, workspace, priority = SyncPriority.USER, force = true, failedJobKeys = failed, recoveryReadOnly = true)
        reads.refreshFiles(connection, workspace, priority = SyncPriority.USER, force = true, failedJobKeys = failed, recoveryReadOnly = true)
        if (WorkspaceSync.inboxKey(workspace.id) in failed) reads.refreshInbox(connection, workspace, SyncPriority.USER, force = true)
        if (WorkspaceSync.pinsKey(workspace.id) in failed) reads.refreshPins(connection, workspace, SyncPriority.USER, force = true)
        if (personalKey(connection, workspace) in failed) reads.refreshPersonalChief(connection, workspace, SyncPriority.USER, force = true, readOnly = true)
        if ("attention-types:${workspace.id}" in failed) reads.refreshAttentionPreference(connection, workspace, SyncPriority.USER, force = true, readOnly = true)
        if (WorkspaceSync.notificationsKey(workspace.id) in failed) reads.refreshNotifications(connection, workspace, SyncPriority.USER, force = true, recoveryReadOnly = true)
    }

    /**
     * Workspace administration bound to exactly this runtime: its boundary, partition, read transport, write-gated direct
     * transport and scoped scheduler. Each opened screen takes its own and closes it when it leaves; a closed runtime hands out none.
     */
    fun administrator(stillInFront: () -> Boolean = { true }): studio.otherstuff.ambulando.core.management.WorkspaceAdministrator {
        if (closed) throw BoundaryViolation("closed workspace")
        return studio.otherstuff.ambulando.core.management.WorkspaceAdministrator(
            boundary, connection, workspace, store, env.identity, readTransport, directTransport, engine,
            workspaceChanged = { env.discovery.discover(connection, SyncPriority.USER, true) }, stillInFront = stillInFront,
        )
    }

    /** True when App Data routes are unresolved, held, or have deferred family reads awaiting confirmation. */
    val needsAppDataResolution: Boolean
        get() = application == null && (appData.needsResolution || sync.deferredAppDataSnapshot().isNotEmpty())

    /** Re-arms bounded App Data route discovery on explicit refresh when families are unresolved, held or deferred. */
    suspend fun retryAppDataRoutes() {
        if (closed || !enabled || !needsAppDataResolution) return
        val lease = activity.lease() ?: return
        deferredRecoveryArmed.set(true)
        engine.enqueue("app-data-routes-retry", SyncPriority.BACKGROUND, force = true) {
            resolveRoutes(lease, 0)
        }
    }

    private fun onAppDataDeferred(family: AppDataFamily) {
        if (application != null || closed || !validated) return
        val lease = activity.lease() ?: return
        if (!deferredRecoveryArmed.compareAndSet(true, false)) return
        engine.post("app-data-routes-retry", SyncPriority.BACKGROUND, delayMillis = 1_000L) {
            resolveRoutes(lease, 0)
        }
    }

    private suspend fun resolveRoutes(lease: Long, attempt: Int) {
        activity.check(lease)
        val heldBefore = appData.heldFamilies()
        val resolved = try {
            kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                appData.resolve(sync.api(connection), force = true)
                true
            } ?: false
        } catch (_: studio.otherstuff.ambulando.core.appdata.AppDataError.Unresolved) {
            false
        }
        activity.check(lease)
        val heldAfter = appData.heldFamilies()
        val recovered = heldBefore - heldAfter
        val readyDeferred = sync.deferredAppDataSnapshot() - heldAfter
        val toRefresh = readyDeferred + if (attempt > 0) recovered else emptySet()
        if (recovered.isNotEmpty()) deferredRecoveryArmed.set(true)
        for (family in toRefresh) {
            sync.clearDeferredAppData(family, notify = false)
            when (family) {
                AppDataFamily.PERSONAL_PIN -> sync.refreshPins(connection, workspace, SyncPriority.BACKGROUND, force = true)
                AppDataFamily.RESOURCE_VIEW_STATE -> sync.refreshInbox(connection, workspace, SyncPriority.BACKGROUND, force = true)
                AppDataFamily.SCOPE_ORDER -> sync.refreshDirectory(connection, workspace, SyncPriority.BACKGROUND, force = true)
            }
        }
        if (resolved && heldAfter.isEmpty()) {
            if (canSend && validated) writes.kick(connection, force = true)
            return
        }
        if (recovered.isNotEmpty() && canSend && validated) {
            writes.kick(connection, force = true)
        }
        val wait = listOf(1_000L, 4_000L, 16_000L).getOrNull(attempt) ?: return
        engine.enqueue("app-data-routes-retry", SyncPriority.BACKGROUND, delayMillis = wait) {
            resolveRoutes(lease, attempt + 1)
        }
    }

    /** Waits for the latest [start] to finish (background windows and tests). */
    suspend fun awaitStarted() { starting?.join() }

    /**
     * Opens the write gate once this boundary is validated and the identity that owns it is unlocked, then resumes the durable
     * queues. Called after validation and again on unlock (reads can be validated with the read-only credential while locked).
     */
    suspend fun resumeWrites() {
        if (closed || !validated || !activity.isOpen || workspace.accessRemoved) return
        openWrites(activity.currentGeneration)
    }

    /**
     * Foreground resume or network return: re-read this boundary's read/unread state (see [catchUpInboxAfterResume]). Skipped
     * while paused, closed, not yet validated or after access loss; [visible] is the workspace in front.
     */
    suspend fun catchUpInboxAfterResume(visible: Boolean) {
        if (closed || !validated || !activity.isOpen || workspace.accessRemoved) return
        sync.catchUpInboxAfterResume(connection, workspace, visible)
    }

    private suspend fun openWrites(lease: Long) {
        val state = env.identity.state()
        if (state !is IdentityState.Unlocked || state.npub != connection.signerNpub) return
        if (closed || !activity.isCurrent(lease) || !validated) return
        if (!writeActivity.isOpen) {
            store.writer.resetInterruptedSends(); store.writer.resetInterruptedWrites()
            // Re-checked together with the pause: a pause since the check above keeps the write gate closed.
            synchronized(gate) { if (!closed && activity.isCurrent(lease) && validated) writeActivity.resume() }
        }
        kickSenders()
        syncSiteLinks()
    }

    suspend fun kickSenders() {
        if (!writeActivity.isOpen) return
        if(largeTransfers!=null) uploads.resumeLarge(connection.id,boundary.workspaceId,boundary.appNpub)
        outbox.kick(connection)
        writes.kick(connection)
        kickApplicationWrites()
    }

    /**
     * Drains the application's own durable queue through this boundary's scheduler, only while the write gate is open.
     * Called with every sender kick (validation, resume, refresh, background) and after each successful foreground
     * catch-up, so a transient outage on an open workspace recovers without a switch, reopen or a second loop.
     * A failure leaves the queued rows for the next kick; it never closes the gates.
     */
    private fun kickApplicationWrites() {
        val app = application ?: return
        val job = synchronized(gate) {
            if (closed || !writeActivity.isOpen) return
            if (applicationWrites != null) { applicationWritesAgain = true; return }
            applicationWritesAgain = false
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    while (true) {
                        if (app.hasPendingWrites()) engine.perform("app-writes", SyncPriority.BACKGROUND) {
                            if (writeActivity.isOpen) app.drainPendingWrites()
                        }
                        val again = synchronized(gate) {
                            (applicationWritesAgain && !closed && writeActivity.isOpen).also { applicationWritesAgain = false }
                        }
                        if (!again) break
                    }
                } catch (c: CancellationException) { throw c } catch (_: Exception) {
                    // Rows keep their recorded state; the next kick retries.
                } finally {
                    val self = currentCoroutineContext()[Job]
                    synchronized(gate) { if (applicationWrites === self) applicationWrites = null }
                }
            }.also { applicationWrites = it }
        }
        job.start()
    }

    private fun cancelApplicationWrites() = synchronized(gate) {
        applicationWrites?.cancel(); applicationWrites = null; applicationWritesAgain = false
    }

    /** Opens or closes the stream with the app's foreground state (never while paused, locked or access is gone). */
    private suspend fun startForegroundUpdates() {
        if (application == null) { stream.start(connection, workspace); return }
        if (applicationPoll?.isActive == true) return
        applicationPoll = scope.launch {
            while (activity.isOpen && validated && !closed) {
                kotlinx.coroutines.delay(5_000)
                try {
                    engine.perform("app-catch-up", SyncPriority.BACKGROUND) { application.catchUp() }
                    kickApplicationWrites()
                } catch (cancel: CancellationException) { throw cancel }
                catch (error: Exception) {
                    synchronized(gate) { validated = false; writeActivity.pause() }
                    _validationIssue.value = ConnectionFailure.validationMessage(error)
                    break
                }
            }
        }
    }

    suspend fun setForeground(foreground: Boolean) {
        if (!foreground) { applicationPoll?.cancel(); applicationPoll = null; stream.stop(); return }
        if (activity.isOpen && validated && !workspace.accessRemoved) startForegroundUpdates()
    }

    /**
     * The catalog's authoritative answer for this boundary. Loss closes the write gate at once and every later read, stream
     * and lease; records already received stay readable and labelled (Android's documented non-destructive behaviour), and
     * pending local work stays queued for recovery. Regained access reopens through [start].
     */
    suspend fun updateWorkspace(record: WorkspaceRecord) {
        val authorityChanged = record.raw.obj("identity") != workspace.raw.obj("identity")
        val lost = record.accessRemoved && !workspace.accessRemoved
        val regained = !record.accessRemoved && workspace.accessRemoved
        workspace = record
        if (closed) return
        if (lost) closeAccess()
        if (authorityChanged) store.writer.invalidateBriefingAuthority(record.id, setOf(null))
        // Listed again: the partition's workspace row is unflagged, but nothing is sent until a resume revalidates it.
        if (regained) withContext(NonCancellable) { runCatching { store.writer.replaceWorkspaces(connection.id, listOf(record)) } }
    }

    /** Closes both gates synchronously (no coroutine hop), so nothing already on its way can outrun the pause. */
    fun closeGates() = synchronized(gate) {
        writeActivity.pause(); activity.pause(); validated = false
    }

    private suspend fun rememberedConfirmation(): Boolean = runCatching {
        AccessConfirmation.isFresh(store.reader.state(AccessConfirmation.key(workspace.id)), boundary.id, connection.signerNpub, env.clock())
    }.getOrDefault(false)

    private suspend fun rememberConfirmation() {
        runCatching { store.writer.setState(AccessConfirmation.key(workspace.id), AccessConfirmation.encode(boundary.id, connection.signerNpub, env.clock())) }
    }

    private suspend fun forgetConfirmation() {
        withContext(NonCancellable) { runCatching { store.writer.setState(AccessConfirmation.key(workspace.id), "") } }
    }

    private suspend fun closeAccess() {
        forgetConfirmation()
        synchronized(gate) { writeActivity.pause(); validated = false }
        engine.pause()
        applicationPoll?.cancel(); applicationPoll = null
        cancelApplicationWrites()
        stream.stop()
        documents.forgetAll()
        withContext(NonCancellable) { runCatching { store.writer.markWorkspaceAccessRemoved(connection.id, workspace.id) } }
    }

    /**
     * Pause: both gates close synchronously before any coroutine hop, then queued and running work, retries, reads, the
     * stream and document leases of this boundary stop. Data, drafts and the outbox stay; other workspaces continue.
     */
    suspend fun pause() = lifecycle.withLock {
        closeGates()
        enabled = false
        starting?.cancel(); starting = null
        engine.pause()
        applicationPoll?.cancel(); applicationPoll = null
        cancelApplicationWrites()
        stream.stop()
        documents.forgetAll()
    }

    /** Releases everything for good (Disconnect or process teardown). Does not delete data; the pool retires files. */
    suspend fun close() {
        synchronized(gate) { closed = true; writeActivity.pause(); activity.pause(); validated = false }
        pause()
        applicationPoll?.cancel(); applicationPoll = null
        stream.close()
        scope.coroutineContext[Job]?.cancel()
    }
}
