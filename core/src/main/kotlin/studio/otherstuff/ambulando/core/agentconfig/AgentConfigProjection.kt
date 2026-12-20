package studio.otherstuff.ambulando.core.agentconfig

/** Who wrote an edition, as far as authority goes. */
enum class AgentEditor { OWNER, DELEGATE }

/**
 * Port of the storage 7 reference rules (`sol src/app-data/agents-contract.js`). Every rule uses only rows in the
 * workspace owner's scope (`owner_id` = owner actor). The owner is always an editor; anyone else only through a live
 * `agent_grants` row the owner created with `can_read` and `can_write` (`ownerDelegates`). Instructors, roles and
 * channel grants never qualify.
 */
class AgentAuthority(
    val ownerActorId: String?,
    grants: List<AgentGrant>,
    private val selfActorId: String? = null,
    private val selfIsDelegate: Boolean = false,
    /** Current workspace member actor ids (required). A grant to a former member never counts; unknown members (null) means no delegates, fail closed. */
    memberActorIds: Set<String>?,
) {
    val delegates: Set<String> = (grants.filter { ownerActorId != null && it.createdByActorId == ownerActorId && it.canRead && it.canWrite && it.granteeActorId != ownerActorId }
        .map { it.granteeActorId } + listOfNotNull(selfActorId.takeIf { selfIsDelegate && it != ownerActorId }))
        .filter { memberActorIds != null && it in memberActorIds }.toSet()

    fun isOwner(actorId: String?) = actorId != null && actorId == ownerActorId
    fun isDelegate(actorId: String?) = actorId != null && actorId in delegates
    fun of(actorId: String?): AgentEditor? = when {
        isOwner(actorId) -> AgentEditor.OWNER
        isDelegate(actorId) -> AgentEditor.DELEGATE
        else -> null
    }
    fun inScope(ownerId: String?) = ownerId != null && ownerId == ownerActorId
    /** A delegate's device can't read other grants (owner-only), so it can't judge a peer delegate's edits itself. */
    val seesGrants: Boolean get() = !selfIsDelegate
}

/** An edition saved on this device and not yet confirmed by NStack. */
data class PendingAgentEdition(
    val edition: AgentEdition,
    val mutationId: String,
    val state: PendingState,
    val code: String? = null,
    /** Earlier saves this one replaced while one of them was on the wire; if one lands after all, this is rebased onto it. */
    val replaces: List<String> = emptyList(),
) {
    enum class PendingState {
        QUEUED,
        /** Not sent because the machine or model isn't available now. Rechecked on every sync; never sent wider. */
        HELD,
        /** Refused for good (authority, conflict, widening or NStack); kept for the person to change or discard. */
        FAILED,
    }
}

/** The result of `requestedEdition` for one agent. */
data class AgentChain(
    /** Head of the path when a root (create, adopt or promote) is on it: what the machine should run. */
    val requested: AgentEdition?,
    val root: AgentEdition?,
    /** Last edition on the path from the root that was applied or written by the owner: the reference for widening. */
    val baseline: AgentEdition?,
    val path: List<AgentEdition>,
    /** Children of the path whose author is not authorised now (for example a revoked delegate's pending edit). */
    val rejected: List<AgentEdition>,
    /** Every other row: wrong revision, base, kind, binding or home; never reserves anything. */
    val ignored: List<AgentEdition>,
    /** Authorised children that lost to a sibling (stale siblings): shown as superseded, never applied or retried. */
    val conflicts: List<AgentConflict> = emptyList(),
) {
    val head: AgentEdition? get() = path.lastOrNull()
}

/** `conflicts` entry: [edition] lost to [winnerId] on the same base. */
data class AgentConflict(val edition: AgentEdition, val winnerId: String) {
    val id get() = edition.id
    val baseEditionId get() = edition.baseEditionId
}

