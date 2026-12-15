package studio.otherstuff.ambulando.app

import androidx.compose.runtime.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.management.WorkspaceMembership

@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalTestApi::class)
class IdentitySearchTest {
    @get:Rule val compose = createComposeRule()
    @Test fun typingDoesNotSelectAndKeyboardCanDisambiguateLateAlex() {
        var selected: String? = null
        val choices = List(550) { PickOption("$it", "Actor $it") } + listOf(
            PickOption("person", "Alex", "Person"), PickOption("bot", "Alex", "Agent"), PickOption("bot", "Alex", "Agent"))
        compose.setContent { AmbulandoTheme { IdentitySearch("Search members", choices, {}) { selected = it } } }
        val input = compose.onNodeWithTag("admin.pick.search")
        input.performTextInput("aLeX")
        compose.onNodeWithText("2 results").assertExists()
        assertNull(selected)
        input.performKeyInput { pressKey(Key.DirectionDown); pressKey(Key.Enter) }
        compose.runOnIdle { assertEquals("bot", selected) }
    }

    @Test fun changedEvidenceRequiresAnotherConfirmation() {
        var calls = 0
        var saves = 0
        compose.setContent {
            AmbulandoTheme {
                ReviewAccess("Add member", "Alex", "review", {
                    calls++
                    AccessEvidence(emptyList(), emptyMap(), listOf(if (calls == 1) "First" else "Changed"), WorkspaceMembership())
                }, {}) { saves++ }
            }
        }
        val confirm = compose.onNodeWithTag("review.confirm")
        confirm.performClick()
        compose.onNodeWithText("Changed").assertExists()
        assertEquals(0, saves)
        confirm.performClick()
        compose.runOnIdle { assertEquals(3, calls); assertEquals(1, saves) }
    }
}
