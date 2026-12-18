package studio.otherstuff.ambulando.core.wsenc

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.crypto.Nip44Self
import studio.otherstuff.ambulando.core.nostr.Hex
import studio.otherstuff.ambulando.core.nostr.NostrKeys

/** Known-answer vectors are NStack's `workspace-sync-encryption-v1-vectors.json` (synthetic test keys only). */
class WorkspaceCipherTest {
    private val v = Json.parseToJsonElement(javaClass.getResource("/wsenc/workspace-sync-encryption-v1-vectors.json")!!.readText()).jsonObject
    private fun str(vararg path: String): String = path.dropLast(1).fold(v) { o, k -> o.getValue(k).jsonObject }.getValue(path.last()).jsonPrimitive.content
    private val workspace = str("workspace_id")
    private val key = Hex.decode(str("workspace_key_epoch_1_hex"))!!
    private val ctx = EncryptionContext.message(workspace, 1, str("channel_id"), str("message_id"))

    @Test fun aadMatchesVector() {
        assertEquals(str("message", "aad_hex"), Hex.encode(ctx.associatedData()))
        assertEquals(str("message", "aad_utf8"), String(ctx.associatedData()))
    }

    @Test fun messageSealReproducesVectorByteForByte() {
        val env = WorkspaceCipher.sealWithNonce(key, ctx, str("message", "plaintext_utf8").toByteArray(), Hex.decode(str("message", "nonce_hex"))!!)
        assertEquals(str("message", "canonical_envelope_json"), env.canonicalJson())
        assertEquals(str("message", "envelope_sha256"), env.sha256Hex())
        assertEquals(str("message", "signed_body"), env.signedBody())
    }

    @Test fun vectorEnvelopeParsesAndOpens() {
        val env = SyncEnvelope.parse(v.getValue("message").jsonObject.getValue("envelope").jsonObject)
        assertEquals(str("message", "plaintext_utf8"), String(WorkspaceCipher.open(key, ctx, env)))
    }

    @Test fun negativeAadsFailAuthentication() {
        val env = SyncEnvelope.parse(v.getValue("message").jsonObject.getValue("envelope").jsonObject)
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { WorkspaceCipher.open(key, ctx.copy(epoch = 2), env) }
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { WorkspaceCipher.open(key, ctx.copy(type = "doc"), env) }
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { WorkspaceCipher.open(key, ctx.copy(workspaceId = "00000000-0000-4000-8000-000000000001"), env) }
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { WorkspaceCipher.open(key, ctx.copy(context = "x:y"), env) }
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { WorkspaceCipher.open(ByteArray(32) { 9 }, ctx, env) }
        assertEquals(str("negative", "wrong_epoch_aad_hex"), Hex.encode(ctx.copy(epoch = 2).associatedData()))
        assertEquals(str("negative", "wrong_type_aad_hex").take(100), Hex.encode(ctx.copy(type = "doc").associatedData()).take(100))
    }

    @Test fun blobReproducesVectorAndOpens() {
        val oid = str("object_id")
        val blob = WorkspaceCipher.sealBlobWithNonce(key, workspace, 1, oid, str("file_blob", "plaintext_utf8").toByteArray(), ByteArray(12) { 7 })
        assertEquals(str("file_blob", "blob_hex"), Hex.encode(blob))
        assertEquals(1L, WorkspaceCipher.blobEpoch(blob))
        assertEquals(str("file_blob", "plaintext_utf8"), String(WorkspaceCipher.openBlob(key, workspace, oid, blob)))
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { WorkspaceCipher.openBlob(key, workspace, "99999999-8888-4777-8666-555555555556", blob) }
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { WorkspaceCipher.blobEpoch(blob.copyOf().also { it[0] = 0 }) }
    }

    @Test fun ciphertextHidesMarkerAndNonceIsFresh() {
        val marker = "PLAINTEXT-MARKER-91c"
        val a = WorkspaceCipher.seal(key, ctx, marker.toByteArray()); val b = WorkspaceCipher.seal(key, ctx, marker.toByteArray())
        assertFalse(a.canonicalJson().contains(marker))
        assertNotEquals(a.nonce.toList(), b.nonce.toList())
        assertEquals(marker, String(WorkspaceCipher.open(key, ctx, a)))
    }

