package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.chat.*
import studio.otherstuff.ambulando.core.management.ScopeChannelRequests
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.security.SecureRandom
import java.util.UUID

/** Explicit opt-in to a task-owned loopback core fixture, never a configured user backend.
 * Fixture marker GET /__fresh_core_fixture must report {contract:"fresh-core-fixture-v1",core_only:true,service_npub}.
 * Its owner controls lifecycle/database cleanup; this test creates only an isolated random synthetic workspace.
 * The loopback bridge supplies the exact signed HTTPS origin through NStack's supported proxy URL headers.
 */
class FreshCoreLiveBackendTest {
    @Test fun installedBundleChannelChatTaskAndRecoveryAgainstRealCore()=runBlocking {
        var target=System.getenv("FRESH_CORE_FIXTURE_URL")
        val script=System.getenv("FRESH_CORE_FIXTURE_SCRIPT")
        assumeTrue("Requires explicitly coordinated disposable FRESH_CORE_FIXTURE_URL or FRESH_CORE_FIXTURE_SCRIPT",!target.isNullOrBlank() || !script.isNullOrBlank())
        val http=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
        val directory=Files.createTempDirectory("fresh-core-live-").toFile()
        val secret=ByteArray(32).also { do { SecureRandom().nextBytes(it) } while(!NostrKeys.isValidSecret(it)) }
        val npub=NostrKeys.npub(NostrKeys.publicKeyHex(secret))!!
        val signer=EventSigner { NostrKeys.sign(it,secret) }
        val origin=TowerOrigin("https://fresh.example")
        var fixture:Process?=null
        val requests=mutableListOf<HttpRequest>()
        var loseReply=false
        var lostBytes:ByteArray?=null
        val transport=object:HttpTransport {
            override suspend fun send(request:HttpRequest):HttpResponse {
                require(request.url.startsWith(origin.url+"/api/v5/")) { "Typed request escaped adapter" }
                requests+=request
                val uri=URI(request.url)
                val builder=Request.Builder().url(requireNotNull(target)+uri.rawPath+(uri.rawQuery?.let { "?$it" } ?: ""))
                for((key,value) in request.headers) builder.header(key,value)
                builder.header("x-forwarded-proto","https").header("x-forwarded-host",origin.host)
                builder.method(request.method,request.body?.toRequestBody())
                val response=http.newCall(builder.build()).execute().use { HttpResponse(it.code,it.body.bytes()) }
                if(loseReply && uri.path.endsWith("/resources/transaction") && response.status in 200..299) {
                    loseReply=false;lostBytes=request.body;throw IOException("fixture discarded successful response")
                }
                return response
            }
        }
        try {
            if (!script.isNullOrBlank()) {
                require(File(script).isAbsolute && File(script).isFile)
                val log=File(directory,"fixture.log")
                val command=ProcessBuilder(System.getenv("FRESH_CORE_FIXTURE_BUN") ?: "bun",script,"start")
                    .directory(File(script).parentFile).redirectErrorStream(true).redirectOutput(log)
                command.environment()["OWNER_NPUB"]=npub
                fixture=command.start()
                var started:JsonObject?=null
                withTimeout(60_000) { while (started==null) {
                    check(fixture!!.isAlive) { "Fixture startup failed: " + log.readText().takeLast(4000) }
                    started=log.readLines().mapNotNull { parseJsonObjectOrNull(it.toByteArray()) }.lastOrNull { it["port"]!=null && it.string("signing_origin")==origin.url }
                    if (started==null) delay(100)
                } }
                target="http://127.0.0.1:"+started!!.getValue("port").jsonPrimitive.int
            }
            val endpoint=URI(requireNotNull(target))
            require(endpoint.scheme=="http" && endpoint.host in setOf("127.0.0.1","localhost") && endpoint.port in 1024..65535 && endpoint.rawPath.orEmpty().isEmpty() && endpoint.rawQuery==null && endpoint.rawUserInfo==null && endpoint.rawFragment==null)
            val marker=http.newCall(Request.Builder().url(target+"/__fresh_core_fixture").build()).execute().use {
                assertEquals(200,it.code);parseJsonObject(it.body.bytes(),"fixture marker")
            }
            assertEquals("fresh-core-fixture-v1",marker.string("contract"));assertEquals(true,marker.bool("core_only"))
            assertEquals(origin.url,marker.string("signing_origin"))
            val ownerRequest=Request.Builder().url(target+"/__fresh_core_fixture/owner")
                .header("content-type","application/json").post(jsonObjectOf("owner_npub" to npub).toString().toByteArray().toRequestBody()).build()
            http.newCall(ownerRequest).execute().use { assertEquals(it.body.string(),200,it.code) }
            val service=marker.string("service_npub")!!
            val raw=TowerClient(origin,transport,signer)
            val backend=CoreBackendApi(raw,CoreBackendBoundary(origin.url,npub),service) { CoreBackendBoundary(origin.url,npub) }
            val workspace=backend.create(backend.createIntent("Fresh adapter fixture")).workspace
            val boundary=WorkspaceBoundary(origin.url,npub,AmbulandoCorePackage.APP_NPUB,workspace.workspaceId)
            val bundle=javaClass.getResource("/app-schema/ambulando-core-v1.json")!!.readText()
            val app=CoreAppPackage.parse(bundle)
            val installation=AppSchemaInstallationApi(raw,boundary) { boundary }
            assertFalse(installation.status().installed)
            val review=installation.preview(app.manifest,app.sha256)
            installation.approve(review)
            assertEquals(app.sha256,installation.status().sha256)
            var store=LocalStore(directory)
            try {
                fun adapter()=FreshCoreTransport(raw,boundary,backend,bundle,{boundary},FreshCoreSqliteIntentStore(store))
                var adapted=adapter()
                fun client()=TowerClient(origin,adapted,signer)
                suspend fun exchange(path:String,input:JsonObject,method:String="POST")=client().exchange(method,TowerAPI.base(workspace.workspaceId)+path,boundary.appNpub,input.toString().toByteArray())
                val scopeRequest=ScopeChannelRequests.createScope(workspace.workspaceId,"Fixture scope",null)
                val scopeResponse=client().exchange(scopeRequest.method,scopeRequest.path,boundary.appNpub,scopeRequest.body!!.toString().toByteArray())
                assertEquals(String(scopeResponse.body),200,scopeResponse.status)
                val scope=ScopeRecord.parse(parseJsonObject(scopeResponse.body,"scope").obj("scope")!!)
                val channelRequest=ScopeChannelRequests.createChannel(workspace.workspaceId,scope.id,"Fixture channel",null,null)
                val channelResponse=client().exchange(channelRequest.method,channelRequest.path,boundary.appNpub,channelRequest.body!!.toString().toByteArray())
                assertEquals(String(channelResponse.body),200,channelResponse.status)
                val channel=ChannelRecord.parse(parseJsonObject(channelResponse.body,"channel").obj("channel")!!)
                assertEquals(scope.id,channel.scopeId)
                val api=TowerAPI(client())
                assertEquals(channel.id,api.channels(workspace.workspaceId,scope.id,boundary.appNpub).single().id)
                val connection=ConnectionRecord.create(origin,npub,service)
                store.writer.saveConnection(connection)
                val targetChat=ChatTarget(connection.id,workspace.workspaceId,channel.id,null)
                val item=store.writer.enqueueSend(targetChat,origin.url,npub,boundary.appNpub,"Real signed message",emptyList())
                val body=OutboxRequest.build(item,signer)
                loseReply=true
                try { client().exchange("POST",TowerAPI.base(workspace.workspaceId)+"/channels/${channel.id}/messages",boundary.appNpub,body);fail("lost response") } catch(_:IOException) {}
                assertNotNull(lostBytes)
                store.close();store=LocalStore(directory);adapted=adapter()
                val sent=client().exchange("POST",TowerAPI.base(workspace.workspaceId)+"/channels/${channel.id}/messages",boundary.appNpub,body)
                assertEquals(String(sent.body),200,sent.status)
                assertArrayEquals(lostBytes,requests.last { it.url.endsWith("/resources/transaction") }.body)
                val acknowledgement=OutboxSender.acknowledgement(sent.body,item)!!
                store.writer.upsertMessages(listOf(acknowledgement.first))
                acknowledgement.second?.let { store.writer.upsertThreads(workspace.workspaceId,listOf(it)) }
                assertEquals("Real signed message",store.reader.message(workspace.workspaceId,acknowledgement.first.id)!!.body)
                assertEquals(acknowledgement.first.id,TowerAPI(client()).messagesPage(workspace.workspaceId,boundary.appNpub,channel.id,cursor=null).messages.single().id)
                val created=exchange("/channels/${channel.id}/tasks",jsonObjectOf("client_request_id" to UUID.randomUUID().toString(),"title" to "Real task","state" to "new","priority" to "sand"))
                assertEquals(String(created.body),200,created.status)
                val task=TaskRecord.parse(parseJsonObject(created.body,"task").obj("task")!!)
                val edited=exchange("/tasks/${task.id}",jsonObjectOf("title" to "Edited task","row_version" to task.rowVersion),"PATCH")
                assertEquals(String(edited.body),200,edited.status)
                val comment=exchange("/tasks/${task.id}/comments",jsonObjectOf("body" to "Real comment","metadata" to jsonObjectOf("client_record_id" to UUID.randomUUID().toString())))
                assertEquals(String(comment.body),200,comment.status)
                val commentRecord=CommentRecord.parse(parseJsonObject(comment.body,"comment").obj("comment")!!,CommentRecord.Parent.TASK)
                store.writer.upsertTasks(workspace.workspaceId,listOf(TaskRecord.parse(parseJsonObject(edited.body,"task").obj("task")!!)))
                store.writer.upsertComments(workspace.workspaceId,listOf(commentRecord))
                assertEquals("Real comment",TowerAPI(client()).taskComments(workspace.workspaceId,boundary.appNpub,task.id).single().body)
                var cursor:String?=null
                do { val page=adapted.syncPage(cursor);cursor=page.cursor } while(page.hasMore)
                assertTrue(requests.all { it.url.startsWith(origin.url+"/api/v5/") })
                val after=http.newCall(Request.Builder().url(target+"/__fresh_core_fixture").build()).execute().use { parseJsonObject(it.body.bytes(),"fixture marker") }
                assertEquals(true,after.bool("core_only"))
            } finally { store.close() }
        } finally {
            secret.fill(0);http.dispatcher.executorService.shutdown();http.connectionPool.evictAll()
            fixture?.let { process ->
                process.destroy()
                check(process.waitFor(30,TimeUnit.SECONDS)) { "Fixture did not shut down; retained task-owned outputs at ${directory.absolutePath} for fixture owner cleanup" }
                val cleanup=ProcessBuilder(System.getenv("FRESH_CORE_FIXTURE_BUN") ?: "bun",requireNotNull(script),"stop")
                    .directory(File(script).parentFile).redirectErrorStream(true).redirectOutput(File(directory,"cleanup.log")).start()
                check(cleanup.waitFor(30,TimeUnit.SECONDS) && cleanup.exitValue()==0) { "Fixture cleanup failed; retained evidence at ${directory.absolutePath}" }
            }
            directory.deleteRecursively()
        }
    }
}
