package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.inbox.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.sync.withLock

/**
 * Fresh-Core Personal Inbox coordinator built directly over [FreshCoreMessagingClient] and [LocalStore].
 *
 * - Preserves authoritative `Inbox > <canonical user npub>` parent containment (`parent_resource_id = inboxScopeId`,
 *   `inherit_permissions = []`) using the generic `app-member-private-child.v1` capability.
 * - Never creates a parallel database or second networking loop; writes project through [LocalStore] and freeze exact
 *   transaction bytes in [FreshCoreIntentStore] before dispatch.
 * - Human signs every capture and outgoing selection instruction directly (`kind 33358`); bots never sign as human.
 */
class FreshCorePersonalInboxEngine(
    private val messaging: FreshCoreMessagingClient,
    private val store: LocalStore,
    private val verifyChoice: suspend (String?) -> Unit = { error("Personal choice unavailable") },
) {
    val boundary = messaging.boundary

    private val enrollment = FreshCoreSqliteIntentStore(store)
    private val pendingKey = "agent-enrollment:pending"

    private suspend fun pendingReview(): JsonObject? = enrollment.load(boundary, pendingKey)?.let {
        parseJsonObject(it.toByteArray(), "pending enrollment")
    }?.takeIf { it.bool("completed") != true && it.string("channel_id") == keys.channelId }

    suspend fun disconnectExisting() {
        val pending = pendingReview()
        val row = rowOrNullOn404("inbox_bindings", keys.bindingId)
        if (row != null && row.string("deleted_at") == null && row.string("assigned_cos_npub") != null) {
            check(reassignChiefOfStaff(null, expectedBinding = row).assignedCosNpub == null)
        } else {
            // Enrollment may have committed channel access before creating a binding.
            if (messaging.graph().objects("resources")?.none { it.string("id") == keys.channelId } == true) return
            val (channel, grants) = requireOwnInbox(row, removing = true)
            val revision = channel.getValue("revision")
            if (grants.any { it.string("principal_id") != channel.string("owner_actor_id") }) {
                check(row == rowOrNullOn404("inbox_bindings", keys.bindingId))
                verifyChoice(null)
                messaging.transaction("inbox-disconnect:${keys.channelId}:$revision", jsonObjectOf("revision" to revision)) {
                    listOf(jsonObjectOf("kind" to "resource_grants", "resource_id" to keys.channelId,
                        "expected_revision" to revision, "grants" to emptyList<JsonObject>()))
                }
            }
            if (row != null) store.writer.upsertPersonalInboxRow(boundary.workspaceId, "inbox_bindings", row)
        }
        // A failed remote write must leave the review available for retry. Never retire a newer review.
        if (pending != null && pending.string("operation_id") != null &&
            pending.string("manager_actor") == messaging.authority().members.single { it.npub == boundary.signerNpub }.actorId) {
            verifyChoice(null)
            enrollment.compareAndSet(boundary, pendingKey, pending.toString(),
                jsonObjectOf("completed" to true, "superseded" to pending.string("operation_id")).toString())
        }
    }

    private val keys = PersonalInboxKeys.of(boundary.workspaceId, boundary.appNpub, boundary.signerNpub)

    private data class VerifiedChannel(val resource: JsonObject, val grants: List<JsonObject>)

    /**
     * Server-stamped proof that the canonical Inbox is the viewer's own private child before it is adopted, reassigned
     * or used for a signed selection: the channel resource is owned by this actor, parented by the shared Inbox scope and
     * inherits nothing; the binding was created by this actor in that channel. Row metadata such as owner_npub is never
     * authority on its own. Fails closed; queued local captures stay queued.
     */
    private suspend fun requireOwnInbox(bindingRow: JsonObject?, assigningCosNpub: String? = null, forSend: Boolean = false, removing: Boolean = false): VerifiedChannel {
        val members = messaging.authority().members
        val me = members.singleOrNull { it.npub == boundary.signerNpub }
            ?: throw TowerError.Http(403, "fresh_actor_unavailable", null)
        val scopeId = FreshCoreCanonicalIds.personalInboxScope(boundary.workspaceId, boundary.appNpub)
        val resources = messaging.graph().objects("resources").orEmpty()
        val channel = resources.singleOrNull { it.string("id") == keys.channelId }
            ?: throw PersonalInboxValidationException("inbox_channel_unverified")
        if (channel.string("owner_actor_id") != me.actorId) throw PersonalInboxValidationException("inbox_channel_foreign_owner")
        if (channel.string("parent_resource_id") != scopeId) throw PersonalInboxValidationException("inbox_channel_parent_mismatch")
        val inherited = channel["inherit_permissions"] as? JsonArray
            ?: throw PersonalInboxValidationException("inbox_channel_unverified")
        if (inherited.isNotEmpty()) throw PersonalInboxValidationException("inbox_channel_inherits_permissions")
        resources.singleOrNull { it.string("id") == scopeId }?.let { scope ->
            if (scope.string("parent_resource_id") != null || scope.bool("allow_member_private_children") != true) {
                throw PersonalInboxValidationException("inbox_scope_unexpected")
            }
        }
        if (bindingRow != null && (bindingRow.string("id") != keys.bindingId ||
            bindingRow.string("container_id") != keys.channelId ||
            bindingRow.string("created_by_actor_id") != me.actorId ||
            bindingRow.string("owner_actor_id") != me.actorId ||
            bindingRow.string("owner_npub") != boundary.signerNpub
        )) throw PersonalInboxValidationException("inbox_binding_foreign")
        val bound = bindingRow?.string("assigned_cos_actor_id")
        fun agent(npub: String?) = members.singleOrNull { it.npub == npub && it.kind == "agent" }?.actorId
        val grants = messaging.grants(keys.channelId)
        fun unexpected(): Nothing = throw PersonalInboxValidationException("inbox_channel_unexpected_grants")
        val cosActors = setOfNotNull(bound, agent(assigningCosNpub)).toMutableSet()
        if (removing || (bound != null && assigningCosNpub != null)) {
            val boundNpub = bindingRow?.string("assigned_cos_npub")
            if ((bound == null) != (boundNpub == null) || bound != agent(boundNpub)) unexpected()
            val extras = grants.filter { it.string("principal_id") !in setOf(me.actorId, bound) }
            if (extras.isNotEmpty()) {
                val review = pendingReview() ?: unexpected()
                val resource = review.obj("channel_resource") ?: unexpected()
                val replacement = agent(review.string("bot_npub")) ?: unexpected()
                // Enrollment replaces the reviewed grant list once, preserving every other principal.
                val before = review.objects("channel_grants") ?: unexpected()
                fun permissions(rows: List<JsonObject>) = rows.map { row ->
                    listOf("principal_type", "principal_id", "read", "write", "manage").map { row[it] }
                }.sortedBy { it[1].toString() }
                if ((!removing && review.string("bot_npub") != assigningCosNpub) ||
                    permissions(before.filterNot { it.string("principal_id") == replacement }) !=
                        permissions(grants.filterNot { it.string("principal_id") == replacement }) ||
                    review.string("operation_id").isNullOrBlank() || review.string("manager_actor") != me.actorId ||
                    review.bool("source_write") != true || resource.string("id") != keys.channelId ||
                    resource.string("owner_actor_id") != me.actorId || resource.string("parent_resource_id") != scopeId ||
                    flexibleLong(channel["revision"]) != (flexibleLong(resource["revision"]) ?: unexpected()) + 1 ||
                    extras.singleOrNull()?.string("principal_id") != replacement) unexpected()
                if (!removing) verifyChoice(assigningCosNpub)
                cosActors += replacement
            }
        }
        if (forSend && cosActors.isNotEmpty() && grants.none {
                it.string("principal_id") in cosActors && it.bool("read") == true && it.bool("write") == true
            }) throw PersonalInboxValidationException("inbox_channel_unverified")
        if (grants.distinctBy { it.string("principal_id") }.size != grants.size || grants.any { grant ->
            val actor = grant.string("principal_id")
            grant.string("principal_type") != "actor" || (actor != me.actorId &&
                (actor !in cosActors || grant["read"] != JsonPrimitive(true) ||
                    grant["write"] != JsonPrimitive(true) || grant["manage"] != JsonPrimitive(false)))
        }) unexpected()
        return VerifiedChannel(channel, grants)
    }

    private fun stable(kind: String, key: String): String =
        UUID.nameUUIDFromBytes("${boundary.id}|personal-inbox|$kind|$key".toByteArray(Charsets.UTF_8)).toString()

    private suspend fun rowOrNullOn404(table: String, id: String): JsonObject? = try {
        messaging.row(table, id)
    } catch (e: TowerError.Http) {
        if (e.status == 404) null else throw e
    }

    /**
     * Provisions the shared workspace Inbox scope (`allow_member_private_children = true`, workspace read grant).
     * Called once by workspace owner/manager; idempotent via deterministic scope ID and frozen intent key.
     */
    suspend fun provisionSharedInboxScope(): String {
        val scopeId = FreshCoreCanonicalIds.personalInboxScope(boundary.workspaceId, boundary.appNpub)
        val existing = rowOrNullOn404("scopes", scopeId)
        if (existing != null && existing.string("deleted_at") == null) return scopeId
        val result = messaging.transaction("inbox-scope:$scopeId", jsonObjectOf("scope_id" to scopeId)) {
            listOf(
                jsonObjectOf(
                    "kind" to "resource_create",
                    "resource_id" to scopeId,
                    "parent_resource_id" to null,
                    "inherit_permissions" to emptyList<String>(),
                    "allow_member_private_children" to true,
                ),
                messaging.rowOperation(
                    "scopes",
                    scopeId,
                    jsonObjectOf(
                        "name" to "Inbox",
                        "kind" to "custom",
                        "description" to "Personal capture Inbox scope",
                        "metadata_json" to jsonObjectOf(
                            "system_key" to "ambulando.inbox.scope",
                            "personal_inbox" to jsonObjectOf("schema_version" to 1, "kind" to "scope"),
                        ).toString(),
                    ),
                    scopeId,
                ),
                jsonObjectOf(
                    "kind" to "resource_grants",
                    "resource_id" to scopeId,
                    "expected_revision" to "1",
                    "grants" to listOf(
                        jsonObjectOf(
                            "principal_type" to "workspace",
                            "principal_id" to boundary.workspaceId,
                            "read" to true,
                            "write" to false,
                            "manage" to false,
                        ),
                    ),
                ),
            )
        }
        projectTransactionRows(result)
        return scopeId
    }

    /**
     * Provisions the viewer's private `Inbox > <canonical user npub>` child channel under the shared Inbox scope
     * with `inherit_permissions = []`, explicit contributor-only grant for the assigned CoS (no manage), and `inbox_bindings`.
     */
    suspend fun provisionPersonalInbox(
        assignedCosNpub: String? = null,
        assignedCosDisplayName: String? = null,
        runtimeKind: String? = null,
    ): PersonalInboxBinding {
        val directory = messaging.authority().members
        val me = directory.singleOrNull { it.npub == boundary.signerNpub }
            ?: throw TowerError.Http(403, "fresh_actor_unavailable", null)
        val cos = assignedCosNpub?.let { npub ->
            directory.singleOrNull { it.npub == npub && it.kind == "agent" }
                ?: throw TowerError.Http(422, "fresh_cos_unavailable", null)
        }
        val scopeId = FreshCoreCanonicalIds.personalInboxScope(boundary.workspaceId, boundary.appNpub)
        val channelId = FreshCoreCanonicalIds.personalInboxChannel(boundary.workspaceId, boundary.appNpub, boundary.signerNpub)
        val bindingId = FreshCoreCanonicalIds.personalInboxBinding(boundary.workspaceId, boundary.appNpub, boundary.signerNpub)

        val existingBinding = rowOrNullOn404("inbox_bindings", bindingId)
        if (existingBinding != null && existingBinding.string("deleted_at") == null) {
            requireOwnInbox(existingBinding)
            store.writer.upsertPersonalInboxRow(boundary.workspaceId, "inbox_bindings", existingBinding)
            return store.reader.personalInboxBinding(keys)!!
        }

        val result = messaging.transaction(
            "inbox-channel:$channelId",
            jsonObjectOf("scope_id" to scopeId, "channel_id" to channelId, "cos_npub" to assignedCosNpub),
        ) {
            val ops = mutableListOf<JsonObject>()
            ops += jsonObjectOf(
                "kind" to "resource_create",
                "resource_id" to channelId,
                "parent_resource_id" to scopeId,
                "inherit_permissions" to emptyList<String>(),
            )
            ops += messaging.rowOperation(
                "channels",
                channelId,
                jsonObjectOf(
                    "name" to boundary.signerNpub,
                    "kind" to "system",
                    "description" to "Personal Inbox",
                    "metadata_json" to jsonObjectOf(
                        "system_key" to "ambulando.inbox.channel",
                        "personal_inbox" to jsonObjectOf(
                            "schema_version" to 1,
                            "kind" to "channel",
                            "owner_npub" to boundary.signerNpub,
                            "inbox_scope_id" to scopeId,
                        ),
                    ).toString(),
                ),
                channelId,
            )
            if (cos != null) {
                ops += jsonObjectOf(
                    "kind" to "resource_grants",
                    "resource_id" to channelId,
                    "expected_revision" to "1",
                    "grants" to listOf(
                        jsonObjectOf(
                            "principal_type" to "actor",
                            "principal_id" to cos.actorId,
                            "read" to true,
                            "write" to true,
                            "manage" to false,
                        ),
                    ),
                )
            }
            ops += messaging.rowOperation(
                "inbox_bindings",
                bindingId,
                jsonObjectOf(
                    "owner_actor_id" to me.actorId,
                    "owner_npub" to boundary.signerNpub,
                    "inbox_scope_id" to scopeId,
                    "assigned_cos_actor_id" to cos?.actorId,
                    "assigned_cos_npub" to cos?.npub,
                    "assigned_cos_display_name" to (assignedCosDisplayName ?: cos?.npub),
                    "assignment_revision" to if (cos != null) "1" else "0",
                    "runtime_kind" to if (cos != null) runtimeKind else null,
                    "contract_version" to PERSONAL_INBOX_CONTRACT_VERSION,
                    "skill_version" to PERSONAL_INBOX_SKILL_VERSION,
                    // Manifest states only; an assigned CoS without a runtime is derived from runtime_kind == null.
                    "provisioning_state" to if (cos == null) "unassigned" else "active",
                ),
                channelId,
            )
            ops
        }
        projectTransactionRows(result)
        return store.reader.personalInboxBinding(keys)
            ?: throw TowerError.Malformed("personal inbox binding missing after provision")
    }

    /**
     * Atomically revokes the previous CoS's channel grant, grants the new CoS `read+write` (no `manage`),
     * and bumps `inbox_bindings.assignment_revision` to fence out any stale workers.
     */
    suspend fun reassignChiefOfStaff(
        newCosNpub: String?,
        newCosDisplayName: String? = null,
        runtimeKind: String? = null,
        expectedBinding: JsonObject? = null,
    ): PersonalInboxBinding {
        val bindingId = FreshCoreCanonicalIds.personalInboxBinding(boundary.workspaceId, boundary.appNpub, boundary.signerNpub)
        val channelId = FreshCoreCanonicalIds.personalInboxChannel(boundary.workspaceId, boundary.appNpub, boundary.signerNpub)
        val currentBinding = messaging.row("inbox_bindings", bindingId)
        check(expectedBinding == null || expectedBinding == currentBinding) { "Inbox assignment changed" }
        val removing = expectedBinding != null && newCosNpub == null
        val channelRes = requireOwnInbox(currentBinding, assigningCosNpub = newCosNpub, removing = removing).resource
        val currentVersion = currentBinding["row_version"]?.jsonPrimitive?.content ?: "1"
        val nextAssignmentRev = ((flexibleLong(currentBinding["assignment_revision"]) ?: 0L) + 1L).toString()
        val resourceRev = channelRes.getValue("revision").jsonPrimitive.content
        val newCos = newCosNpub?.let { npub ->
            messaging.authority().members.singleOrNull { it.npub == npub && it.kind == "agent" }
                ?: throw TowerError.Http(422, "fresh_cos_unavailable", null)
        }
        if (removing) verifyChoice(null)
        val result = messaging.transaction(
            "inbox-reassign:$bindingId:$nextAssignmentRev:$resourceRev:${newCos?.actorId ?: "remove"}",
            jsonObjectOf("binding_id" to bindingId, "assignment_revision" to nextAssignmentRev, "cos_npub" to newCosNpub),
        ) {
            listOf(
                jsonObjectOf(
                    "kind" to "resource_grants",
                    "resource_id" to channelId,
                    "expected_revision" to resourceRev,
                    "grants" to if (newCos == null) emptyList<JsonObject>() else listOf(
                        jsonObjectOf(
                            "principal_type" to "actor",
                            "principal_id" to newCos.actorId,
                            "read" to true,
                            "write" to true,
                            "manage" to false,
                        ),
                    ),
                ),
                messaging.rowOperation(
                    "inbox_bindings",
                    bindingId,
                    jsonObjectOf(
                        "assigned_cos_actor_id" to newCos?.actorId,
                        "assigned_cos_npub" to newCos?.npub,
                        "assigned_cos_display_name" to newCosDisplayName,
                        "assignment_revision" to nextAssignmentRev,
                        "runtime_kind" to if (newCos != null) runtimeKind else null,
                        "provisioning_state" to if (newCos == null) "unassigned" else "active",
                    ),
                    null,
                    currentVersion,
                ),
            )
        }
        projectTransactionRows(result)
        return store.reader.personalInboxBinding(keys)!!
    }

    /**
     * Submits a human-signed root capture message + structured CoS mention + `capture_items` row in ONE atomic transaction.
     */
    suspend fun submitCapture(
        rawText: String,
        operationId: String,
        attachments: List<JsonObject> = emptyList(),
        capturedAt: String = Instant.now().toString(),
        verified: PersonalInboxBinding? = null,
    ): JsonObject {
        val channelId = FreshCoreCanonicalIds.personalInboxChannel(boundary.workspaceId, boundary.appNpub, boundary.signerNpub)
        val binding = verified ?: store.reader.personalInboxBinding(keys)
        val (body, mentions) = PersonalInboxProtocol.buildCaptureMessagePayload(
            rawText,
            binding?.assignedCosNpub,
            binding?.assignedCosDisplayName,
        )
        val captureId = stable("capture-item", operationId)
        val messageId = stable("capture-message", operationId)
        val threadId = stable("capture-thread", operationId)
        val directory = messaging.authority().members

        val result = messaging.transaction(
            "inbox-capture:$operationId",
            jsonObjectOf("operation_id" to operationId, "body_sha256" to Sha256Hex.of(body)),
        ) {
            val event = signKind33358(messageId, channelId, threadId, body)
            val ops = mutableListOf<JsonObject>()
            ops += messaging.rowOperation(
                "threads",
                threadId,
                jsonObjectOf(
                    "source_message_id" to messageId,
                    "metadata_json" to jsonObjectOf(
                        "agent_direct_recipient_npub" to binding?.assignedCosNpub,
                        "personal_inbox_capture_id" to captureId,
                    ).toString(),
                ),
                channelId,
            )
            ops += messaging.rowOperation(
                "messages",
                messageId,
                jsonObjectOf(
                    "thread_id" to threadId,
                    "thread_source_message_id" to messageId,
                    "body" to body,
                    "client_request_id" to operationId,
                    "instruction_event_json" to event.toJson(),
                    "metadata_json" to jsonObjectOf(
                        "mentions" to mentions.map { jsonObjectOf("type" to it.type, "npub" to it.npub, "label" to it.label) },
                        "attachments" to attachments,
                    ).toString(),
                ),
                channelId,
            )
            ops += signatureOp(messageId, channelId, threadId, event, 1L)
            for (mention in mentions) {
                val target = directory.singleOrNull { it.npub == mention.npub }
                    ?: throw TowerError.Http(422, "fresh_mention_recipient_unavailable", null)
                ops += messaging.rowOperation(
                    "message_mentions",
                    stable("capture-mention", "${event.id}:${mention.type}:${target.npub}"),
                    jsonObjectOf(
                        "message_id" to messageId,
                        "mentioned_actor_id" to target.actorId,
                        "mentioned_npub" to target.npub,
                        "mention_kind" to mention.type,
                        "label" to mention.label,
                        "metadata_json" to jsonObjectOf(
                            "source_event_id" to event.id,
                            "source_row_version" to "1",
                            "body_sha256" to Sha256Hex.of(body),
                            "source_author_npub" to boundary.signerNpub,
                        ).toString(),
                    ),
                    channelId,
                )
            }
            ops += messaging.rowOperation(
                "capture_items",
                captureId,
                jsonObjectOf(
                    "source_message_id" to messageId,
                    "source_thread_id" to threadId,
                    "source_row_version" to "1",
                    "captured_at" to capturedAt,
                    "processing_generation" to "1",
                    "disposition" to "active",
                ),
                channelId,
            )
            ops
        }
        projectTransactionRows(result)
        store.writer.completePersonalInboxOutbox(boundary.workspaceId, operationId)
        return result
    }

    /**
     * Executes a human-selected proposal option or direct CoS DM chat handoff in ONE atomic cross-resource transaction:
     * 1. Rejects unsupported `payload_version` or `action_kind` explicitly BEFORE signing.
     * 2. Revalidates LIVE server state before signing: current `inbox_bindings` CoS actor & `assignment_revision`,
     *    live `capture_items` disposition & `processing_generation`, live source `messages` row version, and (when a
     *    proposal is referenced) live server `capture_proposals` creator/digest and all live `proposal_options`.
     *    No-proposal execution is strictly bound to direct CoS DM chat handoff (`chat_cos_dm`) or `archive_capture`.
     * 3. Checks canonical CoS DM existence via exact HTTP 404 only (403/5xx/network errors propagate cleanly).
     * 4. Human-signs the exact outgoing kind-33358 message (never bot-signed).
     * 5. Atomically inserts `capture_selections` (UNIQUE per `(capture_item_id, processing_generation)`, storing full
     *    exact outgoing body, structured mentions, and signed event), creates destination thread/message/mentions/signature
     *    (including canonical CoS DM creation if needed), inserts `capture_handoffs(status="confirmed")`, and CAS-updates
     *    `capture_items(disposition="processed")`.
     * 6. Two-device concurrent selection conflicts cleanly at Postgres; timeout replay reuses frozen `client_mutation_id`.
     */
    suspend fun executeOptionSelection(
        capture: PersonalInboxCapture,
        proposal: PersonalInboxProposal?,
        option: PersonalInboxOption,
        operationId: String,
        expectedBinding: JsonObject? = null,
    ): JsonObject {
        if (!option.isSupportedPayload) {
            throw PersonalInboxValidationException(
                if (option.payloadVersion != 1) "unsupported_payload_version" else "unsupported_action_kind",
                "Unsupported action payload (${option.actionKind} v${option.payloadVersion})",
            )
        }
        val inboxChannelId = FreshCoreCanonicalIds.personalInboxChannel(boundary.workspaceId, boundary.appNpub, boundary.signerNpub)
        if (capture.channelId != inboxChannelId) {
            throw PersonalInboxValidationException("capture_channel_mismatch")
        }
        val bindingId = FreshCoreCanonicalIds.personalInboxBinding(boundary.workspaceId, boundary.appNpub, boundary.signerNpub)
        val selectionId = stable("selection", operationId)
        val handoffId = stable("handoff", operationId)
        val nowIso = Instant.now().toString()

        // Fingerprint binds the exact operation/capture/proposal/option so frozen timeout retries replay idempotently
        // while first-time execution revalidates ALL live server state inside `ops()` BEFORE signing kind-33358.
        val result = messaging.transaction(
            "inbox-select:$operationId",
            jsonObjectOf(
                "operation_id" to operationId,
                "capture_item_id" to capture.id,
                "processing_generation" to capture.processingGeneration.toString(),
                "proposal_id" to proposal?.id,
                "proposal_content_sha256" to proposal?.contentSha256,
                "option_id" to option.id,
                "option_key" to option.optionKey,
                "body_sha256" to Sha256Hex.of(option.preparedBody),
            ),
        ) {
            val directory = messaging.authority().members
            val memberNpubsByActorId = directory.associate { it.actorId to it.npub }

            // Live server revalidation BEFORE any kind-33358 signing or transaction write
            val liveBindingRow = messaging.row("inbox_bindings", bindingId)
            requireOwnInbox(liveBindingRow)
            if (liveBindingRow.string("deleted_at") != null ||
                liveBindingRow.string("container_id") != inboxChannelId ||
                liveBindingRow.string("owner_npub") != boundary.signerNpub
            ) {
                throw PersonalInboxValidationException("inbox_binding_invalid")
            }
            check(expectedBinding == null || expectedBinding == liveBindingRow) { "Inbox assignment changed" }
            val liveBinding = PersonalInboxBinding(
                id = bindingId,
                workspaceId = boundary.workspaceId,
                channelId = inboxChannelId,
                ownerActorId = liveBindingRow.string("owner_actor_id") ?: throw PersonalInboxValidationException("inbox_binding_invalid"),
                ownerNpub = boundary.signerNpub,
                inboxScopeId = liveBindingRow.string("inbox_scope_id"),
                assignedCosActorId = liveBindingRow.string("assigned_cos_actor_id"),
                assignedCosNpub = liveBindingRow.string("assigned_cos_npub"),
                assignedCosDisplayName = liveBindingRow.string("assigned_cos_display_name"),
                assignmentRevision = flexibleLong(liveBindingRow["assignment_revision"]) ?: 0L,
                runtimeKind = liveBindingRow.string("runtime_kind"),
                skillVersion = liveBindingRow.string("skill_version") ?: PERSONAL_INBOX_SKILL_VERSION,
                contractVersion = liveBindingRow["contract_version"]?.jsonPrimitive?.intOrNull ?: PERSONAL_INBOX_CONTRACT_VERSION,
                provisioningState = liveBindingRow.string("provisioning_state") ?: "active",
                rowVersion = flexibleLong(liveBindingRow["row_version"]) ?: 1L,
            )

            val liveCaptureRow = messaging.row("capture_items", capture.id)
            if (liveCaptureRow.string("deleted_at") != null || liveCaptureRow.string("container_id") != inboxChannelId) {
                throw TowerError.Http(409, "capture_unavailable", null)
            }
            if (liveCaptureRow.string("disposition") != "active" ||
                (flexibleLong(liveCaptureRow["processing_generation"]) ?: -1L) != capture.processingGeneration
            ) {
                throw TowerError.Http(409, "capture_already_processed", null)
            }
            val liveSourceMessageId = liveCaptureRow.string("source_message_id")
                ?: throw PersonalInboxValidationException("capture_source_missing")
            if (liveSourceMessageId != capture.sourceMessageId) {
                throw PersonalInboxValidationException("capture_source_mismatch")
            }
            val liveSourceRowVersion = flexibleLong(liveCaptureRow["source_row_version"])
                ?: throw PersonalInboxValidationException("capture_source_version_missing")
            val liveSourceMessage = messaging.row("messages", liveSourceMessageId)
            if (liveSourceMessage.string("deleted_at") != null || liveSourceMessage.string("container_id") != inboxChannelId) {
                throw TowerError.Http(409, "capture_source_unavailable", null)
            }
            val currentMessageRowVersion = flexibleLong(liveSourceMessage["row_version"]) ?: -1L
            if (currentMessageRowVersion != liveSourceRowVersion) {
                throw TowerError.Http(409, "capture_source_edited_stale", null)
            }
            val liveCapture = capture.copy(
                sourceRowVersion = liveSourceRowVersion,
                rowVersion = flexibleLong(liveCaptureRow["row_version"]) ?: capture.rowVersion,
            )
            val captureVersion = liveCaptureRow["row_version"]?.jsonPrimitive?.content ?: "1"

            val verifiedProposal: PersonalInboxProposal?
            val verifiedOption: PersonalInboxOption
            if (proposal == null) {
                // Direct no-proposal execution is strictly restricted to direct CoS DM chat handoff or archive
                val allowedDirectChat = option.actionKind == "send_cos_dm_thread" &&
                    option.optionKey == "chat_cos_dm" &&
                    option.isChatHandoff
                val allowedArchive = option.actionKind == "archive_capture" && option.optionKey == "archive_capture"
                if (!allowedDirectChat && !allowedArchive) {
                    throw PersonalInboxValidationException(
                        "proposal_required_for_option",
                        "Only direct CoS DM chat handoff or archive may execute without a live verified proposal",
                    )
                }
                if (allowedDirectChat) {
                    val liveCosNpub = liveBinding.assignedCosNpub
                        ?: throw TowerError.Http(422, "inbox_cos_unassigned", null)
                    if (option.preparedBody.isBlank()) {
                        throw PersonalInboxValidationException("invalid_prepared_body")
                    }
                    val parsedMentions = PersonalInboxProtocol.parseAndValidateMentions(
                        option.preparedBody,
                        option.preparedMentions.map { jsonObjectOf("type" to it.type, "npub" to it.npub, "label" to it.label) },
                    )
                    if (parsedMentions.none { it.type == "agent" && it.npub == liveCosNpub }) {
                        throw PersonalInboxValidationException("direct_chat_cos_mention_required")
                    }
                }
                verifiedProposal = null
                verifiedOption = option
            } else {
                val liveProposalRow = messaging.row("capture_proposals", proposal.id)
                if (liveProposalRow.string("deleted_at") != null || liveProposalRow.string("container_id") != inboxChannelId) {
                    throw PersonalInboxValidationException("proposal_unavailable")
                }
                val liveOptionRows = messaging.rows("proposal_options", "proposal_id", proposal.id)
                    .filter { it.string("deleted_at") == null }
                if (liveOptionRows.isEmpty()) {
                    throw PersonalInboxValidationException("proposal_options_missing")
                }
                val liveCreatorId = liveProposalRow.string("created_by_actor_id")
                    ?: throw PersonalInboxValidationException("proposal_creator_missing")
                if (liveOptionRows.any { it.string("container_id") != inboxChannelId || it.string("created_by_actor_id") != liveCreatorId }) {
                    throw PersonalInboxValidationException("proposal_option_creator_mismatch")
                }
                val liveOptions = liveOptionRows.map { row ->
                    val rawMentions = runCatching {
                        TowerJson.parseToJsonElement(row.string("prepared_mentions_json") ?: "[]").jsonArray.mapNotNull { it as? JsonObject }
                    }.getOrElse { throw PersonalInboxValidationException("invalid_proposal_mentions") }
                    val preparedBody = row.string("prepared_body") ?: throw PersonalInboxValidationException("invalid_prepared_body")
                    val parsedMentions = PersonalInboxProtocol.parseAndValidateMentions(preparedBody, rawMentions)
                    PersonalInboxOption(
                        id = row.string("id") ?: throw PersonalInboxValidationException("invalid_option_id"),
                        proposalId = proposal.id,
                        optionKey = row.string("option_key") ?: throw PersonalInboxValidationException("invalid_option_key"),
                        presentationOrder = row["presentation_order"]?.jsonPrimitive?.intOrNull
                            ?: throw PersonalInboxValidationException("invalid_presentation_order"),
                        isRecommendation = row.bool("is_recommendation") == true,
                        isChatHandoff = row.bool("is_chat_handoff") == true,
                        label = row.string("label") ?: throw PersonalInboxValidationException("invalid_option_label"),
                        rationale = row.string("rationale"),
                        actionKind = row.string("action_kind") ?: throw PersonalInboxValidationException("unsupported_action_kind"),
                        payloadVersion = row["payload_version"]?.jsonPrimitive?.intOrNull ?: 1,
                        destinationScopeId = row.string("destination_scope_id"),
                        destinationChannelId = row.string("destination_channel_id"),
                        destinationThreadId = row.string("destination_thread_id"),
                        destinationLabel = row.string("destination_label") ?: "",
                        preparedBody = preparedBody,
                        preparedMentions = parsedMentions,
                        actionPayloadJson = row.string("action_payload_json") ?: "{}",
                        referencedSourcesJson = row.string("referenced_sources_json") ?: "[]",
                        preconditionsJson = row.string("preconditions_json") ?: "{}",
                    )
                }.sortedBy { it.presentationOrder }

                val liveProposal = PersonalInboxProposal(
                    id = proposal.id,
                    workspaceId = boundary.workspaceId,
                    captureItemId = liveProposalRow.string("capture_item_id") ?: "",
                    processingGeneration = flexibleLong(liveProposalRow["processing_generation"]) ?: -1L,
                    sourceMessageId = liveProposalRow.string("source_message_id") ?: "",
                    sourceRowVersion = flexibleLong(liveProposalRow["source_row_version"]) ?: -1L,
                    assignmentRevision = flexibleLong(liveProposalRow["assignment_revision"]) ?: -1L,
                    createdByActorId = liveCreatorId,
                    preparingActorNpub = liveProposalRow.string("preparing_actor_npub") ?: "",
                    contractVersion = liveProposalRow["contract_version"]?.jsonPrimitive?.intOrNull ?: 0,
                    skillVersion = liveProposalRow.string("skill_version") ?: "",
                    interpretation = liveProposalRow.string("interpretation") ?: "",
                    commentaryMessageId = liveProposalRow.string("commentary_message_id"),
                    topicsEvidenceJson = liveProposalRow.string("topics_evidence_json") ?: "[]",
                    coverageGapsJson = liveProposalRow.string("coverage_gaps_json") ?: "[]",
                    contentSha256 = liveProposalRow.string("content_sha256") ?: "",
                    options = liveOptions,
                )
                if (liveProposal.captureItemId != liveCapture.id ||
                    liveProposal.sourceMessageId != liveCapture.sourceMessageId ||
                    liveProposal.contentSha256 != proposal.contentSha256 ||
                    !PersonalInboxProtocol.isTrustedProposal(liveProposal, liveBinding, liveCapture, memberNpubsByActorId)
                ) {
                    throw PersonalInboxValidationException("proposal_untrusted_or_stale")
                }
                val matchedOption = liveOptions.singleOrNull { it.id == option.id && it.optionKey == option.optionKey }
                    ?: throw PersonalInboxValidationException("proposal_option_not_found")
                if (!matchedOption.isSupportedPayload ||
                    matchedOption.actionKind != option.actionKind ||
                    matchedOption.payloadVersion != option.payloadVersion ||
                    matchedOption.destinationChannelId != option.destinationChannelId ||
                    matchedOption.destinationThreadId != option.destinationThreadId ||
                    matchedOption.preparedBody != option.preparedBody ||
                    matchedOption.preparedMentions != option.preparedMentions
                ) {
                    throw PersonalInboxValidationException("proposal_option_mismatch")
                }
                verifiedProposal = liveProposal
                verifiedOption = matchedOption
            }

            // Resolve canonical destination channel (creating canonical CoS DM atomically ONLY when exact HTTP 404 or deleted)
            val dmParticipants: List<String>?
            val destChannelId: String?
            val needsCreateDm: Boolean
            when (verifiedOption.actionKind) {
                "archive_capture" -> {
                    dmParticipants = null
                    destChannelId = null
                    needsCreateDm = false
                }
                "send_cos_dm_thread" -> {
                    val cosNpub = liveBinding.assignedCosNpub ?: throw TowerError.Http(422, "inbox_cos_unassigned", null)
                    dmParticipants = listOf(boundary.signerNpub, cosNpub).sorted()
                    destChannelId = FreshCoreCanonicalIds.directMessage(boundary.workspaceId, boundary.appNpub, dmParticipants)
                    val existingDm = rowOrNullOn404("channels", destChannelId)
                    needsCreateDm = existingDm == null || existingDm.string("deleted_at") != null
                }
                "send_channel_message" -> {
                    dmParticipants = null
                    destChannelId = verifiedOption.destinationChannelId
                        ?: throw PersonalInboxValidationException("destination_channel_required")
                    needsCreateDm = false
                }
                else -> throw PersonalInboxValidationException("unsupported_action_kind")
            }

            val destThreadId = if (destChannelId != null) {
                verifiedOption.destinationThreadId ?: stable("dest-thread", operationId)
            } else null
            val destMessageId = if (destChannelId != null) stable("dest-message", operationId) else null

            val ops = mutableListOf<JsonObject>()
            var signedEvent: NostrEvent? = null

            if (destChannelId != null && destThreadId != null && destMessageId != null) {
                if (needsCreateDm && dmParticipants != null) {
                    val pair = dmParticipants.joinToString("|")
                    val people = dmParticipants.map { npub ->
                        directory.singleOrNull { it.npub == npub }
                            ?: throw TowerError.Http(422, "fresh_dm_participant_unavailable", null)
                    }
                    val grants = people.map {
                        jsonObjectOf("principal_type" to "actor", "principal_id" to it.actorId, "read" to true, "write" to true, "manage" to false)
                    }
                    val dmScope = FreshCoreCanonicalIds.directMessageScope(boundary.workspaceId, boundary.appNpub, boundary.signerNpub)
                    ops += jsonObjectOf("kind" to "resource_create", "resource_id" to destChannelId, "parent_resource_id" to null, "inherit_permissions" to emptyList<String>())
                    ops += messaging.rowOperation(
                        "channels",
                        destChannelId,
                        jsonObjectOf(
                            "name" to "Chief of Staff DM",
                            "kind" to "dm",
                            "dm_pair_key" to Sha256Hex.of(pair),
                            "metadata_json" to jsonObjectOf("participant_npubs" to dmParticipants, "display_scope_id" to dmScope).toString(),
                        ),
                        destChannelId,
                    )
                    ops += jsonObjectOf("kind" to "resource_grants", "resource_id" to destChannelId, "expected_revision" to "1", "grants" to grants)
                    for (person in people) {
                        ops += messaging.rowOperation(
                            "channel_participants",
                            stable("dm-participant", "$destChannelId:${person.actorId}"),
                            jsonObjectOf("actor_id" to person.actorId, "participant_npub" to person.npub, "joined_at" to nowIso),
                            destChannelId,
                        )
                    }
                } else {
                    // Verify destination channel is currently readable/accessible before writing
                    messaging.row("channels", destChannelId)
                }

                // Human signs exact outgoing instruction bytes at selection time!
                val event = signKind33358(destMessageId, destChannelId, destThreadId, verifiedOption.preparedBody)
                signedEvent = event

                if (verifiedOption.destinationThreadId == null) {
                    val explicitAgent = verifiedOption.preparedMentions.firstOrNull { it.type == "agent" }?.npub
                    ops += messaging.rowOperation(
                        "threads",
                        destThreadId,
                        jsonObjectOf(
                            "source_message_id" to destMessageId,
                            "metadata_json" to jsonObjectOf(
                                "agent_direct_recipient_npub" to explicitAgent,
                                "source_capture_item_id" to liveCapture.id,
                            ).toString(),
                        ),
                        destChannelId,
                    )
                }
                ops += messaging.rowOperation(
                    "messages",
                    destMessageId,
                    jsonObjectOf(
                        "thread_id" to destThreadId,
                        "thread_source_message_id" to (verifiedOption.destinationThreadId?.let { messaging.row("threads", it).string("source_message_id") } ?: destMessageId),
                        "body" to verifiedOption.preparedBody,
                        "client_request_id" to operationId,
                        "instruction_event_json" to event.toJson(),
                        "metadata_json" to jsonObjectOf(
                            "mentions" to verifiedOption.preparedMentions.map { jsonObjectOf("type" to it.type, "npub" to it.npub, "label" to it.label) },
                            "personal_inbox_source_capture_id" to liveCapture.id,
                            "personal_inbox_source_message_id" to liveCapture.sourceMessageId,
                        ).toString(),
                    ),
                    destChannelId,
                )
                ops += signatureOp(destMessageId, destChannelId, destThreadId, event, 1L)
                for (mention in verifiedOption.preparedMentions) {
                    val target = directory.singleOrNull { it.npub == mention.npub }
                        ?: throw TowerError.Http(422, "fresh_mention_recipient_unavailable", null)
                    ops += messaging.rowOperation(
                        "message_mentions",
                        stable("dest-mention", "${event.id}:${mention.type}:${target.npub}"),
                        jsonObjectOf(
                            "message_id" to destMessageId,
                            "mentioned_actor_id" to target.actorId,
                            "mentioned_npub" to target.npub,
                            "mention_kind" to mention.type,
                            "label" to mention.label,
                            "metadata_json" to jsonObjectOf(
                                "source_event_id" to event.id,
                                "source_row_version" to "1",
                                "body_sha256" to Sha256Hex.of(verifiedOption.preparedBody),
                                "source_author_npub" to boundary.signerNpub,
                            ).toString(),
                        ),
                        destChannelId,
                    )
                }
            }

            val selectionKind = when (verifiedOption.actionKind) {
                "send_cos_dm_thread" -> "chat_handoff"
                "archive_capture" -> "archive"
                else -> "proposal_option"
            }
            ops += messaging.rowOperation(
                "capture_selections",
                selectionId,
                jsonObjectOf(
                    "capture_item_id" to liveCapture.id,
                    "processing_generation" to liveCapture.processingGeneration.toString(),
                    "proposal_id" to verifiedProposal?.id,
                    "proposal_content_sha256" to verifiedProposal?.contentSha256,
                    "option_id" to verifiedProposal?.let { verifiedOption.id },
                    "option_key" to verifiedOption.optionKey,
                    "selection_kind" to selectionKind,
                    "operation_id" to operationId,
                    "destination_channel_id" to destChannelId,
                    "destination_thread_id" to destThreadId,
                    "destination_message_id" to destMessageId,
                    "selected_outgoing_body" to if (verifiedOption.actionKind == "archive_capture") null else verifiedOption.preparedBody,
                    "selected_mentions_json" to PersonalInboxProtocol.encodeMentionsJson(verifiedOption.preparedMentions),
                    "signed_instruction_event_json" to signedEvent?.toJson(),
                    "outgoing_body_sha256" to if (verifiedOption.actionKind == "archive_capture") null else Sha256Hex.of(verifiedOption.preparedBody),
                    "signed_event_id" to signedEvent?.id,
                    "selected_at" to nowIso,
                ),
                inboxChannelId,
            )
            ops += messaging.rowOperation(
                "capture_handoffs",
                handoffId,
                jsonObjectOf(
                    "capture_item_id" to liveCapture.id,
                    "selection_id" to selectionId,
                    "operation_id" to operationId,
                    "action_kind" to verifiedOption.actionKind,
                    "status" to "confirmed",
                    "destination_scope_id" to verifiedOption.destinationScopeId,
                    "destination_channel_id" to destChannelId,
                    "destination_thread_id" to destThreadId,
                    "destination_message_id" to destMessageId,
                    "destination_record_type" to if (destMessageId != null) "message" else null,
                    "destination_record_id" to destMessageId,
                    "destination_label" to verifiedOption.destinationLabel,
                    "signed_event_id" to signedEvent?.id,
                    "completed_at" to nowIso,
                ),
                inboxChannelId,
            )
            ops += messaging.rowOperation(
                "capture_items",
                liveCapture.id,
                jsonObjectOf(
                    "disposition" to if (verifiedOption.actionKind == "archive_capture") "archived" else "processed",
                    "active_proposal_id" to verifiedProposal?.id,
                    "active_selection_id" to selectionId,
                    "active_handoff_id" to handoffId,
                    "processed_at" to nowIso,
                ),
                null,
                captureVersion,
            )
            ops
        }
        projectTransactionRows(result)
        store.writer.completePersonalInboxOutbox(boundary.workspaceId, operationId)
        return result
    }

    private suspend fun signKind33358(recordId: String, channelId: String, threadId: String, body: String): NostrEvent {
        val tags = listOf(
            listOf("protocol", "flightdeck_pg_message_instruction"),
            listOf("workspace_id", boundary.workspaceId),
            listOf("app_npub", boundary.appNpub),
            listOf("record_id", recordId),
            listOf("channel_id", channelId),
            listOf("thread_id", threadId),
            listOf("body_sha256", Sha256Hex.of(body)),
        )
        return messaging.sign(NostrEventTemplate(33358, tags, body, Instant.now().epochSecond))
    }

    private fun signatureOp(messageId: String, channelId: String, threadId: String, event: NostrEvent, revision: Long): JsonObject =
        messaging.rowOperation(
            "message_signatures",
            stable("sig", event.id),
            jsonObjectOf(
                "message_id" to messageId,
                "message_row_version" to revision.toString(),
                "event_id" to event.id,
                "signer_pubkey" to event.pubkey,
                "signature_hex" to event.sig,
                "event_kind" to event.kind,
                "signed_at_seconds" to event.createdAt.toString(),
                "body_sha256" to Sha256Hex.of(event.content),
                "signed_workspace_id" to boundary.workspaceId,
                "signed_channel_id" to channelId,
                "signed_thread_id" to threadId,
            ),
            channelId,
        )

    private suspend fun projectTransactionRows(result: JsonObject) {
        val entries = result.objects("results").orEmpty()
        for (entry in entries) {
            val table = entry.string("table") ?: continue
            val row = entry.obj("row") ?: continue
            if (table in PERSONAL_INBOX_CORE_TABLES) {
                store.writer.upsertPersonalInboxRow(boundary.workspaceId, table, row)
            } else if (table == "messages") {
                val msgId = row.string("id")
                val body = row.string("body")
                if (msgId != null && body != null) {
                    store.writer.upsertPersonalInboxSourceMessage(boundary.workspaceId, msgId, body)
                }
            }
        }
    }

    /**
     * Owner re-preparation after the CURRENT preparation failed or expired: one CAS advance of
     * `capture_items.processing_generation` (clearing the active proposal) keeps the original message, body, source
     * revision and history; the runtime prepares the new generation. Live binding, capture and preparation are re-read
     * first. A moved generation or assignment, a remote selection/handoff, or a preparation that is not failed/expired
     * is reconciled by refreshing ([PersonalInboxValidationException] `retry_not_needed`) instead of a second attempt.
     * The exact operation is frozen, so a lost answer replays it and two devices advance once.
     */
    suspend fun retryPreparation(captureItemId: String, fromGeneration: Long, operationId: String, expectedBinding: JsonObject? = null): JsonObject {
        val result = messaging.transaction(
            "inbox-retry:$operationId",
            jsonObjectOf("operation_id" to operationId, "capture_item_id" to captureItemId, "processing_generation" to fromGeneration.toString()),
        ) {
            val bindingRow = messaging.row("inbox_bindings", keys.bindingId)
            check(expectedBinding == null || expectedBinding == bindingRow) { "Inbox assignment changed" }
            requireOwnInbox(bindingRow)
            val live = messaging.row("capture_items", captureItemId)
            if (live.string("deleted_at") != null || live.string("container_id") != keys.channelId) {
                throw TowerError.Http(409, "capture_unavailable", null)
            }
            val generation = flexibleLong(live["processing_generation"]) ?: -1L
            if (live.string("disposition") != "active" || live.string("active_selection_id") != null ||
                live.string("active_handoff_id") != null || generation != fromGeneration
            ) throw PersonalInboxValidationException("retry_not_needed")
            val assignment = flexibleLong(bindingRow["assignment_revision"])
            val current = messaging.rows("capture_preparations", "capture_item_id", captureItemId)
                .filter { it.string("deleted_at") == null && flexibleLong(it["processing_generation"]) == generation &&
                    flexibleLong(it["assignment_revision"]) == assignment }
                .maxByOrNull { flexibleLong(it["row_version"]) ?: 0L }
            val leaseExpired = current?.string("lease_expires_at")?.let { runCatching { Instant.parse(it).isBefore(Instant.now()) }.getOrNull() } == true
            val retryable = current != null && (current.string("status") in setOf("failed", "expired") ||
                (current.string("status") in setOf("claimed", "preparing") && leaseExpired))
            if (!retryable) throw PersonalInboxValidationException("retry_not_needed")
            listOf(messaging.rowOperation(
                "capture_items", captureItemId,
                jsonObjectOf("processing_generation" to (generation + 1).toString(), "active_proposal_id" to null),
                null, live["row_version"]?.jsonPrimitive?.content ?: "1",
            ))
        }
        projectTransactionRows(result)
        store.writer.completePersonalInboxOutbox(boundary.workspaceId, operationId)
        return result
    }

    data class SyncResult(
        val binding: PersonalInboxBinding?,
        val captureCount: Int,
        val proposalCount: Int,
    )

    data class DrainResult(
        val flushedCount: Int,
        val remainingCount: Int,
        val lastError: String? = null,
    )

    /**
     * Ensures the viewer's private `Inbox > <npub>` channel and `inbox_bindings` exist and match the current
     * approved Chief of Staff assignment and runtime selection.
     * - If the shared Inbox scope does not exist yet and the viewer is workspace owner/admin/manager, provisions it first.
     * - If an existing binding's CoS npub or runtime kind differs from the approved assignment, reconciles atomically
     *   via [reassignChiefOfStaff] (revoking prior CoS grant and bumping `assignment_revision`).
     */
    suspend fun ensureProvisioned(
        assignedCosNpub: String? = null,
        assignedCosDisplayName: String? = null,
        runtimeKind: String? = null,
        reconcileUnassigned: Boolean = false,
    ): PersonalInboxBinding {
        val scopeId = FreshCoreCanonicalIds.personalInboxScope(boundary.workspaceId, boundary.appNpub)
        val bindingId = FreshCoreCanonicalIds.personalInboxBinding(boundary.workspaceId, boundary.appNpub, boundary.signerNpub)
        val existingBinding = rowOrNullOn404("inbox_bindings", bindingId)
        if (existingBinding != null && existingBinding.string("deleted_at") == null) {
            requireOwnInbox(existingBinding, assigningCosNpub = assignedCosNpub)
            store.writer.upsertPersonalInboxRow(boundary.workspaceId, "inbox_bindings", existingBinding)
            val current = store.reader.personalInboxBinding(keys)!!
            val desiredRuntime = runtimeKind ?: current.runtimeKind
            val cosChanged = if (assignedCosNpub != null) {
                current.assignedCosNpub != assignedCosNpub || (runtimeKind != null && current.runtimeKind != desiredRuntime)
            } else {
                reconcileUnassigned && current.assignedCosNpub != null
            }
            return if (cosChanged) {
                reassignChiefOfStaff(assignedCosNpub, assignedCosDisplayName, desiredRuntime)
            } else {
                current
            }
        }

        val existingScope = rowOrNullOn404("scopes", scopeId)
        if (existingScope == null || existingScope.string("deleted_at") != null) {
            val directory = messaging.authority().members
            val me = directory.singleOrNull { it.npub == boundary.signerNpub }
                ?: throw TowerError.Http(403, "fresh_actor_unavailable", null)
            if (me.role in setOf("owner", "admin", "manager")) {
                provisionSharedInboxScope()
            } else {
                throw TowerError.Http(404, "inbox_scope_not_provisioned", null)
            }
        }
        return provisionPersonalInbox(
            assignedCosNpub = assignedCosNpub,
            assignedCosDisplayName = assignedCosDisplayName,
            runtimeKind = runtimeKind,
        )
    }

    /**
     * Targeted Personal Inbox sync: fetches ONLY this viewer's private `Inbox > <npub>` tables and capture messages,
     * projecting them directly into [LocalStore] without triggering any broad workspace refresh.
     */
    suspend fun syncInbox(
        assignedCosNpub: String? = null,
        assignedCosDisplayName: String? = null,
        runtimeKind: String? = null,
        provisionIfMissing: Boolean = false,
        reconcileUnassigned: Boolean = false,
    ): SyncResult {
        val channelId = FreshCoreCanonicalIds.personalInboxChannel(boundary.workspaceId, boundary.appNpub, boundary.signerNpub)
        val bindingId = FreshCoreCanonicalIds.personalInboxBinding(boundary.workspaceId, boundary.appNpub, boundary.signerNpub)
        val liveBinding = rowOrNullOn404("inbox_bindings", bindingId)?.takeIf { it.string("deleted_at") == null }?.let {
            requireOwnInbox(it)
            store.writer.upsertPersonalInboxRow(boundary.workspaceId, "inbox_bindings", it)
            store.reader.personalInboxBinding(keys)
        }
        if (liveBinding == null) {
            return SyncResult(binding = null, captureCount = 0, proposalCount = 0)
        }

        var captureCount = 0
        var proposalCount = 0
        for (table in listOf(
            "inbox_bindings",
            "capture_items",
            "capture_preparations",
            "capture_proposals",
            "proposal_options",
            "capture_selections",
            "capture_handoffs",
        )) {
            val rows = messaging.rows(table, "container_id", channelId)
            for (row in rows) {
                store.writer.upsertPersonalInboxRow(boundary.workspaceId, table, row)
                if (table == "capture_items" && row.string("deleted_at") == null) captureCount++
                if (table == "capture_proposals" && row.string("deleted_at") == null) proposalCount++
            }
        }
        val inboxMessages = messaging.rows("messages", "container_id", channelId)
        for (msg in inboxMessages) {
            val msgId = msg.string("id") ?: continue
            val body = msg.string("body") ?: continue
            store.writer.upsertPersonalInboxSourceMessage(boundary.workspaceId, msgId, body)
        }
        return SyncResult(
            binding = store.reader.personalInboxBinding(keys),
            captureCount = captureCount,
            proposalCount = proposalCount,
        )
    }

    /**
     * Durably drains persisted Personal Inbox outbox entries in FIFO order using their EXACT persisted `operationId`
     * and payload (never generating new operation IDs on retry/reconnect).
     * Only explicit setup may provision. Every queued operation needs fresh read-only proof.
     */
    suspend fun drainOutbox(
        assignedCosNpub: String? = null,
        assignedCosDisplayName: String? = null,
        runtimeKind: String? = null,
        includeFailed: Boolean = false,
        onlyCaptureItemId: String? = null,
    ): DrainResult = drainLock(boundary.id).withLock {
        // Screen actions and the runtime's write kick build separate engines over one partition; one drain per
        // boundary at a time keeps an in-flight operation from being replayed concurrently and misread as a conflict.
        val pending = store.reader.retryablePersonalInboxOutbox(
            workspaceId = boundary.workspaceId,
            includeFailed = includeFailed,
            captureItemId = onlyCaptureItemId,
        )
        if (pending.isEmpty()) return@withLock DrainResult(0, 0, null)

        var flushed = 0
        var lastError: String? = null
        for (item in pending) {
            // Leave stale and legacy operations untouched, including across reconnects.
            try {
                PersonalInboxProtocol.verifyRecipient(item.payloadJson, assignedCosNpub)
            } catch (e: Exception) {
                lastError = "Queued Inbox recipient needs review"
                continue
            }
            val row = messaging.row("inbox_bindings", keys.bindingId)
            requireOwnInbox(row, forSend = true)
            val actor = assignedCosNpub?.let { n -> messaging.authority().members.single { it.npub == n && it.kind == "agent" }.actorId }
            check(row.string("deleted_at") == null && row.string("assigned_cos_npub") == assignedCosNpub &&
                row.string("assigned_cos_actor_id") == actor) { "Inbox assignment changed" }
            verifyChoice(assignedCosNpub)
            store.writer.upsertPersonalInboxRow(boundary.workspaceId, "inbox_bindings", row)
            val verified = checkNotNull(store.reader.personalInboxBinding(keys))
            check(verified.assignedCosNpub == assignedCosNpub && verified.assignedCosActorId == actor)
            store.writer.updatePersonalInboxOutboxState(boundary.workspaceId, item.operationId, "submitting")
            try {
                when (item.kind) {
                    "capture" -> {
                        val payload = parseJsonObject(item.payloadJson.toByteArray(), "inbox capture outbox")
                        val rawText = payload.string("raw_text")
                            ?: throw PersonalInboxValidationException("invalid_outbox_capture_payload")
                        val capturedAt = payload.string("captured_at") ?: item.createdAt
                        val attachments = payload.objects("attachments").orEmpty()
                        submitCapture(rawText, item.operationId, attachments, capturedAt, verified)
                        flushed++
                    }
                    "selection" -> {
                        val envelope = PersonalInboxProtocol.decodeSelectionOutboxPayload(item.payloadJson)
                            ?: throw PersonalInboxValidationException("invalid_outbox_selection_payload")
                        executeOptionSelection(
                            capture = envelope.capture,
                            proposal = envelope.proposal,
                            option = envelope.option,
                            operationId = item.operationId,
                            expectedBinding = row,
                        )
                        flushed++
                    }
                    "retry" -> {
                        val payload = parseJsonObject(item.payloadJson.toByteArray(), "inbox retry outbox")
                        retryPreparation(
                            payload.string("capture_item_id") ?: item.captureItemId,
                            flexibleLong(payload["processing_generation"]) ?: item.processingGeneration,
                            item.operationId, row,
                        )
                        flushed++
                    }
                    else -> {
                        store.writer.updatePersonalInboxOutboxState(
                            boundary.workspaceId, item.operationId, "failed",
                            "unknown_outbox_kind", "Unsupported outbox kind: ${item.kind}",
                        )
                    }
                }
            } catch (e: PersonalInboxValidationException) {
                if (item.kind == "retry" && e.code == "retry_not_needed") {
                    // Already moved on (another device, or preparing/ready): refresh, never a second attempt.
                    runCatching { syncInbox(assignedCosNpub, assignedCosDisplayName, runtimeKind) }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    store.writer.completePersonalInboxOutbox(boundary.workspaceId, item.operationId)
                } else {
                    lastError = e.message ?: e.code
                    store.writer.updatePersonalInboxOutboxState(boundary.workspaceId, item.operationId, "failed", e.code, lastError)
                }
            } catch (e: TowerError.Http) {
                if (item.kind == "retry" && e.status == 409 && e.code == "row_conflict") {
                    // The capture changed concurrently (another device advanced it): reconcile server truth.
                    runCatching { syncInbox(assignedCosNpub, assignedCosDisplayName, runtimeKind) }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    store.writer.completePersonalInboxOutbox(boundary.workspaceId, item.operationId)
                } else if (item.kind == "selection" && e.status == 409 && e.code == "capture_already_processed") {
                    // Already processed (e.g. from another device); reconcile server truth and clear stale local outbox
                    runCatching { syncInbox(assignedCosNpub, assignedCosDisplayName, runtimeKind) }
                    store.writer.completePersonalInboxOutbox(boundary.workspaceId, item.operationId)
                } else {
                    val transient = e.status >= 500 || e.status == 408 || e.status == 429
                    val nextState = if (transient) "uncertain" else "failed"
                    lastError = e.message ?: "HTTP ${e.status} (${e.code ?: "error"})"
                    store.writer.updatePersonalInboxOutboxState(
                        boundary.workspaceId, item.operationId, nextState,
                        e.code ?: "http_${e.status}", lastError,
                    )
                    if (transient) break
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                // Network/transport failure: preserve exact operationId as uncertain for automatic retry on reconnect
                lastError = e.message ?: e.javaClass.simpleName
                store.writer.updatePersonalInboxOutboxState(
                    boundary.workspaceId, item.operationId, "uncertain",
                    e.javaClass.simpleName, "Saved locally; will retry automatically when connected.",
                )
                break
            }
        }
        val remaining = store.reader.retryablePersonalInboxOutbox(
            workspaceId = boundary.workspaceId,
            includeFailed = includeFailed,
            captureItemId = onlyCaptureItemId,
        ).size
        DrainResult(flushedCount = flushed, remainingCount = remaining, lastError = lastError)
    }

    private companion object {
        private val drains = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()
        fun drainLock(boundaryId: String) = drains.getOrPut(boundaryId) { kotlinx.coroutines.sync.Mutex() }
    }
}
