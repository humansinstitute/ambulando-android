package studio.otherstuff.ambulando.core.managedai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerError
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import java.util.Base64

private const val SITE = "https://account.ambulando.test"

/** Website double: checks each request's exact NIP-98 binding and answers with contract-shaped JSON (account-v1 / ai-service-v1 §6). */
private class Website(val responses: MutableMap<String, Pair<Int, String>>) : HttpTransport {
    val seen = mutableListOf<Pair<HttpRequest, JsonObject>>()
    override suspend fun send(request: HttpRequest): HttpResponse {
        val auth = request.header("Authorization")!!
        val event = Json.parseToJsonElement(String(Base64.getDecoder().decode(auth.removePrefix("Nostr ")))) as JsonObject
        val tags = (event["tags"] as JsonArray).map { (it as JsonArray).map { v -> v.jsonPrimitive.content } }
        assertEquals(27235, event["kind"]!!.jsonPrimitive.content.toInt())
        assertEquals(request.url, tags.single { it[0] == "u" }[1])
        assertEquals(request.method, tags.single { it[0] == "method" }[1])
        val payload = tags.firstOrNull { it[0] == "payload" }?.get(1)
        if (request.body != null) assertEquals(Sha256Hex.of(request.body!!), payload) else assertNull(payload)
        seen += request to event
        val key = "${request.method} ${request.url.removePrefix(SITE)}"
        val (status, body) = responses[key] ?: (404 to """{"error":"Not found"}""")
        return HttpResponse(status, body.toByteArray())
    }
}

private val ACCOUNT = """{"available":true,"mode":"test","projection":{"version":1,"account_id":"a1","owner":{"kind":"person","npub":"npub1x"},"currency":"USD",
"available":{"pico_usd":"75000000000000","display":"USD 75.00"},"monthly_included":{"pico_usd":"50000000000000","display":"USD 50.00","expires_at":"2027-01-09T00:00:00Z"},
"purchased":{"pico_usd":"25000000000000","display":"USD 25.00"},"adopted":{"pico_usd":"0","display":"USD 0.00"},"held":{"pico_usd":"210000000000","display":"USD 0.21","open_calls":1},
"pending_reconcile":{"count":0},"debt":{"pico_usd":"0","display":"USD 0.00"},"admission":{"state":"ok","minimum":{"pico_usd":"210000000000","display":"USD 0.21"}},
"topup_options_usd_cents":[2500,5000],"as_of":"2026-12-10T00:00:00Z","future_field":true},"subscriptions":[{"id":"sub_1","status":"active","attemptId":"x"}],"topups":[]}"""

class ManagedAiAPITest {
    private val secret = ByteArray(32) { 0x31 }
    private fun api(site: Website) = ManagedAiAPI(TowerClient(TowerOrigin(SITE), site, { NostrKeys.sign(it, secret) }))

    @Test fun accountIsReadFromTheLedgerProjectionWithExactSignatures() = runBlocking<Unit> {
        val site = Website(mutableMapOf("GET /api/ai/account" to (200 to ACCOUNT)))
        val a = api(site).account()
        assertTrue(a.available); assertTrue(a.activeSubscription); assertTrue(a.testPayments)
        assertEquals("USD 75.00", a.availableCredit!!.display)
        assertEquals("2027-01-09T00:00:00Z", a.monthlyExpiresAt)
        assertEquals(AdmissionState.OK, a.admission)
        assertEquals(1, a.openCalls)
        assertEquals(listOf(2500, 5000), a.topupOptionsUsdCents)
        assertEquals(NostrKeys.publicKeyHex(secret), site.seen.single().second["pubkey"]!!.jsonPrimitive.content)
    }

    @Test fun belowTheGateIsReportedAndUnavailableServiceIsNotAnError() = runBlocking<Unit> {
        val low = ACCOUNT.replace("\"state\":\"ok\"", "\"state\":\"insufficient_credit\"")
        assertEquals(AdmissionState.INSUFFICIENT_CREDIT, api(Website(mutableMapOf("GET /api/ai/account" to (200 to low)))).account().admission)
        val off = api(Website(mutableMapOf("GET /api/ai/account" to (200 to """{"available":false,"reason":"ai_service_unavailable"}""")))).account()
        assertFalse(off.available); assertEquals("ai_service_unavailable", off.reason)
    }

    @Test fun topUpsOnlyOfferTheApprovedAmountsAndCreditOnlyOnVerifiedState() = runBlocking<Unit> {
        val id = "0b6f8f0e-8a4b-4d3c-9f1e-2a3b4c5d6e7f"
        val site = Website(mutableMapOf(
            "POST /api/ai/topups" to (200 to """{"topupId":"$id","checkoutUrl":"https://checkout.stripe.com/c/pay/cs_test_1"}"""),
            "GET /api/ai/topups/$id" to (200 to """{"topupId":"$id","amountCents":2500,"state":"checkout_open"}"""),
        ))
        val a = api(site)
        assertThrows(ManagedAiFailure::class.java) { runBlocking { a.startTopup(1000) } }
        assertTrue("an invalid amount never reaches the network", site.seen.isEmpty())
        val c = a.startTopup(2500)
        assertEquals(id, c.id)
        val body = String(site.seen.last().first.body!!)
        assertTrue(body.contains("\"amountCents\":2500") && body.contains("\"returnTo\":\"app\""))
        assertEquals(TopupState.CHECKOUT_OPEN, a.topup(id).state)
        site.responses["GET /api/ai/topups/$id"] = 200 to """{"topupId":"$id","amountCents":2500,"state":"credited"}"""
        assertEquals(TopupState.CREDITED, a.topup(id).state)
        assertThrows(TowerError::class.java) { runBlocking { a.topup("../admin") } }
    }

