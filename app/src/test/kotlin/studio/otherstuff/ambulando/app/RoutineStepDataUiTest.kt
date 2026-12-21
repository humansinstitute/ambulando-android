package studio.otherstuff.ambulando.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.routines.ExpectedDataSpecResult
import studio.otherstuff.ambulando.core.routines.RoutineDraft
import studio.otherstuff.ambulando.core.routines.RoutineExpectedVariable
import studio.otherstuff.ambulando.core.routines.RoutineLibrary
import studio.otherstuff.ambulando.core.routines.RoutineRecord
import studio.otherstuff.ambulando.core.routines.RoutineRunRecord
import studio.otherstuff.ambulando.core.routines.RoutineSchedule
import studio.otherstuff.ambulando.core.routines.RoutineStepData
import studio.otherstuff.ambulando.core.routines.RoutineStepDataContract
import studio.otherstuff.ambulando.core.routines.RoutineStepDataSummary
import studio.otherstuff.ambulando.core.routines.RoutineStepDraft
import studio.otherstuff.ambulando.core.routines.RoutineStepResultRecord
import studio.otherstuff.ambulando.core.routines.RoutineValidator
import studio.otherstuff.ambulando.core.routines.RoutineVariableType

@RunWith(RobolectricTestRunner::class)
class RoutineStepDataUiTest {
    @get:Rule val compose = createComposeRule()

    private val rick = RoutineAgentOption("npub1ccz8l9zpa47k6vz9gphftsrumpw80rjt3nhnefat4symjhrsnmjs38mnyd", "Rick")
    private val producer = RoutineAgentOption("npub10xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqpkge6d", "Producer")
    private val channel = "00000000-0000-4000-8000-000000000001"
    private val device = "00000000-0000-4000-8000-000000000002"

    private fun startDraft(): RoutineDraft = RoutineDraft(
        channelId = channel,
        name = "Podcast ideas",
        summary = "Two-agent podcast Routine",
        deviceId = device,
        schedule = RoutineSchedule(hour = 6, minute = 0, timezone = "Australia/Perth"),
        steps = listOf(
            RoutineStepDraft(
                key = "find_ideas",
                title = "Find ideas",
                agentNpub = rick.npub,
                prompt = "Pitch two podcast episodes about Perth after dark.",
            ),
        ),
    )

    private fun showBuilder(initial: RoutineDraft): () -> RoutineDraft {
        var draft by mutableStateOf(initial)
        compose.setContent {
            AmbulandoTheme {
                RoutineBuilder(
                    draft = draft,
                    agents = listOf(rick, producer),
                    library = null,
                    channels = listOf(channel to "General"),
                    enabled = true,
                    onChange = { draft = it },
                    onCancel = {},
                    onSave = {},
                )
            }
        }
        return { draft }
    }

