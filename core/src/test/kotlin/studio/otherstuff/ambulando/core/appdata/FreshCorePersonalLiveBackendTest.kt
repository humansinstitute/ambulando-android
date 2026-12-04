package studio.otherstuff.ambulando.core.appdata

import studio.otherstuff.ambulando.core.surfaces.*
import kotlinx.coroutines.withContext
import studio.otherstuff.ambulando.core.sync.DurableWriteContext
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
class FreshCorePersonalLiveBackendTest {
    @Test fun personalPinsPreferencesFeedsTaskSurfacesAndRecoveryAgainstRealCore()=runBlocking {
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
                fun adapter():HttpTransport {
                    val intents=FreshCoreSqliteIntentStore(store)
                    val initial=FreshCoreTransport(raw,boundary,backend,bundle,{boundary},intents)
                    val task=FreshCoreTaskSurfaceTransport(raw,boundary,backend,bundle,{boundary},intents,initial)
                    return FreshCorePersonalTransport(raw,boundary,backend,bundle,{boundary},intents,task)
                }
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
                val pinBody=jsonObjectOf("mutation_id" to UUID.randomUUID().toString(),"expected_row_version" to 0,"pinned" to true)
                loseReply=true
                try {exchange("/me/pins/channel/${channel.id}",pinBody,"PUT");fail("lost pin reply")} catch(_:IOException) {}
                val original=lostBytes
                store.close();store=LocalStore(directory);adapted=adapter()
                val pinned=exchange("/me/pins/channel/${channel.id}",pinBody,"PUT")
                assertEquals(String(pinned.body),200,pinned.status)
                assertArrayEquals(original,requests.last {it.url.endsWith("/transaction")}.body)
                val pins=TowerAPI(client()).personalPins(workspace.workspaceId,boundary.appNpub).pins
                assertEquals(channel.id,pins.single().resourceId)
                val connection=ConnectionRecord.create(origin,npub,service)
                store.writer.saveConnection(connection)
                store.writer.upsertPins(connection.id,workspace.workspaceId,pins,complete=true)
                val reordered=exchange("/me/pin-order",jsonObjectOf("mutation_id" to UUID.randomUUID().toString(),"resource_type" to "channel","resource_id" to channel.id,"expected_row_version" to pins.single().rowVersion),"POST")
                assertEquals(String(reordered.body),200,reordered.status)
                val prefBody=jsonObjectOf("mutation_id" to UUID.randomUUID().toString(),"expected_row_version" to 0,"value" to "{\"types\":[\"task\"],\"unknown\":7}")
                val pref=exchange("/me/preferences/attention-types.v1",prefBody,"PUT")
                assertEquals(String(pref.body),200,pref.status)
                val stale=exchange("/me/preferences/attention-types.v1",JsonObject(prefBody+("mutation_id" to JsonPrimitive(UUID.randomUUID().toString()))),"PUT")
                assertEquals(409,stale.status)
                val ordered=exchange("/me/scope-order",jsonObjectOf("mutation_id" to UUID.randomUUID().toString(),"expected_row_version" to 0,"scope_ids" to listOf(scope.id)),"PUT")
                assertEquals(String(ordered.body),200,ordered.status)
                val subscribed=exchange("/feed-subscriptions",jsonObjectOf("mutation_id" to UUID.randomUUID().toString(),"expected_row_version" to 0,"source" to jsonObjectOf("kind" to "public","url" to "https://example.test/feed?b=2&a=1","format" to "rss"),"title" to "Real source"))
                assertEquals(String(subscribed.body),200,subscribed.status)
                val subscription=parseJsonObject(subscribed.body,"feed").obj("subscription")!!.string("id")!!
                val flags=exchange("/feed-subscriptions/$subscription/item-states",jsonObjectOf("mutation_id" to UUID.randomUUID().toString(),"expected_row_version" to 0,"item_id" to "opaque:1","patch" to jsonObjectOf("saved" to true,"read" to true)),"PUT")
                assertEquals(String(flags.body),200,flags.status)
                val states=parseJsonObject(client().request(path=TowerAPI.base(workspace.workspaceId)+"/feed-subscriptions/$subscription/item-states",appNpub=boundary.appNpub),"states").objects("item_states")!!
                assertTrue(states.single().bool("saved")!!)
                val created=exchange("/channels/${channel.id}/tasks",jsonObjectOf("client_request_id" to UUID.randomUUID().toString(),"title" to "Real task","state" to "new","priority" to "sand"))
                assertEquals(String(created.body),200,created.status)
                val task=TaskRecord.parse(parseJsonObject(created.body,"task").obj("task")!!)
                val queued=DurableWriteContext(boundary,UUID.randomUUID().toString())
                val editBody=jsonObjectOf("title" to "Edited task") // Real TASK_PATCH omits row_version.
                loseReply=true
                try {withContext(queued) { exchange("/tasks/${task.id}",editBody,"PATCH") };fail("lost edit reply")} catch(_:IOException) {}
                val lostEdit=lostBytes
                val originalMutation=parseJsonObject(lostEdit!!,"edit").string("client_mutation_id")
                store.close();store=LocalStore(directory);adapted=adapter()
                val retryStart=requests.size
                val edited=withContext(queued) {exchange("/tasks/${task.id}",editBody,"PATCH")}
                assertArrayEquals(lostEdit,requests.drop(retryStart).first {it.url.endsWith("/transaction")}.body)
                assertEquals(originalMutation,parseJsonObject(requests.drop(retryStart).first {it.url.endsWith("/transaction")}.body!!,"edit replay").string("client_mutation_id"))
                assertEquals(2L,TaskRecord.parse(parseJsonObject(edited.body,"edit").obj("task")!!).rowVersion)
                val stateContext=DurableWriteContext(boundary,UUID.randomUUID().toString())
                val stateBody=jsonObjectOf("state" to "ready")
                loseReply=true
                try {withContext(stateContext) {exchange("/tasks/${task.id}/state",stateBody)};fail("lost state reply")}catch(_:IOException){}
                val lostState=lostBytes
                store.close();store=LocalStore(directory);adapted=adapter()
                val stateReplay=withContext(stateContext) {exchange("/tasks/${task.id}/state",stateBody)}
                assertEquals(String(stateReplay.body),200,stateReplay.status)
                assertArrayEquals(lostState,requests.last {it.url.endsWith("/transaction")}.body)
                assertEquals(3L,TaskRecord.parse(parseJsonObject(stateReplay.body,"state").obj("task")!!).rowVersion)
                assertEquals(String(edited.body),200,edited.status)
                val comment=exchange("/tasks/${task.id}/comments",jsonObjectOf("body" to "Real comment","metadata" to jsonObjectOf("client_record_id" to UUID.randomUUID().toString())))
                assertEquals(String(comment.body),200,comment.status)
                val commentRecord=CommentRecord.parse(parseJsonObject(comment.body,"comment").obj("comment")!!,CommentRecord.Parent.TASK)
                store.writer.upsertTasks(workspace.workspaceId,listOf(TaskRecord.parse(parseJsonObject(edited.body,"task").obj("task")!!)))
                store.writer.upsertComments(workspace.workspaceId,listOf(commentRecord))
                assertEquals("Real comment",TowerAPI(client()).taskComments(workspace.workspaceId,boundary.appNpub,task.id).single().body)
                val view=exchange("/resource-view-states/task/${task.id}",jsonObjectOf("viewed_activity_version" to 0),"PUT")
                assertEquals(String(view.body),200,view.status)
                val dismiss=exchange("/resource-view-states/task/${task.id}/inbox",jsonObjectOf("expected_inbox_version" to 0,"dismissed_activity_version" to 0),"PUT")
                assertEquals(String(dismiss.body),200,dismiss.status)
                val views=TowerAPI(client()).viewStates(workspace.workspaceId,boundary.appNpub)
                assertTrue(views.single {it.resourceId==task.id}.inboxDismissed)
                val child=exchange("/channels/${channel.id}/tasks",jsonObjectOf("client_request_id" to UUID.randomUUID().toString(),"title" to "Child","state" to "new","priority" to "sand","metadata" to jsonObjectOf("parent_task_id" to task.id)))
                assertEquals(String(child.body),200,child.status)
                val rel=parseJsonObject(client().request(path=TowerAPI.base(workspace.workspaceId)+"/tasks/${task.id}/relationships",appNpub=boundary.appNpub),"related")
                assertEquals(1,rel.objects("tasks")!!.size)
                val channelPreference=exchange("/notifications/channel-preferences/${channel.id}",jsonObjectOf("mode" to "mentions_only","expected_row_version" to 0),"PUT")
                assertEquals(String(channelPreference.body),200,channelPreference.status)
                val notificationContext=DurableWriteContext(boundary,UUID.randomUUID().toString())
                val notificationPreference=withContext(notificationContext) {exchange("/notifications/preferences",jsonObjectOf("task_assignments_enabled" to false),"PATCH")}
                assertEquals(String(notificationPreference.body),200,notificationPreference.status)
                assertFalse(parseJsonObject(notificationPreference.body,"notification preference").obj("preferences")!!.bool("task_assignments_enabled")!!)
                val secondSecret=ByteArray(32).also {do {SecureRandom().nextBytes(it)}while(!NostrKeys.isValidSecret(it))}
                try {
                    val secondNpub=NostrKeys.npub(NostrKeys.publicKeyHex(secondSecret))!!
                    val authority=backend.authority(workspace.workspaceId)
                    backend.changeAuthority(backend.authorityIntent(workspace.workspaceId,authority.revision,listOf(CoreAuthorityOperation.AddMember(secondNpub))))
                    val secondSigner=EventSigner {NostrKeys.sign(it,secondSecret)}
                    val secondRaw=TowerClient(origin,transport,secondSigner)
                    val secondBoundary=boundary.copy(signerNpub=secondNpub)
                    val secondBackend=CoreBackendApi(secondRaw,CoreBackendBoundary(origin.url,secondNpub),service) {CoreBackendBoundary(origin.url,secondNpub)}
                    val secondInitial=FreshCoreTransport(secondRaw,secondBoundary,secondBackend,bundle,{secondBoundary},FreshCoreSqliteIntentStore(store))
                    val secondAdapter=FreshCorePersonalTransport(secondRaw,secondBoundary,secondBackend,bundle,{secondBoundary},FreshCoreSqliteIntentStore(store),secondInitial)
                    val secondClient=TowerClient(origin,secondAdapter,secondSigner)
                    assertTrue(TowerAPI(secondClient).personalPins(workspace.workspaceId,boundary.appNpub).pins.isEmpty())
                    val otherPref=parseJsonObject(secondClient.request(path=TowerAPI.base(workspace.workspaceId)+"/me/preferences/attention-types.v1",appNpub=boundary.appNpub),"other actor preference")
                    assertEquals(JsonNull,otherPref["preference"])
                    val foreignSub=secondClient.exchange("GET",TowerAPI.base(workspace.workspaceId)+"/feed-subscriptions/$subscription",boundary.appNpub,null)
                    assertEquals(404,foreignSub.status)
                    val projection=FreshCorePersonalProjection(bundle,boundary)
                    val engine=FreshCorePersonalEngine(raw,boundary,backend,bundle,{boundary},FreshCoreSqliteIntentStore(store))
                    val ownRow=engine.find("private_preferences","preference_key","attention-types.v1")!!
                    assertNull(ownRow.string("container_id"))
                    val ownerActor=engine.actor()
                    assertEquals(ownRow.string("value_text"),projection.project("private_preferences",ownRow,ownerActor).string("value_text"))
                    try {projection.project("private_preferences",ownRow,FreshCorePersonalEngine(secondRaw,secondBoundary,secondBackend,bundle,{secondBoundary},FreshCoreSqliteIntentStore(store)).actor());fail("foreign actor projection")}catch(_:TowerError.Malformed){}
                } finally {secondSecret.fill(0)}
                assertTrue(requests.filter {it.url.endsWith("/transaction")}.all {req ->
                    val auth=studio.otherstuff.ambulando.core.support.decodeAuthorization(req)
                    SignatureVerifier.verify(auth) && auth.tags.contains(listOf("u",req.url)) && auth.tags.contains(listOf("payload",Sha256Hex.of(req.body!!)))
                })
                assertTrue(requests.all { it.url.startsWith(origin.url+"/api/v5/") })
                val after=http.newCall(Request.Builder().url(target+"/__fresh_core_fixture").build()).execute().use { parseJsonObject(it.body.bytes(),"fixture marker") }
                assertEquals(true,after.bool("core_only"))
                if(!script.isNullOrBlank()) {
                    val auditProcess=ProcessBuilder(System.getenv("FRESH_CORE_FIXTURE_BUN") ?: "bun",script,"audit").directory(File(script).parentFile).redirectErrorStream(true).start()
                    val auditText=auditProcess.inputStream.bufferedReader().readText()
                    assertTrue(auditProcess.waitFor(10,TimeUnit.SECONDS));assertEquals(0,auditProcess.exitValue())
                    val audit=parseJsonObject(auditText.trim().toByteArray(),"fixture audit")
                    assertTrue(audit.objects("domain_tables")!!.isEmpty())
                    assertTrue(audit.objects("approvals")!!.all {it.bool("owner_matches") == true && it.bool("signature_valid") == true})
                    assertTrue(audit.objects("roles")!!.all {it.bool("rolsuper") == false && it.bool("rolbypassrls") == false && it.bool("rolcreatedb") == false && it.bool("rolcreaterole") == false})
                    println("PERSONAL_FIXTURE_AUDIT="+audit.toString())
                    println("PERSONAL_PRODUCT_REQUESTS="+requests.size+"; typed=0; task patch/state lost replies replayed unchanged; second actor private reads isolated")
                }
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