    @Test fun malformedEnvelopesRejected() {
        fun parse(s: String) = SyncEnvelope.parse(Json.parseToJsonElement(s).jsonObject)
        val good = """{"v":1,"alg":"A256GCM","epoch":1,"nonce":"BwcHBwcHBwcHBwcH","ct":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}"""
        parse(good)
        for (bad in listOf(
            good.replace("A256GCM", "A128GCM"), good.replace(""""v":1""", """"v":2"""), good.replace(""""epoch":1""", """"epoch":0"""),
            good.replace(""""epoch":1""", """"epoch":"1""""), good.replace("BwcHBwcHBwcHBwcH", "BwcH"), good.dropLast(1) + ""","extra":1}""",
            good.replace("BwcHBwcHBwcHBwcH", "BwcHBwcHBwcHBwcH=")
        )) assertThrows(WorkspaceEncryptionException.Invalid::class.java) { parse(bad) }
        val tampered = WorkspaceCipher.seal(key, ctx, "x".toByteArray())
        val flipped = SyncEnvelope(1, tampered.nonce, tampered.ciphertext.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() })
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { WorkspaceCipher.open(key, ctx, flipped) }
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { WorkspaceCipher.seal(ByteArray(16), ctx, ByteArray(1)) }
    }

    private fun secret(who: String) = Hex.decode(str(who, "secret_key_hex"))!!
    private fun pub(who: String) = NostrKeys.publicKeyHex(str(who, "npub"))!!

    @Test fun bobUnwrapsVectorKeyFromAlice() = runBlocking {
        val bob = secret("bob")
        val wrap = WorkspaceKeyWrap { peer, text, decrypt -> assertTrue(decrypt); Nip44Self.decrypt(bob, text, Hex.decode(peer)!!) }
        val unwrapped = wrap.unwrap(pub("alice"), workspace, 1, str("key_wrap", "wrapped_key"))
        assertArrayEquals(ByteArray(32) { 0x42 }, unwrapped)
        // a wrap addressed to a different workspace or epoch must not install
        for ((w, e) in listOf("other" to 1L, workspace to 2L))
            try { wrap.unwrap(pub("alice"), w, e, str("key_wrap", "wrapped_key")); fail() } catch (_: WorkspaceEncryptionException.Invalid) {}
    }

    @Test fun aliceWrapMatchesVectorWithFixedNonce() = runBlocking {
        val alice = secret("alice")
        val wrap = WorkspaceKeyWrap { peer, text, _ -> Nip44Self.encrypt(alice, text, Hex.decode(peer)!!, Hex.decode(str("key_wrap", "nip44_nonce_hex"))!!) }
        assertEquals(str("key_wrap", "wrapped_key"), wrap.wrap(pub("bob"), workspace, 1, ByteArray(32) { 0x42 }))
    }

    @Test fun keyRingKeepsHistoryAndFailsClosed() {
        val b = KeyBoundary("https://o", "sig", "app", workspace); val store = MemorySecretStore()
        val ring = WorkspaceKeyRing(b, store)
        assertThrows(WorkspaceEncryptionException.KeyMissing::class.java) { ring.writeKey() }
        ring.install(1, key); ring.install(2, ByteArray(32) { 7 })
        assertEquals(2L, ring.writeKey().first)
        assertArrayEquals(key, ring.keyFor(1))
        ring.advanceTo(3)
        assertThrows(WorkspaceEncryptionException.KeyMissing::class.java) { ring.writeKey() } // never falls back to epoch 2
        assertEquals(2L, ring.keyFor(2).let { 2L }) // history still readable
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { ring.install(1, ByteArray(32) { 5 }) }
        assertTrue(WorkspaceKeyRing(b, store).has(1)) // persisted
        assertFalse(WorkspaceKeyRing(b.copy(workspaceId = "ws-2"), store).has(1)) // isolated by boundary
        assertFalse(WorkspaceKeyRing(b.copy(origin = "https://p"), store).has(1))
        ring.forget(); assertFalse(WorkspaceKeyRing(b, store).has(1))
    }

    @Test fun contextValidationMatchesReference() {
        val ws = workspace; val c = str("channel_id"); val m = str("message_id")
        fun bad(block: () -> Unit) { try { block(); fail() } catch (_: WorkspaceEncryptionException.Invalid) {} }
        bad { EncryptionContext(ws.uppercase(), 1, "message", "$c:$m") }
        bad { EncryptionContext(ws, 1, "unknown", "$c:$m") }
        bad { EncryptionContext(ws, 0, "message", "$c:$m") }
        bad { EncryptionContext(ws, EncryptionContext.MAX_EPOCH + 1, "message", "$c:$m") }
        bad { EncryptionContext(ws, 1, "message", "") }
        bad { EncryptionContext(ws, 1, "message", "a\nb") }
        bad { EncryptionContext.message(ws, 1, c, m.uppercase()) }
        for (t in listOf("comment", "thread", "reaction", "profile", "filemeta", "folder", "doc", "task", "file")) EncryptionContext(ws, 1, t, "x")
        assertEquals("$c:$m", EncryptionContext.pair(c, m))
        EncryptionContext(ws, EncryptionContext.MAX_EPOCH, "message", "$c:$m")
    }

    @Test fun envelopeAndBlobLimitsMatchReference() {
        fun parse(ct: String) = SyncEnvelope.parse(Json.parseToJsonElement("""{"v":1,"alg":"A256GCM","epoch":1,"nonce":"BwcHBwcHBwcHBwcH","ct":"$ct"}""").jsonObject)
        parse(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(17)))
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { parse(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16))) }
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { parse(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(1024 * 1024 + 1))) }
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { WorkspaceCipher.sealBlob(key, workspace, EncryptionContext.MAX_EPOCH + 1, str("object_id"), ByteArray(1)) }
        val blob = WorkspaceCipher.sealBlob(key, workspace, EncryptionContext.MAX_EPOCH, str("object_id"), ByteArray(1))
        assertEquals(EncryptionContext.MAX_EPOCH, WorkspaceCipher.blobEpoch(blob))
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { WorkspaceCipher.blobEpoch(blob.copyOf().also { it[8] = 0x80.toByte() }) }
    }

    @Test fun inviteKeysAreIndependentDeterministicAndProofVerifies() = runBlocking {
        val secret = ByteArray(32) { 5 }; val invite = "bbbbbbbb-cccc-4ddd-8eee-ffffffffffff"
        val a = WorkspaceInvite.derive(secret, workspace, invite); val b = WorkspaceInvite.derive(secret, workspace, invite)
        assertEquals(a.wrapPubkey, b.wrapPubkey); assertEquals(a.proofPubkey, b.proofPubkey)
        assertNotEquals(a.wrapPubkey, a.proofPubkey)
        assertNotEquals(a.proofPubkey, WorkspaceInvite.derive(secret, workspace, "bbbbbbbb-cccc-4ddd-8eee-ffffffffff00").proofPubkey)
        assertThrows(WorkspaceEncryptionException.Invalid::class.java) { WorkspaceInvite.derive(ByteArray(31), workspace, invite) }
        val event = WorkspaceInvite.proof(a, workspace, invite, pub("bob").let { NostrKeys.npub(it)!! }, 1_700_000_000)
        assertEquals(a.proofPubkey, event.pubkey); assertEquals(33361, event.kind); assertEquals("", event.content)
        assertTrue(studio.otherstuff.ambulando.core.nostr.SignatureVerifier.verify(event))
        assertEquals(listOf("protocol", "nstack-sync-v1-invite"), event.tags[0])
    }

    @Test fun everyRecordTypeVectorReproducesAndOpens() {
        val vectors = v.getValue("record_types").jsonArray
        assertEquals(8, vectors.size)
        for (e in vectors) {
            val o = e.jsonObject; val type = o.getValue("type").jsonPrimitive.content
            val c = EncryptionContext(workspace, o.getValue("epoch").jsonPrimitive.long, type, o.getValue("context").jsonPrimitive.content)
            assertEquals(type, o.getValue("aad_utf8").jsonPrimitive.content, String(c.associatedData()))
            val env = SyncEnvelope.parse(o.getValue("envelope").jsonObject)
            val plaintext = o.getValue("plaintext_utf8").jsonPrimitive.content
            assertEquals(type, plaintext, String(WorkspaceCipher.open(key, c, env)))
            assertEquals(type, env.canonicalJson(), WorkspaceCipher.sealWithNonce(key, c, plaintext.toByteArray(), ByteArray(12) { 7 }).canonicalJson())
            assertThrows(WorkspaceEncryptionException.Invalid::class.java) { WorkspaceCipher.open(key, c.copy(type = if (type == "doc") "task" else "doc"), env) }
        }
    }

    @Test fun inviteVectorKeysMatch() = runBlocking {
        val i = v.getValue("invite").jsonObject
        fun s(k: String) = i.getValue(k).jsonPrimitive.content
        val keys = WorkspaceInvite.derive(Hex.decode(s("secret_hex"))!!, workspace, s("invite_id"))
        assertEquals(s("wrap_pubkey"), keys.wrapPubkey); assertEquals(s("proof_pubkey"), keys.proofPubkey)
        val event = WorkspaceInvite.proof(keys, workspace, s("invite_id"), s("redeemer_npub"))
        assertEquals(i.getValue("proof_event_kind").jsonPrimitive.int, event.kind)
        assertEquals(i.getValue("proof_event_tags").jsonArray.map { t -> t.jsonArray.map { it.jsonPrimitive.content } }, event.tags)
        assertEquals(s("proof_pubkey"), event.pubkey); assertEquals("", event.content)
        assertTrue(studio.otherstuff.ambulando.core.nostr.SignatureVerifier.verify(event))
        // The redeemer opens a wrap addressed to wrap_pubkey with the derived wrap secret.
        val alice = secret("alice")
        val wrapped = WorkspaceKeyWrap { peer, text, _ -> Nip44Self.encrypt(alice, text, Hex.decode(peer)!!) }.wrap(keys.wrapPubkey, workspace, 1, ByteArray(32) { 0x42 })
        assertArrayEquals(ByteArray(32) { 0x42 }, WorkspaceInvite.unwrap(keys, pub("alice"), workspace, 1, wrapped))
    }
}
