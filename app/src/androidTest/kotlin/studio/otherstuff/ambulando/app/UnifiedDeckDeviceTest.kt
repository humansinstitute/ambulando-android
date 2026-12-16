package studio.otherstuff.ambulando.app

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.provider.MediaStore
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.core.sample.SampleIds

/**
 * End-to-end synthetic emulator check for Unified Deck (Workspace Deck, Channel Deck, avatar Home shortcut,
 * Show/From filter menu, Active sheet -> Kanban route) and Light/Dark visual captures.
 */
@RunWith(AndroidJUnit4::class)
class UnifiedDeckDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun shoot(tag: String, name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        Thread.sleep(350)
        val resolver = instrumentation.targetContext.contentResolver
        instrumentation.uiAutomation.takeScreenshot()?.let { image ->
            val file = "unified-deck-$tag-$name.png"
            resolver.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "${MediaStore.Downloads.DISPLAY_NAME} = ?", arrayOf(file))
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, file)
                put(MediaStore.Downloads.MIME_TYPE, "image/png")
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/ambulando-visual")
            }
            val uri = requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
            requireNotNull(resolver.openOutputStream(uri)).use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            image.recycle()
        }
    }

    @Test fun compactChannelControlsStayAboveNavigation() {
        val args = InstrumentationRegistry.getArguments()
        val tag = args.getString("visualTag") ?: "default"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(AppEnvironment.SAMPLE_EXTRA, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<MainActivity>(intent).use {
            val app = context.applicationContext as AmbulandoApplication
            compose.waitUntil(30_000) { app.activeModel?.workspaces?.size == 2 }
            val model = app.activeModel!!
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
            compose.waitUntil(30_000) { model.workspace?.id == SampleIds.STUDIO && model.channels.any { it.id == SampleIds.GENERAL } }

            compose.runOnIdle {
                model.selectContext(SampleIds.SCOPE_AMBULANDO, SampleIds.GENERAL)
                model.section = AppSection.DECK
            }
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("deck.channel").fetchSemanticsNodes().isNotEmpty() }
            fun bounds(tag: String) = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val pinned = bounds("deck.pill.pinned")
            val active = bounds("deck.pill.active")
            assertTrue(kotlin.math.abs(pinned.width - active.width) <= 1f)
            assertEquals(pinned.top, active.top)
            assertTrue(bounds("deck.fab.new").bottom <= active.top)
            assertTrue(bounds("deck.activity.list").bottom <= active.top)
            bounds("deck.inbox.readMenu")
            shoot(tag, "compact")
            compose.onNodeWithTag("deck.activity.list").performTouchInput { swipeUp() }
            compose.waitForIdle()
            assertEquals(pinned, bounds("deck.pill.pinned"))
            assertEquals(active, bounds("deck.pill.active"))
            shoot(tag, "scrolled")
            for (name in listOf("pinned", "active")) {
                compose.onNodeWithTag("deck.pill.$name").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("deck.sheet.$name").fetchSemanticsNodes().isNotEmpty() }
                shoot(tag, name)
                androidx.test.espresso.Espresso.pressBack()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("deck.sheet.$name").fetchSemanticsNodes().isEmpty() }
            }
            compose.onNodeWithTag("deck.activity.list").performScrollToIndex(0)
            compose.onNodeWithTag("deck.scope.unread").performClick().assertIsSelected()
            compose.onNodeWithTag("deck.scope.mine").performClick().assertIsSelected()
            compose.onNodeWithTag("deck.scope.all").performClick().assertIsSelected()
            compose.onNodeWithTag("deck.filter.button").performClick()
            compose.onNodeWithTag("deck.filter.window.all").performClick()
            compose.onNodeWithTag("deck.inbox.search").performClick().performTextInput("test")
            if (args.getString("verifyIme") == "true") {
                compose.waitUntil(15_000) {
                    compose.onAllNodesWithTag("deck.fab.new").fetchSemanticsNodes().isEmpty()
                }
                assertTrue(bounds("deck.pill.active").bottom < active.bottom)
            }
            compose.waitForIdle()
            shoot(tag, "search")
            bounds("deck.pill.pinned")
            bounds("deck.pill.active")
        }
    }

    @Test fun workspaceAndChannelDeckFlowAndVisualCapture() {
        val args = InstrumentationRegistry.getArguments()
        val tag = args.getString("visualTag") ?: "default"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(AppEnvironment.SAMPLE_EXTRA, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<MainActivity>(intent).use {
            val app = context.applicationContext as AmbulandoApplication
            compose.waitUntil(30_000) { app.activeModel?.workspaces?.size == 2 }
            val model = app.activeModel!!
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
            compose.waitUntil(30_000) { model.workspace?.id == SampleIds.STUDIO && model.channels.any { it.id == SampleIds.GENERAL } }

            // Cold landing is Workspace Deck.
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("deck.workspace").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("deck.greeting").assertIsDisplayed()
            compose.onNodeWithTag("home.briefing").assertIsDisplayed()
            compose.onNodeWithTag("section.deck").assertIsSelected()
            compose.onNodeWithTag("context.home").assertIsDisplayed()
            shoot(tag, "workspace")

            // On compact phone, open Active sheet -> verify View all opens Tasks Kanban.
            if (compose.onAllNodesWithTag("deck.pill.active").fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithTag("deck.pill.active").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("deck.sheet.active").fetchSemanticsNodes().isNotEmpty() }
                shoot(tag, "active-sheet")
                compose.onNodeWithTag("deck.inProgress.viewAll").performClick()
                compose.waitUntil(10_000) { model.section == AppSection.TASKS }
                compose.onNodeWithTag("tasks.layout.board").assertIsSelected()
            }

            // Switch to Channel Deck (#general).
            compose.runOnIdle {
                model.selectContext(SampleIds.SCOPE_AMBULANDO, SampleIds.GENERAL)
                model.section = AppSection.DECK
            }
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("deck.channel").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("deck.greeting").assertDoesNotExist()
            compose.onNodeWithTag("home.briefing").assertDoesNotExist()
            compose.onNodeWithTag("deck.inbox.search").assertIsDisplayed()
            shoot(tag, "channel")

            // Open Show/From filter dropdown and verify items.
            compose.onNodeWithTag("deck.filter.button").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("deck.filter.menu").fetchSemanticsNodes().isNotEmpty() }
            shoot(tag, "filter-menu")
            compose.onNodeWithTag("deck.filter.window.all").performClick()
            compose.waitForIdle()

            // Workspace avatar shortcut always jumps back home to Workspace Deck from any channel or tab.
            compose.runOnIdle { model.section = AppSection.TASKS; model.viewLocked = true }
            compose.waitUntil(10_000) { model.section == AppSection.TASKS }
            compose.onNodeWithTag("context.home").performClick()
            compose.waitUntil(20_000) { model.context.isHome && model.section == AppSection.DECK }
            compose.onNodeWithTag("deck.workspace").assertIsDisplayed()
            assertEquals(AppSection.DECK, model.section)
            assertTrue(model.context.isHome)
        }
    }
}
