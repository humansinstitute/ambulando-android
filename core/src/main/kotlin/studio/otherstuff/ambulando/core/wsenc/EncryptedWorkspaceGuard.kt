package studio.otherstuff.ambulando.core.wsenc

import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/** A request into a sync-encrypted workspace that would carry or require plaintext, or that NStack does not support there. */
class EncryptedWorkspaceRefused(val reason: String) : Exception("Not sent: $reason.", null, false, false)

/**
 * Fail-closed policy for every signed request leaving the process ([studio.otherstuff.ambulando.core.transport.TowerClient]
 * consults it before signing). Legacy workspaces are not registered and are never affected. Once a workspace is known to be
 * sync-encrypted, only the routes in protocol section 4 with a sealed `enc` body are allowed; anything else is refused locally
 * rather than sent in plaintext. State is keyed by origin and workspace id.
 */
object EncryptedWorkspaceGuard {
    private val encrypted = HashSet<String>()
    private val objects = HashSet<String>()

    @Synchronized fun markEncrypted(origin: String, workspaceId: String) { encrypted += key(origin, workspaceId) }
    @Synchronized fun markPlaintext(origin: String, workspaceId: String) { encrypted -= key(origin, workspaceId) }
    @Synchronized fun isEncrypted(origin: String, workspaceId: String) = key(origin, workspaceId) in encrypted
    @Synchronized fun reset() { encrypted.clear(); objects.clear() }
    private fun key(origin: String, workspaceId: String) = "$origin|${workspaceId.lowercase()}"
    private fun objectKey(origin: String, id: String) = "$origin|${id.lowercase()}"

    private const val UUID = "[0-9A-Fa-f]{8}(?:-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12}"
    private val workspaceRoute = Regex("^/api/v4/flightdeck-pg/workspaces/($UUID)(/.*)?$")
    private val v5Route = Regex("^/api/v5/workspaces/($UUID)(/.*)?$")
    private val storageObject = Regex("^/api/v4/storage/($UUID)$")
    private val messagesCreate = Regex("^/channels/$UUID/messages$")
    private val messagesPatch = Regex("^/messages/$UUID$")
    private val recordCreate = Regex("^/channels/$UUID/(docs|tasks)$")
    private val recordPatch = Regex("^/(docs|tasks)/$UUID$")
    private val messageFields = setOf("id", "enc", "message_signature", "thread_id", "create_thread", "mentions", "attachments", "client_request_id", "origin_notification_id")
    private val messageEdit = setOf("enc", "expected_row_version", "message_signature")
    private val plaintextFields = setOf("body", "title", "description", "metadata", "content", "text", "name", "thread_title", "summary", "label", "comment", "message")
    private val keyFields = setOf("epoch", "keys", "expected_epoch")

    /** Throws [EncryptedWorkspaceRefused] unless the request is safe for its workspace's mode. Cheap for plaintext workspaces. */
    fun check(origin: String, method: String, path: String, body: ByteArray?) {
        val m = method.uppercase()
        if (m == "GET" || m == "HEAD") return
        v5Route.matchEntire(path)?.let { if (isEncrypted(origin, it.groupValues[1])) throw EncryptedWorkspaceRefused("App Data writes are not supported in an encrypted workspace") }
        storageObject.matchEntire(path)?.let { match ->
            val tracked = synchronized(this) { objectKey(origin, match.groupValues[1]) in objects }
            if (tracked) {
                val data = body?.let { runCatching { Base64.getDecoder().decode(parse(it).getValue("base64_data").let { p -> (p as JsonPrimitive).content }) }.getOrNull() }
                if (m != "PUT" || data == null || runCatching { WorkspaceCipher.blobEpoch(data) }.isFailure) throw EncryptedWorkspaceRefused("file bytes must be an encrypted blob")
            }
            return
        }
        val route = workspaceRoute.matchEntire(path) ?: return
        val workspace = route.groupValues[1]
        if (!isEncrypted(origin, workspace)) return
        val rest = route.groupValues[2]
        val json = body?.let { runCatching { parse(it) }.getOrNull() }
        fun refuse(why: String): Nothing = throw EncryptedWorkspaceRefused(why)
        fun sealed(allowed: Set<String>, required: Set<String> = setOf("enc")) {
            val o = json ?: refuse("request body is not a sealed record")
            if (!allowed.containsAll(o.keys) || !o.keys.containsAll(required)) refuse("request has fields that are not allowed in an encrypted workspace")
            try { SyncEnvelope.parse(o.getValue("enc") as? JsonObject ?: refuse("request body is not sealed")) } catch (e: WorkspaceEncryptionException) { refuse("malformed encrypted envelope") }
        }
        when {
            m == "POST" && messagesCreate.matches(rest) -> { sealed(messageFields, setOf("enc", "message_signature")); if (json!!.containsKey("mentions")) checkMentions(json) }
            m == "PATCH" && messagesPatch.matches(rest) -> sealed(messageEdit, setOf("enc", "expected_row_version", "message_signature"))
            m == "POST" && recordCreate.matches(rest) || m == "PATCH" && recordPatch.matches(rest) -> {
                val o = json ?: refuse("request body is not a sealed record")
                if (o.keys.any { it in plaintextFields }) refuse("plaintext field in an encrypted workspace")
                sealed(o.keys)
            }
            m == "POST" && rest == "/storage/prepare" -> {
                val o = json ?: refuse("storage request must be neutral")
                val metadata = o["metadata"]
                if (o.keys.any { it !in setOf("file_name", "content_type", "size_bytes", "metadata") } || o["file_name"]?.jsonPrimitiveContent() != "nstack-sync.bin" ||
                    o["content_type"]?.jsonPrimitiveContent() != "application/octet-stream" || (metadata != null && (metadata as? JsonObject)?.isEmpty() != true)) refuse("storage request must be neutral")
            }
            m in setOf("POST") && (rest == "/sync-encryption/keys" || rest == "/sync-encryption/rotate") -> {
                val o = json ?: refuse("malformed key request")
                if (!keyFields.containsAll(o.keys)) refuse("malformed key request")
            }
            m == "POST" && Regex("^/storage/[^/]+/complete$").matches(rest) -> Unit
            else -> refuse("this action is not supported in an encrypted workspace yet")
        }
    }

    /** After `storage/prepare` succeeds in an encrypted workspace: later PUTs to the object must carry a sealed blob. */
    @Synchronized fun trackObject(origin: String, objectId: String) { objects += objectKey(origin, objectId) }

    private fun parse(bytes: ByteArray) = kotlinx.serialization.json.Json.parseToJsonElement(bytes.decodeToString()).jsonObject
    private fun kotlinx.serialization.json.JsonElement.jsonPrimitiveContent() = (this as? JsonPrimitive)?.contentOrNull
    private fun checkMentions(o: JsonObject) {
        val list = o["mentions"] as? kotlinx.serialization.json.JsonArray ?: throw EncryptedWorkspaceRefused("malformed mentions")
        for (m in list) if ((m as? JsonObject)?.keys?.let { it.all { k -> k == "type" || k == "npub" } } != true) throw EncryptedWorkspaceRefused("mentions must not carry labels")
    }
}
