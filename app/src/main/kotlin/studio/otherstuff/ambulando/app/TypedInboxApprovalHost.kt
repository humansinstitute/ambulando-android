package studio.otherstuff.ambulando.app

import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.store.ConnectionRecord
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.WorkspaceRecord
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

private val reviewedInboxPackage by lazy { TypedInboxPackage.bundled() }

/** What the manager may be offered: the exact reviewed update, or why there is nothing to approve. */
internal sealed interface TypedInboxUpdateOffer {
    data class Offer(val profile: TypedInboxPackage.Profile, val summary: TypedInboxReviewSummary) : TypedInboxUpdateOffer
    data class Nothing(val message: String) : TypedInboxUpdateOffer
}

/** Reads the workspace's installation (read-only) and, only when it is exactly the reviewed base, offers the update. */
internal suspend fun AppModel.typedInboxUpdateOffer(connection: ConnectionRecord, workspace: WorkspaceRecord, boundary: WorkspaceBoundary): TypedInboxUpdateOffer {
    if (WorkspaceBoundary.of(connection, workspace) != boundary || (identity.state() as? IdentityState.Unlocked)?.npub != boundary.signerNpub) return TypedInboxUpdateOffer.Nothing("Unlock your identity in this workspace first.")
    val state = TypedInboxInstaller(TowerClient(TowerOrigin(boundary.origin), coreSetupTransport(), identity), boundary.workspaceId, boundary.appNpub, reviewedInboxPackage).state()
    return when (state) {
        is TypedInboxState.NeedsApproval -> TypedInboxUpdateOffer.Offer(state.profile, reviewedInboxPackage.summary(state.profile))
        is TypedInboxState.Ready -> { refreshTypedInboxEvidence(connection, workspace, boundary); TypedInboxUpdateOffer.Nothing("The Inbox update is already approved. Refresh the Inbox.") }
        is TypedInboxState.NotInstalled -> TypedInboxUpdateOffer.Nothing("This workspace has no Ambulando app data, so there is nothing to approve.")
        is TypedInboxState.Unsupported -> TypedInboxUpdateOffer.Nothing("This workspace's app data (v${state.version}) is not one this app version can extend. Update the app first.")
        is TypedInboxState.Unavailable -> TypedInboxUpdateOffer.Nothing("Could not check this workspace right now (${state.code}). Try again.")
    }
}

/**
 * The manager's explicit approval of exactly [profile]: stage, require Tower to hold exactly the bundled digest, approve that
 * version, read the installation back and remember the approved profile for this workspace. Called only from the review dialog's
 * confirmation. Tower refuses anyone without workspace.manage.
 */
internal suspend fun AppModel.approveTypedInboxUpdate(connection: ConnectionRecord, workspace: WorkspaceRecord, boundary: WorkspaceBoundary, profile: TypedInboxPackage.Profile): TypedInboxState {
    check(WorkspaceBoundary.of(connection, workspace) == boundary && (identity.state() as? IdentityState.Unlocked)?.npub == boundary.signerNpub) { "Workspace changed" }
    val approval = TypedInboxApproval(TowerOrigin(boundary.origin), coreSetupTransport(), identity, boundary.workspaceId, boundary.appNpub, reviewedInboxPackage)
    val state = approval.approve(approval.stage(profile))
    if (state is TypedInboxState.Ready) refreshTypedInboxEvidence(connection, workspace, boundary)
    return state
}
