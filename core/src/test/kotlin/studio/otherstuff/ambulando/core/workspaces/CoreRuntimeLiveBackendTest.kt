package studio.otherstuff.ambulando.core.workspaces

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.chat.*
import studio.otherstuff.ambulando.core.docs.*
import studio.otherstuff.ambulando.core.goals.*
import studio.otherstuff.ambulando.core.sync.*
import studio.otherstuff.ambulando.core.surfaces.*
import studio.otherstuff.ambulando.core.management.ScopeChannelRequests
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Real connection controller -> approval -> app adapter -> existing SQLite projection.
 * Only an explicitly provided, independently owned disposable fixture may run this. */
class CoreRuntimeLiveBackendTest {
    private data class RetainedContent(val docId:String,val objectId:String,val docBytes:ByteArray,val fileId:String,val firstVersion:String,val assetVersion:String,val pixel:ByteArray)
    private fun coreWorkspaceForTest(workspace: CoreBackendWorkspace, app: CoreAppPackage, origin: String)=WorkspaceRecord.parse(jsonObjectOf(
        "identity" to jsonObjectOf("workspace_id" to workspace.workspaceId,"app_npub" to app.appNpub,"workspace_owner_npub" to workspace.ownerNpub),
        "label" to workspace.name,"tower_base_url" to origin,"membership" to jsonObjectOf("role" to "owner")))

