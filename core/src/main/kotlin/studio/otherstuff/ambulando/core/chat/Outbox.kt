package studio.otherstuff.ambulando.core.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import studio.otherstuff.ambulando.core.crypto.IdentityError
import studio.otherstuff.ambulando.core.crypto.IdentityService
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.crypto.MessageInstructionSignature
import studio.otherstuff.ambulando.core.docs.DocumentSaver
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.store.ChatTarget
import studio.otherstuff.ambulando.core.store.state
import studio.otherstuff.ambulando.core.store.Draft
import studio.otherstuff.ambulando.core.store.ConnectionRecord
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.workspaces
import studio.otherstuff.ambulando.core.store.isChannelAccessRemoved
import studio.otherstuff.ambulando.core.store.isAccessRemoved
import studio.otherstuff.ambulando.core.store.FlaggedTable
import studio.otherstuff.ambulando.core.store.OutboxItem
import studio.otherstuff.ambulando.core.store.OutboxRemoval
import studio.otherstuff.ambulando.core.store.OutboxState
import studio.otherstuff.ambulando.core.store.PendingAttachment
import studio.otherstuff.ambulando.core.store.acknowledgeSend
import studio.otherstuff.ambulando.core.store.retryAsPlainMention
import studio.otherstuff.ambulando.core.store.claimOutboxSend
import studio.otherstuff.ambulando.core.store.discardOutbox
import studio.otherstuff.ambulando.core.store.draft
import studio.otherstuff.ambulando.core.store.editDraftAttachments
import studio.otherstuff.ambulando.core.store.enqueueSend
import studio.otherstuff.ambulando.core.store.freezeOutbox
import studio.otherstuff.ambulando.core.store.markOutbox
import studio.otherstuff.ambulando.core.store.outbox
import studio.otherstuff.ambulando.core.store.outboxItem
import studio.otherstuff.ambulando.core.store.recoverRejectedAudioRequest
import studio.otherstuff.ambulando.core.store.retryOutbox
import studio.otherstuff.ambulando.core.store.thread
import studio.otherstuff.ambulando.core.store.unfreezeOutbox
import studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption
import studio.otherstuff.ambulando.core.wsenc.refresh
import studio.otherstuff.ambulando.core.store.updateOutboxAttachments
import studio.otherstuff.ambulando.core.sync.SyncBackoff
import studio.otherstuff.ambulando.core.sync.SyncScheduler
import studio.otherstuff.ambulando.core.sync.SyncPriority
import studio.otherstuff.ambulando.core.transport.FileTransferError
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.MessageRecord
import studio.otherstuff.ambulando.core.transport.ObjectTransfers
import studio.otherstuff.ambulando.core.transport.PreparedObject
import studio.otherstuff.ambulando.core.transport.ThreadRecord
import studio.otherstuff.ambulando.core.transport.TowerAPI
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerError
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.WorkspaceRecord
import studio.otherstuff.ambulando.core.transport.channelFiles
import studio.otherstuff.ambulando.core.transport.bool
import studio.otherstuff.ambulando.core.transport.jsonBody
import studio.otherstuff.ambulando.core.transport.jsonObjectOf
import studio.otherstuff.ambulando.core.transport.obj
import studio.otherstuff.ambulando.core.transport.objects
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import studio.otherstuff.ambulando.core.transport.store
import studio.otherstuff.ambulando.core.transport.string
import java.io.File

/** How a send attempt ended. Retryable outcomes resend the same frozen request later; permanent ones wait for the user. */
sealed class SendOutcome {
    data class Accepted(val replayed: Boolean) : SendOutcome()
    data class Retryable(val status: Int?, val code: String?, val message: String) : SendOutcome()
    data class Permanent(val status: Int, val code: String?, val message: String) : SendOutcome()
}

object OutboxRequest {
    // This validation refusal precedes storage. The server identifies the field but
    // not the actor. Keep every label visible without routing the rejected list.
    internal fun plainMentionBody(body: String, mentions: List<Mention>, response: ByteArray): String? {
        if (mentions.isEmpty() || mentions.any { !it.type.isActor || it.token !in body }) return null
        val error = parseJsonObjectOrNull(response) ?: return null
        if (error.string("code") != "validation_error") return null
        val field = error.obj("details")?.objects("fields")?.singleOrNull() ?: return null
        if (field.string("path") != "metadata.mentions" || field.string("code") != "inaccessible_actor") return null
        return mentions.fold(body) { text, actor -> text.replace(actor.token, actor.visible) }
    }

    /** Tower trims the body before verifying the kind 33358 content, so the client signs the trimmed text. */
    fun normalizedBody(text: String): String = text.trim()

