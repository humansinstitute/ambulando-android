package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.app.ui.theme.AppearancePreference
import studio.otherstuff.ambulando.app.ui.work.*

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w1000dp-h720dp")
class ChannelToolbarTest {
    @get:Rule val compose = createComposeRule()

    @Test fun resizePreservesQuerySelectionAndActionWithAccessibleTargets() {
        var width by mutableStateOf(320.dp)
        var query by mutableStateOf("")
        var view by mutableStateOf("List")
        var clicks = 0
        compose.setContent {
            AmbulandoTheme(AppearancePreference.LIGHT) {
                Box(Modifier.width(width)) {
                    ChannelToolbar(query, { query = it }, "Search tasks", "search",
                        action = { ChannelAction("New task", "action") { clicks++ } }) {
                        ListMenuButton("Sort", listOf("date" to "Updated"), "date", {}, "sort")
                        ChannelSegments(listOf("List", "Board"), view, { it }, { it }) { view = it }
                    }
                }
            }
        }
        fun bounds(tag: String) = compose.onNodeWithTag(tag).assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()
        assertTrue(bounds("sort").top >= bounds("action").bottom)
        assertEquals(width - 16.dp, bounds("action").right)
        bounds("List")
        bounds("Board")
        compose.onNodeWithTag("search").performTextInput("release")
        compose.onNodeWithTag("Board").performClick()
        compose.runOnIdle { width = 960.dp }
        assertEquals(bounds("search").top, bounds("sort").top)
        assertEquals(width - 16.dp, bounds("action").right)
        compose.onNodeWithTag("Board").assertIsSelected()
        compose.onNodeWithTag("search").assertTextContains("release")
        compose.onNodeWithTag("action").performClick()
        compose.runOnIdle { assertEquals(1, clicks) }
    }
}
