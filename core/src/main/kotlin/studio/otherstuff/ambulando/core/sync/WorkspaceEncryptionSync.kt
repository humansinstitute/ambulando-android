package studio.otherstuff.ambulando.core.sync

import kotlinx.coroutines.CancellationException
import studio.otherstuff.ambulando.core.chat.catchUpChannel
import studio.otherstuff.ambulando.core.store.ConnectionRecord
import studio.otherstuff.ambulando.core.store.channels
import studio.otherstuff.ambulando.core.transport.WorkspaceRecord
import studio.otherstuff.ambulando.core.wsenc.EncryptionState
import studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption
import studio.otherstuff.ambulando.core.wsenc.refresh

/** Poll spacing while an encrypted workspace has no usable key for its current epoch yet (a key holder has not published it). */
internal const val KEY_WAIT_POLL_MILLIS = 20_000L

private fun wsencKey(workspaceId: String) = "wsenc:$workspaceId"

/**
 * Learns whether [workspace] is sync-encrypted (marking it, durably, so every later write is guarded) and installs the keys
 * wrapped to this identity. Runs when the workspace is discovered, before any of its content is read or written. When new
 * keys arrive, channels are re-read so content that was waiting becomes readable; while the current epoch's key is still
 * missing, the state is polled again later. Never throws for a plaintext workspace or an unreachable state route.
 */
suspend fun WorkspaceSync.learnEncryption(connection: ConnectionRecord, workspace: WorkspaceRecord): EncryptionState? {
    val state = try {
        WorkspaceEncryption.refresh(api(connection).client, workspace.id, connection.signerNpub, identity, workspace.appNpub)
    } catch (e: CancellationException) { throw e } catch (e: Exception) { null } ?: return null
    if (!state.enabled) return state
    if (state.installed.isNotEmpty()) {
        for (channel in store.reader.channels(workspace.id)) catchUpChannel(connection, workspace, channel.id, SyncPriority.BACKGROUND, force = true)
    }
    if (state.waiting) waitForWorkspaceKey(connection, workspace)
    else publishMissingKeys(connection, workspace)
    return state
}

/** Keeps polling the encryption state until the current epoch's key is held. Idempotent per workspace. */
suspend fun WorkspaceSync.waitForWorkspaceKey(connection: ConnectionRecord, workspace: WorkspaceRecord) {
    engine.enqueueRead(wsencKey(workspace.id), SyncPriority.BACKGROUND, force = false, delayMillis = KEY_WAIT_POLL_MILLIS) {
        identity.requireReader(connection.signerNpub)
        learnEncryption(connection, workspace)
    }
}

/**
 * A key holder gives every member and agent that has no wrap yet its wraps (protocol 4.3), so an added person or agent starts reading without
 * anyone doing anything. Needs the unlocked identity and the keys; a refusal (no invite permission) or a failure changes nothing and is retried on
 * the next discovery. Never throws.
 */
suspend fun WorkspaceSync.publishMissingKeys(connection: ConnectionRecord, workspace: WorkspaceRecord) {
    val nip44 = studio.otherstuff.ambulando.core.wsenc.unlockedNip44(identity, connection.signerNpub) ?: return
    try {
        studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryptionAdmin.publishMissing(api(connection).client, workspace.id, connection.signerNpub, nip44)
    } catch (e: CancellationException) { throw e } catch (e: Exception) { /* not a holder with permission, or offline: try again on the next discovery */ }
}
