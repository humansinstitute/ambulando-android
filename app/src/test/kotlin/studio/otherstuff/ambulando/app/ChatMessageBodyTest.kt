package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.robolectric.RobolectricTestRunner
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.ui.rich.ChatMessageBody
import studio.otherstuff.ambulando.app.ui.rich.RichActions
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme

@RunWith(RobolectricTestRunner::class)
class ChatMessageBodyTest {
    @get:Rule val compose = createComposeRule()

    @Test fun expandsAndCollapsesExistingMarkdown() {
        val body = "# Report\n\n" + "A paragraph.\n\n".repeat(45) + "**Final finding**"
        compose.setContent {
            AmbulandoTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ChatMessageBody("report", body, RichActions())
                }
            }
        }
        compose.onNodeWithText("Copy Markdown").assertExists()
        compose.onNodeWithText("See more…").performScrollTo().performClick()
        compose.onNodeWithText("Final finding").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("See less").performScrollTo().performClick()
        compose.onNodeWithText("See more…").performScrollTo().assertIsDisplayed()
    }
}
