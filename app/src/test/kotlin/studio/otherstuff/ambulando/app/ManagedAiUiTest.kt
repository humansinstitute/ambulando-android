package studio.otherstuff.ambulando.app

import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import studio.otherstuff.ambulando.app.ui.onboarding.ManagedAiScreen
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.managedai.ManagedAiController
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerOrigin

private const val SITE = "https://account.ambulando.test"
private const val TOPUP = "3e9b1c32-1d7e-4a6f-8c4b-5d6e7f809102"

private fun account(state: String, available: String) = """{"available":true,"mode":"test","projection":{"version":1,"currency":"USD",
"available":{"pico_usd":"1","display":"$available"},"monthly_included":{"pico_usd":"0","display":"USD 0.00","expires_at":null},
"purchased":{"pico_usd":"1","display":"$available"},"held":{"pico_usd":"0","display":"USD 0.00","open_calls":0},"debt":{"pico_usd":"0","display":"USD 0.00"},
"admission":{"state":"$state"},"topup_options_usd_cents":[2500,5000],"as_of":"2026-12-10T00:00:00Z"},"subscriptions":[],"topups":[]}"""

/** Website double (account-v1 shapes); no real payment or network. */
private class Site : HttpTransport {
    val calls = mutableListOf<String>()
    var credited = false
    override suspend fun send(request: HttpRequest): HttpResponse {
        val key = "${request.method} ${request.url.removePrefix(SITE)}"
        calls += key
        val body = when (key) {
            "GET /api/ai/account" -> if (credited) account("ok", "USD 25.00") else account("insufficient_credit", "USD 0.00")
            "POST /api/ai/topups" -> """{"topupId":"$TOPUP","checkoutUrl":"https://checkout.stripe.com/c/pay/cs_test_ui"}"""
            "GET /api/ai/topups/$TOPUP" -> """{"topupId":"$TOPUP","amountCents":2500,"state":"${if (credited) "credited" else "checkout_open"}"}"""
            else -> return HttpResponse(404, "{}".toByteArray())
        }
        return HttpResponse(200, body.toByteArray())
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ManagedAiUiTest {
    @get:Rule val compose = createComposeRule()
    private val scope = CoroutineScope(Dispatchers.Default)
    private val secret = ByteArray(32) { 0x33 }
    private val npub = NostrKeys.npub(NostrKeys.publicKeyHex(secret))!!
    private fun waitFor(tag: String) = compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }

    @Test fun pausedBalanceOffersTopUpsAndOnlyAVerifiedPaymentAddsCredit() {
        val site = Site()
        val c = ManagedAiController.create(TowerOrigin(SITE), npub, { NostrKeys.sign(it, secret) }, {}, site)
        compose.setContent { AmbulandoTheme { ManagedAiScreen(c, launch = { scope.launch { it() } }) } }
        waitFor("managedai.paused")
        compose.onNodeWithTag("managedai.topup.2500").assertIsEnabled().assertHeightIsAtLeast(48.dp)
        compose.onNodeWithTag("managedai.cloud").assertExists()
        assertEquals(listOf("GET /api/ai/account"), site.calls)
        compose.onNodeWithTag("managedai.topup.2500").performClick()
        waitFor("managedai.open")
        compose.onNodeWithTag("managedai.check").performScrollTo().performClick()
        compose.waitUntil(15_000) { site.calls.count { it == "GET /api/ai/topups/$TOPUP" } == 1 }
        compose.waitForIdle()
        compose.onNodeWithTag("managedai.paused").assertExists()     // returned, not yet verified: still paused
        site.credited = true
        compose.onNodeWithTag("managedai.check").performScrollTo().performClick()
        waitFor("managedai.credited")
        compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("managedai.paused")).fetchSemanticsNodes().isEmpty() }
        assertTrue(site.calls.contains("POST /api/ai/topups"))
    }
}
