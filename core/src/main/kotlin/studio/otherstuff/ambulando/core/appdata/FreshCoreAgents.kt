package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*
import java.time.Instant

/** Fresh native agent directory, explicit recipient delivery grant and verified
 * public activity. Execution and liveness witnesses remain Autopilot-owned. */
internal class FreshCoreAgents(private val e:FreshCorePersonalEngine,private val now:()->Instant={Instant.now()}) {
    private data class Binding(val roster:JsonObject,val connection:JsonObject,val actor:String,val producer:String,val graph:JsonObject,val enabled:Boolean,val members:List<JsonObject>)
    private fun metadata(row:JsonObject)=row.string("metadata_json")?.let {parseJsonObject(it.toByteArray(),"runtime metadata")} ?: JsonObject(emptyMap())
    private suspend fun binding(roster:JsonObject,historical:Boolean=false):Binding {
        val members=e.directory();val graph=e.graph()
        fun ownedControl(row:JsonObject):String {
            val resource=graph.objects("resources")?.singleOrNull {it.string("id")==row.string("container_id")} ?: throw TowerError.Http(404,"runtime_binding_unavailable",null)
            val owner=resource.string("owner_actor_id") ?: throw TowerError.Malformed("runtime control owner")
            if(row.string("created_by_actor_id")!=owner || row.string("updated_by_actor_id")!=owner || members.none {it.string("actor_id")==owner}) throw TowerError.Http(409,"runtime_owner_approval_required",null)
            return owner
        }
        val manager=ownedControl(roster)
        val connection=e.read("autopilot_connections",e.uuid(roster.string("connection_id")!!))
        if(ownedControl(connection)!=manager) throw TowerError.Http(409,"runtime_binding_unavailable",null)
        val enabled=connection.bool("enabled")==true && connection.string("archived_at")==null && roster.string("archived_at")==null
        if(!historical && !enabled) throw TowerError.Http(409,"runtime_binding_unavailable",null)
        val runtime=roster.string("runtime_actor_npub") ?: throw TowerError.Http(409,"runtime_binding_required",null)
        val service=roster.string("runtime_service_npub") ?: throw TowerError.Http(409,"runtime_binding_required",null)
        val endpoint=roster.string("runtime_endpoint_url") ?: throw TowerError.Http(409,"runtime_binding_required",null)
        val installation=roster.string("runtime_installation_id") ?: throw TowerError.Http(409,"runtime_binding_required",null)
        val serviceHex=NostrKeys.publicKeyHex(service) ?: throw TowerError.Malformed("runtime service")
        if(!NostrKeys.isValidNpub(runtime) || runtime!=roster.string("agent_npub") || connection.string("service_npub")!=service ||
            TowerOrigin(endpoint).url!=endpoint || connection.string("endpoint_url")!=endpoint || installation!="autopilot_"+Sha256Hex.of(serviceHex).take(32) ||
            (roster["binding_revision"]?.let {InboxCommands.counter(it).toLongOrNull()} ?: 0)<1) throw TowerError.Http(409,"runtime_binding_mismatch",null)
        val actor=members.singleOrNull {it.string("npub")==runtime}?.string("actor_id") ?: throw TowerError.Http(409,"runtime_actor_unavailable",null)
        val producer=e.uuid(roster.string("producer_resource_id") ?: throw TowerError.Http(409,"runtime_binding_required",null))
        if(graph.objects("resources")?.none {it.string("id")==producer} != false) throw TowerError.Http(404,"runtime_producer_unavailable",null)
        val resource=graph.objects("resources")!!.single {it.string("id")==producer}
        if(connection.string("container_id")!=roster.string("container_id") || resource.string("parent_resource_id")!=roster.string("container_id")) throw TowerError.Http(409,"runtime_channel_binding_mismatch",null)
        return Binding(roster,connection,actor,producer,graph,enabled,members)
    }
    suspend fun hasLiveActivity(review: FreshCoreAgentEnrollment.Review): Boolean {
        val v = review.value
        val bound = binding(e.read("workspace_agents", v.string("roster_id")!!))
        if (bound.roster.string("runtime_actor_npub") != review.botNpub ||
            bound.roster.string("runtime_installation_id") != v.string("installation_id") ||
            bound.roster.string("container_id") != review.channelId ||
            bound.connection.string("id") != v.string("connection_id") ||
            bound.connection.string("endpoint_url") != review.hostOrigin ||
            bound.producer != v.string("producer_id")) throw TowerError.Http(409, "enrollment_review_changed", null)
        val live = e.all("agent_activities", "container_id", JsonPrimitive(bound.producer)).any { row ->
            row.string("state") in setOf("queued", "working", "waiting") &&
                activity(bound, row, review.channelId, emptyMap())?.bool("fresh_live_proof") == true
        }
        return live && e.graph()["access_revision"] == bound.graph["access_revision"]
    }

