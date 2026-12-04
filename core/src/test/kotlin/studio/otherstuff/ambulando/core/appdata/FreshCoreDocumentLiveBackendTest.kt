package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import studio.otherstuff.ambulando.core.docs.*
import studio.otherstuff.ambulando.core.surfaces.*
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
class FreshCoreDocumentLiveBackendTest {
    @Test fun realFileBytesVersionsNativeHtmlAndObjectRecovery()=runBlocking {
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
        var offline=false
        var loseReply=false
        var lostBytes:ByteArray?=null
        val transport=object:HttpTransport {
            override suspend fun send(request:HttpRequest):HttpResponse {
                if(offline) throw IOException("synthetic offline transport")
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
                fun docClient()=FreshCoreDocumentClient(raw,boundary,backend,bundle,{boundary},FreshCoreSqliteIntentStore(store))
                fun adapter()=FreshCoreDocumentTransport(FreshCoreTransport(raw,boundary,backend,bundle,{boundary},FreshCoreSqliteIntentStore(store)),docClient())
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
                suspend fun checkFileJourney():Triple<String,String,ByteArray> {
                val fileId=UUID.randomUUID().toString()
                val uploadId=UUID.randomUUID().toString()
                val context=FreshCoreDocumentContext(boundary,"files",fileId,uploadId)
                val source="<!doctype html><html><body><h1>Exact source Ω</h1></body></html>".toByteArray()
                docClient().begin(context,channel.id,"native.html","text/html")
                val objectId=withContext(context) { api.store(workspace.workspaceId,boundary.appNpub,source,"text/html","native.html",null) { } }
                val publish=jsonObjectOf("storage_object_id" to objectId,"display_name" to "native.html","metadata" to jsonObjectOf("html_artifact" to true))
                loseReply=true
                try { withContext(context) { exchange("/channels/${channel.id}/files",publish) };fail("lost response") } catch(_:IOException) {}
                val firstBytes=lostBytes!!
                store.close();store=LocalStore(directory);adapted=adapter()
                val saved=withContext(context) { exchange("/channels/${channel.id}/files",publish) }
                assertEquals(String(saved.body),200,saved.status)
                assertArrayEquals(firstBytes,requests.last { it.url.endsWith("/resources/transaction") }.body)
                val head=TowerAPI(client()).channelFiles(workspace.workspaceId,boundary.appNpub,channel.id).items.single()
                assertEquals(fileId,head.id);assertEquals(source.size.toLong(),head.sizeBytes);assertEquals(Sha256Hex.of(source),head.sha256)
                assertArrayEquals(source,TowerAPI(client()).fileObject(workspace.workspaceId,boundary.appNpub,fileId).bytes)
                val versions=TowerAPI(client()).fileVersions(workspace.workspaceId,boundary.appNpub,fileId)
                assertEquals(1,versions.versions.size)
                assertEquals(objectId,versions.versions.single().storageObjectId)
                assertArrayEquals(source,TowerAPI(client()).fileVersionBytes(workspace.workspaceId,boundary.appNpub,fileId,versions.versions.single()))
                val newer="<!doctype html><html><body>Second immutable version</body></html>".toByteArray()
                val secondContext=FreshCoreDocumentContext(boundary,"files",fileId,UUID.randomUUID().toString())
                val nextObject=withContext(secondContext) { TowerAPI(client()).store(workspace.workspaceId,boundary.appNpub,newer,"text/html","native.html",null) { } }
                val next=exchange("/files/$fileId/versions",jsonObjectOf("base_version_id" to versions.currentVersionId,"storage_object_id" to nextObject,"client_mutation_id" to UUID.randomUUID().toString()))
                assertEquals(String(next.body),201,next.status)
                assertEquals(2,TowerAPI(client()).fileVersions(workspace.workspaceId,boundary.appNpub,fileId).versions.size)
                assertArrayEquals(source,TowerAPI(client()).fileVersionBytes(workspace.workspaceId,boundary.appNpub,fileId,versions.versions.single()))
                val stale=exchange("/files/$fileId/versions",jsonObjectOf("base_version_id" to versions.currentVersionId,"storage_object_id" to objectId,"client_mutation_id" to UUID.randomUUID().toString()))
                assertEquals(409,stale.status)
                assertArrayEquals(newer,TowerAPI(client()).fileObject(workspace.workspaceId,boundary.appNpub,fileId).bytes)
                val htmlPayload=TowerAPI(client()).artefactHTMLPayload(workspace.workspaceId,boundary.appNpub,fileId)
                assertTrue(htmlPayload.html.contains("Second immutable version"))
                val pixel=java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aXuQAAAAASUVORK5CYII=")
                val currentVersion=TowerAPI(client()).fileVersions(workspace.workspaceId,boundary.appNpub,fileId).currentVersionId!!
                val assetVersion=docClient().publishFileAsset(fileId,currentVersion,"images/nested/pixel.png",pixel,"image/png",UUID.randomUUID().toString())
                assertTrue(isUUID(assetVersion))
                assertTrue(docClient().rows("file_assets","file_version_id",currentVersion).isEmpty())
                assertArrayEquals(pixel,docClient().fileAssetBytes(fileId,assetVersion,"images/nested/pixel.png"))
                assertTrue(TowerAPI(client()).artefactHTMLPayload(workspace.workspaceId,boundary.appNpub,fileId).html.contains("images/nested/pixel.png"))
                assertArrayEquals(newer,TowerAPI(client()).fileVersionBytes(workspace.workspaceId,boundary.appNpub,fileId,TowerAPI(client()).fileVersions(workspace.workspaceId,boundary.appNpub,fileId).versions.last()))
                val comment=TowerAPI(client()).createFileComment(workspace.workspaceId,boundary.appNpub,fileId,"Pinned version comment",assetVersion)
                assertEquals(assetVersion,comment.fileVersionId)
                assertEquals(comment.id,TowerAPI(client()).fileComments(workspace.workspaceId,boundary.appNpub,fileId).comments.single().id)

                val boardId=UUID.randomUUID().toString()
                val boardContext=FreshCoreDocumentContext(boundary,"files",boardId,UUID.randomUUID().toString())
                val board=jsonObjectOf("type" to "excalidraw","version" to 2,"elements" to emptyList<Any>(),"appState" to jsonObjectOf(),
                    "files" to jsonObjectOf("nested-image" to jsonObjectOf("id" to "nested-image","mimeType" to "image/png","dataURL" to "data:image/png;base64,"+java.util.Base64.getEncoder().encodeToString(pixel)))).toString().toByteArray()
                docClient().begin(boardContext,channel.id,"nested.excalidraw","application/vnd.excalidraw+json")
                val boardObject=withContext(boardContext) {TowerAPI(client()).store(workspace.workspaceId,boundary.appNpub,board,"application/vnd.excalidraw+json","nested.excalidraw",null) { }}
                val boardCreated=withContext(boardContext) {exchange("/channels/${channel.id}/files",jsonObjectOf("storage_object_id" to boardObject,"display_name" to "nested.excalidraw"))}
                assertEquals(String(boardCreated.body),200,boardCreated.status)
                val boardVersion=TowerAPI(client()).fileVersions(workspace.workspaceId,boundary.appNpub,boardId).versions.single()
                assertArrayEquals(board,TowerAPI(client()).boardScene(workspace.workspaceId,boundary.appNpub,boardId,boardVersion.id,Sha256Hex.of(board),board.size.toLong()).bytes)
                return Triple(fileId,nextObject,newer)
                }
                val (fileId,nextObject,newer)=checkFileJourney()
                suspend fun checkDocumentJourney(readerDocs:FreshCoreDocumentClient):Triple<String,String,ByteArray> {
                val docId=UUID.randomUUID().toString()
                val docContext=FreshCoreDocumentContext(boundary,"docs",docId,UUID.randomUUID().toString())
                val initial="# Real document\nCanonical body".toByteArray()
                docClient().begin(docContext,channel.id,"Real document","text/markdown")
                val initialObject=withContext(docContext) {TowerAPI(client()).store(workspace.workspaceId,boundary.appNpub,initial,"text/markdown","real.md",null) { }}
                val initialReceipt=parseJsonObject(docClient().loadIntent("object:$initialObject")!!.toByteArray(),"private upload receipt")
                val initialPrivateKey=initialReceipt.string("key")!!
                suspend fun assertReaderDenied(table:String,key:String,objectId:String,bytes:ByteArray) {
                    try {readerDocs.objectBytes(table,key,objectId,Sha256Hex.of(bytes),bytes.size.toLong());fail("Known private object UUID must not grant read")}
                    catch(e:TowerError.Http){assertEquals(404,e.status)}
                }
                assertReaderDenied("private_document_uploads",initialPrivateKey,initialObject,initial)
                assertReaderDenied("docs",docId,initialObject,initial)
                suspend fun checkUploadAdoption() {
                    val retryDirectory=File(directory,"upload-retry-device")
                    val retryStore=LocalStore(retryDirectory)
                    try {
                        val retryDocuments=FreshCoreDocumentClient(raw,boundary,backend,bundle,{boundary},FreshCoreSqliteIntentStore(retryStore))
                        val retryAdapter=FreshCoreDocumentTransport(FreshCoreTransport(raw,boundary,backend,bundle,{boundary},FreshCoreSqliteIntentStore(retryStore)),retryDocuments)
                        val retryApi=TowerAPI(TowerClient(origin,retryAdapter,signer))
                        val adopted=withContext(docContext) {retryApi.store(workspace.workspaceId,boundary.appNpub,initial,"text/markdown","real.md",null) { }}
                        assertEquals(initialObject,adopted)
                    } finally {retryStore.close();retryDirectory.deleteRecursively()}
                }
                checkUploadAdoption()

                val createdDoc=withContext(docContext) {exchange("/channels/${channel.id}/docs",jsonObjectOf("title" to "Real document","storage_object_id" to initialObject))}
                assertEquals(String(createdDoc.body),200,createdDoc.status)
                val initialHead=TowerAPI(client()).docBody(workspace.workspaceId,boundary.appNpub,docId)
                assertArrayEquals(initial,initialHead.second.bytes)
                assertArrayEquals(initial,readerDocs.objectBytes("docs",docId,initialObject,Sha256Hex.of(initial),initial.size.toLong()))
                assertReaderDenied("private_document_uploads",initialPrivateKey,initialObject,initial)
                val connection=ConnectionRecord.create(origin,npub,service)
                store.writer.saveConnection(connection)
                val targetDoc=DocSaveTarget(connection.id,workspace.workspaceId,boundary.appNpub)
                val saver=DocumentSaver(store.writer.docDraftStore(store.reader),{TowerDocumentSaveApi(TowerAPI(client()))})
                val editor=UUID.randomUUID().toString()
                val inspection=TowerAPI(client()).inspectDocumentEdit(workspace.workspaceId,boundary.appNpub,docId)
                assertTrue(inspection.concurrentSupported)
                saver.acquire(targetDoc,docId,editor)
                saver.renew(targetDoc,docId,editor)
                val edited="# Real document\nEdited exact body Ω".toByteArray()
                val draft=DocDraft(connection.id,workspace.workspaceId,docId,"Real document",edited,"text/markdown",initialHead.first.rowVersion.toInt(),initialHead.second.sha256,initialObject,DocDraft.State.EDITING)
                suspend fun checkConcurrentEditors() {
                val secondDirectory=File(directory,"second-device")
                val secondStore=LocalStore(secondDirectory)
                secondStore.writer.saveConnection(connection)
                val secondSaver=DocumentSaver(secondStore.writer.docDraftStore(secondStore.reader),{TowerDocumentSaveApi(TowerAPI(client()))})
                val secondEditor=UUID.randomUUID().toString()
                val secondDraft=DocDraft(connection.id,workspace.workspaceId,docId,"Concurrent other editor","second editor draft".toByteArray(),"text/markdown",initialHead.first.rowVersion.toInt(),initialHead.second.sha256,initialObject,DocDraft.State.EDITING)
                try {
                secondSaver.acquire(targetDoc,docId,secondEditor)
                val saveContext=FreshCoreDocumentContext(boundary,"docs",docId,UUID.randomUUID().toString())
                val savedDoc=withContext(saveContext) {saver.save(draft,targetDoc,editor)}
                assertTrue("Native DocumentSaver must really save: $savedDoc",savedDoc is DocSaveResult.Saved)
                    val conflict=withContext(FreshCoreDocumentContext(boundary,"docs",docId,UUID.randomUUID().toString())) {secondSaver.save(secondDraft,targetDoc,secondEditor)}
                    assertTrue("Second device conflict must retain edit: $conflict",conflict is DocSaveResult.Recovery)
                    assertArrayEquals(secondDraft.body,secondStore.reader.docDraft(secondDraft.key)!!.body)
                } finally {secondSaver.release(targetDoc,docId,secondEditor);secondStore.close();secondDirectory.deleteRecursively()}
                }
                checkConcurrentEditors()
                assertArrayEquals(edited,TowerAPI(client()).docBody(workspace.workspaceId,boundary.appNpub,docId).second.bytes)
                assertEquals(2,TowerAPI(client()).documentVersions(workspace.workspaceId,boundary.appNpub,docId).size)
                val latest=TowerAPI(client()).docBody(workspace.workspaceId,boundary.appNpub,docId)
                suspend fun checkDocumentComments() {
                val anchor=DocumentAnchor("Edited",1,7,latest.first.rowVersion.toInt())
                val commentRequestId=UUID.randomUUID().toString()
                val metadata=JsonObject(anchor.metadata+jsonObjectOf("client_record_id" to commentRequestId,"comment_status" to "open","mentions" to emptyList<Any>()))
                val docCommentReply=exchange("/docs/$docId/comments",jsonObjectOf("body" to "Native anchored comment","mentions" to emptyList<Any>(),"metadata" to metadata))
                assertEquals(String(docCommentReply.body),200,docCommentReply.status)
                val docComment=CommentRecord.parse(parseJsonObject(docCommentReply.body,"doc comment").obj("comment")!!,CommentRecord.Parent.DOC)
                assertEquals(commentRequestId,docComment.clientRecordId)
                assertEquals(anchor,DocumentAnchor.fromCommentRaw(docComment.raw.toString().toByteArray()))
                val resolvedComment=exchange("/docs/$docId/comments/${docComment.id}",jsonObjectOf("row_version" to docComment.rowVersion,"comment_status" to "resolved"),"PATCH")
                assertEquals(String(resolvedComment.body),200,resolvedComment.status)
                assertEquals("resolved",TowerAPI(client()).docComments(workspace.workspaceId,boundary.appNpub,docId).single().status)
                }
                checkDocumentComments()
                suspend fun checkFailedPublicationRollback() {
                    val unpublished="private bytes must survive failed CAS".toByteArray()
                    val pending=withContext(FreshCoreDocumentContext(boundary,"docs",docId,UUID.randomUUID().toString())) {TowerAPI(client()).store(workspace.workspaceId,boundary.appNpub,unpublished,"text/markdown","private.md",null) { }}
                    val pendingReceipt=parseJsonObject(docClient().loadIntent("object:$pending")!!.toByteArray(),"private pending receipt")
                    val sourceKey=pendingReceipt.string("key")!!
                    val lease=saver.acquire(targetDoc,docId,editor)
                    suspend fun attempted(name:String,proof:EditLease,version:Long) {
                        try {
                            docClient().transaction(name,jsonObjectOf("object" to pending,"version" to version)) {listOf(
                                jsonObjectOf("kind" to "edit_session_assert","table" to "docs","key" to docId,"lease_id" to proof.id,"lease_token" to proof.token,"editor_session_id" to proof.editorSessionId),
                                jsonObjectOf("kind" to "object_publish","source_table" to "private_document_uploads","source_key" to sourceKey,"object_id" to pending,"table" to "docs","key" to docId),
                                docClient().rowOperation("docs",docId,jsonObjectOf("title" to "Must not commit"),null,version.toString()))}
                            fail("publication must roll back")
                        } catch(e:TowerError.Http) {assertEquals(409,e.status)}
                        assertReaderDenied("docs",docId,pending,unpublished)
                        assertReaderDenied("private_document_uploads",sourceKey,pending,unpublished)
                    }
                    attempted("stale-publication-rollback",lease,latest.first.rowVersion-1)
                    val abandoned=TowerAPI(client()).acquireLease(workspace.workspaceId,boundary.appNpub,"document",docId,UUID.randomUUID().toString(),documentProtocol=CONCURRENT_DOCUMENT_EDIT_PROTOCOL)
                    TowerAPI(client()).releaseLease(workspace.workspaceId,boundary.appNpub,abandoned)
                    attempted("released-lease-publication-rollback",abandoned,latest.first.rowVersion)
                    assertEquals(latest.second.storageObjectId,TowerAPI(client()).docBody(workspace.workspaceId,boundary.appNpub,docId).second.storageObjectId)
                }
                checkFailedPublicationRollback()
                suspend fun checkPrivateRecovery():Pair<DocumentRecovery,ByteArray> {
                val divergent=DocDraft(connection.id,workspace.workspaceId,docId,"Recovered title","# Preserved recovery".toByteArray(),"text/markdown",latest.first.rowVersion.toInt(),latest.second.sha256,latest.second.storageObjectId,DocDraft.State.EDITING)
                val recoveryResult=withContext(FreshCoreDocumentContext(boundary,"docs",docId,UUID.randomUUID().toString())) {saver.save(divergent,targetDoc,editor,asRecovery=true)}
                assertTrue(recoveryResult is DocSaveResult.Recovery)
                val recovery=TowerDocumentSaveApi(TowerAPI(client())).recoveries(workspace.workspaceId,boundary.appNpub,docId).single()
                assertArrayEquals(divergent.body,saver.recoveryBody(targetDoc,docId,recovery.id).bytes)
                assertArrayEquals(edited,TowerAPI(client()).docBody(workspace.workspaceId,boundary.appNpub,docId).second.bytes)
                val recoveryRow=docClient().row("doc_recovery_versions",recovery.id)
                val privateKey=recoveryRow.string("private_upload_id")!!
                assertReaderDenied("private_document_uploads",privateKey,recovery.storageObjectId,divergent.body)
                assertReaderDenied("docs",docId,recovery.storageObjectId,divergent.body)
                val recoveryDirectory=File(directory,"recovery-device")
                val recoveryStore=LocalStore(recoveryDirectory)
                try {
                    val recoveryDocuments=FreshCoreDocumentClient(raw,boundary,backend,bundle,{boundary},FreshCoreSqliteIntentStore(recoveryStore))
                    val recoveryTransport=FreshCoreDocumentTransport(FreshCoreTransport(raw,boundary,backend,bundle,{boundary},FreshCoreSqliteIntentStore(recoveryStore)),recoveryDocuments)
                    val recoveryApi=TowerDocumentSaveApi(TowerAPI(TowerClient(origin,recoveryTransport,signer)))
                    val recoveryLease=recoveryApi.acquireDocumentLease(workspace.workspaceId,boundary.appNpub,docId,UUID.randomUUID().toString(),CONCURRENT_DOCUMENT_EDIT_PROTOCOL)
                    try {recoveryApi.resolveRecovery(workspace.workspaceId,boundary.appNpub,docId,recovery.id,true,latest.first.rowVersion.toInt(),latest.second.sha256,recoveryLease.token)}
                    finally {recoveryApi.releaseLease(workspace.workspaceId,boundary.appNpub,recoveryLease)}
                } finally {recoveryStore.close();recoveryDirectory.deleteRecursively()}
                assertArrayEquals(divergent.body,readerDocs.objectBytes("docs",docId,recovery.storageObjectId,Sha256Hex.of(divergent.body),divergent.body.size.toLong()))
                assertReaderDenied("private_document_uploads",privateKey,recovery.storageObjectId,divergent.body)
                assertEquals(recovery.storageObjectId,TowerAPI(client()).docBody(workspace.workspaceId,boundary.appNpub,docId).second.storageObjectId)
                assertArrayEquals(divergent.body,TowerAPI(client()).docBody(workspace.workspaceId,boundary.appNpub,docId).second.bytes)
                assertTrue(TowerDocumentSaveApi(TowerAPI(client())).recoveries(workspace.workspaceId,boundary.appNpub,docId).isEmpty())
                saver.release(targetDoc,docId,editor)
                return recovery to divergent.body
                }
                val (recovery,recoveryBytes)=checkPrivateRecovery()
                suspend fun checkOfflineReopen() {
                val offlineHead=TowerAPI(client()).docBody(workspace.workspaceId,boundary.appNpub,docId)
                val offlineDraft=DocDraft(connection.id,workspace.workspaceId,docId,"Offline edit","offline survives".toByteArray(),"text/markdown",offlineHead.first.rowVersion.toInt(),offlineHead.second.sha256,offlineHead.second.storageObjectId,DocDraft.State.EDITING)
                store.writer.docDraftStore(store.reader).saveDocDraft(offlineDraft)
                offline=true
                assertTrue(withContext(FreshCoreDocumentContext(boundary,"docs",docId,UUID.randomUUID().toString())) {saver.save(offlineDraft,targetDoc,UUID.randomUUID().toString())} is DocSaveResult.NotSaved)
                offline=false
                store.close();store=LocalStore(directory);adapted=adapter()
                assertArrayEquals(offlineDraft.body,store.reader.docDraft(offlineDraft.key)!!.body)
                }
                checkOfflineReopen()
                return Triple(docId,recovery.storageObjectId,recoveryBytes)

                }
                suspend fun checkRevocation() {
                val readerSecret=ByteArray(32).also {do{SecureRandom().nextBytes(it)}while(!NostrKeys.isValidSecret(it))}
                try {
                    val readerNpub=NostrKeys.npub(NostrKeys.publicKeyHex(readerSecret))!!
                    backend.changeAuthority(backend.authorityIntent(workspace.workspaceId,backend.authority(workspace.workspaceId).revision,listOf(CoreAuthorityOperation.AddMember(readerNpub))))
                    val readerActor=backend.authority(workspace.workspaceId).members.single {it.npub==readerNpub}.actorId
                    suspend fun grants(values:List<JsonObject>,key:String) {
                        val graph=parseJsonObject(docClient().exchange("GET","/resources/graph").body,"graph")
                        val resource=graph.objects("resources")!!.single {it.string("id")==channel.id}
                        docClient().transaction(key,jsonObjectOf("grants" to values)) {listOf(jsonObjectOf("kind" to "resource_grants","resource_id" to channel.id,"expected_revision" to resource.string("revision"),"grants" to values))}
                    }
                    grants(listOf(jsonObjectOf("principal_type" to "actor","principal_id" to readerActor,"read" to true,"write" to false,"manage" to false)),"grant-reader")
                    val readerSigner=EventSigner {NostrKeys.sign(it,readerSecret)}
                    val readerRaw=TowerClient(origin,transport,readerSigner)
                    val readerBoundary=boundary.copy(signerNpub=readerNpub)
                    val readerBackend=CoreBackendApi(readerRaw,CoreBackendBoundary(origin.url,readerNpub),service) {CoreBackendBoundary(origin.url,readerNpub)}
                    val readerDocs=FreshCoreDocumentClient(readerRaw,readerBoundary,readerBackend,bundle,{readerBoundary},FreshCoreSqliteIntentStore(store))
                    val (publishedDoc,publishedObject,publishedBytes)=checkDocumentJourney(readerDocs)
                    assertArrayEquals(newer,readerDocs.objectBytes("files",fileId,nextObject,Sha256Hex.of(newer),newer.size.toLong()))
                    grants(emptyList(),"revoke-reader")
                    try {readerDocs.objectBytes("docs",publishedDoc,publishedObject,Sha256Hex.of(publishedBytes),publishedBytes.size.toLong());fail("revoked published object read")}catch(e:TowerError.Http){assertEquals(404,e.status)}
                    try {readerDocs.objectBytes("files",fileId,nextObject,Sha256Hex.of(newer),newer.size.toLong());fail("revoked object read")}catch(e:TowerError.Http){assertEquals(404,e.status)}
                } finally {readerSecret.fill(0)}
                }
                checkRevocation()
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
