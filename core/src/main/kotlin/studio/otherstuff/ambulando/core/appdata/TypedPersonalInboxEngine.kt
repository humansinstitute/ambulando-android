package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import studio.otherstuff.ambulando.core.crypto.MessageInstructionSignature
import studio.otherstuff.ambulando.core.inbox.*
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.MemberRecord
import studio.otherstuff.ambulando.core.transport.TowerError
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.bool
import studio.otherstuff.ambulando.core.transport.flexibleLong
import studio.otherstuff.ambulando.core.transport.jsonObjectOf
import studio.otherstuff.ambulando.core.transport.parseJsonObject
import studio.otherstuff.ambulando.core.transport.string
import java.time.Instant
import java.util.UUID

data class SentTypedMessage(val messageId: String, val threadId: String)
data class TypedMessageBrief(val id: String, val body: String, val rowVersion: Long, val threadId: String?)

/** The typed chat operations the Inbox needs; the production adapter signs them against the workspace, tests use memory. */
interface TypedInboxMessages {
    /** Idempotent by [requestId]: a repeat returns the same message. A null [threadId] starts a new thread. */
    suspend fun send(channelId: String, body: String, threadId: String?, requestId: String, signature: JsonObject, mentions: List<JsonObject>): SentTypedMessage
    suspend fun message(channelId: String, messageId: String): TypedMessageBrief?
    suspend fun messages(channelId: String): List<TypedMessageBrief>
    /** The existing direct conversation with the Chief of Staff, created when absent. */
    suspend fun chiefOfStaffChannel(cosNpub: String): String
}

/**
 * Personal Inbox for a typed workspace: the private Inbox channel and its grants ([TypedInboxSpace]), the Inbox tables as typed
 * App Data ([TypedInboxTables]) and ordinary typed messages. Same local store, same outbox and same cards as the core engine.
 *
 * A selection is claimed before it has any effect: one atomic batch inserts the immutable selection (unique per capture and
 * generation) and a pending handoff; only then is the destination message sent (idempotent by the operation id), and a second
 * batch confirms the handoff and processes the capture. Every step replays safely from the same operation id.
 */
