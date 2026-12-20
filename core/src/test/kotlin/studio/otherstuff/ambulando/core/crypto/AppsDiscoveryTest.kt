package studio.otherstuff.ambulando.core.crypto

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.transport.*

class AppsDiscoveryTest {
    @Test fun exactApprovalAndDigestOnly() {
        val html="<!doctype html><html><body><h1>Demo</h1></body></html>".toByteArray()
        val def=AppDefinition("github","demo/apps/example","Demo",version="1.0.0",publisher="demo")
        val release=AppRelease(def,"a".repeat(40),"demo/index.html",Sha256Hex.of(html),listOf("android"))
        val data=buildJsonObject {
            put("schema",1)
            put("releases",appsJson.encodeToJsonElement(listOf(release)))
        }.toString().toByteArray()
        val pin=Sha256Hex.of(data)
        val approved=approvedApps(data,pin).single()
        assertEquals("https://raw.githubusercontent.com/demo/apps/"+"a".repeat(40)+"/demo/index.html",approved.url)
        assertEquals("<!doctype html><html><body><h1>Demo</h1></body></html>",approved.verify(html))
        assertThrows(IllegalArgumentException::class.java) { approvedApps(data+1.toByte(),pin) }
        assertThrows(IllegalArgumentException::class.java) { approved.verify(html+1.toByte()) }
        val unsafe="<!doctype html><html><script>alert(1)</script></html>".toByteArray()
        assertThrows(IllegalArgumentException::class.java) { approved.copy(sha256=Sha256Hex.of(unsafe)).verify(unsafe) }
        assertThrows(IllegalArgumentException::class.java) { approved.copy(definition=def.copy(permissions=listOf("camera"))).verify(html) }
        assertThrows(IllegalArgumentException::class.java) { appAddress("https://example.org/?api_key=private") }
        assertEquals("https://example.org/path?q=1#id",appAddress("https://EXAMPLE.org:443/path?q=1#id"))
    }

    @Test fun schemaAccessAndScopeMustMatch() = runBlocking {
        val root=tempDir()
        try {
            val identity=makeIdentity(directory=root)
            val workspace="00000000-0000-4000-8000-000000000001"
            val fixture=Json.parseToJsonElement(javaClass.getResource("/unified-apps/fixtures.json")!!.readText()).jsonObject
            var wrongScope=false
            var wrongSchema=false
            var revoked=false
            val transport=StubTransport { request ->
                val type=buildJsonObject {
                    fixture.getValue("offerType").jsonObject.forEach { (k,v) -> put(k,v) }
                    put("workspace_id",workspace)
                    putJsonObject("capabilities") { put("read",true); put("schema",false); put("write",false) }
                    if (wrongSchema) putJsonObject("access") { put("write","members") }
                }
                val result=if (request.url.endsWith("/catalogue")) buildJsonObject {
                    putJsonArray("types") { add(type) }
                } else buildJsonObject {
                    put("has_more",false)
                    putJsonArray("records") { addJsonObject {
                        put("workspace_id",if (wrongScope) "other" else workspace)
                        put("id",workspace);put("revision",1)
                        put("type_key","ambulando_app_offers_v1")
                        put("values",fixture.getValue("offer").jsonObject.getValue("values"))
                    } }
                }
                (if (revoked) 403 else 200) to result.toString().toByteArray()
            }
            val api=TowerAPI(TowerClient(TowerOrigin("https://example.org"),transport,identity))
            val offers=WorkspaceOffers(api,workspace,requireNotNull(NostrKeys.npub(identity.publicKeyHex())))
            val member=offers.load()
            assertFalse(member.curate)
            assertEquals("Example",member.available.single().definition.name)
            assertTrue(runCatching { offers.change(member.available.single(),null) }.isFailure)
            wrongScope=true
            assertTrue(runCatching { offers.load() }.isFailure)
            wrongScope=false;wrongSchema=true
            assertTrue(runCatching { offers.load() }.isFailure)
            wrongSchema=false;revoked=true
            assertTrue(runCatching { offers.load() }.isFailure)
            assertTrue(transport.recorded.all { it.method=="GET" })
        } finally { root.deleteRecursively() }
        Unit
    }

    @Test fun curationRespectsVerifiedSourceAndWorkspace() {
        val w="00000000-0000-4000-8000-000000000001"
        fun can(kind: String, ref: String, verified: Boolean=true) = AppDefinition(kind,ref,"App").canOffer(w,verified,emptyList())
        assertTrue(can("builtin","goals"))
        assertTrue(can("web","https://example.org/"))
        assertTrue(can("file","$w/$w"))
        assertTrue(can("napplet","$w/inventory"))
        assertFalse(can("file","$w/$w",false))
        assertFalse(can("napplet","other/inventory"))
        assertFalse(can("nsite","https://private.ambulando/"))
        assertFalse(can("web","https://private.ambulando/"))
        assertFalse(can("wapp","$w/mine"))
        assertFalse(can("github","other/apps/unreviewed"))
    }
}
