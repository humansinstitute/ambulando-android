package studio.otherstuff.ambulando.core.wsenc

import java.util.Base64
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import studio.otherstuff.ambulando.core.chat.members
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.transport.TowerAPI
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerError
import studio.otherstuff.ambulando.core.transport.jsonBody

/** The unlocked identity's NIP-44 for a peer public key in hex (`decrypt` false encrypts). */
typealias Nip44 = suspend (peerHex: String, text: String, decrypt: Boolean) -> String

class SyncEncryptedWorkspace(val workspaceId: String, val epoch: Long)

/** `POST .../invites` created this confidential invitation. [code] holds the secret: share it out of band, never send it to NStack. */
class SyncInvite(val inviteId: String, val code: String)

/**
 * Setup and key custody for `nstack-sync-v1` (protocol 4.1, 4.3, 4.4, 4.8, 4.10): creating a fresh encrypted workspace, publishing
 * wraps for members and agents that lack one, rotating after a removal, and the secret-link invitation. Every wrap is NIP-44 v2 by the
 * current key holder; NStack sees only wraps, public keys and structure. Keys live in [WorkspaceEncryption]'s key ring (Keystore on device).
 * Nothing here ever converts an existing workspace.
 */
object WorkspaceEncryptionAdmin {
    private const val BASE = "/api/v4/flightdeck-pg"
    private const val INVITE_PREFIX = "nsinv1."
    private val json = Json { ignoreUnknownKeys = true }

    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun hex(npub: String) = NostrKeys.publicKeyHex(npub) ?: throw WorkspaceEncryptionException.Invalid("not an npub")
    private fun entry(npub: String, wrapped: String) = buildJsonObject { put("npub", npub); put("wrapped_key", wrapped) }

    /** Creates a fresh encrypted workspace owned by [signerNpub] (4.1). The key is installed (and the workspace marked encrypted) before the request is sent. */
    suspend fun create(client: TowerClient, signerNpub: String, nip44: Nip44, workspaceId: String = UUID.randomUUID().toString().lowercase()): SyncEncryptedWorkspace {
        val origin = client.origin.url
        val key = WorkspaceCipher.newKey()
        try {
            val wrapped = WorkspaceKeyWrap(nip44).wrap(hex(signerNpub), workspaceId, 1, key)
            EncryptedWorkspaceGuard.markEncrypted(origin, workspaceId)
            val session = WorkspaceEncryption.session(origin, workspaceId, signerNpub)
            session.ring.install(1, key); session.ring.advanceTo(1); session.epoch = 1
            val body = buildJsonObject {
                put("workspace_id", workspaceId); put("name", "Workspace"); put("initial_scope_name", "General"); put("initial_channel_name", "general")
                put("keys", JsonArray(listOf(entry(signerNpub, wrapped))))
            }
            val reply = json.parseToJsonElement(client.request("POST", "$BASE/workspaces/sync-encrypted", jsonBody = jsonBody(body)).decodeToString()).jsonObject
            val enc = reply["encryption"] as? JsonObject
            if ((enc?.get("enabled") as? JsonPrimitive)?.booleanOrNull != true || (enc["epoch"] as? JsonPrimitive)?.longOrNull != 1L) throw TowerError.Malformed("encrypted workspace")
            return SyncEncryptedWorkspace(workspaceId, 1)
        } finally { key.fill(0) }
    }

    private suspend fun state(client: TowerClient, ws: String): JsonObject =
        json.parseToJsonElement(client.request(path = "$BASE/workspaces/$ws/sync-encryption").decodeToString()).jsonObject

    internal suspend fun ensureAgentKey(client: TowerClient, workspaceId: String, signer: String, agent: String, nip44: Nip44?) {
        suspend fun missing(): Boolean {
            val status = state(client, workspaceId)
            if (status["enabled"] == JsonPrimitive(false) && !WorkspaceEncryption.isEncrypted(client.origin.url, workspaceId) &&
                listOf("epoch", "protocol", "encryption_epoch").all { status[it] == null || status[it] == kotlinx.serialization.json.JsonNull }) return false
            if (status["enabled"] == JsonPrimitive(true)) EncryptedWorkspaceGuard.markEncrypted(client.origin.url, workspaceId)
            val recipients = status["members_missing_key"] as? JsonArray
            if (status["enabled"] != JsonPrimitive(true) || ((status["epoch"] as? JsonPrimitive)?.longOrNull ?: 0) < 1 || status["rotation_required"] != JsonPrimitive(false) ||
                recipients == null || recipients.any { it !is JsonPrimitive || !it.isString || !NostrKeys.isValidNpub(it.content) })
                throw TowerError.Http(409, "key_state_unavailable", null)
            return JsonPrimitive(agent) in recipients
        }
        if (!missing()) return
        if (nip44 != null) {
            WorkspaceEncryption.refresh(client, workspaceId, signer, nip44)
            publishMissing(client, workspaceId, signer, nip44, agent)
        }
        if (missing()) throw TowerError.Http(409, "agent_key_missing", null)
    }

