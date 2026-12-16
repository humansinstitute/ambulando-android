package studio.otherstuff.ambulando.core.managedai

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrEvent
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.nostr.SignatureVerifier
import studio.otherstuff.ambulando.core.nostr.WireJson
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpTransport
import java.util.Base64

class ManagedAiCreditTests {
    private val secret = ByteArray(32) { 8 }
    private val npub = NostrKeys.npub(NostrKeys.publicKeyHex(secret))!!
    private val signer = EventSigner { NostrKeys.sign(it.copy(createdAt = 1000), secret) }

    @Test fun exactSelfReadDisplaysLedgerCreditAndSignsEachRequestWithANewNonce() = runBlocking {
        val requests = mutableListOf<HttpRequest>()
        val reader = reader(projected(npub)) { requests += it }
        repeat(2) { assertEquals(ManagedAiCredit("USD 21.00", ManagedAiCredit.Admission.READY), reader.read(npub, signer)) }
        val events = requests.map { request ->
            assertEquals("GET", request.method)
            assertEquals("https://ambulando-ai.a.otherstuff.ai/v1/account", request.url)
            assertNull(request.body)
            assertNull(request.header("x-flightdeck-pg-app-npub"))
            val encoded = request.header("Authorization")!!.removePrefix("Nostr ")
            WireJson.decodeFromString<NostrEvent>(Base64.getDecoder().decode(encoded).decodeToString()).also {
                assertTrue(SignatureVerifier.verify(it))
                assertEquals(27235, it.kind)
                assertTrue(it.tags.contains(listOf("u", request.url)))
                assertTrue(it.tags.contains(listOf("method", "GET")))
                assertTrue(it.tags.single { tag -> tag[0] == "nonce" }[1].matches(Regex("[0-9a-f]{32}")))
            }
        }
        assertNotEquals(events[0].id, events[1].id)
    }

    @Test fun otherAccountOrRedirectNeverBecomesACreditBalance() = runBlocking {
        for (reader in listOf(reader(projected("other")), reader(projected(npub), 302), reader("{}"))) {
            assertTrue(runCatching { reader.read(npub, signer) }.exceptionOrNull() is ManagedAiCreditError)
        }
        var sent = false
        val result = runCatching { reader(projected(npub)) { sent = true }.read("other", signer) }
        assertTrue(result.isFailure)
        assertFalse(sent)
    }

    @Test fun balanceDoesNotOverrideAccountAdmission() = runBlocking {
        for ((state, admission) in listOf(
            "insufficient_credit" to ManagedAiCredit.Admission.INSUFFICIENT_CREDIT,
            "debt" to ManagedAiCredit.Admission.DEBT,
        )) {
            val result = reader(projected(npub, state)).read(npub, signer)
            assertEquals(ManagedAiCredit("USD 21.00", admission), result)
        }
        for (state in listOf("expired", "revoked", "")) {
            val account = reader(projected(npub, state))
            assertTrue(runCatching { account.read(npub, signer) }.exceptionOrNull() is ManagedAiCreditError)
        }
    }

    private fun projected(owner: String, state: String = "ok") =
        """{"version":1,"currency":"USD","owner":{"kind":"person","npub":"$owner"},
           "available":{"pico_usd":"21000000000000","display":"USD 21.00"},"admission":{"state":"$state"}}"""

    private fun reader(body: String, status: Int = 200, receive: (HttpRequest) -> Unit = {}) =
        ManagedAiCreditReader(object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                receive(request)
                return HttpResponse(status, body.encodeToByteArray())
            }
        })
}
