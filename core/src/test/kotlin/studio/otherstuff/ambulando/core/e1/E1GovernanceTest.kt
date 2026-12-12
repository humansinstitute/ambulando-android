package studio.otherstuff.ambulando.core.e1

import java.io.File
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.*

class E1GovernanceTest {
    @Test fun webKeyringPrewrappedHistory() {
        val path = System.getenv("E1_SYNTHETIC_FIXTURE")
        assumeTrue(path != null)
        val response = Json.parseToJsonElement(File(path!!).readText()).jsonObject
        val anchor = Json.decodeFromJsonElement<NostrEvent>(response.getValue("anchor_event"))
        val a = Json.decodeFromString<List<String>>(anchor.content)
        val secret = response.getValue("synthetic").jsonArray.map { it.jsonPrimitive.int.toByte() }.toByteArray()
        fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val origin = "https://example.org"
        val token = listOf("wm-e1-invite", "2", origin, a[2], a[4], anchor.id, a[9], a[10], b64(secret))
        val syntheticSigner = ByteArray(32) { 2 }
        val actor = NostrKeys.publicKeyHex(syntheticSigner)
        E1Invite.parse(b64(Json.encodeToString(token).toByteArray()), origin).use { invite ->
            runBlocking {
                invite.verifyJoin(response, actor, anchor.createdAt, null).use {
                    assertEquals(setOf(1L, 2L), it.keys.keys)
                    val roll = response.getValue("roll").jsonObject
                    val server = buildJsonObject {
                        put("mode", "encrypted_active")
                        put("policies", JsonArray(listOf(response.getValue("policy_event"), roll.getValue("policyEvent"))))
                        put("epochs", JsonArray(response.getValue("epochs").jsonArray + listOf(roll.getValue("epochEvent"))))
                    }
                    val held = it
                    val rotated = held.advance(server, actor, { roll.getValue("grantEvents").jsonArray }) { peer, text ->
                        studio.otherstuff.ambulando.core.crypto.Nip44Self.decrypt(syntheticSigner, text, Hex.decode(peer)!!)
                    }
                    rotated.use { newer ->
                        assertEquals(setOf(1L, 2L, 3L), newer.keys.keys)
                        assertArrayEquals(held.keys.getValue(1L), newer.keys.getValue(1L))
                        val stale = JsonObject(server + ("policies" to JsonArray(listOf(response.getValue("policy_event")))))
                        assertTrue(runCatching { newer.advance(stale, actor, { error("grant") }) { _, _ -> error("decrypt") } }.isFailure)
                    }
                    for (family in listOf("message", "task", "document")) {
                        val revision = E1Revision(a[2], family, a[3], "22222222-2222-4222-8222-222222222222", actor, "", "")
                        val plain = "synthetic".toByteArray()
                        val (event, bytes) = revision.seal(it, plain, EventSigner { template -> NostrKeys.sign(template, syntheticSigner) })
                        assertArrayEquals(plain, revision.open(it, event, bytes))
                        val keys = it
                        assertTrue(runCatching { revision.open(keys, event.copy(sig = "0".repeat(128)), bytes) }.isFailure)
                        assertTrue(runCatching { revision.open(keys, event, bytes + 0.toByte()) }.isFailure)
                        val swapped = E1Revision(a[2], family, a[2], a[3], actor, "", "")
                        assertTrue(runCatching { swapped.open(keys, event, bytes) }.isFailure)
                    }
                }
                assertTrue(runCatching { invite.verifyJoin(response, actor, anchor.createdAt, a[8]) }.isFailure)
                for (name in listOf("grant_events", "epochs", "policy_event")) {
                    val bad = JsonObject(response + (name to JsonArray(emptyList())))
                    assertTrue(runCatching { invite.verifyJoin(bad, actor, anchor.createdAt, null) }.isFailure)
                }
            }
        }
    }
}
