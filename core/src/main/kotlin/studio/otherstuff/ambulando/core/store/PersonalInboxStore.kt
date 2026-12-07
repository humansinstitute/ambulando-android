package studio.otherstuff.ambulando.core.store

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import studio.otherstuff.ambulando.core.inbox.*
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.bool
import studio.otherstuff.ambulando.core.transport.flexibleLong
import studio.otherstuff.ambulando.core.transport.string
import java.time.Instant


private fun SqlRow.str(i: Int): String = text(i) ?: ""

val PERSONAL_INBOX_CORE_TABLES = setOf(
    "inbox_bindings",
    "capture_items",
    "capture_preparations",
    "capture_proposals",
    "proposal_options",
    "capture_selections",
    "capture_handoffs",
)

suspend fun StoreWriter.upsertPersonalInboxRow(workspaceId: String, table: String, row: JsonObject) = write {
    val id = row.string("id") ?: return@write
    val deleted = if (row.string("deleted_at") != null || row.string("record_state") == "deleted") 1 else 0
    val version = flexibleLong(row["row_version"]) ?: 1L
    val raw = canonical(row)
    when (table) {
        "inbox_bindings" -> db.run(
            """INSERT INTO personal_inbox_bindings(
                workspace_id, id, channel_id, owner_actor_id, owner_npub, inbox_scope_id,
                assigned_cos_actor_id, assigned_cos_npub, assigned_cos_display_name,
                assignment_revision, runtime_kind, skill_version, contract_version,
                provisioning_state, row_version, deleted, raw)
               VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
               ON CONFLICT(workspace_id, id) DO UPDATE SET
                channel_id=excluded.channel_id, inbox_scope_id=excluded.inbox_scope_id,
                assigned_cos_actor_id=excluded.assigned_cos_actor_id, assigned_cos_npub=excluded.assigned_cos_npub,
                assigned_cos_display_name=excluded.assigned_cos_display_name, assignment_revision=excluded.assignment_revision,
                runtime_kind=excluded.runtime_kind, skill_version=excluded.skill_version,
                contract_version=excluded.contract_version, provisioning_state=excluded.provisioning_state,
                row_version=excluded.row_version, deleted=excluded.deleted, raw=excluded.raw
               WHERE excluded.row_version >= personal_inbox_bindings.row_version""",
            workspaceId, id, row.string("container_id") ?: row.string("channel_id") ?: "",
            row.string("owner_actor_id") ?: "", row.string("owner_npub") ?: "", row.string("inbox_scope_id"),
            row.string("assigned_cos_actor_id"), row.string("assigned_cos_npub"), row.string("assigned_cos_display_name"),
            flexibleLong(row["assignment_revision"]) ?: 0L, row.string("runtime_kind"),
            row.string("skill_version") ?: PERSONAL_INBOX_SKILL_VERSION,
            (flexibleLong(row["contract_version"]) ?: 1L).toInt(),
            row.string("provisioning_state") ?: "active", version, deleted, raw,
        )
        "capture_items" -> db.run(
            """INSERT INTO personal_inbox_captures(
                workspace_id, id, channel_id, source_message_id, source_thread_id,
                source_row_version, captured_at, processing_generation, disposition,
                active_proposal_id, active_selection_id, active_handoff_id, processed_at,
                row_version, is_pending_local, deleted, raw)
               VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,0,?,?)
               ON CONFLICT(workspace_id, id) DO UPDATE SET
                channel_id=excluded.channel_id, source_message_id=excluded.source_message_id, source_thread_id=excluded.source_thread_id,
                source_row_version=excluded.source_row_version,
                processing_generation=excluded.processing_generation, disposition=excluded.disposition,
                active_proposal_id=excluded.active_proposal_id, active_selection_id=excluded.active_selection_id,
                active_handoff_id=excluded.active_handoff_id, processed_at=excluded.processed_at,
                row_version=excluded.row_version, is_pending_local=0, deleted=excluded.deleted, raw=excluded.raw
               WHERE excluded.row_version >= personal_inbox_captures.row_version""",
            workspaceId, id, row.string("container_id") ?: row.string("channel_id") ?: "",
            row.string("source_message_id") ?: "", row.string("source_thread_id") ?: "",
            flexibleLong(row["source_row_version"]) ?: 1L, row.string("captured_at") ?: StoreTime.now(),
            flexibleLong(row["processing_generation"]) ?: 1L, row.string("disposition") ?: "active",
            row.string("active_proposal_id"), row.string("active_selection_id"), row.string("active_handoff_id"),
            row.string("processed_at"), version, deleted, raw,
        )
        "capture_preparations" -> db.run(
            """INSERT INTO personal_inbox_preparations(
                workspace_id, id, capture_item_id, processing_generation, source_row_version,
                assignment_revision, created_by_actor_id, assigned_producer_actor_id, assigned_producer_npub,
                runtime_kind, status, attempt_operation_id, lease_expires_at, proposal_id,
                error_code, error_message, coverage_json, row_version, deleted, raw)
               VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
               ON CONFLICT(workspace_id, id) DO UPDATE SET
                source_row_version=excluded.source_row_version, status=excluded.status,
                attempt_operation_id=excluded.attempt_operation_id, lease_expires_at=excluded.lease_expires_at,
                proposal_id=excluded.proposal_id, error_code=excluded.error_code,
                error_message=excluded.error_message, coverage_json=excluded.coverage_json,
                row_version=excluded.row_version, deleted=excluded.deleted, raw=excluded.raw
               WHERE excluded.row_version >= personal_inbox_preparations.row_version""",
            workspaceId, id, row.string("capture_item_id") ?: "",
            flexibleLong(row["processing_generation"]) ?: 1L, flexibleLong(row["source_row_version"]) ?: 1L,
            flexibleLong(row["assignment_revision"]) ?: 0L, row.string("created_by_actor_id") ?: "",
            row.string("assigned_producer_actor_id") ?: "", row.string("assigned_producer_npub") ?: "",
            row.string("runtime_kind") ?: "autopilot", row.string("status") ?: "claimed",
            row.string("attempt_operation_id") ?: "", row.string("lease_expires_at") ?: "",
            row.string("proposal_id"), row.string("error_code"), row.string("error_message"),
            row.string("coverage_json") ?: "{}", version, deleted, raw,
        )
        "capture_proposals" -> db.run(
            """INSERT INTO personal_inbox_proposals(
                workspace_id, id, capture_item_id, processing_generation, source_message_id,
                source_row_version, assignment_revision, created_by_actor_id, preparing_actor_npub,
                contract_version, skill_version, interpretation, commentary_message_id,
                topics_evidence_json, coverage_gaps_json, content_sha256, deleted, raw)
               VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
               ON CONFLICT(workspace_id, id) DO UPDATE SET deleted=excluded.deleted, raw=excluded.raw""",
            workspaceId, id, row.string("capture_item_id") ?: "",
            flexibleLong(row["processing_generation"]) ?: 1L, row.string("source_message_id") ?: "",
            flexibleLong(row["source_row_version"]) ?: 1L, flexibleLong(row["assignment_revision"]) ?: 0L,
            row.string("created_by_actor_id") ?: "", row.string("preparing_actor_npub") ?: "",
            (flexibleLong(row["contract_version"]) ?: 1L).toInt(),
            row.string("skill_version") ?: PERSONAL_INBOX_SKILL_VERSION,
            row.string("interpretation") ?: "", row.string("commentary_message_id"),
            row.string("topics_evidence_json") ?: "[]", row.string("coverage_gaps_json") ?: "[]",
            row.string("content_sha256") ?: "", deleted, raw,
        )
        "proposal_options" -> db.run(
            """INSERT INTO personal_inbox_options(
                workspace_id, id, proposal_id, option_key, presentation_order,
                is_recommendation, is_chat_handoff, label, rationale, action_kind,
                payload_version, destination_scope_id, destination_channel_id, destination_thread_id,
                destination_label, prepared_body, prepared_mentions_json, action_payload_json,
                referenced_sources_json, preconditions_json, deleted, raw)
               VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
               ON CONFLICT(workspace_id, id) DO UPDATE SET deleted=excluded.deleted, raw=excluded.raw""",
            workspaceId, id, row.string("proposal_id") ?: "", row.string("option_key") ?: "",
            (flexibleLong(row["presentation_order"]) ?: 1L).toInt(),
            if (row.bool("is_recommendation") == true) 1 else 0,
            if (row.bool("is_chat_handoff") == true) 1 else 0,
            row.string("label") ?: "", row.string("rationale"), row.string("action_kind") ?: "",
            (flexibleLong(row["payload_version"]) ?: 1L).toInt(),
            row.string("destination_scope_id"), row.string("destination_channel_id"), row.string("destination_thread_id"),
            row.string("destination_label") ?: "", row.string("prepared_body") ?: "",
            row.string("prepared_mentions_json") ?: "[]", row.string("action_payload_json") ?: "{}",
            row.string("referenced_sources_json") ?: "[]", row.string("preconditions_json") ?: "{}",
            deleted, raw,
        )
        "capture_selections" -> db.run(
            """INSERT INTO personal_inbox_selections(
                workspace_id, id, capture_item_id, processing_generation, proposal_id,
                proposal_content_sha256, option_id, option_key, selection_kind, operation_id,
                destination_channel_id, destination_thread_id, destination_message_id,
                selected_outgoing_body, selected_mentions_json, signed_instruction_event_json,
                outgoing_body_sha256, signed_event_id, selected_at, deleted, raw)
               VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
               ON CONFLICT(workspace_id, id) DO UPDATE SET deleted=excluded.deleted, raw=excluded.raw""",
            workspaceId, id, row.string("capture_item_id") ?: "",
            flexibleLong(row["processing_generation"]) ?: 1L, row.string("proposal_id"),
            row.string("proposal_content_sha256"), row.string("option_id"), row.string("option_key") ?: "",
            row.string("selection_kind") ?: "proposal_option", row.string("operation_id") ?: "",
            row.string("destination_channel_id"), row.string("destination_thread_id"), row.string("destination_message_id"),
            row.string("selected_outgoing_body"), row.string("selected_mentions_json") ?: "[]",
            row.string("signed_instruction_event_json"), row.string("outgoing_body_sha256"),
            row.string("signed_event_id"), row.string("selected_at") ?: StoreTime.now(), deleted, raw,
        )
        "capture_handoffs" -> db.run(
            """INSERT INTO personal_inbox_handoffs(
                workspace_id, id, capture_item_id, selection_id, operation_id, action_kind,
                status, destination_scope_id, destination_channel_id, destination_thread_id,
                destination_message_id, destination_record_type, destination_record_id,
                destination_label, signed_event_id, error_code, error_message, completed_at,
                row_version, deleted, raw)
               VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
               ON CONFLICT(workspace_id, id) DO UPDATE SET
                status=excluded.status, destination_channel_id=excluded.destination_channel_id,
                destination_thread_id=excluded.destination_thread_id, destination_message_id=excluded.destination_message_id,
                destination_record_type=excluded.destination_record_type, destination_record_id=excluded.destination_record_id,
                destination_label=excluded.destination_label, signed_event_id=excluded.signed_event_id,
                error_code=excluded.error_code, error_message=excluded.error_message,
                completed_at=excluded.completed_at, row_version=excluded.row_version,
                deleted=excluded.deleted, raw=excluded.raw
               WHERE excluded.row_version >= personal_inbox_handoffs.row_version""",
            workspaceId, id, row.string("capture_item_id") ?: "", row.string("selection_id") ?: "",
            row.string("operation_id") ?: "", row.string("action_kind") ?: "",
            row.string("status") ?: "pending", row.string("destination_scope_id"),
            row.string("destination_channel_id"), row.string("destination_thread_id"),
            row.string("destination_message_id"), row.string("destination_record_type"),
            row.string("destination_record_id"), row.string("destination_label") ?: "",
            row.string("signed_event_id"), row.string("error_code"), row.string("error_message"),
            row.string("completed_at"), version, deleted, raw,
        )
    }
    emit(StoreTable.PERSONAL_INBOX, workspaceId)
}

