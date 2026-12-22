package studio.otherstuff.ambulando.core.crypto

import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import studio.otherstuff.ambulando.core.transport.*
import java.io.File
import java.time.Instant
import kotlinx.serialization.json.encodeToJsonElement
import java.util.UUID

/** A host's own verified snapshot and receipt (`s_`) for one agent. Status here is the host's, not the edit's. */
class HostBinding internal constructor(internal val record: AgentRecord, val lastSeen: Instant) {
    val host get() = record.host
    val agent get() = record.agent
    val machine get() = record.machine
    val profile get() = record.edit
    fun offline(now: Instant) = record.status == "offline" || lastSeen.plusSeconds(180).isBefore(now)
}

enum class ProfileState { UP_TO_DATE, PENDING, CONFLICT, FAILED }

/**
 * One agent in `ambulando-agents-v2`: its verified host bindings and the single owner-desired profile (`p_`).
 * Editing needs exactly one verified host binding (fresh or cached); a workspace identity never creates one.
 */
class AgentProfileRow internal constructor(
    val agent: String, val hosts: List<HostBinding>, internal val remoteRevision: Long,
    internal val edit: AgentRecord?, val state: ProfileState, val queued: Boolean, val collision: Boolean,
    /** Upload is held until the owner reviews an outstanding v1 edit for this agent. */
    val legacyHeld: Boolean,
) {
    /** The single host an edit may target; null when none or several hosts report this agent. */
    val target: HostBinding? get() = hosts.singleOrNull()
    internal val bound: HostBinding? get() = edit?.let { e -> hosts.firstOrNull { it.host == e.host } } ?: target ?: hosts.firstOrNull()
    val hostProfile: OwnedAgentEdit? get() = bound?.profile
    /** The values the owner should see: the pending desire until the host's receipt, otherwise the host's. */
    val profile: OwnedAgentEdit? get() = if (state == ProfileState.PENDING) edit?.edit else hostProfile ?: edit?.edit
    /** The unapplied desired values kept for review after a conflict or failure. */
    val draft: OwnedAgentEdit? get() = edit?.takeIf { !spendingChange && state != ProfileState.UP_TO_DATE }?.edit
    val spending get() = target?.record?.permission()
    val spendingChange get() = edit?.spendingRequest != null
    fun canChangeSpending(now: Instant) = spending != null && !legacyHeld && !collision &&
        target?.offline(now) == false && target!!.lastSeen <= now.plusSeconds(30) &&
        (state == ProfileState.UP_TO_DATE || (spendingChange && state != ProfileState.PENDING))
    val request get() = edit?.request
}

