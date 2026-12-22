package studio.otherstuff.ambulando.core.crypto

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*
import java.io.File
import java.nio.file.*
import java.util.UUID

/** Slot names shared with the Swift `AccountAgent` mailbox. Keys are the first 60 lowercase hex characters of SHA-256 over UTF-8. */
object AgentSlots {
    const val V1 = "ambulando-agents-v1"
    const val V2 = "ambulando-agents-v2"
    const val V3 = "ambulando-agents-v3"
    private fun suffix(text: String) = Sha256Hex.of(text.toByteArray(Charsets.UTF_8)).take(60)
    /** Host-owned snapshot and receipt, in both namespaces. */
    fun host(host: String, agent: String) = "s_" + suffix(host + agent)
    /** v1 per-host edit request. */
    fun edit(host: String, agent: String) = "e_" + suffix(host + agent)
    /** v2 desired owner profile: one per agent key, independent of host. */
    fun profile(agent: String) = "p_" + suffix(agent.lowercase())
}

internal val sensitive = Regex("""(?i)nsec1[a-z0-9]{40}|-----BEGIN .*PRIVATE KEY|\bsk-[a-z0-9_-]{16}|\bbearer\s+[a-z0-9._-]{12}|\b(password|api[_ -]?key|access[_ -]?token|secret)\s*[:=]\s*\S""")

/** The Swift `AccountAgent` Codable JSON (version field `v` = 1) used by every slot in both namespaces. */
@Serializable
internal data class AgentRecord(
    val v: Int, val owner: String, val key: String, val revision: String,
    val host: String, val agent: String, val name: String, val displayName: String,
    val about: String, val instructions: String, val base: String, val status: String,
    val request: String, val machine: String,
    val spending: JsonElement? = null, val spendingRequest: JsonElement? = null,
) {
    fun validate(namespace: String = AgentSlots.V1) {
        require(v == 1 && revision.toLong() > 0 && revision.toLong().toString() == revision)
        val expected = when (key.take(2)) {
            "s_" -> AgentSlots.host(host, agent)
            "e_" -> AgentSlots.edit(host, agent).takeIf { namespace == AgentSlots.V1 }
            "p_" -> AgentSlots.profile(agent).takeIf { namespace == AgentSlots.V2 }
            else -> null
        }
        require(expected != null && key == expected)
        OwnedAgentEdit(host, agent, base, name, displayName, about, instructions)
        require(machine.encodeToByteArray().size <= 2048 && machine.none(Char::isISOControl))
        require(listOf(name, displayName, about, instructions, machine).none(sensitive::containsMatchIn))
        require(status in setOf("online", "offline", "pending", "applied", "conflict", "rejected"))
        require(request.isEmpty() || UUID.fromString(request).toString().equals(request, true))
        if (key.startsWith("e_") || key.startsWith("p_")) require(status == "pending" && request.isNotEmpty())
        if (status in setOf("applied", "conflict", "rejected")) require(request.isNotEmpty())
    }

    val edit get() = OwnedAgentEdit(host, agent, base, name, displayName, about, instructions)
}

@Serializable
internal data class AgentItem(val key: String, val revision: String, val ciphertext: String, val updated_at: String)

/**
 * One owner's encrypted private-record namespace at one canonical NStack origin. Only sealed wire items reach disk,
 * partitioned by origin, owner and namespace. Every network step re-checks the active session.
 */
