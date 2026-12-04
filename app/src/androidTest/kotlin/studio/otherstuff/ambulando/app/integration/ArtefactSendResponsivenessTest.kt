package studio.otherstuff.ambulando.app.integration

import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.*
import studio.otherstuff.ambulando.core.chat.*
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.store.*

/**
 * Task-owned emulator only, over the labelled synthetic Tower. A Send held in remote artefact preparation keeps the
 * composer usable and cancellable; a board's unsaved draft is shown read-only while its base version read is held.
 */
@RunWith(AndroidJUnit4::class)
class ArtefactSendResponsivenessTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun launch(): Pair<ActivityScenario<MainActivity>, AppModel> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scenario = ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java).putExtra(AppEnvironment.SAMPLE_EXTRA, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val app = context.applicationContext as AmbulandoApplication
        compose.waitUntil(20_000) { app.activeModel?.workspaces?.any { it.id == SampleIds.STUDIO } == true }
        val model = app.activeModel!!
        compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
        compose.waitUntil(20_000) { model.workspace?.id == SampleIds.STUDIO && model.active?.workspace?.id == SampleIds.STUDIO && model.channels.any { it.id == SampleIds.GENERAL } }
        return scenario to model
    }

    /** Thread 39 with the Architecture board attached and open, from an explicit synthetic baseline. */
    private fun openThreadWithBoard(model: AppModel, target: ChatTarget) {
        check(model.sampleTower != null)
        runBlocking {
            val api = model.towerAPI(model.connection!!); val w = model.workspace!!
            val row = api.thread(w.id, w.appNpub, SampleIds.thread(39))
            val base = ThreadArtefactMembershipSync.Row(row.rowVersion, row.raw.getValue("metadata").jsonObject)
            api.updateThreadMetadata(w.id, w.appNpub, row.id, base, ThreadArtefactMembership.metadata(base.metadata, emptyList()))
            model.store.writer.saveDraft(target, Draft("", emptyList())); model.store.writer.setState("thread.artefacts.${target.draftKey}", null)
        }
        // Tests share one process: start from no retained thread workspace and no board draft.
        compose.runOnIdle { model.threadArtefacts.remove(target.draftKey) }
        java.io.File(model.boardDrafts().directory, SampleIds.BOARD_FILE.lowercase() + ".json").delete()
        openThread(model)
        compose.onNodeWithTag("thread.artefacts.open").performClick()
        compose.onNodeWithText("+ Browse").performClick()
        compose.onNodeWithTag("thread.artefacts.search").performTextInput("Architecture")
        compose.waitUntil(30_000) { compose.onAllNodes(hasTestTag("thread.artefacts.row.${SampleIds.BOARD_FILE}")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("thread.artefacts.row.${SampleIds.BOARD_FILE}").performClick()
        compose.waitUntil(30_000) { compose.onAllNodes(hasTestTag("board.title")).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun openThread(model: AppModel) {
        compose.runOnIdle { model.selectContext(SampleIds.SCOPE_AMBULANDO, SampleIds.GENERAL); model.section = studio.otherstuff.ambulando.app.ui.shell.AppSection.CHAT }
        // Chat may reopen the retained thread directly, or show the inbox first.
        compose.waitUntil(30_000) { compose.onAllNodes(hasTestTag("chat.inbox.row.${SampleIds.thread(39)}")).fetchSemanticsNodes().isNotEmpty() ||
            compose.onAllNodes(hasTestTag("thread.artefacts.open")).fetchSemanticsNodes().isNotEmpty() || compose.onAllNodes(hasTestTag("board.title")).fetchSemanticsNodes().isNotEmpty() }
        if (compose.onAllNodes(hasTestTag("chat.inbox.row.${SampleIds.thread(39)}")).fetchSemanticsNodes().isNotEmpty()) compose.onNodeWithTag("chat.inbox.row.${SampleIds.thread(39)}").performClick()
        compose.waitUntil(30_000) { compose.onAllNodes(hasTestTag("thread.artefacts.open")).fetchSemanticsNodes().isNotEmpty() || compose.onAllNodes(hasTestTag("board.title")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun heldArtefactPreparationKeepsTheComposerUsableAndCancellable() {
        val (scenario, model) = launch()
        scenario.use {
            val target = ChatTarget(model.connection!!.id, SampleIds.STUDIO, SampleIds.GENERAL, SampleIds.thread(39))
            openThreadWithBoard(model, target)
            val membership = CompletableDeferred<Unit>()
            val threadPath = "/threads/${SampleIds.thread(39)}"
            compose.onNodeWithTag("thread.artefacts.discuss").performClick()
            compose.waitUntil(20_000) { model.threadArtefacts[target.draftKey]?.sendTabs?.isNotEmpty() == true && model.threadArtefacts[target.draftKey]?.busy == false }
            try {
                compose.onNodeWithTag("chat.composer").performTextInput("Held artefact send")
                model.sampleTower!!.requestGate = { request -> if (request.method == "GET" && java.net.URI(request.url).path.endsWith(threadPath)) membership.await() }
                val started = System.nanoTime()
                compose.onNodeWithTag("chat.send").performClick()
                compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("chat.send.pending")).fetchSemanticsNodes().isNotEmpty() }
                // The composer stays usable while the membership read is held, and the new text is durable meanwhile.
                compose.onNodeWithTag("chat.composer").assertIsEnabled().performTextInput(" and more")
                compose.onNodeWithTag("chat.composer").assertTextContains("Held artefact send and more")
                compose.waitUntil(5_000) { runBlocking { model.store.reader.draft(target) }?.text == "Held artefact send and more" }
                println("RESPONSIVENESS_DIAGNOSTIC typed_and_durable_ms=${(System.nanoTime() - started) / 1_000_000}")
                compose.onNodeWithTag("chat.send").assertIsNotEnabled()
                compose.onNodeWithTag("chat.send.cancel").performClick()
                compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("chat.send.pending")).fetchSemanticsNodes().isEmpty() }
                membership.complete(Unit)
                assertTrue("a cancelled Send queues nothing", runBlocking { model.store.reader.outbox(target) }.none { it.body.startsWith("Held artefact send") })
                assertEquals("Held artefact send and more", runBlocking { model.store.reader.draft(target) }?.text)
            } finally {
                model.sampleTower!!.requestGate = null
                membership.complete(Unit)
            }
            // Released: the retained text sends normally, and the composer clears.
            compose.onNodeWithTag("chat.send").performClick()
            compose.waitUntil(20_000) {
                runBlocking { model.store.reader.outbox(target).any { it.body == "Held artefact send and more" } ||
                    model.store.reader.threadMessages(SampleIds.STUDIO, SampleIds.thread(39), 300).any { it.body == "Held artefact send and more" } }
            }
            compose.waitUntil(10_000) { runBlocking { model.store.reader.draft(target) } == null }
        }
    }

    @Test fun identicalTextRetypedDuringAHeldSendStaysInTheComposer() {
        val (scenario, model) = launch()
        scenario.use {
            val target = ChatTarget(model.connection!!.id, SampleIds.STUDIO, SampleIds.GENERAL, SampleIds.thread(39))
            openThreadWithBoard(model, target)
            val membership = CompletableDeferred<Unit>()
            val threadPath = "/threads/${SampleIds.thread(39)}"
            compose.onNodeWithTag("thread.artefacts.discuss").performClick()
            compose.waitUntil(20_000) { model.threadArtefacts[target.draftKey]?.sendTabs?.isNotEmpty() == true && model.threadArtefacts[target.draftKey]?.busy == false }
            try {
                compose.onNodeWithTag("chat.composer").performTextInput("Held same text")
                model.sampleTower!!.requestGate = { request -> if (request.method == "GET" && java.net.URI(request.url).path.endsWith(threadPath)) membership.await() }
                compose.onNodeWithTag("chat.send").performClick()
                compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("chat.send.pending")).fetchSemanticsNodes().isNotEmpty() }
                // Cleared and retyped identically while the Send is held: a newer draft, not the one being sent.
                compose.onNodeWithTag("chat.composer").performTextClearance()
                compose.waitUntil(5_000) { runBlocking { model.store.reader.draft(target) } == null }
                compose.onNodeWithTag("chat.composer").performTextInput("Held same text")
                compose.waitUntil(5_000) { runBlocking { model.store.reader.draft(target) }?.text == "Held same text" }
            } finally {
                model.sampleTower!!.requestGate = null
                membership.complete(Unit)
            }
            compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag("chat.send.pending")).fetchSemanticsNodes().isEmpty() &&
                runBlocking { model.store.reader.outbox(target).any { it.body == "Held same text" } ||
                    model.store.reader.threadMessages(SampleIds.STUDIO, SampleIds.thread(39), 300).any { it.body == "Held same text" } } }
            compose.waitForIdle()
            assertEquals("the newer identical draft survives in the store", "Held same text", runBlocking { model.store.reader.draft(target) }?.text)
            compose.onNodeWithTag("chat.composer").assertTextContains("Held same text")
            // Tidy the shared synthetic draft for later tests.
            runBlocking { model.store.writer.saveDraft(target, Draft("", emptyList())) }
        }
    }

    @Test fun heldBaseVersionShowsTheUnsavedBoardDraftReadOnly() {
        val (scenario, model) = launch()
        scenario.use {
            val target = ChatTarget(model.connection!!.id, SampleIds.STUDIO, SampleIds.GENERAL, SampleIds.thread(39))
            openThreadWithBoard(model, target)
            fun web(view: android.view.View): android.webkit.WebView? {
                if (view is android.webkit.WebView && view.url?.contains("index.html") == true) return view
                if (view is android.view.ViewGroup) for (i in 0 until view.childCount) web(view.getChildAt(i))?.let { return it }
                return null
            }
            fun js(script: String): String? {
                val latch = java.util.concurrent.CountDownLatch(1)
                var result: String? = null
                scenario.onActivity { activity -> requireNotNull(web(activity.window.decorView)).evaluateJavascript(script) { result = it; latch.countDown() } }
                assertTrue(latch.await(5, java.util.concurrent.TimeUnit.SECONDS)); return result
            }
            compose.waitUntil(20_000) { js("document.querySelector('[data-testid=toolbar-rectangle]') != null") == "true" }
            js("document.querySelector('[data-testid=toolbar-rectangle]').click()")
            compose.onNodeWithTag("board.canvas").performTouchInput { swipe(center, center + androidx.compose.ui.geometry.Offset(120f, 100f), 600) }
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("board.status")).fetchSemanticsNodes().isNotEmpty() }
            val draft = model.boardDrafts().load(SampleIds.BOARD_FILE)
            assertNotNull("the edit is stored as this device's draft", draft)
            val versionsBefore = model.sampleTower!!.boards.versionCount(SampleIds.BOARD_FILE)

            // A new editor must read the draft's base version again; hold that read.
            val base = CompletableDeferred<Unit>()
            model.sampleTower!!.requestGate = { request -> if (request.method == "GET" && java.net.URI(request.url).path.matches(Regex(".*/files/[^/]+/versions/[^/]+/object"))) base.await() }
            try {
                // Closing the tab disposes its board editor; reopening it creates a new controller with an empty scene cache.
                val tab = model.threadArtefacts[target.draftKey]!!.tabs.single { it.id == SampleIds.BOARD_FILE }
                compose.runOnIdle { tab.open = false }
                compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag("board.canvas")).fetchSemanticsNodes().isEmpty() }
                compose.runOnIdle { tab.open = true }
                try { compose.waitUntil(30_000) { compose.onAllNodes(hasText("Draft · checking")).fetchSemanticsNodes().isNotEmpty() } }
                catch (e: Throwable) { println("RESPONSIVENESS_TREE " + compose.onAllNodes(isRoot(), useUnmergedTree = true).printToString(maxDepth = 60).take(30_000)); throw e }
                compose.onNodeWithTag("board.canvas").assertExists()
                compose.onNodeWithText("Loading board…").assertDoesNotExist()
                assertEquals("the preview keeps the draft's original base", draft!!.baseVersionId, model.boardDrafts().load(SampleIds.BOARD_FILE)?.baseVersionId)
                assertEquals(versionsBefore, model.sampleTower!!.boards.versionCount(SampleIds.BOARD_FILE))
            } finally {
                model.sampleTower!!.requestGate = null
                base.complete(Unit)
            }
            compose.waitUntil(30_000) { compose.onAllNodes(hasText("Draft · checking")).fetchSemanticsNodes().isEmpty() && compose.onAllNodes(hasTestTag("board.status")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("board.status").assertTextContains("Unsaved", substring = true)
            assertEquals(versionsBefore, model.sampleTower!!.boards.versionCount(SampleIds.BOARD_FILE))
        }
    }
}
