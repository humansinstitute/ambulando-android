package studio.otherstuff.ambulando.app

import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerAPI
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.WorkspaceRecord
import studio.otherstuff.ambulando.core.transport.string
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

private val schemaInboxPackage by lazy { TypedInboxPackage.bundled() }
private const val SCHEMA_PROMPT = "ambulando.nstack-schema-prompt:"

/** What the NStack Schema screen can say about a workspace; [Core] workspaces are managed by their own setup, not by this build's chain. */
internal sealed interface NStackSchemaView {
    data class Typed(val state: NStackSchemaState) : NStackSchemaView
    data class Core(val version: Long?, val sha256: String?) : NStackSchemaView
    data class Unavailable(val code: String) : NStackSchemaView
}

internal fun AppModel.typedSigner(boundary: WorkspaceBoundary): EventSigner {
    val key = requireNotNull(NostrKeys.publicKeyHex(boundary.signerNpub))
    return EventSigner { identity.signUnlockedFor(key, it) }
}

internal fun TowerAPI.forTypedSession(signer: EventSigner, current: suspend () -> Boolean) =
    TowerAPI(TowerClient(client.origin, client.transport, signer).guardedBy(current), transfers)

internal fun AppModel.typedSession(boundary: WorkspaceBoundary): suspend () -> Boolean {
    val generation = wikiContextEpoch
    val runtime = active
    return {
        val signer = (identity.state() as? IdentityState.Unlocked)?.npub
        runtime != null && runtime === active && generation == wikiContextEpoch &&
            runtime.boundary == boundary && activeBoundaryId == boundary.id &&
            !runtime.workspace.accessRemoved && signer == boundary.signerNpub &&
            WorkspaceBoundary.of(runtime.connection, runtime.workspace) == boundary
    }
}

private suspend fun AppModel.bound(connection: ConnectionRecord, workspace: WorkspaceRecord, boundary: WorkspaceBoundary) =
    WorkspaceBoundary.of(connection, workspace) == boundary && (identity.state() as? IdentityState.Unlocked)?.npub == boundary.signerNpub

/** Read-only: the installation as NStack reports it, related to the reviewed chain bundled in this build. Never stages or approves. */
internal suspend fun AppModel.nstackSchemaView(connection: ConnectionRecord, workspace: WorkspaceRecord, boundary: WorkspaceBoundary): NStackSchemaView {
    if (!bound(connection, workspace, boundary)) return NStackSchemaView.Unavailable("identity_locked")
    if (!isTypedWorkspace(workspace, boundary)) {
        val mode = verifiedCoreMode(catalog, boundary)
        return NStackSchemaView.Core(studio.otherstuff.ambulando.core.transport.flexibleLong(mode?.get("manifest_version")), mode?.string("manifest_sha256"))
    }
    val reader = NStackSchemaReader(TowerClient(TowerOrigin(boundary.origin), coreSetupTransport(), typedSigner(boundary)), boundary.workspaceId, boundary.appNpub, schemaInboxPackage, chiefOfStaffTablesPackage)
    return NStackSchemaView.Typed(try { reader.read() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { NStackSchemaState.Unavailable(e::class.simpleName ?: "error") })
}

/**
 * The single approval path for every pending schema: re-reads the installation, stages over the exact installed base, checks the
 * checksum, approves and reads back (see [NStackSchemaApproval]). Called only from the explicit Approve confirmation. After an
 * Inbox update the Inbox's own evidence is refreshed and its queued captures are drained.
 */
internal suspend fun AppModel.approveNStackSchema(connection: ConnectionRecord, workspace: WorkspaceRecord, boundary: WorkspaceBoundary, review: NStackSchemaReview): NStackSchemaState {
    check(bound(connection, workspace, boundary) && isTypedWorkspace(workspace, boundary)) { "Workspace changed" }
    val current = typedSession(boundary)
    val state = NStackSchemaApproval(TowerOrigin(boundary.origin), coreSetupTransport(), typedSigner(boundary), boundary.workspaceId, boundary.appNpub, schemaInboxPackage, chiefOfStaffTablesPackage) {
        ((review.kind != NStackSchemaKind.APPROVALS && review.kind != NStackSchemaKind.QUICK_DATA) || workspace.ownerNpub == boundary.signerNpub) &&
            current() && bound(connection, workspace, boundary) && isTypedWorkspace(workspace, boundary)
    }.approve(review)
    // Both manifests contain the Inbox tables, so the Inbox evidence is valid after either update.
    refreshTypedInboxEvidence(connection, workspace, boundary)
    entries.firstOrNull { it.id == boundary.id }?.let { kickTypedInboxDrain(it) }
    return state
}

/** Whether the load pop-up should appear for [pendingSha256] now (not snoozed); local state only. */
internal suspend fun AppModel.schemaPromptDue(boundary: WorkspaceBoundary, pendingSha256: String): Boolean =
    NStackSchemaPrompt.shouldPrompt(catalog.reader.state(SCHEMA_PROMPT + boundary.id), pendingSha256, System.currentTimeMillis())

internal suspend fun AppModel.snoozeSchemaPrompt(boundary: WorkspaceBoundary, pendingSha256: String, forMs: Long) =
    catalog.writer.setState(SCHEMA_PROMPT + boundary.id, NStackSchemaPrompt.snooze(pendingSha256, System.currentTimeMillis(), forMs))
