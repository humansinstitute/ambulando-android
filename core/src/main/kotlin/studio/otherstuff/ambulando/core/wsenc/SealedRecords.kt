package studio.otherstuff.ambulando.core.wsenc

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/** The record surfaces of a sync-encrypted workspace that carry a sealed envelope (protocol 4.7). */
enum class SealedKind(val type: String) {
    TASK("task"), TASK_COMMENT("comment"), DOC_COMMENT("comment"), FILE_COMMENT("comment"), DOC("doc"),
    FILE("filemeta"), FOLDER("folder"), THREAD("thread"), REACTION("reaction"),
}

/**
 * Seals and opens the private fields of tasks, comments, docs, file records, folders, threads and reactions, so that the
 * rest of the app keeps reading and writing ordinary plaintext rows. Opening happens before a row reaches SQLite or any
 * parser; sealing happens before a request body is built or signed. Bodies and file bytes use the blob container
 * ([WorkspaceEncryption.sealBlob]); only titles, descriptions, text, labels and emoji travel in these envelopes.
 */
object SealedRecords {
    private const val PLACEHOLDER = "[encrypted]"
    private val json = Json { ignoreUnknownKeys = true }

    private fun obj(vararg pairs: Pair<String, kotlinx.serialization.json.JsonElement>) = JsonObject(linkedMapOf(*pairs))
    private fun v1(vararg pairs: Pair<String, kotlinx.serialization.json.JsonElement>) = obj("v" to JsonPrimitive(1), *pairs).toString().toByteArray(Charsets.UTF_8)
    private fun s(text: String?) = text?.let(::JsonPrimitive) ?: JsonNull
    private fun id(x: String) = x.lowercase()

    // MARK: sealing (send)

    fun sealTask(session: WorkspaceEncryption.Session, channelId: String, taskId: String, title: String, description: String?, metadata: JsonObject = JsonObject(emptyMap())): SyncEnvelope =
        WorkspaceEncryption.seal(session, { e -> EncryptionContext.task(session.workspaceId, e, id(channelId), id(taskId)) },
            v1("title" to JsonPrimitive(title), "description" to s(description), "metadata" to metadata))

    fun sealComment(session: WorkspaceEncryption.Session, parentId: String, commentId: String, body: String, metadata: JsonObject = JsonObject(emptyMap())): SyncEnvelope =
        WorkspaceEncryption.seal(session, { e -> EncryptionContext.comment(session.workspaceId, e, id(parentId), id(commentId)) },
            v1("body" to JsonPrimitive(body), "metadata" to metadata))

    fun sealDocTitle(session: WorkspaceEncryption.Session, channelId: String, docId: String, title: String): SyncEnvelope =
        WorkspaceEncryption.seal(session, { e -> EncryptionContext.doc(session.workspaceId, e, id(channelId), id(docId)) }, v1("title" to JsonPrimitive(title)))

    /** [extra] carries the optional `mime`, `size` and other file-library fields of the `filemeta` plaintext. */
    fun sealFileMeta(session: WorkspaceEncryption.Session, channelId: String, fileId: String, displayName: String, description: String?, extra: JsonObject = JsonObject(emptyMap())): SyncEnvelope =
        WorkspaceEncryption.seal(session, { e -> EncryptionContext.fileMeta(session.workspaceId, e, id(channelId), id(fileId)) },
            obj("v" to JsonPrimitive(1), "display_name" to JsonPrimitive(displayName), "description" to s(description)).let { JsonObject(it + extra) }.toString().toByteArray(Charsets.UTF_8))

    fun sealFolder(session: WorkspaceEncryption.Session, channelId: String, folderId: String, title: String): SyncEnvelope =
        WorkspaceEncryption.seal(session, { e -> EncryptionContext.folder(session.workspaceId, e, id(channelId), id(folderId)) }, v1("title" to JsonPrimitive(title)))

    fun sealThreadTitle(session: WorkspaceEncryption.Session, channelId: String, threadId: String, title: String): SyncEnvelope =
        WorkspaceEncryption.seal(session, { e -> EncryptionContext.thread(session.workspaceId, e, id(channelId), id(threadId)) }, v1("title" to JsonPrimitive(title)))

    fun sealReaction(session: WorkspaceEncryption.Session, targetId: String, reactionId: String, emoji: String): SyncEnvelope =
        WorkspaceEncryption.seal(session, { e -> EncryptionContext.reaction(session.workspaceId, e, id(targetId), id(reactionId)) }, v1("emoji" to JsonPrimitive(emoji)))

    // MARK: opening (receive)

