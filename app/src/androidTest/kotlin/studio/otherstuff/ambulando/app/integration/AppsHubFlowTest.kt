package studio.otherstuff.ambulando.app.integration

import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.*
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.surfaces.*

/** Native UI with synthetic Tower. No real-account, release or public-download claim. */
@RunWith(AndroidJUnit4::class)
class AppsHubFlowTest {
    @get:Rule val compose = createEmptyComposeRule()
    @Test fun cardsBrowserNativeOfflineAndWorkspaceIsolation() {
        val i = InstrumentationRegistry.getInstrumentation(); val context = i.targetContext
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)
            .putExtra(AppEnvironment.SAMPLE_EXTRA, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).use { scenario ->
            val app = context.applicationContext as AmbulandoApplication
            compose.waitUntil(30_000) { app.activeModel?.workspaces?.size == 2 }
            val model = app.activeModel!!
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
            compose.waitUntil(30_000) { model.workspace?.id == SampleIds.STUDIO && model.active?.canSend == true }
            val c = model.connection!!; val w = model.workspace!!
            runBlocking { model.sync.refreshToolbox(c, w, force = true) }
            fun apps() { compose.runOnIdle { model.section = AppSection.TOOLBOX }; compose.onNodeWithTag("apps.manage").performScrollTo() }
            fun screenshot(name: String) {
                compose.waitForIdle(); i.waitForIdleSync(); Thread.sleep(400)
                val dir = context.getExternalFilesDir(null)!!
                compose.onRoot().captureToImage().asAndroidBitmap().let { b -> dir.resolve("apps-hub-$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }
            }
            if (InstrumentationRegistry.getArguments().getString("appsCaptureOnly") == "sidebar") {
                apps()
                if (!compose.onNodeWithTag("sidebar.apps").isDisplayed()) compose.onNodeWithTag("sidebar.open").performClick()
                compose.onNodeWithTag("sidebar.apps").assertIsDisplayed()
                screenshot("compact-sidebar")
                return@use
            }
            apps()
            compose.onNodeWithText("Timesheets").assertExists()
            compose.onNodeWithText("Legacy tool").assertExists()
            compose.onAllNodesWithTag("toolbox.app").filter(hasText("Legacy tool")).onFirst().assertIsNotEnabled()
            compose.onNodeWithTag("section.toolbox").assertDoesNotExist()
            screenshot("cards")
            if (compose.onAllNodesWithTag("sidebar.open").fetchSemanticsNodes().isNotEmpty()) {
                if (!compose.onNodeWithTag("sidebar.apps").isDisplayed()) compose.onNodeWithTag("sidebar.open").performClick()
                compose.onNodeWithTag("sidebar.apps").assertIsDisplayed()
                screenshot("sidebar")
                compose.onNodeWithTag("sidebar.apps").performClick()
            }
            compose.onNodeWithTag("apps.manage").performClick()
            compose.onNodeWithTag("apps.addNapplet").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("runtime.add").performScrollTo().assertIsDisplayed()
            screenshot("manage")
            compose.onNodeWithText("Timesheets").performScrollTo()
            screenshot("web-cards")
            compose.onNodeWithText("Timesheets").performClick()
            compose.runOnIdle {
                assertTrue(model.browser.tabs.any { it.launchURL?.contains("timesheets.sample.invalid") == true || it.url?.contains("timesheets.sample.invalid") == true })
                model.browser.hide()
            }
            compose.onNodeWithTag("apps.dailyMetrics").performScrollTo().performClick()
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("apps.manage").fetchSemanticsNodes().isEmpty() }
            androidx.test.espresso.Espresso.pressBack(); apps()
            compose.runOnIdle { model.section = AppSection.DECK }
            compose.onNodeWithText("Timesheets").assertDoesNotExist()
            screenshot("deck")
            val cached = runBlocking { model.store.reader.personalWapps(c.id,w.id) }
            assertTrue(cached.isNotEmpty())
            model.sampleTower!!.offline = true
            val start = SystemClock.elapsedRealtime(); apps()
            compose.onNodeWithText("Timesheets").performScrollTo().assertIsDisplayed()
            val elapsed = SystemClock.elapsedRealtime() - start
            context.getExternalFilesDir(null)!!.resolve("apps-hub-cache.txt").writeText("Synthetic cached Apps navigation usable in ${elapsed}ms; network offline.\n")
            scenario.recreate(); apps()
            compose.onNodeWithText("Timesheets").assertExists()
            val other = model.workspaces.first { it.id != w.id }
            compose.runOnIdle { model.selectWorkspace(other) }
            compose.waitUntil(30_000) { model.workspace?.id == other.id }
            apps(); compose.onNodeWithText("Timesheets").assertDoesNotExist()
            screenshot("other-workspace")
            model.sampleTower!!.offline = false
        }
    }
}
