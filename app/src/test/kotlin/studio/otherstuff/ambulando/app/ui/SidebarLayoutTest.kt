package studio.otherstuff.ambulando.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import studio.otherstuff.ambulando.app.ui.shell.*
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.context.*

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp")
class SidebarLayoutTest {
    @get:Rule val compose = createComposeRule()
    private val scopes = (0 until 25).map { n -> SidebarGroup(NavScope("s$n", "Scope $n"), listOf(NavChannel("c$n", "s$n", "Channel $n")), false) }
    private val dms = SidebarGroup(NavScope("d", "DMs", "dm"), (0 until 30).map { NavChannel("dm$it", "d", "Person $it", "dm") }, true)
    private lateinit var inputMode: androidx.compose.ui.input.InputModeManager
    private val events = mutableListOf<String>()
    private val state = mutableStateOf(SidebarState("Studio", "w", listOf("w" to "Studio"), true,
        scopes + dms, setOf("c1", "dm0"), scopes.map { it.id }.toSet(), WorkContext.HOME, emptyMap(), emptySet(), NavigationLoadState.Ready(null), false,
        chiefOfStaffLabel = "Rick", boundaryId = "account:workspace1", conversationActivity = mapOf("dm0" to 1_000L), now = { 2_000L }))
    private val actions = object : SidebarActions {
        override fun chooseHome() {}
        override fun destination(workspaceId: String?, name: String) { events += "destination:$workspaceId:$name" }
        override fun chooseScope(scopeId: String) { events += "scope:$scopeId" }
        override fun chooseChannel(scopeId: String, channelId: String) { events += "channel:$scopeId:$channelId" }
        override fun toggleCollapsed(scopeId: String) {
            val s = state.value
            state.value = s.copy(collapsed = SidebarNavigation.collapsedScopes(s.groups, scopeId.takeIf { it in s.collapsed }))
        }
        override fun openChiefOfStaffDm() { events += "chief" }
        override fun openNoteToSelf() { events += "self" }
        override fun openChiefOfStaffTopics() { events += "topics" }
        override fun newChannel(scope: NavScope) {}
        override fun channelSettings(channel: NavChannel) {}
        override fun manageScopes() {}
        override fun selectWorkspace(workspaceId: String) {}
        override fun retry() {}
        override fun close() {}
    }
    private fun show(height: Int = 760, fontScale: Float = 1f) = compose.setContent {
        val density = LocalDensity.current
        inputMode = androidx.compose.ui.platform.LocalInputModeManager.current
        CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
            AmbulandoTheme { Box(Modifier.width(320.dp).height(height.dp)) { SidebarContent(state.value, actions) } }
        }
    }
    private fun scrollTo(tag: String) = compose.onNodeWithTag("sidebar.scroll").performScrollToNode(hasTestTag(tag))

    @Test fun scrollingLeavesEveryShortcutAndSoloFixedAndRoutesIndependentRows() {
        show()
        val before = compose.onNodeWithTag("sidebar.fixed").fetchSemanticsNode().boundsInRoot
        scrollTo("sidebar.dmDirectory")
        compose.onNodeWithTag("sidebar.dmDirectory").performClick()
        scrollTo("sidebar.dm.Person 29")
        assertEquals(before, compose.onNodeWithTag("sidebar.fixed").fetchSemanticsNode().boundsInRoot)
        for (tag in listOf("home", "goals", "reminders", "loops", "apps", "chiefOfStaff.dm", "noteToSelf", "chiefOfStaff.topics")) compose.onNodeWithTag("sidebar.$tag").assertIsDisplayed()
        compose.onNodeWithTag("sidebar.chiefOfStaff.dm").performClick()
        compose.onNodeWithTag("sidebar.noteToSelf").performClick()
        compose.onNodeWithTag("sidebar.chiefOfStaff.topics").performClick()
        assertEquals(listOf("chief", "self", "topics"), events)
    }
    @Test fun soloUnreadDotAndAccessibilityFollowLocalStateAndBoundary() {
        show(height = 620, fontScale = 1.3f)
        compose.onNodeWithTag("sidebar.chiefOfStaff.dm.unread", useUnmergedTree = true).assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(chiefOfStaffUnread = true) }
        compose.onNodeWithContentDescription("Open Rick’s Deck, unread").assertIsDisplayed()
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithText("Rick", useUnmergedTree = true).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(androidx.compose.ui.text.font.FontWeight.Bold, layouts.single().layoutInput.style.fontWeight)
        compose.onNodeWithTag("sidebar.chiefOfStaff.dm.unread", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("sidebar.chiefOfStaff.dm").performClick()
        assertEquals(listOf("chief"), events)
        compose.runOnIdle { state.value = state.value.copy(chiefOfStaffUnread = false) }
        layouts.clear()
        compose.onNodeWithText("Rick", useUnmergedTree = true).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(androidx.compose.ui.text.font.FontWeight.Normal, layouts.single().layoutInput.style.fontWeight)
        compose.onNodeWithTag("sidebar.chiefOfStaff.dm.unread", useUnmergedTree = true).assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(boundaryId = "other-account:workspace1", chiefOfStaffLabel = "Other agent") }
        compose.onNodeWithContentDescription("Open Other agent’s Deck").assertIsDisplayed()
        compose.onNodeWithTag("sidebar.chiefOfStaff.dm.unread", useUnmergedTree = true).assertDoesNotExist()
    }
    @Test fun appsFollowsRoutinesAndPrecedesSoloWithoutChangingAgentActions() {
        show()
        val loops = compose.onNodeWithTag("sidebar.loops").fetchSemanticsNode().boundsInRoot
        val apps = compose.onNodeWithTag("sidebar.apps").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val solo = compose.onNodeWithTag("sidebar.chiefOfStaff.dm").fetchSemanticsNode().boundsInRoot
        assertTrue(apps.top >= loops.bottom)
        assertTrue(solo.top >= apps.bottom)
        compose.onNodeWithContentDescription("Apps in Studio").performClick()
        assertEquals(listOf("destination:account:workspace1:apps"), events)
    }
    @Config(qualifiers = "w360dp-h1200dp")
    @Test fun unreadDmUsesPeerLabelAndConversationRouteAboveScopesUntilReadOrWorkspaceChange() {
        state.value = state.value.copy(labels = mapOf("dm0" to "Rae"), context = WorkContext("d", "dm0"))
        show(height = 1150)
        val heading = compose.onNodeWithText("Unread & Active")
        val peer = compose.onNodeWithTag("sidebar.unread.Rae")
        val channel = compose.onNodeWithTag("sidebar.unread.Channel 1")
        val scopesHeading = compose.onNodeWithText("Scopes")
        assertTrue(heading.fetchSemanticsNode().boundsInRoot.bottom <= channel.fetchSemanticsNode().boundsInRoot.top)
        assertTrue(peer.fetchSemanticsNode().boundsInRoot.bottom <= scopesHeading.fetchSemanticsNode().boundsInRoot.top)
        peer.assertIsSelected().assertContentDescriptionEquals("Rae, unread").performClick()
        assertEquals(listOf("channel:d:dm0"), events)

        compose.runOnIdle { state.value = state.value.copy(groups = listOf(dms), unread = setOf("dm0")) }
        channel.assertDoesNotExist()
        peer.assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(unread = emptySet()) }
        heading.assertDoesNotExist()
        peer.assertDoesNotExist()
        compose.onNodeWithTag("sidebar.recent.Rae").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(unread = setOf("dm0")) }
        peer.assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(boundaryId = "account:workspace2", groups = scopes) }
        peer.assertDoesNotExist()
        heading.assertDoesNotExist()
        scopesHeading.assertIsDisplayed()
    }

    @Test fun accordionCanCloseAndNeverClosesDmDirectoryAndBoundaryResetsIt() {
        show()
        compose.onNodeWithTag("sidebar.channel.Channel 0").assertDoesNotExist()
        scrollTo("sidebar.dmDirectory"); compose.onNodeWithTag("sidebar.dmDirectory").performClick()
        scrollTo("sidebar.collapse.Scope 0"); compose.onNodeWithTag("sidebar.collapse.Scope 0").performClick()
        scrollTo("sidebar.channel.Channel 0"); compose.onNodeWithTag("sidebar.channel.Channel 0").assertIsDisplayed()
        scrollTo("sidebar.collapse.Scope 1"); compose.onNodeWithTag("sidebar.collapse.Scope 1").performClick()
        compose.onNodeWithTag("sidebar.channel.Channel 0").assertDoesNotExist()
        scrollTo("sidebar.channel.Channel 1"); compose.onNodeWithTag("sidebar.channel.Channel 1").assertIsDisplayed()
        scrollTo("sidebar.collapse.Scope 1"); compose.onNodeWithTag("sidebar.collapse.Scope 1").performClick()
        compose.onNodeWithTag("sidebar.channel.Channel 1").assertDoesNotExist()
        scrollTo("sidebar.dm.Person 29"); compose.onNodeWithTag("sidebar.dm.Person 29").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(boundaryId = "account:workspace2", groups = emptyList(), unread = emptySet(), conversationActivity = emptyMap(), chiefOfStaffLabel = null) }
        scrollTo("sidebar.dmDirectory")
        compose.onNodeWithContentDescription("Expand all direct messages").assertExists()
        compose.onNodeWithTag("sidebar.recent.Person 0").assertDoesNotExist()
        compose.onNodeWithTag("sidebar.chiefOfStaff.dm").assertIsNotEnabled()
    }
    @Test fun shortNarrowLargeTextRetainsFixedControlsAndScrollableDirectoryWith48dpTargets() {
        show(height = 480, fontScale = 2f)
        for (tag in listOf("home", "goals", "reminders", "loops", "apps", "chiefOfStaff.dm", "noteToSelf", "chiefOfStaff.topics")) {
            val node = compose.onNodeWithTag("sidebar.$tag").assertIsDisplayed().fetchSemanticsNode()
            assertTrue(node.boundsInRoot.height / compose.density.density >= 48f)
        }
        val scroll = compose.onNodeWithTag("sidebar.scroll").fetchSemanticsNode().boundsInRoot
        assertTrue("directory has a usable viewport: $scroll", scroll.height / compose.density.density >= 48f)
        scrollTo("sidebar.dmDirectory"); compose.onNodeWithTag("sidebar.dmDirectory").assertIsDisplayed()
    }
    @Test fun shortcutsSupportKeyboardActivationAndFullAccessibleLabels() {
        show()
        compose.runOnIdle { inputMode.requestInputMode(androidx.compose.ui.input.InputMode.Keyboard) }
        compose.waitForIdle()
        assertEquals(androidx.compose.ui.input.InputMode.Keyboard, inputMode.inputMode)
        compose.onNodeWithTag("sidebar.noteToSelf").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus) { check(it()) }
        compose.waitForIdle()
        compose.onNodeWithTag("sidebar.noteToSelf").assertIsFocused()
        compose.onNodeWithTag("sidebar.noteToSelf").performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Enter) }
        assertEquals(listOf("self"), events)
        compose.onNodeWithContentDescription("Routines in Studio").assertExists()
        compose.onNodeWithContentDescription("Open Rick’s Deck").assertExists()
    }
}
