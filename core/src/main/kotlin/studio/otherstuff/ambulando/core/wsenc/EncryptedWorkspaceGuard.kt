package studio.otherstuff.ambulando.core.wsenc

import java.util.Base64
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/** A request into a sync-encrypted workspace that would carry or require plaintext, or that NStack does not support there. */
class EncryptedWorkspaceRefused(val reason: String) : Exception("Not sent: $reason.", null, false, false)

/**
 * A write into a workspace whose sync-encryption state this process has not read yet. Nothing is signed or sent: a plaintext
 * workspace is only ever treated as plaintext after its state said so (absent/null epoch), never by default. Retry after discovery.
 */
class EncryptionStateUnknown(workspaceId: String) : Exception("Not sent: the encryption state of workspace $workspaceId has not been read yet.", null, false, false)

/**
 * Fail-closed policy for every signed request leaving the process ([studio.otherstuff.ambulando.core.transport.TowerClient]
 * consults it before signing). Legacy workspaces are not registered and are never affected. Once a workspace is known to be
 * sync-encrypted, only the routes the protocol marks available (messages, neutral storage, key routes) with a sealed `enc` body are allowed.
 * Docs, tasks, comments, thread titles, reactions, canvases and profiles are refused until NStack implements them; anything else is refused locally
 * rather than sent in plaintext. State is keyed by origin and workspace id.
 */
object EncryptedWorkspaceGuard {
    private val encrypted = HashSet<String>()
    private val objects = HashSet<String>()
    private val plaintext = HashSet<String>()

    /**
     * Whether a write into a workspace whose state was never read is refused ([EncryptionStateUnknown]). Always on in the app. The only
     * off switch is the build property `ambulando.wsenc.skipDiscovery=true`, which the unit-test tasks set so that pre-existing fake
     * transports need not model the state route; tests of this feature turn it back on with [enforceDiscovery].
     */
    @Volatile private var enforce = System.getProperty("ambulando.wsenc.skipDiscovery") != "true"
    fun discoveryRequired() = enforce
    /** Tests only. */
    fun enforceDiscovery(on: Boolean) { enforce = on }

    private var marks: EncryptedWorkspaceMarks? = null

    /** Durable storage for the sticky flag, so a restart cannot forget that a workspace was encrypted. */
    @Synchronized fun configure(store: EncryptedWorkspaceMarks?) { marks = store; if (store != null) encrypted += store.load() }

    /** Once marked, a workspace is encrypted for good. There is deliberately no way to clear the mark. */
    @Synchronized fun markEncrypted(origin: String, workspaceId: String) {
        val k = key(origin, workspaceId)
        if (encrypted.add(k)) marks?.add(k)
    }

    /**
     * Applies what the server said about a workspace's encryption state: `true` (enabled), `false` (enabled:false) or
     * `null` (404, error, unreadable). Only `true` can change anything, and it only ever turns protection on, so a
     * lying, stale or failing server can never move a previously encrypted workspace back to plaintext.
     * @return whether writes must still be treated as encrypted.
     */
    fun observeServerState(origin: String, workspaceId: String, enabled: Boolean?): Boolean {
        if (enabled == true) markEncrypted(origin, workspaceId)
        return isEncrypted(origin, workspaceId)
    }

    /** The server answered that this workspace has no encryption epoch (a legacy plaintext workspace). Never overrides an encrypted mark. */
    @Synchronized fun forgetPlaintext(origin: String, workspaceId: String) { plaintext.remove(key(origin, workspaceId)) }
    @Synchronized fun markPlaintext(origin: String, workspaceId: String) { val k = key(origin, workspaceId); if (k !in encrypted) plaintext += k }
    /** True once this workspace is known encrypted, or its state was read as plaintext. Writes into an unresolved workspace are refused. */
    @Synchronized fun isResolved(origin: String, workspaceId: String) = key(origin, workspaceId).let { it in encrypted || it in plaintext }

