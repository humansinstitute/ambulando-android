package studio.otherstuff.ambulando.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.runBlocking
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.otherstuff.ambulando.app.ui.onboarding.CoreConnectionPanelContent
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.appdata.*

@RunWith(RobolectricTestRunner::class)
class CoreConnectionPanelTest {
    @get:Rule val compose = createComposeRule()
    private val app = CoreAppPackage("app-identity", 1, "{}", "a".repeat(64), emptyMap(), runtimeEnabled = true)
    private val workspace = CoreBackendWorkspace("workspace-id", "service-identity", "namespace-identity", "signer-identity", "My workspace", "")
    private val state = CoreConnectionUiState(CoreBackendBoundary("https://core.example", "signer-identity"), "service-identity", listOf(workspace), workspace)

    private fun status(owner: String = "signer-identity") = workspace.copy(ownerNpub = owner)
    @Test fun listingShowsStatusChipsAndOnlyATapChoosesWithoutDispatchingAnythingElse() {
        val commands=mutableListOf<Pair<String,String>>()
        val second = workspace.copy(workspaceId = "second-id", name = "Other workspace")
        val listed = state.copy(selected = null, listed = true, workspaces = listOf(workspace, second), readiness = mapOf(
            "workspace-id" to CoreWorkspaceReadiness.READY, "second-id" to CoreWorkspaceReadiness.OWNER_MUST_SET_UP))
        compose.setContent { AmbulandoTheme { CoreConnectionPanelContent(listed,app,{}) { a,v->commands += a to v } } }
        compose.runOnIdle { assertTrue(commands.isEmpty()) }
        compose.onNodeWithTag("core.status.workspace-id", useUnmergedTree = true).assertTextContains("Ready")
        compose.onNodeWithTag("core.status.second-id", useUnmergedTree = true).assertTextContains("Owner must set up")
        compose.onNodeWithTag("core.approve").assertDoesNotExist()
        compose.onNodeWithTag("core.open").assertDoesNotExist()
        compose.onNodeWithTag("core.workspace.second-id").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("choose" to "second-id"),commands) }
    }
    @Test fun cancelLeavesFromTheListAndBackReturnsFromAWorkspaceToTheList() {
        val commands=mutableListOf<String>(); var closed=0
        compose.setContent { AmbulandoTheme { CoreConnectionPanelContent(state.copy(selected = null, listed = true),app,{ closed++ }) { a,_->commands += a } } }
        compose.onNodeWithTag("core.back").assertDoesNotExist()
        compose.onNodeWithTag("core.cancel").performClick()
        compose.runOnIdle { assertEquals(1,closed);assertTrue(commands.isEmpty()) }
    }
    @Test fun aSelectedWorkspaceOffersBackToWorkspacesNotACancel() {
        val commands=mutableListOf<String>()
        compose.setContent { AmbulandoTheme { CoreConnectionPanelContent(state,app,{}) { a,_->commands += a } } }
        compose.onNodeWithTag("core.cancel").assertDoesNotExist()
        compose.onNodeWithTag("core.back").performClick()
        compose.runOnIdle { assertEquals(listOf("leave"),commands) }
    }
    @Test fun nonOwnerGetsAnExplanationAndARequestForTheOwnerNotAnApproveButton() {
        val commands=mutableListOf<String>()
        compose.setContent { AmbulandoTheme { CoreConnectionPanelContent(state.copy(selected=status("another-owner")),app,{}) { a,_->commands+=a } } }
        compose.onNodeWithText("Ambulando isn't set up in My workspace yet. Only its owner can do that.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("core.copyRequest").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("core.approve").assertDoesNotExist()
        compose.onNodeWithTag("core.open").assertDoesNotExist()
        compose.onNodeWithText("Signed-in identity:",substring=true).assertDoesNotExist()
        compose.onNodeWithTag("core.details").performScrollTo().performClick()
        compose.onNodeWithText("Signed-in identity:",substring=true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("core.chooseAnother").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("leave"),commands) }
    }
    @Test fun emptyListingExplainsTheAccountAndOffersCheckAgain() {
        val commands=mutableListOf<String>()
        compose.setContent { AmbulandoTheme { CoreConnectionPanelContent(state.copy(selected=null,workspaces=emptyList(),listed=true),app,{}) { a,_->commands+=a } } }
        compose.onNodeWithTag("core.empty").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("core.example, but your account (…tity) isn't in any workspace yet. Ask the NStack admin to add you.",substring=true).assertExists()
        compose.onNodeWithTag("core.copyAccount").assertExists()
        compose.onNodeWithTag("core.refresh").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("refresh"),commands) }
    }
    @Test fun notLoadedYetIsNotShownAsEmpty() {
        compose.setContent { AmbulandoTheme { CoreConnectionPanelContent(state.copy(selected=null,workspaces=emptyList(),listed=false,busy=true,working=CoreOperation.LIST),app,{}) { _,_-> } } }
        compose.onNodeWithTag("core.empty").assertDoesNotExist()
        compose.onNodeWithTag("core.progress").assertTextContains("Finding your workspaces…")
    }
    @Test fun openingProgressNamesTheWorkspace() {
        compose.setContent { AmbulandoTheme { CoreConnectionPanelContent(state.copy(installed=true,busy=true,working=CoreOperation.OPEN),app,{}) { _,_-> } } }
        compose.onNodeWithTag("core.progress").assertTextContains("Opening My workspace…")
        compose.onNodeWithTag("core.open").assertDoesNotExist()
    }
    @Test fun installedWorkspaceOffersOnlyARecoveryOrResumeOpenAndNothingIsSentOnRender() {
        val commands=mutableListOf<Pair<String,String>>()
        compose.setContent { AmbulandoTheme { CoreConnectionPanelContent(state.copy(installed=true),app,{}) { a,v->commands += a to v } } }
        compose.onNodeWithTag("core.installed").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertTrue(commands.isEmpty()) }
        compose.onNodeWithTag("core.open").performScrollTo().assertTextContains("Open My workspace")
        compose.onNodeWithTag("core.open").performClick()
        compose.runOnIdle { assertEquals(listOf("open" to ""),commands) }
    }
    @Test fun installedSchemaDoesNotEnableUnsupportedRuntime() {
        compose.setContent { AmbulandoTheme { CoreConnectionPanelContent(state.copy(installed=true),app.copy(runtimeEnabled=false),{}) { _,_-> } } }
        compose.onNodeWithTag("core.open").performScrollTo().assertIsNotEnabled()
    }
    @Test fun openFailureNamesTheWorkspaceKeepsItSetUpAndOffersTryAgain() {
        val commands=mutableListOf<String>()
        val failed = state.copy(installed=true,issue="My workspace is set up but couldn't open yet. Nothing was lost.",issueKind=CoreIssueKind.OPEN_FAILED)
        compose.setContent { AmbulandoTheme { CoreConnectionPanelContent(failed,app,{}) { a,_->commands+=a } } }
        compose.onNodeWithTag("core.issue").assertTextContains("set up but couldn't open",substring=true)
        compose.onNodeWithTag("core.retry").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("tryAgain"),commands) }
    }
    @Test fun interruptionOffersStartAgainThatLeavesTheFlow() {
        var closed=0
        val interrupted = state.copy(selected=null,issue="Connection was interrupted because your account was locked or the connection changed. Start again.",issueKind=CoreIssueKind.INTERRUPTED)
        compose.setContent { AmbulandoTheme { CoreConnectionPanelContent(interrupted,app,{ closed++ }) { _,_-> } } }
        compose.onNodeWithTag("core.startAgain").performScrollTo().performClick()
        compose.onNodeWithTag("core.retry").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1,closed) }
    }
    @Test fun fipsReportIsOfferedAfterAnyFipsFailureAndOnlyThen() {
        val peer = studio.otherstuff.ambulando.core.nostr.NostrKeys.npub("79be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798")!!
        val fipsState = state.copy(boundary = CoreBackendBoundary("http://$peer.fips:43100","signer-identity"))
        compose.setContent { AmbulandoTheme { CoreConnectionPanelContent(fipsState.copy(issue="x couldn't complete",issueKind=CoreIssueKind.GENERIC),app,{}) { _,_-> } } }
        compose.onNodeWithTag("fips.export").performScrollTo().assertHasClickAction()
        compose.onNodeWithTag("fips.build").assertTextContains("Installed build ", substring = true)
        compose.onNodeWithText("Ambulando didn't switch to another route.").assertExists()
    }
    @Test fun httpsFailureDoesNotShowFipsControls() {
        compose.setContent { AmbulandoTheme { CoreConnectionPanelContent(state.copy(issue="NStack couldn't complete this step.",issueKind=CoreIssueKind.GENERIC),app,{}) { _,_-> } } }
        compose.onNodeWithTag("fips.export").assertDoesNotExist()
        compose.onNodeWithTag("core.retry").assertExists()
        // The installed build stays visible after a non-FIPS failure too.
        compose.onNodeWithTag("core.build").assertTextContains("Installed build ", substring = true)
    }
    @Test fun creationRefusalIsNotPresentedAsAWorkspaceAccessProblem() {
        val refused = state.copy(selected=null,listed=true,issue="Only this NStack's admin can create workspaces. Choose an existing workspace instead.",issueKind=CoreIssueKind.CREATE_REFUSED)
        compose.setContent { AmbulandoTheme { CoreConnectionPanelContent(refused,app,{}) { _,_-> } } }
        compose.onNodeWithTag("core.chooseAnother").assertDoesNotExist()
        compose.onNodeWithTag("core.retry").assertExists()
    }
    @Test fun creatingAWorkspaceIsASecondaryPathRevealedOnDemand() {
        val commands=mutableListOf<Pair<String,String>>()
        compose.setContent { AmbulandoTheme { CoreConnectionPanelContent(state.copy(selected=null,listed=true),app,{}) { a,v->commands+=a to v } } }
        compose.onNodeWithTag("core.workspace.name").assertDoesNotExist()
        compose.onNodeWithTag("core.createToggle").performScrollTo().performClick()
        compose.onNodeWithTag("core.workspace.name").performScrollTo().performTextInput("Fresh")
        compose.onNodeWithTag("core.create").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("create" to "Fresh"),commands) }
    }
    @Test fun reviewedSetupRequiresTapAndPassesExactApprovalDigest() = runBlocking {
        val secret=ByteArray(32){1}
        val npub=NostrKeys.npub(NostrKeys.publicKeyHex(secret))!!
        val boundary=WorkspaceBoundary("https://core.example",npub,npub,"00000000-0000-4000-8000-000000000001")
        val manifest="""{"version":1,"app_slug":"ambulando","tables":{},"verbs":{}}"""
        val hash=AppSchemaManifestDigest.of(manifest)
        val transport=object : HttpTransport { override suspend fun send(request: HttpRequest) = HttpResponse(200,jsonObjectOf(
            "workspace_id" to boundary.workspaceId,"app_npub" to boundary.appNpub,
            "manifest" to TowerJson.parseToJsonElement(manifest),"manifest_sha256" to hash,
            "expected_version" to 0,"expected_sha256" to null,
            "changes" to listOf(mapOf("table" to "messages","created" to true)),"added_verbs" to emptyMap<String,String>()
        ).toString().toByteArray()) }
        val review=AppSchemaInstallationApi(TowerClient(TowerOrigin(boundary.origin),transport,EventSigner { NostrKeys.sign(it,secret) }),boundary,{boundary}).preview(manifest,hash)
        val commands=mutableListOf<Pair<String,String>>()
        compose.setContent { AmbulandoTheme { CoreConnectionPanelContent(state.copy(review=review,phase=AppSchemaInstallationPhase.REVIEW),app,{}) { a,v->commands+=a to v } } }
        compose.runOnIdle { assertTrue(commands.isEmpty()) }
        compose.onNodeWithTag("core.changes").performScrollTo().assertTextContains("Chat messages", substring = true)
        compose.onNodeWithText("Set up Ambulando in My workspace").assertExists()
        compose.onNodeWithTag("core.open").assertDoesNotExist()
        compose.onNodeWithTag("core.approve").performScrollTo().assertTextContains("Set up and open")
        compose.onNodeWithTag("core.approve").performClick()
        compose.runOnIdle { assertEquals(listOf("setupAndOpen" to review.approvalSha256),commands) }
    }

}
