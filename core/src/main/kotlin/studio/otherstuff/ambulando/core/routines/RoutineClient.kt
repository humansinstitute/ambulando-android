package studio.otherstuff.ambulando.core.routines

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import studio.otherstuff.ambulando.core.appdata.RoutinesSchema
import studio.otherstuff.ambulando.core.appdata.TypedInboxInstaller
import studio.otherstuff.ambulando.core.appdata.TypedInboxTables
import studio.otherstuff.ambulando.core.appdata.TypedRowOp
import studio.otherstuff.ambulando.core.appdata.TypedWrite
import studio.otherstuff.ambulando.core.appdata.matchesTypedProfile
import studio.otherstuff.ambulando.core.chat.members
import studio.otherstuff.ambulando.core.crypto.IdentityError
import studio.otherstuff.ambulando.core.crypto.NIP98
import studio.otherstuff.ambulando.core.nostr.NostrEventTemplate
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.TowerAPI
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerError
import studio.otherstuff.ambulando.core.transport.isUUID
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import studio.otherstuff.ambulando.core.transport.string
import java.time.Instant
import java.util.Base64
import java.util.UUID

class RoutineClientException(val code: String, message: String = code) : Exception(message, null, false, false)

sealed interface RoutineProfileStatus {
    data object Ready : RoutineProfileStatus
    data object NeedsSchemaUpgrade : RoutineProfileStatus
    data object EncryptedWorkspaceUnsupported : RoutineProfileStatus
    data class Unavailable(val code: String) : RoutineProfileStatus
}

sealed interface RoutineTestRunResult {
    data class Admitted(val occurrenceId: String) : RoutineTestRunResult
    data class RequiresEnrolledDevice(val deviceName: String?, val reason: String) : RoutineTestRunResult
    data class Blocked(val reason: String) : RoutineTestRunResult
}

/**
 * Signed App Data v5 (manifest v6) + Routine execution/devices/admission client for one workspace boundary.
 * Mirrors Mac's `RoutineReview.swift` security checks, allowlists, and `channel_approval_v1` enforcement.
 */
