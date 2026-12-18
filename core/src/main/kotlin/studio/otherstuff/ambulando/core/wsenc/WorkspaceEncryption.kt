package studio.otherstuff.ambulando.core.wsenc

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.transport.TowerAPI
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerError

/** What opening a received record produced. Nothing but [Ready] may reach the local database or the screen. */
sealed class Opened {
    /** Plaintext row, ready for the normal local database. */
    data class Ready(val row: JsonObject) : Opened()
    /** The key for [epoch] is not held yet: keep the work pending and retry after a state refresh. Never show ciphertext. */
    data class Waiting(val epoch: Long) : Opened()
    /** Not a valid sealed record for this workspace (plaintext in an encrypted workspace, tampered, moved): never projected. */
    data class Rejected(val reason: String) : Opened()
}

/** Result of one `GET /workspaces/:id/sync-encryption`. */
data class EncryptionState(
    val enabled: Boolean, val epoch: Long?, val rotationRequired: Boolean,
    /** Epochs whose keys were unwrapped and installed by this refresh. */
    val installed: List<Long>,
    /** The server's current epoch is not held (identity locked, key not yet published, or wrap unusable): writes and reads of it wait. */
    val waiting: Boolean,
)

/**
 * Workspace sync encryption (`nstack-sync-v1`) for the running process: per workspace boundary key rings, the state
 * refresh that learns whether a workspace is encrypted and unwraps this identity's keys, and the seal/open helpers that
 * every sender and reader goes through. Legacy workspaces (absent/null `encryption_epoch`) are never affected.
 *
 * Fail-closed rules: a workspace once seen encrypted stays encrypted ([EncryptedWorkspaceGuard] persists the mark); a
 * missing key waits ([Opened.Waiting], [WorkspaceEncryptionException.KeyMissing]); plaintext is never sent or projected.
 */
object WorkspaceEncryption {
    const val NAMESPACE = "nstack-sync-v1"
    private const val PLACEHOLDER = "[encrypted]"
    private val json = Json { ignoreUnknownKeys = true }

    /** Where unwrapped keys persist. The app installs the Keystore-backed store; the default is memory only (tests). */
    @Volatile private var secrets: WorkspaceSecretStore = MemorySecretStore()
    private val sessions = HashMap<String, Session>()
    private val learned = HashSet<String>()

    @Synchronized fun configure(store: WorkspaceSecretStore) { secrets = store; sessions.clear(); learned.clear() }
    /** Tests only. */
    @Synchronized fun reset() { secrets = MemorySecretStore(); sessions.clear(); learned.clear() }

    class Session internal constructor(val origin: String, val workspaceId: String, val signerNpub: String, internal val ring: WorkspaceKeyRing) {
        @Volatile var rotationRequired: Boolean = false
        @Volatile var epoch: Long = 0
    }

    private fun key(origin: String, workspaceId: String) = "$origin|${workspaceId.lowercase()}"

    /** The session for this workspace, bound to [signerNpub]. A different signer replaces it (its keys live in its own boundary). */
    @Synchronized fun session(origin: String, workspaceId: String, signerNpub: String): Session {
        val w = workspaceId.lowercase()
        val existing = sessions[key(origin, w)]
        if (existing != null && existing.signerNpub == signerNpub) return existing
        val ring = WorkspaceKeyRing(KeyBoundary(origin, signerNpub, NAMESPACE, w), secrets)
        return Session(origin, w, signerNpub, ring).also { sessions[key(origin, w)] = it }
    }

    /** The bound session, if a state refresh (or a send) has bound one in this process. */
    @Synchronized fun current(origin: String, workspaceId: String): Session? = sessions[key(origin, workspaceId)]

    fun isEncrypted(origin: String, workspaceId: String) = EncryptedWorkspaceGuard.isEncrypted(origin, workspaceId)

    /** True once this process has read the workspace's state (or a pin proves it is encrypted). */
    @Synchronized fun isKnown(origin: String, workspaceId: String) = key(origin, workspaceId) in learned || isEncrypted(origin, workspaceId)

