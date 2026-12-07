package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import kotlinx.serialization.json.*
import java.io.IOException

class CoreConnectionFlowTest {
    private val origin = TowerOrigin("https://core.example")
    private val service = TestKeys.syntheticNpub(0x22)
    private val appNpub = TestKeys.syntheticNpub(0x33)
    private val workspace = "00000000-0000-4000-8000-000000000001"
    private val backendBoundary = CoreBackendBoundary(origin.toString(), TestKeys.NPUB)
    private val boundary = WorkspaceBoundary(origin.toString(), TestKeys.NPUB, appNpub, workspace)
    private val manifest = """{"version":1,"app_slug":"ambulando","verbs":{},"tables":{}}"""
    private val app = CoreAppPackage(appNpub, 1, manifest, AppSchemaManifestDigest.of(manifest), mapOf("app-installation.v1" to 1), true)
    private val signer = EventSigner { NostrKeys.sign(it, TestKeys.SECRET_HEX.chunked(2).map { b -> b.toInt(16).toByte() }.toByteArray()) }
    private class Draft : CoreConnectionDraftStore {
        var value: String? = null
        override suspend fun load() = value
        override suspend fun compareAndSet(expected: String?, replacement: String?): Boolean { if(value != expected)return false; value=replacement;return true }
    }
    private class InstallationStore : AppSchemaInstallationStore {
        val values=mutableMapOf<WorkspaceBoundary,String>()
        override suspend fun load(boundary: WorkspaceBoundary)=values[boundary]
        override suspend fun compareAndSet(boundary: WorkspaceBoundary,expected:String?,replacement:String?):Boolean {
            if(values[boundary]!=expected)return false
            if(replacement==null)values.remove(boundary) else values[boundary]=replacement
            return true
        }
    }
    private val second = "00000000-0000-4000-8000-000000000002"
    private inner class Server : HttpTransport {
        val installedIds=mutableSetOf<String>()
        var installed:Boolean get()=rowId in installedIds; set(v){if(v)installedIds+=rowId else installedIds-=rowId}
        var commits=0;var lost=false;var stale=false;var failApproval=false;val approvalBodies=mutableListOf<String>()
        var requests=0; var rowId=workspace; var rowName="Test workspace"; var loseCreate=false; var createBody:String?=null; val createBodies=mutableListOf<String>()
        var owner=TestKeys.NPUB; var previews=0; var extraIds=listOf<String>()
        /** Forces a status for the first request whose "METHOD url-suffix" matches, e.g. `"POST /preview"`. */
        var forced=mutableMapOf<String,Int>()
        val capabilityIds=mutableListOf<String>()
        /** Installation status reads of this workspace never answer, like an unreachable or very slow workspace. */
        var hangStatusOf:String?=null; val hung=CompletableDeferred<Unit>(); val statusReads=mutableListOf<String>()
        override suspend fun send(request: HttpRequest):HttpResponse {
            requests++
            fun reply(value:JsonObject,status:Int=200)=HttpResponse(status,value.toString().toByteArray())
            forced.entries.firstOrNull { (key,_) -> request.method==key.substringBefore(' ') && request.url.endsWith(key.substringAfter(' ')) }?.let { return reply(jsonObjectOf("code" to "forced_refusal"),it.value) }
            if(request.method=="POST" && request.url.endsWith("/api/v5/workspaces")) {
                val body=request.body!!.toString(Charsets.UTF_8);createBodies+=body
                val parsed=TowerJson.parseToJsonElement(body).jsonObject
                rowId=parsed.getValue("workspace_id").jsonPrimitive.content;rowName=parsed.getValue("name").jsonPrimitive.content
            }
            val urlId=Regex("/api/v5/workspaces/([0-9a-f-]{36})").find(request.url)?.groupValues?.get(1) ?: rowId
            fun rowOf(id:String)=jsonObjectOf("workspace_id" to id,"service_npub" to service,"workspace_service_npub" to CoreBackendApi.namespaceIdentity(service,owner,id),"workspace_owner_npub" to owner,"name" to if(id==rowId)rowName else "Workspace $id","description" to "")
            val row=rowOf(urlId)
            if(request.method=="POST" && request.url.endsWith("/api/v5/workspaces")) {
                val replay=createBody!=null;createBody=createBodies.last()
                if(loseCreate){loseCreate=false;throw IOException("lost workspace answer")}
                return reply(jsonObjectOf("workspace" to rowOf(rowId),"replayed" to replay))
            }
            if(request.url.endsWith("/capabilities")){capabilityIds+=urlId;return reply(jsonObjectOf("contract" to "nstack-core-capabilities-v1","workspace_id" to urlId,"ready" to true,"features" to listOf(mapOf("id" to "app-installation.v1","version" to 1,"ready" to true)),"limits" to mapOf("app_tables" to 100,"resource_count" to 1000,"resource_grants" to 256,"atomic_rows" to 100,"object_bytes" to 8388608),"resource_inheritance" to false,"private_content_encryption" to false))}
            if(request.url.contains("/installation")) {
                val has=urlId in installedIds
                if(request.method=="GET"){statusReads+=urlId;if(urlId==hangStatusOf)hung.await()}
                if(request.method=="GET")return reply(jsonObjectOf("workspace_id" to urlId,"app_npub" to appNpub,"installed" to has,"manifest_version" to if(has)1 else 0,"manifest_sha256" to if(has)app.sha256 else null))
                if(request.url.endsWith("/preview")){previews++;return reply(jsonObjectOf("workspace_id" to urlId,"app_npub" to appNpub,"manifest" to TowerJson.parseToJsonElement(manifest),"manifest_sha256" to app.sha256,"expected_version" to 0,"expected_sha256" to null,"changes" to listOf(mapOf("table" to "messages","created" to true)),"added_verbs" to emptyMap<String,String>()))}
                approvalBodies += request.body!!.toString(Charsets.UTF_8)
                if(stale)return reply(jsonObjectOf("code" to "installation_conflict"),409)
                if(failApproval){failApproval=false;throw IOException("approval never reached the server")}
                val replay=has
                if(!has){commits++;installedIds+=urlId}
                if(lost){lost=false;throw IOException("lost answer")}
                return reply(jsonObjectOf("approved" to true,"manifest_version" to 1,"checksum" to app.sha256,"replayed" to replay))
            }
            if(request.url.contains("?limit="))return reply(jsonObjectOf("workspaces" to (listOf(rowOf(rowId))+extraIds.map(::rowOf)),"has_more" to false,"next_after" to null))
            return reply(jsonObjectOf("workspace" to row))
        }
    }
    private fun flow(server:Server,draft:Draft,store:InstallationStore,current:()->Boolean={true},runtime:Boolean=true,attach:()->Unit={}):CoreConnectionFlow {
        val client=TowerClient(origin,server,signer)
        val backend=CoreBackendApi(client,backendBoundary,service) { if(current())backendBoundary else null }
        return CoreConnectionFlow(backend,app.copy(runtimeEnabled=runtime),draft,store,{ selectedBoundary -> AppSchemaInstallationApi(client,selectedBoundary) { if(current())selectedBoundary else null } }) { _,_->attach() }
    }
    @Test fun restoreAndPreviewNeverApproveAndExactRetrySurvivesRecreation()=runBlocking {
        val server=Server();val draft=Draft();val store=InstallationStore();var opened=0
        var flow=flow(server,draft,store,attach={opened++})
        flow.restore();flow.select(workspace);flow.preview()
        assertNull(flow.state.value.issue);assertEquals(0,server.commits)
        val review=flow.state.value.review!!
        server.lost=true;flow.approve(review.approvalSha256)
        assertEquals(AppSchemaInstallationPhase.SUBMITTED,flow.state.value.phase);assertEquals(1,server.commits)
        val before=server.approvalBodies.size
        flow=flow(server,draft,store,attach={opened++});flow.restore()
        // Restoring only reads: the unknown outcome is reconciled with the server, never silently re-signed.
        assertEquals(before,server.approvalBodies.size)
        assertEquals(AppSchemaInstallationPhase.INSTALLED,flow.state.value.phase);assertTrue(flow.state.value.installed)
        assertEquals(0,opened)
        flow.open();assertEquals(1,opened)
    }
    @Test fun cancelStaleBoundaryAndUnsupportedRuntimeNeverAttach()=runBlocking {
        val server=Server();val draft=Draft();val store=InstallationStore();var current=true;var opened=0
        val flow=flow(server,draft,store,{current},runtime=false,attach={opened++})
        flow.restore();flow.select(workspace);flow.preview();flow.cancelReview();assertNull(flow.state.value.review);assertEquals(0,server.commits)
        flow.preview();server.stale=true;flow.approve(flow.state.value.review!!.approvalSha256)
        assertEquals(AppSchemaInstallationPhase.HELD,flow.state.value.phase);assertEquals(0,server.commits)
        flow.open();assertEquals(0,opened);assertTrue(flow.state.value.issue!!.contains("cannot yet open"))
        current=false;val before=server.requests;flow.refresh();assertEquals(before,server.requests);assertNotNull(flow.state.value.issue)
    }
    @Test fun lostWorkspaceCreationRetriesSavedIdentityAfterRecreation()=runBlocking {
        val server=Server();val draft=Draft();val store=InstallationStore()
        var flow=flow(server,draft,store)
        flow.restore();server.loseCreate=true;flow.create("Created workspace")
        assertTrue(flow.state.value.pendingCreate)
        val first=server.createBodies.single()
        flow=flow(server,draft,store);flow.restore();flow.retryCreate()
        assertNull(flow.state.value.issue)
        assertFalse(flow.state.value.pendingCreate)
        assertEquals(listOf(first,first),server.createBodies)
        assertEquals("Created workspace",flow.state.value.selected!!.name)
        assertEquals(0,server.commits)
    }


