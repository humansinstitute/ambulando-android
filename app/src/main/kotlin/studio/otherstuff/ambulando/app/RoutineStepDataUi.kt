package studio.otherstuff.ambulando.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.IconButton
import studio.otherstuff.ambulando.app.ui.theme.OutlinedButton
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import studio.otherstuff.ambulando.core.routines.ExpectedDataSpecResult
import studio.otherstuff.ambulando.core.routines.RoutineDraft
import studio.otherstuff.ambulando.core.routines.RoutineExpectedDataSpec
import studio.otherstuff.ambulando.core.routines.RoutineExpectedVariable
import studio.otherstuff.ambulando.core.routines.RoutinePromptConventionPreview
import studio.otherstuff.ambulando.core.routines.RoutineSavedVariable
import studio.otherstuff.ambulando.core.routines.RoutineStepData
import studio.otherstuff.ambulando.core.routines.RoutineStepDataContract
import studio.otherstuff.ambulando.core.routines.RoutineStepDraft
import studio.otherstuff.ambulando.core.routines.RoutineStepPreview
import studio.otherstuff.ambulando.core.routines.RoutineStepResultRecord
import studio.otherstuff.ambulando.core.routines.RoutineVariableType

private data class EditableVariableRow(
    val id: Int,
    val key: String,
    val nameText: String,
    val type: RoutineVariableType?,
    val propertySchema: JsonObject,
    val required: Boolean,
) {
    val isComplex: Boolean get() = type == null

    fun toExpectedVariable(): RoutineExpectedVariable = RoutineExpectedVariable(
        key = key,
        label = nameText,
        type = type,
        propertySchema = type?.jsonSchemaProperty() ?: propertySchema,
        required = required,
    )
}

/**
 * Revision 2 Expected Data editor aligned to the confirmed `step.config_json.expected_data` contract:
 * - Form mode (`mode: "fields"`) with typed variables (Text, Number, Percentage 0–100, List)
 * - Lossless Advanced mode (`mode: "advanced"`) for nested JSON Schema objects and lists of objects
 * - Optional validation toggle (`validate`, `max_repair_attempts: 0|1`)
 */
