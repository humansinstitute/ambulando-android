package studio.otherstuff.ambulando.app.onboarding

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.ui.onboarding.CoreConnectionPanel
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.chat.*
import studio.otherstuff.ambulando.core.management.ScopeChannelRequests
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.net.InetAddress
import java.net.URI
import java.nio.file.Files

/** Actual disposable Hono/Postgres server behind an explicit test-only socket
 * bridge. Original HTTPS URL/body signatures are checked by that server. The
 * bridge proves neither production HTTP support nor a live shared deployment. */
@RunWith(AndroidJUnit4::class)
class FreshCoreDeviceAcceptanceTest {
    @get:Rule val compose=createComposeRule()
    @Test fun enabledBundledCandidateRequiresVisibleApprovalAndSendsNativeChat() {
        val port=InstrumentationRegistry.getArguments().getString("freshFixturePort")?.toIntOrNull()
        assumeTrue("Requires task-owned adb reverse fixture",port!=null)
        val socket=OkHttpClient.Builder().dns {listOf(InetAddress.getByName("127.0.0.1"))}.build()
        val bridge=object:HttpTransport {override suspend fun send(request:HttpRequest):HttpResponse=withContext(Dispatchers.IO) {
            val uri=URI(request.url)
            val builder=Request.Builder().url("http://fixture.fips:$port"+uri.rawPath+(uri.rawQuery?.let {"?$it"} ?: ""))
            request.headers.forEach { (key,value)->builder.header(key,value) }
            val body=request.body?.toRequestBody(null)
            socket.newCall(builder.method(request.method,body).build()).execute().use {HttpResponse(it.code,it.body.bytes())}
        }}
        val secret=ByteArray(32){7};val owner=NostrKeys.npub(NostrKeys.publicKeyHex(secret))!!
        val signer=EventSigner {withContext(Dispatchers.Default){NostrKeys.sign(it,secret)}}
        val origin=TowerOrigin("https://fresh.example")
        val directory=Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath(),"fresh-device-").toFile()
        LocalStore(directory).use {store->try {
            val marker=runBlocking {
                val binding=bridge.send(HttpRequest("POST",origin.url+"/__fresh_core_fixture/owner",mapOf("Content-Type" to "application/json"),jsonObjectOf("owner_npub" to owner).toString().toByteArray()))
                assertEquals(200,binding.status)
                parseJsonObject(bridge.send(HttpRequest("GET",origin.url+"/__fresh_core_fixture")).body,"marker")
            }
            val raw=TowerClient(origin,bridge,signer);val backBoundary=CoreBackendBoundary(origin.url,owner)
            val backend=CoreBackendApi(raw,backBoundary,marker.string("service_npub")!!){backBoundary}
            val app=AmbulandoCorePackage.bundled();assertTrue(app.runtimeEnabled)
            var opened:CoreBackendWorkspace?=null
            val flow=CoreConnectionFlow(backend,app,CatalogCoreConnectionDraft(store,origin.url,owner),CatalogInstallationStore(store),
                {boundary->AppSchemaInstallationApi(raw,boundary){boundary}},{workspace,_->opened=workspace})
            runBlocking {flow.restore()}
            compose.setContent {AmbulandoTheme {CoreConnectionPanel(flow,{})}}
            compose.onNodeWithTag("core.workspace.name").performScrollTo().performTextInput("Device fresh workspace")
            compose.onNodeWithText("Create workspace").performScrollTo().performClick()
            compose.waitUntil(30_000){flow.state.value.selected!=null && !flow.state.value.busy}
            assertNull(flow.state.value.issue);assertNull(opened)
            compose.onNodeWithTag("core.preview").performScrollTo().performClick()
            compose.waitUntil(30_000){flow.state.value.review!=null && !flow.state.value.busy}
            assertFalse(flow.state.value.installed);assertNull(opened)
            compose.onNodeWithTag("core.approve").performScrollTo().performClick()
            compose.waitUntil(30_000){flow.state.value.installed && !flow.state.value.busy}
            compose.onNodeWithTag("core.open").performScrollTo().assertIsEnabled().performClick()
            compose.waitUntil(30_000){opened!=null}
            runBlocking(Dispatchers.IO) {
                val workspace=opened!!;val boundary=WorkspaceBoundary(origin.url,owner,app.appNpub,workspace.workspaceId)
                val schema=javaClass.classLoader!!.getResourceAsStream("app-schema/ambulando-core-v1.json")!!.bufferedReader().use {it.readText()}
                val adapters=FreshCoreComposition(raw,boundary,backend,schema,{boundary},FreshCoreSqliteIntentStore(store))
                val client=TowerClient(origin,adapters.transport,signer)
                val scopeRequest=ScopeChannelRequests.createScope(workspace.workspaceId,"Device scope",null)
                val scopeResponse=client.exchange(scopeRequest.method,scopeRequest.path,app.appNpub,scopeRequest.body!!.toString().toByteArray())
                assertEquals(200,scopeResponse.status);val scope=parseJsonObject(scopeResponse.body,"scope").obj("scope")!!.string("id")!!
                val channelRequest=ScopeChannelRequests.createChannel(workspace.workspaceId,scope,"Device channel",null,null)
                val channelResponse=client.exchange(channelRequest.method,channelRequest.path,app.appNpub,channelRequest.body!!.toString().toByteArray())
                assertEquals(200,channelResponse.status);val channel=parseJsonObject(channelResponse.body,"channel").obj("channel")!!.string("id")!!
                val connection=ConnectionRecord.create(origin,owner,marker.string("service_npub"));store.writer.saveConnection(connection)
                val item=store.writer.enqueueSend(ChatTarget(connection.id,workspace.workspaceId,channel,null),origin.url,owner,app.appNpub,"Real device native queue",emptyList())
                val response=client.exchange("POST",TowerAPI.base(workspace.workspaceId)+"/channels/$channel/messages",app.appNpub,OutboxRequest.build(item,signer))
                assertEquals(String(response.body),200,response.status)
                assertEquals("Real device native queue",parseJsonObject(response.body,"message").obj("message")!!.string("body"))
            }
        } finally {secret.fill(0);socket.dispatcher.executorService.shutdown();socket.connectionPool.evictAll()}}
        directory.deleteRecursively()
    }
}
