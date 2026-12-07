package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.*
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

@RunWith(RobolectricTestRunner::class)
class AppsCardsTest {
    @get:Rule val compose = createComposeRule()
    private fun cards(width: Int, open: (String) -> Unit = {}) {
        compose.setContent { AmbulandoTheme { Box(Modifier.width(width.dp)) { AppsGrid {
            AppsCard("Web app", "Browser launch", "Web app", "web", onOpen = { open("browser") })
            AppsCard("Native app", "Direct launch", "Napplet", "native", onOpen = { open("native") })
            AppsCard("Unavailable app", null, "Unavailable", "disabled", enabled = false, onOpen = { open("forbidden") })
        } } } }
    }
    @Test @Config(qualifiers = "w360dp-h900dp") fun narrowCardsWrapAndKeepLaunchActions() {
        val opens = mutableListOf<String>(); cards(328) { opens += it }
        val a = compose.onNodeWithTag("web").fetchSemanticsNode().boundsInRoot
        val b = compose.onNodeWithTag("native").fetchSemanticsNode().boundsInRoot
        assertEquals(a.left, b.left, 1f); assertTrue(b.top >= a.bottom)
        compose.onNodeWithTag("web").performClick(); compose.onNodeWithTag("native").performClick()
        compose.onNodeWithTag("disabled").assertIsNotEnabled().performClick()
        assertEquals(listOf("browser", "native"), opens)
    }
    @Test @Config(qualifiers = "w1000dp-h900dp") fun wideCardsShareARowAndReadableWidth() {
        cards(960)
        val a = compose.onNodeWithTag("web").fetchSemanticsNode().boundsInRoot
        val b = compose.onNodeWithTag("native").fetchSemanticsNode().boundsInRoot
        assertEquals(a.top, b.top, 1f); assertTrue(b.left > a.right)
        assertEquals(312f, a.width / compose.density.density, 1f)
    }
}
