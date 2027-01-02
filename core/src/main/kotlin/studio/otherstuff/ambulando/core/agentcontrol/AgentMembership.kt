package studio.otherstuff.ambulando.core.agentcontrol

import studio.otherstuff.ambulando.core.nostr.NostrKeys

class AgentMembershipTarget(val current: suspend () -> Boolean)

/** Called only after verifying both slots of a fresh server snapshot. */
internal fun ControlPlaneView.pendingIdentity(a: DecryptedAgent): String? {
    val r = a.reported ?: return null
    val key = r.agentNpub ?: return null
    val device = devices.singleOrNull { it.deviceNpub == a.deviceNpub } ?: return null
    if (device.revokedAt != null || device.metaStale || device.metadata == null ||
        ownerNpub != signerNpub || a.desiredSignerNpub != ownerNpub ||
        a.state != "active" || a.desiredRev != 1L || a.resealedByNpub != null ||
        a.originSigId != null || a.desired.v != 1 || a.desired.agentId != a.agentId ||
        a.desired.desiredState != "enabled" || a.reportedStale || a.reportedRev != 1L ||
        r.v != 1 || r.agentId != a.agentId || r.pendingDesiredRev != a.desiredRev ||
        r.pendingDesiredSigId != a.desiredSigId || a.desiredSigId.length != 64 ||
        r.pendingReason != "workspace_membership_required" || r.connectionState != "stopped" ||
        r.appliedDesiredRev != 0L || r.enrolledWorkspaces.isNotEmpty() ||
        key != a.agentNpub || !NostrKeys.isValidNpub(key) || key == ownerNpub ||
        devices.any { it.deviceNpub == key } || delegates.any { it.npub == key } ||
        agents.any { it.agentId != a.agentId && it.resolvedAgentNpub == key }) return null
    return key
}