    @Test
    fun expectedDataVariableFormValidationToggleAndAmbulandoCliPreview() {
        val draft = showBuilder(startDraft())

        // Add four typed variables matching revision 2: Ideas (List), Recommendation (Text), Confidence (Percentage), Episode count (Number).
        compose.onNodeWithTag("routines.step.find_ideas.addVar").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.find_ideas.var.0.name").performScrollTo().performTextReplacement("Ideas")
        compose.onNodeWithTag("routines.step.find_ideas.var.0.type").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.find_ideas.var.0.type.option.LIST").performClick()

        compose.onNodeWithTag("routines.step.find_ideas.addVar").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.find_ideas.var.1.name").performScrollTo().performTextReplacement("Recommendation")

        compose.onNodeWithTag("routines.step.find_ideas.addVar").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.find_ideas.var.2.name").performScrollTo().performTextReplacement("Confidence")
        compose.onNodeWithTag("routines.step.find_ideas.var.2.type").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.find_ideas.var.2.type.option.PERCENTAGE").performClick()

        compose.onNodeWithTag("routines.step.find_ideas.addVar").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.find_ideas.var.3.name").performScrollTo().performTextReplacement("Episode count")
        compose.onNodeWithTag("routines.step.find_ideas.var.3.type").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.find_ideas.var.3.type.option.NUMBER").performClick()

        val spec = draft().steps.single().expectedData!!
        assertEquals(1, spec.version)
        assertEquals(RoutineStepDataContract.MODE_FIELDS, spec.mode)
        assertEquals(listOf("ideas", "recommendation", "confidence", "episode_count"), spec.fields.map { it.key })
        assertFalse(spec.validate)
        assertEquals(0, spec.maxRepairAttempts)

        // Toggle optional validation ON.
        compose.onNodeWithTag("routines.step.find_ideas.validate").performScrollTo().performClick()
        val validatedSpec = draft().steps.single().expectedData!!
        assertEquals(1, validatedSpec.version)
        assertTrue(validatedSpec.validate)
        assertEquals(1, validatedSpec.maxRepairAttempts)
        assertEquals(JsonPrimitive(1), validatedSpec.toJsonObject()["version"])
        assertEquals(JsonPrimitive(1), validatedSpec.toJsonObject()["max_repair_attempts"])
        assertFalse("repair_attempts" in validatedSpec.toJsonObject())
        compose.onNodeWithTag("routines.step.find_ideas.validateHelp").performScrollTo()
            .assertTextContains("one corrective retry", substring = true)

        // Open read-only prompt preview: must use Ambulando CLI wording and show expandable generated JSON Schema.
        compose.onNodeWithTag("routines.step.find_ideas.previewToggle").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.find_ideas.preview").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Use the Ambulando CLI to save the requested values", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("ambulando routines step-data set --json-file <path> --json").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("NStack CLI", substring = true).assertDoesNotExist()

        compose.onNodeWithTag("routines.step.find_ideas.generatedJsonToggle").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.find_ideas.generatedJson").performScrollTo()
            .assertTextContains("\"maximum\": 100", substring = true)
    }

    @Test
    fun advancedModePreservesNestedJsonSchemaLosslesslyAcrossViewSwitches() {
        val draft = showBuilder(startDraft())

        compose.onNodeWithTag("routines.step.find_ideas.advancedToggle").performScrollTo().performClick()
        val nestedSchema = """{"type":"object","additionalProperties":false,"properties":{"ideas":{"type":"array","items":{"type":"object","properties":{"title":{"type":"string"},"description":{"type":"string"}},"required":["title","description"]}},"meta":{"type":"object","properties":{"city":{"type":"string"}}},"recommendation":{"type":"string"}},"required":["ideas","recommendation"]}"""
        compose.onNodeWithTag("routines.step.find_ideas.advancedJson").performScrollTo().performTextReplacement(nestedSchema)

        val afterAdvanced = draft().steps.single().expectedData!!
        assertEquals(RoutineStepDataContract.MODE_ADVANCED, afterAdvanced.mode)
        val origProps = afterAdvanced.schema["properties"]!!.jsonObject

        // Invalid JSON shows an error without clobbering last valid expectedData.
        compose.onNodeWithTag("routines.step.find_ideas.advancedJson").performScrollTo().performTextReplacement("{broken")
        compose.onNodeWithTag("routines.step.find_ideas.expectedDataError").performScrollTo().assertIsDisplayed()
        assertEquals(afterAdvanced, draft().steps.single().expectedData)

        // Switch back to Form mode: nested entries stay preserved and intact.
        compose.onNodeWithTag("routines.step.find_ideas.advancedToggle").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.find_ideas.nestedBadge").performScrollTo().assertIsDisplayed()

        // Add a simple variable in Form mode: nested schemas and additionalProperties must remain untouched.
        compose.onNodeWithTag("routines.step.find_ideas.addVar").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.find_ideas.var.3.name").performScrollTo().performTextReplacement("Confidence")
        compose.onNodeWithTag("routines.step.find_ideas.var.3.type").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.find_ideas.var.3.type.option.PERCENTAGE").performClick()

        val finalSpec = draft().steps.single().expectedData!!
        val finalProps = finalSpec.schema["properties"]!!.jsonObject
        assertEquals(RoutineStepDataContract.MODE_ADVANCED, finalSpec.mode)
        assertEquals(origProps["ideas"], finalProps["ideas"])
        assertEquals(origProps["meta"], finalProps["meta"])
        assertEquals(JsonPrimitive(false), finalSpec.schema["additionalProperties"])
        assertEquals(RoutineVariableType.PERCENTAGE.jsonSchemaProperty(), finalProps["confidence"])
    }

