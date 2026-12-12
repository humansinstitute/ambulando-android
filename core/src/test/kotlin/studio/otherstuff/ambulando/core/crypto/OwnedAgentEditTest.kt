package studio.otherstuff.ambulando.core.crypto

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.support.makeIdentity
import studio.otherstuff.ambulando.core.nostr.*

class OwnedAgentEditTest {
    @Test fun offlineDraftIsBoundToOwnerHostAgentAndRevision() = runBlocking {
        val identity = makeIdentity()
        val owner = identity.publicKeyHex()
        val host = "1".repeat(64)
        val agent = "2".repeat(64)
        val base = "3".repeat(64)
        val draft = OwnedAgentEdit(host, agent, base, "PrivateName", "", "", "PrivateInstructions")
        val bytes = draft.seal(identity, owner).toJson()
        assertFalse(bytes.contains("Private") || bytes.contains(host))
        val event = WireJson.decodeFromString<NostrEvent>(bytes)
        suspend fun open(o: String = owner, h: String = host, a: String = agent, b: String = base, e: NostrEvent = event) =
            OwnedAgentEdit.open(identity, o, e, h, a, b)
        assertEquals(draft.instructions, open().instructions)
        val swift = javaClass.getResource("/fixtures/swift-agent-draft.json")!!.readText()
        val imported = open(e = WireJson.decodeFromString<NostrEvent>(swift))
        assertEquals(draft.name, imported.name)
        assertEquals(draft.instructions, imported.instructions)
        assertTrue(runCatching { open(b = host) }.isFailure)
        assertTrue(runCatching { open(h = agent) }.isFailure)
        assertTrue(runCatching { open(a = host) }.isFailure)
        assertTrue(runCatching { open(o = agent) }.isFailure)
        assertTrue(runCatching { draft.seal(identity, agent) }.isFailure)
        assertTrue(runCatching { open(e = event.copy(content = event.content.reversed())) }.isFailure)
        identity.lock()
        assertTrue(runCatching { open() }.isFailure)
    }
}
