package studio.otherstuff.ambulando.core.inbox

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.bool
import studio.otherstuff.ambulando.core.transport.flexibleLong
import studio.otherstuff.ambulando.core.transport.obj
import studio.otherstuff.ambulando.core.transport.objects
import studio.otherstuff.ambulando.core.transport.sortedJson
import studio.otherstuff.ambulando.core.transport.string

const val PERSONAL_INBOX_CONTRACT = "org.ambulando.personal-inbox.v1"
const val PERSONAL_INBOX_CONTRACT_VERSION = 1
const val PERSONAL_INBOX_SKILL_VERSION = "processing-inbox.v1"

val SUPPORTED_INBOX_ACTION_KINDS = setOf(
    "send_channel_message",
    "send_cos_dm_thread",
    "archive_capture",
)

class PersonalInboxValidationException(val code: String, message: String = code) : IllegalArgumentException(message)

data class PersonalInboxMention(
    val type: String,
    val npub: String,
    val label: String,
)

/** The viewer's own canonical Inbox records. Local reads use only these keys, never "newest binding in the workspace". */
data class PersonalInboxKeys(val workspaceId: String, val bindingId: String, val channelId: String) {
    companion object {
        fun of(workspaceId: String, appNpub: String, ownerNpub: String) = PersonalInboxKeys(
            workspaceId,
            studio.otherstuff.ambulando.core.appdata.FreshCoreCanonicalIds.personalInboxBinding(workspaceId, appNpub, ownerNpub),
            studio.otherstuff.ambulando.core.appdata.FreshCoreCanonicalIds.personalInboxChannel(workspaceId, appNpub, ownerNpub),
        )
    }
}

data class PersonalInboxBinding(
    val id: String,
    val workspaceId: String,
    val channelId: String,
    val ownerActorId: String,
    val ownerNpub: String,
    val inboxScopeId: String?,
    val assignedCosActorId: String?,
    val assignedCosNpub: String?,
    val assignedCosDisplayName: String?,
    val assignmentRevision: Long,
    val runtimeKind: String?,
    val skillVersion: String,
    val contractVersion: Int,
    val provisioningState: String,
    val rowVersion: Long,
)

data class PersonalInboxCapture(
    val id: String,
    val workspaceId: String,
    val channelId: String,
    val sourceMessageId: String,
    val sourceThreadId: String,
    val sourceRowVersion: Long,
    val capturedAt: String,
    val processingGeneration: Long,
    val disposition: String,
    val activeProposalId: String?,
    val activeSelectionId: String?,
    val activeHandoffId: String?,
    val processedAt: String?,
    val rowVersion: Long,
    val localBody: String? = null,
    val localAttachmentsJson: String = "[]",
    val isPendingLocal: Boolean = false,
)

data class PersonalInboxPreparation(
    val id: String,
    val workspaceId: String,
    val captureItemId: String,
    val processingGeneration: Long,
    val sourceRowVersion: Long,
    val assignmentRevision: Long,
    val createdByActorId: String,
    val assignedProducerActorId: String,
    val assignedProducerNpub: String,
    val runtimeKind: String,
    val status: String,
    val attemptOperationId: String,
    val leaseExpiresAt: String,
    val proposalId: String?,
    val errorCode: String?,
    val errorMessage: String?,
    val coverageJson: String,
    val rowVersion: Long,
)

data class PersonalInboxOption(
    val id: String,
    val proposalId: String,
    val optionKey: String,
    val presentationOrder: Int,
    val isRecommendation: Boolean,
    val isChatHandoff: Boolean,
    val label: String,
    val rationale: String?,
    val actionKind: String,
    val payloadVersion: Int,
    val destinationScopeId: String?,
    val destinationChannelId: String?,
    val destinationThreadId: String?,
    val destinationLabel: String,
    val preparedBody: String,
    val preparedMentions: List<PersonalInboxMention>,
    val actionPayloadJson: String,
    val referencedSourcesJson: String,
    val preconditionsJson: String,
) {
    val isSupportedPayload: Boolean
        get() = payloadVersion == 1 && actionKind in SUPPORTED_INBOX_ACTION_KINDS
}

data class PersonalInboxProposal(
    val id: String,
    val workspaceId: String,
    val captureItemId: String,
    val processingGeneration: Long,
    val sourceMessageId: String,
    val sourceRowVersion: Long,
    val assignmentRevision: Long,
    val createdByActorId: String,
    val preparingActorNpub: String,
    val contractVersion: Int,
    val skillVersion: String,
    val interpretation: String,
    val commentaryMessageId: String?,
    val topicsEvidenceJson: String,
    val coverageGapsJson: String,
    val contentSha256: String,
    val options: List<PersonalInboxOption>,
)

