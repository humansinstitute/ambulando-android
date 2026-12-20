package studio.otherstuff.ambulando.app.integration

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule

internal fun ComposeTestRule.chooseApp(id: String, tag: String) {
    waitUntil(30000) { onAllNodesWithTag("apps.add").fetchSemanticsNodes().isNotEmpty() }
    if (onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()) return
    onNodeWithTag("apps.add").performScrollTo().performClick()
    waitUntil(20000) { onAllNodesWithTag("add.$id").fetchSemanticsNodes().isNotEmpty() }
    onNodeWithTag("add.$id").performScrollTo().performClick()
    onNodeWithText("Add to library").performClick()
    waitUntil(20000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    onNodeWithTag(tag).performScrollTo()
}

internal fun ComposeTestRule.removeListing(id: String) {
    onNodeWithTag("options.$id").performScrollTo().performClick()
    onNodeWithText("Remove from library").performScrollTo().performClick()
    onNodeWithText("Remove").performClick()
    waitUntil(15000) { onAllNodesWithTag("options.$id").fetchSemanticsNodes().isEmpty() }
}
