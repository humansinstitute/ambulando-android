package studio.otherstuff.ambulando.app

import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.agentcontrol.AgentControlState
import studio.otherstuff.ambulando.core.agentcontrol.AgentControlUiState
import studio.otherstuff.ambulando.core.agentcontrol.AgentDesiredState
import studio.otherstuff.ambulando.core.agentcontrol.AgentReportedState
import studio.otherstuff.ambulando.core.agentcontrol.AgentWorkspaceEnrollment
import studio.otherstuff.ambulando.core.agentcontrol.CachedDelegate
import studio.otherstuff.ambulando.core.agentcontrol.ControlPlaneView
import studio.otherstuff.ambulando.core.agentcontrol.DecryptedAgent
import studio.otherstuff.ambulando.core.agentcontrol.DecryptedDevice
import studio.otherstuff.ambulando.core.agentcontrol.DeviceCapabilities
import studio.otherstuff.ambulando.core.agentcontrol.DeviceMetadata
import studio.otherstuff.ambulando.core.agentcontrol.HostFolder
import studio.otherstuff.ambulando.core.nostr.NostrKeys

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentControlUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val ownerNpub = NostrKeys.npub(NostrKeys.publicKeyHex(ByteArray(32) { (0x11 + it).toByte() }))!!
    private val deviceNpub = NostrKeys.npub(NostrKeys.publicKeyHex(ByteArray(32) { (0x31 + it).toByte() }))!!
    private val cosNpub = NostrKeys.npub(NostrKeys.publicKeyHex(ByteArray(32) { (0x71 + it).toByte() }))!!

    @Test
    fun legacyNoticeRequiresAnUnadoptedAccountIdentity() {
        val sample = sampleView()
        val view = sample.copy(agents = listOf(sample.agents.first().copy(agentNpub = cosNpub)))
        val cached = AgentControlUiState.Unavailable("offline", view)
        val adopted = NostrKeys.publicKeyHex(cosNpub)!!
        val old = NostrKeys.publicKeyHex(deviceNpub)!!
        fun visible(vararg keys: String) = needsLegacyNotice(cached, view.origin, ownerNpub, keys.toList())
        assertTrue(!visible())
        assertTrue(!visible(adopted))
        assertTrue(visible(old))
        assertTrue(visible(old, adopted))
        assertTrue(needsLegacyNotice(cached, "other", ownerNpub, listOf(adopted)))
        assertTrue(needsLegacyNotice(cached, view.origin, deviceNpub, listOf(adopted)))
        assertTrue(needsLegacyNotice(null, view.origin, ownerNpub, listOf(adopted)))
    }

    @Test
    fun removedAgentsAndRevokedDevicesKeepLegacyNoticeVisible() {
        val view = sampleView()
        val agent = view.agents.first().copy(agentNpub = cosNpub)
        val keys = listOf(NostrKeys.publicKeyHex(cosNpub)!!)
        fun visible(snapshot: ControlPlaneView) = needsLegacyNotice(
            AgentControlUiState.Unavailable("offline", snapshot), view.origin, ownerNpub, keys,
        )
        val active = view.copy(agents = listOf(agent))
        assertTrue(!visible(active))
        assertTrue(visible(active.copy(agents = listOf(agent.copy(state = AgentControlState.REMOVED.wire)))))
        assertTrue(visible(active.copy(devices = view.devices.map { it.copy(revokedAt = "2026-12-31T05:00:00Z") })))
        assertTrue(visible(active.copy(devices = emptyList())))
    }

    private fun sampleView(): ControlPlaneView {
        val device = DecryptedDevice(
            deviceNpub = deviceNpub,
            metaRev = 1L,
            metadata = DeviceMetadata(
                name = "Test host",
                platform = "macos",
                hostVersion = "2.0.0",
                capabilities = DeviceCapabilities(
                    clis = listOf("antigravity", "claude"),
                    providers = listOf("byo_cli_sdk"),
                    models = listOf("gemini-4-neon-high"),
                ),
                online = true,
                seenAt = "2026-12-31T04:00:00Z",
            ),
        )
        val activeAgent = DecryptedAgent(
            agentId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
            deviceNpub = deviceNpub,
            state = AgentControlState.ACTIVE.wire,
            desiredRev = 2L,
            desiredSignerNpub = ownerNpub,
            desiredSigId = "a".repeat(64),
            desired = AgentDesiredState(
                agentId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
                name = "Grug",
                cliKind = "antigravity",
                modelId = "gemini-4-neon-high",
                workspaces = listOf(AgentWorkspaceEnrollment("https://nstack.example", "11111111-2222-4333-8444-555555555555")),
            ),
            reportedRev = 1L,
            reported = AgentReportedState(
                agentId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
                appliedDesiredRev = 2L,
                connectionState = "connected",
                activeModelId = "gemini-4-neon-high",
            ),
        )
        val pendingAgent = DecryptedAgent(
            agentId = "bbbbbbbb-cccc-4ddd-8eee-ffffffffffff",
            deviceNpub = deviceNpub,
            state = AgentControlState.PENDING_OWNER_APPROVAL.wire,
            desiredRev = 1L,
            desiredSignerNpub = cosNpub,
            desiredSigId = "b".repeat(64),
            originSigId = "c".repeat(64),
            resealedByNpub = ownerNpub,
            desired = AgentDesiredState(
                agentId = "bbbbbbbb-cccc-4ddd-8eee-ffffffffffff",
                name = "Researcher",
                instructions = "Review every message",
                workspaces = listOf(AgentWorkspaceEnrollment("https://example.org",
                    "bbbbbbbb-cccc-4ddd-8eee-ffffffffffff", listOf(ownerNpub), true, emptyList())),
                cliKind = "claude",
                modelId = "claude-sonnet",
                internetMode = "always",
                hostFolders = listOf(HostFolder("/srv/example/notes", "read_write")),
            ),
            reportedRev = 1L,
            reported = AgentReportedState(
                agentId = "bbbbbbbb-cccc-4ddd-8eee-ffffffffffff",
                pendingDesiredRev = 1L,
                pendingReason = "owner_approval_required_create",
                connectionState = "pending_owner_approval",
            ),
        )
        return ControlPlaneView(
            origin = "https://nstack.example",
            ownerNpub = ownerNpub,
            signerNpub = ownerNpub,
            initialized = true,
            currentEpoch = 2L,
            policyRev = 3L,
            delegates = listOf(
                CachedDelegate(cosNpub, listOf("read", "configure", "create_agent"), listOf("*"), false, null),
            ),
            devices = listOf(device),
            agents = listOf(activeAgent, pendingAgent),
            cursor = 10L,
            updatedAtEpochMs = 1_798_689_600_000L,
        )
    }

    @Test
    fun readyControlPlaneRendersGroupedDevicesPendingApprovalDiffAndOneTapActions() {
        var approvedId: String? = null
        var rejectedId: String? = null
        var managedClicked = false
        var createdOnDevice: String? = null
        val view = sampleView()

        rule.setContent {
            AmbulandoTheme {
                LazyColumn(Modifier.testTag("acp.list")) {
                    agentControlSection(
                        state = AgentControlUiState.Ready(view, refreshing = false, streamConnected = true),
                        onInit = {},
                        onRefresh = {},
                        onManageDevicesDelegates = { managedClicked = true },
                        onCreateAgent = { createdOnDevice = it.deviceNpub },
                        onEditAgent = {},
                        onApproveAgent = { approvedId = it.agentId },
                        onRejectAgent = { rejectedId = it.agentId },
                    )
                }
            }
        }

        rule.onNodeWithText("Pending owner approvals (1)").assertIsDisplayed()
        listOf("Review every message", "https://example.org", "allowed_apps", "allow_unmentioned_dm",
            "Proposed by $cosNpub", "Original proposal " + "c".repeat(64)).forEach {
            rule.onNodeWithText(it, substring = true).assertExists()
        }
        rule.onNodeWithText("trusted_authors", substring = true).assert(
            hasText(ownerNpub, substring = true)
        )
        rule.onNodeWithText("Rejection disabled", substring = true).assertExists()
        rule.onNodeWithTag("acp.reject.bbbbbbbb-cccc-4ddd-8eee-ffffffffffff").assertIsNotEnabled()
        assertEquals(null, rejectedId)

        rule.onNodeWithTag("acp.approve.bbbbbbbb-cccc-4ddd-8eee-ffffffffffff").performScrollTo().assertIsDisplayed().performClick()
        assertEquals("bbbbbbbb-cccc-4ddd-8eee-ffffffffffff", approvedId)

        rule.onNodeWithTag("acp.list").performScrollToNode(hasTestTag("acp.manage"))
        rule.onNodeWithTag("acp.manage").performClick()
        assertTrue(managedClicked)

        rule.onNodeWithTag("acp.list").performScrollToNode(hasText("Test host"))
        rule.onNodeWithText("Test host").assertIsDisplayed()
        rule.onNodeWithTag("acp.create.$deviceNpub").performClick()
        assertEquals(deviceNpub, createdOnDevice)

        rule.onNodeWithTag("acp.list").performScrollToNode(hasText("Grug"))
        rule.onNodeWithText("Grug").assertIsDisplayed()
    }

    @Test
    fun pendingMembershipShowsBlockedStateInsteadOfConnected() {
        val source = sampleView()
        val agent = source.agents.single { it.state == "active" }
        val status = "Membership blocked · check removal or changed request"
        val view = source.copy(agents = listOf(agent.copy(membershipStatus = status)))
        rule.setContent {
            AmbulandoTheme {
                LazyColumn(Modifier.testTag("acp.list")) {
                    agentControlSection(
                        state = AgentControlUiState.Ready(view, refreshing = false),
                        onInit = {}, onRefresh = {}, onManageDevicesDelegates = {},
                        onCreateAgent = {}, onEditAgent = {}, onApproveAgent = {}, onRejectAgent = {},
                    )
                }
            }
        }
        rule.onNodeWithTag("acp.list").performScrollToNode(hasText(status, substring = true))
        rule.onNodeWithText(status, substring = true).assertIsDisplayed()
        rule.onNodeWithText("Connected", substring = true).assertDoesNotExist()
    }

    @Test
    fun uninitializedStateOffersEnableButton() {
        var initClicked = false
        rule.setContent {
            AmbulandoTheme {
                LazyColumn {
                    agentControlSection(
                        state = AgentControlUiState.Uninitialized(ownerNpub),
                        onInit = { initClicked = true },
                        onRefresh = {},
                        onManageDevicesDelegates = {},
                        onCreateAgent = {},
                        onEditAgent = {},
                        onApproveAgent = {},
                        onRejectAgent = {},
                    )
                }
            }
        }

        rule.onNodeWithTag("acp.init").assertIsDisplayed().performClick()
        assertTrue(initClicked)
    }

    @Test
    fun removingAuthorIsScopedToOriginAndWorkspace() {
        val first = sampleView().agents.first().desired.workspaces.single().copy(trustedAuthors = listOf(ownerNpub))
        val other = first.copy(origin = "https://other.example")
        val form = AgentControlForm(workspaces = listOf(first, other)).removeAuthor(first, ownerNpub)
        assertEquals(emptyList<String>(), form.workspaces.first().trustedAuthors)
        assertEquals(other, form.workspaces.last())
    }

    @Test
    fun formValidatesSecretsAndPathsBeforeSealing() {
        val valid = AgentControlForm(
            deviceNpub = deviceNpub,
            name = "Grug",
            instructions = "Audit carefully",
            workingFolder = "/srv/example/.ambulando/grug",
            hostFolders = listOf(HostFolder("/srv/example/code", "read_only")),
        )
        assertNull(valid.validationProblem())
        val view = sampleView()
        val agent = view.agents.first()
        val avatar = "https://example.org/avatar.png"
        assertEquals(avatar, AgentControlForm.of(agent.copy(desired = agent.desired.copy(avatarUrl = avatar))).toDesiredState().avatarUrl)
        val result = AgentControlUiState.Ready(view).filteredBy("research") as AgentControlUiState.Ready
        assertEquals("Researcher", result.view.agents.single().desired.name)
        assertEquals(false, result.view.agents.single().copy(desiredRev = 2).canReject)

        val leaked = valid.copy(instructions = "Use key sk-1234567890abcdef123456")
        assertNotNull(leaked.validationProblem())

        val badPath = valid.copy(workingFolder = "relative/../bad")
        assertNotNull(badPath.validationProblem())
    }
}
