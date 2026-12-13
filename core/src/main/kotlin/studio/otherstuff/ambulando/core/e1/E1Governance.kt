package studio.otherstuff.ambulando.core.e1

import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.crypto.IdentityService
import studio.otherstuff.ambulando.core.nostr.*

private const val CAPABILITIES = "aebb83eb17cbd53c3ee5382d88c9de301c47cde5eca708d03b1f91e13647f9e3"
private val governance = Dispatchers.Default.limitedParallelism(1)
private fun String.number() = toLong().also { require(it in 1..9007199254740991L && it.toString() == this) }
private fun JsonElement.string() = jsonPrimitive.also { require(it.isString) }.content
private fun NostrEvent.payload(label: String, size: Int, workspace: String): JsonArray {
    require(createdAt > 0 && hex64.matches(id) && hex64.matches(pubkey) && kind == 9340)
    require(tags == listOf(listOf("protocol", "$label-v1")) && SignatureVerifier.verify(this))
    val a = Json.parseToJsonElement(content).jsonArray
    require(a.size == size && a.toString() == content)
    require(a[0].string() == label && a[1].string() == "1" && a[2].string() == workspace)
    return a
}

private fun checkProof(key: ByteArray, purpose: String, workspace: String, epoch: String, id: String,
                       expected: String, fields: List<String>? = null) {
    val info = Json.encodeToString(listOf(purpose, "1", workspace, epoch, id)).toByteArray()
    val prk = hmac(ByteArray(32), key)
    val derived = try { hmac(prk, info + 1.toByte()) } finally { prk.fill(0) }
    try {
        val proof = if (fields == null) derived else hmac(derived, Json.encodeToString(fields.dropLast(1) + "").toByteArray())
        require(MessageDigest.isEqual(proof, decode32(expected)))
    } finally { derived.fill(0) }
}

/** Only for initial joining. A prior head must never be replaced by a new invitation. */
class E1JoinedKeys internal constructor(val policy: NostrEvent, internal val keys: Map<Long, ByteArray>, val keyIds: Map<Long, String>) : AutoCloseable {
    private val policyFields: List<String> = Json.decodeFromString(policy.content)
    val workspaceId: String get() = policyFields[2]
    val policyGeneration: Long get() = policyFields[3].toLong()
    val activeEpoch: Long get() = policyFields[6].toLong()
    val activeKeyId: String get() = policyFields[7]
    fun epochNumbers(): Set<Long> = keys.keys.toSet()
    internal fun copyOfKey(epoch: Long): ByteArray? = keys[epoch]?.copyOf()
    override fun close() = keys.values.forEach { it.fill(0) }
}

suspend fun E1Invite.verifyJoin(response: JsonObject, actor: String, now: Long, priorHead: String?,
                                         identity: IdentityService? = null) = withContext(governance) {
    require(priorHead == null)
    val keys = linkedMapOf<Long, ByteArray>()
    try {
        fun event(name: String) = Json.decodeFromJsonElement<NostrEvent>(response.getValue(name))
        val anchor = event("anchor_event")
        val policy = event("policy_event")
        verifyAnchor(anchor, actor, policy.id, now)
        val a = Json.decodeFromString<List<String>>(anchor.content)
        val p = policy.payload("nstack-policy", 16, workspace).map { it.string() }
        val generation = p[3].number()
        require(if (generation == 1L) p[4].isEmpty() else hex64.matches(p[4]))
        require(p[5] == "encrypted_active" && p[8] == a[9] && p[9] == CAPABILITIES)
        require(p[10].number() <= generation && p[11] in setOf("all_retained", "current_only", "selected"))
        require(p[12] == "none" || (p[12] == "rolled" && p[10] == p[3]))
        require(p[13] == policy.pubkey && uuid4.matches(p[14]))
        val active = p[6].number()
        val epochs = mutableMapOf<Long, Pair<String, List<String>>>()
        for (item in response.getValue("epochs").jsonArray) {
            val event = Json.decodeFromJsonElement<NostrEvent>(item)
            val e = event.payload("nstack-epoch", 10, workspace).map { it.string() }
            val index = e[3].number()
            require(uuid4.matches(e[4]) && e[7] == event.pubkey && uuid4.matches(e[8]))
            decode32(e[5])
            if (index == 1L) require(e[6].isEmpty() && e[9].isEmpty())
            else { require(hex64.matches(e[6])); decode32(e[9]) }
            require(index <= active && epochs.put(index, event.id to e) == null)
        }
        val head = epochs.getValue(active)
        require(head.first == p[8] && head.second[4] == p[7] && head.second[5] == a[10])
        val digests = mutableListOf<String>()
        val ids = mutableSetOf<String>()
        for (item in response.getValue("grant_events").jsonArray) {
            val event = Json.decodeFromJsonElement<NostrEvent>(item)
            val g = event.payload("nstack-key-grant", 13, workspace)
            require(event.pubkey == anchor.pubkey && g[3].string() == a[13] && g[4].string() == event.pubkey)
            require(uuid4.matches(g[5].string()) && g[6].string() == a[3] && g[7].string() == anchor.id)
            require(g[8].string() == "prewrapped_invite" && g[9].string() == p[3] && g[10].string() == event.createdAt.toString())
            val entries = g[11].jsonArray
            require(entries.size in 1..64)
            val text = unwrap(g[12].string(), actor, identity)
            val bag = Json.parseToJsonElement(text).jsonArray
            require(bag.size == 12 && bag.toString() == text && bag[0].string() == "nstack-key-bag")
            require(bag.subList(1,11) == g.subList(1,11) && bag[11].jsonArray.size == entries.size)
            for ((i, entry) in entries.withIndex()) {
                val row = bag[11].jsonArray[i].jsonArray
                require(row.size == 5 && row.take(4) == entry.jsonArray)
                val index = row[0].string().number()
                require(index > (keys.keys.lastOrNull() ?: 0))
                val (digest, e) = epochs.getValue(index)
                require(row[1].string() == e[4] && ids.add(e[4]) && row[2].string() == e[5] && row[3].string() == digest)
                digests.add(digest)
                val key = decode32(row[4].string())
                keys[index] = key
                checkProof(key, "nstack-key-commit", workspace, e[3], e[4], e[5])
                keys[index - 1]?.let { previous ->
                    checkProof(previous, "nstack-epoch-proof", workspace, e[3], epochs.getValue(index - 1).second[4], e[9], e)
                }
            }
        }
        require(Hex.encode(MessageDigest.getInstance("SHA-256").digest(Json.encodeToString(digests).toByteArray())) == a[14])
        var index = active
        while (index > keys.keys.first()) {
            require(epochs.getValue(index).second[6] == epochs.getValue(index - 1).first)
            index--
        }
        checkProof(keys.getValue(active), "nstack-policy-proof", workspace, p[6], p[7], p[15], p)
        E1JoinedKeys(policy, keys, epochs.mapValues { it.value.second[4] })
    } catch (error: Throwable) {
        keys.values.forEach { it.fill(0) }
        if (error is CancellationException || error is Error) throw error
        throw IllegalArgumentException("E1 invitation verification failed")
    }
}

