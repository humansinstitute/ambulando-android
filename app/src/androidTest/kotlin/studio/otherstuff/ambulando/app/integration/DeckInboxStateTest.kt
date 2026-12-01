package studio.otherstuff.ambulando.app.integration

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.provider.MediaStore
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.*
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.core.sample.SampleIds

/**
 * Done, the Dismissed view, Undo, Mark unread, reload and resurfacing through the real sync path against the synthetic sample
 * Tower (which serves Tower's inbox-state contract), on Deck and on Home. Screenshots are saved when `visualTag` is given.
 */
@RunWith(AndroidJUnit4::class)
class DeckInboxStateTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun shoot(name: String) {
        val tag = InstrumentationRegistry.getArguments().getString("visualTag") ?: return
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        compose.waitForIdle(); instrumentation.waitForIdleSync(); Thread.sleep(400)
        val resolver = instrumentation.targetContext.contentResolver
        // The composition is drawn to an image directly: a headless emulator's display capture is black.
        runCatching { compose.onRoot().captureToImage().asAndroidBitmap() }.getOrNull()?.let { image ->
            val file = "$tag-$name.png"
            resolver.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "${MediaStore.Downloads.DISPLAY_NAME} = ?", arrayOf(file))
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, file); put(MediaStore.Downloads.MIME_TYPE, "image/png")
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/ambulando-visual")
            }
            requireNotNull(resolver.openOutputStream(requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)))).use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            image.recycle()
        }
    }

    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size
    private fun waitCount(tag: String, accept: (Int) -> Boolean) = compose.waitUntil(20_000) { accept(count(tag)) }


    @Test fun doneUndoMarkUnreadReloadAndResurfacingOnDeckAndHome() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(context, MainActivity::class.java).putExtra(AppEnvironment.SAMPLE_EXTRA, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<MainActivity>(intent).use {
            val app = context.applicationContext as AmbulandoApplication
            compose.waitUntil(20_000) { app.activeModel?.workspaces?.size == 2 }
            val model = app.activeModel!!
            val work = model.sampleTower!!.work
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
            compose.waitUntil(20_000) { model.channels.any { it.id == SampleIds.GENERAL } }
            compose.runOnIdle { model.selectContext(SampleIds.SCOPE_AMBULANDO, null); model.section = AppSection.DECK }
            waitCount("deck.inbox.item") { it > 0 }
            shoot("deck-inbox")
            // The sample's seeded task has a Tower inbox state; search narrows Deck to it.
            compose.onNodeWithTag("deck.inbox.search").performTextReplacement("Review the native inbox")
            waitCount("deck.inbox.item") { it == 1 }
            val start = 1

            // Done on the first card: it leaves the Inbox, Tower holds the dismissal, the record is untouched.
            compose.onAllNodes(hasTestTag("deck.inbox.more"))[0].performClick()
            compose.onNodeWithTag("deck.inbox.done.update").performClick()
            waitCount("deck.inbox.item") { it == start - 1 }
            waitCount("deck.inbox.undoBar") { it == 1 }
            waitCount("deck.inbox.dismissedToggle") { it == 1 }
            shoot("deck-dismissed-undo")
            compose.waitUntil(20_000) { work.viewStates().any { it["inbox_dismissed"]?.jsonPrimitive?.boolean == true } }

            // The dismissal survives a reload from Tower.
            compose.runOnIdle { model.refresh(force = true) }
            Thread.sleep(1500)
            waitCount("deck.inbox.item") { it == start - 1 }

            // Home shows the same five-day cards, and the dismissed one is under Dismissed there too.
            compose.runOnIdle { model.section = AppSection.HOME }
            waitCount("home.latest.title") { it > 0 || runCatching { compose.onNodeWithTag("home.goals").performScrollToNode(hasTestTag("home.latest.title")) }.isSuccess }
            compose.onNodeWithTag("home.goals").performScrollToNode(hasTestTag("home.latest.title"))
            waitCount("home.latest.row") { it > 0 }
            compose.onNodeWithText("Review the native inbox").assertDoesNotExist()
            compose.onNodeWithTag("home.goals").performScrollToNode(hasTestTag("home.latest.dismissedToggle"))
            waitCount("home.latest.dismissedToggle") { it == 1 }
            shoot("home-latest")
            compose.runOnIdle { model.section = AppSection.DECK }
            waitCount("deck.inbox.item") { it == start - 1 }

            // Dismissed view: Mark unread restores the card and Tower clears the dismissal.
            compose.onNodeWithTag("deck.inbox.dismissedToggle").performClick()
            waitCount("deck.inbox.item") { it == start }
            shoot("deck-dismissed-open")
            // The dismissed card is last: open its menu.
            compose.onAllNodes(hasTestTag("deck.inbox.more"))[count("deck.inbox.more") - 1].performClick()
            compose.onNodeWithTag("deck.inbox.markUnread").performClick()
            waitCount("deck.inbox.dismissedToggle") { it == 0 }
            waitCount("deck.inbox.item") { it == start }
            compose.waitUntil(20_000) { work.viewStates().none { it["inbox_dismissed"]?.jsonPrimitive?.boolean == true } }
            compose.waitUntil(20_000) { work.viewStates().any { it["inbox_unread_activity_version"] != null && it["inbox_unread_activity_version"] !is kotlinx.serialization.json.JsonNull } }
        }
    }
}
