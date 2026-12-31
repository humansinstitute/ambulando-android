package studio.otherstuff.ambulando.core.agentcontrol

import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrEvent
import studio.otherstuff.ambulando.core.nostr.NostrEventTemplate
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.nostr.NostrSerialization
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.nostr.SignatureVerifier
import studio.otherstuff.ambulando.core.wsenc.SyncEnvelope

/** Raised when an encrypted agent control plane payload, key wrap, policy or signature fails validation. */
sealed class AgentControlCryptoException(val code: String, message: String) : Exception(message) {
    class InvalidEnvelope(message: String) : AgentControlCryptoException("invalid_sync_envelope", message)
    class EnvelopeTooLarge(message: String) : AgentControlCryptoException("sync_envelope_too_large", message)
    class InvalidWrappedKey(message: String) : AgentControlCryptoException("invalid_wrapped_key", message)
    class InvalidSignature(message: String) : AgentControlCryptoException("invalid_signature", message)
    class InvalidPolicy(message: String) : AgentControlCryptoException("invalid_policy", message)
    class DecryptionFailed(message: String) : AgentControlCryptoException("sync_decrypt_failed", message)
}

enum class AgentControlSlot(val wire: String) {
    DEVICE("device"),
    DESIRED("desired"),
    REPORTED("reported");

    companion object {
        fun fromWire(value: String): AgentControlSlot? = entries.firstOrNull { it.wire == value }
    }
}

enum class AgentControlState(val wire: String) {
    ACTIVE("active"),
    PENDING_OWNER_APPROVAL("pending_owner_approval"),
    REMOVED("removed");