class RoutineClient(
    private val client: TowerClient,
    private val workspaceId: String,
    private val appNpub: String,
    private val signerNpub: String,
) {
    private val base = "/api/v5/workspaces/${workspaceId.lowercase()}/apps/$appNpub"
    private val tables = TypedInboxTables(client, workspaceId, appNpub, RoutinesSchema.VERSION)

    suspend fun verifyProfile(): RoutineProfileStatus {
        val encResp = client.exchange(
            method = "GET",
            path = "/api/v4/flightdeck-pg/workspaces/${workspaceId.lowercase()}/encryption/state",
            appNpub = appNpub,
            jsonBody = null,
        )
        if (encResp.status !in 200..299) {
            return RoutineProfileStatus.Unavailable(parseJsonObjectOrNull(encResp.body)?.string("code") ?: "http_${encResp.status}")
        }
        val encObj = parseJsonObjectOrNull(encResp.body)
        if (encObj?.string("workspace_id") != workspaceId || encObj.string("mode") != "standard") {
            return RoutineProfileStatus.EncryptedWorkspaceUnsupported
        }
        val discoveryResp = client.exchange("GET", "$base/capabilities", null, null)
        val discovery = parseJsonObjectOrNull(discoveryResp.body)
        if (discoveryResp.status == 404 && discovery?.string("code") == "not_installed") {
            return RoutineProfileStatus.NeedsSchemaUpgrade
        }
        if (discoveryResp.status !in 200..299 || discovery == null) {
            return RoutineProfileStatus.Unavailable(discovery?.string("code") ?: "http_${discoveryResp.status}")
        }
        val storageVer = discovery.string("storage_manifest_version")?.toLongOrNull()
        if (storageVer != null && storageVer < RoutinesSchema.VERSION) {
            return RoutineProfileStatus.NeedsSchemaUpgrade
        }
        val v6Resp = client.exchange(
            method = "GET",
            path = "$base/capabilities",
            appNpub = null,
            jsonBody = null,
            extraHeaders = mapOf(TypedInboxInstaller.PROFILE_HEADER to RoutinesSchema.VERSION.toString()),
        )
        val caps = parseJsonObjectOrNull(v6Resp.body) ?: return RoutineProfileStatus.Unavailable("http_${v6Resp.status}")
        val hasApprovalFeature = (caps["features"] as? JsonArray)?.contains(JsonPrimitive("channel_approval_v1")) == true
        val ok = v6Resp.status in 200..299 &&
            hasApprovalFeature &&
            caps.matchesTypedProfile(
                read = RoutinesSchema.VERSION,
                digest = RoutinesSchema.SHA256,
                storage = RoutinesSchema.VERSION,
                sha = RoutinesSchema.SHA256,
                required = RoutineLibrary.TABLE_NAMES,
            )
        return if (ok) RoutineProfileStatus.Ready else RoutineProfileStatus.Unavailable("routine_profile_unavailable")
    }

    private suspend fun requireVerifiedProfile() {
        when (val status = verifyProfile()) {
            RoutineProfileStatus.Ready -> return
            RoutineProfileStatus.NeedsSchemaUpgrade -> throw RoutineClientException("routine_schema_upgrade_required")
            RoutineProfileStatus.EncryptedWorkspaceUnsupported -> throw RoutineClientException("standard_workspace_required")
            is RoutineProfileStatus.Unavailable -> throw RoutineClientException(status.code)
        }
    }

    suspend fun fetchLibrary(includeHistory: Boolean = true): RoutineLibrary {
        requireVerifiedProfile()
        val members = runCatching { TowerAPI(client).members(workspaceId, appNpub) }.getOrNull()
        val me = members?.filter {
            it.workspaceId == workspaceId && it.npub == signerNpub && !it.isAgent
        }
        val viewerActorId = if (me?.size == 1) me.single().actorId else null

        val rawTables = linkedMapOf<String, List<JsonObject>>()
        for (name in RoutineLibrary.TABLE_NAMES) {
            currentCoroutineContext().ensureActive()
            rawTables[name] = tables.rows(name)
        }

        val devices = runCatching { fetchDevicesVerified() }.getOrDefault(emptyList())
        val historyByChannel = linkedMapOf<String, RoutineHistoryPage>()
        if (includeHistory) {
            val channels = rawTables["routines"].orEmpty().mapNotNullTo(linkedSetOf()) { it.string("container_id") }
            for (channelId in channels.sorted()) {
                currentCoroutineContext().ensureActive()
                runCatching { fetchHistoryVerified(channelId, cursor = null) }
                    .getOrNull()?.let { historyByChannel[channelId] = it }
            }
        }
        // Only Routines with an approved version can be assigned; an unreachable head stays "not checked".
        val approvedRoutines = RoutineLibrary.build(workspaceId, rawTables, viewerActorId).let { lib ->
            lib.routines.filter { r -> lib.versionsByRoutine[r.id].orEmpty().any { lib.proposals[it.id]?.decisionId != null } }
        }
        val heads = linkedMapOf<String, RoutineAssignmentHead?>()
        for (routine in approvedRoutines) {
            currentCoroutineContext().ensureActive()
            runCatching { RoutineAssignmentHead.parse(inspectHead(routine.channelId, routine.id), routine.channelId, routine.id) }
                .onSuccess { heads[routine.id] = it }
        }
        return RoutineLibrary.build(
            workspaceId = workspaceId,
            tables = rawTables,
            viewerActorId = viewerActorId,
            devices = devices,
            ledgerHistory = historyByChannel,
            assignmentHeads = heads,
        )
    }

    /** The latest `/execution` event for a Routine (`inspect` needs only channel read access). */
    private suspend fun inspectHead(channelId: String, routineId: String): JsonElement {
        val (status, resp) = routinePost(inspectBody(channelId, routineId))
        if (status != 200) throw RoutineClientException("routine_ledger_unavailable")
        val obj = parseJsonObjectOrNull(resp) ?: throw RoutineClientException("routine_ledger_unavailable")
        return obj["head"] ?: JsonNull
    }

    private fun inspectBody(channelId: String, routineId: String): ByteArray = RoutineCanonicalJson.encode(
        JsonObject(
            mapOf(
                "intent" to JsonObject(
                    linkedMapOf(
                        "action" to JsonPrimitive("inspect"),
                        "channel_id" to JsonPrimitive(channelId),
                        "subject_id" to JsonPrimitive(routineId),
                    ),
                ),
            ),
        ),
    ).encodeToByteArray()

    suspend fun fetchDevices(): List<WorkspaceRoutineDevice> {
        requireVerifiedProfile()
        return fetchDevicesVerified()
    }

    private suspend fun fetchDevicesVerified(): List<WorkspaceRoutineDevice> {
        val body = RoutineCanonicalJson.encode(
            JsonObject(mapOf("intent" to JsonObject(mapOf("action" to JsonPrimitive("list"))))),
        ).encodeToByteArray()
        val (status, respBytes) = routinePost(body, devices = true)
        if (status != 200) throw RoutineClientException("device_list_unavailable")
        val obj = parseJsonObjectOrNull(respBytes) ?: throw RoutineClientException("device_list_unavailable")
        val rows = obj["devices"] as? JsonArray ?: throw RoutineClientException("device_list_unavailable")
        val parsed = rows.map { WorkspaceRoutineDevice.parse(it.jsonObject) }
        if (parsed.map { it.id }.toSet().size != parsed.size) throw RoutineClientException("invalid_device")
        return parsed
    }

    suspend fun fetchHistory(channelId: String, cursor: String? = null): RoutineHistoryPage {
        requireVerifiedProfile()
        return fetchHistoryVerified(channelId, cursor)
    }

    private suspend fun fetchHistoryVerified(channelId: String, cursor: String?): RoutineHistoryPage {
        if (!isUUID(channelId) || (cursor != null && !isUUID(cursor))) {
            throw RoutineClientException("routine_scope_mismatch")
        }
        val fields = linkedMapOf<String, JsonElement>(
            "action" to JsonPrimitive("history"),
            "channel_id" to JsonPrimitive(channelId),
            "limit" to JsonPrimitive(10),
        )
        if (cursor != null) fields["cursor"] = JsonPrimitive(cursor)
        val body = RoutineCanonicalJson.encode(JsonObject(fields)).encodeToByteArray()
        val (status, respBytes) = routinePost(body, history = true)
        if (status != 200) throw RoutineClientException("routine_history_unavailable")
        val page = parseJsonObjectOrNull(respBytes) ?: throw RoutineClientException("invalid_history")
        val rawItems = page["items"] as? JsonArray ?: throw RoutineClientException("invalid_history")
        if (rawItems.size > 10) throw RoutineClientException("invalid_history")
        val items = rawItems.map { el ->
            val obj = el as? JsonObject ?: throw RoutineClientException("invalid_history")
            parseLedgerHistoryItem(workspaceId, appNpub, channelId, obj)
        }
        return RoutineHistoryPage(
            channelId = channelId,
            items = items,
            nextCursor = page.string("next_cursor"),
        )
    }

    /**
     * Creates a new Routine or saves a new version of an existing Routine (draft or proposed) using the
     * canonical v6 atomic batch. Preserves unknown fields and never writes `routine_decisions`.
     */
    suspend fun saveRoutine(draft: RoutineDraft, proposed: Boolean): RoutineSaveBatch {
        requireVerifiedProfile()
        val batch = RoutineCodec.buildSaveOperations(draft, proposed = proposed)
        val mutationId = UUID.randomUUID().toString().lowercase()
        when (val write = tables.batch(mutationId, batch.ops)) {
            is TypedWrite.Committed -> {
                val readVersion = tables.read("routine_versions", batch.versionId)
                    ?: throw RoutineClientException("write_unconfirmed")
                if (readVersion.string("definition_sha256") != batch.definitionSha256 ||
                    readVersion.string("routine_id") != batch.routineId
                ) {
                    throw RoutineClientException("write_unconfirmed")
                }
                if (proposed) {
                    val readEdition = tables.read("routine_editions", batch.versionId)
                    val payload = readEdition?.get("payload") as? JsonObject
                        ?: throw RoutineClientException("write_unconfirmed")
                    if (RoutineCodec.definitionSha256(payload) != batch.definitionSha256) {
                        throw RoutineClientException("write_unconfirmed")
                    }
                }
                return batch
            }
            is TypedWrite.Conflict -> throw RoutineClientException(write.code ?: "routine_conflict")
            is TypedWrite.Failed -> throw RoutineClientException(write.code ?: "http_${write.status}")
        }
    }

    /**
     * Enables (`active`) or disables (`paused`) a Routine's `routines.state` row with CAS `expectedRowVersion`.
     */
    suspend fun setRoutineEnabled(routine: RoutineRecord, enabled: Boolean): RoutineRecord {
        requireVerifiedProfile()
        val targetState = if (enabled) "active" else "paused"
        val op = TypedRowOp(
            table = "routines",
            key = routine.id,
            kind = "update",
            expectedRowVersion = routine.rowVersion.toString(),
            data = JsonObject(mapOf("state" to JsonPrimitive(targetState))),
        )
        val mutationId = UUID.randomUUID().toString().lowercase()
        when (val write = tables.write(op, mutationId)) {
            is TypedWrite.Committed -> {
                val updated = tables.read("routines", routine.id) ?: throw RoutineClientException("write_unconfirmed")
                if (updated.string("state") != targetState) throw RoutineClientException("write_unconfirmed")
                return routine.copy(
                    state = targetState,
                    rowVersion = studio.otherstuff.ambulando.core.transport.flexibleLong(updated["row_version"]) ?: (routine.rowVersion + 1),
                    updatedAt = updated.string("updated_at") ?: routine.updatedAt,
                    raw = updated,
                )
            }
            is TypedWrite.Conflict -> throw RoutineClientException(write.code ?: "routine_conflict")
            is TypedWrite.Failed -> throw RoutineClientException(write.code ?: "http_${write.status}")
        }
    }

    /**
     * Approves an exact verified proposal under v6 `channel_approval_v1` (separate human reviewer with grant only).
     */
    suspend fun approveProposal(proposal: RoutineProposal): RoutineLibrary {
        val fresh = fetchLibrary(includeHistory = false)
        val current = fresh.proposals[proposal.versionId]
        if (current == null || current.digest != proposal.digest || !current.canApprove) {
            throw RoutineClientException("review_changed")
        }
        val decisionId = UUID.randomUUID().toString().lowercase()
        val op = current.decisionOperation(decisionId)
        val mutationId = UUID.randomUUID().toString().lowercase()
        when (val write = tables.write(op, mutationId)) {
            is TypedWrite.Committed -> {
                val row = tables.read("routine_decisions", decisionId)
                    ?: throw RoutineClientException("decision_unconfirmed")
                if (row.string("id") != decisionId ||
                    row.string("workspace_id") != workspaceId ||
                    row.string("container_id") != current.channelId ||
                    row.string("version_id") != current.versionId ||
                    row.string("payload_sha256") != current.digest
                ) {
                    throw RoutineClientException("decision_unconfirmed")
                }
                return fetchLibrary(includeHistory = true)
            }
            is TypedWrite.Conflict -> throw RoutineClientException(write.code ?: "review_denied")
            is TypedWrite.Failed -> throw RoutineClientException(write.code ?: "http_${write.status}")
        }
    }

    /**
     * Grants channel reviewer authority (`routine_assignments`) to another human member (never self-grant).
     */
    suspend fun grantReviewer(channelId: String, reviewerNpub: String) {
        if (!isUUID(channelId) || reviewerNpub == signerNpub || !NostrKeys.isValidNpub(reviewerNpub)) {
            throw RoutineClientException("review_denied")
        }
        requireVerifiedProfile()
        val members = TowerAPI(client).members(workspaceId, appNpub)
        val matches = members.filter { it.workspaceId == workspaceId && !it.isAgent && it.npub == reviewerNpub }
        val actorId = matches.singleOrNull()?.actorId ?: throw RoutineClientException("review_denied")
        val grantId = UUID.randomUUID().toString().lowercase()
        val op = TypedRowOp(
            table = "routine_assignments",
            key = grantId,
            kind = "insert",
            expectedRowVersion = "0",
            data = JsonObject(mapOf("grantee_id" to JsonPrimitive(actorId))),
            container = channelId,
        )
        when (val write = tables.batch(UUID.randomUUID().toString().lowercase(), listOf(op))) {
            is TypedWrite.Committed -> {
                val exists = tables.rows("routine_assignments").any {
                    it.string("id") == grantId &&
                        it.string("container_id") == channelId &&
                        it.string("grantee_id") == actorId
                }
                if (!exists) throw RoutineClientException("grant_unconfirmed")
            }
            is TypedWrite.Conflict -> throw RoutineClientException(write.code ?: "review_denied")
            is TypedWrite.Failed -> throw RoutineClientException(write.code ?: "http_${write.status}")
        }
    }

    /**
     * Assigns an approved proposal to its enrolled Routine device on `/execution` (with predecessor & live-lease check).
     */
    suspend fun assignProposal(proposal: RoutineProposal, expectedPreviousHeadId: String? = null, replaceCurrent: Boolean = false) {
        val library = fetchLibrary(includeHistory = false)
        val current = library.proposals[proposal.versionId]
        val decisionId = current?.decisionId ?: throw RoutineClientException("review_changed")
        val decisionRow = library.rawTables["routine_decisions"].orEmpty().firstOrNull { it.string("id") == decisionId }
            ?: throw RoutineClientException("review_changed")
        val grantId = decisionRow.string("grant_id") ?: throw RoutineClientException("review_changed")
        val reviewer = decisionRow.string("created_by_actor_id") ?: throw RoutineClientException("review_changed")
        if (current.authorActorId == reviewer) throw RoutineClientException("review_changed")

        val deviceId = current.draft.deviceId
        val inspectBody = inspectBody(current.channelId, current.routineId)
        val (inspectStatus, inspectResp) = routinePost(inspectBody)
        if (inspectStatus != 200) throw RoutineClientException("routine_ledger_unavailable")
        val head = parseJsonObjectOrNull(inspectResp)?.get("head") ?: JsonNull
        // Replacing is an explicit user confirmation of the head just inspected; a live lease or the same decision still refuses.
        val expected = expectedPreviousHeadId ?: if (replaceCurrent) (head as? JsonObject)?.string("id") else null
        val predecessor = resolveAssignmentPredecessor(head, expected, decisionId)

        val assignIntent = linkedMapOf<String, JsonElement>(
            "action" to JsonPrimitive("assign"),
            "binding_id" to JsonPrimitive(deviceId),
            "channel_id" to JsonPrimitive(current.channelId),
            "decision_id" to JsonPrimitive(decisionId),
            "family" to JsonPrimitive("routine_decisions"),
            "grant_id" to JsonPrimitive(grantId),
            "payload_sha256" to JsonPrimitive(current.digest),
            "previous_id" to (predecessor?.let { JsonPrimitive(it) } ?: JsonNull),
            "subject_field" to JsonPrimitive("routine_id"),
            "subject_id" to JsonPrimitive(current.routineId),
            "version_id" to JsonPrimitive(current.versionId),
        )
        val assignBody = RoutineCanonicalJson.encode(JsonObject(mapOf("intent" to JsonObject(assignIntent)))).encodeToByteArray()
        val (assignStatus, assignResp) = routinePost(assignBody)
        if (assignStatus != 200) {
            throw RoutineClientException(parseJsonObjectOrNull(assignResp)?.string("code") ?: "assignment_unconfirmed")
        }
        val eventId = parseJsonObjectOrNull(assignResp)?.string("id")
        val (verifyStatus, verifyResp) = routinePost(inspectBody)
        val newHeadId = (parseJsonObjectOrNull(verifyResp)?.get("head") as? JsonObject)?.string("id")
        if (verifyStatus != 200 || eventId == null || eventId != newHeadId) {
            throw RoutineClientException("assignment_unconfirmed")
        }
    }

    /**
     * Triggers an immediate Test Run when the approved Routine authorizes the viewer (via an `api` trigger on
     * `/execution/admission`). If the Routine only has Mac-executor `manual`/`schedule` triggers, reports
     * truthfully without faking execution or bypassing approval.
     */
    suspend fun requestTestRun(
        library: RoutineLibrary,
        routine: RoutineRecord,
        proposal: RoutineProposal?,
        inputs: JsonObject = JsonObject(emptyMap()),
    ): RoutineTestRunResult {
        if (!routine.isEnabled) {
            return RoutineTestRunResult.Blocked("Routine is paused. Enable it before running.")
        }
        if (proposal == null) {
            return RoutineTestRunResult.Blocked("Propose this draft and have it approved before running.")
        }
        if (proposal.decisionId == null) {
            return RoutineTestRunResult.Blocked("Approval is required before this version can run (no self-approval bypass).")
        }
        val viewerId = library.viewerActorId
        val apiTrigger = proposal.draft.extraTriggers.firstOrNull { trigger ->
            trigger.kind == RoutineTriggerKind.API &&
                RoutineCanonicalJson.parseObjectOrNull(trigger.configJson)?.string("actor_id") == viewerId
        }
        if (apiTrigger == null) {
            val deviceName = library.devices.firstOrNull { it.id == proposal.draft.deviceId }?.name
            return RoutineTestRunResult.RequiresEnrolledDevice(
                deviceName = deviceName,
                reason = "Test runs for this Routine start on ${deviceName ?: "its Routine Mac"}: open the Routine in Ambulando there and use Test run under Run on this Mac. To start runs from Android, approve an API trigger for your account and turn on automatic runs on that Mac.",
            )
        }
        requireVerifiedProfile()
        val admitPayload = JsonObject(
            linkedMapOf(
                "action" to JsonPrimitive("admit"),
                "channel_id" to JsonPrimitive(proposal.channelId),
                "inputs" to inputs,
                "source_id" to JsonPrimitive(UUID.randomUUID().toString().lowercase()),
                "subject_id" to JsonPrimitive(proposal.routineId),
                "trigger_key" to JsonPrimitive(apiTrigger.triggerKey),
                "version_id" to JsonPrimitive(proposal.versionId),
            ),
        )
        val (status, respBytes) = routinePost(RoutineCanonicalJson.encode(admitPayload).encodeToByteArray(), history = true)
        val obj = parseJsonObjectOrNull(respBytes)
        if (status !in 200..299 || obj == null) {
            return RoutineTestRunResult.Blocked(obj?.string("code") ?: "http_$status")
        }
        val occurrenceId = obj.string("occurrence_id") ?: return RoutineTestRunResult.Blocked("invalid_admission")
        return RoutineTestRunResult.Admitted(occurrenceId)
    }

    /**
     * Scoped, tightly allowlisted POST helper for `/execution`, `/execution/admission`, and `/execution/devices`.
     * Keeps the general `TowerOrigin.APP_DATA_PATH` allowlist closed.
     */
    internal suspend fun routinePost(
        body: ByteArray,
        history: Boolean = false,
        devices: Boolean = false,
    ): Pair<Int, ByteArray> {
        val signer = client.signer ?: throw IdentityError.Locked
        if (!BASE_PATTERN.matches(base) || body.size > 8192) throw TowerError.UnsafePath
        if (!client.origin.isFips && !client.origin.url.startsWith("https://")) throw TowerError.UnsafePath
        val fields = parseJsonObjectOrNull(body) ?: throw TowerError.UnsafePath
        val intent = if (history) fields else (fields["intent"] as? JsonObject) ?: throw TowerError.UnsafePath
        val action = intent.string("action") ?: throw TowerError.UnsafePath
        if (devices) {
            if (history || action !in setOf("challenge", "list", "enroll", "add_group", "remove_group", "revoke")) {
                throw TowerError.UnsafePath
            }
        } else {
            val channelId = intent.string("channel_id") ?: throw TowerError.UnsafePath
            if (!isUUID(channelId)) throw TowerError.UnsafePath
            val allowed = if (history) setOf("history", "admit", "read") else setOf("binding", "inspect", "enroll", "assign")
            if (action !in allowed) throw TowerError.UnsafePath
        }
        val suffix = when {
            devices -> "/execution/devices"
            history -> "/execution/admission"
            else -> "/execution"
        }
        val url = "${client.origin.url}$base$suffix"
        val tags = NIP98.tags(url, "POST", body) + listOf(listOf("nonce", UUID.randomUUID().toString().lowercase()))
        val event = signer.sign(NostrEventTemplate(NIP98.KIND, tags, ""))
        val auth = "Nostr " + Base64.getEncoder().encodeToString(event.toJson().toByteArray(Charsets.UTF_8))
        val headers = linkedMapOf(
            "Authorization" to auth,
            "Accept" to "application/json",
            "Content-Type" to "application/json",
            TypedInboxInstaller.PROFILE_HEADER to RoutinesSchema.VERSION.toString(),
        )
        currentCoroutineContext().ensureActive()
        val response = client.transport.send(HttpRequest("POST", url, headers, body))
        currentCoroutineContext().ensureActive()
        return response.status to response.body
    }

    companion object {
        private val BASE_PATTERN = Regex(
            "^/api/v5/workspaces/[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}/apps/npub1[023456789acdefghjklmnpqrstuvwxyz]+$",
        )

        internal fun resolveAssignmentPredecessor(
            head: JsonElement,
            expected: String?,
            decisionId: String,
            now: Instant = Instant.now(),
        ): String? {
            if (head is JsonNull && expected == null) return null
            val headObj = head as? JsonObject ?: throw RoutineClientException("assignment_changed")
            val headId = headObj.string("id") ?: throw RoutineClientException("assignment_changed")
            if (expected == null || expected != expected.lowercase() || !isUUID(expected) || headId != expected) {
                throw RoutineClientException("assignment_changed")
            }
            val intent = headObj["intent"] as? JsonObject ?: throw RoutineClientException("assignment_changed")
            val action = intent.string("action") ?: throw RoutineClientException("assignment_changed")
            if (action !in setOf("assign", "complete", "claim", "renew", "cancel") || intent.string("decision_id") == decisionId) {
                throw RoutineClientException("assignment_changed")
            }
            if (action == "claim" || action == "renew") {
                val rawExpiry = headObj.string("expires_at") ?: throw RoutineClientException("live_lease")
                val expiry = runCatching { Instant.parse(rawExpiry) }.getOrNull() ?: throw RoutineClientException("live_lease")
                if (expiry.isAfter(now)) throw RoutineClientException("live_lease")
            }
            return expected
        }
    }
}
