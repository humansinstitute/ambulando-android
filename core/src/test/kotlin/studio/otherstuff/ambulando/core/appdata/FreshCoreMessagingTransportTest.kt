package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.*
import studio.otherstuff.ambulando.core.sync.DurableWriteContext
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
class FreshCoreMessagingTransportTest {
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
                "members" to listOf(jsonObjectOf("actor_id" to actor,"npub" to TestKeys.NPUB,"kind" to "human","role" to "owner")),"groups" to emptyList<Any>(),"group_memberships" to emptyList<Any>()))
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
                        if(table=="messages" && op.string("kind") != "row_delete") {
                            val instruction=WireJson.decodeFromString<NostrEvent>(data.string("instruction_event_json")!!)
                            assertTrue(SignatureVerifier.verify(instruction));assertEquals(data.string("body"),instruction.content)
                            for((tag,value) in listOf("workspace_id" to w,"app_npub" to app,"record_id" to rowKey,"channel_id" to (op.string("container_id") ?: existing?.string("container_id")),"thread_id" to (data.string("thread_id") ?: existing?.string("thread_id"))))
                                assertEquals(listOf(listOf(tag,value)),instruction.tags.filter { it.first()==tag })
                            assertTrue("thread inserted before its root",copy.containsKey("threads" to (data.string("thread_id") ?: existing?.string("thread_id"))))
                        }
                        val row=JsonObject((existing ?: jsonObjectOf("workspace_id" to w,"id" to rowKey,"created_by_actor_id" to actor,"created_at" to "2026-12-01T00:00:00Z")) + data +
                            jsonObjectOf("container_id" to (existing?.string("container_id") ?: op.string("container_id")),"row_version" to (version.toLong()+1).toString(),"updated_at" to "2026-12-01T00:00:01Z","updated_by_actor_id" to actor) +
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
    private fun adapter(server:Server,intents:FreshCoreIntentStore=MemoryIntents(),current:suspend()->WorkspaceBoundary?={boundary}):FreshCoreMessagingTransport {
        val client=TowerClient(TowerOrigin(boundary.origin),server,signer)
        val backend=CoreBackendApi(client,CoreBackendBoundary(boundary.origin,boundary.signerNpub),service) { CoreBackendBoundary(boundary.origin,boundary.signerNpub) }
        return FreshCoreMessagingTransport(client,boundary,backend,schema,current,intents,FreshCoreTransport(client,boundary,backend,schema,current,intents))
    }
    private fun client(adapter:FreshCoreMessagingTransport)=TowerClient(TowerOrigin(boundary.origin),adapter,signer)
    private suspend fun send(client:TowerClient,path:String,body:JsonObject,method:String="POST") = client.exchange(method,TowerAPI.base(w)+path,app,body.toString().toByteArray())
    private suspend fun input(body:String="Hello",request:String=id(10),thread:String?=null):JsonObject {
        val signed=MessageInstructionSignature.sign(body,w,channel,thread,signer=signer)
        return jsonObjectOf("body" to body,"client_request_id" to request,"message_signature" to signed.requestObject,*listOfNotNull(thread?.let { "thread_id" to it }).toTypedArray())
    }
    private fun value(response:Exchange,key:String):JsonObject { assertEquals(String(response.body),200,response.status); return parseJsonObject(response.body,"test").obj(key)!! }
    @Test fun sendsAtomicSignedRootAndMentionsAndExposesNativeCodec()=runBlocking {
        val server=Server(); val adapter=adapter(server); val client=client(adapter)
        val body="Hello @[Me](mention:person:${TestKeys.NPUB})"
        val data=JsonObject(input(body)+("mentions" to JsonArray(listOf(jsonObjectOf("type" to "person","npub" to TestKeys.NPUB,"label" to "Me")))))
        val sent=value(send(client,"/channels/$channel/messages",data),"message")
        assertEquals(body,MessageRecord.parse(sent).body)
        val message=server.rows["messages" to sent.string("id")]!!
        val mention=server.rows.entries.single {it.key.first=="message_mentions"}.value
        assertEquals(channel,mention.string("container_id"))
        assertEquals(message.string("instruction_event_json")!!.let { WireJson.decodeFromString<NostrEvent>(it).id },FreshCoreMessagingRouting.verifyMention(boundary,message,mention).id)
        assertEquals(1,server.rows.keys.count {it.first=="message_signatures"})
        assertEquals(sent.string("id"),TowerAPI(client).messagesPage(w,app,channel,cursor=null).messages.single().id)
    }
    @Test fun rejectsVisibleOnlyAndStructuredOnlyAndWrongNpub()=runBlocking {
        for((body,mentions) in listOf("@[Me](mention:person:${TestKeys.NPUB})" to emptyList<JsonObject>(),"Hello" to listOf(jsonObjectOf("type" to "person","npub" to TestKeys.NPUB,"label" to "Me")),"@[Other](mention:person:${TestKeys.NPUB})" to listOf(jsonObjectOf("type" to "person","npub" to TestKeys.NPUB,"label" to "Me")))) {
            val server=Server(); val data=JsonObject(input(body)+("mentions" to JsonArray(mentions)))
            assertEquals(422,send(client(adapter(server)),"/channels/$channel/messages",data).status)
            assertEquals(0,server.transactionCount)
        }
    }
    @Test fun authorEditPreservesSignatureHistoryAndStaleDoesNotOverwrite()=runBlocking {
        val server=Server();val client=client(adapter(server));val first=value(send(client,"/channels/$channel/messages",input()),"message")
        val id=first.string("id")!!;val thread=first.string("thread_id")!!
        val signature=MessageInstructionSignature.sign("Edited",w,channel,thread,id,2,signer)
        val data=jsonObjectOf("body" to "Edited","row_version" to 1,"mentions" to emptyList<Any>(),"message_signature" to signature.requestObject)
        val edit=value(send(client,"/messages/$id",data,"PATCH"),"message")
        assertEquals("Edited",edit.string("body"));assertEquals(2,server.rows.keys.count {it.first=="message_signatures"})
        assertEquals(200,send(client,"/messages/$id",data,"PATCH").status) // exact replay
        val otherSignature=MessageInstructionSignature.sign("Stale",w,channel,thread,id,2,signer)
        assertEquals(409,send(client,"/messages/$id",JsonObject(data+mapOf("body" to JsonPrimitive("Stale"),"message_signature" to otherSignature.requestObject)),"PATCH").status)
        assertEquals("Edited",server.rows["messages" to id]!!.string("body"))
    }
    @Test fun foreignAuthorCannotEditOrDelete()=runBlocking {
        val server=Server(); val client=client(adapter(server));val first=value(send(client,"/channels/$channel/messages",input()),"message")
        val id=first.string("id")!!;server.rows["messages" to id]=JsonObject(server.rows["messages" to id]!!+("created_by_actor_id" to JsonPrimitive(id(998))))
        val signature=MessageInstructionSignature.sign("Edited",w,channel,first.string("thread_id"),id,2,signer)
        assertEquals(403,send(client,"/messages/$id",jsonObjectOf("body" to "Edited","row_version" to 1,"message_signature" to signature.requestObject),"PATCH").status)
        assertEquals(403,client.exchange("DELETE",TowerAPI.base(w)+"/messages/$id",app,null,listOf("row_version" to "1")).status)
    }
    @Test fun deleteUsesOriginalProofAndReturnsDeletedNativeRow()=runBlocking {
        val server=Server();val client=client(adapter(server));val first=value(send(client,"/channels/$channel/messages",input()),"message")
        val id=first.string("id")!!
        val erased=value(client.exchange("DELETE",TowerAPI.base(w)+"/messages/$id",app,null,listOf("row_version" to "1")),"message")
        assertTrue(MessageRecord.parse(erased).deleted)
        assertEquals(first.string("instruction_event_json"),erased.string("instruction_event_json"))
    }
    @Test fun reactionUsesActorUniquenessAndCurrentTarget()=runBlocking { withContext(DurableWriteContext(boundary,id(555))) {
        val server=Server();val client=client(adapter(server));val first=value(send(client,"/channels/$channel/messages",input()),"message")
        val id=first.string("id")!!;val payload=jsonObjectOf("target_type" to "message","target_id" to id,"emoji" to "thumbs_up")
        val reaction=value(send(client,"/reactions",payload),"reaction")
        assertEquals(TestKeys.NPUB,ReactionRecord.parse(reaction).reactorNpub)
        assertEquals(200,send(client,"/reactions",payload).status)
        assertEquals(1,TowerAPI(client).reactions(w,app,"message",id).size)
        assertEquals(200,client.exchange("DELETE",TowerAPI.base(w)+"/reactions/${reaction.string("id")}",app,null).status)
        server.deny=true
        assertEquals(403,send(client,"/reactions",payload).status)
    } }
    @Test fun exactUnknownOutcomeSurvivesRealSqliteReopen()=runBlocking {
        val directory=Files.createTempDirectory("fresh-messaging-reopen").toFile(); var store=LocalStore(directory)
        try {
            val server=Server();val original=input();var client=client(adapter(server,FreshCoreSqliteIntentStore(store)))
            server.loseReply=true
            try {send(client,"/channels/$channel/messages",original);fail("lost")} catch(_:IOException) {}
            val frozen=server.requests.last {it.url.endsWith("/resources/transaction")}.body
            store.close();store=LocalStore(directory);client=client(adapter(server,FreshCoreSqliteIntentStore(store)))
            assertEquals(200,send(client,"/channels/$channel/messages",original).status)
            assertArrayEquals(frozen,server.requests.last {it.url.endsWith("/resources/transaction")}.body)
            assertEquals(1,server.rows.keys.count {it.first=="messages"})
        } finally {store.close();directory.deleteRecursively()}
    }
    @Test fun boundaryChangeDuringNetworkRejectsLateResponse()=runBlocking {
        val server=Server();var current:WorkspaceBoundary?=boundary;val adapter=adapter(server,current={current})
        server.onRequest={current=boundary.copy(workspaceId=id(999))}
        try {send(client(adapter),"/channels/$channel/messages",input());fail("boundary")} catch(_:TowerError.Malformed) {}
        assertEquals(0,server.transactionCount)
    }
    @Test fun foreignRowsAndRepeatedCursorAreRefused()=runBlocking {
        val server=Server();val adapter=adapter(server);server.malformedRow=true
        try {adapter.messaging.row("channels",channel);fail("foreign")} catch(_:TowerError.Malformed) {}
        server.malformedRow=false;server.badCursor=true
        try {adapter.messaging.rows("channels");fail("cursor")} catch(_:TowerError.Malformed) {}
    }
    @Test fun accessConflictRebasesOnceButKeepsOpsAndProof()=runBlocking {
        val server=Server();server.accessConflict=true
        assertEquals(200,send(client(adapter(server)),"/channels/$channel/messages",input()).status)
        val bodies=server.requests.filter {it.url.endsWith("/resources/transaction")}.map {parseJsonObject(it.body!!,"test")}
        assertEquals(2,bodies.size);assertEquals(bodies[0]["ops"],bodies[1]["ops"]);assertEquals(bodies[0]["client_mutation_id"],bodies[1]["client_mutation_id"])
    }
    @Test fun routingRejectsForeignAuthorAndStaleMentionEvent()=runBlocking {
        val server=Server();val adapter=adapter(server);val body="@[Me](mention:person:${TestKeys.NPUB})"
        val data=JsonObject(input(body)+("mentions" to JsonArray(listOf(jsonObjectOf("type" to "person","npub" to TestKeys.NPUB,"label" to "Me")))))
        send(client(adapter),"/channels/$channel/messages",data)
        val message=server.rows.entries.single {it.key.first=="messages"}.value
        val mention=server.rows.entries.single {it.key.first=="message_mentions"}.value
        for(changed in listOf(JsonObject(mention+("created_by_actor_id" to JsonPrimitive(id(999)))),JsonObject(mention+("metadata_json" to JsonPrimitive("{}"))))) {
            try {FreshCoreMessagingRouting.verifyMention(boundary,message,changed);fail("routing evidence")} catch(_:TowerError.Malformed) {}
        }
    }
    @Test fun privateUploadRequiresExplicitContextAndCurrentSchema()=runBlocking {
        val server=Server();val client=client(adapter(server))
        val data=jsonObjectOf("content_type" to "text/plain","size_bytes" to 1,"file_name" to "x.txt","sha256_hex" to Sha256Hex.of("x"),"is_public" to false)
        assertEquals(501,send(client,"/storage/prepare",data).status)
        assertEquals(0,server.transactionCount)
    }
    @Test fun canonicalDmHasNoInheritedReadersAndExactParticipants()=runBlocking {
        val server=Server();val client=client(adapter(server))
        val data=jsonObjectOf("name" to "Me","kind" to "dm","participant_npubs" to listOf(TestKeys.NPUB))
        val channelRow=value(send(client,"/scopes/$scope/channels",data),"channel")
        assertEquals(listOf(TestKeys.NPUB),channelRow.strings("participant_npubs"))
        val ops=server.requests.last {it.url.endsWith("/resources/transaction")}.body!!.let {parseJsonObject(it,"test").objects("ops")!!}
        assertEquals(JsonArray(emptyList()),ops.first()["inherit_permissions"])
        assertEquals(1,ops.single {it.string("kind")=="resource_grants"}.objects("grants")!!.size)
        assertEquals(1,server.rows.keys.count {it.first=="channel_participants"})
    }
    @Test fun branchPersistsCanonicalAdoptionAndReadsInheritedMessage()=runBlocking {
        val server=Server();val adapter=adapter(server);val client=client(adapter)
        val first=value(send(client,"/channels/$channel/messages",input()),"message")
        val branched=value(send(client,"/channels/$channel/threads/${first.string("thread_id")}/branches",jsonObjectOf("branch_point_message_id" to first.string("id"),"client_request_id" to id(321))),"thread")
        assertEquals(first.string("thread_id"),branched.string("parent_thread_id"))
        assertEquals(1,server.rows.keys.count {it.first=="thread_adoptions"})
        assertEquals(first.string("id"),TowerAPI(client).messagesPage(w,app,channel,branched.string("id"),null,effectiveTranscript=true).messages.single().id)
    }
    @Test fun messagePagesHaveBoundCursorAndNoLoss()=runBlocking {
        val server=Server();val client=client(adapter(server));val api=TowerAPI(client)
        repeat(3) { assertEquals(200,send(client,"/channels/$channel/messages",input(request=id(700+it))).status) }
        val one=api.messagesPage(w,app,channel,cursor=null,limit=2)
        assertEquals(2,one.messages.size);assertNotNull(one.nextCursor)
        val two=api.messagesPage(w,app,channel,cursor=one.nextCursor,limit=2)
        assertEquals(1,two.messages.size);assertNull(two.nextCursor)
        assertEquals(3,(one.messages+two.messages).map {it.id}.toSet().size)
        server.access="9"
        try {api.messagesPage(w,app,channel,cursor=one.nextCursor,limit=2);fail("access changed")}catch(e:TowerError.Http){assertEquals(409,e.status)}
    }
    @Test fun routingRejectsForeignUpdaterWithOtherwiseExactEvidence()=runBlocking {
        val server=Server();val adapter=adapter(server);val body="@[Me](mention:person:${TestKeys.NPUB})"
        send(client(adapter),"/channels/$channel/messages",JsonObject(input(body)+("mentions" to JsonArray(listOf(jsonObjectOf("type" to "person","npub" to TestKeys.NPUB,"label" to "Me"))))))
        val message=server.rows.entries.single {it.key.first=="messages"}.value
        val mention=server.rows.entries.single {it.key.first=="message_mentions"}.value
        try {FreshCoreMessagingRouting.verifyMention(boundary,message,JsonObject(mention+("updated_by_actor_id" to JsonPrimitive(id(999)))));fail("foreign updater")}catch(_:TowerError.Malformed){}
    }
    @Test fun pureJournalProjectionDoesNotFetchAndPreservesNativeAliases() {
        val authority=CoreAuthoritySnapshot(w,"1",listOf(CoreAuthorityMember(actor,TestKeys.NPUB,"human","owner")),emptyList(),emptyList())
        val graph=jsonObjectOf("workspace_id" to w,"app_npub" to app,"resources" to listOf(jsonObjectOf("id" to channel,"parent_resource_id" to scope)))
        val projection=FreshCoreMessagingProjection(boundary,authority,graph)
        val row=jsonObjectOf("id" to id(999),"workspace_id" to w,"container_id" to channel,"created_by_actor_id" to actor,"metadata_json" to "{}","target_id" to id(998),"reaction" to "thumbs_up")
        val reaction=ReactionRecord.parse(projection.project("reactions",row))
        assertEquals(TestKeys.NPUB,reaction.reactorNpub);assertEquals("thumbs_up",reaction.emoji)
        try {projection.project("messages",JsonObject(row+("workspace_id" to JsonPrimitive(id(888)))));fail("foreign")}catch(_:TowerError.Malformed){}
    }
    @Test fun reactionWithoutDurableQueueContextFailsExplicitly()=runBlocking {
        val server=Server();val client=client(adapter(server))
        assertEquals(422,send(client,"/reactions",jsonObjectOf("target_type" to "message","target_id" to id(900),"emoji" to "thumbs_up")).status)
        assertEquals(0,server.transactionCount)
    }

    @Test fun composedNormalMetadataFoldersAndContextUseGenericRecords()=runBlocking {
        val server=Server()
        for(id in listOf(scope,channel)) server.resources[id]=JsonObject(server.resources.getValue(id)+jsonObjectOf("effective_permissions" to jsonObjectOf("read" to true,"write" to true,"manage" to true)))
        val raw=TowerClient(TowerOrigin(boundary.origin),server,signer)
        val backend=CoreBackendApi(raw,CoreBackendBoundary(boundary.origin,boundary.signerNpub),service) {CoreBackendBoundary(boundary.origin,boundary.signerNpub)}
        val composition=FreshCoreComposition(raw,boundary,backend,schema,{boundary},MemoryIntents())
        val native=TowerClient(TowerOrigin(boundary.origin),composition.transport,signer)
        val renamed=value(send(native,"/channels/$channel",jsonObjectOf("name" to "Renamed"),"PATCH"),"channel")
        assertEquals(channel,renamed.string("id"));assertEquals("Renamed",renamed.string("name"))
        val folder=value(send(native,"/channels/$channel/file-folders",jsonObjectOf("title" to "Folder","client_request_id" to id(701))),"folder")
        val folderId=folder.string("id")!!
        val child=value(send(native,"/channels/$channel/file-folders",jsonObjectOf("title" to "Child","parent_folder_id" to folderId,"client_request_id" to id(702))),"folder")
        assertEquals(422,send(native,"/file-folders/$folderId",jsonObjectOf("parent_folder_id" to child.string("id")),"PATCH").status)
        assertEquals(409,send(native,"/file-folders/$folderId",JsonObject(emptyMap()),"DELETE").status)
        val component=value(send(native,"/scopes/$scope/context/components",jsonObjectOf("title" to "Plan","sort_order" to 0,"client_request_id" to id(703))),"component")
        val componentId=component.string("id")!!
        assertEquals(scope,component.string("scope_id"))
        assertEquals(422,send(native,"/scopes/$scope/context/components/$componentId",jsonObjectOf("parent_id" to componentId),"PATCH").status)
        val task=id(704);server.seed("tasks",task,jsonObjectOf("title" to "Target","state" to "ready","priority" to "sand"))
        val reference=value(send(native,"/scopes/$scope/context/components/$componentId/references",jsonObjectOf("target_type" to "task","target" to jsonObjectOf("record_id" to task),"client_request_id" to id(705))),"reference")
        assertEquals(task,reference.obj("target")!!.string("record_id"));assertEquals("available",reference.obj("resolution")!!.string("status"))
        val read=native.exchange("GET",TowerAPI.base(w)+"/scopes/$scope/context/components",app,null)
        assertEquals(200,read.status)
        assertEquals(componentId,parseJsonObject(read.body,"components").objects("components")!!.single().string("id"))
        server.resources[channel]=JsonObject(server.resources.getValue(channel)+jsonObjectOf("effective_permissions" to jsonObjectOf("read" to true,"write" to true,"manage" to false)))
        assertEquals(403,send(native,"/channels/$channel",jsonObjectOf("name" to "Denied"),"PATCH").status)
        assertTrue(server.requests.all {it.url.startsWith(boundary.origin+"/api/v5/")})
    }

}
