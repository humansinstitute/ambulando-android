package studio.otherstuff.ambulando.core.transport

import studio.otherstuff.ambulando.core.transport.LocalStages
import studio.otherstuff.ambulando.core.transport.LocalStages.Stage
import studio.otherstuff.ambulando.core.transport.LocalStages.Result

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID

// Tower routes for tasks, documents, files, view states, reactions, leases and storage. Paths are built only from
// validated UUIDs, and every response is checked to belong to the requested workspace before it is materialised.

/** Tower serialises timestamps as `2026-10-24T00:01:55.789Z`. */
object TowerTime {
    private val FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)
    fun format(instant: Instant): String = FORMAT.format(instant)
    fun now(): String = format(Instant.now())
}

sealed class DocumentBodyError(message: String) : Exception(message, null, false, false) {
    data object Integrity : DocumentBodyError("The document body Tower returned does not match its checksum; it was not used.")
}

sealed class FileTransferError(message: String) : Exception(message, null, false, false) {
    data object Integrity : FileTransferError("The file Tower returned does not match its checksum; it was not saved.")
    data object TooLarge : FileTransferError("This file is larger than this app downloads (100 MB).")
    data object UnsafeUploadURL : FileTransferError("Tower offered an upload address this app does not trust; nothing was uploaded.")
    data object FallbackTooLarge : FileTransferError("This Tower only accepts uploads through its API, limited to 8 MB.")
    data object NotAttachable : FileTransferError("Tower did not confirm the uploaded file.")
    data object TextTooLarge : FileTransferError("This text is larger than the 8 MB limit for text attachments.")
}

/** Typed file content from `GET /files/:f/object`, verified against Tower's hash. */
class FileObject(val bytes: ByteArray, val contentType: String?, val fileName: String?, val sha256: String)

/** Documents and files Tower lists in one page; `complete` is false when the page was full (possibly truncated). */
data class ListResult<T>(val items: List<T>, val complete: Boolean)

private val SK_DOC = studio.otherstuff.ambulando.core.wsenc.SealedKind.DOC

private fun TowerAPI.sealed(kind: studio.otherstuff.ambulando.core.wsenc.SealedKind, workspaceId: String, rows: List<JsonObject>): List<JsonObject> =
    studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption.openRecords(client.origin.url, workspaceId, kind, rows)

private fun TowerAPI.sealedOne(kind: studio.otherstuff.ambulando.core.wsenc.SealedKind, workspaceId: String, row: JsonObject, what: String): JsonObject =
    sealed(kind, workspaceId, listOf(row)).singleOrNull() ?: throw TowerError.Malformed(what)

// MARK: Tasks

suspend fun TowerAPI.channelTasks(workspaceId: String, appNpub: String, channelId: String): List<TaskRecord> {
    val rows = pages(TowerAPI.base(workspaceId) + "/channels/" + TowerAPI.uuid(channelId) + "/tasks", appNpub, "tasks")
    val tasks = sealed(studio.otherstuff.ambulando.core.wsenc.SealedKind.TASK, workspaceId, rows).map { TaskRecord.parse(it) }
    if (!tasks.all { it.workspaceId == workspaceId && it.channelId == channelId }) throw TowerError.Malformed("tasks")
    return tasks
}

suspend fun TowerAPI.task(workspaceId: String, appNpub: String, taskId: String): TaskRecord {
    val o = obj(client.request(path = TowerAPI.base(workspaceId) + "/tasks/" + TowerAPI.uuid(taskId), appNpub = appNpub), "task")
    val task = TaskRecord.parse(sealedOne(studio.otherstuff.ambulando.core.wsenc.SealedKind.TASK, workspaceId, o.obj("task") ?: throw TowerError.Malformed("task"), "task"))
    if (task.workspaceId != workspaceId || task.id != taskId.lowercase()) throw TowerError.Malformed("task")
    return task
}

suspend fun TowerAPI.taskComments(workspaceId: String, appNpub: String, taskId: String): List<CommentRecord> {
    val rows = pages(TowerAPI.base(workspaceId) + "/tasks/" + TowerAPI.uuid(taskId) + "/comments", appNpub, "comments")
    return sealed(studio.otherstuff.ambulando.core.wsenc.SealedKind.TASK_COMMENT, workspaceId, rows).map { CommentRecord.parse(it, CommentRecord.Parent.TASK) }
        .filter { it.workspaceId == workspaceId && it.parentId == taskId.lowercase() }
}

// MARK: Documents

