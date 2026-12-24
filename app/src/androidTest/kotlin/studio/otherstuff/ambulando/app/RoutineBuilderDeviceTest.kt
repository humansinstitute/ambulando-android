package studio.otherstuff.ambulando.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import kotlinx.serialization.json.JsonObject
import studio.otherstuff.ambulando.core.routines.RoutineLibrary
import studio.otherstuff.ambulando.core.routines.RoutineRecord
import studio.otherstuff.ambulando.core.routines.RoutineProposal
import studio.otherstuff.ambulando.core.routines.RoutineVersionRecord
import studio.otherstuff.ambulando.core.routines.RoutineDraft
import studio.otherstuff.ambulando.core.routines.RoutineDraftBase
import studio.otherstuff.ambulando.core.routines.RoutinePlanResult
import studio.otherstuff.ambulando.core.routines.RoutineSchedule
import studio.otherstuff.ambulando.core.routines.RoutineValidator

/** The visual Routine builder on a real device: Add step chooser, final-reply branching and a join, live validation, save. */
@RunWith(AndroidJUnit4::class)
class RoutineBuilderDeviceTest {
    @get:Rule val compose = createComposeRule()

    private val socrates = RoutineAgentOption("npub10xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqpkge6d", "Socrates")
    private val rick = RoutineAgentOption("npub1ccz8l9zpa47k6vz9gphftsrumpw80rjt3nhnefat4symjhrsnmjs38mnyd", "Rick")
    private val brick = RoutineAgentOption("npub1lycg5qvjtrp3qjf5f7zl382j9x6nrjz9sdhenvyxq8c3808qxmus6gq266", "Brick")
    private val channel = "00000000-0000-4000-8000-000000000001"

