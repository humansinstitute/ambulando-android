package studio.otherstuff.ambulando.core.managedai

import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*

class AiUsageTest {
    private val secret = ByteArray(32) { 8 }
    private val owner = NostrKeys.npub(NostrKeys.publicKeyHex(secret))!!
    private val signer = EventSigner { NostrKeys.sign(it, secret) }
    private val row = """{"key":"2026-12-12","spend":"123","tokens":null}"""
    private val response = """{"owner":{"kind":"person","npub":"$owner"},"available":"200","held":"10",
        "monthly":"150","purchased":"50","trial":"20","adopted":"0","debt":"10",
        "daily":[$row],"monthly_spend":[$row],"agents":[$row],"models":[$row],
        "history":[{"id":"123","at":"2026-12-12T12:00:00.120000Z","kind":"charge","delta":"-123",
        "agent":null,"model":"example","tokens":null}],"next_before":"123","extra":"ignore"}"""
    private val calls = mutableListOf<HttpRequest>()
    private val reader = ManagedAiCreditReader(object : HttpTransport {
        override suspend fun send(request: HttpRequest): HttpResponse {
            calls += request
            return HttpResponse(200, response.encodeToByteArray())
        }
    })

    @Test fun signedPageReconcilesWithoutRounding() = runBlocking {
        val page = reader.usage(owner, signer, "124")
        val request = calls.single()
        assertEquals("GET", request.method)
        assertEquals("https://ambulando-ai.a.otherstuff.ai/v1/account/usage?limit=25&before=124", request.url)
        assertNull(request.body)
        val event = WireJson.decodeFromString<NostrEvent>(Base64.getDecoder().decode(
            request.header("Authorization")!!.removePrefix("Nostr ")).decodeToString())
        assertTrue(SignatureVerifier.verify(event))
        assertTrue(event.tags.contains(listOf("u", request.url)))
        with(page) {
            assertEquals(available.toLong(), monthly.toLong() + purchased.toLong() + trial.toLong() +
                adopted.toLong() - held.toLong() - debt.toLong())
            for (rows in listOf(daily, monthlySpend, agents, models)) {
                assertEquals(-history.single().delta.toLong(), rows.sumOf { it.spend.toLong() })
                assertNull(rows.single().tokens)
            }
            assertEquals("123", nextBefore)
        }
    }

    @Test fun rejectsSignerSwitchWrongOwnerAndCursorReplay() = runBlocking {
        assertTrue(runCatching { reader.usage("another", signer) }.isFailure)
        assertTrue(runCatching { reader.usage(owner, signer, "1&owner=x") }.isFailure)
        assertTrue(calls.isEmpty())
        assertTrue(runCatching { reader.usage(owner, signer, "123") }.isFailure)
        assertTrue(runCatching { decodeUsage(response.encodeToByteArray(), "another", null) }.isFailure)
    }
}
