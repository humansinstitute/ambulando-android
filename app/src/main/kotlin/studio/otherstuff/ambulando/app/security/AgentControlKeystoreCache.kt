package studio.otherstuff.ambulando.app.security

import java.io.File
import java.security.MessageDigest
import studio.otherstuff.ambulando.core.agentcontrol.AgentControlBoundary
import studio.otherstuff.ambulando.core.agentcontrol.AgentControlCacheStore
import studio.otherstuff.ambulando.core.agentcontrol.AgentControlCachedRecord
import studio.otherstuff.ambulando.core.agentcontrol.AgentControlPayloadJson
import studio.otherstuff.ambulando.core.crypto.AtomicFiles

/**
 * Persists decrypted encrypted-control-plane snapshots and anti-rollback floors in no-backup storage, sealed with a
 * non-exportable Android Keystore AES-256-GCM key bound to [AgentControlBoundary]. Plaintext is never written to disk;
 * tampered or foreign-device files fail closed as empty cache.
 */
internal class KeystoreAgentControlCache(
    private val directory: File,
    boxFactory: () -> KeystoreBox = { KeystoreBox(ALIAS, unlockedDeviceRequired = false) },
) : AgentControlCacheStore {
    private val box by lazy(boxFactory)

    private fun file(boundary: AgentControlBoundary): File {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(boundary.storageKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(directory, "$hash.acp")
    }

    private fun aad(boundary: AgentControlBoundary): ByteArray =
        ("agent-control-cache\u0000" + boundary.storageKey).toByteArray(Charsets.UTF_8)

    @Synchronized
    override fun read(boundary: AgentControlBoundary): AgentControlCachedRecord? {
        val f = file(boundary)
        if (!f.exists()) return null
        val plain = try {
            box.open(f.readBytes(), aad(boundary))
        } catch (_: Exception) {
            return null
        }
        return try {
            AgentControlPayloadJson.decodeFromString(AgentControlCachedRecord.serializer(), plain.decodeToString())
        } catch (_: Exception) {
            null
        } finally {
            plain.fill(0)
        }
    }

    @Synchronized
    override fun write(boundary: AgentControlBoundary, record: AgentControlCachedRecord) {
        val body = AgentControlPayloadJson.encodeToString(AgentControlCachedRecord.serializer(), record)
            .toByteArray(Charsets.UTF_8)
        try {
            directory.mkdirs()
            AtomicFiles.write(file(boundary), box.seal(body, aad(boundary)))
        } finally {
            body.fill(0)
        }
    }

    @Synchronized
    override fun clear(boundary: AgentControlBoundary) {
        file(boundary).delete()
    }

    companion object {
        const val ALIAS = "studio.otherstuff.ambulando.android.agent-control-cache.v1"
    }
}