@Composable
internal fun StepExpectedDataEditor(
    step: RoutineStepDraft,
    onUpdate: (RoutineExpectedDataSpec?) -> Unit,
) {
    val amb = Amb.colors
    var nextRowId by remember(step.key) { mutableStateOf(1) }
    var rows by remember(step.key) {
        mutableStateOf(
            RoutineStepData.extractVariables(step.expectedData).mapIndexed { idx, v ->
                EditableVariableRow(idx + 1, v.key, v.label, v.type, v.propertySchema, v.required)
            }.also { nextRowId = it.size + 1 },
        )
    }
    var advancedOpen by remember(step.key) { mutableStateOf(false) }
    var advancedText by remember(step.key) {
        mutableStateOf(step.expectedData?.let { RoutineStepData.prettyPrint(it.schema) }.orEmpty())
    }
    var formError by remember(step.key) { mutableStateOf<String?>(null) }
    var lastCommittedSpec by remember(step.key) { mutableStateOf(step.expectedData) }

    LaunchedEffect(step.expectedData) {
        if (step.expectedData != lastCommittedSpec) {
            lastCommittedSpec = step.expectedData
            rows = RoutineStepData.extractVariables(step.expectedData).mapIndexed { idx, v ->
                EditableVariableRow(idx + 1, v.key, v.label, v.type, v.propertySchema, v.required)
            }
            nextRowId = rows.size + 1
            if (!advancedOpen) {
                advancedText = step.expectedData?.let { RoutineStepData.prettyPrint(it.schema) }.orEmpty()
            }
            formError = null
        }
    }

    fun commitRows(next: List<EditableVariableRow>) {
        rows = next
        if (next.isEmpty()) {
            formError = null
            lastCommittedSpec = null
            advancedText = ""
            onUpdate(null)
            return
        }
        when (val built = RoutineStepData.buildSpecFromVariables(next.map { it.toExpectedVariable() }, step.expectedData)) {
            is ExpectedDataSpecResult.Valid -> {
                formError = null
                lastCommittedSpec = built.spec
                advancedText = built.spec?.let { RoutineStepData.prettyPrint(it.schema) }.orEmpty()
                onUpdate(built.spec)
            }
            is ExpectedDataSpecResult.Invalid -> {
                formError = "${built.message} Preview keeps the last valid form."
            }
        }
    }

    Column(
        Modifier.fillMaxWidth()
            .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusControl))
            .padding(10.dp)
            .testTag("routines.step.${step.key}.expectedData"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Expected Data", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Text("Optional", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground)
        }

        Text("Saving step results requires the optional version 8 update in Manage Workspace. You can edit the definition without it.",
            style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
        if (!advancedOpen) {
            if (rows.isNotEmpty()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Variable name", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground, modifier = Modifier.weight(1.2f))
                    Text("Type", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground, modifier = Modifier.weight(1f))
                }
            }
            rows.forEachIndexed { idx, row ->
                Row(
                    Modifier.fillMaxWidth().testTag("routines.step.${step.key}.var.$idx"),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (row.isComplex) {
                        Column(
                            Modifier.weight(1f)
                                .background(amb.muted, RoundedCornerShape(Amb.radiusControl))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            Text(row.nameText.ifBlank { row.key }, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(
                                "${row.toExpectedVariable().typeSummary().replaceFirstChar { it.uppercase() }} · Edit in Advanced mode",
                                style = MaterialTheme.typography.labelSmall,
                                color = amb.mutedForeground,
                            )
                        }
                    } else {
                        OutlinedTextField(
                            value = row.nameText,
                            onValueChange = { nextName ->
                                commitRows(rows.map { if (it.id == row.id) it.copy(nameText = nextName, key = RoutineStepData.normalizeKey(nextName)) else it })
                            },
                            placeholder = { Text("Name") },
                            singleLine = true,
                            modifier = Modifier.weight(1.2f).testTag("routines.step.${step.key}.var.$idx.name"),
                        )
                        VariableTypePicker(
                            value = row.type ?: RoutineVariableType.TEXT,
                            tag = "routines.step.${step.key}.var.$idx.type",
                            modifier = Modifier.weight(1f),
                        ) { picked ->
                            commitRows(rows.map { if (it.id == row.id) it.copy(type = picked, propertySchema = picked.jsonSchemaProperty()) else it })
                        }
                    }
                    IconButton(
                        onClick = { commitRows(rows.filterNot { it.id == row.id }) },
                        modifier = Modifier.testTag("routines.step.${step.key}.var.$idx.remove"),
                    ) {
                        Icon(Icons.Outlined.Close, "Remove variable ${row.nameText.ifBlank { row.key }}")
                    }
                }
            }
            OutlinedButton(
                onClick = {
                    val id = nextRowId++
                    commitRows(
                        rows + EditableVariableRow(
                            id = id,
                            key = "",
                            nameText = "",
                            type = RoutineVariableType.TEXT,
                            propertySchema = RoutineVariableType.TEXT.jsonSchemaProperty(),
                            required = true,
                        ),
                    )
                },
                modifier = Modifier.testTag("routines.step.${step.key}.addVar"),
            ) { Text("＋ Add variable") }
        } else {
            Text(
                "Define nested JSON Schema for the agent (objects, lists of objects, ranges, enums). Switching back to Form mode keeps nested structures intact.",
                style = MaterialTheme.typography.bodySmall,
                color = amb.mutedForeground,
            )
            OutlinedTextField(
                value = advancedText,
                onValueChange = { nextJson ->
                    advancedText = nextJson
                    when (val parsed = RoutineStepData.parseAdvancedSchemaJson(nextJson, step.expectedData)) {
                        is ExpectedDataSpecResult.Valid -> {
                            formError = null
                            lastCommittedSpec = parsed.spec
                            rows = RoutineStepData.extractVariables(parsed.spec).mapIndexed { idx, v ->
                                EditableVariableRow(idx + 1, v.key, v.label, v.type, v.propertySchema, v.required)
                            }
                            nextRowId = rows.size + 1
                            onUpdate(parsed.spec)
                        }
                        is ExpectedDataSpecResult.Invalid -> {
                            formError = parsed.message
                        }
                    }
                },
                label = { Text("Expected JSON Schema") },
                placeholder = {
                    Text(
                        "{\n  \"type\": \"object\",\n  \"properties\": {\n    \"ideas\": {\"type\": \"array\", \"items\": {\"type\": \"object\", \"properties\": {\"title\": {\"type\": \"string\"}}}}\n  },\n  \"required\": [\"ideas\"]\n}",
                    )
                },
                minLines = 6,
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.fillMaxWidth().testTag("routines.step.${step.key}.advancedJson"),
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = {
                    if (!advancedOpen) {
                        advancedText = step.expectedData?.let { RoutineStepData.prettyPrint(it.schema) }.orEmpty()
                        formError = null
                        advancedOpen = true
                    } else {
                        // Return to Form mode losslessly from the last valid expectedData spec.
                        rows = RoutineStepData.extractVariables(step.expectedData).mapIndexed { idx, v ->
                            EditableVariableRow(idx + 1, v.key, v.label, v.type, v.propertySchema, v.required)
                        }
                        nextRowId = rows.size + 1
                        advancedText = step.expectedData?.let { RoutineStepData.prettyPrint(it.schema) }.orEmpty()
                        formError = null
                        advancedOpen = false
                    }
                },
                modifier = Modifier.testTag("routines.step.${step.key}.advancedToggle"),
            ) { Text(if (advancedOpen) "Form mode" else "Advanced mode") }
            if (!advancedOpen && step.expectedData?.let { RoutineStepData.hasNestedSchema(it.schema) } == true) {
                Text(
                    "Nested JSON preserved",
                    style = MaterialTheme.typography.labelSmall,
                    color = amb.mutedForeground,
                    modifier = Modifier.padding(start = 6.dp).testTag("routines.step.${step.key}.nestedBadge"),
                )
            }
        }

        formError?.let { msg ->
            Text(msg, color = amb.destructive, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("routines.step.${step.key}.expectedDataError"))
        }

        step.expectedData?.let { currentSpec ->
            HorizontalDivider()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Validate saved data", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Switch(
                    checked = currentSpec.validate,
                    onCheckedChange = { on ->
                        val updated = currentSpec.copy(validate = on, maxRepairAttempts = if (on) 1 else 0)
                        lastCommittedSpec = updated
                        onUpdate(updated)
                    },
                    modifier = Modifier.testTag("routines.step.${step.key}.validate"),
                )
            }
            Text(
                if (currentSpec.validate) {
                    "Check the saved values against the variable types before the next step starts. On a mismatch, the agent gets one corrective retry; if the retry fails, results are preserved for review."
                } else {
                    "The next step starts without checking the saved values or asking the agent to retry."
                },
                style = MaterialTheme.typography.bodySmall,
                color = amb.mutedForeground,
                modifier = Modifier.testTag("routines.step.${step.key}.validateHelp"),
            )
        }
    }
}

