package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/** The public application namespace ships with Ambulando; a backend does not choose or install it. */
object AmbulandoCorePackage {
    const val APP_NPUB = "npub1hd37reqgfcnz3pvzj4grknd2nkzc94p9ercmunrxx22razr2rfxsw6dns5"
    fun bundled(): CoreAppPackage = javaClass.classLoader!!.getResourceAsStream("app-schema/ambulando-core-v1.json")
        ?.bufferedReader()?.use { CoreAppPackage.parse(it.readText()) } ?: error("Ambulando schema is missing from this app")
}
data class CoreAppPackage(val appNpub: String, val version: Long, val manifest: String, val sha256: String, val required: Map<String, Long>, val runtimeEnabled: Boolean = false) {
    companion object {
        fun parse(source: String): CoreAppPackage {
            require(source.toByteArray().size <= 2_000_000) { "Ambulando schema is too large" }
            val root = TowerJson.parseToJsonElement(source).jsonObject
            require(root["contract"]?.jsonPrimitive?.content == "org.ambulando.schema.v1" && root["deployment_mode"]?.jsonPrimitive?.content == "fresh_app") { "Unsupported Ambulando schema" }
            val manifest = root.getValue("manifest").jsonObject
            val canonical = AppSchemaManifestDigest.canonical(manifest.toString())
            val hash = root.getValue("manifest_sha256").jsonPrimitive.content
            require(AppSchemaManifestDigest.of(canonical) == hash && manifest["app_slug"]?.jsonPrimitive?.content == "ambulando") { "Ambulando schema digest mismatch" }
            val required = root.getValue("required_contracts").jsonArray.map { it.jsonObject }.associate { it.getValue("id").jsonPrimitive.content to it.getValue("version").jsonPrimitive.long }
            require(required.isNotEmpty() && required.size == root.getValue("required_contracts").jsonArray.size && required.values.all { it > 0 })
            return CoreAppPackage(AmbulandoCorePackage.APP_NPUB, manifest.getValue("version").jsonPrimitive.long, canonical, hash, required, (root["readiness"] as? JsonObject)?.get("client_routing_enabled")?.jsonPrimitive?.booleanOrNull == true)
        }
    }
}
interface CoreConnectionDraftStore {
    suspend fun load(): String?
    suspend fun compareAndSet(expected: String?, replacement: String?): Boolean
}
data class CoreConnectionUiState(
    val boundary: CoreBackendBoundary,
    val serviceNpub: String,
    val workspaces: List<CoreBackendWorkspace> = emptyList(),
    val selected: CoreBackendWorkspace? = null,
    val review: AppSchemaInstallationReview? = null,
    val phase: AppSchemaInstallationPhase? = null,
    val installed: Boolean = false,
    val busy: Boolean = false,
    val pendingCreate: Boolean = false,
    val issue: String? = null,
)

/** Owns online setup commands. Views observe state and explicitly request a command;
 * restore/selection never signs an installation approval or starts a workspace runtime. */
