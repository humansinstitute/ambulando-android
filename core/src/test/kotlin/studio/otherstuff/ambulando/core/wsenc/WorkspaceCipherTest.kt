package studio.otherstuff.ambulando.core.wsenc

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.runBlocking

class WorkspaceCipherTest {
    private val key = ByteArray(32) { it.toByte() }
    private val ctx = EncryptionContext("ws-1", 2, "message", "msg-1")

    @Test fun roundTripHidesMarker() {
        val marker = "PLAINTEXT-MARKER-91c"
        val sealed = WorkspaceCipher.seal(key, ctx, marker.toByteArray())
        assertFalse(String(sealed, Charsets.ISO_8859_1).contains(marker))
        assertEquals(marker, String(WorkspaceCipher.open(key, ctx, sealed)))
        assertEquals((1 + 12 + marker.length + 16), sealed.size)
    }

    @Test fun nonceIsFreshPerMessage() {
        val a = WorkspaceCipher.seal(key, ctx, "x".toByteArray()); val b = WorkspaceCipher.seal(key, ctx, "x".toByteArray())
        assertNotEquals(a.copyOfRange(1, 13).toList(), b.copyOfRange(1, 13).toList())
    }

    @Test fun contextMismatchFailsClosed() {
        val sealed = WorkspaceCipher.seal(key, ctx, "x".toByteArray())
        for (other in listOf(ctx.copy(workspaceId = "ws-2"), ctx.copy(epoch = 3), ctx.copy(type = "task"), ctx.copy(contextId = "msg-2")))
            assertThrows(WorkspaceEncryptionException.Invalid::class.java) { WorkspaceCipher.open(key, other, sealed) }
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { WorkspaceCipher.open(ByteArray(32) { 9 }, ctx, sealed) }
    }

    @Test fun tamperedAndMalformedEnvelopesRejected() {
        val sealed = WorkspaceCipher.seal(key, ctx, "hello".toByteArray())
        sealed[sealed.size - 1] = (sealed.last().toInt() xor 1).toByte()
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { WorkspaceCipher.open(key, ctx, sealed) }
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { WorkspaceCipher.open(key, ctx, ByteArray(5)) }
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { WorkspaceCipher.openText(key, ctx, "!!") }
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { WorkspaceCipher.seal(ByteArray(16), ctx, ByteArray(1)) }
    }

    /** Cross-client vector produced independently with Node crypto (key 00..1f, nonce 64..6f). Other clients must open it. */
    @Test fun knownVectorOpens() {
        val envelope = java.util.HexFormat.of().parseHex(VECTOR_ENVELOPE)
        assertEquals("vector-marker", String(WorkspaceCipher.open(key, ctx, envelope)))
        assertEquals("""["ambulando-workspace-encryption","1","ws-1","2","message","msg-1"]""", String(ctx.associatedData()))
    }

    @Test fun keyRingKeepsHistoryAndFailsClosedOnMissing() {
        val b = KeyBoundary("https://o", "sig", "app", "ws-1"); val store = MemorySecretStore()
        val ring = WorkspaceKeyRing(b, store)
        assertThrows(WorkspaceEncryptionException.KeyMissing::class.java) { ring.writeKey() }
        ring.install(1, key); ring.install(2, ByteArray(32) { 7 })
        assertEquals(2L, ring.writeKey().first)
        assertArrayEquals(key, ring.keyFor(1))
        ring.advanceTo(3)
        assertThrows(WorkspaceEncryptionException.KeyMissing::class.java) { ring.writeKey() } // never falls back to epoch 2
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { ring.install(1, ByteArray(32) { 5 }) }
        assertTrue(WorkspaceKeyRing(b, store).has(1)) // persisted
        assertFalse(WorkspaceKeyRing(b.copy(workspaceId = "ws-2"), store).has(1)) // isolated by boundary
        ring.forget(); assertFalse(WorkspaceKeyRing(b, store).has(1))
    }

    @Test fun wrapRoundTripUsesNip44Callback() = runBlocking {
        val log = mutableListOf<Boolean>()
        val wrap = WorkspaceKeyWrap { _, text, decrypt -> log += decrypt; if (decrypt) text.removePrefix("w:") else "w:$text" }
        val wrapped = wrap.wrap("peer", key)
        assertTrue(wrapped.startsWith("w:"))
        assertArrayEquals(key, wrap.unwrap("peer", wrapped))
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { runBlocking { WorkspaceKeyWrap { _, _, _ -> "AAAA" }.unwrap("p", "x") } }
        Unit
    }

    companion object { const val VECTOR_ENVELOPE = "016465666768696a6b6c6d6e6f3e7ebd12169b7bf35f10348da8c27b80695a723e2b9ef898ce5bbf4ec3" }
}