    /**
     * Builds the exact JSON bytes for `POST /channels/:c/messages`, including the kind 33358 instruction signature over
     * `body` with the workspace, channel and (for replies) thread tags. These bytes are frozen and reused for every retry.
     */
    suspend fun build(item: OutboxItem, signer: EventSigner, inheritedAgentRecipient: String? = null,
        receipts:Map<String,kotlinx.serialization.json.JsonObject> = emptyMap()): ByteArray {
        val sealedWorkspace = studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption.isEncrypted(item.origin, item.workspaceId)
        if (sealedWorkspace) return buildSealed(item, signer, inheritedAgentRecipient, receipts)
        val signed = MessageInstructionSignature.sign(item.body, item.workspaceId, item.channelId, item.threadId, signer = signer)
        if (signed.signerNpub != item.signerNpub) throw IdentityError.SignerMismatch
        val o = LinkedHashMap<String, Any?>()
        o["body"] = item.body
        o["client_request_id"] = item.id
        o["message_signature"] = signed.requestObject
        if (item.threadId != null) o["thread_id"] = item.threadId else o["create_thread"] = true
        if (item.mentions.isNotEmpty()) o["mentions"] = item.mentions.map { it.requestObject }
        val wire = item.attachments.mapNotNull { it.wire }
        if (wire.size != item.attachments.size || !item.attachments.all { it.complete }) throw FileTransferError.NotAttachable
        // Storage links in the body are attachments too (the web's chat storage attachment merge).
        val attachments = StorageMarkdown.merged(wire, item.body)
        val metadata = linkedMapOf<String, Any?>()
        item.artefactContext?.let { metadata[ArtefactChatContext.KEY] = ArtefactChatContext.validate(it, item.target) }
        if (attachments.isNotEmpty()) metadata["attachments"] = attachments.map { attachment ->
            receipts[attachment.storageObjectId]?.takeIf { receipt ->
                attachment.sizeBytes==null && receipt.string("storage_object_id")==attachment.storageObjectId &&
                    receipt.string("filename")==attachment.filename && receipt.string("kind")==attachment.kind
            } ?: attachment.requestObject
        }
        if (item.threadId != null && item.mentions.isEmpty() && inheritedAgentRecipient != null &&
            studio.otherstuff.ambulando.core.nostr.NostrKeys.isValidNpub(inheritedAgentRecipient)) {
            metadata["agent_direct_recipient_npub"] = inheritedAgentRecipient
        }
        if (metadata.isNotEmpty()) o["metadata"] = metadata
        return jsonBody(jsonObjectOf(*o.toList().toTypedArray()))
    }

    /**
     * Sync-encrypted workspace (`nstack-sync-v1`): the body and metadata (attachment descriptors, artefact context) are sealed
     * with the current epoch key before anything leaves the process, the instruction signature covers the envelope hash,
     * and only structure goes in the clear (ids, thread link, mention recipients, attachment object ids). The message id is
     * the outbox id so the AAD is known up front and a retry replays the same record. Throws
     * [studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryptionException.KeyMissing] while the key is not held: the row waits.
     */
    private suspend fun buildSealed(item: OutboxItem, signer: EventSigner, inheritedAgentRecipient: String?,
        receipts: Map<String, kotlinx.serialization.json.JsonObject>): ByteArray {
        val enc = studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption
        val session = enc.session(item.origin, item.workspaceId, item.signerNpub)
        val wire = item.attachments.mapNotNull { it.wire }
        if (wire.size != item.attachments.size || !item.attachments.all { it.complete }) throw FileTransferError.NotAttachable
        val attachments = StorageMarkdown.merged(wire, item.body)
        val metadata = linkedMapOf<String, Any?>()
        item.artefactContext?.let { metadata[ArtefactChatContext.KEY] = ArtefactChatContext.validate(it, item.target) }
        if (attachments.isNotEmpty()) metadata["attachments"] = attachments.map { attachment ->
            receipts[attachment.storageObjectId]?.takeIf { receipt ->
                attachment.sizeBytes == null && receipt.string("storage_object_id") == attachment.storageObjectId &&
                    receipt.string("filename") == attachment.filename && receipt.string("kind") == attachment.kind
            } ?: attachment.requestObject
        }
        if (item.threadId != null && item.mentions.isEmpty() && inheritedAgentRecipient != null &&
            studio.otherstuff.ambulando.core.nostr.NostrKeys.isValidNpub(inheritedAgentRecipient)) {
            metadata["agent_direct_recipient_npub"] = inheritedAgentRecipient
        }
        val envelope = enc.sealMessage(session, item.channelId, item.id, item.body,
            if (metadata.isEmpty()) kotlinx.serialization.json.JsonObject(emptyMap()) else jsonObjectOf(*metadata.toList().toTypedArray()))
        val signed = MessageInstructionSignature.sign(envelope.signedBody(), item.workspaceId, item.channelId, item.threadId, signer = signer)
        if (signed.signerNpub != item.signerNpub) throw IdentityError.SignerMismatch
        val o = LinkedHashMap<String, Any?>()
        o["id"] = item.id
        o["enc"] = kotlinx.serialization.json.Json.parseToJsonElement(envelope.canonicalJson())
        o["message_signature"] = signed.requestObject
        if (item.threadId != null) o["thread_id"] = item.threadId else o["create_thread"] = true
        if (item.mentions.isNotEmpty()) o["mentions"] = item.mentions.map { mapOf("type" to it.type.raw, "npub" to it.npub) }
        if (attachments.isNotEmpty()) o["attachments"] = attachments.map { mapOf("storage_object_id" to it.storageObjectId) }
        o["client_request_id"] = item.id
        return jsonBody(jsonObjectOf(*o.toList().toTypedArray()))
    }

