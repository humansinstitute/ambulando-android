package studio.otherstuff.ambulando.core.crypto

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.support.*
import java.time.Instant
import java.util.UUID

class AgentManagementTest {
    private val event = Json.decodeFromString<NostrEvent>(
        javaClass.getResource("/agents/management-swift.json")!!.readText())
    private val target = ManagementTarget("https://agents.invalid",
        "1b84c5567b126440995d3ed5aaba0565d71e1834604819ff9c17f5e9d5dd078f", "a".repeat(64),
        "4d4b6cd1361032ca9bd2aeb9d900aa4d45d9ead80ac9423374c451a7254d0766",
        "11111111-1111-4111-8111-111111111111", "npub1fixture")

    @Test fun swiftProfileRequiresExactScopeSignatureSequenceAndAge() {
        fun read(e: NostrEvent = event, scope: ManagementTarget = target, previous: Long = 1,
                 age: Long = 1, revision: Long = 2, snapshot: Boolean = false) =
            ManagementProfile.verify(e, scope, snapshot, revision, previous, event.createdAt + age)
        assertEquals("Ada", read().edit.name)
        assertEquals("Test", read(age = 86400).edit.instructions)
        listOf(target.copy(host = "c".repeat(64)), target.copy(agent = "d".repeat(64)),
            target.copy(owner = "e".repeat(64)), target.copy(workspace = "other"),
            target.copy(origin = "https://other.invalid"), target.copy(app = "other")).forEach {
            assertThrows(IllegalArgumentException::class.java) { read(scope = it) }
        }
        assertThrows(IllegalArgumentException::class.java) { read(event.copy(content = event.content.replace("Ada", "Eve"))) }
        assertThrows(IllegalArgumentException::class.java) { read(previous = 2) }
        assertThrows(IllegalArgumentException::class.java) { read(revision = 3) }
        assertThrows(IllegalArgumentException::class.java) { read(age = 86401) }
        assertThrows(IllegalArgumentException::class.java) { read(age = -1) }
        assertThrows(IllegalArgumentException::class.java) { read(snapshot = true) }
    }

    @Test fun onlyAnAgentReceiptForTheRequestedValuesConfirmsApply() {
        val command = ManagementProfile.verify(event, target, false, 2, 1, event.createdAt + 1)
        fun receipt(status: String = "applied", name: String = "Ada", signer: Byte = 2,
                    request: String = command.request): ManagementProfile {
            val body = event.content.replace("profile", "snapshot").replace("pending", status)
                .replace("Ada", name).replace(command.request, request)
            val signed = NostrKeys.sign(NostrEventTemplate(event.kind, event.tags, body, event.createdAt + 1),
                ByteArray(32) { signer })
            return ManagementProfile.verify(signed, target, true, 2, 1, event.createdAt + 2)
        }
        assertTrue(receipt().confirms(command))
        assertFalse(receipt("conflict").confirms(command))
        assertFalse(receipt("rejected").confirms(command))
        assertFalse(receipt(name = "Eve").confirms(command))
        assertFalse(receipt(request = UUID.randomUUID().toString()).confirms(command))
        assertThrows(IllegalArgumentException::class.java) { receipt(signer = 1) }
    }

    @Test fun encryptedCommandRoundTripsThroughPrivateRecords() = runBlocking {
        val root = tempDir()
        try {
            val identity = makeIdentity(directory = root)
            val scope = target.copy(owner = identity.publicKeyHex())
            val server = PrivateRecordsFixture(scope.owner)
            val channel = AgentChannel(root, scope.origin, scope.owner, AgentSlots.V3, identity, server) { true }
            val profile = OwnedAgentEdit(scope.host, scope.agent, "b".repeat(64), "Ada", "", "", "private instruction")
            val request = UUID.randomUUID()
            val item = ManagementProfile.seal(identity, scope, profile, "", 1, request)
            assertNotNull(channel.put(item))
            assertNull(channel.put(item))
            val saved = channel.fetch().single()
            assertFalse(saved.ciphertext.contains(profile.instructions))
            val verified = ManagementProfile.open(identity, scope, saved, false, 0, Instant.now().epochSecond)
            assertEquals(request.toString(), verified.request)
            assertEquals(profile.instructions, verified.edit.instructions)
        } finally { root.deleteRecursively() }
    }
}
