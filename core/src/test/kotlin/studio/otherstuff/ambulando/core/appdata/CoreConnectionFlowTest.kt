package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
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
    private inner class Server : HttpTransport {
        var installed=false;var commits=0;var lost=false;var stale=false;val approvalBodies=mutableListOf<String>()
        var requests=0; var rowId=workspace; var rowName="Test workspace"; var loseCreate=false; var createBody:String?=null; val createBodies=mutableListOf<String>()
        override suspend fun send(request: HttpRequest):HttpResponse {
            requests++
            fun reply(value:JsonObject,status:Int=200)=HttpResponse(status,value.toString().toByteArray())
            if(request.method=="POST" && request.url.endsWith("/api/v5/workspaces")) {
                val body=request.body!!.toString(Charsets.UTF_8);createBodies+=body
                val parsed=TowerJson.parseToJsonElement(body).jsonObject
                rowId=parsed.getValue("workspace_id").jsonPrimitive.content;rowName=parsed.getValue("name").jsonPrimitive.content
            }
            val row=jsonObjectOf("workspace_id" to rowId,"service_npub" to service,"workspace_service_npub" to CoreBackendApi.namespaceIdentity(service,TestKeys.NPUB,rowId),"workspace_owner_npub" to TestKeys.NPUB,"name" to rowName,"description" to "")
            if(request.method=="POST" && request.url.endsWith("/api/v5/workspaces")) {
                val replay=createBody!=null;createBody=createBodies.last()
                if(loseCreate){loseCreate=false;throw IOException("lost workspace answer")}
                return reply(jsonObjectOf("workspace" to row,"replayed" to replay))
            }
            if(request.url.endsWith("/capabilities"))return reply(jsonObjectOf("contract" to "nstack-core-capabilities-v1","workspace_id" to rowId,"ready" to true,"features" to listOf(mapOf("id" to "app-installation.v1","version" to 1,"ready" to true)),"limits" to mapOf("app_tables" to 100,"resource_count" to 1000,"resource_grants" to 256,"atomic_rows" to 100,"object_bytes" to 8388608),"resource_inheritance" to false,"private_content_encryption" to false))
            if(request.url.contains("/installation")) {
                if(request.method=="GET")return reply(jsonObjectOf("workspace_id" to rowId,"app_npub" to appNpub,"installed" to installed,"manifest_version" to if(installed)1 else 0,"manifest_sha256" to if(installed)app.sha256 else null))
                if(request.url.endsWith("/preview"))return reply(jsonObjectOf("workspace_id" to rowId,"app_npub" to appNpub,"manifest" to TowerJson.parseToJsonElement(manifest),"manifest_sha256" to app.sha256,"expected_version" to 0,"expected_sha256" to null,"changes" to listOf(mapOf("table" to "messages","created" to true)),"added_verbs" to emptyMap<String,String>()))
                approvalBodies += request.body!!.toString(Charsets.UTF_8)
                if(stale)return reply(jsonObjectOf("code" to "installation_conflict"),409)
                val replay=installed
                if(!installed){commits++;installed=true}
                if(lost){lost=false;throw IOException("lost answer")}
                return reply(jsonObjectOf("approved" to true,"manifest_version" to 1,"checksum" to app.sha256,"replayed" to replay))
            }
            if(request.url.contains("?limit="))return reply(jsonObjectOf("workspaces" to listOf(row),"has_more" to false,"next_after" to null))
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
        assertEquals(before,server.approvalBodies.size)
        flow.retry(review.approvalSha256);assertNull(flow.state.value.issue)
        assertEquals(listOf(review.approvalBody,review.approvalBody),server.approvalBodies)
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

}
