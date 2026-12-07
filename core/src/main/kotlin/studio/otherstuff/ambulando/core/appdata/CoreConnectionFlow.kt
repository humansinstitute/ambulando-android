package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/** The public application namespace ships with Ambulando; a backend does not choose or install it. */
object AmbulandoCorePackage {
    const val APP_NPUB = "npub1hd37reqgfcnz3pvzj4grknd2nkzc94p9ercmunrxx22razr2rfxsw6dns5"
    fun bundled(): CoreAppPackage = javaClass.classLoader!!.getResourceAsStream("app-schema/ambulando-core-v1.json")
        ?.bufferedReader()?.use { CoreAppPackage.parse(it.readText()) } ?: error("Ambulando schema is missing from this app")
    /** The bundled profile matching locally verified installation evidence, or null for any other pair. */
    fun verified(version: Long?, sha256: String?): CoreAppPackage? =
        if (version == null || sha256 == null) null else bundled().profile(version, sha256)
}

/** An exact installed manifest the package accepts, and the installed states it may be approved over.
 * Null [installFrom] (a package without declared profiles) accepts whatever preceding version the server reports. */
data class CoreAppProfile(val version: Long, val sha256: String, val installFrom: List<CoreAppInstallBase>?) {
    fun accepts(base: CoreAppInstallBase) = installFrom?.contains(base) ?: (base.version == version - 1)
}
data class CoreAppInstallBase(val version: Long, val sha256: String?)

/** How this package relates to a workspace's exact installed manifest. */
sealed interface CoreAppResolution {
    /** Already installed: use this exact profile for reads, writes and evidence. */
    data class Current(val app: CoreAppPackage) : CoreAppResolution
    /** The owner may review and approve this exact profile over the observed base. */
    data class Install(val app: CoreAppPackage, val base: CoreAppInstallBase) : CoreAppResolution
    /** A newer or unrecognized schema. Never downgraded or upgraded from here. */
    data class Unsupported(val newer: Boolean) : CoreAppResolution
}

/**
 * A package instance is one installation profile: [version], [manifest], [sha256] and [schemaJson] describe the same
 * exact manifest. [profile] derives another declared profile of the same reviewed content; NStack never reuses a version.
 */