@Composable
private fun VariableTypePicker(
    value: RoutineVariableType,
    tag: String,
    modifier: Modifier = Modifier,
    onPick: (RoutineVariableType) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().testTag(tag)) {
            Text(value.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            RoutineVariableType.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option.label) },
                    onClick = { open = false; onPick(option) },
                    modifier = Modifier.testTag("$tag.option.${option.name}"),
                )
            }
        }
    }
}

/**
 * Read-only Agent prompt preview showing the user's prompt plus automatically injected Ambulando CLI instructions
 * and generated JSON Schema.
 */
@Composable
internal fun StepPromptConventionPreviewCard(
    stepKey: String,
    preview: RoutineStepPreview,
) {
    val amb = Amb.colors
    val convention: RoutinePromptConventionPreview? = preview.promptConvention
    var showGeneratedJson by remember(stepKey) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth()
            .background(amb.muted, RoundedCornerShape(Amb.radiusControl))
            .padding(10.dp)
            .testTag("routines.step.$stepKey.preview"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("YOUR PROMPT", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground)
        Text(preview.effectivePromptPreview, style = MaterialTheme.typography.bodySmall)
        if (convention != null && (convention.writeInstruction != null || convention.upstreamDataReads.isNotEmpty())) {
            HorizontalDivider()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Added automatically", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                Text("Read only", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground)
            }
            Text(
                "Routine   ${convention.routineLabel}\nRun       ${convention.runLabel}\nStep      ${convention.stepKey}",
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.fillMaxWidth()
                    .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusControl))
                    .padding(8.dp),
            )
            if (convention.upstreamDataReads.isNotEmpty()) {
                Text("Read previous step data via the Ambulando CLI:", style = MaterialTheme.typography.bodySmall)
                convention.upstreamDataReads.forEach { read ->
                    Text(
                        "${read.stepTitle} (${read.varName}): ${read.cliCommand}",
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                }
            }
            convention.writeInstruction?.let { writeText ->
                Text(writeText, style = MaterialTheme.typography.bodySmall)
                convention.cliSetCommand?.let { cmd ->
                    Text(
                        cmd,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.fillMaxWidth()
                            .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusControl))
                            .padding(8.dp),
                    )
                }
                if (convention.expectedSummaryLines.isNotEmpty()) {
                    Column(
                        Modifier.fillMaxWidth()
                            .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusControl))
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        convention.expectedSummaryLines.forEach { line ->
                            Text("• $line", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                convention.generatedJson?.let { rawJson ->
                    TextButton(
                        onClick = { showGeneratedJson = !showGeneratedJson },
                        modifier = Modifier.testTag("routines.step.$stepKey.generatedJsonToggle"),
                    ) { Text(if (showGeneratedJson) "Hide generated JSON" else "View generated JSON") }
                    if (showGeneratedJson) {
                        Text(
                            rawJson,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.fillMaxWidth()
                                .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusControl))
                                .padding(8.dp)
                                .testTag("routines.step.$stepKey.generatedJson"),
                        )
                    }
                }
            }
            Text(convention.replyInstruction, style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
        }
    }
}

