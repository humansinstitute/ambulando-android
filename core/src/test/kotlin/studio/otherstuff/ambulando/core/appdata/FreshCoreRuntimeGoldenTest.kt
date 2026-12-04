package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.net.URI
import java.time.Instant

/** Replays public synthetic records captured by the real producer. Network ACL
 * responses are fixtures; actual backend permission tests live separately. */
class FreshCoreRuntimeGoldenTest {
    @Test fun actualProducerProofsRetainContiguousHistoryButWithdrawLiveAfterRevoke()=runBlocking {
        val golden=parseJsonObject(javaClass.getResourceAsStream("/fresh-core/runtime-golden.json")!!.readBytes(),"golden")
        val b=golden.obj("binding")!!
        val boundary=WorkspaceBoundary(b.string("origin")!!,TestKeys.NPUB,b.string("appNpub")!!,b.string("workspaceId")!!)
        var revoked=false;var gap=false
        val rows=mapOf("workspace_agents" to listOf(golden.obj("roster")!!),"autopilot_connections" to listOf(golden.obj("connection")!!),
            "messages" to listOf(golden.obj("currentMessage")!!),"agent_activities" to listOf(golden.obj("activity")!!),"agent_activity_commentary" to golden.objects("commentary")!!)
        val network=object:HttpTransport {override suspend fun send(request:HttpRequest):HttpResponse {
            check(request.method in setOf("GET","POST"))
            val path=URI(request.url).path
            val value=when {
                path.endsWith("/authority")->jsonObjectOf("workspace_id" to boundary.workspaceId,"members" to golden["directory"])
                path.endsWith("/resources/graph")->if(revoked) golden.obj("producerRevoked")!!.obj("graph")!! else golden.obj("resources")!!
                path.contains("/history")->golden.obj("messageHistory")!!
                path.contains("/tables/")-> {
                    val table=path.substringAfter("/tables/").substringBefore('/')
                    if(path.endsWith("/query")) {
                        val input=parseJsonObject(request.body!!,"query");val where=input.objects("where").orEmpty()
                        var selected=rows[table].orEmpty().filter {row->where.all {condition->
                            val v=row[condition.string("column")!!];val expected=condition["value"]
                            when(condition.string("op")) {"eq"->v==expected;"gt"->v!!.jsonPrimitive.content.toLong()>expected!!.jsonPrimitive.content.toLong();"lte"->v!!.jsonPrimitive.content.toLong()<=expected!!.jsonPrimitive.content.toLong();else->error("predicate")}
                        }}
                        if(table=="agent_activity_commentary") selected=selected.sortedBy {it["sequence"]!!.jsonPrimitive.content.toLong()}.filterNot {gap && it["sequence"]!!.jsonPrimitive.content=="2"}
                        jsonObjectOf("rows" to selected,"has_more" to false,"after" to null)
                    } else {
                        val id=path.substringAfterLast('/')
                        val row=if(table in setOf("threads","channels")) jsonObjectOf("id" to id,"workspace_id" to boundary.workspaceId,"row_version" to "1") else rows[table]!!.single {it.string("id")==id}
                        jsonObjectOf("row" to row)
                    }
                }
                else->error("Unexpected $path")
            }
            return HttpResponse(200,value.toString().toByteArray())
        }}
        val signer=EventSigner {NostrKeys.sign(it,Hex.decode(TestKeys.SECRET_HEX)!!)}
        val raw=TowerClient(TowerOrigin(boundary.origin),network,signer)
        val backBoundary=CoreBackendBoundary(boundary.origin,boundary.signerNpub)
        val backend=CoreBackendApi(raw,backBoundary,b.string("serviceNpub")!!){backBoundary}
        val schema=javaClass.getResource("/app-schema/ambulando-core-v1.json")!!.readText()
        val engine=FreshCorePersonalEngine(raw,boundary,backend,schema,{boundary},object:FreshCoreIntentStore {override suspend fun load(boundary:WorkspaceBoundary,key:String):String?=null;override suspend fun compareAndSet(boundary:WorkspaceBoundary,key:String,expected:String?,replacement:String):Boolean=error("Read-only proof replay") })
        val agents=FreshCoreAgents(engine){Instant.parse(golden.string("capturedAt"))}
        suspend fun read()=agents.route("GET",listOf("agent-activities"),mapOf("channel_id" to b.string("channelId")!!),JsonObject(emptyMap())).objects("agent_activities")!!.single()
        val live=read();assertEquals("4",live.string("commentary_cursor"));assertEquals(4,live.objects("commentary_history")!!.size)
        assertEquals(true,live.bool("fresh_live_proof"))
        revoked=true
        val history=read();assertEquals(false,history.bool("fresh_live_proof"));assertEquals(4,history.objects("commentary_history")!!.size)
        gap=true
        try {read();fail("No cursor across a missing signed sequence")} catch(error:TowerError.Http) {assertEquals("commentary_sequence_gap",error.code)}
    }
}