    /**
     * Classifies Tower's answer. Codes follow the route: `idempotency_conflict` (409), `thread_not_found` /
     * `channel_not_found` (404), `validation_error` (400) and authorization denials (403) are permanent.
     */
    fun classify(status: Int, body: ByteArray, attempts: Int): SendOutcome {
        val o = parseJsonObjectOrNull(body)
        if (status in 200..299) return SendOutcome.Accepted(o?.bool("replayed") == true)
        val code = o?.string("code")?.takeIf { it.matches(Regex("[a-z][a-z0-9_]{0,63}")) }
        val diagnostic = "POST channels/:channel/messages; HTTP $status" + (code?.let { "; $it" } ?: "")
        return when {
            status == 409 && (code == "stale_encryption_epoch" || code == "encryption_rotation_required") -> SendOutcome.Retryable(
                status, code, "This workspace's encryption key changed. Your message is kept and will be sent sealed with the new key.",
            )
            status == 409 && code == "unsupported_crypto_capability" || status == 422 && code == "plaintext_write_rejected" -> SendOutcome.Permanent(
                status, code, "This action is not supported in an encrypted workspace. Nothing was sent. ($diagnostic)",
            )
            status == 409 && code == "idempotency_conflict" -> SendOutcome.Permanent(
                status, code, "Tower already has a different message with this request. Edit and send it as a new message.",
            )
            status == 409 && code == "message_attachment_conflict" -> SendOutcome.Permanent(
                status, code, "Tower could not attach this recording or file. Your send is saved. Retry checks its original channel. ($diagnostic)",
            )
            status == 404 && code == "thread_not_found" -> SendOutcome.Permanent(status, code, "This thread no longer exists.")
            status == 404 && code == "channel_not_found" -> SendOutcome.Permanent(status, code, "This channel no longer exists.")
            status == 403 -> SendOutcome.Permanent(status, code, "You do not have permission to post here.")
            status == 401 && attempts < 3 -> SendOutcome.Retryable(status, code, "Tower did not accept the signature; retrying with a fresh one.")
            status == 401 -> SendOutcome.Permanent(status, code, "Tower did not accept this identity's signature.")
            status == 408 || status == 425 || status == 429 || status in 500..599 ->
                SendOutcome.Retryable(status, code, "Tower is unavailable (HTTP $status); will retry.")
            else -> SendOutcome.Permanent(status, code, "Tower rejected this send. It is saved on this device. ($diagnostic)")
        }
    }
}

/**
 * Sends the durable outbox through [SyncEngine] at `USER` priority (ahead of catch-up, never in its slots).
 *
 * - Only rows for this connection, origin and the unlocked signer are sent; each request is built from the row, never
 *   from what the screen currently shows.
 * - A row is signed once (explicit unlock required) and its exact bytes are frozen; each attempt gets a fresh NIP-98
 *   header over those bytes. Tower's `client_request_id` replay makes a resend after a lost response safe.
 * - Order is kept per conversation: after a retryable failure later rows of that conversation wait for the next pass.
 * - A synced copy carrying the row's `client_request_id` and signer retires the row (the store does this on write).
 */