/**
 * Durably saves an offline/online capture locally + enqueues its sync outbox item in ONE SQLite transaction.
 * Appears immediately at the bottom of the FIFO active stack and survives process death.
 */
suspend fun StoreWriter.enqueuePersonalInboxCapture(
    workspaceId: String,
    channelId: String,
    captureId: String,
    messageId: String,
    threadId: String,
    operationId: String,
    body: String,
    attachmentsJson: String,
    payloadJson: String,
    capturedAt: String = StoreTime.precise(),
) = write {
    db.run(
        """INSERT OR IGNORE INTO personal_inbox_captures(
            workspace_id, id, channel_id, source_message_id, source_thread_id,
            source_row_version, captured_at, processing_generation, disposition,
            row_version, local_body, local_attachments_json, is_pending_local, deleted, raw)
           VALUES(?,?,?,?,?,1,?,1,'active',0,?,?,1,0,'{}')""",
        workspaceId, captureId, channelId, messageId, threadId, capturedAt, body, attachmentsJson,
    )
    db.run(
        """INSERT OR IGNORE INTO personal_inbox_outbox(
            workspace_id, id, kind, capture_item_id, processing_generation, operation_id,
            payload_json, state, created_at, updated_at)
           VALUES(?,?,'capture',?,1,?,?,'queued',?,?)""",
        workspaceId, operationId, captureId, operationId, payloadJson, capturedAt, capturedAt,
    )
    emit(StoreTable.PERSONAL_INBOX, workspaceId)
}

