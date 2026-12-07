package studio.otherstuff.ambulando.app.integration

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import studio.otherstuff.ambulando.app.*
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.core.notifications.NotificationDestination
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.store.*

/** Driver runs leaveChat, force-stops the process, then runs coldHome against the same sample store. */
class HomeStartupDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private fun phase(name: String) = org.junit.Assume.assumeTrue(
        InstrumentationRegistry.getArguments().getString("homeStartup") == name)
    private fun launch(block: (ActivityScenario<MainActivity>, AppModel) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as AmbulandoApplication
        if (InstrumentationRegistry.getArguments().getString("homeStartup") == "coldHome") {
            app.model(AppEnvironment.Sample(context)).sampleTower!!.offline = true
        }
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
            .putExtra(AppEnvironment.SAMPLE_EXTRA, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).use { scenario ->
            compose.waitUntil(30_000) { app.activeModel?.entries?.size == 2 && app.activeModel?.activeEntry != null }
            val model = app.activeModel!!
            if (InstrumentationRegistry.getArguments().getString("homeStartup") == "leaveChat") {
                compose.runOnIdle { model.openWorkspace(model.entries.first { it.workspace.id == SampleIds.STUDIO }) }
                compose.waitUntil(20_000) { model.workspace?.id == SampleIds.STUDIO }
            } else assertEquals("Selected workspace must survive cold startup", SampleIds.STUDIO, model.workspace?.id)
            block(scenario, model)
        }
    }
    private fun screenshot(name: String) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.onRoot().captureToImage().asAndroidBitmap().let { bitmap ->
            context.getExternalFilesDir(null)!!.resolve("home-startup-$name.png").outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
    }
    @Test fun leaveChat() {
        phase("leaveChat")
        launch { _, model ->
            compose.waitUntil(20_000) { model.channels.any { it.id == SampleIds.GENERAL } }
            compose.runOnIdle { model.selectContext(model.channels.first { it.id == SampleIds.GENERAL }.scopeId, SampleIds.GENERAL) }
            compose.waitUntil(10_000) { model.context.channelId == SampleIds.GENERAL }
            compose.runOnIdle { model.pushDestination = model.activeBoundaryId!! to NotificationDestination.Channel(SampleIds.GENERAL) }
            compose.waitUntil(10_000) { model.section == AppSection.CHAT && model.pushDestination == null }
            runBlocking { model.store.writer.saveDraft(ChatTarget(model.connection!!.id, SampleIds.STUDIO, SampleIds.GENERAL), Draft("kept across Home startup", emptyList())) }
            compose.waitUntil(10_000) { runBlocking { model.store.reader.state("nav-stacks:${model.connection!!.id}:${SampleIds.STUDIO}") }?.contains("\"channel\"") == true }
            compose.onNodeWithTag("chat.messages").assertIsDisplayed()
        }
    }
    @Test fun coldHome() {
        phase("coldHome")
        launch { scenario, model ->
            compose.waitForIdle()
            assertTrue("Saved channel was restored on cold start", model.context.isHome)
            assertEquals(AppSection.HOME, model.section)
            compose.onNodeWithTag("chat.messages").assertDoesNotExist()
            assertEquals("kept across Home startup", runBlocking { model.store.reader.draft(ChatTarget(model.connection!!.id, SampleIds.STUDIO, SampleIds.GENERAL)) }?.text)
            screenshot("home-offline")
            // Already-verified notification routing must win over Home. This does not simulate FCM delivery/access verification.
            val started = System.nanoTime()
            compose.runOnIdle { model.pushDestination = model.activeBoundaryId!! to NotificationDestination.Channel(SampleIds.GENERAL) }
            compose.waitUntil(10_000) { model.section == AppSection.CHAT && model.pushDestination == null }
            compose.onNodeWithTag("chat.messages").assertIsDisplayed()
            screenshot("chat-offline")
            println("HOME_STARTUP verified destination to cached chat ms=${(System.nanoTime() - started) / 1_000_000}")
            compose.waitUntil(10_000) { runBlocking { model.store.reader.state("nav-stacks:${model.connection!!.id}:${SampleIds.STUDIO}") }?.contains("\"channel\"") == true }
            scenario.recreate()
            compose.waitUntil(10_000) { model.section == AppSection.CHAT }
            compose.onNodeWithTag("chat.messages").assertIsDisplayed()
            // Recomposition/foreground and an ordinary new intent in the running process must not reset navigation.
            scenario.onActivity { InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, Intent(it.intent).setAction(Intent.ACTION_MAIN)) }
            compose.waitForIdle()
            assertEquals(AppSection.CHAT, model.section)
            compose.onNodeWithTag("chat.messages").assertIsDisplayed()
            val studio = model.entries.first { it.workspace.id == SampleIds.STUDIO }
            val lab = model.entries.first { it.workspace.id == SampleIds.LAB }
            compose.runOnIdle { model.openWorkspace(lab) }
            compose.waitUntil(20_000) { model.activeBoundaryId == lab.id }
            assertTrue(model.context.isHome)
            compose.runOnIdle { model.openWorkspace(studio) }
            compose.waitUntil(20_000) { model.activeBoundaryId == studio.id && model.section == AppSection.CHAT }
            compose.onNodeWithTag("chat.messages").assertIsDisplayed()
            // Close the chat route before using the root screen's global navigation menu.
            compose.onNodeWithTag("nav.back").performClick()
            if (!compose.onNodeWithTag("sidebar.noteToSelf").isDisplayed()) compose.onNodeWithTag("sidebar.open").performClick()
            compose.onNodeWithTag("sidebar.noteToSelf").assertIsDisplayed()
            val tablet = compose.onAllNodesWithTag("tablet.sidebar").fetchSemanticsNodes().isNotEmpty()
            val density = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
            val widthDp = compose.onNodeWithTag("sidebar").fetchSemanticsNode().boundsInRoot.width / density
            assertEquals(if (tablet) 280f else 340f, widthDp, 1f)
            println("HOME_STARTUP sidebar tablet=$tablet widthDp=$widthDp")
            screenshot(if (tablet) "tablet-sidebar" else "compact-drawer")
            model.sampleTower!!.offline = false
        }
    }
}
