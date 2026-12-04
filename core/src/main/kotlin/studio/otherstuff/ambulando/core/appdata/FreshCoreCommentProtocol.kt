package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/** Versioned, detached proof: the canonical body exists only in the comment row.
 * An editor signs as themselves; immutable record authorship is never rewritten. */
object FreshCoreCommentProtocol {
    const val KEY="authored_comment_v1"
    private fun parentColumn(table:String)=when(table) {"task_comments"->"task_id";"doc_comments"->"doc_id";"file_comments"->"file_id";else->throw TowerError.Malformed("comment source table")}
    private fun tags(boundary:WorkspaceBoundary,table:String,parent:String,channel:String,id:String,version:String,body:String)=linkedMapOf(
        "protocol" to "flightdeck_pg_message_instruction","purpose" to "ambulando_comment_v1","body_sha256" to Sha256Hex.of(body),
        "workspace_id" to boundary.workspaceId,"app_npub" to boundary.appNpub,"record_id" to id,"channel_id" to channel,
        "source_table" to table,"parent_id" to parent,"source_row_version" to version)
    private fun visible(body:String)=Regex("@\\[([^\\]\\r\\n]+)]\\(mention:(person|agent):([^()\\s]+)\\)").findAll(body)
        .map {jsonObjectOf("type" to it.groupValues[2],"npub" to it.groupValues[3],"label" to it.groupValues[1])}.distinctBy {it.string("type") to it.string("npub")}.toList()
    fun normalize(body:String,metadata:JsonObject,supplied:JsonElement?):JsonObject {
        if(body.length>32768) throw TowerError.Malformed("comment body length")
        val mentions=FreshCoreMessagingProtocol.mentions(body,jsonObjectOf("mentions" to (supplied ?: JsonArray(visible(body)))))
        val result=JsonObject(metadata-KEY-"mentions"+jsonObjectOf("mentions" to mentions))
        if(result.toString().length>32768) throw TowerError.Http(422,"comment_metadata_limit",null)
        return result
    }
    suspend fun prepare(boundary:WorkspaceBoundary,table:String,parent:String,channel:String,id:String,resultVersion:String,body:String,
        metadata:JsonObject,supplied:JsonElement?,signer:EventSigner):JsonObject {
        parentColumn(table);listOf(parent,channel,id).forEach(FreshCoreMessagingProtocol::uuid)
        InboxCommands.counter(JsonPrimitive(resultVersion));if(resultVersion=="0" || body.length>32768) throw TowerError.Malformed("comment body/version")
        val normalized=normalize(body,metadata,supplied)
        if(normalized.objects("mentions")?.any {it.string("type")=="agent"}==true) throw TowerError.Http(422,"fresh_agent_comment_execution_unavailable","Agent mentions in comments are not supported yet. Send the agent a channel message.")
        val event=signer.sign(NostrEventTemplate(33358,tags(boundary,table,parent,channel,id,resultVersion,body).map {(key,value)->listOf(key,value)},body))
        if(!SignatureVerifier.verify(event) || NostrKeys.npub(event.pubkey)!=boundary.signerNpub) throw TowerError.Malformed("comment signer")
        val detached=JsonObject(event.toJsonObject()-"content")
        val result=JsonObject(normalized+jsonObjectOf(KEY to jsonObjectOf("version" to 1,"event" to detached)))
        if(result.toString().length>32768) throw TowerError.Http(422,"comment_metadata_limit",null)
        return result
    }
    data class Verified(val event:NostrEvent,val mentions:List<JsonObject>,val actorNpub:String)
    /** Caller resolves [updaterNpub] from CURRENT core authority and fetches the
     * row and parent under its own current ACL. Metadata is never actor authority. */
    fun verify(boundary:WorkspaceBoundary,table:String,row:JsonObject,updaterNpub:String):Verified {
        fun refuse():Nothing=throw TowerError.Malformed("detached comment proof")
        if(row.string("workspace_id")!=boundary.workspaceId || row.string("deleted_at")!=null || row.string("updated_by_actor_id")==null) refuse()
        val body=row.string("body") ?: refuse();if(body.length>32768) refuse()
        val metadata=row.string("metadata_json")?.let {parseJsonObjectOrNull(it.toByteArray())} ?: refuse()
        val proof=metadata.obj(KEY) ?: refuse()
        if(proof.keys!=setOf("version","event") || proof["version"]!=JsonPrimitive(1)) refuse()
        val detached=proof.obj("event") ?: refuse()
        if(detached.keys!=setOf("id","pubkey","created_at","kind","tags","sig")) refuse()
        val event=try {WireJson.decodeFromString<NostrEvent>(JsonObject(detached+("content" to JsonPrimitive(body))).toString())} catch(_:Exception) {refuse()}
        if(event.kind!=33358 || !SignatureVerifier.verify(event) || NostrKeys.npub(event.pubkey)!=updaterNpub) refuse()
        val expected=tags(boundary,table,row.string(parentColumn(table)) ?: refuse(),row.string("container_id") ?: refuse(),row.string("id") ?: refuse(),AppDataRow(row).rowVersionText,body)
        if(event.tags.size!=expected.size || expected.any {(key,value)->event.tags.filter {it.firstOrNull()==key}!=listOf(listOf(key,value))}) refuse()
        val mentions=try {FreshCoreMessagingProtocol.mentions(body,jsonObjectOf("mentions" to metadata["mentions"]))} catch(_:Exception) {refuse()}
        return Verified(event,mentions,updaterNpub)
    }
}
