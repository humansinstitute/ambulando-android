package studio.otherstuff.ambulando.app

import studio.otherstuff.ambulando.core.sync.personalAgent
import studio.otherstuff.ambulando.core.sync.verifyPersonalChoice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/** Shared package/namespace projection. Its marker is descriptive only: runtime
 * opt-in additionally requires the locally persisted full-boundary mode record. */
internal fun coreWorkspaceRecord(workspace:CoreBackendWorkspace,app:CoreAppPackage,origin:String,signer:String):WorkspaceRecord {
    val raw=buildJsonObject {
        put("identity",buildJsonObject {
            put("workspace_id",workspace.workspaceId);put("app_npub",app.appNpub);put("tower_service_npub",workspace.serviceNpub)
            put("workspace_service_npub",workspace.namespaceNpub);put("workspace_owner_npub",workspace.ownerNpub)
        })
        put("label",workspace.name);put("description",workspace.description);put("tower_base_url",origin)
        put("membership",buildJsonObject{put("role",if(workspace.ownerNpub==signer)"owner" else "member")})
        put("ambulando_core",buildJsonObject{put("contract","org.ambulando.schema.v1");put("manifest_version",app.version);put("manifest_sha256",app.sha256)})
    }
    return WorkspaceRecord.parse(raw)
}
internal suspend fun verifiedCoreMode(store:LocalStore,boundary:WorkspaceBoundary):JsonObject? =
    store.reader.state("ambulando.core.mode:"+boundary.id)?.let { TowerJson.parseToJsonElement(it).jsonObject }

internal suspend fun AppModel.beginCoreConnection(origin:TowerOrigin,descriptor:NStackDescriptor,expected:String?,stillCurrent:()->Boolean={true}) {
    val signer=(identityState as? IdentityState.Unlocked)?.npub?:error("Unlock your identity first")
    val service=descriptor.stack?.towerNpub?:error("This NStack did not publish its service identity")
    check(expected==null || service==expected){"NStack identity changed; discover again"}
    val backendBoundary=CoreBackendBoundary(origin.url,signer)
    val packageSchema=withContext(Dispatchers.Default){AmbulandoCorePackage.bundled()}
    check(stillCurrent() && (identityState as? IdentityState.Unlocked)?.npub==signer){"Connection context changed; review again"}
    val client=TowerClient(origin,coreSetupTransport(),identity)
    lateinit var flow:CoreConnectionFlow
    fun current():CoreBackendBoundary? = if(coreConnectionFlow===flow && (identityState as? IdentityState.Unlocked)?.npub==signer)backendBoundary else null
    val api=CoreBackendApi(client,backendBoundary,service){current()}
    flow=CoreConnectionFlow(api,packageSchema,CatalogCoreConnectionDraft(catalog,origin.url,signer),CatalogInstallationStore(catalog),{ boundary ->
        AppSchemaInstallationApi(client,boundary){if(current()!=null)boundary else null}
    },{ workspace,app ->
        check(current()!=null){"Connection identity changed; start again"}
        completeCoreConnection(origin,signer,service,coreWorkspaceRecord(workspace,app,origin.url,signer),app)
    })
    coreConnectionFlow=flow
    flow.restore()
}

/** Only local evidence written after exact installation verification enables this route.
 * A server response marker alone cannot redirect an existing workspace. */
