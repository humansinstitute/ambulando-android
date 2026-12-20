package studio.otherstuff.ambulando.core.crypto

import java.io.File
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.transport.*

class AppsSyncTest {
    @Test fun unsupportedServiceNeverFallsBackOrLosesPendingWork() = runBlocking {
        val root=tempDir()
        try {
            val identity=makeIdentity(directory=root)
            val owner=requireNotNull(NostrKeys.npub(identity.publicKeyHex()))
            val service="https://unsupported.example"
            val transport=StubTransport { 404 to null }
            val directory=File(root,"account")
            fun sync(store: LocalStore)=AppsSync(root,store,service,owner,identity,transport) { true }
            val hidden=AppEntry(AppDefinition("napplet","12345678-1234-1234-1234-123456789012/notes","Private notes"))
            LocalStore(directory).use { store ->
                val client=sync(store)
                client.edit(client.local(),emptyList(),reviewed=listOf(hidden))
                assertFalse(client.local().pending)
                assertTrue(transport.recorded.isEmpty())
            }
            val entry=AppEntry(AppDefinition("builtin","goals","My goals"))
            LocalStore(directory).use { store ->
                val client=sync(store)
                assertTrue(runCatching { client.refresh() }.isFailure)
                assertTrue(client.local().entries.isEmpty())
                assertTrue(hidden.legacyFingerprint() in client.local().resolved)
                client.edit(client.local(),listOf(entry))
                assertTrue(runCatching { client.refresh() }.isFailure)
                assertTrue(client.local().pending)
            }
            LocalStore(directory).use { store ->
                val client=sync(store)
                assertTrue(runCatching { client.refresh() }.isFailure)
                assertEquals(listOf(entry),client.local().entries)
                assertTrue(client.local().pending)
            }
            assertEquals(3,transport.recorded.size)
            assertTrue(transport.recorded.all {
                it.method=="GET" && it.url=="$service/api/v4/user/private/ambulando_apps_v1" && it.body==null
            })
        } finally { root.deleteRecursively() }
        Unit
    }

    @Test fun accountIsolationOfflineRestartConflictAndLostReply() = runBlocking {
        val root=tempDir()
        try {
            val identity=makeIdentity(directory=root)
            val hex=identity.publicKeyHex()
            val owner=requireNotNull(NostrKeys.npub(hex))
            var server: AgentItem?=null
            var puts=0
            var active=true
            var lose=true
            val transport=object: HttpTransport {
                override suspend fun send(request: HttpRequest): HttpResponse {
                    val event=WireJson.decodeFromString<NostrEvent>(Base64.getDecoder().decode(request.header("Authorization")!!.removePrefix("Nostr ")).decodeToString())
                    assertTrue(SignatureVerifier.verify(event))
                    assertEquals(hex,event.pubkey)
                    assertEquals(NIP98.tags(request.url,request.method,request.body),event.tags)
                    val result=if (request.method=="GET") {
                        buildJsonObject {
                            put("items",Json.encodeToJsonElement(listOfNotNull(server)))
                            put("next_after",JsonNull)
                        }
                    } else {
                        val text=request.body!!.decodeToString()
                        assertFalse(text.contains("Example"))
                        val body=Json.parseToJsonElement(text).jsonObject
                        assertEquals(server?.revision ?: "0",body.getValue("expected_revision").jsonPrimitive.content)
                        server=AgentItem("library",(++puts).toString(),body.getValue("ciphertext").jsonPrimitive.content,"now")
                        if (lose) { lose=false; error("reply lost") }
                        Json.encodeToJsonElement(server)
                    }
                    return HttpResponse(200,result.toString().toByteArray())
                }
            }
            val origin="https://example.org"
            val entries=Json.decodeFromJsonElement<List<AppEntry>>(Json.parseToJsonElement(
                javaClass.getResource("/unified-apps/fixtures.json")!!.readText()).jsonObject.getValue("snapshot").jsonObject.getValue("entries"))
            fun sync(store: LocalStore, service: String=origin)=AppsSync(root,store,service,owner,identity,transport) { active }
            val directory=File(root,"account")
            LocalStore(directory).use {
                val first=sync(it)
                first.edit(first.local(),entries)
                assertTrue(first.local().pending)
                assertTrue(runCatching { first.refresh() }.isFailure)
                assertTrue(first.local().pending)
            }
            LocalStore(directory).use { store ->
                val first=sync(store)
                assertEquals(entries,first.local().entries)
                first.refresh()
                assertFalse(first.local().pending)
                assertEquals(1,puts)
                assertTrue(sync(store,"https://other.example.org").local().entries.isEmpty())
                val other=IdentityService(File(root,"second.json"),MemorySecretStore()).also { it.createIdentity("123456") }
                val second=AppsSync(root,store,origin,requireNotNull(NostrKeys.npub(other.publicKeyHex())),other,transport) { true }
                assertTrue(second.local().entries.isEmpty())
                val old=first.local()
                assertTrue(runCatching { first.edit(old,emptyList()) }.isFailure)
                assertTrue(runCatching { first.edit(old,entries+AppEntry(AppDefinition("web","https://large.example/","x".repeat(70000)))) }.isFailure)
                first.edit(old,entries.reversed())
                LocalStore(File(root,"independent")).use { remote ->
                    val client=sync(remote)
                    client.refresh()
                    client.edit(client.local(),entries.map { it.copy(order=it.order+1) })
                    client.refresh()
                }
                first.refresh()
                assertNotNull(first.local().conflict)
                assertEquals(entries.reversed(),first.local().entries)
                assertEquals(2,puts)
                first.edit(first.local(),entries)
                first.refresh()
                assertEquals(3,puts)
                active=false
                assertTrue(runCatching { first.local() }.isFailure)
            }
        } finally { root.deleteRecursively() }
        Unit
    }
}