class CoreConnectionFlow(
    private val backend: CoreBackendApi,
    val app: CoreAppPackage,
    private val drafts: CoreConnectionDraftStore,
    private val installationStore: AppSchemaInstallationStore,
    private val installationApi: (WorkspaceBoundary) -> AppSchemaInstallationApi,
    private val attach: suspend (CoreBackendWorkspace, CoreAppPackage) -> Unit,
) {
    private val mutable = MutableStateFlow(CoreConnectionUiState(backend.boundary, backend.serviceNpub))
    val state: StateFlow<CoreConnectionUiState> = mutable.asStateFlow()
    private val mutex = Mutex()
    private var stored: String? = null
    private var loaded = false
    private var pendingCreate: CoreWorkspaceCreateIntent? = null
    private var controller: AppSchemaInstallationController? = null
    private fun boundary(workspace: CoreBackendWorkspace) = WorkspaceBoundary(backend.boundary.origin, backend.boundary.signerNpub, app.appNpub, workspace.workspaceId)
    private suspend fun persist(selected: String?, creation: CoreWorkspaceCreateIntent?) {
        val encoded = buildJsonObject {
            put("version",1); put("origin",backend.boundary.origin); put("signer",backend.boundary.signerNpub); put("service",backend.serviceNpub)
            put("selected",selected?.let(::JsonPrimitive) ?: JsonNull)
            put("creation", creation?.let { buildJsonObject { put("id",it.workspaceId);put("name",it.name);put("description",it.description) } } ?: JsonNull)
        }.toString()
        check(drafts.compareAndSet(stored,encoded)) { "Setup changed on another screen. Close and reopen this connection." }
        stored=encoded; pendingCreate=creation
    }
    private suspend fun load() {
        if(loaded)return
        val value=drafts.load()
        var selected:String?=null
        if(value!=null) {
            require(value.toByteArray().size<=16384) { "Saved setup is unreadable; it has been preserved." }
            val root=TowerJson.parseToJsonElement(value).jsonObject
            require(root["version"]?.jsonPrimitive?.int==1 && root["origin"]?.jsonPrimitive?.content==backend.boundary.origin && root["signer"]?.jsonPrimitive?.content==backend.boundary.signerNpub && root["service"]?.jsonPrimitive?.content==backend.serviceNpub) { "Saved setup belongs to a different connection; it has been preserved." }
            selected=(root["selected"] as? JsonPrimitive)?.contentOrNull
            (root["creation"] as? JsonObject)?.let { pendingCreate=backend.createIntent(it.getValue("name").jsonPrimitive.content,it.getValue("description").jsonPrimitive.content,it.getValue("id").jsonPrimitive.content) }
        }
        stored=value;loaded=true
        val listing=backend.listAll()
        mutable.value=mutable.value.copy(workspaces=listing,pendingCreate=pendingCreate!=null)
        if(selected!=null)selectLocked(backend.read(selected))
    }
    private suspend fun command(action:suspend ()->Unit) = mutex.withLock {
        mutable.value=mutable.value.copy(busy=true,issue=null)
        try {action()}
        catch(e:CancellationException){throw e}
        catch(e:Exception){mutable.value=mutable.value.copy(issue=message(e))}
        finally {
            withContext(NonCancellable) {
                try { controller?.restore()?.let { mutable.value=mutable.value.copy(review=it.review,phase=it.phase) } }
                catch (_: Exception) { /* The original failure remains visible; durable state is never overwritten. */ }
            }
            mutable.value=mutable.value.copy(busy=false,pendingCreate=pendingCreate!=null)
        }
    }
    suspend fun restore()=command{load()}
    suspend fun refresh()=command{load();mutable.value=mutable.value.copy(workspaces=backend.listAll())}
    suspend fun create(name:String,description:String="")=command{
        load()
        check(mutable.value.phase != AppSchemaInstallationPhase.SUBMITTED) { "Reconcile or retry the pending approval before creating another workspace" }
        val intent=pendingCreate ?: backend.createIntent(name,description).also{persist(mutable.value.selected?.workspaceId,it)}
        check(intent.name==name.trim() && intent.description==description) { "A workspace creation may already have been submitted. Retry the saved request." }
        val workspace=backend.create(intent).workspace
        persist(workspace.workspaceId,null)
        mutable.value=mutable.value.copy(workspaces=(mutable.value.workspaces.filterNot{it.workspaceId==workspace.workspaceId}+workspace).sortedBy{it.workspaceId})
        selectLocked(workspace)
    }
    suspend fun retryCreate()=command{
        load();val intent=pendingCreate?:error("No workspace creation is pending")
        val workspace=backend.create(intent).workspace;persist(workspace.workspaceId,null)
        mutable.value=mutable.value.copy(workspaces=(mutable.value.workspaces.filterNot{it.workspaceId==workspace.workspaceId}+workspace).sortedBy{it.workspaceId});selectLocked(workspace)
    }
    suspend fun select(id:String)=command{
        load();check(pendingCreate==null){"Resolve the pending workspace creation first"}
        // Never silently discard a signed request for another workspace.
        check(mutable.value.phase!=AppSchemaInstallationPhase.SUBMITTED){"Reconcile or retry the pending approval before changing workspace"}
        val workspace=backend.read(id);persist(id,null);selectLocked(workspace)
    }
    private suspend fun selectLocked(workspace:CoreBackendWorkspace) {
        backend.capabilities(workspace.workspaceId).requireSupported(app.required)
        val api=installationApi(boundary(workspace))
        controller=AppSchemaInstallationController(api,installationStore)
        val saved=controller!!.restore()
        val status=api.status()
        val installed=status.installed && status.version==app.version && status.sha256==app.sha256
        if(status.installed && !installed && status.version>=app.version)error("This workspace uses another Ambulando schema. Update Ambulando before opening it.")
        mutable.value=mutable.value.copy(selected=workspace,review=saved?.review,phase=saved?.phase,installed=installed)
    }
    suspend fun preview()=command{
        load();val selected=mutable.value.selected?:error("Choose a workspace")
        backend.capabilities(selected.workspaceId).requireSupported(app.required)
        val review=controller!!.prepare(app.manifest,app.sha256)
        mutable.value=mutable.value.copy(review=review,phase=AppSchemaInstallationPhase.REVIEW,installed=false)
    }
    suspend fun approve(reviewedApprovalSha256:String)=command{
        check(mutable.value.review?.manifestSha256==app.sha256 && mutable.value.review?.manifestVersion==app.version){"Cancel the older review before reviewing this app version"}
        controller?.approve(reviewedApprovalSha256)?:error("Review the installation first")
        mutable.value=mutable.value.copy(phase=AppSchemaInstallationPhase.INSTALLED,installed=true)
    }
    suspend fun retry(reviewedApprovalSha256:String)=command{
        val receipt=controller?.retry(reviewedApprovalSha256)?:error("No approval is pending")
        mutable.value=mutable.value.copy(phase=AppSchemaInstallationPhase.INSTALLED,installed=receipt.version==app.version && receipt.sha256==app.sha256)
    }
    suspend fun reconcile()=command{
        val status=controller?.reconcile()?:error("No approval is pending")
        val saved=controller!!.restore()
        mutable.value=mutable.value.copy(phase=saved?.phase,review=saved?.review,installed=status.installed && status.version==app.version && status.sha256==app.sha256)
    }
    suspend fun cancelReview()=command{
        controller?.cancel();mutable.value=mutable.value.copy(review=null,phase=null)
    }
    suspend fun open()=command{
        check(app.runtimeEnabled) { "This Ambulando build cannot yet open the installed core schema. Its verified installation is preserved; update Ambulando when runtime support is available." }
        val selected=mutable.value.selected?:error("Choose a workspace")
        backend.capabilities(selected.workspaceId).requireSupported(app.required)
        val current=backend.read(selected.workspaceId)
        val status=installationApi(boundary(current)).status()
        check(status.installed && status.version==app.version && status.sha256==app.sha256){"The reviewed Ambulando version is no longer installed. Review the current state."}
        attach(current,app)
    }
    private fun message(e:Exception):String = when(e) {
        is CoreBackendError -> when(e.status){403->"Only this NStack's administrator can create a workspace.";503->"This NStack cannot currently provide the required app capabilities. Retry or contact its administrator.";else->"NStack refused this setup operation (${e.code})."}
        is AppSchemaInstallationError -> when(e.status){404->"Only the current workspace owner can approve this installation.";409->"The installed schema changed. Reconcile the pending approval and review again.";503->"App installation is temporarily unavailable on this NStack.";else->"Installation could not be confirmed (${e.code}). Its saved request is preserved for retry."}
        else -> e.message?.take(240) ?: "The connection could not be confirmed. Saved setup is preserved."
    }
}
