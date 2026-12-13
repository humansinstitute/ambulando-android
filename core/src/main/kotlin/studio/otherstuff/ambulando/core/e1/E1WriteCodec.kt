package studio.otherstuff.ambulando.core.e1

import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.chat.Mention
import studio.otherstuff.ambulando.core.chat.MentionType
import studio.otherstuff.ambulando.core.docs.DocDraft
import studio.otherstuff.ambulando.core.nostr.Hex
import studio.otherstuff.ambulando.core.nostr.NostrEvent
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

private fun encodeB64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
private fun sha256Hex(bytes: ByteArray) = Hex.encode(MessageDigest.getInstance("SHA-256").digest(bytes))

/** Sealed E1 document container ready for neutral `nstack-e1.bin` upload and record submission. */
class SealedE1Document(
    val mEvent: NostrEvent,
    val containerBytes: ByteArray,
    val policyGeneration: Long,
    val ciphertextSha256: String,
) {
    fun createRequestBody(storageObjectId: String): JsonObject = buildJsonObject {
        put("expected_policy_generation", policyGeneration)
        put("e1", buildJsonObject {
            put("m_event", mEvent.toJsonObject())
            put("storage_object_id", storageObjectId)
        })
    }

    fun updateRequestBody(storageObjectId: String, leaseToken: String?): JsonObject = buildJsonObject {
        if (!leaseToken.isNullOrBlank()) put("lease_token", leaseToken)
        put("expected_policy_generation", policyGeneration)
        put("e1", buildJsonObject {
            put("m_event", mEvent.toJsonObject())
            put("storage_object_id", storageObjectId)
        })
    }
}

/**
 * Encryption codec for an encrypted workspace's ordinary `OutboxSender`, `WriteSender`, and `DocumentSaver`.
 *
 * Encrypts & signs before any bytes leave the device, freezes ciphertext for idempotent retries, handles epoch
 * rotation via [E1WorkspaceSession.catchUp], and fails closed on unsupported writes or unverified base revisions.
 */
