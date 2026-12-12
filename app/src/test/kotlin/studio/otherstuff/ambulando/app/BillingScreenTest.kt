package studio.otherstuff.ambulando.app

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.managedai.AiUsage

@RunWith(RobolectricTestRunner::class)
class BillingScreenTest {
    @get:Rule val compose = createComposeRule()
    private fun empty(owner: String) = AiUsage(AiUsage.Owner("person", owner), "0", "0", "0", "0",
        "0", "0", "0", emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), null)
    private val charge = AiUsage.Entry("8", "2026-12-12T09:00:00Z", "charge", "-123", null, "Model A", null)
    private val first = empty("A").copy(available = "123", history = listOf(charge), nextBefore = "8")

    @Test fun chartsAndBreakdownsUseAllTimeRows() {
        compose.setContent {
            AmbulandoTheme {
                BillingScreen("A", {}) {
                    first.copy(
                        daily = listOf(AiUsage.Spend("2026-12-12", "123", 42)),
                        monthlySpend = listOf(AiUsage.Spend("2026-12", "123", 42)),
                        agents = listOf(AiUsage.Spend("Agent A", "123", null)),
                        models = listOf(AiUsage.Spend("Model A", "123", 42)),
                    )
                }
            }
        }
        val list = compose.onNodeWithTag("billing.list")
        list.performScrollToNode(hasText("2026-12-12"))
        compose.onNodeWithText("Monthly").performClick()
        list.performScrollToNode(hasText("2026-12"))
        compose.onNodeWithText("Agents").performClick()
        compose.onNodeWithText("Agent A").assertExists()
        compose.onNodeWithText("Tokens unavailable").assertExists()
        compose.onNodeWithText("Models").performClick()
        compose.onNodeWithText("Model A").assertExists()
        compose.onNodeWithText("42 tokens").assertExists()
    }

    @Test fun staleResponseCannotCrossAccounts() {
        val account = mutableStateOf("A")
        val pending = CompletableDeferred<AiUsage>()
        compose.setContent {
            val owner = account.value
            AmbulandoTheme { BillingScreen(owner, {}) { if (owner == "A") pending.await() else empty(owner) } }
        }
        compose.onNodeWithText("Refresh").assertIsNotEnabled()
        compose.runOnIdle { account.value = "B" }
        compose.runOnIdle { pending.complete(first) }
        compose.onNodeWithText("USD 0.000000000123").assertDoesNotExist()
        compose.onNodeWithText("History").performClick()
        compose.onNodeWithText("No charges or adjustments yet.").assertExists()
    }

    @Test fun retryPaginationAndRefreshKeepOneSnapshot() {
        val requests = mutableListOf<String?>()
        compose.setContent {
            AmbulandoTheme {
                BillingScreen("A", {}) { cursor ->
                    requests += cursor
                    when (requests.size) {
                        1, 4 -> error("sensitive response")
                        2 -> first
                        3 -> empty("A").copy(history = listOf(charge.copy(id = "6", kind = "refund", delta = "100")))
                        else -> empty("A")
                    }
                }
            }
        }
        compose.onNodeWithText("Usage unavailable.").assertExists()
        compose.onNodeWithText("Retry").performClick()
        compose.onNodeWithText("USD 0.000000000123").assertExists()
        compose.onNodeWithText("History").performClick()
        compose.onNodeWithText("Tokens unavailable").assertExists()
        compose.onNodeWithText("USD -0.000000000123").assertExists()
        compose.onNodeWithText("Load older").performClick()
        compose.onNodeWithText("refund").assertExists()
        compose.onNodeWithText("Load older").assertDoesNotExist()
        compose.onNodeWithText("Spend").performClick()
        compose.onNodeWithText("USD 0.000000000123").assertExists()
        compose.onNodeWithText("Refresh").performClick()
        compose.onNodeWithText("Refresh failed. Showing previous figures.").assertExists()
        compose.onNodeWithText("Retry").performClick()
        compose.onNodeWithText("History").performClick()
        compose.onNodeWithText("No charges or adjustments yet.").assertExists()
        compose.runOnIdle { assertEquals(listOf(null, null, "8", null, null), requests) }
    }
}
