package studio.otherstuff.ambulando.core.appdata

import studio.otherstuff.ambulando.core.workspaces.SiteLink
import studio.otherstuff.ambulando.core.workspaces.decodeSite
import studio.otherstuff.ambulando.core.workspaces.sitePath
import studio.otherstuff.ambulando.core.workspaces.standardSiteWorkspace
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.chat.*
import studio.otherstuff.ambulando.core.crypto.MessageInstructionSignature
import studio.otherstuff.ambulando.core.management.ScopeChannelRequests
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.support.decodeAuthorization
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.io.IOException
import java.nio.file.Files
import java.net.URI

/** Synthetic generic server: exercises real codec consumers and cryptography, without shared services/identities. */
class FreshCoreTransportTest {
    private fun id(n: Int) = "00000000-0000-4000-8000-%012d".format(n)
    private val w = id(1)
    private val scope = id(2)
    private val channel = id(3)
    private val actor = id(4)
    private val app = TestKeys.syntheticNpub(0x33)
    private val service = TestKeys.syntheticNpub(0x22)
    private val boundary = WorkspaceBoundary("https://fresh.example",TestKeys.NPUB,app,w)
    private val secret = Hex.decode(TestKeys.SECRET_HEX)!!
    private val signer = EventSigner { NostrKeys.sign(it,secret) }
    private val schema = javaClass.getResource("/app-schema/ambulando-core-v1.json")!!.readText()
    @Test fun privateLinksRequireTwoExplicitStandardStates() {
        val standard = jsonObjectOf("workspace_id" to w,"mode" to "standard")
        val plain = jsonObjectOf("enabled" to false)
        assertTrue(boundary.standardSiteWorkspace(standard,plain))
        for (mode in listOf("encrypted","unknown",null)) {
            assertFalse(boundary.standardSiteWorkspace(jsonObjectOf("workspace_id" to w,"mode" to mode),plain))
        }
        assertFalse(boundary.copy(workspaceId = id(80)).standardSiteWorkspace(standard,plain))
        assertFalse(boundary.standardSiteWorkspace(standard,JsonObject(emptyMap())))
        assertFalse(boundary.standardSiteWorkspace(standard,jsonObjectOf("enabled" to true)))
        assertFalse(boundary.standardSiteWorkspace(standard,jsonObjectOf("enabled" to false,"epoch" to 1)))
    }

