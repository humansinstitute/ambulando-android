package studio.otherstuff.ambulando.core.workspaces

import kotlinx.serialization.json.*
import org.junit.Assert.*
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.transport.*
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.UUID

/** Native enrollment against actual NStack; the owner host route and personal choice are simulated. No subprocess, model or real watcher is started. */
internal suspend fun checkNativeEnrollment(raw:TowerClient,boundary:WorkspaceBoundary,backend:CoreBackendApi,schema:String,channel:String,bot:String,service:String,directory:File,
    sourceWrite:Boolean=false,workspaceOwnerNpub:String=boundary.signerNpub):FreshCoreAgentEnrollment.Review {
    val hostOrigin=TowerOrigin("https://enrollment-fixture.invalid")
    val installation="autopilot_"+Sha256Hex.of(NostrKeys.publicKeyHex(service)!!).take(32)
    var approved:JsonObject?=null;var approvalBytes:String?=null;var approvals=0;var coreWrites=0;val coreBodies=mutableListOf<String>()
    val transport=object:HttpTransport {override suspend fun send(request:HttpRequest):HttpResponse {
        if(!request.url.startsWith(hostOrigin.url+"/")) {
            if(request.url.endsWith("/transaction") || request.url.endsWith("/batch")) {coreWrites++;coreBodies+=String(request.body!!)}
            return raw.transport.send(request)
        }
        val path=request.url.substringAfter(hostOrigin.url)
        val input=request.body?.let {parseJsonObject(it,"host request")}
        val value=when {
            path.endsWith("/targets")->jsonObjectOf("installation" to jsonObjectOf("npub" to service,"installationId" to installation,"endpoint" to hostOrigin.url),"connections" to emptyList<JsonObject>(),"profiles" to listOf(jsonObjectOf("profileId" to "native-fixture","botNpub" to bot,"label" to "Fixture agent","enabled" to true)))
            path.endsWith("/control-plane/v1/agents")->jsonObjectOf("installation_id" to installation,"agents" to listOf(jsonObjectOf("agent_id" to "native-fixture","bot_npub" to bot,"can_instruct" to true)))
            path.endsWith("/enrollment/plan")-> {
                val configuration=input!!.obj("configuration")!!
                val binding=JsonObject(configuration.obj("binding")!!+("connectionId" to JsonPrimitive(UUID.randomUUID().toString())))
                val plan=jsonObjectOf("contract" to "ambulando-consumer-enrollment-v1","ownerNpub" to boundary.signerNpub,"workspaceOwnerNpub" to workspaceOwnerNpub,
                    "configuration" to JsonObject(configuration+("binding" to binding)),"transport" to input["transport"],"expiresAt" to Instant.now().plusSeconds(600).toString())
                val canonical=plan.toString()
                jsonObjectOf("plan" to plan,"planCanonicalJson" to canonical,"planSha256" to Sha256Hex.of(canonical),"changes" to jsonObjectOf("schemaInstallation" to false,"recipientInboxGrant" to false,"enabled" to true,
                    "signing" to jsonObjectOf("scope" to "workspace_app","profileId" to configuration["profileId"],"origin" to binding["origin"],"workspaceId" to binding["workspaceId"],"appNpub" to binding["appNpub"]),
                    "consumer" to jsonObjectOf("channelId" to binding["channelId"],"serviceNpub" to binding["serviceNpub"],"signerNpub" to binding["signerNpub"],"rosterId" to configuration["rosterId"])))
            }
            path.endsWith("/enrollment/approve")-> {
                val bytes=String(request.body!!)
                if(approvalBytes==null) approvalBytes=bytes else assertEquals("Exact approval after SQLite reopen",approvalBytes,bytes)
                val canonical=input!!.string("planCanonicalJson")!!;assertEquals(Sha256Hex.of(canonical),input.string("planSha256"))
                approved=parseJsonObject(canonical.toByteArray(),"approved").obj("configuration")!!
                approvals++;if(approvals==1) throw IOException("Lost approved response")
                jsonObjectOf("approved" to true,"status" to jsonObjectOf("kind" to "app-consumer-service","enabled" to false,"running" to false))
            }
            else->jsonObjectOf("configuration" to approved,"revision" to 2,"status" to jsonObjectOf("kind" to "app-consumer-service","enabled" to false,"running" to false,"error" to null))
        }
        return HttpResponse(200,value.toString().toByteArray())
    }}
    val client=TowerClient(raw.origin,transport,raw.signer)
    val storeDir=File(directory,"enrollment-intents")
    fun controllerFor(store: LocalStore) =
        FreshCoreAgentEnrollment(client, boundary, backend, schema, { boundary }, FreshCoreSqliteIntentStore(store)) {
            assertEquals(bot, it)
        }
    var writesAfterUnknown=0
    var snapshot:List<JsonObject> = emptyList()
    var approvedReview:FreshCoreAgentEnrollment.Review?=null
    suspend fun state(review:FreshCoreAgentEnrollment.Review,store:LocalStore):List<JsonObject> {
        val engine=FreshCorePersonalEngine(raw,boundary,backend,schema,{boundary},FreshCoreSqliteIntentStore(store))
        return listOf(engine.read("autopilot_connections",review.value.string("connection_id")!!),engine.read("workspace_agents",review.value.string("roster_id")!!),
            engine.graph().objects("resources")!!.single {it.string("id")==review.value.string("producer_id")})
    }
    LocalStore(storeDir).use {store->
        val controller=controllerFor(store)
        val host=controller.host(hostOrigin);val profile=host.targets().profiles.single()
        val before=coreWrites;val review=controller.review(host,channel,profile,sourceWrite)
        assertEquals("Review never grants authority",before,coreWrites)
        try {controller.approve(review, bindInbox = { fail("Watcher has not confirmed enrollment") });fail("Unknown approval must remain pending")} catch(_:IOException) {}
        assertNotNull(controller.pending());writesAfterUnknown=coreWrites
        snapshot=state(controller.pending()!!,store)
    }
    LocalStore(storeDir).use {store->
        val controller=controllerFor(store)
        val review=controller.pending()!!
        approvedReview=review
        try { controller.approve(review, bindInbox = { fail("Watcher has not confirmed enrollment") }); fail("Disabled watcher must stay pending") }
        catch (error: TowerError.Http) { assertEquals("watcher_disabled", error.code) }
        assertEquals("Confirmed profile must not be written again", writesAfterUnknown, coreWrites)
        assertEquals("Replay must not change actual binding/resource revisions or state",snapshot,state(review,store))
        assertEquals(review, controller.pending())
    }
    assertEquals(1,approvals)
    println("NATIVE_ENROLLMENT=actual NStack owner binding/grants; nonmutating review; unknown host approval; exact SQLite reopen retry; disabled current status retained; host route simulated, no actual execution claim")
    return approvedReview!!
}
