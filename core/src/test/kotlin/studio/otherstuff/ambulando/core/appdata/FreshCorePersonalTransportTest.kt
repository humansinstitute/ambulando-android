package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.*
import studio.otherstuff.ambulando.core.surfaces.*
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
class FreshCorePersonalTransportTest {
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
        var workspaceGrantCapability = true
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
            if(path.endsWith("/capabilities")) return reply(body=jsonObjectOf("contract" to "nstack-core-capabilities-v1","workspace_id" to w,"ready" to true,
                "features" to if(workspaceGrantCapability) listOf(jsonObjectOf("id" to "app-resource-workspace-principal.v1","version" to 1,"ready" to true)) else emptyList<Any>(),
                "limits" to jsonObjectOf("app_tables" to 100,"resource_count" to 1000,"resource_grants" to 256,"atomic_rows" to 100,"object_bytes" to 8388608),"resource_inheritance" to true,"private_content_encryption" to false))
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
    private fun adapter(server:Server,intents:FreshCoreIntentStore=MemoryIntents(),current:suspend()->WorkspaceBoundary?={boundary},signing:EventSigner=signer):HttpTransport {
        val raw=TowerClient(TowerOrigin(boundary.origin),server,signing)
        val backend=CoreBackendApi(raw,CoreBackendBoundary(boundary.origin,boundary.signerNpub),service) { CoreBackendBoundary(boundary.origin,boundary.signerNpub) }
        val initial=FreshCoreTransport(raw,boundary,backend,schema,current,intents)
        val task=FreshCoreTaskSurfaceTransport(raw,boundary,backend,schema,current,intents,initial)
        return FreshCorePersonalTransport(raw,boundary,backend,schema,current,intents,task)
    }
    private fun client(adapter:HttpTransport)=TowerClient(TowerOrigin(boundary.origin),adapter,signer)
    private suspend fun send(client:TowerClient,path:String,body:JsonObject,method:String="PUT") = client.exchange(method,TowerAPI.base(w)+path,app,body.toString().toByteArray())
    @Test fun composedStorageRoutesReachDocumentBindingChecksWithoutAnyTypedNetworkFallback()=runBlocking {
        val server=Server();val raw=TowerClient(TowerOrigin(boundary.origin),server,signer)
        val backend=CoreBackendApi(raw,CoreBackendBoundary(boundary.origin,boundary.signerNpub),service){CoreBackendBoundary(boundary.origin,boundary.signerNpub)}
        val composition=FreshCoreComposition(raw,boundary,backend,schema,{boundary},MemoryIntents())
        val native=client(composition.transport)
        val result=native.exchange("GET","/api/v4/storage/${id(99)}",null,null)
        assertEquals(409,result.status)
        assertEquals("fresh_document_object_binding_required",parseJsonObject(result.body,"storage refusal").string("code"))
        assertTrue("Only a generic authorized attachment metadata lookup may precede the local refusal",server.requests.all { java.net.URI(it.url).path.startsWith("/api/v5/") })
        val requestCount=server.requests.size
        val naked=native.exchange("PUT","/api/v4/storage/${id(99)}",null,jsonObjectOf("base64_data" to "YQ==").toString().toByteArray())
        assertEquals(422,naked.status);assertEquals(requestCount,server.requests.size)
        try {native.exchange("GET","/api/v4/storage/${id(99)}/unsupported",null,null);fail("unsupported storage action")}
        catch(_:TowerError.UnsafePath) {}
        assertEquals(requestCount,server.requests.size)
        try {composition.transport.send(HttpRequest("GET","https://foreign.example/api/v4/storage/${id(99)}",emptyMap(),null));fail("foreign storage origin")}
        catch(_:TowerError.UnsafePath) {}
        assertEquals(requestCount,server.requests.size)
    }

