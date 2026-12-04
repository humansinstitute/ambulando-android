package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Explicit fresh-profile File producers. A durable allocation precedes every targetless native upload. */
class FreshCoreNativeFiles(
    val boundary: WorkspaceBoundary, private val intents: FreshCoreIntentStore,
    private val begin: FreshCoreDocumentBegin, private val current: suspend () -> Unit,
) {
    companion object { private val locks=ConcurrentHashMap<String,Mutex>() }
    suspend fun ensureDmScope(api:TowerAPI,viewer:String):ScopeRecord {
        current();require(viewer==boundary.signerNpub)
        val id=FreshCoreCanonicalIds.directMessageScope(boundary.workspaceId,boundary.appNpub,viewer)
        val response=api.client.exchange("POST",TowerAPI.base(boundary.workspaceId)+"/scopes",boundary.appNpub,
            jsonObjectOf("id" to id,"client_request_id" to id,"name" to "DMs","description" to "Direct message conversations","kind" to "dm").toString().toByteArray())
        if(response.status !in 200..299) throw TowerError.Http(response.status,parseJsonObjectOrNull(response.body)?.string("code"),null)
        current()
        return ScopeRecord.parse(parseJsonObject(response.body,"direct message scope").obj("scope") ?: throw TowerError.Malformed("direct message scope")).also {
            if(it.id!=id || it.workspaceId!=boundary.workspaceId || it.kind!="dm") throw TowerError.Malformed("direct message scope identity")
        }
    }
    suspend fun create(api:TowerAPI,channel:String,name:String,type:String,bytes:ByteArray,metadata:JsonObject):FileRecord {
        val identity=jsonObjectOf("channel_id" to channel,"name" to name,"type" to type,"sha256" to Sha256Hex.of(bytes),"metadata" to metadata)
        val key="native-file-create:"+Sha256Hex.of(identity.toString())
        return locks.computeIfAbsent(boundary.id+key) {Mutex()}.withLock {
            current(); require(api.client.origin.url==boundary.origin)
            var previous=intents.load(boundary,key);current()
            var state=previous?.let {parseJsonObject(it.toByteArray(),"native file allocation")}
            if(state==null || state.bool("completed")==true) {
                val next=jsonObjectOf("record_id" to UUID.randomUUID().toString(),"mutation_id" to UUID.randomUUID().toString(),"identity" to identity,"completed" to false)
                if(!intents.compareAndSet(boundary,key,previous,next.toString())) throw TowerError.Http(409,"native_file_allocation_conflict",null)
                previous=next.toString();state=next
            }
            require(state.obj("identity")==identity)
            val context=FreshCoreDocumentContext(boundary,"files",state.string("record_id")!!,state.string("mutation_id")!!)
            val file=withContext(context) {
                current();begin(context,channel,name,type,metadata);current()
                val objectId=api.store(boundary.workspaceId,boundary.appNpub,bytes,type,name,null) {}
                current()
                val response=api.client.exchange("POST",TowerAPI.base(boundary.workspaceId)+"/channels/${TowerAPI.uuid(channel)}/files",boundary.appNpub,
                    jsonObjectOf("storage_object_id" to objectId,"display_name" to name,"metadata" to metadata).toString().toByteArray())
                if(response.status !in 200..299) throw TowerError.Http(response.status,parseJsonObjectOrNull(response.body)?.string("code"),null)
                current()
                FileRecord.parse(parseJsonObject(response.body,"native file").obj("file") ?: throw TowerError.Malformed("native file")).also {
                    if(it.id!=context.recordId || it.workspaceId!=boundary.workspaceId || it.channelId!=channel || it.storageObjectId!=objectId) throw TowerError.Malformed("native file identity")
                }
            }
            current()
            val done=JsonObject(state+("completed" to JsonPrimitive(true))).toString()
            if(!intents.compareAndSet(boundary,key,previous,done)) throw TowerError.Http(409,"native_file_receipt_conflict",null)
            file
        }
    }
    suspend fun save(api:TowerAPI,file:String,baseVersion:String,name:String,type:String,bytes:ByteArray):VersionOutcome {
        current();require(api.client.origin.url==boundary.origin)
        val mutation=UUID.nameUUIDFromBytes("${boundary.workspaceId}|${boundary.appNpub}|native-file-save.v1|$file|$baseVersion|${Sha256Hex.of(bytes)}|$name|$type".toByteArray(Charsets.UTF_8)).toString()
        return withContext(FreshCoreDocumentContext(boundary,"files",file,mutation)) {
            val objectId=api.store(boundary.workspaceId,boundary.appNpub,bytes,type,name,null) {}
            current()
            api.addFileVersion(boundary.workspaceId,boundary.appNpub,file,baseVersion,objectId,mutation).also {current()}
        }
    }
}
