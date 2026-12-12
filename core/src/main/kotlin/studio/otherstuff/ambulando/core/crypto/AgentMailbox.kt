package studio.otherstuff.ambulando.core.crypto

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*
import java.io.File
import java.nio.file.*
import java.time.Instant
import java.util.UUID

private const val namespace = "ambulando-agents-v1"
private val slot = Regex("[se]_[0-9a-f]{60}")
private val sensitive = Regex("""(?i)nsec1[a-z0-9]{40}|-----BEGIN .*PRIVATE KEY|\bsk-[a-z0-9_-]{16}|\bbearer\s+[a-z0-9._-]{12}|\b(password|api[_ -]?key|access[_ -]?token|secret)\s*[:=]\s*\S""")

@Serializable
internal data class AgentRecord(
    val v: Int, val owner: String, val key: String, val revision: String,
    val host: String, val agent: String, val name: String, val displayName: String,
    val about: String, val instructions: String, val base: String, val status: String,
    val request: String, val machine: String,
) {
    fun validate() {
        require(v == 1 && revision.toLong() > 0 && revision.toLong().toString() == revision)
        require(slot.matches(key) && key.drop(2) == Sha256Hex.of((host + agent).toByteArray()).take(60))
        OwnedAgentEdit(host, agent, base, name, displayName, about, instructions)
        require(machine.encodeToByteArray().size <= 2048 && machine.none(Char::isISOControl))
        require(listOf(name, displayName, about, instructions, machine).none(sensitive::containsMatchIn))
        require(status in setOf("online", "offline", "pending", "applied", "conflict", "rejected"))
        require(request.isEmpty() || UUID.fromString(request).toString().equals(request, true))
        if (key.startsWith("e_")) require(status == "pending" && request.isNotEmpty())
        if (status in setOf("applied", "conflict", "rejected")) require(request.isNotEmpty())
    }
}

@Serializable
private data class Item(val key: String, val revision: String, val ciphertext: String, val updated_at: String)

class AgentRow internal constructor(
    internal val snapshot: AgentRecord, internal val editRevision: Long,
    internal val pending: AgentRecord?, val lastSeen: Instant, val status: String,
    val queued: Boolean, val collision: Boolean,
) {
    val host get() = snapshot.host
    val machine get() = snapshot.machine
    val agent get() = snapshot.agent
    val hostProfile = snapshot.run { OwnedAgentEdit(host, agent, base, name, displayName, about, instructions) }
    val profile = (pending ?: snapshot).run { OwnedAgentEdit(host, agent, base, name, displayName, about, instructions) }
    fun offline(now: Instant) = snapshot.status == "offline" || lastSeen.plusSeconds(180).isBefore(now)
}

