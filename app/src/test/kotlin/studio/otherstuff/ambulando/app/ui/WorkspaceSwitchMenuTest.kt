package studio.otherstuff.ambulando.app.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import studio.otherstuff.ambulando.app.ui.shell.*
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.context.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceColour

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp")
class WorkspaceSwitchMenuTest {
    @get:Rule val compose = createComposeRule()
    private val events = mutableListOf<String>()
    private fun workspace(id: String, active: Boolean, removed: Boolean = false) = SidebarWorkspace(
        id, "Studio", "$id.example", WorkspaceColour.BLUE, false, active, removed,
        emptyList(), emptySet(), emptySet(), emptyMap(), true,
    )
    private fun show() {
        val state = SidebarState("Studio", "same-server-id", emptyList(), true, emptyList(), emptySet(), emptySet(),
            WorkContext.HOME, emptyMap(), emptySet(), NavigationLoadState.Ready(null), false,
            stacked = listOf(workspace("boundary-a", true), workspace("boundary-b", false), workspace("boundary-lost", false, true)),
            boundaryId = "boundary-a")
        compose.setContent { AmbulandoTheme { SidebarContent(state, object : SidebarActions {
            override fun chooseHome() {}
            override fun chooseScope(scopeId: String) {}
            override fun chooseChannel(scopeId: String, channelId: String) {}
            override fun toggleCollapsed(scopeId: String) {}
            override fun newChannel(scope: NavScope) {}
            override fun channelSettings(channel: NavChannel) {}
            override fun manageScopes() {}
            override fun selectWorkspace(workspaceId: String) { events += "legacy:$workspaceId" }
            override fun retry() {}
            override fun close() { events += "close" }
            override fun chooseWorkspaces() { events += "choose" }
            override fun openIn(id: String, scopeId: String?, channelId: String?) { events += "open:$id:$scopeId:$channelId" }
            override fun manageWorkspace(id: String) { events += "manage:$id" }
        }) } }
    }

    @Test fun footerListsEnabledNamesMarksCurrentAndSwitchesByFullBoundary() {
        show()
        compose.onNodeWithTag("sidebar.workspace").performClick()
        compose.onNodeWithTag("workspace.switch.boundary-a").assertIsSelected()
        compose.onNodeWithTag("workspace.switch.boundary-b").assertIsNotSelected()
        compose.onNodeWithTag("workspace.switch.boundary-lost").assertIsNotEnabled()
        compose.onNodeWithText("boundary-b.example").assertIsDisplayed()
        compose.onNodeWithTag("workspace.switch.boundary-b").performClick()
        assertEquals(listOf("open:boundary-b:null:null", "close"), events)
        compose.onNodeWithTag("workspace.switch.boundary-a").assertDoesNotExist()
    }

    @Test fun configurationAndManagementRemainBelowWorkspaceList() {
        show()
        compose.onNodeWithTag("sidebar.workspace").performClick()
        val last = compose.onNodeWithTag("workspace.switch.boundary-lost").fetchSemanticsNode().boundsInRoot
        val choose = compose.onNodeWithTag("workspace.switch.choose").fetchSemanticsNode().boundsInRoot
        assertTrue(choose.top >= last.bottom)
        compose.onNodeWithTag("workspace.switch.choose").performClick()
        assertEquals(listOf("choose"), events)
        compose.onNodeWithTag("sidebar.workspace").performClick()
        compose.onNodeWithTag("workspace.switch.manage").performClick()
        assertEquals(listOf("choose", "manage:boundary-a"), events)
    }

    @Test fun emptyLoadingMissingAndFailedNavigationRemainDistinct() {
        val state = androidx.compose.runtime.mutableStateOf<NavigationLoadState>(NavigationLoadState.Loading)
        compose.setContent { AmbulandoTheme { NavigationStatus(state.value, false, false) {} } }
        compose.onNodeWithTag("sidebar.state.loading").assertIsDisplayed()
        compose.runOnIdle { state.value = NavigationLoadState.Empty }
        compose.onNodeWithText("No scopes are shared with you in this workspace yet.").assertIsDisplayed()
        compose.runOnIdle { state.value = NavigationLoadState.NoWorkspaces }
        compose.onNodeWithText("This identity isn't a member of any workspace on this Tower yet.").assertIsDisplayed()
        compose.runOnIdle { state.value = NavigationLoadState.Failed("Offline") }
        compose.onNodeWithTag("sidebar.state.error").assertIsDisplayed()
        compose.onNodeWithTag("sidebar.state.empty").assertDoesNotExist()
    }
}
