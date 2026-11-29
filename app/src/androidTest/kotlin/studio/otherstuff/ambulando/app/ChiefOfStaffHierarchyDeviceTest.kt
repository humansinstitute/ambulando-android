package studio.otherstuff.ambulando.app

import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.chiefofstaff.*
import studio.otherstuff.ambulando.core.nostr.Bech32
import studio.otherstuff.ambulando.core.transport.ChannelRecord

@RunWith(AndroidJUnit4::class)
class ChiefOfStaffHierarchyDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val ws = "11111111-1111-4111-8111-111111111111"
    private val npub = Bech32.encode("npub", ByteArray(32) { 1 })
    private val agent = Bech32.encode("npub", ByteArray(32) { 2 })
    private val sourceId = "99999999-9999-4999-8999-999999999999"
    private val provenance = Json.parseToJsonElement("""{"authority":"human_stated","source_refs":[{"source_type":"message","record_id":"$sourceId","source_revision":"3"}],"rationale":"An explicit continuing aim"}""").jsonObject
    private val homeRaw = JsonObject(mapOf("broader_provenance" to provenance))
    private val activityProof = Json.parseToJsonElement("""{"authority":"agent_proposed","source_refs":[{"source_type":"task","record_id":"$sourceId"}]}""").jsonObject
    private val activityRaw = JsonObject(mapOf("broader_provenance" to activityProof))
    private val proposal = Json.parseToJsonElement("""{"authority":"agent_proposed","source_refs":[],"rationale":"Synthetic proposal"}""").jsonObject
    private val assignment get() = ChiefOfStaffAssignment(ws, npub, npub, 1, ws, agent, "Agent", null, ws, npub, "2026-11-29T00:00:00Z")
    private fun ready(): CohortLoadResult.Ready {
        val topics = listOf(
            ChiefOfStaffTopic("p", "Ambulando", "product", role = "product", classification = proposal),
            ChiefOfStaffTopic("c", "Canvas", "feature", role = "capability", classification = proposal, raw = homeRaw, broaderTopicId = "p"),
            ChiefOfStaffTopic("a", "Warning accuracy", "activity", role = "activity", classification = proposal, raw = activityRaw, broaderTopicId = "c", facets = Json.parseToJsonElement("""{"platforms":["Android"]}""").jsonObject),
            ChiefOfStaffTopic("aim", "Less stressful interaction", "lasting_aim", role = "lasting_aim", classification = provenance),
            ChiefOfStaffTopic("old", "Older unclassified topic", "feature"),
        )
        return CohortLoadResult.Ready(
            channel = ChannelRecord(ws, ws, ws, "Index", "channel", updatedAt = ""), assignmentEpoch = 1,
            jobStatus = ChiefOfStaffJobStatus(ws, npub, npub, "cohort", 1, agent, 1, "healthy", null, null, null, null, null, null, null, topics.size, 3, null, ChiefOfStaffCoverage(), "2026-11-29T00:00:00Z"),
            jobStatusVersionId = "v", ontology = ChiefOfStaffOntology(ws, npub, npub, "cohort", 1, agent, 1, 1, "2026-11-29T00:00:00Z", ChiefOfStaffCoverage(), topics, listOf(ChiefOfStaffEvidence("e", "a", "task", sourceId, sourceTitle = "Noisy alert evidence", explanation = "A narrow historical fix"), ChiefOfStaffEvidence("c-source", "c", "message", sourceId), ChiefOfStaffEvidence("aim-source", "aim", "message", sourceId))),
            ontologyVersionId = "v", corrections = ChiefOfStaffCorrections(ws, npub, npub, "cohort", 1, emptyList(), "2026-11-29T00:00:00Z"), correctionsFileId = "f", correctionsVersionId = "v",
        )
    }
    private fun render() {
        compose.setContent { AmbulandoTheme {
            var query by remember { mutableStateOf("") }
            var selection by remember { mutableStateOf<String?>(null) }
            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
            ChiefOfStaffTopicsContent("Synthetic workspace", true, false, assignment, ready(), null, query, false, selection, false, null, npub,
                { query = it }, {}, { selection = it }, {}, {}, {}, {})
            }
        } }
        capture("overview")
    }

    private fun capture(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (InstrumentationRegistry.getArguments().getString("ontologyCapture") != "true") return
        compose.waitForIdle()
        val output = java.io.File(instrumentation.targetContext.getExternalFilesDir(null), "ontology-$name.png")
        instrumentation.uiAutomation.takeScreenshot().let { bitmap ->
            output.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    private fun scroll(tag: String): SemanticsNodeInteraction {
        compose.onNodeWithTag("chiefOfStaff.screen").performScrollToNode(hasTestTag(tag))
        return compose.onNodeWithTag(tag)
    }

    @Test fun expandsSubjectsAndActivitiesThenFindsFoldedEvidenceWithPath() {
        render()
        scroll("chiefOfStaff.expand.p").performClick()
        scroll("chiefOfStaff.expand.c").performClick()
        compose.onNodeWithTag("chiefOfStaff.topic.a").assertDoesNotExist()
        scroll("chiefOfStaff.expand.activities:c").performClick()
        scroll("chiefOfStaff.topic.a").assertIsDisplayed()
        capture("expanded-tree")
        scroll("chiefOfStaff.search").performTextInput("Noisy alert")
        scroll("chiefOfStaff.topic.a").assertIsDisplayed()
        compose.onNodeWithText("Ambulando → Canvas → Warning accuracy").assertIsDisplayed()
        capture("evidence-search")
    }

    @Test fun olderTopicsRemainInReviewAndAimsStaySeparate() {
        render()
        scroll("chiefOfStaff.view.review").performClick()
        scroll("chiefOfStaff.topic.old").assertIsDisplayed()
        capture("legacy-review")
        compose.onNodeWithTag("chiefOfStaff.topic.aim").assertDoesNotExist()
        scroll("chiefOfStaff.view.aims").performClick()
        scroll("chiefOfStaff.topic.aim").assertIsDisplayed()
        compose.onNodeWithText("Human-stated", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("chiefOfStaff.topic.old").assertDoesNotExist()
        capture("lasting-aims")
    }

    @Test fun independentFiltersFindActivityWithoutExpandingItsHome() {
        render()
        scroll("chiefOfStaff.filter.Platform").performClick()
        compose.onNodeWithText("Android").performClick()
        scroll("chiefOfStaff.topic.a").assertIsDisplayed()
        scroll("chiefOfStaff.filter.Kind").performClick()
        compose.onNodeWithText("Capability", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("chiefOfStaff.topic.a").assertDoesNotExist()
        scroll("chiefOfStaff.emptyTopics").assertIsDisplayed()
        scroll("chiefOfStaff.filter.Platform").performClick()
        compose.onNodeWithText("All").performClick()
        scroll("chiefOfStaff.topic.c").assertIsDisplayed()
        capture("independent-filters")
    }
}
