package studio.otherstuff.ambulando.core.agentcontrol

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import studio.otherstuff.ambulando.core.crypto.Nip44Self
import studio.otherstuff.ambulando.core.nostr.Hex
import studio.otherstuff.ambulando.core.nostr.NostrEvent
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.wsenc.SyncEnvelope

/**
 * Cross-platform known-answer vector suite for `nstack-agent-cp-v1` (Rev 1 + Strengthened A amendment).
 * Uses NStack's authoritative `docs/contract/agent-control-plane-v1.vectors.json` (synthetic test keys only).
 */
class AgentControlCryptoTest {
    private val vectors: JsonObject = Json.parseToJsonElement(
        javaClass.getResource("/agentcontrol/agent-control-plane-v1.vectors.json")!!.readText(),
    ).jsonObject

    private val identities = vectors.getValue("identities").jsonObject
    private val ownerNpub = identities.getValue("owner").jsonObject.getValue("npub").jsonPrimitive.content

    private fun secretBytes(identityName: String): ByteArray =
        Hex.decode(identities.getValue(identityName).jsonObject.getValue("secret_key_hex").jsonPrimitive.content)!!

    private fun secretForNpub(npub: String): ByteArray {
        val entry = identities.values.first { it.jsonObject.getValue("npub").jsonPrimitive.content == npub }.jsonObject
        return Hex.decode(entry.getValue("secret_key_hex").jsonPrimitive.content)!!
    }

    private fun epochKey(epoch: Long): ByteArray =
        Hex.decode(vectors.getValue("keys").jsonObject.getValue("epoch_${epoch}_hex").jsonPrimitive.content)!!

    @Test
    fun identitiesMatchNostrKeyDerivation() {
        for ((name, el) in identities) {
            val id = el.jsonObject
            val secret = secretBytes(name)
            val expectedPub = id.getValue("pubkey_hex").jsonPrimitive.content
            val expectedNpub = id.getValue("npub").jsonPrimitive.content
            assertEquals("pubkey mismatch for $name", expectedPub, NostrKeys.publicKeyHex(secret))
            assertEquals("npub mismatch for $name", expectedNpub, NostrKeys.npub(expectedPub))
        }
    }

    @Test
    fun keyWrapsReproduceVectorsByteForByteAcrossAllEpochs() = runBlocking {
        val keyWraps = vectors.getValue("key_wraps").jsonObject
        for (epoch in listOf(1L, 2L, 3L)) {
            val arr = keyWraps.getValue("epoch_$epoch").jsonArray
            val key = epochKey(epoch)
            assertEquals(
                vectors.getValue("keys").jsonObject.getValue("epoch_${epoch}_b64url").jsonPrimitive.content,
                AgentControlCrypto.b64urlEncode(key),
            )
            for (item in arr) {
                val obj = item.jsonObject
                val label = obj.getValue("label").jsonPrimitive.content
                val wrapperNpub = obj.getValue("wrapper_npub").jsonPrimitive.content
                val recipientNpub = obj.getValue("recipient_npub").jsonPrimitive.content
                val expectedPlain = obj.getValue("plaintext_utf8").jsonPrimitive.content
                val nonce = Hex.decode(obj.getValue("nip44_nonce_hex").jsonPrimitive.content)!!
                val expectedWrapped = obj.getValue("wrapped_key").jsonPrimitive.content

                // 1. Plaintext format matches byte-for-byte
                assertEquals(label, expectedPlain, AgentControlCrypto.wrapKeyPlaintext(ownerNpub, epoch, key))

                // 2. Deterministic NIP-44 v2 encrypt reproduces vector wrapped_key byte-for-byte
                val wrapperSec = secretForNpub(wrapperNpub)
                val recipientPeer = Hex.decode(NostrKeys.publicKeyHex(recipientNpub)!!)!!
                val produced = Nip44Self.encrypt(wrapperSec, expectedPlain, recipientPeer, nonce)
                assertEquals("NIP-44 wrap mismatch for $label", expectedWrapped, produced)
                AgentControlCrypto.assertNip44V2Payload(produced)

                // 3. Recipient unwraps vector wrapped_key and recovers exact 32-byte key
                val recipientSec = secretForNpub(recipientNpub)
                val unwrapped = AgentControlCrypto.unwrapKey(
                    nip44 = { peerHex, text, decrypt ->
                        val peer = Hex.decode(peerHex)!!
                        if (decrypt) Nip44Self.decrypt(recipientSec, text, peer)
                        else Nip44Self.encrypt(recipientSec, text, peer)
                    },
                    wrapperNpub = wrapperNpub,
                    expectedOwnerNpub = ownerNpub,
                    expectedEpoch = epoch,
                    wrappedKey = expectedWrapped,
                )
                assertArrayEquals("unwrapped key mismatch for $label", key, unwrapped)

                // 4. Wrong epoch or wrong owner rejected fail-closed
                assertThrowsCrypto("invalid_wrapped_key") {
                    AgentControlCrypto.parseWrappedKeyPlaintext(expectedPlain, ownerNpub, epoch + 1)
                }
                assertThrowsCrypto("invalid_wrapped_key") {
                    AgentControlCrypto.parseWrappedKeyPlaintext(expectedPlain, recipientNpub.takeIf { it != ownerNpub } ?: identities.getValue("device_a").jsonObject.getValue("npub").jsonPrimitive.content, epoch)
                }
            }
        }
    }

