package studio.otherstuff.ambulando.core.routines

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import studio.otherstuff.ambulando.core.appdata.TypedRowOp
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.flexibleLong
import studio.otherstuff.ambulando.core.transport.string
import java.util.UUID

class RoutineCodecException(val code: String, message: String = code) : Exception(message, null, false, false)

data class RoutineSaveBatch(
    val routineId: String,
    val versionId: String,
    val versionNo: Int,
    val definitionSha256: String,
    val permissionsSha256: String,
    val editionPayload: JsonObject,
    val ops: List<TypedRowOp>,
)

/**
 * Encodes and decodes canonical Routine v6 definitions across immutable `routine_editions` and mutable authoring
 * tables (`routine_versions` + `routine_steps` + `routine_triggers`), preserving unknown `config_json` keys and
 * extra triggers verbatim while failing closed on digest mismatches or unsupported step/trigger kinds.
 */
object RoutineCodec {
    private val KNOWN_STEP_CONFIG_KEYS = setOf(
        "agent",
        "prompt",
        "inputs",
        RoutineStepDataContract.CONFIG_EXPECTED_DATA,
    )
    private val KNOWN_SCHEDULE_CONFIG_KEYS = setOf("hour", "minute", "missed", "runs", "timezone", "weekdays")

    fun encodeStepConfig(step: RoutineStepDraft): String {
        val fields = linkedMapOf<String, JsonElement>()
        // Preserve unknown keys from prior CLI/Mac/future edits verbatim.
        fields.putAll(step.unknownConfigFields)
        if (step.agentNpub.isNotBlank()) {
            fields["agent"] = JsonPrimitive(step.agentNpub)
        }
        fields["inputs"] = JsonObject(step.inputs.entries.sortedBy { it.key }.associate { (k, v) -> k to JsonPrimitive(v) })
        fields["prompt"] = JsonPrimitive(step.prompt)
        step.expectedData?.let { expected ->
            fields[RoutineStepDataContract.CONFIG_EXPECTED_DATA] = expected.toJsonObject()
        }
        val encoded = RoutineCanonicalJson.encode(JsonObject(fields))
        if (encoded.length > 32768) throw RoutineCodecException("step_config_too_large", "Step '${step.key}' config exceeds 32 KiB.")
        return encoded
    }

