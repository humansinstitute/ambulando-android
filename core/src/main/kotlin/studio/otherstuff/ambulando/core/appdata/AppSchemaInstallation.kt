package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.nostr.NostrSerialization
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.isUUID
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.math.BigDecimal

/** Protocol support only. No UI, automatic installation, schema bundle or legacy route conversion. */
class AppSchemaInstallationError(val code: String, val status: Int? = null) : Exception(code, null, false, false)
private fun installationFailure(code: String): Nothing = throw AppSchemaInstallationError(code)
private val schemaHash = Regex("^[a-f0-9]{64}$")
private const val MAX_SCHEMA_BYTES = 900_000
private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
private fun parseBoundedJson(text: String, maxBytes: Int, code: String): JsonElement {
    if (text.toByteArray(Charsets.UTF_8).size > maxBytes) installationFailure(code)
    var depth = 0; var quoted = false; var escaped = false
    for (char in text) {
        if (quoted) {
            if (escaped) escaped = false else if (char == '\\') escaped = true else if (char == '"') quoted = false
        } else when (char) {
            '"' -> quoted = true
            '{', '[' -> if (++depth > 64) installationFailure(code)
            '}', ']' -> if (--depth < 0) installationFailure(code)
        }
    }
    return try { TowerJson.parseToJsonElement(text) } catch (_: Exception) { installationFailure(code) }
}

/** Immutable review material. The exact approval body is kept as text, never a caller-mutable JSON map. */
@ConsistentCopyVisibility
data class AppSchemaInstallationReview internal constructor(
    val boundary: WorkspaceBoundary,
    val manifestVersion: Long,
    val manifestSha256: String,
    val expectedVersion: Long,
    val expectedSha256: String?,
    val manifestJson: String,
    val changesJson: String,
    val addedVerbsJson: String,
    val approvalBody: String,
) { val approvalSha256: String get() = Sha256Hex.of(approvalBody) }
data class AppSchemaInstallationStatus(val installed: Boolean, val version: Long, val sha256: String?)
data class AppSchemaInstallationReceipt(val version: Long, val sha256: String, val replayed: Boolean)

/**
 * Matches NStack's sorted-object ECMAScript digest for safe integers and a bounded decimal subset.
 * Fractions require at most six significant digits, magnitude 1e-6..1e6, and a decimal round trip through
 * binary64. They use plain decimal spelling in ECMAScript's plain-number range; other fractions fail closed.
 * Numeric property names follow ECMAScript array-index ordering after Object.fromEntries.
 */
object AppSchemaManifestDigest {
    fun canonical(json: String): String {
        if (json.toByteArray(Charsets.UTF_8).size > MAX_SCHEMA_BYTES) installationFailure("manifest_too_large")
        val element = parseBoundedJson(json, MAX_SCHEMA_BYTES, "invalid_manifest_json")
        if (element !is JsonObject) installationFailure("invalid_manifest_json")
        var count = 0
        fun index(key: String): Long? = key.toLongOrNull()?.takeIf { it in 0..4_294_967_294L && it.toString() == key }
        fun encode(value: JsonElement, depth: Int): String {
            if (++count > 100_000 || depth > 64) installationFailure("manifest_limit")
            return when (value) {
                is JsonObject -> value.keys.sortedWith(compareBy<String>({ if (index(it) == null) 1 else 0 }, { index(it) ?: 0 }, { it }))
                    .joinToString(",", "{", "}") { NostrSerialization.quote(it) + ":" + encode(value.getValue(it), depth + 1) }
                is JsonArray -> value.joinToString(",", "[", "]") { encode(it, depth + 1) }
                is JsonNull -> "null"
                is JsonPrimitive -> if (value.isString) NostrSerialization.quote(value.content) else when (value.content) {
                    "true", "false" -> value.content
                    else -> {
                        val decimal = try { BigDecimal(value.content).stripTrailingZeros() } catch (_: Exception) { installationFailure("unsupported_manifest_number") }
                        if (decimal.scale() <= 0) {
                            val integer = try { decimal.longValueExact() } catch (_: Exception) { installationFailure("unsupported_manifest_number") }
                            if (integer !in -MAX_SAFE_INTEGER..MAX_SAFE_INTEGER) installationFailure("unsupported_manifest_number")
                            integer.toString()
                        } else {
                            if (decimal.precision() > 6 || decimal.abs() < BigDecimal("0.000001") || decimal.abs() > BigDecimal("1000000") || BigDecimal.valueOf(decimal.toDouble()).stripTrailingZeros().compareTo(decimal) != 0) installationFailure("unsupported_manifest_number")
                            decimal.toPlainString()
                        }
                    }
                }
            }
        }
        return encode(element, 0)
    }
    fun of(json: String): String = Sha256Hex.of(canonical(json))
}