/**
 * Durably fences a human selection locally before submission.
 * Returns false if a selection/outbox already exists for `(captureItemId, processingGeneration)`.
 */
suspend fun StoreWriter.enqueuePersonalInboxSelection(
    workspaceId: String,
    captureItemId: String,
    processingGeneration: Long,
    operationId: String,
    payloadJson: String,
    now: String = StoreTime.precise(),
): Boolean = write {
    val existingSel = db.first(
        "SELECT id FROM personal_inbox_selections WHERE workspace_id=? AND capture_item_id=? AND processing_generation=? AND deleted=0",
        workspaceId, captureItemId, processingGeneration,
    ) { it.text(0) }
    if (existingSel != null) return@write false
    val existingOutbox = db.first(
        "SELECT id FROM personal_inbox_outbox WHERE workspace_id=? AND kind='selection' AND capture_item_id=? AND processing_generation=? AND state IN ('queued','submitting','uncertain')",
        workspaceId, captureItemId, processingGeneration,
    ) { it.text(0) }
    if (existingOutbox != null) return@write false
    db.run(
        """INSERT OR IGNORE INTO personal_inbox_outbox(
            workspace_id, id, kind, capture_item_id, processing_generation, operation_id,
            payload_json, state, created_at, updated_at)
           VALUES(?,?,'selection',?,?,?,?,'queued',?,?)""",
        workspaceId, operationId, captureItemId, processingGeneration, operationId, payloadJson, now, now,
    )
    emit(StoreTable.PERSONAL_INBOX, workspaceId)
    true
}

