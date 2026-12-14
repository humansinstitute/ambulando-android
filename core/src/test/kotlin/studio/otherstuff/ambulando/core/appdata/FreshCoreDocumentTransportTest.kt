package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.support.decodeAuthorization
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.surfaces.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.net.URI

class FreshCoreDocumentTransportTest {
    private fun id(n: Int) = "00000000-0000-4000-8000-%012d".format(n)
    private val workspace=id(1);private val channel=id(2);private val scope=id(3);private val actor=id(4)
    private val app=TestKeys.syntheticNpub(0x33);private val service=TestKeys.syntheticNpub(0x22)
    private val boundary=WorkspaceBoundary("https://fresh.example",TestKeys.NPUB,app,workspace)
    private val signer=EventSigner { NostrKeys.sign(it,Hex.decode(TestKeys.SECRET_HEX)!!) }
    private val schema=javaClass.getResource("/app-schema/ambulando-core-v1.json")!!.readText()
    private class Intents:FreshCoreIntentStore {
        val values=mutableMapOf<String,String>()
        override suspend fun load(boundary:WorkspaceBoundary,key:String)=values[boundary.id+key]
        override suspend fun compareAndSet(boundary:WorkspaceBoundary,key:String,expected:String?,replacement:String):Boolean = synchronized(values) {
            if(values[boundary.id+key]!=expected) false else {values[boundary.id+key]=replacement;true}
        }
    }
    private inner class Server:HttpTransport {
        val requests=java.util.Collections.synchronizedList(mutableListOf<HttpRequest>());val rows=mutableMapOf<Pair<String,String>,JsonObject>()
        val objects=java.util.concurrent.ConcurrentHashMap<String,ByteArray>();val prepared=java.util.concurrent.ConcurrentHashMap<String,JsonObject>()
        val sequence=java.util.concurrent.atomic.AtomicInteger(100)
        val sessions=mutableMapOf<String,JsonObject>();var expired=false
        var access="0"
        var deny=false;var corrupt=false;var badBoundary=false;var repeated=false;var pageCount=0
        fun seed(table:String,key:String,data:JsonObject) {rows[table to key]=JsonObject(data+jsonObjectOf("id" to key,"workspace_id" to workspace,"container_id" to channel,"row_version" to "1","created_by_actor_id" to actor))}
        private fun response(body:JsonObject,status:Int=200)=HttpResponse(status,body.toString().toByteArray())
        override suspend fun send(request:HttpRequest):HttpResponse {
            requests+=request
            val proof=decodeAuthorization(request)
            assertTrue(SignatureVerifier.verify(proof));assertTrue(proof.tags.contains(listOf("u",request.url)));assertTrue(proof.tags.contains(listOf("method",request.method)))
            request.body?.let { assertTrue(proof.tags.contains(listOf("payload",Sha256Hex.of(it)))) }
            assertFalse(request.url.contains("/v4/"));assertNull(request.header(TowerClient.APP_NPUB_HEADER))
            val path=URI(request.url).path
            if(deny)return response(jsonObjectOf("code" to "unavailable"),404)
            if(path.endsWith("/authority"))return response(jsonObjectOf("workspace_id" to workspace,"revision" to "0","members" to listOf(jsonObjectOf("actor_id" to actor,"npub" to TestKeys.NPUB,"kind" to "human","role" to "owner")),"groups" to emptyList<Any>(),"group_memberships" to emptyList<Any>()))
            assertEquals("1",request.header(AppDataApi.PROFILE_HEADER))
            if(path.endsWith("/resources/graph"))return response(jsonObjectOf("workspace_id" to workspace,"app_npub" to app,"access_revision" to access,"resources" to listOf(jsonObjectOf("id" to channel,"parent_resource_id" to scope))))
            val p=path.substringAfter("/tables/").split('/');val table=p[0];val key=p.getOrNull(2)
            if(p[1]=="query") {
                pageCount++
                val body=parseJsonObject(request.body!!,"query");val clause=body.objects("where")!!.singleOrNull()
                val selected=rows.filter { it.key.first==table && (clause==null || it.value.string(clause.string("column")!!)==clause.string("value")) }.values.toList()
                return response(jsonObjectOf("rows" to if(repeated && pageCount>1) emptyList<Any>() else selected,"after" to if(repeated) "same" else null,"has_more" to repeated))
            }
            if(p.getOrNull(3)=="edit-sessions") {
                if(request.method=="GET")return response(jsonObjectOf("modes" to listOf("exclusive","concurrent"),"sessions" to sessions.values.map {JsonObject(it-"lease_token")}))
                val body=parseJsonObject(request.body!!,"edit session")
                if(p.last()=="acquire") {
                    val expected=body.string("expected_lease_id")
                    if(sessions.isNotEmpty() && (body.string("mode")=="exclusive" || sessions.values.any {it.string("mode")=="exclusive"})) {
                        if(expected==null || sessions.size!=1 || sessions[expected]?.string("mode")!="exclusive")return response(jsonObjectOf("code" to "edit_session_held","details" to jsonObjectOf("holder_actor_npub" to TestKeys.NPUB,"expires_at" to "2026-12-04T01:00:00Z")),409)
                        sessions.clear()
                    }
                    val leaseId=id(sequence.getAndIncrement());val lease=jsonObjectOf("id" to leaseId,"lease_token" to "synthetic-$leaseId","editor_session_id" to body.string("editor_session_id"),"mode" to body.string("mode"),"holder_actor_npub" to TestKeys.NPUB,"expires_at" to "2026-12-04T01:00:00Z")
                    sessions[leaseId]=lease;return response(jsonObjectOf("session" to lease))
                }
                val leaseId=p[4];val lease=sessions[leaseId]
                if(expired || lease==null || lease.string("lease_token")!=body.string("lease_token"))return response(jsonObjectOf("code" to "edit_session_invalid"),409)
                if(p.last()=="release"){sessions.remove(leaseId);return response(jsonObjectOf("released" to true))}
                return response(jsonObjectOf("session" to lease))
            }
            if(p.size==3) {
                val row=rows[table to key] ?: return response(jsonObjectOf("code" to "unavailable"),404)
                return response(jsonObjectOf("row" to if(badBoundary) JsonObject(row+("workspace_id" to JsonPrimitive(id(99)))) else row))
            }
            if(p.getOrNull(3)=="objects") {
                if(request.method=="POST") {
                    val input=parseJsonObject(request.body!!,"prepare");val objectId=id(sequence.getAndIncrement())
                    val receipt=jsonObjectOf("object_id" to objectId,"logical_table" to table,"row_key" to key,"size_bytes" to input["size_bytes"],"sha256_hex" to input.string("sha256_hex"),"completed_at" to null)
                    prepared[objectId]=receipt;return response(receipt)
                }
                val objectId=p[4];val receipt=prepared[objectId] ?: jsonObjectOf("object_id" to objectId)
                if(request.method=="PUT") {objects[objectId]=request.body!!;val done=JsonObject(receipt+("completed_at" to JsonPrimitive("2026-12-01T00:00:00Z")));prepared[objectId]=done;return response(done)}
                return HttpResponse(200,if(corrupt) "corrupt".toByteArray() else objects[objectId]!!)
            }
            error("Unexpected synthetic request $path")
        }
    }
    private fun client(server:HttpTransport,intents:Intents=Intents(),current:suspend ()->WorkspaceBoundary?={boundary},bundle:String=schema):FreshCoreDocumentClient {
        val raw=TowerClient(TowerOrigin(boundary.origin),server,signer)
        val backend=CoreBackendApi(raw,CoreBackendBoundary(boundary.origin,boundary.signerNpub),service) {CoreBackendBoundary(boundary.origin,boundary.signerNpub)}
        return FreshCoreDocumentClient(raw,boundary,backend,bundle,current,intents)
    }
    private fun wrapper(server:Server,intents:Intents=Intents(),current:suspend ()->WorkspaceBoundary?={boundary}):TowerAPI = TowerAPI(TowerClient(TowerOrigin(boundary.origin),FreshCoreDocumentTransport(object:HttpTransport { override suspend fun send(request:HttpRequest):HttpResponse = error("Unowned route") },client(server,intents,current)),signer))

