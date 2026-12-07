package studio.otherstuff.ambulando.app

import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.app.ui.onboarding.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*
import kotlinx.serialization.json.*

/** Local classification of what was pasted, scanned or imported: no network and no Check step. */
class ConnectionIntakeTest {
    private val fixture = "/instance-connection-v1/"
    private fun instanceCode(name: String): String {
        val f = WireJson.parseToJsonElement(javaClass.getResource("$fixture$name.json")!!.readText()).jsonObject
        val event = NostrKeys.sign(NostrEventTemplate(30383, listOf(listOf("d", "nstack-instance-connection-v1")), f.getValue("payload").toString()), ByteArray(32) { 1 })
        val raw = buildJsonObject {
            put("kind", event.kind); put("created_at", event.createdAt)
            put("tags", JsonArray(event.tags.map { JsonArray(it.map(::JsonPrimitive)) }))
            put("content", event.content); put("pubkey", event.pubkey); put("id", event.id); put("sig", event.sig)
        }.toString()
        return InstanceConnection.PREFIX + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray())
    }

    @Test fun emptyAndPartialInputIsNotAnError() {
        assertEquals(ConnectionIntake.Empty, classifyConnectionInput("  "))
        assertEquals(ConnectionIntake.Incomplete, classifyConnectionInput("htt"))
        assertEquals(ConnectionIntake.Incomplete, classifyConnectionInput("nstack:"))
    }
    @Test fun instanceCodeKeepsItsPreferredRouteAndListsExplicitAlternatives() {
        val dual = classifyConnectionInput(instanceCode("dual")) as ConnectionIntake.Instance
        assertEquals("fips", dual.preferred)
        assertEquals(setOf("fips", "https"), dual.modes.toSet())
        assertTrue(dual.origin("fips")!!.isFips)
        assertFalse(dual.origin("https")!!.isFips)
        assertTrue(dual.isCode)
    }
    @Test fun httpsOnlyAndFipsOnlyCodesOfferNoAlternativeRoute() {
        val https = classifyConnectionInput(instanceCode("https-only")) as ConnectionIntake.Instance
        assertEquals("https", https.preferred); assertEquals(listOf("https"), https.modes)
        val fips = classifyConnectionInput(instanceCode("fips-only")) as ConnectionIntake.Instance
        assertEquals("fips", fips.preferred); assertEquals(listOf("fips"), fips.modes)
        assertEquals("Connecting over FIPS", routeSummary("fips", fips.preferred, fips.modes))
    }
    @Test fun routeSummaryNamesAnExplicitChoiceAndNeverImpliesAFallback() {
        val dual = classifyConnectionInput(instanceCode("dual")) as ConnectionIntake.Instance
        assertEquals("Connecting over FIPS (preferred by this code)", routeSummary("fips", dual.preferred, dual.modes))
        assertEquals("Connecting over HTTPS (your choice instead of FIPS)", routeSummary("https", dual.preferred, dual.modes))
    }
    @Test fun malformedInstanceAndWorkspaceCodesAreInvalidWithDistinctMessages() {
        assertEquals(ConnectionIntake.Invalid(INSTANCE_CODE_INVALID), classifyConnectionInput("nstack:instance:v1:not-a-code"))
        assertEquals(ConnectionIntake.Invalid(WORKSPACE_CODE_INVALID), classifyConnectionInput("nstack:workspace:v3:not-a-code"))
        assertEquals(ConnectionIntake.Invalid(INSTANCE_CODE_INVALID), classifyConnectionInput("nstack:instance:v2:abc"))
    }
    @Test fun instanceAndWorkspaceCodesAreDifferentKinds() {
        val instance = classifyConnectionInput(instanceCode("https-only"))
        assertTrue(instance is ConnectionIntake.Instance)
        assertFalse(instance is ConnectionIntake.Workspace)
    }
    @Test fun addressesAreHttpsOrMeshAndNeverGuessedFrom() {
        val https = classifyConnectionInput("https://acme.example") as ConnectionIntake.Address
        assertEquals("acme.example", serverLabel(https.origin)); assertFalse(https.isCode())
        assertEquals(ConnectionIntake.Incomplete, classifyConnectionInput("http://acme.example"))
        val peer = NostrKeys.npub("79be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798")!!
        val mesh = classifyConnectionInput("http://$peer.fips:43100") as ConnectionIntake.Address
        assertTrue(mesh.origin.isFips); assertTrue(serverLabel(mesh.origin).startsWith("NStack npub1"))
    }
    private fun ConnectionIntake.isCode() = this.isCode
}