    @Synchronized fun isEncrypted(origin: String, workspaceId: String) = key(origin, workspaceId) in encrypted
    /** Tests only: clears in-memory state and detaches persistence. */
    @Synchronized fun reset() { encrypted.clear(); objects.clear(); plaintext.clear(); marks = null; enforce = System.getProperty("ambulando.wsenc.skipDiscovery") != "true" }
    private fun key(origin: String, workspaceId: String) = "$origin|${workspaceId.lowercase()}"
    private fun objectKey(origin: String, id: String) = "$origin|${id.lowercase()}"

    private const val UUID = "[0-9A-Fa-f]{8}(?:-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12}"
    private val workspaceRoute = Regex("^/api/v4/flightdeck-pg/workspaces/($UUID)(/.*)?$")
    private val v5Route = Regex("^/api/v5/workspaces/($UUID)(/.*)?$")
    private val storageObject = Regex("^/api/v4/storage/($UUID)$")
    private val messagesCreate = Regex("^/channels/$UUID/messages$")
    private val messagesPatch = Regex("^/messages/$UUID$")
    private val messageFields = setOf("id", "enc", "message_signature", "thread_id", "create_thread", "mentions", "attachments", "client_request_id", "origin_notification_id")
    /** NStack's message PATCH accepts `row_version` only; `expected_row_version` and `id` are rejected with 422 on this route. */
    private val messageEdit = setOf("enc", "row_version", "message_signature", "mentions", "attachments", "origin_notification_id")
    private val keyFields = setOf("epoch", "keys", "expected_epoch")
    private val profilePut = Regex("^/sync-encryption/profiles/$UUID$")
    private val inviteAction = Regex("^/sync-encryption/invites/$UUID/(revoke|redeem)$")
    private val inviteCreateFields = setOf("invite_id", "wrap_pubkey", "proof_pubkey", "wraps", "expires_at")

