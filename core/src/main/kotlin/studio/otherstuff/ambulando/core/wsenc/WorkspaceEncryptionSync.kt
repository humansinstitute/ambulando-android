package studio.otherstuff.ambulando.core.wsenc

import studio.otherstuff.ambulando.core.crypto.IdentityService
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.transport.TowerClient

/**
 * Reads the workspace's encryption state with the app identity. While the identity is unlocked as [signerNpub], newly
 * published key wraps are unwrapped through its NIP-44; while locked (background read credential) keys already held on this
 * device keep working and new ones wait for the next unlock.
 */
suspend fun WorkspaceEncryption.refresh(client: TowerClient, workspaceId: String, signerNpub: String, identity: IdentityService, appNpub: String? = null): EncryptionState? =
    refresh(client, workspaceId, signerNpub, unlockedNip44(identity, signerNpub), appNpub)

/** The NIP-44 of [identity] while it is unlocked as [signerNpub]; null while locked or when it is a different identity. */
suspend fun unlockedNip44(identity: IdentityService, signerNpub: String): Nip44? {
    (identity.state() as? IdentityState.Unlocked)?.takeIf { it.npub == signerNpub } ?: return null
    val me = identity.publicKeyHex()
    return { peer, text, decrypt -> identity.nip44(me, peer, text, decrypt) }
}