private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.number(name: String): Long? = (this[name] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toLongOrNull()?.takeIf { it in 0..MAX_SAFE_INTEGER }
private fun JsonObject.flag(name: String): Boolean? = (this[name] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.let { when (it) { "true" -> true; "false" -> false; else -> null } }
private fun objectJson(value: String): JsonObject = parseBoundedJson(value, 8_000_000, "invalid_installation_state") as? JsonObject ?: installationFailure("invalid_installation_state")
private fun jsonText(value: String) = JsonPrimitive(value)
private fun bodyOf(manifest: String, hash: String, version: Long, previous: String?): String = JsonObject(linkedMapOf(
    "manifest" to objectJson(manifest), "manifest_sha256" to jsonText(hash), "expected_version" to JsonPrimitive(version),
    "expected_sha256" to (previous?.let(::jsonText) ?: JsonNull),
)).toString()

/** Exact-boundary signed transport. Even an identity swap while signing prevents network dispatch. */
class AppSchemaInstallationApi(
    client: TowerClient,
    val boundary: WorkspaceBoundary,
    private val currentBoundary: suspend () -> WorkspaceBoundary?,
) {
    private val base = "/api/v5/workspaces/${boundary.workspaceId}/apps/${boundary.appNpub}/installation"
    private val transport: TowerClient
    init {
        require(isUUID(boundary.workspaceId) && boundary.workspaceId == boundary.workspaceId.lowercase())
        require(AppDataKeys.isAppNpub(boundary.appNpub) && NostrKeys.publicKeyHex(boundary.signerNpub) != null)
        require(TowerOrigin(boundary.origin).url == boundary.origin && client.origin.url == boundary.origin)
        val inner = client.signer ?: installationFailure("identity_locked")
        transport = TowerClient(client.origin, client.transport, EventSigner { template ->
            requireBoundary()
            val signed = inner.sign(template)
            requireBoundary()
            if (NostrKeys.npub(signed.pubkey) != boundary.signerNpub) installationFailure("identity_changed")
            signed
        })
    }
    internal suspend fun requireBoundary() {
        if (currentBoundary() != boundary) installationFailure("boundary_changed")
    }
    private suspend fun send(method: String, suffix: String, body: String? = null): JsonObject {
        requireBoundary()
        val reply = transport.exchange(method, base + suffix, null, body?.toByteArray(Charsets.UTF_8))
        requireBoundary()
        val objectReply = try { parseBoundedJson(reply.body.toString(Charsets.UTF_8), 4_000_000, "malformed_installation_response") as? JsonObject }
        catch (error: AppSchemaInstallationError) { if (reply.status in 200..299) throw error else null }
        if (reply.status !in 200..299) throw AppSchemaInstallationError(objectReply?.text("code") ?: "installation_unavailable", reply.status)
        return objectReply ?: installationFailure("malformed_installation_response")
    }
    suspend fun status(): AppSchemaInstallationStatus {
        val reply = send("GET", "")
        requireResponseBoundary(reply)
        val installed = reply.flag("installed") ?: installationFailure("malformed_installation_status")
        val version = reply.number("manifest_version") ?: installationFailure("malformed_installation_status")
        val hash = reply.text("manifest_sha256")
        if (installed && (version < 1 || hash == null || !schemaHash.matches(hash)) || !installed && (version != 0L || reply["manifest_sha256"] != JsonNull)) installationFailure("malformed_installation_status")
        return AppSchemaInstallationStatus(installed, version, hash)
    }
    suspend fun preview(manifestJson: String, manifestSha256: String): AppSchemaInstallationReview {
        val manifest = AppSchemaManifestDigest.canonical(manifestJson)
        if (!schemaHash.matches(manifestSha256) || Sha256Hex.of(manifest) != manifestSha256) installationFailure("manifest_digest_mismatch")
        val version = objectJson(manifest).number("version")?.takeIf { it > 0 } ?: installationFailure("invalid_manifest_version")
        val reply = send("POST", "/preview", "{\"manifest\":$manifest}")
        requireResponseBoundary(reply)
        val target = reply["manifest"] as? JsonObject ?: installationFailure("malformed_installation_preview")
        if (AppSchemaManifestDigest.canonical(target.toString()) != manifest || reply.text("manifest_sha256") != manifestSha256) installationFailure("preview_mismatch")
        val previousVersion = reply.number("expected_version") ?: installationFailure("malformed_installation_preview")
        val previousHash = reply.text("expected_sha256")
        if (version != previousVersion + 1 || previousVersion == 0L && reply["expected_sha256"] != JsonNull || previousVersion > 0 && (previousHash == null || !schemaHash.matches(previousHash))) installationFailure("preview_mismatch")
        val changes = reply["changes"] as? JsonArray ?: installationFailure("malformed_installation_preview")
        val verbs = reply["added_verbs"] as? JsonObject ?: JsonObject(emptyMap())
        return AppSchemaInstallationReview(boundary, version, manifestSha256, previousVersion, previousHash, manifest, changes.toString(), verbs.toString(), bodyOf(manifest, manifestSha256, previousVersion, previousHash))
    }
    suspend fun approve(review: AppSchemaInstallationReview): AppSchemaInstallationReceipt {
        validateReview(review, boundary)
        val reply = send("POST", "", review.approvalBody)
        if (reply.flag("approved") != true || reply.number("manifest_version") != review.manifestVersion || reply.text("checksum") != review.manifestSha256) installationFailure("approval_not_confirmed")
        return AppSchemaInstallationReceipt(review.manifestVersion, review.manifestSha256, reply.flag("replayed") ?: false)
    }
    private fun requireResponseBoundary(reply: JsonObject) {
        if (reply.text("workspace_id") != boundary.workspaceId || reply.text("app_npub") != boundary.appNpub) installationFailure("response_boundary_mismatch")
    }
}

/** Atomic CAS is required of the backing implementation. Null replacement deletes only the exact state read. */
interface AppSchemaInstallationStore {
    suspend fun load(boundary: WorkspaceBoundary): String?
    suspend fun compareAndSet(boundary: WorkspaceBoundary, expected: String?, replacement: String?): Boolean
}
enum class AppSchemaInstallationPhase { REVIEW, SUBMITTED, HELD, INSTALLED }
data class AppSchemaInstallationState(val phase: AppSchemaInstallationPhase, val review: AppSchemaInstallationReview)

/**
 * Durable approval controller. Methods are intended to run through the client's existing sync owner, off the UI thread.
 * Restore never signs or sends. Cancellation can discard an unapproved review or a definitively refused (409) approval;
 * an unknown submitted request must first be replayed/reconciled, so it cannot be silently replaced.
 */
class AppSchemaInstallationController(private val api: AppSchemaInstallationApi, private val store: AppSchemaInstallationStore) {
    private val mutex = Mutex()
    private var loaded = false
    private var stored: String? = null
    private var state: AppSchemaInstallationState? = null
    suspend fun restore(): AppSchemaInstallationState? = mutex.withLock { restoreLocked(); state }
    /** Explicitly reload after another controller won a durable-state CAS; it never signs. */
    suspend fun reload(): AppSchemaInstallationState? = mutex.withLock { loaded = false; restoreLocked(); state }
    /** [acceptBase] rejects a preview whose expected installed version/hash is not the base the caller resolved, before it is saved. */
    suspend fun prepare(manifestJson: String, manifestSha256: String, acceptBase: (Long, String?) -> Boolean = { _, _ -> true }): AppSchemaInstallationReview = mutex.withLock {
        restoreLocked()
        if (state?.phase == AppSchemaInstallationPhase.SUBMITTED) installationFailure("approval_pending")
        if (state?.phase == AppSchemaInstallationPhase.HELD) installationFailure("approval_requires_new_review")
        val review = api.preview(manifestJson, manifestSha256)
        if (!acceptBase(review.expectedVersion, review.expectedSha256)) installationFailure("unexpected_installation_base")
        persist(AppSchemaInstallationState(AppSchemaInstallationPhase.REVIEW, review)); review
    }
    suspend fun approve(reviewedApprovalSha256: String): AppSchemaInstallationReceipt = mutex.withLock {
        restoreLocked()
        val current = state ?: installationFailure("no_installation_review")
        if (current.review.approvalSha256 != reviewedApprovalSha256) installationFailure("review_changed")
        if (current.phase != AppSchemaInstallationPhase.REVIEW) installationFailure("explicit_retry_required")
        persist(current.copy(phase = AppSchemaInstallationPhase.SUBMITTED))
        submitLocked(current.review)
    }
    suspend fun retry(reviewedApprovalSha256: String): AppSchemaInstallationReceipt = mutex.withLock {
        restoreLocked()
        val current = state ?: installationFailure("no_pending_approval")
        if (current.review.approvalSha256 != reviewedApprovalSha256) installationFailure("review_changed")
        if (current.phase != AppSchemaInstallationPhase.SUBMITTED) installationFailure("no_pending_approval")
        submitLocked(current.review)
    }
    suspend fun cancel() = mutex.withLock {
        restoreLocked()
        if (state?.phase == AppSchemaInstallationPhase.SUBMITTED) installationFailure("approval_pending")
        persist(null)
    }
    /** A read can confirm an exact installed target. It never converts absence or a newer schema into approval. */
    suspend fun reconcile(): AppSchemaInstallationStatus = mutex.withLock {
        restoreLocked()
        val current = state ?: installationFailure("no_pending_approval")
        val status = api.status()
        if (status.version == current.review.manifestVersion && status.sha256 == current.review.manifestSha256) persist(current.copy(phase = AppSchemaInstallationPhase.INSTALLED))
        else if (status.version > current.review.expectedVersion || status.version == current.review.expectedVersion && status.sha256 != current.review.expectedSha256) persist(current.copy(phase = AppSchemaInstallationPhase.HELD))
        status
    }
    private suspend fun submitLocked(review: AppSchemaInstallationReview): AppSchemaInstallationReceipt {
        try {
            val receipt = api.approve(review)
            persist(AppSchemaInstallationState(AppSchemaInstallationPhase.INSTALLED, review))
            return receipt
        } catch (error: AppSchemaInstallationError) {
            if (error.status == 409) persist(AppSchemaInstallationState(AppSchemaInstallationPhase.HELD, review))
            throw error
        }
    }
    private suspend fun restoreLocked() {
        api.requireBoundary()
        if (loaded) return
        val saved = store.load(api.boundary)
        api.requireBoundary()
        val restored = saved?.let { decodeState(it, api.boundary) }
        stored = saved; state = restored; loaded = true
    }
    private suspend fun persist(next: AppSchemaInstallationState?) {
        api.requireBoundary()
        val encoded = next?.let(::encodeState)
        if (!store.compareAndSet(api.boundary, stored, encoded)) installationFailure("installation_state_conflict")
        stored = encoded; state = next
        api.requireBoundary()
    }
}

private fun validateReview(review: AppSchemaInstallationReview, boundary: WorkspaceBoundary) {
    if (review.boundary != boundary || AppSchemaManifestDigest.of(review.manifestJson) != review.manifestSha256 || objectJson(review.manifestJson).number("version") != review.manifestVersion || review.manifestVersion != review.expectedVersion + 1 ||
        review.expectedVersion < 0 || review.expectedVersion == 0L && review.expectedSha256 != null || review.expectedVersion > 0 && (review.expectedSha256 == null || !schemaHash.matches(review.expectedSha256)) ||
        review.approvalBody != bodyOf(review.manifestJson, review.manifestSha256, review.expectedVersion, review.expectedSha256)) installationFailure("invalid_installation_state")
}
private fun encodeState(state: AppSchemaInstallationState): String {
    val r = state.review
    return JsonObject(linkedMapOf("version" to JsonPrimitive(1), "phase" to jsonText(state.phase.name), "boundary" to JsonObject(linkedMapOf("origin" to jsonText(r.boundary.origin), "signer" to jsonText(r.boundary.signerNpub), "app" to jsonText(r.boundary.appNpub), "workspace" to jsonText(r.boundary.workspaceId))),
        "manifest" to jsonText(r.manifestJson), "sha256" to jsonText(r.manifestSha256), "expected_version" to JsonPrimitive(r.expectedVersion), "expected_sha256" to (r.expectedSha256?.let(::jsonText) ?: JsonNull), "changes" to jsonText(r.changesJson), "added_verbs" to jsonText(r.addedVerbsJson), "approval_body" to jsonText(r.approvalBody))).toString()
}
private fun decodeState(saved: String, boundary: WorkspaceBoundary): AppSchemaInstallationState {
    if (saved.toByteArray(Charsets.UTF_8).size > 8_000_000) installationFailure("invalid_installation_state")
    val value = objectJson(saved)
    if (value.number("version") != 1L) installationFailure("invalid_installation_state")
    val b = value["boundary"] as? JsonObject ?: installationFailure("invalid_installation_state")
    if (b.text("origin") != boundary.origin || b.text("signer") != boundary.signerNpub || b.text("app") != boundary.appNpub || b.text("workspace") != boundary.workspaceId) installationFailure("stored_boundary_mismatch")
    val manifest = value.text("manifest") ?: installationFailure("invalid_installation_state")
    val review = AppSchemaInstallationReview(boundary, objectJson(manifest).number("version") ?: installationFailure("invalid_installation_state"), value.text("sha256") ?: installationFailure("invalid_installation_state"), value.number("expected_version") ?: installationFailure("invalid_installation_state"), value.text("expected_sha256"), manifest, value.text("changes") ?: installationFailure("invalid_installation_state"), value.text("added_verbs") ?: installationFailure("invalid_installation_state"), value.text("approval_body") ?: installationFailure("invalid_installation_state"))
    validateReview(review, boundary)
    val phase = try { AppSchemaInstallationPhase.valueOf(value.text("phase") ?: "") } catch (_: Exception) { installationFailure("invalid_installation_state") }
    return AppSchemaInstallationState(phase, review)
}