class E1WriteCodec(
    val boundary: WorkspaceBoundary,
    val session: E1WorkspaceSession,
    private val store: LocalStore,
) {
    /** Definite server rejection proving the sealed write was NOT committed because the workspace epoch moved. */
    fun isStaleEpochRejection(status: Int, body: ByteArray): Boolean {
        if (status != 409) return false
        val code = parseJsonObjectOrNull(body)?.let { it.string("code") ?: it.string("error") } ?: return false
        return code in STALE_EPOCH_CODES
    }

    /** Fails closed before queueing an unsupported chat message in an encrypted workspace. */
    fun validateMessageSend(mentions: List<Mention>, attachments: List<PendingAttachment>, artefactContext: String?) {
        if (attachments.isNotEmpty()) throw E1WriteRefused("Attachments are not supported in encrypted workspaces yet.")
        if (artefactContext != null) throw E1WriteRefused("Artefact chat context is not supported in encrypted workspaces yet.")
        if (mentions.any { it.type == MentionType.AGENT }) throw E1WriteRefused("Agent mentions are not supported in encrypted workspaces yet.")
    }

    /** Fails closed for unsupported [WriteKind]s before network submission. */
    fun unsupportedWriteReason(kind: WriteKind): String? = when (kind) {
        WriteKind.TASK_CREATE, WriteKind.TASK_PATCH, WriteKind.TASK_STATE, WriteKind.DOC_CREATE, WriteKind.VIEW_MARK -> null
        WriteKind.TASK_ASSIGN -> "Task assignment is not supported in encrypted workspaces yet."
        WriteKind.TASK_COMMENT, WriteKind.DOC_COMMENT, WriteKind.DOC_COMMENT_STATUS -> "Comments are not supported in encrypted workspaces yet."
        WriteKind.MESSAGE_EDIT, WriteKind.MESSAGE_DELETE -> "Editing or deleting messages is not supported in encrypted workspaces yet."
        WriteKind.REACTION_ADD, WriteKind.REACTION_REMOVE -> "Reactions are not supported in encrypted workspaces yet."
        WriteKind.FILE_UPLOAD -> "File uploads are not supported in encrypted workspaces yet."
        WriteKind.PIN_SET, WriteKind.PIN_ORDER -> "Pins are not supported in encrypted workspaces yet."
        WriteKind.INBOX_STATE, WriteKind.NOTIFICATION_STATE, WriteKind.NOTIFICATION_BULK -> null // Handled locally without plaintext leakage.
    }

    private suspend fun requireKeys(refreshGovernance: Boolean): E1JoinedKeys {
        session.requireUnlocked()
        if (!session.hasKeys) session.load()
        if (refreshGovernance) session.catchUp()
        return session.currentKeys()
            ?: throw E1WriteRefused("Join this encrypted workspace with an invitation before sending changes.")
    }

    private suspend fun requireScopeId(channelId: String, explicit: String? = null): String =
        explicit?.lowercase()?.takeIf { uuid4.matches(it) }
            ?: store.reader.channel(boundary.workspaceId, channelId)?.scopeId
            ?: throw E1WriteRefused("Refresh this channel before saving to an encrypted workspace.")

    /**
     * Deterministic v4 UUID for a new root thread derived from the message's `outbox.id`, so re-sealing after a
     * definite `stale_epoch` rejection keeps both `record_uuid` and `thread_uuid` stable.
     */
    internal fun rootThreadUuid(messageId: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("ambulando.e1.thread.v1|$messageId".toByteArray())
        digest[6] = ((digest[6].toInt() and 0x0f) or 0x40).toByte()
        digest[8] = ((digest[8].toInt() and 0x3f) or 0x80).toByte()
        val hex = Hex.encode(digest.copyOf(16))
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20, 32)}"
    }

    /** Builds frozen E1 request JSON for `POST /channels/:c/messages`. */
    suspend fun sealMessage(item: OutboxItem, refreshGovernance: Boolean = false): ByteArray {
        validateMessageSend(item.mentions, item.attachments, item.artefactContext)
        val keys = requireKeys(refreshGovernance)
        val recordUuid = item.id.lowercase()
        require(uuid4.matches(recordUuid)) { "Outbox message id must be a UUIDv4" }
        val scopeId = requireScopeId(item.channelId)
        val isReply = item.threadId != null
        val threadUuid = if (isReply) item.threadId.lowercase() else rootThreadUuid(recordUuid)
        val (plain, notify) = E1PayloadCodec.encodeMessage(item.body, item.mentions)
        val (event, bytes) = try {
            E1Revision(
                workspace = boundary.workspaceId,
                family = "message",
                record = recordUuid,
                revision = UUID.randomUUID().toString(),
                author = session.actorHex,
                channel = item.channelId.lowercase(),
                scope = scopeId,
                thread = threadUuid,
                threadMode = if (isReply) "reply" else "root",
            ).seal(keys, plain, session.identity, notify)
        } finally {
            plain.fill(0)
        }
        val body = buildJsonObject {
            if (isReply) put("thread_id", threadUuid) else put("create_thread", true)
            put("expected_policy_generation", keys.policyGeneration)
            put("e1", buildJsonObject {
                put("m_event", event.toJsonObject())
                put("container_b64url", encodeB64(bytes))
            })
        }
        return body.toString().toByteArray(Charsets.UTF_8)
    }

    /** Builds frozen E1 request JSON for `POST /channels/:c/tasks`. */
    suspend fun sealTaskCreate(item: WriteItem, refreshGovernance: Boolean = false): ByteArray {
        val p = item.payloadObject
        if (!p.string("assigned_to_npub").isNullOrBlank()) {
            throw E1WriteRefused("Task assignment is not supported in encrypted workspaces yet.")
        }
        if (!p.string("thread_id").isNullOrBlank()) {
            throw E1WriteRefused("Creating encrypted tasks inside a thread is not supported yet.")
        }
        val channelId = p.string("channel_id")?.lowercase()
            ?: throw E1WriteRefused("Missing channel for encrypted task.")
        val scopeId = requireScopeId(channelId)
        val keys = requireKeys(refreshGovernance)
        val recordUuid = item.id.lowercase()
        require(uuid4.matches(recordUuid)) { "Task write id must be a UUIDv4" }
        val metadata = p.obj("metadata") ?: JsonObject(emptyMap())
        val (plain, notify) = E1PayloadCodec.encodeTask(
            title = p.string("title").orEmpty(),
            description = p.string("description").orEmpty(),
            priority = p.string("priority") ?: "sand",
            mentions = emptyList(),
            metadata = metadata,
        )
        val (event, bytes) = try {
            E1Revision(
                workspace = boundary.workspaceId,
                family = "task",
                record = recordUuid,
                revision = UUID.randomUUID().toString(),
                author = session.actorHex,
                channel = channelId,
                scope = scopeId,
            ).seal(keys, plain, session.identity, notify)
        } finally {
            plain.fill(0)
        }
        val state = p.string("state") ?: "new"
        val body = buildJsonObject {
            put("state", state)
            put("expected_policy_generation", keys.policyGeneration)
            put("e1", buildJsonObject {
                put("m_event", event.toJsonObject())
                put("container_b64url", encodeB64(bytes))
            })
        }
        return body.toString().toByteArray(Charsets.UTF_8)
    }

    /** Builds frozen E1 request JSON for `PATCH /tasks/:t` (handles both field edits and state transitions). */
    suspend fun sealTaskUpdate(
        current: TaskRecord,
        title: String,
        description: String,
        priority: String,
        newState: String? = null,
        refreshGovernance: Boolean = false,
    ): ByteArray {
        val rev = current.raw.obj("metadata")?.obj("e1_rev")
        val prevRevUuid = rev?.string("revision_write_uuid")
        if (rev?.string("state") != "decrypted" || prevRevUuid.isNullOrBlank() || !uuid4.matches(prevRevUuid)) {
            throw E1WriteRefused("Refresh this task before editing it. Your edit is kept on this device.")
        }
        val existingMeta = current.raw.obj("metadata") ?: JsonObject(emptyMap())
        val existingMentions = E1PayloadCodec.mentionsFromJson(existingMeta["mentions"] as? JsonArray)
        val scopeId = requireScopeId(current.channelId, current.scopeId)
        val keys = requireKeys(refreshGovernance)
        val (plain, notify) = E1PayloadCodec.encodeTask(
            title = title,
            description = description,
            priority = priority,
            mentions = existingMentions,
            metadata = existingMeta,
        )
        val (event, bytes) = try {
            E1Revision(
                workspace = boundary.workspaceId,
                family = "task",
                record = current.id.lowercase(),
                revision = UUID.randomUUID().toString(),
                author = session.actorHex,
                channel = current.channelId.lowercase(),
                scope = scopeId,
                previous = prevRevUuid,
                baseVersion = current.rowVersion.toString(),
            ).seal(keys, plain, session.identity, notify)
        } finally {
            plain.fill(0)
        }
        val body = buildJsonObject {
            if (newState != null) put("state", newState)
            put("expected_policy_generation", keys.policyGeneration)
            put("e1", buildJsonObject {
                put("m_event", event.toJsonObject())
                put("container_b64url", encodeB64(bytes))
            })
        }
        return body.toString().toByteArray(Charsets.UTF_8)
    }

    /** Seals a new document (title + body) into a binary `NSTKE1B!` `doc-body` container before storage upload. */
    suspend fun sealDocCreate(
        recordUuid: String,
        channelId: String,
        title: String,
        plainBodyBytes: ByteArray,
        metadata: JsonObject = JsonObject(emptyMap()),
        refreshGovernance: Boolean = false,
    ): SealedE1Document {
        val scopeId = requireScopeId(channelId)
        val keys = requireKeys(refreshGovernance)
        val rawText = plainBodyBytes.decodeToString()
        // Ensure canonical document_content_v1 envelope even when ordinary UI stages plain markdown.
        val canonicalBody = if (runCatching { Json.parseToJsonElement(rawText).jsonObject.string("format") == "document_content_v1" }.getOrDefault(false)) {
            rawText
        } else {
            studio.otherstuff.ambulando.core.docs.DocumentBody.newDocument(rawText).bytes.decodeToString()
        }
        val (plain, notify) = E1PayloadCodec.encodeDocument(
            title = title,
            body = canonicalBody,
            mentions = emptyList(),
            metadata = metadata,
        )
        val (event, bytes) = try {
            E1Revision(
                workspace = boundary.workspaceId,
                family = "document",
                record = recordUuid.lowercase(),
                revision = UUID.randomUUID().toString(),
                author = session.actorHex,
                channel = channelId.lowercase(),
                scope = scopeId,
            ).seal(keys, plain, session.identity, notify)
        } finally {
            plain.fill(0)
        }
        return SealedE1Document(event, bytes, keys.policyGeneration, sha256Hex(bytes))
    }

    /** Seals an edited document draft (title + body) against its verified decrypted head revision. */
    suspend fun sealDocUpdate(
        draft: DocDraft,
        head: DocRecord,
        refreshGovernance: Boolean = false,
    ): SealedE1Document {
        val rev = head.raw.obj("metadata")?.obj("e1_rev")
        val prevRevUuid = rev?.string("revision_write_uuid")
        if (rev?.string("state") != "decrypted" || prevRevUuid.isNullOrBlank() || !uuid4.matches(prevRevUuid)) {
            throw E1WriteRefused("Refresh this document before saving. Your draft stays on this device.")
        }
        val existingMeta = head.raw.obj("metadata") ?: JsonObject(emptyMap())
        val existingMentions = E1PayloadCodec.mentionsFromJson(existingMeta["mentions"] as? JsonArray)
        val scopeId = requireScopeId(head.channelId, head.scopeId)
        val keys = requireKeys(refreshGovernance)
        val (plain, notify) = E1PayloadCodec.encodeDocument(
            title = draft.title,
            body = draft.body.decodeToString(),
            mentions = existingMentions,
            metadata = existingMeta,
        )
        val (event, bytes) = try {
            E1Revision(
                workspace = boundary.workspaceId,
                family = "document",
                record = head.id.lowercase(),
                revision = UUID.randomUUID().toString(),
                author = session.actorHex,
                channel = head.channelId.lowercase(),
                scope = scopeId,
                previous = prevRevUuid,
                baseVersion = draft.baseRowVersion.toString(),
            ).seal(keys, plain, session.identity, notify)
        } finally {
            plain.fill(0)
        }
        return SealedE1Document(event, bytes, keys.policyGeneration, sha256Hex(bytes))
    }

    /** Extracts the policy generation fence from a previously frozen request body, if present. */
    fun frozenPolicyGeneration(request: ByteArray): Long? =
        parseJsonObjectOrNull(request)?.get("expected_policy_generation")?.jsonPrimitive?.longOrNull

    companion object {
        private val STALE_EPOCH_CODES = setOf("stale_epoch", "stale_policy_generation", "policy_generation_mismatch", "authority_changed")
    }
}