    companion object {
        fun fromWire(value: String): AgentControlState? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * Exact kind `33362` desired-slot proof mode (Rev 1 Section 2.3 + Strengthened A amendment).
 * Tag order after `device` is strict and non-interchangeable across routes.
 */
sealed interface DesiredProofMode {
    /** Ordinary `POST /agents` or `PUT /desired` (7 tags total, no extra tags). */
    data object Standard : DesiredProofMode

    /** Removal `PUT /desired` (`state == "removed"`, appends `["state","removed"]`, 8 tags total). */
    data object Remove : DesiredProofMode

    /**
     * Rotation reseal `POST /rotate` (required for EVERY rotated `desired`, whether `active` or `pending_owner_approval`).
     * Appends exact ordered tags: `["purpose","reseal"]`, `["state", state.wire]`,
     * `["origin_signer", originSignerNpub]`, `["origin_id", originEventId]` (11 tags total).
     */
    data class Reseal(
        val state: AgentControlState,
        val originSignerNpub: String,
        val originEventId: String,
    ) : DesiredProofMode {
        init {
            if (state != AgentControlState.ACTIVE && state != AgentControlState.PENDING_OWNER_APPROVAL) {
                throw AgentControlCryptoException.InvalidSignature("reseal state must be active or pending_owner_approval")
            }
            if (!NostrKeys.isValidNpub(originSignerNpub)) {
                throw AgentControlCryptoException.InvalidSignature("origin_signer must be a canonical lowercase npub")
            }
            if (!AgentControlCrypto.isLowerHex64(originEventId)) {
                throw AgentControlCryptoException.InvalidSignature("origin_id must be a 64-char lowercase hex event id")
            }
        }
    }

    /**
     * Explicit owner approval `PUT /desired` (`pending_owner_approval -> active`).
     * Appends exact ordered tags: `["purpose","approve"]`, `["proposal_id", proposalId]` (9 tags total).
     */
    data class Approve(val proposalId: String) : DesiredProofMode {
        init {
            if (!AgentControlCrypto.isLowerHex64(proposalId)) {
                throw AgentControlCryptoException.InvalidSignature("proposal_id must be a 64-char lowercase hex event id")
            }
        }
    }
}

/** Allowed delegate scopes in their canonical order (`read`, `configure`, `create_agent`). */
enum class DelegateScope(val wire: String) {
    READ("read"),
    CONFIGURE("configure"),
    CREATE_AGENT("create_agent");

    companion object {
        fun fromWire(value: String): DelegateScope? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * AAD binding for `nstack-agent-cp-v1`:
 * ```
 * nstack-agent-cp-v1
 * <owner_npub>
 * <epoch>
 * <slot_type>
 * <subject_id>:<rev>
 * ```
 */
data class AgentControlAad(
    val ownerNpub: String,
    val epoch: Long,
    val slot: AgentControlSlot,
    val subjectId: String,
    val rev: Long,
) {
    init {
        if (!NostrKeys.isValidNpub(ownerNpub)) {
            throw AgentControlCryptoException.InvalidEnvelope("owner_npub must be a canonical lowercase npub")
        }
        if (epoch !in 1..AgentControlCrypto.MAX_EPOCH) {
            throw AgentControlCryptoException.InvalidEnvelope("epoch must be a positive 32-bit integer")
        }
        if (rev < 1) {
            throw AgentControlCryptoException.InvalidEnvelope("rev must be a positive integer")
        }
        when (slot) {
            AgentControlSlot.DEVICE -> if (!NostrKeys.isValidNpub(subjectId)) {
                throw AgentControlCryptoException.InvalidEnvelope("device subject_id must be a canonical lowercase npub")
            }
            AgentControlSlot.DESIRED, AgentControlSlot.REPORTED -> if (!AgentControlCrypto.isLowerUuid(subjectId)) {
                throw AgentControlCryptoException.InvalidEnvelope("agent subject_id must be a lowercase UUID")
            }
        }
    }

    fun associatedData(): ByteArray =
        "${AgentControlCrypto.PROTOCOL}\n$ownerNpub\n$epoch\n${slot.wire}\n$subjectId:$rev".toByteArray(Charsets.UTF_8)
}

/** One delegate entry inside the owner-signed delegation policy. */
data class DelegateEntry(
    val npub: String,
    val scopes: List<DelegateScope>,
    val allowedDevices: List<String>,
    val allowHostEscalation: Boolean = false,
    val expiresAt: String? = null,
) {
    fun normalized(): DelegateEntry {
        if (!NostrKeys.isValidNpub(npub)) {
            throw AgentControlCryptoException.InvalidPolicy("delegate npub must be a canonical lowercase npub")
        }
        if (scopes.isEmpty()) {
            throw AgentControlCryptoException.InvalidPolicy("delegate scopes must not be empty")
        }
        if (scopes.toSet().size != scopes.size) {
            throw AgentControlCryptoException.InvalidPolicy("delegate scopes must not contain duplicates")
        }
        // Canonical scope order: read, configure, create_agent (present entries only; never alphabetical).
        val orderedScopes = DelegateScope.entries.filter { it in scopes }
        if (allowedDevices.isEmpty()) {
            throw AgentControlCryptoException.InvalidPolicy("allowed_devices must not be empty")
        }
        if (allowedDevices.toSet().size != allowedDevices.size) {
            throw AgentControlCryptoException.InvalidPolicy("allowed_devices must not contain duplicates")
        }
        if (allowedDevices.size > AgentControlCrypto.MAX_ALLOWED_DEVICES) {
            throw AgentControlCryptoException.InvalidPolicy("allowed_devices exceeds maximum (${AgentControlCrypto.MAX_ALLOWED_DEVICES})")
        }
        val orderedDevices = if ("*" in allowedDevices) {
            if (allowedDevices.size != 1) {
                throw AgentControlCryptoException.InvalidPolicy("wildcard '*' in allowed_devices must appear alone")
            }
            listOf("*")
        } else {
            allowedDevices.forEach { dev ->
                if (!NostrKeys.isValidNpub(dev)) {
                    throw AgentControlCryptoException.InvalidPolicy("allowed_devices entry must be '*' or a canonical lowercase npub")
                }
            }
            allowedDevices.sorted()
        }
        if (expiresAt != null) {
            if (!AgentControlCrypto.isCanonicalUtcSecond(expiresAt)) {
                throw AgentControlCryptoException.InvalidPolicy("expires_at must be null or UTC YYYY-MM-DDTHH:mm:ssZ")
            }
        }
        return DelegateEntry(npub, orderedScopes, orderedDevices, allowHostEscalation, expiresAt)
    }

    fun isExpired(now: Instant = Instant.now()): Boolean =
        expiresAt != null && !Instant.parse(expiresAt).isAfter(now)

    fun allowsDevice(deviceNpub: String): Boolean =
        allowedDevices.contains("*") || allowedDevices.contains(deviceNpub)
}

/** Owner-signed delegation policy (`agent_cp_accounts.delegation_policy_json`). */
data class DelegationPolicy(
    val v: Int = 1,
    val ownerNpub: String,
    val policyRev: Long,
    val delegates: List<DelegateEntry>,
) {
    fun normalized(): DelegationPolicy {
        if (v != 1) throw AgentControlCryptoException.InvalidPolicy("policy v must be 1")
        if (!NostrKeys.isValidNpub(ownerNpub)) {
            throw AgentControlCryptoException.InvalidPolicy("policy owner_npub must be a canonical lowercase npub")
        }
        if (policyRev < 1) {
            throw AgentControlCryptoException.InvalidPolicy("policy_rev must be a positive integer")
        }
        if (delegates.size > AgentControlCrypto.MAX_DELEGATES) {
            throw AgentControlCryptoException.InvalidPolicy("delegates exceeds maximum (${AgentControlCrypto.MAX_DELEGATES})")
        }
        val seen = HashSet<String>()
        val normDelegates = delegates.map { entry ->
            val n = entry.normalized()
            if (n.npub == ownerNpub) {
                throw AgentControlCryptoException.InvalidPolicy("owner_npub cannot appear as a delegate")
            }
            if (!seen.add(n.npub)) {
                throw AgentControlCryptoException.InvalidPolicy("duplicate delegate npub: ${n.npub}")
            }
            n
        }.sortedBy { it.npub }
        return DelegationPolicy(1, ownerNpub, policyRev, normDelegates)
    }

    /**
     * Compact UTF-8 canonical JSON matching the cross-client contract:
     * Keys in exact order `v,owner_npub,policy_rev,delegates`; delegate keys in exact order
     * `npub,scopes,allowed_devices,allow_host_escalation,expires_at`; delegates sorted by `npub` ASCII ascending;
     * `allowed_devices` sorted ASCII ascending (`"*"` alone); `scopes` in `read,configure,create_agent` order.
     */
    fun canonicalJson(): String {
        val norm = normalized()
        val sb = StringBuilder()
        sb.append("{\"v\":1,\"owner_npub\":")
        sb.append(NostrSerialization.quote(norm.ownerNpub))
        sb.append(",\"policy_rev\":")
        sb.append(norm.policyRev)
        sb.append(",\"delegates\":[")
        norm.delegates.forEachIndexed { idx, d ->
            if (idx > 0) sb.append(',')
            sb.append("{\"npub\":")
            sb.append(NostrSerialization.quote(d.npub))
            sb.append(",\"scopes\":[")
            d.scopes.forEachIndexed { sIdx, scope ->
                if (sIdx > 0) sb.append(',')
                sb.append(NostrSerialization.quote(scope.wire))
            }
            sb.append("],\"allowed_devices\":[")
            d.allowedDevices.forEachIndexed { dIdx, dev ->
                if (dIdx > 0) sb.append(',')
                sb.append(NostrSerialization.quote(dev))
            }
            sb.append("],\"allow_host_escalation\":")
            sb.append(if (d.allowHostEscalation) "true" else "false")
            sb.append(",\"expires_at\":")
            if (d.expiresAt == null) sb.append("null") else sb.append(NostrSerialization.quote(d.expiresAt))
            sb.append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    fun toJsonObject(): JsonObject = Json.parseToJsonElement(canonicalJson()).jsonObject

    fun sha256Hex(): String = Sha256Hex.of(canonicalJson())

    fun activeDelegates(now: Instant = Instant.now()): List<DelegateEntry> =
        normalized().delegates.filter { !it.isExpired(now) }

    companion object {
        fun empty(ownerNpub: String, policyRev: Long = 1L): DelegationPolicy =
            DelegationPolicy(1, ownerNpub, policyRev, emptyList()).normalized()

        /** Parses a wire `delegation_policy` JSON object strictly, rejecting unknown keys or invalid order/duplicates. */
        fun parse(obj: JsonObject, expectedOwnerNpub: String? = null): DelegationPolicy {
            val allowedTop = setOf("v", "owner_npub", "policy_rev", "delegates")
            if (obj.keys != allowedTop) {
                throw AgentControlCryptoException.InvalidPolicy("policy must have exact keys v, owner_npub, policy_rev, delegates")
            }
            val vPrim = obj["v"] as? JsonPrimitive
                ?: throw AgentControlCryptoException.InvalidPolicy("policy.v missing")
            if (vPrim.isString || vPrim.longOrNull != 1L) {
                throw AgentControlCryptoException.InvalidPolicy("policy.v must be 1")
            }
            val ownerPrim = obj["owner_npub"] as? JsonPrimitive
                ?: throw AgentControlCryptoException.InvalidPolicy("policy.owner_npub missing")
            if (!ownerPrim.isString) throw AgentControlCryptoException.InvalidPolicy("policy.owner_npub must be a string")
            val owner = ownerPrim.content
            if (expectedOwnerNpub != null && owner != expectedOwnerNpub) {
                throw AgentControlCryptoException.InvalidPolicy("policy.owner_npub does not match owner")
            }
            val revPrim = obj["policy_rev"] as? JsonPrimitive
                ?: throw AgentControlCryptoException.InvalidPolicy("policy.policy_rev missing")
            val rev = revPrim.longOrNull?.takeIf { !revPrim.isString && it >= 1 }
                ?: throw AgentControlCryptoException.InvalidPolicy("policy.policy_rev must be a positive integer")
            val delegatesArr = obj["delegates"] as? JsonArray
                ?: throw AgentControlCryptoException.InvalidPolicy("policy.delegates must be an array")
            val allowedDelKeys = setOf("npub", "scopes", "allowed_devices", "allow_host_escalation", "expires_at")
            val parsedDelegates = delegatesArr.map { el ->
                val dObj = el as? JsonObject
                    ?: throw AgentControlCryptoException.InvalidPolicy("delegate entry must be an object")
                if (dObj.keys != allowedDelKeys) {
                    throw AgentControlCryptoException.InvalidPolicy("delegate must have exact keys npub, scopes, allowed_devices, allow_host_escalation, expires_at")
                }
                val npub = (dObj["npub"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw AgentControlCryptoException.InvalidPolicy("delegate.npub must be a string")
                val scopesArr = dObj["scopes"] as? JsonArray
                    ?: throw AgentControlCryptoException.InvalidPolicy("delegate.scopes must be an array")
                val scopes = scopesArr.map { sEl ->
                    val s = (sEl as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?: throw AgentControlCryptoException.InvalidPolicy("delegate scope must be a string")
                    DelegateScope.fromWire(s)
                        ?: throw AgentControlCryptoException.InvalidPolicy("unknown delegate scope: $s")
                }
                val devicesArr = dObj["allowed_devices"] as? JsonArray
                    ?: throw AgentControlCryptoException.InvalidPolicy("delegate.allowed_devices must be an array")
                val devices = devicesArr.map { devEl ->
                    (devEl as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?: throw AgentControlCryptoException.InvalidPolicy("allowed_devices entry must be a string")
                }
                val escPrim = dObj["allow_host_escalation"] as? JsonPrimitive
                    ?: throw AgentControlCryptoException.InvalidPolicy("delegate.allow_host_escalation missing")
                val esc = escPrim.booleanOrNull?.takeIf { !escPrim.isString }
                    ?: throw AgentControlCryptoException.InvalidPolicy("delegate.allow_host_escalation must be boolean")
                val expEl = dObj["expires_at"]
                val exp = when (expEl) {
                    null, JsonNull -> null
                    is JsonPrimitive -> {
                        if (!expEl.isString) throw AgentControlCryptoException.InvalidPolicy("delegate.expires_at must be string or null")
                        expEl.content
                    }
                    else -> throw AgentControlCryptoException.InvalidPolicy("delegate.expires_at must be string or null")
                }
                DelegateEntry(npub, scopes, devices, esc, exp)
            }
            return DelegationPolicy(1, owner, rev, parsedDelegates).normalized()
        }
    }
}

/**
 * Cryptographic primitives for `nstack-agent-cp-v1`:
 * - AES-256-GCM envelopes identical to `nstack-sync-v1` (with 256 KiB cap) and `nstack-agent-cp-v1` AAD.
 * - NIP-44 v2 key wrapping (`nstack-agent-cp-v1-key\n<owner_npub>\n<epoch>\n<base64url(K)>`).
 * - Kind `33362` Schnorr-signed proofs over slot ciphertexts and canonical delegation policies.
 */
object AgentControlCrypto {
    const val PROTOCOL = "nstack-agent-cp-v1"
    const val KEY_WRAP_HEADER = "nstack-agent-cp-v1-key"
    const val EVENT_KIND = 33362
    const val KEY_BYTES = 32
    const val NONCE_BYTES = 12
    const val TAG_BYTES = 16
    const val MAX_ENVELOPE_CT_BYTES = 256 * 1024
    const val MAX_EPOCH = 2147483647L
    const val MAX_DELEGATES = 100
    const val MAX_ALLOWED_DEVICES = 200

    private val UUID_RE = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    private val HEX64_RE = Regex("^[0-9a-f]{64}$")
    private val UTC_SECOND_RE = Regex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z$")
    private val B64_STD_RE = Regex("^[A-Za-z0-9+/]+={0,2}$")
    private val random = SecureRandom()

    fun isLowerUuid(value: String): Boolean = UUID_RE.matches(value)

    fun isLowerHex64(value: String): Boolean = HEX64_RE.matches(value)

    fun isCanonicalUtcSecond(value: String): Boolean {
        if (!UTC_SECOND_RE.matches(value)) return false
        return runCatching { Instant.parse(value).toString() == value }.getOrDefault(false)
    }

    fun newKey(): ByteArray = ByteArray(KEY_BYTES).also(random::nextBytes)

    fun b64urlEncode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun b64urlDecode(value: String, label: String): ByteArray {
        if (value.isEmpty() || value.length % 4 == 1) {
            throw AgentControlCryptoException.InvalidEnvelope("$label must be canonical unpadded base64url")
        }
        val bytes = try {
            Base64.getUrlDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            throw AgentControlCryptoException.InvalidEnvelope("$label must be canonical unpadded base64url")
        }
        if (b64urlEncode(bytes) != value) {
            throw AgentControlCryptoException.InvalidEnvelope("$label must be canonical unpadded base64url")
        }
        return bytes
    }

    // -------------------------------------------------------------------------
    // Envelope parsing, sealing and opening
    // -------------------------------------------------------------------------

    fun parseEnvelope(json: JsonObject, label: String = "enc"): SyncEnvelope {
        if (json.keys != setOf("v", "alg", "epoch", "nonce", "ct")) {
            throw AgentControlCryptoException.InvalidEnvelope("$label must contain exactly v, alg, epoch, nonce, ct")
        }
        fun prim(k: String) = (json[k] as? JsonPrimitive)
            ?: throw AgentControlCryptoException.InvalidEnvelope("$label.$k missing")
        if (prim("v").isString || prim("v").content != "1") {
            throw AgentControlCryptoException.InvalidEnvelope("$label.v must be 1")
        }
        if (!prim("alg").isString || prim("alg").content != "A256GCM") {
            throw AgentControlCryptoException.InvalidEnvelope("$label.alg must be A256GCM")
        }
        val epochPrim = prim("epoch")
        val epoch = epochPrim.content.toLongOrNull()?.takeIf { it in 1..MAX_EPOCH && !epochPrim.isString }
            ?: throw AgentControlCryptoException.InvalidEnvelope("$label.epoch must be a positive integer")
        val noncePrim = prim("nonce")
        if (!noncePrim.isString) throw AgentControlCryptoException.InvalidEnvelope("$label.nonce must be a string")
        val nonce = b64urlDecode(noncePrim.content, "$label.nonce")
        if (nonce.size != NONCE_BYTES) {
            throw AgentControlCryptoException.InvalidEnvelope("$label.nonce must be 12 bytes")
        }
        val ctPrim = prim("ct")
        if (!ctPrim.isString) throw AgentControlCryptoException.InvalidEnvelope("$label.ct must be a string")
        val ct = b64urlDecode(ctPrim.content, "$label.ct")
        if (ct.size < TAG_BYTES + 1) {
            throw AgentControlCryptoException.InvalidEnvelope("$label.ct must carry ciphertext and 16-byte tag")
        }
        if (ct.size > MAX_ENVELOPE_CT_BYTES) {
            throw AgentControlCryptoException.EnvelopeTooLarge("$label.ct exceeds 256 KiB limit")
        }
        return SyncEnvelope(epoch, nonce, ct)
    }

    fun envelopeToJsonObject(envelope: SyncEnvelope): JsonObject =
        Json.parseToJsonElement(envelope.canonicalJson()).jsonObject

    fun seal(key: ByteArray, aad: AgentControlAad, plaintext: ByteArray): SyncEnvelope =
        sealWithNonce(key, aad, plaintext, ByteArray(NONCE_BYTES).also(random::nextBytes))

    /** Deterministic nonce entry point for cross-platform vector tests only. */
    internal fun sealWithNonce(key: ByteArray, aad: AgentControlAad, plaintext: ByteArray, nonce: ByteArray): SyncEnvelope {
        if (key.size != KEY_BYTES) throw AgentControlCryptoException.InvalidEnvelope("control-plane key must be 32 bytes")
        if (nonce.size != NONCE_BYTES) throw AgentControlCryptoException.InvalidEnvelope("nonce must be 12 bytes")
        if (plaintext.isEmpty()) throw AgentControlCryptoException.InvalidEnvelope("plaintext must not be empty")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad.associatedData())
        val ct = cipher.doFinal(plaintext)
        if (ct.size > MAX_ENVELOPE_CT_BYTES) {
            throw AgentControlCryptoException.EnvelopeTooLarge("sealed envelope exceeds 256 KiB limit")
        }
        return SyncEnvelope(aad.epoch, nonce.copyOf(), ct)
    }

    fun open(key: ByteArray, aad: AgentControlAad, envelope: SyncEnvelope): ByteArray {
        if (key.size != KEY_BYTES) throw AgentControlCryptoException.DecryptionFailed("control-plane key must be 32 bytes")
        if (envelope.epoch != aad.epoch) throw AgentControlCryptoException.InvalidEnvelope("envelope epoch mismatch")
        if (envelope.nonce.size != NONCE_BYTES || envelope.ciphertext.size < TAG_BYTES + 1) {
            throw AgentControlCryptoException.InvalidEnvelope("malformed envelope")
        }
        if (envelope.ciphertext.size > MAX_ENVELOPE_CT_BYTES) {
            throw AgentControlCryptoException.EnvelopeTooLarge("envelope exceeds 256 KiB limit")
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, envelope.nonce))
        cipher.updateAAD(aad.associatedData())
        return try {
            cipher.doFinal(envelope.ciphertext)
        } catch (_: AEADBadTagException) {
            throw AgentControlCryptoException.DecryptionFailed("authentication failed")
        }
    }

    // -------------------------------------------------------------------------
    // NIP-44 v2 Key Wrap / Unwrap
    // -------------------------------------------------------------------------

    fun wrapKeyPlaintext(ownerNpub: String, epoch: Long, key: ByteArray): String {
        if (!NostrKeys.isValidNpub(ownerNpub)) {
            throw AgentControlCryptoException.InvalidWrappedKey("owner_npub must be a canonical lowercase npub")
        }
        if (epoch !in 1..MAX_EPOCH) {
            throw AgentControlCryptoException.InvalidWrappedKey("epoch must be a positive integer")
        }
        if (key.size != KEY_BYTES) {
            throw AgentControlCryptoException.InvalidWrappedKey("key must be 32 bytes")
        }
        return "$KEY_WRAP_HEADER\n$ownerNpub\n$epoch\n${b64urlEncode(key)}"
    }

    fun parseWrappedKeyPlaintext(text: String, expectedOwnerNpub: String, expectedEpoch: Long): ByteArray {
        val parts = text.split("\n")
        if (parts.size != 4 || parts[0] != KEY_WRAP_HEADER || parts[1] != expectedOwnerNpub || parts[2] != expectedEpoch.toString()) {
            throw AgentControlCryptoException.InvalidWrappedKey("wrapped key is bound to a different owner or epoch")
        }
        val key = try {
            b64urlDecode(parts[3], "wrapped_key")
        } catch (e: AgentControlCryptoException) {
            throw AgentControlCryptoException.InvalidWrappedKey(e.message ?: "malformed wrapped key")
        }
        if (key.size != KEY_BYTES) {
            throw AgentControlCryptoException.InvalidWrappedKey("wrapped key must be 32 bytes")
        }
        return key
    }

    /** Structural NIP-44 v2 check mirroring NStack's `assertNip44V2Payload`. */
    fun assertNip44V2Payload(value: String, label: String = "wrapped_key"): String {
        if (value.length !in 132..4096 || !B64_STD_RE.matches(value)) {
            throw AgentControlCryptoException.InvalidWrappedKey("$label must be a NIP-44 v2 payload")
        }
        val bytes = try {
            Base64.getDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            throw AgentControlCryptoException.InvalidWrappedKey("$label must be a NIP-44 v2 payload")
        }
        if (Base64.getEncoder().encodeToString(bytes) != value || bytes.size < 99 || bytes[0] != 2.toByte()) {
            throw AgentControlCryptoException.InvalidWrappedKey("$label must be a NIP-44 v2 payload")
        }
        return value
    }

    suspend fun wrapKey(
        nip44: suspend (peerHex: String, text: String, decrypt: Boolean) -> String,
        recipientNpub: String,
        ownerNpub: String,
        epoch: Long,
        key: ByteArray,
    ): String {
        val recipientHex = NostrKeys.publicKeyHex(recipientNpub)
            ?: throw AgentControlCryptoException.InvalidWrappedKey("recipient_npub is invalid")
        val payload = nip44(recipientHex, wrapKeyPlaintext(ownerNpub, epoch, key), false)
        return assertNip44V2Payload(payload)
    }

    suspend fun unwrapKey(
        nip44: suspend (peerHex: String, text: String, decrypt: Boolean) -> String,
        wrapperNpub: String,
        expectedOwnerNpub: String,
        expectedEpoch: Long,
        wrappedKey: String,
    ): ByteArray {
        assertNip44V2Payload(wrappedKey)
        val wrapperHex = NostrKeys.publicKeyHex(wrapperNpub)
            ?: throw AgentControlCryptoException.InvalidWrappedKey("wrapper_npub is invalid")
        val text = try {
            nip44(wrapperHex, wrappedKey, true)
        } catch (e: AgentControlCryptoException) {
            throw e
        } catch (_: Exception) {
            throw AgentControlCryptoException.InvalidWrappedKey("wrapped key did not authenticate")
        }
        return parseWrappedKeyPlaintext(text, expectedOwnerNpub, expectedEpoch)
    }

    // -------------------------------------------------------------------------
    // Kind 33362 Signed-Over-Ciphertext & Policy Proofs
    // -------------------------------------------------------------------------

    fun slotSignedContent(envelope: SyncEnvelope): String = "$PROTOCOL:${envelope.sha256Hex()}"

    fun slotTags(
        aad: AgentControlAad,
        deviceNpub: String? = null,
        desiredMode: DesiredProofMode = DesiredProofMode.Standard,
    ): List<List<String>> {
        val tags = mutableListOf(
            listOf("protocol", PROTOCOL),
            listOf("owner", aad.ownerNpub),
            listOf("slot", aad.slot.wire),
            listOf("subject", aad.subjectId),
            listOf("epoch", aad.epoch.toString()),
            listOf("rev", aad.rev.toString()),
        )
        if (aad.slot == AgentControlSlot.DESIRED || aad.slot == AgentControlSlot.REPORTED) {
            if (deviceNpub == null || !NostrKeys.isValidNpub(deviceNpub)) {
                throw AgentControlCryptoException.InvalidSignature("device tag requires a canonical lowercase device_npub")
            }
            tags += listOf("device", deviceNpub)
        }
        if (aad.slot == AgentControlSlot.DESIRED) {
            when (desiredMode) {
                DesiredProofMode.Standard -> Unit
                DesiredProofMode.Remove -> tags += listOf("state", AgentControlState.REMOVED.wire)
                is DesiredProofMode.Reseal -> {
                    tags += listOf("purpose", "reseal")
                    tags += listOf("state", desiredMode.state.wire)
                    tags += listOf("origin_signer", desiredMode.originSignerNpub)
                    tags += listOf("origin_id", desiredMode.originEventId)
                }
                is DesiredProofMode.Approve -> {
                    tags += listOf("purpose", "approve")
                    tags += listOf("proposal_id", desiredMode.proposalId)
                }
            }
        }
        return tags
    }

    fun slotEventTemplate(
        aad: AgentControlAad,
        envelope: SyncEnvelope,
        deviceNpub: String? = null,
        desiredMode: DesiredProofMode = DesiredProofMode.Standard,
        createdAt: Long = System.currentTimeMillis() / 1000,
    ): NostrEventTemplate {
        if (envelope.epoch != aad.epoch) {
            throw AgentControlCryptoException.InvalidSignature("envelope epoch does not match AAD epoch")
        }
        return NostrEventTemplate(
            kind = EVENT_KIND,
            tags = slotTags(aad, deviceNpub, desiredMode),
            content = slotSignedContent(envelope),
            createdAt = createdAt,
        )
    }

    suspend fun signSlot(
        signer: EventSigner,
        aad: AgentControlAad,
        envelope: SyncEnvelope,
        deviceNpub: String? = null,
        desiredMode: DesiredProofMode = DesiredProofMode.Standard,
        createdAt: Long = System.currentTimeMillis() / 1000,
    ): NostrEvent = signer.sign(slotEventTemplate(aad, envelope, deviceNpub, desiredMode, createdAt))

    fun verifySlotSignature(
        event: NostrEvent,
        expectedSignerNpub: String,
        aad: AgentControlAad,
        envelope: SyncEnvelope,
        deviceNpub: String? = null,
        desiredMode: DesiredProofMode = DesiredProofMode.Standard,
    ) {
        val expectedPubkey = NostrKeys.publicKeyHex(expectedSignerNpub)
            ?: throw AgentControlCryptoException.InvalidSignature("expected signer npub is invalid")
        if (event.kind != EVENT_KIND) {
            throw AgentControlCryptoException.InvalidSignature("signature event kind must be $EVENT_KIND")
        }
        if (event.pubkey.lowercase() != expectedPubkey) {
            throw AgentControlCryptoException.InvalidSignature("signature pubkey does not match expected signer")
        }
        val expectedContent = slotSignedContent(envelope)
        if (event.content != expectedContent) {
            throw AgentControlCryptoException.InvalidSignature("signature content digest does not match envelope")
        }
        val expectedTags = slotTags(aad, deviceNpub, desiredMode)
        assertExactOrderedTags(event.tags, expectedTags, "slot")
        if (!SignatureVerifier.verify(event)) {
            throw AgentControlCryptoException.InvalidSignature("Nostr Schnorr signature verification failed")
        }
    }

    /** Verifies an original unrotated desired event preserved as `desired_origin_sig` across rotations. */
    fun verifyOriginDesiredEvent(
        event: NostrEvent,
        expectedSignerNpub: String,
        ownerNpub: String,
        agentId: String,
        deviceNpub: String,
    ) {
        val expectedPubkey = NostrKeys.publicKeyHex(expectedSignerNpub)
            ?: throw AgentControlCryptoException.InvalidSignature("origin signer npub is invalid")
        if (event.kind != EVENT_KIND) {
            throw AgentControlCryptoException.InvalidSignature("origin signature kind must be $EVENT_KIND")
        }
        if (event.pubkey.lowercase() != expectedPubkey) {
            throw AgentControlCryptoException.InvalidSignature("origin signature pubkey does not match desired_signer_npub")
        }
        if (!event.content.startsWith("$PROTOCOL:") || !isLowerHex64(event.content.removePrefix("$PROTOCOL:"))) {
            throw AgentControlCryptoException.InvalidSignature("origin signature content must be a valid envelope digest")
        }
        // Must have exact base 7 tags (or 9 if originally an owner approve event), never a reseal/removed event.
        if (event.tags.size != 7 && event.tags.size != 9) {
            throw AgentControlCryptoException.InvalidSignature("origin signature tags have unexpected count")
        }
        if (event.tags[0] != listOf("protocol", PROTOCOL) ||
            event.tags[1] != listOf("owner", ownerNpub) ||
            event.tags[2] != listOf("slot", AgentControlSlot.DESIRED.wire) ||
            event.tags[3] != listOf("subject", agentId) ||
            event.tags[4].size != 2 || event.tags[4][0] != "epoch" || event.tags[4][1].toLongOrNull()?.let { it >= 1 } != true ||
            event.tags[5].size != 2 || event.tags[5][0] != "rev" || event.tags[5][1].toLongOrNull()?.let { it >= 1 } != true ||
            event.tags[6] != listOf("device", deviceNpub)
        ) {
            throw AgentControlCryptoException.InvalidSignature("origin signature base tags mismatch")
        }
        if (event.tags.size == 9) {
            if (event.tags[7] != listOf("purpose", "approve") ||
                event.tags[8].size != 2 || event.tags[8][0] != "proposal_id" || !isLowerHex64(event.tags[8][1])
            ) {
                throw AgentControlCryptoException.InvalidSignature("origin signature extra tags invalid")
            }
        }
        if (!SignatureVerifier.verify(event)) {
            throw AgentControlCryptoException.InvalidSignature("origin signature Schnorr verification failed")
        }
    }

    /** Strict exact-order tag equality: rejects missing, extra, duplicate, or reordered tags. */
    private fun assertExactOrderedTags(actual: List<List<String>>, expected: List<List<String>>, label: String) {
        if (actual.size != expected.size) {
            throw AgentControlCryptoException.InvalidSignature("$label signature tags do not match expected tags")
        }
        val seenKeys = HashSet<String>(actual.size)
        for (i in actual.indices) {
            val tag = actual[i]
            if (tag.size != 2) throw AgentControlCryptoException.InvalidSignature("$label signature contains malformed tag")
            if (!seenKeys.add(tag[0])) {
                throw AgentControlCryptoException.InvalidSignature("$label signature contains duplicate tag: ${tag[0]}")
            }
            if (tag != expected[i]) {
                throw AgentControlCryptoException.InvalidSignature("$label signature tag at index $i mismatch")
            }
        }
    }

    fun policySignedContent(policy: DelegationPolicy): String = "$PROTOCOL:policy:${policy.sha256Hex()}"

    fun policyTags(policy: DelegationPolicy): List<List<String>> {
        val norm = policy.normalized()
        return listOf(
            listOf("protocol", PROTOCOL),
            listOf("owner", norm.ownerNpub),
            listOf("slot", "policy"),
            listOf("policy_rev", norm.policyRev.toString()),
        )
    }

    fun policyEventTemplate(
        policy: DelegationPolicy,
        createdAt: Long = System.currentTimeMillis() / 1000,
    ): NostrEventTemplate {
        val norm = policy.normalized()
        return NostrEventTemplate(
            kind = EVENT_KIND,
            tags = policyTags(norm),
            content = policySignedContent(norm),
            createdAt = createdAt,
        )
    }

    suspend fun signPolicy(
        signer: EventSigner,
        policy: DelegationPolicy,
        createdAt: Long = System.currentTimeMillis() / 1000,
    ): NostrEvent = signer.sign(policyEventTemplate(policy, createdAt))

    fun verifyPolicySignature(event: NostrEvent, policy: DelegationPolicy) {
        val norm = policy.normalized()
        val ownerPubkey = NostrKeys.publicKeyHex(norm.ownerNpub)
            ?: throw AgentControlCryptoException.InvalidSignature("owner_npub is invalid")
        if (event.kind != EVENT_KIND) {
            throw AgentControlCryptoException.InvalidSignature("policy signature kind must be $EVENT_KIND")
        }
        if (event.pubkey.lowercase() != ownerPubkey) {
            throw AgentControlCryptoException.InvalidSignature("policy must be signed by owner_npub")
        }
        if (event.content != policySignedContent(norm)) {
            throw AgentControlCryptoException.InvalidSignature("policy signature digest mismatch")
        }
        assertExactOrderedTags(event.tags, policyTags(norm), "policy")
        if (!SignatureVerifier.verify(event)) {
            throw AgentControlCryptoException.InvalidSignature("policy Schnorr signature verification failed")
        }
    }

    fun parseNostrEvent(obj: JsonObject): NostrEvent {
        return try {
            AgentControlPayloadJson.decodeFromString(NostrEvent.serializer(), obj.toString())
        } catch (e: Exception) {
            throw AgentControlCryptoException.InvalidSignature("malformed signature event: ${e.message}")
        }
    }

    /** Whether moving from [current] policy to [next] requires atomic key rotation (`409 rotation_required`). */
    fun policyChangeRequiresRotation(
        current: DelegationPolicy,
        next: DelegationPolicy,
        now: Instant = Instant.now(),
    ): Boolean {
        val curMap = current.normalized().delegates.associateBy { it.npub }
        val nextMap = next.normalized().delegates.associateBy { it.npub }
        for ((npub, curEntry) in curMap) {
            val nextEntry = nextMap[npub] ?: return true // delegate removed
            if (curEntry.isExpired(now)) continue
            if (nextEntry.isExpired(now)) return true // immediate expiry
            if (devicesNarrowed(curEntry.allowedDevices, nextEntry.allowedDevices)) return true // device narrowing
        }
        return false
    }

    private fun devicesNarrowed(oldDevices: List<String>, newDevices: List<String>): Boolean {
        if ("*" in newDevices) return false
        if ("*" in oldDevices) return true
        return oldDevices.any { it !in newDevices }
    }
}