    /**
     * Opens one server row of [kind]. A row of a legacy workspace is returned unchanged. In an encrypted workspace the row must
     * carry its envelope (`metadata.sync_enc`, or top level `sync_enc` for reactions); the returned row has the decrypted
     * columns and no envelope. Deleted rows carry no content and pass with placeholders blanked. A plaintext, tampered, moved or
     * wrongly typed row is [Opened.Rejected] and is never projected.
     */
    fun open(origin: String, workspaceId: String, kind: SealedKind, row: JsonObject): Opened {
        val w = workspaceId.lowercase()
        if (!EncryptedWorkspaceGuard.isEncrypted(origin, w)) return Opened.Ready(row)
        val rowId = str(row, "id")?.lowercase() ?: return Opened.Rejected("record id missing")
        val deleted = str(row, "record_state") == "deleted"
        val envJson = (row["sync_enc"] as? JsonObject) ?: ((row["metadata"] as? JsonObject)?.get("sync_enc") as? JsonObject)
        if (envJson == null) {
            // Server-created threads (create_thread) carry no title ciphertext; deleted rows carry no content.
            return if (deleted || kind == SealedKind.THREAD) Opened.Ready(blank(row, kind)) else Opened.Rejected("record is not sealed")
        }
        val envelope = try { SyncEnvelope.parse(envJson) } catch (e: WorkspaceEncryptionException) { return Opened.Rejected("malformed envelope") }
        val context = try { contextFor(w, envelope.epoch, kind, rowId, row) ?: return Opened.Rejected("record ids missing") } catch (e: WorkspaceEncryptionException) { return Opened.Rejected("invalid record ids") }
        val session = WorkspaceEncryption.current(origin, w) ?: return Opened.Waiting(envelope.epoch)
        val plain = try {
            val key = session.ring.keyFor(envelope.epoch)
            try { WorkspaceCipher.open(key, context, envelope) } finally { key.fill(0) }
        } catch (e: WorkspaceEncryptionException.KeyMissing) { return Opened.Waiting(envelope.epoch)
        } catch (e: WorkspaceEncryptionException) { return Opened.Rejected(e.message ?: "invalid") }
        val p = try { json.parseToJsonElement(plain.decodeToString()).jsonObject } catch (e: Exception) { return Opened.Rejected("unreadable plaintext") }
        if ((p["v"] as? JsonPrimitive)?.longOrNull != 1L) return Opened.Rejected("unknown plaintext version")
        return apply(kind, row, p)?.let { Opened.Ready(it) } ?: Opened.Rejected("unreadable plaintext")
    }

    private fun str(row: JsonObject, key: String) = (row[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun contextFor(w: String, epoch: Long, kind: SealedKind, rowId: String, row: JsonObject): EncryptionContext? {
        fun f(k: String) = str(row, k)?.lowercase()
        return when (kind) {
            SealedKind.TASK -> EncryptionContext.task(w, epoch, f("channel_id") ?: return null, rowId)
            SealedKind.DOC -> EncryptionContext.doc(w, epoch, f("channel_id") ?: return null, rowId)
            SealedKind.FILE -> EncryptionContext.fileMeta(w, epoch, f("channel_id") ?: return null, rowId)
            SealedKind.FOLDER -> EncryptionContext.folder(w, epoch, f("channel_id") ?: return null, rowId)
            SealedKind.THREAD -> EncryptionContext.thread(w, epoch, f("channel_id") ?: return null, rowId)
            SealedKind.TASK_COMMENT -> EncryptionContext.comment(w, epoch, f("task_id") ?: return null, rowId)
            SealedKind.DOC_COMMENT -> EncryptionContext.comment(w, epoch, f("doc_id") ?: return null, rowId)
            SealedKind.FILE_COMMENT -> EncryptionContext.comment(w, epoch, f("file_id") ?: return null, rowId)
            SealedKind.REACTION -> EncryptionContext.reaction(w, epoch, f("target_id") ?: return null, rowId)
        }
    }

    private fun strip(row: JsonObject): JsonObject {
        val meta = row["metadata"] as? JsonObject
        val base = if (meta != null) JsonObject(row + ("metadata" to JsonObject(meta - "sync_enc"))) else row
        return JsonObject(base - "sync_enc")
    }

    /** Deleted or unsealed-by-design rows: the placeholder text must not become content. */
    private fun blank(row: JsonObject, kind: SealedKind): JsonObject {
        var out = strip(row)
        for (k in columns(kind)) if (str(out, k) == PLACEHOLDER) out = JsonObject(out + (k to JsonPrimitive("")))
        return out
    }

    private fun columns(kind: SealedKind) = when (kind) {
        SealedKind.TASK -> listOf("title", "description")
        SealedKind.TASK_COMMENT, SealedKind.DOC_COMMENT, SealedKind.FILE_COMMENT -> listOf("body")
        SealedKind.DOC, SealedKind.FOLDER, SealedKind.THREAD -> listOf("title")
        SealedKind.FILE -> listOf("display_name", "description")
        SealedKind.REACTION -> listOf("emoji")
    }

    private fun apply(kind: SealedKind, row: JsonObject, p: JsonObject): JsonObject? {
        val out = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(strip(row))
        fun text(k: String): String? = (p[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val meta = (p["metadata"] as? JsonObject)
        when (kind) {
            SealedKind.TASK -> {
                out["title"] = JsonPrimitive(text("title") ?: return null)
                out["description"] = text("description")?.let(::JsonPrimitive) ?: JsonNull
            }
            SealedKind.TASK_COMMENT, SealedKind.DOC_COMMENT, SealedKind.FILE_COMMENT -> out["body"] = JsonPrimitive(text("body") ?: return null)
            SealedKind.DOC, SealedKind.FOLDER, SealedKind.THREAD -> out["title"] = JsonPrimitive(text("title") ?: return null)
            SealedKind.FILE -> {
                out["display_name"] = JsonPrimitive(text("display_name") ?: return null)
                out["description"] = text("description")?.let(::JsonPrimitive) ?: JsonNull
                text("mime")?.let { out["content_type"] = JsonPrimitive(it) }
                (p["size"] as? JsonPrimitive)?.longOrNull?.let { out["size_bytes"] = JsonPrimitive(it) }
            }
            SealedKind.REACTION -> out["emoji"] = JsonPrimitive(text("emoji") ?: return null)
        }
        if (meta != null) {
            val existing = out["metadata"] as? JsonObject ?: JsonObject(emptyMap())
            // The server owns structural metadata (for example a comment's resolve status): its keys win over the sealed ones.
            out["metadata"] = JsonObject(meta + existing)
        }
        return JsonObject(out)
    }
}