/** Tower returns one page (≤ 200) with `next_cursor: null`; a full page is reported as possibly incomplete. */
suspend fun TowerAPI.channelDocs(workspaceId: String, appNpub: String, channelId: String): ListResult<DocRecord> {
    val o = obj(
        client.request(path = TowerAPI.base(workspaceId) + "/channels/" + TowerAPI.uuid(channelId) + "/docs", query = listOf("limit" to "200"), appNpub = appNpub),
        "docs",
    )
    val rows = o.objects("docs") ?: throw TowerError.Malformed("docs")
    val docs = sealed(studio.otherstuff.ambulando.core.wsenc.SealedKind.DOC, workspaceId, rows).map { DocRecord.parse(it) }
    if (!docs.all { it.workspaceId == workspaceId && it.channelId == channelId }) throw TowerError.Malformed("docs")
    return ListResult(docs, rows.size < 200)
}

suspend fun TowerAPI.doc(workspaceId: String, appNpub: String, docId: String): DocRecord {
    val o = obj(client.request(path = TowerAPI.base(workspaceId) + "/docs/" + TowerAPI.uuid(docId), appNpub = appNpub), "document")
    val doc = DocRecord.parse(sealedOne(studio.otherstuff.ambulando.core.wsenc.SealedKind.DOC, workspaceId, o.obj("doc") ?: throw TowerError.Malformed("document"), "document"))
    if (doc.workspaceId != workspaceId || doc.id != docId.lowercase()) throw TowerError.Malformed("document")
    return doc
}

/**
 * The canonical body with the document row it belongs to. The bytes must hash to Tower's sha256 when Tower reports
 * one; a body that does not match is refused rather than shown or used as an edit base.
 */
suspend fun TowerAPI.docBody(workspaceId: String, appNpub: String, docId: String): Pair<DocRecord, DocBodyRecord> {
    val o = obj(client.request(path = TowerAPI.base(workspaceId) + "/docs/" + TowerAPI.uuid(docId) + "/body", appNpub = appNpub), "document body")
    val row = o.obj("doc")
    val body = o.obj("body")
    val encoded = body?.string("base64_data")
    val bytes = encoded?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
    val objectId = lowerUUID(body?.string("object_id"))
    if (row == null || body == null || body.string("encoding") != "base64" || bytes == null || objectId == null) {
        throw TowerError.Malformed("document body")
    }
    val doc = DocRecord.parse(sealedOne(SK_DOC, workspaceId, row, "document body"))
    if (doc.workspaceId != workspaceId || doc.id != docId.lowercase() || doc.storageObjectId != objectId) throw TowerError.Malformed("document body")
    val computed = Sha256Hex.of(bytes)
    val reported = body.string("sha256_hex")?.lowercase()
    if (reported != null && reported != computed) throw DocumentBodyError.Integrity
    // Sealed workspace: `sha256` stays the hash of the stored container (the server's compare-and-set base); `bytes` are the opened plaintext.
    val readable = studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption.openBlob(client.origin.url, workspaceId, objectId, bytes)
    val record = DocBodyRecord(
        workspaceId = workspaceId, docId = doc.id, storageObjectId = objectId, sha256 = reported ?: computed,
        contentType = if (readable === bytes) body.string("content_type") ?: "" else "text/markdown", docRowVersion = doc.rowVersion, bytes = readable, fetchedAt = TowerTime.now(),
    )
    return doc to record
}

suspend fun TowerAPI.docComments(workspaceId: String, appNpub: String, docId: String): List<CommentRecord> {
    val rows = pages(TowerAPI.base(workspaceId) + "/docs/" + TowerAPI.uuid(docId) + "/comments", appNpub, "comments")
    return sealed(studio.otherstuff.ambulando.core.wsenc.SealedKind.DOC_COMMENT, workspaceId, rows).map { CommentRecord.parse(it, CommentRecord.Parent.DOC) }
        .filter { it.workspaceId == workspaceId && it.parentId == docId.lowercase() }
}

// MARK: Files

suspend fun TowerAPI.channelFiles(workspaceId: String, appNpub: String, channelId: String): ListResult<FileRecord> {
    val o = obj(
        client.request(path = TowerAPI.base(workspaceId) + "/channels/" + TowerAPI.uuid(channelId) + "/files", query = listOf("limit" to "200"), appNpub = appNpub),
        "files",
    )
    val rows = o.objects("files") ?: throw TowerError.Malformed("files")
    val files = sealed(studio.otherstuff.ambulando.core.wsenc.SealedKind.FILE, workspaceId, rows).map { FileRecord.parse(it) }
    if (!files.all { it.workspaceId == workspaceId && it.channelId == channelId }) throw TowerError.Malformed("files")
    return ListResult(files, rows.size < 200)
}

