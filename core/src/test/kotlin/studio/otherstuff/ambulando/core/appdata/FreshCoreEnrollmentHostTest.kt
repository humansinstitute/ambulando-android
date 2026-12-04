package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*
import java.time.Instant

/** Public synthetic bytes captured from the actual owner-enrollment route.
 * Verifies native review interoperability, not live service activation. */
class FreshCoreEnrollmentHostTest {
    private val golden=parseJsonObject(javaClass.getResourceAsStream("/fresh-core/enrollment-golden.json")!!.readBytes(),"golden")
    private val response=parseJsonObject(golden.string("responseBody")!!.toByteArray(),"response")
    private val plan=response.obj("plan")!!
    private val host=FreshCoreEnrollmentHost(TowerOrigin("https://host.example"),plan.string("ownerNpub")!!,
        object:HttpTransport {override suspend fun send(request:HttpRequest):HttpResponse=error("Review must not write")},
        EventSigner {error("Review must not sign")},now={Instant.parse(golden.string("capturedAt"))},current={})
    private fun check(value:JsonObject)=host.validatePlan(value,plan.obj("configuration")!!,plan.string("workspaceOwnerNpub")!!,plan.obj("transport")!!)
    @Test fun actualCanonicalStringAcceptsUnicodeNumbersReorderingAndDurableReencoding() {
        assertEquals(response,check(response))
        val reordered=parseJsonObject(golden.string("reorderedResponseBody")!!.toByteArray(),"reordered")
        assertEquals(response,check(reordered))
        val reopened=parseJsonObject(response.toString().toByteArray(),"reopened")
        assertEquals(response.string("planCanonicalJson"),check(reopened).string("planCanonicalJson"))
        assertTrue(plan.obj("configuration")!!.string("profileId")!!.contains("雪/\""))
        assertNotEquals(Sha256Hex.of(plan.toString()),response.string("planSha256"))
        val approval=parseJsonObject(golden.string("approvalRequestBody")!!.toByteArray(),"approval")
        assertEquals(response.string("planCanonicalJson"),approval.string("planCanonicalJson"))
    }
    @Test fun changedWrapperCanonicalBytesDigestAndScopeCannotBeApproved() {
        val signing=response.obj("changes")!!.obj("signing")!!
        val changes=JsonObject(response.obj("changes")!!+("signing" to JsonObject(signing+("scope" to JsonPrimitive("channel")))))
        for(value in listOf(
            JsonObject(response+("plan" to JsonObject(plan+("ownerNpub" to JsonPrimitive("foreign"))))),
            JsonObject(response+("planCanonicalJson" to JsonPrimitive(response.string("planCanonicalJson")+" "))),
            JsonObject(response+("planSha256" to JsonPrimitive("0".repeat(64)))),
            JsonObject(response+("changes" to changes)))) {
            try {check(value);fail("Changed reviewed authority must fail")} catch(_:TowerError.Malformed) {}
        }
    }
}