data class PersonalInboxSelection(
    val id: String,
    val workspaceId: String,
    val captureItemId: String,
    val processingGeneration: Long,
    val proposalId: String?,
    val proposalContentSha256: String?,
    val optionId: String?,
    val optionKey: String,
    val selectionKind: String,
    val operationId: String,
    val destinationChannelId: String?,
    val destinationThreadId: String?,
    val destinationMessageId: String?,
    val selectedOutgoingBody: String?,
    val selectedMentionsJson: String,
    val signedInstructionEventJson: String?,
    val outgoingBodySha256: String?,
    val signedEventId: String?,
    val selectedAt: String,
)

data class PersonalInboxHandoff(
    val id: String,
    val workspaceId: String,
    val captureItemId: String,
    val selectionId: String,
    val operationId: String,
    val actionKind: String,
    val status: String,
    val destinationScopeId: String?,
    val destinationChannelId: String?,
    val destinationThreadId: String?,
    val destinationMessageId: String?,
    val destinationRecordType: String?,
    val destinationRecordId: String?,
    val destinationLabel: String,
    val signedEventId: String?,
    val errorCode: String?,
    val errorMessage: String?,
    val completedAt: String?,
    val rowVersion: Long,
)

data class PersonalInboxOutboxItem(
    val id: String,
    val workspaceId: String,
    val kind: String, // "capture" | "selection"
    val captureItemId: String,
    val processingGeneration: Long,
    val operationId: String,
    val payloadJson: String,
    val state: String, // "queued" | "submitting" | "uncertain" | "failed"
    val errorCode: String?,
    val errorMessage: String?,
    val createdAt: String,
    val updatedAt: String,
)

enum class PreparationDisplayState {
    UNASSIGNED,
    AWAITING,
    PREPARING,
    READY,
    SUBMITTING,
    FAILED,
    EXPIRED,
}

data class PersonalInboxCard(
    val capture: PersonalInboxCapture,
    val sourceBody: String,
    val attachmentsSummary: List<String>,
    val preparationState: PreparationDisplayState,
    val preparationError: String?,
    val proposal: PersonalInboxProposal?,
    val selection: PersonalInboxSelection?,
    val handoff: PersonalInboxHandoff?,
    val isPendingOffline: Boolean,
    val coverageGaps: List<String>,
)

object PersonalInboxProtocol {
    /**
     * Ordinary navigation shows Inbox only as its own destination: the canonical shared Inbox scope of this workspace and
     * its private `<npub>` children are left out of scope/channel lists. Matched by canonical id, never by name; the
     * records stay stored, synced and reachable by the Inbox screen and agents.
     */
    fun <S, C> withoutInboxContainers(
        workspaceId: String, appNpub: String, scopes: List<S>, channels: List<C>, scopeId: (S) -> String, channelScopeId: (C) -> String?,
        /** A typed workspace's Inbox channel (found by its owner metadata) and the shared scope that holds only such channels. */
        isTypedInboxChannel: (C) -> Boolean = { false }, isTypedInboxScopeName: (S) -> Boolean = { false },
    ): Pair<List<S>, List<C>> {
        val inbox = runCatching { studio.otherstuff.ambulando.core.appdata.FreshCoreCanonicalIds.personalInboxScope(workspaceId, appNpub) }
            .getOrNull()
        val typedChannels = channels.filter(isTypedInboxChannel)
        val visibleChannels = channels.filter { it !in typedChannels && (inbox == null || channelScopeId(it) != inbox) }
        // A scope named Inbox disappears only when nothing but Inbox channels is in it: a real scope with real channels stays.
        val hiddenScopes = scopes.filter { s ->
            scopeId(s) == inbox || isTypedInboxScopeName(s) && channels.none { c -> channelScopeId(c) == scopeId(s) && c !in typedChannels }
        }.map(scopeId).toSet()
        return scopes.filter { scopeId(it) !in hiddenScopes } to visibleChannels.filter { channelScopeId(it) !in hiddenScopes }
    }

    /**
     * A selected runtime counts as connected only when the Inbox channel itself has a server-verified agent enrollment
     * for the assigned Chief of Staff (roster row in that channel, producer bound, `fresh_runtime_verified`). A runtime
     * label alone, or an enrollment on another channel, is setup still required.
     */
    fun isRuntimeConnected(
        binding: PersonalInboxBinding?,
        agents: List<studio.otherstuff.ambulando.core.surfaces.WorkspaceAgentRecord>,
    ): Boolean {
        val cos = binding?.assignedCosNpub ?: return false
        if (binding.runtimeKind == null) return false
        return agents.any { agent ->
            !agent.archived && agent.workspaceId == binding.workspaceId &&
                agent.raw.string("container_id") == binding.channelId &&
                (agent.raw.string("runtime_actor_npub") ?: agent.agentNpub) == cos &&
                agent.raw.string("producer_resource_id") != null &&
                agent.raw.bool("fresh_runtime_verified") == true
        }
    }

