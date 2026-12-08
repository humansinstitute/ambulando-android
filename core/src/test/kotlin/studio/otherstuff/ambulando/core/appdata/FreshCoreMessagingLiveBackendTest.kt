package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import studio.otherstuff.ambulando.core.sync.DurableWriteContext
import studio.otherstuff.ambulando.core.crypto.MessageInstructionSignature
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
class FreshCoreMessagingLiveBackendTest {
    @Test fun realSignedMessagingPrivateObjectsDmReactionsBranchesAndRecovery() = runFixture(pasteOnly = false)
    @Test fun scheduledComposerPasteUploadsReadsAndRetriesThroughRealCoreAuthority() = runFixture(pasteOnly = true)

    private fun runFixture(pasteOnly: Boolean) = runBlocking {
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
        var phase="startup"
        try {
            if (!script.isNullOrBlank()) {
                require(File(script).isAbsolute && File(script).isFile)
                val log=File(directory,"fixture.log")
                val command=ProcessBuilder(System.getenv("FRESH_CORE_FIXTURE_BUN") ?: "bun",script,"start")
                    .directory(File(script).parentFile).redirectErrorStream(true).redirectOutput(log)
                command.environment()["OWNER_NPUB"]=npub
                command.environment()["FRESH_CORE_FIXTURE_OBJECTS"]="1"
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
                phase="workspace"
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
                fun composition()=FreshCoreComposition(raw,boundary,backend,bundle,{boundary},FreshCoreSqliteIntentStore(store))
                var composed=composition()
                var adapted=composed.messaging
                fun client()=TowerClient(origin,composed.transport,signer)
                suspend fun exchange(path:String,input:JsonObject,method:String="POST")=client().exchange(method,TowerAPI.base(workspace.workspaceId)+path,boundary.appNpub,input.toString().toByteArray())
                phase="scope"
                val scopeRequest=ScopeChannelRequests.createScope(workspace.workspaceId,"Fixture scope",null)
                val scopeResponse=client().exchange(scopeRequest.method,scopeRequest.path,boundary.appNpub,scopeRequest.body!!.toString().toByteArray())
                assertEquals(String(scopeResponse.body),200,scopeResponse.status)
                val scope=ScopeRecord.parse(parseJsonObject(scopeResponse.body,"scope").obj("scope")!!)
                phase="channel"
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
                phase="scheduled-composer-upload"
                // Exercise the actual native paste transfer, including the scheduler's separate coroutine scope.
                val pasteIdentity = studio.otherstuff.ambulando.core.crypto.IdentityService(
                    File(directory, "paste-vault.json"), studio.otherstuff.ambulando.core.support.MemorySecretStore())
                pasteIdentity.importIdentity(Bech32.encode("nsec", secret), "123456")
                val pasteEngine = studio.otherstuff.ambulando.core.sync.SyncEngine()
                val pasteBytes = "Scheduled paste café".toByteArray()
                val pasteFile = File(directory, "scheduled-paste.txt").also { it.writeBytes(pasteBytes) }
                val attachmentId = UUID.randomUUID().toString()
                var preparedPaste: PreparedObject? = null
                try {
                    val job = ComposerUploadJob(attachmentId, targetChat, boundary.appNpub, pasteFile, "text/plain", "paste.txt",
                        Sha256Hex.of(pasteBytes), null) { preparedPaste = it }
                    val transfer = ComposerUploadTransfer(pasteEngine, pasteIdentity, composed.transport)
                    val pastedObject = transfer.upload(job, connection)
                    assertNotNull(preparedPaste)
                    assertArrayEquals(pasteBytes, TowerAPI(client()).storageContent(pastedObject))
                    // Retry resumes the same durable attachment/object; it cannot allocate a replacement or cross channel.
                    val retry = ComposerUploadJob(attachmentId, targetChat, boundary.appNpub, pasteFile, "text/plain", "paste.txt",
                        Sha256Hex.of(pasteBytes), preparedPaste) { error("Completed paste must not be prepared again") }
                    assertEquals(pastedObject, transfer.upload(retry, connection))
                } finally { pasteEngine.close(); pasteIdentity.lock(); pasteFile.delete() }
                if (pasteOnly) return@runBlocking
                phase="send"
                val item=store.writer.enqueueSend(targetChat,origin.url,npub,boundary.appNpub,"Real signed message",emptyList())
                val body=OutboxRequest.build(item,signer)
                loseReply=true
                try { client().exchange("POST",TowerAPI.base(workspace.workspaceId)+"/channels/${channel.id}/messages",boundary.appNpub,body);fail("lost response") } catch(_:IOException) {}
                assertNotNull(lostBytes)
                store.close();store=LocalStore(directory);composed=composition();adapted=composed.messaging
                val sent=client().exchange("POST",TowerAPI.base(workspace.workspaceId)+"/channels/${channel.id}/messages",boundary.appNpub,body)
                assertEquals(String(sent.body),200,sent.status)
                assertArrayEquals(lostBytes,requests.last { it.url.endsWith("/resources/transaction") }.body)
                val acknowledgement=OutboxSender.acknowledgement(sent.body,item)!!
                store.writer.upsertMessages(listOf(acknowledgement.first))
                acknowledgement.second?.let { store.writer.upsertThreads(workspace.workspaceId,listOf(it)) }
                assertEquals("Real signed message",store.reader.message(workspace.workspaceId,acknowledgement.first.id)!!.body)
                assertEquals(acknowledgement.first.id,TowerAPI(client()).messagesPage(workspace.workspaceId,boundary.appNpub,channel.id,cursor=null).messages.single().id)
                val messageId=acknowledgement.first.id;val threadId=acknowledgement.first.threadId!!
                suspend fun ok(response:Exchange,key:String):JsonObject {assertEquals(String(response.body),200,response.status);return parseJsonObject(response.body,"live").obj(key)!!}
                suspend fun signedEditsAndReactions() {
                val mentionBody="@[Owner](mention:person:$npub) native edit"
                val editSignature=MessageInstructionSignature.sign(mentionBody,workspace.workspaceId,channel.id,threadId,messageId,2,signer)
                val edited=ok(exchange("/messages/$messageId",jsonObjectOf("body" to mentionBody,"row_version" to 1,
                    "message_signature" to editSignature.requestObject,"mentions" to listOf(jsonObjectOf("type" to "person","npub" to npub,"label" to "Owner"))),"PATCH"),"message")
                val mention=adapted.messaging.rows("message_mentions","message_id",messageId).single()
                FreshCoreMessagingRouting.verifyMention(boundary,adapted.messaging.row("messages",messageId),mention)
                assertEquals(2,adapted.messaging.rows("message_signatures","message_id",messageId).size)
                val reaction=ok(exchange("/reactions",jsonObjectOf("target_type" to "message","target_id" to messageId,"emoji" to "thumbs_up")),"reaction")
                assertEquals(npub,ReactionRecord.parse(reaction).reactorNpub)
                assertEquals(1,TowerAPI(client()).reactions(workspace.workspaceId,boundary.appNpub,"message",messageId).size)
                assertEquals(200,client().exchange("DELETE",TowerAPI.base(workspace.workspaceId)+"/reactions/${reaction.string("id")}",boundary.appNpub,null).status)
                val branch=ok(exchange("/channels/${channel.id}/threads/$threadId/branches",jsonObjectOf("branch_point_message_id" to messageId,"client_request_id" to UUID.randomUUID().toString())),"thread")
                assertEquals(messageId,TowerAPI(client()).messagesPage(workspace.workspaceId,boundary.appNpub,channel.id,branch.string("id"),null,effectiveTranscript=true).messages.single().id)
                }
                phase="edit-reactions-branch"
                withContext(DurableWriteContext(boundary,UUID.randomUUID().toString())) { signedEditsAndReactions() }
                suspend fun uploadAndSend(bytes:ByteArray,type:String,name:String):Pair<String,String> {
                    val context=FreshCoreMessagingContext(boundary,channel.id,UUID.randomUUID().toString())
                    if(type.startsWith("text/")) {
                        loseReply=true
                        try {withContext(context) {TowerAPI(client()).store(workspace.workspaceId,boundary.appNpub,bytes,type,name,null) { }};fail("lost stage response")}catch(_:IOException){}
                    }
                    val objectId=withContext(context) {TowerAPI(client()).store(workspace.workspaceId,boundary.appNpub,bytes,type,name,null) { }}
                    val msgBody=StorageMarkdown.file(objectId,name)
                    val proof=MessageInstructionSignature.sign(msgBody,workspace.workspaceId,channel.id,signer=signer)
                    val requestId=UUID.randomUUID().toString()
                    val payload=jsonObjectOf("body" to msgBody,"client_request_id" to requestId,"message_signature" to proof.requestObject,
                        "metadata" to jsonObjectOf("attachments" to listOf(jsonObjectOf("kind" to "file","storage_object_id" to objectId,"filename" to name,"mime_type" to type,"size_bytes" to bytes.size,"sha256_hex" to Sha256Hex.of(bytes)))))
                    val sentAttachment=ok(exchange("/channels/${channel.id}/messages",payload),"message")
                    assertArrayEquals(bytes,TowerAPI(client()).storageContent(objectId))
                    return objectId to sentAttachment.string("id")!!
                }
                val textBytes="Exact UTF-8 attachment: café \uD83D\uDD12".toByteArray()
                phase="text-upload"
                val (textObject,textMessage)=uploadAndSend(textBytes,TextAttachments.CONTENT_TYPE,"native.txt")
                suspend fun textLineageJourney() {
                    val lineage=TextLineage(textMessage,textObject,"native.txt")
                    val replacement="Edited native text\r\nkeeps original".toByteArray()
                    val replacementObject=withContext(FreshCoreMessagingContext(boundary,channel.id,UUID.randomUUID().toString())) {TowerAPI(client()).store(workspace.workspaceId,boundary.appNpub,replacement,TextAttachments.CONTENT_TYPE,"native-edit.txt",null) { }}
                    val created=TowerAPI(client()).createLineageFile(workspace.workspaceId,boundary.appNpub,channel.id,replacementObject,"native-edit.txt",lineage)
                    assertTrue(created.toString(),created is VersionOutcome.Saved)
                    val file=(created as VersionOutcome.Saved).file
                    assertEquals(file.file.id,TowerAPI(client()).lineageFile(workspace.workspaceId,boundary.appNpub,channel.id,lineage)!!.file.id)
                    val versions=TowerAPI(client()).fileVersions(workspace.workspaceId,boundary.appNpub,file.file.id)
                    assertArrayEquals(replacement,TowerAPI(client()).fileVersionBytes(workspace.workspaceId,boundary.appNpub,file.file.id,versions.versions.single()))
                    val next="Next immutable version".toByteArray()
                    val nextObject=withContext(FreshCoreMessagingContext(boundary,channel.id,UUID.randomUUID().toString())) {TowerAPI(client()).store(workspace.workspaceId,boundary.appNpub,next,TextAttachments.CONTENT_TYPE,"native-next.txt",null) { }}
                    assertTrue(TowerAPI(client()).addFileVersion(workspace.workspaceId,boundary.appNpub,file.file.id,versions.currentVersionId!!,nextObject,UUID.randomUUID().toString()) is VersionOutcome.Saved)
                    assertEquals(2,TowerAPI(client()).fileVersions(workspace.workspaceId,boundary.appNpub,file.file.id).versions.size)
                    assertArrayEquals(textBytes,TowerAPI(client()).storageContent(textObject))
                }
                phase="text-lineage"
                textLineageJourney()
                val audioBytes=byteArrayOf(0,0,0,24,102,116,121,112,77,52,65,32,0,0,0,0,77,52,65,32,109,112,52,50)
                phase="audio-upload"
                uploadAndSend(audioBytes,"audio/mp4","native.m4a")
                suspend fun otherActorChecks() {
                val secondSecret=ByteArray(32).also {do{SecureRandom().nextBytes(it)}while(!NostrKeys.isValidSecret(it))}
                try {
                    val secondNpub=NostrKeys.npub(NostrKeys.publicKeyHex(secondSecret))!!
                    backend.changeAuthority(backend.authorityIntent(workspace.workspaceId,backend.authority(workspace.workspaceId).revision,listOf(CoreAuthorityOperation.AddMember(secondNpub))))
                    val secondActor=backend.authority(workspace.workspaceId).members.single {it.npub==secondNpub}.actorId
                    val secondSigner=EventSigner {NostrKeys.sign(it,secondSecret)}
                    val secondRaw=TowerClient(origin,transport,secondSigner);val secondBoundary=boundary.copy(signerNpub=secondNpub)
                    val secondBackend=CoreBackendApi(secondRaw,CoreBackendBoundary(origin.url,secondNpub),service) {CoreBackendBoundary(origin.url,secondNpub)}
                    val secondComposition=FreshCoreComposition(secondRaw,secondBoundary,secondBackend,bundle,{secondBoundary},FreshCoreSqliteIntentStore(store))
                    val secondAdapter=secondComposition.messaging
                    val secondClient=TowerClient(origin,secondComposition.transport,secondSigner)
                    suspend fun grant(values:List<JsonObject>,key:String) {
                        val graph=adapted.messaging.graph();val resource=graph.objects("resources")!!.single {it.string("id")==channel.id}
                        adapted.messaging.transaction(key,jsonObjectOf("grants" to values)) {listOf(jsonObjectOf("kind" to "resource_grants","resource_id" to channel.id,"expected_revision" to resource.string("revision"),"grants" to values))}
                    }
                    grant(listOf(jsonObjectOf("principal_type" to "actor","principal_id" to secondActor,"read" to true,"write" to true,"manage" to false)),"grant-second")
                    assertArrayEquals(textBytes,TowerAPI(secondClient).storageContent(textObject))
                    // Direct generic malicious peer, bypassing all native wrapper checks.
                    val original=secondAdapter.messaging.row("messages",messageId)
                    try {
                        secondAdapter.messaging.transaction("foreign-body",jsonObjectOf("id" to messageId)) {listOf(secondAdapter.messaging.rowOperation("messages",messageId,jsonObjectOf("body" to "forged"),null,original["row_version"]!!.jsonPrimitive.content))}
                        fail("generic signature enforcement")
                    } catch(e:TowerError.Http) {assertTrue("direct foreign message denied: $e",e.status in setOf(403,404,422))}
                    val mention=adapted.messaging.rows("message_mentions","message_id",messageId).single()
                    val maliciousMention=secondAdapter.messaging.row("message_mentions",mention.string("id")!!)
                    try {
                        secondAdapter.messaging.transaction("foreign-mention",jsonObjectOf("id" to mention.string("id"))) {listOf(secondAdapter.messaging.rowOperation("message_mentions",mention.string("id")!!,jsonObjectOf("metadata_json" to maliciousMention.string("metadata_json")),null,maliciousMention["row_version"]!!.jsonPrimitive.content))}
                        fail("direct ordinary contributor must not update foreign authored mention")
                    } catch(e:TowerError.Http) {assertTrue(e.status in setOf(403,404))}
                    // Demonstrate whether the generic FK protects source authorship on INSERT.
                    val foreignId=UUID.randomUUID().toString()
                    val forged=JsonObject(maliciousMention.filterKeys { it in setOf("message_id","mentioned_actor_id","mentioned_npub","mention_kind","label","metadata_json") })
                    try {
                        secondAdapter.messaging.transaction("foreign-child",jsonObjectOf("id" to foreignId)) {
                            listOf(secondAdapter.messaging.rowOperation("message_mentions",foreignId,forged,channel.id))
                        }
                        fail("server must reject creator-bound foreign mention insertion")
                    } catch(e:TowerError.Http) { assertTrue("creator-bound reference denial: $e",e.status in setOf(403,404,409,422)) }
                    try {secondAdapter.messaging.row("message_mentions",foreignId);fail("rejected child must not exist") } catch(e:TowerError.Http) {assertEquals(404,e.status)}

                    val dmInput=ScopeChannelRequests.createDirectMessage(workspace.workspaceId,scope.id,npub,secondNpub)
                    val dm=ok(client().exchange("POST",dmInput.path,boundary.appNpub,dmInput.body!!.toString().toByteArray()),"channel")
                    assertEquals(setOf(npub,secondNpub),dm.strings("participant_npubs")!!.toSet())
                    assertEquals(dm.string("id"),secondAdapter.messaging.row("channels",dm.string("id")!!).string("id"))
                    val ownDm=ScopeChannelRequests.createDirectMessage(workspace.workspaceId,scope.id,secondNpub,secondNpub)
                    val ordinary=secondClient.exchange("POST",ownDm.path,boundary.appNpub,ownDm.body!!.toString().toByteArray())
                    assertEquals(String(ordinary.body),200,ordinary.status)
                    val selfDm=ChannelRecord.parse(parseJsonObject(ordinary.body,"self DM").obj("channel")!!)
                    assertEquals(listOf(secondNpub),selfDm.raw.strings("participant_npubs"))
                    val privateResource=secondAdapter.messaging.graph().objects("resources")!!.single {it.string("id")==selfDm.id}
                    assertNull(privateResource.string("parent_resource_id"))
                    try {adapted.messaging.row("channels",selfDm.id);fail("private DM known UUID must be denied to outsider") } catch(e:TowerError.Http) {assertEquals(404,e.status)}
                    grant(emptyList(),"revoke-second")
                    try {TowerAPI(secondClient).storageContent(textObject);fail("revoked bytes")}catch(e:TowerError.Http){assertEquals(404,e.status)}
                    assertEquals(404,withContext(DurableWriteContext(secondBoundary,UUID.randomUUID().toString())) {secondClient.exchange("POST",TowerAPI.base(workspace.workspaceId)+"/reactions",boundary.appNpub,jsonObjectOf("target_type" to "message","target_id" to messageId,"emoji" to "thumbs_up").toString().toByteArray()).status})
                } finally {secondSecret.fill(0)}
                }
                phase="other-actors"
                otherActorChecks()
                phase="delete"
                suspend fun agentAddressingData() {
                    val agentSecret=ByteArray(32).also {do{SecureRandom().nextBytes(it)}while(!NostrKeys.isValidSecret(it))}
                    try {
                        val agentNpub=NostrKeys.npub(NostrKeys.publicKeyHex(agentSecret))!!
                        backend.changeAuthority(backend.authorityIntent(workspace.workspaceId,backend.authority(workspace.workspaceId).revision,listOf(CoreAuthorityOperation.AddMember(agentNpub,true))))
                        val body="@[Worker](mention:agent:$agentNpub) investigate"
                        val proof=MessageInstructionSignature.sign(body,workspace.workspaceId,channel.id,signer=signer)
                        val root=ok(exchange("/channels/${channel.id}/messages",jsonObjectOf("body" to body,"client_request_id" to UUID.randomUUID().toString(),"message_signature" to proof.requestObject,
                            "mentions" to listOf(jsonObjectOf("type" to "agent","npub" to agentNpub,"label" to "Worker")))),"message")
                        val thread=root.string("thread_id")!!
                        val replyBody="Continue with the same source"
                        val replyProof=MessageInstructionSignature.sign(replyBody,workspace.workspaceId,channel.id,thread,signer=signer)
                        val continued=ok(exchange("/channels/${channel.id}/messages",jsonObjectOf("body" to replyBody,"thread_id" to thread,"client_request_id" to UUID.randomUUID().toString(),"message_signature" to replyProof.requestObject,
                            "metadata" to jsonObjectOf("agent_direct_recipient_npub" to agentNpub))),"message")
                        assertEquals(root.string("id"),continued.obj("metadata")!!.string("agent_direct_source_message_id"))
                        assertEquals(agentNpub,continued.obj("metadata")!!.string("agent_direct_recipient_npub"))
                        assertEquals(1,adapted.messaging.rows("message_mentions","message_id",root.string("id")).size)
                        assertTrue(adapted.messaging.rows("message_mentions","message_id",continued.string("id")).isEmpty())
                    } finally {agentSecret.fill(0)}
                }
                phase="agent-addressing-data"
                agentAddressingData()
                val erased=ok(client().exchange("DELETE",TowerAPI.base(workspace.workspaceId)+"/messages/$messageId",boundary.appNpub,null,listOf("row_version" to adapted.messaging.row("messages",messageId)["row_version"]!!.jsonPrimitive.content)),"message")
                assertTrue(MessageRecord.parse(erased).deleted)
                assertTrue(requests.all { it.url.startsWith(origin.url+"/api/v5/") })
                val after=http.newCall(Request.Builder().url(target+"/__fresh_core_fixture").build()).execute().use { parseJsonObject(it.body.bytes(),"fixture marker") }
                assertEquals(true,after.bool("core_only"))
            } finally { store.close() }
        } catch(e: Exception) { throw AssertionError("Messaging actual phase=$phase",e) } finally {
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
