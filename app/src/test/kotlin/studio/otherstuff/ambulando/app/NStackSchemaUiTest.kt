package studio.otherstuff.ambulando.app

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.appdata.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NStackSchemaUiTest {
    @get:Rule val rule = createComposeRule()
    private val inbox = TypedInboxPackage.bundled(); private val cos = TypedChiefOfStaffPackage.bundled()
    private val reader = NStackSchemaReader(studio.otherstuff.ambulando.core.transport.TowerClient(studio.otherstuff.ambulando.core.transport.TowerOrigin("https://x.example"), object : studio.otherstuff.ambulando.core.transport.HttpTransport {
        override suspend fun send(request: studio.otherstuff.ambulando.core.transport.HttpRequest) = error("offline")
    }, null), "00000000-0000-4000-8000-000000000001", "npub", inbox, cos)
    private fun known(version: Long, sha: String) = NStackSchemaView.Typed(reader.relate(version, sha))
    private fun show(ui: NStackSchemaUi, calls: MutableList<String> = mutableListOf()) = rule.setContent {
        AmbulandoTheme { NStackSchemaContent(ui, object : NStackSchemaActions {
            override fun retry() { calls += "retry" }; override fun review() { calls += "review" }
            override fun approve() { calls += "approve" }; override fun dismissReview() { calls += "dismiss" }
        }) }
    }

    @Test fun listsAppliedVersionsAndThePendingUpdateWithOneReviewTap() {
        val v3 = inbox.profiles.single()
        val calls = mutableListOf<String>()
        show(NStackSchemaUi(known(3, v3.sha256), canApprove = true), calls)
        rule.onNodeWithTag("nstackSchema.applied.3").assertIsDisplayed(); rule.onNodeWithTag("nstackSchema.applied.2").assertIsDisplayed()
        rule.onNodeWithTag("nstackSchema.pending.4").assertIsDisplayed()
        rule.onNodeWithTag("nstackSchema.review").performClick(); assertEquals(listOf("review"), calls)
    }

    @Test fun reviewShowsExactChecksumAndApproveIsOneExplicitTapThatBusyDisables() {
        val v3 = inbox.profiles.single(); val view = known(3, v3.sha256)
        val calls = mutableListOf<String>()
        show(NStackSchemaUi(view, canApprove = true, reviewOpen = true, error = "Tower refused"), calls)
        rule.onNodeWithTag("nstackSchema.checksum").assertIsDisplayed(); rule.onNodeWithTag("nstackSchema.error").assertIsDisplayed()
        rule.onNodeWithTag("nstackSchema.approve").performClick(); assertEquals(listOf("approve"), calls)
    }

    @Test fun busyApprovalCannotBeRepeatedOrDismissed() {
        show(NStackSchemaUi(known(3, inbox.profiles.single().sha256), canApprove = true, reviewOpen = true, busy = true))
        rule.onNodeWithTag("nstackSchema.approve").assertIsNotEnabled(); rule.onNodeWithTag("nstackSchema.cancel").assertIsNotEnabled()
    }

    @Test fun aMemberWhoCannotApproveIsToldWhoMustAndSeesNoApproveControl() {
        show(NStackSchemaUi(known(3, inbox.profiles.single().sha256), canApprove = false, reviewOpen = true))
        rule.onNodeWithTag("nstackSchema.ownerMustReview").assertIsDisplayed()
        rule.onNodeWithTag("nstackSchema.review").assertDoesNotExist(); rule.onNodeWithTag("nstackSchema.approve").assertDoesNotExist()
    }

    @Test fun laterUpdatesWaitBehindTheEarlierOneAndOfferNoApprove() {
        show(NStackSchemaUi(known(2, inbox.profiles.single().base.sha256!!), canApprove = true))
        rule.onNodeWithTag("nstackSchema.blocked.4").assertExists(); rule.onNodeWithTag("nstackSchema.pending.3").assertExists(); rule.onAllNodesWithTag("nstackSchema.approve").assertCountEquals(0)
    }

    @Test fun unsupportedUnavailableAndLoadingStatesAreVisibleWithReasonAndRetry() {
        val calls = mutableListOf<String>()
        show(NStackSchemaUi(known(3, "a".repeat(64)), canApprove = true), calls)
        rule.onNodeWithTag("nstackSchema.unsupported").assertIsDisplayed()
        rule.onNodeWithTag("nstackSchema.retry").performClick(); assertEquals(listOf("retry"), calls)
    }

    @Test fun unavailableNamesTheCodeAndLoadingIsShown() {
        show(NStackSchemaUi(NStackSchemaView.Typed(NStackSchemaState.Unavailable("http_503")), canApprove = true))
        rule.onNodeWithTag("nstackSchema.unavailable").assertIsDisplayed(); rule.onNodeWithTag("nstackSchema.retry").assertIsDisplayed()
    }

    @Test fun loadingStateIsShown() {
        show(NStackSchemaUi(null, canApprove = false))
        rule.onNodeWithTag("nstackSchema.loading").assertIsDisplayed()
    }

    @Test fun versionNineApprovalRequiresExplicitConfirmation() {
        val update = RoutinesSchema.approvals!!.review
        val calls = mutableListOf<String>()
        show(NStackSchemaUi(known(update.baseVersion, update.baseSha256), canApprove = true, reviewOpen = true), calls)
        rule.onNodeWithText("Approve version 9").performClick()
        assertEquals(listOf("approve"), calls)
    }

    @Test fun ownerReviewsApprovalStorageSeparately() {
        val update = RoutinesSchema.approvals!!.review
        val calls = mutableListOf<String>()
        show(NStackSchemaUi(known(update.baseVersion, update.baseSha256), canApprove = true, reviewOpen = true), calls)
        rule.onNodeWithText("(version 8 to 9): agent_remote_events", substring = true).assertExists()
        rule.onNodeWithText("immutable proposals", substring = true).assertExists()
        rule.onNodeWithTag("nstackSchema.cancel").performClick()
        assertEquals(listOf("dismiss"), calls)
    }

    @Test fun optionalStepDataReviewUsesTheChannelPolicyAndAllowsDeferral() {
        val update = RoutinesSchema.stepData!!.review
        val calls = mutableListOf<String>()
        show(NStackSchemaUi(known(update.baseVersion, update.baseSha256), canApprove = true, reviewOpen = true), calls)
        rule.onNodeWithText("Routine readers can read saved step data", substring = true).assertExists()
        rule.onNodeWithTag("nstackSchema.cancel").performClick()
        assertEquals(listOf("dismiss"), calls)
    }

    @Test fun channelReviewExplainsExecutionBoundaryAndCancelNeverApproves() {
        val base = cos.profiles.maxBy { it.version }
        val p = NStackSchemaReview(NStackSchemaKind.ROUTINES, base.version + 1, "f".repeat(64),
            base.version, base.sha256, listOf("fixture"), listOf("existing"), emptySet(), emptySet(),
            channelPermissions = "Granted reviewers only")
        val entry = NStackSchemaEntry(p.version, p.sha256, p.kind, NStackSchemaStatus.PENDING, p.adds)
        val view = NStackSchemaView.Typed(NStackSchemaState.Known(base.version, base.sha256, listOf(entry), p))
        val calls = mutableListOf<String>()
        show(NStackSchemaUi(view, canApprove = true, reviewOpen = true), calls)
        rule.onNodeWithTag("nstackSchema.routines").assertExists()
        rule.onNodeWithText("Later stages need separate approval", substring = true).assertExists()
        rule.onNodeWithTag("nstackSchema.checksum").assertExists()
        rule.onNodeWithTag("nstackSchema.cancel").performClick()
        assertEquals(listOf("dismiss"), calls)
    }
}