class OutboxSender(
    val store: LocalStore,
    val engine: SyncScheduler,
    val identity: IdentityService,
    val transport: HttpTransport,
    /** Directory holding staged attachment bytes (privacy-stripped images) until their message is accepted. */
    val staging: File? = null,
    /** Out-of-process transfers for presigned attachment uploads (null: in-process). */
    val transfers: ObjectTransfers? = null,
    private val random: () -> Double = { Math.random() },
    /** The one workspace this outbox belongs to (a runtime's): a message for another is refused instead of queued here. */
    private val boundary: studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary? = null,
) {
    companion object {
        fun key(connection: ConnectionRecord): String = "outbox:${connection.id}"

        /** User-facing text for a transport failure (shared with the write queue and document saves). */
        fun networkMessage(error: Throwable): String = DocumentSaver.networkMessage(error)

        /** Reads Tower's message (and thread) from a 200/201 reply. A new conversation's message is its thread's source. */
        fun acknowledgement(body: ByteArray, item: OutboxItem): Pair<MessageRecord, ThreadRecord?>? {
            val o = parseJsonObjectOrNull(body) ?: return null
            val raw = o.obj("message") ?: return null
            // An encrypted workspace's reply carries only the sealed envelope: open it (or keep the send unconfirmed) before it can reach the store.
            val row = when (val opened = studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption.openMessage(item.origin, item.workspaceId, raw)) {
                is studio.otherstuff.ambulando.core.wsenc.Opened.Ready -> opened.row
                else -> return null
            }
            val message = runCatching { MessageRecord.parse(row) }.getOrNull() ?: return null
            if (message.workspaceId != item.workspaceId || message.channelId != item.channelId) return null
            val thread = o.obj("thread")?.let { runCatching { ThreadRecord.parse(it) }.getOrNull() }
            var source = message.threadSourceId
            if (source == null && thread != null && thread.id == message.threadId) source = thread.sourceMessageId ?: (if (item.createThread) message.id else null)
            if (source == null && item.createThread && message.threadId != null) source = message.id
            val resolved = message.copy(
                threadSourceId = source, senderNpub = message.senderNpub ?: item.signerNpub, clientRequestId = message.clientRequestId ?: item.id,
            )
            return resolved to thread
        }
    }

    /**
     * Writes privacy-stripped image bytes into the staging directory and returns the attachment to send with a message.
     * (The app strips image metadata before handing the bytes over.)
     */
    fun stage(bytes: ByteArray, filename: String, mimeType: String = "image/png"): PendingAttachment {
        val directory = staging ?: throw FileTransferError.NotAttachable
        directory.mkdirs()
        val attachment = PendingAttachment(filename = filename, mimeType = mimeType, sizeBytes = bytes.size.toLong(), sha256 = Sha256Hex.of(bytes),
            staged = "")
        val named = attachment.copy(staged = "attachment-${attachment.id}")
        File(directory, named.staged).writeBytes(bytes)
        return named
    }

    /** Keeps the original recording bytes with the durable outbox until Tower acknowledges the message. */
    fun retainUploadedAudio(id: String, bytes: ByteArray, filename: String, objectId: String): PendingAttachment {
        require(java.util.UUID.fromString(id).toString() == id)
        val directory = staging ?: throw FileTransferError.NotAttachable
        directory.mkdirs()
        val attachment = PendingAttachment(id = id, filename = filename, mimeType = "audio/mp4",
            sizeBytes = bytes.size.toLong(), sha256 = Sha256Hex.of(bytes), staged = "attachment-$id",
            objectId = objectId, complete = true, kind = "file")
        studio.otherstuff.ambulando.core.crypto.AtomicFiles.write(File(directory, attachment.staged), bytes)
        return attachment
    }

    /**
     * Stages a text attachment (pasted or edited) as its exact UTF-8 bytes in the staging directory. The file is
     * written and flushed before the caller records it in the draft, so a stored draft never names missing bytes.
     */
    fun stageText(text: String, filename: String, source: String): PendingAttachment {
        val directory = staging ?: throw FileTransferError.NotAttachable
        val bytes = TextAttachments.bytes(text)
        if (bytes.size > TextAttachments.MAX_BYTES) throw FileTransferError.TextTooLarge
        directory.mkdirs()
        val base = PendingAttachment(
            filename = TextAttachments.normalizeName(filename), mimeType = TextAttachments.CONTENT_TYPE, sizeBytes = bytes.size.toLong(),
            sha256 = Sha256Hex.of(bytes), staged = "", kind = "file", text = TextAttachmentInfo.of(text, source),
        )
        val named = base.copy(staged = "attachment-${base.id}")
        val target = File(directory, named.staged)
        val temp = File(directory, named.staged + ".tmp")
        temp.outputStream().use { it.write(bytes); it.fd.sync() }
        if (!temp.renameTo(target)) { temp.delete(); throw FileTransferError.NotAttachable }
        return named
    }

    /** The staged text of an attachment (bounded by [TextAttachments.MAX_BYTES]); null when its bytes are gone. */
    fun readStagedText(attachment: PendingAttachment): String? {
        val directory = staging ?: return null
        val file = File(directory, attachment.staged)
        if (!file.isFile || file.length() > TextAttachments.MAX_BYTES) return null
        val bytes = file.readBytes()
        if (Sha256Hex.of(bytes) != attachment.sha256) return null
        return TextAttachments.text(bytes)
    }

    /**
     * Adds pasted text to one composer's durable attachments. The bytes are staged first, then the draft row is updated in
     * a single writer step that also picks the next free `Pasted text N.txt` name. Returns the stored attachment.
     */
    suspend fun addDraftText(target: ChatTarget, text: String, source: String = TextAttachmentInfo.SOURCE_PASTE): PendingAttachment {
        val staged = stageText(text, "${PastedTextPolicy.BASE_NAME}.${PastedTextPolicy.EXTENSION}", source)
        var stored = staged
        try {
            store.writer.editDraftAttachments(target) { list ->
                stored = staged.copy(filename = PastedTextPolicy.nextName(list.map { it.filename }))
                list + stored
            }
        } catch (e: Throwable) { removeStaged(listOf(staged)); throw e }
        return stored
    }

    /** Removes one staged attachment from the composer and deletes its bytes. */
    suspend fun removeDraftText(target: ChatTarget, id: String) {
        var removed: PendingAttachment? = null
        store.writer.editDraftAttachments(target) { list -> list.filter { if (it.id == id) { removed = it; false } else true } }
        removed?.let { removeStaged(listOf(it)) }
    }

    /** Saves an edited composer attachment: new exact bytes (and name) replace the old ones in place. */
    suspend fun replaceDraftText(target: ChatTarget, id: String, text: String, filename: String): PendingAttachment? {
        val old = store.reader.draft(target)?.attachments?.firstOrNull { it.id == id } ?: return null
        val fresh = stageText(text, filename, old.text?.source ?: TextAttachmentInfo.SOURCE_PASTE)
        var replaced: PendingAttachment? = null
        try {
            store.writer.editDraftAttachments(target) { list ->
                list.map { if (it.id == id) fresh.copy(id = id).also { n -> replaced = n } else it }
            }
        } catch (e: Throwable) { removeStaged(listOf(fresh)); throw e }
        if (replaced == null) { removeStaged(listOf(fresh)); return null }
        removeStaged(listOf(old))
        return replaced
    }

    /** Deletes the staged bytes of attachments the composer dropped (never those of a queued message). */
    fun dropStaged(attachments: List<PendingAttachment>) = removeStaged(attachments)

    /** Composes a message into the outbox (clearing that draft) and starts sending if unlocked. */
    suspend fun send(
        text: String, mentions: List<Mention>, target: ChatTarget, connection: ConnectionRecord, workspace: WorkspaceRecord,
        attachments: List<PendingAttachment> = emptyList(), artefactContext: String? = null, expectedDraft: Draft? = null,
    ): OutboxItem? {
        if (target.connectionId != connection.id || target.workspaceId != workspace.id) throw TowerError.UnsafePath
        boundary?.requireOwns(connection, workspace)
        val encoded = MentionCodec.encode(text, mentions)
        val body = OutboxRequest.normalizedBody(encoded.body)
        if (body.isEmpty() && attachments.isEmpty()) return null
        // Staged bytes must still be on the device before the message is accepted into the outbox.
        if (attachments.any { it.staged.isEmpty() || !File(staging ?: throw FileTransferError.NotAttachable, it.staged).isFile }) throw FileTransferError.NotAttachable
        // A pasted item still uploading would otherwise be sent as its placeholder text.
        if (UploadToken.containsAny(body)) throw ComposerUploadException(ComposerUploadError.UNRESOLVED)
        val item = store.writer.enqueueSend(target, connection.origin, connection.signerNpub, workspace.appNpub, body, encoded.mentions, attachments, artefactContext = artefactContext, expectedDraft = expectedDraft)
        kick(connection)
        return item
    }

    /** Drops a confirmed local retry, cancels one unsubmitted send, or transfers it and its staged bytes to an empty composer. */
    suspend fun discard(id: String, restoreDraft: Boolean, confirmedRequest: ByteArray? = null): OutboxRemoval {
        if (restoreDraft) {
            val item = store.reader.outboxItem(id) ?: return OutboxRemoval.Missing
            val staged = withContext(kotlinx.coroutines.Dispatchers.IO) {
                item.attachments.all { attachment -> staging?.let { File(it, attachment.staged).isFile } == true }
            }
            if (!staged) return OutboxRemoval.CannotRestore
        }
        val result = store.writer.discardOutbox(id, restoreDraft, confirmedRequest)
        if (!restoreDraft && result is OutboxRemoval.Removed) {
            withContext(NonCancellable + kotlinx.coroutines.Dispatchers.IO) { removeStaged(result.attachments) }
        }
        return result
    }

    private fun removeStaged(attachments: List<PendingAttachment>) {
        val directory = staging ?: return
        for (a in attachments) if (a.staged.isNotEmpty()) File(directory, a.staged).delete()
    }

    /** Uploads a row's staged images (prepare → upload → complete, resumable), recording progress on the row. */
    private suspend fun uploadAttachments(item: OutboxItem, api: TowerAPI): OutboxItem {
        if (item.attachments.all { it.complete }) return item
        val directory = staging ?: throw FileTransferError.NotAttachable
        val attachments = item.attachments.toMutableList()
        for (index in attachments.indices) {
            val a = attachments[index]
            if (a.complete) continue
            val file = File(directory, a.staged)
            if (!file.isFile) throw FileTransferError.NotAttachable
            val bytes = file.readBytes()
            if (Sha256Hex.of(bytes) != a.sha256) throw FileTransferError.Integrity
            val previous = a.objectId?.let { id -> a.uploadURL?.let { PreparedObject(id, it) } }
            val current = attachments.toList()
            val context = studio.otherstuff.ambulando.core.appdata.FreshCoreMessagingContext(
                studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary(item.origin,item.signerNpub,item.appNpub,item.workspaceId), item.channelId, a.id)
            val objectId = kotlinx.coroutines.withContext(context) {
                api.store(item.workspaceId, item.appNpub, bytes, a.mimeType, a.filename, previous) { fresh ->
                    val next = current.toMutableList()
                    next[index] = next[index].copy(objectId = fresh.objectId, uploadURL = fresh.uploadURL)
                    store.writer.updateOutboxAttachments(item.id, next)
                }
            }
            attachments[index] = a.copy(objectId = objectId, complete = true)
            store.writer.updateOutboxAttachments(item.id, attachments)
        }
        return OutboxItem(item.id, item.connectionId, item.origin, item.signerNpub, item.workspaceId, item.appNpub, item.channelId, item.threadId,
            item.createThread, item.body, item.mentions, item.request, item.state, item.attempts, item.lastStatus, item.lastCode, item.lastError,
            item.createdAt, attachments)
    }

    /** Narrow prior-build recovery: keep the signed body linking the original File, remove its duplicate attachment claim. */
    internal fun legacyAudioFileReference(item: OutboxItem): ByteArray? {
        val audio = item.attachments.singleOrNull() ?: return null
        val objectId = audio.objectId ?: return null
        if (!audio.complete || audio.mimeType != "audio/mp4" || item.body != StorageMarkdown.file(objectId, audio.filename)) return null
        val request = parseJsonObjectOrNull(item.request ?: return null) ?: return null
        if (request.string("client_request_id") != item.id || request.string("body") != item.body) return null
        val metadata = request.obj("metadata") ?: return null
        val attachments = metadata.objects("attachments") ?: return null
        if (attachments.size != 1 || attachments.single().string("storage_object_id") != objectId) return null
        val remaining = kotlinx.serialization.json.JsonObject(metadata.filterKeys { it != "attachments" })
        val repaired = request.toMutableMap()
        if (remaining.isEmpty()) repaired.remove("metadata") else repaired["metadata"] = remaining
        return jsonBody(kotlinx.serialization.json.JsonObject(repaired))
    }

    /** User Retry: back to the queue (or to signing, if never signed), sent at once. */
    suspend fun retry(id: String, connection: ConnectionRecord) {
        val item = store.reader.outboxItem(id) ?: return
        if (item.connectionId != connection.id || item.origin != connection.origin || item.signerNpub != connection.signerNpub) throw TowerError.UnsafePath
        // An explicit, definitive attachment conflict rolled back Tower's message transaction. Never rewrite
        // ambiguous/network failures or idempotency conflicts. Keep the same request id to prevent duplicates.
        if (item.state == OutboxState.FAILED && item.lastStatus == 409 && item.lastCode == "message_attachment_conflict") {
            val replacement = legacyAudioFileReference(item)
            if (replacement != null) {
                identity.requireSigner(item.signerNpub)
                val api = TowerAPI(TowerClient(TowerOrigin(item.origin), transport, identity), transfers)
                val files = api.channelFiles(item.workspaceId, item.appNpub, item.channelId)
                val audio = item.attachments.single()
                if (files.items.any { it.storageObjectId == audio.objectId && !it.archived }) {
                    store.writer.recoverRejectedAudioRequest(id, requireNotNull(item.request), replacement)
                } else if (audio.staged.isEmpty()) {
                    store.writer.markOutbox(id, OutboxState.FAILED, item.lastStatus, item.lastCode,
                        "The original channel File could not be verified. Your uploaded recording and saved send are kept. Open Files in the original channel to check access, then retry.")
                    return
                }
            }
        }
        store.writer.retryOutbox(id)
        kick(connection, force = true)
    }

    /** Schedules a pass over this connection's outbox (after unlock, on reconnect, or as the automatic retry). */
    suspend fun kick(connection: ConnectionRecord, force: Boolean = false, delayMillis: Long? = null) {
        engine.enqueue(key(connection), SyncPriority.USER, force, delayMillis) { drain(connection) }
    }

    /** One pass over the outbox. Locked or mismatched identity: nothing is signed or sent; rows simply wait. */
    internal suspend fun drain(connection: ConnectionRecord) {
        val state = identity.state()
        if (state !is IdentityState.Unlocked || state.npub != connection.signerNpub) return
        val npub = state.npub
        val client = TowerClient(TowerOrigin(connection.origin), transport, identity)
        val blocked = HashSet<String>()     // conversations waiting behind a retryable failure
        var nextRetry: Int? = null
        fun scheduleRetry(attempts: Int) { nextRetry = minOf(nextRetry ?: Int.MAX_VALUE, attempts) }
        for (item in store.reader.outbox(connection.id, npub)) {
            currentCoroutineContext().ensureActive()
            if (item.origin != connection.origin || item.signerNpub != npub) continue
            if (store.reader.workspaces(connection.id).any { it.id == item.workspaceId && it.accessRemoved } ||
                store.reader.isChannelAccessRemoved(item.workspaceId, item.channelId) ||
                item.threadId?.let { store.reader.isAccessRemoved(item.workspaceId, FlaggedTable.THREADS, it) } == true) {
                store.writer.markOutbox(item.id, OutboxState.FAILED, code = "access_removed", error = "No longer available to you. Your unsent message is kept on this device.")
                continue
            }
            val conversation = item.target.draftKey
            if (item.state == OutboxState.FAILED || item.state == OutboxState.SENDING) continue
            if (conversation in blocked) continue
            // Read the workspace's encryption state before deciding how to build the first request (no plaintext race); unreadable means wait.
            try { studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption.ensureKnown(client, item.workspaceId, item.appNpub, item.signerNpub) } catch (e: studio.otherstuff.ambulando.core.wsenc.EncryptionStateUnknown) {
                store.writer.markOutbox(item.id, OutboxState.RETRYING, null, "encryption_state_unknown",
                    "Checking this workspace's encryption first. Your message is kept on this device and is not sent until that is known.", countAttempt = true)
                blocked.add(conversation); scheduleRetry(item.attempts + 1); continue
            }
            if (studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption.isEncrypted(item.origin, item.workspaceId) && !sealingReady(client, item, npub)) {
                waitForKey(item); blocked.add(conversation); scheduleRetry(item.attempts + 1); continue
            }
            var request = item.request
            if (request == null) {
                identity.requireSigner(item.signerNpub)
                val ready = try {
                    uploadAttachments(item, TowerAPI(client, transfers))
                } catch (e: Throwable) {
                    if (e is CancellationException || !currentCoroutineContext().isActive) throw cancellation(e)
                    val http = e as? TowerError.Http
                    // A signed storage request denied by Tower needs user Retry, just like a denied message POST.
                    // An unsigned object-provider upload can also return 403 (for example on an expired URL).
                    val permanent = e is FileTransferError || (http?.status == 403 && http.stage != "upload")
                    store.writer.markOutbox(
                        item.id, if (permanent) OutboxState.FAILED else OutboxState.RETRYING,
                        status = http?.status, code = http?.code?.takeIf { it.matches(Regex("[a-z][a-z0-9_]{0,63}")) },
                        error = "Attachment upload: " + networkMessage(e), countAttempt = true,
                    )
                    if (!permanent) {
                        blocked.add(conversation)
                        scheduleRetry(item.attempts + 1)
                    }
                    continue
                }
                val inherited = ready.threadId?.takeUnless { store.reader.state("outbox-no-inherit:${ready.id}") != null }?.let { store.reader.thread(ready.workspaceId, it)?.raw?.obj("metadata")?.string("inherited_agent_recipient_npub") }
                val receipts=mutableMapOf<String,kotlinx.serialization.json.JsonObject>()
                if(boundary!=null) for(ref in StorageMarkdown.references(ready.body)) {
                    val id=ref.storageObjectId
                    if(!studio.otherstuff.ambulando.core.transport.isUUID(id)) continue
                    val raw=store.reader.state("transfer:${boundary.id}:${ready.channelId}:$id") ?: continue
                    parseJsonObjectOrNull(raw.toByteArray())?.let { receipts[id]=it }
                }
                val built = try { OutboxRequest.build(ready, identity, inherited,receipts) } catch (e: studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryptionException) {
                    // No key for the current epoch: the message stays queued on this device and is never sent in plaintext.
                    waitForKey(item); blocked.add(conversation); scheduleRetry(item.attempts + 1); continue
                }
                store.writer.freezeOutbox(item.id, built)
                request = store.reader.outboxItem(item.id)?.request
            }
            if (request == null) continue
            currentCoroutineContext().ensureActive()
            var claimed = false
            val reply = try {
                // Keep the result of an atomic claim even if the workspace stops during the write.
                withContext(NonCancellable) { claimed = store.writer.claimOutboxSend(item.id, request) }
                if (!claimed) continue
                currentCoroutineContext().ensureActive()
                client.exchange("POST", TowerAPI.base(item.workspaceId) + "/channels/" + TowerAPI.uuid(item.channelId) + "/messages", item.appNpub, request)
            } catch (e: Throwable) {
                if (e is CancellationException || !currentCoroutineContext().isActive) {
                    // Interrupted (lock, workspace removal, app suspension): the request may have arrived; replay is safe.
                    if (claimed) withContext(NonCancellable) {
                        runCatching { store.writer.markOutbox(item.id, OutboxState.QUEUED, item.lastStatus, item.lastCode, item.lastError) }
                    }
                    throw cancellation(e)
                }
                if (!claimed) throw e
                store.writer.markOutbox(item.id, OutboxState.RETRYING, error = networkMessage(e), countAttempt = true)
                blocked.add(conversation)
                scheduleRetry(item.attempts + 1)
                continue
            }
            when (val outcome = OutboxRequest.classify(reply.status, reply.body, item.attempts + 1)) {
                is SendOutcome.Accepted -> {
                    val ack = acknowledgement(reply.body, item)
                    if (ack == null) {
                        store.writer.markOutbox(item.id, OutboxState.RETRYING, error = "Tower's reply could not be read; will check again.", countAttempt = true)
                        blocked.add(conversation)
                        scheduleRetry(item.attempts + 1)
                        continue
                    }
                    store.writer.acknowledgeSend(item.id, ack.first, ack.second)
                    removeStaged(item.attachments)
                }
                is SendOutcome.Retryable -> {
                    store.writer.markOutbox(item.id, OutboxState.RETRYING, outcome.status, outcome.code, outcome.message, countAttempt = true)
                    if (outcome.code == "stale_encryption_epoch" || outcome.code == "encryption_rotation_required") {
                        // Nothing was stored: learn the new epoch, then re-seal this same message with the current key.
                        runCatching { WorkspaceEncryption.refresh(client, item.workspaceId, npub, identity) }
                        store.writer.unfreezeOutbox(item.id, request)
                    }
                    blocked.add(conversation)
                    scheduleRetry(item.attempts + 1)
                }
                is SendOutcome.Permanent -> {
                    val plain = if (outcome.status == 400)
                        OutboxRequest.plainMentionBody(item.body, item.mentions, reply.body) else null
                    if (plain != null && store.writer.retryAsPlainMention(item.id, request, plain)) {
                        blocked.add(conversation)
                        scheduleRetry(1)
                    } else {
                        store.writer.markOutbox(item.id, OutboxState.FAILED, outcome.status, outcome.code, outcome.message, countAttempt = true)
                    }
                }
            }
        }
        nextRetry?.let { kick(connection, delayMillis = SyncBackoff.delayMillis(it, random())) }
    }

    /** True when the current epoch's key is held (refreshing the state once if not). A false answer keeps the row waiting. */
    private suspend fun sealingReady(client: TowerClient, item: OutboxItem, npub: String): Boolean {
        val enc = WorkspaceEncryption
        fun ready(): Boolean = enc.session(item.origin, item.workspaceId, npub).let { s -> !s.rotationRequired && s.ring.currentEpoch() > 0 && s.ring.has(s.ring.currentEpoch()) }
        if (ready()) return true
        runCatching { enc.refresh(client, item.workspaceId, npub, identity) }.onFailure { if (it is CancellationException) throw it }
        return ready()
    }

    private suspend fun waitForKey(item: OutboxItem) {
        store.writer.markOutbox(item.id, OutboxState.RETRYING, null, "waiting_for_key",
            "Waiting for this workspace's encryption key. Your message is kept on this device and will be sent sealed once the key arrives.", countAttempt = true)
    }

    private fun cancellation(e: Throwable): CancellationException = e as? CancellationException ?: CancellationException("cancelled").also { it.initCause(e) }
}
