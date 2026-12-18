package studio.otherstuff.ambulando.core.wsenc

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrEvent
import studio.otherstuff.ambulando.core.nostr.NostrEventTemplate
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.nostr.Hex

/**
 * Confidential out-of-band invitations, mirroring NStack's reference `deriveSyncInviteKeys` / `signSyncInviteProof`.
 * The 32-byte secret is generated and shared by clients and never sent to NStack. Two independent key pairs derive from
 * it with HMAC-SHA256: a wrap pair (workspace keys are NIP-44 wrapped to its public key) and a proof pair whose
 * signature proves the redeemer holds the secret. Neither is an account or workspace signer.
 */
class SyncInviteKeys internal constructor(val wrapSecret: ByteArray, val wrapPubkey: String, val proofSecret: ByteArray, val proofPubkey: String) {
    fun wipe() { wrapSecret.fill(0); proofSecret.fill(0) }
}

object WorkspaceInvite {
    const val PROOF_KIND = 33361
    const val PROOF_PROTOCOL = "nstack-sync-v1-invite"
    private val UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    fun newSecret(): ByteArray = WorkspaceCipher.newKey()

    fun derive(secret: ByteArray, workspaceId: String, inviteId: String): SyncInviteKeys {
        if (secret.size != 32) throw WorkspaceEncryptionException.Invalid("invite secret must be 32 bytes")
        if (!UUID.matches(workspaceId) || !UUID.matches(inviteId)) throw WorkspaceEncryptionException.Invalid("workspace and invite ids must be lowercase UUIDs")
        fun derive(label: String): ByteArray = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(secret, "HmacSHA256"))
            doFinal("nstack-sync-v1-invite-$label\n$workspaceId\n$inviteId".toByteArray(Charsets.UTF_8))
        }
        val wrap = derive("wrap"); val proof = derive("proof")
        return SyncInviteKeys(wrap, NostrKeys.publicKeyHex(wrap), proof, NostrKeys.publicKeyHex(proof))
    }

    /** The redemption proof event, signed by the invite's proof key and bound to exactly this actor. */
    suspend fun proof(keys: SyncInviteKeys, workspaceId: String, inviteId: String, actorNpub: String, createdAt: Long = System.currentTimeMillis() / 1000): NostrEvent =
        EventSigner { NostrKeys.sign(it, keys.proofSecret) }.sign(NostrEventTemplate(
            kind = PROOF_KIND,
            tags = listOf(listOf("protocol", PROOF_PROTOCOL), listOf("workspace_id", workspaceId), listOf("invite_id", inviteId), listOf("actor_npub", actorNpub)),
            content = "", createdAt = createdAt,
        ))

    /**
     * Opens one wrap returned by `POST .../invites/:id/redeem` with the invite's wrap secret and the returned `wrapper_npub`
     * (as hex). The caller then publishes its own wrap of the key with its normal identity (protocol 4.10 step 5).
     */
    suspend fun unwrap(keys: SyncInviteKeys, wrapperHex: String, workspaceId: String, epoch: Long, wrapped: String): ByteArray =
        WorkspaceKeyWrap { peer, text, _ -> studio.otherstuff.ambulando.core.crypto.Nip44Self.decrypt(keys.wrapSecret, text, Hex.decode(peer) ?: throw WorkspaceEncryptionException.Invalid("bad peer key")) }
            .unwrap(wrapperHex, workspaceId, epoch, wrapped)
}