/**
 * Durably records one owner request to prepare `(captureItemId, processingGeneration)` again after its preparation
 * failed or expired. Returns false, recording nothing, when this capture still has a local capture or selection
 * operation (those are reconciled with their own operation, never re-prepared), a selection exists for the
 * generation, or a re-preparation for it is already recorded.
 */
suspend fun StoreWriter.enqueuePersonalInboxRetry(
    workspaceId: String,
    captureItemId: String,
    processingGeneration: Long,
    operationId: String,
    payloadJson: String,
    now: String = StoreTime.precise(),
): Boolean = write {
    val pendingLocal = db.first(
        "SELECT id FROM personal_inbox_captures WHERE workspace_id=? AND id=? AND (is_pending_local=1 OR disposition<>'active')",
        workspaceId, captureItemId,
    ) { it.text(0) }
    if (pendingLocal != null) return@write false
    val blocking = db.first(
        """SELECT id FROM personal_inbox_outbox WHERE workspace_id=? AND capture_item_id=? AND (
             (kind IN ('capture','selection') AND state IN ('queued','submitting','uncertain','failed')) OR
             (kind='retry' AND processing_generation=? AND state IN ('queued','submitting','uncertain')))""",
        workspaceId, captureItemId, processingGeneration,
    ) { it.text(0) }
    if (blocking != null) return@write false
    val selected = db.first(
        "SELECT id FROM personal_inbox_selections WHERE workspace_id=? AND capture_item_id=? AND processing_generation=? AND deleted=0",
        workspaceId, captureItemId, processingGeneration,
    ) { it.text(0) }
    if (selected != null) return@write false
    db.run(
        """INSERT OR IGNORE INTO personal_inbox_outbox(
            workspace_id, id, kind, capture_item_id, processing_generation, operation_id,
            payload_json, state, created_at, updated_at)
           VALUES(?,?,'retry',?,?,?,?,'queued',?,?)""",
        workspaceId, operationId, captureItemId, processingGeneration, operationId, payloadJson, now, now,
    )
    emit(StoreTable.PERSONAL_INBOX, workspaceId)
    true
}