    @Test fun chooseInstalledWorkspaceOpensAutomaticallyWithoutApproving()=runBlocking {
        val server=Server().apply{installed=true};var opened=mutableListOf<String>()
        val flow=flowCapturing(server,Draft(),InstallationStore(),opened)
        flow.restore();flow.loadStatuses();assertEquals(CoreWorkspaceReadiness.READY,flow.state.value.readiness[workspace]);assertTrue(opened.isEmpty())
        flow.choose(workspace)
        assertNull(flow.state.value.issue);assertEquals(listOf(workspace),opened);assertTrue(server.approvalBodies.isEmpty())
    }
    @Test fun ownerChoosingUninstalledWorkspaceGetsAReviewWithoutAnyApproval()=runBlocking {
        val server=Server();val opened=mutableListOf<String>();val flow=flowCapturing(server,Draft(),InstallationStore(),opened)
        flow.restore();flow.loadStatuses();assertEquals(CoreWorkspaceReadiness.NEEDS_SETUP,flow.state.value.readiness[workspace])
        flow.choose(workspace)
        assertEquals(AppSchemaInstallationPhase.REVIEW,flow.state.value.phase);assertNotNull(flow.state.value.review)
        assertEquals(1,server.previews);assertEquals(0,server.commits);assertTrue(server.approvalBodies.isEmpty());assertTrue(opened.isEmpty())
    }
    @Test fun setUpAndOpenApprovesExactlyTheReviewedBodyOnceThenOpensOnlyThatWorkspace()=runBlocking {
        val server=Server().apply{extraIds=listOf(second)};val opened=mutableListOf<String>();val flow=flowCapturing(server,Draft(),InstallationStore(),opened)
        flow.restore();flow.choose(workspace)
        val review=flow.state.value.review!!
        flow.setUpAndOpen(review.approvalSha256)
        assertNull(flow.state.value.issue);assertEquals(listOf(review.approvalBody),server.approvalBodies);assertEquals(1,server.commits)
        assertEquals(listOf(workspace),opened)
        // The other workspace was never selected, approved or enabled.
        assertFalse(second in server.installedIds);assertFalse(second in server.capabilityIds)
    }
    @Test fun nonOwnerGetsAnExplanationAndNoDoomedPreviewRequest()=runBlocking {
        val other=TestKeys.syntheticNpub(0x44)
        val server=Server().apply{owner=other};val opened=mutableListOf<String>();val flow=flowCapturing(server,Draft(),InstallationStore(),opened)
        flow.restore();flow.loadStatuses();assertEquals(CoreWorkspaceReadiness.OWNER_MUST_SET_UP,flow.state.value.readiness[workspace])
        flow.choose(workspace)
        assertNull(flow.state.value.review);assertEquals(0,server.previews);assertTrue(opened.isEmpty());assertNull(flow.state.value.issue)
        assertEquals(workspace,flow.state.value.selected!!.workspaceId)
    }
    @Test fun nonOwnerOfAnInstalledWorkspaceStillOpensIt()=runBlocking {
        val server=Server().apply{owner=TestKeys.syntheticNpub(0x44);installed=true};val opened=mutableListOf<String>()
        val flow=flowCapturing(server,Draft(),InstallationStore(),opened);flow.restore();flow.choose(workspace)
        assertEquals(listOf(workspace),opened)
    }
    @Test fun emptyListingIsDistinguishedFromNotLoaded()=runBlocking {
        val server=Server();val flow=flow(server,Draft(),InstallationStore())
        assertFalse(flow.state.value.listed);flow.restore();assertTrue(flow.state.value.listed)
    }
    @Test fun openFailureKeepsTheSetUpWorkspaceAndTryAgainOpensIt()=runBlocking {
        val server=Server().apply{installed=true};var attempts=0
        val flow=flow(server,Draft(),InstallationStore(),attach={attempts++;if(attempts==1)throw IllegalStateException("runtime refused")})
        flow.restore();flow.choose(workspace)
        assertEquals(CoreIssueKind.OPEN_FAILED,flow.state.value.issueKind);assertTrue(flow.state.value.issue!!.contains("set up but couldn't open"))
        assertTrue(flow.state.value.installed);assertEquals(0,server.approvalBodies.size)
        flow.tryAgain();assertNull(flow.state.value.issue);assertEquals(2,attempts)
    }
    @Test fun uncertainApprovalIsReconciledBeforeAnExactRetry()=runBlocking {
        val server=Server();val draft=Draft();val store=InstallationStore();val opened=mutableListOf<String>()
        var flow=flowCapturing(server,draft,store,opened);flow.restore();flow.choose(workspace)
        val review=flow.state.value.review!!
        // The request never reached the server: the saved approval is retried byte for byte after a check.
        server.failApproval=true;flow.setUpAndOpen(review.approvalSha256)
        assertEquals(AppSchemaInstallationPhase.SUBMITTED,flow.state.value.phase);assertEquals(CoreIssueKind.APPROVAL_UNCERTAIN,flow.state.value.issueKind)
        assertEquals(0,server.commits)
        flow.tryAgain()
        assertNull(flow.state.value.issue);assertEquals(listOf(review.approvalBody,review.approvalBody),server.approvalBodies);assertEquals(1,server.commits);assertEquals(listOf(workspace),opened)
    }
    @Test fun uncertainApprovalThatActuallyLandedIsNeverResubmitted()=runBlocking {
        val server=Server();val opened=mutableListOf<String>();val flow=flowCapturing(server,Draft(),InstallationStore(),opened)
        flow.restore();flow.choose(workspace);val review=flow.state.value.review!!
        server.lost=true;flow.setUpAndOpen(review.approvalSha256)
        assertEquals(AppSchemaInstallationPhase.SUBMITTED,flow.state.value.phase)
        flow.tryAgain()
        assertNull(flow.state.value.issue);assertEquals(1,server.approvalBodies.size);assertEquals(1,server.commits);assertEquals(listOf(workspace),opened)
    }
    @Test fun resumedDraftShowsTheChosenWorkspaceWithoutOpeningOrApproving()=runBlocking {
        val server=Server();val draft=Draft();val store=InstallationStore();val opened=mutableListOf<String>()
        var flow=flowCapturing(server,draft,store,opened);flow.restore();flow.choose(workspace)
        assertEquals(AppSchemaInstallationPhase.REVIEW,flow.state.value.phase)
        flow=flowCapturing(server,draft,store,opened);flow.restore()
        assertEquals(workspace,flow.state.value.selected!!.workspaceId);assertEquals(AppSchemaInstallationPhase.REVIEW,flow.state.value.phase)
        assertTrue(opened.isEmpty());assertTrue(server.approvalBodies.isEmpty())
    }
    @Test fun leavingAReviewDiscardsItAndForgetsTheChoice()=runBlocking {
        val server=Server();val draft=Draft();val flow=flow(server,draft,InstallationStore());flow.restore();flow.choose(workspace)
        flow.leaveWorkspace()
        assertNull(flow.state.value.selected);assertNull(flow.state.value.review);assertEquals(0,server.commits)
        val saved=flow(server,draft,InstallationStore());saved.restore();assertNull(saved.state.value.selected)
    }
    @Test fun errorsAreMappedPerOperationNotPerStatus()=runBlocking {
        // 403 while creating means "not an admin"; the same 403 while listing is an access problem with the account named.
        var server=Server();var flow=flow(server,Draft(),InstallationStore());flow.restore()
        server.forced["POST /api/v5/workspaces"]=403;flow.create("New one")
        assertEquals(CoreIssueKind.CREATE_REFUSED,flow.state.value.issueKind);assertTrue(flow.state.value.issue!!.contains("admin can create workspaces"))
        server=Server();server.forced["GET ?limit=100"]=403
        flow=flow(server,Draft(),InstallationStore());server.forced.clear();server.forced["GET /workspaces?limit=100"]=403
        flow.restore()
        assertEquals(CoreIssueKind.NOT_AVAILABLE,flow.state.value.issueKind);assertFalse(flow.state.value.issue!!.contains("create"))
        assertTrue(flow.state.value.issue!!.contains(TestKeys.NPUB.takeLast(4)))
        // A 404 on preview is the owner-only refusal of this contract.
        server=Server();flow=flow(server,Draft(),InstallationStore());flow.restore();server.forced["POST /preview"]=404;flow.choose(workspace)
        assertEquals(CoreIssueKind.NOT_OWNER,flow.state.value.issueKind);assertTrue(flow.state.value.issue!!.contains("Only its owner can do that"))
        // 404 while merely selecting is not an owner problem.
        server=Server();flow=flow(server,Draft(),InstallationStore());flow.restore();server.forced["GET /installation"]=404;flow.choose(workspace)
        assertEquals(CoreIssueKind.NOT_AVAILABLE,flow.state.value.issueKind)
        server=Server();flow=flow(server,Draft(),InstallationStore());flow.restore();server.forced["GET /capabilities"]=503;flow.choose(workspace)
        assertEquals(CoreIssueKind.SERVER_UNSUPPORTED,flow.state.value.issueKind)
    }
    @Test fun lockedIdentityOrChangedConnectionIsReportedAsInterruption()=runBlocking {
        var current=true;val server=Server().apply{installed=true};val flow=flow(server,Draft(),InstallationStore(),{current})
        flow.restore();current=false;flow.choose(workspace)
        assertEquals(CoreIssueKind.INTERRUPTED,flow.state.value.issueKind);assertTrue(flow.state.value.issue!!.contains("Start again"))
    }
    @Test fun readinessCoversEveryOwnershipAndInstallationCombination() {
        val ok=AppSchemaInstallationStatus(true,1,app.sha256)
        assertEquals(CoreWorkspaceReadiness.READY,CoreConnectionFlow.readiness(true,ok,app));assertEquals(CoreWorkspaceReadiness.READY,CoreConnectionFlow.readiness(false,ok,app))
        val none=AppSchemaInstallationStatus(false,0,null)
        assertEquals(CoreWorkspaceReadiness.NEEDS_SETUP,CoreConnectionFlow.readiness(true,none,app));assertEquals(CoreWorkspaceReadiness.OWNER_MUST_SET_UP,CoreConnectionFlow.readiness(false,none,app))
        val other=AppSchemaInstallationStatus(true,1,"b".repeat(64))
        assertEquals(CoreWorkspaceReadiness.UPDATE_NEEDED,CoreConnectionFlow.readiness(true,other,app))
        val older=AppSchemaInstallationStatus(true,1,"b".repeat(64))
        // A consistent next-version package (its own profile declared over the preceding version) upgrades an older install.
        assertEquals(CoreWorkspaceReadiness.NEEDS_SETUP,CoreConnectionFlow.readiness(true,older,app.copy(version=2,profiles=listOf(CoreAppProfile(2,app.sha256,null)))))
        // A build that cannot run the core data model is never "Ready", even for an exact installation.
        assertEquals(CoreWorkspaceReadiness.UPDATE_NEEDED,CoreConnectionFlow.readiness(false,ok,app.copy(runtimeEnabled=false)))
        assertEquals(CoreWorkspaceReadiness.UPDATE_NEEDED,CoreConnectionFlow.readiness(true,none,app.copy(runtimeEnabled=false)))
    }
    @Test fun aSlowUnrelatedWorkspaceNeverDelaysListingOrTheChosenWorkspace()=runBlocking {
        val server=Server().apply{extraIds=listOf(second);installed=true;hangStatusOf=second}
        val opened=mutableListOf<String>();val flow=flowCapturing(server,Draft(),InstallationStore(),opened)
        // Listing returns with the list alone: no status read happens inside it.
        withTimeout(5000){flow.restore()}
        assertTrue(flow.state.value.listed);assertFalse(flow.state.value.busy);assertTrue(server.statusReads.isEmpty())
        val statuses=launch{flow.loadStatuses()}
        withTimeout(5000){while(flow.state.value.readiness[workspace]==null)yield()}
        assertTrue(second in server.statusReads)
        // The other workspace's status never answers; choosing this one still verifies and opens it straight away.
        withTimeout(5000){flow.choose(workspace)}
        assertNull(flow.state.value.issue);assertEquals(listOf(workspace),opened)
        // Choosing cancelled the hung lookup; nothing was guessed for it and it was never selected or opened.
        withTimeout(5000){statuses.join()};assertTrue(statuses.isCancelled)
        assertNull(flow.state.value.readiness[second]);assertFalse(second in server.capabilityIds)
    }
    @Test fun statusChipsFromAnOlderListingOrAChangedBoundaryAreDiscarded()=runBlocking {
        var current=true;val server=Server().apply{extraIds=listOf(second)}
        val flow=flow(server,Draft(),InstallationStore(),{current})
        flow.restore();current=false
        flow.loadStatuses()
        assertTrue(flow.state.value.readiness.isEmpty());assertTrue(server.statusReads.isEmpty())
        current=true;flow.loadStatuses()
        assertEquals(setOf(workspace,second),flow.state.value.readiness.keys)
        // A refreshed listing that no longer contains a workspace drops its chip.
        server.extraIds=emptyList();flow.refresh()
        assertEquals(setOf(workspace),flow.state.value.readiness.keys)
    }
    private fun flowCapturing(server:Server,draft:Draft,store:InstallationStore,opened:MutableList<String>,current:()->Boolean={true}):CoreConnectionFlow {
        val client=TowerClient(origin,server,signer)
        val backend=CoreBackendApi(client,backendBoundary,service) { if(current())backendBoundary else null }
        return CoreConnectionFlow(backend,app,draft,store,{ selectedBoundary -> AppSchemaInstallationApi(client,selectedBoundary) { if(current())selectedBoundary else null } }) { ws,_->opened+=ws.workspaceId }
    }
}
