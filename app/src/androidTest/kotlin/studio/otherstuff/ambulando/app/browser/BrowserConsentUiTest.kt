package studio.otherstuff.ambulando.app.browser

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.browser.*
import studio.otherstuff.ambulando.core.nostr.*
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class BrowserConsentUiTest {
    @get:Rule val compose = createComposeRule()

    private fun assertFixedChoices(saved: String) {
        val once = compose.onNodeWithTag("nostr.allow").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val persistent = compose.onNodeWithTag("nostr.$saved").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(once.width, persistent.width, 1f)
        assertEquals(once.height, persistent.height, 1f)
        assertEquals(once.top, persistent.top, 1f)
    }

    @Test fun largeTextKeepsOriginAndDecisionsReachable() {
        val origin = "https://long-subdomain.example.org:8443"
        val context = NIP07Context(UUID.randomUUID(), 1, origin)
        val prompt = NIP07Prompt(UUID.randomUUID(), context, NIP07Prompt.Kind.Connect, null)
        var decision: NIP07Decision? = null
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.6f)) {
                AmbulandoTheme { NostrApprovalSheet(prompt) { decision = it } }
            }
        }
        assertFixedChoices("always")
        compose.onNodeWithText(origin).performScrollTo().assertIsDisplayed()
        for (tag in listOf("allow", "always", "deny")) {
            compose.onNodeWithTag("nostr.$tag").assertIsDisplayed().assertHasClickAction()
        }
        compose.onNodeWithTag("nostr.deny").performClick()
        compose.runOnIdle { assertEquals(NIP07Decision.Deny(false), decision) }
    }

    @Test fun installedAppChoices() {
        val manifest = SiteManifest(1,"Garden","garden.ambulando",emptyList())
        val context = NIP07Context(UUID.randomUUID(), 1, "https://garden.ambulando", manifest, "a".repeat(64))
        val kind = NIP07Prompt.Kind.Sign(NostrEventTemplate(27235, emptyList(), "fixture", 1))
        val prompt = NIP07Prompt(UUID.randomUUID(), context, kind, null)
        var decision: NIP07Decision? = null
        compose.setContent { AmbulandoTheme { NostrApprovalSheet(prompt) { decision = it } } }
        compose.onNodeWithText("Allow until revoked").assertExists()
        assertFixedChoices("type")
        for (duration in listOf("60 minutes", "24 hours", "1 week")) {
            compose.onNodeWithText("Allow all key requests for this app · $duration").assertExists()
        }
        for ((tag, expected) in listOf("allow" to NIP07Decision.Allow(false), "type" to NIP07Decision.Allow(true),
            "hour" to NIP07Decision.Allow(false, NIP07Decision.Window.HOUR),
            "day" to NIP07Decision.Allow(false, NIP07Decision.Window.DAY),
            "week" to NIP07Decision.Allow(false, NIP07Decision.Window.WEEK), "deny" to NIP07Decision.Deny(false))) {
            val node = compose.onNodeWithTag("nostr.$tag")
            if (tag in listOf("hour", "day", "week")) node.performScrollTo()
            node.assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(expected, decision) }
        }
    }

    @Test fun explicitChoicesNameTheOperationAndAccount() {
        val context = NIP07Context(UUID.randomUUID(), 1, "https://sample.example:8443")
        val own = NostrKeys.publicKeyHex(ByteArray(32) { 1 })
        val kinds = listOf(NIP07Prompt.Kind.Cipher(own, false), NIP07Prompt.Kind.Cipher(own, true),
            NIP07Prompt.Kind.Sign(NostrEventTemplate(10318, emptyList(), "fixture", 1)), NIP07Prompt.Kind.Connect)
        val prompt = mutableStateOf(NIP07Prompt(UUID.randomUUID(), context, kinds.first(), NostrKeys.npub(own)))
        var decision: NIP07Decision? = null
        compose.setContent { AmbulandoTheme { NostrApprovalSheet(prompt.value) { decision = it } } }
        for ((index, kind) in kinds.withIndex()) {
            compose.runOnIdle { prompt.value = NIP07Prompt(UUID.randomUUID(), context, kind, NostrKeys.npub(own)); decision = null }
            compose.onNodeWithText(context.origin).assertExists()
            compose.onNodeWithText("Allow once").assertExists()
            compose.onNodeWithText("Allow until revoked").assertExists()
            compose.onNodeWithText("Deny").assertExists()
            if (index == 0) {
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                val bitmap = instrumentation.uiAutomation.takeScreenshot()
                File(instrumentation.targetContext.getExternalFilesDir(null), "browser-consent.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
            compose.onNodeWithTag("nostr.allow").assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(NIP07Decision.Allow(false), decision); decision = null }
            compose.onNodeWithTag("nostr.always").assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(NIP07Decision.Allow(true), decision); decision = null }
            compose.onNodeWithTag("nostr.deny").assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(NIP07Decision.Deny(false), decision) }
        }
    }
}
