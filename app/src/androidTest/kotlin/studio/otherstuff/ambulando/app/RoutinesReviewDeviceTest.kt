package studio.otherstuff.ambulando.app

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.appdata.*

@RunWith(AndroidJUnit4::class)
class RoutinesReviewDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun reviewIsSeparateFromExecutionAndNeedsExplicitConfirmation() {
        val p = NStackSchemaReview(NStackSchemaKind.ROUTINES, 102, "a".repeat(64), 101, "b".repeat(64),
            listOf("fixture"), listOf("existing"), emptySet(), emptySet(), channelPermissions = "Granted reviewers only")
        val entry = NStackSchemaEntry(p.version, p.sha256, p.kind, NStackSchemaStatus.PENDING, p.adds)
        val view = NStackSchemaView.Typed(NStackSchemaState.Known(p.baseVersion, p.baseSha256, listOf(entry), p))
        var approvals = 0
        compose.setContent {
            var open by remember { mutableStateOf(false) }
            AmbulandoTheme {
                NStackSchemaContent(NStackSchemaUi(view, canApprove = true, reviewOpen = open), object : NStackSchemaActions {
                    override fun retry() = Unit
                    override fun review() { open = true }
                    override fun dismissReview() { open = false }
                    override fun approve() { approvals++ }
                })
            }
        }
        compose.onNodeWithTag("nstackSchema.review").performClick()
        compose.onNodeWithText("Later stages need separate approval", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("does not authorise execution", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("assigned Chief of Staff", substring = true).assertDoesNotExist()
        compose.onNodeWithText(p.sha256, substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("nstackSchema.cancel").performClick()
        compose.runOnIdle { assertEquals(0, approvals) }
        compose.onNodeWithTag("nstackSchema.review").performClick()
        compose.onNodeWithTag("nstackSchema.approve").performClick()
        compose.runOnIdle { assertEquals(1, approvals) }
    }
}