suspend fun TowerAPI.channelFolders(workspaceId: String, appNpub: String, channelId: String): ListResult<FolderRecord> {
    val o = obj(
        client.request(
            path = TowerAPI.base(workspaceId) + "/channels/" + TowerAPI.uuid(channelId) + "/file-folders", query = listOf("limit" to "200"), appNpub = appNpub,
        ),
        "folders",
    )
    val rows = o.objects("folders") ?: throw TowerError.Malformed("folders")
    val folders = sealed(studio.otherstuff.ambulando.core.wsenc.SealedKind.FOLDER, workspaceId, rows).map { FolderRecord.parse(it) }
    if (!folders.all { it.workspaceId == workspaceId && it.channelId == channelId }) throw TowerError.Malformed("folders")
    return ListResult(folders, rows.size < 200)
}

const val MAX_DOWNLOAD_BYTES = 100 * 1024 * 1024

/** File content through the typed object route (base64 with sha256). The bytes must match Tower's hash. */
suspend fun TowerAPI.fileObject(workspaceId: String, appNpub: String, fileId: String): FileObject {
    val o = obj(client.request(path = TowerAPI.base(workspaceId) + "/files/" + TowerAPI.uuid(fileId) + "/object", appNpub = appNpub), "file")
    val row = o.obj("file")
    val objectInfo = o.obj("object")
    val encoded = objectInfo?.string("base64_data")
    if (row == null || objectInfo == null || objectInfo.string("encoding") != "base64" || encoded == null) throw TowerError.Malformed("file")
    if (encoded.toByteArray(Charsets.UTF_8).size.toLong() / 4 * 3 > MAX_DOWNLOAD_BYTES) throw FileTransferError.TooLarge
    val bytes = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull() ?: throw TowerError.Malformed("file")
    val file = FileRecord.parse(sealedOne(studio.otherstuff.ambulando.core.wsenc.SealedKind.FILE, workspaceId, row, "file"))
    if (file.workspaceId != workspaceId || file.id != fileId.lowercase()) throw TowerError.Malformed("file")
    val computed = Sha256Hex.of(bytes)
    val reported = objectInfo.string("sha256_hex")?.lowercase()
    if (reported != null && reported != computed) throw FileTransferError.Integrity
    val encrypted = studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceGuard.isEncrypted(client.origin.url, workspaceId)
    if (!encrypted) return FileObject(bytes, objectInfo.string("content_type"), objectInfo.string("file_name"), computed)
    // Sealed workspace: name and type come from the opened file record, never from storage metadata; bytes are opened and re-hashed.
    val objectId = file.storageObjectId ?: throw TowerError.Malformed("file")
    val plain = studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption.openBlob(client.origin.url, workspaceId, objectId, bytes)
    return FileObject(plain, file.contentType, file.displayName, Sha256Hex.of(plain))
}

/** Raw storage content (`GET /api/v4/storage/:id/content`) for chat attachments, signed, on the pinned origin only. */
suspend fun TowerAPI.storageContent(objectId: String): ByteArray =
    client.request(path = "/api/v4/storage/" + TowerAPI.uuid(objectId) + "/content")

// MARK: Inbox

suspend fun TowerAPI.viewStates(workspaceId: String, appNpub: String): List<ViewStateRecord> {
    suspend fun typed(): List<ViewStateRecord> {
        val path = TowerAPI.base(workspaceId) + "/resource-view-states"
        fun parse(rows: List<kotlinx.serialization.json.JsonObject>) =
            rows.mapNotNull { runCatching { ViewStateRecord.parse(it) }.getOrNull() }.filter { it.workspaceId == workspaceId }
        val states = parse(pages(path, appNpub, "states"))
        return states // The all-type source projection already includes files where supported.

    }
    if (!isGeneric(studio.otherstuff.ambulando.core.appdata.AppDataFamily.RESOURCE_VIEW_STATE, workspaceId, appNpub)) return typed()
    // Retain existing authorized activity/attention source reads; ignore NEW typed inbox computed fields.
    val transport = studio.otherstuff.ambulando.core.appdata.InboxTransport(client, workspaceId, appNpub, inboxInstallation)
    if (transport.legacyProfile()) {
        val generic = studio.otherstuff.ambulando.core.appdata.AppDataReads.viewed(appDataApi(workspaceId, appNpub), workspaceId)
        return studio.otherstuff.ambulando.core.appdata.AppDataReads.mergeViewed(typed(), generic).map {
            it.copy(inboxVersion = null, inboxDismissedActivityVersion = null, inboxUnreadActivityVersion = null, inboxDismissed = false)
        }
    }
    transport.verify()
    val rows = transport.snapshot().filter { it.string("deleted_at") == null }
    if (rows.any { it.string("workspace_id") != workspaceId }) throw studio.otherstuff.ambulando.core.appdata.AppDataError.Malformed("inbox workspace")
    val canonical = rows.associateBy { "${it.string("resource_type")}:${it.string("resource_id")}" }
    if (canonical.size != rows.size) throw studio.otherstuff.ambulando.core.appdata.AppDataError.Malformed("inbox natural key")
    // Every kind joins its authorized source row (current activity, scope, channel) with its private row. A file's activity token is its
    // own record's row_version (applied by the store), so a private file row is kept even when the source projection does not list the file.
    val source = typed()
    val joined = source.map { source ->
        val row = canonical[source.id]
        if (row == null) source.copy(viewedActivityVersion = 0, inboxVersion = 0, inboxDismissedActivityVersion = null, inboxUnreadActivityVersion = null, inboxDismissed = false)
        else studio.otherstuff.ambulando.core.appdata.AppDataCodecs.viewStateFromRow(
            studio.otherstuff.ambulando.core.appdata.AppDataRow(row), source.activityVersion, source.attentionActivityVersion,
        ).copy(scopeId = source.scopeId, channelId = source.channelId)
    }
    val listed = source.mapTo(HashSet()) { it.id }
    val privateFiles = canonical.filter { (key, row) -> key !in listed && row.string("resource_type") == "file" }.values.map {
        studio.otherstuff.ambulando.core.appdata.AppDataCodecs.viewStateFromRow(studio.otherstuff.ambulando.core.appdata.AppDataRow(it), 0, null)
    }
    return joined + privateFiles
}

