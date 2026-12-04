package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.transport.*
import java.util.UUID

/** Native text attachment lineage uses ordinary canonical Files and immutable versions.
 * Original message/object remain unchanged. All uploads stay private until accepted CAS publication. */
internal class FreshCoreMessagingLineage(private val owner: FreshCoreMessagingTransport) {
    private val client get() = owner.messaging
    private val boundary get() = owner.boundary
    private fun uuid(value: String) = FreshCoreMessagingProtocol.uuid(value)
    private fun fail(code: String,status: Int=422): Nothing = throw TowerError.Http(status,code,null)
    private fun stable(key: String) = FreshCoreCanonicalIds.lineage(boundary.workspaceId,boundary.appNpub,key)
    private fun version(row: JsonObject) = row["row_version"]!!.jsonPrimitive.content
    private fun metadata(row: JsonObject) = row.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"fresh lineage metadata") } ?: JsonObject(emptyMap())
    private fun response(body: JsonObject,status: Int=200) = HttpResponse(status,body.toString().toByteArray())
    suspend fun handles(p: List<String>,method: String,q: Map<String,String>,input: JsonObject): Boolean {
        if(p.size==3 && p[0]=="channels" && p[2]=="files") return if(method=="GET") "origin_message_id" in q || "origin_storage_object_id" in q else method=="POST" && input.obj("metadata")?.obj("text_attachment_lineage") != null
        if(p.size in 2..3 && p[0]=="files" && (method=="PATCH" || method=="POST" && p.getOrNull(2)=="versions")) {
            val row = client.row("files",uuid(p[1])); return metadata(row).obj("text_attachment_lineage") != null
        }
        return false
    }
    private fun lineage(input: JsonObject): JsonObject {
        FreshCoreMessagingProtocol.closed(input,"v","origin_message_id","origin_storage_object_id","origin_filename")
        if(flexibleLong(input["v"])!=1L || input.string("origin_filename").isNullOrBlank()) fail("fresh_text_lineage_identity")
        uuid(input.string("origin_message_id") ?: throw TowerError.UnsafePath);uuid(input.string("origin_storage_object_id") ?: throw TowerError.UnsafePath)
        return input
    }
    private suspend fun source(channel: String,lineage: JsonObject) {
        val message = client.row("messages",lineage.string("origin_message_id")!!)
        if(message.string("container_id") != channel || message.string("deleted_at") != null) fail("fresh_text_lineage_source",404)
        val attachments = client.rows("message_attachments","message_id",lineage.string("origin_message_id")!!)
        val attachment = attachments.singleOrNull { it.string("storage_object_id") == lineage.string("origin_storage_object_id") && it.string("deleted_at")==null } ?: fail("fresh_text_lineage_source",404)
        FreshCoreMessagingRouting.verifyAttachment(boundary,message,attachment)
        if(attachment.string("container_id") != channel || attachment.string("display_name") != lineage.string("origin_filename")) fail("fresh_text_lineage_source",404)
        val type=attachment.string("content_type") ?: ""
        if(!type.startsWith("text/") && type !in setOf("application/json","application/xml","application/javascript")) fail("fresh_text_lineage_type")
    }
    suspend fun send(p: List<String>,method: String,q: Map<String,String>,input: JsonObject): HttpResponse {
        if(p[0]=="channels" && method=="GET") {
            if(q.keys.any {it !in setOf("origin_message_id","origin_storage_object_id","limit","archived")}) throw TowerError.UnsafePath
            val channel=uuid(p[1]);val originMessage=uuid(q["origin_message_id"] ?: throw TowerError.UnsafePath);val objectId=uuid(q["origin_storage_object_id"] ?: throw TowerError.UnsafePath)
            client.row("channels",channel)
            val rows=client.rows("files","container_id",channel).filter { row ->
                val lineage=metadata(row).obj("text_attachment_lineage")
                row.string("deleted_at")==null && row.string("content_state")=="ready" && lineage?.string("origin_message_id")==originMessage && lineage.string("origin_storage_object_id")==objectId &&
                    ((row.string("archived_at")!=null) == (q["archived"]=="true"))
            }
            if(rows.size>1) throw TowerError.Malformed("fresh duplicate text lineage")
            return response(jsonObjectOf("files" to rows.map { project(it) },"next_cursor" to null))
        }
        if(q.isNotEmpty()) throw TowerError.UnsafePath
        if(p[0]=="channels") {
            FreshCoreMessagingProtocol.closed(input,"storage_object_id","display_name","metadata")
            val channel=uuid(p[1]); val meta=input.obj("metadata") ?: throw TowerError.Malformed("fresh lineage metadata")
            val lineage=lineage(meta.obj("text_attachment_lineage") ?: throw TowerError.Malformed("fresh lineage"))
            source(channel,lineage)
            val id=stable("$channel:${lineage.string("origin_message_id")}:${lineage.string("origin_storage_object_id")}")
            val existing=try {client.row("files",id)}catch(e:TowerError.Http){if(e.status!=404)throw e;null}
            if(existing?.string("content_state")=="ready") {
                if(existing.string("storage_object_id")==input.string("storage_object_id")) return response(jsonObjectOf("file" to project(existing),"idempotent_replay" to true))
                return response(jsonObjectOf("code" to "lineage_file_exists","file" to project(existing)),409)
            }
            val binding=owner.privateBinding(uuid(input.string("storage_object_id") ?: throw TowerError.UnsafePath)) ?: fail("fresh_lineage_private_object_required",404)
            if(binding.string("channel_id")!=channel) fail("fresh_lineage_upload_channel")
            val identity=binding.obj("identity")!!
            client.transaction("lineage-begin:$id",jsonObjectOf("channel" to channel,"lineage" to lineage,"name" to input.string("display_name"))) {
                listOf(client.rowOperation("files",id,jsonObjectOf("display_name" to input.string("display_name"),"storage_object_id" to null,"content_type" to identity.string("content_type"),
                    "sha256_hex" to "","size_bytes" to 0,"current_version_id" to null,"content_state" to "uploading","metadata_json" to meta.toString()),channel))
            }
            return publish(id,input,binding,true)
        }
        val id=uuid(p[1]);val head=client.row("files",id)
        val lineage=lineage(metadata(head).obj("text_attachment_lineage") ?: throw TowerError.Malformed("fresh lineage"))
        source(head.string("container_id")!!,lineage)
        if(method=="PATCH") {
            FreshCoreMessagingProtocol.closed(input,"display_name","row_version")
            val expected=flexibleLong(input["row_version"])?.takeIf {it>0}?.toString() ?: fail("fresh_lineage_version_required")
            val name=input.string("display_name")?.takeIf {it.isNotBlank() && it.length<=512} ?: fail("fresh_lineage_name")
            val result=client.transaction("lineage-rename:$id:$expected",input) {
                listOf(client.rowOperation("files",id,jsonObjectOf("display_name" to name),null,expected))
            }
            return response(jsonObjectOf("file" to project(result.objects("results")!!.single().obj("row")!!)))
        }
        FreshCoreMessagingProtocol.closed(input,"base_version_id","storage_object_id","client_mutation_id")
        val binding=owner.privateBinding(uuid(input.string("storage_object_id") ?: throw TowerError.UnsafePath)) ?: fail("fresh_lineage_private_object_required",404)
        return publish(id,input,binding,false)
    }
    private suspend fun project(row: JsonObject): JsonObject {
        val graph=client.graph();val authority=client.authority();val container=row.string("container_id")!!
        val resource=graph.objects("resources")!!.single {it.string("id")==container}
        val author=authority.members.singleOrNull {it.actorId==row.string("created_by_actor_id")}?.npub
        return JsonObject(row+jsonObjectOf("channel_id" to container,"scope_id" to resource.string("parent_resource_id"),"metadata" to metadata(row),"created_by_actor_npub" to author,
            "record_state" to if(row.string("deleted_at")!=null) "deleted" else "active","current_version" to jsonObjectOf("id" to row.string("current_version_id"),"content_type" to row.string("content_type"),"sha256_hex" to row.string("sha256_hex"),"size_bytes" to row["size_bytes"])))
    }
    private suspend fun publish(id: String,input: JsonObject,binding: JsonObject,create: Boolean): HttpResponse {
        val objectId=binding.string("object_id")!!;val identity=binding.obj("identity")!!
        val request=input.string("client_mutation_id") ?: objectId
        val versionId=stable("$id:$request")
        val result=client.transaction("lineage-publish:$id:$request",input) {
            val head=client.row("files",id);val channel=head.string("container_id")!!
            if(binding.string("channel_id")!=channel) fail("fresh_lineage_upload_channel")
            if((create && head.string("content_state")!="uploading") || !create && input.string("base_version_id")!=head.string("current_version_id")) fail("stale_base_version",409)
            val bytes=client.objectBytes("private_message_uploads",binding.string("id")!!,objectId,identity.string("sha256_hex")!!,flexibleLong(identity["size_bytes"])!!)
            if(Sha256Hex.of(bytes)!=identity.string("sha256_hex")) throw TowerError.Malformed("fresh lineage integrity")
            val number=if(create) 1L else flexibleLong(client.row("file_versions",head.string("current_version_id")!!)["saved_row_version"])!!+1
            val name=input.string("display_name") ?: head.string("display_name")!!
            val data=jsonObjectOf("display_name" to name,"storage_object_id" to objectId,"content_type" to identity.string("content_type"),"sha256_hex" to identity.string("sha256_hex"),"size_bytes" to identity["size_bytes"])
            val version=JsonObject(data+jsonObjectOf("file_id" to id,"saved_row_version" to number,"metadata_json" to jsonObjectOf("operation" to "edit","base_version_id" to head.string("current_version_id")).toString()))
            listOf(client.rowOperation("file_versions",versionId,version,channel),client.rowOperation("files",id,JsonObject(data+jsonObjectOf("content_state" to "ready","current_version_id" to versionId)),null,version(head)),
                jsonObjectOf("kind" to "object_publish","source_table" to "private_message_uploads","source_key" to binding.string("id"),"object_id" to objectId,"table" to "files","key" to id))
        }
        val head=result.objects("results")!!.single {it.string("table")=="files" && it.obj("row")!=null}.obj("row")!!
        val version=result.objects("results")!!.single {it.string("table")=="file_versions"}.obj("row")!!
        return response(jsonObjectOf("file" to project(head),"version" to JsonObject(version+jsonObjectOf("version_number" to version["saved_row_version"])),"idempotent_replay" to result.bool("replayed")),201)
    }
}