suspend fun StoreWriter.updatePersonalInboxOutboxState(
    workspaceId: String,
    operationId: String,
    state: String,
    errorCode: String? = null,
    errorMessage: String? = null,
) = write {
    db.run(
        "UPDATE personal_inbox_outbox SET state=?, error_code=?, error_message=?, updated_at=? WHERE workspace_id=? AND operation_id=?",
        state, errorCode, errorMessage, StoreTime.precise(), workspaceId, operationId,
    )
    emit(StoreTable.PERSONAL_INBOX, workspaceId)
}

suspend fun StoreWriter.upsertPersonalInboxSourceMessage(
    workspaceId: String,
    sourceMessageId: String,
    body: String,
) = write {
    db.run(
        "UPDATE personal_inbox_captures SET local_body=? WHERE workspace_id=? AND source_message_id=?",
        body, workspaceId, sourceMessageId,
    )
    emit(StoreTable.PERSONAL_INBOX, workspaceId)
}

suspend fun StoreWriter.completePersonalInboxOutbox(workspaceId: String, operationId: String) = write {
    db.run("DELETE FROM personal_inbox_outbox WHERE workspace_id=? AND operation_id=?", workspaceId, operationId)
    emit(StoreTable.PERSONAL_INBOX, workspaceId)
}

/** Only the viewer's canonical binding in its canonical channel; a readable foreign binding never becomes this Inbox. */
suspend fun StoreReader.personalInboxBinding(keys: PersonalInboxKeys): PersonalInboxBinding? = read {
    first(
        """SELECT id, workspace_id, channel_id, owner_actor_id, owner_npub, inbox_scope_id,
                  assigned_cos_actor_id, assigned_cos_npub, assigned_cos_display_name,
                  assignment_revision, runtime_kind, skill_version, contract_version,
                  provisioning_state, row_version
           FROM personal_inbox_bindings WHERE workspace_id=? AND id=? AND channel_id=? AND deleted=0""",
        keys.workspaceId, keys.bindingId, keys.channelId,
    ) { r ->
        PersonalInboxBinding(
            id = r.str(0), workspaceId = r.str(1), channelId = r.str(2),
            ownerActorId = r.str(3), ownerNpub = r.str(4), inboxScopeId = r.text(5),
            assignedCosActorId = r.text(6), assignedCosNpub = r.text(7),
            assignedCosDisplayName = r.text(8), assignmentRevision = r.long(9),
            runtimeKind = r.text(10), skillVersion = r.str(11),
            contractVersion = r.int(12), provisioningState = r.str(13), rowVersion = r.long(14),
        )
    }
}

suspend fun StoreReader.pendingPersonalInboxOutbox(workspaceId: String): List<PersonalInboxOutboxItem> =
    retryablePersonalInboxOutbox(workspaceId, includeFailed = false, captureItemId = null)

suspend fun StoreReader.retryablePersonalInboxOutbox(
    workspaceId: String,
    includeFailed: Boolean = false,
    captureItemId: String? = null,
): List<PersonalInboxOutboxItem> = read {
    val statesClause = if (includeFailed) "('queued','submitting','uncertain','failed')" else "('queued','submitting','uncertain')"
    val sql = buildString {
        append(
            """SELECT id, workspace_id, kind, capture_item_id, processing_generation, operation_id,
                      payload_json, state, error_code, error_message, created_at, updated_at
               FROM personal_inbox_outbox WHERE workspace_id=? AND state IN $statesClause""",
        )
        if (captureItemId != null) append(" AND capture_item_id=?")
        append(" ORDER BY created_at ASC, id ASC")
    }
    val params = if (captureItemId != null) arrayOf<Any?>(workspaceId, captureItemId) else arrayOf<Any?>(workspaceId)
    query(sql, *params) { r ->
        PersonalInboxOutboxItem(
            id = r.str(0), workspaceId = r.str(1), kind = r.str(2),
            captureItemId = r.str(3), processingGeneration = r.long(4), operationId = r.str(5),
            payloadJson = r.str(6), state = r.str(7), errorCode = r.text(8),
            errorMessage = r.text(9), createdAt = r.str(10), updatedAt = r.str(11),
        )
    }
}