    /**
     * Gives every member and agent that has no key yet a wrap of every epoch this device holds (4.3, late members receive the history too).
     * Idempotent; run by whoever holds the keys, after discovery and whenever the member list changes. Returns the npubs that were served.
     */
    suspend fun publishMissing(client: TowerClient, workspaceId: String, signerNpub: String, nip44: Nip44, only: String? = null): List<String> {
        val ws = workspaceId.lowercase()
        val st = state(client, ws)
        if ((st["enabled"] as? JsonPrimitive)?.booleanOrNull != true) return emptyList()
        if (only != null && st["rotation_required"] != JsonPrimitive(false)) throw TowerError.Http(409, "key_state_unavailable", null)
        val missing = ((st["members_missing_key"] as? JsonArray).orEmpty()).mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.filter { it != signerNpub && (only == null || it == only) }
        if (missing.isEmpty()) return emptyList()
        val session = WorkspaceEncryption.session(client.origin.url, ws, signerNpub)
        val current = ((st["epoch"] as? JsonPrimitive)?.longOrNull ?: session.ring.currentEpoch())
        val wrap = WorkspaceKeyWrap(nip44)
        var served = false
        for (epoch in 1..current) {
            if (!session.ring.has(epoch)) continue            // a holder can only wrap what it holds
            val key = session.ring.keyFor(epoch)
            try {
                val keys = missing.map { entry(it, wrap.wrap(hex(it), ws, epoch, key)) }
                client.request("POST", "$BASE/workspaces/$ws/sync-encryption/keys", jsonBody = jsonBody(buildJsonObject { put("epoch", epoch); put("keys", JsonArray(keys)) }))
                served = true
            } finally { key.fill(0) }
        }
        return if (served) missing else emptyList()
    }

    /**
     * Rotates to a new epoch after a removal (4.4): a fresh key wrapped to exactly the current members and agents. Historical keys stay for reading.
     * [members] must be every current member npub including this identity. Returns the new epoch.
     */
    suspend fun rotate(client: TowerClient, workspaceId: String, signerNpub: String, nip44: Nip44, members: List<String>): Long {
        val ws = workspaceId.lowercase()
        val st = state(client, ws)
        if ((st["enabled"] as? JsonPrimitive)?.booleanOrNull != true) throw WorkspaceEncryptionException.Invalid("workspace is not encrypted")
        val expected = (st["epoch"] as? JsonPrimitive)?.longOrNull ?: throw TowerError.Malformed("encryption state")
        val everyone = (members + signerNpub).distinct()
        val key = WorkspaceCipher.newKey()
        try {
            val wrap = WorkspaceKeyWrap(nip44)
            val keys = everyone.map { entry(it, wrap.wrap(hex(it), ws, expected + 1, key)) }
            client.request("POST", "$BASE/workspaces/$ws/sync-encryption/rotate",
                jsonBody = jsonBody(buildJsonObject { put("expected_epoch", expected); put("epoch", expected + 1); put("keys", JsonArray(keys)) }))
            val session = WorkspaceEncryption.session(client.origin.url, ws, signerNpub)
            session.ring.install(expected + 1, key); session.ring.advanceTo(expected + 1); session.epoch = expected + 1; session.rotationRequired = false
            return expected + 1
        } finally { key.fill(0) }
    }

    /** Rotation with the member list read from NStack (people and agents). */
    suspend fun rotateToCurrentMembers(client: TowerClient, workspaceId: String, appNpub: String, signerNpub: String, nip44: Nip44): Long =
        rotate(client, workspaceId, signerNpub, nip44, TowerAPI(client).members(workspaceId.lowercase(), appNpub).map { it.npub })

    /** A confidential invitation for someone whose npub is not known yet (4.10). The returned code carries the secret and never goes to NStack. */
    suspend fun createInvite(client: TowerClient, workspaceId: String, signerNpub: String, nip44: Nip44): SyncInvite {
        val ws = workspaceId.lowercase()
        val st = state(client, ws)
        val current = (st["epoch"] as? JsonPrimitive)?.longOrNull ?: throw WorkspaceEncryptionException.Invalid("workspace is not encrypted")
        val session = WorkspaceEncryption.session(client.origin.url, ws, signerNpub)
        val inviteId = UUID.randomUUID().toString().lowercase()
        val secret = WorkspaceInvite.newSecret()
        val keys = WorkspaceInvite.derive(secret, ws, inviteId)
        try {
            val wrap = WorkspaceKeyWrap(nip44)
            val wraps = (1..current).map { epoch ->
                val key = session.ring.keyFor(epoch)      // a holder missing any retained epoch cannot make a complete invitation
                try { buildJsonObject { put("epoch", epoch); put("wrapped_key", wrap.wrap(keys.wrapPubkey, ws, epoch, key)) } } finally { key.fill(0) }
            }
            client.request("POST", "$BASE/workspaces/$ws/sync-encryption/invites", jsonBody = jsonBody(buildJsonObject {
                put("invite_id", inviteId); put("wrap_pubkey", keys.wrapPubkey); put("proof_pubkey", keys.proofPubkey); put("wraps", JsonArray(wraps))
            }))
            val payload = buildJsonObject { put("v", 1); put("o", client.origin.url); put("w", ws); put("i", inviteId); put("s", b64(secret)) }
            return SyncInvite(inviteId, INVITE_PREFIX + b64(payload.toString().toByteArray(Charsets.UTF_8)))
        } finally { keys.wipe(); secret.fill(0) }
    }

