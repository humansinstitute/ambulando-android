package studio.otherstuff.ambulando.core.inbox

import studio.otherstuff.ambulando.core.transport.MemberRecord

/** Only the verified personal preference can choose a recipient. The Inbox binding supplies runtime metadata. */
data class PersonalInboxChiefOfStaff(
    val npub: String?,
    val displayName: String?,
    val runtimeKind: String?,
    val reconcile: Boolean,
    val fromWorkspaceAssignment: Boolean,
) {
    val isAssigned: Boolean get() = npub != null

    companion object {
        fun derive(workspaceId: String, agent: MemberRecord?, binding: PersonalInboxBinding?): PersonalInboxChiefOfStaff {
            val chosen = agent?.takeIf { it.isAgent && it.workspaceId == workspaceId }
            val runtime = binding?.takeIf {
                chosen != null && it.workspaceId == workspaceId && it.assignedCosNpub == chosen.npub &&
                    it.assignedCosActorId == chosen.actorId
            }?.runtimeKind
            return PersonalInboxChiefOfStaff(chosen?.npub, chosen?.label, runtime, reconcile = false, fromWorkspaceAssignment = false)
        }
    }
}