internal suspend fun AppModel.coreApplicationRuntime(connection:ConnectionRecord,workspace:WorkspaceRecord,store:LocalStore):studio.otherstuff.ambulando.core.workspaces.WorkspaceApplicationRuntime? {
    val boundary=WorkspaceBoundary.of(connection,workspace)
    val mode=verifiedCoreMode(catalog,boundary) ?: run {
        // A typed workspace of a combined backend has no core marker in its record and keeps its original transport. A record that
        // claims core without local installation evidence still fails closed.
        check(catalog.reader.state("ambulando.core.backend:"+boundary.connectionNamespace)==null || workspace.raw["ambulando_core"]==null) { "Fresh core requires a verified app installation for this workspace" }
        return null
    }
    // The bundled profile matching this workspace's verified evidence; any other evidence is an app update.
    val app=AmbulandoCorePackage.verified(flexibleLong(mode["manifest_version"]),mode.string("manifest_sha256")) ?: AmbulandoCorePackage.bundled()
    if(workspace.raw.string("ambulando_update_status")=="app_update_required") return studio.otherstuff.ambulando.core.workspaces.AppUpdateRequiredRuntime(
        "Update Ambulando to use this workspace. Cached work and pending changes are preserved.")
    if (!app.runtimeEnabled) return studio.otherstuff.ambulando.core.workspaces.AppUpdateRequiredRuntime(
        "An Ambulando update is needed to use this workspace. Cached work and pending changes are preserved.")
    if (workspace.appNpub!=app.appNpub || mode.string("contract")!="org.ambulando.schema.v1" ||
        mode.string("manifest_sha256")!=app.sha256 || flexibleLong(mode["manifest_version"])!=app.version)
        return studio.otherstuff.ambulando.core.workspaces.AppUpdateRequiredRuntime(
            if(workspace.ownerNpub==boundary.signerNpub) "Review the Ambulando update in connection setup. Cached work and pending changes are preserved."
            else "The workspace owner needs to approve an Ambulando update. Cached work and pending changes are preserved.")
    val service=catalog.reader.state("ambulando.core.backend:"+boundary.connectionNamespace) ?: error("Missing pinned core identity")
    check(connection.towerNpub==service) { "Core backend identity changed" }
    suspend fun current():WorkspaceBoundary? {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if ((identity.state() as? IdentityState.Unlocked)?.npub!=boundary.signerNpub) return null
        if (catalog.reader.connections().none { it.id==connection.id && it.origin==boundary.origin && it.signerNpub==boundary.signerNpub && it.towerNpub==service }) return null
        if (verifiedCoreMode(catalog,boundary)!=mode || catalog.reader.state("ambulando.core.backend:"+boundary.connectionNamespace)!=service) return null
        return boundary
    }
    val client=TowerClient(TowerOrigin(boundary.origin),coreSetupTransport(),identity)
    val backendBoundary=CoreBackendBoundary(boundary.origin,boundary.signerNpub)
    val backend=CoreBackendApi(client,backendBoundary,service) { if(current()==boundary)backendBoundary else null }
    val schema=app.schemaJson
    val intents=FreshCoreSqliteIntentStore(store)
    val composition=FreshCoreComposition(client,boundary,backend,schema,{current()},intents)
    val adapter=composition.journal
    val documents=composition.documents
    val personalInboxEngine=FreshCorePersonalInboxEngine(composition.messaging.messaging,store) { store.reader.verifyPersonalChoice(client, connection, workspace, it) }
    var personalBootstrapReady=false
    return studio.otherstuff.ambulando.core.workspaces.CoreApplicationRuntime(adapter,store,boundary,
        guard={check(current()==boundary){"Workspace boundary changed"}}, transport=composition.transport, connectionId=connection.id,
        documentCreate=documents::begin, largeTransfers=composition.transfers,
        // The runtime kicks this through its own write-gated scheduler after validation, on every sender kick and after each
        // successful foreground catch-up, so queued or uncertain Inbox operations recover while Inbox is offscreen.
        pendingWrites={ store.reader.retryablePersonalInboxOutbox(boundary.workspaceId, includeFailed = false).isNotEmpty() },
        drainWrites={
            val binding = store.reader.personalInboxBinding(studio.otherstuff.ambulando.core.inbox.PersonalInboxKeys.of(boundary.workspaceId, boundary.appNpub, boundary.signerNpub))
            val cos = derivedPersonalInboxChiefOfStaff(store, connection, workspace, binding)
            personalInboxEngine.drainOutbox(
                assignedCosNpub = cos.npub,
                assignedCosDisplayName = cos.displayName,
                runtimeKind = cos.runtimeKind,
                includeFailed = false,
            )
        },
        beginUpload={context,item ->
            val input=item.payloadObject
            documents.begin(context,input.string("channel_id") ?: error("Missing upload channel"),
                (if(context.table=="docs") input.string("title") ?: "Untitled document" else input.string("display_name") ?: input.string("file_name")) ?: error("Missing upload name"),
                input.string("content_type") ?: error("Missing upload type"), input.obj("metadata") ?: JsonObject(emptyMap()))
        },
        project={page,table,row -> if(table in setOf("messages","threads","channels","reactions"))
            FreshCoreMessagingProjection(boundary,checkNotNull(page.authority),checkNotNull(page.graph)).project(table,row)
        else if(table in setOf("docs","files","doc_comments","doc_versions","file_versions","file_assets","file_comments","file_folders","canvases","canvas_elements","canvas_naplets") && row.string("record_state")!="deleted") documents.materialize(table,row,page.documentProjection(boundary)) else row}) {
        check(current()==boundary) { "Workspace identity changed" }
        backend.capabilities(boundary.workspaceId).requireSupported(app.required)
        val installed=backend.installations(boundary.workspaceId).singleOrNull { it.appNpub==boundary.appNpub }
        check(installed?.version==app.version && installed.sha256==app.sha256) { "Installed app schema changed; review this app connection again" }
        if(!personalBootstrapReady) {
            val personal=FreshCoreNativeFiles(boundary,intents,documents::begin) {check(current()==boundary) {"Workspace changed"}}
            personal.ensureDmScope(TowerAPI(TowerClient(TowerOrigin(boundary.origin),composition.transport,identity)),boundary.signerNpub)
            check(current()==boundary) {"Workspace changed"}
            personalBootstrapReady=true
        }
    }
}