data class CoreAppPackage(
    val appNpub: String, val version: Long, val manifest: String, val sha256: String, val required: Map<String, Long>, val runtimeEnabled: Boolean = false,
    val schemaJson: String = "", val profiles: List<CoreAppProfile> = listOf(CoreAppProfile(version, sha256, null)),
) {
    fun profile(version: Long, sha256: String): CoreAppPackage? {
        if (profiles.none { it.version == version && it.sha256 == sha256 }) return null
        if (version == this.version) return takeIf { it.sha256 == sha256 }
        val selected = JsonObject(TowerJson.parseToJsonElement(manifest).jsonObject + ("version" to JsonPrimitive(version)))
        val canonical = AppSchemaManifestDigest.canonical(selected.toString())
        if (AppSchemaManifestDigest.of(canonical) != sha256) return null
        val root = TowerJson.parseToJsonElement(schemaJson).jsonObject
        val source = JsonObject(root + mapOf("manifest" to TowerJson.parseToJsonElement(canonical), "manifest_sha256" to JsonPrimitive(sha256))).toString()
        return copy(version = version, manifest = canonical, sha256 = sha256, schemaJson = source)
    }
    fun resolve(status: AppSchemaInstallationStatus): CoreAppResolution {
        val installedSha = if (status.installed) status.sha256 else null
        if (status.installed) profile(status.version, status.sha256 ?: "")?.let { return CoreAppResolution.Current(it) }
        val base = CoreAppInstallBase(if (status.installed) status.version else 0L, installedSha)
        profiles.firstOrNull { it.accepts(base) }?.let { target ->
            return CoreAppResolution.Install(profile(target.version, target.sha256) ?: error("Ambulando schema profile mismatch"), base)
        }
        return CoreAppResolution.Unsupported(newer = base.version >= (profiles.maxOfOrNull { it.version } ?: version))
    }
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
            val version = manifest.getValue("version").jsonPrimitive.long
            // A package without declared profiles accepts only its own manifest over the server's preceding version.
            val profiles = (root["installation_profiles"] as? JsonArray)?.map { parseProfile(it.jsonObject) }
                ?: listOf(CoreAppProfile(version, hash, null))
            require(profiles.isNotEmpty() && profiles.map { it.version }.toSet().size == profiles.size && profiles.any { it.version == version && it.sha256 == hash }) { "Ambulando schema profiles are inconsistent" }
            require(profiles.all { p -> p.installFrom.orEmpty().all { it.version == p.version - 1 } }) { "Ambulando schema profile base is not the preceding version" }
            require(profiles.flatMap { it.installFrom.orEmpty() }.let { it.size == it.toSet().size }) { "Ambulando schema profile base is ambiguous" }
            val app = CoreAppPackage(AmbulandoCorePackage.APP_NPUB, version, canonical, hash, required, (root["readiness"] as? JsonObject)?.get("client_routing_enabled")?.jsonPrimitive?.booleanOrNull == true, source, profiles)
            // Every declared pair must derive from this package's reviewed content.
            require(profiles.all { app.profile(it.version, it.sha256) != null }) { "Ambulando schema profile digest mismatch" }
            return app
        }
        private fun parseProfile(value: JsonObject): CoreAppProfile {
            val hash = Regex("^[a-f0-9]{64}$")
            val version = value.getValue("manifest_version").jsonPrimitive.long
            val sha = value.getValue("manifest_sha256").jsonPrimitive.content
            val bases = value.getValue("install_from").jsonArray.map { it.jsonObject }.map { base ->
                val baseVersion = base.getValue("manifest_version").jsonPrimitive.long
                val baseSha = (base.getValue("manifest_sha256") as? JsonPrimitive)?.takeIf { it.isString }?.content
                require(baseVersion >= 0 && (baseVersion == 0L) == (baseSha == null) && (baseSha == null || hash.matches(baseSha))) { "Invalid Ambulando schema profile base" }
                CoreAppInstallBase(baseVersion, baseSha)
            }
            require(version > 0 && hash.matches(sha)) { "Invalid Ambulando schema profile" }
            return CoreAppProfile(version, sha, bases)
        }
    }
}
interface CoreConnectionDraftStore {
    suspend fun load(): String?
    suspend fun compareAndSet(expected: String?, replacement: String?): Boolean
}
/** Which operation a failure belongs to; the same HTTP status means different things for different operations. */
enum class CoreOperation { LIST, SELECT, CREATE, PREVIEW, APPROVE, OPEN, RECONCILE }
enum class CoreIssueKind { GENERIC, NOT_OWNER, NOT_AVAILABLE, CREATE_REFUSED, SERVER_UNSUPPORTED, UPDATE_NEEDED, INTERRUPTED, SAVED_STATE, OPEN_FAILED, APPROVAL_UNCERTAIN }
/** What the workspace list shows beside each workspace. Derived only from verified installation status, ownership and whether
 * this build can run the installed data model. */
enum class CoreWorkspaceReadiness { READY, NEEDS_SETUP, OWNER_MUST_SET_UP, UPDATE_NEEDED }

data class CoreConnectionUiState(
    val boundary: CoreBackendBoundary,
    val serviceNpub: String,
    val workspaces: List<CoreBackendWorkspace> = emptyList(),
    val selected: CoreBackendWorkspace? = null,
    val review: AppSchemaInstallationReview? = null,
    val phase: AppSchemaInstallationPhase? = null,
    val installed: Boolean = false,
    /** The exact profile installed (when [installed]) or offered for review over the observed base. */
    val target: CoreAppPackage? = null,
    val busy: Boolean = false,
    val pendingCreate: Boolean = false,
    val issue: String? = null,
    val issueKind: CoreIssueKind? = null,
    /** Machine code of the last failure, for Technical details only. */
    val issueCode: String? = null,
    val readiness: Map<String, CoreWorkspaceReadiness> = emptyMap(),
    /** True from the first successful listing, so an empty list means "no workspaces" rather than "not loaded yet". */
    val listed: Boolean = false,
    /** Changes with every listing; status chips loaded for an older listing are discarded. */
    val listing: Int = 0,
    /** The step that is running now, for progress text such as "Opening Acme…". */
    val working: CoreOperation? = null,
    /** True once the chosen workspace was verified and handed to the app. */
    val opened: Boolean = false,
)