    fun encodeEditionPayload(
        draft: RoutineDraft,
        routineId: String,
        versionId: String,
        versionNo: Int,
    ): JsonObject {
        val validation = RoutineValidator.validate(draft)
        if (validation is RoutinePlanResult.Invalid) {
            throw RoutineCodecException(validation.issues.first().code, validation.issues.first().message)
        }
        val plan = (validation as RoutinePlanResult.Valid).plan
        if (!RoutineValidator.isLowercaseUuid(routineId) || !RoutineValidator.isLowercaseUuid(versionId) || versionNo < 1) {
            throw RoutineCodecException("invalid_identity", "Routine and version IDs must be lowercase UUIDs.")
        }

        val inputsJson = RoutineCanonicalJson.encode(JsonArray(draft.inputs.map { JsonPrimitive(it) }))
        val outputsJson = RoutineCanonicalJson.encode(
            JsonObject(draft.outputs.entries.sortedBy { it.key }.associate { (k, v) -> k to JsonPrimitive(v) }),
        )
        if (inputsJson.length > 16384 || outputsJson.length > 16384) {
            throw RoutineCodecException("io_too_large", "Routine inputs or outputs exceed 16 KiB.")
        }

        val stepsArray = JsonArray(
            draft.steps.map { step ->
                val configJson = encodeStepConfig(step)
                JsonObject(
                    linkedMapOf(
                        "config_json" to JsonPrimitive(configJson),
                        "depends_on" to JsonArray(step.dependencies.map { JsonPrimitive(it) }),
                        "function_source" to JsonPrimitive(if (step.kind == RoutineStepKind.FUNCTION) step.functionSource else ""),
                        "kind" to JsonPrimitive(step.kind),
                        "permissions" to JsonArray(step.permissions.map { JsonPrimitive(it) }),
                        "step_key" to JsonPrimitive(step.key),
                        "title" to JsonPrimitive(step.title),
                    ),
                )
            },
        )

        val triggers = mutableListOf<JsonObject>()
        triggers += JsonObject(
            linkedMapOf(
                "config_json" to JsonPrimitive(RoutineCanonicalJson.encode(JsonObject(draft.manualTriggerConfig))),
                "kind" to JsonPrimitive(RoutineTriggerKind.MANUAL),
                "trigger_key" to JsonPrimitive(RoutineTriggerKind.MANUAL),
            ),
        )
        draft.schedule?.let { schedule ->
            val configJson = RoutineCanonicalJson.encode(schedule.toConfigJsonObject())
            if (configJson.length > 8192) throw RoutineCodecException("trigger_config_too_large")
            triggers += JsonObject(
                linkedMapOf(
                    "config_json" to JsonPrimitive(configJson),
                    "kind" to JsonPrimitive(RoutineTriggerKind.SCHEDULE),
                    "trigger_key" to JsonPrimitive(RoutineTriggerKind.SCHEDULE),
                ),
            )
        }
        for (extra in draft.extraTriggers) {
            val parsed = RoutineCanonicalJson.parseObjectOrNull(extra.configJson)
                ?: throw RoutineCodecException("invalid_trigger_config")
            val canonical = RoutineCanonicalJson.encode(parsed)
            if (canonical.length > 8192) throw RoutineCodecException("trigger_config_too_large")
            triggers += JsonObject(
                linkedMapOf(
                    "config_json" to JsonPrimitive(canonical),
                    "kind" to JsonPrimitive(extra.kind),
                    "trigger_key" to JsonPrimitive(extra.triggerKey),
                ),
            )
        }

        val payload = JsonObject(
            linkedMapOf(
                "assigned_device_id" to JsonPrimitive(draft.deviceId),
                "inputs_json" to JsonPrimitive(inputsJson),
                "max_concurrent_runs" to JsonPrimitive(draft.effectiveRuns),
                "missed_schedule" to JsonPrimitive(draft.effectiveMissed),
                "name" to JsonPrimitive(draft.name),
                "outputs_json" to JsonPrimitive(outputsJson),
                "permissions" to JsonArray(plan.permissions.map { JsonPrimitive(it) }),
                "routine_id" to JsonPrimitive(routineId),
                "steps" to stepsArray,
                "summary" to JsonPrimitive(draft.summary),
                "triggers" to JsonArray(triggers),
                "version_id" to JsonPrimitive(versionId),
                "version_no" to JsonPrimitive(versionNo),
            ),
        )
        if (RoutineCanonicalJson.encode(payload).encodeToByteArray().size > 65536) {
            throw RoutineCodecException("payload_too_large", "Routine definition exceeds 64 KiB.")
        }
        return payload
    }

    fun definitionSha256(edition: JsonObject): String = RoutineCanonicalJson.sha256(edition)

    fun permissionsSha256(steps: List<RoutineStepDraft>): String {
        val grants = JsonArray(
            steps.sortedBy { it.key }.map { step ->
                JsonObject(
                    linkedMapOf(
                        "permissions" to JsonArray(step.permissions.sorted().map { JsonPrimitive(it) }),
                        "step_key" to JsonPrimitive(step.key),
                    ),
                )
            },
        )
        return Sha256Hex.of(RoutineCanonicalJson.encode(grants).encodeToByteArray())
    }

