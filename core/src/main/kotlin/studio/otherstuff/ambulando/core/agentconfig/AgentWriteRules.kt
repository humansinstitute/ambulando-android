package studio.otherstuff.ambulando.core.agentconfig

/** `modelUsable` / `modelChoices` over the machine's harness-qualified IDs. Nothing is invented or substituted. */
object AgentModels {
    /** An explicit model is usable only if `<harness>/<model>` is reported; the CLI default (`""`) only if `<harness>` is. */
    fun usable(reported: List<String>?, harness: AgentHarness, modelId: String): Boolean =
        reported.orEmpty().contains(if (modelId.isEmpty()) harness.wire else "${harness.wire}/$modelId")

    /** Choices for a selector: `model_id` to label, with `""` labelled "default" for a default-only CLI. */
    fun choices(reported: List<String>?, harness: AgentHarness): List<Pair<String, String>> = reported.orEmpty().mapNotNull { entry ->
        when {
            entry == harness.wire -> "" to "default"
            entry.startsWith(harness.wire + "/") -> entry.substring(harness.wire.length + 1).let { it to it }
            else -> null
        }
    }
}

/** A workspace member as needed to map actors to npubs. */
data class AgentMember(val actorId: String, val npub: String, val isAgent: Boolean, val name: String)

/**
 * The checks every edition must pass on this device before it is sent or retried, recomputed from freshly read rows.
 * They narrow, never widen, what NStack (owner-or-grant policy) and the owner session on the machine enforce again.
 */
object AgentWriteRules {
    /** Codes that end a queued save: it is rejected and kept only for the person to change or discard. Others hold it. */
    val REJECTED = setOf("not_authorised", "not_member", "owner_only", "owner_approval_required", "conflict", "binding_changed",
        "agent_not_on_machine", "revision_exhausted", "invalid_backup")

    fun check(
        edition: AgentEdition,
        view: RemoteAgent?,
        signerNpub: String,
        ownerNpub: String?,
        authority: AgentAuthority,
        members: List<AgentMember>,
        machines: List<AgentMachine>,
        offers: Map<String, AgentMachineOffer>,
    ): String? {
        val member = members.singleOrNull { it.npub == signerNpub } ?: return "not_member"
        val signer = member.actorId
        val editor = when {
            !member.isAgent && authority.isOwner(signer) && signerNpub == ownerNpub -> AgentEditor.OWNER
            member.isAgent && authority.isDelegate(signer) -> AgentEditor.DELEGATE
            else -> return "not_authorised"
        }
        if (!authority.inScope(edition.ownerId)) return "not_authorised"
        if (edition.kind == AgentEditionKind.ADOPT) return "owner_only"            // owner session on the machine only
        if (edition.kind == AgentEditionKind.PROMOTE && editor != AgentEditor.OWNER) return "owner_only"
        // Every save steps from the head of the valid path: one revision up, naming it as base.
        val head = view?.head
        if (edition.baseEditionId != head?.id || edition.revisionNo.toLong() != (head?.revisionNo?.toLong() ?: 0L) + 1L) return "conflict"
        val machineFor: (String) -> AgentMachine? = { b ->
            if (editor == AgentEditor.OWNER) machines.firstOrNull { it.bindingId == b }
            else offers[b]?.let { AgentMachine(it.bindingId, it.label, "", false, it.modelIds, it.modelsReportedAt, true) }
        }
        when (edition.kind) {
            AgentEditionKind.CREATE -> if (head != null) return "conflict"
            AgentEditionKind.EDIT -> {
                val root = view?.root ?: return "agent_not_on_machine"
                if (head?.kind == AgentEditionKind.BACKUP) return "agent_not_on_machine"
                if (edition.machineBindingId != root.machineBindingId || edition.homeWorkspaceId != root.homeWorkspaceId) return "binding_changed"
            }
            AgentEditionKind.BACKUP -> return if (head == null || head.kind == AgentEditionKind.BACKUP) null else "invalid_backup"
            AgentEditionKind.PROMOTE -> {
                if (head != null && head.kind != AgentEditionKind.BACKUP) return "conflict"
                val m = machineFor(edition.machineBindingId) ?: return "machine_unknown"
                return if (m.revoked) "machine_revoked" else null
            }
            AgentEditionKind.ADOPT -> return "owner_only"
        }
        val machine = machineFor(edition.machineBindingId)
        if (machine == null && editor == AgentEditor.OWNER) return "machine_unknown"
        if (machine == null && edition.kind == AgentEditionKind.CREATE) return "binding_not_offered"
        if (machine?.revoked == true) return "machine_revoked"
        val base = head?.settings
        val modelChanged = base == null || base.harness != edition.settings.harness || base.modelId != edition.settings.modelId
        if (modelChanged && !AgentModels.usable(machine?.modelIds, edition.settings.harness, edition.settings.modelId)) return "model_unavailable"
        // A delegate's edit never widens folders, internet or instructors beyond what the owner applied or wrote. A create
        // always needs the local owner's approval on the machine, which shows the requested access.
        if (editor != AgentEditor.OWNER) {
            val baseline = view?.chain?.baseline
            if (edition.kind == AgentEditionKind.EDIT && (baseline == null || edition.settings.widens(baseline.settings).isNotEmpty())) return "owner_approval_required"
        }
        return null
    }
}
