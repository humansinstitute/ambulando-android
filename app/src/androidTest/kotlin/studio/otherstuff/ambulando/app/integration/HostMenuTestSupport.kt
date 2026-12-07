package studio.otherstuff.ambulando.app.integration

import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick

/*
 * Hosts keep one top row; every secondary action lives in its overflow menu, tagged "<prefix>.menu" with items "<prefix>.<item>".
 * Opening the menu is part of reaching an action, so tests go through these helpers instead of finding the item directly.
 */

/** Opens the host's menu and returns the item; clicking it closes the menu. */
internal fun ComposeTestRule.menuItem(prefix: String, item: String): SemanticsNodeInteraction {
    onNodeWithTag("$prefix.menu").performClick()
    return onNodeWithTag("$prefix.$item")
}

/** Opens the menu, asserts the item is present but disabled, and closes the menu again. */
internal fun ComposeTestRule.assertMenuItemDisabled(prefix: String, item: String) {
    menuItem(prefix, item).assertIsNotEnabled()
    androidx.test.espresso.Espresso.pressBack()
}

/** Opens the menu, asserts the item is not offered, and closes the menu again. */
internal fun ComposeTestRule.assertMenuItemAbsent(prefix: String, item: String) {
    onNodeWithTag("$prefix.menu").performClick()
    onAllNodesWithTag("$prefix.$item").assertCountEquals(0)
    androidx.test.espresso.Espresso.pressBack()
}

/** Polls with the menu open until the item is enabled, then clicks it. */
internal fun ComposeTestRule.clickMenuItemWhenEnabled(prefix: String, item: String, timeoutMillis: Long = 10_000) {
    waitUntil(timeoutMillis) {
        onNodeWithTag("$prefix.menu").performClick()
        val ready = onAllNodes(hasTestTag("$prefix.$item") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        if (!ready) androidx.test.espresso.Espresso.pressBack()
        ready
    }
    onNodeWithTag("$prefix.$item").performClick()
}