    /**
     * A typed workspace has no per-channel agent enrollment: the Chief of Staff is a workspace agent and the Inbox channel carries
     * its exact grant. It counts as connected when the binding names Autopilot for the assigned agent and that agent is a live
     * workspace agent. This cannot see whether Autopilot's typed intake is deployed; it is the same roster-level claim core makes.
     */
    fun isTypedRuntimeConnected(
        binding: PersonalInboxBinding?,
        agents: List<studio.otherstuff.ambulando.core.surfaces.WorkspaceAgentRecord>,
    ): Boolean {
        val cos = binding?.assignedCosNpub ?: return false
        if (binding.runtimeKind != "autopilot") return false
        return agents.any { !it.archived && it.workspaceId == binding.workspaceId && (it.raw.string("runtime_actor_npub") ?: it.agentNpub) == cos }
    }

    private val uuidRegex = Regex("^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$")

    fun canonicalProposalDigest(
        captureItemId: String,
        processingGeneration: String,
        sourceMessageId: String,
        sourceRowVersion: String,
        assignmentRevision: String,
        contractVersion: Int,
        skillVersion: String,
        interpretation: String,
        topicsEvidence: JsonArray,
        coverageGaps: JsonArray,
        options: List<PersonalInboxOption>,
    ): String {
        val sortedOptions = options.sortedBy { it.presentationOrder }.map { o ->
            buildJsonObject {
                put("action_kind", o.actionKind)
                put("action_payload", parseJsonElementOrEmptyObject(o.actionPayloadJson))
                put("destination_channel_id", o.destinationChannelId?.let(::JsonPrimitive) ?: JsonNull)
                put("destination_label", o.destinationLabel)
                put("destination_scope_id", o.destinationScopeId?.let(::JsonPrimitive) ?: JsonNull)
                put("destination_thread_id", o.destinationThreadId?.let(::JsonPrimitive) ?: JsonNull)
                put("is_chat_handoff", o.isChatHandoff)
                put("is_recommendation", o.isRecommendation)
                put("label", o.label)
                put("option_key", o.optionKey)
                put("payload_version", o.payloadVersion)
                put("preconditions", parseJsonElementOrEmptyObject(o.preconditionsJson))
                put("prepared_body", o.preparedBody)
                put("prepared_mentions", JsonArray(o.preparedMentions.map { m ->
                    buildJsonObject {
                        put("label", m.label)
                        put("npub", m.npub)
                        put("type", m.type)
                    }
                }))
                put("presentation_order", o.presentationOrder)
                put("rationale", o.rationale?.let(::JsonPrimitive) ?: JsonNull)
                put("referenced_sources", parseJsonElementOrEmptyArray(o.referencedSourcesJson))
            }
        }
        val payload = buildJsonObject {
            put("assignment_revision", assignmentRevision)
            put("capture_item_id", captureItemId)
            put("contract_version", contractVersion)
            put("coverage_gaps", coverageGaps)
            put("interpretation", interpretation)
            put("options", JsonArray(sortedOptions))
            put("processing_generation", processingGeneration)
            put("skill_version", skillVersion)
            put("source_message_id", sourceMessageId)
            put("source_row_version", sourceRowVersion)
            put("topics_evidence", topicsEvidence)
        }
        return Sha256Hex.of(sortedJson(payload).toString())
    }

    fun canonicalProposalDigest(proposal: PersonalInboxProposal): String = canonicalProposalDigest(
        captureItemId = proposal.captureItemId,
        processingGeneration = proposal.processingGeneration.toString(),
        sourceMessageId = proposal.sourceMessageId,
        sourceRowVersion = proposal.sourceRowVersion.toString(),
        assignmentRevision = proposal.assignmentRevision.toString(),
        contractVersion = proposal.contractVersion,
        skillVersion = proposal.skillVersion,
        interpretation = proposal.interpretation,
        topicsEvidence = parseJsonElementOrEmptyArray(proposal.topicsEvidenceJson),
        coverageGaps = parseJsonElementOrEmptyArray(proposal.coverageGapsJson),
        options = proposal.options,
    )

