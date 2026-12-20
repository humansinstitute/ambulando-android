package studio.otherstuff.ambulando.core.crypto

import java.io.File
import java.util.UUID
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.HttpTransport

@Serializable
private data class Library(
    val schema: Int, val service: String, val owner: String, val namespace: String, val key: String,
    val revision: String, val op_id: String, val entries: List<AppEntry>,
) {
    fun checkBinding(origin: String, npub: String, expected: String) {
        require(schema == 1 && service == origin && owner == npub && namespace == APPS && key == "library")
        require(revision == expected && revision.matches(Regex("[1-9][0-9]{0,17}")))
        require(UUID.fromString(op_id).toString() == op_id)
        require(entries.distinctBy { it.id }.size == entries.size)
        entries.forEach { it.validate() }
    }
}

@Serializable
private data class AppsCache(val base: AgentItem? = null, val pending: AgentItem? = null, val conflict: AgentItem? = null, val resolved: Set<String> = emptySet())

data class AppsSnapshot(val entries: List<AppEntry>, val pending: Boolean, val conflict: List<AppEntry>?, val token: String, val resolved: Set<String> = emptySet())

/** The account catalogue owns a single atomic cache + outbox row. No workspace token can sign these requests. */
class AppsSync(
    root: File, private val catalog: LocalStore, private val origin: String, private val owner: String,
    private val identity: IdentityService, transport: HttpTransport, current: () -> Boolean,
) {
    private val hex = requireNotNull(NostrKeys.publicKeyHex(owner))
    private val channel = AgentChannel(root,origin,hex,APPS,identity,transport,current)
    val cacheKey = "$APPS:${channel.id}"

    private var lastRead: Pair<AppsCache,AppsSnapshot>? = null

    private suspend fun read(): AppsCache {
        channel.guard()
        return catalog.reader.state(cacheKey)?.let { Json.decodeFromString<AppsCache>(it) } ?: AppsCache()
    }
    private suspend fun write(cache: AppsCache) {
        channel.guard()
        catalog.writer.setState(cacheKey,Json.encodeToString(cache))
    }
    private suspend fun open(item: AgentItem?): Library? {
        if (item == null) return null
        require(item.key == "library")
        val text = identity.nip44(hex,hex,item.ciphertext,true)
        require(text.toByteArray().size <= 65535)
        return Json.decodeFromString<Library>(text).also {
            it.checkBinding(origin,owner,item.revision)
            require(appsJson.encodeToJsonElement(it) == Json.parseToJsonElement(text))
        }
    }

    suspend fun local(): AppsSnapshot = channel.lock.withLock {
        val cache = read()
        lastRead?.takeIf { it.first == cache }?.let { return@withLock it.second }
        val doc = open(cache.pending ?: cache.base)
        val remote = open(cache.conflict)
        channel.guard()
        AppsSnapshot(doc?.entries.orEmpty(),cache.pending != null,remote?.entries,doc?.op_id.orEmpty(),cache.resolved).also { lastRead = cache to it }
    }

    suspend fun edit(snapshot: AppsSnapshot, entries: List<AppEntry>, reviewed: List<AppEntry> = emptyList()) = channel.lock.withLock {
        val cache = read()
        val old = open(cache.pending ?: cache.base)
        require(snapshot.token == old?.op_id.orEmpty() && snapshot.conflict == open(cache.conflict)?.entries)
        val resolved = cache.resolved + reviewed.map { it.legacyFingerprint() }
        if (reviewed.isNotEmpty() && cache.conflict == null && entries.associateBy { it.id } == old?.entries.orEmpty().associateBy { it.id }) {
            write(cache.copy(resolved=resolved))
            return@withLock
        }
        val base = cache.conflict ?: cache.base
        val ids = entries.map { it.id }.toSet()
        require((old?.entries.orEmpty() + open(base)?.entries.orEmpty()).all { it.id in ids })
        val rev = ((base?.revision?.toLong() ?: 0) + 1).toString()
        val doc = Library(1,origin,owner,APPS,"library",rev,UUID.randomUUID().toString(),entries)
        doc.checkBinding(origin,owner,rev)
        val text = appsJson.encodeToString(doc)
        require(text.toByteArray().size <= 65535)
        val draft = AgentItem("library",rev,identity.nip44(hex,hex,text,false),"")
        write(AppsCache(base,draft,resolved=resolved))
    }

    suspend fun refresh() = channel.network.withLock {
        val remote = channel.fetch().singleOrNull { it.key == "library" }
        val received = open(remote)
        val draft = channel.lock.withLock {
            val cache = read()
            val known = cache.conflict ?: cache.base
            if (known != null) require(remote != null && (remote.revision.toLong() > known.revision.toLong() || remote == known))
            val pending = cache.pending
            when {
                pending == null || received != null && received == open(pending) -> {
                    if (cache != AppsCache(remote,resolved=cache.resolved)) write(AppsCache(remote,resolved=cache.resolved))
                    null
                }
                remote != cache.base -> {
                    if (cache.conflict != remote) write(cache.copy(conflict=remote))
                    null
                }
                else -> pending
            }
        } ?: return@withLock
        val saved = channel.put(draft)
        val latest = saved ?: requireNotNull(channel.fetch().singleOrNull { it.key == "library" })
        require(latest.revision.toLong() >= draft.revision.toLong())
        val acknowledged = open(latest) == open(draft)
        channel.lock.withLock {
            val cache = read()
            if (cache.pending == draft && acknowledged) write(AppsCache(latest,resolved=cache.resolved))
            else write(cache.copy(conflict=latest))
        }
    }
}