    @Test fun typedChannelMultipartUsesOriginalSignerAndChannelWithoutV5Fallback()=runBlocking {
        val base="${boundary.origin}/api/v4/flightdeck-pg/workspaces/$workspace/channels/$channel/objects"
        val objectId=id(90)
        val mutation=id(91)
        val file=java.io.File.createTempFile("pg-transfer-", ".test")
        try {
            file.writeText("verified transfer")
            val sha=Sha256Hex.ofFile(file)
            var ready=false
            var denied=false
            var created=0
            val audioMutation=id(93)
            val liveMutation=id(94)
            var mime="audio/mp4"
            var aborted=false
            val note=jsonObjectOf("id" to id(92),"workspace_id" to workspace,"channel_id" to channel,"storage_object_id" to objectId,
                "size_bytes" to file.length(),"mime_type" to "audio/mp4","record_state" to "active","transcript_status" to "not_requested")
            val server=object:HttpTransport {
                override suspend fun send(request:HttpRequest):HttpResponse {
                    assertEquals(app,request.header(TowerClient.APP_NPUB_HEADER))
                    val event=decodeAuthorization(request)
                    assertTrue(SignatureVerifier.verify(event))
                    assertTrue(event.tags.contains(listOf("u",request.url)))
                    assertTrue(event.tags.contains(listOf("method",request.method)))
                    if(request.url==base.removeSuffix("/objects")+"/audio-notes") {
                        if(request.method=="GET") return HttpResponse(200,jsonObjectOf("audio_notes" to listOf(JsonObject(note + jsonObjectOf("mime_type" to mime)))).toString().toByteArray())
                        val body=parseJsonObject(request.body!!,"note")
                        assertEquals(objectId,body.string("storage_object_id"))
                        assertEquals(mime,body.string("mime_type"))
                        assertEquals(file.length(),flexibleLong(body["size_bytes"]))
                        assertFalse("media_encryption" in body)
                        return HttpResponse(409,ByteArray(0))
                    }
                    assertTrue(request.url.startsWith("$base/"))
                    if(denied) return HttpResponse(403,ByteArray(0))
                    fun ok(json:JsonObject)=HttpResponse(200,json.toString().toByteArray())
                    val completed=jsonObjectOf("object_id" to objectId,"state" to "completed","size_bytes" to file.length(),
                        "sha256_hex" to sha,"part_bytes" to PART_BYTES,"max_bytes" to MAX_TRANSFER,"completed_at" to "2026-01-01T00:00:00Z")
                    return when(request.url) {
                        "$base/capabilities" -> ok(jsonObjectOf("features" to listOf(jsonObjectOf("id" to "app-resource-multipart.v1",
                            "version" to 1,"ready" to ready,"part_bytes" to PART_BYTES,"max_bytes" to MAX_TRANSFER))))
                        "$base/multipart" -> {
                            val body=requireNotNull(request.body)
                            assertTrue(event.tags.contains(listOf("payload",Sha256Hex.of(body))))
                            val input=parseJsonObject(body,"upload")
                            if(input.string("content_type")=="audio/aac") {
                                assertEquals(recordingIdentity(liveMutation), input)
                            } else assertEquals(if(input.string("content_type")=="audio/mp4") audioMutation else mutation,input.string("client_mutation_id"))
                            created++
                            ok(completed)
                        }
                        "$base/multipart/$objectId" -> {
                            if(request.method=="DELETE") {
                                aborted=true
                                ok(jsonObjectOf("state" to "aborted","object_id" to objectId))
                            } else ok(completed)
                        }
                        "$base/$objectId" -> {
                            assertEquals("bytes=0-16",request.header("Range"))
                            HttpResponse(206,file.readBytes(),mapOf("Content-Range" to "bytes 0-16/17"))
                        }
                        else -> error("Unexpected route")
                    }
                }
            }
            var active=true
            val client=WorkspaceTransfers(boundary,TowerClient(TowerOrigin(boundary.origin),
                studio.otherstuff.ambulando.core.workspaces.BoundaryGuardTransport(server,boundary),signer)) { check(active) }
            suspend fun upload()=client.uploadFile(channel,mutation,file,"a.txt","text/plain",sha)
            assertTrue(runCatching { upload() }.isFailure)
            assertEquals(0,created)
            ready=true
            assertEquals(objectId,upload())
            val record=FileRecord(workspace,id(8),scope,channel,null,objectId,"a.txt",contentType="text/plain",
                sizeBytes=file.length(),sha256=sha,createdAt="",updatedAt="")
            assertEquals(17,client.media(record).read(0,ByteArray(17),0,17))
            val recovered=client.publishRecording(channel,null,audioMutation,file,1250)
            assertEquals(id(92),recovered.id)
            assertEquals("not_requested",recovered.raw.string("transcript_status"))
            mime="audio/aac"
            val live=client.publishRecording(channel,null,liveMutation,file,1250,true)
            assertEquals("audio/aac",live.contentType)
            assertEquals("not_requested",live.raw.string("transcript_status"))
            client.abortRecording(channel,objectId)
            assertTrue(aborted)
            denied=true
            assertTrue(runCatching { client.backupRecording(channel,liveMutation,file,{},{}) }.exceptionOrNull() is TowerError.Http)
            assertTrue(runCatching { upload() }.exceptionOrNull() is TowerError.Http)
            active=false
            assertTrue(runCatching { upload() }.exceptionOrNull() is IllegalStateException)
            assertEquals(3,created)
        } finally { file.delete() }
    }

