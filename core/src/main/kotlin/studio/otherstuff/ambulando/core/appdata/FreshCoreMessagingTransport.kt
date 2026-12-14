package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.sync.DurableWriteContext
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.util.UUID
import java.time.Instant

/** Fresh-only compatibility routes. Original signer/network is never the wrapped transport. */
class FreshCoreMessagingTransport(
    client: TowerClient,
    val boundary: WorkspaceBoundary,
    backend: CoreBackendApi,
    schemaJson: String,
    currentBoundary: suspend () -> WorkspaceBoundary?,
    intents: FreshCoreIntentStore,
    private val next: HttpTransport,
) : HttpTransport {
    val messaging = FreshCoreMessagingClient(client,boundary,backend,schemaJson,currentBoundary,intents)
    private val legacy = TowerAPI.base(boundary.workspaceId)
    private val protocol = FreshCoreMessagingProtocol
    internal fun stable(kind: String, key: String) = UUID.nameUUIDFromBytes("${boundary.id}|$kind|$key".toByteArray()).toString()
    private fun uuid(value: String) = protocol.uuid(value)
    private fun reply(value: JsonObject) = HttpResponse(200,value.toString().toByteArray())
    private fun fail(code: String, status: Int = 422): Nothing = throw TowerError.Http(status,code,null)
    private fun version(row: JsonObject) = row["row_version"]?.jsonPrimitive?.content?.takeIf { Regex("[1-9][0-9]{0,18}").matches(it) } ?: throw TowerError.Malformed("fresh messaging row version")
    private fun deleted(row: JsonObject) = row.string("deleted_at") != null
    private fun remove(table: String,row: JsonObject) = jsonObjectOf("kind" to "row_delete","table" to table,"key" to row.string("id"),"expected_row_version" to version(row))
    private suspend fun actor() = messaging.authority().members.singleOrNull { it.npub == boundary.signerNpub }?.actorId ?: fail("fresh_actor_unavailable",403)
    private suspend fun owned(row: JsonObject) {
        if (row.string("created_by_actor_id") != actor()) fail("message_author_required",403)
    }
    private suspend fun row(table: String,id: String): JsonObject = messaging.row(table,uuid(id)).also { if(deleted(it)) fail("unavailable",404) }
    private suspend fun receipt(result: JsonObject,table: String,id: String): JsonObject {
        val value = result.objects("results")?.singleOrNull { it.string("table") == table && it.string("key") == id }?.obj("row") ?: throw TowerError.Malformed("fresh messaging receipt row")
        if(value.string("workspace_id") != boundary.workspaceId || value.string("id") != id) throw TowerError.Malformed("fresh messaging receipt boundary")
        return project(table,value)
    }
    /** Metadata-only projection for a supplied journal row. No attachment bytes are fetched. */
    suspend fun project(table: String,value: JsonObject): JsonObject {
        if(value.string("workspace_id") != boundary.workspaceId) throw TowerError.Malformed("fresh messaging projection boundary")
        val graph = messaging.graph(); val directory = messaging.authority()
        val container = value.string("container_id") ?: throw TowerError.Malformed("fresh messaging container")
        val resource = graph.objects("resources")?.singleOrNull { it.string("id") == container } ?: throw TowerError.Malformed("fresh messaging resource")
        val author = directory.members.singleOrNull { it.actorId == value.string("created_by_actor_id") }?.npub
        val metadata = value.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"fresh messaging metadata") } ?: JsonObject(emptyMap())
        val additions = mutableMapOf<String,JsonElement>("channel_id" to JsonPrimitive(container),"scope_id" to (resource["parent_resource_id"]?.takeIf { it != JsonNull } ?: if(table == "channels" && value.string("kind") == "dm") JsonPrimitive(FreshCoreCanonicalIds.directMessageScope(boundary.workspaceId,boundary.appNpub,boundary.signerNpub)) else JsonNull),
            "sender_npub" to (author?.let(::JsonPrimitive) ?: JsonNull), "created_by_actor_npub" to (author?.let(::JsonPrimitive) ?: JsonNull),
            "can_write" to (resource.obj("effective_permissions")?.get("write") ?: JsonPrimitive(false)),"can_manage" to (resource.obj("effective_permissions")?.get("manage") ?: JsonPrimitive(false)),
            "record_state" to JsonPrimitive(if(deleted(value)) "deleted" else if(value.string("archived_at") != null) "archived" else "active"),"metadata" to metadata)
        if(table == "reactions") { additions["emoji"] = value["reaction"] ?: JsonNull; additions["reactor_npub"] = author?.let(::JsonPrimitive) ?: JsonNull }
        if(table == "channels" && value.string("kind") == "dm") {
            val participants = messaging.rows("channel_participants","container_id",container).filter { it.string("left_at") == null && !deleted(it) }
            additions["participant_npubs"] = JsonArray(participants.map { JsonPrimitive(it.string("participant_npub") ?: throw TowerError.Malformed("fresh DM participant")) }.sortedBy { it.content })
        }
        if(table == "threads") metadata["branch_point_message_id"]?.let { additions["branch_point_message_id"] = it }
        if(table == "messages" && !deleted(value)) {
            val mentions = messaging.rows("message_mentions","message_id",value.string("id")!!).filterNot(::deleted)
            if(mentions.any { it.string("container_id") != container }) throw TowerError.Malformed("fresh messaging mention container")
            mentions.forEach { FreshCoreMessagingRouting.verifyMention(boundary,value,it) }
            additions["mentions"] = JsonArray(mentions.map { jsonObjectOf("type" to it.string("mention_kind"),"npub" to it.string("mentioned_npub"),"label" to it.string("label")) })
            // Metadata is the exact accepted native attachment form; canonical rows are validated on read separately.
            val attachments = messaging.rows("message_attachments","message_id",value.string("id")!!).filterNot(::deleted)
            if(attachments.any { it.string("container_id") != container }) throw TowerError.Malformed("fresh messaging attachment container")
            attachments.forEach { FreshCoreMessagingRouting.verifyAttachment(boundary,value,it) }
            val wire = attachments.sortedBy { flexibleLong(it["asset_order"]) }.map { attachment ->
                attachment.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"fresh attachment metadata") } ?: throw TowerError.Malformed("fresh attachment metadata")
            }
            additions["metadata"] = JsonObject(metadata + ("attachments" to JsonArray(wire)))
        }
        messaging.guard(); return JsonObject(value + additions)
    }
    /** Dispatcher may ask only about a validated object UUID; this grants no read authority itself. */
    suspend fun ownsStorageObject(objectId: String): Boolean = withContext(Dispatchers.IO) {
        uuid(objectId); messaging.guard()
        if(messaging.load(objectId) != null || messaging.load("published:$objectId") != null) return@withContext true
        val found = messaging.rows("message_attachments","storage_object_id",objectId).any { !deleted(it) && it.string("storage_object_id") == objectId }
        if(found) messaging.save("published:$objectId","true")
        found
    }
    override suspend fun send(request: HttpRequest): HttpResponse = withContext(Dispatchers.IO) {
        messaging.guard()
        val url = request.url.toHttpUrlOrNull() ?: throw TowerError.UnsafePath
        if (url.scheme + "://" + url.host + (if(url.port == 443 && url.scheme == "https") "" else ":${url.port}") != boundary.origin || url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) throw TowerError.UnsafePath
        if(request.header(TowerClient.APP_NPUB_HEADER)?.let { it != boundary.appNpub } == true) throw TowerError.UnsafePath
        val q = url.queryParameterNames.associateWith { name -> if(url.queryParameterValues(name).size != 1) throw TowerError.UnsafePath; url.queryParameter(name)!! }
        val path = url.encodedPath
        try {
            if(path.startsWith("/api/v4/storage/")) {
                if(currentCoroutineContext()[FreshCoreDocumentContext] != null) return@withContext next.send(request)
                val segments=path.removePrefix("/api/v4/storage/").split('/')
                if(segments.size !in 1..2 || segments.getOrNull(1)?.let {it !in setOf("content","complete")}==true || request.method=="GET" && segments.getOrNull(1)=="complete") throw TowerError.UnsafePath
                if(request.method!="GET" && currentCoroutineContext()[FreshCoreMessagingContext]==null) fail("fresh_messaging_object_context_required",422)
                val objectId = path.removePrefix("/api/v4/storage/").substringBefore('/').let(::uuid)
                if(currentCoroutineContext()[FreshCoreMessagingContext] != null || ownsStorageObject(objectId)) return@withContext storage(request,path.removePrefix("/api/v4/storage/"),q)
                return@withContext next.send(request)
            }
            if(!path.startsWith("$legacy/")) return@withContext next.send(request)
            val p = path.removePrefix("$legacy/").split('/')
            if(p.firstOrNull() == "files" || p.size == 3 && p[0] == "channels" && p[2] == "files") {
                val input = request.body?.let { if(it.size>1_000_000) throw TowerError.Malformed("fresh lineage request size"); parseJsonObject(it,"fresh lineage request") } ?: JsonObject(emptyMap())
                val lineage = FreshCoreMessagingLineage(this@FreshCoreMessagingTransport)
                if(lineage.handles(p,request.method,q,input)) return@withContext lineage.send(p,request.method,q,input)
            }
            if(request.method == "GET" && p.size == 2 && p[0] == "channels") {
                if(q.isNotEmpty()) throw TowerError.UnsafePath
                return@withContext reply(jsonObjectOf("channel" to project("channels",row("channels",uuid(p[1])))))
            }
            if(request.method == "GET" && p.size == 3 && p[0] == "scopes" && p[2] == "channels") {
                val response = next.send(request)
                if(response.status !in 200..299) return@withContext response
                val page = parseJsonObject(response.body,"fresh channel page")
                val rows = page.objects("channels") ?: throw TowerError.Malformed("fresh channel page")
                return@withContext reply(JsonObject(page + ("channels" to JsonArray(rows.map { value ->
                    if(value.string("kind") == "dm") project("channels",row("channels",value.string("id")!!)) else value
                }))))
            }
            val handled = p.firstOrNull() in setOf("messages","reactions") || p.size == 3 && p[0] == "channels" && p[2] == "messages" ||
                p.size == 5 && p[0] == "channels" && p[2] == "threads" && p[4] == "branches" || p == listOf("storage","prepare")
            val dm = request.method == "POST" && p.size == 3 && p[0] == "scopes" && p[2] == "channels"
            if(!handled && !dm) return@withContext next.send(request)
            if((request.body?.size ?: 0) > 12_000_000) fail("fresh_messaging_request_limit")
            val input = request.body?.let { parseJsonObject(it,"fresh messaging request") } ?: JsonObject(emptyMap())
            if(dm && input.string("kind") != "dm") return@withContext next.send(request)
            if(p == listOf("storage","prepare") && currentCoroutineContext()[FreshCoreMessagingContext] == null && currentCoroutineContext()[FreshCoreDocumentContext] != null) return@withContext next.send(request)
            if(p == listOf("storage","prepare")) { if(request.method != "POST" || q.isNotEmpty()) throw TowerError.UnsafePath; return@withContext prepare(input) }
            if(dm) { if(q.isNotEmpty()) throw TowerError.UnsafePath; return@withContext direct(uuid(p[1]),input) }
            if(p.size == 5) { if(request.method != "POST" || q.isNotEmpty()) throw TowerError.UnsafePath; return@withContext branch(uuid(p[1]),uuid(p[3]),input) }
            if(p.size == 3 && p[0] == "channels") {
                val channel = uuid(p[1])
                if(request.method == "POST") { if(q.isNotEmpty()) throw TowerError.UnsafePath; return@withContext create(channel,input) }
                if(request.method == "GET") return@withContext messages(channel,q)
                throw TowerError.UnsafePath
            }
            if(p[0] == "reactions") return@withContext reactions(request.method,p,q,input)
            if(p.size != 2 || q.keys.any { it != "row_version" }) throw TowerError.UnsafePath
            val id = uuid(p[1])
            when(request.method) {
                "GET" -> { if(q.isNotEmpty()) throw TowerError.UnsafePath; reply(jsonObjectOf("message" to project("messages",row("messages",id)))) }
                "PATCH" -> { if(q.isNotEmpty()) throw TowerError.UnsafePath; edit(id,input) }
                "DELETE" -> erase(id,q,input)
                else -> throw TowerError.UnsafePath
            }
        } catch(e: TowerError.Http) { HttpResponse(e.status,jsonObjectOf("code" to (e.code ?: "fresh_messaging_unavailable")).toString().toByteArray()) }
    }
    private suspend fun mutationKey(prefix: String,input: JsonObject): String {
        val context = currentCoroutineContext()[DurableWriteContext]
        if(context != null) { if(context.boundary != boundary) throw TowerError.UnsafePath; return "$prefix:${context.itemId}" }
        fail("fresh_messaging_durable_context_required")
    }
    private suspend fun mentions(message: String,channel: String,values: List<JsonObject>,event: NostrEvent,revision: Long): List<JsonObject> {
        val directory = messaging.authority()
        return values.map { mention ->
            val member = directory.members.singleOrNull { it.npub == mention.string("npub") } ?: fail("fresh_mention_recipient_unavailable")
            if ((mention.string("type") == "agent") != (member.kind == "agent")) fail("fresh_mention_actor_kind")
            messaging.rowOperation("message_mentions",stable("mention","${event.id}:${mention.string("type")}:${member.npub}"),jsonObjectOf("message_id" to message,
                "mentioned_actor_id" to member.actorId,"mentioned_npub" to member.npub,"mention_kind" to mention.string("type"),"label" to mention.string("label"),"metadata_json" to jsonObjectOf("source_event_id" to event.id,"source_row_version" to revision.toString(),"body_sha256" to Sha256Hex.of(event.content),"source_author_npub" to boundary.signerNpub).toString()),channel)
        }
    }
    private suspend fun envelope(input: JsonObject,channel: String,thread: String,id: String,old: JsonObject? = null): NostrEvent {
        val source = protocol.source(input,boundary,channel, input.string("thread_id") ?: old?.string("thread_id"),old?.string("id"),old?.let { version(it).toLong() })
        val tags = listOf(listOf("protocol","flightdeck_pg_message_instruction"),listOf("workspace_id",boundary.workspaceId),listOf("app_npub",boundary.appNpub),
            listOf("record_id",id),listOf("channel_id",channel),listOf("thread_id",thread),listOf("body_sha256",Sha256Hex.of(source.content))) +
            (if(old == null) emptyList() else listOf(listOf("revision",(version(old).toLong()+1).toString())))
        return messaging.sign(NostrEventTemplate(33358,tags,source.content,source.createdAt))
    }
    private fun signature(message: String,channel: String,thread: String,event: NostrEvent,revision: Long): JsonObject = messaging.rowOperation("message_signatures",stable("signature",event.id),jsonObjectOf(
        "message_id" to message,"message_row_version" to revision,"event_id" to event.id,"signer_pubkey" to event.pubkey,"signature_hex" to event.sig,
        "event_kind" to event.kind,"signed_at_seconds" to event.createdAt,"body_sha256" to Sha256Hex.of(event.content),"signed_workspace_id" to boundary.workspaceId,"signed_channel_id" to channel,"signed_thread_id" to thread),channel)
    private suspend fun create(channel: String,input: JsonObject): HttpResponse {
        protocol.closed(input,"body","client_request_id","thread_id","create_thread","mentions","metadata","message_signature")
        if(input.string("thread_id") != null && input.bool("create_thread") == true) fail("fresh_messaging_thread_intent")
        val requestId = input.string("client_request_id")?.takeIf { it.length in 1..240 } ?: fail("fresh_durable_request_id_required")
        val id = stable("message",requestId); val thread = input.string("thread_id")?.let(::uuid) ?: stable("thread",requestId)
        val values = protocol.mentions(input.string("body") ?: "",input)
        val result = messaging.transaction("message:$requestId",input) {
            row("channels",channel)
            val originalThread = input.string("thread_id")?.let { row("threads",thread).also { if(it.string("container_id") != channel) fail("fresh_thread_channel_mismatch") } }
            val event = envelope(input,channel,thread,id)
            if(input["metadata"] != null && input["metadata"] !is JsonObject) fail("fresh_messaging_metadata")
            val metadata = input.obj("metadata") ?: JsonObject(emptyMap())
            if(metadata["attachments"] != null && metadata["attachments"] !is JsonArray) fail("fresh_messaging_attachments")
            protocol.closed(metadata,"attachments","ambulando_artefact_context","agent_direct_recipient_npub")
            val recipient = metadata.string("agent_direct_recipient_npub")
            val explicitAgent = values.filter { it.string("type") == "agent" }.singleOrNull()?.string("npub")
            val routing = if(recipient == null) JsonObject(emptyMap()) else {
                if(originalThread == null || values.isNotEmpty()) fail("fresh_agent_continuation_invalid")
                val rootId = originalThread.string("source_message_id") ?: fail("fresh_agent_source_missing",404)
                val root = row("messages",rootId)
                if(root.string("container_id") != channel) throw TowerError.UnsafePath
                val rootMentions = messaging.rows("message_mentions","message_id",rootId).filterNot(::deleted)
                val source = rootMentions.singleOrNull { it.string("mention_kind") == "agent" && it.string("mentioned_npub") == recipient } ?: fail("fresh_agent_source_missing",404)
                val sourceEvent = FreshCoreMessagingRouting.verifyMention(boundary,root,source)
                jsonObjectOf("agent_direct_recipient_npub" to recipient,"agent_direct_source_message_id" to rootId,"agent_direct_source_event_id" to sourceEvent.id,
                    "source_event_id" to event.id,"source_author_npub" to boundary.signerNpub)
            }
            val canonicalMetadata = JsonObject(metadata + routing + ("mentions" to JsonArray(values)))
            val ops = mutableListOf<JsonObject>()
            if(originalThread == null) ops += messaging.rowOperation("threads",thread,jsonObjectOf("source_message_id" to id,"metadata_json" to jsonObjectOf("agent_direct_recipient_npub" to explicitAgent).toString()),channel)
            ops += messaging.rowOperation("messages",id,jsonObjectOf("thread_id" to thread,"thread_source_message_id" to (originalThread?.string("source_message_id") ?: id),
                "body" to event.content,"client_request_id" to requestId,"instruction_event_json" to event.toJson(),"metadata_json" to canonicalMetadata.toString()),channel)
            ops += signature(id,channel,thread,event,1)
            ops += mentions(id,channel,values,event,1)
            ops += attachmentOperations(id,channel,event.content,metadata.objects("attachments") ?: emptyList())
            ops
        }
        return reply(jsonObjectOf("message" to receipt(result,"messages",id),"replayed" to result["replayed"],"thread" to if(input.string("thread_id") == null) receipt(result,"threads",thread) else null))
    }
    private suspend fun edit(id: String,input: JsonObject): HttpResponse {
        protocol.closed(input,"body","row_version","mentions","message_signature")
        val expected = flexibleLong(input["row_version"])?.takeIf { it > 0 } ?: fail("fresh_message_version_required")
        val values = protocol.mentions(input.string("body") ?: "",input)
        val result = messaging.transaction("edit:$id:$expected",input) {
            val old = row("messages",id); owned(old)
            if(version(old).toLong() != expected) fail("stale_row_version",409)
            val channel = old.string("container_id")!!; val thread = old.string("thread_id")!!
            val event = envelope(input,channel,thread,id,old)
            val previous = messaging.rows("message_mentions","message_id",id).filterNot(::deleted)
            val replacements = mentions(id,channel,values,event,expected+1)
            val updated = replacements.map { replacement ->
                val match = previous.singleOrNull { it.string("id") == replacement.string("key") }
                if(match == null) replacement else JsonObject((replacement - "container_id") + mapOf("kind" to JsonPrimitive("row_update"),"expected_row_version" to JsonPrimitive(version(match))))
            }
            listOf(messaging.rowOperation("messages",id,jsonObjectOf("body" to event.content,"instruction_event_json" to event.toJson(),"edited_at" to Instant.now().toString(),"metadata_json" to JsonObject((old.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"fresh metadata") } ?: JsonObject(emptyMap())) + ("mentions" to JsonArray(values))).toString()),null,expected.toString()),signature(id,channel,thread,event,expected+1)) +
                previous.filter { oldMention -> replacements.none { it.string("key") == oldMention.string("id") } }.map { remove("message_mentions",it) } + updated
        }
        return reply(jsonObjectOf("message" to receipt(result,"messages",id)))
    }
    private suspend fun erase(id: String,q: Map<String,String>,input: JsonObject): HttpResponse {
        if(input.isNotEmpty() || q.keys != setOf("row_version")) throw TowerError.UnsafePath
        val expected = q["row_version"]?.toLongOrNull()?.takeIf { it > 0 } ?: fail("fresh_message_version_required")
        val result = messaging.transaction("delete:$id:$expected",jsonObjectOf("id" to id,"row_version" to expected)) {
            val old = row("messages",id); owned(old)
            if(version(old).toLong() != expected) fail("stale_row_version",409)
            listOf(remove("messages",old))
        }
        return reply(jsonObjectOf("message" to receipt(result,"messages",id)))
    }
    private suspend fun reactions(method: String,p: List<String>,q: Map<String,String>,input: JsonObject): HttpResponse {
        if(method == "GET" && p.size == 1) {
            if(q.keys.any { it !in setOf("target_id","target_type","limit") }) throw TowerError.UnsafePath
            if(q["target_type"] != "message") fail("fresh_reaction_target_unsupported",501)
            val target = uuid(q["target_id"] ?: throw TowerError.UnsafePath); val message = row("messages",target)
            val rows = messaging.rows("reactions","target_id",target).filterNot(::deleted)
            if(rows.any { it.string("container_id") != message.string("container_id") || it.string("target_type") != "message" }) throw TowerError.Malformed("fresh reaction target")
            return reply(jsonObjectOf("reactions" to rows.map { project("reactions",it) },"next_cursor" to null))
        }
        if(q.isNotEmpty()) throw TowerError.UnsafePath
        if(method == "POST" && p.size == 1) {
            protocol.closed(input,"target_id","target_type","emoji")
            if(input.string("target_type") != "message") fail("fresh_reaction_target_unsupported",501)
            val target = uuid(input.string("target_id") ?: throw TowerError.UnsafePath)
            val emoji = input.string("emoji")?.takeIf { ReactionEmoji.fromStored(it)?.wire == it } ?: fail("fresh_reaction_unsupported")
            val key = mutationKey("reaction-add:$target",input)
            var id: String? = null
            val result = messaging.transaction(key,input) {
                val me = actor(); val message = row("messages",target)
                val existing = messaging.rows("reactions","target_id",target).singleOrNull { !deleted(it) && it.string("created_by_actor_id") == me && it.string("reaction") == emoji }
                id = existing?.string("id") ?: stable("reaction",key)
                listOf(messaging.rowOperation("reactions",id!!,jsonObjectOf("target_type" to "message","target_id" to target,"reaction" to emoji),if(existing == null) message.string("container_id") else null,existing?.let(::version) ?: "0"))
            }
            val resultRow = result.objects("results")?.singleOrNull { it.string("table") == "reactions" }?.obj("row") ?: throw TowerError.Malformed("fresh reaction receipt")
            return reply(jsonObjectOf("reaction" to project("reactions",resultRow)))
        }
        if(method == "DELETE" && p.size == 2 && input.isEmpty()) {
            val id = uuid(p[1]); val key = mutationKey("reaction-remove:$id",input)
            messaging.transaction(key,jsonObjectOf("id" to id)) {
                val reaction = row("reactions",id); owned(reaction)
                row("messages",reaction.string("target_id")!!).also { if(it.string("container_id") != reaction.string("container_id")) throw TowerError.Malformed("fresh reaction container") }
                listOf(remove("reactions",reaction))
            }
            return reply(jsonObjectOf("deleted" to true))
        }
        throw TowerError.UnsafePath
    }
    private suspend fun messages(channel: String,q: Map<String,String>): HttpResponse {
        if(q.keys.any { it !in setOf("limit","cursor","thread_id","effective_transcript") }) throw TowerError.UnsafePath
        if(q["effective_transcript"]?.let { it !in setOf("true","false") } == true || q["effective_transcript"] == "true" && q["thread_id"] == null ||
            q["limit"]?.let { it.toIntOrNull() !in 1..200 } == true) throw TowerError.UnsafePath
        val accessBefore = messaging.graph().string("access_revision") ?: throw TowerError.Malformed("fresh message access")
        row("channels",channel)
        val thread = q["thread_id"]?.let(::uuid)
        val rows = if(thread == null) messaging.rows("messages","container_id",channel) else {
            row("threads",thread).also { if(it.string("container_id") != channel) throw TowerError.UnsafePath }
            if(q["effective_transcript"] == "true") transcript(channel,thread) else messaging.rows("messages","thread_id",thread)
        }
        if(rows.any { it.string("container_id") != channel }) throw TowerError.Malformed("fresh message channel")
        val limit = q["limit"]?.toIntOrNull()?.takeIf { it in 1..200 } ?: 200
        val cursor = q["cursor"]?.let {
            if(it.length > 2048) throw TowerError.UnsafePath
            val value = try { parseJsonObject(java.util.Base64.getUrlDecoder().decode(it),"fresh message cursor") } catch (_: Exception) { throw TowerError.UnsafePath }
            protocol.closed(value,"channel","thread","effective","access","created_at","id")
            if(value.string("channel") != channel || value.string("thread") != thread || value.string("effective") != q["effective_transcript"] || value.string("access") != accessBefore) fail("reset_required",409)
            uuid(value.string("id") ?: throw TowerError.UnsafePath); value
        }
        val ordered = rows.filterNot(::deleted).sortedWith(compareBy({it.string("created_at")},{it.string("id")}))
        val remaining = if(cursor == null) ordered else {
            val index = ordered.indexOfFirst { it.string("id") == cursor.string("id") && it.string("created_at") == cursor.string("created_at") }
            if(index < 0) fail("reset_required",409)
            ordered.drop(index+1)
        }
        val page = remaining.take(limit)
        val more = remaining.size > page.size
        val after = if(!more) null else java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(jsonObjectOf("channel" to channel,"thread" to thread,
            "effective" to q["effective_transcript"],"access" to accessBefore,"created_at" to page.last().string("created_at"),"id" to page.last().string("id")).toString().toByteArray())
        val projected = page.map { project("messages",it) }
        if(messaging.graph().string("access_revision") != accessBefore) fail("reset_required",409)
        return reply(jsonObjectOf("messages" to projected,"next_cursor" to after,"has_more" to more))
    }
    private suspend fun transcript(channel: String,thread: String,seen: Set<String> = emptySet()): List<JsonObject> {
        if(thread in seen || seen.size >= 32) throw TowerError.Malformed("fresh branch cycle")
        val current = row("threads",thread)
        if(current.string("container_id") != channel) throw TowerError.UnsafePath
        val direct = messaging.rows("messages","thread_id",thread).filterNot(::deleted).sortedWith(compareBy({ it.string("created_at") },{ it.string("id") }))
        val parent = current.string("parent_thread_id") ?: return direct
        val metadata = current.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"fresh branch metadata") } ?: throw TowerError.Malformed("fresh branch metadata")
        val point = metadata.string("branch_point_message_id") ?: throw TowerError.Malformed("fresh branch point")
        val inherited = transcript(channel,parent,seen+thread)
        val index = inherited.indexOfFirst { it.string("id") == point }
        if(index < 0) fail("branch_point_not_found",404)
        return (inherited.take(index+1) + direct).map { JsonObject(it + mapOf("effective_thread_id" to JsonPrimitive(thread),"inherited" to JsonPrimitive(it.string("thread_id") != thread))) }
    }
    private suspend fun branch(channel: String,parent: String,input: JsonObject): HttpResponse {
        protocol.closed(input,"branch_point_message_id","client_request_id","metadata")
        val point = uuid(input.string("branch_point_message_id") ?: throw TowerError.UnsafePath)
        val request = input.string("client_request_id")?.takeIf { it.length in 1..240 } ?: fail("fresh_durable_request_id_required")
        val id = stable("branch",request)
        val result = messaging.transaction("branch:$request",input) {
            val source = transcript(channel,parent).singleOrNull { it.string("id") == point } ?: fail("branch_point_not_found",404)
            val metadata = input.obj("metadata") ?: JsonObject(emptyMap())
            protocol.closed(metadata,"source","inherited_agent_recipient_npub")
            val recipient = metadata.string("inherited_agent_recipient_npub")
            if(recipient != null) {
                val sourceThread = row("threads",parent)
                val sourceMetadata = sourceThread.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"fresh branch source") }
                if(sourceMetadata?.string("agent_direct_recipient_npub") != recipient) fail("fresh_branch_recipient_mismatch")
            }
            val data = JsonObject(metadata + mapOf("branch_point_message_id" to JsonPrimitive(point),"client_request_id" to JsonPrimitive(request)))
            listOf(messaging.rowOperation("threads",id,jsonObjectOf("parent_thread_id" to parent,"source_message_id" to source.string("thread_source_message_id"),"metadata_json" to data.toString()),channel),
                messaging.rowOperation("thread_adoptions",stable("adoption",request),jsonObjectOf("thread_id" to id,"source_thread_id" to parent,"source_message_id" to point),channel))
        }
        return reply(jsonObjectOf("thread" to receipt(result,"threads",id)))
    }
    private suspend fun direct(scope: String,input: JsonObject): HttpResponse {
        protocol.closed(input,"name","description","kind","participant_npubs","client_request_id")
        val participants = input.strings("participant_npubs")?.sorted()?.takeIf { it.size in 1..2 && it.toSet().size == it.size && boundary.signerNpub in it && it.all(NostrKeys::isValidNpub) } ?: fail("fresh_dm_participants")
        val pair = participants.joinToString("|"); val id = FreshCoreCanonicalIds.directMessage(boundary.workspaceId,boundary.appNpub,participants)
        if(!messaging.hasTransaction("dm:$pair")) {
            val existing = try { row("channels",id) } catch(e: TowerError.Http) { if(e.status != 404) throw e; null }
            if(existing != null) {
                if(existing.string("kind") != "dm" || existing.string("dm_pair_key") != Sha256Hex.of(pair)) throw TowerError.Malformed("fresh canonical DM identity")
                val projected = project("channels",existing)
                if(projected.strings("participant_npubs") != participants) fail("fresh_dm_participants_conflict",409)
                return reply(jsonObjectOf("channel" to projected,"replayed" to true))
            }
        }
        val result = messaging.transaction("dm:$pair",jsonObjectOf("scope" to scope,"participants" to participants)) {
            val members = messaging.authority().members
            val people = participants.map { npub -> members.singleOrNull { it.npub == npub } ?: fail("fresh_dm_participant_unavailable") }
            val grants = people.map { jsonObjectOf("principal_type" to "actor","principal_id" to it.actorId,"read" to true,"write" to true,"manage" to false) }
            listOf(jsonObjectOf("kind" to "resource_create","resource_id" to id,"parent_resource_id" to null,"inherit_permissions" to emptyList<String>()),
                messaging.rowOperation("channels",id,jsonObjectOf("name" to input.string("name"),"description" to input.string("description"),"kind" to "dm","dm_pair_key" to Sha256Hex.of(pair),"metadata_json" to jsonObjectOf("participant_npubs" to participants,"display_scope_id" to scope).toString()),id),
                jsonObjectOf("kind" to "resource_grants","resource_id" to id,"expected_revision" to "1","grants" to grants)) + people.map { person ->
                messaging.rowOperation("channel_participants",stable("participant","$id:${person.actorId}"),jsonObjectOf("actor_id" to person.actorId,"participant_npub" to person.npub,"joined_at" to Instant.now().toString()),id)
            }
        }
        return reply(jsonObjectOf("channel" to receipt(result,"channels",id)))
    }
    internal suspend fun multipart(job:studio.otherstuff.ambulando.core.chat.ComposerUploadJob,
        transfer:suspend (String,JsonObject)->JsonObject):String {
        val reply=prepare(jsonObjectOf("file_name" to job.filename.take(128),"content_type" to job.mimeType,
            "size_bytes" to job.staged.length(),"sha256_hex" to job.sha256,"is_public" to false),transfer)
        return requireNotNull(parseJsonObject(reply.body,"attachment").string("object_id"))
    }
    private suspend fun prepare(input: JsonObject,transfer:(suspend (String,JsonObject)->JsonObject)?=null): HttpResponse {
        protocol.closed(input,"content_type","size_bytes","file_name","sha256_hex","is_public")
        if(input.bool("is_public") != false) fail("fresh_messaging_public_upload_forbidden")
        val context = currentCoroutineContext()[FreshCoreMessagingContext] ?: fail("fresh_messaging_object_context_required",501)
        if(context.boundary != boundary) throw TowerError.UnsafePath
        val size = flexibleLong(input["size_bytes"]) ?: fail("fresh_messaging_object_size")
        val sha = input.string("sha256_hex") ?: fail("fresh_messaging_object_hash")
        val name = input.string("file_name") ?: fail("fresh_messaging_object_name")
        val type = input.string("content_type") ?: fail("fresh_messaging_object_type")
        if(size !in 1..(if(transfer==null) 8_388_608L else MAX_TRANSFER) || !Regex("[a-f0-9]{64}").matches(sha) || name.length !in 1..128 || name.any { it in "\r\n\u0000" } || !Regex("[a-z0-9.+-]+/[a-z0-9.+-]+(?:; charset=utf-8)?").matches(type)) fail("fresh_messaging_object_identity")
        messaging.privateCapabilities(); row("channels",context.channelId)
        val id = stable("private-message-upload",context.attachmentId)
        val identity = jsonObjectOf("client_mutation_id" to context.attachmentId,"content_type" to type,"size_bytes" to size,"sha256_hex" to sha,"file_name" to name)
        messaging.transaction("upload-begin:${context.attachmentId}",jsonObjectOf("channel_id" to context.channelId,"identity" to identity)) {
            listOf(messaging.rowOperation("private_message_uploads",id,jsonObjectOf("channel_id" to context.channelId,"client_mutation_id" to context.attachmentId,
                "content_type" to type,"size_bytes" to size,"sha256_hex" to sha,"file_name" to name),null))
        }
        if(transfer!=null) {
            val result=transfer(id,identity)
            val objectId=uuid(requireNotNull(result.string("object_id")))
            messaging.save(objectId,jsonObjectOf("table" to "private_message_uploads","id" to id,"object_id" to objectId,
                "channel_id" to context.channelId,"identity" to identity).toString())
            messaging.save("complete:$objectId",jsonObjectOf("object_id" to objectId,"completed_at" to result.string("completed_at")).toString())
            return reply(jsonObjectOf("object_id" to objectId))
        }
        val prepared = messaging.prepareObject(id,JsonObject(identity + ("content_type" to JsonPrimitive(type.substringBefore(';')))))
        val objectId = uuid(prepared.string("object_id") ?: throw TowerError.Malformed("fresh messaging prepared object"))
        if(prepared.string("logical_table") != "private_message_uploads" || prepared.string("row_key") != id || prepared.string("resource_id") != null ||
            prepared.string("sha256_hex") != sha || flexibleLong(prepared["size_bytes"]) != size) throw TowerError.Malformed("fresh messaging private object binding")
        val binding = jsonObjectOf("table" to "private_message_uploads","id" to id,"object_id" to objectId,"channel_id" to context.channelId,"identity" to identity)
        messaging.save(objectId,binding.toString())
        return reply(jsonObjectOf("object_id" to objectId,"is_public" to false,"upload_url" to (boundary.origin+"/api/v4/storage/$objectId")))
    }
    internal suspend fun privateBinding(objectId: String): JsonObject? = messaging.load(objectId)?.let {
        val binding = parseJsonObject(it.toByteArray(),"fresh messaging object binding")
        if(binding.string("object_id") != objectId || binding.string("table") != "private_message_uploads") throw TowerError.Malformed("fresh messaging object binding")
        val stage = row("private_message_uploads",binding.string("id")!!)
        if(stage.string("channel_id") != binding.string("channel_id")) throw TowerError.Malformed("fresh messaging stage channel")
        row("channels",binding.string("channel_id")!!)
        binding
    }
    private suspend fun storage(request: HttpRequest,path: String,q: Map<String,String>): HttpResponse {
        if(q.isNotEmpty()) throw TowerError.UnsafePath
        val parts = path.split('/'); if(parts.size !in 1..2) throw TowerError.UnsafePath
        val objectId = uuid(parts[0]); val action = parts.getOrNull(1)
        if(action != null && action !in setOf("complete","content")) throw TowerError.UnsafePath
        val binding = privateBinding(objectId)
        if(request.method == "PUT" || request.method == "POST" && action == "complete") {
            if(binding == null) fail("fresh_messaging_private_object_unavailable",404)
            val identity = binding.obj("identity")!!; val input = request.body?.let { parseJsonObject(it,"fresh messaging upload") } ?: throw TowerError.Malformed("fresh messaging upload")
            if(request.method == "PUT") {
                if(action != null) throw TowerError.UnsafePath
                protocol.closed(input,"base64_data")
                val base64 = input.string("base64_data")?.takeIf { it.length <= 11_184_812 } ?: fail("fresh_messaging_object_size")
                val bytes = try { java.util.Base64.getDecoder().decode(base64) } catch (_: IllegalArgumentException) { fail("fresh_messaging_object_encoding") }
                if(bytes.size.toLong() != flexibleLong(identity["size_bytes"]) || Sha256Hex.of(bytes) != identity.string("sha256_hex")) fail("fresh_messaging_object_identity")
                val completed = messaging.uploadObject(binding.string("id")!!,objectId,bytes)
                if(completed.string("object_id") != objectId || completed.string("completed_at") == null || completed.string("row_key") != binding.string("id") || completed.string("resource_id") != null ||
                    completed.string("sha256_hex") != identity.string("sha256_hex") || flexibleLong(completed["size_bytes"]) != bytes.size.toLong()) throw TowerError.Malformed("fresh messaging completion")
                messaging.save("complete:$objectId",JsonObject(completed - "replayed").toString())
                return reply(completed)
            }
            protocol.closed(input,"size_bytes","sha256_hex")
            if(flexibleLong(input["size_bytes"]) != flexibleLong(identity["size_bytes"]) || input.string("sha256_hex") != identity.string("sha256_hex")) fail("fresh_messaging_object_identity")
            val completed = messaging.load("complete:$objectId")?.let { parseJsonObject(it.toByteArray(),"fresh messaging completion") } ?: fail("fresh_messaging_object_incomplete",409)
            return reply(completed)
        }
        if(request.method != "GET" || request.body != null || action == "complete") throw TowerError.UnsafePath
        if(binding != null) {
            val identity = binding.obj("identity")!!
            if(action == "content") return HttpResponse(200,messaging.objectBytes("private_message_uploads",binding.string("id")!!,objectId,identity.string("sha256_hex")!!,flexibleLong(identity["size_bytes"])!!))
            val completion = messaging.load("complete:$objectId")?.let { parseJsonObject(it.toByteArray(),"fresh messaging completion") }
            return reply(JsonObject(identity + jsonObjectOf("object_id" to objectId,"is_public" to false,"completed_at" to completion?.string("completed_at"))))
        }
        // A second device resolves the canonical attachment row under its current ACL, never an arbitrary URL.
        val attachments = messaging.rows("message_attachments","storage_object_id",objectId).filter { !deleted(it) && it.string("storage_object_id") == objectId }
        val attachment = attachments.firstOrNull { candidate ->
            val message = row("messages",candidate.string("message_id")!!)
            FreshCoreMessagingRouting.verifyAttachment(boundary,message,candidate)
            true
        } ?: fail("unavailable",404)
        if(action == "content") return HttpResponse(200,messaging.objectBytes("message_attachments",attachment.string("id")!!,objectId,
            attachment.string("sha256_hex")!!,flexibleLong(attachment["size_bytes"])!!))
        return reply(JsonObject(attachment + jsonObjectOf("object_id" to objectId,"is_public" to false,"file_name" to attachment.string("display_name"),"completed_at" to attachment.string("created_at"))))
    }
    private suspend fun attachmentOperations(message: String,channel: String,body:String,attachments: List<JsonObject>): List<JsonObject> {
        if(attachments.size > 16) fail("fresh_messaging_attachment_limit")
        val seen = mutableSetOf<String>()
        return attachments.flatMapIndexed { index,raw ->
            var attachment=raw
            protocol.closed(attachment,"kind","storage_object_id","filename","mime_type","content_type","size_bytes","sha256_hex","text_attachment")
            val objectId = uuid(attachment.string("storage_object_id") ?: throw TowerError.UnsafePath)
            if(!seen.add(objectId)) fail("fresh_messaging_duplicate_attachment")
            val binding = privateBinding(objectId) ?: fail("fresh_messaging_private_object_unavailable",404)
            if(binding.string("channel_id") != channel) fail("fresh_messaging_attachment_channel")
            val identity = binding.obj("identity")!!
            val sha = identity.string("sha256_hex")!!; val size = flexibleLong(identity["size_bytes"])!!; val type = identity.string("content_type")!!
            // Composer Markdown carries only a label and object id. Bind missing facts to the
            // original private receipt after verifying the signed body and channel.
            if(raw.keys==setOf("kind","storage_object_id","filename") &&
                studio.otherstuff.ambulando.core.chat.StorageMarkdown.references(body).any { it.requestObject==raw }) {
                attachment=JsonObject(raw+jsonObjectOf("mime_type" to type,"size_bytes" to size))
            }
            if(attachment.string("filename") != identity.string("file_name") || (attachment.string("mime_type") ?: attachment.string("content_type")) != type ||
                flexibleLong(attachment["size_bytes"]) != size || attachment.string("sha256_hex")?.let { it != sha } == true) fail("fresh_messaging_attachment_identity")
            if(messaging.load("complete:$objectId") == null) fail("fresh_messaging_object_incomplete",409)
            val id = stable("attachment","$message:$objectId")
            val data = jsonObjectOf("message_id" to message,"storage_object_id" to objectId,"content_type" to type,"sha256_hex" to sha,"size_bytes" to size,
                "display_name" to identity.string("file_name"),"asset_order" to index,"metadata_json" to JsonObject(attachment + ("sha256_hex" to JsonPrimitive(sha))).toString())
            listOf(messaging.rowOperation("message_attachments",id,data,channel),jsonObjectOf("kind" to "object_publish","source_table" to "private_message_uploads","source_key" to binding.string("id"),"object_id" to objectId,"table" to "message_attachments","key" to id))
        }
    }
}
