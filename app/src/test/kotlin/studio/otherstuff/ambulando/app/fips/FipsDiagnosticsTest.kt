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
    @Test fun categoricalHistoryIsBoundedAndContainsNoCallerText() {
        repeat(150) { FipsDiagnostics.record(FipsDiagnostics.Stage.TRAVERSAL_SOCKET_REFUSED) }
        val report = FipsDiagnostics.local()
        assertEquals(96, report.getJSONArray("recentStages").length())
        assertTrue(report.getJSONObject("counters").getLong("TRAVERSAL_SOCKET_REFUSED") >= 150)
        assertFalse(report.toString().contains("npub"))
    }
}