private fun SqlConnection.loadOptionsForProposal(workspaceId: String, proposalId: String): List<PersonalInboxOption> = query(
    """SELECT id, proposal_id, option_key, presentation_order, is_recommendation, is_chat_handoff,
              label, rationale, action_kind, payload_version, destination_scope_id,
              destination_channel_id, destination_thread_id, destination_label, prepared_body,
              prepared_mentions_json, action_payload_json, referenced_sources_json, preconditions_json
       FROM personal_inbox_options WHERE workspace_id=? AND proposal_id=? AND deleted=0
       ORDER BY presentation_order ASC""",
    workspaceId, proposalId,
) { r ->
    PersonalInboxOption(
        id = r.str(0), proposalId = r.str(1), optionKey = r.str(2), presentationOrder = r.int(3),
        isRecommendation = r.int(4) != 0, isChatHandoff = r.int(5) != 0,
        label = r.str(6), rationale = r.text(7), actionKind = r.str(8),
        payloadVersion = r.int(9), destinationScopeId = r.text(10),
        destinationChannelId = r.text(11), destinationThreadId = r.text(12),
        destinationLabel = r.str(13), preparedBody = r.str(14),
        preparedMentions = PersonalInboxProtocol.parseMentionsJson(r.str(15)),
        actionPayloadJson = r.str(16), referencedSourcesJson = r.str(17), preconditionsJson = r.str(18),
    )
}

