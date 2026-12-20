package studio.otherstuff.ambulando.core.sync

import studio.otherstuff.ambulando.core.transport.LocalStages
import studio.otherstuff.ambulando.core.transport.LocalStages.Stage
import studio.otherstuff.ambulando.core.transport.LocalStages.Result

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption
import studio.otherstuff.ambulando.core.wsenc.refresh
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.chat.BodySegment
import studio.otherstuff.ambulando.core.chat.ComposerUploadError
import studio.otherstuff.ambulando.core.chat.ComposerUploadException
import studio.otherstuff.ambulando.core.chat.MentionCodec
import studio.otherstuff.ambulando.core.chat.OutboxSender
import studio.otherstuff.ambulando.core.chat.UploadToken
import studio.otherstuff.ambulando.core.crypto.IdentityError
import studio.otherstuff.ambulando.core.crypto.IdentityService
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.crypto.MessageInstructionSignature
import studio.otherstuff.ambulando.core.docs.DocumentBody
import studio.otherstuff.ambulando.core.docs.DocumentEditError
import studio.otherstuff.ambulando.core.docs.LeaseException
import studio.otherstuff.ambulando.core.docs.UserFacingError
import studio.otherstuff.ambulando.core.docs.WikiCreate
import studio.otherstuff.ambulando.core.store.ConnectionRecord
import studio.otherstuff.ambulando.core.store.discardWrite
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.workspaces
import studio.otherstuff.ambulando.core.store.file
import studio.otherstuff.ambulando.core.store.isChannelAccessRemoved
import studio.otherstuff.ambulando.core.store.isAccessRemoved
import studio.otherstuff.ambulando.core.store.FlaggedTable
import studio.otherstuff.ambulando.core.store.WriteAcknowledgement
import studio.otherstuff.ambulando.core.store.WriteIntent
import studio.otherstuff.ambulando.core.store.WriteItem
import studio.otherstuff.ambulando.core.store.WriteKind
import studio.otherstuff.ambulando.core.store.WriteState
import studio.otherstuff.ambulando.core.store.acknowledgeWrite
import studio.otherstuff.ambulando.core.store.enqueueWrite
import studio.otherstuff.ambulando.core.store.finishWrite
import studio.otherstuff.ambulando.core.store.freezeWrite
import studio.otherstuff.ambulando.core.store.revertInboxLocally
import studio.otherstuff.ambulando.core.store.markWrite
import studio.otherstuff.ambulando.core.store.message
import studio.otherstuff.ambulando.core.store.retryWrite
import studio.otherstuff.ambulando.core.store.upsertMessages
import studio.otherstuff.ambulando.core.store.upsertPins
import studio.otherstuff.ambulando.core.store.updateWritePayload
import studio.otherstuff.ambulando.core.store.writeItem
import studio.otherstuff.ambulando.core.store.writes
import studio.otherstuff.ambulando.core.appdata.AppDataFamily
import studio.otherstuff.ambulando.core.surfaces.PinRecord
import studio.otherstuff.ambulando.core.surfaces.personalPins
import studio.otherstuff.ambulando.core.transport.CommentRecord
import studio.otherstuff.ambulando.core.transport.DocRecord
import studio.otherstuff.ambulando.core.transport.Exchange
import studio.otherstuff.ambulando.core.transport.FileRecord
import studio.otherstuff.ambulando.core.transport.FileTransferError
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.LeaseError
import studio.otherstuff.ambulando.core.transport.MessageRecord
import studio.otherstuff.ambulando.core.transport.ObjectTransfers
import studio.otherstuff.ambulando.core.transport.PreparedObject
import studio.otherstuff.ambulando.core.transport.ReactionRecord
import studio.otherstuff.ambulando.core.transport.TaskRecord
import studio.otherstuff.ambulando.core.transport.TowerAPI
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerError
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.ViewStateRecord
import studio.otherstuff.ambulando.core.transport.WorkspaceRecord
import studio.otherstuff.ambulando.core.transport.bool
import studio.otherstuff.ambulando.core.transport.channelDocs
import studio.otherstuff.ambulando.core.transport.doc
import studio.otherstuff.ambulando.core.transport.channelFiles
import studio.otherstuff.ambulando.core.transport.docComments
import studio.otherstuff.ambulando.core.transport.flexibleLong
import studio.otherstuff.ambulando.core.transport.viewStates
import studio.otherstuff.ambulando.core.store.upsertViewStates
import studio.otherstuff.ambulando.core.transport.jsonBody
import studio.otherstuff.ambulando.core.transport.message
import studio.otherstuff.ambulando.core.transport.newRequestId
import studio.otherstuff.ambulando.core.transport.obj
import studio.otherstuff.ambulando.core.transport.objects
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import studio.otherstuff.ambulando.core.transport.reactions
import studio.otherstuff.ambulando.core.transport.store
import studio.otherstuff.ambulando.core.transport.string
import studio.otherstuff.ambulando.core.transport.stringOrNull
import studio.otherstuff.ambulando.core.transport.task
import studio.otherstuff.ambulando.core.transport.taskComments
import java.io.File

/** How one write attempt ended. */
sealed class WriteOutcome {
    data class Done(val ack: WriteAcknowledgement) : WriteOutcome()
    data class Retryable(val status: Int?, val code: String?, val message: String) : WriteOutcome()
    data class Permanent(val status: Int?, val code: String?, val message: String) : WriteOutcome()
    data class Conflict(val message: String) : WriteOutcome()
}

/**
 * Sends the durable write queue through [SyncEngine] at `USER` priority, like the chat outbox.
 *
 * - Only rows for this connection, origin and the unlocked signer are sent; requests are built from the row.
 * - Writes to one record run in order; a retryable failure holds the later writes of that record.
 * - Idempotency: task creation reuses `client_request_id` (Tower replays). Comments carry `metadata.client_record_id`
 *   and reactions are looked up by author and emoji, and an attempt that may have reached Tower (lost response,
 *   relaunch mid-send) is reconciled by reading before it is sent again. Set-style writes (state, read position,
 *   assignee) are naturally idempotent. Message edits are signed once and frozen. Pins carry `expected_row_version`
 *   and a `mutation_id` Tower replays.
 * - Conflicts: task title/description/priority edits are checked against the version they were made on, because
 *   Tower's PATCH does not check `row_version` for those fields. Someone else's change is never overwritten silently;
 *   the row becomes `CONFLICT` and keeps the user's text until they apply it anyway ([retry] with `force`) or discard it.
 */