    @Test fun buildsABranchAndJoinRoutineFromTheChooser() {
        var draft by mutableStateOf(
            RoutineValidator.addAgentStep(
                RoutineDraft(channelId = channel, deviceId = "00000000-0000-4000-8000-000000000002", schedule = RoutineSchedule(hour = 6, minute = 0, timezone = "Australia/Perth")),
                socrates.npub,
            ),
        )
        var saved: Boolean? = null
        compose.setContent {
            AmbulandoTheme {
                RoutineBuilder(draft, listOf(socrates, rick, brick), null, listOf(channel to "General"), true, { draft = it }, {}, { saved = it })
            }
        }
        compose.onNodeWithTag("routines.name").performTextReplacement("Daily repo review and risk briefing")
        compose.onNodeWithTag("routines.step.step_1.prompt").performScrollTo().performTextReplacement("Review activity across all repositories in ~/code since yesterday.")
        compose.onNodeWithTag("routines.step.step_1.title").performScrollTo().performTextReplacement("Repo review")
        // Two agents each use Socrates' final reply (parallel), a third joins both.
        repeat(3) {
            compose.onNodeWithTag("routines.addStep").performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onNodeWithText("Coming soon").isDisplayed() }
            compose.onNodeWithTag("routines.chooser.agent").performClick()
        }
        compose.runOnIdle {
            draft = draft.copy(steps = draft.steps.map {
                when (it.key) {
                    "step_2" -> it.copy(agentNpub = rick.npub, title = "Briefing", prompt = "Write a morning briefing.")
                    "step_3" -> it.copy(agentNpub = brick.npub, title = "Risks", prompt = "Identify release risks.", dependencies = listOf("step_1"), inputs = mapOf("step_1_reply" to "step_1.result"))
                    "step_4" -> it.copy(title = "Action note", prompt = "Combine into one note.", dependencies = listOf("step_2"), inputs = mapOf("step_2_reply" to "step_2.result"))
                    else -> it
                }
            })
        }
        compose.onNodeWithTag("routines.step.step_4.use").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.step_4.use.option.step_3").performClick()
        compose.waitUntil(5_000) { draft.steps.last().dependencies.size == 2 }
        compose.onNodeWithText("Runs in parallel").performScrollTo()
        compose.waitUntil(5_000) { compose.onNodeWithText("Runs in parallel").isDisplayed() }
        compose.onNodeWithText("Waits for 2 replies").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            val plan = (RoutineValidator.validate(draft.copy(summary = defaultSummary(draft))) as RoutinePlanResult.Valid).plan
            assertEquals(listOf(listOf("step_1"), listOf("step_2", "step_3"), listOf("step_4")), plan.waves.map { w -> w.steps.map { it.key } })
            assertTrue(plan.hasBranches && plan.hasJoins)
        }
        compose.onNodeWithTag("routines.saveAndPropose").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(true, saved) }
    }

    @Test fun archivedRoutineCannotReopenThroughAnInterruptedEdit() {
        val draft = RoutineDraft(channelId = channel, base = RoutineDraftBase("r", "v", 1, 1), name = "Security Review")
        val routine = RoutineRecord("r", channel, draft.name, "", "paused", null, 1, "skip", 1, "", JsonObject(emptyMap()))
        var library by mutableStateOf(RoutineLibrary.build("workspace", emptyMap(), null).copy(routines = listOf(routine)))
        compose.setContent {
            AmbulandoTheme {
                RoutineList(library, emptyList(), draft, true, {}, {}, {})
            }
        }
        compose.onNodeWithTag("routines.row.r").assertExists()
        compose.onNodeWithTag("routines.resumeDraft").assertExists()
        compose.runOnIdle { library = library.copy(routines = emptyList()) }
        compose.onNodeWithTag("routines.row.r").assertDoesNotExist()
        compose.onNodeWithTag("routines.resumeDraft").assertDoesNotExist()
        compose.onNodeWithTag("routines.empty").assertExists()
    }

    @Test fun listDeletePinsRevisionAndDiscardOnlyTouchesDraft() {
        val row = RoutineRecord("r", channel, "Debrief", "", "active", "mac", 1, "skip", 1, "", JsonObject(emptyMap()))
        var current by mutableStateOf(row)
        var removed: RoutineRecord? = null
        var discarded = false
        compose.setContent {
            AmbulandoTheme {
                RoutineList(RoutineLibrary.build("workspace", emptyMap(), null).copy(routines = listOf(current)),
                    emptyList(), RoutineDraft(channelId = channel, deviceId = "mac", name = "Notes"), true,
                    { error("Opened row") }, {}, {}, canDelete = { true }, onDelete = { removed = it },
                    onDiscard = { discarded = true })
            }
        }
        compose.onNodeWithTag("routines.discard").performClick()
        compose.onNodeWithText("Discard").performClick()
        compose.runOnIdle { assertTrue(discarded); assertEquals(null, removed) }
        compose.onNodeWithTag("routines.delete.r").performScrollTo().performClick()
        compose.onNodeWithText("Delete “Debrief”?").assertExists()
        compose.onNodeWithText("Past runs and chat messages are kept.", substring = true).assertExists()
        compose.runOnIdle { current = row.copy(rowVersion = 2) }
        compose.onNodeWithText("Delete").assertDoesNotExist()
        compose.runOnIdle { assertEquals(null, removed) }
        compose.onNodeWithTag("routines.delete.r").performScrollTo().performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.runOnIdle { assertEquals(current, removed) }
    }

    @Test fun pendingSecurityReviewOffersAssignmentAndRequiresExplicitDeletion() {
        val raw = JsonObject(emptyMap())
        val draft = RoutineDraft(channelId = channel, deviceId = "mac")
        val routine = RoutineRecord("r", channel, "Security Review", "", "paused", "mac", 1, "skip", 1, "", raw)
        val version = RoutineVersionRecord("v", "r", channel, 1, null, "", "mac", "digest", "", 0, 0,
            "proposed", "agent", "", raw)
        val edition = RoutineProposal("r", "v", 1, channel, "digest", raw, draft, "agent", null, null, null)
        val library = RoutineLibrary("workspace", "viewer", listOf(routine), mapOf("r" to listOf(version)),
            mapOf("v" to edition), emptyMap(), emptyList(), emptyMap(), emptyList(), emptyMap(), mapOf("r" to null))
        var assigned = false
        var deleted = false
        compose.setContent {
            AmbulandoTheme {
                RoutineDetail(library, routine, emptyList(), enabled = true, offerReplace = false,
                    onEdit = {}, onToggle = { error("Unexpected state change") }, onPropose = {},
                    onDelete = { deleted = true }, onAssign = { p, replace -> assigned = p == edition && !replace })
            }
        }
        compose.onNodeWithTag("routines.approve").assertDoesNotExist()
        compose.onNodeWithTag("routines.enabled").assertIsOff()
        compose.onNodeWithText("Off").assertExists()
        compose.onNodeWithTag("routines.readinessSteps").assertDoesNotExist()
        compose.onNodeWithTag("routines.assign").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(assigned) }
        compose.onNodeWithTag("routines.delete").performScrollTo().performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(false, deleted) }
        compose.onNodeWithTag("routines.delete").performScrollTo().performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.runOnIdle { assertTrue(deleted) }
    }

    @Test fun existingScopeChangeClearsChannelAndFiltersChoices() {
        var draft by mutableStateOf(RoutineDraft(channelId = channel, base = RoutineDraftBase("r", "v", 1, 1, channel)))
        compose.setContent {
            AmbulandoTheme {
                RoutineBuilder(draft, emptyList(), null, listOf(channel to "Old", "new" to "New"), true,
                    { draft = it }, {}, {}, listOf("a" to "First", "b" to "Second"),
                    mapOf(channel to "a", "new" to "b"), true)
            }
        }
        compose.onNodeWithTag("routines.scope").performScrollTo().performClick()
        compose.onNodeWithTag("routines.scope.option.b").performClick()
        compose.runOnIdle { assertEquals("", draft.channelId) }
        compose.onNodeWithTag("routines.channel").performScrollTo().performClick()
        compose.onNodeWithTag("routines.channel.option.$channel").assertDoesNotExist()
        compose.onNodeWithTag("routines.channel.option.new").performClick()
        compose.runOnIdle { assertEquals("new", draft.channelId) }
    }

    @Test fun pillsAndMenuDispatchDistinctActions() {
        val actions = mutableListOf<String>()
        compose.setContent { AmbulandoTheme { RoutinePills { actions.add(it) } } }
        for (label in listOf("Routine", "Run", "See Run", "Edit Routine")) {
            if (label.contains(" ")) compose.onNodeWithText("Actions").performClick()
            compose.onNodeWithText(label).performClick()
        }
        compose.runOnIdle { assertEquals(listOf("detail", "run", "run", "edit"), actions) }
    }

    @Test fun recentFailedRunReopensWithStepEvidence() {
        val step = studio.otherstuff.ambulando.core.routines.RoutineStepResultRecord(
            "step", "run", "lookup", 1, "failed", "partial", null, "No response",
            "10:30", "10:32", inputsJson = "fixture input")
        val run = studio.otherstuff.ambulando.core.routines.RoutineRunRecord(
            "run", "r", "v", channel, null, "occurrence", "mac", "manual", "failed",
            "10:29", "10:30", "10:32", "", "Timed out", listOf(step))
        val library = RoutineLibrary("workspace", "viewer", emptyList(), emptyMap(), emptyMap(),
            emptyMap(), listOf(run), emptyMap(), emptyList(), emptyMap())
        compose.setContent { AmbulandoTheme { RoutineList(library, emptyList(), null, false, {}, {}, {}) } }
        compose.onNodeWithTag("routines.run.run").performScrollTo().performClick()
        compose.onNodeWithTag("routines.stepResult.lookup").assertDoesNotExist()
        compose.onNodeWithTag("routines.run.run").performScrollTo().performClick()
        for (text in listOf("fixture input", "partial", "No response", "Finished 10:32", "End 10:32", "Timed out")) {
            compose.onNodeWithText(text, substring = true, useUnmergedTree = true).assertExists()
        }
    }

    @Test fun assignmentCancellationNeedsConfirmationAndDoesNotSave() {
        val raw = JsonObject(emptyMap())
        val parent = RoutineRecord("r", channel, "Assigned", "", "active", "mac", 1, "skip", 1, "", raw)
        val head = studio.otherstuff.ambulando.core.routines.RoutineAssignmentHead("event", "assign", "decision", "v", "mac", raw)
        val library = RoutineLibrary("workspace", "viewer", listOf(parent), emptyMap(), emptyMap(),
            emptyMap(), emptyList(), emptyMap(), emptyList(), emptyMap(), mapOf("r" to head))
        val draft = RoutineDraft(channelId = "new", base = RoutineDraftBase("r", "v", 1, 1, channel))
        var calls = 0
        compose.setContent {
            AmbulandoTheme {
                RoutineBuilder(draft, emptyList(), library, listOf("new" to "Destination"), true,
                    {}, {}, { error("Cancel must not save") }, onUnassign = { routine, event ->
                        assertEquals(parent, routine)
                        assertEquals("event", event)
                        calls++
                    })
            }
        }
        compose.onNodeWithTag("routines.saveAndPropose").assertIsNotEnabled()
        compose.onNodeWithTag("routines.cancelAssignment").performScrollTo().performClick()
        compose.onNodeWithText("Keep assignment").performClick()
        compose.runOnIdle { assertEquals(0, calls) }
        compose.onNodeWithTag("routines.cancelAssignment").performClick()
        compose.onNodeWithText("Cancel assignment").performClick()
        compose.runOnIdle { assertEquals(1, calls) }
    }

    @Test fun runsDismissLocallyRestoreAndResurfaceAfterLateChange() {
        val routine = RoutineRecord("r", channel, "Debrief", "", "paused", "mac", 1, "skip", 1, "", JsonObject(emptyMap()))
        val run = studio.otherstuff.ambulando.core.routines.RoutineRunRecord(
            "run", "r", "v", channel, null, "occurrence", "mac", "manual", "failed",
            "2026-12-19T11:00:00Z", null, null, "", "Timed out", emptyList(), completion = "receipt")
        val partition = java.util.UUID.randomUUID().toString()
        var current by mutableStateOf(run)
        compose.setContent {
            AmbulandoTheme {
                val library = RoutineLibrary("workspace", "viewer", listOf(routine), emptyMap(), emptyMap(),
                    emptyMap(), listOf(current, run.copy(id = "pending", occurrenceId = "p", completion = null, state = "claimed")),
                    emptyMap(), emptyList(), emptyMap())
                RoutineDetail(library, routine, emptyList(), false, false, {}, {}, {}, {}, { _, _ -> }, partition)
            }
        }
        fun tap(label: String) { compose.onNodeWithText(label).performScrollTo().performClick() }
        fun dismiss() { tap("Select all"); tap("Dismiss here (1)") }
        tap("Runs")
        dismiss()
        compose.onNodeWithTag("routines.run.pending").assertExists()
        compose.onNodeWithTag("routines.run.run").assertDoesNotExist()
        tap("Undo")
        dismiss()
        tap("Overview")
        tap("Runs")
        compose.onNodeWithTag("routines.run.run").assertDoesNotExist()
        tap("Show dismissed")
        tap("Select all")
        tap("Restore (1)")
        tap("Show history")
        dismiss()
        compose.runOnIdle { current = run.copy(state = "succeeded", error = null) }
        compose.onNodeWithTag("routines.run.run").assertExists()
    }

    @Test fun expectedDataFormAdvancedRoundTripAndLargeDurableReadbackOnDevice() {
        var draft by mutableStateOf(
            RoutineDraft(
                channelId = channel,
                name = "Podcast ideas",
                summary = "Two-agent podcast Routine",
                deviceId = "00000000-0000-4000-8000-000000000002",
                schedule = RoutineSchedule(hour = 6, minute = 0, timezone = "Australia/Perth"),
                steps = listOf(
                    studio.otherstuff.ambulando.core.routines.RoutineStepDraft(
                        key = "find_ideas",
                        title = "Find ideas",
                        agentNpub = rick.npub,
                        prompt = "Pitch two podcast episodes about Perth after dark.",
                    ),
                ),
            ),
        )
        var showRuns by mutableStateOf(false)
        val largeItems = (1..80).joinToString(",") { idx ->
            """"Episode $idx: ${"Perth after dark story notes ".repeat(35)}""""
        }
        val largeJson = """{"ideas":[$largeItems],"recommendation":"Episode 1","confidence":91}"""
        val byteLen = largeJson.encodeToByteArray().size
        assertTrue(byteLen > 65_536)

        val run = studio.otherstuff.ambulando.core.routines.RoutineRunRecord(
            id = "run-large",
            routineId = "11111111-1111-4111-8111-111111111111",
            versionId = "22222222-2222-4222-8222-222222222222",
            channelId = channel,
            approvalId = null,
            occurrenceId = "99999999-9999-4999-8999-999999999999",
            deviceId = "00000000-0000-4000-8000-000000000002",
            triggerKind = "manual",
            state = "succeeded",
            queuedAt = "2026-12-21T05:00:00Z",
            startedAt = "2026-12-21T05:00:00Z",
            finishedAt = "2026-12-21T05:00:42Z",
            summary = "Completed",
            error = null,
            steps = listOf(
                studio.otherstuff.ambulando.core.routines.RoutineStepResultRecord(
                    id = "run-large:find_ideas",
                    runId = "run-large",
                    stepKey = "find_ideas",
                    attempt = 2,
                    state = "succeeded",
                    result = "I'd record Episode 1 first.",
                    dataJson = null,
                    error = null,
                    startedAt = "2026-12-21T05:00:00Z",
                    finishedAt = "2026-12-21T05:00:42Z",
                    agentNpub = rick.npub,
                    stepData = studio.otherstuff.ambulando.core.routines.RoutineStepDataSummary(
                        revision = 2,
                        attemptId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                        attemptNo = 2,
                        dataSha256 = null,
                        sizeBytes = byteLen.toLong(),
                        storedInNstack = true,
                    ),
                    dataOmitted = true,
                    repairAttempted = true,
                ),
            ),
            fromLedger = true,
        )
        val routine = RoutineRecord(run.routineId, channel, "Podcast ideas", "", "active", run.deviceId, 1, "catch_up_once", 1, "2026-12-21T05:00:00Z", JsonObject(emptyMap()))

        compose.setContent {
            AmbulandoTheme {
                if (!showRuns) {
                    RoutineBuilder(draft, listOf(rick, socrates), null, listOf(channel to "General"), true, { draft = it }, {}, {})
                } else {
                    val library = RoutineLibrary(
                        workspaceId = "workspace",
                        viewerActorId = "viewer",
                        routines = listOf(routine),
                        versionsByRoutine = emptyMap(),
                        proposals = emptyMap(),
                        draftsByVersion = mapOf(run.versionId to draft),
                        runs = listOf(run),
                        ledgerHistory = emptyMap(),
                        devices = emptyList(),
                        rawTables = emptyMap(),
                    )
                    RoutineDetail(
                        library = library,
                        routine = routine,
                        agents = listOf(rick, socrates),
                        enabled = true,
                        offerReplace = false,
                        onEdit = {},
                        onToggle = {},
                        onDelete = {},
                        onPropose = {},
                        onAssign = { _, _ -> },
                        onLoadStepData = { _, _ -> largeJson },
                    )
                }
            }
        }

        // 1. Add typed variable in Form mode, switch to Advanced nested JSON, switch back losslessly, toggle validation, check Ambulando CLI preview.
        compose.onNodeWithTag("routines.step.find_ideas.addVar").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.find_ideas.var.0.name").performScrollTo().performTextReplacement("Confidence")
        compose.onNodeWithTag("routines.step.find_ideas.var.0.type").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.find_ideas.var.0.type.option.PERCENTAGE").performClick()

        compose.onNodeWithTag("routines.step.find_ideas.advancedToggle").performScrollTo().performClick()
        val nested = """{"type":"object","properties":{"ideas":{"type":"array","items":{"type":"string"}},"confidence":{"type":"number","minimum":0,"maximum":100},"meta":{"type":"object","properties":{"city":{"type":"string"}}}},"required":["ideas","confidence"]}"""
        compose.onNodeWithTag("routines.step.find_ideas.advancedJson").performScrollTo().performTextReplacement(nested)
        compose.onNodeWithTag("routines.step.find_ideas.advancedToggle").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.find_ideas.nestedBadge").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("routines.step.find_ideas.validate").performScrollTo().performClick()
        compose.onNodeWithTag("routines.step.find_ideas.previewToggle").performScrollTo().performClick()
        compose.onNodeWithText("ambulando routines step-data set --json-file <path> --json").performScrollTo().assertIsDisplayed()

        // 2. Switch to Runs and verify >64 KiB omitted data loads cleanly with bounded list & raw JSON.
        compose.runOnIdle { showRuns = true }
        compose.onNodeWithTag("routines.runs").performClick()
        compose.onNodeWithTag("routines.run.run-large").performScrollTo().performClick()
        compose.onNodeWithTag("routines.stepResult.find_ideas.dataOmitted").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("routines.stepResult.find_ideas.loadData").performScrollTo().performClick()
        compose.onNodeWithTag("routines.stepResult.find_ideas.savedData").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("91%").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("routines.stepResult.find_ideas.var.ideas").performScrollTo().performClick()
        compose.onNodeWithTag("routines.stepResult.find_ideas.var.ideas.showAll").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("routines.stepResult.find_ideas.rawJsonToggle").performScrollTo().performClick()
        compose.onNodeWithTag("routines.stepResult.find_ideas.rawJson").performScrollTo().assertIsDisplayed()
    }
}
