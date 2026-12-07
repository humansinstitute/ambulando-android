package studio.otherstuff.ambulando.core.inbox

import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffAssignment

/**
 * The Chief of Staff the Inbox prepares with. There is exactly one assignment per user in a workspace, made in Settings;
 * `inbox_bindings` only mirrors it so the host can reconcile the Inbox channel. Nothing in the Inbox chooses an agent.
 *
 * @property npub null when no Chief of Staff applies.
 * @property runtimeKind `autopilot`/`cloud` when known; null means the runtime connection still has to be set up.
 * @property reconcile true when the workspace assignment is known and the binding must be brought in line with it
 *   (including an explicit unassignment). false when the assignment is unknown, so existing Inbox state is left alone.
 * @property fromWorkspaceAssignment true when [npub] came from the workspace assignment rather than the legacy binding.
 */
data class PersonalInboxChiefOfStaff(
    val npub: String?,
    val displayName: String?,
    val runtimeKind: String?,
    val reconcile: Boolean,
    val fromWorkspaceAssignment: Boolean,
) {
    val isAssigned: Boolean get() = npub != null

    companion object {
        /**
         * The workspace assignment is authoritative. When it is unknown (not loaded yet, another workspace's, cleared on
         * access loss) the binding is shown as-is and never changed, so an offline or cold start cannot unassign anything.
         * A binding that names a different agent than the workspace assignment is legacy and is reconciled to it.
         */
        fun derive(
            workspaceId: String,
            assignment: ChiefOfStaffAssignment?,
            binding: PersonalInboxBinding?,
        ): PersonalInboxChiefOfStaff {
            val known = assignment?.takeIf { it.workspaceId.equals(workspaceId, ignoreCase = true) }
            if (known == null) {
                return PersonalInboxChiefOfStaff(
                    npub = binding?.assignedCosNpub,
                    displayName = binding?.assignedCosDisplayName,
                    runtimeKind = binding?.runtimeKind,
                    reconcile = false,
                    fromWorkspaceAssignment = false,
                )
            }
            val npub = known.assignedNpub?.takeIf { known.isAssigned }
                ?: return PersonalInboxChiefOfStaff(null, null, null, reconcile = true, fromWorkspaceAssignment = true)
            val sameAgent = binding?.assignedCosNpub == npub
            return PersonalInboxChiefOfStaff(
                npub = npub,
                displayName = known.assignedDisplayName?.takeIf { it.isNotBlank() }
                    ?: binding?.assignedCosDisplayName?.takeIf { sameAgent },
                // A runtime chosen for another agent never carries over; the assignment's own Autopilot binding does.
                runtimeKind = binding?.runtimeKind?.takeIf { sameAgent } ?: if (known.runtimeBinding != null) "autopilot" else null,
                reconcile = true,
                fromWorkspaceAssignment = true,
            )
        }
    }
}
