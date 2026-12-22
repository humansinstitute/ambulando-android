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
    internal var managed: ManagedProfile? = null
    internal var requiresSignature = false
    val signedManagement get() = requiresSignature
    val managementApp get() = managed?.snapshot?.target?.app
    val managementWorkspace get() = managed?.snapshot?.target?.workspace
    val runtime get() = managed?.runtime?.runtime
    val runtimeState get() = managed?.runtime?.state
    val runtimeTimestamp get() = managed?.runtime?.snapshot?.signedAt
    val runtimeEditable get() = managed?.runtime?.editable == true
    val runtimeDiscardable get() = managed?.runtime?.queued == true && runtimeState != ProfileState.PENDING
    val runtimeCommand get() = managed?.runtime?.command?.control
    val picture get() = managed?.run { (desired ?: snapshot).picture }
    val migrated get() = current != null
    /**
     * Unapplied v1 edits saved or delivered by an earlier version. They are kept for review and are never uploaded by
     * this version. For a migrated agent they also hold back upload of the v2 profile until replaced or resolved.
     */
    val legacyOutstanding: List<AgentRow> =
        legacy.filter { it.queued || (current != null && it.status == "pending" && it.request != null && it.request !in reviewed) }

    val profile: OwnedAgentEdit? get() = if (requiresSignature) managed?.run { (desired ?: snapshot).edit } else current?.profile ?: legacy.firstOrNull()?.profile
    val hostProfile: OwnedAgentEdit? get() = if (requiresSignature) managed?.snapshot?.edit else current?.hostProfile ?: legacy.firstOrNull()?.hostProfile
    /** Desired values not yet applied: v2 draft, or the outstanding legacy edit to carry forward. */
    val draft: OwnedAgentEdit? get() = if (requiresSignature) managed?.desired?.edit else current?.draft ?: legacyOutstanding.firstOrNull()?.profile
        ?: legacy.singleOrNull()?.takeIf { it.status in setOf("conflict", "rejected") }?.profile

    val hosts: List<AgentHostView> get() = current?.hosts?.map { AgentHostView(it.host, it.machine, it.lastSeen, 2, it.record.status == "offline") }
        ?: legacy.map { AgentHostView(it.host, it.machine, it.lastSeen, 1, it.snapshot.status == "offline") }

    val state: ProfileState get() = if (requiresSignature) managed?.state ?: ProfileState.FAILED else current?.state ?: legacy.firstOrNull()?.let {
        when (it.status) {
            "pending" -> ProfileState.PENDING
            "conflict" -> ProfileState.CONFLICT
            "rejected" -> ProfileState.FAILED
            else -> ProfileState.UP_TO_DATE
        }
    } ?: ProfileState.UP_TO_DATE

    /** Whether a local edit is saved on this device and not yet delivered. */
    val queued get() = managed?.runtime?.queued == true || managed?.queued == true || (current?.queued ?: false) || legacy.any { it.queued }
    /** A legacy edit waits for the owner's review (or, on an older host, for the host to update). */
    val held get() = current?.legacyHeld == true || (current == null && legacy.any { it.queued })

    val block: EditBlock get() {
        if (requiresSignature) {
            val row = managed ?: return EditBlock.LEGACY_HOST
            if (row.queued && row.state != ProfileState.PENDING) return EditBlock.COLLISION
            if (row.state == ProfileState.PENDING) return EditBlock.PENDING
            return EditBlock.NONE
        }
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
        agent == other.agent && managed?.base == other.managed?.base && current?.target?.host == other.current?.target?.host &&
            current?.target?.record?.base == other.current?.target?.record?.base &&
            current?.remoteRevision == other.current?.remoteRevision && current?.request == other.current?.request &&
            state == other.state && block == other.block &&
            legacyOutstanding.map { it.host to it.request } == other.legacyOutstanding.map { it.host to it.request }

    /** The verified host an edit targets and the base it must match. */
    internal fun base(): Pair<String, String> = managed?.snapshot?.edit?.let { it.host to it.revision } ?: checkNotNull(current?.target) { "Editing needs one verified v2 host" }
        .let { it.host to it.record.base }

    fun edit(name: String, displayName: String, about: String, instructions: String): OwnedAgentEdit {
        val (host, base) = base()
        return OwnedAgentEdit(host, agent, base, name, displayName, about, instructions)
    }

    val discardable get() = if (requiresSignature) managed?.queued == true && state != ProfileState.PENDING else (current?.queued == true && current.state != ProfileState.PENDING) || legacy.any { it.queued }

    fun online(now: Instant) = hosts.any { !it.offline(now) }
}

/** The account's agents at one canonical NStack origin: v2 owner profiles with the v1 read fallback. */
class OwnedAgents(
    root: File, origin: String, owner: String,
    identity: IdentityService, transport: HttpTransport, scopes: (() -> Set<Pair<String,String>>)? = null, current: () -> Boolean,
) {
    private val management = scopes?.let { ManagementMailbox(root, origin, owner, identity, transport, current, it) }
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
        return (current.keys + byAgent.keys).sorted().map { OwnedAgent(it, current[it], byAgent[it].orEmpty(), reviewed).apply {
            requiresSignature = management != null
            val row = this.current
            if (management != null && row != null && (row.spendingChange || !row.queued && row.state != ProfileState.PENDING) && legacyOutstanding.isEmpty()) {
                managed = row.target?.let { home -> management.read(home) }
            }
        } }
    }

    /** v2 first. Legacy drafts never upload from this version; both namespaces are attempted. */
    suspend fun sync() {
        var failure: Exception? = null
        try {
            val held = outstanding(legacy.read(), profiles.reviewedLegacy())
            profiles.sync(held, spendingOnly = management != null)
            management?.sync(profiles.read(held).filter {
                (it.spendingChange || !it.queued && it.state != ProfileState.PENDING) && it.agent !in held
            }.mapNotNull { it.target })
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
    suspend fun save(agent: OwnedAgent, profile: OwnedAgentEdit, picture: String = "") {
        require(profile.agent == agent.agent)
        val current = checkNotNull(agent.current) { "Older hosts are read-only" }
        if (management != null) {
            val home = checkNotNull(profiles.read().single { it.agent == agent.agent }.target)
            return management.save(home, checkNotNull(agent.managed), profile, picture)
        }
        profiles.save(current, profile)
        if (agent.legacyOutstanding.isNotEmpty()) resolveLegacy(agent)
    }

    /** Keeps the host's values: drops unsent legacy drafts and marks delivered legacy requests reviewed. */
    suspend fun resolveLegacy(agent: OwnedAgent) {
        agent.legacy.filter { it.queued }.forEach { legacy.discardDraft(it) }
        if (agent.current != null) profiles.reviewLegacy(legacy.read()
            .filter { it.agent == agent.agent && it.status == "pending" }.mapNotNull { it.request }.toSet())
    }

    suspend fun control(agent: OwnedAgent, action: AgentControl?) {
        val home = checkNotNull(profiles.read().single { it.agent == agent.agent }.target)
        checkNotNull(management).control(home, checkNotNull(agent.managed?.runtime), action)
    }

    suspend fun discard(agent: OwnedAgent) {
        if (management != null) {
            management.discard(checkNotNull(agent.current?.target), checkNotNull(agent.managed))
            return
        }
        val current = agent.current
        if (current?.queued == true && current.state != ProfileState.PENDING) profiles.discard(current)
        else agent.legacy.filter { it.queued }.forEach { legacy.discardDraft(it) }
    }
}