internal suspend fun AppModel.coreApplicationDiscovery(connection:ConnectionRecord):List<WorkspaceRecord>? {
    val namespace=WorkspaceBoundary.connectionNamespace(connection)
    val service=catalog.reader.state("ambulando.core.backend:"+namespace) ?: return null
    // A combined backend keeps its typed listing and adds verified core workspaces to it (see combinedHostListing).
    if(catalog.reader.state(COMBINED_HOST_MARKER+namespace)!=null) return null
    check(service==connection.towerNpub) { "Core backend identity changed" }
    val app=AmbulandoCorePackage.bundled()
    val boundary=CoreBackendBoundary(TowerOrigin(connection.origin).url,connection.signerNpub)
    val api=CoreBackendApi(TowerClient(TowerOrigin(connection.origin),coreSetupTransport(),identity),boundary,service) {
        if((identity.state() as? IdentityState.Unlocked)?.npub==connection.signerNpub && catalog.reader.connections().any { it==connection })boundary else null
    }
    return api.listAll().mapNotNull { workspace ->
        val full=WorkspaceBoundary(boundary.origin,boundary.signerNpub,app.appNpub,workspace.workspaceId)
        val mode=verifiedCoreMode(catalog,full) ?: return@mapNotNull null
        val installed=api.installations(workspace.workspaceId).singleOrNull { it.appNpub==app.appNpub }
        // Membership and installation compatibility are independent. Keep the canonical
        // workspace/cached partition visible while an owner reviews an app update.
        val resolved=installed?.let { app.resolve(AppSchemaInstallationStatus(true,it.version,it.sha256)) }
        val profile=(resolved as? CoreAppResolution.Current)?.app
        val record=coreWorkspaceRecord(workspace,profile ?: app,boundary.origin,boundary.signerNpub)
        // The local evidence is written when the connection is verified and is otherwise frozen. When the owner has since approved a
        // newer bundled profile (here or on another device), the live installation is exact and the backend still advertises what that
        // profile requires, advance the evidence; otherwise the workspace stays "owner review required" for an update already approved.
        val evidence=CoreEvidenceRefresh.advance(mode,profile,record.raw.getValue("ambulando_core").jsonObject,
            requireCapabilities={ api.capabilities(workspace.workspaceId).requireSupported(it.required) },
            persist={ catalog.writer.setState("ambulando.core.mode:"+full.id,it.toString()) })
        val ready=profile!=null && evidence.string("manifest_sha256")==profile.sha256 && flexibleLong(evidence["manifest_version"])==profile.version
        val status=if(ready) "ready" else if(resolved is CoreAppResolution.Unsupported) "app_update_required"
            else if(workspace.ownerNpub==boundary.signerNpub) "owner_review_required" else "workspace_owner_update_required"
        WorkspaceRecord.parse(JsonObject(record.raw + ("ambulando_update_status" to JsonPrimitive(status))))
    }
}

