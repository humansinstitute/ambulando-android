package studio.otherstuff.ambulando.app

import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import studio.otherstuff.ambulando.app.ui.onboarding.ConnectScreen
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.store.CoreConnectionDraftSummary
import studio.otherstuff.ambulando.core.transport.InstanceConnection
import studio.otherstuff.ambulando.core.transport.WorkspaceConnection

/** Add-workspace entry: one field, one confirmation card, one Continue, with the code's own route and explicit alternatives. */
@RunWith(RobolectricTestRunner::class)
class AddWorkspaceConnectUiTest {
    @get:Rule val compose = createComposeRule()
    private val key = ByteArray(32) { 47 } // Synthetic server fixture only.
    private val service = NostrKeys.npub(NostrKeys.publicKeyHex(key))!!
    private fun signedEnvelope(prefix: String, tag: String, payload: JsonObject): String {
        val event = NostrKeys.sign(NostrEventTemplate(30383, listOf(listOf("d", tag)), payload.toString()), key)
        val raw = buildJsonObject {
            put("kind", event.kind); put("created_at", event.createdAt)
            put("tags", JsonArray(event.tags.map { JsonArray(it.map(::JsonPrimitive)) }))
            put("content", event.content); put("pubkey", event.pubkey); put("id", event.id); put("sig", event.sig)
        }.toString()
        return prefix + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray())
    }
    /** The contract fixes the preferred route: FIPS whenever the code carries it, otherwise HTTPS. */
    private fun instanceCode(withFips: Boolean = true, withHttps: Boolean = true): String {
        val peer = NostrKeys.npub("79be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798")!!
        return signedEnvelope(InstanceConnection.PREFIX, "nstack-instance-connection-v1", buildJsonObject {
            put("type", "nstack-instance"); put("version", 1); put("service_npub", service)
            put("transports", buildJsonObject {
                if (withFips) put("fips", buildJsonObject { put("peer_npub", peer); put("host", "$peer.fips"); put("port", 43111) })
                if (withHttps) put("https", buildJsonObject { put("url", "https://acme.example") })
            })
            put("policy", buildJsonObject { put("preferred", if (withFips) "fips" else "https"); put("fallback", "none") })
        })
    }
    private fun workspaceCode(): String = signedEnvelope(WorkspaceConnection.PREFIX, "nstack-workspace-connection-v3", buildJsonObject {
        put("type", "nstack-workspace"); put("version", 3); put("service_npub", service)
        put("workspace_id", "00000000-0000-4000-8000-000000000009"); put("workspace_service_npub", service); put("name", "Acme crew")
        put("transports", buildJsonObject { put("https", buildJsonObject { put("url", "https://acme.example") }) })
        put("policy", buildJsonObject { put("preferred", "https"); put("fallback", "none") })
    })

    @Test fun encryptedInvitationRequiresConfirmationAndDoesNotEnterSavedState() {
        val restore = StateRestorationTester(compose)
        val calls = mutableListOf<Pair<String, String?>>()
        val fields = listOf("wm-e1-invite", "2", "", "00000000-0000-4000-8000-000000000009",
            "1".repeat(64), "2".repeat(64), "3".repeat(64), "A".repeat(43), "")
        val token = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(kotlinx.serialization.json.Json.encodeToString(fields).toByteArray())
        restore.setContent { AmbulandoTheme { ConnectScreen(null, null, joinEncrypted = { inv, origin -> calls += inv to origin }) { error("Unexpected address connection") } } }
        compose.onNodeWithTag("connect.origin").performTextInput("https://example.org/#e1-invite=$token")
        compose.onNodeWithText("Join encrypted workspace").assertExists()
        compose.onNodeWithText("https://example.org", substring = true).assertExists()
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Join encrypted workspace").assertDoesNotExist()
        compose.onNodeWithTag("connect.origin").performTextInput("#e1-invite=broken")
        compose.onNodeWithTag("connect.invalid").assertExists()
        compose.onNodeWithText("Clear invitation").performScrollTo().performClick()
        compose.onNodeWithTag("connect.origin").performTextInput(token)
        compose.runOnIdle { assertTrue(calls.isEmpty()) }
        compose.onNodeWithTag("connect.e1.origin").performTextInput("https://custom-host.example")
        compose.onNodeWithText("Join workspace").performScrollTo().performClick()
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(listOf(token to "https://custom-host.example"), calls) }
    }
    @Test fun instanceCodeAndWorkspaceCodeGoToTheirOwnConnectCalls() {
        val calls = mutableListOf<String>()
        val workspace = workspaceCode()
        compose.setContent { AmbulandoTheme { ConnectScreen(null, null,
            connectInstanceQr = { text, mode -> calls += "instance:$mode" },
            connectWorkspaceQr = { text, mode -> calls += "workspace:$mode:${text == workspace}" }) { calls += "address" } } }
        compose.onNodeWithTag("connect.origin").performTextInput(workspace)
        compose.onNodeWithText("Acme crew").assertExists()
        compose.onNodeWithTag("connect.route").assertTextContains("Connecting over HTTPS")
        compose.onNodeWithTag("connect.continue").performScrollTo().performClick()
        compose.waitUntil(5000) { calls.isNotEmpty() }
        compose.runOnIdle { assertEquals(listOf("workspace:https:true"), calls) }
    }
    @Test fun httpsOnlyInstanceCodeNeedsOneContinueAndOffersNoAlternativeRoute() {
        val calls = mutableListOf<String>()
        compose.setContent { AmbulandoTheme { ConnectScreen(null, null, connectInstanceQr = { _, mode -> calls += "instance:$mode" }) { calls += "address" } } }
        compose.onNodeWithTag("connect.origin").performTextInput(instanceCode(withFips = false))
        compose.onNodeWithTag("connect.options").performScrollTo().performClick()
        compose.onNodeWithTag("connect.route.fips").assertDoesNotExist()
        compose.onNodeWithTag("connect.route.https").assertDoesNotExist()
        compose.onNodeWithTag("connect.route").assertTextContains("Connecting over HTTPS")
        compose.runOnIdle { assertTrue(calls.isEmpty()) }
        compose.onNodeWithTag("connect.continue").performScrollTo().performClick()
        compose.waitUntil(5000) { calls.isNotEmpty() }
        compose.runOnIdle { assertEquals(listOf("instance:https"), calls) }
    }
    @Test fun secondaryPathsStayOnTheEntryScreenAndLeaveTheReviewClean() {
        compose.setContent { AmbulandoTheme { ConnectScreen(null, null, connectInstanceQr = { _, _ -> },
            onCancel = {}, resumeDrafts = emptyList(),
            foundForAccount = { Text("Found for your account") }, otherWays = { Text("Other ways to connect") }) { } } }
        compose.onNodeWithText("Found for your account").assertExists()
        compose.onNodeWithText("Other ways to connect").assertExists()
        compose.onNodeWithTag("connect.camera").assertExists()
        compose.onNodeWithTag("connect.image").assertExists()
        compose.onNodeWithTag("connect.origin").performTextInput(instanceCode(withFips = false))
        compose.onNodeWithText("Found for your account").assertDoesNotExist()
        compose.onNodeWithTag("connect.camera").assertDoesNotExist()
        compose.onNodeWithTag("connect.cancelReview").performScrollTo().performClick()
        compose.onNodeWithText("Found for your account").assertExists()
    }
    @Test fun confirmationCardSurvivesActivityRecreationDuringASystemHandOff() {
        val restore = StateRestorationTester(compose)
        val code = instanceCode()
        restore.setContent { AmbulandoTheme { ConnectScreen(null, null, connectInstanceQr = { _, _ -> }) { } } }
        compose.onNodeWithTag("connect.origin").performTextInput(code)
        compose.onNodeWithTag("connect.options").performScrollTo().performClick()
        compose.onNodeWithTag("connect.route.https").performScrollTo().performClick()
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("connect.review").assertExists()
        // The person's explicit route choice is kept too; nothing reverts to a route they did not pick.
        compose.onNodeWithTag("connect.route").assertTextContains("Connecting over HTTPS", substring = true)
    }
    @Test fun anUnfinishedSetupIsOfferedAndTappingItContinuesThatNStack() {
        val calls = mutableListOf<String>()
        val draft = CoreConnectionDraftSummary("https://acme.example", service, "00000000-0000-4000-8000-000000000009", false)
        compose.setContent { AmbulandoTheme { ConnectScreen(null, null, resumeDrafts = listOf(draft)) { calls += it } } }
        compose.onNodeWithText("Continue setting up acme.example").assertExists()
        compose.runOnIdle { assertTrue(calls.isEmpty()) }
        // A real pointer tap after scrolling: the row sits below the fold, so this also proves its hit target is reachable.
        compose.onNodeWithTag("connect.resume.https://acme.example").performScrollTo().assertIsDisplayed().performClick()
        // The tap only fills the field; the next composition starts the connection. Robolectric's waitUntil polling does not
        // drive that frame, so wait for idle (which recomposes and runs the launched work) before checking.
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(listOf("https://acme.example"), calls) }
    }
    @Test fun aFailedAddressShowsANonBlankNextStepAndTheInstalledBuild() {
        compose.setContent { AmbulandoTheme { ConnectScreen(null, null) { throw java.io.IOException("") } } }
        compose.onNodeWithTag("connect.origin").performTextInput("https://nstack.invalid")
        compose.onNodeWithTag("connect.continue").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("The connection could not be confirmed. Try again.").assertExists()
        compose.onNodeWithTag("connect.build").assertTextContains("Installed build ", substring = true)
        compose.onNodeWithTag("connect.continue").assertTextEquals("Try again")
        // Unresolvable hosts and refused sockets carry no safe description; they still get a next step, never raw text.
        assertEquals("Couldn't reach this NStack. Check the address and your connection, then try again.",
            studio.otherstuff.ambulando.app.ui.onboarding.connectionFailureText(java.net.UnknownHostException("Unable to resolve host")))
        assertEquals("The connection could not be confirmed. Try again.", studio.otherstuff.ambulando.app.ui.onboarding.connectionFailureText(IllegalStateException(" ")))
    }
    @Test @Config(sdk = [29]) fun fipsFailureKeepsTheReportAndOffersHttpsOnlyAsAnExplicitTapEvenAfterCancel() {
        val calls = mutableListOf<String>()
        compose.setContent { AmbulandoTheme { ConnectScreen(null, null, connectInstanceQr = { _, mode -> calls += mode }) { } } }
        compose.onNodeWithTag("connect.origin").performTextInput(instanceCode())
        compose.onNodeWithTag("connect.continue").performScrollTo().performClick()
        compose.waitUntil(10000) { compose.onAllNodesWithTag("connect.error").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { assertTrue("FIPS failed before reaching the server, nothing else was tried", calls.isEmpty()) }
        compose.onNodeWithText("Ambulando didn't switch to another route.").assertExists()
        compose.onNodeWithTag("fips.export").performScrollTo().assertHasClickAction()
        compose.onNodeWithTag("fips.build").assertTextContains("Installed build ", substring = true)
        compose.onNodeWithTag("connect.route").assertTextContains("Connecting over FIPS", substring = true)
        compose.onNodeWithTag("connect.useHttps").performScrollTo().performClick()
        compose.onNodeWithTag("connect.route").assertTextContains("Connecting over HTTPS", substring = true)
        compose.onNodeWithTag("fips.export").performScrollTo().assertExists()
        compose.onNodeWithTag("connect.cancelReview").performScrollTo().performClick()
        compose.onNodeWithTag("fips.export").performScrollTo().assertExists()
        compose.runOnIdle { assertTrue(calls.isEmpty()) }
    }
}
