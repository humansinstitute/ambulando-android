package studio.otherstuff.ambulando.core.workspaces

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.transport.*

/** Origin comparison only; no FIPS provider/VPN/network behavior is simulated as success. */
class CoreBoundaryOriginTest {
    private val workspace="00000000-0000-4000-8000-000000000001"
    private val row="00000000-0000-4000-8000-000000000002"
    private val path="/api/v5/workspaces/$workspace/apps/${TestKeys.NPUB}/tables/tasks/rows/$row"
    @Test fun httpsDefaultAndExplicitFips443KeepExactSchemesAndEffectivePorts()=runBlocking {
        for(origin in listOf("https://core.example","https://core.example:8443","http://${TestKeys.NPUB}.fips:443","http://${TestKeys.NPUB}.fips:8443")) {
            val sent=mutableListOf<String>()
            val boundary=WorkspaceBoundary(TowerOrigin(origin).url,TestKeys.NPUB,TestKeys.NPUB,workspace)
            val guard=BoundaryGuardTransport(object:HttpTransport {
                override suspend fun send(request:HttpRequest):HttpResponse {sent+=request.url;return HttpResponse(200,byteArrayOf())}
            },boundary)
            guard.send(HttpRequest("GET",origin+path,emptyMap(),null))
            assertEquals(1,sent.size)
            val opposite=if(origin.startsWith("https:")) origin.replaceFirst("https:","http:") else origin.replaceFirst("http:","https:")
            try{guard.send(HttpRequest("GET",opposite+path,emptyMap(),null));fail("wrong scheme") }catch(_:BoundaryViolation){}
            assertEquals(1,sent.size)
        }
    }
}