class WriteSender(
    val store: LocalStore,
    val engine: SyncScheduler,
    val identity: IdentityService,
    val transport: HttpTransport,
    /** Directory holding staged upload bytes until their write is accepted. */
    val staging: File,
    /** Out-of-process transfers for presigned uploads (null: uploads run in-process). */
    val transfers: ObjectTransfers? = null,
    private val random: () -> Double = { Math.random() },
    /** The one workspace this queue belongs to (a runtime's): a request made for another is refused instead of queued here. */
    private val boundary: studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary? = null,
    /** Set on a workspace runtime: which of its families NStack App Data serves. Absent everywhere else (all typed). */
    private val appData: studio.otherstuff.ambulando.core.appdata.AppDataCapabilities? = null,
    private val inboxInstallation: studio.otherstuff.ambulando.core.appdata.InboxInstallation = studio.otherstuff.ambulando.core.appdata.InboxInstallation(),
    private val largeTransfers: studio.otherstuff.ambulando.core.appdata.WorkspaceTransfers? = null,
    private val beginDocumentUpload: (suspend (studio.otherstuff.ambulando.core.appdata.FreshCoreDocumentContext, WriteItem) -> Unit)? = null,
) {
    private val genericWrites = GenericPersonalWrites(store)
    private val genericInboxWrites = GenericInboxWrites(store, inboxInstallation)

    /**
     * Called when Tower accepted a "create and link" document, before the write is retired: whoever owns the source document puts
     * the new page's id into its link. Throwing keeps the write queued (the page's location is kept on it), and the retry finds
     * the already created page, so a source that could not be updated yet never loses the link or creates a second page.
     */
    @Volatile var afterWikiCreate: (suspend (ConnectionRecord, WriteItem, DocRecord) -> Unit)? = null

    /**
     * Feedback the user should see about a notification action that did not apply as tapped (the item had changed, or
     * Tower rejected the request). Not a record: delivered once to whoever is collecting (the app shows it as a notice
     * and re-reads the item).
     */
    internal val notificationNoticeFlow = kotlinx.coroutines.flow.MutableSharedFlow<NotificationNotice>(extraBufferCapacity = 16)
    val notificationNotices: kotlinx.coroutines.flow.SharedFlow<NotificationNotice> get() = notificationNoticeFlow

    companion object {
        fun key(connection: ConnectionRecord): String = "writes:${connection.id}"

        fun classify(status: Int, body: ByteArray, attempts: Int, what: String): WriteOutcome {
            val o = parseJsonObjectOrNull(body)
            val code = o?.string("code") ?: o?.string("error")
            val field = o?.obj("details")?.objects("fields")?.firstOrNull()?.string("message")
            return when {
                status == 422 && code == "fresh_agent_comment_execution_unavailable" -> WriteOutcome.Permanent(status,code,"Agent mentions in comments are not supported yet. Send the agent a channel message. Your comment is kept on this device.")
                status == 401 && attempts < 3 -> WriteOutcome.Retryable(status, code, "Tower did not accept the signature; retrying with a fresh one.")
                status == 401 -> WriteOutcome.Permanent(status, code, "Tower did not accept this identity's signature.")
                status == 403 -> WriteOutcome.Permanent(status, code, "You do not have permission to $what.")
                status == 404 -> WriteOutcome.Permanent(status, code, "This ${what.split(' ').lastOrNull() ?: "record"} no longer exists.")
                status == 408 || status == 425 || status == 429 || status in 500..599 ->
                    WriteOutcome.Retryable(status, code, "Tower is unavailable (HTTP $status); will retry.")
                else -> WriteOutcome.Permanent(
                    status, code, field?.let { "Tower rejected this: $it" } ?: "Tower rejected this (HTTP $status${code?.let { ", $it" } ?: ""}).",
                )
            }
        }

        fun classify(error: Throwable, attempts: Int): WriteOutcome = when (error) {
            is TowerError.Http -> classify(error.status, jsonBody(JsonObject(mapOf("code" to JsonPrimitive(error.code ?: "")))), attempts, "make this change")
            is LeaseError, is LeaseException, is FileTransferError, is DocumentEditError ->
                WriteOutcome.Permanent(null, null, error.message ?: "Not saved.")
            is TowerError.Malformed -> WriteOutcome.Retryable(null, null, "Tower's ${error.what} reply could not be read; will check again.")
            is studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceRefused ->
                WriteOutcome.Permanent(null, "unsupported_crypto_capability", "This action is not supported in an encrypted workspace. Nothing was sent.")
            is studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryptionException.KeyMissing ->
                WriteOutcome.Retryable(null, "waiting_for_key", "Waiting for this workspace's encryption key. Your change is kept on this device.")
            is studio.otherstuff.ambulando.core.appdata.AppDataError, is studio.otherstuff.ambulando.core.appdata.AppDataFormatError -> GenericPersonalWrites.failedFor(error, attempts)
            else -> WriteOutcome.Retryable(null, null, OutboxSender.networkMessage(error))
        }

        private val AMBIGUOUS = mapOf("ambiguous" to JsonPrimitive(true))
    }

    // One-shot local receipts. Closing the preview cancels observation, never the durable upload.
    private val fileReceipts = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<FileRecord>>()

    suspend fun awaitUploadedFile(writeId: String): FileRecord {
        val receipt = kotlinx.coroutines.CompletableDeferred<FileRecord>()
        check(fileReceipts.putIfAbsent(writeId, receipt) == null)
        return try { receipt.await() } finally { fileReceipts.remove(writeId, receipt) }
    }

    /** Queues a write for this connection and workspace (never the currently selected one) and starts sending. */
    suspend fun submit(intent: WriteIntent, connection: ConnectionRecord, workspace: WorkspaceRecord, id: String = newRequestId()): WriteItem {
        if (workspace.id.isEmpty() || connection.id.isEmpty()) throw TowerError.UnsafePath
        // A screen that kept its own workspace across a switch must never queue the change in the workspace now in front.
        boundary?.requireOwns(connection, workspace)
        if (UploadToken.containsAny(intent.payload.toString())) throw ComposerUploadException(ComposerUploadError.UNRESOLVED)
        val item = store.writer.enqueueWrite(connection, workspace.id, workspace.appNpub, intent, id)
        kick(connection)
        return item
    }

    suspend fun discard(item:WriteItem) {
        val stored=store.reader.writeItem(item.id) ?: return
        require(stored.connectionId==item.connectionId && stored.workspaceId==item.workspaceId)
        store.writer.discardWrite(item.id)
        if(stored.kind==WriteKind.FILE_UPLOAD && store.reader.writeItem(item.id)==null) {
            stored.string("staged")?.let { stagedFile(it)?.delete() }
            largeTransfers?.panel?.savePause?.invoke(item.id,false)
        }
    }

    /** User Retry (from failed, retrying or conflict); `force` is "Apply mine" for a conflict. */
    suspend fun retry(id: String, connection: ConnectionRecord, force: Boolean = false) {
        store.writer.retryWrite(id, force)
        kick(connection, force = true)
    }

    suspend fun kick(connection: ConnectionRecord, force: Boolean = false, delayMillis: Long? = null) {
        LocalStages.trace(Stage.WRITE_QUEUE) { engine.enqueue(key(connection), SyncPriority.USER, force, delayMillis) { LocalStages.trace(Stage.WRITE_GATE) { drain(connection) } } }
    }

    internal suspend fun drain(connection: ConnectionRecord) {
        val state = identity.state()
        if (state !is IdentityState.Unlocked || state.npub != connection.signerNpub) return
        val npub = state.npub
        val client = TowerClient(TowerOrigin(connection.origin), transport, identity)
        val api = TowerAPI(client, transfers).also { it.appData = appData }
        val blocked = HashSet<String>()
        // One paginated readback per workspace and app in this signer-bound drain.
        val readbacks = mutableMapOf<Pair<String, String>, Map<String, ViewStateRecord>>()
        var nextRetry: Int? = null
        for (item in store.reader.writes(connection.id, npub)) {
            currentCoroutineContext().ensureActive()
            if (item.origin != connection.origin || item.signerNpub != npub) continue
            val table = when (item.kind) {
                WriteKind.TASK_STATE, WriteKind.TASK_PATCH, WriteKind.TASK_ASSIGN, WriteKind.TASK_COMMENT -> FlaggedTable.TASKS
                WriteKind.DOC_COMMENT -> FlaggedTable.DOCS
                WriteKind.DOC_COMMENT_STATUS -> FlaggedTable.COMMENTS
                WriteKind.MESSAGE_EDIT, WriteKind.MESSAGE_DELETE, WriteKind.REACTION_ADD, WriteKind.REACTION_REMOVE -> FlaggedTable.MESSAGES
                else -> null
            }
            val channel = item.string("channel_id")
            if ((item.kind == WriteKind.NOTIFICATION_STATE || item.kind == WriteKind.NOTIFICATION_BULK) &&
                store.reader.workspaces(connection.id).any { it.id == item.workspaceId && it.accessRemoved }) {
                // Nothing to keep for the user here: the inbox of a workspace they lost is purged, so the intent is dropped.
                dropNotificationWrite(item)
                continue
            }
            if (store.reader.workspaces(connection.id).any { it.id == item.workspaceId && it.accessRemoved } ||
                channel?.let { store.reader.isChannelAccessRemoved(item.workspaceId, it) } == true ||
                (table != null && item.targetId?.let { store.reader.isAccessRemoved(item.workspaceId, table, it) } == true)) {
                store.writer.markWrite(item.id, WriteState.FAILED, code = "access_removed", error = "No longer available to you. Your change is kept on this device.")
                continue
            }
            if (item.state == WriteState.FAILED || item.state == WriteState.CONFLICT || item.state == WriteState.SENDING) {
                LocalStages.emit(LocalStages.next(), Stage.WRITE_BLOCKED, Result.CLOSED)
                blocked.add(item.groupKey)
                continue
            }
            if (item.groupKey in blocked) continue
            store.writer.markWrite(item.id, WriteState.SENDING, item.lastStatus, item.lastCode, item.lastError)
            val outcome = try {
                withContext(DurableWriteContext(studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary(item.origin, item.signerNpub, item.appNpub, item.workspaceId), item.id)) {
                    val allocate = beginDocumentUpload
                    if (allocate != null && item.kind in setOf(WriteKind.DOC_CREATE, WriteKind.FILE_UPLOAD)) {
                        val full = studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary(item.origin,item.signerNpub,item.appNpub,item.workspaceId)
                        val context = studio.otherstuff.ambulando.core.appdata.FreshCoreDocumentContext(full,
                            if(item.kind == WriteKind.DOC_CREATE) "docs" else "files",
                            java.util.UUID.nameUUIDFromBytes((full.id+"|upload-head|"+item.id).toByteArray()).toString(), item.id)
                        withContext(context) {
                            allocate(context,item)
                            LocalStages.trace(Stage.WRITE_ATTEMPT) { perform(item, api, client, readbacks) }
                        }
                    } else LocalStages.trace(Stage.WRITE_ATTEMPT) { perform(item, api, client, readbacks) }
                }
            } catch (e: Throwable) {
                if (e is CancellationException || !currentCoroutineContext().isActive) {
                    withContext(NonCancellable) {
                        runCatching { store.writer.updateWritePayload(item.id, AMBIGUOUS) }
                        runCatching { store.writer.markWrite(item.id, WriteState.QUEUED, item.lastStatus, item.lastCode, item.lastError) }
                    }
                    throw e as? CancellationException ?: CancellationException("cancelled").also { it.initCause(e) }
                }
                if(e is studio.otherstuff.ambulando.core.appdata.TransferCancelled) {
                    store.writer.finishWrite(item.id)
                    item.string("staged")?.let { stagedFile(it)?.delete() }
                    continue
                }
                if(item.string("transfer_sha256")!=null && (e is IllegalArgumentException ||
                    e is studio.otherstuff.ambulando.core.appdata.CoreBackendError && e.status==null)) {
                    permanent("Transfer unavailable. Check the workspace, file and provider limits.")
                } else classify(e, item.attempts + 1).also { if (it is WriteOutcome.Retryable) runCatching { store.writer.updateWritePayload(item.id, AMBIGUOUS) } }
            }
            when (outcome) {
                is WriteOutcome.Done -> {
                    val created = outcome.ack.docs.firstOrNull()
                    val bind = afterWikiCreate
                    if (item.kind == WriteKind.DOC_CREATE && item.string(WikiCreate.SOURCE_KEY) != null && item.payloadObject.bool(WikiCreate.BOUND_KEY) != true &&
                        created != null && bind != null) {
                        // Where the page is, kept on the write so a link that cannot be added yet can still be reached.
                        runCatching { store.writer.updateWritePayload(item.id, mapOf(WikiCreate.CREATED_KEY to JsonPrimitive(created.id))) }
                        try {
                            bind(connection, item, created)
                            runCatching { store.writer.updateWritePayload(item.id, mapOf(WikiCreate.BOUND_KEY to JsonPrimitive(true))) }
                        } catch (e: Throwable) {
                            if (e is CancellationException || !currentCoroutineContext().isActive) throw e
                            val reason = (e as? UserFacingError)?.userMessage ?: "The link will be added on the next attempt."
                            // The retry must find this page rather than make another.
                            runCatching { store.writer.updateWritePayload(item.id, AMBIGUOUS) }
                            store.writer.markWrite(item.id, WriteState.RETRYING, null, "wiki_link_pending", "The page was created. $reason", countAttempt = true)
                            blocked.add(item.groupKey)
                            nextRetry = minOf(nextRetry ?: Int.MAX_VALUE, item.attempts + 1)
                            continue
                        }
                    }
                    store.writer.acknowledgeWrite(item.id, item.workspaceId, outcome.ack)
                    if (item.kind == WriteKind.FILE_UPLOAD) {
                        outcome.ack.files.singleOrNull()?.let { fileReceipts[item.id]?.complete(it) }
                    }
                    if (item.kind == WriteKind.FILE_UPLOAD || item.kind == WriteKind.DOC_CREATE) item.string("staged")?.let { stagedFile(it)?.delete() }
                }
                is WriteOutcome.Retryable -> {
                    store.writer.markWrite(item.id, WriteState.RETRYING, outcome.status, outcome.code, outcome.message, countAttempt = true)
                    blocked.add(item.groupKey)
                    nextRetry = minOf(nextRetry ?: Int.MAX_VALUE, item.attempts + 1)
                }
                is WriteOutcome.Permanent -> {
                    if (item.kind == WriteKind.INBOX_STATE) {
                        // A personal view preference, not content: drop it and show Tower's state again.
                        val type = ViewStateRecord.ResourceType.from(item.string("resource_type"))
                        val resource = item.string("resource_id")
                        if (type != null && resource != null) store.writer.revertInboxLocally(item.workspaceId, type, resource)
                        store.writer.finishWrite(item.id)
                    } else if (item.kind == WriteKind.NOTIFICATION_STATE || item.kind == WriteKind.NOTIFICATION_BULK) {
                        // Nothing to retry or resolve by hand: the item shows Tower's state again and the intent is dropped.
                        dropNotificationWrite(item)
                    } else {
                        store.writer.markWrite(item.id, WriteState.FAILED, outcome.status, outcome.code, outcome.message, countAttempt = true)
                        blocked.add(item.groupKey)
                    }
                }
                is WriteOutcome.Conflict -> {
                    store.writer.markWrite(item.id, WriteState.CONFLICT, 409, "conflict", outcome.message, countAttempt = true)
                    blocked.add(item.groupKey)
                }
            }
        }
        nextRetry?.let { kick(connection, delayMillis = SyncBackoff.delayMillis(it, random())) }
    }

    /** A staged file inside [staging] (names never leave it). */
    private fun stagedFile(name: String): File? {
        if (name.isEmpty() || name.contains('/') || name.contains('\\') || name == "." || name == "..") return null
        return File(staging, name)
    }

    // MARK: Execution

    private fun reply(data: ByteArray): JsonObject = parseJsonObjectOrNull(data) ?: JsonObject(emptyMap())

    private fun <T> record(data: ByteArray, key: String, make: (JsonObject) -> T): T? {
        val row = reply(data).obj(key) ?: return null
        return runCatching { make(row) }.getOrNull()
    }

    private fun JsonObject.int(key: String): Long? = flexibleLong(this[key])

    private fun body(vararg pairs: Pair<String, JsonElement>): JsonObject = JsonObject(linkedMapOf(*pairs))

    private fun permanent(message: String) = WriteOutcome.Permanent(null, null, message)

    internal suspend fun perform(
        item: WriteItem, api: TowerAPI, client: TowerClient,
        readbacks: MutableMap<Pair<String, String>, Map<String, ViewStateRecord>> = mutableMapOf(),
    ): WriteOutcome {
        val p = item.payloadObject
        val w = item.workspaceId
        val app = item.appNpub
        val base = TowerAPI.base(w)
        val ambiguous = p.bool("ambiguous") == true
        val attempts = item.attempts + 1
        suspend fun send(method: String, path: String, json: JsonObject?): Exchange = client.exchange(method, path, app, json?.let { jsonBody(it) })
        fun ok(r: Exchange) = r.status in 200..299
        // Sync-encrypted workspace (nstack-sync-v1): private fields are sealed here, before the request body exists, and replies are
        // opened before they become records. The same ids are used on every retry; nothing is ever sent in plaintext.
        WorkspaceEncryption.ensureKnown(client, w, app, item.signerNpub)   // the state is read before the first write decides plaintext or sealed (throws EncryptionStateUnknown: retried)
        val wsSealed = WorkspaceEncryption.isEncrypted(item.origin, w)
        fun open(kind: studio.otherstuff.ambulando.core.wsenc.SealedKind, row: JsonObject): JsonObject = if (!wsSealed) row else
            (studio.otherstuff.ambulando.core.wsenc.SealedRecords.open(item.origin, w, kind, row) as? studio.otherstuff.ambulando.core.wsenc.Opened.Ready)?.row ?: throw TowerError.Malformed("sealed record")
        val taskOf: (JsonObject) -> TaskRecord = { TaskRecord.parse(open(studio.otherstuff.ambulando.core.wsenc.SealedKind.TASK, it)) }
        suspend fun sealSession(): WorkspaceEncryption.Session {
            val session = WorkspaceEncryption.session(item.origin, w, item.signerNpub)
            if (session.rotationRequired || session.ring.currentEpoch() == 0L || !session.ring.has(session.ring.currentEpoch())) {
                runCatching { WorkspaceEncryption.refresh(client, w, item.signerNpub, identity) }
            }
            return session
        }
        val keyWait = WriteOutcome.Retryable(null, "waiting_for_key", "Waiting for this workspace's encryption key. Your change is kept on this device.")
        /** A refusal the encrypted workspace itself explains (stale epoch, rotation, unsupported, plaintext rejected); null for anything else. */
        suspend fun sealedRefusal(r: Exchange): WriteOutcome? {
            if (!wsSealed) return null
            val code = parseJsonObjectOrNull(r.body)?.string("code")
            if (r.status == 409 && (code == "stale_encryption_epoch" || code == "encryption_rotation_required")) {
                runCatching { WorkspaceEncryption.refresh(client, w, item.signerNpub, identity) }
                return WriteOutcome.Retryable(409, code, "This workspace's encryption key changed. Your change is kept and will be sealed with the new key.")
            }
            if (r.status == 409 && code == "unsupported_crypto_capability") return WriteOutcome.Permanent(409, code, "This action is not supported in an encrypted workspace.")
            if (r.status == 422 && code == "plaintext_write_rejected") return WriteOutcome.Permanent(422, code, "This change was refused for the encrypted workspace. Nothing was changed.")
            return null
        }
        fun structuralMentions(value: JsonElement?): JsonArray = JsonArray(((value as? JsonArray) ?: JsonArray(emptyList())).mapNotNull { it as? JsonObject }.map { m -> JsonObject(m.filterKeys { it == "type" || it == "npub" }) })

        when (item.kind) {
            WriteKind.TASK_CREATE -> {
                val channel = p.string("channel_id") ?: return permanent("Missing channel.")
                val o = linkedMapOf<String, JsonElement>(
                    "client_request_id" to JsonPrimitive(item.id), "state" to (p["state"] ?: JsonPrimitive("new")), "priority" to (p["priority"] ?: JsonPrimitive("sand")),
                )
                if (wsSealed) {
                    val session = sealSession()
                    val envelope = try {
                        studio.otherstuff.ambulando.core.wsenc.SealedRecords.sealTask(session, channel, item.id, p.string("title") ?: "", p.string("description")?.takeIf { it.isNotEmpty() },
                            (p["metadata"] as? JsonObject) ?: JsonObject(emptyMap()))
                    } catch (e: studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryptionException) { return keyWait }
                    o["id"] = JsonPrimitive(item.id.lowercase())
                    o["enc"] = kotlinx.serialization.json.Json.parseToJsonElement(envelope.canonicalJson())
                } else {
                    o["title"] = p["title"] ?: JsonPrimitive("")
                    (p["metadata"] as? JsonObject)?.let { o["metadata"] = it }
                    p.string("description")?.takeIf { it.isNotEmpty() }?.let { o["description"] = JsonPrimitive(it) }
                }
                p.string("assigned_to_npub")?.takeIf { it.isNotEmpty() }?.let { o["assigned_to_npub"] = JsonPrimitive(it) }
                p.string("thread_id")?.let { o["thread_id"] = JsonPrimitive(TowerAPI.uuid(it)) }
                val r = send("POST", base + "/channels/" + TowerAPI.uuid(channel) + "/tasks", JsonObject(o))
                if (ok(r)) record(r.body, "task", taskOf)?.let { return WriteOutcome.Done(WriteAcknowledgement(tasks = listOf(it))) }
                sealedRefusal(r)?.let { return it }
                if (r.status == 409) return WriteOutcome.Permanent(409, "idempotency_conflict", "Tower already has a different task with this request.")
                return classify(r.status, r.body, attempts, "create tasks in this channel")
            }

            WriteKind.TASK_STATE -> {
                val task = item.targetId
                val state = p.string("state")
                if (task == null || state == null) return permanent("Missing task.")
                val r = send("POST", base + "/tasks/" + TowerAPI.uuid(task) + "/state", body("state" to JsonPrimitive(state)))
                if (ok(r)) record(r.body, "task", taskOf)?.let { return WriteOutcome.Done(WriteAcknowledgement(tasks = listOf(it))) }
                sealedRefusal(r)?.let { return it }
                return classify(r.status, r.body, attempts, "change this task")
            }

            WriteKind.TASK_PATCH -> {
                val taskId = item.targetId
                val patch = p.obj("patch")
                val baseValues = p.obj("base")
                val baseVersion = p.int("base_row_version")
                if (taskId == null || patch == null || baseValues == null || baseVersion == null) return permanent("Missing task edit.")
                val current = api.task(w, app, taskId)
                val currentValues = mapOf("title" to current.title, "description" to (current.description ?: ""), "priority" to current.priority)
                val wanted = patch.mapValues { it.value.stringOrNull() ?: "" }
                if (wanted.all { currentValues[it.key] == it.value }) return WriteOutcome.Done(WriteAcknowledgement(tasks = listOf(current)))
                if (current.rowVersion != baseVersion && p.bool("force") != true) {
                    val changed = wanted.keys.filter { currentValues[it] != (baseValues.string(it) ?: "") }
                    if (changed.isNotEmpty()) {
                        return WriteOutcome.Conflict("Someone else changed the ${changed.sorted().joinToString(" and ")} while you were editing. Your text is kept.")
                    }
                }
                val o = LinkedHashMap<String, JsonElement>(patch)
                if (wsSealed) {
                    // Title and description travel only inside the envelope, which replaces the whole sealed plaintext, so it is built from
                    // the opened current task plus the edit. The server compare-and-sets on the row version the edit was made against.
                    o.remove("title"); o.remove("description")
                    if (patch.containsKey("title") || patch.containsKey("description")) {
                        val session = sealSession()
                        val metadata = (current.raw.obj("metadata") ?: JsonObject(emptyMap()))
                        val envelope = try {
                            studio.otherstuff.ambulando.core.wsenc.SealedRecords.sealTask(session, current.channelId, taskId,
                                patch["title"]?.stringOrNull() ?: current.title, (patch["description"]?.stringOrNull() ?: current.description)?.takeIf { it.isNotEmpty() }, metadata)
                        } catch (e: studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryptionException) { return keyWait }
                        o["enc"] = kotlinx.serialization.json.Json.parseToJsonElement(envelope.canonicalJson())
                    }
                    o["row_version"] = JsonPrimitive(current.rowVersion)
                } else if (o["description"]?.stringOrNull()?.isEmpty() == true) o["description"] = JsonNull
                val r = send("PATCH", base + "/tasks/" + TowerAPI.uuid(taskId), JsonObject(o))
                if (ok(r)) record(r.body, "task", taskOf)?.let { return WriteOutcome.Done(WriteAcknowledgement(tasks = listOf(it))) }
                sealedRefusal(r)?.let { return it }
                if (wsSealed && r.status == 409) return WriteOutcome.Retryable(409, "stale_row_version", "The task changed while you were editing; will re-read and retry.")
                return classify(r.status, r.body, attempts, "edit this task")
            }

            WriteKind.TASK_ASSIGN -> {
                val taskId = item.targetId
                val baseVersion = p.int("base_row_version")
                if (taskId == null || baseVersion == null) return permanent("Missing task.")
                val wanted = p.string("assigned_to_npub")?.takeIf { it.isNotEmpty() }
                val previous = p.string("base_assigned_to_npub")?.takeIf { it.isNotEmpty() }
                var version = baseVersion
                repeat(2) {
                    val r = send("PATCH", base + "/tasks/" + TowerAPI.uuid(taskId),
                        body("assigned_to_npub" to (wanted?.let(::JsonPrimitive) ?: JsonNull), "row_version" to JsonPrimitive(version)))
                    if (ok(r)) record(r.body, "task", taskOf)?.let { return WriteOutcome.Done(WriteAcknowledgement(tasks = listOf(it))) }
                    sealedRefusal(r)?.let { return it }
                    if (r.status != 409) return classify(r.status, r.body, attempts, "assign this task")
                    val current = api.task(w, app, taskId)
                    if (current.assignedToNpub == wanted) return WriteOutcome.Done(WriteAcknowledgement(tasks = listOf(current)))
                    // Only the row version moved (another field changed): the assignee is still what the user saw.
                    if (current.assignedToNpub != previous && p.bool("force") != true) {
                        return WriteOutcome.Conflict("Someone else changed who this task is assigned to.")
                    }
                    version = current.rowVersion
                }
                return WriteOutcome.Retryable(409, "stale_row_version", "The task kept changing; will retry.")
            }

            WriteKind.TASK_COMMENT, WriteKind.DOC_COMMENT -> {
                val isTask = item.kind == WriteKind.TASK_COMMENT
                val parent = item.targetId
                val text = p.string("body")
                if (parent == null || text == null) return permanent("Missing comment.")
                val parentType = if (isTask) CommentRecord.Parent.TASK else CommentRecord.Parent.DOC
                if (ambiguous) {
                    val existing = if (isTask) api.taskComments(w, app, parent) else api.docComments(w, app, parent)
                    existing.firstOrNull { it.clientRecordId == item.id }?.let { return WriteOutcome.Done(WriteAcknowledgement(comments = listOf(it))) }
                }
                val metadata = linkedMapOf<String, JsonElement>("client_record_id" to JsonPrimitive(item.id))
                if (!isTask) {
                    p.obj("metadata")?.forEach { (k, v) -> metadata.putIfAbsent(k, v) }
                    // The server owns the resolve status of an encrypted workspace's comment (a structural PATCH); it is not sealed.
                    if (!wsSealed) metadata["comment_status"] = JsonPrimitive("open")
                }
                // Actor mentions are derived again from the durable body (never from a separate list), so a stale or removed
                // entry cannot route invisibly; plain `@Name` and record-reference tokens create none.
                val mentions = JsonArray(MentionCodec.segments(text).mapNotNull { (it as? BodySegment.MentionSegment)?.mention }
                    .distinctBy { it.npub }.map { m -> JsonObject(m.requestObject.mapValues { (_, v) -> JsonPrimitive(v) }) })
                metadata["mentions"] = mentions
                val commentKind = if (isTask) studio.otherstuff.ambulando.core.wsenc.SealedKind.TASK_COMMENT else studio.otherstuff.ambulando.core.wsenc.SealedKind.DOC_COMMENT
                val o = linkedMapOf<String, JsonElement>()
                if (wsSealed) {
                    val session = sealSession()
                    val envelope = try {
                        studio.otherstuff.ambulando.core.wsenc.SealedRecords.sealComment(session, parent, item.id, text, JsonObject(metadata - "mentions"))
                    } catch (e: studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryptionException) { return keyWait }
                    o["id"] = JsonPrimitive(item.id.lowercase())
                    o["enc"] = kotlinx.serialization.json.Json.parseToJsonElement(envelope.canonicalJson())
                    o["mentions"] = structuralMentions(mentions)
                } else {
                    o["body"] = JsonPrimitive(text); o["mentions"] = mentions; o["metadata"] = JsonObject(metadata)
                }
                p.string("parent_comment_id")?.let { o["parent_comment_id"] = JsonPrimitive(it) }
                val r = send("POST", base + (if (isTask) "/tasks/" else "/docs/") + TowerAPI.uuid(parent) + "/comments", JsonObject(o))
                if (ok(r)) record(r.body, "comment") { CommentRecord.parse(open(commentKind, it), parentType) }?.let { return WriteOutcome.Done(WriteAcknowledgement(comments = listOf(it))) }
                sealedRefusal(r)?.let { return it }
                return classify(r.status, r.body, attempts, if (isTask) "comment on this task" else "comment on this document")
            }

            WriteKind.DOC_COMMENT_STATUS -> {
                val comment = item.targetId
                val doc = p.string("doc_id")
                val status = p.string("status")
                var version = p.int("row_version")
                if (comment == null || doc == null || status == null || version == null) return permanent("Missing comment.")
                repeat(2) {
                    val r = send("PATCH", base + "/docs/" + TowerAPI.uuid(doc) + "/comments/" + TowerAPI.uuid(comment),
                        body(*listOfNotNull("comment_status" to JsonPrimitive(status), "row_version" to JsonPrimitive(version),p["expected_status_row_version"]?.let {"expected_status_row_version" to it}).toTypedArray()))
                    if (ok(r)) record(r.body, "comment") { CommentRecord.parse(open(studio.otherstuff.ambulando.core.wsenc.SealedKind.DOC_COMMENT, it), CommentRecord.Parent.DOC) }
                        ?.let { return WriteOutcome.Done(WriteAcknowledgement(comments = listOf(it))) }
                    sealedRefusal(r)?.let { return it }
                    if(r.status==409 && p["expected_status_row_version"]!=null) return WriteOutcome.Permanent(409,"comment_status_conflict","The comment status changed. Refresh and choose again.")
                    if (r.status != 409) return classify(r.status, r.body, attempts, "resolve this comment")
                    val current = api.docComments(w, app, doc).firstOrNull { it.id == comment }
                        ?: return WriteOutcome.Permanent(404, null, "This comment no longer exists.")
                    if (current.status == status) return WriteOutcome.Done(WriteAcknowledgement(comments = listOf(current)))
                    version = current.rowVersion
                }
                return WriteOutcome.Retryable(409, "stale_row_version", "The comment kept changing; will retry.")
            }

            WriteKind.MESSAGE_EDIT -> {
                val messageId = item.targetId ?: return permanent("Missing message.")
                val wantedBody = p.string("body") ?: ""
                val sealed = studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption.isEncrypted(item.origin, w)
                var request = item.request
                if (sealed) {
                    // Sealed edits are rebuilt for every attempt at the current epoch (never a stale frozen envelope). Safe to repeat: the
                    // server compare-and-sets on row_version, and an already-applied edit reconciles below.
                    val channel = p.string("channel_id")
                    val version = p.int("row_version")
                    if (channel == null || version == null) return permanent("Missing message.")
                    val enc = studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption
                    val session = enc.session(item.origin, w, item.signerNpub)
                    if (session.rotationRequired || session.ring.currentEpoch() == 0L || !session.ring.has(session.ring.currentEpoch())) {
                        runCatching { WorkspaceEncryption.refresh(client, w, item.signerNpub, identity) }
                    }
                    val existing = store.reader.message(w, messageId)
                    val metadata = existing?.raw?.obj("metadata") ?: kotlinx.serialization.json.JsonObject(emptyMap())
                    val envelope = try { enc.sealMessage(session, channel, messageId, wantedBody, metadata) } catch (e: studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryptionException) {
                        return WriteOutcome.Retryable(null, "waiting_for_key", "Waiting for this workspace's encryption key. Your edit is kept on this device.")
                    }
                    val signed = MessageInstructionSignature.sign(envelope.signedBody(), w, channel, p.string("thread_id"), messageId, (version + 1).toInt(), identity)
                    if (signed.signerNpub != item.signerNpub) throw IdentityError.SignerMismatch
                    val mentions = ((p["mentions"] as? JsonArray) ?: JsonArray(emptyList())).mapNotNull { it as? JsonObject }
                        .map { m -> JsonObject(m.filterKeys { it == "type" || it == "npub" }) }
                    request = jsonBody(body("enc" to kotlinx.serialization.json.Json.parseToJsonElement(envelope.canonicalJson()), "row_version" to JsonPrimitive(version),
                        "mentions" to JsonArray(mentions), "message_signature" to signed.requestObject))
                } else if (request == null) {
                    val channel = p.string("channel_id")
                    val version = p.int("row_version")
                    if (channel == null || version == null) return permanent("Missing message.")
                    val signed = MessageInstructionSignature.sign(wantedBody, w, channel, p.string("thread_id"), messageId, (version + 1).toInt(), identity)
                    if (signed.signerNpub != item.signerNpub) throw IdentityError.SignerMismatch
                    val built = jsonBody(body("body" to JsonPrimitive(wantedBody), "row_version" to JsonPrimitive(version),
                        "mentions" to (p["mentions"] ?: JsonArray(emptyList())), "message_signature" to signed.requestObject))
                    store.writer.freezeWrite(item.id, built)
                    request = store.reader.writeItem(item.id)?.request
                }
                if (request == null) return permanent("Missing message.")
                val r = client.exchange("PATCH", base + "/messages/" + TowerAPI.uuid(messageId), app, request)
                val readable: (JsonObject) -> MessageRecord = if (!sealed) MessageRecord::parse else { row ->
                    // The reply carries the sealed envelope: only its opened form may reach the store.
                    val opened = studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption.openMessage(item.origin, w, row)
                    MessageRecord.parse((opened as? studio.otherstuff.ambulando.core.wsenc.Opened.Ready)?.row ?: throw TowerError.Malformed("message"))
                }
                if (ok(r)) record(r.body, "message", readable)?.let { return WriteOutcome.Done(WriteAcknowledgement(messages = listOf(it))) }
                if (sealed && r.status == 409) {
                    val code = parseJsonObjectOrNull(r.body)?.string("code")
                    if (code == "stale_encryption_epoch" || code == "encryption_rotation_required") {
                        runCatching { WorkspaceEncryption.refresh(client, w, item.signerNpub, identity) }
                        return WriteOutcome.Retryable(409, code, "This workspace's encryption key changed. Your edit is kept and will be sealed with the new key.")
                    }
                    if (code == "unsupported_crypto_capability") return WriteOutcome.Permanent(409, code, "This action is not supported in an encrypted workspace.")
                }
                if (r.status == 422 && sealed) return WriteOutcome.Permanent(422, "plaintext_write_rejected", "This edit was refused for the encrypted workspace. Nothing was changed.")
                if (r.status == 409) {
                    val current = api.message(w, app, messageId)
                    if (current != null) {
                        // Reconcile the local view even when the pending edit cannot safely be applied.
                        store.writer.upsertMessages(listOf(current))
                        val currentMentions = current.raw["mentions"] ?: current.raw.obj("metadata")?.get("mentions") ?: JsonArray(emptyList())
                        fun actorIds(value: JsonElement): Set<Pair<String?, String?>> = (value as? JsonArray).orEmpty()
                            .mapNotNull { it as? JsonObject }.map { it.string("type") to it.string("npub") }.toSet()
                        if (current.body == wantedBody && actorIds(currentMentions) == actorIds(p["mentions"] ?: JsonArray(emptyList())))
                            return WriteOutcome.Done(WriteAcknowledgement(messages = listOf(current)))
                    }
                    return WriteOutcome.Conflict("This message changed on another device. Your edit was not applied.")
                }
                if (r.status == 403) return WriteOutcome.Permanent(403, "message_author_required", "Only the author can edit this message.")
                return classify(r.status, r.body, attempts, "edit this message")
            }

            WriteKind.MESSAGE_DELETE -> {
                val messageId = item.targetId
                val version = p.int("row_version")
                if (messageId == null || version == null) return permanent("Missing message.")
                val r = client.exchange("DELETE", base + "/messages/" + TowerAPI.uuid(messageId), app, null, listOf("row_version" to version.toString()))
                if (ok(r)) record(r.body, "message", MessageRecord::parse)?.let { return WriteOutcome.Done(WriteAcknowledgement(messages = listOf(it.asDeleted))) }
                if (r.status == 404) return WriteOutcome.Done(WriteAcknowledgement(messages = deletedLocal(w, messageId)))
                if (r.status == 409) {
                    val current = api.message(w, app, messageId)
                    if (current == null || current.deleted) return WriteOutcome.Done(WriteAcknowledgement(messages = deletedLocal(w, messageId)))
                    return WriteOutcome.Conflict("This message changed on another device, so it was not deleted.")
                }
                return classify(r.status, r.body, attempts, "delete this message")
            }

            WriteKind.REACTION_ADD -> {
                val target = item.targetId
                // Writes queued by builds that sent the emoji character are sent by Tower's name, which is what Tower accepts.
                val emoji = p.string("emoji")?.let { studio.otherstuff.ambulando.core.transport.ReactionEmoji.fromStored(it)?.wire ?: it }
                val type = p.string("target_type")
                if (target == null || emoji == null || type == null) return permanent("Missing reaction.")
                if (ambiguous) {
                    api.reactions(w, app, type, target).firstOrNull { it.reactorNpub == item.signerNpub && it.emoji == emoji }
                        ?.let { return WriteOutcome.Done(WriteAcknowledgement(reactions = listOf(it))) }
                }
                val reactionBody = if (!wsSealed) body("target_type" to JsonPrimitive(type), "target_id" to JsonPrimitive(target), "emoji" to JsonPrimitive(emoji)) else {
                    // The emoji is sealed under the target and this write's own client-allocated id (server never sees it and never de-duplicates).
                    val session = sealSession()
                    val envelope = try { studio.otherstuff.ambulando.core.wsenc.SealedRecords.sealReaction(session, target, item.id, emoji) }
                        catch (e: studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryptionException) { return keyWait }
                    body("id" to JsonPrimitive(item.id.lowercase()), "enc" to kotlinx.serialization.json.Json.parseToJsonElement(envelope.canonicalJson()),
                        "target_type" to JsonPrimitive(type), "target_id" to JsonPrimitive(target))
                }
                val r = send("POST", "$base/reactions", reactionBody)
                if (ok(r)) record(r.body, "reaction") { ReactionRecord.parse(open(studio.otherstuff.ambulando.core.wsenc.SealedKind.REACTION, it)) }?.let { return WriteOutcome.Done(WriteAcknowledgement(reactions = listOf(it))) }
                sealedRefusal(r)?.let { return it }
                return classify(r.status, r.body, attempts, "react here")
            }

            WriteKind.REACTION_REMOVE -> {
                val reaction = p.string("reaction_id") ?: return permanent("Missing reaction.")
                val r = send("DELETE", base + "/reactions/" + TowerAPI.uuid(reaction), null)
                if (ok(r) || r.status == 404) return WriteOutcome.Done(WriteAcknowledgement(removedReactionIds = listOf(reaction)))
                return classify(r.status, r.body, attempts, "remove this reaction")
            }

            WriteKind.INBOX_STATE -> {
                if (api.isGeneric(AppDataFamily.RESOURCE_VIEW_STATE, w, app)) return genericInboxWrites.send(item, client)
                val type = p.string("resource_type") ?: return permanent("Missing resource.")
                val id = p.string("resource_id") ?: return permanent("Missing resource.")
                val fields = linkedMapOf<String, JsonElement>("expected_inbox_version" to JsonPrimitive(p.int("expected_inbox_version") ?: 0))
                // `dismissed_activity_version` may be an explicit null (restore); an absent key leaves the dismissal alone.
                p["dismissed_activity_version"]?.let { fields["dismissed_activity_version"] = it }
                p["unread"]?.let { fields["unread"] = it }
                p["viewed_activity_version"]?.let { fields["viewed_activity_version"] = it }
                val r = send("PUT", base + "/resource-view-states/" + type + "/" + TowerAPI.uuid(id) + "/inbox", JsonObject(fields))
                if (ok(r)) record(r.body, "state", ViewStateRecord::parse)?.let { return WriteOutcome.Done(WriteAcknowledgement(viewStates = listOf(it), viewStatesAuthoritative = true)) }
                if (r.status == 409) {
                    // Another device changed the card first: adopt Tower's current state and let the person act again on it.
                    val code = parseJsonObjectOrNull(r.body)?.let { it.string("code") ?: it.string("error") }
                    if (code == "inbox_version_conflict") record(r.body, "state", ViewStateRecord::parse)?.let {
                        return WriteOutcome.Done(WriteAcknowledgement(viewStates = listOf(it), viewStatesAuthoritative = true))
                    }
                }
                return classify(r.status, r.body, attempts, "change this update")
            }

            WriteKind.VIEW_MARK -> {
                val resources = p.objects("resources") ?: emptyList()
                // A queued Deck read belongs to the location captured at the tap. Never retarget
                // it to the file's new channel during offline replay or an uncertain retry.
                val fileRead = resources.singleOrNull()?.takeIf { p.bool("deck_bulk") == true && it.string("resource_type") == "file" }
                if (fileRead != null) {
                    val file = fileRead.string("resource_id")?.let { store.reader.file(w, it) }
                    if (file == null || file.archived || file.accessRemoved || file.channelId != p.string("channel_id")) {
                        return WriteOutcome.Conflict("The file moved or is unavailable. Refresh the Deck before marking it read.")
                    }
                }
                // A file's read position is written through the unified route in every mode (Tower picks the store); a legacy
                // App Data watermark has no file type. Callers queue file reads apart from the others.
                if (api.isGeneric(AppDataFamily.RESOURCE_VIEW_STATE, w, app)) {
                    val inbox = studio.otherstuff.ambulando.core.appdata.InboxTransport(client, w, app)
                    if (item.payloadObject.keys.none { it.startsWith("generic_inbox_attempt_") } && inbox.legacyProfile()) return genericWrites.markViewed(item, api.appDataApi(w, app))
                    return genericInboxWrites.send(item, client)
                }
                if (resources.isEmpty()) return WriteOutcome.Done(WriteAcknowledgement())
                val single = resources.singleOrNull()
                val type = single?.string("resource_type")
                val id = single?.string("resource_id")
                val version = single?.int("viewed_activity_version")
                val r: Exchange
                if (type != null && id != null && version != null) {
                    r = send("PUT", base + "/resource-view-states/" + type + "/" + TowerAPI.uuid(id), body("viewed_activity_version" to JsonPrimitive(version)))
                    val returned = record(r.body, "state", ViewStateRecord::parse)?.takeIf {
                        it.workspaceId == w && it.resourceType.wire == type && it.resourceId == id
                    }
                    if (ok(r) && returned != null) return WriteOutcome.Done(WriteAcknowledgement(viewStates = listOf(returned)))
                    if (r.status == 404 || r.status == 409) {
                        // Do not infer a read from a missing resource or a conflict. A newer
                        // position supersedes this tap without advancing the cursor ourselves.
                        val current = returned ?: readbacks.getOrPut(w to app) {
                            api.viewStates(w, app).associateBy { it.id }
                        }["$type:$id"]
                        if (current == null) return WriteOutcome.Permanent(r.status, "view_unconfirmed",
                            "The read position is unavailable. Refresh and retry when the item is available.")
                        val confirmed = current.viewedActivityVersion >= version && current.inboxUnreadActivityVersion == null
                        val superseded = current.activityVersion > version ||
                            (current.inboxVersion ?: 0) > (single.int("expected_inbox_version") ?: 0)
                        if (confirmed || superseded) return WriteOutcome.Done(WriteAcknowledgement(viewStates = listOf(current)))
                        store.writer.upsertViewStates(w, listOf(current))
                        return WriteOutcome.Conflict("This item is still unread. Refresh and try marking it read again.")
                    }
                } else {
                    val list = resources.take(500).mapNotNull { o ->
                        val t = o.string("resource_type") ?: return@mapNotNull null
                        val i = o.string("resource_id") ?: return@mapNotNull null
                        body("resource_type" to JsonPrimitive(t), "resource_id" to JsonPrimitive(i))
                    }
                    r = send("POST", "$base/resource-view-states/mark-viewed", body("resources" to JsonArray(list)))
                    if (ok(r)) {
                        val states = (reply(r.body).objects("states") ?: emptyList()).mapNotNull { runCatching { ViewStateRecord.parse(it) }.getOrNull() }
                        return WriteOutcome.Done(WriteAcknowledgement(viewStates = states))
                    }
                }
                return classify(r.status, r.body, attempts, "mark this read")
            }

            WriteKind.PIN_ORDER -> {
                if (api.isGeneric(AppDataFamily.PERSONAL_PIN, w, app)) return genericWrites.orderPins(item, api.appDataApi(w, app))
                val r = send("POST", base + "/me/pin-order", JsonObject(p.filterKeys { it in setOf("resource_type", "resource_id", "expected_row_version", "before", "mutation_id") }))
                if (ok(r)) {
                    // Refresh the whole set: moving one pin can renumber all positions.
                    val latest = api.personalPins(w, app)
                    store.writer.upsertPins(item.connectionId, w, latest.pins, complete = true)
                    return WriteOutcome.Done(WriteAcknowledgement())
                }
                if (r.status == 409) {
                    val latest = api.personalPins(w, app)
                    store.writer.upsertPins(item.connectionId, w, latest.pins, complete = true)
                    return WriteOutcome.Conflict("Pin order changed on another device. Latest order kept; discard this move and move again.")
                }
                return classify(r.status, r.body, attempts, "reorder pins")
            }
            WriteKind.PIN_SET ->
                return if (api.isGeneric(AppDataFamily.PERSONAL_PIN, w, app)) genericWrites.setPin(item, api.appDataApi(w, app)) else setPin(item, api, ::send)
            WriteKind.NOTIFICATION_STATE -> return performNotificationState(item, api, attempts)
            WriteKind.NOTIFICATION_BULK -> return performNotificationBulk(item, api, attempts)

            WriteKind.FILE_UPLOAD, WriteKind.DOC_CREATE -> {
                val channel = p.string("channel_id")
                val staged = p.string("staged")
                val contentType = p.string("content_type")
                val name = p.string("file_name")
                if (channel == null || staged == null || contentType == null || name == null) return permanent("Missing upload.")
                // A creation Tower already answered (the page exists; only its link back was pending) is looked up by id, never made again.
                if (item.kind == WriteKind.DOC_CREATE) p.string(WikiCreate.CREATED_KEY)?.let { id ->
                    val created = try { api.doc(w, app, id) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                    if (created != null) return WriteOutcome.Done(WriteAcknowledgement(docs = listOf(created)))
                }
                val file = stagedFile(staged)?.takeIf { it.isFile } ?: return permanent("The file to upload is no longer on this device.")
                val fingerprint=p.string("transfer_sha256")
                if(fingerprint==null && file.length()>32L*1024*1024) return permanent("File exceeds legacy upload limit.")
                if (wsSealed && fingerprint != null) return permanent("Large files are not supported in an encrypted workspace yet.")
                val bytes = if(fingerprint==null) file.readBytes() else ByteArray(0)
                val previous = p.string("prepared_object_id")?.let { id -> p.string("prepared_upload_url")?.let { PreparedObject(id, it) } }
                val objectId = if(fingerprint!=null) {
                    if(item.kind!=WriteKind.FILE_UPLOAD) return permanent("Unsupported transfer.")
                    (largeTransfers ?: return permanent("Multipart unavailable.")).uploadFile(channel,item.id,file,name,contentType,fingerprint)
                } else api.store(w, app, bytes, contentType, name, previous) { fresh ->
                    store.writer.updateWritePayload(item.id, mapOf("prepared_object_id" to JsonPrimitive(fresh.objectId),
                        "prepared_upload_url" to JsonPrimitive(fresh.uploadURL)))
                }
                currentCoroutineContext().ensureActive()
                if (item.kind == WriteKind.FILE_UPLOAD) {
                    suspend fun found(): FileRecord? = api.channelFiles(w, app, channel).items.firstOrNull { it.storageObjectId == objectId }
                    if (ambiguous || fingerprint!=null && largeTransfers?.typed==true) found()?.let { return WriteOutcome.Done(WriteAcknowledgement(files = listOf(it))) }
                    val o = linkedMapOf<String, JsonElement>("storage_object_id" to JsonPrimitive(objectId))
                    if (wsSealed) {
                        // Name, type, size and description live in the sealed file-library record, never in storage metadata or the request.
                        val session = sealSession()
                        val envelope = try {
                            studio.otherstuff.ambulando.core.wsenc.SealedRecords.sealFileMeta(session, channel, item.id, (p["display_name"] as? JsonPrimitive)?.content ?: name, null,
                                JsonObject(mapOf("mime" to JsonPrimitive(contentType), "size" to JsonPrimitive(bytes.size.toLong()))))
                        } catch (e: studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryptionException) { return keyWait }
                        o["id"] = JsonPrimitive(item.id.lowercase())
                        o["enc"] = kotlinx.serialization.json.Json.parseToJsonElement(envelope.canonicalJson())
                    } else {
                        o["display_name"] = p["display_name"] ?: JsonPrimitive(name)
                        p["metadata"]?.let { o["metadata"] = it }
                    }
                    p.string("folder_id")?.let { o["folder_id"] = JsonPrimitive(it) }
                    val r = LocalStages.trace(Stage.UPLOAD_LINK) { send("POST", base + "/channels/" + TowerAPI.uuid(channel) + "/files", JsonObject(o)) }
                    if (ok(r)) record(r.body, "file") { FileRecord.parse(open(studio.otherstuff.ambulando.core.wsenc.SealedKind.FILE, it)) }?.let { return WriteOutcome.Done(WriteAcknowledgement(files = listOf(it))) }
                    sealedRefusal(r)?.let { return it }
                    if (r.status == 409) found()?.let { return WriteOutcome.Done(WriteAcknowledgement(files = listOf(it))) }
                    return classify(r.status, r.body, attempts, "upload files to this channel")
                } else {
                    suspend fun found(): DocRecord? = api.channelDocs(w, app, channel).items.firstOrNull { it.storageObjectId == objectId }
                    if (ambiguous) found()?.let { return WriteOutcome.Done(WriteAcknowledgement(docs = listOf(it))) }
                    val docBody = if (!wsSealed) body(
                        "title" to (p["title"] ?: JsonPrimitive("Untitled document")), "storage_object_id" to JsonPrimitive(objectId),
                        "metadata" to (p["metadata"] ?: JsonObject(emptyMap())),
                        "summary" to JsonPrimitive(DocumentBody(bytes, contentType).markdown)) else {
                        // Title is sealed; the body is already a sealed blob. No summary and no metadata leave the device.
                        val session = sealSession()
                        val envelope = try { studio.otherstuff.ambulando.core.wsenc.SealedRecords.sealDocTitle(session, channel, item.id, (p["title"] as? JsonPrimitive)?.content ?: "Untitled document") }
                            catch (e: studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryptionException) { return keyWait }
                        body("id" to JsonPrimitive(item.id.lowercase()), "enc" to kotlinx.serialization.json.Json.parseToJsonElement(envelope.canonicalJson()), "storage_object_id" to JsonPrimitive(objectId))
                    }
                    val r = send("POST", base + "/channels/" + TowerAPI.uuid(channel) + "/docs", docBody)
                    if (ok(r)) record(r.body, "doc") { DocRecord.parse(open(studio.otherstuff.ambulando.core.wsenc.SealedKind.DOC, it)) }?.let { return WriteOutcome.Done(WriteAcknowledgement(docs = listOf(it))) }
                    sealedRefusal(r)?.let { return it }
                    if (r.status == 409) found()?.let { return WriteOutcome.Done(WriteAcknowledgement(docs = listOf(it))) }
                    return classify(r.status, r.body, attempts, "create documents in this channel")
                }
            }
        }
    }

    /**
     * Pin or unpin. Tower checks `expected_row_version` and replays a known `mutation_id`, so resending after a lost
     * reply is safe. On a version conflict the pins are re-read: if Tower already has what the user asked for, the write
     * is done; otherwise it is resent once against the current version with a fresh mutation id (the user's latest intent
     * wins, as it does on the web). A target the viewer may no longer read is refused permanently and shown as failed.
     */
    private suspend fun setPin(item: WriteItem, api: TowerAPI, send: suspend (String, String, JsonObject?) -> Exchange): WriteOutcome {
        val p = item.payloadObject
        val type = PinRecord.ResourceType.from(p.string("resource_type"))
        val resource = item.targetId
        val pinned = p.bool("pinned")
        var expected = p.int("expected_row_version")
        var mutation = p.string("mutation_id")
        if (type == null || resource == null || pinned == null || expected == null || mutation == null) return permanent("Missing pin.")
        val path = TowerAPI.base(item.workspaceId) + "/me/pins/" + type.wire + "/" + TowerAPI.uuid(resource)
        for (attempt in 0 until 2) {
            val r = send("PUT", path, body("pinned" to JsonPrimitive(pinned), "expected_row_version" to JsonPrimitive(expected),
                "mutation_id" to JsonPrimitive(mutation)))
            if (r.status in 200..299) record(r.body, "pin", PinRecord::parse)?.let { return WriteOutcome.Done(WriteAcknowledgement(pins = listOf(it))) }
            val code = reply(r.body).string("code") ?: reply(r.body).string("error")
            if (!(r.status == 409 && attempt == 0 && (code == "thread_pin_conflict" || code == "mutation_id_reused"))) {
                if (r.status == 403) return WriteOutcome.Permanent(403, code, "You can no longer pin this.")
                return classify(r.status, r.body, item.attempts + 1, "change this pin")
            }
            val current = api.personalPins(item.workspaceId, item.appNpub).pins.firstOrNull { it.resourceType == type && it.resourceId == resource }
            if ((current?.pinned ?: false) == pinned) return WriteOutcome.Done(WriteAcknowledgement(pins = listOfNotNull(current)))
            expected = current?.rowVersion ?: 0
            mutation = newRequestId()
            store.writer.updateWritePayload(item.id, mapOf("expected_row_version" to JsonPrimitive(expected), "mutation_id" to JsonPrimitive(mutation)))
        }
        return WriteOutcome.Conflict("Your pin changed on another device; tap Retry to apply this change.")
    }

    private suspend fun deletedLocal(workspaceId: String, id: String): List<MessageRecord> =
        listOfNotNull(store.reader.message(workspaceId, id)?.asDeleted)
}

/** A tombstone that wins the row-version guard over the local copy. */
val MessageRecord.asDeleted: MessageRecord
    get() = copy(body = if (deleted) body else "", rowVersion = if (deleted) rowVersion else rowVersion + 1, deleted = true)