    @Test fun nativeCanvasWritesKeepTaskTreeLayoutAndExplicitDynamicWorkspaceGrant()=runBlocking {
        val server=Server();val raw=TowerClient(TowerOrigin(boundary.origin),server,signer)
        val backend=CoreBackendApi(raw,CoreBackendBoundary(boundary.origin,boundary.signerNpub),service){CoreBackendBoundary(boundary.origin,boundary.signerNpub)}
        val canvas=FreshCoreCanvasTransport(raw,boundary,backend,schema,{boundary},MemoryIntents(),adapter(server))
        val signed=client(canvas)
        val edit=CanvasEditor(w,object:CanvasEditBackend {
            override suspend fun requireSigner() {}
            override suspend fun exchange(method:String,path:String,body:ByteArray):Pair<Int,ByteArray> {
                val r=signed.exchange(method,path,app,body);return r.status to r.body
            }
            override suspend fun reloadList() {}
            override suspend fun reloadSnapshot(canvasId:String) {}
            override suspend fun hasStoredSnapshot(canvasId:String)=false
            override suspend fun removeStoredCanvas(canvasId:String) {}
            override suspend fun refreshCanvases() {}
            override suspend fun refreshCanvas(canvasId:String) {}
        })
        server.workspaceGrantCapability=false
        try { edit.createCanvas("Shared tasks");fail("missing capability must refuse") } catch(_:CoreBackendError) {} catch(_:CanvasEditError) {}
        assertTrue(server.rows.keys.none { it.first=="canvases" })
        server.workspaceGrantCapability=true
        val created=edit.createCanvas("Shared tasks")
        val transaction=server.requests.last { URI(it.url).path.endsWith("/resources/transaction") }
        val grants=parseJsonObject(transaction.body!!,"canvas transaction").objects("ops")!!.single { it.string("kind")=="resource_grants" }.objects("grants")!!
        assertEquals(1,grants.size);assertEquals("workspace",grants.single().string("principal_type"));assertEquals(w,grants.single().string("principal_id"));assertEquals(false,grants.single().bool("write"));assertEquals(false,grants.single().bool("manage"))
        edit.addTaskTree(created.id,channel,CanvasLayout(12.0,20.0,400.0,300.0,2))
        val row=server.rows.entries.single { it.key.first=="canvas_elements" }.value
        val saved=parseJsonObject(row.string("metadata_json")!!.toByteArray(),"canvas metadata").obj("layout")!!
        val tree=saved.obj("task_tree")!!
        assertEquals("task_tree",row.string("source_type"));assertEquals(channel,row.string("source_record_id"))
        val naplet=CanvasNaplet(row.string("id")!!,CanvasLayout(12.0,20.0,400.0,300.0,2),"Tasks","task_tree",CanvasNaplet.Content.TaskTree(channel,"Channel",scope,true),1,saved)
        edit.updateLayout(created.id,naplet,CanvasLayout(45.0,60.0,500.0,300.0,3))
        val changed=server.rows["canvas_elements" to naplet.id]!!
        assertEquals(tree,parseJsonObject(changed.string("metadata_json")!!.toByteArray(),"canvas metadata").obj("layout")!!.obj("task_tree"))
        assertEquals(45,changed.obj("geometry")!!["x"]!!.jsonPrimitive.int)
        try {edit.updateLayout(created.id,naplet,naplet.layout);fail("stale version must not overwrite") } catch(error:CanvasEditError.Conflict) {}
        assertEquals("2",server.rows["canvas_elements" to naplet.id]!!.string("row_version"))
    }

