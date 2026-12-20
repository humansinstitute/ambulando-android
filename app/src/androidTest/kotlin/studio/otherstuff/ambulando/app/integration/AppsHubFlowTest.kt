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
import studio.otherstuff.ambulando.core.crypto.*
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
            fun apps() { compose.runOnIdle { model.section = AppSection.TOOLBOX }; compose.waitUntil(30000) { compose.onAllNodesWithTag("apps.manage").fetchSemanticsNodes().isNotEmpty() }; compose.onNodeWithTag("apps.manage").performScrollTo() }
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
            compose.onNodeWithTag("apps.dailyMetrics").assertDoesNotExist()
            compose.onNodeWithTag("apps.goals").assertDoesNotExist()
            compose.onNodeWithTag("apps.agent").assertDoesNotExist()
            compose.onNodeWithTag("apps.add").performScrollTo().performClick()
            compose.onNodeWithText("From file").performClick()
            compose.onNodeWithTag("apps.addNapplet").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Explore").performClick()
            compose.onNodeWithTag("add.builtin:daily-metrics").performScrollTo().performClick()
            compose.onNodeWithText("Add to library").performClick()
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("apps.dailyMetrics").fetchSemanticsNodes().isNotEmpty() }
            screenshot("cards")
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
            compose.onNodeWithTag("apps.dailyMetrics").performScrollTo().assertIsDisplayed()
            val elapsed = SystemClock.elapsedRealtime() - start
            context.getExternalFilesDir(null)!!.resolve("apps-hub-cache.txt").writeText("Synthetic cached Apps navigation usable in ${elapsed}ms; network offline.\n")
            fun options(action: String) {
                compose.onNodeWithTag("options.builtin:daily-metrics").performScrollTo().performClick()
                compose.onNodeWithText(action).performScrollTo().performClick()
            }
            options("Edit")
            compose.onNodeWithText("Name").performTextReplacement("My metrics")
            compose.onNodeWithText("Clear thumbnail").performScrollTo().performClick()
            compose.onNodeWithText("Save").performScrollTo().performClick()
            compose.waitUntil(15000) { compose.onAllNodesWithText("My metrics").fetchSemanticsNodes().isNotEmpty() }
            options("Archive")
            compose.waitUntil(15000) { compose.onAllNodesWithTag("apps.dailyMetrics").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag("apps.manage").performScrollTo().performClick()
            compose.onNodeWithText("Archived (1)").performScrollTo().performClick()
            options("Restore")
            compose.waitUntil(15000) { compose.onAllNodesWithTag("apps.dailyMetrics").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag("apps.manage").performScrollTo().performClick()
            compose.onNodeWithText("My metrics").assertExists()
            scenario.recreate(); apps()
            compose.onNodeWithTag("apps.dailyMetrics").assertExists()
            val other = model.workspaces.first { it.id != w.id }
            compose.runOnIdle { model.selectWorkspace(other) }
            compose.waitUntil(30_000) { model.workspace?.id == other.id }
            apps(); compose.onNodeWithTag("apps.dailyMetrics").assertExists()
            compose.onNodeWithText("My metrics").assertExists()
            screenshot("other-workspace")
            compose.removeListing("builtin:daily-metrics")
            compose.onNodeWithText("My metrics").assertDoesNotExist()
            model.sampleTower!!.offline = false
        }
    }

    @Test fun divergentLegacyListingRequiresVisibleChoice() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch<MainActivity>(Intent(context,MainActivity::class.java)
            .putExtra(AppEnvironment.SAMPLE_EXTRA,true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).use {
            val app=context.applicationContext as AmbulandoApplication
            compose.waitUntil(60000) { app.activeModel?.workspaces?.size == 2 }
            val model=app.activeModel!!
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id==SampleIds.STUDIO }) }
            compose.waitUntil(60000) { model.workspace?.id==SampleIds.STUDIO && model.active?.canSend==true }
            val c=model.connection!!
            val w=model.workspace!!
            val id=model.sampleTower!!.surfaces.seedWapp("Previous title","https://example.org/",sortOrder=3,owner=c.signerNpub)
            val sync=AppsSync(model.environment.baseDir,model.catalog,c.origin,c.signerNpub,model.identity,model.transport) { true }
            val entry=AppEntry(AppDefinition("wapp","${w.id}/$id","Current title"))
            runBlocking {
                sync.refresh()
                val snapshot=sync.local()
                sync.edit(snapshot,snapshot.entries+entry)
                sync.refresh()
                model.sync.refreshToolbox(c,w,force=true)
            }
            compose.runOnIdle { model.section=AppSection.TOOLBOX }
            compose.waitUntil(30000) { compose.onAllNodesWithTag("apps.review").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Current title").assertExists()
            compose.onNodeWithText("Previous title").assertDoesNotExist()
            compose.onNodeWithTag("apps.review").performScrollTo().performClick()
            compose.onNodeWithTag("keep.${entry.id}").performScrollTo().performClick()
            compose.waitUntil(20000) { compose.onAllNodesWithTag("apps.review").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithText("Current title").assertExists()
            assertTrue(runBlocking { sync.local().resolved.isNotEmpty() })
        }
    }
}
