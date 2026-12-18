package studio.otherstuff.ambulando.core.wsenc

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Raised whenever protected content cannot be produced or read. Callers keep the work pending; they never send or show plaintext. */
sealed class WorkspaceEncryptionException(message: String) : Exception(message) {
    /** The key for [epoch] is not held yet. Background sync waits and retries after the next state/key refresh. */
    class KeyMissing(val epoch: Long) : WorkspaceEncryptionException("workspace key for epoch $epoch is not available")
    class Invalid(message: String) : WorkspaceEncryptionException(message)
}

/**
 * Binds a ciphertext to workspace, epoch, record type and record context (`nstack-sync-v1`, protocol section 2.2).
 * Validation mirrors NStack's reference `syncAad`: lowercase workspace UUID, known type, epoch in 1..2^31-1, and a
 * non-empty context without control characters.
 */
data class EncryptionContext(val workspaceId: String, val epoch: Long, val type: String, val context: String) {
    init {
        fun bad(why: String): Nothing = throw WorkspaceEncryptionException.Invalid(why)
        if (!UUID.matches(workspaceId)) bad("workspaceId must be a lowercase UUID")
        if (type !in TYPES) bad("unknown type")
        if (epoch < 1 || epoch > MAX_EPOCH) bad("epoch must be a positive integer")
        if (context.isEmpty() || context.any { it == '\n' || it == '\r' || it == '\u0000' }) bad("context is empty or contains control characters")
    }

    fun associatedData(): ByteArray = listOf(PROTOCOL, workspaceId, epoch.toString(), type, context).joinToString("\n").toByteArray(Charsets.UTF_8)

    companion object {
        const val PROTOCOL = "nstack-sync-v1"
        const val MAX_EPOCH = 2147483647L
        val TYPES = setOf("message", "doc", "task", "file", "comment", "thread", "reaction", "profile", "filemeta", "folder")
        private val UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        private fun uuid(vararg ids: String) { if (ids.any { !UUID.matches(it) }) throw WorkspaceEncryptionException.Invalid("ids must be lowercase UUIDs") }
        /** `<channel>:<record>`; ids must be lowercase UUIDs, like the reference `syncRecordContext`. */
        private fun record(channelId: String, recordId: String): String { uuid(channelId, recordId); return "$channelId:$recordId" }
        /** `<first>:<second>` for comments (parent:comment) and reactions (target:reaction), like `syncPairContext`. */
        fun pair(firstId: String, secondId: String): String { uuid(firstId, secondId); return "$firstId:$secondId" }
        fun message(workspaceId: String, epoch: Long, channelId: String, messageId: String) = EncryptionContext(workspaceId, epoch, "message", record(channelId, messageId))
        fun doc(workspaceId: String, epoch: Long, channelId: String, docId: String) = EncryptionContext(workspaceId, epoch, "doc", record(channelId, docId))
        fun task(workspaceId: String, epoch: Long, channelId: String, taskId: String) = EncryptionContext(workspaceId, epoch, "task", record(channelId, taskId))
        fun file(workspaceId: String, epoch: Long, storageObjectId: String) = EncryptionContext(workspaceId, epoch, "file", storageObjectId)
        fun thread(workspaceId: String, epoch: Long, channelId: String, threadId: String) = EncryptionContext(workspaceId, epoch, "thread", record(channelId, threadId))
        fun fileMeta(workspaceId: String, epoch: Long, channelId: String, fileId: String) = EncryptionContext(workspaceId, epoch, "filemeta", record(channelId, fileId))
        fun folder(workspaceId: String, epoch: Long, channelId: String, folderId: String) = EncryptionContext(workspaceId, epoch, "folder", record(channelId, folderId))
        /** `<parent task|doc|file id>:<comment id>`. */
        fun comment(workspaceId: String, epoch: Long, parentId: String, commentId: String) = EncryptionContext(workspaceId, epoch, "comment", pair(parentId, commentId))
        /** `<target id>:<reaction id>`. */
        fun reaction(workspaceId: String, epoch: Long, targetId: String, reactionId: String) = EncryptionContext(workspaceId, epoch, "reaction", pair(targetId, reactionId))
        fun profile(workspaceId: String, epoch: Long, actorId: String) = EncryptionContext(workspaceId, epoch, "profile", pair(workspaceId, actorId))
    }
}

/** `{"v":1,"alg":"A256GCM","epoch":E,"nonce":"..","ct":".."}` with unpadded base64url fields. */
class SyncEnvelope(val epoch: Long, val nonce: ByteArray, val ciphertext: ByteArray) {
    /** Canonical JSON in the protocol's key order with no whitespace. Safe to hash, sign and send verbatim. */
    fun canonicalJson(): String = """{"v":1,"alg":"A256GCM","epoch":$epoch,"nonce":"${b64(nonce)}","ct":"${b64(ciphertext)}"}"""

    fun sha256Hex(): String = MessageDigest.getInstance("SHA-256").digest(canonicalJson().toByteArray()).joinToString("") { "%02x".format(it) }

    /** The string a chat instruction signature covers in place of the plaintext (section 2.5). */
    fun signedBody(): String = "${EncryptionContext.PROTOCOL}:${sha256Hex()}"