/** Everything the Agents screen shows for one agent. */
data class RemoteAgent(
    val agentId: String,
    val chain: AgentChain,
    val requestedBy: AgentEditor?,
    /** Newest owner-written status (`currentStatus`). */
    val status: AgentStatus?,
    val pending: PendingAgentEdition?,
) {
    val root get() = chain.root
    val requested get() = chain.requested
    val head get() = chain.head
    /** The latest backup when this workspace only holds a passive copy. */
    val backup: AgentEdition? get() = chain.head?.takeIf { it.kind == AgentEditionKind.BACKUP }
    val current: AgentEdition? get() = pending?.edition ?: requested ?: backup
    val machineBindingId: String? get() = (root ?: pending?.edition ?: backup)?.machineBindingId
    val name: String get() = current?.settings?.name ?: ""
    val agentNpub: String? get() = status?.agentNpub
    val isBackupOnly: Boolean get() = root == null && backup != null && pending == null

    fun applied(): AgentEdition? = status?.appliedEditionId?.let { id -> chain.path.firstOrNull { it.id == id } }

    /** The next save's revision: one above the head of the valid path. Rows off the path never move it. */
    val nextRevisionNo: Int get() {
        val head = chain.head ?: return 1
        if (head.revisionNo == Int.MAX_VALUE) throw AgentConfigException("revision_exhausted")
        return head.revisionNo + 1
    }

    /** "Requested revision N · Applied revision M · state", as agreed for every client. */
    fun statusLine(): String {
        val requested = chain.requested
        val requestedNo = pending?.edition?.revisionNo ?: requested?.revisionNo
        val applied = status?.appliedRevisionNo?.let { "Applied revision $it" } ?: "Not applied yet"
        val state = when {
            pending?.state == PendingAgentEdition.PendingState.FAILED -> "Not saved: ${reasonLabel(pending.code ?: "")}"
            pending?.state == PendingAgentEdition.PendingState.HELD -> "Not sent: ${reasonLabel(pending.code ?: "")}"
            pending != null -> "Saved here, not sent"
            requested == null && backup != null -> "Backup of an agent based in another workspace"
            requested == null -> "No authorised definition"
            status == null -> "Waiting for the machine"
            status.appliedEditionId == requested.id -> status.state.label
            status.requestedEditionId != requested.id -> "Pending"
            status.state == AgentApplyState.BLOCKED -> "Blocked: ${reasonLabel(status.reason)}"
            else -> status.state.label
        }
        return (requestedNo?.let { "Requested revision $it · " } ?: "") + "$applied · $state"
    }

    companion object {
        fun reasonLabel(code: String): String = when (code) {
            "owner_approval_required" -> "the owner must approve wider access"
            "harness_unavailable" -> "the harness isn't installed on the machine"
            "model_unavailable" -> "the model isn't available on the machine"
            "template_unsupported" -> "the machine needs an update for this agent template"
            "binding_changed" -> "the machine can't be changed"
            "binding_not_offered" -> "the owner hasn't offered that machine"
            "agent_not_on_machine" -> "the agent isn't on that machine"
            "unauthorised", "not_authorised" -> "you can't edit these agents"
            "owner_only", "owner_required" -> "only the workspace owner can do this"
            "machine_unknown" -> "the machine isn't in this workspace"
            "machine_revoked" -> "the machine was removed"
            "not_member" -> "you're not a member of this workspace"
            "conflict" -> "someone else changed it first; open it again"
            "revision_exhausted" -> "no further revisions are possible"
            "unknown_local_agent" -> "the machine doesn't host that agent"
            "" -> "no reason given"
            else -> code
        }
    }
}

object AgentConfigProjection {
    private fun newestFirst(a: String?, aId: String, b: String?, bId: String) = (b ?: "").compareTo(a ?: "").takeIf { it != 0 } ?: bId.compareTo(aId)

    /** `currentStatus`: the newest owner-written, owner-scoped status of one agent. */
    fun currentStatus(rows: List<AgentStatus>, authority: AgentAuthority, agentId: String): AgentStatus? =
        rows.filter { authority.inScope(it.ownerId) && authority.isOwner(it.createdByActorId) && it.agentId == agentId }
            .sortedWith { a, b -> newestFirst(a.createdAt, a.id, b.createdAt, b.id) }.firstOrNull()

    /** `offeredBindings`: the owner's newest live offer per binding, where it is offered. */
    fun offeredBindings(offers: List<AgentMachineOffer>, authority: AgentAuthority): Map<String, AgentMachineOffer> =
        offers.filter { authority.inScope(it.ownerId) && authority.isOwner(it.createdByActorId) }
            .sortedWith { a, b -> newestFirst(a.createdAt, a.id, b.createdAt, b.id) }
            .distinctBy { it.bindingId }.filter { it.offered }.associateBy { it.bindingId }

