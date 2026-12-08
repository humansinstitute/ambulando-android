package studio.otherstuff.ambulando.app.integration

import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.*

/** Actual native rendering and local capture while the synthetic backend is offline; no live account. */
@RunWith(AndroidJUnit4::class)
class PersonalInboxOfflineTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun offlineCaptureRemainsVisibleThroughForegroundRetry() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(context, MainActivity::class.java).putExtra(AppEnvironment.SAMPLE_EXTRA, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<MainActivity>(intent).use {
            val app = context.applicationContext as AmbulandoApplication
            compose.waitUntil(30_000) { app.activeModel?.active?.validated == true }
            val model = app.activeModel!!
            compose.onNodeWithTag("sidebar.open").performClick()
            compose.onNodeWithTag("sidebar.inbox").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("inbox.fab.capture").fetchSemanticsNodes().isNotEmpty() }
            model.sampleTower!!.offline = true
            val body = "Offline thought ${System.nanoTime()}"
            compose.onNodeWithTag("inbox.fab.capture").performClick()
            compose.onNodeWithTag("inbox.capture.input").performTextInput(body)
            compose.onNodeWithTag("inbox.capture.submit").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(body).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(body).assertIsDisplayed()
            compose.onNodeWithText("Your Inbox is clear").assertDoesNotExist()
            compose.runOnIdle { model.foreground(false) }
            compose.waitUntil(10_000) { !model.foreground }
            compose.runOnIdle { model.foreground(true) }
            compose.waitUntil(10_000) { model.foreground }
            compose.onNodeWithText(body).assertIsDisplayed()
            compose.onNodeWithTag("inbox.refresh").performClick()
            compose.onNodeWithText(body).assertIsDisplayed()
            model.sampleTower!!.offline = false
        }
    }
}