private class CoreUpdateRequired(message: String) : IllegalStateException(message)

/** Owns online setup commands. Views observe state and request a command. Choosing a workspace verifies it, prepares the
 * side-effect-free review for an owner and opens an already-installed workspace; only an explicit setup command signs an
 * installation approval. Restoring a saved draft never signs, approves or starts a workspace runtime. */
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
    private var operation = CoreOperation.LIST
    private var pendingCreate: CoreWorkspaceCreateIntent? = null
    private var controller: AppSchemaInstallationController? = null
    /** The declared profile for the selected workspace's exact installed state (see [CoreAppPackage.resolve]). */
    private var resolution: CoreAppResolution? = null
    /** Status lookups in flight; any command other than listing cancels them so the chosen workspace never queues behind them. */
    @Volatile private var statusJob: Job? = null
    /** Workspace id -> listing whose chip came from that workspace's own selection, which is fresher than a list lookup. */
    private val verified = ConcurrentHashMap<String, Int>()
    private val looked = ConcurrentHashMap<String, Int>()
    private fun boundary(workspace: CoreBackendWorkspace) = WorkspaceBoundary(backend.boundary.origin, backend.boundary.signerNpub, app.appNpub, workspace.workspaceId)
    private fun isOwner(workspace: CoreBackendWorkspace) = workspace.ownerNpub == backend.boundary.signerNpub
    private suspend fun persist(selected: String?, creation: CoreWorkspaceCreateIntent?) {
        val encoded = buildJsonObject {
            put("version",1); put("origin",backend.boundary.origin); put("signer",backend.boundary.signerNpub); put("service",backend.serviceNpub)
            put("selected",selected?.let(::JsonPrimitive) ?: JsonNull)
            put("creation", creation?.let { buildJsonObject { put("id",it.workspaceId);put("name",it.name);put("description",it.description) } } ?: JsonNull)
        }.toString()
        check(drafts.compareAndSet(stored,encoded)) { SAVED_STATE_CHANGED }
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
        list()
        mutable.update { s -> s.copy(pendingCreate=pendingCreate!=null) }
        if(selected!=null)selectLocked(backend.read(selected))
    }
    /** The list is usable as soon as it arrives. Status chips are loaded separately by [loadStatuses] and never block it. */
    private suspend fun list() {
        val listing=backend.listAll()
        val ids=listing.mapTo(HashSet()) { it.workspaceId }
        mutable.update { s -> s.copy(workspaces=listing,listed=true,listing=s.listing+1,readiness=s.readiness.filterKeys { it in ids }) }
    }
    /** Best-effort status chips for the current listing, outside the command lock, so a slow or failing workspace never delays
     * listing, choosing or opening another one. Run by the visible list and cancelled with it; any other command cancels it
     * too. Lookups that have not started are skipped once a workspace is being chosen, and a result is discarded when the
     * listing changed or that workspace was already verified by its own selection. Every lookup goes through the same
     * boundary-checked installation API, so a changed identity or a closed connection yields no chip. */
    suspend fun loadStatuses() {
        val snapshot=mutable.value
        if(!snapshot.listed)return
        val generation=snapshot.listing
        fun choosing()=mutable.value.let { it.listing!=generation || it.selected!=null || (it.working!=null && it.working!=CoreOperation.LIST) }
        if(choosing())return
        val gate=Semaphore(STATUS_CONCURRENCY)
        coroutineScope {
            statusJob=coroutineContext[Job]
            snapshot.workspaces.take(MAX_STATUS_LOOKUPS).filter { looked[it.workspaceId]!=generation }.forEach { workspace ->
                launch {
                    gate.withPermit {
                        if(choosing())return@withPermit
                        val value=try { readiness(isOwner(workspace),installationApi(boundary(workspace)).status(),app) }
                            catch(e:CancellationException) { throw e }
                            catch(_:Exception) { null } ?: return@withPermit
                        looked[workspace.workspaceId]=generation
                        mutable.update { s ->
                            if(s.listing!=generation || verified[workspace.workspaceId]==generation || s.workspaces.none { it.workspaceId==workspace.workspaceId }) s
                            else s.copy(readiness=s.readiness+(workspace.workspaceId to value))
                        }
                    }
                }
            }
        }
    }
    private suspend fun command(op:CoreOperation=CoreOperation.SELECT,action:suspend ()->Unit):Unit {
        // The chosen step has priority over list decoration: stop status lookups before waiting for the lock.
        if(op!=CoreOperation.LIST) statusJob?.cancel()
        mutex.withLock { runCommand(op,action) }
    }
    private suspend fun runCommand(op:CoreOperation,action:suspend ()->Unit) {
        operation=op
        mutable.update { s -> s.copy(busy=true,issue=null,issueKind=null,issueCode=null,working=op) }
        try {action()}
        catch(e:CancellationException){throw e}
        catch(e:Exception){failure(e)}
        finally {
            withContext(NonCancellable) {
                try { controller?.restore()?.let { mutable.update { s -> s.copy(review=it.review,phase=it.phase) } } }
                catch (_: Exception) { /* The original failure remains visible; durable state is never overwritten. */ }
            }
            mutable.update { s -> s.copy(busy=false,working=null,pendingCreate=pendingCreate!=null) }
        }
    }
    suspend fun restore()=command(CoreOperation.LIST){load()}
    suspend fun refresh()=command(CoreOperation.LIST){load();list()}
    suspend fun create(name:String,description:String="")=command(CoreOperation.CREATE){
        load()
        check(mutable.value.phase != AppSchemaInstallationPhase.SUBMITTED) { "Reconcile or retry the pending approval before creating another workspace" }
        val intent=pendingCreate ?: backend.createIntent(name,description).also{persist(mutable.value.selected?.workspaceId,it)}
        check(intent.name==name.trim() && intent.description==description) { "A workspace creation may already have been submitted. Retry the saved request." }
        createLocked(intent)
    }
    suspend fun retryCreate()=command(CoreOperation.CREATE){load();createLocked(pendingCreate?:error("No workspace creation is pending"))}
    private suspend fun createLocked(intent:CoreWorkspaceCreateIntent) {
        val workspace=backend.create(intent).workspace
        persist(workspace.workspaceId,null)
        mutable.update { s -> s.copy(workspaces=(s.workspaces.filterNot{it.workspaceId==workspace.workspaceId}+workspace).sortedBy{it.workspaceId}) }
        selectLocked(workspace)
        afterChoice()
    }
    /** Selection alone: verifies and shows the workspace. [choose] additionally continues the setup journey. */
    suspend fun select(id:String)=command(CoreOperation.SELECT){selectChecked(id)}
    private suspend fun selectChecked(id:String) {
        load();check(pendingCreate==null){"Resolve the pending workspace creation first"}
        // Never silently discard a signed request for another workspace.
        check(mutable.value.phase!=AppSchemaInstallationPhase.SUBMITTED || mutable.value.selected?.workspaceId==id){"Reconcile or retry the pending approval before changing workspace"}
        val workspace=backend.read(id);persist(id,null);selectLocked(workspace)
    }
    /** The person's explicit choice of one workspace: verify it, then open it, or (for an owner) prepare its review. */
    suspend fun choose(id:String)=command(CoreOperation.SELECT){selectChecked(id);afterChoice()}
    /** Leaves the selected workspace without approving anything. A submitted approval whose outcome is unknown stays pinned. */
    suspend fun leaveWorkspace()=command(CoreOperation.SELECT){
        load()
        if(mutable.value.phase==AppSchemaInstallationPhase.SUBMITTED) error("Check the pending approval before leaving this workspace")
        if(mutable.value.phase==AppSchemaInstallationPhase.REVIEW) controller?.cancel()
        persist(null,pendingCreate);controller=null;resolution=null
        mutable.update { s -> s.copy(selected=null,review=null,phase=null,installed=false,target=null) }
    }
    private suspend fun selectLocked(workspace:CoreBackendWorkspace) {
        backend.capabilities(workspace.workspaceId).requireSupported(app.required)
        val api=installationApi(boundary(workspace))
        controller=AppSchemaInstallationController(api,installationStore)
        var saved=controller!!.restore()
        var status=api.status()
        // An unknown submitted approval is reconciled by a read as soon as it is shown; this never signs.
        if(saved?.phase==AppSchemaInstallationPhase.SUBMITTED) { controller!!.reconcile(); saved=controller!!.restore(); status=api.status() }
        resolution=null
        val resolved=resolve(status)
        val verifiedReadiness=readiness(isOwner(workspace),status,app)
        mutable.update { s -> verified[workspace.workspaceId]=s.listing
            s.copy(selected=workspace,review=saved?.review,phase=saved?.phase,installed=resolved is CoreAppResolution.Current,target=resolved.app,
                readiness=s.readiness+(workspace.workspaceId to verifiedReadiness)) }
    }
    /** Maps the exact installed state to a declared profile; newer and unrecognized states fail closed as an update need. */
    private fun resolve(status:AppSchemaInstallationStatus):CoreAppResolution {
        val resolved=app.resolve(status)
        if(resolved is CoreAppResolution.Unsupported) {
            mutable.update { s -> s.copy(installed=false,target=null) }
            throw CoreUpdateRequired(if(resolved.newer)"This workspace uses another Ambulando data model. Update Ambulando before opening it."
                else "This workspace has an Ambulando data model this version cannot upgrade safely. Its data is unchanged.")
        }
        resolution=resolved
        return resolved
    }
    private val CoreAppResolution.app:CoreAppPackage? get()=when(this){is CoreAppResolution.Current->app;is CoreAppResolution.Install->app;else->null}
    private suspend fun afterChoice() {
        val s=mutable.value;val workspace=s.selected?:return
        if(s.installed){openLocked();return}
        if(s.phase==AppSchemaInstallationPhase.SUBMITTED || s.phase==AppSchemaInstallationPhase.HELD) return
        // A saved review is current only for the profile and exact base resolved now.
        val install=resolution as? CoreAppResolution.Install
        val stale=s.review!=null && (install==null || s.review.manifestSha256!=install.app.sha256 || s.review.manifestVersion!=install.app.version ||
            s.review.expectedVersion!=install.base.version || s.review.expectedSha256!=install.base.sha256)
        if(stale) { operation=CoreOperation.PREVIEW;controller?.cancel();mutable.update { s -> s.copy(review=null,phase=null) } }
        // Review is a read-only owner preview; a non-owner gets an explanation instead of a doomed request. A build that cannot
        // run the core data model explains that an update is needed instead of preparing a setup it could not open.
        if(app.runtimeEnabled && isOwner(workspace) && mutable.value.review==null) previewLocked()
    }
    suspend fun preview()=command(CoreOperation.PREVIEW){load();previewLocked()}
    private suspend fun previewLocked() {
        operation=CoreOperation.PREVIEW
        val selected=mutable.value.selected?:error("Choose a workspace")
        backend.capabilities(selected.workspaceId).requireSupported(app.required)
        val install=resolution as? CoreAppResolution.Install ?: error("This workspace already has the current Ambulando schema")
        // The server's preview must report exactly the base this profile was resolved from.
        val review=controller!!.prepare(install.app.manifest,install.app.sha256) { version,sha -> version==install.base.version && sha==install.base.sha256 }
        mutable.update { s -> s.copy(review=review,phase=AppSchemaInstallationPhase.REVIEW,installed=false,target=install.app) }
    }
    suspend fun approve(reviewedApprovalSha256:String)=command(CoreOperation.APPROVE){approveLocked(reviewedApprovalSha256)}
    private suspend fun approveLocked(reviewedApprovalSha256:String) {
        operation=CoreOperation.APPROVE
        val install=resolution as? CoreAppResolution.Install
        val review=mutable.value.review
        check(install!=null && review?.manifestSha256==install.app.sha256 && review.manifestVersion==install.app.version &&
            review.expectedVersion==install.base.version && review.expectedSha256==install.base.sha256){"Cancel the older review before reviewing this app version"}
        controller?.approve(reviewedApprovalSha256)?:error("Review the installation first")
        resolution=CoreAppResolution.Current(install.app)
        mutable.update { s -> s.copy(phase=AppSchemaInstallationPhase.INSTALLED,installed=true,target=install.app) }
    }
    /** The reviewed approval, then the verified opening of this one workspace. An uncertain earlier submission is reconciled first. */
    suspend fun setUpAndOpen(reviewedApprovalSha256:String)=command(CoreOperation.APPROVE){
        when(mutable.value.phase) {
            AppSchemaInstallationPhase.REVIEW -> approveLocked(reviewedApprovalSha256)
            AppSchemaInstallationPhase.SUBMITTED -> { reconcileLocked(); if(!mutable.value.installed) retryLocked(reviewedApprovalSha256) }
            AppSchemaInstallationPhase.INSTALLED -> Unit
            else -> error("Review the installation first")
        }
        openLocked()
    }
    suspend fun retry(reviewedApprovalSha256:String)=command(CoreOperation.APPROVE){retryLocked(reviewedApprovalSha256)}
    private suspend fun retryLocked(reviewedApprovalSha256:String) {
        operation=CoreOperation.APPROVE
        val receipt=controller?.retry(reviewedApprovalSha256)?:error("No approval is pending")
        // Only the reviewed target's receipt counts; opening re-verifies the installed state either way.
        val reviewed=(resolution as? CoreAppResolution.Install)?.app
        val installed=app.profile(receipt.version,receipt.sha256)?.takeIf { reviewed==null || it.version==reviewed.version && it.sha256==reviewed.sha256 }
        if(installed!=null)resolution=CoreAppResolution.Current(installed)
        mutable.update { s -> s.copy(phase=AppSchemaInstallationPhase.INSTALLED,installed=installed!=null,target=installed ?: s.target) }
    }
    suspend fun reconcile()=command(CoreOperation.RECONCILE){reconcileLocked()}
    private suspend fun reconcileLocked() {
        operation=CoreOperation.RECONCILE
        val status=controller?.reconcile()?:error("No approval is pending")
        val saved=controller!!.restore()
        mutable.update { s -> s.copy(phase=saved?.phase,review=saved?.review) }
        val resolved=resolve(status)
        mutable.update { s -> s.copy(installed=resolved is CoreAppResolution.Current,target=resolved.app) }
    }
    suspend fun cancelReview()=command(CoreOperation.PREVIEW){
        controller?.cancel();mutable.update { s -> s.copy(review=null,phase=null) }
    }
    /** One recovery action for every failed step: check what really happened on the server first, then continue the safe next step. */
    suspend fun tryAgain()=command(CoreOperation.RECONCILE){
        load()
        val s=mutable.value
        val workspace=s.selected
        when {
            pendingCreate!=null -> { operation=CoreOperation.CREATE; createLocked(pendingCreate!!) }
            workspace==null -> { operation=CoreOperation.LIST; list() }
            s.phase==AppSchemaInstallationPhase.SUBMITTED -> {
                reconcileLocked()
                if(!mutable.value.installed && mutable.value.phase==AppSchemaInstallationPhase.SUBMITTED) retryLocked(mutable.value.review!!.approvalSha256)
                if(mutable.value.installed) openLocked()
            }
            else -> { operation=CoreOperation.SELECT; selectLocked(backend.read(workspace.workspaceId)); afterChoice() }
        }
    }
    suspend fun open()=command(CoreOperation.OPEN){openLocked()}
    private suspend fun openLocked() {
        operation=CoreOperation.OPEN
        mutable.update { s -> s.copy(working=CoreOperation.OPEN) }
        if(!app.runtimeEnabled) throw CoreUpdateRequired("This Ambulando build cannot yet open the installed core schema. Its verified installation is preserved; update Ambulando when runtime support is available.")
        val selected=mutable.value.selected?:error("Choose a workspace")
        backend.capabilities(selected.workspaceId).requireSupported(app.required)
        val current=backend.read(selected.workspaceId)
        val installed=resolve(installationApi(boundary(current)).status()) as? CoreAppResolution.Current
            ?: error("The reviewed Ambulando version is no longer installed. Review the current state.")
        attach(current,installed.app)
        mutable.update { s -> s.copy(opened=true) }
    }
    private fun failure(e:Exception) {
        val name=mutable.value.selected?.name
        val account="…"+backend.boundary.signerNpub.takeLast(4)
        val code=(e as? CoreBackendError)?.code ?: (e as? AppSchemaInstallationError)?.code
        val status=(e as? CoreBackendError)?.status ?: (e as? AppSchemaInstallationError)?.status
        val op=operation
        val (kind,text)=when {
            e is CoreUpdateRequired -> CoreIssueKind.UPDATE_NEEDED to (e.message ?: "Update Ambulando to open this workspace.")
            code in INTERRUPTED_CODES -> CoreIssueKind.INTERRUPTED to "Connection was interrupted because your account was locked or the connection changed. Start again."
            e is CoreBackendError && code=="required_core_capability_unavailable" || e is CoreBackendError && status==503 ->
                CoreIssueKind.SERVER_UNSUPPORTED to "This NStack doesn't support everything Ambulando needs yet. Ask its admin to update it."
            e is CoreBackendError && status==403 && op==CoreOperation.CREATE -> CoreIssueKind.CREATE_REFUSED to "Only this NStack's admin can create workspaces. Choose an existing workspace instead."
            e is CoreBackendError && (status==403 || status==404) -> CoreIssueKind.NOT_AVAILABLE to
                (if(op==CoreOperation.LIST) "This NStack didn't let your account ($account) list workspaces. Ask its admin to check your access." else "Your account ($account) can't open ${name?:"this workspace"}. Ask its owner to add you.")
            e is AppSchemaInstallationError && status==404 && (op==CoreOperation.PREVIEW || op==CoreOperation.APPROVE) ->
                CoreIssueKind.NOT_OWNER to "Ambulando isn't set up in ${name?:"this workspace"} yet. Only its owner can do that."
            e is AppSchemaInstallationError && status==404 -> CoreIssueKind.NOT_AVAILABLE to "Your account ($account) can't open ${name?:"this workspace"}. Ask its owner to add you."
            e is AppSchemaInstallationError && code=="unexpected_installation_base" -> CoreIssueKind.SAVED_STATE to "This workspace's installed data model changed before review. Choose the workspace again to review the current state."
            e is AppSchemaInstallationError && status==409 -> CoreIssueKind.SAVED_STATE to "The workspace's data model changed while setting up. Try again to review the current state."
            e is AppSchemaInstallationError && status==503 -> CoreIssueKind.SERVER_UNSUPPORTED to "Setup is temporarily unavailable on this NStack. Try again shortly."
            e is IllegalStateException && e.message==SAVED_STATE_CHANGED -> CoreIssueKind.SAVED_STATE to "Setup changed on another screen. Close and reopen this connection."
            op==CoreOperation.OPEN -> CoreIssueKind.OPEN_FAILED to "${name?:"This workspace"} is set up but couldn't open yet. Nothing was lost."
            op==CoreOperation.APPROVE || mutable.value.phase==AppSchemaInstallationPhase.SUBMITTED -> CoreIssueKind.APPROVAL_UNCERTAIN to "Setup didn't finish. Nothing was lost. Try again to check what happened."
            e is CoreBackendError || e is AppSchemaInstallationError -> CoreIssueKind.GENERIC to "NStack couldn't complete this step. Nothing was lost."
            else -> CoreIssueKind.GENERIC to (e.message?.take(240) ?: "The connection could not be confirmed. Saved setup is preserved.")
        }
        mutable.update { s -> s.copy(issue=text,issueKind=kind,issueCode=code?.let { c -> status?.let { "$c ($it)" } ?: c }) }
    }
    companion object {
        private const val SAVED_STATE_CHANGED = "Setup changed on another screen. Close and reopen this connection."
        private const val MAX_STATUS_LOOKUPS = 25
        private const val STATUS_CONCURRENCY = 4
        private val INTERRUPTED_CODES = setOf("backend_boundary_changed","boundary_changed","identity_changed","identity_locked","stored_boundary_mismatch")
        /** Pure so every combination of ownership and installed state is verified without a server. */
        fun readiness(owner:Boolean,status:AppSchemaInstallationStatus,app:CoreAppPackage):CoreWorkspaceReadiness =
            // Ready means this build can open it now with a declared profile, not just that some data model is installed.
            if(!app.runtimeEnabled) CoreWorkspaceReadiness.UPDATE_NEEDED
            else when(app.resolve(status)) {
                is CoreAppResolution.Current -> CoreWorkspaceReadiness.READY
                is CoreAppResolution.Unsupported -> CoreWorkspaceReadiness.UPDATE_NEEDED
                is CoreAppResolution.Install -> if(owner) CoreWorkspaceReadiness.NEEDS_SETUP else CoreWorkspaceReadiness.OWNER_MUST_SET_UP
            }
    }
}