    @Test fun multipartChecksCapabilitiesSignsEveryRangeAndRejectsCorruptionOrIdentityChange()=runBlocking {
        val size=8_388_609
        val file=FileRecord(workspace,id(8),scope,channel,null,id(9),"movie.mp4",contentType="video/mp4",
            sizeBytes=size.toLong(),sha256=Sha256Hex.of(ByteArray(size)),createdAt="",updatedAt="")
        var enabled=false
        var encrypted=false
        var authorized=true
        var corrupt=false
        var reads=0
        val server=object:HttpTransport {
            override suspend fun send(request:HttpRequest):HttpResponse {
                val proof=decodeAuthorization(request)
                assertTrue(SignatureVerifier.verify(proof))
                assertTrue(proof.tags.contains(listOf("u",request.url)))
                assertTrue(proof.tags.contains(listOf("method",request.method)))
                if(request.url.endsWith("/capabilities")) {
                    val feature=jsonObjectOf("id" to "app-resource-multipart.v1","ready" to enabled,"version" to 1,
                        "part_bytes" to PART_BYTES,"max_bytes" to MAX_TRANSFER)
                    val limits=jsonObjectOf("app_tables" to 1,"resource_count" to 1,"resource_grants" to 1,"atomic_rows" to 1,"object_bytes" to PART_BYTES)
                    return HttpResponse(200,jsonObjectOf("contract" to "nstack-core-capabilities-v1","workspace_id" to workspace,
                        "ready" to true,"resource_inheritance" to true,"private_content_encryption" to encrypted,
                        "features" to listOf(feature),"limits" to limits).toString().toByteArray())
                }
                assertEquals("${boundary.origin}/api/v5/workspaces/$workspace/apps/$app/tables/files/rows/${file.id}/objects/${file.storageObjectId}",request.url)
                val range=request.header("Range")!!.removePrefix("bytes=")
                val (start,end)=range.split('-').map { it.toInt() }
                val bytes=ByteArray(end-start+1)
                if(corrupt) bytes[0]=1
                reads++
                return HttpResponse(206,bytes,mapOf("Content-Range" to "bytes $range/$size"))
            }
        }
        val docs=client(server,current={if(authorized) boundary else null})
        val transfer=FreshCoreComposition(docs.client,boundary,docs.backend,schema,{if(authorized) boundary else null},Intents()).transfers
        val root=java.nio.file.Files.createTempDirectory("transfer-test").toFile()
        try {
            val target=java.io.File(root,"test")
            assertTrue(docs.backend.capabilities(workspace).ready)
            assertTrue(runCatching { transfer.download(file,target) }.isFailure)
            enabled=true
            encrypted=true
            assertTrue(runCatching { transfer.download(file,target) }.isFailure)
            assertEquals(0,reads)
            encrypted=false
            corrupt=true
            assertTrue(runCatching { transfer.download(file,target) }.isFailure)
            assertEquals(0,root.listFiles()!!.size)
            corrupt=false
            transfer.download(file,target)
            assertEquals(file.sha256,Sha256Hex.ofFile(target))
            assertEquals(18,reads)
            authorized=false
            assertTrue(runCatching { transfer.download(file,target) }.isFailure)
            assertEquals(18,reads)
        } finally { root.deleteRecursively() }
    }

