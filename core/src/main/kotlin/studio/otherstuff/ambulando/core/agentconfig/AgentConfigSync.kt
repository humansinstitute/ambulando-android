package studio.otherstuff.ambulando.core.agentconfig

import kotlinx.serialization.json.JsonObject
import studio.otherstuff.ambulando.core.appdata.TypedWrite
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.sync.SyncPriority
import studio.otherstuff.ambulando.core.sync.SyncScheduler
import java.time.Instant
import java.util.UUID

class AgentConfigRetryException(val code: String?) : Exception("agent config retry ${code ?: ""}".trim(), null, false, false)

/**
 * Local-first editor operations and the background job for one workspace boundary. Saves commit to SQLite first and
 * return; the keyed job `agents:config:<boundary>` re-reads authority and rows, checks every queued edition again with
 * [AgentWriteRules], sends what still passes in revision order, rejects what lost authority or was overtaken, and holds
 * what waits on a machine or model. Compose observes only the stored snapshot.
 */
class AgentConfigSync(
    private val store: LocalStore,
    private val scheduler: SyncScheduler,
    private val boundaryId: String,
    workspaceId: String,
    val key: String,
    /** The account signer of this boundary; editions are authored as this identity only. */
    private val signerNpub: String,
    private val network: suspend () -> AgentConfigRemote,
    private val now: () -> Instant = Instant::now,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    val workspaceId = workspaceId.lowercase()
    val jobKey get() = "agents:config:$boundaryId"

    suspend fun snapshot() = AgentConfigStore.load(store, key)

    fun refresh(priority: SyncPriority = SyncPriority.BACKGROUND, force: Boolean = false) =
        scheduler.post(jobKey, priority, force) { run() }

    private suspend fun owner(): String = snapshot().ownerActorId ?: throw AgentConfigException("not_member")

    /** A new agent: revision 1, kind create, a fresh agent id that every retry resumes. Initial membership needs the machine owner. */
    suspend fun create(settings: AgentSettings, machine: AgentMachine): AgentEdition {
        settings.validate()
        val edition = AgentEdition(newId(), owner(), newId(), 1, AgentEditionKind.CREATE, null, workspaceId, machine.bindingId, settings, null, null)
        return queue(edition)
    }

    /** The next complete snapshot for [agent], one above the head of its valid path. An unsent save is replaced in place. */
    suspend fun edit(agent: RemoteAgent, settings: AgentSettings): AgentEdition {
        settings.validate()
        val unsentPending = agent.pending?.takeIf { it.state != PendingAgentEdition.PendingState.FAILED }
            ?.takeIf { it.edition.kind == AgentEditionKind.CREATE || it.edition.kind == AgentEditionKind.EDIT }
        val unsent = unsentPending?.edition
        // The replaced save may already be on the wire; remember it so a late landing rebases this one rather than losing it.
        val replaces = unsentPending?.let { it.replaces + it.edition.id }.orEmpty()
        val edition = if (unsent != null) unsent.copy(id = newId(), settings = settings) else {
            val root = agent.root ?: throw AgentConfigException("agent_not_on_machine")
            val head = agent.head ?: throw AgentConfigException("agent_not_on_machine")
            AgentEdition(newId(), owner(), agent.agentId, agent.nextRevisionNo, AgentEditionKind.EDIT, head.id, root.homeWorkspaceId,
                root.machineBindingId, settings, null, null)
        }
        return queue(edition, replaces)
    }

    /**
     * Owner only: makes this workspace the home of an agent held here as a backup, as the next revision based on the
     * latest backup, on the machine's binding in this workspace. The machine previews it to its local owner first.
     */
    suspend fun promote(agent: RemoteAgent, machine: AgentMachine): AgentEdition {
        val backup = agent.backup ?: throw AgentConfigException("agent_not_on_machine")
        val edition = AgentEdition(newId(), owner(), agent.agentId, agent.nextRevisionNo, AgentEditionKind.PROMOTE, backup.id, workspaceId,
            machine.bindingId, backup.settings, null, null)
        return queue(edition)
    }

    /**
     * The owner or a delegate here: a passive copy of [source] (the applied, else requested, edition of an agent based in
     * another workspace) under this workspace's owner. A refresh is the next revision based on the previous backup.
     */
    suspend fun backup(source: AgentEdition): AgentEdition {
        if (source.homeWorkspaceId == workspaceId || source.kind == AgentEditionKind.BACKUP) throw AgentConfigException("invalid_backup")
        val view = snapshot().agents().firstOrNull { it.agentId == source.agentId }
        val edition = AgentEdition(newId(), owner(), source.agentId, view?.nextRevisionNo ?: 1, AgentEditionKind.BACKUP, view?.head?.id,
            source.homeWorkspaceId, source.machineBindingId, source.settings, null, null)
        return queue(edition)
    }

    suspend fun discard(agent: RemoteAgent) = AgentConfigStore.discard(store, workspaceId, key, agent.agentId)

    private fun AgentConfigSnapshot.check(e: AgentEdition): String? {
        val view = agents().firstOrNull { it.agentId == e.agentId }?.copy(pending = null)
        return AgentWriteRules.check(e, view, signerNpub, ownerNpub, authority, members, machines, offered)
    }

    /** Checks against the last read rows so a refusal shows at once, then queues durably and schedules the send. */
    private suspend fun queue(edition: AgentEdition, replaces: List<String> = emptyList()): AgentEdition {
        snapshot().check(edition)?.let { throw AgentConfigException(it) }
        AgentConfigStore.enqueue(store, workspaceId, key, edition, newId(), replaces)
        refresh(SyncPriority.USER)
        return edition
    }

    /** Owner only, online: an explicit read-and-write grant for one member. NStack lets only the grantor create or see it. */
    suspend fun grant(granteeActorId: String): TypedWrite {
        val id = newId()
        val r = scheduler.perform("agents:config-grant:$boundaryId") {
            val remote = network()
            val rows = remote.fetch()
            when {
                rows.ownerActorId == null || rows.selfActorId != rows.ownerActorId || signerNpub != rows.ownerNpub -> TypedWrite.Failed(403, "owner_only")
                granteeActorId == rows.ownerActorId || rows.members.none { it.actorId == granteeActorId } -> TypedWrite.Failed(422, "invalid_grantee")
                else -> remote.grantDelegation(id, granteeActorId, newId())
            }
        }
        refresh(SyncPriority.USER)
        return r
    }

    suspend fun revoke(grant: JsonObject): TypedWrite {
        val r = scheduler.perform("agents:config-grant:$boundaryId") { network().revokeDelegation(grant, newId()) }
        refresh(SyncPriority.USER)
        return r
    }

    internal suspend fun run() {
        val remote = network()
        val availability = remote.availability()
        if (snapshot().availability != availability.wire) AgentConfigStore.update(store, workspaceId, key) { it.copy(availability = availability.wire) }
        if (availability != AgentConfigAvailability.Ready) return
        store(remote.fetch())
        var retry: AgentConfigRetryException? = null
        var sent = false
        rebaseOntoLandedSaves()
        val queue = snapshot().pending.filter { it.state != PendingAgentEdition.PendingState.FAILED }.sortedBy { it.edition.revisionNo }
        for (p in queue) {
            // Rechecked against the read just made, before every send or retry.
            val code = snapshot().check(p.edition)
            if (code != null) {
                val state = if (code in AgentWriteRules.REJECTED) PendingAgentEdition.PendingState.FAILED else PendingAgentEdition.PendingState.HELD
                if (p.state != state || p.code != code) replace(p, p.copy(state = state, code = code))
                continue
            }
            val outcome = remote.send(p)
            AgentConfigStore.update(store, workspaceId, key) { cur ->
                // An edit or discard made while this send was in flight replaced or removed it: only update it if still queued.
                fun settle(next: PendingAgentEdition) = cur.pending.map { if (it.mutationId == p.mutationId) next else it }
                when (outcome) {
                    is AgentSendResult.Committed -> cur.copy(pending = cur.pending.filterNot { it.mutationId == p.mutationId },
                        editions = cur.editions.filterNot { r -> outcome.row?.let { it["id"] == r["id"] } == true } + listOfNotNull(outcome.row))
                    is AgentSendResult.Conflict -> cur.copy(pending = settle(p.copy(state = PendingAgentEdition.PendingState.FAILED, code = "conflict")))
                    is AgentSendResult.Refused -> cur.copy(pending = settle(p.copy(state = PendingAgentEdition.PendingState.FAILED, code = outcome.code ?: "http_${outcome.status}")))
                    is AgentSendResult.Retry -> cur.copy(pending = settle(p.copy(state = PendingAgentEdition.PendingState.QUEUED, code = null)))
                }
            }
            sent = sent || outcome is AgentSendResult.Committed
            if (outcome is AgentSendResult.Retry) { retry = AgentConfigRetryException(outcome.code); break }
        }
        if (sent) { store(remote.fetch()); rebaseOntoLandedSaves() }
        retry?.let { throw it }
    }

    /**
     * A later edit made while an earlier save was on the wire replaced it locally. If that earlier save landed after all
     * (committed, or a retry NStack had already applied), the later edit becomes the next revision on top of it instead
     * of a sibling that would conflict: the person's latest settings are kept and nothing is overwritten.
     */
    private suspend fun rebaseOntoLandedSaves() = AgentConfigStore.update(store, workspaceId, key) { s ->
        val agents = s.agents()
        s.copy(pending = s.pending.map { p ->
            if (p.replaces.isEmpty() || p.state == PendingAgentEdition.PendingState.FAILED) return@map p
            val head = agents.firstOrNull { it.agentId == p.edition.agentId }?.chain?.head ?: return@map p
            if (head.id !in p.replaces || head.createdByActorId != s.selfActorId) return@map p
            val kind = if (p.edition.kind == AgentEditionKind.CREATE) AgentEditionKind.EDIT else p.edition.kind
            p.copy(edition = p.edition.copy(kind = kind, baseEditionId = head.id, revisionNo = head.revisionNo + 1), replaces = emptyList())
        })
    }

    private suspend fun replace(old: PendingAgentEdition, new: PendingAgentEdition) = AgentConfigStore.update(store, workspaceId, key) { s ->
        s.copy(pending = s.pending.map { if (it.mutationId == old.mutationId) new else it })
    }

    private suspend fun store(rows: AgentConfigServerRows) = AgentConfigStore.update(store, workspaceId, key) {
        it.copy(editions = rows.editions, statuses = rows.statuses, grants = rows.grants, offers = rows.offers, machines = rows.machines,
            members = rows.members, ownerActorId = rows.ownerActorId, ownerNpub = rows.ownerNpub, selfActorId = rows.selfActorId,
            selfIsDelegate = rows.selfIsDelegate, refreshedAt = now().toString())
    }
}