/** Advance one signed link at a time. Publish the new snapshot only once the entire chain verifies. */
internal suspend fun E1JoinedKeys.advance(
    state: JsonObject, actor: String, grants: suspend () -> JsonArray,
    decrypt: suspend (peer: String, envelope: String) -> String
): E1JoinedKeys = withContext(governance) {
    val initial = Json.decodeFromString<List<String>>(policy.content)
    val workspace = initial[2]
    require(state.getValue("mode").string() == "encrypted_active")
    val policies = state.getValue("policies").jsonArray.map {
        val event = Json.decodeFromJsonElement<NostrEvent>(it)
        event to event.payload("nstack-policy", 16, workspace).map { field -> field.string() }
    }.sortedBy { it.second[3].number() }
    val pin = policies.single { it.second[3] == initial[3] }
    require(pin.first.id == policy.id)
    val pending = policies.filter { it.second[3].number() > initial[3].number() }
    if (pending.isEmpty()) return@withContext this@advance
    val material = keys.mapValues { it.value.copyOf() }.toMutableMap()
    val ids = keyIds.toMutableMap()
    var previous = pin
    var rolls: JsonArray? = null
    try {
        for ((event, p) in pending) {
            val prev = previous.second
            require(p[3].number() == prev[3].number() + 1 && p[4] == previous.first.id)
            require(p[5] == "encrypted_active" && p[9] == CAPABILITIES && p[13] == event.pubkey && uuid4.matches(p[14]))
            require(p[10].number() in prev[10].number()..p[3].number())
            require(p[11] in setOf("current_only", "selected", "all_retained"))
            val index = p[6].number()
            val prior = prev[6].number()
            require(p[12] == "none" || (p[12] == "rolled" && p[10] == p[3] && index > prior))
            if (index == prior) {
                require(p[7] == prev[7] && p[8] == prev[8])
            } else {
                require(index == prior + 1 && uuid4.matches(p[7]) && p[7] !in ids.values)
                val epoch = state.getValue("epochs").jsonArray.map { Json.decodeFromJsonElement<NostrEvent>(it) }.single { it.id == p[8] }
                val e = epoch.payload("nstack-epoch", 10, workspace).map { it.string() }
                require(e[3] == p[6] && e[4] == p[7] && e[6] == prev[8] && e[7] == epoch.pubkey && uuid4.matches(e[8]))
                checkProof(material.getValue(prior), "nstack-epoch-proof", workspace, p[6], prev[7], e[9], e)
                if (rolls == null) rolls = grants()
                val grant = rolls.firstNotNullOfOrNull {
                    val candidate = Json.decodeFromJsonElement<NostrEvent>(it)
                    val g = candidate.payload("nstack-key-grant", 13, workspace)
                    g.takeIf { g[8].string() == "epoch_roll" && g[3].string() == actor &&
                        g[4].string() == candidate.pubkey && uuid4.matches(g[5].string()) &&
                        g[6].string().isEmpty() && g[7].string().isEmpty() &&
                        g[9].string() == p[3] && g[10].string() == candidate.createdAt.toString() &&
                        g[11] == JsonArray(listOf(JsonArray(listOf(e[3], e[4], e[5], epoch.id).map(::JsonPrimitive)))) }
                } ?: error("Missing rotation grant")
                val raw = decrypt(grant[4].string(), grant[12].string())
                val bag = Json.parseToJsonElement(raw).jsonArray
                require(bag.size == 12 && bag.toString() == raw && bag[0].string() == "nstack-key-bag")
                require(bag.subList(1, 11) == grant.subList(1, 11))
                val row = bag[11].jsonArray.single().jsonArray
                require(row.size == 5 && row.take(4) == grant[11].jsonArray.single().jsonArray)
                val key = decode32(row[4].string())
                material[index] = key
                ids[index] = e[4]
                checkProof(key, "nstack-key-commit", workspace, e[3], e[4], e[5])
            }
            checkProof(material.getValue(index), "nstack-policy-proof", workspace, p[6], p[7], p[15], p)
            previous = event to p
        }
        E1JoinedKeys(previous.first, material, ids)
    } catch (error: Throwable) {
        material.values.forEach { it.fill(0) }
        if (error is CancellationException || error is Error) throw error
        throw IllegalArgumentException("Unable to verify workspace rotation")
    }
}