    @Test
    fun delegationPoliciesReproduceCanonicalJsonAndVerifySignatures() {
        val policies = vectors.getValue("policies").jsonObject
        for ((name, el) in policies) {
            val entry = el.jsonObject
            val policyObj = entry.getValue("policy").jsonObject
            val expectedCanonical = entry.getValue("canonical_policy_json").jsonPrimitive.content
            val expectedSha = entry.getValue("policy_sha256").jsonPrimitive.content
            val expectedContent = entry.getValue("signed_content").jsonPrimitive.content
            val sigEvent = AgentControlCrypto.parseNostrEvent(entry.getValue("sig_event").jsonObject)

            val parsed = DelegationPolicy.parse(policyObj, expectedOwnerNpub = ownerNpub)
            assertEquals("canonical JSON mismatch for $name", expectedCanonical, parsed.canonicalJson())
            assertEquals("policy sha256 mismatch for $name", expectedSha, parsed.sha256Hex())
            assertEquals("signed_content mismatch for $name", expectedContent, AgentControlCrypto.policySignedContent(parsed))
            AgentControlCrypto.verifyPolicySignature(sigEvent, parsed)
        }

        // Verify negative alphabetical-scopes JSON produces a DIFFERENT canonical string & hash
        val nonCanonical = vectors.getValue("negative").jsonObject
            .getValue("non_canonical_alphabetical_scopes_json").jsonPrimitive.content
        val rev2Canonical = policies.getValue("multi_delegate_rev2").jsonObject
            .getValue("canonical_policy_json").jsonPrimitive.content
        assertNotEquals(nonCanonical, rev2Canonical)
    }