    @Test
    fun downstreamStepCanBindUpstreamSavedDataWithAmbulandoCliPreview() {
        val twoStep = RoutineValidator.addAgentStep(startDraft(), producer.npub, upstreamStepKey = "find_ideas")
        val draft = showBuilder(twoStep)

        compose.onNodeWithTag("routines.step.step_2.use").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.step_2.use.option.find_ideas.data").performClick()

        val step2 = draft().steps.first { it.key == "step_2" }
        assertTrue(step2.inputs.values.contains("find_ideas.data"))

        compose.onNodeWithTag("routines.step.step_2.previewToggle").performScrollTo().performClick()
        compose.onNodeWithText("ambulando routines step-data get --step find_ideas --json", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun runsDisplayExpandsSavedVariablesRawJsonValidationOmittedLoadAndAmbulandoCliConsumer() {
        val spec = (RoutineStepData.buildSpecFromVariables(
            listOf(
                RoutineExpectedVariable("ideas", "Ideas", RoutineVariableType.LIST, RoutineVariableType.LIST.jsonSchemaProperty()),
                RoutineExpectedVariable("recommendation", "Recommendation", RoutineVariableType.TEXT, RoutineVariableType.TEXT.jsonSchemaProperty()),
                RoutineExpectedVariable("confidence", "Confidence", RoutineVariableType.PERCENTAGE, RoutineVariableType.PERCENTAGE.jsonSchemaProperty()),
                RoutineExpectedVariable("episode_count", "Episode count", RoutineVariableType.NUMBER, RoutineVariableType.NUMBER.jsonSchemaProperty()),
            ),
        ) as ExpectedDataSpecResult.Valid).spec!!.copy(validate = true, maxRepairAttempts = 1)
        val routineDraft = RoutineDraft(
            channelId = channel,
            name = "Podcast ideas",
            summary = "Two-agent podcast flow",
            deviceId = device,
            schedule = null,
            steps = listOf(
                RoutineStepDraft(
                    key = "find_ideas",
                    title = "Find ideas",
                    agentNpub = rick.npub,
                    prompt = "Pitch two ideas.",
                    expectedData = spec,
                ),
                RoutineStepDraft(
                    key = "draft_outline",
                    title = "Draft outline",
                    agentNpub = producer.npub,
                    prompt = "Outline the best episode.",
                    dependencies = listOf("find_ideas"),
                    inputs = mapOf("ideas_data" to "find_ideas.data"),
                ),
            ),
        )
        val step1Result = RoutineStepResultRecord(
            id = "run-042:find_ideas",
            runId = "run-042",
            stepKey = "find_ideas",
            attempt = 2,
            state = "succeeded",
            result = "I'd record Last Train first. Night Bakers is my second pick.",
            dataJson = null,
            error = null,
            startedAt = "2026-12-21T05:00:00Z",
            finishedAt = "2026-12-21T05:00:42Z",
            agentNpub = rick.npub,
            stepData = RoutineStepDataSummary(
                revision = 2,
                attemptId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                attemptNo = 2,
                dataSha256 = null,
                sizeBytes = 72000,
                storedInNstack = true,
            ),
            dataOmitted = true,
            repairAttempted = true,
        )
        val run = RoutineRunRecord(
            id = "run-042",
            routineId = "11111111-1111-4111-8111-111111111111",
            versionId = "22222222-2222-4222-8222-222222222222",
            channelId = channel,
            approvalId = null,
            occurrenceId = "99999999-9999-4999-8999-999999999999",
            deviceId = device,
            triggerKind = "manual",
            state = "succeeded",
            queuedAt = "2026-12-21T05:00:00Z",
            startedAt = "2026-12-21T05:00:00Z",
            finishedAt = "2026-12-21T05:00:42Z",
            summary = "Completed",
            error = null,
            steps = listOf(step1Result),
            fromLedger = true,
        )
        val routine = RoutineRecord(
            id = run.routineId,
            channelId = channel,
            name = "Podcast ideas",
            description = "Two-agent podcast flow",
            state = "active",
            assignedDeviceId = device,
            maxConcurrentRuns = 1,
            missedSchedule = "catch_up_once",
            rowVersion = 1,
            updatedAt = "2026-12-21T05:00:00Z",
            raw = JsonObject(emptyMap()),
        )
        val library = RoutineLibrary(
            workspaceId = "ws-1",
            viewerActorId = null,
            routines = listOf(routine),
            versionsByRoutine = emptyMap(),
            proposals = emptyMap(),
            draftsByVersion = mapOf(run.versionId to routineDraft),
            runs = listOf(run),
            ledgerHistory = emptyMap(),
            devices = emptyList(),
            rawTables = emptyMap(),
        )

        compose.setContent {
            AmbulandoTheme {
                RoutineDetail(
                    library = library,
                    routine = routine,
                    agents = listOf(rick, producer),
                    enabled = true,
                    offerReplace = false,
                    onEdit = {},
                    onToggle = {},
                    onDelete = {},
                    onPropose = {},
                    onAssign = { _, _ -> },
                    onLoadStepData = { _, _ ->
                        """{"ideas":["Last Train","Night Bakers"],"recommendation":"Last Train","confidence":85,"episode_count":2}"""
                    },
                )
            }
        }

        // Open Runs tab and expand Run 042.
        compose.onNodeWithTag("routines.runs").performClick()
        compose.onNodeWithTag("routines.run.run-042").performScrollTo().performClick()

        // Verify corrective retry validation badge + omitted data prompt + targeted Load saved data.
        compose.onNodeWithTag("routines.stepResult.find_ideas.validation").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Attempt 2 · Passed after corrective retry", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("routines.stepResult.find_ideas.dataOmitted").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("routines.stepResult.find_ideas.loadData").performScrollTo().performClick()

        // Once loaded from NStack, expandable saved variables and formatted percentage render cleanly.
        compose.onNodeWithTag("routines.stepResult.find_ideas.savedData").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("85%").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("▸ 2 items").performScrollTo().assertIsDisplayed()

        compose.onNodeWithTag("routines.stepResult.find_ideas.var.ideas").performScrollTo().performClick()
        compose.onNodeWithTag("routines.stepResult.find_ideas.var.ideas.expanded").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("1. Last Train").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("2. Night Bakers").performScrollTo().assertIsDisplayed()

        compose.onNodeWithTag("routines.stepResult.find_ideas.rawJsonToggle").performScrollTo().performClick()
        compose.onNodeWithTag("routines.stepResult.find_ideas.rawJson").performScrollTo()
            .assertTextContains("\"confidence\": 85", substring = true)

        // Consumer reference uses Ambulando CLI, never NStack CLI.
        compose.onNodeWithTag("routines.stepResult.find_ideas.consumers").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("ambulando routines step-data get --step find_ideas --json", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("NStack CLI", substring = true).assertDoesNotExist()
    }

    @Test
    fun runsDisplayHandlesLargeOver64KiBDurableReadbackSafelyFromRecentRuns() {
        val largeItems = (1..80).joinToString(",") { idx ->
            """"Episode $idx: ${"Perth after dark story notes ".repeat(35)}""""
        }
        val largeJson = """{"ideas":[$largeItems],"recommendation":"Episode 1","confidence":91}"""
        val byteLen = largeJson.encodeToByteArray().size
        assertTrue("Expected >64 KiB JSON, got $byteLen", byteLen > 65_536)

        val step1Result = RoutineStepResultRecord(
            id = "run-large:find_ideas",
            runId = "run-large",
            stepKey = "find_ideas",
            attempt = 1,
            state = "failed",
            result = "Partial response preserved.",
            dataJson = null,
            error = "Validation failed",
            startedAt = "2026-12-21T05:00:00Z",
            finishedAt = "2026-12-21T05:00:42Z",
            agentNpub = rick.npub,
            stepData = RoutineStepDataSummary(
                revision = 1,
                attemptId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                attemptNo = 1,
                dataSha256 = null,
                sizeBytes = byteLen.toLong(),
                storedInNstack = true,
            ),
            dataOmitted = true,
        )
        val run = RoutineRunRecord(
            id = "run-large",
            routineId = "11111111-1111-4111-8111-111111111111",
            versionId = "22222222-2222-4222-8222-222222222222",
            channelId = channel,
            approvalId = null,
            occurrenceId = "99999999-9999-4999-8999-999999999999",
            deviceId = device,
            triggerKind = "manual",
            state = "failed",
            queuedAt = "2026-12-21T05:00:00Z",
            startedAt = "2026-12-21T05:00:00Z",
            finishedAt = "2026-12-21T05:00:42Z",
            summary = "Failed",
            error = "Validation failed",
            steps = listOf(step1Result),
            fromLedger = true,
        )
        val routine = RoutineRecord(
            id = run.routineId,
            channelId = channel,
            name = "Podcast ideas",
            description = "Two-agent podcast flow",
            state = "active",
            assignedDeviceId = device,
            maxConcurrentRuns = 1,
            missedSchedule = "catch_up_once",
            rowVersion = 1,
            updatedAt = "2026-12-21T05:00:00Z",
            raw = JsonObject(emptyMap()),
        )
        val library = RoutineLibrary(
            workspaceId = "ws-1",
            viewerActorId = null,
            routines = listOf(routine),
            versionsByRoutine = emptyMap(),
            proposals = emptyMap(),
            draftsByVersion = emptyMap(),
            runs = listOf(run),
            ledgerHistory = emptyMap(),
            devices = emptyList(),
            rawTables = emptyMap(),
        )

        compose.setContent {
            AmbulandoTheme {
                RoutineList(
                    library = library,
                    agents = listOf(rick, producer),
                    savedDraft = null,
                    canCreate = true,
                    onOpen = {},
                    onNew = {},
                    onResume = {},
                    onLoadStepData = { _, _ -> largeJson },
                )
            }
        }

        // Failed recent run is expanded by default and offers Load saved data from RoutineList.
        compose.onNodeWithTag("routines.stepResult.find_ideas.dataOmitted").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("routines.stepResult.find_ideas.loadData").performScrollTo().performClick()

        // Loaded 80-item list expands with bounded 50-item preview + Show all toggle, and raw JSON truncates safely.
        compose.onNodeWithTag("routines.stepResult.find_ideas.var.ideas").performScrollTo().performClick()
        compose.onNodeWithTag("routines.stepResult.find_ideas.var.ideas.showAll").performScrollTo()
            .assertTextContains("Show all 80 items", substring = true)

        compose.onNodeWithTag("routines.stepResult.find_ideas.rawJsonToggle").performScrollTo().performClick()
        compose.onNodeWithTag("routines.stepResult.find_ideas.rawJson").performScrollTo()
            .assertTextContains("bytes)", substring = true)
    }
}