private const val COMBINED_HOST_MARKER = "ambulando.core.combined:"
/** Connections whose backend answered "no core routes", so discovery does not probe them again for a while. */
private val combinedHostUnsupportedUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
private const val COMBINED_HOST_RETRY_MILLIS = 10 * 60 * 1000L

/**
 * Adds verified core workspaces of a backend that also serves typed workspaces to that connection's typed [typed] listing.
 * Core is decided per workspace from its own capabilities and exact installation, never from the descriptor or the list.
 * Typed workspaces, their records and partitions are returned unchanged. A failure, an unverified answer or a moved boundary
 * returns the typed listing plus whatever core workspaces were already verified here, so cached work is never hidden.
 */
internal suspend fun AppModel.combinedHostListing(connection: ConnectionRecord, typed: List<WorkspaceRecord>): List<WorkspaceRecord> {
    val namespace = WorkspaceBoundary.connectionNamespace(connection)
    val previous = catalog.reader.workspaces(connection.id).filter { it.raw["ambulando_core"] != null && catalog.reader.state(COMBINED_HOST_MARKER + namespace) != null }
    fun merged(core: List<WorkspaceRecord>) = typed.filterNot { t -> core.any { it.id == t.id && it.appNpub == t.appNpub } } + core
    // Any unexpected failure must leave the typed listing and the already-verified core workspaces exactly as they were.
    return try { combinedHostListingChecked(connection, typed, namespace, previous, ::merged) }
    catch (e: kotlinx.coroutines.CancellationException) { throw e }
    catch (e: Exception) { merged(previous) }
}

private suspend fun AppModel.combinedHostListingChecked(
    connection: ConnectionRecord, typed: List<WorkspaceRecord>, namespace: String, previous: List<WorkspaceRecord>,
    merged: (List<WorkspaceRecord>) -> List<WorkspaceRecord>,
): List<WorkspaceRecord> {
    val service = connection.towerNpub ?: return merged(previous)
    if (catalog.reader.state("ambulando.core.backend:$namespace") != null && catalog.reader.state(COMBINED_HOST_MARKER + namespace) == null) return typed // core-only connection
    if ((combinedHostUnsupportedUntil[connection.id] ?: 0L) > System.currentTimeMillis()) return merged(previous)
    val signer = (identity.state() as? IdentityState.Unlocked)?.npub ?: return merged(previous)
    if (signer != connection.signerNpub) return merged(previous)
    val boundary = CoreBackendBoundary(TowerOrigin(connection.origin).url, signer)
    suspend fun stillCurrent() = (identity.state() as? IdentityState.Unlocked)?.npub == signer && catalog.reader.connections().any { it == connection }
    val api = CoreBackendApi(TowerClient(TowerOrigin(connection.origin), coreSetupTransport(), identity), boundary, service) { if (stillCurrent()) boundary else null }
    val app = withContext(Dispatchers.Default) { AmbulandoCorePackage.bundled() }
    val result = CombinedHostDiscovery(api, app, ::stillCurrent).discover()
    when (result) {
        is CombinedHostResult.Unchanged -> {
            if (result.reason == CombinedHostResult.Reason.BACKEND_WITHOUT_CORE) combinedHostUnsupportedUntil[connection.id] = System.currentTimeMillis() + COMBINED_HOST_RETRY_MILLIS
            return merged(previous)
        }
        is CombinedHostResult.Found -> {
            combinedHostUnsupportedUntil.remove(connection.id)
            val verified = result.verified.map { v ->
                val full = WorkspaceBoundary(boundary.origin, signer, v.profile.appNpub, v.workspace.workspaceId)
                val record = coreWorkspaceRecord(v.workspace, v.profile, boundary.origin, signer)
                // Evidence is written only from this exact live installation and capability check.
                catalog.writer.setState("ambulando.core.mode:" + full.id, record.raw.getValue("ambulando_core").toString())
                WorkspaceRecord.parse(JsonObject(record.raw + ("ambulando_update_status" to JsonPrimitive("ready"))))
            }
            if (verified.isNotEmpty() || previous.isNotEmpty()) {
                catalog.writer.setState("ambulando.core.backend:$namespace", service)
                catalog.writer.setState(COMBINED_HOST_MARKER + namespace, "1")
            }
            // Workspaces not proven either way keep their cached core record (and so their work) until a later answer decides.
            val keep = previous.filter { p -> verified.none { it.id == p.id } && (p.id in result.uncertain || result.pendingCore.any { it.workspaceId == p.id }) }
            return merged(verified + keep)
        }
    }
}