    @Test fun connectInstallChatTaskAndRestartProjection()=runBlocking {
        val script=System.getenv("CORE_RUNTIME_FIXTURE_SCRIPT")
        assumeTrue("Requires an isolated CORE_RUNTIME_FIXTURE_SCRIPT",!script.isNullOrBlank())
        require(File(script!!).isAbsolute && File(script).isFile)
        val directory=Files.createTempDirectory("core-runtime-live-").toFile()
        val secret=ByteArray(32).also { do{SecureRandom().nextBytes(it)}while(!NostrKeys.isValidSecret(it)) }
        val signer=EventSigner { NostrKeys.sign(it,secret) }
        val npub=NostrKeys.npub(NostrKeys.publicKeyHex(secret))!!
        val origin=TowerOrigin("https://fresh.example")
        val http=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
        var fixture:Process?=null
        var store:LocalStore?=null
        var ownedScheduler:SyncEngine?=null
        var ownedIdentity:studio.otherstuff.ambulando.core.crypto.IdentityService?=null
        try {
            val log=File(directory,"fixture.log")
            fixture=ProcessBuilder(System.getenv("CORE_RUNTIME_FIXTURE_BUN") ?: "bun",script,"start")
                .directory(File(script).parentFile).redirectErrorStream(true).redirectOutput(log).also { it.environment()["OWNER_NPUB"]=npub; it.environment()["FRESH_CORE_FIXTURE_OBJECTS"]="1" }.start()
            var ready:JsonObject?=null
            withTimeout(60_000){while(ready==null){
                check(fixture.isAlive){"Fixture startup failed: "+log.readText().takeLast(3000)}
                ready=log.readLines().mapNotNull { parseJsonObjectOrNull(it.toByteArray()) }.lastOrNull { it["port"]!=null && it.string("signing_origin")==origin.url }
                if(ready==null)delay(100)
            }}
            val target="http://127.0.0.1:"+ready!!.getValue("port").jsonPrimitive.int
            val marker=http.newCall(Request.Builder().url(target+"/__fresh_core_fixture").build()).execute().use { assertEquals(200,it.code);parseJsonObject(it.body.bytes(),"fixture") }
            assertEquals("fresh-core-fixture-v1",marker.string("contract"));assertEquals(true,marker.bool("core_only"))
            val service=marker.string("service_npub")!!
            val productRequests=mutableListOf<HttpRequest>()
            var loseApproval=false
            var loseNativePublish=false
            val network=object:HttpTransport {
                override suspend fun send(request:HttpRequest):HttpResponse {
                    check(request.url.startsWith(origin.url+"/api/v5/")){"Typed network request escaped adapter"}
                    productRequests+=request
                    val proof=studio.otherstuff.ambulando.core.support.decodeAuthorization(request)
                    assertTrue(SignatureVerifier.verify(proof));assertTrue(proof.tags.contains(listOf("u",request.url)));assertTrue(proof.tags.contains(listOf("method",request.method)))
                    request.body?.let {assertTrue(proof.tags.contains(listOf("payload",Sha256Hex.of(it))))}
                    val uri=URI(request.url)
                    val builder=Request.Builder().url(target+uri.rawPath+(uri.rawQuery?.let { "?$it" } ?: ""))
                    request.headers.forEach { (key,value)->builder.header(key,value) }
                    builder.method(request.method,request.body?.toRequestBody())
                    val response=http.newCall(builder.build()).execute().use { HttpResponse(it.code,it.body.bytes()) }
                    if(loseNativePublish && request.method=="POST" && uri.path.endsWith("/resources/transaction") && response.status in 200..299 && request.body?.let { parseJsonObjectOrNull(it)?.objects("ops")?.any { op -> op.string("kind")=="object_publish" } }==true) {
                        loseNativePublish=false;throw java.io.IOException("Discarded successful native publication answer")
                    }
                    if(loseApproval && request.method=="POST" && uri.path.endsWith("/installation")) { loseApproval=false; throw java.io.IOException("Discarded successful installation answer") }
                    return response
                }
            }
            store=LocalStore(directory)
            var local=checkNotNull(store)
            val raw=TowerClient(origin,network,signer)
            val backendBoundary=CoreBackendBoundary(origin.url,npub)
            val backend=CoreBackendApi(raw,backendBoundary,service){backendBoundary}
            val bundled=javaClass.getResource("/app-schema/ambulando-core-v1.json")!!.readText()
            // Exercise the actual manager-authorized bundled candidate flag.
            val app=CoreAppPackage.parse(bundled).also {assertTrue("Production bundled routing candidate must be enabled",it.runtimeEnabled)}
            var selected:CoreBackendWorkspace?=null
            val flow=CoreConnectionFlow(backend,app,CatalogCoreConnectionDraft(local,origin.url,npub),CatalogInstallationStore(local),
                { boundary->AppSchemaInstallationApi(raw,boundary){boundary} },{ workspace,_->selected=workspace })
            flow.restore();assertNull(selected)
            flow.create("Runtime integration");assertNull(flow.state.value.issue)
            flow.preview();assertNull(selected)
            val review=flow.state.value.review ?: error(flow.state.value.issue ?: "No review")
            flow.approve(review.approvalSha256);assertNull(flow.state.value.issue)
            flow.open();val workspace=selected ?: error(flow.state.value.issue ?: "Not opened")
            val boundary=WorkspaceBoundary(origin.url,npub,app.appNpub,workspace.workspaceId)
            var bundle=bundled
            fun composition()=FreshCoreComposition(raw,boundary,backend,bundle,{boundary},FreshCoreSqliteIntentStore(local))
            var adapters=composition()
            var adapted=adapters.journal
            var client=TowerClient(origin,adapters.transport,signer)
            val scopeRequest=ScopeChannelRequests.createScope(workspace.workspaceId,"Runtime scope",null)
            val scopeResponse=client.exchange(scopeRequest.method,scopeRequest.path,app.appNpub,scopeRequest.body!!.toString().toByteArray())
            assertEquals(String(scopeResponse.body),200,scopeResponse.status)
            val scope=ScopeRecord.parse(parseJsonObject(scopeResponse.body,"scope").obj("scope")!!)
            val channelRequest=ScopeChannelRequests.createChannel(workspace.workspaceId,scope.id,"Runtime channel",null,null)
            val channelResponse=client.exchange(channelRequest.method,channelRequest.path,app.appNpub,channelRequest.body!!.toString().toByteArray())
            assertEquals(String(channelResponse.body),200,channelResponse.status)
            val channel=ChannelRecord.parse(parseJsonObject(channelResponse.body,"channel").obj("channel")!!)
            val connection=ConnectionRecord.create(origin,npub,service)
            local.writer.saveConnection(connection)
            val item=local.writer.enqueueSend(ChatTarget(connection.id,workspace.workspaceId,channel.id,null),origin.url,npub,app.appNpub,"Projected chat",emptyList())
            val send=client.exchange("POST",TowerAPI.base(workspace.workspaceId)+"/channels/${channel.id}/messages",app.appNpub,OutboxRequest.build(item,signer))
            assertEquals(String(send.body),200,send.status)
            val task=client.exchange("POST",TowerAPI.base(workspace.workspaceId)+"/channels/${channel.id}/tasks",app.appNpub,jsonObjectOf("client_request_id" to UUID.randomUUID().toString(),"title" to "Projected task","state" to "new","priority" to "sand").toString().toByteArray())
            assertEquals(String(task.body),200,task.status)
            val taskId=TaskRecord.parse(parseJsonObject(task.body,"task").obj("task")!!).id
            suspend fun checkNormalNativeDomains() {
                val api=TowerAPI(client).also {it.freshFiles=FreshCoreNativeFiles(boundary,FreshCoreSqliteIntentStore(local),adapters.documents::begin) {}}
                val goal=api.createGoal(workspace.workspaceId,app.appNpub,channel.id,Goal.create("Fresh goal","Real generic Files"))
                assertEquals("Fresh goal",api.readGoal(workspace.workspaceId,app.appNpub,goal.id).goal.name)
                val edited=api.editLegacyGoal(workspace.workspaceId,app.appNpub,goal.id,listOf(GoalEdit.SetName("Fresh goal","Edited fresh goal")))
                assertEquals(goal.id,edited.id);assertEquals("Edited fresh goal",edited.goal.name)
                assertEquals(2,api.fileVersions(workspace.workspaceId,app.appNpub,goal.id).versions.size)
                val tracker=api.createDailyTracker(workspace.workspaceId,app.appNpub,npub,"<!doctype html><html><body>Daily tracker native fixture</body></html>")
                assertEquals(listOf(npub),tracker.channel.raw.strings("participant_npubs"))
                assertEquals(tracker.code.id,api.dailyMetricsInstances(workspace.workspaceId,app.appNpub,npub).single().id)
                assertArrayEquals("{\"format\":\"daily-tracker-v1\",\"metrics\":[],\"days\":{}}".toByteArray(),api.storageContent(tracker.data.storageObjectId!!))
                val trackerManifest=jsonObjectOf("version" to 1,"app_id" to "daily-tracker","bindings" to jsonObjectOf("tracker" to jsonObjectOf("format" to "daily-tracker-v1","operations" to listOf("read","save"),"privacy" to "self")))
                val trackerTransport=FileNappletTransport(api,workspace.workspaceId,app.appNpub,npub,tracker.code.id,tracker.code.raw.string("current_version_id")!!,trackerManifest,tracker.data.id)
                val snapshot=trackerTransport.read()
                assertTrue("actual self-only File remains writable",snapshot.canWrite)
                val nextTracker=jsonObjectOf("format" to "daily-tracker-v1","metrics" to listOf(jsonObjectOf("id" to UUID.randomUUID().toString(),"label" to "Energy","type" to "number","unit" to "points","archived" to false)),"days" to JsonObject(emptyMap()))
                val trackerSaved=trackerTransport.save(snapshot.version,nextTracker)
                assertEquals(nextTracker,trackerSaved.value);assertNotEquals(snapshot.version,trackerSaved.version)
                assertEquals(2,api.fileVersions(workspace.workspaceId,app.appNpub,tracker.data.id).versions.size)
                suspend fun native(method:String,path:String,body:JsonObject?=null):JsonObject {
                    val response=client.exchange(method,TowerAPI.base(workspace.workspaceId)+path,app.appNpub,body?.toString()?.toByteArray())
                    assertEquals(String(response.body),200,response.status);return parseJsonObject(response.body,"normal native domain")
                }
                native("POST","/groups",jsonObjectOf("name" to "Native access group","kind" to "custom"))
                val accessGroup=backend.authority(workspace.workspaceId).groups.single {it.name=="Native access group"}
                val access=native("GET","/scopes/${scope.id}/grants")
                assertEquals(true,access.bool("fresh_resource_access"))
                val granted=native("PUT","/scopes/${scope.id}/grants",jsonObjectOf("principal_type" to "group","principal_id" to accessGroup.groupId,"role" to "context_editor","expected_revision" to access["revision"]))
                assertTrue(native("GET","/scopes/${scope.id}/grants").objects("grants")!!.any {it.string("principal_id")==accessGroup.groupId && it.string("role")=="context_editor"})
                native("PUT","/scopes/${scope.id}/grants",jsonObjectOf("principal_type" to "group","principal_id" to accessGroup.groupId,"revoke" to true,"expected_revision" to granted["revision"]))
                val folder=native("POST","/channels/${channel.id}/file-folders",jsonObjectOf("title" to "Working folder","client_request_id" to UUID.randomUUID().toString())).obj("folder")!!
                native("PATCH","/files/${goal.id}",jsonObjectOf("folder_id" to folder.string("id"),"row_version" to edited.file.rowVersion))
                assertEquals(folder.string("id"),native("GET","/files/${goal.id}").obj("file")!!.string("folder_id"))
                val component=native("POST","/scopes/${scope.id}/context/components",jsonObjectOf("title" to "Native context","sort_order" to 0,"client_request_id" to UUID.randomUUID().toString())).obj("component")!!
                native("POST","/scopes/${scope.id}/context/components/${component.string("id")}/references",jsonObjectOf("target_type" to "task","target" to jsonObjectOf("record_id" to taskId),"client_request_id" to UUID.randomUUID().toString()))
                assertEquals(taskId,api.contextReferences(workspace.workspaceId,app.appNpub,scope.id,component.string("id")!!).single().targetRecordId)
                val destinationRequest=ScopeChannelRequests.createScope(workspace.workspaceId,"Move destination",null)
                val destinationReply=client.exchange(destinationRequest.method,destinationRequest.path,app.appNpub,destinationRequest.body!!.toString().toByteArray())
                assertEquals(String(destinationReply.body),200,destinationReply.status)
                val destination=ScopeRecord.parse(parseJsonObject(destinationReply.body,"move destination").obj("scope")!!)
                val hierarchy=FreshCoreHierarchy(raw,boundary,backend,bundle,{boundary},FreshCoreSqliteIntentStore(local))
                val review=hierarchy.previewPreservingInheritance(channel.id,destination.id)
                assertEquals(scope.id,adapters.messaging.messaging.graph().objects("resources")!!.single {it.string("id")==channel.id}.string("parent_resource_id"))
                hierarchy.confirm(review)
                assertEquals(destination.id,ChannelRecord.parse(native("GET","/channels/${channel.id}").obj("channel")!!).scopeId)
                hierarchy.confirm(hierarchy.previewPreservingInheritance(channel.id,scope.id))
                assertEquals(channel.id,ChannelRecord.parse(native("GET","/channels/${channel.id}").obj("channel")!!).id)
                println("NORMAL_NATIVE_DOMAINS=GoalFile v1 create/read/edit/history; private selfDM Daily Metrics Files/bytes; folder metadata; context component/ref current source; exact preview cancel/read-only plus confirmed move canonical ID retained")
            }
            checkNormalNativeDomains()
            suspend fun checkNativeInbox() {
                val api=TowerAPI(client)
                val initial=api.notificationItems(workspace.workspaceId,app.appNpub)
                assertEquals(0L,initial.headSeq);assertTrue(initial.items.isEmpty())
                val engine=FreshCorePersonalEngine(raw,boundary,backend,bundle,{boundary},FreshCoreSqliteIntentStore(local))
                val actor=engine.actor()
                val task=engine.read("tasks",taskId)
                engine.transact("inbox-assign-fixture",jsonObjectOf("task" to taskId)) {listOf(engine.op("tasks",taskId,jsonObjectOf("assigned_to_actor_id" to actor),task))}
                val source=engine.read("tasks",taskId)
                val head=engine.all("notification_heads","owner_actor_id",JsonPrimitive(actor)).single()
                val itemId=UUID.randomUUID().toString()
                engine.transact("inbox-delivery-fixture",jsonObjectOf("item" to itemId),batch=true) {
                    listOf(engine.op("notification_heads",head.string("id")!!,jsonObjectOf("head_seq" to "1"),head),
                        engine.op("notification_items",itemId,jsonObjectOf("owner_actor_id" to actor,"change_seq" to "1","source_app_id" to "ambulando","category" to "task_assignment","status" to "active","source_table" to "tasks","source_id" to taskId,"source_event_id" to null,"source_row_version" to source["row_version"],"source_actor_id" to source["created_by_actor_id"],"target_json" to "{}","reasons_json" to "[]","occurred_at" to java.time.Instant.now().toString(),"read" to false,"dismissed" to false,"archived" to false,"read_reason" to null)),
                        engine.op("notification_changes",UUID.nameUUIDFromBytes("ambulando:fresh-notification:change:${workspace.workspaceId}:$actor:1".toByteArray()).toString(),jsonObjectOf("owner_actor_id" to actor,"change_seq" to "1","item_id" to itemId,"change_type" to "upsert","item_row_version" to "1","removal_reason" to null)))
                }
                val item=api.notificationItems(workspace.workspaceId,app.appNpub).items.single()
                assertTrue(item.accessible);assertEquals(taskId,item.target!!.taskId)
                assertEquals(1,api.notificationCounts(workspace.workspaceId,app.appNpub).unreadTotal)
                val mutation=UUID.randomUUID().toString()
                val changed=api.patchNotification(workspace.workspaceId,app.appNpub,itemId,mutation,item.rowVersion,NotificationPatch(read=true),item.changeSeq)
                assertTrue(changed is NotificationWriteResult.Applied)
                assertTrue(api.patchNotification(workspace.workspaceId,app.appNpub,itemId,mutation,item.rowVersion,NotificationPatch(read=true),item.changeSeq) is NotificationWriteResult.Applied)
                assertEquals(0,api.notificationCounts(workspace.workspaceId,app.appNpub).unreadTotal)
                val delta=api.notificationChanges(workspace.workspaceId,app.appNpub,0,rulesRevision=1)
                assertEquals(2L,delta.throughSeq);assertEquals(1,delta.changes.size)
                assertTrue(api.putNotificationRules(workspace.workspaceId,app.appNpub,UUID.randomUUID().toString(),listOf(NotificationRuleWrite("ambulando","task_assignment","ambulando","inbox","off",null,0))) is NotificationRulesResult.Saved)
                assertTrue(api.notificationItems(workspace.workspaceId,app.appNpub).items.isEmpty())
                try {api.notificationChanges(workspace.workspaceId,app.appNpub,2,rulesRevision=1);fail("changed rules need snapshot")}
                catch(error:TowerError.Http) {assertEquals(410,error.status)}
                println("NATIVE_INBOX=recipient bootstrap; actual batch head/item/change; source authorized hydration; CAS state exact replay; current rules filter and cursor reset; external delivery separately owned")
            }
            checkNativeInbox()
            suspend fun checkNativeAgentContract() {
                // Real generic rows/ACLs and native decoder; a disposable signed
                // witness tests format acceptance, not an actual Autopilot session.
                val botKey=ByteArray(32).also {do{SecureRandom().nextBytes(it)}while(!NostrKeys.isValidSecret(it))}
                try {
                    val bot=NostrKeys.npub(NostrKeys.publicKeyHex(botKey))!!
                    backend.changeAuthority(backend.authorityIntent(workspace.workspaceId,backend.authority(workspace.workspaceId).revision,listOf(CoreAuthorityOperation.AddMember(bot,true))))
                    val actor=backend.authority(workspace.workspaceId).members.single {it.npub==bot}.actorId
                    val engine=FreshCorePersonalEngine(raw,boundary,backend,bundle,{boundary},FreshCoreSqliteIntentStore(local))
                    val request=ScopeChannelRequests.createChannel(workspace.workspaceId,scope.id,"Runtime contract fixture",null,null)
                    val response=client.exchange(request.method,request.path,app.appNpub,request.body!!.toString().toByteArray())
                    assertEquals(String(response.body),200,response.status)
                    val runtimeChannel=ChannelRecord.parse(parseJsonObject(response.body,"runtime channel").obj("channel")!!)
                    checkNativeEnrollment(raw,boundary,backend,bundle,runtimeChannel.id,bot,service,directory)
                    val channelResource=engine.graph().objects("resources")!!.single {it.string("id")==runtimeChannel.id}
                    val producer=UUID.randomUUID().toString();val connectionId=UUID.randomUUID().toString();val rosterId=UUID.randomUUID().toString()
                    val runtimeEndpoint="https://runtime-fixture.invalid"
                    val installation="autopilot_"+Sha256Hex.of(NostrKeys.publicKeyHex(service)!!).take(32)
                    fun grant(write:Boolean,manage:Boolean)=jsonObjectOf("principal_type" to "actor","principal_id" to actor,"read" to true,"write" to write,"manage" to manage)
                    engine.transact("runtime-fixture-config",jsonObjectOf("producer" to producer)) {
                        listOf(jsonObjectOf("kind" to "resource_grants","resource_id" to runtimeChannel.id,"expected_revision" to channelResource["revision"],"grants" to listOf(grant(false,false))),
                            jsonObjectOf("kind" to "resource_create","resource_id" to producer,"parent_resource_id" to runtimeChannel.id,"inherit_permissions" to listOf("read")),
                            jsonObjectOf("kind" to "resource_grants","resource_id" to producer,"expected_revision" to "1","grants" to listOf(grant(true,true))),
                            engine.op("autopilot_connections",connectionId,jsonObjectOf("name" to "Disposable runtime","endpoint_url" to runtimeEndpoint,"service_npub" to service,"fips_transport_npub" to null,"enabled" to true,"archived_at" to null,"metadata_json" to "{}"),container=runtimeChannel.id),
                            engine.op("workspace_agents",rosterId,jsonObjectOf("connection_id" to connectionId,"agent_npub" to bot,"display_name" to "Disposable worker","avatar_url" to null,"sort_order" to 0,"is_visible" to true,"archived_at" to null,"runtime_installation_id" to installation,"runtime_actor_npub" to bot,"runtime_service_npub" to service,"runtime_endpoint_url" to runtimeEndpoint,"producer_resource_id" to producer,"binding_revision" to "1","metadata_json" to "{}"),container=runtimeChannel.id))
                    }
                    val api=TowerAPI(client)
                    val roster=api.workspaceAgents(workspace.workspaceId,app.appNpub).single {it.id==rosterId}
                    assertEquals(true,roster.raw.bool("fresh_runtime_verified"));assertEquals(false,roster.raw.bool("inbox_updates_allowed"))
                    suspend fun delivery(enabled:Boolean,version:String) {
                        val reply=client.exchange("PUT",TowerAPI.base(workspace.workspaceId)+"/workspace-agents/$rosterId/notification-producer-grant",app.appNpub,jsonObjectOf("enabled" to enabled,"expected_row_version" to version,"mutation_id" to UUID.randomUUID().toString()).toString().toByteArray())
                        assertEquals(String(reply.body),200,reply.status)
                    }
                    delivery(true,"0")
                    assertEquals(true,api.workspaceAgents(workspace.workspaceId,app.appNpub).single {it.id==rosterId}.raw.bool("inbox_updates_allowed"))
                    val body="@[Disposable worker](mention:agent:$bot) inspect fixture"
                    val proof=studio.otherstuff.ambulando.core.crypto.MessageInstructionSignature.sign(body,workspace.workspaceId,runtimeChannel.id,signer=signer)
                    val published=client.exchange("POST",TowerAPI.base(workspace.workspaceId)+"/channels/${runtimeChannel.id}/messages",app.appNpub,jsonObjectOf("body" to body,"client_request_id" to UUID.randomUUID().toString(),"message_signature" to proof.requestObject,"mentions" to listOf(jsonObjectOf("type" to "agent","npub" to bot,"label" to "Disposable worker"))).toString().toByteArray())
                    assertEquals(String(published.body),200,published.status)
                    val message=parseJsonObject(published.body,"runtime source").obj("message")!!
                    val source=engine.read("messages",message.string("id")!!)
                    val sourceEvent=studio.otherstuff.ambulando.core.nostr.WireJson.decodeFromString<studio.otherstuff.ambulando.core.nostr.NostrEvent>(source.string("instruction_event_json")!!)
                    val activityRow=UUID.randomUUID().toString();val activityId=UUID.randomUUID().toString();val sessionId=UUID.randomUUID().toString();val now=java.time.Instant.now()
                    val producerResource=engine.graph().objects("resources")!!.single {it.string("id")==producer}
                    val activityBody="Synthetic signed runtime witness"
                    val content=JsonArray(listOf("ambulando-agent-activity-v1",workspace.workspaceId,app.appNpub,connectionId,rosterId,producer,runtimeChannel.id,source.string("thread_id")!!,source.string("id")!!,sourceEvent.id,activityId,sessionId,"working","1","live",now.plusSeconds(120).toString(),Sha256Hex.of(activityBody),producerResource["revision"]!!.jsonPrimitive.content).map {JsonPrimitive(it)}).toString()
                    val tags=mapOf("protocol" to "flightdeck_pg_message_instruction","body_sha256" to Sha256Hex.of(content),"workspace_id" to workspace.workspaceId,"app_npub" to app.appNpub,"record_id" to activityRow,"channel_id" to runtimeChannel.id,"thread_id" to source.string("thread_id")!!,"purpose" to "ambulando_agent_activity_v1").map {(key,value)->listOf(key,value)}
                    val event=NostrKeys.sign(studio.otherstuff.ambulando.core.nostr.NostrEventTemplate(33358,tags,content),botKey)
                    val botBoundary=boundary.copy(signerNpub=bot);val botRaw=TowerClient(origin,network,EventSigner {NostrKeys.sign(it,botKey)})
                    val botBackendBoundary=CoreBackendBoundary(origin.url,bot)
                    val botBackend=CoreBackendApi(botRaw,botBackendBoundary,service){botBackendBoundary}
                    val botEngine=FreshCorePersonalEngine(botRaw,botBoundary,botBackend,bundle,{botBoundary},FreshCoreSqliteIntentStore(local))
                    botEngine.transact("runtime-fixture-activity",jsonObjectOf("id" to activityRow)) {
                        listOf(botEngine.op("agent_activities",activityRow,jsonObjectOf("thread_id" to source["thread_id"],"activity_id" to activityId,"agent_npub" to bot,"state" to "working","label" to null,"summary" to null,"body" to activityBody,"sequence" to "1","visibility" to "user_visible","lease_health" to "live","queue_position" to null,"terminal_at" to null,"metadata_json" to jsonObjectOf("runtime_event" to event.toJsonObject()).toString()),container=producer))
                    }
                    for(sequence in 1..3) {
                        val commentaryId=UUID.randomUUID().toString();val prose="Verified tool boundary $sequence"
                        val tuple=JsonArray(listOf("ambulando-agent-commentary-v1",workspace.workspaceId,app.appNpub,connectionId,rosterId,producer,producerResource["revision"]!!.jsonPrimitive.content,runtimeChannel.id,source.string("thread_id")!!,source.string("id")!!,sourceEvent.id,activityRow,activityId,sessionId,commentaryId,sequence.toString(),"tool",if(sequence==1) "started" else "completed","tasks.get",Sha256Hex.of(prose)).map {JsonPrimitive(it)}).toString()
                        val historyTags=mapOf("protocol" to "flightdeck_pg_message_instruction","body_sha256" to Sha256Hex.of(tuple),"workspace_id" to workspace.workspaceId,"app_npub" to app.appNpub,"record_id" to commentaryId,"channel_id" to runtimeChannel.id,"thread_id" to source.string("thread_id")!!,"purpose" to "ambulando_agent_commentary_v1").map {(key,value)->listOf(key,value)}
                        val historyEvent=NostrKeys.sign(studio.otherstuff.ambulando.core.nostr.NostrEventTemplate(33358,historyTags,tuple),botKey)
                        botEngine.transact("runtime-history:$commentaryId",jsonObjectOf("id" to commentaryId)) {
                            val parent=botEngine.read("agent_activities",activityRow)
                            listOf(botEngine.op("agent_activities",activityRow,jsonObjectOf("commentary_head_seq" to sequence.toString()),parent),
                                botEngine.op("agent_activity_commentary",commentaryId,jsonObjectOf("activity_id" to activityRow,"body" to prose,"sequence" to sequence.toString(),"metadata_json" to jsonObjectOf("runtime_event" to historyEvent.toJsonObject()).toString()),container=producer))
                        }
                    }
                    val activity=api.agentActivityPage(workspace.workspaceId,app.appNpub,runtimeChannel.id).rows.single()
                    assertEquals(activityRow,activity.id);assertEquals("live",activity.leaseHealth);assertEquals(runtimeChannel.id,activity.channelId)
                    assertEquals("Working",activity.progressStatus(System.currentTimeMillis()))
                    assertEquals(listOf(1L,2L,3L),activity.commentary.map {it.sequence});assertEquals("3",activity.raw.string("commentary_cursor"));assertEquals(1L,activity.sequence)
                    assertEquals(listOf(1L,2L),api.agentActivityPage(workspace.workspaceId,app.appNpub,runtimeChannel.id,activityId=activityId,beforeSequence=3).rows.single().commentary.map {it.sequence})
                    assertEquals(listOf(2L,3L),api.agentActivityPage(workspace.workspaceId,app.appNpub,runtimeChannel.id,activityId=activityId,afterCommentaryCursor="1").rows.single().commentary.map {it.sequence})
                    local.writer.replaceAgentActivities(workspace.workspaceId,runtimeChannel.id,listOf(activity))

                    engine.transact("runtime-fixture-revoke",jsonObjectOf("producer" to producer)) {
                        listOf(jsonObjectOf("kind" to "resource_grants","resource_id" to producer,"expected_revision" to producerResource["revision"],"grants" to listOf(grant(false,false))))
                    }
                    val revoked=api.agentActivityPage(workspace.workspaceId,app.appNpub,runtimeChannel.id)
                    val historical=revoked.rows.single()
                    assertEquals("stale",historical.leaseHealth)
                    assertEquals("Stopped responding",historical.progressStatus(System.currentTimeMillis()))
                    assertEquals(listOf(1L,2L,3L),historical.commentary.map {it.sequence})
                    assertTrue(revoked.unavailableIds.isEmpty())
                    local.writer.replaceAgentActivities(workspace.workspaceId,runtimeChannel.id,listOf(historical))
                    val retained=local.reader.agentActivitiesById(workspace.workspaceId,runtimeChannel.id,listOf(activityRow)).single()
                    assertEquals(3,retained.commentary.size);assertEquals("Stopped responding",retained.progressStatus(System.currentTimeMillis()))
                    delivery(false,"1")
                    assertEquals(false,api.workspaceAgents(workspace.workspaceId,app.appNpub).single {it.id==rosterId}.raw.bool("inbox_updates_allowed"))
                    println("NATIVE_AGENT_CONTRACT=actual channel-owned config/roster; explicit recipient grant/revoke; current signed source; runtimeactor18field activity accepted; producerrevision revoke withdraws live while retaining authenticated IH history; synthetic witness is not execution evidence")
                } finally {botKey.fill(0)}
            }
            checkNativeAgentContract()
            suspend fun checkNativeQueueAndSaver():Pair<studio.otherstuff.ambulando.core.crypto.IdentityService,DocRecord> {
                // Exercise the actual native queue allocation/context seam, including a lost publication
            // answer and a new SQLite connection, before using the ordinary native editor runner.
            val identity=studio.otherstuff.ambulando.core.crypto.IdentityService(File(directory,"identity-vault.json"),studio.otherstuff.ambulando.core.support.MemorySecretStore())
            ownedIdentity=identity
            identity.importIdentity(Bech32.encode("nsec",secret),"123456")
            var scheduler=SyncEngine().also {ownedScheduler=it}
            val staging=File(directory,"native-staging").also {it.mkdirs()}
            val staged=File(staging,"queued-document.md").also {it.writeText("# Queued document\nNative context")}
            val queued=local.writer.enqueueWrite(connection,workspace.workspaceId,app.appNpub,WriteIntent(WriteKind.DOC_CREATE,channel.id,
                jsonObjectOf("channel_id" to channel.id,"staged" to staged.name,"file_name" to "queued.md","title" to "Queued document","content_type" to "text/markdown")))
            fun sender()=WriteSender(local,scheduler,identity,adapters.transport,staging,boundary=boundary,
                beginDocumentUpload={context,write -> adapters.documents.begin(context,write.string("channel_id")!!,write.string("title")!!,write.string("content_type")!!,JsonObject(emptyMap()))})
            loseNativePublish=true
            sender().drain(connection)
            assertFalse(loseNativePublish)
            assertTrue(local.reader.workspaceWrites(connection.id,workspace.workspaceId).any {it.id==queued.id})
            scheduler.close();scheduler=SyncEngine().also {ownedScheduler=it}
            local.close();local=LocalStore(directory);store=local;adapters=composition();adapted=adapters.journal;client=TowerClient(origin,adapters.transport,signer)
            local.writer.retryWrite(queued.id)
            sender().drain(connection)
            assertTrue(local.reader.workspaceWrites(connection.id,workspace.workspaceId).none {it.id==queued.id})
            val queuedDoc=TowerAPI(client).channelDocs(workspace.workspaceId,app.appNpub,channel.id).items.single()
            val editor=UUID.randomUUID().toString()
            val nativeSaver=DocumentSaveRunner(local,scheduler,identity,adapters.transport,freshBoundary=boundary)
            try {
                nativeSaver.acquire(connection,coreWorkspaceForTest(workspace,app,origin.url),queuedDoc.id,editor)
                val head=TowerAPI(client).docBody(workspace.workspaceId,app.appNpub,queuedDoc.id)
                val edited="# Queued document\nSaved through native runner".toByteArray()
                val draft=DocDraft(connection.id,workspace.workspaceId,queuedDoc.id,queuedDoc.title,edited,"text/markdown",head.first.rowVersion.toInt(),head.second.sha256,head.first.storageObjectId!!,DocDraft.State.EDITING)
                val saved=nativeSaver.save(draft,connection,coreWorkspaceForTest(workspace,app,origin.url),editor)
                assertTrue(saved is DocSaveResult.Saved)
                assertArrayEquals(edited,TowerAPI(client).docBody(workspace.workspaceId,app.appNpub,queuedDoc.id).second.bytes)
                nativeSaver.release(connection,coreWorkspaceForTest(workspace,app,origin.url),queuedDoc.id,editor)
            } finally {nativeSaver.forgetAll();scheduler.close()}
                return identity to queuedDoc
            }
            val (identity,queuedDoc)=checkNativeQueueAndSaver()
            suspend fun checkCanvasMembershipAndNativeEdits() {
                val first=ByteArray(32).also {do{SecureRandom().nextBytes(it)}while(!NostrKeys.isValidSecret(it))}
                val future=ByteArray(32).also {do{SecureRandom().nextBytes(it)}while(!NostrKeys.isValidSecret(it))}
                val firstNpub=NostrKeys.npub(NostrKeys.publicKeyHex(first))!!
                val futureNpub=NostrKeys.npub(NostrKeys.publicKeyHex(future))!!
                try {
                suspend fun membership(npub:String,add:Boolean) {
                    val authority=backend.authority(workspace.workspaceId)
                    backend.changeAuthority(backend.authorityIntent(workspace.workspaceId,authority.revision,listOf(if(add)CoreAuthorityOperation.AddMember(npub) else CoreAuthorityOperation.RemoveMember(npub))))
                }
                membership(firstNpub,true)
                val canvasBackend=StoreCanvasEditBackend(local,identity,adapters.transport,connection,coreWorkspaceForTest(workspace,app,origin.url),beginFile=adapters.documents::begin)
                val editor=canvasBackend.editor()
                val canvas=editor.createCanvas("Shared task tree")
                editor.addTaskTree(canvas.id,channel.id,CanvasLayout(10.0,20.0,400.0,300.0,1))
                val snapshot=TowerAPI(client).canvasSnapshot(workspace.workspaceId,app.appNpub,canvas.id)
                val tree=CanvasScene.parse(snapshot.second.bytes).naplets.single()
                assertTrue(tree.content is CanvasNaplet.Content.TaskTree)
                editor.updateLayout(canvas.id,tree,CanvasLayout(30.0,50.0,420.0,320.0,2))
                val moved=CanvasScene.parse(TowerAPI(client).canvasSnapshot(workspace.workspaceId,app.appNpub,canvas.id).second.bytes).naplets.single()
                assertEquals(tree.savedLayout.obj("task_tree"),moved.savedLayout.obj("task_tree"))
                assertEquals(30.0,moved.layout.x,0.0)
                val boardId=canvasBackend.createBoard(channel.id,"Native canvas board")
                editor.addNaplet(canvas.id,CanvasEditor.SourceType.EXCALIDRAW,boardId,"Native board",CanvasLayout(500.0,20.0,400.0,300.0,3))
                val authoredComment=TowerAPI(client).createFileComment(workspace.workspaceId,app.appNpub,boardId,"Author body remains intact",clientRequestId=UUID.randomUUID().toString())
                val docCommentReply=client.exchange("POST",TowerAPI.base(workspace.workspaceId)+"/docs/${queuedDoc.id}/comments",app.appNpub,jsonObjectOf("body" to "Original document comment","client_request_id" to UUID.randomUUID().toString()).toString().toByteArray())
                assertEquals(String(docCommentReply.body),200,docCommentReply.status)
                val authoredDocComment=CommentRecord.parse(parseJsonObject(docCommentReply.body,"authored doc comment").obj("comment")!!,CommentRecord.Parent.DOC)
                assertEquals(0L,authoredDocComment.statusRowVersion)

                membership(futureNpub,true) // Existing grant must cover future membership dynamically.
                for((npub,key) in listOf(firstNpub to first,futureNpub to future)) {
                    val secondDirectory=File(directory,"canvas-reader-"+npub.takeLast(8))
                    val secondStore=LocalStore(secondDirectory)
                    try {
                        val secondSigner=EventSigner {NostrKeys.sign(it,key)}
                        val secondRaw=TowerClient(origin,network,secondSigner)
                        val secondBoundary=boundary.copy(signerNpub=npub)
                        val secondBackend=CoreBackendApi(secondRaw,CoreBackendBoundary(origin.url,npub),service){CoreBackendBoundary(origin.url,npub)}
                        val secondComposition=FreshCoreComposition(secondRaw,secondBoundary,secondBackend,bundle,{secondBoundary},FreshCoreSqliteIntentStore(secondStore))
                        val secondClient=TowerClient(origin,secondComposition.transport,secondSigner)
                        val read=TowerAPI(secondClient).canvasSnapshot(workspace.workspaceId,app.appNpub,canvas.id)
                        assertFalse(read.first.canManage)
                        assertTrue(CanvasScene.parse(read.second.bytes).naplets.all {it.content==CanvasNaplet.Content.Denied})
                        val rename=secondClient.exchange("PATCH",TowerAPI.base(workspace.workspaceId)+"/canvases/${canvas.id}",app.appNpub,
                            jsonObjectOf("title" to "Must not rename","expected_row_version" to canvas.rowVersion).toString().toByteArray())
                        assertTrue(rename.status in setOf(403,404))
                        val deniedTask=secondClient.exchange("GET",TowerAPI.base(workspace.workspaceId)+"/tasks/$taskId",app.appNpub,null)
                        assertEquals(404,deniedTask.status)
                        if(npub==firstNpub) {
                            val engine=FreshCorePersonalEngine(raw,boundary,backend,bundle,{boundary},FreshCoreSqliteIntentStore(local))
                            val actor=backend.authority(workspace.workspaceId).members.single {it.npub==npub}.actorId
                            val resource=engine.graph().objects("resources")!!.single {it.string("id")==channel.id}
                            engine.transact("canvas-source-grant:"+UUID.randomUUID(),jsonObjectOf("actor" to actor)) {
                                listOf(jsonObjectOf("kind" to "resource_grants","resource_id" to channel.id,"expected_revision" to resource.string("revision"),
                                    "grants" to listOf(jsonObjectOf("principal_type" to "actor","principal_id" to actor,"read" to true,"write" to true,"manage" to false))))
                            }
                            val authorized=CanvasScene.parse(TowerAPI(secondClient).canvasSnapshot(workspace.workspaceId,app.appNpub,canvas.id).second.bytes)
                            assertTrue((authorized.naplets.single {it.sourceType=="task_tree"}.content as CanvasNaplet.Content.TaskTree).canCreate)
                            val taskHead=TowerAPI(secondClient).task(workspace.workspaceId,app.appNpub,taskId)
                            val changed=secondClient.exchange("POST",TowerAPI.base(workspace.workspaceId)+"/tasks/$taskId/state",app.appNpub,
                                jsonObjectOf("state" to "ready","row_version" to taskHead.rowVersion).toString().toByteArray())
                            assertEquals(String(changed.body),200,changed.status)
                            val memberDocId=UUID.randomUUID().toString()
                            val memberContext=FreshCoreDocumentContext(secondBoundary,"docs",memberDocId,UUID.randomUUID().toString())
                            withContext(memberContext) {
                                secondComposition.documents.begin(memberContext,channel.id,"Member-created document","text/markdown")
                                val objectId=TowerAPI(secondClient).store(workspace.workspaceId,app.appNpub,"# Member-created content".toByteArray(),"text/markdown","member.md",null) {}
                                val created=secondClient.exchange("POST",TowerAPI.base(workspace.workspaceId)+"/channels/${channel.id}/docs",app.appNpub,
                                    jsonObjectOf("title" to "Member-created document","storage_object_id" to objectId).toString().toByteArray())
                                assertEquals(String(created.body),200,created.status)
                            }
                            val editedDocComment=client.exchange("PATCH",TowerAPI.base(workspace.workspaceId)+"/docs/${queuedDoc.id}/comments/${authoredDocComment.id}",app.appNpub,jsonObjectOf("body" to "Concurrent author body","row_version" to authoredDocComment.rowVersion).toString().toByteArray())
                            assertEquals(String(editedDocComment.body),200,editedDocComment.status)
                            val resolveDoc=secondClient.exchange("PATCH",TowerAPI.base(workspace.workspaceId)+"/docs/${queuedDoc.id}/comments/${authoredDocComment.id}",app.appNpub,jsonObjectOf("comment_status" to "resolved","row_version" to authoredDocComment.rowVersion,"expected_status_row_version" to "0").toString().toByteArray())
                            assertEquals(String(resolveDoc.body),200,resolveDoc.status)
                            val resolvedDoc=CommentRecord.parse(parseJsonObject(resolveDoc.body,"resolved doc comment").obj("comment")!!,CommentRecord.Parent.DOC)
                            assertEquals("Concurrent author body",resolvedDoc.body);assertEquals(2L,resolvedDoc.rowVersion);assertEquals(1L,resolvedDoc.statusRowVersion);assertEquals("resolved",resolvedDoc.status)
                            val staleStatus=secondClient.exchange("PATCH",TowerAPI.base(workspace.workspaceId)+"/docs/${queuedDoc.id}/comments/${authoredDocComment.id}",app.appNpub,jsonObjectOf("comment_status" to "open","row_version" to resolvedDoc.rowVersion,"expected_status_row_version" to "0").toString().toByteArray())
                            assertEquals(409,staleStatus.status)
                            val contributorComments=TowerAPI(secondClient).allFileComments(workspace.workspaceId,app.appNpub,boardId)
                            val ownStatus=contributorComments.comments.single {it.id==authoredComment.id}
                            assertFalse(ownStatus.canEdit);assertTrue(ownStatus.canResolve);assertEquals(0L,ownStatus.statusRowVersion)
                            val resolved=TowerAPI(secondClient).updateFileComment(workspace.workspaceId,app.appNpub,boardId,ownStatus.id,ownStatus.rowVersion,commentStatus="resolved",expectedStatusRowVersion=ownStatus.statusRowVersion)
                            assertEquals(ownStatus.rowVersion,resolved.rowVersion);assertEquals(1L,resolved.statusRowVersion);assertTrue(resolved.isResolved)
                            try {TowerAPI(secondClient).updateFileComment(workspace.workspaceId,app.appNpub,boardId,ownStatus.id,ownStatus.rowVersion,body="Must not rewrite author");fail("foreign body must be denied")}
                            catch(error:TowerError.Http) {assertTrue(error.status in setOf(403,404))}
                            assertEquals("Author body remains intact",TowerAPI(client).allFileComments(workspace.workspaceId,app.appNpub,boardId).comments.single {it.id==authoredComment.id}.body)
                            val memberCanvas=secondClient.exchange("POST",TowerAPI.base(workspace.workspaceId)+"/canvases",app.appNpub,
                                jsonObjectOf("title" to "Member-owned private canvas","visibility" to jsonObjectOf("mode" to "selected","actor_ids" to emptyList<String>(),"group_ids" to emptyList<String>())).toString().toByteArray())
                            assertEquals(String(memberCanvas.body),200,memberCanvas.status)
                            val privateCanvas=parseJsonObject(memberCanvas.body,"member private canvas").obj("canvas")!!
                            assertEquals(true,privateCanvas.bool("can_manage"))
                            val outsider=client.exchange("GET",TowerAPI.base(workspace.workspaceId)+"/canvases/${privateCanvas.string("id")}/snapshot",app.appNpub,null)
                            assertTrue("workspace owner has no implicit private canvas read",outsider.status in setOf(403,404))
                            val layoutRefused=secondClient.exchange("PATCH",TowerAPI.base(workspace.workspaceId)+"/canvases/${canvas.id}/naplets/${moved.id}",app.appNpub,
                                jsonObjectOf("layout" to moved.savedLayout,"expected_row_version" to moved.rowVersion).toString().toByteArray())
                            assertTrue(layoutRefused.status in setOf(403,404))
                        }
                        if(npub == firstNpub) {
                            // Removing a member who still owns a private resource must require
                            // an explicit ownership transfer; workspace ownership is no bypass.
                            try { membership(npub,false); fail("private owner removal must require transfer") }
                            catch(error: CoreBackendError) { assertEquals("resource_ownership_transfer_required",error.code) }
                        } else {
                            membership(npub,false)
                            val removed=secondClient.exchange("GET",TowerAPI.base(workspace.workspaceId)+"/canvases/${canvas.id}/snapshot",app.appNpub,null)
                            assertTrue(removed.status in setOf(403,404))
                        }
                    } finally {secondStore.close();secondDirectory.deleteRecursively()}
                }
                } finally {first.fill(0);future.fill(0)}
                println("CORE_CANVAS_ACCEPTANCE=existing_and_future_members_read_only; source_rights_independent; creator_layout_task_tree_and_native_board_editable; removal_denies")
            }
            try {checkCanvasMembershipAndNativeEdits()} finally {identity.lock()}
            suspend fun createOriginalContent():RetainedContent {
            val docId=UUID.randomUUID().toString()
            val documentBytes="# Preserved document\nReal immutable bytes".toByteArray()
            val docContext=FreshCoreDocumentContext(boundary,"docs",docId,UUID.randomUUID().toString())
            val nativeApi=TowerAPI(client)
            adapters.documents.begin(docContext,channel.id,"Upgrade document","text/markdown")
            val documentObject=withContext(docContext) {
                val objectId=nativeApi.store(workspace.workspaceId,app.appNpub,documentBytes,"text/markdown","upgrade.md",null) {}
                val published=client.exchange("POST",TowerAPI.base(workspace.workspaceId)+"/channels/${channel.id}/docs",app.appNpub,
                    jsonObjectOf("title" to "Upgrade document","storage_object_id" to objectId).toString().toByteArray())
                assertEquals(String(published.body),200,published.status)
                objectId
            }
            val fileId=UUID.randomUUID().toString()
            val html="<!doctype html><html><body>Preserved asset</body></html>".toByteArray()
            val fileContext=FreshCoreDocumentContext(boundary,"files",fileId,UUID.randomUUID().toString())
            adapters.documents.begin(fileContext,channel.id,"upgrade.html","text/html")
            withContext(fileContext) {
                val objectId=nativeApi.store(workspace.workspaceId,app.appNpub,html,"text/html","upgrade.html",null) {}
                val published=client.exchange("POST",TowerAPI.base(workspace.workspaceId)+"/channels/${channel.id}/files",app.appNpub,
                    jsonObjectOf("display_name" to "upgrade.html","storage_object_id" to objectId).toString().toByteArray())
                assertEquals(String(published.body),200,published.status)
            }
            val pixel=java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aXuQAAAAASUVORK5CYII=")
            val fileVersion=nativeApi.fileVersions(workspace.workspaceId,app.appNpub,fileId).currentVersionId!!
            val assetVersion=adapters.documents.publishFileAsset(fileId,fileVersion,"images/pixel.png",pixel,"image/png",UUID.randomUUID().toString())
                return RetainedContent(docId,documentObject,documentBytes,fileId,fileVersion,assetVersion,pixel)
            }
            val (docId,documentObject,documentBytes,fileId,fileVersion,assetVersion,pixel)=createOriginalContent()
            fun runtime()=CoreApplicationRuntime(adapted,local,boundary,transport=adapters.transport,connectionId=connection.id,
                project={page,table,row -> if(table in setOf("docs","files","doc_comments","doc_versions","file_versions","file_assets")) adapters.documents.materialize(table,row,page.documentProjection(boundary)) else row}) {
                    backend.capabilities(workspace.workspaceId).requireSupported(app.required)
                }
            val projectionStart=productRequests.size
            runtime().catchUp()
            assertTrue("Journal projection must not fetch each record/body/asset",productRequests.drop(projectionStart).none {URI(it.url).path.contains("/tables/")})
            assertEquals(channel.id,local.reader.channels(workspace.workspaceId).single {it.id==channel.id}.id)
            assertEquals("Projected task",local.reader.task(workspace.workspaceId,taskId)!!.title)
            assertEquals("Projected chat",local.reader.latestMessages(workspace.workspaceId,channel.id,20).single().body)
            local.close();local=LocalStore(directory);store=local;adapters=composition();adapted=adapters.journal
            runtime().catchUp()
            assertEquals("Projected task",local.reader.task(workspace.workspaceId,taskId)!!.title)
            assertEquals(1,local.reader.latestMessages(workspace.workspaceId,channel.id,20).size)

            suspend fun checkAdditiveUpgrade() {
            // Same foreground fixture process and exact NStack executable throughout both app versions.
            val firstPid=fixture.pid()
            val root=TowerJson.parseToJsonElement(bundled).jsonObject
            val original=root.getValue("manifest").jsonObject
            val tables=original.getValue("tables").jsonObject
            val taskSpec=tables.getValue("tasks").jsonObject
            val columns=taskSpec.getValue("columns").jsonObject
            val upgraded=JsonObject(original+mapOf("version" to JsonPrimitive(app.version+1),"tables" to JsonObject(tables+mapOf(
                "tasks" to JsonObject(taskSpec+("columns" to JsonObject(columns+("integration_note" to jsonObjectOf("type" to "text","max_len" to 512,"nullable" to true))))),
                "upgrade_markers" to tables.getValue("private_preferences")))))
            // A synthetic successor declares no production profiles: it accepts only the server's preceding version.
            bundle=JsonObject(root-"installation_profiles"+mapOf("manifest" to upgraded,"manifest_sha256" to JsonPrimitive(AppSchemaManifestDigest.of(upgraded.toString())))).toString()
            val app2=CoreAppPackage.parse(bundle).also {assertTrue(it.runtimeEnabled)}
            val installApi=AppSchemaInstallationApi(raw,boundary){boundary}
            fun upgradeFlow()=CoreConnectionFlow(backend,app2,CatalogCoreConnectionDraft(local,origin.url,npub),CatalogInstallationStore(local),{ b->AppSchemaInstallationApi(raw,b){b} },{ _,_-> })
            var update=upgradeFlow()
            update.restore();assertNull(update.state.value.issue)
            assertFalse(update.state.value.installed)
            update.preview();assertNull(update.state.value.issue)
            assertEquals(app.version,update.state.value.review!!.expectedVersion)
            assertEquals(app.sha256,update.state.value.review!!.expectedSha256)
            update.cancelReview()
            assertEquals(app.version,installApi.status().version)
            assertEquals("Projected task",local.reader.task(workspace.workspaceId,taskId)!!.title)
            update.preview();val approval=update.state.value.review!!
            loseApproval=true
            update.approve(approval.approvalSha256)
            assertNotNull("lost answer must remain an unresolved durable approval",update.state.value.issue)
            assertEquals(app2.version,installApi.status().version)
            local.close();local=LocalStore(directory);store=local
            update=upgradeFlow();update.restore();update.reconcile()
            assertNull(update.state.value.issue);assertTrue(update.state.value.installed)
            assertEquals(firstPid,fixture.pid());assertTrue(fixture.isAlive)
            // Actual app-owned adapter mechanics validate the additive table/column against v2.
            val engine=FreshCorePersonalEngine(raw,boundary,backend,bundle,{boundary},FreshCoreSqliteIntentStore(local))
            val before=engine.read("tasks",taskId)
            val markerId=UUID.randomUUID().toString()
            engine.transact("upgrade-integration:$markerId",jsonObjectOf("task" to taskId,"note" to "v2 retained")) {
                listOf(engine.op("tasks",taskId,jsonObjectOf("integration_note" to "v2 retained"),before),
                    engine.op("upgrade_markers",markerId,jsonObjectOf("preference_key" to "upgrade-check","value_text" to "same backend","metadata_json" to "{}")))
            }
            assertEquals("same backend",engine.read("upgrade_markers",markerId).string("value_text"))
            adapters=composition();adapted=adapters.journal;client=TowerClient(origin,adapters.transport,signer)
            val native=TowerAPI(client).task(workspace.workspaceId,app.appNpub,taskId)
            assertEquals("v2 retained",native.raw.string("integration_note"))
            runtime().catchUp()
            assertTrue(local.reader.docs(workspace.workspaceId).any {it.id==docId})
            assertTrue(local.reader.docs(workspace.workspaceId).any {it.id==queuedDoc.id})
            assertTrue(local.reader.files(workspace.workspaceId).any {it.id==fileId})
            val body=TowerAPI(client).docBody(workspace.workspaceId,app.appNpub,docId)
            assertEquals(documentObject,body.first.storageObjectId)
            assertArrayEquals(documentBytes,body.second.bytes)
            assertArrayEquals(pixel,adapters.documents.fileAssetBytes(fileId,assetVersion,"images/pixel.png"))
            assertTrue(TowerAPI(client).fileVersions(workspace.workspaceId,app.appNpub,fileId).versions.any { it.id==fileVersion })
            assertEquals("v2 retained",local.reader.task(workspace.workspaceId,taskId)!!.raw.string("integration_note"))
            assertEquals("Projected chat",local.reader.latestMessages(workspace.workspaceId,channel.id,20).single().body)
            assertEquals(channel.id,local.reader.channels(workspace.workspaceId).single {it.id==channel.id}.id)
            assertEquals(scope.id,local.reader.scopes(workspace.workspaceId).single {it.id==scope.id}.id)
            println("CORE_PRODUCT_REQUESTS=${productRequests.size}; typed=0; exact URL/method/payload signatures verified; no per-record projection requests")
            println("CORE_INTEGRATION_UPGRADE=same_process_v1_to_v2; canonical chat/task/scope/channel retained; lost approval reconciled after SQLite reopen; additive field/table read and write through app adapter")
            }
            checkAdditiveUpgrade()
        }finally {
            ownedScheduler?.close();ownedIdentity?.lock()
            store?.close();secret.fill(0);http.dispatcher.executorService.shutdown();http.connectionPool.evictAll()
            fixture?.let { process->
                process.destroy();check(process.waitFor(30,TimeUnit.SECONDS)){"Fixture retained at "+directory.absolutePath}
                val cleanup=ProcessBuilder(System.getenv("CORE_RUNTIME_FIXTURE_BUN") ?: "bun",script,"stop").directory(File(script).parentFile)
                    .redirectErrorStream(true).redirectOutput(File(directory,"cleanup.log")).start()
                check(cleanup.waitFor(30,TimeUnit.SECONDS) && cleanup.exitValue()==0){"Fixture cleanup evidence retained at "+directory.absolutePath}
            }
            directory.deleteRecursively()
        }
    }
}