private fun SqlConnection.loadCards(
    keys: PersonalInboxKeys,
    disposition: String,
    memberNpubsByActorId: Map<String, String>,
    nowInstant: Instant,
): List<PersonalInboxCard> {
    val workspaceId = keys.workspaceId
    val binding = first(
        """SELECT id, workspace_id, channel_id, owner_actor_id, owner_npub, inbox_scope_id,
                  assigned_cos_actor_id, assigned_cos_npub, assigned_cos_display_name,
                  assignment_revision, runtime_kind, skill_version, contract_version,
                  provisioning_state, row_version
           FROM personal_inbox_bindings WHERE workspace_id=? AND id=? AND channel_id=? AND deleted=0""",
        keys.workspaceId, keys.bindingId, keys.channelId,
    ) { r ->
        PersonalInboxBinding(
            r.str(0), r.str(1), r.str(2), r.str(3), r.str(4), r.text(5),
            r.text(6), r.text(7), r.text(8), r.long(9),
            r.text(10), r.str(11), r.int(12), r.str(13), r.long(14),
        )
    }
    val captures = query(
        """SELECT id, workspace_id, channel_id, source_message_id, source_thread_id,
                  source_row_version, captured_at, processing_generation, disposition,
                  active_proposal_id, active_selection_id, active_handoff_id, processed_at,
                  row_version, local_body, local_attachments_json, is_pending_local
           FROM personal_inbox_captures WHERE workspace_id=? AND channel_id=? AND disposition=? AND deleted=0
           ORDER BY captured_at ASC, id ASC""",
        workspaceId, keys.channelId, disposition,
    ) { r ->
        PersonalInboxCapture(
            id = r.str(0), workspaceId = r.str(1), channelId = r.str(2),
            sourceMessageId = r.str(3), sourceThreadId = r.str(4), sourceRowVersion = r.long(5),
            capturedAt = r.str(6), processingGeneration = r.long(7), disposition = r.str(8),
            activeProposalId = r.text(9), activeSelectionId = r.text(10),
            activeHandoffId = r.text(11), processedAt = r.text(12),
            rowVersion = r.long(13), localBody = r.text(14),
            localAttachmentsJson = r.str(15), isPendingLocal = r.int(16) != 0,
        )
    }

    return captures.map { cap ->
        val canonicalMsgBody = first(
            "SELECT body FROM messages WHERE workspace_id=? AND id=? AND deleted=0",
            workspaceId, cap.sourceMessageId,
        ) { it.text(0) }
        val rawBody = canonicalMsgBody ?: cap.localBody.orEmpty()
        val displayBody = PersonalInboxProtocol.displayCaptureBody(rawBody, binding?.assignedCosNpub)
        val attachments = runCatching {
            TowerJson.parseToJsonElement(cap.localAttachmentsJson).jsonArray.mapNotNull { el ->
                (el as? JsonObject)?.let { o -> o.string("filename") ?: o.string("kind") }
                    ?: el.jsonPrimitive.content
            }
        }.getOrDefault(emptyList())

        val selectionOutbox = first(
            """SELECT state, error_message FROM personal_inbox_outbox
               WHERE workspace_id=? AND kind='selection' AND capture_item_id=? AND processing_generation=?
               ORDER BY updated_at DESC LIMIT 1""",
            workspaceId, cap.id, cap.processingGeneration,
        ) { it.str(0) to it.text(1) }

        val prep = query(
            """SELECT id, workspace_id, capture_item_id, processing_generation, source_row_version,
                      assignment_revision, created_by_actor_id, assigned_producer_actor_id, assigned_producer_npub,
                      runtime_kind, status, attempt_operation_id, lease_expires_at, proposal_id,
                      error_code, error_message, coverage_json, row_version
               FROM personal_inbox_preparations
               WHERE workspace_id=? AND capture_item_id=? AND processing_generation=? AND deleted=0
               ORDER BY row_version DESC""",
            workspaceId, cap.id, cap.processingGeneration,
        ) { r ->
            PersonalInboxPreparation(
                r.str(0), r.str(1), r.str(2), r.long(3), r.long(4), r.long(5),
                r.str(6), r.str(7), r.str(8), r.str(9), r.str(10), r.str(11),
                r.str(12), r.text(13), r.text(14), r.text(15),
                r.str(16), r.long(17),
            )
        }.firstOrNull { p ->
            binding?.assignedCosActorId != null &&
                p.createdByActorId == binding.assignedCosActorId &&
                p.assignmentRevision == binding.assignmentRevision
        }

        val candidateProposals = query(
            """SELECT id, workspace_id, capture_item_id, processing_generation, source_message_id,
                      source_row_version, assignment_revision, created_by_actor_id, preparing_actor_npub,
                      contract_version, skill_version, interpretation, commentary_message_id,
                      topics_evidence_json, coverage_gaps_json, content_sha256
               FROM personal_inbox_proposals
               WHERE workspace_id=? AND capture_item_id=? AND processing_generation=? AND deleted=0""",
            workspaceId, cap.id, cap.processingGeneration,
        ) { r ->
            val pid = r.str(0)
            PersonalInboxProposal(
                id = pid, workspaceId = r.str(1), captureItemId = r.str(2),
                processingGeneration = r.long(3), sourceMessageId = r.str(4),
                sourceRowVersion = r.long(5), assignmentRevision = r.long(6),
                createdByActorId = r.str(7), preparingActorNpub = r.str(8),
                contractVersion = r.int(9), skillVersion = r.str(10),
                interpretation = r.str(11), commentaryMessageId = r.text(12),
                topicsEvidenceJson = r.str(13), coverageGapsJson = r.str(14),
                contentSha256 = r.str(15), options = loadOptionsForProposal(workspaceId, pid),
            )
        }

        val trustedProposal = if (disposition == "processed") {
            cap.activeProposalId?.let { target -> candidateProposals.firstOrNull { it.id == target } }
                ?: candidateProposals.firstOrNull()
        } else {
            val preferred = prep?.proposalId?.let { target -> candidateProposals.firstOrNull { it.id == target } }
            val ordered = listOfNotNull(preferred) + candidateProposals.filter { it.id != preferred?.id }
            ordered.firstOrNull { PersonalInboxProtocol.isTrustedProposal(it, binding, cap, memberNpubsByActorId) }
        }

        val selection = first(
            """SELECT id, workspace_id, capture_item_id, processing_generation, proposal_id,
                      proposal_content_sha256, option_id, option_key, selection_kind, operation_id,
                      destination_channel_id, destination_thread_id, destination_message_id,
                      selected_outgoing_body, selected_mentions_json, signed_instruction_event_json,
                      outgoing_body_sha256, signed_event_id, selected_at
               FROM personal_inbox_selections
               WHERE workspace_id=? AND capture_item_id=? AND processing_generation=? AND deleted=0""",
            workspaceId, cap.id, cap.processingGeneration,
        ) { r ->
            PersonalInboxSelection(
                r.str(0), r.str(1), r.str(2), r.long(3), r.text(4), r.text(5),
                r.text(6), r.str(7), r.str(8), r.str(9), r.text(10),
                r.text(11), r.text(12), r.text(13), r.str(14),
                r.text(15), r.text(16), r.text(17), r.str(18),
            )
        }

        val handoff = first(
            """SELECT id, workspace_id, capture_item_id, selection_id, operation_id, action_kind,
                      status, destination_scope_id, destination_channel_id, destination_thread_id,
                      destination_message_id, destination_record_type, destination_record_id,
                      destination_label, signed_event_id, error_code, error_message, completed_at, row_version
               FROM personal_inbox_handoffs
               WHERE workspace_id=? AND capture_item_id=? AND deleted=0 ORDER BY row_version DESC LIMIT 1""",
            workspaceId, cap.id,
        ) { r ->
            PersonalInboxHandoff(
                r.str(0), r.str(1), r.str(2), r.str(3), r.str(4), r.str(5),
                r.str(6), r.text(7), r.text(8), r.text(9),
                r.text(10), r.text(11), r.text(12), r.str(13),
                r.text(14), r.text(15), r.text(16), r.text(17), r.long(18),
            )
        }

        val displayState = when {
            selectionOutbox != null && selectionOutbox.first in setOf("queued", "submitting", "uncertain") ->
                PreparationDisplayState.SUBMITTING
            selectionOutbox != null && selectionOutbox.first == "failed" ->
                PreparationDisplayState.FAILED
            trustedProposal != null -> PreparationDisplayState.READY
            binding == null || binding.assignedCosActorId == null -> PreparationDisplayState.UNASSIGNED
            prep == null -> PreparationDisplayState.AWAITING
            prep.status == "failed" -> PreparationDisplayState.FAILED
            prep.status == "expired" -> PreparationDisplayState.EXPIRED
            prep.status in setOf("claimed", "preparing") -> {
                val lease = StoreTime.parse(prep.leaseExpiresAt)
                if (lease != null && lease.isBefore(nowInstant)) PreparationDisplayState.EXPIRED
                else PreparationDisplayState.PREPARING
            }
            else -> PreparationDisplayState.AWAITING
        }

        val errorText = selectionOutbox?.second ?: prep?.errorMessage
        val gaps = runCatching {
            val rawGaps = trustedProposal?.coverageGapsJson ?: "[]"
            TowerJson.parseToJsonElement(rawGaps).jsonArray.mapNotNull { el ->
                (el as? JsonObject)?.let { o -> o.string("reason") ?: o.string("kind") }
                    ?: el.jsonPrimitive.content
            }
        }.getOrDefault(emptyList())

        PersonalInboxCard(
            capture = cap,
            sourceBody = displayBody,
            attachmentsSummary = attachments,
            preparationState = displayState,
            preparationError = errorText,
            proposal = trustedProposal,
            selection = selection,
            handoff = handoff,
            isPendingOffline = cap.isPendingLocal,
            coverageGaps = gaps,
        )
    }
}