    companion object {
        private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        fun parse(json: JsonObject): SyncEnvelope {
            fun fail(): Nothing = throw WorkspaceEncryptionException.Invalid("malformed envelope")
            if (json.keys != setOf("v", "alg", "epoch", "nonce", "ct")) fail()
            fun prim(k: String) = (json[k] as? JsonPrimitive) ?: fail()
            if (prim("v").isString || prim("v").content != "1") fail()
            if (!prim("alg").isString || prim("alg").content != "A256GCM") fail()
            val epochPrim = prim("epoch")
            val epoch = epochPrim.content.toLongOrNull()?.takeIf { it in 1..EncryptionContext.MAX_EPOCH && !epochPrim.isString } ?: fail()
            fun decode(k: String): ByteArray {
                val p = prim(k); if (!p.isString) fail()
                val bytes = try { Base64.getUrlDecoder().decode(p.content) } catch (e: IllegalArgumentException) { fail() }
                if (b64(bytes) != p.content) fail()
                return bytes
            }
            val nonce = decode("nonce"); if (nonce.size != WorkspaceCipher.NONCE_BYTES) fail()
            val ct = decode("ct"); if (ct.size < 17 || ct.size > WorkspaceCipher.MAX_RECORD_CT_BYTES) fail()
            return SyncEnvelope(epoch, nonce, ct)
        }
    }
}

/** AES-256-GCM, fresh random 96-bit nonce per encryption, 128-bit tag appended to the ciphertext. */
object WorkspaceCipher {
    const val KEY_BYTES = 32
    const val NONCE_BYTES = 12
    private const val TAG = 16
    const val MAX_RECORD_CT_BYTES = 1024 * 1024
    private const val BLOB_HEADER = 8 + 4 + NONCE_BYTES

    /** Container size for [plaintextSize] bytes (header, ciphertext and tag), known before encrypting. */
    fun sealedBlobSize(plaintextSize: Int): Long = (BLOB_HEADER + plaintextSize + TAG).toLong()
    private val MAGIC = byteArrayOf(0x4e, 0x53, 0x53, 0x59, 0x4e, 0x43, 0x31, 0x00) // "NSSYNC1\0"
    private val random = SecureRandom()

    fun newKey(): ByteArray = ByteArray(KEY_BYTES).also(random::nextBytes)

    /** Production entry point: the nonce is always generated here. */
    fun seal(key: ByteArray, context: EncryptionContext, plaintext: ByteArray): SyncEnvelope =
        sealWithNonce(key, context, plaintext, ByteArray(NONCE_BYTES).also(random::nextBytes))

    /** Only for known-answer vector tests. Never call with a caller-chosen nonce in production. */
    internal fun sealWithNonce(key: ByteArray, context: EncryptionContext, plaintext: ByteArray, nonce: ByteArray): SyncEnvelope {
        requireKey(key)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(context.associatedData())
        return SyncEnvelope(context.epoch, nonce, cipher.doFinal(plaintext))
    }

    fun open(key: ByteArray, context: EncryptionContext, envelope: SyncEnvelope): ByteArray {
        requireKey(key)
        if (envelope.epoch != context.epoch) throw WorkspaceEncryptionException.Invalid("epoch mismatch")
        return decrypt(key, context, envelope.nonce, envelope.ciphertext)
    }

    private fun decrypt(key: ByteArray, context: EncryptionContext, nonce: ByteArray, ct: ByteArray): ByteArray {
        if (nonce.size != NONCE_BYTES || ct.size < TAG) throw WorkspaceEncryptionException.Invalid("malformed ciphertext")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(context.associatedData())
        return try { cipher.doFinal(ct) } catch (e: AEADBadTagException) { throw WorkspaceEncryptionException.Invalid("authentication failed") }
    }

    /** File container (section 2.4): magic, epoch u32 BE, nonce, ciphertext||tag. Context type is `file`, bound to the object id. */
    fun sealBlob(key: ByteArray, workspaceId: String, epoch: Long, storageObjectId: String, plaintext: ByteArray): ByteArray =
        sealBlobWithNonce(key, workspaceId, epoch, storageObjectId, plaintext, ByteArray(NONCE_BYTES).also(random::nextBytes))

    internal fun sealBlobWithNonce(key: ByteArray, workspaceId: String, epoch: Long, storageObjectId: String, plaintext: ByteArray, nonce: ByteArray): ByteArray {
        if (epoch !in 1..EncryptionContext.MAX_EPOCH) throw WorkspaceEncryptionException.Invalid("epoch out of range for blob")
        val e = sealWithNonce(key, EncryptionContext.file(workspaceId, epoch, storageObjectId), plaintext, nonce)
        return ByteBuffer.allocate(BLOB_HEADER + e.ciphertext.size).put(MAGIC).putInt(epoch.toInt()).put(nonce).put(e.ciphertext).array()
    }

    /** The epoch a blob declares, so the caller can select the right historical key before [openBlob]. */
    fun blobEpoch(blob: ByteArray): Long {
        if (blob.size < BLOB_HEADER + TAG || !blob.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) throw WorkspaceEncryptionException.Invalid("unrecognised blob")
        return (ByteBuffer.wrap(blob, MAGIC.size, 4).int.toLong() and 0xFFFFFFFFL).also { if (it < 1 || it > EncryptionContext.MAX_EPOCH) throw WorkspaceEncryptionException.Invalid("blob epoch out of range") }
    }

    fun openBlob(key: ByteArray, workspaceId: String, storageObjectId: String, blob: ByteArray): ByteArray {
        requireKey(key)
        val epoch = blobEpoch(blob)
        return decrypt(key, EncryptionContext.file(workspaceId, epoch, storageObjectId), blob.copyOfRange(12, BLOB_HEADER), blob.copyOfRange(BLOB_HEADER, blob.size))
    }

    private fun requireKey(key: ByteArray) {
        if (key.size != KEY_BYTES) throw WorkspaceEncryptionException.Invalid("workspace key must be 32 bytes")
    }
}