    private fun pinInput(mutation:Int=20,version:Int=0,pinned:Boolean=true)=jsonObjectOf("pinned" to pinned,"expected_row_version" to version,"mutation_id" to id(mutation))
    private fun preferenceInput(mutation:Int=30,version:Int=0,value:String="hello")=jsonObjectOf("value" to value,"expected_row_version" to version,"mutation_id" to id(mutation))
    @Test fun pinsUseNativeCodecPriorityFeedAndAtomicOrder()=runBlocking {
        val s=Server();val c=client(adapter(s))
        val r=send(c,"/me/pins/channel/$channel",pinInput())
        assertEquals(String(r.body),200,r.status)
        val api=TowerAPI(c)
        val pin=api.personalPins(w,app).pins.single()
        assertEquals(channel,pin.resourceId);assertEquals(scope,pin.scopeId)
        assertTrue(api.supportsPinOrdering(w,app))
        val order=send(c,"/me/pin-order",jsonObjectOf("resource_type" to "channel","resource_id" to channel,"expected_row_version" to 1,"mutation_id" to id(21)),"POST")
        assertEquals(String(order.body),200,order.status)
        assertEquals(0,api.personalPins(w,app).pins.single().orderPosition)
        assertEquals(409,send(c,"/me/pins/channel/$channel",pinInput(22,0,false)).status)
    }
    @Test fun preferenceRoundTripPreservesTextAndActorIdentity()=runBlocking {
        val s=Server();val c=client(adapter(s));val path="/me/preferences/attention-types.v1"
        assertEquals(JsonNull,parseJsonObject(c.request(path=TowerAPI.base(w)+path,appNpub=app),"pref")["preference"])
        val r=send(c,path,preferenceInput(value="{\"unknown\":42}"))
        assertEquals(String(r.body),200,r.status)
        val row=parseJsonObject(r.body,"pref").obj("preference")!!
        assertEquals(actor,row.string("actor_id"));assertEquals("{\"unknown\":42}",row.string("value"))
        assertEquals(409,send(c,path,preferenceInput(31,0,"stale")).status)
    }
    @Test fun scopeOrderUsesPerScopeRowsAndAtomicGenerationPin()=runBlocking {
        val s=Server();val c=client(adapter(s))
        val body=jsonObjectOf("scope_ids" to listOf(scope),"expected_row_version" to 0,"mutation_id" to id(40))
        val r=send(c,"/me/scope-order",body)
        assertEquals(String(r.body),200,r.status)
        val operations=parseJsonObject(s.requests.last { it.url.endsWith("/transaction") }.body!!,"tx").objects("ops")!!
        assertEquals(setOf("scope_orders","private_preferences"),operations.map { it.string("table") }.toSet())
        val read=parseJsonObject(c.request(path=TowerAPI.base(w)+"/me/scope-order",appNpub=app),"order").obj("scope_order")!!
        assertEquals(listOf(scope),read.strings("scope_ids"));assertEquals("1",read["row_version"]!!.jsonPrimitive.content)
    }
    @Test fun sqliteReopenAfterLostReplyReplaysActualBytes()=runBlocking {
        val dir=Files.createTempDirectory("fresh-personal-sqlite-").toFile();var store=LocalStore(dir);val s=Server()
        try {
            s.loseReply=true
            try { send(client(adapter(s,FreshCoreSqliteIntentStore(store))),"/me/pins/channel/$channel",pinInput());fail("reply lost") } catch(_:IOException) {}
            val original=s.requests.last { it.url.endsWith("/transaction") }.body
            store.close();store=LocalStore(dir)
            assertEquals(200,send(client(adapter(s,FreshCoreSqliteIntentStore(store))),"/me/pins/channel/$channel",pinInput()).status)
            assertArrayEquals(original,s.requests.last { it.url.endsWith("/transaction") }.body)
            val other=boundary.copy(signerNpub=service)
            val intents=FreshCoreSqliteIntentStore(store)
            assertNull(intents.load(other,"not-present"))
            assertTrue(intents.compareAndSet(boundary,"identity-test",null,"one"));assertNull(intents.load(other,"identity-test"))
        } finally {store.close();dir.deleteRecursively()}
    }
    @Test fun foreignPrivateRowAndSigningBoundaryChangeNeverWrite()=runBlocking {
        val s=Server();s.seed("private_preferences",id(60),jsonObjectOf("preference_key" to "key","value_text" to "foreign"))
        s.rows["private_preferences" to id(60)]=JsonObject(s.rows["private_preferences" to id(60)]!! + ("created_by_actor_id" to JsonPrimitive(id(99))))
        try { client(adapter(s)).request(path=TowerAPI.base(w)+"/me/preferences/key",appNpub=app);fail("foreign actor") } catch(_:TowerError.Malformed) {}
        var current=boundary
        val signing=EventSigner { signer.sign(it).also { current=boundary.copy(workspaceId=id(99)) } }
        val before=s.requests.size
        try { send(client(adapter(s,current={current},signing=signing)),"/me/pins/channel/$channel",pinInput());fail("boundary") } catch(_:TowerError.Malformed) {}
        assertEquals(before,s.requests.size);assertEquals(0,s.transactionCount)
    }
    @Test fun accessPinRetryChangesOnlyRevisionAndDenialIsExplicit()=runBlocking {
        val s=Server();s.accessConflict=true;val c=client(adapter(s))
        assertEquals(200,send(c,"/me/preferences/key",preferenceInput()).status)
        val tx=s.requests.filter { it.url.endsWith("/transaction") }.map { parseJsonObject(it.body!!,"tx") }
        assertEquals(2,tx.size);assertEquals(tx[0]["ops"],tx[1]["ops"])
        s.deny=true;assertEquals(403,send(c,"/me/preferences/key",preferenceInput(31,1)).status)
    }
    @Test fun feedSourceAndFlagsRoundTripWithCasAndWappRefusal()=runBlocking {
        val s=Server();val c=client(adapter(s))
        val body=jsonObjectOf("mutation_id" to id(70),"expected_row_version" to 0,"source" to jsonObjectOf("kind" to "public","url" to "https://example.test/feed?b=2&a=1","format" to "rss"),"title" to "Feed")
        val r=send(c,"/feed-subscriptions",body,"POST");assertEquals(String(r.body),200,r.status)
        val sub=parseJsonObject(r.body,"feed").obj("subscription")!!;val subscription=sub.string("id")!!
        assertEquals("active",sub.string("status"));assertEquals(actor,sub.string("reader_actor_id"))
        val flags=jsonObjectOf("mutation_id" to id(71),"expected_row_version" to 0,"item_id" to "opaque/item?x=1","patch" to jsonObjectOf("saved" to true,"read" to true))
        val changed=send(c,"/feed-subscriptions/$subscription/item-states",flags)
        assertEquals(String(changed.body),200,changed.status)
        assertTrue(parseJsonObject(changed.body,"flags").obj("item_state")!!.bool("saved")!!)
        assertEquals(409,send(c,"/feed-subscriptions/$subscription/item-states",JsonObject(flags+("mutation_id" to JsonPrimitive(id(72))))).status)
        val wapp=JsonObject(body+mapOf("mutation_id" to JsonPrimitive(id(73)),"source" to jsonObjectOf("kind" to "wapp")))
        assertEquals(501,send(c,"/feed-subscriptions",wapp,"POST").status)
    }
    @Test fun relationshipsSkipEmptyNativePagesAndPreserveCursor()=runBlocking {
        val s=Server();s.paged=true
        s.seed("tasks",id(80),jsonObjectOf("title" to "Root","state" to "new","priority" to "sand","activity_version" to "2","metadata_json" to "{}"))
        s.seed("tasks",id(81),jsonObjectOf("title" to "Child","state" to "new","priority" to "sand","activity_version" to "1","metadata_json" to jsonObjectOf("parent_task_id" to id(80)).toString()))
        val c=client(adapter(s));val body=c.request(path=TowerAPI.base(w)+"/tasks/${id(80)}/relationships",query=listOf("limit" to "1"),appNpub=app)
        val parsed=studio.otherstuff.ambulando.core.surfaces.TaskTreeService.parseRelationships(parseJsonObject(body,"relationship"),w,id(80),null)
        assertEquals(id(81),parsed.tasks.single().string("id"));assertNull(parsed.next)
        s.badCursor=true
        try { c.request(path=TowerAPI.base(w)+"/tasks/${id(80)}/relationships",query=listOf("limit" to "1"),appNpub=app);fail("cursor") } catch(_:TowerError.Malformed) {}
    }
    @Test fun viewAndDismissalJoinAuthorizedSourceAndNeverInventActivity()=runBlocking {
        val s=Server();s.seed("tasks",id(90),jsonObjectOf("title" to "Task","state" to "new","priority" to "sand","activity_version" to "3"))
        val c=client(adapter(s));val api=TowerAPI(c)
        assertEquals(3L,api.viewStates(w,app).single().activityVersion)
        val mark=send(c,"/resource-view-states/task/${id(90)}",jsonObjectOf("viewed_activity_version" to 2))
        assertEquals(String(mark.body),200,mark.status)
        val state=ViewStateRecord.parse(parseJsonObject(mark.body,"view").obj("state")!!)
        assertEquals(2L,state.viewedActivityVersion);assertNull(state.attentionActivityVersion)
        val dismiss=send(c,"/resource-view-states/task/${id(90)}/inbox",jsonObjectOf("expected_inbox_version" to 0,"dismissed_activity_version" to 3))
        assertEquals(String(dismiss.body),200,dismiss.status)
        assertTrue(ViewStateRecord.parse(parseJsonObject(dismiss.body,"view").obj("state")!!).inboxDismissed)
        assertEquals(409,send(c,"/resource-view-states/task/${id(90)}/inbox",jsonObjectOf("expected_inbox_version" to 0,"unread" to true)).status)
        assertEquals(409,send(c,"/resource-view-states/task/${id(90)}",jsonObjectOf("viewed_activity_version" to 99)).status)
        s.rows.remove("tasks" to id(90))
        assertTrue(api.viewStates(w,app).isEmpty())
        assertEquals(404,send(c,"/resource-view-states/task/${id(90)}",jsonObjectOf("viewed_activity_version" to 3)).status)
    }
    @Test fun unsupportedAndForeignRoutesNeverEscapeAndCancelPropagates()=runBlocking {
        val s=Server();val a=adapter(s);val c=client(a)
        assertEquals(501,send(c,"/resource-view-states/task/${id(90)}",jsonObjectOf("unknown" to true)).status)
        assertTrue(s.requests.isEmpty())
        try {a.send(HttpRequest("GET","https://elsewhere.test"+TowerAPI.base(w)+"/me/scope-order"));fail("origin")}catch(_:TowerError.UnsafePath){}
        val pause=CompletableDeferred<Unit>();s.pause=pause;val started=CompletableDeferred<Unit>();s.onRequest={started.complete(Unit)}
        val job=launch {send(c,"/me/preferences/key",preferenceInput())};started.await();job.cancelAndJoin();assertEquals(0,s.transactionCount)
    }
    @Test fun privateProjectionAcceptsNoContainerAndRejectsForeignActor() {
        val projection=FreshCorePersonalProjection(schema,boundary)
        val row=jsonObjectOf("id" to id(95),"workspace_id" to w,"created_by_actor_id" to actor,"row_version" to "1","preference_key" to "key","value_text" to "value")
        assertEquals("value",projection.project("private_preferences",row,actor).string("value_text"))
        assertNull(projection.project("private_preferences",row,actor).string("container_id"))
        try {projection.project("private_preferences",row,id(96));fail("actor")}catch(_:TowerError.Malformed){}
        assertFalse(projection.supports("tasks"))
    }
    @Test fun queuedTaskPatchAndStateReplayWithoutRefreshingCasAcrossSqliteReopen()=runBlocking {
        val dir=Files.createTempDirectory("fresh-task-retry-").toFile();var store=LocalStore(dir);val s=Server()
        s.seed("tasks",id(97),jsonObjectOf("title" to "Old","state" to "new","priority" to "sand","activity_version" to "0"))
        try {
            for((method,path,body) in listOf(Triple("PATCH","/tasks/${id(97)}",jsonObjectOf("title" to "Changed")),Triple("POST","/tasks/${id(97)}/state",jsonObjectOf("state" to "ready")))) {
                val context=studio.otherstuff.ambulando.core.sync.DurableWriteContext(boundary,newRequestId())
                s.loseReply=true
                try {withContext(context) {send(client(adapter(s,FreshCoreSqliteIntentStore(store))),path,body,method)};fail("lost reply")}catch(_:IOException){}
                val original=s.requests.last {it.url.endsWith("/transaction")}.body
                val version=s.rows["tasks" to id(97)]!!.string("row_version")
                store.close();store=LocalStore(dir)
                val replay=withContext(context) {send(client(adapter(s,FreshCoreSqliteIntentStore(store))),path,body,method)}
                assertEquals(String(replay.body),200,replay.status)
                assertArrayEquals(original,s.requests.last {it.url.endsWith("/transaction")}.body)
                assertEquals(version,s.rows["tasks" to id(97)]!!.string("row_version"))
            }
            val wrong=studio.otherstuff.ambulando.core.sync.DurableWriteContext(boundary.copy(appNpub=service),newRequestId())
            val count=s.requests.size
            try {withContext(wrong) {send(client(adapter(s)),"/tasks/${id(97)}",jsonObjectOf("title" to "wrong"),"PATCH")};fail("boundary")}catch(_:TowerError.Malformed){}
            assertEquals(count,s.requests.size)
        } finally {store.close();dir.deleteRecursively()}
    }
    @Test fun notificationPreferencesPersistWithoutCreatingDeliveryOrItems()=runBlocking {
        val s=Server();val c=client(adapter(s))
        val r=send(c,"/notifications/channel-preferences/$channel",jsonObjectOf("mode" to "mentions_only","expected_row_version" to 0))
        assertEquals(String(r.body),200,r.status)
        val read=parseJsonObject(c.request(path=TowerAPI.base(w)+"/notifications/channel-preferences",appNpub=app),"preferences")
        assertEquals("mentions_only",read.objects("channel_preferences")!!.single().string("mode"))
        assertEquals(409,send(c,"/notifications/channel-preferences/$channel",jsonObjectOf("mode" to "all","expected_row_version" to 0)).status)
        val context=studio.otherstuff.ambulando.core.sync.DurableWriteContext(boundary,newRequestId())
        val global=withContext(context) {send(c,"/notifications/preferences",jsonObjectOf("mentions_enabled" to false),"PATCH")}
        assertEquals(String(global.body),200,global.status)
        assertFalse(parseJsonObject(global.body,"preferences").obj("preferences")!!.bool("mentions_enabled")!!)
        assertTrue(s.rows.keys.none { it.first.contains("notification_item") || it.first.contains("invocation") })
        assertEquals(501,send(c,"/notifications/items",jsonObjectOf(),"POST").status)
    }
    @Test fun scopeOrderOmissionAndRestoreKeepCanonicalRowIdentity()=runBlocking {
        val server=Server();val c=client(adapter(server))
        suspend fun order(ids:List<String>,version:Int,mutation:Int)=send(c,"/me/scope-order",jsonObjectOf("scope_ids" to ids,"expected_row_version" to version,"mutation_id" to id(mutation)))
        assertEquals(200,order(listOf(scope),0,101).status)
        val original=server.rows.filterKeys {it.first=="scope_orders"}.values.single().string("id")
        assertEquals(200,order(emptyList(),1,102).status)
        val hidden=parseJsonObject(c.request(path=TowerAPI.base(w)+"/me/scope-order",appNpub=app),"order").obj("scope_order")!!
        assertTrue(hidden.strings("scope_ids")!!.isEmpty())
        assertEquals(200,order(listOf(scope),2,103).status)
        assertEquals(original,server.rows.filterKeys {it.first=="scope_orders"}.values.single().string("id"))
    }
}