internal suspend fun AppModel.freshPersonalInboxEngineFor(
    connection: ConnectionRecord,
    workspace: WorkspaceRecord,
    boundary: WorkspaceBoundary,
    targetStore: LocalStore,
): FreshCorePersonalInboxEngine? {
    if (WorkspaceBoundary.of(connection, workspace) != boundary) return null
    val mode = verifiedCoreMode(catalog, boundary) ?: return null
    val service = catalog.reader.state("ambulando.core.backend:" + boundary.connectionNamespace) ?: return null
    if (connection.towerNpub != service) return null
    if ((identity.state() as? IdentityState.Unlocked)?.npub != boundary.signerNpub) return null
    suspend fun current(): WorkspaceBoundary? {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if ((identity.state() as? IdentityState.Unlocked)?.npub != boundary.signerNpub) return null
        if (catalog.reader.connections().none { it.id == connection.id && it.origin == boundary.origin && it.signerNpub == boundary.signerNpub && it.towerNpub == service }) return null
        if (verifiedCoreMode(catalog, boundary) != mode || catalog.reader.state("ambulando.core.backend:" + boundary.connectionNamespace) != service) return null
        return boundary
    }
    val client = TowerClient(TowerOrigin(boundary.origin), coreSetupTransport(), identity)
    val backendBoundary = CoreBackendBoundary(boundary.origin, boundary.signerNpub)
    val backend = CoreBackendApi(client, backendBoundary, service) { if (current() == boundary) backendBoundary else null }
    val schema = AmbulandoCorePackage.verified(flexibleLong(mode["manifest_version"]), mode.string("manifest_sha256"))?.schemaJson ?: return null
    val intents = FreshCoreSqliteIntentStore(targetStore)
    val messaging = FreshCoreMessagingClient(client, boundary, backend, schema, { current() }, intents)
    return FreshCorePersonalInboxEngine(messaging, targetStore) { targetStore.reader.verifyPersonalChoice(client, connection, workspace, it) }
}

private val typedInboxPackage by lazy { TypedInboxPackage.bundled() }
private val typedChiefOfStaffPackage by lazy { TypedChiefOfStaffPackage.bundled() }
private const val TYPED_INBOX_EVIDENCE = "ambulando.typed-inbox:"

/** True for a workspace on the typed API: no core evidence and a record that does not claim core. */
internal suspend fun AppModel.isTypedWorkspace(workspace: WorkspaceRecord, boundary: WorkspaceBoundary) =
    verifiedCoreMode(catalog, boundary) == null && workspace.raw["ambulando_core"] == null

/**
 * Remembers that this typed workspace's installed App Data is the approved Inbox profile, from the installation itself
 * (`capabilities`, read-only). Only a verified Ready state writes evidence; a failure or a not-yet-approved update changes
 * nothing, and the state is returned for the notice.
 */