    /** One allowed content route of a sync-encrypted workspace (protocol 4.7) with the only body fields it accepts. */
    private class RecordRoute(val method: String, val path: Regex, val allowed: Set<String>, val required: Set<String> = emptySet())
    private val ID = "[0-9A-Fa-f]{8}(?:-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12}"
    private val cas = setOf("row_version", "expected_row_version")
    private val taskStructure = setOf("priority", "thread_id", "mentions", "assigned_to_npub", "assigned_to_npubs", "parent_task_id", "predecessor_task_ids", "origin_notification_id")
    private val docEditFields = setOf("enc", "storage_object_id", "base_version_id", "base_body_sha256_hex", "base_available", "lease_token", "editor_session_id", "mentions", "archived", "origin_notification_id") + cas
    private val recordRoutes = listOf(
        RecordRoute("POST", Regex("^/channels/$ID/tasks$"), setOf("id", "enc", "state", "client_request_id") + taskStructure, setOf("id", "enc")),
        RecordRoute("PATCH", Regex("^/tasks/$ID$"), setOf("enc") + cas + taskStructure),
        RecordRoute("POST", Regex("^/tasks/$ID/(?:state|move|assignments)$"), setOf("state", "scope_id", "channel_id", "assigned_to_npub", "assigned_to_npubs", "actor_id", "assignee_npub", "position", "after_task_id", "before_task_id", "client_request_id", "mutation_id") + cas),
        RecordRoute("POST", Regex("^/tasks/$ID/comments$"), setOf("id", "enc", "thread_id", "mentions", "origin_notification_id"), setOf("id", "enc")),
        RecordRoute("POST", Regex("^/(?:docs|files)/$ID/comments$"), setOf("id", "enc", "parent_comment_id", "mentions", "origin_notification_id"), setOf("id", "enc")),
        RecordRoute("PATCH", Regex("^/(?:docs|files)/$ID/comments/$ID$"), setOf("comment_status", "expected_status_row_version") + cas, setOf("comment_status")),
        RecordRoute("POST", Regex("^/channels/$ID/docs$"), setOf("id", "enc", "storage_object_id", "mentions", "origin_notification_id"), setOf("id", "enc")),
        RecordRoute("PATCH", Regex("^/docs/$ID$"), docEditFields),
        RecordRoute("POST", Regex("^/docs/$ID/(?:move|recoveries/$ID/(?:promote|discard))$"), setOf("scope_id", "channel_id", "position", "row_version", "base_body_sha256_hex", "lease_token")),
        RecordRoute("POST", Regex("^/channels/$ID/files$"), setOf("id", "enc", "storage_object_id", "folder_id", "origin_notification_id"), setOf("id", "enc")),
        RecordRoute("PATCH", Regex("^/files/$ID$"), setOf("enc", "folder_id", "archived", "origin_notification_id") + cas),
        RecordRoute("POST", Regex("^/files/$ID/versions$"), setOf("base_version_id", "storage_object_id", "client_mutation_id"), setOf("storage_object_id")),
        RecordRoute("POST", Regex("^/channels/$ID/file-folders$"), setOf("id", "enc", "parent_folder_id"), setOf("id", "enc")),
        RecordRoute("PATCH", Regex("^/file-folders/$ID$"), setOf("enc", "parent_folder_id") + cas),
        RecordRoute("POST", Regex("^/channels/$ID/threads$"), setOf("id", "enc", "source_message_id"), setOf("id", "enc")),
        RecordRoute("PATCH", Regex("^/threads/$ID$"), setOf("enc") + cas, setOf("enc")),
        RecordRoute("PATCH", Regex("^/threads/$ID/archive$"), setOf("archived") + cas),
        RecordRoute("POST", Regex("^/reactions$"), setOf("id", "enc", "target_type", "target_id"), setOf("id", "enc", "target_type", "target_id")),
        RecordRoute("POST", Regex("^/edit-leases/(?:acquire|renew|release)$"), setOf("resource_type", "resource_id", "record_type", "record_id", "lease_id", "lease_token", "editor_session_id", "protocol", "document_edit_protocol", "takeover_lease_id", "seconds", "ttl_seconds")),
        // Structural deletes carry no content.
        RecordRoute("DELETE", Regex("^/(?:messages|tasks|docs|files|file-folders|threads|reactions)/$ID$"), emptySet()),
        RecordRoute("DELETE", Regex("^/(?:docs|files)/$ID/comments/$ID$"), emptySet()),
        RecordRoute("DELETE", Regex("^/tasks/$ID/comments/$ID$"), emptySet()),
        RecordRoute("DELETE", Regex("^/tasks/$ID/assignments/$ID$"), emptySet()),
    )

    /** Throws [EncryptedWorkspaceRefused] unless the request is safe for its workspace's mode. Cheap for plaintext workspaces. */
    fun check(origin: String, method: String, path: String, body: ByteArray?) =
        check(origin, method, path, body, false)