    /** Revokes an invitation so it can no longer be redeemed (4.10 step 6). */
    suspend fun revokeInvite(client: TowerClient, workspaceId: String, inviteId: String) {
        client.request("POST", "$BASE/workspaces/${workspaceId.lowercase()}/sync-encryption/invites/${inviteId.lowercase()}/revoke")
    }

    private class ParsedInvite(val origin: String, val workspaceId: String, val inviteId: String, val secret: ByteArray)

    private fun parse(code: String): ParsedInvite {
        fun bad(): Nothing = throw WorkspaceEncryptionException.Invalid("not a valid encrypted-workspace invitation")
        val trimmed = code.trim()
        if (!trimmed.startsWith(INVITE_PREFIX)) bad()
        val o = try { json.parseToJsonElement(String(Base64.getUrlDecoder().decode(trimmed.removePrefix(INVITE_PREFIX)), Charsets.UTF_8)).jsonObject } catch (e: Exception) { bad() }
        fun s(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: bad()
        if ((o["v"] as? JsonPrimitive)?.longOrNull != 1L) bad()
        val secret = try { Base64.getUrlDecoder().decode(s("s")) } catch (e: Exception) { bad() }
        if (secret.size != 32) bad()
        return ParsedInvite(s("o"), s("w").lowercase(), s("i").lowercase(), secret)
    }

    /** The workspace and NStack an invitation code names, for display before it is redeemed; null when the code is not valid. */
    fun inspectInvite(code: String): Pair<String, String>? = runCatching { parse(code).let { it.also { p -> p.secret.fill(0) }.origin to it.workspaceId } }.getOrNull()

    /**
     * Redeems a code (4.10): proves possession of the secret, opens every wrap with the derived wrap key, verifies workspace and epoch in each,
     * installs the keys and publishes this identity's own wrap of each so later sessions need no code. The code must name [client]'s own pinned NStack.
     */
    suspend fun redeemInvite(client: TowerClient, code: String, signerNpub: String, nip44: Nip44): SyncEncryptedWorkspace {
        val invite = parse(code)
        val keys = WorkspaceInvite.derive(invite.secret, invite.workspaceId, invite.inviteId)
        try {
            val origin = client.origin.url
            if (invite.origin != origin) throw WorkspaceEncryptionException.Invalid("this invitation is for a different NStack")
            val ws = invite.workspaceId
            EncryptedWorkspaceGuard.markEncrypted(origin, ws)
            val proof = WorkspaceInvite.proof(keys, ws, invite.inviteId, signerNpub)
            val reply = json.parseToJsonElement(client.request("POST", "$BASE/workspaces/$ws/sync-encryption/invites/${invite.inviteId}/redeem",
                jsonBody = jsonBody(buildJsonObject { put("proof", proof.toJsonObject()) })).decodeToString()).jsonObject
            val wrapper = (reply["wrapper_npub"] as? JsonPrimitive)?.contentOrNull?.let { NostrKeys.publicKeyHex(it) } ?: throw TowerError.Malformed("invitation")
            val session = WorkspaceEncryption.session(origin, ws, signerNpub)
            val self = WorkspaceKeyWrap(nip44)
            var top = 0L
            for (w in (reply["wraps"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }) {
                val epoch = (w["epoch"] as? JsonPrimitive)?.longOrNull ?: continue
                val wrapped = (w["wrapped_key"] as? JsonPrimitive)?.contentOrNull ?: continue
                val key = WorkspaceInvite.unwrap(keys, wrapper, ws, epoch, wrapped)   // verifies workspace and epoch inside the plaintext
                try {
                    session.ring.install(epoch, key)
                    val mine = self.wrap(hex(signerNpub), ws, epoch, key)
                    client.request("POST", "$BASE/workspaces/$ws/sync-encryption/keys", jsonBody = jsonBody(buildJsonObject {
                        put("epoch", epoch); put("keys", JsonArray(listOf(entry(signerNpub, mine))))
                    }))
                } finally { key.fill(0) }
                if (epoch > top) top = epoch
            }
            if (top == 0L) throw TowerError.Malformed("invitation")
            session.ring.advanceTo(top); session.epoch = top
            return SyncEncryptedWorkspace(ws, top)
        } finally { keys.wipe(); invite.secret.fill(0) }
    }
}