    @Test
    fun allNineSlotVectorsReproduceAadEnvelopeAndVerifyStrengthenedAProofs() {
        val slots = vectors.getValue("slots").jsonObject
        assertEquals(9, slots.size)
        for ((name, el) in slots) {
            val s = el.jsonObject
            val slot = AgentControlSlot.fromWire(s.getValue("slot").jsonPrimitive.content)!!
            val epoch = s.getValue("epoch").jsonPrimitive.long
            val subjectId = s.getValue("subject_id").jsonPrimitive.content
            val rev = s.getValue("rev").jsonPrimitive.long
            val deviceNpub = s["device_npub"]?.jsonPrimitive?.contentOrNull
            val signerNpub = s.getValue("signer_npub").jsonPrimitive.content
            val expectedAadUtf8 = s.getValue("aad_utf8").jsonPrimitive.content
            val expectedAadHex = s.getValue("aad_hex").jsonPrimitive.content
            val plaintext = s.getValue("plaintext_utf8").jsonPrimitive.content
            val nonce = Hex.decode(s.getValue("nonce_hex").jsonPrimitive.content)!!
            val expectedCanonicalEnv = s.getValue("canonical_envelope_json").jsonPrimitive.content
            val expectedEnvSha = s.getValue("envelope_sha256").jsonPrimitive.content
            val expectedSignedContent = s.getValue("signed_content").jsonPrimitive.content
            val sigEvent = AgentControlCrypto.parseNostrEvent(s.getValue("sig_event").jsonObject)
            val key = epochKey(epoch)

            val aad = AgentControlAad(ownerNpub, epoch, slot, subjectId, rev)
            assertEquals("AAD UTF-8 mismatch for $name", expectedAadUtf8, aad.associatedData().decodeToString())
            assertEquals("AAD hex mismatch for $name", expectedAadHex, Hex.encode(aad.associatedData()))

            val sealed = AgentControlCrypto.sealWithNonce(key, aad, plaintext.toByteArray(Charsets.UTF_8), nonce)
            assertEquals("canonical envelope mismatch for $name", expectedCanonicalEnv, sealed.canonicalJson())
            assertEquals("envelope sha256 mismatch for $name", expectedEnvSha, sealed.sha256Hex())
            assertEquals("signed_content mismatch for $name", expectedSignedContent, AgentControlCrypto.slotSignedContent(sealed))

            val parsedEnv = AgentControlCrypto.parseEnvelope(s.getValue("envelope").jsonObject)
            val opened = AgentControlCrypto.open(key, aad, parsedEnv)
            assertEquals("decrypted plaintext mismatch for $name", plaintext, opened.decodeToString())

            val desiredMode = when (val modeObj = s["desired_mode"] as? JsonObject) {
                null -> {
                    val stateWire = s["state"]?.jsonPrimitive?.contentOrNull
                    if (slot == AgentControlSlot.DESIRED && stateWire == "removed") DesiredProofMode.Remove
                    else DesiredProofMode.Standard
                }
                else -> when (val kind = modeObj["kind"]?.jsonPrimitive?.contentOrNull ?: modeObj["purpose"]?.jsonPrimitive?.contentOrNull) {
                    "remove" -> DesiredProofMode.Remove
                    "reseal" -> DesiredProofMode.Reseal(
                        state = AgentControlState.fromWire(modeObj.getValue("state").jsonPrimitive.content)!!,
                        originSignerNpub = (modeObj["originSignerNpub"] ?: modeObj.getValue("origin_signer")).jsonPrimitive.content,
                        originEventId = (modeObj["originId"] ?: modeObj.getValue("origin_id")).jsonPrimitive.content,
                    )
                    "approve" -> DesiredProofMode.Approve(
                        proposalId = (modeObj["proposalId"] ?: modeObj.getValue("proposal_id")).jsonPrimitive.content,
                    )
                    else -> DesiredProofMode.Standard
                }
            }

            AgentControlCrypto.verifySlotSignature(
                event = sigEvent,
                expectedSignerNpub = signerNpub,
                aad = aad,
                envelope = parsedEnv,
                deviceNpub = deviceNpub,
                desiredMode = desiredMode,
            )
        }
    }