internal suspend fun AppModel.refreshTypedInboxEvidence(connection: ConnectionRecord, workspace: WorkspaceRecord, boundary: WorkspaceBoundary): TypedInboxState? {
    if (!isTypedWorkspace(workspace, boundary) || WorkspaceBoundary.of(connection, workspace) != boundary) return null
    if ((identity.state() as? IdentityState.Unlocked)?.npub != boundary.signerNpub) return null
    val current = typedSession(boundary)
    if (!current()) return null
    val state = TypedInboxInstaller(TowerClient(TowerOrigin(boundary.origin), coreSetupTransport(), typedSigner(boundary)).guardedBy(current), boundary.workspaceId, boundary.appNpub, typedInboxPackage, typedChiefOfStaffPackage.inboxSuccessors).state()
    if (!current()) return null
    if (state is TypedInboxState.Ready) catalog.writer.setState(TYPED_INBOX_EVIDENCE + boundary.id, state.profileVersion.toString())
    return state
}

/** Drains queued Inbox work of a typed workspace after a foreground or network return, with no screen open. Core drains through its runtime. */
internal suspend fun AppModel.kickTypedInboxDrain(entry: WorkspaceEntry) {
    val runtime = entry.runtime ?: return
    if (!isTypedWorkspace(entry.workspace, entry.boundary) || catalog.reader.state(TYPED_INBOX_EVIDENCE + entry.boundary.id) == null) return
    if (runtime.store.reader.retryablePersonalInboxOutbox(entry.workspace.id, includeFailed = false).isEmpty()) return
    syncAndDrainPersonalInboxFor(entry.connection, entry.workspace, entry.boundary, runtime.store, runtime.engine, background = true)
}

/** The Inbox engine for this workspace: core when it has verified core evidence, typed when its typed App Data is the approved profile. */
internal suspend fun AppModel.personalInboxEngineFor(
    connection: ConnectionRecord, workspace: WorkspaceRecord, boundary: WorkspaceBoundary, targetStore: LocalStore,
): studio.otherstuff.ambulando.core.inbox.PersonalInboxEngine? {
    freshPersonalInboxEngineFor(connection, workspace, boundary, targetStore)?.let { return studio.otherstuff.ambulando.core.inbox.CorePersonalInboxEngine(it) }
    if (!isTypedWorkspace(workspace, boundary) || WorkspaceBoundary.of(connection, workspace) != boundary) return null
    val profile = catalog.reader.state(TYPED_INBOX_EVIDENCE + boundary.id)?.toLongOrNull()?.takeIf { v -> typedInboxPackage.profiles.any { it.version == v } } ?: return null
    if ((identity.state() as? IdentityState.Unlocked)?.npub != boundary.signerNpub) return null
    if (catalog.reader.connections().none { it.id == connection.id && it.origin == boundary.origin && it.signerNpub == boundary.signerNpub }) return null
    val client = TowerClient(TowerOrigin(boundary.origin), coreSetupTransport(), identity)
    val api = TowerAPI(client)
    val port = TowerTypedInboxPort(api, boundary.workspaceId, boundary.appNpub)
    return TypedPersonalInboxEngine(
        boundary.id, boundary.workspaceId, boundary.appNpub, boundary.signerNpub,
        studio.otherstuff.ambulando.core.inbox.TypedInboxSpace(port, boundary.signerNpub, typedInboxPackage.ownerPermissions, typedInboxPackage.chiefOfStaffPermissions),
        TypedInboxTables(client, boundary.workspaceId, boundary.appNpub, profile), TowerTypedInboxMessages(api, boundary.workspaceId, boundary.appNpub, boundary.signerNpub),
        { port.members() }, identity, targetStore,
        { targetStore.reader.verifyPersonalChoice(client, connection, workspace, it) },
    )
}

/** What the person is told when a typed workspace cannot sync the Inbox yet, from the live installation state. */
private fun typedNotice(state: TypedInboxState?): String? = when (state) {
    null -> null
    is TypedInboxState.NeedsApproval -> "The Inbox needs a one-time update that the workspace manager approves (Inbox data v${state.profile.version}). Your captures stay saved on this phone."
    is TypedInboxState.NotInstalled -> "This workspace has no Ambulando app data yet, so the Inbox cannot sync. Your captures stay saved on this phone."
    is TypedInboxState.Unsupported -> "This workspace's app data (v${state.version}) is not one this app version can extend for the Inbox. Update the app. Your captures stay saved on this phone."
    is TypedInboxState.Unavailable -> "The Inbox could not check this workspace right now (${state.code}); it will retry. Your captures stay saved on this phone."
    is TypedInboxState.Ready -> null
}