/** The v2 per-agent owner profile mailbox. Host snapshots (`s_`) are created by hosts; `p_` on the first edit. */
class AgentProfileMailbox(
    root: File, origin: String, private val owner: String,
    identity: IdentityService, transport: HttpTransport, current: () -> Boolean,
) {
    private val channel = AgentChannel(root, origin, owner, AgentSlots.V2, identity, transport, current)
    val id = channel.id
    private val reviewed = File(channel.directory, "legacy-reviewed")

    private suspend fun rows(items: List<AgentItem>, held: Set<String>): List<AgentProfileRow> {
        val records = items.associate { it.key to channel.open(it) }
        val updated = items.associate { it.key to it.updated_at }
        val bindings = records.values.filter { it.key.startsWith("s_") }
            .map { HostBinding(it, Instant.parse(updated.getValue(it.key))) }.groupBy { it.agent }
        return bindings.map { (agent, hosts) ->
            val key = AgentSlots.profile(agent)
            val remote = records[key]?.also { require(it.agent == agent) }
            val local = channel.draft(key)?.let { channel.open(it) }?.also { require(it.agent == agent) }
            val edit = local ?: remote
            val rev = remote?.revision?.toLong() ?: 0L
            val collision = local != null && remote?.request != local.request && local.revision.toLong() != rev + 1
            val host = edit?.let { e -> hosts.firstOrNull { it.host == e.host } }?.record
            val state = when {
                edit == null -> ProfileState.UP_TO_DATE
                host == null -> ProfileState.CONFLICT
                edit.spendingRequest != null -> when {
                    host.permission()?.request.equals(edit.request, ignoreCase = true) -> ProfileState.UP_TO_DATE
                    collision || hosts.size != 1 -> ProfileState.CONFLICT
                    hosts.single().offline(Instant.now()) || edit.command()?.validFor(edit, host, Instant.now()) != true -> ProfileState.FAILED
                    else -> ProfileState.PENDING
                }
                host.request == edit.request && host.status == "applied" -> ProfileState.UP_TO_DATE
                host.request == edit.request && host.status == "rejected" -> ProfileState.FAILED
                host.request == edit.request && host.status == "conflict" -> ProfileState.CONFLICT
                collision || edit.base != host.base -> ProfileState.CONFLICT
                else -> ProfileState.PENDING
            }
            AgentProfileRow(agent, hosts.sortedBy { it.host }, rev, edit, state, local != null, collision, agent in held)
        }.sortedBy { it.agent }
    }

    suspend fun read(held: Set<String> = emptySet()) =
        channel.lock.withLock { channel.guard(); rows(channel.cached(), held).also { channel.guard() } }

    /** Agents with at least one verified v2 host binding; legacy editing for them is closed. */
    suspend fun hosted(): Set<String> = read().map { it.agent }.toSet()

    suspend fun save(row: AgentProfileRow, profile: OwnedAgentEdit) = channel.lock.withLock {
        channel.guard()
        val fresh = rows(channel.cached(), emptySet()).single { it.agent == row.agent }
        val target = checkNotNull(fresh.target) { "Editing needs exactly one verified host" }.record
        require(target.owner == owner && profile.host == target.host && profile.agent == row.agent && profile.revision == target.base)
        check(row.target?.record?.base == target.base && fresh.remoteRevision == row.remoteRevision &&
            fresh.request == row.request && fresh.state != ProfileState.PENDING && !fresh.collision)
        // Only the four allowlisted fields change; host, machine and base are copied from the verified snapshot.
        val edit = target.copy(spending = null, spendingRequest = null, key = AgentSlots.profile(row.agent), revision = Math.addExact(row.remoteRevision, 1L).toString(),
            name = profile.name, displayName = profile.displayName, about = profile.about,
            instructions = profile.instructions, status = "pending", request = UUID.randomUUID().toString())
        val sealed = channel.seal(edit)
        channel.guard()
        channel.queue(sealed)
    }

    /** Explicit owner intent only. Ordinary profile saves never carry either extension. */
    suspend fun changeSpending(row: AgentProfileRow, action: SpendingAction, term: SpendingTerm? = null) =
        channel.lock.withLock {
            channel.guard()
            val now = Instant.now()
            val fresh = rows(channel.cached(), emptySet()).single { it.agent == row.agent }
            check(row.canChangeSpending(now) && fresh.canChangeSpending(now))
            val snapshot = requireNotNull(fresh.target).record
            val permission = requireNotNull(fresh.spending)
            check(row.spending == permission && row.target?.host == snapshot.host &&
                row.target?.record?.base == snapshot.base && row.remoteRevision == fresh.remoteRevision &&
                row.request == fresh.request)
            val duration = when (action) {
                SpendingAction.APPROVE -> requireNotNull(term).seconds
                SpendingAction.RENEW -> requireNotNull(permission.term).seconds
                SpendingAction.REVOKE -> 0L
            }
            val revision = Math.addExact(fresh.remoteRevision, 1L).toString()
            val id = UUID.randomUUID().toString()
            val command = SpendingRequest(1, owner, snapshot.host, row.agent, owner, permission.authority,
                id, revision, action.name.lowercase(), duration, now.epochSecond)
            val record = snapshot.copy(key = AgentSlots.profile(row.agent), revision = revision,
                status = "pending", request = id, spending = null, spendingRequest = Json.encodeToJsonElement(command))
            check(command.validFor(record, snapshot, now))
            val sealed = channel.seal(record)
            channel.guard()
            channel.queue(sealed)
        }

    suspend fun discard(row: AgentProfileRow) = channel.lock.withLock {
        channel.guard()
        require(row.queued && row.state != ProfileState.PENDING)
        val fresh = rows(channel.cached(), emptySet()).single { it.agent == row.agent }
        check(fresh.queued && fresh.request == row.request)
        channel.guard()
        check(channel.draftFile(AgentSlots.profile(row.agent)).delete())
    }

    /** v1 request IDs the owner has explicitly reviewed after migration. Only UUIDs are stored. */
    suspend fun reviewedLegacy(): Set<String> = channel.lock.withLock {
        channel.guard()
        if (reviewed.exists()) Json.decodeFromString<List<String>>(reviewed.readText()).toSet() else emptySet()
    }

    suspend fun reviewLegacy(requests: Set<String>) = channel.lock.withLock {
        channel.guard()
        requests.forEach { UUID.fromString(it) }
        val all = (if (reviewed.exists()) Json.decodeFromString<List<String>>(reviewed.readText()) else emptyList()) + requests
        channel.replace(reviewed, Json.encodeToString(all.distinct().sorted()))
    }

    /** `held` agents keep their queued profile local until the owner resolves their legacy edits. */
    suspend fun sync(held: Set<String> = emptySet(), spendingOnly: Boolean = false) = channel.network.withLock { syncOnce(true, held, spendingOnly) }

    private suspend fun syncOnce(upload: Boolean, held: Set<String>, spendingOnly: Boolean) {
        val items = channel.fetch().toMutableList()
        val writes = channel.lock.withLock {
            channel.guard()
            val latest = items.associateBy { it.key }
            channel.checkMonotonic(latest)
            val roster = rows(items, held)
            channel.guard()
            channel.store(items)
            // Rows exist only for agents with a verified host snapshot, so a profile never uploads without one.
            if (!upload) return
            roster.filter { it.queued && (!spendingOnly || it.spendingChange) }.mapNotNull { row ->
                val key = AgentSlots.profile(row.agent)
                val draft = requireNotNull(channel.draft(key))
                when {
                    latest[key]?.ciphertext == draft.ciphertext || row.state == ProfileState.UP_TO_DATE -> { channel.draftFile(key).delete(); null }
                    row.legacyHeld -> null
                    row.state == ProfileState.PENDING && draft.revision.toLong() == row.remoteRevision + 1 -> draft
                    else -> null
                }
            }
        }
        for (draft in writes) {
            val saved = channel.put(draft) ?: return syncOnce(false, held, spendingOnly)
            channel.lock.withLock {
                channel.guard()
                items.removeAll { it.key == saved.key }
                items.add(saved)
                channel.store(items)
                if (channel.draft(saved.key) == draft) channel.draftFile(saved.key).delete()
            }
        }
    }
}