/** One account at one canonical NStack origin. Only sealed wire items reach disk. */
class AgentMailbox(
    root: File, private val origin: String, private val owner: String,
    private val identity: IdentityService, private val transport: HttpTransport,
    private val current: () -> Boolean,
) {
    val id = Sha256Hex.of("$origin|$owner|$namespace".toByteArray())
    private val directory = File(root, "$namespace/$id")
    private val cache = File(directory, "records")
    private val lock = locks.getOrPut(id) { Mutex() }
    private val network = locks.getOrPut("network:$id") { Mutex() }
    private companion object { val locks = java.util.concurrent.ConcurrentHashMap<String, Mutex>() }

    init { require(TowerOrigin(origin).url == origin && NostrKeys.npub(owner) != null) }

    private suspend fun guard() {
        currentCoroutineContext().ensureActive()
        check(current() && identity.state() is IdentityState.Unlocked && identity.publicKeyHex() == owner)
    }

    private suspend fun open(item: Item): AgentRecord {
        require(item.ciphertext.length in 132..87472)
        val record = Json.decodeFromString<AgentRecord>(identity.nip44(owner, owner, item.ciphertext, true))
        require(record.owner == owner && record.key == item.key && record.revision == item.revision)
        record.validate()
        return record
    }

    private fun File.replace(text: String) {
        directory.mkdirs()
        val tmp = File(directory, "$name.tmp")
        tmp.outputStream().use { it.write(text.toByteArray()); it.fd.sync() }
        Files.move(tmp.toPath(), toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun cached() = if (cache.exists()) Json.decodeFromString<List<Item>>(cache.readText()) else emptyList()

    private suspend fun rows(items: List<Item>): List<AgentRow> {
        val records = items.associate { it.key to open(it) }
        return items.filter { it.key.startsWith("s_") }.map { item ->
            val s = records.getValue(item.key)
            val key = "e_" + item.key.drop(2)
            val remote = records[key]
            val file = File(directory, key)
            val local = if (file.exists()) open(Json.decodeFromString<Item>(file.readText()).also { require(it.key == key) }) else null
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

    suspend fun read() = lock.withLock { guard(); rows(cached()).also { guard() } }

    suspend fun discardConflict(row: AgentRow) = lock.withLock {
        guard()
        require(row.snapshot.owner == owner && row.queued && row.status == "conflict")
        val currentRow = rows(cached()).single { it.snapshot.key == row.snapshot.key }
        check(currentRow.queued && currentRow.status == "conflict" && currentRow.pending?.request == row.pending?.request)
        guard()
        check(File(directory, requireNotNull(row.pending).key).delete())
    }

    suspend fun save(row: AgentRow, profile: OwnedAgentEdit) = lock.withLock {
        guard()
        val s = row.snapshot
        require(s.owner == owner && profile.host == s.host && profile.agent == s.agent && profile.revision == s.base)
        val fresh = rows(cached()).single { it.snapshot.key == s.key }
        check(fresh.snapshot.base == s.base && fresh.editRevision == row.editRevision &&
            fresh.pending?.request == row.pending?.request && fresh.status != "pending" && !fresh.collision)
        val edit = s.copy(key = "e_" + s.key.drop(2), revision = Math.addExact(row.editRevision, 1L).toString(),
            name = profile.name, displayName = profile.displayName, about = profile.about,
            instructions = profile.instructions, status = "pending", request = UUID.randomUUID().toString())
        edit.validate()
        val sealed = identity.nip44(owner, owner, Json.encodeToString(edit), false)
        guard()
        File(directory, edit.key).replace(Json.encodeToString(Item(edit.key, edit.revision, sealed, "")))
    }

    private suspend fun send(suffix: String, body: ByteArray? = null): HttpResponse {
        guard()
        val url = "$origin/api/v4/user/private/$namespace$suffix"
        val method = if (body == null) "GET" else "PUT"
        val auth = NIP98.authorization(url, method, body, EventSigner { identity.signUnlockedFor(owner, it) })
        guard()
        return transport.send(HttpRequest(method, url, mapOf("Authorization" to auth, "Content-Type" to "application/json"), body))
            .also { guard() }
    }

    private suspend fun fetch(): List<Item> {
        val items = mutableListOf<Item>()
        var after = ""
        do {
            val response = send(if (after.isEmpty()) "" else "?after=$after")
            check(response.status == 200)
            val page = Json.parseToJsonElement(response.body.decodeToString()).jsonObject
            val batch = Json.decodeFromJsonElement<List<Item>>(page.getValue("items"))
            require(batch.size <= 16 && items.size + batch.size <= 1024)
            batch.forEach {
                require(slot.matches(it.key) && it.key > (items.lastOrNull()?.key ?: ""))
                items.add(it)
            }
            val next = page.getValue("next_after").jsonPrimitive.contentOrNull ?: break
            require(next > after && next == batch.last().key)
            after = next
        } while (true)
        return items
    }

    // Never hold the local lock during HTTP. A lost PUT response is resolved by the next full scan.
    suspend fun sync() = network.withLock { syncOnce(true) }

    private suspend fun syncOnce(upload: Boolean) {
        val items = fetch().toMutableList()
        val writes = lock.withLock {
            guard()
            val latest = items.associateBy { it.key }
            cached().forEach { old ->
                val new = latest.getValue(old.key)
                require(new.revision.toLong() > old.revision.toLong() ||
                    (new.revision == old.revision && new.ciphertext == old.ciphertext))
            }
            val roster = rows(items)
            guard()
            cache.replace(Json.encodeToString(items))
            if (!upload) return
            roster.filter { it.queued }.mapNotNull { row ->
                val file = File(directory, "e_" + row.snapshot.key.drop(2))
                val draft = Json.decodeFromString<Item>(file.readText())
                when {
                    latest[draft.key]?.ciphertext == draft.ciphertext || row.status == "applied" -> { file.delete(); null }
                    row.status == "pending" && draft.revision.toLong() == row.editRevision + 1 -> draft
                    else -> null
                }
            }
        }
        for (draft in writes) {
            val body = buildJsonObject {
                put("expected_revision", (draft.revision.toLong() - 1).toString())
                put("ciphertext", draft.ciphertext)
            }.toString().toByteArray()
            val response = send("/" + draft.key, body)
            if (response.status == 409) return syncOnce(false)
            check(response.status == 200)
            val saved = Json.decodeFromString<Item>(response.body.decodeToString())
            require(saved.copy(updated_at = "") == draft)
            lock.withLock {
                guard()
                items.removeAll { it.key == saved.key }
                items.add(saved)
                cache.replace(Json.encodeToString(items))
                val file = File(directory, saved.key)
                if (file.exists() && Json.decodeFromString<Item>(file.readText()) == draft) file.delete()
            }
        }
    }
}