    /**
     * Produces the exact atomic v6 App Data batch (`routines`, `routine_versions`, `routine_steps`,
     * `routine_triggers`, and `routine_editions` when [proposed] is true). Never writes `routine_decisions`.
     */
    fun buildSaveOperations(
        draft: RoutineDraft,
        proposed: Boolean,
        routineId: String = draft.base?.routineId ?: UUID.randomUUID().toString().lowercase(),
        versionId: String = UUID.randomUUID().toString().lowercase(),
        idGenerator: () -> String = { UUID.randomUUID().toString().lowercase() },
    ): RoutineSaveBatch {
        val versionNo = (draft.base?.versionNo ?: 0) + 1
        val edition = encodeEditionPayload(draft, routineId, versionId, versionNo)
        val defDigest = definitionSha256(edition)
        val permDigest = permissionsSha256(draft.steps)

        val ops = mutableListOf<TypedRowOp>()
        if (draft.base == null) {
            val routineFields = linkedMapOf<String, JsonElement>(
                "name" to JsonPrimitive(draft.name),
                "description" to JsonPrimitive(draft.summary),
                "state" to JsonPrimitive(if (draft.schedule != null) "paused" else "active"),
                "assigned_device_id" to JsonPrimitive(draft.deviceId),
                "max_concurrent_runs" to JsonPrimitive(draft.effectiveRuns),
                "missed_schedule" to JsonPrimitive(draft.effectiveMissed),
            )
            ops += TypedRowOp("routines", routineId, "insert", "0", JsonObject(routineFields), container = draft.channelId)
        } else if (draft.base.routineRowVersion != null) {
            val routineUpdate = linkedMapOf<String, JsonElement>(
                "name" to JsonPrimitive(draft.name),
                "description" to JsonPrimitive(draft.summary),
                "assigned_device_id" to JsonPrimitive(draft.deviceId),
                "max_concurrent_runs" to JsonPrimitive(draft.effectiveRuns),
                "missed_schedule" to JsonPrimitive(draft.effectiveMissed),
            )
            val destination = draft.channelId.takeIf { draft.base.originalChannel != null && draft.base.originalChannel != it }
            if (destination != null) routineUpdate["state"] = JsonPrimitive("paused")
            ops += TypedRowOp(
                "routines",
                routineId,
                "update",
                draft.base.routineRowVersion.toString(),
                JsonObject(routineUpdate),
                container = destination,
            )
        }

        val stepsArray = edition.getValue("steps").jsonArray
        val triggersArray = edition.getValue("triggers").jsonArray

        val versionHeader = linkedMapOf<String, JsonElement>(
            "routine_id" to JsonPrimitive(routineId),
            "version_no" to JsonPrimitive(versionNo),
            "summary" to JsonPrimitive(draft.summary),
            "assigned_device_id" to JsonPrimitive(draft.deviceId),
            "definition_sha256" to JsonPrimitive(defDigest),
            "permissions_sha256" to JsonPrimitive(permDigest),
            "step_count" to JsonPrimitive(stepsArray.size),
            "trigger_count" to JsonPrimitive(triggersArray.size),
            "inputs_json" to edition.getValue("inputs_json"),
            "outputs_json" to edition.getValue("outputs_json"),
            "state" to JsonPrimitive(if (proposed) "proposed" else "draft"),
        )
        draft.base?.versionId?.let { versionHeader["supersedes_version_id"] = JsonPrimitive(it) }
        ops += TypedRowOp("routine_versions", versionId, "insert", "0", JsonObject(versionHeader), container = draft.channelId)

        for (stepEl in stepsArray) {
            val stepObj = stepEl.jsonObject
            val rowData = linkedMapOf<String, JsonElement>()
            rowData.putAll(stepObj)
            rowData["version_id"] = JsonPrimitive(versionId)
            if (stepObj.string("kind") != RoutineStepKind.FUNCTION) {
                rowData["function_source"] = JsonNull
            }
            ops += TypedRowOp("routine_steps", idGenerator(), "insert", "0", JsonObject(rowData), container = draft.channelId)
        }

        for (triggerEl in triggersArray) {
            val triggerObj = triggerEl.jsonObject
            val rowData = linkedMapOf<String, JsonElement>()
            rowData.putAll(triggerObj)
            rowData["version_id"] = JsonPrimitive(versionId)
            ops += TypedRowOp("routine_triggers", idGenerator(), "insert", "0", JsonObject(rowData), container = draft.channelId)
        }

        if (proposed) {
            ops += TypedRowOp(
                "routine_editions",
                versionId,
                "insert",
                "0",
                JsonObject(linkedMapOf("payload" to edition)),
                container = draft.channelId,
            )
        }
        if (ops.size > 100) throw RoutineCodecException("batch_too_large", "Routine exceeds the 100-operation batch limit.")

        return RoutineSaveBatch(
            routineId = routineId,
            versionId = versionId,
            versionNo = versionNo,
            definitionSha256 = defDigest,
            permissionsSha256 = permDigest,
            editionPayload = edition,
            ops = ops,
        )
    }

