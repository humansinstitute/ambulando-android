package studio.otherstuff.ambulando.core.e1

import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.docs.UserFacingError
import studio.otherstuff.ambulando.core.nostr.Hex
import studio.otherstuff.ambulando.core.nostr.NostrEvent
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import studio.otherstuff.ambulando.core.transport.string
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/** Raised whenever a request would leak plaintext or invoke an unsupported write on an encrypted workspace. */
class E1WriteRefused(
    override val userMessage: String,
    val detail: String = userMessage,
) : Exception(userMessage), UserFacingError

/**
 * Central fail-closed egress gate for an encrypted workspace boundary.
 *
 * Every outgoing HTTP request on an E1 workspace passes through [checkOutgoing] BEFORE a single byte leaves the device:
 * - Typed reads are allowed (search queries carrying user text are refused).
 * - Structural routes (edit leases, resource view states, invite redemption) are validated strictly for typed fields only.
 * - Storage prepare/upload/complete must carry neutral `nstack-e1.bin` metadata and verified `NSTKE1B!` `doc-body` ciphertext bytes.
 * - Record writes (`POST messages`, `POST tasks`, `PATCH tasks`, `POST docs`, `PATCH docs`) must carry ONLY allowlisted clear fields
 *   plus a verified kind-9338 `m_event` bound to this workspace/route/author and verified container bytes or uploaded E1 storage object.
 * - Every other mutation fails closed with [E1WriteRefused].
 */
