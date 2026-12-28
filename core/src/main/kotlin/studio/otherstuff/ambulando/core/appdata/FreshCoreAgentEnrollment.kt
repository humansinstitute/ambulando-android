package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.util.UUID
import studio.otherstuff.ambulando.core.wsenc.*

/** App-owned native enrollment. A read-only review precedes both the NStack
 * authority writes and the separate original-owner Autopilot signing approval. */
class FreshCoreAgentEnrollment(
    private val raw:TowerClient, val boundary:WorkspaceBoundary,private val backend:CoreBackendApi,private val schema:String,
    private val current:suspend ()->WorkspaceBoundary?,private val intents:FreshCoreIntentStore,
    private val verifyChoice: suspend (String) -> Unit = { error("Personal choice unavailable") },
) {
    private val e=FreshCorePersonalEngine(raw,boundary,backend,schema,current,intents)
    private val app=CoreAppPackage.parse(schema)
    data class Review internal constructor(val value:JsonObject) {
        val channelId get()=value.string("channel_id")!!
        val channelName get()=value.string("channel_name")!!
        val hostOrigin get()=value.string("host_origin")!!
        val profileLabel get()=value.string("profile_label")!!
        val botNpub get()=value.string("bot_npub")!!
        val addsMember get()=value.bool("adds_member")==true
        val addsEditing get()=value.bool("source_write")==true
        val operationId get()=value.string("operation_id")!!
        val subscriptionId get()=value.string("subscription_id")!!
    }
    data class Result(val configured:Boolean,val serviceEnabled:Boolean,val serviceRunning:Boolean,val error:String?)
    fun host(origin:TowerOrigin)=FreshCoreEnrollmentHost(origin,boundary.signerNpub,raw.transport,requireNotNull(raw.signer)) {e.guard()}
    private fun stable(prefix:String,tuple:String)=UUID.nameUUIDFromBytes("$prefix|$tuple".toByteArray(Charsets.UTF_8)).toString()
    private suspend fun optional(table:String,id:String):JsonObject?=try {e.read(table,id)} catch(error:TowerError.Http) {if(error.status==404) null else throw error}
    private suspend fun installed() {
        val installation=backend.installations(boundary.workspaceId).singleOrNull {it.appNpub==boundary.appNpub}
        if(installation?.version!=app.version || installation.sha256!=app.sha256) throw TowerError.Http(409,"app_update_required",null)
    }
    private suspend fun owned(channel:String):Pair<String,JsonObject> {
        e.guard();val actor=e.actor();val graph=e.graph()
        val resource=graph.objects("resources")?.singleOrNull {it.string("id")==channel} ?: throw TowerError.Http(404,"unavailable",null)
        if(resource.string("owner_actor_id")!=actor || resource.obj("effective_permissions")?.bool("manage")!=true) throw TowerError.Http(403,"channel_owner_required",null)
        return actor to resource
    }
    suspend fun ownedChannels():List<ChannelRecord> {
        val actor=e.actor();val graph=e.graph();val revision=graph["access_revision"]
        val owned=graph.objects("resources").orEmpty().filter {it.string("owner_actor_id")==actor && it.obj("effective_permissions")?.bool("manage")==true}.associateBy {it.string("id")}
        val rows=e.all("channels").filter {it.string("id") in owned && it.string("archived_at")==null}
        if(e.graph()["access_revision"]!=revision) throw TowerError.Http(409,"enrollment_review_changed",null)
        return rows.map {ChannelRecord.parse(e.projectSource("channel",it.string("id")!!,it,owned.getValue(it.string("id"))))}.sortedBy {it.name.lowercase()}
    }
    /** Abandon the local retry without claiming to undo any approved remote writes.
     * A subsequent review reads their actual current state and CAS versions. */
    suspend fun reviewCurrentState(previous:Review) {
        owned(previous.channelId)
        if(!intents.compareAndSet(boundary,"agent-enrollment:pending",previous.value.toString(),jsonObjectOf("completed" to true,"superseded" to previous.operationId).toString())) throw TowerError.Http(409,"enrollment_pending_changed",null)
    }
    suspend fun review(host:FreshCoreEnrollmentHost,channel:String,profile:FreshCoreEnrollmentHost.Profile,sourceWrite:Boolean):Review {
        installed()
        val id=e.uuid(channel);val (manager,resource)=owned(id);val row=e.read("channels",id)
        val targets=host.targets();val selected=targets.profiles.singleOrNull {it.id==profile.id && it.npub==profile.npub} ?: throw TowerError.Http(409,"runtime_profile_changed",null)
        if(selected.npub==boundary.signerNpub) throw TowerError.Http(400,"self_agent_unsupported",null)
        if(row.string("kind")=="dm") {
            val meta=row.string("metadata_json")?.let {parseJsonObject(it.toByteArray(),"DM participants")}
            if(selected.npub !in meta?.strings("participant_npubs").orEmpty()) throw TowerError.Http(409,"agent_dm_participant_required",null)
        }
        val workspace=backend.read(boundary.workspaceId);val authority=backend.authority(boundary.workspaceId)
        val member=authority.members.singleOrNull {it.npub==selected.npub}
        if(member==null && workspace.ownerNpub!=boundary.signerNpub) throw TowerError.Http(403,"workspace_owner_add_agent_required",null)
        val connectionTuple="${boundary.workspaceId}|${boundary.appNpub}|$id|${targets.installationId}|$manager"
        val tuple="${boundary.workspaceId}|${boundary.appNpub}|$id|${targets.installationId}|${selected.npub}|$manager"
        val connectionId=stable("ambulando.autopilot-connection.v1",connectionTuple)
        val rosterId=stable("ambulando.workspace-agent.v1",tuple)
        val producerId=stable("ambulando.agent-producer.v1",tuple)
        val subscriptionId=stable("ambulando.agent-consumer.v1",tuple)
        val connection=optional("autopilot_connections",connectionId);val roster=optional("workspace_agents",rosterId)
        for(prior in listOfNotNull(connection,roster)) if(prior.string("container_id")!=id || prior.string("created_by_actor_id")!=manager || prior.string("updated_by_actor_id")!=manager) throw TowerError.Http(409,"agent_binding_owner_conflict",null)
        val graph=e.graph();val producer=graph.objects("resources")?.singleOrNull {it.string("id")==producerId}
        if(producer!=null && (producer.string("owner_actor_id")!=manager || producer.string("parent_resource_id")!=id || producer["inherit_permissions"]!=JsonArray(listOf(JsonPrimitive("read"))))) throw TowerError.Http(409,"agent_producer_binding_conflict",null)
        val hostConnection=targets.connections.singleOrNull {it.string("origin")==boundary.origin && it.string("serviceNpub")==workspace.serviceNpub}
        val configuration=jsonObjectOf("subscriptionId" to subscriptionId,"ownerNpub" to boundary.signerNpub,"profileId" to selected.id,"rosterId" to rosterId,
            "binding" to jsonObjectOf("profile" to "fresh_app","connectionId" to (hostConnection?.string("connectionId") ?: ""),"channelId" to id,"origin" to boundary.origin,"serviceNpub" to workspace.serviceNpub,"signerNpub" to selected.npub,"workspaceId" to boundary.workspaceId,"appNpub" to boundary.appNpub,"manifestVersion" to app.version.toString(),"manifestSha256" to app.sha256),
            "enabled" to true,"pollIntervalMs" to 30000,"callsPerMinute" to 120)
        val origin=TowerOrigin(boundary.origin)
        val transport=jsonObjectOf("mode" to if(origin.isFips) "fips" else "https","httpsEndpoint" to if(origin.isFips) null else boundary.origin,"fipsEndpoint" to if(origin.isFips) boundary.origin else null,"expectedServiceNpub" to workspace.serviceNpub)
        val hostReview=host.plan(configuration,workspace.ownerNpub,transport)
        val authorityIntent=if(member==null) backend.authorityIntent(boundary.workspaceId,authority.revision,listOf(CoreAuthorityOperation.AddMember(selected.npub,true))) else null
        val grants=e.generic("GET","/resources/$id/grants").objects("grants") ?: throw TowerError.Malformed("channel grants")
        val producerGrants=if(producer==null) emptyList() else e.generic("GET","/resources/$producerId/grants").objects("grants") ?: throw TowerError.Malformed("producer grants")
        e.guard();val (stillOwner,currentResource)=owned(id)
        if(stillOwner!=manager || currentResource["revision"]!=resource["revision"]) throw TowerError.Http(409,"enrollment_review_changed",null)
        return Review(jsonObjectOf("operation_id" to UUID.randomUUID().toString(),"channel_id" to id,"channel_name" to row.string("name"),"host_origin" to host.origin.url,"installation_id" to targets.installationId,"runtime_service_npub" to targets.serviceNpub,
            "profile_id" to selected.id,"profile_label" to selected.label,"bot_npub" to selected.npub,"manager_actor" to manager,"adds_member" to (member==null),"source_write" to sourceWrite,
            "connection_id" to connectionId,"roster_id" to rosterId,"producer_id" to producerId,"subscription_id" to subscriptionId,"host_review" to hostReview,
            "channel_resource" to resource,"channel_grants" to grants,"producer_resource" to producer,"producer_grants" to producerGrants,"connection_row" to connection,"roster_row" to roster,
            "authority_intent" to authorityIntent?.let {jsonObjectOf("body" to it.body,"mutation_id" to it.mutationId,"expected_revision" to it.expectedRevision,"sha256" to it.bodySha256,"service" to it.serviceNpub)}))
    }
    suspend fun pending():Review? {e.guard();return intents.load(boundary,"agent-enrollment:pending")?.let {parseJsonObject(it.toByteArray(),"pending enrollment") }?.takeUnless {it.bool("completed")==true}?.let(::Review)}
    suspend fun approve(review:Review, nip44:Nip44? = null, bindInbox: (suspend (Review) -> Unit)? = null, progress:(String)->Unit = {}):Result {
        val inbox = FreshCoreCanonicalIds.personalInboxChannel(boundary.workspaceId, boundary.appNpub, boundary.signerNpub)
        suspend fun checkChoice() {
            e.guard()
            if (review.channelId == inbox) verifyChoice(review.botNpub)
            e.guard()
        }
        checkChoice()
        if (review.channelId == inbox && bindInbox == null) throw TowerError.Http(409, "open_personal_inbox", null)
        progress("Workspace membership")
        installed()
        val v=review.value;val (manager,_)=owned(review.channelId)
        if(v.string("manager_actor")!=manager) throw TowerError.Http(409,"enrollment_owner_changed",null)
        val host=host(TowerOrigin(review.hostOrigin));val fingerprint=Sha256Hex.of(v.toString())
        val previous=intents.load(boundary,"agent-enrollment:pending")
        val pending=previous?.let {parseJsonObject(it.toByteArray(),"pending enrollment")}?.bool("completed")!=true && previous!=null
        if(pending && previous!=v.toString()) throw TowerError.Http(409,"enrollment_pending",null)
        if(!pending && !intents.compareAndSet(boundary,"agent-enrollment:pending",previous,v.toString())) throw TowerError.Http(409,"enrollment_pending",null)
        e.guard()
        val member=backend.authority(boundary.workspaceId).members.singleOrNull {it.npub==review.botNpub}
        if(member==null) {
            val saved=v.obj("authority_intent") ?: throw TowerError.Http(409,"enrollment_membership_changed",null)
            val intent=CoreAuthorityChangeIntent(backend.boundary,saved.string("service")!!,boundary.workspaceId,saved.string("expected_revision")!!,saved.string("mutation_id")!!,1,saved.string("body")!!,saved.string("sha256")!!)
            backend.changeAuthority(intent)
        }
        val membership = backend.authority(boundary.workspaceId)
        val agent = membership.members.singleOrNull { it.npub == review.botNpub && it.isAgentMember() }
            ?: throw TowerError.Http(409, "runtime_actor_unavailable", null)
        val bot = agent.actorId
        val encrypted = WorkspaceEncryption.isEncrypted(boundary.origin, boundary.workspaceId)
        if (encrypted) {
            progress("Workspace key")
            e.guard()
            WorkspaceEncryptionAdmin.ensureAgentKey(raw.guardedBy { current() == boundary }, boundary.workspaceId, boundary.signerNpub, review.botNpub, nip44)
        }
        if (encrypted || membership.groups.any { it.membershipManaged && it.kind == "system" && it.name == "Agents" }) {
            progress("Automatic groups")
            val authority = if (encrypted) backend.authority(boundary.workspaceId) else membership
            if (!authority.hasAgentGroups(agent)) throw TowerError.Http(409, "agent_groups_pending", null)
        }
        progress("Agent profile and channel access")
        val targets = host.targets()
        if (targets.installationId != v.string("installation_id") || targets.serviceNpub != v.string("runtime_service_npub") ||
            targets.profiles.none { it.id == v.string("profile_id") && it.npub == review.botNpub })
            throw TowerError.Http(409, "runtime_profile_changed", null)

        val checkpoint = "agent-enrollment:profile:${review.operationId}"
        val confirmed = "$fingerprint|$bot"
        if (intents.load(boundary, checkpoint) != confirmed) {
            e.transact("agent-enrollment:${review.operationId}",jsonObjectOf("review_sha256" to fingerprint), beforeSend = { checkChoice() }) {
                val (_,channel)=owned(review.channelId)
                if(channel["revision"]!=v.obj("channel_resource")?.get("revision")) throw TowerError.Http(409,"enrollment_review_changed",null)
                fun grants(rows:List<JsonObject>,write:Boolean,manage:Boolean):List<JsonObject> {
                    val old=rows.singleOrNull {it.string("principal_type")=="actor" && it.string("principal_id")==bot}
                    val rest=rows.filterNot {it===old}.map {jsonObjectOf("principal_type" to it["principal_type"],"principal_id" to it["principal_id"],"read" to it["read"],"write" to it["write"],"manage" to it["manage"])}
                    return rest+jsonObjectOf("principal_type" to "actor","principal_id" to bot,"read" to true,"write" to (write || old?.bool("write")==true),"manage" to (manage || old?.bool("manage")==true))
                }
                val producer=v.obj("producer_resource")
                val connection=v.obj("connection_row");val roster=v.obj("roster_row")
                if(optional("autopilot_connections",v.string("connection_id")!!)?.get("row_version")!=connection?.get("row_version") || optional("workspace_agents",v.string("roster_id")!!)?.get("row_version")!=roster?.get("row_version")) throw TowerError.Http(409,"enrollment_review_changed",null)
                val ops=ArrayList<JsonObject>()
                ops+=jsonObjectOf("kind" to "resource_grants","resource_id" to review.channelId,"expected_revision" to channel["revision"],"grants" to grants(v.objects("channel_grants")!!,review.addsEditing,false))
                if(producer==null) ops+=jsonObjectOf("kind" to "resource_create","resource_id" to v["producer_id"],"parent_resource_id" to review.channelId,"inherit_permissions" to listOf("read"))
                ops+=jsonObjectOf("kind" to "resource_grants","resource_id" to v["producer_id"],"expected_revision" to (producer?.get("revision") ?: JsonPrimitive("1")),"grants" to grants(v.objects("producer_grants")!!,true,true))
                ops+=e.op("autopilot_connections",v.string("connection_id")!!,jsonObjectOf("name" to "Autopilot","endpoint_url" to review.hostOrigin,"service_npub" to v["runtime_service_npub"],"fips_transport_npub" to if(host.origin.isFips) host.origin.host.removeSuffix(".fips") else null,"enabled" to true,"archived_at" to null,"metadata_json" to (connection?.string("metadata_json") ?: "{}")),connection,if(connection==null) review.channelId else null)
                ops+=e.op("workspace_agents",v.string("roster_id")!!,jsonObjectOf("connection_id" to v["connection_id"],"agent_npub" to review.botNpub,"display_name" to review.profileLabel,"avatar_url" to roster?.get("avatar_url"),"sort_order" to (roster?.get("sort_order") ?: JsonPrimitive(0)),"is_visible" to true,"archived_at" to null,"runtime_installation_id" to v["installation_id"],"runtime_actor_npub" to review.botNpub,"runtime_service_npub" to v["runtime_service_npub"],"runtime_endpoint_url" to review.hostOrigin,"producer_resource_id" to v["producer_id"],"binding_revision" to ((roster?.get("binding_revision")?.jsonPrimitive?.content?.toLongOrNull() ?: 0)+1).toString(),"metadata_json" to (roster?.string("metadata_json") ?: "{}")),roster,if(roster==null) review.channelId else null)
                ops
            }
            intents.compareAndSet(boundary, checkpoint, null, confirmed)
        }
        checkChoice()
        progress("Notification subscription")
        owned(review.channelId);installed()
        val existing = host.status(review.subscriptionId)
        val status = if (existing["configuration"] == JsonNull) {
            host.approve(v.obj("host_review")!!)
            host.status(review.subscriptionId)
        } else existing
        if(status.obj("configuration")?.string("subscriptionId")!=review.subscriptionId) throw TowerError.Malformed("enrollment service receipt")
        val expectedConfiguration=v.obj("host_review")!!.obj("plan")!!.obj("configuration")!!
        val actualConfiguration=status.obj("configuration")!!
        if(listOf("ownerNpub","profileId","rosterId","binding").any {actualConfiguration[it]!=expectedConfiguration[it]}) throw TowerError.Http(409,"enrollment_configuration_changed",null)
        val service=status.obj("status") ?: throw TowerError.Malformed("enrollment service status")
        if(service.string("kind")!="app-consumer-service") throw TowerError.Malformed("enrollment service kind")
        service.requireRunningSubscription(actualConfiguration)
        progress("Agent connectivity")
        if (!FreshCoreAgents(e).hasLiveActivity(review)) throw TowerError.Http(409, "agent_activity_pending", null)
        if (review.channelId == inbox) {
            progress("Inbox assignment")
            checkChoice()
            checkNotNull(bindInbox)(review)
        }
        e.guard();if(!intents.compareAndSet(boundary,"agent-enrollment:pending",v.toString(),jsonObjectOf("completed" to true,"operation_id" to review.operationId).toString())) throw TowerError.Http(409,"enrollment_pending_changed",null)
        return Result(true,service.bool("enabled")==true,service.bool("running")==true,service.string("error"))
    }
}

internal fun CoreAuthoritySnapshot.hasAgentGroups(agent: CoreAuthorityMember): Boolean =
    agent.isAgentMember() && agent in members && listOf("Agents", "Workspace").all { name ->
        val group = groups.singleOrNull { it.name == name && it.kind == "system" }
        group != null && CoreAuthorityGroupMember(group.groupId, agent.actorId) in groupMembers
    }

internal fun JsonObject.requireRunningSubscription(configuration: JsonObject) {
    val issue = when {
        this["error"] != JsonNull -> "watcher_error"
        this["enabled"] != JsonPrimitive(true) || configuration["enabled"] != JsonPrimitive(true) -> "watcher_disabled"
        this["running"] != JsonPrimitive(true) -> "watcher_stopped"
        else -> return
    }
    throw TowerError.Http(409, issue, null)
}

private fun CoreAuthorityMember.isAgentMember() =
    role != "app" && (kind == "agent" || (kind == "human" && role == "agent"))
