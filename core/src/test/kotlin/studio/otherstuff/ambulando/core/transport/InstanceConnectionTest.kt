package studio.otherstuff.ambulando.core.transport

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.*
import java.util.Base64

class InstanceConnectionTest {
    private fun fixture(name: String = "dual") = WireJson.parseToJsonElement(javaClass.getResource("/instance-connection-v1/$name.json")!!.readText()).jsonObject
    private val f = fixture()
    private val now = f.getValue("clock").jsonPrimitive.long
    private val code = f.getValue("code").jsonPrimitive.content
    private fun rejects(block: () -> Unit) { assertThrows(Exception::class.java, block) }
    private fun encode(event: JsonObject) = InstanceConnection.PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(event.toString().toByteArray())
    private fun signed(payload: JsonObject, created: Long = now): String {
        val e = NostrKeys.sign(NostrEventTemplate(30383, listOf(listOf("d", "nstack-instance-connection-v1")), payload.toString(), created), ByteArray(32) { 1 })
        // Protocol order differs from Kotlin's serialization order.
        return encode(buildJsonObject { put("kind", e.kind); put("created_at", e.createdAt); put("tags", JsonArray(e.tags.map { JsonArray(it.map(::JsonPrimitive)) })); put("content", e.content); put("pubkey", e.pubkey); put("id", e.id); put("sig", e.sig) })
    }
    @Test fun independentProducerCodeAndProofInteroperateForEveryTransport() {
        listOf("fips-only", "dual", "https-only").forEach { name ->
            val fixture = fixture(name)
            val q = InstanceConnection.parse(fixture.getValue("code").jsonPrimitive.content, now)
            assertEquals(fixture.getValue("payload"), q.payload)
            assertEquals(if (name == "https-only") "https" else "fips", q.preferred)
            q.verifyProof(WireJson.decodeFromString<NostrEvent>(fixture.getValue("proof").toString()), fixture.getValue("nonce").jsonPrimitive.content, fixture.getValue("request_url").jsonPrimitive.content, now)
            if (name != "https-only") assertTrue(q.origin("fips").isFips)
            if (name != "fips-only") assertEquals("https://xn--bcher-kva.example", q.origin("https").url)
            else rejects { q.origin("https") }
        }
    }
    @Test fun defaultFipsPortKeepsExactCanonicalUrlAndPinnedEndpoint() {
        val f = fixture("fips-port80")
        val q = InstanceConnection.parse(f.getValue("code").jsonPrimitive.content, now)
        val origin = q.origin()
        assertEquals(80, origin.port)
        assertTrue("Installed boundary spelling is preserved", origin.url.endsWith(":80"))
        val nonce = f.getValue("nonce").jsonPrimitive.content
        val url = origin.url("/api/v4/installation/identity-proof", listOf("nonce" to nonce))
        assertEquals(f.getValue("request_url").jsonPrimitive.content, url)
        assertEquals(origin, TowerOrigin(origin.url))
        assertEquals(origin, TowerOrigin(origin.url.removeSuffix(":80")))
        val legacy = studio.otherstuff.ambulando.core.store.ConnectionRecord.create(TowerOrigin(origin.url), q.serviceNpub, q.serviceNpub)
        val incoming = studio.otherstuff.ambulando.core.store.ConnectionRecord.create(TowerOrigin(origin.url.removeSuffix(":80")), q.serviceNpub, q.serviceNpub)
        assertEquals(legacy.origin, incoming.origin)
        assertEquals(legacy.towerNpub, incoming.towerNpub)
        assertEquals(studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary.connectionNamespace(legacy), studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary.connectionNamespace(incoming))
        assertEquals(studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary(legacy.origin, q.serviceNpub, q.serviceNpub, "workspace").id,
            studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary(incoming.origin, q.serviceNpub, q.serviceNpub, "workspace").id)
        assertEquals(80, FipsUrlPolicy.endpoint(url)!!.port)
        assertEquals(origin.host, FipsUrlPolicy.endpoint(url)!!.host)
        q.verifyProof(WireJson.decodeFromString<NostrEvent>(f.getValue("proof").toString()), nonce, url, now)
    }
    @Test fun httpsCanonicalizationRejectsWhatwgNumericAliasesAndPortAliases() {
        val p = f.getValue("payload").jsonObject
        fun payload(url: String) = JsonObject(p + ("transports" to buildJsonObject { put("https", buildJsonObject { put("url", url) }) }) +
            ("policy" to buildJsonObject { put("preferred", "https"); put("fallback", "none") }))
        listOf("https://127.1", "https://0x7f000001", "https://0177.0.0.1", "https://127.0.0.1.", "https://example.test:0444", "https://example.test:443", "https://example.test/", "https://bücher.example").forEach {
            rejects { InstanceConnection.parse(signed(payload(it)), now) }
        }
        listOf("https://127.0.0.1", "https://xn--bcher-kva.example", "https://example.test:444").forEach {
            assertEquals(it, InstanceConnection.parse(signed(payload(it)), now).origin().url)
        }
    }
    @Test fun strictCanonicalShapeAndTamperAreRejectedEvenWhenResigned() {
        val payload = f.getValue("payload").jsonObject
        val raw = String(Base64.getUrlDecoder().decode(code.removePrefix(InstanceConnection.PREFIX)))
        fun rawCode(s: String) = InstanceConnection.PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())
        listOf(code + "=", code + "!", "nstack:instance:v2:abc", InstanceConnection.PREFIX + "a".repeat(2200), rawCode(raw.replaceFirst("{", "{ ")), rawCode(raw.replaceFirst("{", "{\"kind\":30383,")), rawCode(raw.replace("\"sig\":\"", "\"sig\":\"00"))).forEach { rejects { InstanceConnection.parse(it, now) } }
        fun changed(key: String, value: JsonElement) = JsonObject(payload + (key to value))
        listOf(changed("version", JsonPrimitive("1")), changed("type", JsonPrimitive("nstack-workspace")), JsonObject(payload + ("workspace_id" to JsonPrimitive("bad"))),
            JsonObject(payload.entries.reversed().associate { it.toPair() }), changed("policy", buildJsonObject { put("preferred", "https"); put("fallback", "none") }),
            changed("service_npub", JsonPrimitive(NostrKeys.npub(NostrKeys.publicKeyHex(ByteArray(32) { 2 }))!!)), changed("transports", buildJsonObject {}),
            changed("transports", buildJsonObject { put("fips", buildJsonObject { put("peer_npub", payload.getValue("service_npub")); put("host", "wrong.fips"); put("port", 43111) }) })
        ).forEach { rejects { InstanceConnection.parse(signed(it), now) } }
        rejects { InstanceConnection.parse(signed(payload, now + 301), now) }
        assertEquals(payload, InstanceConnection.parse(signed(payload), now).payload)
    }
    @Test fun proofBindsServiceNonceExactOriginalUrlAndFreshClock() {
        val q = InstanceConnection.parse(code, now)
        val proof = WireJson.decodeFromString<NostrEvent>(f.getValue("proof").toString())
        val nonce = f.getValue("nonce").jsonPrimitive.content
        val url = f.getValue("request_url").jsonPrimitive.content
        rejects { q.verifyProof(proof, "00".repeat(32), url, now) }
        rejects { q.verifyProof(proof, nonce, url.replace("http:", "https:"), now) }
        rejects { q.verifyProof(proof, nonce, url, now + 60) }
        rejects { q.verifyProof(proof, nonce, url, now - 6) }
        rejects { q.verifyProof(proof.copy(sig = "00".repeat(64)), nonce, url, now) }
        val p = WireJson.parseToJsonElement(proof.content).jsonObject
        val other = NostrKeys.sign(NostrEventTemplate(30384, proof.tags, p.toString(), now), ByteArray(32) { 2 })
        rejects { q.verifyProof(other, nonce, url, now) }
        val extras = NostrKeys.sign(NostrEventTemplate(30384, proof.tags, JsonObject(p + ("workspace_id" to JsonPrimitive("bad"))).toString(), now), ByteArray(32) { 1 })
        rejects { q.verifyProof(extras, nonce, url, now) }
    }
    @Test fun publicProofHasFreshNonceNoAuthenticationAndNoAlternateRoute() = runBlocking {
        val q = InstanceConnection.parse(code, now)
        val requests = mutableListOf<HttpRequest>()
        val transport = object : HttpTransport { override suspend fun send(request: HttpRequest): HttpResponse { requests += request; return HttpResponse(403, "{}".toByteArray()) } }
        val client = TowerClient(q.origin("fips"), transport, EventSigner { error("Public verification must not sign") })
        repeat(2) { try { client.verifyInstance(q, "fips"); fail() } catch (e: TowerError.Http) { assertEquals(403, e.status) } }
        assertEquals(2, requests.size)
        assertNotEquals(requests[0].url, requests[1].url)
        requests.forEach { assertEquals("GET", it.method); assertNull(it.header("Authorization")); assertNull(it.header("x-flightdeck-pg-app-npub")); assertTrue(it.url.startsWith(q.origin().url + "/api/v4/installation/identity-proof?nonce=")) }
        assertThrows(Exception::class.java) { runBlocking { client.verifyInstance(q, "https") } }
        assertEquals(2, requests.size)
    }
}