internal class AgentChannel(
    root: File, val origin: String, val owner: String, val namespace: String,
    private val identity: IdentityService, private val transport: HttpTransport, private val current: () -> Boolean,
) {
    val id = Sha256Hex.of("$origin|$owner|$namespace".toByteArray())
    val directory = File(root, "$namespace/$id")
    private val cache = File(directory, "records")
    private val slot = Regex(if (namespace == APPS) "[a-z0-9][a-z0-9_-]{0,63}" else if (namespace == AgentSlots.V1) "[se]_[0-9a-f]{60}" else if (namespace == AgentSlots.V3) "[sprc]_[0-9a-f]{60}" else "[sp]_[0-9a-f]{60}")
    val lock: Mutex = locks.getOrPut(id) { Mutex() }
    val network: Mutex = locks.getOrPut("network:$id") { Mutex() }
    private companion object {
        val locks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
        val lenient = Json { ignoreUnknownKeys = true }
    }

    init {
        require(namespace in setOf(AgentSlots.V1, AgentSlots.V2, AgentSlots.V3, APPS))
        require(TowerOrigin(origin).url == origin && NostrKeys.npub(owner) != null)
    }

    suspend fun guard() {
        currentCoroutineContext().ensureActive()
        check(current() && identity.state() is IdentityState.Unlocked && identity.publicKeyHex() == owner)
    }

    suspend fun open(item: AgentItem): AgentRecord {
        require(item.ciphertext.length in 132..87472 && slot.matches(item.key))
        val record = lenient.decodeFromString<AgentRecord>(identity.nip44(owner, owner, item.ciphertext, true))
        require(record.owner == owner && record.key == item.key && record.revision == item.revision)
        record.validate(namespace)
        return record
    }

    suspend fun seal(record: AgentRecord): AgentItem {
        record.validate(namespace)
        require(record.owner == owner)
        val sealed = identity.nip44(owner, owner, Json.encodeToString(record), false)
        return AgentItem(record.key, record.revision, sealed, "")
    }

    fun replace(file: File, text: String) {
        directory.mkdirs()
        val tmp = File(directory, "${file.name}.tmp")
        tmp.outputStream().use { it.write(text.toByteArray()); it.fd.sync() }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    fun cached(): List<AgentItem> = if (cache.exists()) Json.decodeFromString(cache.readText()) else emptyList()
    fun store(items: List<AgentItem>) = replace(cache, Json.encodeToString(items))

    /** The sealed local outbox entry for an edit slot, if one is queued on this device. */
    fun draftFile(key: String) = File(directory, key).also { require(slot.matches(key) && !key.startsWith("s_") && (namespace != AgentSlots.V3 || !key.startsWith("r_"))) }
    fun draft(key: String): AgentItem? = draftFile(key).takeIf { it.exists() }?.let {
        Json.decodeFromString<AgentItem>(it.readText()).also { item -> require(item.key == key) }
    }
    fun queue(item: AgentItem) = replace(draftFile(item.key), Json.encodeToString(item))

    /** A cache that moves backwards is rejected rather than replacing newer verified state. */
    fun checkMonotonic(latest: Map<String, AgentItem>) = cached().forEach { old ->
        val new = latest.getValue(old.key)
        require(new.revision.toLong() > old.revision.toLong() || (new.revision == old.revision && new.ciphertext == old.ciphertext))
    }

    suspend fun send(suffix: String, body: ByteArray? = null): HttpResponse {
        guard()
        val url = "$origin/api/v4/user/private/$namespace$suffix"
        val method = if (body == null) "GET" else "PUT"
        val auth = NIP98.authorization(url, method, body, EventSigner { identity.signUnlockedFor(owner, it) })
        guard()
        return transport.send(HttpRequest(method, url, mapOf("Authorization" to auth, "Content-Type" to "application/json"), body))
            .also { guard() }
    }

    /** Reads from the first page, following every `next_after` with a newly signed exact URL. */
    suspend fun fetch(): List<AgentItem> {
        val items = mutableListOf<AgentItem>()
        var after = ""
        do {
            val response = send(if (after.isEmpty()) "" else "?after=$after")
            check(response.status == 200)
            val page = Json.parseToJsonElement(response.body.decodeToString()).jsonObject
            val batch = lenient.decodeFromJsonElement<List<AgentItem>>(page.getValue("items"))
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

    /** Compare-and-set of one slot. Returns null on 409; the caller rescans without uploading. */
    suspend fun put(draft: AgentItem): AgentItem? {
        val body = buildJsonObject {
            put("expected_revision", (draft.revision.toLong() - 1).toString())
            put("ciphertext", draft.ciphertext)
        }.toString().toByteArray()
        val response = send("/" + draft.key, body)
        if (response.status == 409) return null
        check(response.status == 200)
        val saved = lenient.decodeFromString<AgentItem>(response.body.decodeToString())
        require(saved.copy(updated_at = "") == draft)
        return saved
    }
}