// MARK: Messages and reactions

/** One message, or null when Tower answers 404 (deleted or no longer visible). */
suspend fun TowerAPI.message(workspaceId: String, appNpub: String, messageId: String): MessageRecord? {
    return try {
        val o = obj(client.request(path = TowerAPI.base(workspaceId) + "/messages/" + TowerAPI.uuid(messageId), appNpub = appNpub), "message")
        val row = o.obj("message") ?: throw TowerError.Malformed("message")
        val readable = studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption.openMessages(client.origin.url, workspaceId, listOf(row)).singleOrNull() ?: return null
        val message = MessageRecord.parse(readable)
        if (message.workspaceId != workspaceId) throw TowerError.Malformed("message")
        message
    } catch (e: TowerError.Http) {
        if (e.status == 404) null else throw e
    }
}

suspend fun TowerAPI.reactions(workspaceId: String, appNpub: String, targetType: String, targetId: String): List<ReactionRecord> {
    val query = listOf("target_type" to targetType, "target_id" to TowerAPI.uuid(targetId), "limit" to "200")
    val o = obj(client.request(path = TowerAPI.base(workspaceId) + "/reactions", query = query, appNpub = appNpub), "reactions")
    val rows = o.objects("reactions") ?: throw TowerError.Malformed("reactions")
    return sealed(studio.otherstuff.ambulando.core.wsenc.SealedKind.REACTION, workspaceId, rows).mapNotNull { runCatching { ReactionRecord.parse(it) }.getOrNull() }
        .filter { it.workspaceId == workspaceId && it.targetId == targetId.lowercase() }
}

// MARK: Edit leases

/** An edit lease Tower granted for one record. Document leases also carry the protocol Tower acknowledged and the editor session. */
data class EditLease(
    val id: String,
    val token: String,
    val expiresAt: String,
    val documentEditProtocol: String? = null,
    val editorSessionId: String? = null,
)

sealed class LeaseError(message: String) : Exception(message, null, false, false) {
    data class Held(val by: String?, val until: String?) : LeaseError(
        "Someone else is editing this document" + (by?.let { " (${shortLabel(it)})" } ?: "") + ". Your changes stay on this device.",
    )
    data class Invalid(val code: String) : LeaseError("The edit lease is no longer valid ($code). Reopen the editor to continue.")
}

const val LEASE_SECONDS = 120

/** The exclusive-lease document protocol (explicit takeover, fenced previous tokens). */
const val DOCUMENT_EDIT_PROTOCOL = "document_edit_session_v1"

/** The concurrent protocol: several editor sessions at once, each save checked against its base. Selected only when advertised. */
const val CONCURRENT_DOCUMENT_EDIT_PROTOCOL = "document_concurrent_edit_v1"

/**
 * What Tower says about who may edit a document now. Never exposes another editor's token, only the lease identity the
 * explicit takeover is checked against.
 */
data class DocumentEditInspection(
    val supported: Boolean,
    val leaseId: String?,
    val holderNpub: String?,
    val concurrentSupported: Boolean = false,
)

