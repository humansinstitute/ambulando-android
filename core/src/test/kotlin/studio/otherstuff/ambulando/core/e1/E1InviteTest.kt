package studio.otherstuff.ambulando.core.e1

import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*

class E1InviteTest {
    private val origin = "https://example.org"
    private val workspace = "11111111-1111-4111-8111-111111111111"
    private val holder = ByteArray(32) { 1 }
    private val signer = ByteArray(32) { 2 }
    private val actor = NostrKeys.publicKeyHex(signer)
    private fun encode(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    private val code = encode(ByteArray(32) { 7 })
    // Public known answers from the hosted web SDK deriveE1InviteKey on synthetic 0x07 x 32.
    private val wrap = "f0326eeb82adda180bb11cee44f64a9bada8f13f3c279f83147df3ae55128018"
    private val redeem = "f03a6da3447e3111e4427d5f00e44c38d64a50435bc07cfcec036e7263724935"

    @Test fun codeInvite() = runBlocking { exercise(true) }
    @Test fun namedInvite() = runBlocking { exercise(false) }

    private suspend fun exercise(open: Boolean) {
        val commitment = encode(ByteArray(32) { 4 })
        val pub = NostrKeys.publicKeyHex(holder)
        val policy = "a".repeat(64)
        val manifest = "b".repeat(64)
        val fields = listOf("nstack-invite-anchor", "1", workspace, workspace, pub, if (open) "" else actor,
            if (open) "open_onboarding" else "known_recipient", "prewrapped", policy, manifest, commitment,
            "200", encode(Hex.decode(redeem)!!), if (open) wrap else actor, "c".repeat(64))
        val anchor = NostrKeys.sign(NostrEventTemplate(9340, listOf(listOf("protocol","nstack-invite-anchor-v1")),
            Json.encodeToString(fields), 100), holder)
        val input = encode(Json.encodeToString(listOf("wm-e1-invite", "2", origin, workspace, pub, anchor.id,
            manifest, commitment, if (open) code else "")).toByteArray())
        assertTrue(runCatching { E1Invite.parse(input, "https://other.test") }.isFailure)
        val invite = E1Invite.parse("https://app.example/#e1-invite=$input", origin)
        invite.verifyAnchor(anchor, actor, policy, 150)
        assertTrue(runCatching { invite.verifyAnchor(anchor, actor, policy, 200) }.isFailure)
        assertTrue(runCatching { invite.verifyAnchor(anchor.copy(sig = policy), actor, policy, 150) }.isFailure)
        assertTrue(runCatching { invite.verifyAnchor(anchor, actor, manifest, 150) }.isFailure)
        val client = TowerClient(TowerOrigin(origin), object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                assertEquals("$origin/api/v4/flightdeck-pg/workspaces/$workspace/encryption/invite-anchors/${anchor.id}/redeem", request.url)
                val body = request.body!!.decodeToString()
                for (privateValue in listOf(input, code, wrap)) assertFalse((request.url + request.headers + body).contains(privateValue))
                val wire = Json.parseToJsonElement(body).jsonObject
                assertEquals(if (open) 2 else 1, wire.size)
                val proof = wire["code_proof"]?.let { Json.decodeFromJsonElement<NostrEvent>(it) }
                if (open) {
                    assertEquals(redeem, proof!!.pubkey)
                    assertTrue(SignatureVerifier.verify(proof))
                }
                val acceptance = Json.decodeFromJsonElement<NostrEvent>(wire.getValue("acceptance_event"))
                assertTrue(SignatureVerifier.verify(acceptance))
                assertEquals(actor, acceptance.pubkey)
                assertEquals(Json.encodeToString(listOf("nstack-invite-acceptance","1",workspace,anchor.id,proof?.id.orEmpty())), acceptance.content)
                return HttpResponse(200, "{}".toByteArray())
            }
        }, EventSigner { NostrKeys.sign(it, signer) })
        invite.redeem(client, actor, NostrKeys.npub(pub)!!, 150)
        invite.close()
        assertTrue(runCatching { invite.request(actor, client.signer!!, 150) }.isFailure)
    }
}