    private fun check(origin: String, method: String, path: String, body: ByteArray?, verifiedLegacy: Boolean) {
        val m = method.uppercase()
        if (m == "GET" || m == "HEAD") return
        v5Route.matchEntire(path)?.let {
            if (isEncrypted(origin, it.groupValues[1])) throw EncryptedWorkspaceRefused("App Data writes are not supported in an encrypted workspace")
            if (enforce && !verifiedLegacy && !isResolved(origin, it.groupValues[1])) throw EncryptionStateUnknown(it.groupValues[1])
        }
        storageObject.matchEntire(path)?.let { match ->
            val tracked = synchronized(this) { objectKey(origin, match.groupValues[1]) in objects }
            if (tracked) {
                val data = body?.let { runCatching { Base64.getDecoder().decode(parse(it).getValue("base64_data").let { p -> (p as JsonPrimitive).content }) }.getOrNull() }
                if (m != "PUT" || data == null || runCatching { WorkspaceCipher.blobEpoch(data) }.isFailure) throw EncryptedWorkspaceRefused("file bytes must be an encrypted blob")
            }
            return
        }
        if (m == "POST" && path == "/api/v4/flightdeck-pg/workspaces/sync-encrypted") {
            val o = json(body) ?: throw EncryptedWorkspaceRefused("malformed workspace creation")
            val neutral = mapOf("name" to "Workspace", "initial_scope_name" to "General", "initial_channel_name" to "general")
            if (!setOf("workspace_id", "name", "initial_scope_name", "initial_channel_name", "keys").containsAll(o.keys) || !o.keys.containsAll(setOf("workspace_id", "keys")) ||
                neutral.any { (k, v) -> o[k] != null && o[k]?.jsonPrimitiveContent() != v }) throw EncryptedWorkspaceRefused("encrypted workspace names must be neutral")
            return
        }
        val route = workspaceRoute.matchEntire(path) ?: return
        val workspace = route.groupValues[1]
        val rest = route.groupValues[2]
        // No plaintext race: the first write into a workspace needs its state to have been read (the redemption of a sync-encrypted
        // invitation is by definition into an encrypted workspace the invitee cannot read yet).
        if (enforce && !verifiedLegacy && !isResolved(origin, workspace) && !inviteAction.matches(rest)) throw EncryptionStateUnknown(workspace)
        if (!isEncrypted(origin, workspace)) return
        val json = body?.let { runCatching { parse(it) }.getOrNull() }
        fun refuse(why: String): Nothing = throw EncryptedWorkspaceRefused(why)
        fun sealed(allowed: Set<String>, required: Set<String> = setOf("enc")) {
            val o = json ?: refuse("request body is not a sealed record")
            if (!allowed.containsAll(o.keys) || !o.keys.containsAll(required)) refuse("request has fields that are not allowed in an encrypted workspace")
            try { SyncEnvelope.parse(o.getValue("enc") as? JsonObject ?: refuse("request body is not sealed")) } catch (e: WorkspaceEncryptionException) { refuse("malformed encrypted envelope") }
        }
        when {
            m == "POST" && rest == "/members" -> {
                val o = json ?: refuse("missing membership")
                if (o.keys != setOf("member_npub", "role", "kind") || o["role"] != JsonPrimitive("member") ||
                    o["kind"] != JsonPrimitive("agent") || !NostrKeys.isValidNpub(o["member_npub"]?.jsonPrimitiveContent() ?: ""))
                    refuse("only an agent member identity is allowed")
            }
            m == "POST" && Regex("^/groups/$UUID/members$").matches(rest) -> {
                val o = json ?: refuse("missing member")
                val existing = o.keys == setOf("member_npub")
                val enrol = o.keys == setOf("member_npub", "ensure_workspace_member", "kind") &&
                    o["ensure_workspace_member"] == JsonPrimitive(true) &&
                    o["kind"] in setOf(JsonPrimitive("agent"), JsonPrimitive("human"))
                if ((!existing && !enrol) || !NostrKeys.isValidNpub(o["member_npub"]?.jsonPrimitiveContent() ?: ""))
                    refuse("invalid group membership")
            }
            m == "DELETE" && Regex("^/groups/$UUID/members/$UUID$").matches(rest) ->
                if (body != null) refuse("group removal takes no body")
            m == "PUT" && rest == "/agent-notifications/access-profile" -> {
                val o = json ?: refuse("missing notification profile")
                if (o.keys != setOf("actor_npub", "scope", "profile") || o["scope"] != JsonPrimitive("workspace") ||
                    o["profile"] != JsonPrimitive("notification_only") || !NostrKeys.isValidNpub(o["actor_npub"]?.jsonPrimitiveContent() ?: ""))
                    refuse("invalid notification profile")
            }
            m == "POST" && messagesCreate.matches(rest) -> { sealed(messageFields, setOf("enc", "message_signature")); if (json!!.containsKey("mentions")) checkMentions(json) }
            m == "PATCH" && messagesPatch.matches(rest) -> {
                sealed(messageEdit, setOf("enc", "row_version", "message_signature"))
                if (json!!.getValue("row_version").let { it !is JsonPrimitive || it.isString || it.content.toLongOrNull()?.let { v -> v >= 1 } != true }) refuse("row_version must be a positive integer")
                if (json.containsKey("mentions")) checkMentions(json)
            }
            m == "PUT" && profilePut.matches(rest) -> {
                sealed(setOf("enc", "row_version", "expected_row_version"))
                val a = json!!["row_version"]; val b = json["expected_row_version"]
                if (a != null && b != null && a != b) refuse("row_version and expected_row_version differ")
            }
            m == "POST" && rest == "/sync-encryption/invites" -> {
                val o = json ?: refuse("malformed invite")
                if (!inviteCreateFields.containsAll(o.keys) || !o.keys.containsAll(setOf("invite_id", "wrap_pubkey", "proof_pubkey", "wraps"))) refuse("malformed invite")
            }
            m == "POST" && inviteAction.matchEntire(rest)?.groupValues?.get(1) == "redeem" -> {
                val o = json ?: refuse("malformed invite redemption")
                if (o.keys != setOf("proof")) refuse("malformed invite redemption")
            }
            m == "POST" && inviteAction.matchEntire(rest)?.groupValues?.get(1) == "revoke" -> if (json != null && json.isNotEmpty()) refuse("revocation carries no fields")
            m == "POST" && rest == "/storage/prepare" -> {
                val o = json ?: refuse("storage request must be neutral")
                val metadata = o["metadata"]
                if (o.keys.any { it !in setOf("file_name", "content_type", "size_bytes", "metadata") } || o["file_name"]?.jsonPrimitiveContent() != "nstack-sync.bin" ||
                    o["content_type"]?.jsonPrimitiveContent() != "application/octet-stream" || (metadata != null && (metadata as? JsonObject)?.isEmpty() != true)) refuse("storage request must be neutral")
            }
            m == "POST" && (rest == "/sync-encryption/keys" || rest == "/sync-encryption/rotate") -> {
                val o = json ?: refuse("malformed key request")
                if (!keyFields.containsAll(o.keys)) refuse("malformed key request")
            }
            m == "POST" && Regex("^/storage/[^/]+/complete$").matches(rest) -> Unit
            else -> {
                val spec = recordRoutes.firstOrNull { it.method == m && it.path.matches(rest) } ?: refuse("this action is not supported in an encrypted workspace yet")
                if (spec.allowed.isEmpty()) { if (json != null && json.isNotEmpty()) refuse("this request carries no fields"); return }
                val o = json ?: if (spec.required.isEmpty()) JsonObject(emptyMap()) else refuse("request body is not a sealed record")
                if (!spec.allowed.containsAll(o.keys) || !o.keys.containsAll(spec.required)) refuse("request has fields that are not allowed in an encrypted workspace")
                o["enc"]?.let { e -> try { SyncEnvelope.parse(e as? JsonObject ?: refuse("request body is not sealed")) } catch (ex: WorkspaceEncryptionException) { refuse("malformed encrypted envelope") } }
                if (o.containsKey("mentions")) checkMentions(o)
                // Encrypted edits are compare-and-set: an `enc` on a PATCH needs the row version it replaces (alias allowed, equal if both sent).
                if (spec.method == "PATCH" && o.containsKey("enc") && !o.containsKey("row_version") && !o.containsKey("expected_row_version")) refuse("an encrypted edit needs its row_version")
                val rv = o["row_version"]; val erv = o["expected_row_version"]
                if (rv != null && erv != null && rv != erv) refuse("row_version and expected_row_version differ")
                for (k in listOf("title", "body", "description", "summary", "display_name", "emoji", "metadata", "labels", "thread_title")) if (o.containsKey(k)) refuse("plaintext field $k is not allowed in an encrypted workspace")
            }
        }
    }

