package studio.otherstuff.ambulando.core.routines

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.transport.flexibleLong
import studio.otherstuff.ambulando.core.transport.isUUID
import studio.otherstuff.ambulando.core.transport.string

data class RoutineRecord(
    val id: String,
    val channelId: String,
    val name: String,
    val description: String,
    val state: String,
    val assignedDeviceId: String?,
    val maxConcurrentRuns: Int,
    val missedSchedule: String,
    val rowVersion: Long,
    val updatedAt: String,
    val raw: JsonObject,
) {
    val isEnabled: Boolean get() = state == "active"
}

data class RoutineVersionRecord(
    val id: String,
    val routineId: String,
    val channelId: String,
    val versionNo: Int,
    val supersedesVersionId: String?,
    val summary: String,
    val assignedDeviceId: String,
    val definitionSha256: String,
    val permissionsSha256: String,
    val stepCount: Int,
    val triggerCount: Int,
    val state: String,
    val createdByActorId: String,
    val createdAt: String,
    val raw: JsonObject,
)

data class RoutineProposal(
    val routineId: String,
    val versionId: String,
    val versionNo: Int,
    val channelId: String,
    val digest: String,
    val payload: JsonObject,
    val draft: RoutineDraft,
    val authorActorId: String,
    val decisionId: String?,
    val decisionActorId: String?,
    val decisionCreatedAt: String?,
)

data class RoutineStepResultRecord(
    val id: String,
    val runId: String,
    val stepKey: String,
    val attempt: Int,
    val state: String,
    val result: String,
    val dataJson: String?,
    val error: String?,
    val startedAt: String,
    val finishedAt: String?,
    val errorCode: String? = null,
    /** The agent that actually ran the step, as recorded by the engine (may differ from a later edit). */
    val agentNpub: String? = null,
    val files: List<String> = emptyList(),
    val dir: String? = null,
    val inputsJson: String? = null,
    val stepData: RoutineStepDataSummary? = null,
    val dataOmitted: Boolean = false,
    val validationErrors: List<RoutineStepValidationError> = emptyList(),
    val repairAttempted: Boolean = false,
)

data class RoutineRunRecord(
    val id: String,
    val routineId: String,
    val versionId: String,
    val channelId: String,
    val approvalId: String?,
    val occurrenceId: String?,
    val deviceId: String?,
    val triggerKind: String,
    val state: String,
    val queuedAt: String,
    val startedAt: String?,
    val finishedAt: String?,
    val summary: String,
    val error: String?,
    val steps: List<RoutineStepResultRecord>,
    val fromLedger: Boolean = false,
    val errorCode: String? = null,
    val failedStep: String? = null,
    val completion: String? = null,
    val outputs: String? = null,
    val sourceId: String? = null,
)

data class RoutineLedgerHistoryItem(
    val occurrenceId: String,
    val channelId: String,
    val routineId: String,
    val versionId: String,
    val decisionId: String?,
    val triggerKind: String,
    val recordedAt: String,
    val claimId: String?,
    val parentOccurrenceId: String?,
    val completionId: String?,
    val state: String,
    val error: String?,
    val steps: List<RoutineStepResultRecord>,
    val rawResult: JsonObject?,
    val errorCode: String? = null,
    val failedStep: String? = null,
    /** The verified ledger item exactly as Tower returned it; the local cache stores this and re-verifies on load. */
    val raw: JsonObject? = null,
)

data class RoutineHistoryPage(
    val channelId: String,
    val items: List<RoutineLedgerHistoryItem>,
    val nextCursor: String?,
)

