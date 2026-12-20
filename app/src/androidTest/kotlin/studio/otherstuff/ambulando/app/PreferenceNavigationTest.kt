package studio.otherstuff.ambulando.app

import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.core.sample.SampleIds

/** Runs only against the dedicated synthetic sample-data app. */
@RunWith(AndroidJUnit4::class)
class PreferenceNavigationTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun searchPreviewAndReturnToAgentList() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(context, MainActivity::class.java).putExtra(AppEnvironment.SAMPLE_EXTRA, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<MainActivity>(intent).use {
            val app = context.applicationContext as AmbulandoApplication
            compose.waitUntil(30_000) { app.activeModel?.workspace != null }
            val model = app.activeModel!!
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
            // Activation is asynchronous and lands on the workspace's start section; navigate only after it completes.
            compose.waitUntil(30_000) { model.workspace?.id == SampleIds.STUDIO && model.active?.validated == true && model.active?.workspace?.id == SampleIds.STUDIO }
            compose.runOnIdle { model.section = AppSection.AGENTS }
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("agents.row").fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithTag("agents.row").onFirst().performClick()
            compose.onNodeWithText("Overview").assertIsDisplayed()
            compose.onNodeWithText("Access").assertExists()
            fun backIfCompact() {
                if (compose.onAllNodesWithTag("detail.back").fetchSemanticsNodes().isNotEmpty())
                    compose.onNodeWithTag("detail.back").performClick()
            }
            backIfCompact()
            compose.onNodeWithTag("agents.search").assertIsDisplayed()
            compose.onNodeWithTag("agents.search").performTextInput("Relay")
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("agents.row").fetchSemanticsNodes().size == 1 }
            compose.onNodeWithTag("agents.row").performClick()
            compose.onNodeWithText("Overview").assertIsDisplayed()
            compose.onNodeWithTag("settings").performClick()
            compose.onNodeWithText("Build: ${BuildConfig.VERSION_NAME}-${BuildConfig.VERSION_CODE}-Android").assertHasNoClickAction()
            androidx.test.espresso.Espresso.pressBack()
            compose.onNodeWithText("App Settings").assertDoesNotExist()
            compose.onNodeWithTag("settings").performClick()
            compose.onNodeWithText("Manage Workspace").performClick()
            compose.onNodeWithTag("settings.search").assertDoesNotExist()
            compose.onNodeWithTag("admin.home").assertExists()
            compose.runOnIdle { check(model.workspace?.id == SampleIds.STUDIO) }
            compose.onNodeWithTag("admin.back").performClick()
            compose.onNodeWithTag("settings").performClick()
            compose.onNodeWithText("App Settings").performClick()
            compose.onNodeWithTag("settings.search").performTextInput("theme")
            compose.onNodeWithTag("settings.page.Appearance").performClick()
            compose.onNodeWithText("Preview").assertIsDisplayed()
            backIfCompact()
            compose.onNodeWithTag("settings.search").assertTextContains("theme")
            compose.onNodeWithTag("settings.done").performClick()
            // The restored selection resolves against the first local roster emission.
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Overview").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Overview").assertIsDisplayed()
        }
    }
}
