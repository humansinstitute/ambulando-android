package studio.otherstuff.ambulando.app.ui.shell

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme

@RunWith(RobolectricTestRunner::class)
class HostTopBarTest {
    @get:Rule val compose = createComposeRule()

    @Test fun showsOnlyBackTitleStatusAndMenuUntilTheMenuIsOpened() {
        compose.setContent { AmbulandoTheme { Column {
            HostTopBar("Daily tracker", onBack = {}, backTag = "t.back", menuTag = "t.menu", status = "Unsaved",
                actions = listOf(HostMenuAction("Check for update", "t.update") {}, HostMenuAction("Forget approval", "t.forget") {}))
        } } }
        compose.onNodeWithTag("t.back").assertIsDisplayed()
        compose.onNodeWithText("Daily tracker").assertIsDisplayed()
        compose.onNodeWithText("Unsaved").assertIsDisplayed()
        compose.onNodeWithTag("t.menu").assertIsDisplayed()
        compose.onAllNodesWithTag("t.update").assertCountEquals(0)
        compose.onAllNodesWithTag("t.forget").assertCountEquals(0)
        compose.onAllNodesWithText("Check for update").assertCountEquals(0)
    }

    @Test fun menuHoldsEverySecondaryActionRunsOneAndCloses() {
        val ran = mutableListOf<String>()
        compose.setContent { AmbulandoTheme { HostTopBar("App", onBack = { ran += "back" }, backTag = "t.back", menuTag = "t.menu",
            actions = listOf(HostMenuAction("Check for update", "t.update") { ran += "update" }, HostMenuAction("Access and data", "t.access", enabled = false) { ran += "access" })) } }
        compose.onNodeWithTag("t.menu").performClick()
        compose.onNodeWithTag("t.update").assertIsEnabled()
        compose.onNodeWithTag("t.access").assertIsNotEnabled()
        compose.onNodeWithTag("t.update").performClick()
        compose.onAllNodesWithTag("t.update").assertCountEquals(0)
        compose.onNodeWithTag("t.back").performClick()
        assertEquals(listOf("update", "back"), ran)
    }

    @Test fun backCanBeDisabledWhileBusyAndMenuCanBeHidden() {
        compose.setContent { AmbulandoTheme { HostTopBar("Report", onBack = {}, backTag = "t.back", menuTag = "t.menu", backEnabled = false, showMenu = false, actions = emptyList()) } }
        compose.onNodeWithTag("t.back").assertIsNotEnabled()
        compose.onAllNodesWithTag("t.menu").assertCountEquals(0)
    }

    @Test fun standardRuntimeMenuListsEveryActionByName() {
        compose.setContent { AmbulandoTheme { HostTopBar("App", onBack = {}, backTag = "t.back", menuTag = "t.menu",
            actions = listOf("Update app", "Reload", "Access and data", "Forget approval").map { HostMenuAction(it, "t.$it") {} }) } }
        compose.onNodeWithTag("t.menu").performClick()
        listOf("Update app", "Reload", "Access and data", "Forget approval").forEach { compose.onNodeWithText(it).assertIsDisplayed() }
    }
}
