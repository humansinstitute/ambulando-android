package studio.otherstuff.ambulando.app

import android.content.Intent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.store.markAccessRemoved
import studio.otherstuff.ambulando.core.store.messageCount
import studio.otherstuff.ambulando.core.store.upsertMessages
import studio.otherstuff.ambulando.core.store.upsertThreads
import studio.otherstuff.ambulando.core.transport.MessageRecord
import studio.otherstuff.ambulando.core.transport.ThreadRecord
import java.util.UUID

/**
 * Leaving a conversation and coming back keeps what is safe to keep: its rows are drawn at once (no loading frame), the
 * reading position and the draft are where they were, and the Chat list keeps its search. Lock clears kept rows.
 */
// Name order: the return test ends by locking the identity of the shared app process, so it runs last.
@RunWith(AndroidJUnit4::class)
@org.junit.FixMethodOrder(org.junit.runners.MethodSorters.NAME_ASCENDING)
class ConversationReturnStateTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun returningToAConversationKeepsRowsPositionDraftAndListSearch() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)
            .putExtra(AppEnvironment.SAMPLE_EXTRA, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).use {
            val app = context.applicationContext as AmbulandoApplication
            compose.waitUntil(30_000) { app.activeModel?.workspaces?.any { it.id == SampleIds.STUDIO } == true }
            val model = app.activeModel!!
            compose.runOnIdle { model.entries.forEach { model.setWorkspaceEnabled(it, true) } }
            compose.waitUntil(30_000) { model.enabledEntries.size == 2 && model.enabledEntries.all { it.runtime?.canSend == true } }
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
            compose.waitUntil(30_000) { model.channels.any { it.id == SampleIds.GENERAL } }
            compose.runOnIdle { model.refresh(force = true) }
            compose.waitUntil(30_000) { runBlocking { model.store.reader.messageCount(model.workspace!!.id) > 0 } }
            val w = model.workspace!!.id
            val channel = SampleIds.GENERAL
            val thread = UUID.nameUUIDFromBytes("return-thread".toByteArray()).toString()
            val root = UUID.nameUUIDFromBytes("return-root".toByteArray()).toString()
            fun id(n: Int) = if (n == 0) root else UUID.nameUUIDFromBytes("return-message-$n".toByteArray()).toString()
            model.sampleTower!!.offline = true
            runBlocking {
                model.store.writer.upsertThreads(w, listOf(ThreadRecord(w, thread, channel, root, "Return state thread", updatedAt = "2026-11-30T23:59:59Z", raw = buildJsonObject { put("id", thread) })))
                model.store.writer.upsertMessages((0 until 40).map { n ->
                    val at = "2026-11-30T23:%02d:00Z".format(n)
                    MessageRecord(w, id(n), channel, thread, root, "Return state message $n", "synthetic-peer", senderLabel = "Synthetic Colleague",
                        createdAt = at, updatedAt = at, rowVersion = 1, raw = buildJsonObject { put("id", id(n)) })
                })
            }
            val rowTag = "chat.inbox.row.$thread"
            compose.runOnIdle { model.selectContext(SampleIds.SCOPE_AMBULANDO, channel); model.section = AppSection.CHAT }
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("chat.inbox.rows").fetchSemanticsNodes().isNotEmpty() }
            compose.waitUntil(15_000) { compose.onAllNodesWithTag(rowTag).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(rowTag).performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("chat.message.${id(39)}").fetchSemanticsNodes().isNotEmpty() }
            // Read further up, and leave a draft.
            repeat(3) { compose.onNodeWithTag("chat.messages").performTouchInput { swipeDown() }; compose.waitForIdle() }
            val firstVisible = visibleMessages().first()
            compose.onNodeWithTag("chat.composer").performTextReplacement("Unsent reply kept")
            compose.waitForIdle()
            androidx.test.espresso.Espresso.closeSoftKeyboard()
            androidx.test.espresso.Espresso.pressBack()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("chat.inbox.rows").fetchSemanticsNodes().isNotEmpty() }

            // Back in: the first composed frame already has the kept rows, so the loading text never appears.
            compose.mainClock.autoAdvance = false
            compose.onNodeWithTag(rowTag).performClick()
            compose.mainClock.advanceTimeByFrame()
            assertTrue("no loading frame on return", compose.onAllNodesWithTag("chat.loading").fetchSemanticsNodes().isEmpty())
            assertTrue("rows on the first frame", visibleMessages().isNotEmpty())
            compose.mainClock.autoAdvance = true
            compose.waitForIdle()
            assertEquals("reading position kept", firstVisible, visibleMessages().first())
            compose.waitUntil(10_000) {
                compose.onNodeWithTag("chat.composer").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text == "Unsent reply kept"
            }

            // The Chat list keeps its search across opening a result (which jumps to the matching message) and coming back.
            androidx.test.espresso.Espresso.closeSoftKeyboard()
            androidx.test.espresso.Espresso.pressBack()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("chat.inbox.rows").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("chat.inbox.search").performTextReplacement("Return state")
            compose.waitUntil(15_000) { compose.onAllNodesWithTag(rowTag).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(rowTag).performClick()
            compose.waitUntil(15_000) { visibleMessages().isNotEmpty() }
            androidx.test.espresso.Espresso.closeSoftKeyboard()
            androidx.test.espresso.Espresso.pressBack()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("chat.inbox.rows").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("chat.inbox.search").assertTextContains("Return state")

            // Lock drops kept rows: nothing is drawn from memory for a locked identity.
            compose.runOnIdle { model.lock() }
            compose.waitUntil(10_000) { model.screenSnapshots.size == 0 }
        }
    }

    @Test fun aStoredImageStopsDrawingWhenAccessIsRemoved() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)
            .putExtra(AppEnvironment.SAMPLE_EXTRA, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).use {
            val app = context.applicationContext as AmbulandoApplication
            compose.waitUntil(30_000) { app.activeModel?.workspaces?.any { it.id == SampleIds.STUDIO } == true }
            val model = app.activeModel!!
            compose.runOnIdle { model.entries.forEach { model.setWorkspaceEnabled(it, true) } }
            compose.waitUntil(30_000) { model.enabledEntries.size == 2 && model.enabledEntries.all { it.runtime?.canSend == true } }
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
            compose.waitUntil(30_000) { model.channels.any { it.id == SampleIds.GENERAL } }
            compose.runOnIdle { model.refresh(force = true) }
            compose.waitUntil(30_000) { runBlocking { model.store.reader.messageCount(model.workspace!!.id) > 0 } }
            val w = model.workspace!!.id
            val channel = SampleIds.DESIGN
            val thread = UUID.nameUUIDFromBytes("image-thread".toByteArray()).toString()
            val root = UUID.nameUUIDFromBytes("image-root".toByteArray()).toString()
            val image = UUID.nameUUIDFromBytes("image-object".toByteArray()).toString()
            model.sampleTower!!.offline = true
            val png = run {
                val bitmap = android.graphics.Bitmap.createBitmap(64, 48, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }
                java.io.ByteArrayOutputStream().also { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            }
            model.fileCache().storeAttachment(w, image, png)
            runBlocking {
                model.store.writer.upsertThreads(w, listOf(ThreadRecord(w, thread, channel, root, "Image thread", updatedAt = "2026-11-30T23:59:59Z", raw = buildJsonObject { put("id", thread) })))
                val body = "Screenshot\n\n![shot](storage://$image)"
                model.store.writer.upsertMessages(listOf(MessageRecord(w, root, channel, thread, root, body, "synthetic-peer", senderLabel = "Synthetic Colleague",
                    createdAt = "2026-11-30T23:00:00Z", updatedAt = "2026-11-30T23:00:00Z", rowVersion = 1, raw = buildJsonObject { put("id", root); put("body", body) })))
            }
            compose.runOnIdle { model.selectContext(SampleIds.SCOPE_AMBULANDO, channel); model.section = AppSection.CHAT }
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("chat.inbox.row.$thread").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("chat.inbox.row.$thread").performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("image.stored.$image", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            runBlocking { model.store.writer.markAccessRemoved(w, studio.otherstuff.ambulando.core.store.AccessTarget.Channel(channel)) }
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("image.stored.$image", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
        }
    }

    private fun visibleMessages(): List<String> = compose.onAllNodes(SemanticsMatcher("message row") {
        it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("chat.message.") == true
    }).fetchSemanticsNodes().map { it.config[SemanticsProperties.TestTag].removePrefix("chat.message.") }
}