    @Test fun nativeStorageRequiresExplicitRecordAndDoesRealByteReadback()=runBlocking {
        val server=Server();val intents=Intents();val api=wrapper(server,intents)
        val body="canonical bytes Ω".toByteArray();val file=id(10)
        server.seed("files",file,jsonObjectOf("display_name" to "a.txt","content_state" to "uploading"))
        try {api.prepareStorage(workspace,app,"text/plain",body.size.toLong(),"a.txt",Sha256Hex.of(body));fail()}catch(e:TowerError.Http){assertEquals("fresh_document_record_context_required",e.code)}
        assertEquals(0,server.requests.size)
        val objectId=withContext(FreshCoreDocumentContext(boundary,"files",file,id(20))) {api.store(workspace,app,body,"text/plain","a.txt",null) { }}
        assertArrayEquals(body,server.objects[objectId])
        assertArrayEquals(body,wrapper(server,intents).storageContent(objectId))
        server.deny=true
        try {wrapper(server,intents).storageContent(objectId);fail()}catch(e:TowerError.Http){assertEquals(404,e.status)}
    }
    @Test fun renameUsesFencedTitleOnlyUpdateAndReleasesLeaseOnConflict() = runBlocking {
        val server = Server()
        val key = id(10)
        server.seed("docs", key, jsonObjectOf("title" to "Before", "storage_object_id" to id(20)))
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                if (!request.url.endsWith("/resources/transaction")) return server.send(request)
                val ops = parseJsonObject(request.body!!, "rename").objects("ops")!!
                assertEquals(listOf("edit_session_assert", "row_update"), ops.map { it.string("kind") })
                assertEquals(server.sessions.keys.single(), ops.first().string("lease_id"))
                val patch = ops.last()
                assertEquals("docs", patch.string("table"))
                assertEquals(key, patch.string("key"))
                assertEquals("1", patch.string("expected_row_version"))
                val old = server.rows.getValue("docs" to key)
                if (old.string("row_version") != "1") return HttpResponse(409, jsonObjectOf("code" to "row_conflict").toString().toByteArray())
                assertEquals(jsonObjectOf("title" to "After"), patch.obj("data"))
                val row = JsonObject(old + patch.obj("data")!! + ("row_version" to JsonPrimitive("2")))
                server.rows["docs" to key] = row
                val result = jsonObjectOf("table" to "docs", "key" to key, "row" to row)
                return HttpResponse(200, jsonObjectOf("results" to listOf(result)).toString().toByteArray())
            }
        }
        val adapter = FreshCoreDocumentTransport(server, client(transport))
        val api = TowerAPI(TowerClient(TowerOrigin(boundary.origin), adapter, signer))
        val before = api.doc(workspace, app, key)
        assertEquals("After", api.renameDocument(app, before, "After").title)
        assertTrue(server.sessions.isEmpty())
        assertEquals(409, (runCatching { api.renameDocument(app, before, "Stale") }.exceptionOrNull() as TowerError.Http).status)
        assertTrue(server.sessions.isEmpty())
        val latest = api.doc(workspace, app, key)
        assertEquals("After", latest.title)
        assertEquals(before.storageObjectId, latest.storageObjectId)
    }

    @Test fun nativeBodyVersionsMetadataAndLocalCodecsRetainIdentity()=runBlocking {
        val server=Server();val doc=id(10);val obj=id(100);val body="# Canonical".toByteArray()
        val data=jsonObjectOf("title" to "Canonical","storage_object_id" to obj,"sha256_hex" to Sha256Hex.of(body),"size_bytes" to body.size,"content_type" to "text/markdown","content_state" to "ready")
        server.seed("docs",doc,data);server.objects[obj]=body;server.prepared[obj]=jsonObjectOf("object_id" to obj)
        server.seed("doc_versions",id(11),JsonObject(data+jsonObjectOf("doc_id" to doc,"saved_row_version" to 1)))
        val api=wrapper(server)
        val (record,content)=api.docBody(workspace,app,doc)
        assertEquals(doc,record.id);assertEquals(obj,record.storageObjectId);assertEquals(scope,record.scopeId);assertArrayEquals(body,content.bytes)
        assertArrayEquals(body,api.documentVersions(workspace,app,doc).single().bytes)
        assertEquals(record.id,api.channelDocs(workspace,app,channel).items.single().id)
        server.corrupt=true
        try {api.docBody(workspace,app,doc);fail()}catch(_:DocumentBodyError.Integrity){}
    }
    @Test fun currentBoundaryAndReturnedWorkspaceAreBothMandatory()=runBlocking {
        val server=Server();server.seed("docs",id(10),jsonObjectOf("title" to "Private"))
        val c=client(server,current={boundary.copy(appNpub=TestKeys.syntheticNpub(0x44))})
        try {c.row("docs",id(10));fail()}catch(_:TowerError.Malformed){}
        assertTrue(server.requests.isEmpty())
        server.badBoundary=true
        try {client(server).row("docs",id(10));fail()}catch(_:TowerError.Malformed){}
    }
    @Test fun repeatedGenericCursorFailsInsteadOfReturningIncompleteCollection()=runBlocking {
        val server=Server();server.repeated=true;server.seed("docs",id(10),jsonObjectOf("title" to "Paged"))
        try {client(server).rows("docs","container_id",channel);fail()}catch(_:TowerError.Malformed){}
        assertEquals(2,server.pageCount)
    }
    @Test fun concurrentCoroutineUploadTargetsNeverCross()=runBlocking {
        val server=Server();val api=wrapper(server)
        val one=id(10);val two=id(11)
        server.seed("files",one,jsonObjectOf("display_name" to "same.txt"));server.seed("files",two,jsonObjectOf("display_name" to "same.txt"))
        val a=async {withContext(FreshCoreDocumentContext(boundary,"files",one,id(20))) {api.store(workspace,app,"one".toByteArray(),"text/plain","same.txt",null) { }}}
        val b=async {withContext(FreshCoreDocumentContext(boundary,"files",two,id(21))) {api.store(workspace,app,"two".toByteArray(),"text/plain","same.txt",null) { }}}
        val x=a.await();val y=b.await()
        assertNotEquals(x,y);assertEquals(one,server.prepared[x]!!.string("row_key"));assertEquals(two,server.prepared[y]!!.string("row_key"))
    }
    private fun fencedSchema():String {
        val bundle=parseJsonObject(schema.toByteArray(),"bundle")
        val manifest=bundle.obj("manifest")!!;val tables=manifest.obj("tables")!!
        val next=JsonObject(manifest+("tables" to JsonObject(tables+("docs" to JsonObject(tables.obj("docs")!!+("edit_session_required" to JsonPrimitive(true)))))))
        return JsonObject(bundle+jsonObjectOf("manifest" to next,"manifest_sha256" to AppSchemaManifestDigest.of(next.toString()))).toString()
    }
    @Test fun nativeEditorConcurrentLeaseRenewReleaseAndExactTakeover()=runBlocking {
        val server=Server();val documents=client(server,bundle=fencedSchema())
        val delegate=object:HttpTransport {override suspend fun send(request:HttpRequest):HttpResponse=error("unowned")}
        val api=TowerAPI(TowerClient(TowerOrigin(boundary.origin),FreshCoreDocumentTransport(delegate,documents),signer))
        val doc=id(10)
        val inspection=api.inspectDocumentEdit(workspace,app,doc)
        assertTrue(inspection.concurrentSupported)
        val a=api.acquireLease(workspace,app,"document",doc,id(20),documentProtocol=CONCURRENT_DOCUMENT_EDIT_PROTOCOL)
        val b=api.acquireLease(workspace,app,"document",doc,id(21),documentProtocol=CONCURRENT_DOCUMENT_EDIT_PROTOCOL)
        assertNotEquals(a.id,b.id);assertEquals(2,server.sessions.size)
        assertEquals(a.editorSessionId,api.renewLease(workspace,app,a).editorSessionId)
        try{api.acquireLease(workspace,app,"document",doc,id(22),a.id);fail()}catch(e:LeaseError.Held){assertEquals(TestKeys.NPUB,e.by)}
        api.releaseLease(workspace,app,a);api.releaseLease(workspace,app,b)
        val exclusive=api.acquireLease(workspace,app,"document",doc,id(23))
        val next=api.acquireLease(workspace,app,"document",doc,id(24),exclusive.id)
        try{api.renewLease(workspace,app,exclusive);fail()}catch(e:LeaseError.Invalid){assertEquals("edit_session_invalid",e.code)}
        server.expired=true
        try{api.renewLease(workspace,app,next);fail()}catch(e:LeaseError.Invalid){assertEquals("edit_session_invalid",e.code)}
        val inspect=api.inspectDocumentEdit(workspace,app,doc)
        assertEquals(next.id,inspect.leaseId)
    }
    @Test fun unguardedManifestCannotAdvertiseOrFakeEditorLease()=runBlocking {
        val server=Server()
        val bundle=parseJsonObject(schema.toByteArray(),"bundle")
        val manifest=bundle.obj("manifest")!!;val tables=manifest.obj("tables")!!
        val unguarded=JsonObject(manifest+("tables" to JsonObject(tables+("docs" to JsonObject(tables.obj("docs")!!-"edit_session_required")))))
        val oldBundle=JsonObject(bundle+jsonObjectOf("manifest" to unguarded,"manifest_sha256" to AppSchemaManifestDigest.of(unguarded.toString()))).toString()
        val delegate=object:HttpTransport {override suspend fun send(request:HttpRequest):HttpResponse=error("unowned")}
        val api=TowerAPI(TowerClient(TowerOrigin(boundary.origin),FreshCoreDocumentTransport(delegate,client(server,bundle=oldBundle)),signer))
        try{api.acquireLease(workspace,app,"document",id(10),id(20));fail()}catch(e:TowerError.Http){assertEquals("fresh_document_schema_upgrade_required",e.code)}
        assertTrue(server.requests.isEmpty())
    }

    @Test fun versionOwnedNestedAssetsUseExactPrivateObjectAndLeaveSourceUnchanged()=runBlocking {
        val server=Server();val file=id(10);val version=id(11);val objectId=id(100);val assetObject=id(101)
        val html="<html><body><img data-asset=\"images/nested/pixel.png\"></body></html>".toByteArray()
        val pixel=byteArrayOf(1,2,3,4,5)
        val content=jsonObjectOf("storage_object_id" to objectId,"sha256_hex" to Sha256Hex.of(html),"size_bytes" to html.size,"content_type" to "text/html")
        server.seed("files",file,JsonObject(content+jsonObjectOf("display_name" to "asset.html","current_version_id" to version)))
        server.seed("file_versions",version,JsonObject(content+jsonObjectOf("file_id" to file,"saved_row_version" to 1)))
        server.seed("file_assets",id(12),jsonObjectOf("file_id" to file,"file_version_id" to version,"asset_path" to "images/nested/pixel.png","storage_object_id" to assetObject,"sha256_hex" to Sha256Hex.of(pixel),"size_bytes" to pixel.size,"content_type" to "image/png"))
        server.objects[objectId]=html;server.objects[assetObject]=pixel
        assertArrayEquals(pixel,client(server).fileAssetBytes(file,version,"images/nested/pixel.png"))
        val api=wrapper(server)
        assertTrue(api.artefactHTMLPayload(workspace,app,file).html.contains("data:image/png;base64,AQIDBAU="))
        assertArrayEquals(html,api.fileVersionBytes(workspace,app,file,api.fileVersions(workspace,app,file).versions.single()))
        server.corrupt=true
        try{client(server).fileAssetBytes(file,version,"images/nested/pixel.png");fail()}catch(_:DocumentBodyError.Integrity){}
    }
    @Test fun nativeCanvasFileReferencesRetainPinnedBoardObjectIdentity()=runBlocking {
        val server=Server();val file=id(10);val version=id(11);val canvas=id(12);val element=id(13);val naplet=id(14);val obj=id(100)
        val board="""{"type":"excalidraw","version":2,"elements":[],"files":{"nested":{"mimeType":"image/png","dataURL":"data:image/png;base64,AQID"}}}""".toByteArray()
        val content=jsonObjectOf("storage_object_id" to obj,"sha256_hex" to Sha256Hex.of(board),"size_bytes" to board.size,"content_type" to "application/vnd.excalidraw+json")
        server.objects[obj]=board
        server.seed("files",file,JsonObject(content+jsonObjectOf("display_name" to "board.excalidraw","current_version_id" to version)))
        server.seed("file_versions",version,JsonObject(content+jsonObjectOf("file_id" to file,"saved_row_version" to 1)))
        server.seed("canvases",canvas,jsonObjectOf("title" to "Canvas","position" to 0,"visibility_mode" to "workspace","viewport" to jsonObjectOf("x" to 0,"y" to 0,"scale" to 1)))
        server.seed("canvas_elements",element,jsonObjectOf("canvas_id" to canvas,"kind" to "naplet","source_type" to "excalidraw","source_record_id" to file,"source_version_id" to version,"sort_order" to 1,"geometry" to jsonObjectOf("x" to 10,"y" to 20,"width" to 300,"height" to 200)))
        server.seed("canvas_naplets",naplet,jsonObjectOf("canvas_id" to canvas,"element_id" to element,"file_id" to file,"file_version_id" to version,"title" to "Pinned board","mime_type" to "application/vnd.excalidraw+json"))
        val api=wrapper(server)
        val snapshot=api.canvasSnapshot(workspace,app,canvas).second
        val scene=CanvasScene.parse(snapshot.bytes)
        val reference=(scene.naplets.single().content as CanvasNaplet.Content.Excalidraw).board
        assertEquals(file,reference.fileId);assertEquals(version,reference.versionId);assertEquals(Sha256Hex.of(board),reference.sha256)
        assertArrayEquals(board,api.boardScene(workspace,app,file,version,reference.sha256,board.size.toLong()).bytes)
    }

    @Test fun pageMetadataProjectionReusesAuthorityWithoutAnyBodyOrPerRowNetwork()=runBlocking {
        val server=Server();val documents=client(server)
        repeat(12) {server.seed("docs",id(10+it),jsonObjectOf("title" to "Metadata $it"))}
        val rows=documents.rows("docs","container_id",channel)
        val snapshot=documents.projection()
        server.requests.clear()
        val projected=rows.map {documents.materialize("docs",it,snapshot)}
        assertEquals(12,projected.size);assertTrue(server.requests.isEmpty())
        assertTrue(projected.all {it.string("scope_id")==scope && it.string("channel_id")==channel})
    }
    @Test fun nativeTaskTreeCanvasNapletRetainsLayoutWithoutHydratingTaskBodies()=runBlocking {
        val server=Server();val canvas=id(10);val element=id(11)
        server.seed("channels",channel,jsonObjectOf("name" to "Source channel"))
        server.seed("canvases",canvas,jsonObjectOf("title" to "Canvas","position" to 0,"visibility_mode" to "workspace","viewport" to jsonObjectOf("x" to 0,"y" to 0,"scale" to 1)))
        val options=jsonObjectOf("collapsed" to listOf(id(90)),"show_completed" to false)
        server.seed("canvas_elements",element,jsonObjectOf("canvas_id" to canvas,"kind" to "naplet","source_type" to "task_tree","source_record_id" to channel,"sort_order" to 3,
            "geometry" to jsonObjectOf("x" to 10,"y" to 20,"width" to 300,"height" to 200),"metadata_json" to jsonObjectOf("layout" to jsonObjectOf("task_tree" to options,"future_layout_key" to "retained"),"data" to jsonObjectOf()).toString()))
        val scene=CanvasScene.parse(wrapper(server).canvasSnapshot(workspace,app,canvas).second.bytes)
        val naplet=scene.naplets.single()
        assertEquals(channel,(naplet.content as CanvasNaplet.Content.TaskTree).channelId)
        assertEquals(options,naplet.savedLayout.obj("task_tree"));assertEquals("retained",naplet.savedLayout.string("future_layout_key"))
        assertTrue(server.requests.none {it.url.contains("/tables/tasks/")})
    }

    @Test fun transactionAccessRetryChangesOnlyPinAndUnknownOutcomeReplaysExactBytes()=runBlocking {
        val server=Server();val bodies=mutableListOf<ByteArray>();var accessRefusal=true;var lose=false
        val transport=object:HttpTransport {
            override suspend fun send(request:HttpRequest):HttpResponse {
                if(!request.url.endsWith("/resources/transaction"))return server.send(request)
                bodies+=request.body!!.copyOf()
                if(accessRefusal){accessRefusal=false;server.access="1";return HttpResponse(409,jsonObjectOf("code" to "resource_access_conflict").toString().toByteArray())}
                if(lose){lose=false;throw java.io.IOException("unknown committed reply")}
                return HttpResponse(200,jsonObjectOf("status" to "committed","results" to emptyList<Any>()).toString().toByteArray())
            }
        }
        val documents=client(transport)
        val input=jsonObjectOf("intent" to id(10))
        documents.transaction("pin",input) {listOf(documents.rowOperation("files",id(10),jsonObjectOf("display_name" to "Frozen"),channel))}
        val before=parseJsonObject(bodies[0],"before");val after=parseJsonObject(bodies[1],"after")
        assertEquals("0",before.string("expected_access_revision"));assertEquals("1",after.string("expected_access_revision"))
        assertEquals(JsonObject(before-"expected_access_revision"),JsonObject(after-"expected_access_revision"))
        lose=true
        try{documents.transaction("lost",input) {listOf(documents.rowOperation("files",id(11),jsonObjectOf("display_name" to "Replay"),channel))};fail()}catch(_:java.io.IOException){}
        documents.transaction("lost",input) {error("Unknown outcome cannot regenerate operations")}
        assertArrayEquals(bodies[bodies.size-2],bodies.last())
    }

}