    /**
     * Decodes an immutable `routine_editions.payload` into an editable [RoutineDraft], preserving all unknown
     * keys inside `step.config_json` and `schedule.config_json` and any extra triggers.
     * Verifies [expectedDigest] when provided and fails closed on unsupported kinds or invalid graphs.
     */
    fun decodeEditionPayload(
        payload: JsonObject,
        channelId: String,
        expectedDigest: String? = null,
        routineRowVersion: Long? = null,
        strictValidation: Boolean = true,
    ): RoutineDraft {
        if (expectedDigest != null && definitionSha256(payload) != expectedDigest) {
            throw RoutineCodecException("digest_mismatch", "Routine edition SHA-256 does not match version header.")
        }
        val routineId = payload.string("routine_id") ?: throw RoutineCodecException("invalid_definition")
        val versionId = payload.string("version_id") ?: throw RoutineCodecException("invalid_definition")
        val versionNo = flexibleLong(payload["version_no"])?.toInt() ?: throw RoutineCodecException("invalid_definition")
        val name = payload.string("name") ?: throw RoutineCodecException("invalid_definition")
        val summary = payload.string("summary") ?: throw RoutineCodecException("invalid_definition")
        val deviceId = payload.string("assigned_device_id") ?: throw RoutineCodecException("invalid_definition")
        val inputs = parseStringList(payload.string("inputs_json") ?: "[]")
        val outputs = parseStringMap(payload.string("outputs_json") ?: "{}")

        val rawSteps = payload["steps"] as? JsonArray ?: throw RoutineCodecException("invalid_definition")
        val steps = rawSteps.map { decodeStepObject(it as? JsonObject ?: throw RoutineCodecException("invalid_definition")) }

        val rawTriggers = payload["triggers"] as? JsonArray ?: JsonArray(emptyList())
        val runs = flexibleLong(payload["max_concurrent_runs"])?.toInt() ?: 1
        val missed = payload.string("missed_schedule") ?: RoutineMissedPolicy.CATCH_UP_ONCE
        val triggers = decodeTriggers(
            rawTriggers.map { it as? JsonObject ?: throw RoutineCodecException("invalid_definition") },
            fallbackRuns = runs,
            fallbackMissed = missed,
        )

        val draft = RoutineDraft(
            base = RoutineDraftBase(routineId, versionId, versionNo, routineRowVersion, channelId),
            channelId = channelId,
            name = name,
            summary = summary,
            deviceId = deviceId,
            inputs = inputs,
            outputs = outputs,
            steps = steps,
            schedule = triggers.schedule,
            extraTriggers = triggers.extras,
            manualTriggerConfig = triggers.manualConfig,
            maxConcurrentRuns = runs,
            missedSchedule = missed,
        )
        if (strictValidation) {
            val check = RoutineValidator.validate(draft)
            if (check is RoutinePlanResult.Invalid) {
                throw RoutineCodecException(check.issues.first().code, check.issues.first().message)
            }
        }
        return draft
    }