    /**
     * [check] for clients that build their own signed request from an absolute URL (the fresh-core App Data, document, messaging and
     * transfer clients). The origin is the scheme and authority, the path is everything up to the query.
     */
    fun checkUrl(url: String, method: String, body: ByteArray?) {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return
        val authority = uri.rawAuthority ?: return
        check("${uri.scheme}://${authority.lowercase()}", method, uri.rawPath ?: return, body)
    }

    /** A missing probe can authorize only this exact request, never a different workspace or account. */
    internal suspend fun checkRequest(
        client: TowerClient, method: String, path: String, body: ByteArray?, appNpub: String?,
        signer: EventSigner, boundary: WorkspaceBoundary? = null,
    ): EventSigner {
        if (method.equals("GET", true) || method.equals("HEAD", true)) return signer
        val route = workspaceRoute.matchEntire(path) ?: v5Route.matchEntire(path)
        val actor = route?.takeUnless { inviteAction.matchEntire(it.groupValues[2])?.groupValues?.get(1) == "redeem" }?.let {
            val w = it.groupValues[1]
            if (boundary != null && !boundary.workspaceId.equals(w, true)) throw EncryptionStateUnknown(w)
            val pathApp = it.groupValues[2].takeIf { rest -> path.startsWith("/api/v5/") && rest.startsWith("/apps/") }
                ?.substringAfter("apps/")?.substringBefore("/")
            if (pathApp != null && appNpub != null && pathApp != appNpub) throw EncryptionStateUnknown(w)
            WorkspaceEncryption.ensureKnown(client, w, appNpub ?: pathApp, boundary?.signerNpub)
        }
        check(client.origin.url, method, path, body, actor != null)
        if (actor == null) return signer
        val workspace = requireNotNull(route).groupValues[1]
        return EventSigner { template ->
            signer.sign(template).also { event ->
                if (NostrKeys.npub(event.pubkey) != actor || isEncrypted(client.origin.url, workspace))
                    throw EncryptionStateUnknown(workspace)
            }
        }
    }