    suspend fun route(method:String,p:List<String>,q:Map<String,String>,input:JsonObject):JsonObject {
        if(p.firstOrNull()=="workspace-agents") {
            if(p.size==3 && p[2]=="notification-producer-grant") return grant(method,e.read("workspace_agents",e.uuid(p[1])),input)
            if(method!="GET" || p.size!=1) e.unsupported("agent_directory_operation")
            val grants=e.all("notification_producer_grants")
            val result=ArrayList<JsonObject>()
            for(row in e.all("workspace_agents").filter {it.string("archived_at")==null}) {
                val bound=try {binding(row)} catch(error:TowerError.Http) {if(error.status in setOf(404,409)) null else throw error}
                val candidate=e.directory().singleOrNull {it.string("npub")==row.string("agent_npub")}?.string("actor_id")
                val grant=candidate?.let {actor->grants.singleOrNull {it.string("grantee_actor_id")==actor}}
                val capabilities=e.all("agent_capabilities","agent_id",row["id"]).mapNotNull {it.string("capability")}
                result+=JsonObject(row+jsonObjectOf("capabilities" to capabilities,"fresh_runtime_verified" to (bound!=null),"inbox_updates_allowed" to (grant?.bool("can_read")==true && grant.bool("can_write")==true),"inbox_grant_row_version" to (grant?.get("row_version") ?: JsonPrimitive("0"))))
            }
            return jsonObjectOf("workspace_agents" to result)
        }
        if(method!="GET" || p!=listOf("agent-activities")) e.unsupported("agent_activity_operation")
        val access=e.graph()["access_revision"]
        val channel=e.uuid(q["channel_id"] ?: throw TowerError.Malformed("activity channel"))
        e.read("channels",channel)
        val roster=e.all("workspace_agents")
        val rows=ArrayList<JsonObject>()
        val candidates=LinkedHashSet<String>()
        // Current readable child metadata identifies exactly which retained rows
        // must be removed when binding/signature/source validation stops passing.
        val childIds=e.graph().objects("resources").orEmpty().filter {it.string("parent_resource_id")==channel}.mapNotNull {it.string("id")}
        for(child in childIds) for(row in e.all("agent_activities","container_id",JsonPrimitive(child))) {
            if(q["thread_id"]?.let {it!=row.string("thread_id")}==true || q["activity_id"]?.let {it!=row.string("activity_id")}==true) continue
            candidates+=e.uuid(row.string("id")!!)
        }
        for(agent in roster) {
            val bound=try {binding(agent,true)} catch(error:TowerError.Http) {if(error.status in setOf(404,409)) continue else throw error}
            val producer=bound.graph.objects("resources")!!.single {it.string("id")==bound.producer}
            if(producer.string("parent_resource_id")!=channel) continue
            for(row in e.all("agent_activities","container_id",JsonPrimitive(bound.producer))) {
                if(q["thread_id"]?.let {it!=row.string("thread_id")}==true || q["activity_id"]?.let {it!=row.string("activity_id")}==true) continue
                val verified=try {activity(bound,row,channel,q)} catch(error:TowerError.Http) {if(error.status==404) null else throw error}
                if(verified!=null) rows+=verified
            }
        }
        // Generic cursor remains opaque and is consumed only by generic queries.
        // Native paging uses an exact current-directory boundary plus canonical ID.
        if(e.graph()["access_revision"]!=access) throw TowerError.Http(409,"invalid_cursor",null)
        val ordered=rows.sortedWith(compareByDescending<JsonObject> {it.string("updated_at") ?: ""}.thenBy {it.string("id")})
        val snapshot=Sha256Hex.of(jsonObjectOf("graph" to e.graph()["access_revision"],"rows" to ordered.map {jsonObjectOf("id" to it["id"],"version" to it["row_version"])}).toString())
        val cursor=q["cursor"]?.split(':')
        if(cursor!=null && (cursor.size!=2 || cursor[0]!=snapshot || cursor[1].toIntOrNull()==null)) throw TowerError.Http(409,"invalid_cursor",null)
        val offset=cursor?.get(1)?.toInt() ?: 0
        if(offset !in 0..ordered.size) throw TowerError.Malformed("activity cursor")
        val page=ordered.drop(offset).take(50)
        return jsonObjectOf("agent_activities" to page,"next_cursor" to if(offset+page.size<ordered.size) "$snapshot:${offset+page.size}" else null,"fresh_authority_checked" to true,"unavailable_activity_ids" to (candidates-rows.mapNotNull {it.string("id")}.toSet()).toList(),"server_time" to now().toString())
    }
    private suspend fun grant(method:String,roster:JsonObject,input:JsonObject):JsonObject {
        val actor=e.actor()
        if(method!="PUT") e.unsupported("producer_grant_operation")
        e.fields(input,setOf("enabled","expected_row_version","mutation_id"))
        val enabled=input.bool("enabled") ?: throw TowerError.Malformed("producer grant enabled")
        val grantee=if(enabled) binding(roster).actor else e.directory().singleOrNull {it.string("npub")==roster.string("agent_npub")}?.string("actor_id") ?: throw TowerError.Http(404,"runtime_actor_unavailable",null)
        if(grantee==actor) throw TowerError.Http(400,"self_grant_forbidden",null)
        val mutation=e.uuid(input.string("mutation_id") ?: throw TowerError.Malformed("producer grant mutation"))
        val result=e.transact("notification-grant:$mutation",input,batch=true) {
            val current=e.all("notification_producer_grants","grantee_actor_id",JsonPrimitive(grantee)).singleOrNull()
            e.expect(current,e.version(input),"producer_grant_conflict")
            listOf(e.op("notification_producer_grants",current?.string("id") ?: FreshCoreInbox.id("ambulando:fresh-notification:grant:${e.boundary.workspaceId}:$actor:${grantee}"),jsonObjectOf("grantee_actor_id" to grantee,"can_read" to enabled,"can_write" to enabled),current))
        }
        if(enabled) FreshCoreInbox(e).initialize()
        return jsonObjectOf("grant" to result.objects("results")!!.single().obj("row"))
    }
    private fun commentary(bound:Binding,parent:JsonObject,parentProof:List<String>,row:JsonObject,channel:String):JsonObject? {
        if(row.string("created_by_actor_id")!=bound.actor || row.string("container_id")!=bound.producer || row.string("activity_id")!=parent.string("id")) return null
        val proof=metadata(row)["runtime_event"] ?: return null
        val event=try {WireJson.decodeFromString<NostrEvent>(if(proof is JsonPrimitive) proof.content else proof.toString())} catch(_:Exception) {return null}
        if(event.kind!=33358 || !SignatureVerifier.verify(event) || NostrKeys.npub(event.pubkey)!=bound.roster.string("runtime_actor_npub")) return null
        val values=try {TowerJson.parseToJsonElement(event.content).jsonArray} catch(_:Exception) {return null}
        fun text(index:Int)=(values.getOrNull(index) as? JsonPrimitive)?.content
        if(values.size!=20 || text(0)!="ambulando-agent-commentary-v1" || text(16) !in setOf("tool","commentary") || text(17) !in setOf("started","completed","failed","progress")) return null
        if(values[18]!=JsonNull && ((values[18] as? JsonPrimitive)?.isString!=true || text(18)!!.length>256)) return null
        val expected=mapOf(1 to e.boundary.workspaceId,2 to e.boundary.appNpub,3 to bound.connection.string("id"),4 to bound.roster.string("id"),5 to bound.producer,7 to channel,8 to parent.string("thread_id"),9 to parentProof[8],10 to parentProof[9],11 to parent.string("id"),12 to parent.string("activity_id"),13 to parentProof[11],14 to row.string("id"),15 to row["sequence"]?.jsonPrimitive?.content,19 to Sha256Hex.of(row.string("body") ?: ""))
        if(expected.any {(index,value)->value==null || text(index)!=value}) return null
        val revision=text(6)?.toBigIntegerOrNull() ?: return null
        val currentRevision=bound.graph.objects("resources")?.singleOrNull {it.string("id")==bound.producer}?.get("revision")?.jsonPrimitive?.content?.toBigIntegerOrNull() ?: return null
        if(revision.signum()<=0 || revision>currentRevision) return null
        val tags=mapOf("protocol" to "flightdeck_pg_message_instruction","body_sha256" to Sha256Hex.of(event.content),"workspace_id" to e.boundary.workspaceId,"app_npub" to e.boundary.appNpub,"record_id" to row.string("id"),"channel_id" to channel,"thread_id" to parent.string("thread_id"),"purpose" to "ambulando_agent_commentary_v1")
        if(event.tags.size!=tags.size || tags.any {(key,value)->value==null || event.tags.filter {it.firstOrNull()==key}!=listOf(listOf(key,value))}) return null
        return jsonObjectOf("sequence" to row["sequence"],"body" to row["body"],"created_at" to row["created_at"],"turn_id" to parentProof[11],"activity_id" to parent["activity_id"],"visibility" to "user_visible","state" to "working","kind" to values[16],"tool_status" to values[17],"tool_name" to values[18])
    }
    /** Verify an actual current/history message row, not a fabricated helper child. */
    private fun sourceMessage(row:JsonObject,channel:String,thread:String,recipient:String):NostrEvent? {
        if(row.string("workspace_id")!=e.boundary.workspaceId || row.string("container_id")!=channel || row.string("thread_id")!=thread || row.string("deleted_at")!=null || row.string("created_by_actor_id")!=row.string("updated_by_actor_id")) return null
        val event=try {WireJson.decodeFromString<NostrEvent>(row.string("instruction_event_json") ?: return null)} catch(_:Exception) {return null}
        if(event.kind!=33358 || !SignatureVerifier.verify(event) || event.content!=row.string("body")) return null
        val expected=mapOf("protocol" to "flightdeck_pg_message_instruction","body_sha256" to Sha256Hex.of(event.content),"workspace_id" to e.boundary.workspaceId,"app_npub" to e.boundary.appNpub,"record_id" to row.string("id"),"channel_id" to channel,"thread_id" to thread)
        if(expected.any {(key,value)->value==null || event.tags.filter {it.firstOrNull()==key}!=listOf(listOf(key,value))}) return null
        val mentions=try {FreshCoreMessagingProtocol.mentions(event.content,jsonObjectOf("mentions" to metadata(row)["mentions"]))} catch(_:Exception) {return null}
        return event.takeIf {mentions.any {it.string("type")=="agent" && it.string("npub")==recipient}}
    }
    private suspend fun activity(bound:Binding,row:JsonObject,channel:String,q:Map<String,String>):JsonObject? {
        if(row.string("created_by_actor_id")!=bound.actor || row.string("updated_by_actor_id")!=bound.actor || row.string("agent_npub")!=bound.roster.string("runtime_actor_npub") || row.string("visibility")!="user_visible") return null
        val proof=metadata(row)["runtime_event"] ?: return null
        val event=try {WireJson.decodeFromString<NostrEvent>(if(proof is JsonPrimitive) proof.content else proof.toString())} catch(_:Exception) {return null}
        if(!SignatureVerifier.verify(event) || event.kind!=33358 || NostrKeys.npub(event.pubkey)!=bound.roster.string("runtime_actor_npub")) return null
        val values=try {TowerJson.parseToJsonElement(event.content).jsonArray.map {it.jsonPrimitive.content}} catch(_:Exception) {return null}
        if(values.size!=18 || values[0]!="ambulando-agent-activity-v1") return null
        val expected=mapOf(1 to e.boundary.workspaceId,2 to e.boundary.appNpub,3 to bound.connection.string("id"),4 to bound.roster.string("id"),5 to bound.producer,6 to channel,7 to row.string("thread_id"),10 to row.string("activity_id"),12 to row.string("state"),13 to row["sequence"]?.jsonPrimitive?.content,14 to row.string("lease_health"),16 to Sha256Hex.of(row.string("body") ?: ""))
        if(expected.any {(index,value)->value==null || values[index]!=value}) return null
        val producer=bound.graph.objects("resources")?.singleOrNull {it.string("id")==bound.producer} ?: return null
        val producerRevision=values[17].toBigIntegerOrNull() ?: return null
        val currentProducerRevision=producer["revision"]?.jsonPrimitive?.content?.toBigIntegerOrNull() ?: return null
        if(producerRevision.signum()<=0 || producerRevision>currentProducerRevision) return null
        val tags=mapOf("protocol" to "flightdeck_pg_message_instruction","body_sha256" to Sha256Hex.of(event.content),"workspace_id" to e.boundary.workspaceId,"app_npub" to e.boundary.appNpub,"record_id" to row.string("id"),"channel_id" to channel,"thread_id" to row.string("thread_id"),"purpose" to "ambulando_agent_activity_v1")
        if(tags.any {(key,value)->value==null || event.tags.filter {it.firstOrNull()==key}!=listOf(listOf(key,value))}) return null
        val until=runCatching {Instant.parse(values[15])}.getOrNull() ?: return null
        if(until.epochSecond-event.createdAt !in 0..180 || event.createdAt>now().epochSecond+30) return null
        val message=e.read("messages",e.uuid(values[8]))
        if(message.string("container_id")!=channel || message.string("thread_id")!=row.string("thread_id")) return null
        e.read("threads",e.uuid(values[7]))
        val sourceAuthor=bound.members.singleOrNull {it.string("actor_id")==message.string("created_by_actor_id")}?.string("npub")
        val currentSource=sourceMessage(message,channel,values[7],bound.roster.string("runtime_actor_npub")!!)?.takeIf {NostrKeys.npub(it.pubkey)==sourceAuthor}
        var original=message.takeIf {currentSource?.id==values[9]}
        val hint=metadata(row)["source_row_version"]?.let {runCatching {InboxCommands.counter(it)}.getOrNull()}
        if(original==null && hint!=null && hint!="0") {
            val page=e.historyPage("messages",values[8],(hint.toBigInteger()-java.math.BigInteger.ONE).toString(),1)
            original=page.objects("revisions")?.singleOrNull()?.obj("row")?.takeIf {sourceMessage(it,channel,values[7],bound.roster.string("runtime_actor_npub")!!)?.id==values[9]}
        }
        if(original==null) {
            var afterVersion="0";var found:JsonObject?=null
            repeat(100) {
                if(found==null) {
                    val page=e.historyPage("messages",values[8],afterVersion)
                    found=page.objects("revisions").orEmpty().mapNotNull {it.obj("row")}.firstOrNull {sourceMessage(it,channel,values[7],bound.roster.string("runtime_actor_npub")!!)?.id==values[9]}
                    if(found==null && page.bool("has_more")==true) afterVersion=page.string("next_after_version") ?: throw TowerError.Malformed("source history cursor")
                    else if(found==null) return null
                }
            }
            original=found
        }
        if(original==null) return null
        val live=bound.enabled && producerRevision==currentProducerRevision && row.string("updated_by_actor_id")==bound.actor && currentSource!=null && until.isAfter(now()) && row.string("state") in setOf("queued","working","waiting")
        val head=InboxCommands.counter(row["commentary_head_seq"]).toLong()
        val before=q["before_sequence"]?.toLongOrNull()?.takeIf {it>=0}
        val after=q["after_commentary_cursor"]?.toLongOrNull()?.takeIf {it>=0}
        if(q["before_sequence"]!=null && before==null || q["after_commentary_cursor"]!=null && after==null || before!=null && after!=null || after!=null && after>head) throw TowerError.Http(409,"invalid_cursor",null)
        val limit=q["history_limit"]?.toIntOrNull()?.takeIf {it in 1..100} ?: 50
        val through=if(after!=null) minOf(head,after+minOf(limit.toLong(),head-after)) else minOf(head,before?.let {(it-1).coerceAtLeast(0)} ?: head)
        val lower=after ?: (through-limit).coerceAtLeast(0)
        val page=e.sequenceRange("agent_activity_commentary","activity_id",row.string("id")!!,lower,through).map {entry->
            commentary(bound,row,values,entry,channel) ?: throw TowerError.Http(409,"commentary_proof_gap",null)
        }
        return JsonObject(row+jsonObjectOf("channel_id" to channel,"scope_id" to bound.graph.objects("resources")?.firstOrNull {it.string("id")==channel}?.get("parent_resource_id"),
            "lease_health" to if(live) "live" else "stale","lease_expires_at" to values[15],"turn_id" to values[11],"trigger_message_id" to values[8],"fresh_producer_revision" to values[17],"fresh_live_proof" to live,"fresh_authority_versions" to listOf(bound.graph["access_revision"]?.jsonPrimitive?.content ?: throw TowerError.Malformed("authority revision"),bound.connection["row_version"]!!.jsonPrimitive.content,bound.roster["row_version"]!!.jsonPrimitive.content),
            "commentary_history" to page,"commentary_cursor" to head.toString(),
            "commentary_next_before_sequence" to if(after==null && lower>0) (lower+1).toString() else null,
            "commentary_next_cursor" to if(after!=null && through<head) through.toString() else null))
    }
}