    fun validateProposalJson(root: JsonObject): PersonalInboxProposal {
        val contractVersion = root["contract_version"]?.jsonPrimitive?.intOrNull ?: PERSONAL_INBOX_CONTRACT_VERSION
        if (contractVersion != PERSONAL_INBOX_CONTRACT_VERSION) {
            throw PersonalInboxValidationException("unsupported_contract_version")
        }
        val skillVersion = root.string("skill_version")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 64 }
            ?: PERSONAL_INBOX_SKILL_VERSION
        val captureItemId = root.string("capture_item_id")?.lowercase()?.takeIf { uuidRegex.matches(it) }
            ?: throw PersonalInboxValidationException("invalid_capture_item_id")
        val processingGen = root.string("processing_generation")?.toLongOrNull()?.takeIf { it >= 0 }
            ?: throw PersonalInboxValidationException("invalid_processing_generation")
        val sourceMessageId = root.string("source_message_id")?.lowercase()?.takeIf { uuidRegex.matches(it) }
            ?: throw PersonalInboxValidationException("invalid_source_message_id")
        val sourceRowVersion = root.string("source_row_version")?.toLongOrNull()?.takeIf { it >= 0 }
            ?: throw PersonalInboxValidationException("invalid_source_row_version")
        val assignmentRev = root.string("assignment_revision")?.toLongOrNull()?.takeIf { it >= 0 }
            ?: throw PersonalInboxValidationException("invalid_assignment_revision")
        val interpretation = root.string("interpretation")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 2048 }
            ?: throw PersonalInboxValidationException("invalid_interpretation")
        val topicsEvidence = (root["topics_evidence"] as? JsonArray) ?: JsonArray(emptyList())
        val coverageGaps = (root["coverage_gaps"] as? JsonArray) ?: JsonArray(emptyList())
        val rawOptions = root.objects("options")?.takeIf { it.size in 1..8 }
            ?: throw PersonalInboxValidationException("invalid_proposal_options")

        val seenKeys = HashSet<String>()
        val seenOrders = HashSet<Int>()
        val options = rawOptions.map { o ->
            val payloadVersion = o["payload_version"]?.jsonPrimitive?.intOrNull ?: 1
            if (payloadVersion != 1) throw PersonalInboxValidationException("unsupported_payload_version")
            val actionKind = o.string("action_kind") ?: ""
            if (actionKind !in SUPPORTED_INBOX_ACTION_KINDS) throw PersonalInboxValidationException("unsupported_action_kind")
            val optionKey = o.string("option_key")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 64 }
                ?: throw PersonalInboxValidationException("invalid_option_key")
            if (!seenKeys.add(optionKey)) throw PersonalInboxValidationException("duplicate_option_key")
            val order = o["presentation_order"]?.jsonPrimitive?.intOrNull?.takeIf { it in 1..8 }
                ?: throw PersonalInboxValidationException("invalid_presentation_order")
            if (!seenOrders.add(order)) throw PersonalInboxValidationException("invalid_presentation_order")
            val label = o.string("label")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 256 }
                ?: throw PersonalInboxValidationException("invalid_option_label")
            val destLabel = o.string("destination_label")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 256 }
                ?: throw PersonalInboxValidationException("invalid_destination_label")
            val preparedBody = o.string("prepared_body")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 16000 }
                ?: throw PersonalInboxValidationException("invalid_prepared_body")
            val isRec = o.bool("is_recommendation") == true
            val isChat = o.bool("is_chat_handoff") == true
            if (isChat && actionKind != "send_cos_dm_thread") {
                throw PersonalInboxValidationException("invalid_chat_handoff_option")
            }
            val destScope = o.string("destination_scope_id")?.lowercase()?.also { if (!uuidRegex.matches(it)) throw PersonalInboxValidationException("invalid_destination_scope") }
            val destChannel = o.string("destination_channel_id")?.lowercase()?.also { if (!uuidRegex.matches(it)) throw PersonalInboxValidationException("invalid_destination_channel") }
            val destThread = o.string("destination_thread_id")?.lowercase()?.also { if (!uuidRegex.matches(it)) throw PersonalInboxValidationException("invalid_destination_thread") }
            if (actionKind == "send_channel_message" && destChannel == null) {
                throw PersonalInboxValidationException("destination_channel_required")
            }
            val mentions = parseAndValidateMentions(preparedBody, o.objects("prepared_mentions").orEmpty())
            PersonalInboxOption(
                id = o.string("id") ?: optionKey,
                proposalId = root.string("id") ?: "",
                optionKey = optionKey,
                presentationOrder = order,
                isRecommendation = isRec,
                isChatHandoff = isChat,
                label = label,
                rationale = o.string("rationale")?.trim()?.takeIf { it.isNotEmpty() },
                actionKind = actionKind,
                payloadVersion = payloadVersion,
                destinationScopeId = destScope,
                destinationChannelId = destChannel,
                destinationThreadId = destThread,
                destinationLabel = destLabel,
                preparedBody = preparedBody,
                preparedMentions = mentions,
                actionPayloadJson = (o["action_payload"] as? JsonObject)?.toString() ?: "{}",
                referencedSourcesJson = (o["referenced_sources"] as? JsonArray)?.toString() ?: "[]",
                preconditionsJson = (o["preconditions"] as? JsonObject)?.toString() ?: "{}",
            )
        }.sortedBy { it.presentationOrder }

        options.forEachIndexed { idx, opt ->
            if (opt.presentationOrder != idx + 1) throw PersonalInboxValidationException("non_contiguous_presentation_order")
        }
        if (!options.first().isRecommendation) throw PersonalInboxValidationException("option_1_must_be_recommendation")
        if (options.none { it.isChatHandoff && it.actionKind == "send_cos_dm_thread" }) {
            throw PersonalInboxValidationException("missing_chat_handoff_option")
        }

        val digest = canonicalProposalDigest(
            captureItemId = captureItemId,
            processingGeneration = processingGen.toString(),
            sourceMessageId = sourceMessageId,
            sourceRowVersion = sourceRowVersion.toString(),
            assignmentRevision = assignmentRev.toString(),
            contractVersion = contractVersion,
            skillVersion = skillVersion,
            interpretation = interpretation,
            topicsEvidence = topicsEvidence,
            coverageGaps = coverageGaps,
            options = options,
        )
        return PersonalInboxProposal(
            id = root.string("id") ?: "",
            workspaceId = root.string("workspace_id") ?: "",
            captureItemId = captureItemId,
            processingGeneration = processingGen,
            sourceMessageId = sourceMessageId,
            sourceRowVersion = sourceRowVersion,
            assignmentRevision = assignmentRev,
            createdByActorId = root.string("created_by_actor_id") ?: "",
            preparingActorNpub = root.string("preparing_actor_npub") ?: "",
            contractVersion = contractVersion,
            skillVersion = skillVersion,
            interpretation = interpretation,
            commentaryMessageId = root.string("commentary_message_id"),
            topicsEvidenceJson = topicsEvidence.toString(),
            coverageGapsJson = coverageGaps.toString(),
            contentSha256 = digest,
            options = options,
        )
    }

    fun parseAndValidateMentions(body: String, raw: List<JsonObject>): List<PersonalInboxMention> {
        val seen = HashSet<String>()
        return raw.map { m ->
            val type = m.string("type") ?: throw PersonalInboxValidationException("invalid_proposal_mentions")
            val npub = m.string("npub") ?: throw PersonalInboxValidationException("invalid_proposal_mentions")
            val label = m.string("label") ?: throw PersonalInboxValidationException("invalid_proposal_mentions")
            if (type !in setOf("agent", "person") || !NostrKeys.isValidNpub(npub) || label.isBlank() || label.any { it == ']' || it == '\n' || it == '\r' }) {
                throw PersonalInboxValidationException("invalid_proposal_mentions")
            }
            if (!seen.add("$type:$npub")) throw PersonalInboxValidationException("duplicate_proposal_mention")
            val tag = "@[$label](mention:$type:$npub)"
            if (!body.contains(tag)) throw PersonalInboxValidationException("mention_tag_missing_from_body")
            PersonalInboxMention(type, npub, label)
        }
    }

    /**
     * Authoritative client verification of server-stamped creator & assignment revision.
     * Prevents foreign-contributor spoofed proposals and stale/regranted old-revision proposals
     * from ever rendering or executing.
     */
    fun isTrustedProposal(
        proposal: PersonalInboxProposal,
        binding: PersonalInboxBinding?,
        capture: PersonalInboxCapture,
        memberNpubsByActorId: Map<String, String>,
    ): Boolean {
        if (binding == null || binding.assignedCosActorId == null || binding.assignedCosNpub == null) return false
        if (proposal.createdByActorId != binding.assignedCosActorId) return false
        val actualNpub = memberNpubsByActorId[proposal.createdByActorId] ?: return false
        if (actualNpub != binding.assignedCosNpub || proposal.preparingActorNpub != binding.assignedCosNpub) return false
        if (proposal.assignmentRevision != binding.assignmentRevision) return false
        if (proposal.processingGeneration != capture.processingGeneration) return false
        if (proposal.sourceRowVersion != capture.sourceRowVersion) return false
        if (proposal.options.isEmpty()) return false
        val computed = canonicalProposalDigest(proposal)
        return computed == proposal.contentSha256
    }

    /** Strict FIFO ordering: oldest original capture first, stable ID tie-breaker. Never reorders on prep state. */
    fun sortActiveCardsFifo(cards: List<PersonalInboxCard>): List<PersonalInboxCard> =
        cards.sortedWith(compareBy<PersonalInboxCard>({ it.capture.capturedAt }, { it.capture.id }))

    /**
     * Attaches canonical structured mention for the bound CoS without requiring the user to type @Rick.
     *
     * Authority contract: the structured `mentions` list is the only routing input and it is ONLY the bound Chief of Staff.
     * Anything the user tagged while writing (people, agents, documents, tasks, threads, channels, scopes, files) stays in
     * the signed body as a canonical `@[Label](mention:type:id)` token: context for the thought, never a request to run that
     * agent. A Chief of Staff the user tagged by hand, under any label, is not tagged twice.
     */
    fun buildCaptureMessagePayload(
        rawText: String,
        cosNpub: String?,
        cosDisplayName: String?,
    ): Pair<String, List<PersonalInboxMention>> {
        val trimmed = rawText.trim()
        if (cosNpub == null || !NostrKeys.isValidNpub(cosNpub)) {
            return trimmed to emptyList()
        }
        val label = cosDisplayName?.trim()?.takeIf { it.isNotEmpty() && it.none { c -> c == ']' || c == '\n' || c == '\r' } } ?: "Chief of Staff"
        // A hand-typed CoS tag (any label) is kept as is, and the structured mention reuses ITS label: Autopilot requires the
        // structured label to equal the visible canonical token's label exactly.
        val existing = captureToken.findAll(trimmed).firstOrNull { it.groupValues[2] == "agent" && it.groupValues[3] == cosNpub }
        if (existing != null) return trimmed to listOf(PersonalInboxMention("agent", cosNpub, existing.groupValues[1]))
        return "@[$label](mention:agent:$cosNpub) $trimmed" to listOf(PersonalInboxMention("agent", cosNpub, label))
    }

    /** A capture's references as the user's picks left them in the body: every canonical token, any kind, once each. */
    fun captureReferences(body: String): List<PersonalInboxMention> {
        val seen = mutableSetOf<String>()
        return captureToken.findAll(body).mapNotNull { m ->
            val (label, kind, id) = m.destructured
            val type = studio.otherstuff.ambulando.core.chat.MentionType.fromRaw(kind)?.raw ?: kind
            if (seen.add("$type:$id")) PersonalInboxMention(type, id, label) else null
        }.toList()
    }

    private val captureToken = Regex("@\\[([^\\]]+)\\]\\(mention:([A-Za-z_][A-Za-z0-9_-]*):([^)\\s]+)\\)")

    /** A capture as a card shows it: every canonical token (any kind) as a friendly `@Name`. The stored body is never rewritten. */
    fun friendlyCaptureBody(body: String): String = captureToken.replace(body) { "@" + it.groupValues[1] }

    /** Agents tagged inside the thought other than the bound Chief of Staff: carried as context only, never dispatched. */
    fun contextAgents(body: String, cosNpub: String?): List<PersonalInboxMention> =
        captureReferences(body).filter { it.type == "agent" && it.npub != cosNpub }

    /** The durable outbox payload: canonical wire text plus the references derived from it, so a retry sends exactly what was saved. */
    /** Keep the intended recipient with the original operation, even when a retry runs on a later session. */
    fun pinRecipient(payload: String, npub: String?): String =
        JsonObject(Json.parseToJsonElement(payload).jsonObject + ("personal_recipient" to JsonPrimitive(npub.orEmpty()))).toString()

    fun verifyRecipient(payload: String, npub: String?) {
        val pinned = Json.parseToJsonElement(payload).jsonObject["personal_recipient"] as? JsonPrimitive
        if (pinned?.isString != true || pinned.content != npub.orEmpty()) throw PersonalInboxValidationException("personal_recipient_changed")
    }

    fun captureOutboxPayload(canonicalText: String, operationId: String, capturedAt: String): String = buildJsonObject {
        put("raw_text", canonicalText)
        put("operation_id", operationId)
        put("captured_at", capturedAt)
        put("references", JsonArray(captureReferences(canonicalText).map { r ->
            buildJsonObject { put("type", r.type); put("id", r.npub); put("label", r.label) }
        }))
    }.toString()

    /** Strips leading CoS routing tag for clean capture card presentation while preserving the human thought. */
    fun displayCaptureBody(body: String, cosNpub: String?): String {
        if (cosNpub == null) return body.trim()
        val pattern = Regex("^@\\[[^\\]]+\\]\\(mention:agent:${Regex.escape(cosNpub)}\\)\\s*")
        return body.trim().replaceFirst(pattern, "").trim().ifEmpty { body.trim() }
    }

    fun buildChatHandoffPayload(
        captureBody: String,
        cosNpub: String,
        cosDisplayName: String?,
    ): Pair<String, List<PersonalInboxMention>> {
        val label = cosDisplayName?.trim()?.takeIf { it.isNotEmpty() && it.none { c -> c == ']' || c == '\n' || c == '\r' } } ?: "Chief of Staff"
        val clean = displayCaptureBody(captureBody, cosNpub)
        val body = "@[$label](mention:agent:$cosNpub) Let's talk through this capture from my Inbox:\n\n$clean"
        return body to listOf(PersonalInboxMention("agent", cosNpub, label))
    }

    fun parseMentionsJson(json: String): List<PersonalInboxMention> = runCatching {
        TowerJson.parseToJsonElement(json).jsonArray.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val t = o.string("type") ?: return@mapNotNull null
            val n = o.string("npub") ?: return@mapNotNull null
            val l = o.string("label") ?: return@mapNotNull null
            PersonalInboxMention(t, n, l)
        }
    }.getOrDefault(emptyList())

    fun encodeMentionsJson(mentions: List<PersonalInboxMention>): String =
        JsonArray(mentions.map { m ->
            buildJsonObject {
                put("type", m.type)
                put("npub", m.npub)
                put("label", m.label)
            }
        }).toString()

    fun resolveRuntimeKind(assignment: studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffAssignment?): String? {
        if (assignment == null || !assignment.isAssigned) return null
        val explicit = (assignment.extra["runtime_kind"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
        if (explicit == "cloud" || explicit == "autopilot") return explicit
        if (assignment.runtimeBinding != null) return "autopilot"
        return null
    }

    data class SelectionOutboxEnvelope(
        val capture: PersonalInboxCapture,
        val proposal: PersonalInboxProposal?,
        val option: PersonalInboxOption,
    )

    fun encodeSelectionOutboxPayload(
        capture: PersonalInboxCapture,
        proposal: PersonalInboxProposal?,
        option: PersonalInboxOption,
    ): String = buildJsonObject {
        put("capture", buildJsonObject {
            put("id", capture.id)
            put("workspace_id", capture.workspaceId)
            put("channel_id", capture.channelId)
            put("source_message_id", capture.sourceMessageId)
            put("source_thread_id", capture.sourceThreadId)
            put("source_row_version", capture.sourceRowVersion)
            put("captured_at", capture.capturedAt)
            put("processing_generation", capture.processingGeneration)
            put("disposition", capture.disposition)
            put("active_proposal_id", capture.activeProposalId?.let(::JsonPrimitive) ?: JsonNull)
            put("active_selection_id", capture.activeSelectionId?.let(::JsonPrimitive) ?: JsonNull)
            put("active_handoff_id", capture.activeHandoffId?.let(::JsonPrimitive) ?: JsonNull)
            put("processed_at", capture.processedAt?.let(::JsonPrimitive) ?: JsonNull)
            put("row_version", capture.rowVersion)
        })
        if (proposal != null) {
            put("proposal", buildJsonObject {
                put("id", proposal.id)
                put("workspace_id", proposal.workspaceId)
                put("capture_item_id", proposal.captureItemId)
                put("processing_generation", proposal.processingGeneration)
                put("source_message_id", proposal.sourceMessageId)
                put("source_row_version", proposal.sourceRowVersion)
                put("assignment_revision", proposal.assignmentRevision)
                put("created_by_actor_id", proposal.createdByActorId)
                put("preparing_actor_npub", proposal.preparingActorNpub)
                put("contract_version", proposal.contractVersion)
                put("skill_version", proposal.skillVersion)
                put("interpretation", proposal.interpretation)
                put("commentary_message_id", proposal.commentaryMessageId?.let(::JsonPrimitive) ?: JsonNull)
                put("topics_evidence_json", proposal.topicsEvidenceJson)
                put("coverage_gaps_json", proposal.coverageGapsJson)
                put("content_sha256", proposal.contentSha256)
            })
        } else {
            put("proposal", JsonNull)
        }
        put("option", buildJsonObject {
            put("id", option.id)
            put("proposal_id", option.proposalId)
            put("option_key", option.optionKey)
            put("presentation_order", option.presentationOrder)
            put("is_recommendation", option.isRecommendation)
            put("is_chat_handoff", option.isChatHandoff)
            put("label", option.label)
            put("rationale", option.rationale?.let(::JsonPrimitive) ?: JsonNull)
            put("action_kind", option.actionKind)
            put("payload_version", option.payloadVersion)
            put("destination_scope_id", option.destinationScopeId?.let(::JsonPrimitive) ?: JsonNull)
            put("destination_channel_id", option.destinationChannelId?.let(::JsonPrimitive) ?: JsonNull)
            put("destination_thread_id", option.destinationThreadId?.let(::JsonPrimitive) ?: JsonNull)
            put("destination_label", option.destinationLabel)
            put("prepared_body", option.preparedBody)
            put("prepared_mentions_json", encodeMentionsJson(option.preparedMentions))
            put("action_payload_json", option.actionPayloadJson)
            put("referenced_sources_json", option.referencedSourcesJson)
            put("preconditions_json", option.preconditionsJson)
        })
    }.toString()

    fun decodeSelectionOutboxPayload(payloadJson: String): SelectionOutboxEnvelope? = runCatching {
        val root = TowerJson.parseToJsonElement(payloadJson).jsonObject
        val c = root.obj("capture") ?: return@runCatching null
        val o = root.obj("option") ?: return@runCatching null
        val capture = PersonalInboxCapture(
            id = c.string("id") ?: return@runCatching null,
            workspaceId = c.string("workspace_id") ?: return@runCatching null,
            channelId = c.string("channel_id") ?: return@runCatching null,
            sourceMessageId = c.string("source_message_id") ?: return@runCatching null,
            sourceThreadId = c.string("source_thread_id") ?: return@runCatching null,
            sourceRowVersion = flexibleLong(c["source_row_version"]) ?: 1L,
            capturedAt = c.string("captured_at") ?: "",
            processingGeneration = flexibleLong(c["processing_generation"]) ?: 1L,
            disposition = c.string("disposition") ?: "active",
            activeProposalId = c.string("active_proposal_id"),
            activeSelectionId = c.string("active_selection_id"),
            activeHandoffId = c.string("active_handoff_id"),
            processedAt = c.string("processed_at"),
            rowVersion = flexibleLong(c["row_version"]) ?: 1L,
        )
        val option = PersonalInboxOption(
            id = o.string("id") ?: return@runCatching null,
            proposalId = o.string("proposal_id") ?: "",
            optionKey = o.string("option_key") ?: return@runCatching null,
            presentationOrder = o["presentation_order"]?.jsonPrimitive?.intOrNull ?: 1,
            isRecommendation = o.bool("is_recommendation") == true,
            isChatHandoff = o.bool("is_chat_handoff") == true,
            label = o.string("label") ?: "",
            rationale = o.string("rationale"),
            actionKind = o.string("action_kind") ?: return@runCatching null,
            payloadVersion = o["payload_version"]?.jsonPrimitive?.intOrNull ?: 1,
            destinationScopeId = o.string("destination_scope_id"),
            destinationChannelId = o.string("destination_channel_id"),
            destinationThreadId = o.string("destination_thread_id"),
            destinationLabel = o.string("destination_label") ?: "",
            preparedBody = o.string("prepared_body") ?: "",
            preparedMentions = parseMentionsJson(o.string("prepared_mentions_json") ?: "[]"),
            actionPayloadJson = o.string("action_payload_json") ?: "{}",
            referencedSourcesJson = o.string("referenced_sources_json") ?: "[]",
            preconditionsJson = o.string("preconditions_json") ?: "{}",
        )
        val p = root.obj("proposal")
        val proposal = p?.let {
            PersonalInboxProposal(
                id = it.string("id") ?: return@runCatching null,
                workspaceId = it.string("workspace_id") ?: capture.workspaceId,
                captureItemId = it.string("capture_item_id") ?: capture.id,
                processingGeneration = flexibleLong(it["processing_generation"]) ?: capture.processingGeneration,
                sourceMessageId = it.string("source_message_id") ?: capture.sourceMessageId,
                sourceRowVersion = flexibleLong(it["source_row_version"]) ?: capture.sourceRowVersion,
                assignmentRevision = flexibleLong(it["assignment_revision"]) ?: 0L,
                createdByActorId = it.string("created_by_actor_id") ?: "",
                preparingActorNpub = it.string("preparing_actor_npub") ?: "",
                contractVersion = it["contract_version"]?.jsonPrimitive?.intOrNull ?: PERSONAL_INBOX_CONTRACT_VERSION,
                skillVersion = it.string("skill_version") ?: PERSONAL_INBOX_SKILL_VERSION,
                interpretation = it.string("interpretation") ?: "",
                commentaryMessageId = it.string("commentary_message_id"),
                topicsEvidenceJson = it.string("topics_evidence_json") ?: "[]",
                coverageGapsJson = it.string("coverage_gaps_json") ?: "[]",
                contentSha256 = it.string("content_sha256") ?: "",
                options = listOf(option),
            )
        }
        SelectionOutboxEnvelope(capture, proposal, option)
    }.getOrNull()

    private fun parseJsonElementOrEmptyObject(json: String): JsonElement =
        runCatching { TowerJson.parseToJsonElement(json) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())

    private fun parseJsonElementOrEmptyArray(json: String): JsonArray =
        runCatching { TowerJson.parseToJsonElement(json) as? JsonArray }.getOrNull() ?: JsonArray(emptyList())
}
