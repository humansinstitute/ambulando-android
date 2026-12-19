package studio.otherstuff.ambulando.core.browser

import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.NostrKeys

class PrivateConsentTest {
    @Test fun rememberedBrowserAuthorityNeverTransfersToPrivateApps() = runBlocking {
        val secret = ByteArray(32) { 3 }
        val own = NostrKeys.publicKeyHex(secret)
        val manifest = SiteManifest(1,"Garden","garden.ambulando",listOf("https://api.example.org"))
        val context = NIP07Context(UUID.randomUUID(),1,"https://garden.ambulando",manifest)
        val broker = NIP07Broker(false,mapOf(context.origin to NIP07SitePermission.ALLOWED),
            { own },{ NostrKeys.sign(it,secret) },cipher = { _,peer,_,_ -> check(peer == own); "result" },
            grants = setOf(NIP07Grant(context.origin,own,"encrypt"),NIP07Grant(context.origin,own,"sign:27235")))
        fun params(peer: String) = buildJsonObject { put("pubkey",peer); put("text","private") }
        fun event(url: String) = Json.parseToJsonElement("""{"kind":27235,"content":"","tags":[["u","$url"],["method","GET"]]}""")
        assertTrue(broker.handle("nip44.encrypt",params("02".repeat(32)),context) { true } is NIP07Result.Failure)
        assertTrue(broker.handle("signEvent",event("https://other.example.org"),context) { true } is NIP07Result.Failure)
        assertNull(broker.current)
        repeat(2) {
            for ((method,body) in listOf("getPublicKey" to null,"nip44.encrypt" to params(own),
                "signEvent" to event("https://api.example.org/me"))) {
                val response = async { broker.handle(method,body,context) { true } }
                yield()
                val question = requireNotNull(broker.current)
                broker.resolve(question.id,NIP07Decision.Allow(true))
                assertTrue(response.await() is NIP07Result.Success)
            }
        }
    }
}
