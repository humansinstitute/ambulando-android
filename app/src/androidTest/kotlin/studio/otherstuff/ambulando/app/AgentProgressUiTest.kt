package studio.otherstuff.ambulando.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.core.surfaces.AgentActivityRecord
import java.time.Instant

/** Synthetic public producer updates; no member identity, network or private device state. */
@RunWith(AndroidJUnit4::class)
class AgentProgressUiTest {
    @get:Rule val compose = createComposeRule()
    private val id = "00000000-0000-4000-8000-000000000001"
    private fun row(state: String = "working") = AgentActivityRecord.parse(Json.parseToJsonElement("""{
        "id":"$id","workspace_id":"00000000-0000-4000-8000-000000000002",
        "channel_id":"00000000-0000-4000-8000-000000000003","thread_id":"00000000-0000-4000-8000-000000000004",
        "activity_id":"activity","turn_id":"turn","visibility":"user_visible","sequence":4,"state":"$state",
        "lease_expires_at":"2026-10-01T00:03:00Z","commentary_next_before_sequence":2,
        "commentary_history":[
            {"turn_id":"turn","activity_id":"activity","sequence":2,"body":"Run command · started"},
            {"turn_id":"turn","activity_id":"activity","sequence":4,"body":"Latest public update"},
            {"turn_id":"foreign","activity_id":"activity","sequence":5,"body":"Unrelated update"}
        ]
    }""").let { it as kotlinx.serialization.json.JsonObject })

    @Test fun queuedAcceptedWaitingLeaseExpiryAndFailureUseCanonicalState() {
        val activity = mutableStateOf(row("queued"))
        val now = mutableStateOf(Instant.parse("2026-10-01T00:00:00Z").toEpochMilli())
        compose.setContent { MaterialTheme { AgentProgressCard(activity.value, now.value, true) {} } }
        compose.onNodeWithText("Queued").assertIsDisplayed()
        compose.runOnIdle { activity.value = row("accepted") }
        compose.onNodeWithText("Message received").assertIsDisplayed()
        compose.runOnIdle { activity.value = row("waiting") }
        compose.onNodeWithText("Waiting for you").assertIsDisplayed()
        compose.runOnIdle { now.value += 196_000 }
        compose.onNodeWithText("Stopped responding").assertIsDisplayed()
        compose.runOnIdle { activity.value = row("failed") }
        compose.onNodeWithText("Earlier activity · failed").assertIsDisplayed()
    }

    @Test fun workingLatestExpandOrderedHistoryCompleteAndReopen() {
        val activity = mutableStateOf(row())
        val visible = mutableStateOf(true)
        var loads = 0
        val disclosure = AgentProgressDisclosure()
        compose.setContent { MaterialTheme {
            if (visible.value) AgentProgressCard(activity.value, Instant.parse("2026-10-01T00:00:00Z").toEpochMilli(), true, disclosure = disclosure) { loads++ }
        } }
        compose.onNodeWithText("Working").assertIsDisplayed()
        compose.onNodeWithText("Latest public update").assertIsDisplayed()
        compose.onNodeWithText("Run command · started").assertDoesNotExist()
        compose.onNodeWithText("Unrelated update").assertDoesNotExist()
        compose.onNodeWithTag("chat.agent.history.$id").performClick()
        compose.onNodeWithTag("chat.agent.update.$id.2").assertIsDisplayed()
        compose.runOnIdle { visible.value = false }
        compose.runOnIdle { visible.value = true }
        compose.onNodeWithTag("chat.agent.update.$id.2").assertIsDisplayed()
        compose.onNodeWithText("Earlier updates").performClick()
        compose.runOnIdle { assertEquals(1, loads); activity.value = row("completed") }
        compose.onNodeWithText("Earlier activity · completed").assertIsDisplayed()
        compose.onNodeWithTag("chat.agent.update.$id.2").assertDoesNotExist()
        compose.onNodeWithText("Latest public update").assertDoesNotExist()
        compose.runOnIdle { visible.value = false }
        compose.runOnIdle { visible.value = true }
        compose.onNodeWithText("Earlier activity · completed").assertIsDisplayed()
        compose.onNodeWithText("Latest public update").assertDoesNotExist()
        compose.onNodeWithTag("chat.agent.history.$id").performClick()
        compose.onNodeWithTag("chat.agent.update.$id.2").assertIsDisplayed()
    }

    @Test fun sessionFiltersForeignUpdatesAndKeepsTerminalHistoryOpen() {
        val activity = mutableStateOf(row("working"))
        val open = mutableStateOf(false)
        var loads = 0
        compose.setContent {
            MaterialTheme {
                val now = Instant.parse("2026-10-01T00:00:00Z").toEpochMilli()
                AgentProgressCard(activity.value, now, true, openSession = { open.value = true }) {}
                if (open.value) AgentSessionDialog(activity.value, "Agent", now, null, null,
                    onDismiss = { open.value = false }, loadEarlier = { loads++ })
            }
        }
        compose.onNodeWithText("View session").performClick()
        compose.onNodeWithText("Tool call", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Run command · started").assertIsDisplayed()
        compose.onNodeWithText("Unrelated update").assertDoesNotExist()
        compose.onNodeWithText("Load earlier updates").performClick()
        compose.runOnIdle { assertEquals(1, loads); activity.value = row("failed") }
        compose.onNodeWithText("Latest public update").assertIsDisplayed()
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithTag("chat.session.viewer").assertDoesNotExist()
    }
}