private const val RAW_JSON_DISPLAY_CHAR_LIMIT = 32_768
private const val LARGE_LIST_PREVIEW_LIMIT = 50

private fun formatRawJsonForDisplay(rawJson: String): String {
    val pretty = if (rawJson.length <= 131_072) RoutineStepData.prettyPrintJsonString(rawJson) ?: rawJson else rawJson
    return if (pretty.length <= RAW_JSON_DISPLAY_CHAR_LIMIT) {
        pretty
    } else {
        val totalBytes = rawJson.encodeToByteArray().size
        pretty.take(RAW_JSON_DISPLAY_CHAR_LIMIT) + "\n… (showing first $RAW_JSON_DISPLAY_CHAR_LIMIT chars of $totalBytes bytes)"
    }
}

/**
 * Expandable Runs display for one step's saved structured data, raw JSON, validation/retry status,
 * targeted NStack load for omitted (>64 KiB) data, and downstream Ambulando CLI consumers.
 */
@Composable
internal fun RunStepSavedDataSection(
    stepKey: String,
    step: RoutineStepResultRecord,
    draft: RoutineDraft?,
    agents: List<RoutineAgentOption>,
    onLoadStepData: (suspend () -> String)? = null,
) {
    val amb = Amb.colors
    val scope = rememberCoroutineScope()
    val stepDef = remember(draft, stepKey) { draft?.steps?.firstOrNull { it.key == stepKey } }
    var fetchedDataJson by remember(step.id, step.dataJson, step.stepData) { mutableStateOf<String?>(null) }
    var loadingData by remember(step.id, step.stepData) { mutableStateOf(false) }
    var loadError by remember(step.id, step.stepData) { mutableStateOf<String?>(null) }

    val effectiveDataJson = step.dataJson ?: fetchedDataJson
    val savedVars = remember(effectiveDataJson, stepDef?.expectedData) {
        RoutineStepData.parseSavedVariables(effectiveDataJson, stepDef?.expectedData)
    }
    var showRawJson by remember(step.id, step.stepData) { mutableStateOf(false) }
    val displayRawJson = remember(effectiveDataJson, showRawJson, savedVars == null) {
        if (effectiveDataJson != null && (showRawJson || savedVars == null)) {
            formatRawJsonForDisplay(effectiveDataJson)
        } else {
            null
        }
    }

    // Validation & corrective retry status (confirmed completion summary fields).
    val hasValidationInfo = step.repairAttempted || step.validationErrors.isNotEmpty() || step.attempt > 1
    if (hasValidationInfo) {
        val passed = step.state in setOf("succeeded", "completed") && step.validationErrors.isEmpty()
        Column(
            Modifier.fillMaxWidth()
                .background(if (passed) amb.successBackground else amb.muted, RoundedCornerShape(Amb.radiusControl))
                .padding(8.dp)
                .testTag("routines.stepResult.$stepKey.validation"),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            val heading = when {
                passed && step.repairAttempted -> "Attempt ${step.attempt} · Passed after corrective retry"
                passed -> "Attempt ${step.attempt} · Passed"
                step.repairAttempted -> "Attempt ${step.attempt} · Validation failed after retry"
                else -> "Attempt ${step.attempt} · Validation failed"
            }
            Text(
                heading,
                style = MaterialTheme.typography.labelMedium,
                color = if (passed) amb.success else amb.destructive,
            )
            step.validationErrors.forEach { err ->
                Text(err.displayText(), style = MaterialTheme.typography.bodySmall, color = amb.destructive)
            }
        }
    }

    // Conversational result.
    if (step.result.isNotBlank()) {
        Text("RESULT", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground)
        Text(step.result, style = MaterialTheme.typography.bodySmall)
    } else if (effectiveDataJson == null && !step.dataOmitted) {
        Text("Output  No output", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
    }

    // Saved structured data (expandable variables + View saved JSON).
    if (savedVars != null) {
        Column(
            Modifier.fillMaxWidth()
                .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusControl))
                .padding(8.dp)
                .testTag("routines.stepResult.$stepKey.savedData"),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Saved data", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                Text(
                    "${savedVars.size} variable${if (savedVars.size == 1) "" else "s"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = amb.success,
                )
            }
            step.stepData?.let { meta ->
                val sizeLabel = meta.sizeBytes?.let { bytes ->
                    if (bytes >= 1024) "${bytes / 1024} KB" else "$bytes B"
                }
                val parts = listOfNotNull("rev ${meta.revision}", sizeLabel, if (meta.storedInNstack) "NStack" else null)
                Text(parts.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground)
            }
            savedVars.forEach { variable ->
                SavedVariableRow(stepKey = stepKey, variable = variable)
            }
            if (effectiveDataJson != null) {
                TextButton(
                    onClick = { showRawJson = !showRawJson },
                    modifier = Modifier.testTag("routines.stepResult.$stepKey.rawJsonToggle"),
                ) { Text(if (showRawJson) "Hide saved JSON" else "View saved JSON") }
                if (showRawJson && displayRawJson != null) {
                    Text(
                        displayRawJson,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.fillMaxWidth()
                            .background(amb.muted, RoundedCornerShape(Amb.radiusControl))
                            .padding(8.dp)
                            .testTag("routines.stepResult.$stepKey.rawJson"),
                    )
                }
            }
        }
    } else if (displayRawJson != null) {
        Column(
            Modifier.fillMaxWidth()
                .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusControl))
                .padding(8.dp)
                .testTag("routines.stepResult.$stepKey.savedData"),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("Saved data", style = MaterialTheme.typography.labelLarge)
            Text(
                displayRawJson,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.testTag("routines.stepResult.$stepKey.rawJson"),
            )
        }
    } else if (step.dataOmitted) {
        Column(
            Modifier.fillMaxWidth()
                .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusControl))
                .padding(8.dp)
                .testTag("routines.stepResult.$stepKey.dataOmitted"),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val sizeNote = step.stepData?.sizeBytes?.let { bytes ->
                if (bytes >= 1024) " (${bytes / 1024} KB)" else " ($bytes B)"
            }.orEmpty()
            Text(
                "Saved data$sizeNote is stored in NStack and omitted from the compact run summary.",
                style = MaterialTheme.typography.bodySmall,
                color = amb.mutedForeground,
            )
            if (onLoadStepData != null) {
                OutlinedButton(
                    enabled = !loadingData,
                    onClick = {
                        loadingData = true
                        loadError = null
                        scope.launch {
                            try {
                                fetchedDataJson = onLoadStepData()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                loadError = when (e.message) {
                                    "step_data_schema_required" -> "Saved data needs the optional version 8 update in Manage Workspace."
                                    "digest_mismatch", "routine_scope_mismatch" -> "Saved data could not be verified for this run."
                                    else -> "Saved data is unavailable. Check your channel access and try again."
                                }
                            } finally {
                                loadingData = false
                            }
                        }
                    },
                    modifier = Modifier.testTag("routines.stepResult.$stepKey.loadData"),
                ) { Text(if (loadingData) "Loading saved data…" else "Load saved data") }
            }
            loadError?.let { err ->
                Text(err, style = MaterialTheme.typography.bodySmall, color = amb.destructive)
            }
            Text(
                "Ambulando CLI: ${RoutineStepDataContract.cliGetCommand(stepKey)}",
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = amb.mutedForeground,
            )
        }
    }

    // Downstream steps consuming this step's saved data via Ambulando CLI.
    val consumers = remember(draft, stepKey) {
        draft?.steps.orEmpty().filter { s -> s.inputs.values.any { it == "$stepKey.data" } }
    }
    if (consumers.isNotEmpty() && (effectiveDataJson != null || step.dataOmitted)) {
        Column(
            Modifier.fillMaxWidth()
                .background(amb.muted, RoundedCornerShape(Amb.radiusControl))
                .padding(8.dp)
                .testTag("routines.stepResult.$stepKey.consumers"),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            consumers.forEach { consumer ->
                val who = agents.firstOrNull { it.npub == consumer.agentNpub }?.label ?: consumer.agentNpub.take(12)
                Text("${consumer.title.ifBlank { consumer.key }} · $who", style = MaterialTheme.typography.labelMedium)
                Text(
                    "Read saved data via the Ambulando CLI: ${RoutineStepDataContract.cliGetCommand(stepKey)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = amb.mutedForeground,
                )
            }
        }
    }
}