    @Test
    fun negativeVectorsAndTamperingFailClosed() {
        val slots = vectors.getValue("slots").jsonObject
        val activeSlot = slots.getValue("agent_desired_active").jsonObject
        val env = AgentControlCrypto.parseEnvelope(activeSlot.getValue("envelope").jsonObject)
        val key1 = epochKey(1L)
        val agentId = activeSlot.getValue("subject_id").jsonPrimitive.content
        val deviceA = activeSlot.getValue("device_npub").jsonPrimitive.content
        val neg = vectors.getValue("negative").jsonObject

        // Verify negative AAD hexes match and fail AES-GCM authentication
        val wrongEpochAad = AgentControlAad(ownerNpub, 2L, AgentControlSlot.DESIRED, agentId, 1L)
        assertEquals(neg.getValue("wrong_epoch_aad_hex").jsonPrimitive.content, Hex.encode(wrongEpochAad.associatedData()))
        assertThrowsCrypto("invalid_sync_envelope") { AgentControlCrypto.open(key1, wrongEpochAad, env) }

        val wrongSlotAad = AgentControlAad(ownerNpub, 1L, AgentControlSlot.REPORTED, agentId, 1L)
        assertEquals(neg.getValue("wrong_slot_aad_hex").jsonPrimitive.content, Hex.encode(wrongSlotAad.associatedData()))
        assertThrowsCrypto("sync_decrypt_failed") { AgentControlCrypto.open(key1, wrongSlotAad, env) }

        val wrongRevAad = AgentControlAad(ownerNpub, 1L, AgentControlSlot.DESIRED, agentId, 2L)
        assertEquals(neg.getValue("wrong_rev_aad_hex").jsonPrimitive.content, Hex.encode(wrongRevAad.associatedData()))
        assertThrowsCrypto("sync_decrypt_failed") { AgentControlCrypto.open(key1, wrongRevAad, env) }

        val wrongOwnerAad = AgentControlAad(deviceA, 1L, AgentControlSlot.DESIRED, agentId, 1L)
        assertEquals(neg.getValue("wrong_owner_aad_hex").jsonPrimitive.content, Hex.encode(wrongOwnerAad.associatedData()))
        assertThrowsCrypto("sync_decrypt_failed") { AgentControlCrypto.open(key1, wrongOwnerAad, env) }

        // Stale approval proposal_id fails closed
        val approveSlot = slots.getValue("agent_desired_owner_approve_epoch3").jsonObject
        val approveEnv = AgentControlCrypto.parseEnvelope(approveSlot.getValue("envelope").jsonObject)
        val approveEvent = AgentControlCrypto.parseNostrEvent(approveSlot.getValue("sig_event").jsonObject)
        val approveAad = AgentControlAad(
            ownerNpub,
            3L,
            AgentControlSlot.DESIRED,
            approveSlot.getValue("subject_id").jsonPrimitive.content,
            approveSlot.getValue("rev").jsonPrimitive.long,
        )
        val staleProposalId = neg.getValue("stale_approval_proposal_id").jsonPrimitive.content
        assertThrowsCrypto("invalid_signature") {
            AgentControlCrypto.verifySlotSignature(
                event = approveEvent,
                expectedSignerNpub = ownerNpub,
                aad = approveAad,
                envelope = approveEnv,
                deviceNpub = deviceA,
                desiredMode = DesiredProofMode.Approve(staleProposalId),
            )
        }

        // Cross-route reuse: reseal event cannot pass as Standard or Approve
        val resealSlot = slots.getValue("agent_desired_reseal_pending_epoch2").jsonObject
        val resealEnv = AgentControlCrypto.parseEnvelope(resealSlot.getValue("envelope").jsonObject)
        val resealEvent = AgentControlCrypto.parseNostrEvent(resealSlot.getValue("sig_event").jsonObject)
        val resealAad = AgentControlAad(
            ownerNpub,
            2L,
            AgentControlSlot.DESIRED,
            resealSlot.getValue("subject_id").jsonPrimitive.content,
            resealSlot.getValue("rev").jsonPrimitive.long,
        )
        assertThrowsCrypto("invalid_signature") {
            AgentControlCrypto.verifySlotSignature(resealEvent, ownerNpub, resealAad, resealEnv, deviceA, DesiredProofMode.Standard)
        }
        // Server stripping pending_owner_approval -> active on a pending reseal fails closed!
        val resealMode = resealSlot.getValue("desired_mode").jsonObject
        val resealOriginSigner = (resealMode["originSignerNpub"] ?: resealMode.getValue("origin_signer")).jsonPrimitive.content
        val resealOriginId = (resealMode["originId"] ?: resealMode.getValue("origin_id")).jsonPrimitive.content
        assertThrowsCrypto("invalid_signature") {
            AgentControlCrypto.verifySlotSignature(
                resealEvent,
                ownerNpub,
                resealAad,
                resealEnv,
                deviceA,
                DesiredProofMode.Reseal(
                    state = AgentControlState.ACTIVE,
                    originSignerNpub = resealOriginSigner,
                    originEventId = resealOriginId,
                ),
            )
        }

        // Reordered tags fail closed
        val reordered = resealEvent.copy(tags = resealEvent.tags.reversed())
        assertThrowsCrypto("invalid_signature") {
            AgentControlCrypto.verifySlotSignature(
                reordered,
                ownerNpub,
                resealAad,
                resealEnv,
                deviceA,
                DesiredProofMode.Reseal(
                    state = AgentControlState.PENDING_OWNER_APPROVAL,
                    originSignerNpub = resealOriginSigner,
                    originEventId = resealOriginId,
                ),
            )
        }

        // 256 KiB envelope ciphertext cap enforced
        val oversizedPlain = ByteArray(AgentControlCrypto.MAX_ENVELOPE_CT_BYTES) { 0x41 }
        assertThrowsCrypto("sync_envelope_too_large") {
            AgentControlCrypto.seal(key1, AgentControlAad(ownerNpub, 1L, AgentControlSlot.DESIRED, agentId, 1L), oversizedPlain)
        }
    }

