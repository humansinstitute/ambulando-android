package studio.otherstuff.ambulando.core.crypto

import kotlinx.coroutines.CancellationException
import studio.otherstuff.ambulando.core.transport.HttpTransport
import java.io.File
import java.time.Instant

/** A verified host binding from either namespace, for display. Host status is independent of edit state. */
data class AgentHostView(val host: String, val machine: String, val lastSeen: Instant, val protocol: Int, private val offlineFlag: Boolean) {
    fun offline(now: Instant) = offlineFlag || lastSeen.plusSeconds(180).isBefore(now)
}

enum class EditBlock { NONE, NO_HOST, SEVERAL_HOSTS, PENDING, COLLISION, LEGACY_HOST }

/**
 * One account-owned agent: the v2 owner profile when any v2 host reports the agent, otherwise the v1 per-host
 * fallback. Edits are authorised only by a verified host binding in the owner's own encrypted namespace.
 */
class OwnedAgent internal constructor(
    val agent: String, val current: AgentProfileRow?, val legacy: List<AgentRow>, reviewed: Set<String>,
) {
    val migrated get() = current != null
    /**
     * Unapplied v1 edits saved or delivered by an earlier version. They are kept for review and are never uploaded by
     * this version. For a migrated agent they also hold back upload of the v2 profile until replaced or resolved.
     */
    val legacyOutstanding: List<AgentRow> =
        legacy.filter { it.queued || (current != null && it.status == "pending" && it.request != null && it.request !in reviewed) }

    val profile: OwnedAgentEdit? get() = current?.profile ?: legacy.firstOrNull()?.profile
    val hostProfile: OwnedAgentEdit? get() = current?.hostProfile ?: legacy.firstOrNull()?.hostProfile
    /** Desired values not yet applied: v2 draft, or the outstanding legacy edit to carry forward. */
    val draft: OwnedAgentEdit? get() = current?.draft ?: legacyOutstanding.firstOrNull()?.profile
        ?: legacy.singleOrNull()?.takeIf { it.status in setOf("conflict", "rejected") }?.profile

    val hosts: List<AgentHostView> get() = current?.hosts?.map { AgentHostView(it.host, it.machine, it.lastSeen, 2, it.record.status == "offline") }
        ?: legacy.map { AgentHostView(it.host, it.machine, it.lastSeen, 1, it.snapshot.status == "offline") }

    val state: ProfileState get() = current?.state ?: legacy.firstOrNull()?.let {
        when (it.status) {
            "pending" -> ProfileState.PENDING
            "conflict" -> ProfileState.CONFLICT
            "rejected" -> ProfileState.FAILED
            else -> ProfileState.UP_TO_DATE
        }
    } ?: ProfileState.UP_TO_DATE

    /** Whether a local edit is saved on this device and not yet delivered. */
    val queued get() = (current?.queued ?: false) || legacy.any { it.queued }
    /** A legacy edit waits for the owner's review (or, on an older host, for the host to update). */
    val held get() = current?.legacyHeld == true || (current == null && legacy.any { it.queued })

    val block: EditBlock get() {
        val c = current
        if (c != null) return when {
            c.hosts.isEmpty() -> EditBlock.NO_HOST
            c.target == null -> EditBlock.SEVERAL_HOSTS
            c.collision -> EditBlock.COLLISION
            c.state == ProfileState.PENDING -> EditBlock.PENDING
            else -> EditBlock.NONE
        }
        // Older (v1) hosts are read-only: new edits need the host's v2 owner profile.
        return if (legacy.isEmpty()) EditBlock.NO_HOST else EditBlock.LEGACY_HOST
    }

    /** Heartbeats can refresh lastSeen without changing the values the owner reviewed. */
    fun sameEditBase(other: OwnedAgent): Boolean =
        agent == other.agent && current?.target?.host == other.current?.target?.host &&
            current?.target?.record?.base == other.current?.target?.record?.base &&
            current?.remoteRevision == other.current?.remoteRevision && current?.request == other.current?.request &&
            state == other.state && block == other.block &&
            legacyOutstanding.map { it.host to it.request } == other.legacyOutstanding.map { it.host to it.request }

    /** The verified host an edit targets and the base it must match. */
    internal fun base(): Pair<String, String> = checkNotNull(current?.target) { "Editing needs one verified v2 host" }
        .let { it.host to it.record.base }

    fun edit(name: String, displayName: String, about: String, instructions: String): OwnedAgentEdit {
        val (host, base) = base()
        return OwnedAgentEdit(host, agent, base, name, displayName, about, instructions)
    }

    val discardable get() = (current?.queued == true && current.state != ProfileState.PENDING) || legacy.any { it.queued }

    fun online(now: Instant) = hosts.any { !it.offline(now) }
}

/** The account's agents at one canonical NStack origin: v2 owner profiles with the v1 read fallback. */
class OwnedAgents(
    root: File, origin: String, owner: String,
    identity: IdentityService, transport: HttpTransport, current: () -> Boolean,
) {
    val legacy = AgentMailbox(root, origin, owner, identity, transport, current)
    val profiles = AgentProfileMailbox(root, origin, owner, identity, transport, current)
    val id = profiles.id

    private fun outstanding(rows: List<AgentRow>, reviewed: Set<String>) = rows
        .filter { it.queued || (it.status == "pending" && it.request != null && it.request !in reviewed) }.map { it.agent }.toSet()

    suspend fun read(): List<OwnedAgent> {
        val old = legacy.read()
        val reviewed = profiles.reviewedLegacy()
        val current = profiles.read(outstanding(old, reviewed)).associateBy { it.agent }
        val byAgent = old.groupBy { it.agent }
        return (current.keys + byAgent.keys).sorted().map { OwnedAgent(it, current[it], byAgent[it].orEmpty(), reviewed) }
    }

    /** v2 first. Legacy drafts never upload from this version; both namespaces are attempted. */
    suspend fun sync() {
        var failure: Exception? = null
        try {
            profiles.sync(outstanding(legacy.read(), profiles.reviewedLegacy()))
        } catch (e: CancellationException) { throw e } catch (e: Exception) { failure = e }
        try {
            legacy.sync(profiles.hosted(), deliver = false)
        } catch (e: CancellationException) { throw e } catch (e: Exception) { failure = failure ?: e }
        failure?.let { throw it }
    }

    /**
     * Saves a v2 owner profile locally for later delivery. Older hosts are read-only. For a migrated agent with an
     * outstanding legacy edit this is the owner's explicit replacement: the profile is queued, the unsent v1 draft is
     * dropped and delivered ones are marked reviewed.
     */
    suspend fun save(agent: OwnedAgent, profile: OwnedAgentEdit) {
        require(profile.agent == agent.agent)
        val current = checkNotNull(agent.current) { "Older hosts are read-only" }
        profiles.save(current, profile)
        if (agent.legacyOutstanding.isNotEmpty()) resolveLegacy(agent)
    }

    /** Keeps the host's values: drops unsent legacy drafts and marks delivered legacy requests reviewed. */
    suspend fun resolveLegacy(agent: OwnedAgent) {
        agent.legacy.filter { it.queued }.forEach { legacy.discardDraft(it) }
        if (agent.current != null) profiles.reviewLegacy(legacy.read()
            .filter { it.agent == agent.agent && it.status == "pending" }.mapNotNull { it.request }.toSet())
    }

    suspend fun discard(agent: OwnedAgent) {
        val current = agent.current
        if (current?.queued == true && current.state != ProfileState.PENDING) profiles.discard(current)
        else agent.legacy.filter { it.queued }.forEach { legacy.discardDraft(it) }
    }
}