/** Why this workspace can or cannot sync the Inbox, from local evidence only (works offline). See [PersonalInboxAvailability]. */
internal suspend fun AppModel.personalInboxAvailability(
    connection: ConnectionRecord,
    workspace: WorkspaceRecord,
    boundary: WorkspaceBoundary,
): studio.otherstuff.ambulando.core.inbox.PersonalInboxAvailability {
    val mode = verifiedCoreMode(catalog, boundary)
    val service = catalog.reader.state("ambulando.core.backend:" + boundary.connectionNamespace)
    // A typed workspace whose installed App Data is the approved Inbox profile can sync the Inbox through its typed engine.
    if (mode == null && workspace.raw["ambulando_core"] == null && catalog.reader.state(TYPED_INBOX_EVIDENCE + boundary.id) != null)
        return studio.otherstuff.ambulando.core.inbox.PersonalInboxAvailability.Available
    // A typed workspace of a combined backend is typed even though the connection is pinned.
    val typedOnPinned = mode == null && workspace.raw["ambulando_core"] == null
    val current = WorkspaceBoundary.of(connection, workspace) == boundary && service != null && connection.towerNpub == service &&
        (identity.state() as? IdentityState.Unlocked)?.npub == boundary.signerNpub
    return studio.otherstuff.ambulando.core.inbox.PersonalInboxAvailability.classify(
        evidenceVersion = flexibleLong(mode?.get("manifest_version")),
        evidenceSha256 = mode?.string("manifest_sha256"),
        backendPinned = service != null && !typedOnPinned,
        connectionCurrent = current,
        viewerIsOwner = workspace.ownerNpub == boundary.signerNpub,
        bundled = withContext(Dispatchers.Default) { AmbulandoCorePackage.bundled() },
    )
}

// Selecting an agent never grants access to Inbox history. Only explicit Connect may establish that binding.
private suspend fun derivedPersonalInboxChiefOfStaff(
    store: LocalStore,
    connection: ConnectionRecord,
    workspace: WorkspaceRecord,
    binding: studio.otherstuff.ambulando.core.inbox.PersonalInboxBinding?,
): studio.otherstuff.ambulando.core.inbox.PersonalInboxChiefOfStaff {
    val agent = store.reader.personalAgent(connection, workspace)
    return studio.otherstuff.ambulando.core.inbox.PersonalInboxChiefOfStaff.derive(workspace.id, agent?.takeIf {
        binding?.ownerNpub == connection.signerNpub && binding.workspaceId == workspace.id &&
            binding.assignedCosNpub == it.npub && binding.assignedCosActorId == it.actorId
    }, binding)
}

