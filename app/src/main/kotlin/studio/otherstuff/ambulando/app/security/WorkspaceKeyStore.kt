package studio.otherstuff.ambulando.app.security

import java.io.File
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.crypto.AtomicFiles
import studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceMarks
import studio.otherstuff.ambulando.core.wsenc.KeyBoundary
import studio.otherstuff.ambulando.core.wsenc.WorkspaceSecretStore

/**
 * Persists workspace epoch keys, one sealed file per origin/signer/namespace/workspace boundary. Each file is sealed
 * with a non-exportable Android Keystore AES-256-GCM key and authenticated against its boundary, so a file copied to
 * another boundary or device cannot be opened. The Keystore key does not require an unlocked device: background sync
 * must decrypt received content without the identity vault, and the identity is only needed to unwrap a fresh key.
 * Files live in no-backup storage. Deleting one boundary never destroys the shared Keystore key.
 */
internal class KeystoreWorkspaceKeyStore(private val directory: File, boxFactory: () -> KeystoreBox = { KeystoreBox(ALIAS, unlockedDeviceRequired = false) }) : WorkspaceSecretStore {
    /** Opened on first use, so installing the store at process start never touches the Keystore. */
    private val box by lazy(boxFactory)
    private fun file(boundary: KeyBoundary) = File(directory, MessageDigest.getInstance("SHA-256").digest(boundary.storageName.toByteArray()).joinToString("") { "%02x".format(it) } + ".wskeys")
    private fun aad(boundary: KeyBoundary) = ("workspace-keys\u0000" + boundary.storageName).toByteArray(Charsets.UTF_8)

    @Synchronized override fun read(boundary: KeyBoundary): Map<Long, ByteArray> {
        val f = file(boundary)
        if (!f.exists()) return emptyMap()
        val json = try { box.open(f.readBytes(), aad(boundary)) } catch (e: Exception) {
            // Unreadable (wrong device/boundary or tampered): treat as no keys. Content then waits; it is never shown as plaintext.
            return emptyMap()
        }
        return try {
            Json.parseToJsonElement(json.decodeToString()).jsonObject.entries.associate { (epoch, key) -> epoch.toLong() to Base64.getUrlDecoder().decode(key.jsonPrimitive.content) }
                .filterValues { it.size == 32 }
        } finally { json.fill(0) }
    }

    @Synchronized override fun write(boundary: KeyBoundary, keys: Map<Long, ByteArray>) {
        val body = JsonObject(keys.entries.associate { (e, k) -> e.toString() to JsonPrimitive(Base64.getUrlEncoder().withoutPadding().encodeToString(k)) }).toString().toByteArray()
        try {
            directory.mkdirs()
            AtomicFiles.write(file(boundary), box.seal(body, aad(boundary)))
        } finally { body.fill(0) }
    }

    @Synchronized override fun clear(boundary: KeyBoundary) { file(boundary).delete() }

    companion object { const val ALIAS = "studio.otherstuff.ambulando.android.workspace-sync-keys.v1" }
}

/**
 * Durable sticky "this workspace is encrypted" set, sealed with the same non-exportable Keystore key. An unreadable or
 * missing file means no marks, which only matters before the first `enabled:true`; keys already held in
 * [KeystoreWorkspaceKeyStore] are the second line of defence.
 */
internal class KeystoreEncryptedWorkspaceMarks(private val file: File, boxFactory: () -> KeystoreBox = { KeystoreBox(KeystoreWorkspaceKeyStore.ALIAS, unlockedDeviceRequired = false) }) : EncryptedWorkspaceMarks {
    private val box by lazy(boxFactory)
    private val aad = "workspace-encrypted-marks".toByteArray()
    @Synchronized override fun load(): Set<String> {
        if (!file.exists()) return emptySet()
        return try { box.open(file.readBytes(), aad).decodeToString().split('\n').filter { it.isNotEmpty() }.toSet() } catch (e: Exception) { emptySet() }
    }
    @Synchronized override fun add(key: String) {
        file.parentFile?.mkdirs()
        AtomicFiles.write(file, box.seal((load() + key).sorted().joinToString("\n").toByteArray(), aad))
    }
}
