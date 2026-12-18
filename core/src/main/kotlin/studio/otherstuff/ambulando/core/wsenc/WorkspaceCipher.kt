package studio.otherstuff.ambulando.core.wsenc

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** Raised whenever protected content cannot be produced or read. Callers keep the work pending; they never send or show plaintext. */
sealed class WorkspaceEncryptionException(message: String) : Exception(message) {
    /** The key for [epoch] is not held yet. Background sync waits and retries after the next grant fetch. */
    class KeyMissing(val epoch: Long) : WorkspaceEncryptionException("workspace key for epoch $epoch is not available")
    /** A write was prepared under an epoch older than the workspace's current one. */
    class StaleEpoch(val epoch: Long, val current: Long) : WorkspaceEncryptionException("epoch $epoch is older than current $current")
    class Invalid(message: String) : WorkspaceEncryptionException(message)
}

/** What a ciphertext is bound to. Any mismatch on open makes authentication fail. */
data class EncryptionContext(val workspaceId: String, val epoch: Long, val type: String, val contextId: String) {
    init {
        require(workspaceId.isNotEmpty() && type.isNotEmpty()) { "workspace and type are required" }
        require(epoch >= 1) { "epoch starts at 1" }
    }

    fun associatedData(): ByteArray =
        JsonArray(listOf(JsonPrimitive(DOMAIN), JsonPrimitive(VERSION), JsonPrimitive(workspaceId), JsonPrimitive(epoch.toString()), JsonPrimitive(type), JsonPrimitive(contextId)))
            .toString().toByteArray(Charsets.UTF_8)

    companion object {
        const val DOMAIN = "ambulando-workspace-encryption"
        const val VERSION = "1"
    }
}

/**
 * AES-256-GCM with a fresh random 96-bit nonce per message. Envelope: version byte (1) || nonce(12) || ciphertext+tag.
 * The workspace epoch key is used directly; the context is authenticated as AAD.
 */
object WorkspaceCipher {
    const val KEY_BYTES = 32
    const val NONCE_BYTES = 12
    private const val ENVELOPE_VERSION: Byte = 1
    private val random = SecureRandom()

    fun newKey(): ByteArray = ByteArray(KEY_BYTES).also(random::nextBytes)

    fun seal(key: ByteArray, context: EncryptionContext, plaintext: ByteArray): ByteArray {
        requireKey(key)
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(context.associatedData())
        return byteArrayOf(ENVELOPE_VERSION) + nonce + cipher.doFinal(plaintext)
    }

    fun open(key: ByteArray, context: EncryptionContext, envelope: ByteArray): ByteArray {
        requireKey(key)
        if (envelope.size < 1 + NONCE_BYTES + 16 || envelope[0] != ENVELOPE_VERSION) throw WorkspaceEncryptionException.Invalid("unrecognised envelope")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, envelope, 1, NONCE_BYTES))
        cipher.updateAAD(context.associatedData())
        return try {
            cipher.doFinal(envelope, 1 + NONCE_BYTES, envelope.size - 1 - NONCE_BYTES)
        } catch (e: AEADBadTagException) {
            throw WorkspaceEncryptionException.Invalid("authentication failed")
        }
    }

    fun sealText(key: ByteArray, context: EncryptionContext, text: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(seal(key, context, text.toByteArray(Charsets.UTF_8)))

    fun openText(key: ByteArray, context: EncryptionContext, encoded: String): String {
        val bytes = try { Base64.getUrlDecoder().decode(encoded) } catch (e: IllegalArgumentException) { throw WorkspaceEncryptionException.Invalid("bad encoding") }
        return open(key, context, bytes).toString(Charsets.UTF_8)
    }

    private fun requireKey(key: ByteArray) {
        if (key.size != KEY_BYTES) throw WorkspaceEncryptionException.Invalid("workspace key must be 32 bytes")
    }
}