    @Test fun privateSiteRowsCrossTheFullFreshCompositionOnlyForThisOwnerAndApp() = runBlocking {
        val calls = mutableListOf<HttpRequest>()
        val network = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                calls += request
                return HttpResponse(200,"{}".toByteArray())
            }
        }
        val raw = TowerClient(TowerOrigin(boundary.origin),network,signer)
        val backend = CoreBackendApi(raw,CoreBackendBoundary(boundary.origin,boundary.signerNpub),service) {
            CoreBackendBoundary(boundary.origin,boundary.signerNpub)
        }
        val composition = FreshCoreComposition(raw,boundary,backend,schema,{ boundary },MemoryIntents())
        val client = TowerClient(raw.origin,composition.transport,signer)
        val path = boundary.sitePath()
        val owner = boundary.signerNpub
        val query = listOf("visibility" to "private","owner_npub" to owner,"limit" to "100","offset" to "0")
        val site = SiteLink(1,w,id(5),channel,"Tracker","tracker.ambulando",19,"a".repeat(64),id(8))
        val body = site.create(owner)
        client.request(path = TowerAPI.base(w) + "/encryption/state",appNpub = app)
        client.request(path = TowerAPI.base(w) + "/sync-encryption")
        client.request("GET",path,query,app)
        client.request("POST",path,appNpub = app,jsonBody = body.toString().toByteArray())
        assertTrue(runCatching { client.request("GET",path,query.drop(2),app) }.isFailure)
        assertTrue(runCatching { client.request("DELETE",path,appNpub = app) }.isFailure)
        assertEquals(listOf("GET","GET","GET","POST"),calls.map { it.method })
        assertTrue(calls.all { it.header("Authorization")?.startsWith("Nostr ") == true })
        assertEquals(body,parseJsonObject(calls.last().body!!,"post"))
        val row = JsonObject(body + mapOf("app_npub" to JsonPrimitive(app),"collection" to JsonPrimitive("ambulando_nsite_installs_v1")))
        assertEquals(site,boundary.decodeSite(row))
        assertNull(boundary.copy(signerNpub = service).decodeSite(row))
        assertNull(boundary.copy(appNpub = service).decodeSite(row))
        assertNull(boundary.copy(workspaceId = id(20)).decodeSite(row))
        assertNull(boundary.decodeSite(JsonObject(row + ("visibility" to JsonPrimitive("public")))))
        assertNull(boundary.decodeSite(JsonObject(row + ("row_id" to JsonPrimitive("collision")))))
        assertTrue(runCatching { site.copy(sha256 = "A".repeat(64)) }.isFailure)
        assertTrue(runCatching { site.copy(schema = 2) }.isFailure)
    }

    private class MemoryIntents : FreshCoreIntentStore {
        val state = mutableMapOf<String,String>()
        var reject = false
        override suspend fun load(boundary: WorkspaceBoundary,key: String) = state[boundary.id+key]
        override suspend fun compareAndSet(boundary: WorkspaceBoundary,key:String,expected:String?,replacement:String):Boolean = synchronized(state) {
            if(reject || state[boundary.id+key] != expected) false else { state[boundary.id+key]=replacement; true }
        }
    }
    private inner class Server : HttpTransport {
        val requests = mutableListOf<HttpRequest>()
        val rows = mutableMapOf<Pair<String,String>,JsonObject>()
        val receipts = mutableMapOf<String,Pair<String,JsonObject>>()
        val resources = mutableMapOf(scope to jsonObjectOf("id" to scope,"parent_resource_id" to null),channel to jsonObjectOf("id" to channel,"parent_resource_id" to scope))
        private val tables = parseJsonObject(schema.toByteArray(),"schema").obj("manifest")!!.obj("tables")!!
        var access = "0"
        var loseReply = false
        var deny = false
        var failRow = false
        var accessConflict = false
        var malformedRow = false
        var transactionCount = 0
        var paged = false
        var badCursor = false
        var pause: CompletableDeferred<Unit>? = null
        var phase = "snapshot"
        var syncCursor = "fixture-cursor"
        var reset = false
        var onRequest: (() -> Unit)? = null
        var extraMembers = emptyList<JsonObject>()
        init {
            seed("scopes",scope,jsonObjectOf("name" to "Scope","kind" to "project"))
            seed("channels",channel,jsonObjectOf("scope_id" to scope,"name" to "Channel","kind" to "channel"))
        }
        fun seed(table:String,id:String,data:JsonObject) {
            rows[table to id] = JsonObject(data.filterKeys { it in tables.obj(table)!!.obj("columns")!! } + jsonObjectOf("id" to id,"workspace_id" to w,"container_id" to if(table in setOf("scopes","channels")) id else channel,
                "row_version" to "1","created_by_actor_id" to actor,"created_at" to "2026-12-01T00:00:00Z","updated_at" to "2026-12-01T00:00:00Z"))
        }
        private fun reply(status:Int=200,body:JsonObject) = HttpResponse(status,body.toString().toByteArray())
        override suspend fun send(request:HttpRequest):HttpResponse {
            requests += request
            onRequest?.invoke()
            pause?.await()
            val event = decodeAuthorization(request)
            assertTrue("HTTP signature verifies",SignatureVerifier.verify(event))
            assertEquals(TestKeys.PUBKEY_HEX,event.pubkey)
            assertTrue(event.tags.contains(listOf("u",request.url)))
            assertTrue(event.tags.contains(listOf("method",request.method)))
            request.body?.let { assertTrue(event.tags.contains(listOf("payload",Sha256Hex.of(it)))) }
            assertFalse("no typed network route",request.url.contains("/v4/"))
            assertNull(request.header(TowerClient.APP_NPUB_HEADER))
            if(deny) return reply(403,jsonObjectOf("code" to "unavailable"))
            val path=URI(request.url).path
            val body=request.body?.let(::parseJsonObjectOrNull)
            if(path.endsWith("/authority")) return reply(body=jsonObjectOf("workspace_id" to w,"revision" to "0",
                "members" to listOf(jsonObjectOf("actor_id" to actor,"npub" to TestKeys.NPUB,"kind" to "human","role" to "owner")) + extraMembers,"groups" to emptyList<Any>(),"group_memberships" to emptyList<Any>()))
            if(path == "/api/v5/workspaces/$w") return reply(body=jsonObjectOf("workspace" to jsonObjectOf("workspace_id" to w,
                "service_npub" to service,"workspace_service_npub" to CoreBackendApi.namespaceIdentity(service,TestKeys.NPUB,w),"workspace_owner_npub" to TestKeys.NPUB,"name" to "Fresh","description" to "")))
            assertEquals("1",request.header(AppDataApi.PROFILE_HEADER))
            if(path.endsWith("/resources/graph")) return reply(body=jsonObjectOf("workspace_id" to w,"app_npub" to app,"access_revision" to access,"resources" to resources.values.toList(),"ancestor_links" to emptyList<Any>()))
            if(path.endsWith("/resources/transaction")) {
                transactionCount++
                val key=body!!.string("client_mutation_id")!!
                val encoded=body.toString()
                receipts[key]?.let { (previous,result) ->
                    if(previous!=encoded) return reply(409,jsonObjectOf("code" to "resource_mutation_reused"))
                    return reply(body=JsonObject(result + ("replayed" to JsonPrimitive(true))))
                }
                if(accessConflict) { accessConflict=false; access="1"; return reply(409,jsonObjectOf("code" to "resource_access_conflict")) }
                if(body.string("expected_access_revision") != access) return reply(409,jsonObjectOf("code" to "resource_access_conflict"))
                if(failRow) return reply(409,jsonObjectOf("code" to "row_conflict"))
                val copy=rows.toMutableMap()
                val results=body.objects("ops")!!.map { op ->
                    if(op.string("kind")!!.startsWith("resource_")) {
                        if(op.string("kind")=="resource_create") resources[op.string("resource_id")!!] = jsonObjectOf("id" to op.string("resource_id"),"parent_resource_id" to op.string("parent_resource_id"))
                        jsonObjectOf("kind" to op.string("kind"))
                    } else {
                        val table=op.string("table")!!; val rowKey=op.string("key")!!;val existing=copy[table to rowKey]
                        val version=op.string("expected_row_version")!!
                        if((existing?.string("row_version") ?: "0")!=version) return reply(409,jsonObjectOf("code" to "row_conflict"))
                        val data=op.obj("data") ?: JsonObject(emptyMap())
                        assertTrue("only current manifest columns",data.keys.all { it in tables.obj(table)!!.obj("columns")!! })
                        if(table=="messages") {
                            val instruction=WireJson.decodeFromString<NostrEvent>(data.string("instruction_event_json")!!)
                            assertTrue(SignatureVerifier.verify(instruction));assertEquals(data.string("body"),instruction.content)
                            for((tag,value) in listOf("workspace_id" to w,"app_npub" to app,"record_id" to rowKey,"channel_id" to op.string("container_id"),"thread_id" to data.string("thread_id")))
                                assertEquals(listOf(listOf(tag,value)),instruction.tags.filter { it.first()==tag })
                            assertTrue("thread inserted before its root",copy.containsKey("threads" to data.string("thread_id")))
                        }
                        val row=JsonObject((existing ?: jsonObjectOf("workspace_id" to w,"id" to rowKey,"created_by_actor_id" to actor,"created_at" to "2026-12-01T00:00:00Z")) + data +
                            jsonObjectOf("container_id" to (existing?.string("container_id") ?: op.string("container_id")),"row_version" to (version.toLong()+1).toString(),"updated_at" to "2026-12-01T00:00:01Z") +
                            if(op.string("kind")=="row_delete") mapOf("deleted_at" to JsonPrimitive("2026-12-01T00:00:01Z")) else emptyMap())
                        copy[table to rowKey]=row
                        jsonObjectOf("table" to table,"key" to rowKey,"row" to row)
                    }
                }
                rows.clear();rows.putAll(copy)
                val result=jsonObjectOf("status" to "committed","client_mutation_id" to key,"results" to results,"replayed" to false)
                receipts[key]=encoded to result
                if(loseReply) {loseReply=false;throw IOException("lost after commit")}
                return reply(body=result)
            }
            if(path.endsWith("/sync")) {
                if(reset) return reply(body=jsonObjectOf("reset_required" to true,"rows" to emptyList<Any>(),"cursor" to null))
                return reply(body=jsonObjectOf("phase" to phase,"rows" to rows.map { (key,row)->jsonObjectOf("logical_table" to key.first,"id" to key.second,"row" to row,"operation" to if(phase=="delta") "upsert" else null) },"cursor" to syncCursor,"has_more" to false))
            }
            val suffix=path.substringAfter("/tables/").split('/')
            val table=suffix[0]
            if(suffix[1]=="rows") {
                val row=rows[table to suffix[2]] ?: return reply(404,jsonObjectOf("code" to "unavailable"))
                return reply(body=jsonObjectOf("row" to if(malformedRow) JsonObject(row + ("workspace_id" to JsonPrimitive(id(999)))) else row))
            }
            if(suffix[1]=="query") {
                val where=body!!.objects("where")!!
                assertTrue("query current manifest columns",where.all { it.string("column")=="container_id" || it.string("column") in tables.obj(table)!!.obj("columns")!! })
                val found=rows.filter { (key,row)->key.first==table && row.string("deleted_at")==null && where.all { f->row.string(f.string("column")!!)==f.string("value") } }.values.sortedBy { it.string("id") }
                val remaining=found.filter { body.string("after")==null || it.string("id")!! > body.string("after")!! }
                val page=if(paged) remaining.take(body["limit"]!!.jsonPrimitive.int) else remaining
                val more=remaining.size>page.size
                return reply(body=jsonObjectOf("rows" to page,"after" to if(badCursor) "repeated" else if(more) page.last().string("id") else null,"has_more" to (more || badCursor)))
            }
            error("Unexpected generic request $request")
        }
    }
    private fun adapter(server:Server,intents:FreshCoreIntentStore=MemoryIntents(),current:suspend()->WorkspaceBoundary?={boundary}, signing:EventSigner=signer):FreshCoreTransport {
        val client=TowerClient(TowerOrigin(boundary.origin),server,signing)
        val backend=CoreBackendApi(client,CoreBackendBoundary(boundary.origin,boundary.signerNpub),service) { CoreBackendBoundary(boundary.origin,boundary.signerNpub) }
        return FreshCoreTransport(client,boundary,backend,schema,current,intents)
    }
    private fun client(adapter:FreshCoreTransport)=TowerClient(TowerOrigin(boundary.origin),adapter,signer)
    private suspend fun send(client:TowerClient,path:String,body:JsonObject,method:String="POST") = client.exchange(method,TowerAPI.base(w)+path,app,body.toString().toByteArray())
    private suspend fun messageInput(request:String=id(10),thread:String?=null):JsonObject {
        val signed=MessageInstructionSignature.sign("Hello",w,channel,thread,signer=signer)
        return jsonObjectOf("body" to "Hello","client_request_id" to request,"thread_id" to thread,"message_signature" to signed.requestObject)
    }
    /** The Inbox agent picker and proposal trust read the local directory; a fresh client fills it from the generic authority. */
    @Test fun freshDirectoryProjectsAuthorityActorIdsIntoAnEmptyLocalStore()=runBlocking {
        val server=Server(); val agent=id(40); val agentNpub=TestKeys.syntheticNpub(0x44)
        server.extraMembers=listOf(jsonObjectOf("actor_id" to agent,"npub" to agentNpub,"kind" to "agent","role" to "agent"))
        val store=LocalStore(Files.createTempDirectory("fresh-directory").toFile())
        assertTrue(store.reader.directoryMembers(w).isEmpty())
        // The same consumer WorkspaceSync.refreshDirectory runs on validation and every refresh.
        store.writer.replaceMembers(w,TowerAPI(client(adapter(server))).members(w,app))
        val directory=store.reader.directoryMembers(w)
        assertEquals(mapOf(actor to TestKeys.NPUB,agent to agentNpub),directory.associate { it.actorId to it.npub })
        assertEquals(listOf(agentNpub),directory.filter { it.kind=="agent" }.map { it.npub })
        assertTrue(server.requests.none { it.url.contains("/v4/") })
        store.close()
    }
    @Test fun bootstrapListsAndCreatesDecodeThroughExistingConsumers()=runBlocking {
        val server=Server();val client=client(adapter(server));val api=TowerAPI(client)
        assertEquals("Fresh",api.workspaces().single().label)
        assertEquals("Scope",api.scopes(w,app).single().name)
        assertEquals("Channel",api.channels(w,scope,app).single().name)
        val req=ScopeChannelRequests.createScope(w,"New scope","Description")
        val created=client.exchange(req.method,req.path,app,req.body!!.toString().toByteArray())
        val newScope=ScopeRecord.parse(parseJsonObject(created.body,"scope").obj("scope")!!)
        val channelReq=ScopeChannelRequests.createChannel(w,newScope.id,"New channel",null,null)
        val channelResponse=client.exchange(channelReq.method,channelReq.path,app,channelReq.body!!.toString().toByteArray())
        assertEquals("New channel",ChannelRecord.parse(parseJsonObject(channelResponse.body,"channel").obj("channel")!!).name)
        val transaction=server.requests.last { it.url.endsWith("/resources/transaction") }
        val placement=parseJsonObject(transaction.body!!,"transaction").objects("ops")!!.first()
        assertEquals(newScope.id,placement.string("parent_resource_id"))
        assertEquals(emptyList<JsonElement>(),placement["inherit_permissions"] as JsonArray)
    }
    @Test fun rootAndReplyAreAtomicSignedAndReadable()=runBlocking {
        val server=Server();val client=client(adapter(server));val api=TowerAPI(client)
        val r=send(client,"/channels/$channel/messages",messageInput())
        assertEquals(200,r.status)
        val message=MessageRecord.parse(parseJsonObject(r.body,"message").obj("message")!!)
        assertEquals(message.id,message.threadSourceId);assertEquals(TestKeys.NPUB,message.senderNpub)
        assertEquals(message.id,api.messagesPage(w,app,channel,cursor=null).messages.single().id)
        assertEquals(message.threadId,api.threads(w,app,channel).items.single().id)
        val reply=send(client,"/channels/$channel/messages",messageInput(id(11),message.threadId))
        val record=MessageRecord.parse(parseJsonObject(reply.body,"message").obj("message")!!)
        assertEquals(message.id,record.threadSourceId)
        assertEquals(2,api.messagesPage(w,app,channel,message.threadId,cursor=null).messages.size)
    }
    @Test fun rootFailureLeavesNoThreadOrMessage()=runBlocking {
        val server=Server();server.failRow=true
        val r=send(client(adapter(server)),"/channels/$channel/messages",messageInput())
        assertEquals(409,r.status);assertTrue(server.rows.keys.none { it.first in setOf("threads","messages") })
    }
    @Test fun durableLostReplyReplaysIdenticalTransactionAcrossStoreAndAdapterRestart()=runBlocking {
        val directory=Files.createTempDirectory("fresh-core-intents-").toFile()
        val server=Server();val input=messageInput();var store:LocalStore?=LocalStore(directory)
        try {
            server.loseReply=true
            try { send(client(adapter(server,FreshCoreSqliteIntentStore(store!!))),"/channels/$channel/messages",input);fail("lost reply") } catch(_:IOException) {}
            val original=server.requests.last { it.url.endsWith("/transaction") }.body!!
            store!!.close();store=LocalStore(directory)
            val r=send(client(adapter(server,FreshCoreSqliteIntentStore(store!!))),"/channels/$channel/messages",input)
            assertEquals(200,r.status);assertTrue(parseJsonObject(r.body,"receipt").bool("replayed")!!)
            assertArrayEquals(original,server.requests.last { it.url.endsWith("/transaction") }.body)
            assertEquals(1,server.rows.keys.count { it.first=="messages" })
        } finally { store?.close();directory.deleteRecursively() }
    }
    @Test fun accessConflictRefreshesOnlyAccessPinAndKeepsSignedBytes()=runBlocking {
        val server=Server();server.accessConflict=true
        assertEquals(200,send(client(adapter(server)),"/channels/$channel/messages",messageInput()).status)
        val bodies=server.requests.filter { it.url.endsWith("/transaction") }.map { parseJsonObject(it.body!!,"transaction") }
        assertEquals(2,bodies.size);assertEquals("0",bodies[0].string("expected_access_revision"));assertEquals("1",bodies[1].string("expected_access_revision"))
        assertEquals(bodies[0]["ops"],bodies[1]["ops"]);assertEquals(bodies[0]["client_mutation_id"],bodies[1]["client_mutation_id"])
    }
    @Test fun taskCrudAssignmentAndCommentsUseActualSchemaColumns()=runBlocking {
        val server=Server();val client=client(adapter(server));val api=TowerAPI(client)
        val r=send(client,"/channels/$channel/tasks",jsonObjectOf("client_request_id" to id(20),"title" to "Task","state" to "new","priority" to "sand","assigned_to_npub" to TestKeys.NPUB))
        val task=TaskRecord.parse(parseJsonObject(r.body,"task").obj("task")!!)
        assertEquals(TestKeys.NPUB,task.assignedToNpub);assertEquals(task.id,api.channelTasks(w,app,channel).single().id)
        val update=send(client,"/tasks/${task.id}",jsonObjectOf("title" to "Changed","row_version" to 1),"PATCH")
        assertEquals("Changed",TaskRecord.parse(parseJsonObject(update.body,"task").obj("task")!!).title)
        assertEquals(409,send(client,"/tasks/${task.id}",jsonObjectOf("title" to "Stale","row_version" to 1),"PATCH").status)
        val comment=send(client,"/tasks/${task.id}/comments",jsonObjectOf("body" to "Comment","metadata" to jsonObjectOf("client_record_id" to id(21))))
        assertEquals(id(21),CommentRecord.parse(parseJsonObject(comment.body,"comment").obj("comment")!!,CommentRecord.Parent.TASK).clientRecordId)
        assertEquals("Comment",api.taskComments(w,app,task.id).single().body)
        val deleted=send(client,"/tasks/${task.id}",jsonObjectOf("row_version" to 2),"DELETE")
        assertEquals("deleted",parseJsonObject(deleted.body,"task").obj("task")!!.string("record_state"))
    }
    @Test fun snapshotAndDeltaExposeExistingCodecShapesAndOpaqueCursor()=runBlocking {
        val server=Server();val adapter=adapter(server)
        val page=adapter.syncPage()
        assertEquals("snapshot",page.phase);assertEquals("fixture-cursor",page.cursor)
        assertEquals(scope,ScopeRecord.parse(page.rows.first { it.table=="scopes" }.record).id)
        assertEquals(channel,ChannelRecord.parse(page.rows.first { it.table=="channels" }.record).id)
        server.phase="delta";server.syncCursor="next-cursor"
        val next=adapter.syncPage(page.cursor)
        assertEquals("delta",next.phase);assertEquals("next-cursor",next.cursor)
        assertEquals(page.cursor,parseJsonObject(server.requests.last { it.url.endsWith("/sync") }.body!!,"sync").string("cursor"))
        server.reset=true
        try { adapter.syncPage(next.cursor);fail("reset required") } catch(e:TowerError.Http) { assertEquals("reset_required",e.code) }
    }
    @Test fun deniedAndUnsupportedNeverEscapeToTypedBackend()=runBlocking {
        val server=Server();val client=client(adapter(server))
        assertEquals(501,send(client,"/channels/$channel/docs",jsonObjectOf("title" to "unsupported")).status)
        assertTrue(server.requests.isEmpty())
        server.deny=true
        assertEquals(403,send(client,"/channels/$channel/tasks",jsonObjectOf("client_request_id" to id(25),"title" to "Denied")).status)
        assertEquals(0,server.transactionCount)
    }
    @Test fun invalidIncomingSignatureAndForeignRowsAreRefused()=runBlocking {
        val server=Server();val client=client(adapter(server))
        val input=JsonObject(messageInput() + ("body" to JsonPrimitive("Tampered")))
        try { send(client,"/channels/$channel/messages",input);fail("signature") } catch(_:TowerError.Malformed) {}
        assertEquals(0,server.transactionCount)
        server.malformedRow=true
        try { TowerAPI(client).client.request(path=TowerAPI.base(w)+"/channels/$channel",appNpub=app);fail("foreign row") } catch(_:TowerError.Malformed) {}
    }
    @Test fun boundaryChangeDuringSigningPreventsDispatchAndForeignNamespaceIsRefused()=runBlocking {
        val server=Server();var current:WorkspaceBoundary?=boundary
        val switching=EventSigner { template->signer.sign(template).also { current=boundary.copy(appNpub=TestKeys.syntheticNpub(0x44)) } }
        val adapter=adapter(server,current={current},signing=switching)
        try { adapter.send(HttpRequest("GET",boundary.origin+TowerAPI.base(w)+"/scopes"));fail("boundary") } catch(_:TowerError.Malformed) {}
        assertTrue(server.requests.isEmpty())
        val normal=adapter(server)
        for(url in listOf("https://foreign.example"+TowerAPI.base(w)+"/scopes",boundary.origin+TowerAPI.base(id(99))+"/scopes")) {
            try { normal.send(HttpRequest("GET",url));fail("foreign URL") } catch(_:TowerError.UnsafePath) {}
        }
        try { normal.send(HttpRequest("GET",boundary.origin+TowerAPI.base(w)+"/scopes",mapOf(TowerClient.APP_NPUB_HEADER to TestKeys.syntheticNpub(0x44))));fail("foreign app") } catch(_:TowerError.UnsafePath) {}
    }
    @Test fun cancellationIsPropagatedAndNoTransactionIsSent()=runBlocking {
        val server=Server();val pause=CompletableDeferred<Unit>();server.pause=pause
        val started=CompletableDeferred<Unit>();server.onRequest={started.complete(Unit)}
        val job=launch { send(client(adapter(server)),"/channels/$channel/messages",messageInput()) }
        started.await();job.cancelAndJoin();assertTrue(job.isCancelled);assertEquals(0,server.transactionCount)
    }
    @Test fun lostIntentCasCannotSendUnpersistedSignedMessage()=runBlocking {
        val server=Server();val intents=MemoryIntents();intents.reject=true
        try { send(client(adapter(server,intents)),"/channels/$channel/messages",messageInput());fail("CAS") } catch(_:TowerError.Malformed) {}
        assertEquals(0,server.transactionCount)
    }
    @Test fun actualOutboxPayloadAcknowledgesAndMaterializesIntoExistingLocalStore()=runBlocking {
        val directory=Files.createTempDirectory("fresh-core-records-").toFile()
        try { LocalStore(directory).use { store ->
            val server=Server();val client=client(adapter(server,FreshCoreSqliteIntentStore(store)))
            val connection=ConnectionRecord.create(TowerOrigin(boundary.origin),boundary.signerNpub,null)
            store.writer.saveConnection(connection)
            val target=ChatTarget(connection.id,w,channel,null)
            store.writer.enqueueSend(target,boundary.origin,boundary.signerNpub,app,"Hello",emptyList(),id=id(51))
            val item=store.reader.outbox(target).single()
            val bytes=OutboxRequest.build(item,signer)
            val r=client.exchange("POST",TowerAPI.base(w)+"/channels/$channel/messages",app,bytes)
            assertEquals(200,r.status)
            val ack=OutboxSender.acknowledgement(r.body,item)!!
            assertNotNull(ack.second)
            store.writer.upsertMessages(listOf(ack.first));store.writer.upsertThreads(w,listOf(ack.second!!))
            assertEquals("Hello",store.reader.message(w,ack.first.id)!!.body)
            assertEquals(id(51),store.reader.message(w,ack.first.id)!!.clientRequestId)
            val page=adapter(server).syncPage()
            val message=MessageRecord.parse(page.rows.first { it.table=="messages" }.record)
            store.writer.upsertMessages(listOf(message))
            assertEquals(ack.first.id,store.reader.message(w,message.id)!!.id)
        } } finally { directory.deleteRecursively() }
    }
    @Test fun scopedPaginationSkipsEmptyNativePagesWithoutInventingCursors()=runBlocking {
        val server=Server();server.paged=true
        server.resources[scope]=jsonObjectOf("id" to scope,"parent_resource_id" to null)
        val otherScope=id(100);server.resources[otherScope]=jsonObjectOf("id" to otherScope,"parent_resource_id" to null)
        server.resources[channel]=jsonObjectOf("id" to channel,"parent_resource_id" to otherScope)
        val wanted=id(103);server.seed("channels",wanted,jsonObjectOf("name" to "Wanted"))
        server.resources[wanted]=jsonObjectOf("id" to wanted,"parent_resource_id" to scope)
        val client=client(adapter(server))
        val bytes=client.request(path=TowerAPI.base(w)+"/scopes/$scope/channels",appNpub=app,query=listOf("limit" to "1"))
        val result=parseJsonObject(bytes,"channels")
        assertEquals(wanted,result.objects("channels")!!.single().string("id"));assertNull(result.string("next_cursor"))
        val queries=server.requests.filter { it.url.endsWith("/tables/channels/query") }.map { parseJsonObject(it.body!!,"query") }
        assertEquals(2,queries.size);assertEquals(channel,queries[1].string("after"))
    }
    @Test fun repeatedNativeCursorFailsExplicitlyInsteadOfDroppingChannels()=runBlocking {
        val server=Server();server.paged=true;server.badCursor=true
        server.resources[channel]=jsonObjectOf("id" to channel,"parent_resource_id" to id(999))
        try { TowerAPI(client(adapter(server))).channels(w,scope,app);fail("cursor") } catch(_:TowerError.Malformed) {}
    }
    @Test fun initialGroupGrantUsesCanonicalIdAndContributeAuthority()=runBlocking {
        val server=Server();val client=client(adapter(server))
        val input=jsonObjectOf("name" to "Shared","kind" to "channel","grants" to listOf(jsonObjectOf("principal_type" to "group","principal_id" to id(70),"access_level" to "contribute")))
        assertEquals(200,send(client,"/scopes/$scope/channels",input).status)
        val transaction=parseJsonObject(server.requests.last { it.url.endsWith("/transaction") }.body!!,"transaction")
        val grant=transaction.objects("ops")!!.last().objects("grants")!!.single()
        assertEquals(id(70),grant.string("principal_id"));assertEquals("group",grant.string("principal_type"));assertTrue(grant.bool("read")!!);assertTrue(grant.bool("write")!!);assertFalse(grant.bool("manage")!!)
    }
    @Test fun durableIntentStorageIsIsolatedAcrossEveryBoundaryField()=runBlocking {
        val directory=Files.createTempDirectory("fresh-core-boundaries-").toFile()
        try { LocalStore(directory).use { store ->
            val intents=FreshCoreSqliteIntentStore(store)
            assertTrue(intents.compareAndSet(boundary,"same",null,"private"))
            for(other in listOf(boundary.copy(origin="https://other.example"),boundary.copy(workspaceId=id(80)),boundary.copy(appNpub=TestKeys.syntheticNpub(0x55)),boundary.copy(signerNpub=TestKeys.syntheticNpub(0x66)))) {
                assertNull(intents.load(other,"same"));assertTrue(intents.compareAndSet(other,"same",null,"other"))
            }
            assertEquals("private",intents.load(boundary,"same"))
        } } finally { directory.deleteRecursively() }
    }

    @Test fun unsupportedMessageRoutingAndMissingCommentSourceNeverDispatch()=runBlocking {
        val server=Server();val client=client(adapter(server))
        val input=JsonObject(messageInput() + ("metadata" to jsonObjectOf("agent_direct_recipient_npub" to TestKeys.NPUB)))
        assertEquals(501,send(client,"/channels/$channel/messages",input).status)
        val comment=jsonObjectOf("body" to "Mention","mentions" to listOf(jsonObjectOf("npub" to TestKeys.NPUB)),"metadata" to jsonObjectOf("client_record_id" to id(90)))
        assertEquals(404,send(client,"/tasks/${id(91)}/comments",comment).status)
        assertEquals(0,server.transactionCount)
    }

}