suspend fun StoreReader.personalInboxActiveCards(
    keys: PersonalInboxKeys,
    memberNpubsByActorId: Map<String, String>,
    nowInstant: Instant = Instant.now(),
): List<PersonalInboxCard> = read {
    PersonalInboxProtocol.sortActiveCardsFifo(
        loadCards(keys, "active", memberNpubsByActorId, nowInstant),
    )
}

suspend fun StoreReader.personalInboxProcessedCards(
    keys: PersonalInboxKeys,
    memberNpubsByActorId: Map<String, String>,
    queryText: String = "",
    nowInstant: Instant = Instant.now(),
): List<PersonalInboxCard> = read {
    val all = loadCards(keys, "processed", memberNpubsByActorId, nowInstant)
        .sortedByDescending { it.capture.processedAt ?: it.capture.capturedAt }
    val needle = queryText.trim().lowercase()
    if (needle.isEmpty()) all else all.filter { card ->
        card.sourceBody.lowercase().contains(needle) ||
            (card.proposal?.interpretation?.lowercase()?.contains(needle) == true) ||
            (card.selection?.selectedOutgoingBody?.lowercase()?.contains(needle) == true) ||
            (card.handoff?.destinationLabel?.lowercase()?.contains(needle) == true) ||
            (card.selection?.optionKey?.lowercase()?.contains(needle) == true)
    }
}