    /**
     * `requestedEdition`. Nothing is reserved: an edition's revision is its base's + 1 (1 with no base), so huge or
     * future numbers block nothing. From no base, repeatedly take the best child of the head: the applied path first
     * (never rolled back when a delegation is revoked), then a root over a backup, then owner over delegate, then the
     * earliest server time and id. A child counts only when it is on the applied path or its author is authorised now
     * (adopt and promote: owner only).
     *
     * A delegate's device can't read peer grants, so it doesn't judge a peer's edits itself: it also trusts the path to
     * [reportedEditionId], the requested edition the owner session reported in its status, and leaves later edits by
     * authors it can't place unjudged (`ignored`, never `rejected`). Its own next save then steps from that head.
     */
    fun requestedEdition(editions: List<AgentEdition>, authority: AgentAuthority, agentId: String, appliedEditionId: String?,
                         reportedEditionId: String? = null): AgentChain {
        val scoped = editions.filter { authority.inScope(it.ownerId) && it.agentId == agentId }
        val byId = scoped.associateBy { it.id }
        fun ancestors(id: String?): Set<String> {
            val out = linkedSetOf<String>(); var e = id?.let { byId[it] }
            while (e != null && out.add(e.id)) e = e.baseEditionId?.let { byId[it] }
            return out
        }
        val trusted = ancestors(appliedEditionId)
        val reported = if (authority.seesGrants) emptySet() else ancestors(reportedEditionId)
        fun who(e: AgentEdition) = authority.of(e.createdByActorId)
        fun unplaced(e: AgentEdition) = !authority.seesGrants && who(e) == null
        fun allowed(e: AgentEdition): Boolean {
            if (e.id in trusted || e.id in reported) return true
            val w = who(e)
            return w == AgentEditor.OWNER || w == AgentEditor.DELEGATE && e.kind != AgentEditionKind.ADOPT && e.kind != AgentEditionKind.PROMOTE
        }
        fun follows(head: AgentEdition?, root: AgentEdition?, e: AgentEdition): Boolean {
            if (e.revisionNo.toLong() != (head?.revisionNo?.toLong() ?: 0L) + 1L) return false
            if (head == null) return e.kind.isRoot || e.kind == AgentEditionKind.BACKUP
            if (head.kind == AgentEditionKind.BACKUP) return e.kind == AgentEditionKind.BACKUP || e.kind == AgentEditionKind.PROMOTE
            return e.kind == AgentEditionKind.EDIT && root != null && e.machineBindingId == root.machineBindingId && e.homeWorkspaceId == root.homeWorkspaceId
        }
        val better = compareBy<AgentEdition>({ if (it.id in trusted) 0 else if (it.id in reported) 1 else 2 }, { if (it.kind == AgentEditionKind.BACKUP) 1 else 0 },
            { if (who(it) == AgentEditor.OWNER) 0 else 1 }, { it.createdAt ?: "" }, { it.id })
        val rejected = linkedSetOf<String>()
        val conflicts = mutableListOf<AgentConflict>()
        val path = mutableListOf<AgentEdition>()
        var head: AgentEdition? = null
        var root: AgentEdition? = null
        while (true) {
            val h = head
            val children = scoped.filter { it.baseEditionId == h?.id && it !in path && follows(h, root, it) }
            children.filter { !allowed(it) && !unplaced(it) }.forEach { rejected += it.id }
            val ranked = children.filter { allowed(it) }.sortedWith(better)
            val next = ranked.firstOrNull() ?: break
            ranked.drop(1).forEach { conflicts += AgentConflict(it, next.id) }
            path += next
            head = next
            if (next.kind.isRoot) root = next
        }
        val requested = if (root != null) path.last() else null
        val fromRoot = root?.let { path.subList(path.indexOf(it), path.size) }.orEmpty()
        val baseline = fromRoot.lastOrNull { it.id in trusted || who(it) == AgentEditor.OWNER }
        val onPath = path.map { it.id }.toSet()
        val lost = conflicts.map { it.id }.toSet()
        return AgentChain(requested, root, baseline, path.toList(), scoped.filter { it.id in rejected },
            scoped.filter { it.id !in onPath && it.id !in rejected && it.id !in lost }, conflicts.toList())
    }

    /** One entry per agent in the owner's scope, plus this device's unsent saves. */
    fun project(editions: List<AgentEdition>, statuses: List<AgentStatus>, authority: AgentAuthority, pending: List<PendingAgentEdition> = emptyList()): List<RemoteAgent> {
        val confirmed = editions.map { it.id }.toSet()
        val local = pending.filter { it.edition.id !in confirmed }
        val agents = (editions.filter { authority.inScope(it.ownerId) }.map { it.agentId } + local.map { it.edition.agentId }).toSortedSet()
        return agents.map { agent ->
            val status = currentStatus(statuses, authority, agent)
            val chain = requestedEdition(editions, authority, agent, status?.appliedEditionId, status?.requestedEditionId)
            val mine = local.filter { it.edition.agentId == agent }.maxByOrNull { it.edition.revisionNo }
            RemoteAgent(agent, chain, chain.requested?.let { if (authority.isOwner(it.createdByActorId)) AgentEditor.OWNER else AgentEditor.DELEGATE }, status, mine)
        }.filter { it.chain.path.isNotEmpty() || it.pending != null }
    }
}
