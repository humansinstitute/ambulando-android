package studio.otherstuff.ambulando.core.routines

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.transport.isUUID
import java.time.ZoneId

/**
 * Live validation, DAG wave layout, dependency editing helpers, and resolved-input preview for Routine v6.
 * Fails closed on unsupported step/trigger kinds, cycles, invalid references, invalid agent npubs, and bounds.
 */
object RoutineValidator {
    val STEP_KEY_PATTERN = Regex("^[a-z][a-z0-9_]{0,63}$")
    val PERMISSION_PATTERN = Regex("^[a-z][a-z0-9_.]{0,127}$")
    val ALLOWED_STEP_FIELDS = setOf("result", "data", "files", "dir")

    fun validate(draft: RoutineDraft): RoutinePlanResult {
        val issues = mutableListOf<RoutineValidationIssue>()

        if (!isValidText(draft.name, 200)) {
            issues += RoutineValidationIssue("invalid_name", "Routine name is required (up to 200 characters).")
        }
        if (!isValidText(draft.summary, 4000)) {
            issues += RoutineValidationIssue("invalid_summary", "Routine summary is required (up to 4,000 characters).")
        }
        if (!isLowercaseUuid(draft.channelId)) {
            issues += RoutineValidationIssue("invalid_channel", "Choose a valid destination channel.")
        }
        if (!isLowercaseUuid(draft.deviceId)) {
            issues += RoutineValidationIssue("invalid_device", "Choose an enrolled Routine device.")
        }

        draft.base?.let { base ->
            if (!isLowercaseUuid(base.routineId) || !isLowercaseUuid(base.versionId) || base.versionNo < 1 || base.versionNo >= Int.MAX_VALUE) {
                issues += RoutineValidationIssue("stale_version", "Base routine version metadata is invalid.")
            }
        }

        if (draft.schedule == null) {
            if (draft.missedSchedule !in RoutineMissedPolicy.SUPPORTED) {
                issues += RoutineValidationIssue("invalid_missed_policy", "Unsupported missed-schedule policy '${draft.missedSchedule}'.")
            }
            if (draft.maxConcurrentRuns < 1) {
                issues += RoutineValidationIssue("invalid_runs", "Max concurrent runs must be at least 1.")
            }
        }
        draft.schedule?.let { schedule ->
            if (schedule.hour !in 0..23 || schedule.minute !in 0..59) {
                issues += RoutineValidationIssue("invalid_schedule_time", "Schedule time must be between 00:00 and 23:59.")
            }
            if (schedule.timezone.isBlank() || runCatching { ZoneId.of(schedule.timezone) }.isFailure) {
                issues += RoutineValidationIssue("invalid_timezone", "Schedule timezone '${schedule.timezone}' is not a valid IANA timezone.")
            }
            if (schedule.weekdays.isEmpty() || schedule.weekdays.size != schedule.weekdays.toSet().size || schedule.weekdays.any { it !in 1..7 }) {
                issues += RoutineValidationIssue("invalid_weekdays", "Choose at least one weekday (Mon–Sun).")
            }
            if (schedule.missed !in RoutineMissedPolicy.SUPPORTED) {
                issues += RoutineValidationIssue("invalid_missed_policy", "Unsupported missed-schedule policy '${schedule.missed}'.")
            }
            if (schedule.runs < 1) {
                issues += RoutineValidationIssue("invalid_runs", "Max concurrent runs must be at least 1.")
            }
        }

        val seenTriggerKeys = hashSetOf(RoutineTriggerKind.MANUAL)
        if (draft.schedule != null) seenTriggerKeys += RoutineTriggerKind.SCHEDULE
        for (trigger in draft.extraTriggers) {
            if (trigger.kind !in RoutineTriggerKind.SUPPORTED || trigger.kind == RoutineTriggerKind.MANUAL || trigger.kind == RoutineTriggerKind.SCHEDULE) {
                issues += RoutineValidationIssue("unsupported_trigger_kind", "Unsupported trigger kind '${trigger.kind}' (fail closed).")
            }
            if (!STEP_KEY_PATTERN.matches(trigger.triggerKey) || !seenTriggerKeys.add(trigger.triggerKey)) {
                issues += RoutineValidationIssue("invalid_trigger_key", "Duplicate or invalid trigger key '${trigger.triggerKey}'.")
            }
            if (RoutineCanonicalJson.parseObjectOrNull(trigger.configJson) == null) {
                issues += RoutineValidationIssue("invalid_trigger_config", "Trigger '${trigger.triggerKey}' has invalid JSON config.")
            }
        }

        if (draft.inputs.size != draft.inputs.toSet().size || draft.inputs.any { !STEP_KEY_PATTERN.matches(it) }) {
            issues += RoutineValidationIssue("invalid_routine_inputs", "Routine inputs must be unique lowercase keys.")
        }

        if (draft.steps.isEmpty() || draft.steps.size > 96) {
            issues += RoutineValidationIssue("invalid_step_count", "Add between 1 and 96 steps.")
        }

        val stepByKey = linkedMapOf<String, RoutineStepDraft>()
        for (step in draft.steps) {
            if (!STEP_KEY_PATTERN.matches(step.key) || step.key == "input") {
                issues += RoutineValidationIssue("invalid_step_key", "Step key '${step.key}' must be lowercase letters/digits/underscores and not 'input'.", step.key)
            } else if (stepByKey.put(step.key, step) != null) {
                issues += RoutineValidationIssue("duplicate_step_key", "Duplicate step key '${step.key}'.", step.key)
            }
            if (!isValidText(step.title, 200)) {
                issues += RoutineValidationIssue("invalid_step_title", "Step '${step.key}' needs a title (up to 200 characters).", step.key)
            }
            if (step.kind !in RoutineStepKind.SUPPORTED) {
                issues += RoutineValidationIssue("unsupported_step_kind", "Step '${step.key}' has unsupported kind '${step.kind}' (fail closed).", step.key)
            }
            // The engine requires `config_json.agent` on every step: an agent session or the agent an action runs as.
            if (!NostrKeys.isValidNpub(step.agentNpub)) {
                issues += RoutineValidationIssue("invalid_step_agent", "Step '${step.title.ifBlank { step.key }}' requires an agent.", step.key)
            }
            if (step.kind == RoutineStepKind.FUNCTION && step.functionSource.isBlank()) {
                issues += RoutineValidationIssue("invalid_function_source", "Function step '${step.key}' is missing source.", step.key)
            }
            if (step.kind in RoutineStepKind.SUPPORTED && !isValidText(step.prompt, 32768)) {
                issues += RoutineValidationIssue("invalid_step_prompt", "Step '${step.title.ifBlank { step.key }}' requires instructions.", step.key)
            }
            step.expectedData?.let { expected ->
                val provider = (step.unknownConfigFields["provider"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                    ?: (step.unknownConfigFields["execution_provider"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                if (provider == "apple_on_device") {
                    issues += RoutineValidationIssue(
                        "expected_data_unsupported_provider",
                        "Step '${step.title.ifBlank { step.key }}': expected structured data is not supported on apple_on_device agents.",
                        step.key,
                    )
                }
                val schemaErrors = RoutineStepData.validateSpec(expected)
                for (err in schemaErrors) {
                    issues += RoutineValidationIssue("invalid_expected_data", "Step '${step.title.ifBlank { step.key }}': $err", step.key)
                }
            }
            if (step.permissions.size != step.permissions.toSet().size || step.permissions.any { !PERMISSION_PATTERN.matches(it) }) {
                issues += RoutineValidationIssue("invalid_permissions", "Step '${step.key}' has invalid or duplicate permissions.", step.key)
            }
            if (step.dependencies.size != step.dependencies.toSet().size) {
                issues += RoutineValidationIssue("duplicate_dependency", "Step '${step.title.ifBlank { step.key }}' lists a duplicate dependency.", step.key)
            }
            for (dep in step.dependencies) {
                if (dep == step.key) {
                    issues += RoutineValidationIssue("self_dependency", "Step '${step.title.ifBlank { step.key }}' cannot depend on itself.", step.key)
                } else if (draft.steps.none { it.key == dep }) {
                    issues += RoutineValidationIssue("missing_dependency", "Step '${step.title.ifBlank { step.key }}' depends on missing step '$dep'.", step.key)
                }
            }
            val depSet = step.dependencies.toSet()
            if ("for_each" in step.unknownConfigFields && draft.steps.none {
                    it.key in depSet && iterationSource(step) in listSources(it)
                }) {
                issues += RoutineValidationIssue("invalid_iteration_source",
                    "Choose an upstream list for '${step.title.ifBlank { step.key }}' or turn off per-item runs.", step.key)
            }
            for ((varName, ref) in step.inputs) {
                if (!STEP_KEY_PATTERN.matches(varName)) {
                    issues += RoutineValidationIssue("invalid_input_key", "Step '${step.key}' has invalid input name '$varName'.", step.key)
                    continue
                }
                val parts = ref.split('.')
                val validRef = parts.size == 2 && (
                    (parts[0] == "input" && parts[1] in draft.inputs) ||
                        (parts[0] in depSet && parts[1] in ALLOWED_STEP_FIELDS)
                    )
                if (!validRef) {
                    issues += RoutineValidationIssue(
                        "invalid_input_mapping",
                        "Step '${step.title.ifBlank { step.key }}' input '$varName' references '$ref', which is not a declared upstream dependency output.",
                        step.key,
                    )
                }
            }
        }

        // Validate routine-level outputs against existing step keys.
        val allKeys = stepByKey.keys
        for ((name, ref) in draft.outputs) {
            val parts = ref.split('.')
            val ok = STEP_KEY_PATTERN.matches(name) && parts.size == 2 && (
                (parts[0] == "input" && parts[1] in draft.inputs) ||
                    (parts[0] in allKeys && parts[1] in ALLOWED_STEP_FIELDS)
                )
            if (!ok) {
                issues += RoutineValidationIssue("invalid_output_mapping", "Routine output '$name' points to invalid reference '$ref'.")
            }
        }

        // Topological sort + wave computation (detects cycles cleanly).
        val done = linkedSetOf<String>()
        val ordered = mutableListOf<RoutineStepDraft>()
        val waves = mutableListOf<RoutineFlowWave>()
        val validSteps = draft.steps.filter { it.key in stepByKey && stepByKey[it.key] === it }
        val remaining = validSteps.toMutableList()
        while (remaining.isNotEmpty()) {
            val ready = remaining.filter { step -> step.dependencies.all { it in done } }
            if (ready.isEmpty()) {
                val cycleKeys = remaining.map { it.key }.joinToString(", ")
                issues += RoutineValidationIssue(
                    "dependency_cycle",
                    "Dependency cycle detected involving: $cycleKeys.",
                    remaining.firstOrNull()?.key,
                )
                break
            }
            waves += RoutineFlowWave(waves.size, ready)
            for (step in ready) {
                done += step.key
                ordered += step
            }
            remaining.removeAll(ready.toSet())
        }

        val allPermissions = ordered.flatMap { it.permissions }.distinct().sorted()
        if (allPermissions.size > 100) {
            issues += RoutineValidationIssue("too_many_permissions", "Routine exceeds the 100 permission limit.")
        }

        if (issues.isNotEmpty()) return RoutinePlanResult.Invalid(issues)

        val consumersByUpstream = mutableMapOf<String, Int>()
        for (step in ordered) {
            for (dep in step.dependencies) {
                consumersByUpstream[dep] = (consumersByUpstream[dep] ?: 0) + 1
            }
        }
        val hasBranches = consumersByUpstream.values.any { it >= 2 } || waves.any { it.steps.size >= 2 }
        val hasJoins = ordered.any { it.dependencies.size >= 2 }

        return RoutinePlanResult.Valid(
            ValidatedRoutinePlan(
                draft = draft,
                topologicalOrder = ordered,
                waves = waves,
                permissions = allPermissions,
                hasBranches = hasBranches,
                hasJoins = hasJoins,
            ),
        )
    }

    /**
     * Returns upstream steps that [targetStepKey] can safely depend on without creating a cycle.
     */
    fun availableUpstreamSteps(draft: RoutineDraft, targetStepKey: String): List<RoutineStepDraft> {
        val dependents = mutableMapOf<String, MutableList<String>>()
        for (step in draft.steps) {
            for (dep in step.dependencies) {
                dependents.getOrPut(dep) { mutableListOf() }.add(step.key)
            }
        }
        // BFS downstream from targetStepKey: any descendant cannot be selected as an upstream dependency.
        val forbidden = hashSetOf(targetStepKey)
        val queue = ArrayDeque<String>()
        queue.add(targetStepKey)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (child in dependents[current].orEmpty()) {
                if (forbidden.add(child)) queue.add(child)
            }
        }
        return draft.steps.filter { it.key !in forbidden }
    }

    /**
     * Binds `<upstreamStepKey>.result` (friendly Final reply) into [targetStepKey]'s `inputs` and `depends_on`.
     */
    fun bindFinalReply(
        draft: RoutineDraft,
        targetStepKey: String,
        upstreamStepKey: String,
        preferredVarName: String? = null,
    ): RoutineDraft = bindUpstreamField(
        draft = draft,
        targetStepKey = targetStepKey,
        upstreamStepKey = upstreamStepKey,
        field = "result",
        preferredVarName = preferredVarName ?: "${upstreamStepKey}_reply",
    )

    /**
     * Binds `<upstreamStepKey>.data` (friendly Saved data) into [targetStepKey]'s `inputs` and `depends_on`.
     */
    fun bindSavedData(
        draft: RoutineDraft,
        targetStepKey: String,
        upstreamStepKey: String,
        preferredVarName: String? = null,
    ): RoutineDraft = bindUpstreamField(
        draft = draft,
        targetStepKey = targetStepKey,
        upstreamStepKey = upstreamStepKey,
        field = "data",
        preferredVarName = preferredVarName ?: "${upstreamStepKey}_data",
    )

    private fun bindUpstreamField(
        draft: RoutineDraft,
        targetStepKey: String,
        upstreamStepKey: String,
        field: String,
        preferredVarName: String,
    ): RoutineDraft {
        val target = draft.steps.firstOrNull { it.key == targetStepKey } ?: return draft
        if (upstreamStepKey == targetStepKey || draft.steps.none { it.key == upstreamStepKey } || field !in ALLOWED_STEP_FIELDS) return draft
        val expectedRef = "$upstreamStepKey.$field"
        val existingVar = target.inputs.entries.firstOrNull { it.value == expectedRef }?.key
        val varName = existingVar ?: uniqueInputVarName(target.inputs.keys, preferredVarName)
        val updatedDeps = if (upstreamStepKey in target.dependencies) target.dependencies else target.dependencies + upstreamStepKey
        val updatedInputs = LinkedHashMap(target.inputs).apply { put(varName, expectedRef) }
        return draft.copy(
            steps = draft.steps.map { step ->
                if (step.key == targetStepKey) step.copy(dependencies = updatedDeps, inputs = updatedInputs) else step
            },
        )
    }

    /**
     * Removes an input mapping [varName] from [targetStepKey] and removes its upstream step from `depends_on`
     * if no remaining input on [targetStepKey] references that upstream step.
     */
    fun unbindInput(draft: RoutineDraft, targetStepKey: String, varName: String): RoutineDraft {
        return draft.copy(
            steps = draft.steps.map { step ->
                if (step.key != targetStepKey) return@map step
                val removedRef = step.inputs[varName] ?: return@map step
                val updatedInputs = LinkedHashMap(step.inputs).apply { remove(varName) }
                val removedUpstream = removedRef.substringBefore('.', "")
                val stillReferenced = iterationSource(step).substringBefore('.') == removedUpstream ||
                    updatedInputs.values.any { it.substringBefore('.', "") == removedUpstream }
                val updatedDeps = if (stillReferenced) step.dependencies else step.dependencies.filterNot { it == removedUpstream }
                step.copy(dependencies = updatedDeps, inputs = updatedInputs)
            },
        )
    }

    fun addAgentStep(
        draft: RoutineDraft,
        defaultAgentNpub: String,
        upstreamStepKey: String? = null,
        parallelToStepKey: String? = null,
    ): RoutineDraft {
        val existingKeys = draft.steps.mapTo(hashSetOf()) { it.key }
        val nextIndex = draft.steps.size + 1
        val newKey = generateUniqueStepKey(existingKeys, "step_$nextIndex")
        val parallelSibling = parallelToStepKey?.let { key -> draft.steps.firstOrNull { it.key == key } }
        val title = when {
            parallelSibling != null -> "Parallel session $nextIndex"
            draft.steps.isEmpty() -> "Start an agent session"
            else -> "Follow-up session $nextIndex"
        }
        val initialDeps: List<String>
        val initialInputs: Map<String, String>
        if (parallelSibling != null) {
            initialDeps = parallelSibling.dependencies
            initialInputs = LinkedHashMap(parallelSibling.inputs)
        } else if (upstreamStepKey != null && draft.steps.any { it.key == upstreamStepKey }) {
            initialDeps = listOf(upstreamStepKey)
            initialInputs = linkedMapOf(uniqueInputVarName(emptySet(), "${upstreamStepKey}_reply") to "$upstreamStepKey.result")
        } else {
            initialDeps = emptyList()
            initialInputs = emptyMap()
        }
        val newStep = RoutineStepDraft(
            key = newKey,
            title = title,
            kind = RoutineStepKind.AGENT,
            agentNpub = defaultAgentNpub,
            prompt = "",
            dependencies = initialDeps,
            inputs = initialInputs,
        )
        return draft.copy(steps = draft.steps + newStep)
    }

    fun listSources(step: RoutineStepDraft): List<String> {
        val schema = step.expectedData?.schema ?: return emptyList()
        if (schema["type"] == JsonPrimitive("array")) return listOf(step.key)
        val properties = schema["properties"] as? JsonObject ?: return emptyList()
        return properties.filterValues { (it as? JsonObject)?.get("type") == JsonPrimitive("array") }
            .keys.sorted().map { "${step.key}.$it" }
    }

    fun iterationSource(step: RoutineStepDraft): String =
        (step.unknownConfigFields["for_each"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

    fun withIteration(step: RoutineStepDraft, source: String): RoutineStepDraft {
        val previous = iterationSource(step).substringBefore('.')
        val dependencies = step.dependencies.toMutableList()
        if (step.inputs.values.none { it.startsWith("$previous.") }) dependencies.remove(previous)
        val config = step.unknownConfigFields.toMutableMap()
        if (source.isEmpty()) {
            config.remove("for_each")
        } else {
            config["for_each"] = JsonPrimitive(source)
            val upstream = source.substringBefore('.')
            if (upstream !in dependencies) dependencies.add(upstream)
        }
        return step.copy(dependencies = dependencies, unknownConfigFields = config)
    }

    fun removeStep(draft: RoutineDraft, stepKey: String): RoutineDraft {
        val remaining = draft.steps.filterNot { it.key == stepKey }.map { step ->
            val cleanedInputs = step.inputs.filterValues { it.substringBefore('.', "") != stepKey }
            val cleanedDeps = step.dependencies.filterNot { it == stepKey }
            val cleaned = step.copy(dependencies = cleanedDeps, inputs = cleanedInputs)
            if (iterationSource(step).substringBefore('.') == stepKey) withIteration(cleaned, "") else cleaned
        }
        val cleanedOutputs = draft.outputs.filterValues { it.substringBefore('.', "") != stepKey }
        return draft.copy(steps = remaining, outputs = cleanedOutputs)
    }

    fun reorderStep(draft: RoutineDraft, stepKey: String, delta: Int): RoutineDraft {
        val index = draft.steps.indexOfFirst { it.key == stepKey }
        if (index < 0) return draft
        val targetIndex = (index + delta).coerceIn(0, draft.steps.lastIndex)
        if (targetIndex == index) return draft
        val list = draft.steps.toMutableList()
        val item = list.removeAt(index)
        list.add(targetIndex, item)
        return draft.copy(steps = list)
    }

    fun generateUniqueStepKey(existingKeys: Set<String>, preferred: String): String {
        val sanitized = preferred.lowercase()
            .replace(Regex("[^a-z0-9_]+"), "_")
            .trim('_')
            .let { if (it.isEmpty() || !it[0].isLetter() || it == "input") "step_$it" else it }
            .take(56)
            .ifEmpty { "step" }
        if (sanitized !in existingKeys && sanitized != "input") return sanitized
        var suffix = 2
        while (true) {
            val candidate = "${sanitized}_$suffix".take(64)
            if (candidate !in existingKeys) return candidate
            suffix++
        }
    }

    /**
     * Produces a human-friendly flow & resolved-input preview even while a draft has incomplete fields,
     * falling back to declaration order if cycles exist.
     */
    fun buildPreview(draft: RoutineDraft, agentLabels: Map<String, String> = emptyMap()): List<RoutineStepPreview> {
        val stepByKey = draft.steps.associateBy { it.key }
        val waves = when (val result = validate(draft)) {
            is RoutinePlanResult.Valid -> result.plan.waves
            is RoutinePlanResult.Invalid -> fallbackWaves(draft.steps)
        }
        val sampleReplies = linkedMapOf<String, String>()
        val previews = mutableListOf<RoutineStepPreview>()
        for (wave in waves) {
            val parallel = wave.steps.size > 1
            wave.steps.forEachIndexed { pos, step ->
                val displayNumber = if (parallel) {
                    val letter = ('A'.code + pos).toChar()
                    "${wave.index + 1}$letter"
                } else {
                    "${wave.index + 1}"
                }
                val agentLabel = agentLabels[step.agentNpub]?.takeIf { it.isNotBlank() }
                    ?: step.agentNpub.takeIf { it.isNotBlank() }?.take(14)?.plus("…")
                    ?: "Unassigned agent"
                val resolvedInputs = step.inputs.entries.map { (varName, ref) ->
                    val parts = ref.split('.')
                    val srcKey = parts.getOrNull(0)
                    val field = parts.getOrNull(1) ?: ""
                    if (srcKey == "input") {
                        RoutineResolvedInput(
                            varName = varName,
                            reference = ref,
                            sourceStepKey = null,
                            sourceStepTitle = null,
                            sourceAgentLabel = null,
                            field = field,
                            friendlyLabel = "Routine input · $field ($ref)",
                        )
                    } else {
                        val srcStep = srcKey?.let { stepByKey[it] }
                        val srcAgent = srcStep?.agentNpub?.let { npub -> agentLabels[npub] }
                        val fieldLabel = when (field) {
                            "result" -> "Final reply"
                            "data" -> "Saved data"
                            else -> field
                        }
                        val who = srcAgent ?: srcStep?.title?.ifBlank { srcKey } ?: srcKey.orEmpty()
                        RoutineResolvedInput(
                            varName = varName,
                            reference = ref,
                            sourceStepKey = srcKey,
                            sourceStepTitle = srcStep?.title,
                            sourceAgentLabel = srcAgent,
                            field = field,
                            friendlyLabel = "$who · $fieldLabel ($ref)",
                        )
                    }
                }
                val sampleReply = "Illustrative final reply from ${step.title.ifBlank { step.key }} ($agentLabel)."
                sampleReplies[step.key] = sampleReply
                val promptPreview = buildString {
                    append(step.prompt.ifBlank { "(No instructions entered yet)" })
                    if (resolvedInputs.isNotEmpty()) {
                        append("\n\nResolved inputs:")
                        for (input in resolvedInputs) {
                            val sampleValue = input.sourceStepKey?.let { sampleReplies[it] } ?: "<${input.reference}>"
                            append("\n• ${input.varName} ← ${input.friendlyLabel}\n  \"$sampleValue\"")
                        }
                    }
                }
                val convention = if (step.isAgent) RoutineStepData.buildPromptConventionPreview(draft, step, stepByKey) else null
                previews += RoutineStepPreview(
                    step = step,
                    displayNumber = displayNumber,
                    waveIndex = wave.index,
                    isParallel = parallel,
                    isJoin = step.dependencies.size >= 2,
                    agentLabel = agentLabel,
                    resolvedInputs = resolvedInputs,
                    effectivePromptPreview = promptPreview,
                    sampleReply = sampleReply,
                    promptConvention = convention,
                )
            }
        }
        return previews
    }

    private fun fallbackWaves(steps: List<RoutineStepDraft>): List<RoutineFlowWave> {
        val done = hashSetOf<String>()
        val remaining = steps.toMutableList()
        val waves = mutableListOf<RoutineFlowWave>()
        while (remaining.isNotEmpty()) {
            val ready = remaining.filter { step -> step.dependencies.all { it in done } }
            if (ready.isEmpty()) {
                waves += RoutineFlowWave(waves.size, remaining.toList())
                break
            }
            waves += RoutineFlowWave(waves.size, ready)
            done += ready.map { it.key }
            remaining.removeAll(ready.toSet())
        }
        return waves
    }

    private fun uniqueInputVarName(existing: Set<String>, preferred: String): String {
        val base = preferred.lowercase().replace(Regex("[^a-z0-9_]+"), "_").trim('_')
            .let { if (it.isEmpty() || !it[0].isLetter()) "input_$it" else it }
            .take(56)
            .ifEmpty { "upstream_reply" }
        if (base !in existing) return base
        var n = 2
        while (true) {
            val candidate = "${base}_$n".take(64)
            if (candidate !in existing) return candidate
            n++
        }
    }

    private fun isValidText(value: String, maxChars: Int): Boolean =
        value.trim().isNotEmpty() && value.length <= maxChars && '\u0000' !in value

    internal fun isLowercaseUuid(value: String): Boolean =
        value == value.lowercase() && isUUID(value)
}
