package studio.otherstuff.ambulando.core.wsenc

import java.util.Base64

/**
 * The full boundary a key belongs to. Keys are never shared across origins, signers, namespaces or workspaces.
 */
data class KeyBoundary(val origin: String, val signer: String, val namespace: String, val workspaceId: String) {
    val storageName: String get() = listOf(origin, signer, namespace, workspaceId).joinToString("\u0000")
}

/** Persistent secret storage. The Android implementation seals each value with a hardware-backed Keystore key. */
interface WorkspaceSecretStore {
    fun read(boundary: KeyBoundary): Map<Long, ByteArray>
    fun write(boundary: KeyBoundary, keys: Map<Long, ByteArray>)
    fun clear(boundary: KeyBoundary)
}

class MemorySecretStore : WorkspaceSecretStore {
    private val data = HashMap<String, Map<Long, ByteArray>>()
    @Synchronized override fun read(boundary: KeyBoundary) = data[boundary.storageName]?.mapValues { it.value.copyOf() } ?: emptyMap()
    @Synchronized override fun write(boundary: KeyBoundary, keys: Map<Long, ByteArray>) { data[boundary.storageName] = keys.mapValues { it.value.copyOf() } }
    @Synchronized override fun clear(boundary: KeyBoundary) { data.remove(boundary.storageName) }
}

/**
 * Historical read keys for one workspace boundary, plus the epoch new writes must use. Writes only ever use the current
 * epoch; reads use whichever epoch the record declares. Missing keys raise [WorkspaceEncryptionException.KeyMissing].
 */
class WorkspaceKeyRing(val boundary: KeyBoundary, private val store: WorkspaceSecretStore) {
    private val keys = HashMap<Long, ByteArray>()
    private var current = 0L

    init { synchronized(this) { keys.putAll(store.read(boundary)); current = keys.keys.maxOrNull() ?: 0L } }

    /** Records a verified, unwrapped key. A lower epoch only adds read history. The workspace's authoritative epoch comes from [advanceTo]. */
    @Synchronized fun install(epoch: Long, key: ByteArray) {
        if (epoch < 1) throw WorkspaceEncryptionException.Invalid("epoch starts at 1")
        if (key.size != WorkspaceCipher.KEY_BYTES) throw WorkspaceEncryptionException.Invalid("workspace key must be 32 bytes")
        val existing = keys[epoch]
        if (existing != null && !existing.contentEquals(key)) throw WorkspaceEncryptionException.Invalid("conflicting key for epoch $epoch")
        keys[epoch] = key.copyOf()
        store.write(boundary, keys)
        if (epoch > current) current = epoch
    }

    /** The server-declared current epoch. May exceed what we hold: writes then wait rather than use an older key. */
    @Synchronized fun advanceTo(epoch: Long) { if (epoch > current) current = epoch }

    @Synchronized fun currentEpoch(): Long = current
    @Synchronized fun has(epoch: Long) = keys.containsKey(epoch)

    @Synchronized fun keyFor(epoch: Long): ByteArray = keys[epoch]?.copyOf() ?: throw WorkspaceEncryptionException.KeyMissing(epoch)

    /** Key for new writes: only the current epoch qualifies. */
    @Synchronized fun writeKey(): Pair<Long, ByteArray> {
        if (current == 0L) throw WorkspaceEncryptionException.KeyMissing(0)
        return current to keyFor(current)
    }

    @Synchronized fun forget() { keys.values.forEach { it.fill(0) }; keys.clear(); current = 0; store.clear(boundary) }
}

/**
 * Wraps and unwraps a workspace epoch key for one recipient with NIP-44 v2 (protocol section 2.3).
 * [nip44] is the unlocked identity's encrypt/decrypt for a peer public key in hex.
 */
class WorkspaceKeyWrap(private val nip44: suspend (peerHex: String, text: String, decrypt: Boolean) -> String) {
    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    suspend fun wrap(recipientHex: String, workspaceId: String, epoch: Long, key: ByteArray): String {
        if (key.size != WorkspaceCipher.KEY_BYTES) throw WorkspaceEncryptionException.Invalid("workspace key must be 32 bytes")
        return nip44(recipientHex, listOf("nstack-sync-v1-key", workspaceId, epoch.toString(), b64(key)).joinToString("\n"), false)
    }

    /** The plaintext must name the expected workspace and epoch, otherwise a swapped wrap would install a wrong key. */
    suspend fun unwrap(wrapperHex: String, workspaceId: String, epoch: Long, wrapped: String): ByteArray {
        val lines = try { nip44(wrapperHex, wrapped, true).split("\n") } catch (e: WorkspaceEncryptionException) { throw e } catch (e: Exception) {
            throw WorkspaceEncryptionException.Invalid("wrapped key could not be opened")
        }
        if (lines.size != 4 || lines[0] != "nstack-sync-v1-key" || lines[1] != workspaceId || lines[2] != epoch.toString()) throw WorkspaceEncryptionException.Invalid("wrapped key is for a different workspace or epoch")
        val bytes = try { Base64.getUrlDecoder().decode(lines[3]) } catch (e: IllegalArgumentException) { throw WorkspaceEncryptionException.Invalid("bad wrapped key") }
        if (bytes.size != WorkspaceCipher.KEY_BYTES || b64(bytes) != lines[3]) throw WorkspaceEncryptionException.Invalid("wrapped key has wrong length")
        return bytes
    }
}
