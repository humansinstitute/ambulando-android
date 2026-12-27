package studio.otherstuff.ambulando.core.routines

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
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
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.TowerAPI
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerError
import studio.otherstuff.ambulando.core.transport.isUUID
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import studio.otherstuff.ambulando.core.transport.string
import studio.otherstuff.ambulando.core.transport.*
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
 * Uses the pinned v6 storage profile and signed execution ledger.
 */
class RoutineClient(
    private val client: TowerClient,
    private val workspaceId: String,
    private val appNpub: String,
    private val signerNpub: String,
) {
    private val base = "/api/v5/workspaces/${workspaceId.lowercase()}/apps/$appNpub"
    private val tables = TypedInboxTables(client, workspaceId, appNpub, RoutinesSchema.VERSION)

    private val localTables = TypedInboxTables(client, workspaceId, appNpub, LOCAL_VERSION)

    suspend fun verifyProfile(): RoutineProfileStatus = checkedProfile {}

    private suspend fun checkedProfile(local: () -> Unit): RoutineProfileStatus {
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
        if (storageVer in LOCAL_VERSION..12L) {
            val response = client.exchange("GET", "$base/capabilities", null, null,
                extraHeaders = mapOf(TypedInboxInstaller.PROFILE_HEADER to LOCAL_VERSION.toString()))
            if (response.status !in 200..299 || parseJsonObjectOrNull(response.body)?.matchesTypedProfile(
                    LOCAL_VERSION, RoutinesSchema.LOCAL_SHA, storageVer!!,
                    when (storageVer) {
                        12L -> RoutinesSchema.HISTORY_SHA
                        11L -> RoutinesSchema.QUICK_SHA
                        else -> RoutinesSchema.LOCAL_SHA
                    },
                    RoutineLibrary.TABLE_NAMES + listOf("routine_declarations", "routine_history")
                ) != true
            ) return RoutineProfileStatus.Unavailable("routine_profile_unavailable")
            local()
            return RoutineProfileStatus.Ready
        }
        val v6Resp = client.exchange(
            method = "GET",
            path = "$base/capabilities",
            appNpub = null,
            jsonBody = null,
            extraHeaders = mapOf(TypedInboxInstaller.PROFILE_HEADER to RoutinesSchema.VERSION.toString()),
        )
        val caps = parseJsonObjectOrNull(v6Resp.body) ?: return RoutineProfileStatus.Unavailable("http_${v6Resp.status}")
        // The v6 read profile stays supported when storage is v6 itself or the reviewed, bundled additive successor.
        val storages = listOf(RoutinesSchema.VERSION to RoutinesSchema.SHA256) +
            listOfNotNull(RoutinesSchema.approvals?.review?.let { it.version to it.sha256 }, RoutinesSchema.stepData?.review?.let { it.version to it.sha256 }, studio.otherstuff.ambulando.core.agentconfig.AgentConfigProfile.bundled?.let { it.version to it.sha256 })
        val ok = v6Resp.status in 200..299 && storages.any { (storage, sha) ->
            caps.matchesTypedProfile(
                read = RoutinesSchema.VERSION,
                digest = RoutinesSchema.SHA256,
                storage = storage,
                sha = sha,
                required = RoutineLibrary.TABLE_NAMES,
            )
        }
        return if (ok) RoutineProfileStatus.Ready else RoutineProfileStatus.Unavailable("routine_profile_unavailable")
    }

    private suspend fun requireVerifiedProfile(): Boolean {
        var local = false
        when (val status = checkedProfile { local = true }) {
            RoutineProfileStatus.Ready -> return local
            RoutineProfileStatus.NeedsSchemaUpgrade -> throw RoutineClientException("routine_schema_upgrade_required")
            RoutineProfileStatus.EncryptedWorkspaceUnsupported -> throw RoutineClientException("standard_workspace_required")
            is RoutineProfileStatus.Unavailable -> throw RoutineClientException(status.code)
        }
    }

    suspend fun fetchLibrary(includeHistory: Boolean = true, target: RoutineLink? = null): RoutineLibrary {
        val local = requireVerifiedProfile()
        val tables = if (local) localTables else this.tables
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

        if (local && includeHistory) rawTables["routine_history"] = tables.rows("routine_history")
        if (local) rawTables["routine_declarations"] = tables.rows("routine_declarations")
        val devices = runCatching { fetchDevicesVerified() }.getOrDefault(emptyList())
        val historyByChannel = linkedMapOf<String, RoutineHistoryPage>()
        if (includeHistory) {
            val channels = (rawTables["routines"].orEmpty() + rawTables["routine_versions"].orEmpty()).mapNotNullTo(linkedSetOf()) { it.string("container_id") }
            target?.let { channels.add(it.channel) }
            for (channelId in channels.sorted()) {
                currentCoroutineContext().ensureActive()
                var page = runCatching { fetchHistoryVerified(channelId, cursor = null) }.getOrNull() ?: continue
                historyByChannel[channelId] = page
                val visited = mutableSetOf<String>()
                while (target != null && target.channel == channelId && page.items.none { target.matches(it.toRunRecord()) }) {
                    val cursor = page.nextCursor ?: break
                    if (!visited.add(cursor)) throw RoutineClientException("invalid_history")
                    currentCoroutineContext().ensureActive()
                    val older = fetchHistoryVerified(channelId, cursor)
                    page = older.copy(items = (page.items + older.items).distinctBy { it.occurrenceId })
                    historyByChannel[channelId] = page
                }
            }
        }
        // Inspect verified editions regardless of historical review rows; an unreachable head stays "not checked".
        val assignableRoutines = RoutineLibrary.build(workspaceId, rawTables, viewerActorId).let { lib ->
            lib.routines.filter { r -> lib.assignable(r.id) != null }
        }
        val heads = linkedMapOf<String, RoutineAssignmentHead?>()
        for (routine in assignableRoutines) {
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
        return obj["head"] ?: throw RoutineClientException("invalid_head")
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

    /** The directory list without the Routines v6 profile check; callers verify their own profile first. */
    internal suspend fun fetchDevicesVerified(): List<WorkspaceRoutineDevice> {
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

    /** A separately confirmed action. A failed save must never cancel an assignment. */
    suspend fun cancelAssignment(routine: RoutineRecord, expectedHead: String) {
        requireVerifiedProfile()
        val head = RoutineAssignmentHead.parse(inspectHead(routine.channelId, routine.id), routine.channelId, routine.id)
        if (head == null || head.isCancelled || head.eventId != expectedHead)
            throw RoutineClientException("assignment_changed")
        if (postCancellation(routine, head) != 200 ||
            RoutineAssignmentHead.parse(inspectHead(routine.channelId, routine.id), routine.channelId, routine.id)?.isCancelled != true
        ) throw RoutineClientException("assignment_unconfirmed")
    }

    /**
     * Creates a new Routine or saves a new version of an existing Routine (draft or proposed) using the
     * canonical v6 atomic batch. Preserves unknown fields and never writes `routine_decisions`.
     */
    suspend fun saveRoutine(draft: RoutineDraft, proposed: Boolean): RoutineSaveBatch {
        val local = requireVerifiedProfile()
        val tables = if (local) localTables else this.tables
        val authoring = RoutineCodec.buildSaveOperations(draft, proposed = proposed)
        val batch = if (local && proposed) {
            if (authoring.ops.size >= 100) throw RoutineCodecException("batch_too_large")
            val previous = draft.base?.let { tables.read("routine_declarations", it.routineId) }
            val declaration = authoring.declaration(workspaceId, appNpub, draft.channelId, signerNpub,
                client.signer, previous, draft.base?.originalChannel ?: draft.channelId)
            authoring.copy(ops = authoring.ops + declaration)
        } else authoring
        draft.base?.let { base ->
            val parent = tables.read("routines", base.routineId)
            if (base.routineRowVersion == null || parent?.string("state") !in setOf("active", "paused") ||
                parent?.string("container_id") != (base.originalChannel ?: draft.channelId) ||
                studio.otherstuff.ambulando.core.transport.flexibleLong(parent["row_version"]) != base.routineRowVersion
            ) throw RoutineClientException("routine_conflict")
            val source = base.originalChannel
            if (source != null && source != draft.channelId) {
                if (!proposed || draft.manualTriggerConfig["channel_id"] != JsonPrimitive(draft.channelId))
                    throw RoutineClientException("save_destination_version")
                val head = RoutineAssignmentHead.parse(inspectHead(source, base.routineId), source, base.routineId)
                if (head != null && !head.isCancelled) throw RoutineClientException("assignment_changed")
            }
        }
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
        return updateState(routine, if (enabled) "active" else "paused")
    }

    private suspend fun updateState(routine: RoutineRecord, targetState: String): RoutineRecord {
        if (routine.state !in setOf("active", "paused")) throw RoutineClientException("routine_conflict")
        requireVerifiedProfile()
        val op = TypedRowOp(
            table = "routines",
            key = routine.id,
            kind = "update",
            expectedRowVersion = routine.rowVersion.toString(),
            data = JsonObject(mapOf("state" to JsonPrimitive(targetState))),
        )
        val mutationId = UUID.randomUUID().toString().lowercase()
        val result = if (targetState == "archived") tables.batch(mutationId, listOf(op)) else tables.write(op, mutationId)
        when (val write = result) {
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

    /** The terminal parent state blocks new claims without cancelling work already claimed. */
    suspend fun deleteRoutine(routine: RoutineRecord) {
        updateState(routine, "archived")
    }

    private suspend fun postCancellation(routine: RoutineRecord, head: RoutineAssignmentHead): Int {
        val intent = JsonObject(mapOf(
            "action" to JsonPrimitive("cancel"),
            "channel_id" to JsonPrimitive(routine.channelId),
            "subject_id" to JsonPrimitive(routine.id),
            "previous_id" to JsonPrimitive(head.eventId),
        ))
        val body = RoutineCanonicalJson.encode(JsonObject(mapOf("intent" to intent))).encodeToByteArray()
        val (status, _) = routinePost(body)
        return status
    }

    /** Assigns [proposal] and returns the exact assignment the confirmed decision created. */
    suspend fun assignProposal(proposal: RoutineProposal, expectedPreviousHeadId: String? = null): RoutineAssignment {
        val library = fetchLibrary(includeHistory = false)
        val current = library.assignable(proposal.routineId)
        if (current == null || current.versionId != proposal.versionId || current.channelId != proposal.channelId ||
            current.digest != proposal.digest
        ) throw RoutineClientException("routine_conflict")
        val deviceId = current.draft.deviceId
        if (library.devices.none { it.id == deviceId && !it.revoked }) throw RoutineClientException("device_unavailable")
        // Each explicit assignment has its own identity, including a reassignment after cancellation.
        val decisionId = UUID.randomUUID().toString()
        val grantId = current.versionId
        val head = inspectHead(current.channelId, current.routineId)
        RoutineAssignmentHead.parse(head, current.channelId, current.routineId)
        val predecessor = resolveAssignmentPredecessor(head, expectedPreviousHeadId, decisionId)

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
        val verified = RoutineAssignmentHead.parse(
            inspectHead(current.channelId, current.routineId), current.channelId, current.routineId,
        )
        if (verified == null || eventId != verified.eventId || verified.raw["intent"] != JsonObject(assignIntent)) {
            throw RoutineClientException("assignment_unconfirmed")
        }
        return RoutineAssignment(current.channelId.lowercase(), current.routineId.lowercase(), current.versionId.lowercase(),
            decisionId.lowercase(), deviceId.lowercase(), current.digest)
    }

    /** Request admission only. The assigned host owns execution. */
    suspend fun requestTestRun(
        library: RoutineLibrary,
        routine: RoutineRecord,
        proposal: RoutineProposal?,
        inputs: JsonObject = JsonObject(emptyMap()),
        manualSources: ManualRunSources? = null,
    ): RoutineTestRunResult {
        if (library.routines.none { it.id == routine.id && it.channelId == routine.channelId &&
                it.rowVersion == routine.rowVersion && it.state == routine.state && it.state != "archived" }) {
            return RoutineTestRunResult.Blocked("This Routine changed or was deleted. Refresh before running.")
        }
        if (proposal == null || library.assignable(routine.id) != proposal ||
            library.routines.none { it.id == routine.id && it.state in setOf("active", "paused") && it.channelId == proposal.channelId }
        ) return RoutineTestRunResult.Blocked("Save a version before running.")
        val readiness = RoutineReadiness.of(library, routine)
        if (!readiness.assigned) return RoutineTestRunResult.Blocked("Assign this version to its enrolled device first.")
        val viewerId = library.viewerActorId ?: return RoutineTestRunResult.Blocked("Account access could not be verified.")
        if (manualSources != null) {
            val current = fetchLibrary(includeHistory = false)
            val decision = library.assignmentHeads[routine.id]?.decisionId
            val active = current.routines.singleOrNull { it.id == routine.id }
            if (active == null || active.rowVersion != routine.rowVersion || active.state != routine.state || current.viewerActorId != viewerId ||
                current.assignable(routine.id)?.digest != proposal.digest ||
                current.assignable(routine.id)?.versionId != proposal.versionId ||
                decision == null || current.assignmentHeads[routine.id]?.decisionId != decision ||
                !RoutineReadiness.of(current, active).assigned
            ) return RoutineTestRunResult.Blocked("Assignment changed. Refresh before testing.")
            if (inputs.keys != proposal.draft.inputs.toSet())
                return RoutineTestRunResult.Blocked("Supply all declared Routine inputs before testing.")
            val fields = linkedMapOf<String, JsonElement>(
                "action" to JsonPrimitive("admit"),
                "channel_id" to JsonPrimitive(proposal.channelId),
                "subject_id" to JsonPrimitive(proposal.routineId),
                "version_id" to JsonPrimitive(proposal.versionId),
                "trigger_key" to JsonPrimitive("manual"),
                "inputs" to inputs,
                "post_to_chat" to JsonPrimitive(false),
            )
            val identity = RoutineCanonicalJson.encode(JsonArray(listOf(
                JsonPrimitive(client.origin.url), JsonPrimitive(workspaceId), JsonPrimitive(appNpub),
                JsonPrimitive(signerNpub), JsonPrimitive(proposal.digest), JsonPrimitive(decision), JsonObject(fields),
            )))
            return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val source = manualSources.reserve(identity)
                fields["source_id"] = JsonPrimitive(source)
                val payload = RoutineCanonicalJson.encode(JsonObject(fields)).encodeToByteArray()
                val (status, bytes) = routinePost(payload, history = true)
                val occurrence = parseJsonObjectOrNull(bytes)?.string("occurrence_id")
                if (status != 200 || occurrence == null || !isUUID(occurrence))
                    return@withContext RoutineTestRunResult.Blocked("Test request unconfirmed. Check Runs before retrying.")
                manualSources.confirm(identity, source)
                RoutineTestRunResult.Admitted(occurrence)
            }
        }
        val apiTrigger = proposal.draft.extraTriggers.firstOrNull { trigger ->
            trigger.kind == RoutineTriggerKind.API &&
                RoutineCanonicalJson.parseObjectOrNull(trigger.configJson)?.string("actor_id") == viewerId
        }
        if (apiTrigger == null) {
            val deviceName = library.devices.firstOrNull { it.id == proposal.draft.deviceId }?.name
            return RoutineTestRunResult.RequiresEnrolledDevice(
                deviceName = deviceName,
                reason = "Test runs for this Routine start on ${deviceName ?: "its Routine Mac"}: open the Routine in Ambulando there and use Test run under Run on this Mac. To start runs from Android, add an API trigger for your account and turn on automatic runs on that Mac.",
            )
        }
        if (requireVerifiedProfile() && localTables.read("routine_declarations", routine.id) != null)
            return RoutineTestRunResult.Blocked("Run this Routine on its designated host.")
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
            val reason = when (status) {
                403 -> "You don’t have permission to run this Routine."
                404, 409 -> "This Routine or its assignment changed. Refresh before running."
                else -> obj?.string("code") ?: "http_$status"
            }
            return RoutineTestRunResult.Blocked(reason)
        }
        val occurrenceId = obj.string("occurrence_id") ?: return RoutineTestRunResult.Blocked("invalid_admission")
        return RoutineTestRunResult.Admitted(occurrenceId)
    }

    /** Fetch only a ledger-bound result. Never guess the latest attempt from channel rows. */
    suspend fun fetchStepData(
        channelId: String, routineId: String, occurrenceId: String, stepKey: String,
        attemptId: String? = null, expectedSha256: String? = null, revision: Long? = null,
    ): RoutineFetchedStepData {
        fun checkScope(ok: Boolean) {
            if (!ok) throw RoutineClientException("routine_scope_mismatch")
        }
        checkScope(isUUID(channelId) && isUUID(routineId) && isUUID(occurrenceId) && stepKey.length in 1..256 &&
            stepKey.isNotBlank() && (attemptId == null || isUUID(attemptId)) && (revision == null || revision > 0))
        if (attemptId == null || revision == null || expectedSha256 == null) throw RoutineClientException("step_data_unavailable")
        requireVerifiedProfile()
        val profile = RoutinesSchema.stepData?.review ?: throw RoutineClientException("step_data_unavailable")
        val caps = client.exchange("GET", "$base/capabilities", null, null,
            extraHeaders = mapOf(TypedInboxInstaller.PROFILE_HEADER to profile.version.toString()))
        if (caps.status !in 200..299 || (listOfNotNull(profile, RoutinesSchema.approvals?.review).map { it.version to it.sha256 } +
                listOf(10L to RoutinesSchema.LOCAL_SHA, 11L to RoutinesSchema.QUICK_SHA, 12L to RoutinesSchema.HISTORY_SHA)).none {
                parseJsonObjectOrNull(caps.body)?.matchesTypedProfile(
                    profile.version, profile.sha256, it.first, it.second, profile.adds) == true
            })
            throw RoutineClientException("step_data_schema_required")
        val filters = linkedMapOf("container_id" to channelId, "occurrence_id" to occurrenceId, "step_key" to stepKey)
        filters["attempt_id"] = attemptId
        val where = filters.map { (key, value) -> jsonObjectOf("column" to key, "op" to "eq", "value" to value) }.toMutableList()
        where += jsonObjectOf("column" to "revision", "op" to "eq", "value" to revision)
        val rows = TypedInboxTables(client, workspaceId, appNpub, profile.version)
            .rows("routine_step_data", maxPages = 3, where = JsonArray(where), limit = 8)
        if (rows.isEmpty()) throw RoutineClientException("step_data_unavailable")
        for (row in rows) {
            checkScope(filters.all { (k, v) -> row.string(k) == v } && row.string("subject_id") == routineId &&
                flexibleLong(row["revision"]) == revision)
        }
        checkScope(rows.size in 1..22)
        val sorted = rows.sortedBy { flexibleLong(it["chunk_index"]) }
        val encoded = buildString {
            sorted.forEachIndexed { index, row ->
                val part = row.string("payload_base64").orEmpty()
                checkScope(flexibleLong(row["chunk_index"]) == index.toLong() &&
                    flexibleLong(row["chunk_count"]) == rows.size.toLong() &&
                    part.length in 1..32768 && (index == rows.lastIndex || part.length == 32768))
                append(part)
            }
        }
        val bytes = try { Base64.getDecoder().decode(encoded) }
            catch (_: IllegalArgumentException) { throw RoutineClientException("step_data_unavailable") }
        checkScope(bytes.size <= RoutineStepDataContract.MAX_STEP_DATA_BYTES && Base64.getEncoder().encodeToString(bytes) == encoded)
        val data = TowerJson.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true))
        val sha = RoutineCanonicalJson.sha256(data)
        if (sha != expectedSha256) throw RoutineClientException("digest_mismatch")
        return RoutineFetchedStepData(stepKey, RoutineCanonicalJson.encode(data), revision, attemptId, null, sha, bytes.size.toLong())
    }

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
            val allowed = if (history) setOf("history", "admit", "read") else setOf("binding", "inspect", "enroll", "assign", "cancel")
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

private const val LOCAL_VERSION = 10L

/** Persist only opaque source IDs in app-private no-backup storage across ambiguous responses. */
class ManualRunSources(private val directory: java.io.File) {
    private companion object { val lock = Any() }

    private fun file(identity: String): java.io.File {
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(identity.encodeToByteArray())
        return java.io.File(directory, "manual-run-" + hash.joinToString("") { "%02x".format(it) })
    }

    internal fun reserve(identity: String): String = synchronized(lock) {
        val target = file(identity)
        if (target.exists()) return@synchronized target.readText().also { check(isUUID(it)) }
        val id = UUID.randomUUID().toString()
        val temp = java.io.File.createTempFile("manual-", ".tmp", directory)
        try {
            temp.outputStream().use { it.write(id.encodeToByteArray()); it.fd.sync() }
            check(temp.renameTo(target))
        } finally {
            temp.delete()
        }
        id
    }

    internal fun confirm(identity: String, source: String) = synchronized(lock) {
        val target = file(identity)
        if (target.exists() && target.readText() == source) check(target.delete())
    }
}
