package studio.otherstuff.ambulando.app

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
        check(catalog.reader.state("ambulando.core.backend:"+boundary.connectionNamespace)==null) { "Fresh core requires a verified app installation for this workspace" }
        return null
    }
    val app=AmbulandoCorePackage.bundled()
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
    val schema=AmbulandoCorePackage.javaClass.classLoader!!.getResourceAsStream("app-schema/ambulando-core-v1.json")!!.bufferedReader().use { it.readText() }
    val intents=FreshCoreSqliteIntentStore(store)
    val composition=FreshCoreComposition(client,boundary,backend,schema,{current()},intents)
    val adapter=composition.journal
    val documents=composition.documents
    var personalBootstrapReady=false
    return studio.otherstuff.ambulando.core.workspaces.CoreApplicationRuntime(adapter,store,boundary,
        guard={check(current()==boundary){"Workspace boundary changed"}}, transport=composition.transport, connectionId=connection.id,
        documentCreate=documents::begin,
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
        val record=coreWorkspaceRecord(workspace,app,boundary.origin,boundary.signerNpub)
        val ready=installed?.version==app.version && installed.sha256==app.sha256 && mode.string("manifest_sha256")==app.sha256
        val status=if(ready) "ready" else if(installed != null && installed.version>=app.version && installed.sha256!=app.sha256) "app_update_required"
            else if(workspace.ownerNpub==boundary.signerNpub) "owner_review_required" else "workspace_owner_update_required"
        WorkspaceRecord.parse(JsonObject(record.raw + ("ambulando_update_status" to JsonPrimitive(status))))
    }
}