internal suspend fun AppModel.syncAndDrainPersonalInboxFor(
    connection: ConnectionRecord,
    workspace: WorkspaceRecord,
    boundary: WorkspaceBoundary,
    targetStore: LocalStore,
    scheduler: studio.otherstuff.ambulando.core.sync.SyncScheduler,
    background: Boolean = false,
    includeFailed: Boolean = false,
    onlyCaptureItemId: String? = null,
    provisionIfMissing: Boolean = false,
): String? {
    if (workspace.accessRemoved) return null
    var typedState: TypedInboxState? = null
    if (!background && catalog.reader.state(TYPED_INBOX_EVIDENCE + boundary.id) == null) {
        typedState = try { refreshTypedInboxEvidence(connection, workspace, boundary) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { TypedInboxState.Unavailable(e.javaClass.simpleName) }
    }
    val inboxEngine = personalInboxEngineFor(connection, workspace, boundary, targetStore) ?: return if (background) null else {
        typedNotice(typedState) ?: personalInboxAvailability(connection, workspace, boundary).notice
            ?: "Personal Inbox sync is unavailable right now; your capture remains safely stored locally."
    }
    // Fresh Inbox uses authoritative generic `inbox_bindings` (never old typed `/v4/` CoS files or hardcoded agents).
    val existingBinding = targetStore.reader.personalInboxBinding(studio.otherstuff.ambulando.core.inbox.PersonalInboxKeys.of(boundary.workspaceId, boundary.appNpub, boundary.signerNpub))
    // Cached agreement only selects a candidate. Each queued operation checks both live records.
    val cos = derivedPersonalInboxChiefOfStaff(targetStore, connection, workspace, existingBinding)
    if (background) {
        val hasPending = targetStore.reader.retryablePersonalInboxOutbox(
            workspace.id,
            includeFailed = includeFailed,
            captureItemId = onlyCaptureItemId,
        ).isNotEmpty()
        if (existingBinding == null && !hasPending && !provisionIfMissing) return null
    }

    val priority = if (background) studio.otherstuff.ambulando.core.sync.SyncPriority.BACKGROUND
        else studio.otherstuff.ambulando.core.sync.SyncPriority.VISIBLE
    return scheduler.perform("personal-inbox:sync:${boundary.id}", priority) {
        val drain = try {
            inboxEngine.drainOutbox(
                assignedCosNpub = cos.npub,
                assignedCosDisplayName = cos.displayName,
                runtimeKind = cos.runtimeKind,
                includeFailed = includeFailed,
                onlyCaptureItemId = onlyCaptureItemId,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            studio.otherstuff.ambulando.core.inbox.PersonalInboxEngine.Drain(
                flushed = 0,
                remaining = 1,
                lastError = e.message ?: "Could not send queued Inbox update; saved locally for retry.",
            )
        }
        val syncError = try {
            inboxEngine.syncInbox(
                assignedCosNpub = cos.npub,
                assignedCosDisplayName = cos.displayName,
                runtimeKind = cos.runtimeKind,
                provisionIfMissing = provisionIfMissing,
                reconcileUnassigned = false,
            )
            null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message ?: "Could not refresh Inbox from server; cached captures preserved."
        }
        drain.lastError ?: syncError
    }
}

/**
 * Explicitly assigns, reassigns, or unassigns the viewer's Personal Inbox Chief of Staff and runtime kind
 * using ONLY generic NStack workspace authority (`inbox_bindings` + atomic channel grant transition).
 */
internal suspend fun AppModel.assignPersonalInboxChiefOfStaffFor(
    connection: ConnectionRecord,
    workspace: WorkspaceRecord,
    boundary: WorkspaceBoundary,
    targetStore: LocalStore,
    scheduler: studio.otherstuff.ambulando.core.sync.SyncScheduler,
    agentNpub: String?,
    displayName: String?,
    runtimeKind: String? = null,
    expectedChoice: String? = agentNpub,
): studio.otherstuff.ambulando.core.inbox.PersonalInboxBinding {
    val inboxEngine = personalInboxEngineFor(connection, workspace, boundary, targetStore)
        ?: error("This workspace cannot hold the Inbox yet")
    val normalizedRuntime = runtimeKind?.trim()?.lowercase()?.takeIf { it == "autopilot" || it == "cloud" }
    return scheduler.perform("personal-inbox:assign:${boundary.id}", studio.otherstuff.ambulando.core.sync.SyncPriority.VISIBLE) {
        check(expectedChoice != null && (agentNpub == null || agentNpub == expectedChoice)) {
            "Your Chief of Staff changed. Reopen Inbox."
        }
        targetStore.reader.verifyPersonalChoice(
            TowerClient(TowerOrigin(boundary.origin), coreSetupTransport(), identity), connection, workspace, expectedChoice
        )
        inboxEngine.ensureProvisioned(
            assignedCosNpub = agentNpub,
            assignedCosDisplayName = displayName,
            runtimeKind = if (agentNpub != null) normalizedRuntime else null,
            reconcileUnassigned = false,
        )
    }
}