    suspend fun checkUrl(client: TowerClient, url: String, method: String, body: ByteArray?, boundary: WorkspaceBoundary, signer: EventSigner): EventSigner {
        val uri = java.net.URI(url)
        if ("${uri.scheme}://${uri.rawAuthority.lowercase()}" != client.origin.url || boundary.origin != client.origin.url)
            throw EncryptionStateUnknown(boundary.workspaceId)
        return checkRequest(client, method, uri.rawPath, body, boundary.appNpub, signer, boundary)
    }

    /** After `storage/prepare` succeeds in an encrypted workspace: later PUTs to the object must carry a sealed blob. */
    @Synchronized fun trackObject(origin: String, objectId: String) { objects += objectKey(origin, objectId) }

    private fun json(bytes: ByteArray?) = bytes?.let { runCatching { parse(it) }.getOrNull() }
    private fun parse(bytes: ByteArray) = kotlinx.serialization.json.Json.parseToJsonElement(bytes.decodeToString()).jsonObject
    private fun kotlinx.serialization.json.JsonElement.jsonPrimitiveContent() = (this as? JsonPrimitive)?.contentOrNull
    private fun checkMentions(o: JsonObject) {
        val list = o["mentions"] as? kotlinx.serialization.json.JsonArray ?: throw EncryptedWorkspaceRefused("malformed mentions")
        for (m in list) if ((m as? JsonObject)?.keys?.let { it.all { k -> k == "type" || k == "npub" } } != true) throw EncryptedWorkspaceRefused("mentions must not carry labels")
    }
}

/** Persists the set of workspaces ever seen as encrypted. Implementations must be durable and tamper-resistant. */
interface EncryptedWorkspaceMarks {
    fun load(): Set<String>
    fun add(key: String)
}
