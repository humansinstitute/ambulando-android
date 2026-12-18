package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.crypto.NIP98
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*
import java.time.Instant

/** Original human-owner requests to one explicitly selected Autopilot origin.
 * This never borrows a bot session, expands a signing policy or activates a host. */
class FreshCoreEnrollmentHost(
    val origin:TowerOrigin,val owner:String,private val transport:HttpTransport,ownerSigner:EventSigner,private val now:()->Instant={Instant.now()},private val current:suspend ()->Unit,
) {
    data class Profile(val id:String,val npub:String,val label:String)
    data class Targets(val installationId:String,val serviceNpub:String,val endpoint:String,val profiles:List<Profile>,val connections:List<JsonObject>)
    private val base="/api/owners/$owner/app-consumers"
    private val signer=EventSigner {template->current();ownerSigner.sign(template).also {event->current();if(NostrKeys.npub(event.pubkey)!=owner || !SignatureVerifier.verify(event)) throw TowerError.Malformed("enrollment owner signer")}}
    init {require(NostrKeys.isValidNpub(owner))}
    private suspend fun request(method:String,path:String,body:JsonObject?=null):JsonObject {
        current();require(path=="$base/targets" || path=="/api/owners/$owner/control-plane/v1/agents" || path in setOf("$base/enrollment/plan","$base/enrollment/approve") || Regex("${Regex.escape(base)}/[a-f0-9-]{36}").matches(path))
        val bytes=body?.toString()?.toByteArray(Charsets.UTF_8)
        if(bytes!=null && bytes.size>32768) throw TowerError.Malformed("enrollment request limit")
        val url=origin.url+path;studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceGuard.checkUrl(url,method,bytes);val auth=NIP98.authorization(url,method,bytes,signer);current()
        val response=transport.send(HttpRequest(method,url,mapOf("Authorization" to auth,"Content-Type" to "application/json","Accept" to "application/json"),bytes));current()
        if(response.status !in 200..299) throw TowerError.Http(response.status,parseJsonObjectOrNull(response.body)?.string("code"),"agent enrollment")
        if(response.body.size>1_048_576) throw TowerError.Malformed("enrollment response limit")
        return parseJsonObject(response.body,"agent enrollment")
    }
    suspend fun targets():Targets {
        val value=request("GET","$base/targets")
        val installation=value.obj("installation") ?: throw TowerError.Http(409,"runtime_installation_unavailable",null)
        val npub=installation.string("npub") ?: throw TowerError.Malformed("runtime installation identity")
        val hex=NostrKeys.publicKeyHex(npub) ?: throw TowerError.Malformed("runtime installation identity")
        val id="autopilot_"+Sha256Hex.of(hex).take(32)
        if(installation.string("installationId")!=id || installation.string("endpoint")!=origin.url) throw TowerError.Malformed("runtime installation binding")
        val directory=request("GET","/api/owners/$owner/control-plane/v1/agents")
        if(directory.string("installation_id")!=id) throw TowerError.Malformed("runtime profile installation")
        val allowed=directory.objects("agents") ?: throw TowerError.Malformed("runtime profile directory")
        val profiles=value.objects("profiles")?.mapNotNull {row->
            val profile=row.string("profileId") ?: throw TowerError.Malformed("runtime profile id")
            val bot=row.string("botNpub") ?: throw TowerError.Malformed("runtime profile identity")
            if(profile.isEmpty() || profile.length>256 || !NostrKeys.isValidNpub(bot)) throw TowerError.Malformed("runtime profile identity")
            if(row.bool("enabled")!=true || allowed.none {it.string("agent_id")==profile && it.string("bot_npub")==bot && it.bool("can_instruct")==true}) null
            else Profile(profile,bot,row.string("label")?.take(512) ?: "Agent")
        } ?: throw TowerError.Malformed("runtime profiles")
        if(profiles.map {it.id}.toSet().size!=profiles.size) throw TowerError.Malformed("duplicate runtime profiles")
        return Targets(id,npub,origin.url,profiles,value.objects("connections") ?: throw TowerError.Malformed("runtime backend targets"))
    }
    suspend fun plan(configuration:JsonObject,workspaceOwner:String,transport:JsonObject):JsonObject {
        val response=request("POST","$base/enrollment/plan",jsonObjectOf("configuration" to configuration,"workspaceOwnerNpub" to workspaceOwner,"transport" to transport))
        return validatePlan(response,configuration,workspaceOwner,transport)
    }
    internal fun validatePlan(response:JsonObject,configuration:JsonObject,workspaceOwner:String,transport:JsonObject):JsonObject {
        val wrapper=response.obj("plan") ?: throw TowerError.Malformed("enrollment plan")
        val digest=response.string("planSha256") ?: throw TowerError.Malformed("enrollment plan digest")
        val canonical=response.string("planCanonicalJson") ?: throw TowerError.Malformed("enrollment canonical plan")
        val plan=parseJsonObject(canonical.toByteArray(Charsets.UTF_8),"canonical enrollment plan")
        if(plan!=wrapper) throw TowerError.Malformed("enrollment canonical plan")
        val actual=plan.obj("configuration") ?: throw TowerError.Malformed("enrollment configuration")
        val desired=configuration.obj("binding") ?: throw TowerError.Malformed("enrollment binding")
        val binding=actual.obj("binding") ?: throw TowerError.Malformed("enrollment binding")
        if(Sha256Hex.of(canonical)!=digest || plan.string("contract")!="ambulando-consumer-enrollment-v1" || plan.string("ownerNpub")!=owner || plan.string("workspaceOwnerNpub")!=workspaceOwner ||
            JsonObject(actual-"binding")!=JsonObject(configuration-"binding") || JsonObject(binding-"connectionId")!=JsonObject(desired-"connectionId") ||
            desired.string("connectionId")?.takeIf {it.isNotEmpty()}?.let {it!=binding.string("connectionId")}==true || plan.obj("transport")!=transport) throw TowerError.Malformed("enrollment review binding")
        FreshCoreMessagingProtocol.uuid(binding.string("connectionId") ?: throw TowerError.Malformed("host backend id"))
        val expires=plan.string("expiresAt")?.let {runCatching {Instant.parse(it)}.getOrNull()} ?: throw TowerError.Malformed("enrollment expiry")
        if(!expires.isAfter(now()) || expires.isAfter(now().plusSeconds(900))) throw TowerError.Malformed("enrollment expiry")
        val changes=response.obj("changes") ?: throw TowerError.Malformed("enrollment changes")
        val signing=changes.obj("signing") ?: throw TowerError.Malformed("enrollment signing review")
        if(changes.bool("schemaInstallation")!=false || changes.bool("recipientInboxGrant")!=false || changes["enabled"]!=configuration["enabled"] ||
            signing.string("scope")!="workspace_app" || signing.string("profileId")!=configuration.string("profileId") || listOf("origin","workspaceId","appNpub").any {signing[it]!=binding[it]} ||
            changes.obj("consumer")?.let {consumer->listOf("channelId","serviceNpub","signerNpub").any {consumer[it]!=binding[it]} || consumer["rosterId"]!=configuration["rosterId"]}!=false) throw TowerError.Malformed("enrollment signing scope")
        return response
    }
    suspend fun approve(review:JsonObject):JsonObject {
        val plan=review.obj("plan") ?: throw TowerError.Malformed("enrollment plan")
        val canonical=review.string("planCanonicalJson") ?: throw TowerError.Malformed("enrollment canonical plan")
        if(plan.string("ownerNpub")!=owner || parseJsonObject(canonical.toByteArray(),"canonical enrollment plan")!=plan || Sha256Hex.of(canonical)!=review.string("planSha256")) throw TowerError.Malformed("enrollment approval digest")
        return request("POST","$base/enrollment/approve",jsonObjectOf("planCanonicalJson" to canonical,"planSha256" to review["planSha256"],"approve" to true)).also {
            if(it.bool("approved")!=true) throw TowerError.Malformed("enrollment approval receipt")
        }
    }
    suspend fun status(subscription:String):JsonObject=request("GET","$base/${FreshCoreMessagingProtocol.uuid(subscription)}")
    suspend fun configure(subscription:String,configuration:JsonObject,workspaceOwner:String,revision:Long,operation:String):JsonObject {
        require(revision>=0)
        return request("PUT","$base/${FreshCoreMessagingProtocol.uuid(subscription)}",jsonObjectOf("configuration" to configuration,"workspaceOwnerNpub" to workspaceOwner,"expectedRevision" to revision,"operationId" to FreshCoreMessagingProtocol.uuid(operation)))
    }
}
