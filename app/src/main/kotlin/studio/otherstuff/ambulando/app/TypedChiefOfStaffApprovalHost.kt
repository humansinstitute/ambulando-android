package studio.otherstuff.ambulando.app

import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.store.ConnectionRecord
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.WorkspaceRecord
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/**
 * Reads the workspace's installation (read-only) and returns the exact reviewed Chief of Staff tables update only when the
 * installed manifest is the bundled base (Inbox version 3); null for every other state, so nothing is ever offered over an unknown base.
 */
internal suspend fun AppModel.typedChiefOfStaffTablesOffer(connection: ConnectionRecord, workspace: WorkspaceRecord, boundary: WorkspaceBoundary): TypedChiefOfStaffPackage.Profile? {
    if (!isTypedWorkspace(workspace, boundary) || WorkspaceBoundary.of(connection, workspace) != boundary || (identity.state() as? IdentityState.Unlocked)?.npub != boundary.signerNpub) return null
    val current = typedSession(boundary)
    if (!current()) return null
    val state = TypedChiefOfStaffInstaller(TowerClient(TowerOrigin(boundary.origin), coreSetupTransport(), typedSigner(boundary)).guardedBy(current), boundary.workspaceId, boundary.appNpub, chiefOfStaffTablesPackage).state()
    return (state as? TypedChiefOfStaffState.NeedsApproval)?.profile
}