    /**
     * Learns the workspace's mode and, for an encrypted one, unwraps and installs every key wrapped to this identity.
     * [nip44] is the unlocked identity's NIP-44 (null while locked: keys already held still work, new ones wait).
     * A missing route requires independent membership evidence and never grants process-wide plaintext access.
     */
    suspend fun refresh(
        client: TowerClient, workspaceId: String, signerNpub: String,
        nip44: (suspend (peerHex: String, text: String, decrypt: Boolean) -> String)?,
        appNpub: String? = null,
    ): EncryptionState? {
        val origin = client.origin.url
        val w = workspaceId.lowercase()
        val body = try {
            client.request(path = "/api/v4/flightdeck-pg/workspaces/$w/sync-encryption")
        } catch (e: TowerError.Http) {
            if (e.status == 404) {
                forgetPlaintext(origin, w)
                if (legacySigner(client, w, appNpub, signerNpub) != null)
                    return EncryptionState(false, null, false, emptyList(), false)
            }
            return if (isEncrypted(origin, w)) heldState(origin, w, signerNpub) else null
        }
        val o = try { json.parseToJsonElement(body.decodeToString()).jsonObject } catch (e: Exception) { return if (isEncrypted(origin, w)) heldState(origin, w, signerNpub) else null }
        val enabled = explicitMode(o) ?: return if (isEncrypted(origin, w)) heldState(origin, w, signerNpub) else null
        if (!EncryptedWorkspaceGuard.observeServerState(origin, w, enabled)) { markLearned(origin, w); return EncryptionState(false, null, false, emptyList(), false) }
        markLearned(origin, w)
        val epoch = (o["epoch"] as? JsonPrimitive)?.longOrNull
        val session = session(origin, w, signerNpub)
        if (epoch != null && epoch >= 1) { session.ring.advanceTo(epoch); session.epoch = epoch }
        session.rotationRequired = (o["rotation_required"] as? JsonPrimitive)?.booleanOrNull == true
        val installed = ArrayList<Long>()
        val wraps = (o["my_keys"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val mine = nip44?.let { WorkspaceKeyWrap(it) }
        for (entry in wraps) {
            val e = (entry["epoch"] as? JsonPrimitive)?.longOrNull ?: continue
            if (session.ring.has(e) || mine == null) continue
            val wrapper = (entry["wrapper_npub"] as? JsonPrimitive)?.contentOrNull?.let { NostrKeys.publicKeyHex(it) } ?: continue
            val wrapped = (entry["wrapped_key"] as? JsonPrimitive)?.contentOrNull ?: continue
            try {
                val k = mine.unwrap(wrapper, w, e, wrapped)
                try { session.ring.install(e, k); installed += e } finally { k.fill(0) }
            } catch (ex: WorkspaceEncryptionException) {
                // An unusable wrap (wrong workspace/epoch, corrupt) is skipped; content for that epoch waits.
            } catch (ex: kotlinx.coroutines.CancellationException) { throw ex } catch (ex: Exception) {
                // Locked or mismatched identity: keys already held keep working.
            }
        }
        return heldState(origin, w, signerNpub).copy(installed = installed)
    }

    private fun heldState(origin: String, workspaceId: String, signerNpub: String): EncryptionState {
        val s = session(origin, workspaceId, signerNpub)
        val current = s.ring.currentEpoch()
        return EncryptionState(true, current.takeIf { it > 0 }, s.rotationRequired, emptyList(), current == 0L || !s.ring.has(current))
    }

    @Synchronized private fun forgetPlaintext(origin: String, workspaceId: String) {
        learned.remove(key(origin, workspaceId))
        EncryptedWorkspaceGuard.forgetPlaintext(origin, workspaceId)
    }

    @Synchronized private fun markLearned(origin: String, workspaceId: String) {
        learned += key(origin, workspaceId)
        if (!isEncrypted(origin, workspaceId)) EncryptedWorkspaceGuard.markPlaintext(origin, workspaceId)
    }

    private fun explicitMode(state: JsonObject): Boolean? = when (state["enabled"]) {
        JsonPrimitive(true) -> true
        JsonPrimitive(false) -> false.takeIf {
            listOf("epoch", "protocol", "encryption_epoch").all { state[it] == null || state[it] == JsonNull }
        }
        else -> null
    }

    // NStack genesis writes metadata.encryption.protocol. The top-level encryption summary is E1.
    // Bind every signed page to the same actor. Never cache a 404 decision across requests.
    private suspend fun legacySigner(client: TowerClient, w: String, app: String?, expected: String?): String? {
        val origin = client.origin.url
        if (app == null || isEncrypted(origin, w)) return null
        val signer = client.signer ?: return null
        var actor = expected
        val discovery = TowerClient(client.origin, client.transport, EventSigner { template ->
            signer.sign(template).also { event ->
                val npub = NostrKeys.npub(event.pubkey) ?: throw EncryptionStateUnknown(w)
                if (actor != null && actor != npub) throw EncryptionStateUnknown(w)
                actor = npub
            }
        })
        val row = try {
            TowerAPI(discovery).workspaces().singleOrNull { it.id == w } ?: return null
        } catch (e: CancellationException) { throw e } catch (_: Exception) { return null }
        if (row.appNpub != app || row.role !in setOf("owner", "admin", "member", "guest", "agent", "app")) return null
        val metadata = row.raw["metadata"] as? JsonObject ?: return null
        if ((metadata["encryption"] as? JsonObject)?.get("protocol") == JsonPrimitive(NAMESPACE)) {
            EncryptedWorkspaceGuard.markEncrypted(origin, w)
            return null
        }
        val markers = listOf(metadata["encryption"], metadata["encryption_epoch"], metadata["sync_enc"],
            row.raw["encryption_epoch"], row.raw["sync_enc"])
        if (markers.any { it != null && it != JsonNull } || isEncrypted(origin, w)) return null
        return actor
    }

    /** Returns the required signing identity for a single verified legacy request, or null for normal discovery. */
    suspend fun ensureKnown(client: TowerClient, workspaceId: String, appNpub: String? = null, signerNpub: String? = null): String? {
        val origin = client.origin.url
        val w = workspaceId.lowercase()
        if (!EncryptedWorkspaceGuard.discoveryRequired() || EncryptedWorkspaceGuard.isResolved(origin, w)) return null
        val body = try {
            client.request(path = TowerAPI.base(w) + "/sync-encryption")
        } catch (e: TowerError.Http) {
            if (e.status == 404) return legacySigner(client, w, appNpub, signerNpub) ?: throw EncryptionStateUnknown(w)
            throw EncryptionStateUnknown(w)
        } catch (e: CancellationException) { throw e } catch (_: Exception) { throw EncryptionStateUnknown(w) }
        val o = try { json.parseToJsonElement(body.decodeToString()).jsonObject } catch (_: Exception) { throw EncryptionStateUnknown(w) }
        val enabled = explicitMode(o) ?: throw EncryptionStateUnknown(w)
        EncryptedWorkspaceGuard.observeServerState(origin, w, enabled)
        markLearned(origin, w)
        return null
    }

    // MARK: sealing (send)

    /** A sealed record for the current epoch. Throws [WorkspaceEncryptionException.KeyMissing] (wait) when its key is not held. */
    fun seal(session: Session, build: (epoch: Long) -> EncryptionContext, plaintext: ByteArray): SyncEnvelope {
        if (session.rotationRequired) throw WorkspaceEncryptionException.KeyMissing(session.ring.currentEpoch() + 1)
        val (epoch, key) = session.ring.writeKey()
        try { return WorkspaceCipher.seal(key, build(epoch), plaintext) } finally { key.fill(0) }
    }

    /** `{"v":1,"body":...,"metadata":{...}}` sealed as a chat message. */
    fun sealMessage(session: Session, channelId: String, messageId: String, body: String, metadata: JsonObject): SyncEnvelope {
        val plaintext = JsonObject(linkedMapOf("v" to JsonPrimitive(1), "body" to JsonPrimitive(body), "metadata" to metadata)).toString().toByteArray(Charsets.UTF_8)
        return seal(session, build = { epoch -> EncryptionContext.message(session.workspaceId, epoch, channelId.lowercase(), messageId.lowercase()) }, plaintext = plaintext)
    }

    // MARK: opening (receive)

    /**
     * Opens a message row from Tower before it reaches the local database. A legacy workspace's row is returned
     * unchanged. In an encrypted workspace the row must carry `metadata.sync_enc`; the returned row has the decrypted
     * `body` and `metadata` and no envelope. Deleted rows carry no content and pass with an empty body.
     */
    fun openMessage(origin: String, workspaceId: String, row: JsonObject): Opened {
        val w = workspaceId.lowercase()
        if (!isEncrypted(origin, w)) return Opened.Ready(row)
        val id = (row["id"] as? JsonPrimitive)?.contentOrNull?.lowercase() ?: return Opened.Rejected("message id missing")
        if ((row["record_state"] as? JsonPrimitive)?.contentOrNull == "deleted") return Opened.Ready(JsonObject(row + ("body" to JsonPrimitive(""))))
        val channel = (row["channel_id"] as? JsonPrimitive)?.contentOrNull?.lowercase() ?: return Opened.Rejected("channel id missing")
        val serverMeta = row["metadata"] as? JsonObject
        val enc = serverMeta?.get("sync_enc") as? JsonObject ?: return Opened.Rejected("message is not sealed")
        val envelope = try { SyncEnvelope.parse(enc) } catch (e: WorkspaceEncryptionException) { return Opened.Rejected("malformed envelope") }
        val session = current(origin, w) ?: return Opened.Waiting(envelope.epoch)
        val plain = try {
            val key = session.ring.keyFor(envelope.epoch)
            try { WorkspaceCipher.open(key, EncryptionContext.message(w, envelope.epoch, channel, id), envelope) } finally { key.fill(0) }
        } catch (e: WorkspaceEncryptionException.KeyMissing) { return Opened.Waiting(envelope.epoch)
        } catch (e: WorkspaceEncryptionException) { return Opened.Rejected(e.message ?: "invalid") }
        val parsed = try { json.parseToJsonElement(plain.decodeToString()).jsonObject } catch (e: Exception) { return Opened.Rejected("unreadable plaintext") }
        if ((parsed["v"] as? JsonPrimitive)?.longOrNull != 1L) return Opened.Rejected("unknown plaintext version")
        val body = (parsed["body"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return Opened.Rejected("body missing")
        val metadata = parsed["metadata"] as? JsonObject ?: JsonObject(emptyMap())
        val cleaned = (serverMeta - "sync_enc") + metadata
        return Opened.Ready(JsonObject(row + ("body" to JsonPrimitive(body)) + ("metadata" to JsonObject(cleaned))))
    }

    /**
     * Gate for the generic record-sync path. Null: do not store or project this row (sealed record of an unsupported surface, or a
     * sealed message that failed to open). Waiting messages throw [WorkspaceEncryptionException.KeyMissing] so the page retries.
     */
    fun openCoreRow(origin: String, workspaceId: String, table: String, row: JsonObject): JsonObject? {
        if (!isEncrypted(origin, workspaceId)) return row
        if (table == "messages") return when (val o = openMessage(origin, workspaceId, row)) {
            is Opened.Ready -> o.row
            is Opened.Waiting -> throw WorkspaceEncryptionException.KeyMissing(o.epoch)
            is Opened.Rejected -> null
        }
        val kind = when (table) {
            "tasks" -> SealedKind.TASK; "task_comments" -> SealedKind.TASK_COMMENT; "doc_comments" -> SealedKind.DOC_COMMENT
            "docs" -> SealedKind.DOC; "files" -> SealedKind.FILE; "file_folders" -> SealedKind.FOLDER
            "threads" -> SealedKind.THREAD; "reactions" -> SealedKind.REACTION; else -> null
        }
        if (kind != null) return when (val o = SealedRecords.open(origin, workspaceId, kind, row)) {
            is Opened.Ready -> o.row
            is Opened.Waiting -> throw WorkspaceEncryptionException.KeyMissing(o.epoch)
            is Opened.Rejected -> null
        }
        val text = row.toString()
        return if (text.contains("\"sync_enc\"") || text.contains("\"$PLACEHOLDER\"")) null else row
    }

    /** [openMessages] for any sealed record kind: waiting rows abort the page, rejected rows are dropped, legacy rows pass unchanged. */
    fun openRecords(origin: String, workspaceId: String, kind: SealedKind, rows: List<JsonObject>): List<JsonObject> {
        if (!isEncrypted(origin, workspaceId)) return rows
        val out = ArrayList<JsonObject>(rows.size)
        for (r in rows) when (val o = SealedRecords.open(origin, workspaceId, kind, r)) {
            is Opened.Ready -> out += o.row
            is Opened.Waiting -> throw WorkspaceEncryptionException.KeyMissing(o.epoch)
            is Opened.Rejected -> Unit
        }
        return out
    }

    /**
     * Opens every message row of a page for the local database. Waiting rows abort the page with [WorkspaceEncryptionException.KeyMissing]
     * so progress stays where it was and sync retries after a state refresh; rejected rows are dropped.
     */
    fun openMessages(origin: String, workspaceId: String, rows: List<JsonObject>): List<JsonObject> {
        if (!isEncrypted(origin, workspaceId)) return rows
        val out = ArrayList<JsonObject>(rows.size)
        for (r in rows) when (val o = openMessage(origin, workspaceId, r)) {
            is Opened.Ready -> out += o.row
            is Opened.Waiting -> throw WorkspaceEncryptionException.KeyMissing(o.epoch)
            is Opened.Rejected -> Unit
        }
        return out
    }

    /**
     * Rewrites a successful reply `{field: <sealed row>, ...}` so [field] holds the opened row, for callers that hand the raw reply to a parser or
     * the local store. Anything that cannot be opened is a malformed reply: ciphertext or placeholders are never passed on.
     */
    fun openReplyRecord(origin: String, workspaceId: String, kind: SealedKind, field: String, body: ByteArray): ByteArray {
        if (!isEncrypted(origin, workspaceId)) return body
        val o = try { json.parseToJsonElement(body.decodeToString()).jsonObject } catch (e: Exception) { throw TowerError.Malformed(field) }
        val row = o[field] as? JsonObject ?: return body
        val opened = when (val r = SealedRecords.open(origin, workspaceId, kind, row)) {
            is Opened.Ready -> r.row
            is Opened.Waiting -> throw WorkspaceEncryptionException.KeyMissing(r.epoch)
            is Opened.Rejected -> throw TowerError.Malformed(field)
        }
        return JsonObject(o + (field to opened)).toString().toByteArray(Charsets.UTF_8)
    }

    // MARK: blobs (attachments)

    /**
     * Seals file bytes bound to the storage object id (protocol 2.4). The object id comes from `storage/prepare`,
     * so prepare first, then seal, then upload.
     */
    fun sealBlob(session: Session, objectId: String, plaintext: ByteArray): ByteArray {
        if (session.rotationRequired) throw WorkspaceEncryptionException.KeyMissing(session.ring.currentEpoch() + 1)
        val (epoch, key) = session.ring.writeKey()
        try { return WorkspaceCipher.sealBlob(key, session.workspaceId, epoch, objectId.lowercase(), plaintext) } finally { key.fill(0) }
    }

    /** Opens a downloaded blob of an encrypted workspace. Anything that is not a valid sealed blob is refused (never returned as content). */
    fun openBlob(origin: String, workspaceId: String, objectId: String, blob: ByteArray): ByteArray {
        val w = workspaceId.lowercase()
        if (!isEncrypted(origin, w)) return blob
        val epoch = WorkspaceCipher.blobEpoch(blob)
        val session = current(origin, w) ?: throw WorkspaceEncryptionException.KeyMissing(epoch)
        val key = session.ring.keyFor(epoch)
        try { return WorkspaceCipher.openBlob(key, w, objectId.lowercase(), blob) } finally { key.fill(0) }
    }
}
