package studio.otherstuff.ambulando.core.crypto

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.support.*
import java.time.Instant
import java.io.File
import java.util.Base64

class AgentMailboxTest {
    private val root = tempDir()
    private val host = "1".repeat(64)
    private val agent = "2".repeat(64)
    private val base = "3".repeat(64)
    private val suffix = Sha256Hex.of((host + agent).toByteArray()).take(60)
    private val key = "s_$suffix"
    private val edit = "e_$suffix"
    private val draft = OwnedAgentEdit(host, agent, base, "NewName", "Ada", "", "Private instructions")
    private fun snapshot(owner: String) = AgentRecord(1, owner, key, "1", host, agent, "OldName", "", "", "",
        base, "online", "", "Laptop")
    @After fun cleanup() { root.deleteRecursively() }

    @Test fun reconnectLostResponseLocalEditAndAccountChange() = runBlocking {
        val identity = makeIdentity(directory = root)
        val owner = identity.publicKeyHex()
        var active = true
        var online = true
        var loseReply = true
        var puts = 0
        val records = sortedMapOf<String, JsonObject>()
        fun store(k: String, rev: String, cipher: String): JsonObject = buildJsonObject {
            put("key", k); put("revision", rev); put("ciphertext", cipher); put("updated_at", Instant.EPOCH.toString())
        }.also { records[k] = it }
        suspend fun publish(s: AgentRecord) = store(key, s.revision, identity.nip44(owner, owner, Json.encodeToString(s), false))
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                check(online)
                val auth = Base64.getDecoder().decode(request.header("Authorization")!!.removePrefix("Nostr "))
                val event = WireJson.decodeFromString<NostrEvent>(auth.decodeToString())
                assertTrue(SignatureVerifier.verify(event))
                assertEquals(owner, event.pubkey)
                assertEquals(NIP98.tags(request.url, request.method, request.body), event.tags)
                val reply = if (request.method == "GET") {
                    val after = request.url.substringAfter("?after=", "")
                    val page = records.filterKeys { it > after }
                    buildJsonObject {
                        put("items", JsonArray(page.values.take(1)))
                        put("next_after", if (page.size > 1) JsonPrimitive(page.keys.first()) else JsonNull)
                    }
                } else {
                    puts++
                    val body = Json.parseToJsonElement(request.body!!.decodeToString()).jsonObject
                    assertEquals("0", body.getValue("expected_revision").jsonPrimitive.content)
                    assertFalse(body.toString().contains("Private"))
                    val saved = store(edit, "1", body.getValue("ciphertext").jsonPrimitive.content)
                    if (loseReply) { loseReply = false; error("response lost") }
                    saved
                }
                return HttpResponse(200, reply.toString().toByteArray())
            }
        }
        fun box(origin: String = "https://test.invalid") = AgentMailbox(root, origin, owner, identity, transport) { active }
        val s = snapshot(owner)
        publish(s)
        box().sync()
        val first = box().read().single()
        assertFalse(first.offline(Instant.ofEpochSecond(180)))
        assertTrue(first.offline(Instant.ofEpochSecond(181)))
        online = false
        box().save(first, draft)
        assertTrue(runCatching { box().sync() }.isFailure)
        val queued = box().read().single()
        assertTrue(queued.queued)
        assertEquals("pending", queued.status)
        assertFalse(root.walk().filter { it.isFile }.any { it.readText().contains("Private instructions") })
        assertTrue(box("https://elsewhere.invalid").read().isEmpty())
        online = true
        assertTrue(runCatching { box().sync() }.isFailure)
        box().sync()
        assertEquals(1, puts)
        assertFalse(box().read().single().queued)
        assertEquals("pending", box().read().single().status)
        publish(s.copy(base = host, revision = "2"))
        box().sync()
        assertEquals("conflict", box().read().single().status)
        assertTrue(runCatching { box().save(first, draft) }.isFailure)
        publish(s.copy(base = agent, revision = "3", status = "applied", request = queued.pending!!.request, name = draft.name))
        box().sync()
        assertEquals("applied", box().read().single().status)
        publish(s.copy(revision = "4", owner = agent))
        assertTrue(runCatching { box().sync() }.isFailure)
        active = false
        assertTrue(runCatching { box().read() }.isFailure)
        val other = IdentityService(File(root, "second"), MemorySecretStore())
        other.createIdentity("123456")
        assertTrue(AgentMailbox(root, "https://test.invalid", other.publicKeyHex(), other, transport) { true }.read().isEmpty())
        identity.lock()
        active = true
        assertTrue(runCatching { box().read() }.isFailure)
    }

    @Test fun competingDevice409RequiresExplicitReconciliation() = runBlocking {
        val identity = makeIdentity(directory = root)
        val owner = identity.publicKeyHex()
        val s = snapshot(owner)
        val other = s.copy(key = edit, status = "pending", request = java.util.UUID.randomUUID().toString(), name = "Other")
        suspend fun item(value: AgentRecord): JsonObject {
            val cipher = identity.nip44(owner, owner, Json.encodeToString(value), false)
            return buildJsonObject {
                put("key", value.key); put("revision", value.revision); put("ciphertext", cipher)
                put("updated_at", Instant.now().toString())
            }
        }
        val hostItem = item(s)
        val competitor = item(other)
        var puts = 0
        var current = true
        var switchDuringFetch = false
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                if (request.method == "PUT") {
                    puts++
                    return HttpResponse(409, byteArrayOf())
                }
                val page = buildJsonObject {
                    put("items", JsonArray(if (puts == 0) listOf(hostItem) else listOf(competitor, hostItem)))
                    put("next_after", JsonNull)
                }
                if (switchDuringFetch) current = false
                return HttpResponse(200, page.toString().toByteArray())
            }
        }
        val box = AgentMailbox(root, "https://test.invalid", owner, identity, transport) { current }
        box.sync()
        val first = box.read().single()
        assertTrue(runCatching {
            box.save(first, OwnedAgentEdit(host, agent, base, "Ada", "", "", "api_key=fake"))
        }.isFailure)
        box.save(first, draft)
        switchDuringFetch = true
        assertTrue(runCatching { box.sync() }.isFailure)
        assertEquals(0, puts)
        current = true
        switchDuringFetch = false
        box.sync()
        val conflict = box.read().single()
        assertEquals("conflict", conflict.status)
        assertTrue(conflict.collision)
        assertTrue(runCatching { box.save(conflict, draft) }.isFailure)
        box.sync()
        assertEquals(1, puts)
        box.discardConflict(conflict)
        assertEquals("Other", box.read().single().profile.name)
        assertEquals("pending", box.read().single().status)
    }

    @Test fun optInLiveAccountRoundTrip() = runBlocking {
        val origin = System.getenv("AMBULANDO_AGENT_TEST_ORIGIN")
        Assume.assumeTrue(!origin.isNullOrBlank())
        val identity = IdentityService(File(root, "vault"), MemorySecretStore())
        identity.createIdentity("123456")
        val owner = identity.publicKeyHex()
        val transport = OkHttpTransport()
        val box = AgentMailbox(root, origin, owner, identity, transport) { true }
        suspend fun publish(record: AgentRecord) {
            val url = "$origin/api/v4/user/private/ambulando-agents-v1/$key"
            val cipher = identity.nip44(owner, owner, Json.encodeToString(record), false)
            val bytes = buildJsonObject {
                put("expected_revision", (record.revision.toLong() - 1).toString()); put("ciphertext", cipher)
            }.toString().toByteArray()
            val auth = NIP98.authorization(url, "PUT", bytes, identity)
            assertEquals(200, transport.send(HttpRequest("PUT", url, mapOf("Authorization" to auth,
                "Content-Type" to "application/json"), bytes)).status)
        }
        val s = snapshot(owner).copy(status = "offline")
        publish(s)
        box.sync()
        box.save(box.read().single(), draft)
        box.sync()
        box.sync()
        val row = box.read().single()
        assertEquals("pending", row.status)
        assertFalse(row.queued)
        publish(s.copy(status = "applied", request = row.pending!!.request, base = agent, revision = "2",
            name = draft.name, displayName = draft.displayName, instructions = draft.instructions))
        box.sync()
        assertEquals("applied", box.read().single().status)
    }
}