    /**
     * Reconstructs a `draft` Routine version from `routines` + `routine_versions` + `routine_steps` + `routine_triggers`
     * (where `routine_editions` is omitted per v6 contract).
     */
    fun decodeDraftTables(
        routineRow: JsonObject,
        versionRow: JsonObject,
        stepRows: List<JsonObject>,
        triggerRows: List<JsonObject>,
    ): RoutineDraft {
        val routineId = routineRow.string("id") ?: throw RoutineCodecException("invalid_definition")
        val versionId = versionRow.string("id") ?: throw RoutineCodecException("invalid_definition")
        val channelId = versionRow.string("container_id") ?: routineRow.string("container_id")
            ?: throw RoutineCodecException("invalid_definition")
        val versionNo = flexibleLong(versionRow["version_no"])?.toInt() ?: 1
        val routineRowVersion = flexibleLong(routineRow["row_version"])
        val name = routineRow.string("name") ?: ""
        val summary = versionRow.string("summary") ?: routineRow.string("description") ?: ""
        val deviceId = versionRow.string("assigned_device_id") ?: routineRow.string("assigned_device_id") ?: ""
        val inputs = runCatching { parseStringList(versionRow.string("inputs_json") ?: "[]") }.getOrDefault(emptyList())
        val outputs = runCatching { parseStringMap(versionRow.string("outputs_json") ?: "{}") }.getOrDefault(emptyMap())
        val steps = stepRows.map(::decodeStepObject)
        val runs = flexibleLong(routineRow["max_concurrent_runs"])?.toInt() ?: 1
        val missed = routineRow.string("missed_schedule") ?: RoutineMissedPolicy.CATCH_UP_ONCE
        val triggers = decodeTriggers(triggerRows, fallbackRuns = runs, fallbackMissed = missed)
        return RoutineDraft(
            base = RoutineDraftBase(routineId, versionId, versionNo, routineRowVersion, channelId),
            channelId = channelId,
            name = name,
            summary = summary,
            deviceId = deviceId,
            inputs = inputs,
            outputs = outputs,
            steps = steps,
            schedule = triggers.schedule,
            extraTriggers = triggers.extras,
            manualTriggerConfig = triggers.manualConfig,
            maxConcurrentRuns = runs,
            missedSchedule = missed,
        )
    }

