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
    private val app = CoreAppPackage("app-identity", 1, "{}", "a".repeat(64), emptyMap())
    private val workspace = CoreBackendWorkspace("workspace-id", "service-identity", "namespace-identity", "signer-identity", "My workspace", "")
    private val state = CoreConnectionUiState(CoreBackendBoundary("https://core.example", "signer-identity"), "service-identity", listOf(workspace), workspace)

    @Test fun renderingRequiresExplicitPreviewAndDoesNotApproveOrOpen() {
        val commands=mutableListOf<Pair<String,String>>()
        compose.setContent { AmbulandoTheme { CoreConnectionPanelContent(state,app,{}) { a,v->commands += a to v } } }
        compose.runOnIdle { assertTrue(commands.isEmpty()) }
        compose.onNodeWithTag("core.approve").assertDoesNotExist()
        compose.onNodeWithTag("core.open").assertDoesNotExist()
        compose.onNodeWithTag("core.preview").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("preview" to ""),commands) }
    }
    @Test fun primarySetupHidesTechnicalIdentitiesAndNonownersSeeOwnerNeededStatus() {
        val commands=mutableListOf<String>()
        compose.setContent { AmbulandoTheme { CoreConnectionPanelContent(state.copy(selected=workspace.copy(ownerNpub="another-owner")),app,{}) { a,_->commands+=a } } }
        compose.onNodeWithText("The workspace owner needs to install or update Ambulando before you can open this workspace.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("core.preview").assertDoesNotExist()
        compose.onNodeWithText("Signed-in identity:",substring=true).assertDoesNotExist()
        compose.onNodeWithText("Technical details").performScrollTo().performClick()
        compose.onNodeWithText("Signed-in identity:",substring=true).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertTrue(commands.isEmpty()) }
    }

    @Test fun installedSchemaDoesNotEnableUnsupportedRuntime() {
        val commands=mutableListOf<String>()
        compose.setContent { AmbulandoTheme { CoreConnectionPanelContent(state.copy(installed=true),app,{}) { a,_->commands += a } } }
        compose.onNodeWithTag("core.installed").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("core.open").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { assertTrue(commands.isEmpty()) }
    }
    @Test fun visibleReviewRequiresTapAndPassesExactApprovalDigest() = runBlocking {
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
        compose.onNodeWithTag("core.changes").performScrollTo().assertTextContains("messages", substring = true)
        compose.onNodeWithTag("core.approve").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("approve" to review.approvalSha256),commands) }
    }

}
