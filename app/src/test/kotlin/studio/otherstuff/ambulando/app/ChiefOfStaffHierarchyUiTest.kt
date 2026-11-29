package studio.otherstuff.ambulando.app

import androidx.compose.runtime.*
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
import org.robolectric.RobolectricTestRunner
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.chiefofstaff.*
import studio.otherstuff.ambulando.core.nostr.Bech32
import studio.otherstuff.ambulando.core.transport.ChannelRecord

@RunWith(RobolectricTestRunner::class)
class ChiefOfStaffHierarchyUiTest {
    @get:Rule val compose = createComposeRule()
    private val ws = "11111111-1111-4111-8111-111111111111"
    private val npub = Bech32.encode("npub", ByteArray(32) { 1 })
    private val agent = Bech32.encode("npub", ByteArray(32) { 2 })
    private val sourceId = "99999999-9999-4999-8999-999999999999"
    private val provenance = Json.parseToJsonElement("""{"authority":"human_stated","source_refs":[{"source_type":"message","record_id":"$sourceId","source_revision":"3"}],"rationale":"An explicit continuing aim"}""").jsonObject
    private var openedSource: ChiefOfStaffEvidence? = null
    private val homeRaw = JsonObject(mapOf("broader_provenance" to provenance))
    private val activityProof = Json.parseToJsonElement("""{"authority":"agent_proposed","source_refs":[{"source_type":"task","record_id":"$sourceId"}]}""").jsonObject
    private val activityRaw = JsonObject(mapOf("broader_provenance" to activityProof))
    private val proposal = Json.parseToJsonElement("""{"authority":"agent_proposed","source_refs":[],"rationale":"Synthetic proposal"}""").jsonObject
    private val assignment get() = ChiefOfStaffAssignment(ws, npub, npub, 1, ws, agent, "Agent", null, ws, npub, "2026-11-29T00:00:00Z")
    private fun ready(): CohortLoadResult.Ready {
        val topics = listOf(
            ChiefOfStaffTopic("p", "Ambulando", "product", role = "product", classification = proposal),
            ChiefOfStaffTopic("c", "Canvas", "feature", role = "capability", classification = proposal, raw = homeRaw, broaderTopicId = "p", relationships = listOf(JsonObject(provenance + mapOf("type" to JsonPrimitive("contributes_to"), "target_topic_id" to JsonPrimitive("aim"))))),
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
            ChiefOfStaffTopicsContent("Synthetic workspace", true, false, assignment, ready(), null, query, false, selection, false, null, npub,
                { query = it }, {}, { selection = it }, {}, {}, { openedSource = it }, {})
        } }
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
        scroll("chiefOfStaff.search").performTextInput("Noisy alert")
        scroll("chiefOfStaff.topic.a").assertIsDisplayed()
        compose.onNodeWithText("Ambulando → Canvas → Warning accuracy").assertIsDisplayed()
    }

    @Test fun olderTopicsRemainInReviewAndAimsStaySeparate() {
        render()
        scroll("chiefOfStaff.view.review").performClick()
        scroll("chiefOfStaff.topic.old").assertIsDisplayed()
        compose.onNodeWithTag("chiefOfStaff.topic.aim").assertDoesNotExist()
        scroll("chiefOfStaff.view.aims").performClick()
        scroll("chiefOfStaff.topic.aim").assertIsDisplayed()
        compose.onNodeWithText("Human-stated", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("chiefOfStaff.topic.old").assertDoesNotExist()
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
    }
    @Test fun aimShowsSeparateContributorsAndSupportingSourceOpensNativeReference() {
        render()
        scroll("chiefOfStaff.view.aims").performClick()
        scroll("chiefOfStaff.topic.aim")
        compose.onNode(hasText("Less stressful interaction") and hasClickAction()).performClick()
        compose.onNodeWithTag("chiefOfStaff.topicDetail").assertIsDisplayed()
        compose.onAllNodesWithText("Open supporting message").onFirst().performScrollTo().performClick()
        assertEquals(sourceId, openedSource?.recordId)
        assertEquals("message", openedSource?.sourceType)
        compose.onNode(hasText("Canvas") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithTag("chiefOfStaff.topicDetail").assertIsDisplayed()
        compose.onNodeWithText("Ambulando → Canvas").assertIsDisplayed()
    }

    @Test fun rejectingTheOnlySourceImmediatelyShowsReviewWithoutWaitingForSnapshotRefresh() {
        val initial = ready().let { state -> state.copy(ontology = state.ontology.copy(topics = state.ontology.topics.map { topic ->
            if (topic.id != "a") topic else topic.copy(classification = activityProof, organisationRulesVersion = 3,
                raw = JsonObject(activityRaw + ("organisation_rules_version" to JsonPrimitive(3))))
        })) }
        compose.setContent { AmbulandoTheme {
            var current by remember { mutableStateOf(initial) }
            ChiefOfStaffTopicsContent("Synthetic workspace", true, false, assignment, current, null, "", false, "a", false, null, npub,
                {}, {}, {}, {}, {}, {}, { correction ->
                    current = current.copy(corrections = current.corrections.copy(corrections = current.corrections.corrections + correction))
                })
        } }
        compose.onNodeWithText("Activity · Proposed").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("chiefOfStaff.evidence.reject.$sourceId").performScrollTo().performClick()
        compose.onNodeWithText("Review · Proposed").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Classification support changed; awaiting evidence review.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Ambulando → Canvas → Warning accuracy").assertDoesNotExist()
        compose.onNodeWithText("Noisy alert evidence").assertDoesNotExist()
    }

}