    @Test
    fun policyValidationAndValidationRulesRejectInvalidInputs() {
        val del = identities.getValue("delegate_cos").jsonObject.getValue("npub").jsonPrimitive.content
        val devA = identities.getValue("device_a").jsonObject.getValue("npub").jsonPrimitive.content

        // Duplicate scopes rejected
        assertThrowsCrypto("invalid_policy") {
            DelegateEntry(del, listOf(DelegateScope.READ, DelegateScope.READ), listOf("*")).normalized()
        }
        // Wildcard mixed with explicit device rejected
        assertThrowsCrypto("invalid_policy") {
            DelegateEntry(del, listOf(DelegateScope.READ), listOf("*", devA)).normalized()
        }
        // Non-UTC-second expiry rejected
        assertThrowsCrypto("invalid_policy") {
            DelegateEntry(del, listOf(DelegateScope.READ), listOf("*"), expiresAt = "2027-01-01T00:00:00.000Z").normalized()
        }
        // Owner as delegate rejected
        assertThrowsCrypto("invalid_policy") {
            DelegationPolicy(1, ownerNpub, 1L, listOf(DelegateEntry(ownerNpub, listOf(DelegateScope.READ), listOf("*")))).normalized()
        }

        // Folder canonicalization & credential scrub & host-escalation detection
        assertEquals("/srv/example/code", AgentControlValidation.canonicalFolderPath("/srv/example//code/"))
        assertTrue(AgentControlValidation.containsCredentialLeak("secret nsec1" + "q".repeat(34)))
        assertTrue(AgentControlValidation.containsCredentialLeak("key sk-1234567890abcdef1234"))
        assertTrue(AgentControlValidation.containsCredentialLeak("Authorization: Bearer abcdef"))
        assertFalse(AgentControlValidation.containsCredentialLeak("Review pull requests carefully"))

        val base = AgentDesiredState(
            agentId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
            name = "Grug",
            hostFolders = listOf(HostFolder("/srv/example/code", "read_only")),
            internetMode = "off",
            workspaces = listOf(AgentWorkspaceEnrollment("https://nstack.example", "11111111-2222-4333-8444-555555555555", listOf(ownerNpub), false, listOf("npub1app"))),
        )
        val stopped = base.copy(desiredState = "stopped", internetMode = "always")
        assertEquals("stopped", AgentControlValidation.validateDesired(stopped).desiredState)
        assertTrue(AgentControlValidation.expandsAccess(stopped, base.copy(internetMode = "7d")).isEmpty())
        assertTrue(AgentControlValidation.expandsAccess(base.copy(internetMode = "24h"), stopped).isNotEmpty())
        val widened = base.copy(
            hostFolders = listOf(HostFolder("/srv/example/code", "read_write"), HostFolder("/srv/example/notes", "read_only")),
            internetMode = "always",
            workspaces = listOf(AgentWorkspaceEnrollment("https://nstack.example", "11111111-2222-4333-8444-555555555555", listOf(ownerNpub, del), true, listOf("*"))),
        )
        val escalations = AgentControlValidation.expandsAccess(base, widened)
        assertTrue("expected read_write escalation: $escalations", escalations.any { it.contains("read_write") })
        assertTrue("expected added folder escalation: $escalations", escalations.any { it.contains("/srv/example/notes") })
        assertTrue("expected internet escalation: $escalations", escalations.any { it.contains("internet") })
        assertTrue("expected trusted authors escalation: $escalations", escalations.any { it.contains("trusted authors") })
        assertTrue("expected allowed apps escalation: $escalations", escalations.any { it.contains("allowed apps") })
    }

    private fun assertThrowsCrypto(expectedCode: String, block: () -> Unit) {
        try {
            block()
            fail("Expected AgentControlCryptoException($expectedCode)")
        } catch (e: AgentControlCryptoException) {
            assertEquals("Unexpected crypto error code", expectedCode, e.code)
        }
    }
}
