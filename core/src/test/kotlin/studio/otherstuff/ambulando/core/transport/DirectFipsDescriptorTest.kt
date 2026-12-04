package studio.otherstuff.ambulando.core.transport

import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.NostrKeys

class DirectFipsDescriptorTest {
    private val peer = NostrKeys.npub("79be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798")!!
    private val origin = TowerOrigin("http://$peer.fips:43100")
    private fun descriptor(endpoint: String = origin.toString(), pin: String = peer, port: Int = 43100): ByteArray = """
        {"schema":"org.wingman.nstack.services","schema_version":1,
         "stack":{"tower_npub":"service identity remains independent"},
         "services":[{"id":"tower","kind":"tower","endpoint":"https://tower.example",
         "protocols":["https","nip-98"],"transports":{"fips":{"endpoint":"$endpoint","peer_npub":"$pin","port":$port}}}]}
    """.trimIndent().toByteArray()
    @Test fun advertisedFipsBindingCanAccompanySeparateHttpsEndpointAndServiceIdentity() {
        val parsed = NStackDescriptor.parse(descriptor(), origin)
        assertEquals("service identity remains independent", parsed.stack?.towerNpub)
        assertEquals("https://tower.example", parsed.tower?.endpoint)
    }
    @Test fun mismatchedTransportDoesNotUseHttpsInstead() {
        for (bytes in listOf(descriptor(pin = "other"), descriptor(port = 80), descriptor(endpoint = "https://tower.example"))) {
            try { NStackDescriptor.parse(bytes, origin); fail("Expected exact transport rejection") }
            catch (_: TowerError) {}
        }
    }
    @Test fun ordinaryHttpsStillRequiresItsOwnExactOrigin() {
        try { NStackDescriptor.parse(descriptor(), TowerOrigin("https://other.example")); fail("Expected HTTPS origin rejection") }
        catch (_: TowerError) {}
    }
}