/** `GET …/edit-leases?entity_type=document&entity_id=…`. A server without the route answers 404, which callers treat as "not inspectable". */
suspend fun TowerAPI.inspectDocumentEdit(workspaceId: String, appNpub: String, docId: String): DocumentEditInspection {
    val reply = client.request(
        path = TowerAPI.base(workspaceId) + "/edit-leases",
        query = listOf("entity_type" to "document", "entity_id" to TowerAPI.uuid(docId)),
        appNpub = appNpub,
    )
    val o = obj(reply, "document edit authority")
    val lease = o.obj("lease")
    val protocols = (o["document_edit_protocols"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
    return DocumentEditInspection(
        supported = o.string("document_edit_protocol") == DOCUMENT_EDIT_PROTOCOL,
        leaseId = lease?.string("id"),
        holderNpub = lease?.string("holder_actor_npub"),
        concurrentSupported = protocols?.contains(CONCURRENT_DOCUMENT_EDIT_PROTOCOL) == true,
    )
}

suspend fun TowerAPI.acquireLease(
    workspaceId: String,
    appNpub: String,
    entityType: String,
    entityId: String,
    editorSessionId: String? = null,
    takeoverLeaseId: String? = null,
    documentProtocol: String = DOCUMENT_EDIT_PROTOCOL,
): EditLease {
    val fields = linkedMapOf<String, Any>("entity_type" to entityType, "entity_id" to TowerAPI.uuid(entityId), "ttl_seconds" to LEASE_SECONDS)
    if (entityType == "document" && editorSessionId != null) {
        fields["document_edit_protocol"] = documentProtocol
        fields["editor_session_id"] = TowerAPI.uuid(editorSessionId)
    }
    if (takeoverLeaseId != null) {
        fields["takeover"] = true
        fields["expected_lease_id"] = TowerAPI.uuid(takeoverLeaseId)
    }
    val body = jsonBody(jsonObjectOf(*fields.map { it.key to it.value }.toTypedArray()))
    val reply = client.exchange("POST", TowerAPI.base(workspaceId) + "/edit-leases/acquire", appNpub, body)
    val o = parseJsonObjectOrNull(reply.body)
    if (reply.status == 409) {
        if (o?.string("code") == "edit_session_invalid") throw LeaseError.Invalid("edit_session_invalid")
        val details = o?.obj("details") ?: o
        throw LeaseError.Held(details?.string("holder_actor_npub"), details?.string("expires_at"))
    }
    if (reply.status !in 200..299) throw TowerError.Http(reply.status, o?.string("code"), "edit lease")
    val lease = o?.obj("lease")
    val id = lease?.string("id")
    val token = lease?.string("lease_token")
    if (lease == null || id == null || token == null || lease.string("entity_id")?.lowercase() != entityId.lowercase()) {
        throw TowerError.Malformed("edit lease")
    }
    val marker = o.string("document_edit_protocol")
    // A concurrent acquire is only real when Tower echoes the protocol and this exact session; never silently downgraded.
    if (documentProtocol == CONCURRENT_DOCUMENT_EDIT_PROTOCOL &&
        (marker != documentProtocol || lease.string("editor_session_id")?.lowercase() != editorSessionId?.lowercase())) {
        throw LeaseError.Invalid("concurrent_protocol_not_acknowledged")
    }
    if (takeoverLeaseId != null && marker != DOCUMENT_EDIT_PROTOCOL) throw LeaseError.Invalid("takeover_not_supported")
    return EditLease(id, token, lease.string("expires_at") ?: "", marker, lease.string("editor_session_id"))
}

suspend fun TowerAPI.renewLease(workspaceId: String, appNpub: String, lease: EditLease): EditLease {
    val body = jsonBody(jsonObjectOf("lease_token" to lease.token, "ttl_seconds" to LEASE_SECONDS))
    val reply = client.exchange("POST", TowerAPI.base(workspaceId) + "/edit-leases/" + TowerAPI.uuid(lease.id) + "/renew", appNpub, body)
    val o = parseJsonObjectOrNull(reply.body)
    if (reply.status == 409) throw LeaseError.Invalid(o?.string("code") ?: "expired")
    val next = o?.obj("lease")
    if (reply.status !in 200..299 || next == null) throw TowerError.Http(reply.status, o?.string("code"), "edit lease")
    if (lease.documentEditProtocol == CONCURRENT_DOCUMENT_EDIT_PROTOCOL &&
        (o.string("document_edit_protocol") != lease.documentEditProtocol || next.string("editor_session_id")?.lowercase() != lease.editorSessionId?.lowercase())) {
        throw LeaseError.Invalid("concurrent_protocol_not_acknowledged")
    }
    return EditLease(lease.id, next.string("lease_token") ?: lease.token, next.string("expires_at") ?: lease.expiresAt,
        lease.documentEditProtocol, lease.editorSessionId)
}

suspend fun TowerAPI.releaseLease(workspaceId: String, appNpub: String, lease: EditLease) {
    client.exchange(
        "POST", TowerAPI.base(workspaceId) + "/edit-leases/" + TowerAPI.uuid(lease.id) + "/release", appNpub,
        jsonBody(jsonObjectOf("lease_token" to lease.token)),
    )
}

// MARK: Storage

/** A prepared storage object. Persisted with an upload so a retry resumes it (field names match iOS). */
@Serializable
data class PreparedObject(val objectId: String, val uploadURL: String)

/** A presigned download address Tower offered on another host. */
data class PresignedDownload(val url: String, val sha256: String?, val sizeBytes: Long?)

const val FALLBACK_UPLOAD_LIMIT = 8 * 1024 * 1024

/**
 * Workspace storage prepare (`POST /workspaces/:w/storage/prepare`); Tower assigns the workspace owner and refuses
 * public objects for ordinary content.
 */
suspend fun TowerAPI.prepareStorage(
    workspaceId: String, appNpub: String, contentType: String, sizeBytes: Long, fileName: String, sha256: String,
): PreparedObject {
    val body = jsonBody(
        jsonObjectOf("content_type" to contentType, "size_bytes" to sizeBytes, "file_name" to fileName, "sha256_hex" to sha256, "is_public" to false),
    )
    val o = obj(client.request(method = "POST", path = TowerAPI.base(workspaceId) + "/storage/prepare", appNpub = appNpub, jsonBody = body), "storage prepare")
    val id = lowerUUID(o.string("object_id"))
    val upload = o.string("upload_url")
    if (id == null || o.bool("is_public") == true || upload == null) throw TowerError.Malformed("storage prepare")
    return PreparedObject(id, upload)
}

/**
 * Presigned download URL of a storage object, when Tower offers one on another host (otherwise null: the signed
 * Tower routes are used in-process).
 */
suspend fun TowerAPI.presignedDownloadURL(objectId: String): PresignedDownload? {
    if (client.origin.isFips) return null // Keep bytes on the granted peer; never use an external presigned route.
    val meta = storageObject(objectId) ?: return null
    val raw = meta.string("download_url") ?: return null
    runCatching { TransferPolicy.validate(raw, client.origin.host) }.getOrNull() ?: return null
    return PresignedDownload(raw, meta.string("sha256_hex")?.lowercase(), flexibleLong(meta["size_bytes"]))
}

/** Storage metadata (`GET /api/v4/storage/:id`), or null when the object is gone. */
suspend fun TowerAPI.storageObject(objectId: String): JsonObject? = try {
    obj(client.request(path = "/api/v4/storage/" + TowerAPI.uuid(objectId)), "storage object")
} catch (e: TowerError.Http) {
    if (e.status == 404) null else throw e
}

/**
 * Uploads bytes for a prepared object.
 *
 * - A presigned URL on another HTTPS host gets an **unsigned** PUT: no Authorization header, no cookies, redirects
 *   refused. The NIP-98 identity never leaves the pinned Tower origin.
 * - Tower's own object route (`/api/v4/storage/:id` on the pinned origin) gets the signed JSON upload (≤ 8 MB).
 * - Anything else (another path on the Tower host, plain HTTP elsewhere, credentials in the URL) is refused.
 */
suspend fun TowerAPI.upload(prepared: PreparedObject, bytes: ByteArray, contentType: String) {
    if (client.origin.isFips) {
        if (bytes.size > FALLBACK_UPLOAD_LIMIT) throw FileTransferError.FallbackTooLarge
        client.request(method = "PUT", path = "/api/v4/storage/" + TowerAPI.uuid(prepared.objectId),
            jsonBody = jsonBody(jsonObjectOf("base64_data" to Base64.getEncoder().encodeToString(bytes))))
        return
    }
    val url = prepared.uploadURL.toHttpUrlOrNull()
    if (url == null || FipsUrlPolicy.isProtected(url) || url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null || url.host.isEmpty()) {
        throw FileTransferError.UnsafeUploadURL
    }
    val towerHost = client.origin.host
    val objectPath = "/api/v4/storage/" + TowerAPI.uuid(prepared.objectId)
    val path = TransferPolicy.decodedPath(url)
    if (url.host == towerHost) {
        // Tower's API fallback can advertise http:// behind a proxy: only the exact object path is accepted, and the
        // request goes to the pinned HTTPS origin.
        if (path != objectPath || url.query != null) throw FileTransferError.UnsafeUploadURL
        if (bytes.size > FALLBACK_UPLOAD_LIMIT) throw FileTransferError.FallbackTooLarge
        client.request(method = "PUT", path = objectPath, jsonBody = jsonBody(jsonObjectOf("base64_data" to Base64.getEncoder().encodeToString(bytes))))
        return
    }
    if (url.scheme != "https" || path.startsWith("/api/v4/")) throw FileTransferError.UnsafeUploadURL
    val transfers = transfers
    if (transfers != null) {
        // Out-of-process transfer, keyed by object id so a finished upload is not repeated.
        transfers.upload("upload:" + prepared.objectId, prepared.uploadURL, bytes, contentType, towerHost)
    } else {
        client.putUnsigned(prepared.uploadURL, bytes, contentType)
    }
}

suspend fun TowerAPI.completeStorage(objectId: String, sizeBytes: Long, sha256: String) {
    val o = obj(
        client.request(
            method = "POST", path = "/api/v4/storage/" + TowerAPI.uuid(objectId) + "/complete",
            jsonBody = jsonBody(jsonObjectOf("size_bytes" to sizeBytes, "sha256_hex" to sha256)),
        ),
        "storage complete",
    )
    if (o.string("completed_at") == null) throw FileTransferError.NotAttachable
}

/**
 * Prepare → upload → complete, verifying Tower's recorded size and hash. [existing] resumes an earlier attempt;
 * [onPrepared] persists a fresh prepared object before any bytes are sent. Returns the storage object id.
 */
suspend fun TowerAPI.store(
    workspaceId: String, appNpub: String, bytes: ByteArray, contentType: String, fileName: String,
    existing: PreparedObject?, onPrepared: suspend (PreparedObject) -> Unit,
): String {
    studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption.ensureKnown(client, workspaceId, appNpub)
    if (studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceGuard.isEncrypted(client.origin.url, workspaceId)) return storeSealed(workspaceId, appNpub, bytes, existing, onPrepared)
    val sha = Sha256Hex.of(bytes)
    var prepared = existing
    if (prepared != null && storageObject(prepared.objectId) == null) prepared = null   // gone: prepare a fresh one
    if (prepared == null) {
        val fresh = LocalStages.trace(Stage.UPLOAD_PREPARE) { prepareStorage(workspaceId, appNpub, contentType, bytes.size.toLong(), fileName, sha) }
        onPrepared(fresh)
        prepared = fresh
    }
    val meta = storageObject(prepared.objectId)
    if (meta?.string("completed_at") == null) {
        LocalStages.trace(Stage.UPLOAD_BYTES) { upload(prepared, bytes, contentType) }
        LocalStages.trace(Stage.UPLOAD_COMPLETE) { completeStorage(prepared.objectId, bytes.size.toLong(), sha) }
    }
    val done = LocalStages.trace(Stage.UPLOAD_VERIFY) { storageObject(prepared.objectId) }
    if (done == null || done.string("completed_at") == null || done.string("sha256_hex")?.lowercase() != sha ||
        flexibleLong(done["size_bytes"]) != bytes.size.toLong() || done.bool("is_public") == true
    ) throw FileTransferError.NotAttachable
    return prepared.objectId
}

/**
 * Sync-encrypted workspace upload (protocol 4.6): neutral `storage/prepare` (name, type and hash stay in the sealed message
 * plaintext), seal the bytes to the returned object id at the current epoch, upload through the NStack API, complete with
 * the hash of the stored container. A resumed, not yet completed object is re-sealed (a fresh nonce) under the same id.
 */
private suspend fun TowerAPI.storeSealed(
    workspaceId: String, appNpub: String, bytes: ByteArray, existing: PreparedObject?, onPrepared: suspend (PreparedObject) -> Unit,
): String {
    val origin = client.origin.url
    val session = studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption.current(origin, workspaceId)
        ?: throw studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryptionException.KeyMissing(0)
    var prepared = existing
    if (prepared != null && storageObject(prepared.objectId) == null) prepared = null
    if (prepared == null) {
        val body = jsonBody(jsonObjectOf("file_name" to "nstack-sync.bin", "content_type" to "application/octet-stream",
            "size_bytes" to studio.otherstuff.ambulando.core.wsenc.WorkspaceCipher.sealedBlobSize(bytes.size)))
        val o = obj(client.request(method = "POST", path = TowerAPI.base(workspaceId) + "/storage/prepare", appNpub = appNpub, jsonBody = body), "storage prepare")
        val id = lowerUUID(o.string("object_id"))
        val upload = o.string("upload_url")
        if (id == null || o.bool("is_public") == true || upload == null) throw TowerError.Malformed("storage prepare")
        val fresh = PreparedObject(id, upload)
        onPrepared(fresh)
        prepared = fresh
    }
    studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceGuard.trackObject(origin, prepared.objectId)
    val meta = storageObject(prepared.objectId)
    if (meta?.string("completed_at") == null) {
        val blob = studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption.sealBlob(session, prepared.objectId, bytes)
        // Direct presigned PUT is disabled for sealed workspaces: bytes go through the pinned NStack object route only.
        client.request(method = "PUT", path = "/api/v4/storage/" + TowerAPI.uuid(prepared.objectId), jsonBody = jsonBody(jsonObjectOf("base64_data" to Base64.getEncoder().encodeToString(blob))))
        completeStorage(prepared.objectId, blob.size.toLong(), Sha256Hex.of(blob))
    }
    val done = storageObject(prepared.objectId)
    if (done == null || done.string("completed_at") == null || done.bool("is_public") == true) throw FileTransferError.NotAttachable
    return prepared.objectId
}

/** Stable per exact file edit, including its full authority boundary and immutable base. */
fun fileContentMutation(boundary: studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary, fileId: String, base: String, bytes: ByteArray): String =
    java.util.UUID.nameUUIDFromBytes(kotlinx.serialization.json.JsonArray(listOf(boundary.id,fileId,base,Sha256Hex.of(bytes)).map { kotlinx.serialization.json.JsonPrimitive(it) }).toString().toByteArray()).toString()

/** Native file editors supply their exact record/mutation instead of relying on an open editor or lease. */
suspend fun TowerAPI.storeFileObject(
    boundary: studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary, fileId: String, mutationId: String,
    bytes: ByteArray, contentType: String, fileName: String,
): String {
    require(client.origin.url == boundary.origin)
    return kotlinx.coroutines.withContext(studio.otherstuff.ambulando.core.appdata.FreshCoreDocumentContext(boundary,"files",fileId,mutationId)) {
        store(boundary.workspaceId,boundary.appNpub,bytes,contentType,fileName,null) {}
    }
}

/** Unsigned upload to a presigned object-store URL. Never carries the NIP-98 header or cookies. */
suspend fun TowerClient.putUnsigned(url: String, body: ByteArray, contentType: String) {
    if (origin.isFips) throw FileTransferError.UnsafeUploadURL
    val parsed = url.toHttpUrlOrNull()
    if (parsed == null || FipsUrlPolicy.isProtected(parsed) || parsed.scheme != "https" || parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
        throw FileTransferError.UnsafeUploadURL
    }
    currentCoroutineContext().ensureActive()
    val response = transport.send(TransferPolicy.unsignedRequest(url, "PUT", contentType, body))
    if (response.status !in 200..299) throw TowerError.Http(response.status, null, "upload")
}

/** A fresh lower-case UUID (mutation ids, client request ids). */
fun newRequestId(): String = UUID.randomUUID().toString().lowercase()

/** Metadata only. Never retry with a newer revision than the one the user saw. */
suspend fun TowerAPI.renameDocument(app: String, doc: DocRecord, title: String): DocRecord {
    val name = title.trim()
    require(name.isNotEmpty() && doc.rowVersion > 0 && !doc.archived && !doc.accessRemoved)
    val lease = acquireLease(doc.workspaceId, app, "document", doc.id, UUID.randomUUID().toString())
    try {
        val response = client.request("PATCH", TowerAPI.base(doc.workspaceId) + "/docs/" + TowerAPI.uuid(doc.id),
            appNpub = app, jsonBody = jsonBody(jsonObjectOf("title" to name, "row_version" to doc.rowVersion, "lease_token" to lease.token)))
        val saved = DocRecord.parse(obj(response, "rename").obj("doc") ?: throw TowerError.Malformed("rename"))
        if (saved.id != doc.id || saved.workspaceId != doc.workspaceId || saved.title != name ||
            saved.rowVersion <= doc.rowVersion) throw TowerError.Malformed("renamed document")
        return saved
    } finally {
        withContext(NonCancellable) { runCatching { releaseLease(doc.workspaceId, app, lease) } }
    }
}

suspend fun TowerAPI.renameArtefact(app: String, file: FileRecord, title: String): FileRecord {
    val name = title.trim()
    require(name.isNotEmpty() && file.rowVersion > 0 && !file.archived && !file.accessRemoved)
    val response = client.request("PATCH", TowerAPI.base(file.workspaceId) + "/files/" + TowerAPI.uuid(file.id),
        appNpub = app, jsonBody = jsonBody(jsonObjectOf("display_name" to name, "row_version" to file.rowVersion)))
    val row = obj(response, "rename").obj("file") ?: throw TowerError.Malformed("rename")
    val saved = FileRecord.parse(row)
    if (saved.id != file.id || saved.workspaceId != file.workspaceId || saved.displayName != name ||
        saved.rowVersion <= file.rowVersion) throw TowerError.Malformed("renamed file")
    // PG metadata acknowledgements omit the expanded version and its MIME type.
    // Keep existing content details only for the same object and version.
    if (saved.storageObjectId != file.storageObjectId || row.string("current_version_id") != file.raw.string("current_version_id")) return saved
    val raw = JsonObject(file.raw + row)
    return saved.copy(contentType = saved.contentType ?: file.contentType, sha256 = saved.sha256 ?: file.sha256,
        sizeBytes = saved.sizeBytes ?: file.sizeBytes, raw = raw)
}