@Composable
private fun SavedVariableRow(
    stepKey: String,
    variable: RoutineSavedVariable,
) {
    val amb = Amb.colors
    var expanded by remember(stepKey, variable.key) { mutableStateOf(false) }
    var showAllItems by remember(stepKey, variable.key) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                .let { mod -> if (variable.isExpandable) mod.clickable { expanded = !expanded } else mod }
                .padding(vertical = 2.dp)
                .testTag("routines.stepResult.$stepKey.var.${variable.key}"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(variable.label, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            Text(
                if (variable.isExpandable) "${if (expanded) "▾" else "▸"} ${variable.summaryText}" else variable.summaryText,
                style = MaterialTheme.typography.bodySmall,
                color = if (variable.isExpandable) MaterialTheme.colorScheme.primary else amb.mutedForeground,
            )
        }
        if (expanded && variable.isExpandable) {
            Column(
                Modifier.fillMaxWidth()
                    .padding(start = 10.dp, top = 4.dp, bottom = 4.dp)
                    .background(amb.muted, RoundedCornerShape(Amb.radiusControl))
                    .padding(8.dp)
                    .testTag("routines.stepResult.$stepKey.var.${variable.key}.expanded"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                when (val value = variable.value) {
                    is JsonArray -> {
                        val visibleItems = if (showAllItems || value.size <= LARGE_LIST_PREVIEW_LIMIT) {
                            value
                        } else {
                            value.subList(0, LARGE_LIST_PREVIEW_LIMIT)
                        }
                        if (value.isEmpty()) {
                            Text("(Empty list)", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
                        } else if (visibleItems.all { it is JsonPrimitive }) {
                            visibleItems.forEachIndexed { idx, item ->
                                Text("${idx + 1}. ${RoutineStepData.formatValueSummary(item)}", style = MaterialTheme.typography.bodySmall)
                            }
                        } else {
                            visibleItems.forEachIndexed { idx, item ->
                                if (item is JsonObject) {
                                    Text("Item ${idx + 1}", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground)
                                    item.entries.forEach { (k, v) ->
                                        Text("${RoutineStepData.humanizeKey(k)}: ${RoutineStepData.formatValueSummary(v)}", style = MaterialTheme.typography.bodySmall)
                                    }
                                } else {
                                    Text("${idx + 1}. ${RoutineStepData.prettyPrint(item)}", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                                }
                            }
                        }
                        if (!showAllItems && value.size > LARGE_LIST_PREVIEW_LIMIT) {
                            TextButton(
                                onClick = { showAllItems = true },
                                modifier = Modifier.testTag("routines.stepResult.$stepKey.var.${variable.key}.showAll"),
                            ) { Text("Show all ${value.size} items") }
                        }
                    }
                    is JsonObject -> {
                        if (value.isEmpty()) {
                            Text("(Empty object)", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
                        } else {
                            value.entries.forEach { (k, v) ->
                                val display = if (v is JsonArray || v is JsonObject) RoutineStepData.prettyPrint(v) else RoutineStepData.formatValueSummary(v)
                                Text("${RoutineStepData.humanizeKey(k)}: $display", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    else -> Text(RoutineStepData.prettyPrint(value), style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                }
            }
        }
    }
}
