package studio.otherstuff.ambulando.app.fips

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.otherstuff.ambulando.app.fips.bundled.FipsDiagnostics

@RunWith(RobolectricTestRunner::class)
class FipsDiagnosticsTest {
    @get:Rule val compose = createComposeRule()
    @Test fun exportIsPresentWithoutWorkspaceOrStartedEngine() {
        compose.setContent { MaterialTheme { BundledFipsControls() } }
        compose.onNodeWithText("Export FIPS diagnostics").assertExists().assertHasClickAction()
    }
    @Test fun failedFipsConnectionOffersExportAndInstalledBuildBeforeAnyWorkspace() {
        val peer = studio.otherstuff.ambulando.core.nostr.NostrKeys.npub("79be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798")!!
        compose.setContent { studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme {
            studio.otherstuff.ambulando.app.ui.onboarding.ConnectScreen(null, "FIPS has no authenticated mesh peers.", { error("offline") }) { error("offline") }
        } }
        compose.onNodeWithTag("fips.export").assertDoesNotExist()
        compose.onNodeWithTag("connect.origin").performTextInput("http://$peer.fips:43100")
        compose.onNodeWithTag("fips.export").performScrollTo().assertHasClickAction()
        compose.onNodeWithTag("fips.build").assertTextContains("Installed build ", substring = true)
    }
    @Test fun categoricalHistoryIsBoundedAndContainsNoCallerText() {
        repeat(150) { FipsDiagnostics.record(FipsDiagnostics.Stage.TRAVERSAL_SOCKET_REFUSED) }
        val report = FipsDiagnostics.local()
        assertEquals(96, report.getJSONArray("recentStages").length())
        assertTrue(report.getJSONObject("counters").getLong("TRAVERSAL_SOCKET_REFUSED") >= 150)
        assertFalse(report.toString().contains("npub"))
    }
}