class E1RequestGate(
    private val boundary: WorkspaceBoundary,
    private val actorHex: String,
) {
    private data class PreparedBlob(
        val objectId: String,
        val sizeBytes: Long,
        val sha256: String,
        @Volatile var uploadUrl: String = "",
        @Volatile var header: List<String>? = null,
    )

    private val preparedById = ConcurrentHashMap<String, PreparedBlob>()
    private val preparedByUrl = ConcurrentHashMap<String, PreparedBlob>()
    private val prefix = "/api/v4/flightdeck-pg/workspaces/${boundary.workspaceId}"

    fun notePreparedStorage(requestBody: ByteArray?, responseBody: ByteArray) {
        val req = requestBody?.let(::parseJsonObjectOrNull) ?: return
        val res = parseJsonObjectOrNull(responseBody) ?: return
        val objectId = res.string("object_id")?.lowercase()?.takeIf { uuid4.matches(it) } ?: return
        val uploadUrl = res.string("upload_url").orEmpty()
        val sizeBytes = req["size_bytes"]?.jsonPrimitive?.longOrNull ?: return
        val sha = req.string("sha256_hex")?.lowercase()?.takeIf { hex64.matches(it) } ?: return
        val entry = PreparedBlob(objectId, sizeBytes, sha, uploadUrl)
        preparedById[objectId] = entry
        if (uploadUrl.isNotEmpty()) preparedByUrl[uploadUrl] = entry
    }

    /** Validates [request] before network transmission. Throws [E1WriteRefused] on any violation. */
    fun checkOutgoing(request: HttpRequest) {
        val method = request.method.uppercase()
        val uri = runCatching { URI(request.url) }.getOrNull()
            ?: throw E1WriteRefused("Refused an invalid request URL for this encrypted workspace.")
        val path = uri.rawPath.orEmpty()

        if (method == "GET" || method == "HEAD" || method == "OPTIONS") {
            checkRead(path, uri.rawQuery.orEmpty())
            return
        }

        // 1. Unsigned presigned S3 PUT for a prepared E1 ciphertext container.
        if (method == "PUT" && !path.startsWith("/api/v4/")) {
            val entry = preparedByUrl[request.url]
                ?: throw E1WriteRefused("Uploads of unencrypted files are not supported in encrypted workspaces.", "unregistered upload url")
            verifyDocBlobBytes(entry, request.body)
            return
        }

        // 2. Signed Tower storage fallback PUT /api/v4/storage/:id and POST /api/v4/storage/:id/complete.
        if (path.startsWith("/api/v4/storage/")) {
            checkStorageRoute(method, path, request.body)
            return
        }

        // 3. Workspace-scoped routes.
        if (!path.startsWith("$prefix/")) {
            throw E1WriteRefused("This action is not supported in encrypted workspaces.", "non-workspace write $method $path")
        }
        val sub = path.removePrefix(prefix)
        val bodyObj = request.body?.let(::parseJsonObjectOrNull)

        // Invite redemption (prewrapped v2).
        if (method == "POST" && INVITE_REDEEM.matches(sub)) {
            checkAllowedKeys(bodyObj, setOf("acceptance_event", "code_proof"), "invite redemption")
            return
        }

        // Neutral E1 storage prepare.
        if (method == "POST" && sub == "/storage/prepare") {
            checkStoragePrepare(bodyObj)
            return
        }

        // Structural edit leases (for document saves).
        if (method == "POST" && sub == "/edit-leases/acquire") {
            checkAllowedKeys(bodyObj, setOf("entity_type", "entity_id", "ttl_seconds", "document_edit_protocol", "editor_session_id", "takeover", "expected_lease_id"), "edit lease")
            return
        }
        if (method == "POST" && LEASE_RENEW.matches(sub)) {
            checkAllowedKeys(bodyObj, setOf("lease_token", "ttl_seconds"), "edit lease renew")
            return
        }
        if (method == "POST" && LEASE_RELEASE.matches(sub)) {
            checkAllowedKeys(bodyObj, setOf("lease_token"), "edit lease release")
            return
        }

        // Structural resource view states (read markers only — no text).
        if (method == "PUT" && VIEW_STATE_SINGLE.matches(sub)) {
            checkAllowedKeys(bodyObj, setOf("viewed_activity_version"), "view state")
            return
        }
        if (method == "POST" && sub == "/resource-view-states/mark-viewed") {
            checkAllowedKeys(bodyObj, setOf("resources"), "mark viewed")
            val arr = bodyObj?.get("resources") as? JsonArray ?: throw refuse("Missing resources")
            for (el in arr) checkAllowedKeys(el as? JsonObject, setOf("resource_type", "resource_id", "viewed_activity_version"), "viewed resource")
            return
        }

        // Qualified E1 content record writes.
        CHANNEL_MESSAGES.matchEntire(sub)?.let { m ->
            if (method == "POST") {
                checkE1RecordWrite(bodyObj, "message", "create", channelParam = m.groupValues[1], recordParam = null)
                return
            }
        }
        CHANNEL_TASKS.matchEntire(sub)?.let { m ->
            if (method == "POST") {
                checkE1RecordWrite(bodyObj, "task", "create", channelParam = m.groupValues[1], recordParam = null)
                return
            }
        }
        TASK_RECORD.matchEntire(sub)?.let { m ->
            if (method == "PATCH") {
                checkE1RecordWrite(bodyObj, "task", "update", channelParam = null, recordParam = m.groupValues[1])
                return
            }
        }
        CHANNEL_DOCS.matchEntire(sub)?.let { m ->
            if (method == "POST") {
                checkE1RecordWrite(bodyObj, "document", "create", channelParam = m.groupValues[1], recordParam = null)
                return
            }
        }
        DOC_RECORD.matchEntire(sub)?.let { m ->
            if (method == "PATCH") {
                checkE1RecordWrite(bodyObj, "document", "update", channelParam = null, recordParam = m.groupValues[1])
                return
            }
        }

        throw E1WriteRefused(unsupportedMessage(method, sub), "blocked $method $sub")
    }

    private fun checkRead(path: String, rawQuery: String) {
        if (path.contains("/search")) {
            throw E1WriteRefused("Server search is disabled in encrypted workspaces; local search is used instead.", "blocked search")
        }
        if (rawQuery.isNotEmpty()) {
            for (pair in rawQuery.split('&')) {
                val key = pair.substringBefore('=').lowercase()
                if (key in setOf("q", "query", "search", "text")) {
                    throw E1WriteRefused("Server text search is disabled in encrypted workspaces.", "blocked query param $key")
                }
            }
        }
    }

    private fun checkStoragePrepare(body: JsonObject?) {
        val obj = body ?: throw refuse("Missing storage prepare body")
        checkAllowedKeys(obj, setOf("content_type", "size_bytes", "file_name", "sha256_hex", "is_public"), "storage prepare")
        if (obj.string("file_name") != NEUTRAL_FILE_NAME || obj.string("content_type") != NEUTRAL_CONTENT_TYPE) {
            throw E1WriteRefused("Only encrypted document containers may be uploaded in encrypted workspaces.", "non-neutral storage prepare")
        }
        if (obj["is_public"]?.jsonPrimitive?.booleanOrNull == true) throw refuse("Public storage is forbidden")
        val size = obj["size_bytes"]?.jsonPrimitive?.longOrNull ?: throw refuse("Invalid size_bytes")
        val sha = obj.string("sha256_hex")?.lowercase() ?: throw refuse("Missing sha256_hex")
        if (size <= 0 || !hex64.matches(sha)) throw refuse("Invalid storage prepare digest or size")
    }

    private fun checkStorageRoute(method: String, path: String, body: ByteArray?) {
        STORAGE_COMPLETE.matchEntire(path)?.let { m ->
            if (method == "POST") {
                val objectId = m.groupValues[1].lowercase()
                val entry = preparedById[objectId]
                    ?: throw E1WriteRefused("Cannot complete an unverified storage upload in an encrypted workspace.", "unknown object $objectId")
                val obj = body?.let(::parseJsonObjectOrNull) ?: throw refuse("Missing complete body")
                checkAllowedKeys(obj, setOf("size_bytes", "sha256_hex"), "storage complete")
                if (obj["size_bytes"]?.jsonPrimitive?.longOrNull != entry.sizeBytes ||
                    obj.string("sha256_hex")?.lowercase() != entry.sha256 ||
                    entry.header == null) {
                    throw refuse("Storage complete does not match verified encrypted upload")
                }
                return
            }
        }
        STORAGE_OBJECT.matchEntire(path)?.let { m ->
            if (method == "PUT") {
                val objectId = m.groupValues[1].lowercase()
                val entry = preparedById[objectId]
                    ?: throw E1WriteRefused("Uploads of unencrypted files are not supported in encrypted workspaces.", "unknown storage put $objectId")
                val obj = body?.let(::parseJsonObjectOrNull) ?: throw refuse("Missing upload body")
                checkAllowedKeys(obj, setOf("base64_data"), "storage put")
                val b64 = obj.string("base64_data") ?: throw refuse("Missing base64_data")
                val raw = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: throw refuse("Invalid base64 upload")
                verifyDocBlobBytes(entry, raw)
                return
            }
        }
        throw E1WriteRefused("Storage operation is not supported in encrypted workspaces.", "blocked $method $path")
    }

    private fun verifyDocBlobBytes(entry: PreparedBlob, bytes: ByteArray?) {
        if (bytes == null || bytes.size.toLong() != entry.sizeBytes) throw refuse("Upload bytes do not match prepared encrypted container size")
        val actualSha = Hex.encode(MessageDigest.getInstance("SHA-256").digest(bytes))
        if (actualSha != entry.sha256) throw refuse("Upload bytes do not match prepared encrypted container digest")
        val header = runCatching { E1Content.inspectHeader(bytes, "doc-body") }.getOrElse {
            throw E1WriteRefused("Refused to upload unencrypted bytes to an encrypted workspace.", "invalid doc-body container")
        }
        if (header[3] != boundary.workspaceId || header[5] != "document") {
            throw refuse("Encrypted container does not belong to this workspace")
        }
        entry.header = header
    }

    private fun checkE1RecordWrite(body: JsonObject?, family: String, operation: String, channelParam: String?, recordParam: String?) {
        val obj = body ?: throw refuse("Missing encrypted write body")
        val allowed = when (family) {
            "message" -> setOf("thread_id", "create_thread", "expected_policy_generation", "expected_membership_revision", "e1")
            "task" -> setOf("state", "expected_policy_generation", "expected_membership_revision", "e1")
            "document" -> setOf("lease_token", "expected_policy_generation", "expected_membership_revision", "e1")
            else -> throw refuse("Unsupported family $family")
        }
        checkAllowedKeys(obj, allowed, "$family write")
        val e1 = obj["e1"] as? JsonObject ?: throw refuse("Missing e1 envelope")
        checkAllowedKeys(e1, setOf("m_event", "container_b64url", "storage_object_id"), "e1 envelope")
        val mEvent = runCatching { Json.decodeFromJsonElement<NostrEvent>(e1.getValue("m_event")) }.getOrElse {
            throw refuse("Invalid signed write manifest")
        }
        val manifest = runCatching { E1Revision.verifyManifest(mEvent) }.getOrElse {
            throw refuse("Write manifest signature or structure failed verification")
        }
        if (manifest.authorPubkey != actorHex) throw refuse("Write manifest author does not match unlocked account")
        if (manifest.workspaceId != boundary.workspaceId || manifest.family != family || manifest.operation != operation) {
            throw refuse("Write manifest does not match target workspace/family/operation")
        }
        val gen = obj["expected_policy_generation"]?.jsonPrimitive?.longOrNull
            ?: throw refuse("Missing expected_policy_generation")
        if (gen != manifest.policyGeneration) throw refuse("Policy generation fence mismatch")

        if (operation == "create" && channelParam != null && manifest.channelId != channelParam.lowercase()) {
            throw refuse("Write manifest channel does not match route")
        }
        if (operation == "update" && recordParam != null && manifest.recordId != recordParam.lowercase()) {
            throw refuse("Write manifest record id does not match route")
        }

        if (family == "message") {
            val threadId = obj.string("thread_id")
            val createThread = obj["create_thread"]?.jsonPrimitive?.booleanOrNull == true
            when (manifest.threadMode) {
                "root" -> if (!createThread || threadId != null) throw refuse("Root message routing mismatch")
                "reply" -> if (createThread || threadId?.lowercase() != manifest.threadId) throw refuse("Reply message routing mismatch")
                else -> throw refuse("Unsupported message thread_mode")
            }
        }
        if (family == "task") {
            obj.string("state")?.let { state ->
                if (state !in ALLOWED_TASK_STATES) throw refuse("Invalid task state enum")
            }
        }

        if (family == "document") {
            if (e1.containsKey("container_b64url")) throw refuse("Documents must use storage_object_id")
            val objectId = e1.string("storage_object_id")?.lowercase()?.takeIf { uuid4.matches(it) }
                ?: throw refuse("Invalid storage_object_id")
            // If uploaded during this process, verify exact digest & header binding.
            preparedById[objectId]?.let { entry ->
                if (entry.sha256 != manifest.contentDigest || entry.header != manifest.header) {
                    throw refuse("Uploaded document container does not match signed manifest")
                }
            }
        } else {
            if (e1.containsKey("storage_object_id")) throw refuse("Inline records must use container_b64url")
            val encoded = e1.string("container_b64url") ?: throw refuse("Missing container_b64url")
            val bytes = runCatching { Base64.getUrlDecoder().decode(encoded) }.getOrNull() ?: throw refuse("Invalid container_b64url")
            val header = runCatching { E1Content.inspectHeader(bytes, "record") }.getOrElse {
                throw refuse("Inline container does not parse as valid E1 ciphertext")
            }
            val actualDigest = Hex.encode(MessageDigest.getInstance("SHA-256").digest(bytes))
            if (header != manifest.header || actualDigest != manifest.contentDigest) {
                throw refuse("Inline container does not match signed manifest")
            }
        }
    }

    private fun checkAllowedKeys(obj: JsonObject?, allowed: Set<String>, what: String) {
        if (obj == null) throw refuse("Missing $what body")
        val extra = obj.keys - allowed
        if (extra.isNotEmpty()) {
            throw E1WriteRefused(
                "This action would send unencrypted fields to an encrypted workspace, so nothing was sent.",
                "$what has non-allowlisted keys: ${extra.sorted().joinToString()}",
            )
        }
    }

    private fun refuse(detail: String) = E1WriteRefused(
        "This action would send unencrypted content to an encrypted workspace, so nothing was sent.",
        detail,
    )

    private fun unsupportedMessage(method: String, sub: String): String = when {
        sub.contains("/comments") -> "Comments are not supported in encrypted workspaces yet."
        sub.contains("/reactions") -> "Reactions are not supported in encrypted workspaces yet."
        sub.contains("/files") || sub.contains("/file-folders") -> "Files are not supported in encrypted workspaces yet."
        sub.contains("/messages/") && (method == "PATCH" || method == "DELETE") -> "Editing or deleting messages is not supported in encrypted workspaces yet."
        sub.contains("/pins") || sub.contains("/pin-order") -> "Pins are not supported in encrypted workspaces yet."
        sub.contains("/canvases") -> "Canvases are not supported in encrypted workspaces yet."
        sub.contains("/context") -> "Context trees are not supported in encrypted workspaces yet."
        sub.contains("/state") -> "Clear task state changes are blocked; encrypted task updates use encrypted PATCH."
        else -> "This action is not supported in encrypted workspaces yet."
    }

    companion object {
        const val NEUTRAL_FILE_NAME = "nstack-e1.bin"
        const val NEUTRAL_CONTENT_TYPE = "application/octet-stream"
        private const val UUID = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
        private val ALLOWED_TASK_STATES = setOf("new", "backlog", "ready", "in_progress", "blocked", "review", "done", "archive", "archived")
        private val INVITE_REDEEM = Regex("^/encryption/invite-anchors/[0-9a-f]{64}/redeem$")
        private val LEASE_RENEW = Regex("^/edit-leases/$UUID/renew$")
        private val LEASE_RELEASE = Regex("^/edit-leases/$UUID/release$")
        private val VIEW_STATE_SINGLE = Regex("^/resource-view-states/(thread|task|document)/$UUID$")
        private val CHANNEL_MESSAGES = Regex("^/channels/($UUID)/messages$")
        private val CHANNEL_TASKS = Regex("^/channels/($UUID)/tasks$")
        private val TASK_RECORD = Regex("^/tasks/($UUID)$")
        private val CHANNEL_DOCS = Regex("^/channels/($UUID)/docs$")
        private val DOC_RECORD = Regex("^/docs/($UUID)$")
        private val STORAGE_OBJECT = Regex("^/api/v4/storage/($UUID)$")
        private val STORAGE_COMPLETE = Regex("^/api/v4/storage/($UUID)/complete$")
    }
}
