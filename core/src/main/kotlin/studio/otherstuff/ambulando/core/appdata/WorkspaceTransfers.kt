package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import studio.otherstuff.ambulando.core.crypto.NIP98
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import studio.otherstuff.ambulando.core.nostr.Hex
import studio.otherstuff.ambulando.core.transport.*
import java.io.*
import java.util.Base64
import java.util.concurrent.TimeUnit

class RecordingExpired : IOException("Recording backup expired")

/** Explicit runtime binding. A missing or denied capability never switches API families. */
class WorkspaceTransfers private constructor(
    private val boundary:WorkspaceBoundary,
    private val client:TowerClient,
    private val docs:FreshCoreDocumentClient?,
    private val chat:FreshCoreMessagingTransport?,
    private val guard:suspend ()->Unit,
    private val objectClient:OkHttpClient=unsigned,
) {
    internal constructor(docs:FreshCoreDocumentClient,chat:FreshCoreMessagingTransport):
        this(docs.boundary,docs.client,docs,chat,docs::guard)
    internal constructor(boundary:WorkspaceBoundary,client:TowerClient,objectClient:OkHttpClient=unsigned,guard:suspend ()->Unit):
        this(boundary,client,null,null,guard,objectClient) {
        require(client.origin.url==boundary.origin)
    }
    val typed get()=docs==null
    private fun channelBase(channel:String)=TowerAPI.base(boundary.workspaceId)+"/channels/${TowerAPI.uuid(channel)}/objects"
    private fun filePath(file:FileRecord,id:String)=if(typed) channelBase(file.channelId)+"/$id"
        else "/tables/files/rows/${TowerAPI.uuid(file.id)}/objects/$id"
    val panel=TransferPanel()
    private companion object {
        val unsigned=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .callTimeout(3,TimeUnit.MINUTES).retryOnConnectionFailure(false).build()
    }

    private suspend fun requireAvailable(size:Long,channel:String?=null) {
        require(size in 1..MAX_TRANSFER)
        guard()
        if(docs==null) {
            // Channel capabilities authorize attachment creation. Read-only members
            // instead use the channel read route which checks the published link.
            if(channel==null) return
            val reply=signed("GET",channelBase(channel)+"/capabilities")
            val feature=parseJsonObject(reply.body,"transfer capabilities").objects("features")
                ?.singleOrNull { it.string("id")=="app-resource-multipart.v1" }
            require(feature!=null && feature.bool("ready")==true && feature["version"]?.jsonPrimitive?.longOrNull==1L &&
                feature["part_bytes"]?.jsonPrimitive?.longOrNull==PART_BYTES.toLong() &&
                size<=(feature["max_bytes"]?.jsonPrimitive?.longOrNull ?: 0L)) {"Channel transfers unavailable"}
            return
        }
        val caps=docs.backend.capabilities(boundary.workspaceId)
        val feature="app-resource-multipart.v1"
        caps.requireSupported(mapOf(feature to 1L))
        val limits=caps.features.getValue(feature)
        require(!caps.privateContentEncryption && limits.partBytes==PART_BYTES.toLong() &&
            size in 1..minOf(MAX_TRANSFER,limits.maxBytes ?: 0L)) {"Multipart unavailable"}
    }

    private suspend fun signed(method:String,path:String,body:JsonObject?=null,range:String?=null):HttpResponse {
        guard()
        val url=if(docs==null) client.origin.url(path) else boundary.origin+docs.base+path
        val bytes=body?.toString()?.toByteArray()
        val requestSigner = studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceGuard.checkUrl(
            client, url, method, bytes, boundary, docs?.signer ?: requireNotNull(client.signer),
        )
        val headers=mutableMapOf("Authorization" to NIP98.authorization(url,method,bytes,requestSigner),
            "Content-Type" to "application/json",
            "Accept" to if(range==null) "application/json" else "application/octet-stream")
        if(docs==null) headers[TowerClient.APP_NPUB_HEADER]=boundary.appNpub
        else headers[AppDataApi.PROFILE_HEADER]=docs.profile
        if(range!=null) headers["Range"]=range
        guard()
        val result=try {
            client.transport.send(HttpRequest(method,url,headers,bytes))
        } catch(_:IOException) { throw IOException("Transfer interrupted") }
        guard()
        if(result.status !in 200..299) throw TowerError.Http(result.status,null,"transfer")
        return result
    }

    private fun remote(table:String,row:String)=object:MultipartRemote {
        val base=if(typed) channelBase(row)+"/multipart" else "/tables/$table/rows/${TowerAPI.uuid(row)}/objects/multipart"
        override suspend fun request(method:String,suffix:String,body:JsonObject?):JsonObject {
            var retries=0
            while(true) {
                try { return parseJsonObject(signed(method,base+suffix,body).body,"multipart") }
                catch(e:TowerError.Http) { if(e.status !in listOf(429,502,503,504) || retries>=3) throw e }
                catch(e:IOException) { if(retries>=3) throw e }
                delay(1000L shl retries++)
            }
        }
        override suspend fun put(ticket:JsonObject,file:File,offset:Long,size:Int,hash:String) {
            guard()
            val url=TransferPolicy.validate(requireNotNull(ticket.string("url")),java.net.URI(boundary.origin).host)
            val checksum=Base64.getEncoder().encodeToString(requireNotNull(Hex.decode(hash)))
            val header="x-amz-checksum-sha256"
            require(ticket.obj("headers")==jsonObjectOf(header to checksum))
            val context=currentCoroutineContext()
            val body=object:RequestBody() {
                override fun contentLength()=size.toLong()
                override fun contentType():okhttp3.MediaType?=null
                override fun writeTo(sink:BufferedSink) {
                    RandomAccessFile(file,"r").use { source ->
                        source.seek(offset)
                        val buffer=ByteArray(65536)
                        var left=size
                        while(left>0) {
                            context.ensureActive()
                            val n=minOf(left,buffer.size)
                            source.readFully(buffer,0,n)
                            sink.write(buffer,0,n)
                            left-=n
                        }
                    }
                }
            }
            val call=objectClient.newCall(Request.Builder().url(url).header(header,checksum).put(body).build())
            val status=try { call.execute().use { it.code } } catch(_:IOException) { throw IOException("Part interrupted") }
            if(status==403) throw ExpiredTicket()
            if(status !in 200..299) throw IOException("Part rejected ($status)")
            guard()
        }
    }

    private suspend fun uploadChannel(channel:String,mutation:String,file:File,name:String,type:String,sha:String):String {
        requireAvailable(file.length(),channel)
        val identity=jsonObjectOf("client_mutation_id" to TowerAPI.uuid(mutation),"file_name" to name.take(128),
            "content_type" to type.substringBefore(';'),"size_bytes" to file.length(),"sha256_hex" to sha)
        val result=remote("channels",channel).upload(file,identity,panel)
        return requireNotNull(result.string("object_id"))
    }

    suspend fun backupRecording(channel: String, mutation: String, file: File,
                                session: suspend (String) -> Unit, confirmed: suspend (Long) -> Unit) {
        require(typed)
        requireAvailable(file.length(), channel)
        remote("channels", channel).recording(file, mutation, panel, null, session, confirmed)
    }

    suspend fun abortRecording(channel: String, session: String) {
        require(typed)
        remote("channels", channel).request("DELETE", "/${TowerAPI.uuid(session)}")
    }

    /** PG owns the active-note uniqueness constraint. A retry after a lost response
     * reconciles by the original completed object, never a new upload mutation. */
    suspend fun publishRecording(
        channel: String, thread: String?, mutation: String, file: File, durationMillis: Long,
        liveBackup: Boolean = false, session: suspend (String) -> Unit = {},
    ): FileRecord {
        require(typed)
        val sha=withContext(Dispatchers.IO) { studio.otherstuff.ambulando.core.nostr.Sha256Hex.ofFile(file) }
        val type = if (liveBackup) "audio/aac" else "audio/mp4"
        val name = "Voice-$mutation." + if (liveBackup) "aac" else "m4a"
        val id = if (liveBackup) {
            requireAvailable(file.length(), channel)
            try {
                remote("channels", channel).recording(file, mutation, panel, sha, session)
            } catch (e: TowerError.Http) {
                if (e.status == 410) throw RecordingExpired()
                throw e
            }
        } else uploadChannel(channel,mutation,file,name,type,sha)
        val path=TowerAPI.base(boundary.workspaceId)+"/channels/${TowerAPI.uuid(channel)}/audio-notes"
        val body=buildJsonObject {
            put("storage_object_id",id)
            put("mime_type",type)
            put("size_bytes",file.length())
            put("duration_seconds",durationMillis/1000.0)
            put("title",name)
            if(thread!=null) put("thread_id",TowerAPI.uuid(thread))
        }
        val row=try {
            parseJsonObject(signed("POST",path,body).body,"audio note").obj("audio_note")
        } catch(e:TowerError.Http) {
            if(e.status!=409) throw e
            parseJsonObject(signed("GET",path).body,"audio notes").objects("audio_notes")
                ?.singleOrNull { it.string("storage_object_id")==id }
        }
        require(row!=null && row.string("workspace_id")==boundary.workspaceId && row.string("channel_id")==channel &&
            row.string("storage_object_id")==id && row.string("mime_type")==type &&
            row.string("thread_id")==thread && flexibleLong(row["size_bytes"])==file.length() && row.string("record_state")=="active")
        return FileRecord(boundary.workspaceId,TowerAPI.uuid(row.string("id")!!),row.string("scope_id"),channel,null,id,name,
            contentType=type,sizeBytes=file.length(),sha256=sha,createdAt=row.string("created_at").orEmpty(),
            updatedAt=row.string("updated_at").orEmpty(),raw=row)
    }

    suspend fun uploadFile(channel:String,mutation:String,file:File,name:String,type:String,sha:String):String {
        if(docs==null) return uploadChannel(channel,mutation,file,name,type,sha)
        val context=requireNotNull(currentCoroutineContext()[FreshCoreDocumentContext])
        require(context.clientMutationId==mutation)
        require(context.table=="files" && context.boundary==boundary)
        requireAvailable(file.length())
        val identity=jsonObjectOf("client_mutation_id" to context.clientMutationId,"file_name" to name.take(128),
            "content_type" to type,"size_bytes" to file.length(),"sha256_hex" to sha)
        val result=remote("files",context.recordId).upload(file,identity,panel)
        val id=requireNotNull(result.string("object_id"))
        val descriptor=jsonObjectOf("table" to "files","key" to context.recordId,"object_id" to id,
            "identity" to identity,"completed_at" to result.string("completed_at"),"multipart" to true).toString()
        val previous=docs.loadIntent("object:$id")
        if(previous==null) docs.persistIntent("object:$id",null,descriptor) else require(previous==descriptor)
        return id
    }

    suspend fun uploadChat(job:studio.otherstuff.ambulando.core.chat.ComposerUploadJob):String {
        require(job.target.workspaceId==boundary.workspaceId && job.appNpub==boundary.appNpub)
        if(chat==null) return uploadChannel(job.target.channelId,job.id,job.staged,job.filename,job.mimeType,job.sha256)
        requireAvailable(job.staged.length())
        return chat.multipart(job) { row,identity -> remote("private_message_uploads",row).upload(job.staged,identity,panel) }
    }

    /** Media decoders request arbitrary positions. Reauthorize each bounded window. */
    suspend fun media(file:FileRecord):TransferWindow {
        require(file.workspaceId==boundary.workspaceId && !file.accessRemoved)
        val size=requireNotNull(file.sizeBytes)
        requireAvailable(size)
        val path=filePath(file,TowerAPI.uuid(requireNotNull(file.storageObjectId)))
        return TransferWindow(size) { start,end ->
            guard()
            if(panel.wifiOnly.value && !panel.onWifi()) throw IOException("Wi-Fi required")
            signed("GET",path,range="bytes=$start-$end")
        }
    }

    suspend fun downloadMessage(channel:String,attachment:MessageAttachment,target:File) {
        if(!typed) {
            require(downloadAttachment(attachment.storageObjectId,target))
            return
        }
        val id=TowerAPI.uuid(attachment.storageObjectId)
        val path=channelBase(channel)+"/$id"
        val size=requireNotNull(attachment.sizeBytes)
        val hash=attachment.sha256 ?: run {
            val head=signed("GET",path,range="bytes=0-0")
            checkRange(head,0,0,size)
            requireNotNull(head.header("X-Wingman-Sha256"))
        }
        save(path,id,size,hash,attachment.filename,target)
    }

    suspend fun downloadAttachment(objectId:String,target:File):Boolean {
        val id=TowerAPI.uuid(objectId)
        if(chat==null) return false
        val binding=chat.privateBinding(id)
        val row=if(binding!=null) binding.obj("identity")!! else {
            val attachment=chat.messaging.rows("message_attachments","storage_object_id",id)
                .firstOrNull { it.string("deleted_at")==null && it.string("storage_object_id")==id } ?: return false
            if((flexibleLong(attachment["size_bytes"]) ?: 0)<=PART_BYTES) return false
            val message=chat.messaging.row("messages",TowerAPI.uuid(attachment.string("message_id")!!))
            FreshCoreMessagingRouting.verifyAttachment(boundary,message,attachment)
            attachment
        }
        val size=flexibleLong(row["size_bytes"]) ?: return false
        if(size<=PART_BYTES) return false
        val table=if(binding!=null) "private_message_uploads" else "message_attachments"
        val key=TowerAPI.uuid((binding ?: row).string("id")!!)
        save("/tables/$table/rows/$key/objects/$id",id,size,row.string("sha256_hex")!!,
            row.string("file_name") ?: row.string("display_name") ?: "Attachment",target)
        return true
    }

    suspend fun download(file:FileRecord,target:File,versionId:String?=null):File {
        require(file.workspaceId==boundary.workspaceId)
        val total=requireNotNull(file.sizeBytes)
        val id=TowerAPI.uuid(requireNotNull(file.storageObjectId))
        val path=if(typed) {
            val version=versionId?.let { "/versions/${TowerAPI.uuid(it)}" }.orEmpty()
            TowerAPI.base(boundary.workspaceId)+"/files/${TowerAPI.uuid(file.id)}$version/object"
        } else filePath(file,id)
        return save(path,id,total,requireNotNull(file.sha256),file.displayName,target)
    }

    private suspend fun save(path:String,id:String,total:Long,sha:String,name:String,target:File):File=withContext(Dispatchers.IO) {
        requireAvailable(total)
        val start=System.nanoTime()
        target.parentFile!!.mkdirs()
        val temp=File.createTempFile("transfer-", ".partial",target.parentFile)
        try {
            panel.rows.update { it+(id to TransferProgress(name,total)) }
            panel.started()
            val digest=java.security.MessageDigest.getInstance("SHA-256")
            temp.outputStream().use { out ->
                var offset=0L
                while(offset<total) {
                    panel.checkpoint(id)
                    val end=minOf(total,offset+1024*1024)-1
                    val response=signed("GET",path,range="bytes=$offset-$end")
                    checkRange(response,offset,end,total)
                    digest.update(response.body)
                    out.write(response.body)
                    offset=end+1
                    panel.rows.update { it+(id to TransferProgress(name,total,offset,
                        offset*1000/maxOf(1,(System.nanoTime()-start)/1_000_000),"Downloading")) }
                }
                out.fd.sync()
            }
            require(Hex.encode(digest.digest())==sha) {"File integrity check failed"}
            guard()
            check(temp.renameTo(target))
            target
        } finally { temp.delete(); panel.clear(id) }
    }
}
