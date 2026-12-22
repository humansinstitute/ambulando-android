package studio.otherstuff.ambulando.core.crypto

import kotlinx.coroutines.sync.withLock
import studio.otherstuff.ambulando.core.transport.HttpTransport
import java.io.File
import java.time.Instant
import java.util.UUID

internal data class ManagedProfile(
    val snapshot: ManagementProfile, val command: ManagementProfile?, val queued: Boolean,
    val collision: Boolean, val expired: Boolean, val runtime: RuntimeRow?,
) {
    val state get() = when {
        collision -> ProfileState.CONFLICT
        command == null -> ProfileState.UP_TO_DATE
        snapshot.confirms(command) -> ProfileState.UP_TO_DATE
        expired -> ProfileState.FAILED
        snapshot.request == command.request -> if (snapshot.status == "conflict") ProfileState.CONFLICT else ProfileState.FAILED
        snapshot.edit.revision != command.edit.revision -> ProfileState.CONFLICT
        else -> ProfileState.PENDING
    }
    val desired get() = command?.takeUnless { state == ProfileState.UP_TO_DATE }
    val base get() = listOf(snapshot.target, snapshot.edit.revision, command?.revision, command?.request, state)
}

/** The signed encrypted draft is both local desired state and the atomic outbox entry. */
internal class ManagementMailbox(
    root: File, origin: String, owner: String, private val identity: IdentityService,
    transport: HttpTransport, current: () -> Boolean, private val scopes: () -> Set<Pair<String,String>>,
) {
    private val channel = AgentChannel(root, origin, owner, AgentSlots.V3, identity, transport, current)

    private suspend fun project(home: HostBinding, items: List<AgentItem>): ManagedProfile? {
        val snapshot = items.singleOrNull { it.key == AgentSlots.host(home.host, home.agent) } ?: return null
        val now = Instant.now().epochSecond
        var verified: ManagementProfile? = null
        for ((workspace, app) in scopes()) {
            val target = ManagementTarget(channel.origin, channel.owner, home.host, home.agent, workspace, app)
            try {
                verified = ManagementProfile.open(identity, target, snapshot, true, 0, now)
                break
            } catch (_: IllegalArgumentException) { continue }
        }
        val host = requireNotNull(verified)
        val key = AgentSlots.profile(home.agent)
        val remote = items.singleOrNull { it.key == key }
        val draft = channel.draft(key)
        if (draft != null && remote != null && draft.ciphertext != remote.ciphertext) {
            ManagementProfile.open(identity, host.target, remote, false, 0, now, historical = true)
        }
        val command = (draft ?: remote)?.let {
            ManagementProfile.open(identity, host.target, it, false, 0, now, historical = true)
        }
        val queued = draft != null && draft.ciphertext != remote?.ciphertext
        return ManagedProfile(host, command, queued,
            queued && command!!.revision - 1 != (remote?.revision?.toLong() ?: 0),
            command != null && now - command.timestamp > 86400, runtime(host.target, items))
    }

    private suspend fun runtime(target: ManagementTarget, items: List<AgentItem>): RuntimeRow? {
        val source = items.singleOrNull { it.key == RuntimeWire.snapshotKey(target) } ?: return null
        val snapshot = RuntimeWire.open(identity, target, source, true)
        val key = RuntimeWire.commandKey(target.agent)
        val remote = items.singleOrNull { it.key == key }
        val draft = channel.draft(key)
        val sent = remote?.let { RuntimeWire.open(identity, target, it, false) }
        val command = draft?.let { RuntimeWire.open(identity, target, it, false) } ?: sent
        val queued = draft != null && draft.ciphertext != remote?.ciphertext
        return RuntimeRow(target, snapshot, command, queued,
            queued && command!!.revision - 1 != (sent?.revision ?: 0L), Instant.now().epochSecond)
    }

    suspend fun control(home: HostBinding, opened: RuntimeRow, action: AgentControl?) = channel.lock.withLock {
        channel.guard()
        val row = checkNotNull(project(home, channel.cached())?.runtime)
        check(row.base == opened.base)
        if (action == null) {
            check(row.queued && row.state != ProfileState.PENDING)
            check(channel.draftFile(RuntimeWire.commandKey(home.agent)).delete())
        } else {
            check(action.inScope(row.target.app, scopes()))
            val item = RuntimeWire.seal(identity, row, action)
            channel.guard()
            channel.queue(item)
        }
    }

    suspend fun read(home: HostBinding) = channel.lock.withLock {
        channel.guard()
        // Access may have changed since the last refresh. Hide that row without
        // retaining its previous editable projection in the account screen.
        try { project(home, channel.cached()) } catch (_: IllegalArgumentException) { null }
    }

    suspend fun save(home: HostBinding, opened: ManagedProfile, edit: OwnedAgentEdit, picture: String) =
        channel.lock.withLock {
            channel.guard()
            val row = checkNotNull(project(home, channel.cached()))
            check(row.base == opened.base && !row.queued && row.state != ProfileState.PENDING)
            require(edit.revision == row.snapshot.edit.revision)
            val item = ManagementProfile.seal(identity, row.snapshot.target, edit, picture,
                (row.command?.revision ?: 0L) + 1, UUID.randomUUID())
            channel.guard()
            channel.queue(item)
        }

    suspend fun discard(home: HostBinding, opened: ManagedProfile) = channel.network.withLock {
        channel.lock.withLock {
            channel.guard()
            val row = checkNotNull(project(home, channel.cached()))
            check(row.base == opened.base && row.queued && row.state != ProfileState.PENDING)
            check(channel.draftFile(AgentSlots.profile(home.agent)).delete())
        }
    }

    suspend fun sync(homes: List<HostBinding>) = channel.network.withLock {
        val items = channel.fetch()
        val writes = channel.lock.withLock {
            channel.guard()
            val latest = items.associateBy { it.key }
            require(latest.size == items.size)
            channel.checkMonotonic(latest)
            val previous = channel.cached()
            val pending = homes.flatMap { home ->
                val row = project(home, items) ?: return@flatMap emptyList()
                val old = project(home, previous)
                require(old == null || old.snapshot.target == row.snapshot.target)
                val key = AgentSlots.profile(home.agent)
                buildList {
                    if (row.queued && row.state == ProfileState.PENDING)
                        add(row.snapshot.target to checkNotNull(channel.draft(key)))
                    val runtime = row.runtime
                    if (runtime != null && runtime.ownerBound && runtime.queued && runtime.state == ProfileState.PENDING &&
                        runtime.now - runtime.snapshot.signedAt <= 180 &&
                        checkNotNull(runtime.command?.control).allowed(runtime.runtime, runtime.target))
                        add(runtime.target to checkNotNull(channel.draft(RuntimeWire.commandKey(home.agent))))
                }
            }
            channel.guard()
            channel.store(items)
            for (home in homes) for (key in listOf(AgentSlots.profile(home.agent), RuntimeWire.commandKey(home.agent))) {
                val saved = latest[key] ?: continue
                if (channel.draft(key)?.ciphertext == saved.ciphertext) channel.draftFile(key).delete()
            }
            pending
        }
        for ((target, draft) in writes) {
            channel.guard()
            check((target.workspace to target.app) in scopes())
            if (draft.key.startsWith("c_")) {
                val command = RuntimeWire.open(identity, target, draft, false)
                check(checkNotNull(command.control).inScope(target.app, scopes()))
                check(Instant.now().epochSecond - command.signedAt in 0..180)
            } else ManagementProfile.open(identity, target, draft, false, 0, Instant.now().epochSecond)
            channel.put(draft)
            // Read back the CAS winner on the next refresh, including after a lost reply.
        }
    }
}
