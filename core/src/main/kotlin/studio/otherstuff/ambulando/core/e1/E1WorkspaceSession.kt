package studio.otherstuff.ambulando.core.e1

import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.crypto.IdentityService
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.nostr.NostrEvent
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.nostr.SignatureVerifier
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.setState
import studio.otherstuff.ambulando.core.store.state
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.WorkspaceRecord
import studio.otherstuff.ambulando.core.transport.obj
import studio.otherstuff.ambulando.core.transport.string
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

private val e1Io = Dispatchers.IO.limitedParallelism(2)
private fun encodeB64Url(data: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(data)

/**
 * Per-boundary sealed vault for verified E1 governance policy and epoch keys.
 * Implemented over Android Keystore in `app` and in-memory/temp files in JVM tests.
 * Never writes plaintext keys to SQLite or backups.
 */
interface E1Vault {
    fun read(): ByteArray?
    fun write(bytes: ByteArray)
    fun delete()
}

/** Sticky E1 workspace detection & helpers. Once a boundary is marked encrypted, it never reverts to plaintext. */
object E1WorkspaceMode {
    private val ENCRYPTED_MODES = setOf("encrypted_active", "encrypted_paused", "converting")

    fun expectedKey(boundaryId: String): String = "e1.expected:$boundaryId"

    fun advertisesE1(workspace: WorkspaceRecord): Boolean {
        val raw = workspace.raw
        val blocks = listOfNotNull(
            raw.obj("e1"),
            raw.obj("encryption"),
            raw.obj("pgDescriptor")?.obj("e1"),
            raw.obj("pgDescriptor")?.obj("encryption"),
        )
        return blocks.any { it.string("mode") in ENCRYPTED_MODES }
    }

    fun hasE1Metadata(row: JsonObject): Boolean = row.obj("metadata")?.obj("e1") != null

    suspend fun isExpected(catalog: LocalStore, boundary: WorkspaceBoundary): Boolean =
        catalog.reader.state(expectedKey(boundary.id)) == "1"

    suspend fun markExpected(catalog: LocalStore, boundary: WorkspaceBoundary) {
        if (catalog.reader.state(expectedKey(boundary.id)) != "1") {
            catalog.writer.setState(expectedKey(boundary.id), "1")
        }
    }

    suspend fun clearExpected(catalog: LocalStore, boundary: WorkspaceBoundary) {
        catalog.writer.setState(expectedKey(boundary.id), null)
    }
}

/**
 * Per-boundary E1 key custody and governance progression.
 *
 * Key material stays inside Keystore-sealed storage and in-memory `E1JoinedKeys` only (zeroized on [close] / lock).
 * Ordinary SQLite partitions hold decrypted content, drafts, and queues separately — never epoch keys.
 */
class E1WorkspaceSession(
    val boundary: WorkspaceBoundary,
    val identity: IdentityService,
    private val vault: E1Vault,
    private val rawTransport: HttpTransport,
    private val onKeysAdvanced: (suspend () -> Unit)? = null,
) : AutoCloseable {
    val actorHex: String = requireNotNull(NostrKeys.publicKeyHex(boundary.signerNpub)) { "Invalid signer npub" }
    private val origin = TowerOrigin(boundary.origin)
    private val client = TowerClient(origin, rawTransport, identity)
    private val governanceLock = Mutex()
    private val boundaryDescriptor = listOf(boundary.origin, actorHex, boundary.appNpub, boundary.workspaceId)

    @Volatile private var keys: E1JoinedKeys? = null
    @Volatile private var closed = false

    val hasKeys: Boolean get() = !closed && keys != null

    internal suspend fun currentKeys(): E1JoinedKeys? {
        if (closed) return null
        val state = identity.state() as? IdentityState.Unlocked ?: return null
        if (state.npub != boundary.signerNpub) return null
        return keys
    }

    // Rotation zeroizes the previous bag. Give a running decrypt only its own
    // epoch, copied under the same monitor as publication and unload.
    internal suspend fun readEpoch(epoch: Long): E1JoinedKeys? {
        requireUnlocked()
        return synchronized(this) {
            val held = keys ?: return@synchronized null
            val key = held.copyOfKey(epoch) ?: return@synchronized null
            E1JoinedKeys(held.policy, mapOf(epoch to key), held.keyIds)
        }
    }

    internal suspend fun requireUnlocked() {
        check(!closed) { "Encrypted workspace session is closed." }
        val state = identity.state() as? IdentityState.Unlocked
        check(state != null && state.npub == boundary.signerNpub) { "Unlock your identity to use this encrypted workspace." }
    }

    /** Returns the pinned policy event id currently stored in this boundary's vault, or null if absent. */
    suspend fun pinnedPolicyId(): String? = withContext(e1Io) {
        governanceLock.withLock {
            keys?.policy?.id?.let { return@withLock it }
            val data = vault.read() ?: return@withLock null
            try {
                deserialize(data).use { it.policy.id }
            } finally {
                data.fill(0)
            }
        }
    }

    /** Loads verified policy + epoch keys from this boundary's sealed vault without requiring network. */
    suspend fun load(): Boolean = withContext(e1Io) {
        governanceLock.withLock {
            requireUnlocked()
            if (keys != null) return@withLock true
            val data = vault.read() ?: return@withLock false
            val loaded = try {
                deserialize(data)
            } finally {
                data.fill(0)
            }
            synchronized(this@E1WorkspaceSession) {
                if (closed) {
                    loaded.close()
                    return@withLock false
                }
                keys?.close()
                keys = loaded
            }
            true
        }
    }

    /** Installs initially verified keys from an invitation or 165 upgrade migration. Never replaces an existing pinned head. */
    suspend fun install(joined: E1JoinedKeys) = withContext(e1Io) {
        governanceLock.withLock {
            requireUnlocked()
            require(joined.workspaceId == boundary.workspaceId) { "Joined keys belong to another workspace" }
            if (keys != null || vault.read()?.also { it.fill(0) } != null) {
                joined.close()
                throw IllegalStateException("This encrypted workspace is already joined on this device.")
            }
            try {
                persist(joined)
                synchronized(this@E1WorkspaceSession) {
                    if (closed) error("Encrypted workspace session closed")
                    keys = joined
                }
            } catch (e: Throwable) {
                joined.close()
                throw e
            }
        }
    }

    /**
     * Advances verified policy and epoch chains against NStack (`/encryption/state` + `/encryption/grants?role=recipient`).
     * Safe to call repeatedly: serialized under [governanceLock], atomic on failure, persists before publishing.
     */
    suspend fun catchUp(): Boolean = withContext(e1Io) {
        governanceLock.withLock {
            requireUnlocked()
            if (keys == null) {
                val data = vault.read() ?: return@withLock false
                val loaded = try { deserialize(data) } finally { data.fill(0) }
                synchronized(this@E1WorkspaceSession) {
                    if (closed) { loaded.close(); return@withLock false }
                    keys = loaded
                }
            }
            val current = keys ?: return@withLock false
            val base = "/api/v4/flightdeck-pg/workspaces/${boundary.workspaceId}/encryption"
            suspend fun fetch(path: String, query: List<Pair<String, String>> = emptyList()): JsonObject {
                val bytes = client.request(path = "$base/$path", query = query, appNpub = boundary.appNpub)
                return Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            }
            val stateJson = fetch("state")
            val next = current.advance(
                state = stateJson,
                actor = actorHex,
                grants = { fetch("grants", listOf("role" to "recipient")).getValue("grants").jsonArray },
                decrypt = { peer, ciphertext -> identity.nip44(actorHex, peer, ciphertext, true) },
            )
            if (next !== current) {
                try {
                    requireUnlocked()
                    persist(next)
                    synchronized(this@E1WorkspaceSession) {
                        if (closed) error("Encrypted workspace session closed")
                        keys = next
                        current.close()
                    }
                    onKeysAdvanced?.invoke()
                } catch (e: Throwable) {
                    next.close()
                    throw e
                }
                true
            } else {
                false
            }
        }
    }

    /** Redeems a prewrapped v2 invitation, verifies its anchor/policy/epochs/grants, and installs the keys into [vault]. */
    suspend fun redeemAndInstall(invite: E1Invite, nowSeconds: Long = System.currentTimeMillis() / 1000) = withContext(e1Io) {
        requireUnlocked()
        require(invite.workspace == boundary.workspaceId && invite.origin == boundary.origin) {
            "Invitation does not match this workspace boundary"
        }
        val responseBytes = invite.redeem(client, actorHex, boundary.appNpub, nowSeconds)
        val responseJson = Json.parseToJsonElement(responseBytes.decodeToString()).jsonObject
        val priorHead = keys?.policy?.id
        val joined = invite.verifyJoin(responseJson, actorHex, nowSeconds, priorHead, identity)
        install(joined)
    }

    private fun persist(joined: E1JoinedKeys) {
        val data = serialize(joined)
        try {
            vault.write(data)
        } finally {
            data.fill(0)
        }
    }

    internal fun serialize(joined: E1JoinedKeys): ByteArray = buildJsonObject {
        put("v", 2)
        put("boundary", Json.encodeToJsonElement(boundaryDescriptor))
        put("policy", joined.policy.toJsonObject())
        put("ids", Json.encodeToJsonElement(joined.keyIds))
        put("keys", Json.encodeToJsonElement(joined.keys.mapValues { encodeB64Url(it.value) }))
    }.toString().toByteArray()

    internal fun deserialize(data: ByteArray): E1JoinedKeys {
        val state = Json.parseToJsonElement(data.decodeToString(throwOnInvalidSequence = true)).jsonObject
        val storedBoundary = state["boundary"]?.jsonArray?.map { it.jsonPrimitive.content }
        // Accept v2 4-tuple [origin, actor, app, workspace] or legacy 165 3-tuple [origin, actor, app].
        val matchesV2 = storedBoundary == boundaryDescriptor
        val matchesLegacy = storedBoundary == boundaryDescriptor.take(3)
        require(matchesV2 || matchesLegacy) { "Vault boundary mismatch" }
        val policy = Json.decodeFromJsonElement<NostrEvent>(state.getValue("policy"))
        require(SignatureVerifier.verify(policy)) { "Vault policy signature invalid" }
        val ws = Json.decodeFromString<List<String>>(policy.content)[2]
        require(uuid4.matches(ws) && ws == boundary.workspaceId) { "Vault workspace mismatch" }
        val ids = Json.decodeFromJsonElement<Map<Long, String>>(state.getValue("ids"))
        val bag = Json.decodeFromJsonElement<Map<Long, String>>(state.getValue("keys"))
        val decoded = linkedMapOf<Long, ByteArray>()
        try {
            for ((epoch, encoded) in bag) decoded[epoch] = decode32(encoded)
            return E1JoinedKeys(policy, decoded, ids)
        } catch (e: Throwable) {
            decoded.values.forEach { it.fill(0) }
            throw e
        }
    }

    /** Zeroizes in-memory keys on pause/lock while allowing [load] to restore them after unlock. */
    @Synchronized
    fun unload() {
        keys?.close()
        keys = null
    }

    @Synchronized
    override fun close() {
        closed = true
        keys?.close()
        keys = null
    }
}