    private fun decodeStepObject(step: JsonObject): RoutineStepDraft {
        val key = step.string("step_key") ?: throw RoutineCodecException("invalid_definition")
        val title = step.string("title") ?: ""
        val kind = step.string("kind") ?: RoutineStepKind.AGENT
        val deps = (step["depends_on"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }.orEmpty()
        val permissions = (step["permissions"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }.orEmpty()
        val functionSource = step.string("function_source") ?: ""
        val rawConfig = step.string("config_json") ?: "{}"
        val configObj = RoutineCanonicalJson.parseObjectOrNull(rawConfig) ?: throw RoutineCodecException("invalid_definition")
        val agentNpub = configObj.string("agent") ?: ""
        val prompt = configObj.string("prompt") ?: ""
        val inputsObj = configObj["inputs"] as? JsonObject
        val inputs = inputsObj?.entries?.mapNotNull { (k, v) ->
            val value = (v as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
            k to value
        }?.toMap(LinkedHashMap()).orEmpty()
        val rawExpected = configObj[RoutineStepDataContract.CONFIG_EXPECTED_DATA]
        val expectedData = (rawExpected as? JsonObject)?.let(RoutineExpectedDataSpec::fromJsonObject)
        val unknownConfig = configObj.entries
            .filter { (k, _) ->
                when (k) {
                    in setOf("agent", "prompt", "inputs") -> false
                    RoutineStepDataContract.CONFIG_EXPECTED_DATA -> expectedData == null
                    else -> true
                }
            }
            .associateTo(LinkedHashMap()) { (k, v) -> k to v }
        return RoutineStepDraft(
            key = key,
            title = title,
            kind = kind,
            agentNpub = agentNpub,
            prompt = prompt,
            dependencies = deps,
            inputs = inputs,
            permissions = permissions,
            functionSource = functionSource,
            expectedData = expectedData,
            unknownConfigFields = unknownConfig,
        )
    }

    private data class DecodedTriggers(
        val schedule: RoutineSchedule?,
        val extras: List<RoutineTriggerDraft>,
        val manualConfig: Map<String, JsonElement>,
    )

    private fun decodeTriggers(
        rows: List<JsonObject>,
        fallbackRuns: Int,
        fallbackMissed: String,
    ): DecodedTriggers {
        var schedule: RoutineSchedule? = null
        var manualConfig: Map<String, JsonElement> = emptyMap()
        var sawManual = false
        val extras = mutableListOf<RoutineTriggerDraft>()
        for (row in rows) {
            val triggerKey = row.string("trigger_key") ?: continue
            val kind = row.string("kind") ?: continue
            val configRaw = row.string("config_json") ?: "{}"
            when (kind) {
                RoutineTriggerKind.MANUAL -> {
                    if (sawManual || triggerKey != RoutineTriggerKind.MANUAL) throw RoutineCodecException("invalid_definition")
                    sawManual = true
                    manualConfig = RoutineCanonicalJson.parseObjectOrNull(configRaw)?.toMap(LinkedHashMap())
                        ?: throw RoutineCodecException("invalid_definition")
                }
                RoutineTriggerKind.SCHEDULE -> {
                    if (schedule != null || triggerKey != RoutineTriggerKind.SCHEDULE) throw RoutineCodecException("invalid_definition")
                    val cfg = RoutineCanonicalJson.parseObjectOrNull(configRaw)
                        ?: throw RoutineCodecException("invalid_schedule_config")
                    val hour = flexibleLong(cfg["hour"])?.toInt() ?: throw RoutineCodecException("invalid_schedule_config")
                    val minute = flexibleLong(cfg["minute"])?.toInt() ?: throw RoutineCodecException("invalid_schedule_config")
                    val timezone = cfg.string("timezone") ?: RoutineSchedule.defaultTimezone()
                    val weekdays = (cfg["weekdays"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
                        ?: RoutineSchedule.ALL_WEEKDAYS
                    val missed = cfg.string("missed") ?: fallbackMissed
                    val runs = flexibleLong(cfg["runs"])?.toInt() ?: fallbackRuns
                    val unknown = cfg.entries
                        .filter { (k, _) -> k !in KNOWN_SCHEDULE_CONFIG_KEYS }
                        .associateTo(LinkedHashMap()) { (k, v) -> k to v }
                    schedule = RoutineSchedule(
                        hour = hour,
                        minute = minute,
                        timezone = timezone,
                        weekdays = weekdays,
                        missed = missed,
                        runs = runs,
                        unknownFields = unknown,
                    )
                }
                else -> {
                    if (kind !in RoutineTriggerKind.SUPPORTED) throw RoutineCodecException("unsupported_trigger_kind")
                    extras += RoutineTriggerDraft(triggerKey = triggerKey, kind = kind, configJson = configRaw)
                }
            }
        }
        return DecodedTriggers(schedule, extras, manualConfig)
    }

    private fun parseStringList(raw: String): List<String> {
        val arr = TowerJson.parseToJsonElement(raw).jsonArray
        return arr.map {
            val p = it as? JsonPrimitive ?: throw RoutineCodecException("invalid_definition")
            if (!p.isString) throw RoutineCodecException("invalid_definition")
            p.content
        }
    }

    private fun parseStringMap(raw: String): Map<String, String> {
        val obj = TowerJson.parseToJsonElement(raw).jsonObject
        val out = linkedMapOf<String, String>()
        for ((k, v) in obj) {
            val p = v as? JsonPrimitive ?: throw RoutineCodecException("invalid_definition")
            if (!p.isString) throw RoutineCodecException("invalid_definition")
            out[k] = p.content
        }
        return out
    }
}