    @Test fun cloudSetupResumesAndReportsTheWorkspaceGapTruthfully() = runBlocking<Unit> {
        val id = "1c7f9a10-9b5c-4e4d-8a2f-3b4c5d6e7f80"
        val site = Website(mutableMapOf(
            "POST /api/cloud/setup" to (200 to """{"attemptId":"$id","checkoutUrl":"https://checkout.stripe.com/c/pay/cs_test_2"}"""),
            "GET /api/cloud/setup/$id" to (200 to """{"attemptId":"$id","kind":"cloud","state":"credit_ready_workspace_blocked","subscriptionId":"sub_1","ai":{"state":"done"},"workspace":{"state":"blocked","ref":null},"operations":[],"lastError":"nstack_subscription_funding_unavailable: …"}"""),
        ))
        val a = api(site)
        assertEquals(id, a.startCloud().id)
        val s = a.setup(id)
        assertTrue(s.creditReady); assertTrue(s.settled); assertEquals("blocked", s.workspaceState)
        assertTrue(s.lastError!!.startsWith("nstack_subscription_funding_unavailable"))
    }

    @Test fun failuresAreClassified() = runBlocking<Unit> {
        val site = Website(mutableMapOf(
            "POST /api/cloud/setup" to (409 to """{"error":"You already have a Cloud subscription.","code":"subscription_exists"}"""),
            "POST /api/ai/topups" to (503 to """{"error":"…","code":"live_payments_disabled"}"""),
            "GET /api/ai/account" to (401 to """{"error":"Invalid authorization","code":"unauthenticated"}"""),
        ))
        val a = api(site)
        assertEquals(ManagedAiFailure.Kind.SUBSCRIPTION_EXISTS, runCatching { a.startCloud() }.exceptionOrNull().let { (it as ManagedAiFailure).kind })
        assertEquals(ManagedAiFailure.Kind.LIVE_PAYMENTS_DISABLED, runCatching { a.startTopup(5000) }.exceptionOrNull().let { (it as ManagedAiFailure).kind })
        assertEquals(ManagedAiFailure.Kind.UNAUTHENTICATED, runCatching { a.account() }.exceptionOrNull().let { (it as ManagedAiFailure).kind })
        val bad = api(Website(mutableMapOf("GET /api/ai/account" to (200 to """{"available":true,"projection":{"version":2}}"""))))
        assertEquals(ManagedAiFailure.Kind.MALFORMED, runCatching { bad.account() }.exceptionOrNull().let { (it as ManagedAiFailure).kind })
    }
}

class ManagedAiControllerTest {
    private val secret = ByteArray(32) { 0x32 }
    private val topupId = "2d8a0b21-0c6d-4f5e-9b3a-4c5d6e7f8091"

    @Test fun aReturnFromThePaymentPageOnlyCountsAfterServerVerification() = runBlocking<Unit> {
        val low = ACCOUNT.replace("\"state\":\"ok\"", "\"state\":\"insufficient_credit\"")
        val site = Website(mutableMapOf(
            "GET /api/ai/account" to (200 to low),
            "POST /api/ai/topups" to (200 to """{"topupId":"$topupId","checkoutUrl":"https://checkout.stripe.com/c/pay/cs_test_3"}"""),
            "GET /api/ai/topups/$topupId" to (200 to """{"topupId":"$topupId","amountCents":5000,"state":"checkout_open"}"""),
        ))
        val c = ManagedAiController(ManagedAiAPI(TowerClient(TowerOrigin(SITE), site, { NostrKeys.sign(it, secret) })))
        c.load()
        assertTrue(c.snapshot().paused)
        c.startTopup(5000)
        assertEquals("https://checkout.stripe.com/c/pay/cs_test_3", c.snapshot().checkoutUrl)
        c.refresh()                                       // came back, provider not yet verified
        assertEquals(TopupState.CHECKOUT_OPEN, c.snapshot().pendingTopup!!.state)
        assertTrue(c.snapshot().paused)
        site.responses["GET /api/ai/topups/$topupId"] = 200 to """{"topupId":"$topupId","amountCents":5000,"state":"credited"}"""
        site.responses["GET /api/ai/account"] = 200 to ACCOUNT
        c.refresh()
        assertEquals(TopupState.CREDITED, c.snapshot().pendingTopup!!.state)
        assertNull(c.snapshot().checkoutUrl)
        assertFalse(c.snapshot().paused)
        c.startTopup(1000)
        assertEquals(ManagedAiFailure.Kind.INVALID_AMOUNT, c.snapshot().failure!!.kind)
    }
}
