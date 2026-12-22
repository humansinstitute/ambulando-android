package studio.otherstuff.ambulando.app

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.agentconfig.ProposalReview

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentApprovalsUiTest {
    @get:Rule val rule = createComposeRule()

    @Test fun reviewShowsExactInstructionsAndBindsDecisionToDisplayedRevision() {
        val review = ProposalReview("agent", "head", 2, "propose", "", buildJsonObject {
            put("name", "Autopilot")
            put("instructions", "Read only\nReport back")
            put("target", "Amb-Win")
            put("working_folder", "/work")
        }, "chief")
        val calls = mutableListOf<Pair<ProposalReview, String>>()
        rule.setContent {
            AmbulandoTheme {
                LazyColumn {
                    proposalItems(listOf(review), emptyList(), "boundary", {}) { proposal, action, _ ->
                        calls += proposal to action
                    }
                }
            }
        }
        rule.onNodeWithText("Autopilot · revision 2", substring = true).performClick()
        rule.onNodeWithText("Read only\nReport back").assertExists()
        rule.onNodeWithText("Amb-Win").assertExists()
        rule.onNodeWithText("/work").assertExists()
        rule.onNodeWithText("Request changes").assertIsNotEnabled()
        rule.onNodeWithText("Reject").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(listOf(review to "reject"), calls) }
    }
}
