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
    val state = TypedChiefOfStaffInstaller(TowerClient(TowerOrigin(boundary.origin), coreSetupTransport(), identity), boundary.workspaceId, boundary.appNpub, chiefOfStaffTablesPackage).state()
    return (state as? TypedChiefOfStaffState.NeedsApproval)?.profile
}

/**
 * The owner's explicit approval of exactly [profile]: verify the installed base, stage, require Tower to hold exactly the bundled
 * digest, approve that version and read the installation back. Called only from the review dialog's confirmation. Tower refuses
 * anyone without workspace.manage.
 */
internal suspend fun AppModel.approveTypedChiefOfStaffTables(connection: ConnectionRecord, workspace: WorkspaceRecord, boundary: WorkspaceBoundary, profile: TypedChiefOfStaffPackage.Profile): TypedChiefOfStaffState {
    check(WorkspaceBoundary.of(connection, workspace) == boundary && (identity.state() as? IdentityState.Unlocked)?.npub == boundary.signerNpub && isTypedWorkspace(workspace, boundary)) { "Workspace changed" }
    val approval = TypedChiefOfStaffApproval(TowerOrigin(boundary.origin), coreSetupTransport(), identity, boundary.workspaceId, boundary.appNpub, chiefOfStaffTablesPackage)
    val state = approval.approve(approval.stage(profile))
    // The approved manifest contains the Inbox tables, so the Inbox's own evidence stays valid.
    refreshTypedInboxEvidence(connection, workspace, boundary)
    return state
}
