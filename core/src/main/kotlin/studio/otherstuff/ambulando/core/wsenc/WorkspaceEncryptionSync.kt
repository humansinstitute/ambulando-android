package studio.otherstuff.ambulando.core.wsenc

import studio.otherstuff.ambulando.core.crypto.IdentityService
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.transport.TowerClient

/**
 * Reads the workspace's encryption state with the app identity. While the identity is unlocked as [signerNpub], newly
 * published key wraps are unwrapped through its NIP-44; while locked (background read credential) keys already held on this
 * device keep working and new ones wait for the next unlock.
 */
suspend fun WorkspaceEncryption.refresh(client: TowerClient, workspaceId: String, signerNpub: String, identity: IdentityService): EncryptionState? {
    val unlocked = (identity.state() as? IdentityState.Unlocked)?.takeIf { it.npub == signerNpub }
    val nip44: (suspend (String, String, Boolean) -> String)? = if (unlocked == null) null else {
        val me = identity.publicKeyHex();
        { peer, text, decrypt -> identity.nip44(me, peer, text, decrypt) }
    }
    return refresh(client, workspaceId, signerNpub, nip44)
}