data class WorkspaceRoutineDevice(
    val id: String,
    val name: String,
    val fingerprint: String,
    val npub: String,
    val groups: Set<String>,
    val revoked: Boolean,
    val lastSeenAt: String? = null,
    val status: String? = null,
    /** Usable model IDs the machine reported with its own key; null when never reported, revoked or malformed. */
    val modelIds: List<String>? = null,
    val modelsReportedAt: String? = null,
) {
    companion object {
        fun parse(row: JsonObject): WorkspaceRoutineDevice {
            val id = row.string("binding_id") ?: throw RoutineClientException("invalid_device")
            if (id != id.lowercase() || !isUUID(id) || row.string("executor_id") != id || row.string("device_suite") != "nostr-v1") {
                throw RoutineClientException("invalid_device")
            }
            val name = row.string("name")?.takeIf { it.isNotBlank() } ?: throw RoutineClientException("invalid_device")
            val key = row.string("public_key") ?: throw RoutineClientException("invalid_device")
            val npub = row.string("signer_npub") ?: throw RoutineClientException("invalid_device")
            if (NostrKeys.publicKeyHex(npub) != key) throw RoutineClientException("invalid_device")
            val keyBytes = decodeHexStrict(key) ?: throw RoutineClientException("invalid_device")
            val fingerprint = row.string("verified_fingerprint") ?: throw RoutineClientException("invalid_device")
            if (Sha256Hex.of(keyBytes) != fingerprint) throw RoutineClientException("invalid_device")
            val revoked = (row["revoked"] as? JsonPrimitive)?.booleanOrNull ?: throw RoutineClientException("invalid_device")
            val rawGroups = (row["group_ids"] as? JsonArray) ?: throw RoutineClientException("invalid_device")
            val groups = rawGroups.map { el ->
                val value = (el as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw RoutineClientException("invalid_device")
                if (value != value.lowercase() || !isUUID(value)) throw RoutineClientException("invalid_device")
                value
            }.toSet()
            return WorkspaceRoutineDevice(
                id = id, name = name, fingerprint = fingerprint, npub = npub, groups = groups, revoked = revoked,
                modelIds = if (revoked) null else studio.otherstuff.ambulando.core.agentconfig.AgentModelIds.parse(row["model_ids"]),
                modelsReportedAt = if (revoked) null else row.string("models_reported_at"),
            )
        }

        private fun decodeHexStrict(hex: String): ByteArray? {
            if (hex.length % 2 != 0 || !hex.all { it in '0'..'9' || it in 'a'..'f' }) return null
            return ByteArray(hex.length / 2) { idx -> hex.substring(idx * 2, idx * 2 + 2).toInt(16).toByte() }
        }
    }
}

data class RoutineLibrary(
    val workspaceId: String,
    val viewerActorId: String?,
    val routines: List<RoutineRecord>,
    val versionsByRoutine: Map<String, List<RoutineVersionRecord>>,
    val proposals: Map<String, RoutineProposal>,
    val draftsByVersion: Map<String, RoutineDraft>,
    val runs: List<RoutineRunRecord>,
    val ledgerHistory: Map<String, RoutineHistoryPage>,
    val devices: List<WorkspaceRoutineDevice>,
    val rawTables: Map<String, List<JsonObject>>,
    /**
     * The `/execution` head per Routine id, as last inspected. A key with a null value means Tower reported no
     * assignment; a missing key means it was not checked.
     */
    val assignmentHeads: Map<String, RoutineAssignmentHead?> = emptyMap(),
) {
    fun latestVersion(routineId: String): RoutineVersionRecord? = versionsByRoutine[routineId]?.firstOrNull()

    // A draft never replaces an execution edition. Never fall back past a corrupt proposed edition.
    fun assignable(routineId: String): RoutineProposal? {
        // A local declaration must never enter the legacy server assignment or admission path.
        if (rawTables["routine_declarations"].orEmpty().any { it.string("id") == routineId }) return null
        if (routines.none { it.id == routineId && it.state in setOf("active", "paused") }) return null
        val version = versionsByRoutine[routineId]?.firstOrNull { it.state == "proposed" } ?: return null
        return proposals[version.id]
    }

    fun editableDraft(routineId: String): RoutineDraft? {
        if (routines.none { it.id == routineId }) return null
        val latest = latestVersion(routineId) ?: return null
        return proposals[latest.id]?.draft ?: draftsByVersion[latest.id]
    }

    fun combinedRunsForRoutine(routineId: String, channelId: String): List<RoutineRunRecord> {
        val tableRuns = runs.filter { it.routineId == routineId && it.channelId == channelId }
        val ledger = ledgerHistory[channelId]?.items.orEmpty().filter { it.routineId == routineId }
        return reconcileRuns(tableRuns + ledger.map { it.toRunRecord() })
    }

    fun allCombinedRuns() = reconcileRuns(runs + ledgerHistory.values.flatMap { page ->
        page.items.map { it.toRunRecord() }
    })

    companion object {
        val TABLE_NAMES = listOf(
            "routines",
            "routine_versions",
            "routine_steps",
            "routine_triggers",
            "routine_editions",
            "routine_assignments",
            "routine_decisions",
            "routine_runs",
            "step_results",
            "artifact_refs",
            "devices",
        )

        fun build(
            workspaceId: String,
            tables: Map<String, List<JsonObject>>,
            viewerActorId: String?,
            devices: List<WorkspaceRoutineDevice> = emptyList(),
            ledgerHistory: Map<String, RoutineHistoryPage> = emptyMap(),
            assignmentHeads: Map<String, RoutineAssignmentHead?> = emptyMap(),
        ): RoutineLibrary {
            val live = linkedMapOf<String, List<JsonObject>>()
            for ((name, records) in tables) {
                val ids = hashSetOf<String>()
                for (row in records) {
                    val ws = row.string("workspace_id")
                    val id = row.string("id")
                    val deleted = row["deleted_at"]
                    val container = row.string("container_id")
                    if (ws != workspaceId || (deleted != null && deleted !is JsonNull) || id == null || !isUUID(id) || !ids.add(id)) {
                        throw RoutineClientException("routine_scope_mismatch")
                    }
                    if (name != "devices" && (container == null || !isUUID(container))) {
                        throw RoutineClientException("routine_scope_mismatch")
                    }
                }
                live[name] = records
            }

            val deviceRowsById = live["devices"].orEmpty().associateBy { it.string("id")!! }
            val enrichedDevices = devices.map { device ->
                val row = deviceRowsById[device.id]
                device.copy(
                    lastSeenAt = row?.string("last_seen_at") ?: device.lastSeenAt,
                    status = row?.string("status") ?: device.status,
                )
            }

            val routineRowsById = live["routines"].orEmpty().associateBy { it.string("id")!! }
            // Keep archived parents in the raw snapshot for audit and ledger joins only.
            val routines = live["routines"].orEmpty().mapNotNull { row ->
                if (row.string("state") == "archived") return@mapNotNull null
                RoutineRecord(
                    id = row.string("id")!!,
                    channelId = row.string("container_id")!!,
                    name = row.string("name") ?: "",
                    description = row.string("description") ?: "",
                    state = row.string("state") ?: "paused",
                    assignedDeviceId = row.string("assigned_device_id"),
                    maxConcurrentRuns = flexibleLong(row["max_concurrent_runs"])?.toInt() ?: 1,
                    missedSchedule = row.string("missed_schedule") ?: RoutineMissedPolicy.CATCH_UP_ONCE,
                    rowVersion = flexibleLong(row["row_version"]) ?: 1L,
                    updatedAt = row.string("updated_at") ?: row.string("created_at") ?: "",
                    raw = row,
                )
            }.sortedByDescending { it.updatedAt }

            val versionRecords = live["routine_versions"].orEmpty().mapNotNull { row ->
                val routineId = row.string("routine_id") ?: return@mapNotNull null
                val parent = routineRowsById[routineId] ?: return@mapNotNull null
                val channelId = row.string("container_id") ?: return@mapNotNull null
                if (parent.string("container_id") != channelId) return@mapNotNull null
                RoutineVersionRecord(
                    id = row.string("id")!!,
                    routineId = routineId,
                    channelId = channelId,
                    versionNo = flexibleLong(row["version_no"])?.toInt() ?: 1,
                    supersedesVersionId = row.string("supersedes_version_id"),
                    summary = row.string("summary") ?: "",
                    assignedDeviceId = row.string("assigned_device_id") ?: "",
                    definitionSha256 = row.string("definition_sha256") ?: "",
                    permissionsSha256 = row.string("permissions_sha256") ?: "",
                    stepCount = flexibleLong(row["step_count"])?.toInt() ?: 0,
                    triggerCount = flexibleLong(row["trigger_count"])?.toInt() ?: 0,
                    state = row.string("state") ?: "draft",
                    createdByActorId = row.string("created_by_actor_id") ?: "",
                    createdAt = row.string("created_at") ?: "",
                    raw = row,
                )
            }
            val versionsByRoutine = versionRecords.groupBy { it.routineId }
                .mapValues { (_, list) -> list.sortedByDescending { it.versionNo } }

            val versionsById = versionRecords.associateBy { it.id }
            val decisions = live["routine_decisions"].orEmpty()
            val stepsByVersion = live["routine_steps"].orEmpty().groupBy { it.string("version_id") ?: "" }
            val triggersByVersion = live["routine_triggers"].orEmpty().groupBy { it.string("version_id") ?: "" }

            val proposals = linkedMapOf<String, RoutineProposal>()
            val draftsByVersion = linkedMapOf<String, RoutineDraft>()

            for (edition in live["routine_editions"].orEmpty()) {
                val versionId = edition.string("id") ?: continue
                val channelId = edition.string("container_id") ?: continue
                val payload = edition["payload"] as? JsonObject ?: continue
                val routineId = payload.string("routine_id") ?: continue
                val parentRow = routineRowsById[routineId] ?: continue
                if (parentRow.string("container_id") != channelId) continue
                val author = edition.string("created_by_actor_id") ?: continue
                if (!isUUID(author)) continue
                val header = versionsById[versionId] ?: continue
                if (header.channelId != channelId || header.routineId != routineId || header.createdByActorId != author) continue
                val headerMatchesPayload = listOf("version_no", "summary", "assigned_device_id", "inputs_json", "outputs_json")
                    .all { field -> header.raw[field] == payload[field] }
                if (!headerMatchesPayload) continue
                val digest = header.definitionSha256
                if (RoutineCodec.definitionSha256(payload) != digest) continue
                val parsedDraft = runCatching {
                    RoutineCodec.decodeEditionPayload(
                        payload = payload,
                        channelId = channelId,
                        expectedDigest = digest,
                        routineRowVersion = flexibleLong(parentRow["row_version"]),
                        strictValidation = true,
                    )
                }.getOrNull() ?: continue

                if (payload.string("version_id") != versionId ||
                    RoutineCodec.permissionsSha256(parsedDraft.steps) != header.permissionsSha256
                ) continue

                val matchingDecisions = decisions.filter {
                    it.string("container_id") == channelId && it.string("version_id") == versionId
                }
                if (!matchingDecisions.all { it.string("payload_sha256") == digest }) continue
                val decisionRow = matchingDecisions.firstOrNull()

                val proposal = RoutineProposal(
                    routineId = routineId,
                    versionId = versionId,
                    versionNo = header.versionNo,
                    channelId = channelId,
                    digest = digest,
                    payload = payload,
                    draft = parsedDraft,
                    authorActorId = author,
                    decisionId = decisionRow?.string("id"),
                    decisionActorId = decisionRow?.string("created_by_actor_id"),
                    decisionCreatedAt = decisionRow?.string("created_at"),
                )
                proposals[versionId] = proposal
                draftsByVersion[versionId] = parsedDraft
            }

            // Reconstruct draft versions (where routine_editions is omitted per v6 contract).
            for (version in versionRecords) {
                if (version.id in draftsByVersion) continue
                val parentRow = routineRowsById[version.routineId] ?: continue
                val versionSteps = stepsByVersion[version.id].orEmpty().filter { it.string("container_id") == version.channelId }
                val versionTriggers = triggersByVersion[version.id].orEmpty().filter { it.string("container_id") == version.channelId }
                runCatching {
                    RoutineCodec.decodeDraftTables(parentRow, version.raw, versionSteps, versionTriggers)
                }.getOrNull()?.let { draftsByVersion[version.id] = it }
            }

            val stepResultsByRun = live["step_results"].orEmpty().groupBy { it.string("run_id") ?: "" }
            val runs = live["routine_runs"].orEmpty().mapNotNull { row ->
                val routineId = row.string("routine_id") ?: return@mapNotNull null
                val channelId = row.string("container_id") ?: return@mapNotNull null
                if (routineRowsById[routineId]?.string("container_id") != channelId) return@mapNotNull null
                val runId = row.string("id")!!
                val steps = stepResultsByRun[runId].orEmpty()
                    .filter { it.string("container_id") == channelId }
                    .map { sr ->
                        val dataObj = RoutineCanonicalJson.parseObjectOrNull(sr.string("data_json"))
                        RoutineStepResultRecord(
                            id = sr.string("id")!!,
                            runId = runId,
                            stepKey = sr.string("step_key") ?: "",
                            attempt = flexibleLong(sr["attempt"])?.toInt() ?: 1,
                            state = sr.string("state") ?: "unknown",
                            result = sr.string("result") ?: "",
                            dataJson = sr.string("data_json"),
                            error = sr.string("error") ?: dataObj?.string("error"),
                            startedAt = sr.string("started_at") ?: "",
                            finishedAt = sr.string("finished_at"),
                        )
                    }.sortedBy { it.startedAt }
                val firstStepError = steps.firstOrNull { !it.error.isNullOrBlank() || it.state == "failed" }?.let {
                    it.error ?: "Step '${it.stepKey}' failed"
                }
                RoutineRunRecord(
                    id = runId,
                    routineId = routineId,
                    versionId = row.string("version_id") ?: "",
                    channelId = channelId,
                    approvalId = row.string("approval_id"),
                    occurrenceId = row.string("occurrence_id"),
                    deviceId = row.string("device_id"),
                    triggerKind = row.string("trigger_kind") ?: "manual",
                    state = row.string("state") ?: "queued",
                    queuedAt = row.string("queued_at") ?: row.string("created_at") ?: "",
                    startedAt = row.string("started_at"),
                    finishedAt = row.string("finished_at"),
                    summary = row.string("summary") ?: "",
                    error = row.string("error") ?: firstStepError,
                    steps = steps,
                    fromLedger = false,
                )
            }.sortedByDescending { it.queuedAt }

            return RoutineLibrary(
                workspaceId = workspaceId,
                viewerActorId = viewerActorId,
                routines = routines,
                versionsByRoutine = versionsByRoutine,
                proposals = proposals,
                draftsByVersion = draftsByVersion,
                runs = (runs + localHistory(live["routine_history"].orEmpty(), versionsById)).sortedByDescending { it.queuedAt },
                ledgerHistory = ledgerHistory,
                devices = enrichedDevices,
                rawTables = live,
                assignmentHeads = assignmentHeads.filterKeys { id -> routines.any { it.id == id } },
            )
        }
    }
}

fun RoutineLedgerHistoryItem.toRunRecord(): RoutineRunRecord = RoutineRunRecord(
    id = occurrenceId,
    routineId = routineId,
    versionId = versionId,
    channelId = channelId,
    approvalId = decisionId,
    occurrenceId = occurrenceId,
    deviceId = null,
    triggerKind = triggerKind,
    state = state,
    queuedAt = recordedAt,
    startedAt = null,
    finishedAt = null,
    completion = completionId,
    sourceId = (raw?.get("admission") as? JsonObject)?.string("source_id"),
    outputs = rawResult?.get("outputs")?.toString()?.takeUnless { it in setOf("{}", "null") },
    summary = error ?: steps.lastOrNull()?.result?.take(140) ?: state,
    error = error,
    steps = steps,
    fromLedger = true,
    errorCode = errorCode,
    failedStep = failedStep,
)

internal fun parseLedgerHistoryItem(
    workspaceId: String,
    appNpub: String,
    channelId: String,
    item: JsonObject,
): RoutineLedgerHistoryItem {
    val admission = item["admission"] as? JsonObject ?: throw RoutineClientException("invalid_history")
    val occurrenceId = admission.string("occurrence_id") ?: throw RoutineClientException("routine_scope_mismatch")
    if (admission.string("workspace_id") != workspaceId ||
        admission.string("channel_id") != channelId ||
        admission.string("app_npub") != appNpub ||
        !isUUID(occurrenceId)
    ) {
        throw RoutineClientException("routine_scope_mismatch")
    }
    val routineId = admission.string("subject_id") ?: ""
    val versionId = admission.string("version_id") ?: ""
    val decisionId = admission.string("decision_id")
    val triggerKind = admission.string("kind") ?: "manual"
    val recordedAt = admission.string("recorded_at") ?: ""
    val claimId = item.string("claim_id")
    val parentOccurrenceId = item.string("parent_occurrence_id")
    val completionId = item.string("completion")
    val resultEl = item["result"]
    val resultObj = resultEl as? JsonObject

    if (resultEl != null && resultEl !is JsonNull) {
        if (resultObj == null) throw RoutineClientException("invalid_history")
        val intent = item["intent"] as? JsonObject ?: throw RoutineClientException("invalid_history")
        if (intent.string("action") != "complete" || completionId == null || !isUUID(completionId)) {
            throw RoutineClientException("invalid_history")
        }
        val fieldsMatch = listOf("channel_id", "subject_id", "version_id", "decision_id", "occurrence_id").all { key ->
            val v = intent.string(key)
            v != null && intent[key] == admission[key]
        }
        if (!fieldsMatch || RoutineCanonicalJson.sha256(resultObj) != intent.string("result_sha256")) {
            throw RoutineClientException("invalid_history")
        }
    }

    // Same reading as Mac Core `RoutineLedgerRun.parse` and the engine's committed `execution_results` payload.
    val topError = item.string("error") ?: resultObj?.string("error")
    val errorCode = resultObj?.string("error_code")
    val failedStep = resultObj?.string("failed_step")
    val stepsObj = resultObj?.get("steps") as? JsonObject
    val stepResults = stepsObj?.entries.orEmpty().sortedBy { it.key }.map { (stepKey, value) ->
        val obj = value as? JsonObject
        val stepError = obj?.string("error")
        val stepResultText = obj?.string("result") ?: (value as? JsonPrimitive)?.takeIf { it.isString }?.content
        val stepState = obj?.string("state")
            ?: if (stepError != null) "failed" else if (stepResultText != null) "succeeded" else "unknown"
        val dataJson = obj?.get("data")?.takeIf { it !is JsonNull }?.let { RoutineCanonicalJson.encode(it) }
        val stepDataSummary = (obj?.get("step_data") as? JsonObject)?.let { sd ->
            val rev = flexibleLong(sd["revision"]) ?: return@let null
            RoutineStepDataSummary(
                revision = rev,
                attemptId = sd.string("attempt_id"),
                attemptNo = flexibleLong(sd["attempt_no"])?.toInt()?.coerceAtLeast(1) ?: 1,
                dataSha256 = sd.string("data_sha256"),
                sizeBytes = flexibleLong(sd["size_bytes"]),
                storedInNstack = (sd["stored_in_nstack"] as? JsonPrimitive)?.booleanOrNull ?: true,
            )
        }
        val dataOmitted = (obj?.get("data_omitted") as? JsonPrimitive)?.booleanOrNull == true ||
            (dataJson == null && stepDataSummary?.storedInNstack == true)
        val validationErrors = (obj?.get("validation_errors") as? JsonArray)?.mapNotNull { el ->
            when (el) {
                is JsonObject -> RoutineStepValidationError(
                    path = el.string("path").orEmpty(),
                    code = el.string("code").orEmpty(),
                    message = el.string("message").orEmpty(),
                )
                is JsonPrimitive -> if (el.isString) RoutineStepValidationError("", "validation_error", el.content) else null
                else -> null
            }
        }.orEmpty()
        val repairAttempted = (obj?.get("repair_attempted") as? JsonPrimitive)?.booleanOrNull == true
        val attempt = stepDataSummary?.attemptNo
            ?: flexibleLong(obj?.get("attempt"))?.toInt()?.coerceAtLeast(1)
            ?: if (repairAttempted) 2 else 1
        RoutineStepResultRecord(
            id = "$occurrenceId:$stepKey",
            runId = occurrenceId,
            stepKey = stepKey,
            attempt = attempt,
            state = stepState,
            result = stepResultText.orEmpty(),
            dataJson = dataJson,
            error = stepError,
            inputsJson = obj?.get("inputs")?.takeUnless { it is JsonNull }?.let { RoutineCanonicalJson.encode(it) },
            startedAt = obj?.string("started_at").orEmpty(),
            finishedAt = obj?.string("finished_at"),
            errorCode = obj?.string("error_code"),
            agentNpub = obj?.string("agent"),
            files = (obj?.get("files") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }.orEmpty(),
            dir = obj?.string("dir"),
            stepData = stepDataSummary,
            dataOmitted = dataOmitted,
            validationErrors = validationErrors,
            repairAttempted = repairAttempted,
        )
    }

    val resultState = resultObj?.string("state")?.takeIf { it.isNotBlank() }
    val derivedState = when {
        resultState != null -> resultState
        !topError.isNullOrBlank() -> "failed"
        completionId != null -> "succeeded"
        claimId != null -> "claimed"
        else -> "admitted"
    }
    val failed = derivedState == "failed" || !topError.isNullOrBlank() || stepResults.any { it.state == "failed" || !it.error.isNullOrBlank() }
    return RoutineLedgerHistoryItem(
        occurrenceId = occurrenceId,
        channelId = channelId,
        routineId = routineId,
        versionId = versionId,
        decisionId = decisionId,
        triggerKind = triggerKind,
        recordedAt = recordedAt,
        claimId = claimId,
        parentOccurrenceId = parentOccurrenceId,
        completionId = completionId,
        state = if (failed) "failed" else derivedState,
        error = topError ?: stepResults.firstOrNull { !it.error.isNullOrBlank() }?.error,
        steps = stepResults,
        rawResult = resultObj,
        errorCode = errorCode,
        failedStep = failedStep,
        raw = item,
    )
}

// Resolve provisional source identities only when the admission is unambiguous in this edition.
internal fun reconcileRuns(records: List<RoutineRunRecord>): List<RoutineRunRecord> {
    fun RoutineRunRecord.scope() = listOf(channelId, routineId, versionId)
    val sources = records.filter { it.sourceId != null && it.occurrenceId != null }
        .groupBy { it.scope() + it.sourceId }
        .mapValues { (_, rows) -> rows.map { it.occurrenceId }.distinct().singleOrNull() }
    return records.groupBy {
        val occurrence = it.occurrenceId ?: sources[it.scope() + (it.sourceId ?: it.id)]
        it.scope() + (occurrence ?: it.id)
    }.values.map { rows ->
        val table = rows.firstOrNull { !it.fromLedger }
        val ledger = rows.firstOrNull { it.completion != null } ?: rows.firstOrNull { it.fromLedger }
        when {
            ledger == null -> rows.maxBy { it.finishedAt.orEmpty() }
            table == null -> ledger
            ledger.completion == null -> table.copy(occurrenceId = ledger.occurrenceId)
            else -> ledger.copy(id = table.id, deviceId = table.deviceId, startedAt = table.startedAt,
                finishedAt = table.finishedAt, steps = ledger.steps.ifEmpty { table.steps })
        }
    }.sortedByDescending { runCatching { java.time.Instant.parse(it.queuedAt) }.getOrNull() }
}
