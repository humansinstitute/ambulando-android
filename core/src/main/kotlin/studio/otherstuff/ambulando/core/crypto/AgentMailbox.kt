package studio.otherstuff.ambulando.core.crypto

import kotlinx.coroutines.sync.withLock
import studio.otherstuff.ambulando.core.transport.*
import java.io.File
import java.time.Instant
import java.util.UUID

/** A v1 host snapshot with its per-host edit slot. */
class AgentRow internal constructor(
    internal val snapshot: AgentRecord, internal val editRevision: Long,
    internal val pending: AgentRecord?, val lastSeen: Instant, val status: String,
    val queued: Boolean, val collision: Boolean,
) {
    val host get() = snapshot.host
    val machine get() = snapshot.machine
    val agent get() = snapshot.agent
    val hostProfile = snapshot.edit
    val profile = (pending ?: snapshot).edit
    /** Request ID of the unacknowledged edit, if any. */
    val request get() = pending?.request
    fun offline(now: Instant) = snapshot.status == "offline" || lastSeen.plusSeconds(180).isBefore(now)
}

/**
 * The v1 per-host mailbox (`ambulando-agents-v1`). The unified Agents screen uses it read-only: it reads host
 * snapshots and receipts and keeps drafts saved by earlier versions for explicit review. Agents listed in `superseded`
 * have a verified v2 host. [save] and delivery remain for the v1 wire tests and interoperability fixtures.
 */
class AgentMailbox(
    root: File, origin: String, private val owner: String,
    identity: IdentityService, transport: HttpTransport, current: () -> Boolean,
) {
    private val channel = AgentChannel(root, origin, owner, AgentSlots.V1, identity, transport, current)
    val id = channel.id

    private suspend fun rows(items: List<AgentItem>): List<AgentRow> {
        val records = items.associate { it.key to channel.open(it) }
        return items.filter { it.key.startsWith("s_") }.map { item ->
            val s = records.getValue(item.key)
            val key = AgentSlots.edit(s.host, s.agent)
            val remote = records[key]
            val local = channel.draft(key)?.let { channel.open(it) }
            val edit = local ?: remote
            val rev = remote?.revision?.toLong() ?: 0L
            val collision = local != null && remote?.request != local.request && local.revision.toLong() != rev + 1
            val status = when {
                edit == null -> s.status
                s.request == edit.request && s.status in setOf("applied", "rejected", "conflict") -> s.status
                collision -> "conflict"
                edit.base != s.base -> "conflict"
                else -> "pending"
            }
            AgentRow(s, rev, edit.takeUnless { status == "applied" }, Instant.parse(item.updated_at), status, local != null, collision)
        }
    }

    suspend fun read() = channel.lock.withLock { channel.guard(); rows(channel.cached()).also { channel.guard() } }

    suspend fun discardConflict(row: AgentRow) = channel.lock.withLock {
        channel.guard()
        require(row.snapshot.owner == owner && row.queued && row.status == "conflict")
        val currentRow = rows(channel.cached()).single { it.snapshot.key == row.snapshot.key }
        check(currentRow.queued && currentRow.status == "conflict" && currentRow.pending?.request == row.pending?.request)
        channel.guard()
        check(channel.draftFile(requireNotNull(row.pending).key).delete())
    }

    /** Explicitly drops an unsent draft saved by an earlier version, after the owner reviewed it. */
    suspend fun discardDraft(row: AgentRow) = channel.lock.withLock {
        channel.guard()
        require(row.snapshot.owner == owner && row.queued)
        val currentRow = rows(channel.cached()).single { it.snapshot.key == row.snapshot.key }
        check(currentRow.queued && currentRow.pending?.request == row.pending?.request)
        channel.guard()
        check(channel.draftFile(AgentSlots.edit(row.host, row.agent)).delete())
    }

    suspend fun save(row: AgentRow, profile: OwnedAgentEdit, superseded: Set<String> = emptySet()) = channel.lock.withLock {
        channel.guard()
        val s = row.snapshot
        check(s.agent !in superseded) { "Agent uses the v2 profile" }
        require(s.owner == owner && profile.host == s.host && profile.agent == s.agent && profile.revision == s.base)
        val fresh = rows(channel.cached()).single { it.snapshot.key == s.key }
        check(fresh.snapshot.base == s.base && fresh.editRevision == row.editRevision &&
            fresh.pending?.request == row.pending?.request && fresh.status != "pending" && !fresh.collision)
        val edit = s.copy(key = AgentSlots.edit(s.host, s.agent), revision = Math.addExact(row.editRevision, 1L).toString(),
            name = profile.name, displayName = profile.displayName, about = profile.about,
            instructions = profile.instructions, status = "pending", request = UUID.randomUUID().toString())
        val sealed = channel.seal(edit)
        channel.guard()
        channel.queue(sealed)
    }

    // Never hold the local lock during HTTP. A lost PUT response is resolved by the next full scan.
    // With deliver = false, queued drafts stay local for review; drafts already delivered or applied are still cleared.
    suspend fun sync(superseded: Set<String> = emptySet(), deliver: Boolean = true) =
        channel.network.withLock { syncOnce(true, superseded, deliver) }

    private suspend fun syncOnce(upload: Boolean, superseded: Set<String>, deliver: Boolean = true) {
        val items = channel.fetch().toMutableList()
        val writes = channel.lock.withLock {
            channel.guard()
            val latest = items.associateBy { it.key }
            channel.checkMonotonic(latest)
            val roster = rows(items)
            channel.guard()
            channel.store(items)
            if (!upload) return
            roster.filter { it.queued }.mapNotNull { row ->
                val file = channel.draftFile(AgentSlots.edit(row.host, row.agent))
                val draft = requireNotNull(channel.draft(file.name))
                when {
                    latest[draft.key]?.ciphertext == draft.ciphertext || row.status == "applied" -> { file.delete(); null }
                    !deliver || row.agent in superseded -> null
                    row.status == "pending" && draft.revision.toLong() == row.editRevision + 1 -> draft
                    else -> null
                }
            }
        }
        for (draft in writes) {
            val saved = channel.put(draft) ?: return syncOnce(false, superseded, deliver)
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