class TypedPersonalInboxEngine(
    /** The workspace boundary id, so a capture's id matches the id the UI queued it under (same derivation as the core engine). */
    private val boundaryId: String,
    private val workspaceId: String,
    private val appNpub: String,
    private val signerNpub: String,
    private val space: TypedInboxSpace,
    private val tables: TypedInboxTables,
    private val messages: TypedInboxMessages,
    private val members: suspend () -> List<MemberRecord>,
    private val signer: EventSigner,
    private val store: LocalStore,
    private val verifyChoice: suspend (String?) -> Unit = { error("Personal choice unavailable") },
) : PersonalInboxEngine {
    private val bindingId = FreshCoreCanonicalIds.personalInboxBinding(workspaceId, appNpub, signerNpub)

    private fun stable(kind: String, key: String): String = UUID.nameUUIDFromBytes("$boundaryId|personal-inbox|$kind|$key".toByteArray(Charsets.UTF_8)).toString()

    /**
     * The local store keys the Inbox by a stable per-owner channel id so queued captures survive before the real channel is known
     * and the UI is identical for core and typed workspaces. Rows from Tower name the real channel; they are re-keyed on the way in.
     */
    private val localChannelId = FreshCoreCanonicalIds.personalInboxChannel(workspaceId, appNpub, signerNpub)
    private val keys = PersonalInboxKeys.of(workspaceId, appNpub, signerNpub)
    private var realChannelId: String? = null

    private suspend fun readyChannel(cosNpub: String?): TypedInboxSpaceState.Ready = when (val s = space.ensure(cosNpub)) {
        is TypedInboxSpaceState.Ready -> s
        is TypedInboxSpaceState.Unsafe -> throw PersonalInboxValidationException("inbox_channel_unexpected_grants", s.reason)
        is TypedInboxSpaceState.NeedsProvision -> throw PersonalInboxValidationException("inbox_channel_unverified")
    }

    private suspend fun project(rows: List<JsonObject>, table: String) {
        val real = realChannelId
        for (r in rows) store.writer.upsertPersonalInboxRow(workspaceId, table, if (real != null && r.string("container_id") == real) JsonObject(r + ("container_id" to JsonPrimitive(localChannelId))) else r)
    }

    /** The viewer's verified private channel; never creates or repairs one (provisioning does that first). */
    private suspend fun verifiedChannel(): String {
        val ready = space.resolve() as? TypedInboxSpaceState.Ready ?: throw PersonalInboxValidationException("inbox_channel_unverified")
        realChannelId = ready.channel.id
        return ready.channel.id
    }

    private fun bindingData(me: MemberRecord, scopeId: String, cos: MemberRecord?, name: String?, runtimeKind: String?, revision: Long) = jsonObjectOf(
        "owner_actor_id" to me.actorId, "owner_npub" to signerNpub, "inbox_scope_id" to scopeId,
        "assigned_cos_actor_id" to cos?.actorId, "assigned_cos_npub" to cos?.npub, "assigned_cos_display_name" to (name ?: cos?.npub),
        "assignment_revision" to revision.toString(), "runtime_kind" to if (cos != null) runtimeKind else null,
        "contract_version" to PERSONAL_INBOX_CONTRACT_VERSION, "skill_version" to PERSONAL_INBOX_SKILL_VERSION,
        "provisioning_state" to if (cos == null) "unassigned" else "active",
    )

    override suspend fun disconnectExisting() {
        val row = tables.read("inbox_bindings", bindingId) ?: return
        if (row.string("deleted_at") != null || row.string("assigned_cos_npub") == null) return
        check(row.string("owner_npub") == signerNpub && row.string("container_id") == verifiedChannel())
        verifyChoice(null)
        check(applyAssignment(null, null, null, true, row).assignedCosNpub == null)
    }

    override suspend fun ensureProvisioned(assignedCosNpub: String?, assignedCosDisplayName: String?, runtimeKind: String?, reconcileUnassigned: Boolean): PersonalInboxBinding =
        applyAssignment(assignedCosNpub, assignedCosDisplayName, runtimeKind, reconcileUnassigned, null)

    private suspend fun applyAssignment(
        assignedCosNpub: String?, assignedCosDisplayName: String?, runtimeKind: String?,
        reconcileUnassigned: Boolean, disconnectRow: JsonObject?,
    ): PersonalInboxBinding {
        val existing = tables.read("inbox_bindings", bindingId)?.takeIf { it.string("deleted_at") == null }
        val currentCos = existing?.string("assigned_cos_npub")
        // An absent assignment never unassigns on its own; only an explicit reconcile does.
        val wantedCos = if (assignedCosNpub != null) assignedCosNpub else if (reconcileUnassigned) null else currentCos
        val ready = if (disconnectRow != null) {
            check(existing == disconnectRow) { "Inbox assignment changed" }
            space.disconnect(checkNotNull(disconnectRow.string("container_id")), checkNotNull(disconnectRow.string("assigned_cos_actor_id")))
        } else readyChannel(wantedCos)
        val directory = members()
        val me = directory.singleOrNull { it.npub == signerNpub } ?: throw TowerError.Http(403, "fresh_actor_unavailable", null)
        val cos = wantedCos?.let { npub -> directory.singleOrNull { it.npub == npub && it.isAgent } ?: throw TowerError.Http(422, "fresh_cos_unavailable", null) }
        val channelId = ready.channel.id
        realChannelId = channelId
        if (existing != null) {
            if (existing.string("container_id") != channelId || existing.string("owner_npub") != signerNpub) throw PersonalInboxValidationException("inbox_binding_foreign")
            val revision = flexibleLong(existing["assignment_revision"]) ?: 0L
            val desiredRuntime = runtimeKind ?: existing.string("runtime_kind")
            val changed = existing.string("assigned_cos_npub") != cos?.npub || (cos != null && existing.string("runtime_kind") != desiredRuntime)
            if (changed) {
                val written = tables.write(TypedRowOp("inbox_bindings", bindingId, "update", existing["row_version"]?.jsonPrimitive?.content ?: "1",
                    bindingData(me, ready.channel.scopeId, cos, assignedCosDisplayName, desiredRuntime, revision + 1).let { JsonObject(it - "owner_actor_id" - "owner_npub" - "inbox_scope_id" - "contract_version" - "skill_version") }),
                    "inbox-assign:$bindingId:${revision + 1}")
                committed(written)?.let { project(it, "inbox_bindings") }
            } else project(listOf(existing), "inbox_bindings")
        } else {
            val written = tables.write(TypedRowOp("inbox_bindings", bindingId, "insert", "0", bindingData(me, ready.channel.scopeId, cos, assignedCosDisplayName, runtimeKind, if (cos != null) 1 else 0), channelId), "inbox-bind:$bindingId")
            committed(written)?.let { project(it, "inbox_bindings") }
        }
        store.writer.setState(channelStateKey(), channelId)
        return store.reader.personalInboxBinding(keys) ?: throw TowerError.Malformed("personal inbox binding missing after provision")
    }

    private fun channelStateKey() = "personal-inbox:typed-channel:$workspaceId:$signerNpub"

    private fun committed(w: TypedWrite): List<JsonObject>? = when (w) {
        is TypedWrite.Committed -> w.rows
        is TypedWrite.Conflict -> throw TowerError.Http(409, w.code ?: "row_conflict", null)
        is TypedWrite.Failed -> throw TowerError.Http(w.status, w.code, null)
    }

    // ---- capture -------------------------------------------------------------------------------------------------

    suspend fun submitCapture(rawText: String, operationId: String, capturedAt: String, verified: PersonalInboxBinding? = null) {
        val channelId = verifiedChannel()
        val binding = verified ?: store.reader.personalInboxBinding(keys)
        val (body, mentions) = PersonalInboxProtocol.buildCaptureMessagePayload(rawText, binding?.assignedCosNpub, binding?.assignedCosDisplayName)
        val signed = MessageInstructionSignature.sign(body, workspaceId, channelId, null, signer = signer)
        val sent = messages.send(channelId, body, null, operationId, signed.requestObject, mentions.map { jsonObjectOf("type" to it.type, "npub" to it.npub, "label" to it.label) })
        val captureId = stable("capture-item", operationId)
        val written = tables.write(TypedRowOp("capture_items", captureId, "insert", "0", jsonObjectOf(
            "source_message_id" to sent.messageId, "source_thread_id" to sent.threadId, "source_row_version" to "1",
            "captured_at" to capturedAt, "processing_generation" to "1", "disposition" to "active",
        ), channelId), "inbox-capture:$operationId")
        committed(written)?.let { project(it, "capture_items") }
        store.writer.upsertPersonalInboxSourceMessage(workspaceId, sent.messageId, body)
        store.writer.completePersonalInboxOutbox(workspaceId, operationId)
    }

    // ---- selection -----------------------------------------------------------------------------------------------

    private suspend fun readLiveProposal(channelId: String, proposalId: String, directory: List<MemberRecord>, binding: PersonalInboxBinding, capture: PersonalInboxCapture): Pair<PersonalInboxProposal, List<PersonalInboxOption>> {
        val row = tables.read("capture_proposals", proposalId)?.takeIf { it.string("deleted_at") == null && it.string("container_id") == channelId } ?: throw PersonalInboxValidationException("proposal_unavailable")
        val optionRows = tables.rows("proposal_options").filter { it.string("proposal_id") == proposalId && it.string("container_id") == channelId }
        if (optionRows.isEmpty()) throw PersonalInboxValidationException("proposal_options_missing")
        val creator = row.string("created_by_actor_id") ?: throw PersonalInboxValidationException("proposal_creator_missing")
        if (optionRows.any { it.string("created_by_actor_id") != creator }) throw PersonalInboxValidationException("proposal_option_creator_mismatch")
        val options = optionRows.map { o ->
            val rawMentions = runCatching { TowerJson.parseToJsonElement(o.string("prepared_mentions_json") ?: "[]").jsonArray.mapNotNull { it as? JsonObject } }.getOrElse { throw PersonalInboxValidationException("invalid_proposal_mentions") }
            val prepared = o.string("prepared_body") ?: throw PersonalInboxValidationException("invalid_prepared_body")
            PersonalInboxOption(
                id = o.string("id") ?: throw PersonalInboxValidationException("invalid_option_id"), proposalId = proposalId,
                optionKey = o.string("option_key") ?: throw PersonalInboxValidationException("invalid_option_key"),
                presentationOrder = o["presentation_order"]?.jsonPrimitive?.intOrNull ?: throw PersonalInboxValidationException("invalid_presentation_order"),
                isRecommendation = o.bool("is_recommendation") == true, isChatHandoff = o.bool("is_chat_handoff") == true,
                label = o.string("label") ?: throw PersonalInboxValidationException("invalid_option_label"), rationale = o.string("rationale"),
                actionKind = o.string("action_kind") ?: throw PersonalInboxValidationException("unsupported_action_kind"),
                payloadVersion = o["payload_version"]?.jsonPrimitive?.intOrNull ?: 1,
                destinationScopeId = o.string("destination_scope_id"), destinationChannelId = o.string("destination_channel_id"), destinationThreadId = o.string("destination_thread_id"),
                destinationLabel = o.string("destination_label") ?: "", preparedBody = prepared, preparedMentions = PersonalInboxProtocol.parseAndValidateMentions(prepared, rawMentions),
                actionPayloadJson = o.string("action_payload_json") ?: "{}", referencedSourcesJson = o.string("referenced_sources_json") ?: "[]", preconditionsJson = o.string("preconditions_json") ?: "{}",
            )
        }.sortedBy { it.presentationOrder }
        val proposal = PersonalInboxProposal(
            id = proposalId, workspaceId = workspaceId, captureItemId = row.string("capture_item_id") ?: "", processingGeneration = flexibleLong(row["processing_generation"]) ?: -1L,
            sourceMessageId = row.string("source_message_id") ?: "", sourceRowVersion = flexibleLong(row["source_row_version"]) ?: -1L, assignmentRevision = flexibleLong(row["assignment_revision"]) ?: -1L,
            createdByActorId = creator, preparingActorNpub = row.string("preparing_actor_npub") ?: "", contractVersion = row["contract_version"]?.jsonPrimitive?.intOrNull ?: 0,
            skillVersion = row.string("skill_version") ?: "", interpretation = row.string("interpretation") ?: "", commentaryMessageId = row.string("commentary_message_id"),
            topicsEvidenceJson = row.string("topics_evidence_json") ?: "[]", coverageGapsJson = row.string("coverage_gaps_json") ?: "[]", contentSha256 = row.string("content_sha256") ?: "", options = options,
        )
        if (proposal.captureItemId != capture.id || proposal.sourceMessageId != capture.sourceMessageId ||
            !PersonalInboxProtocol.isTrustedProposal(proposal, binding, capture, directory.associate { it.actorId to it.npub })) throw PersonalInboxValidationException("proposal_untrusted_or_stale")
        return proposal to options
    }

    suspend fun executeOptionSelection(capture: PersonalInboxCapture, proposal: PersonalInboxProposal?, option: PersonalInboxOption, operationId: String, expectedBinding: JsonObject? = null) {
        if (!option.isSupportedPayload) throw PersonalInboxValidationException(if (option.payloadVersion != 1) "unsupported_payload_version" else "unsupported_action_kind")
        val channelId = verifiedChannel()
        if (capture.channelId != localChannelId) throw PersonalInboxValidationException("capture_channel_mismatch")
        val directory = members()
        val selectionId = stable("selection", operationId); val handoffId = stable("handoff", operationId)

        // A replay of the same operation resumes from the claim already recorded; nothing is re-signed or re-chosen.
        val claimed = tables.read("capture_selections", selectionId)?.takeIf { it.string("operation_id") == operationId }
        val verifiedOption: PersonalInboxOption; var requestSignature: JsonObject? = null; var destChannelId: String? = null; var destThreadId: String? = null
        val nowIso = Instant.now().toString()
        val liveBindingRow = tables.read("inbox_bindings", bindingId)?.takeIf { it.string("deleted_at") == null && it.string("container_id") == channelId && it.string("owner_npub") == signerNpub }
            ?: throw PersonalInboxValidationException("inbox_binding_invalid")
        check(expectedBinding == null || expectedBinding == liveBindingRow) { "Inbox assignment changed" }
        val liveBinding = PersonalInboxBinding(
            id = bindingId, workspaceId = workspaceId, channelId = channelId, ownerActorId = liveBindingRow.string("owner_actor_id") ?: throw PersonalInboxValidationException("inbox_binding_invalid"),
            ownerNpub = signerNpub, inboxScopeId = liveBindingRow.string("inbox_scope_id"), assignedCosActorId = liveBindingRow.string("assigned_cos_actor_id"),
            assignedCosNpub = liveBindingRow.string("assigned_cos_npub"), assignedCosDisplayName = liveBindingRow.string("assigned_cos_display_name"),
            assignmentRevision = flexibleLong(liveBindingRow["assignment_revision"]) ?: 0L, runtimeKind = liveBindingRow.string("runtime_kind"),
            skillVersion = liveBindingRow.string("skill_version") ?: PERSONAL_INBOX_SKILL_VERSION, contractVersion = liveBindingRow["contract_version"]?.jsonPrimitive?.intOrNull ?: PERSONAL_INBOX_CONTRACT_VERSION,
            provisioningState = liveBindingRow.string("provisioning_state") ?: "active", rowVersion = flexibleLong(liveBindingRow["row_version"]) ?: 1L,
        )
        val liveCaptureRow = tables.read("capture_items", capture.id)?.takeIf { it.string("deleted_at") == null && it.string("container_id") == channelId } ?: throw TowerError.Http(409, "capture_unavailable", null)

        if (claimed == null) {
            if (liveCaptureRow.string("disposition") != "active" || (flexibleLong(liveCaptureRow["processing_generation"]) ?: -1L) != capture.processingGeneration) throw TowerError.Http(409, "capture_already_processed", null)
            val sourceId = liveCaptureRow.string("source_message_id") ?: throw PersonalInboxValidationException("capture_source_missing")
            if (sourceId != capture.sourceMessageId) throw PersonalInboxValidationException("capture_source_mismatch")
            val sourceVersion = flexibleLong(liveCaptureRow["source_row_version"]) ?: throw PersonalInboxValidationException("capture_source_version_missing")
            val source = messages.message(channelId, sourceId) ?: throw TowerError.Http(409, "capture_source_unavailable", null)
            if (source.rowVersion != sourceVersion) throw TowerError.Http(409, "capture_source_edited_stale", null)
            val liveCapture = capture.copy(sourceRowVersion = sourceVersion, rowVersion = flexibleLong(liveCaptureRow["row_version"]) ?: capture.rowVersion)
            if (proposal == null) {
                val directChat = option.actionKind == "send_cos_dm_thread" && option.optionKey == "chat_cos_dm" && option.isChatHandoff
                val archive = option.actionKind == "archive_capture" && option.optionKey == "archive_capture"
                if (!directChat && !archive) throw PersonalInboxValidationException("proposal_required_for_option")
                if (directChat) {
                    val cos = liveBinding.assignedCosNpub ?: throw TowerError.Http(422, "inbox_cos_unassigned", null)
                    if (option.preparedBody.isBlank()) throw PersonalInboxValidationException("invalid_prepared_body")
                    val parsed = PersonalInboxProtocol.parseAndValidateMentions(option.preparedBody, option.preparedMentions.map { jsonObjectOf("type" to it.type, "npub" to it.npub, "label" to it.label) })
                    if (parsed.none { it.type == "agent" && it.npub == cos }) throw PersonalInboxValidationException("direct_chat_cos_mention_required")
                }
                verifiedOption = option
            } else {
                val (_, live) = readLiveProposal(channelId, proposal.id, directory, liveBinding, liveCapture)
                val matched = live.singleOrNull { it.id == option.id && it.optionKey == option.optionKey } ?: throw PersonalInboxValidationException("proposal_option_not_found")
                if (!matched.isSupportedPayload || matched.actionKind != option.actionKind || matched.destinationChannelId != option.destinationChannelId ||
                    matched.destinationThreadId != option.destinationThreadId || matched.preparedBody != option.preparedBody || matched.preparedMentions != option.preparedMentions) throw PersonalInboxValidationException("proposal_option_mismatch")
                verifiedOption = matched
            }
            destChannelId = when (verifiedOption.actionKind) {
                "archive_capture" -> null
                "send_cos_dm_thread" -> messages.chiefOfStaffChannel(liveBinding.assignedCosNpub ?: throw TowerError.Http(422, "inbox_cos_unassigned", null))
                "send_channel_message" -> verifiedOption.destinationChannelId ?: throw PersonalInboxValidationException("destination_channel_required")
                else -> throw PersonalInboxValidationException("unsupported_action_kind")
            }
            destThreadId = if (destChannelId != null) verifiedOption.destinationThreadId else null
            if (destChannelId != null) requestSignature = MessageInstructionSignature.sign(verifiedOption.preparedBody, workspaceId, destChannelId, destThreadId, signer = signer).requestObject
            val kind = when (verifiedOption.actionKind) { "send_cos_dm_thread" -> "chat_handoff"; "archive_capture" -> "archive"; else -> "proposal_option" }
            val claim = tables.batch("inbox-claim:$operationId", listOf(
                TypedRowOp("capture_selections", selectionId, "insert", "0", jsonObjectOf(
                    "capture_item_id" to liveCapture.id, "processing_generation" to liveCapture.processingGeneration.toString(), "proposal_id" to proposal?.id, "proposal_content_sha256" to proposal?.contentSha256,
                    "option_id" to proposal?.let { verifiedOption.id }, "option_key" to verifiedOption.optionKey, "selection_kind" to kind, "operation_id" to operationId,
                    "destination_channel_id" to destChannelId, "destination_thread_id" to destThreadId,
                    "selected_outgoing_body" to if (kind == "archive") null else verifiedOption.preparedBody, "selected_mentions_json" to PersonalInboxProtocol.encodeMentionsJson(verifiedOption.preparedMentions),
                    "signed_instruction_event_json" to requestSignature?.toString(), "outgoing_body_sha256" to if (kind == "archive") null else Sha256Hex.of(verifiedOption.preparedBody),
                    "signed_event_id" to requestSignature?.get("nostr_event")?.jsonObject?.string("id"), "selected_at" to nowIso,
                ), channelId),
                TypedRowOp("capture_handoffs", handoffId, "insert", "0", jsonObjectOf(
                    "capture_item_id" to liveCapture.id, "selection_id" to selectionId, "operation_id" to operationId, "action_kind" to verifiedOption.actionKind, "status" to "pending",
                    "destination_scope_id" to verifiedOption.destinationScopeId, "destination_channel_id" to destChannelId, "destination_thread_id" to destThreadId,
                    "destination_label" to verifiedOption.destinationLabel, "signed_event_id" to requestSignature?.get("nostr_event")?.jsonObject?.string("id"),
                ), channelId),
            ))
            when (claim) {
                is TypedWrite.Committed -> { project(claim.rows.filter { it.string("selection_kind") != null }, "capture_selections"); project(claim.rows.filter { it.string("status") != null }, "capture_handoffs") }
                is TypedWrite.Conflict -> throw TowerError.Http(409, "capture_already_processed", null)
                is TypedWrite.Failed -> throw TowerError.Http(claim.status, claim.code, null)
            }
        } else {
            // Resume: the claim row holds the exact chosen body, destination and signature.
            destChannelId = claimed.string("destination_channel_id"); destThreadId = claimed.string("destination_thread_id")
            requestSignature = claimed.string("signed_instruction_event_json")?.let { parseJsonObject(it.toByteArray(), "signed instruction") }
            verifiedOption = option
        }

        val handoff = tables.read("capture_handoffs", handoffId) ?: throw TowerError.Http(409, "handoff_unavailable", null)
        // Already finished (a lost answer to the finishing batch, or another device finished it): nothing more to send or write.
        if (handoff.string("status") == "confirmed") { store.writer.completePersonalInboxOutbox(workspaceId, operationId); return }
        if (handoff.string("status") == "failed") throw PersonalInboxValidationException("selection_failed_previously", "This choice could not be delivered; the capture is being prepared again.")
        var messageId: String? = null; var finalThread: String? = destThreadId
        if (destChannelId != null) {
            val body = tables.read("capture_selections", selectionId)?.string("selected_outgoing_body") ?: verifiedOption.preparedBody
            val mentionObjects = verifiedOption.preparedMentions.map { jsonObjectOf("type" to it.type, "npub" to it.npub, "label" to it.label) }
            val sent = try {
                messages.send(destChannelId, body, destThreadId, operationId, requestSignature ?: throw PersonalInboxValidationException("selection_signature_missing"), mentionObjects)
            } catch (e: TowerError.Http) {
                // A permanent refusal (not a transient one) must not leave the claim blocking the capture for ever: record the failed
                // handoff and start a new preparation generation, so the person can choose again from fresh options.
                if (e.status in 400..499 && e.status !in setOf(408, 425, 429)) failClaimedHandoff(handoff, capture.id, e, operationId)
                throw e
            }
            messageId = sent.messageId; finalThread = sent.threadId
        }
        val captureVersion = tables.read("capture_items", capture.id)?.get("row_version")?.jsonPrimitive?.content ?: "1"
        val finish = tables.batch("inbox-finish:$operationId", listOf(
            TypedRowOp("capture_handoffs", handoffId, "update", handoff["row_version"]?.jsonPrimitive?.content ?: "1", jsonObjectOf(
                "status" to "confirmed", "destination_thread_id" to finalThread, "destination_message_id" to messageId, "destination_record_type" to if (messageId != null) "message" else null,
                "destination_record_id" to messageId, "completed_at" to nowIso,
            )),
            TypedRowOp("capture_items", capture.id, "update", captureVersion, jsonObjectOf(
                "disposition" to if (verifiedOption.actionKind == "archive_capture") "archived" else "processed", "active_proposal_id" to proposal?.id,
                "active_selection_id" to selectionId, "active_handoff_id" to handoffId, "processed_at" to nowIso,
            )),
        ))
        when (finish) {
            is TypedWrite.Committed -> { project(finish.rows.filter { it.string("status") != null }, "capture_handoffs"); project(finish.rows.filter { it.string("disposition") != null }, "capture_items") }
            is TypedWrite.Conflict -> throw TowerError.Http(409, finish.code ?: "row_conflict", null)
            is TypedWrite.Failed -> throw TowerError.Http(finish.status, finish.code, null)
        }
        store.writer.completePersonalInboxOutbox(workspaceId, operationId)
    }

    private suspend fun failClaimedHandoff(handoff: JsonObject, captureId: String, cause: TowerError.Http, operationId: String) {
        val live = tables.read("capture_items", captureId) ?: return
        val generation = flexibleLong(live["processing_generation"]) ?: return
        val write = tables.batch("inbox-fail:$operationId", listOf(
            TypedRowOp("capture_handoffs", handoff.string("id") ?: return, "update", handoff["row_version"]?.jsonPrimitive?.content ?: "1", jsonObjectOf(
                "status" to "failed", "error_code" to (cause.code ?: "http_${cause.status}").take(128), "error_message" to ("Destination refused the message (HTTP ${cause.status}).").take(1024),
            )),
            TypedRowOp("capture_items", captureId, "update", live["row_version"]?.jsonPrimitive?.content ?: "1", jsonObjectOf("processing_generation" to (generation + 1).toString(), "active_proposal_id" to null)),
        ))
        if (write is TypedWrite.Committed) { project(write.rows.filter { it.string("status") != null }, "capture_handoffs"); project(write.rows.filter { it.string("disposition") != null }, "capture_items") }
    }

    // ---- retry ---------------------------------------------------------------------------------------------------

    suspend fun retryPreparation(captureItemId: String, fromGeneration: Long, operationId: String, expectedBinding: JsonObject? = null) {
        val channelId = verifiedChannel()
        val bindingRow = tables.read("inbox_bindings", bindingId) ?: throw PersonalInboxValidationException("inbox_binding_invalid")
        check(expectedBinding == null || expectedBinding == bindingRow) { "Inbox assignment changed" }
        val live = tables.read("capture_items", captureItemId)?.takeIf { it.string("deleted_at") == null && it.string("container_id") == channelId } ?: throw TowerError.Http(409, "capture_unavailable", null)
        val generation = flexibleLong(live["processing_generation"]) ?: -1L
        if (live.string("disposition") != "active" || live.string("active_selection_id") != null || live.string("active_handoff_id") != null || generation != fromGeneration) throw PersonalInboxValidationException("retry_not_needed")
        val assignment = flexibleLong(bindingRow["assignment_revision"])
        val current = tables.rows("capture_preparations").filter { it.string("capture_item_id") == captureItemId && flexibleLong(it["processing_generation"]) == generation && flexibleLong(it["assignment_revision"]) == assignment }
            .maxByOrNull { flexibleLong(it["row_version"]) ?: 0L }
        val leaseExpired = current?.string("lease_expires_at")?.let { runCatching { Instant.parse(it).isBefore(Instant.now()) }.getOrNull() } == true
        val retryable = current != null && (current.string("status") in setOf("failed", "expired") || (current.string("status") in setOf("claimed", "preparing") && leaseExpired))
        if (!retryable) throw PersonalInboxValidationException("retry_not_needed")
        val written = tables.write(TypedRowOp("capture_items", captureItemId, "update", live["row_version"]?.jsonPrimitive?.content ?: "1",
            jsonObjectOf("processing_generation" to (generation + 1).toString(), "active_proposal_id" to null)), "inbox-retry:$operationId")
        committed(written)?.let { project(it, "capture_items") }
        store.writer.completePersonalInboxOutbox(workspaceId, operationId)
    }

    // ---- sync and drain ------------------------------------------------------------------------------------------

    override suspend fun syncInbox(assignedCosNpub: String?, assignedCosDisplayName: String?, runtimeKind: String?, provisionIfMissing: Boolean, reconcileUnassigned: Boolean) {
        // Refresh always discovers the remote channel without creating or repairing it.
        val channelId = when (val remote = space.resolve()) {
            is TypedInboxSpaceState.Ready -> remote.channel.id
            is TypedInboxSpaceState.NeedsProvision -> return
            is TypedInboxSpaceState.Unsafe -> throw PersonalInboxValidationException("inbox_channel_unexpected_grants", remote.reason)
        }
        realChannelId = channelId
        for (table in listOf("inbox_bindings", "capture_items", "capture_preparations", "capture_proposals", "proposal_options", "capture_selections", "capture_handoffs")) {
            project(tables.rows(table).filter { it.string("container_id") == channelId }, table)
        }
        for (m in messages.messages(channelId)) store.writer.upsertPersonalInboxSourceMessage(workspaceId, m.id, m.body)
        store.writer.setState(channelStateKey(), channelId)
    }

    override suspend fun drainOutbox(assignedCosNpub: String?, assignedCosDisplayName: String?, runtimeKind: String?, includeFailed: Boolean, onlyCaptureItemId: String?): PersonalInboxEngine.Drain = drainLock(boundaryId).withLock {
        val pending = store.reader.retryablePersonalInboxOutbox(workspaceId = workspaceId, includeFailed = includeFailed, captureItemId = onlyCaptureItemId)
        if (pending.isEmpty()) return@withLock PersonalInboxEngine.Drain(0, 0, null)
        var flushed = 0; var lastError: String? = null
        for (item in pending) {
            // Leave stale and legacy operations untouched, including across reconnects.
            try {
                PersonalInboxProtocol.verifyRecipient(item.payloadJson, assignedCosNpub)
            } catch (e: Exception) {
                lastError = "Queued Inbox recipient needs review"
                continue
            }
            val ready = when (val state = space.resolve()) {
                is TypedInboxSpaceState.Ready -> state
                is TypedInboxSpaceState.Unsafe -> throw PersonalInboxValidationException("inbox_channel_unexpected_grants", state.reason)
                else -> throw PersonalInboxValidationException("inbox_channel_unverified")
            }
            val channel = ready.channel.id
            realChannelId = channel
            val row = tables.read("inbox_bindings", bindingId) ?: error("Inbox unavailable")
            val directory = members()
            check(row.string("container_id") == channel && row.string("owner_npub") == signerNpub &&
                row.string("owner_actor_id") == directory.single { it.npub == signerNpub }.actorId)
            val actor = assignedCosNpub?.let { n -> directory.single { it.npub == n && it.isAgent }.actorId }
            check(row.string("deleted_at") == null && row.string("assigned_cos_npub") == assignedCosNpub &&
                row.string("assigned_cos_actor_id") == actor && ready.cosActorId == actor) { "Inbox assignment changed" }
            verifyChoice(assignedCosNpub)
            project(listOf(row), "inbox_bindings")
            val verified = checkNotNull(store.reader.personalInboxBinding(keys))
            check(verified.assignedCosNpub == assignedCosNpub && verified.assignedCosActorId == actor)
            store.writer.updatePersonalInboxOutboxState(workspaceId, item.operationId, "submitting")
            try {
                when (item.kind) {
                    "capture" -> {
                        val payload = parseJsonObject(item.payloadJson.toByteArray(), "inbox capture outbox")
                        submitCapture(payload.string("raw_text") ?: throw PersonalInboxValidationException("invalid_outbox_capture_payload"), item.operationId, payload.string("captured_at") ?: item.createdAt, verified)
                        flushed++
                    }
                    "selection" -> {
                        val envelope = PersonalInboxProtocol.decodeSelectionOutboxPayload(item.payloadJson) ?: throw PersonalInboxValidationException("invalid_outbox_selection_payload")
                        executeOptionSelection(envelope.capture, envelope.proposal, envelope.option, item.operationId, row); flushed++
                    }
                    "retry" -> {
                        val payload = parseJsonObject(item.payloadJson.toByteArray(), "inbox retry outbox")
                        retryPreparation(payload.string("capture_item_id") ?: item.captureItemId, flexibleLong(payload["processing_generation"]) ?: item.processingGeneration, item.operationId, row); flushed++
                    }
                    else -> store.writer.updatePersonalInboxOutboxState(workspaceId, item.operationId, "failed", "unknown_outbox_kind", "Unsupported outbox kind: ${item.kind}")
                }
            } catch (e: CancellationException) { throw e
            } catch (e: PersonalInboxValidationException) {
                if (item.kind == "retry" && e.code == "retry_not_needed") {
                    runCatching { syncInbox(assignedCosNpub, assignedCosDisplayName, runtimeKind, false, false) }.onFailure { if (it is CancellationException) throw it }
                    store.writer.completePersonalInboxOutbox(workspaceId, item.operationId)
                } else { lastError = e.message ?: e.code; store.writer.updatePersonalInboxOutboxState(workspaceId, item.operationId, "failed", e.code, lastError) }
            } catch (e: TowerError.Http) {
                if (item.kind == "retry" && e.status == 409 && e.code == "row_conflict" || item.kind == "selection" && e.status == 409 && e.code == "capture_already_processed") {
                    runCatching { syncInbox(assignedCosNpub, assignedCosDisplayName, runtimeKind, false, false) }.onFailure { if (it is CancellationException) throw it }
                    store.writer.completePersonalInboxOutbox(workspaceId, item.operationId)
                } else {
                    val transient = e.status >= 500 || e.status == 408 || e.status == 429
                    lastError = e.message ?: "HTTP ${e.status} (${e.code ?: "error"})"
                    store.writer.updatePersonalInboxOutboxState(workspaceId, item.operationId, if (transient) "uncertain" else "failed", e.code ?: "http_${e.status}", lastError)
                    if (transient) break
                }
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
                store.writer.updatePersonalInboxOutboxState(workspaceId, item.operationId, "uncertain", e.javaClass.simpleName, "Saved locally; will retry automatically when connected.")
                break
            }
        }
        PersonalInboxEngine.Drain(flushed, store.reader.retryablePersonalInboxOutbox(workspaceId = workspaceId, includeFailed = includeFailed, captureItemId = onlyCaptureItemId).size, lastError)
    }

    private companion object {
        private val drains = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
        fun drainLock(key: String) = drains.getOrPut(key) { Mutex() }
    }
}
