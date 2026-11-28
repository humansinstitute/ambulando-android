package studio.otherstuff.ambulando.app

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.*
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.core.chat.*
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.store.*
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream

/** Actual active chat: upload failure/retry, Send and reopening; synthetic private Tower only. */
@RunWith(AndroidJUnit4::class)
class UploadedImageFlowTest {
    @get:Rule val compose = createEmptyComposeRule()
    @Test fun retryThenSendShowsLocalImageWithoutLeavingMessage() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java).putExtra(AppEnvironment.SAMPLE_EXTRA, true)).use {
            val app = context.applicationContext as AmbulandoApplication
            compose.waitUntil(30000) { app.activeModel?.workspaces?.size == 2 }
            val model = app.activeModel!!
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
            compose.waitUntil(20000) { model.active?.validated == true && model.channels.any { it.id == SampleIds.GENERAL } }
            compose.runOnIdle { model.selectContext(SampleIds.SCOPE_AMBULANDO, SampleIds.GENERAL); model.section = AppSection.CHAT }
            compose.waitUntil(20000) { compose.onAllNodesWithTag("chat.inbox").fetchSemanticsNodes().isNotEmpty() }
            val row = runBlocking { model.store.reader.conversations(SampleIds.STUDIO, setOf(SampleIds.GENERAL), model.connection!!.signerNpub).first() }
            compose.onNodeWithTag("chat.inbox.rows").performScrollToNode(hasTestTag("chat.inbox.row.${row.id}"))
            compose.onNodeWithTag("chat.inbox.row.${row.id}").performClick()
            compose.waitUntil(20000) { compose.onAllNodes(hasTestTag("chat.composer") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            val bytes = ByteArrayOutputStream().also { out -> Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.GREEN) }.compress(Bitmap.CompressFormat.PNG, 100, out) }.toByteArray()
            val target = ChatTarget(model.connection!!.id, SampleIds.STUDIO, SampleIds.GENERAL, row.threadId)
            var token = ""
            compose.runOnIdle {
                model.sampleTower!!.offline = true
                token = model.uploads.paste(listOf(PastedItem(UploadToken.Kind.IMAGE, read = { bytes })), target, model.workspace!!.appNpub, "message").single()
            }
            compose.onNodeWithTag("chat.composer").performTextReplacement(token)
            compose.waitUntil(10000) { model.uploads.items.value.any { it.phase is ComposerUpload.Phase.Failed } }
            val pending = model.uploads.items.value.single()
            Assert.assertTrue(pending.retryable)
            Assert.assertTrue(compose.onNodeWithTag("chat.composer").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text.contains(token))
            pending.prepared?.objectId?.let { Assert.assertNull(model.fileCache().attachment(SampleIds.STUDIO, it)) }
            compose.runOnIdle { model.sampleTower!!.offline = false; model.uploads.retry(pending.id) }
            compose.waitUntil(15000) { compose.onNodeWithTag("chat.composer").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text.contains("storage://") }
            val text = compose.onNodeWithTag("chat.composer").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text
            val id = text.substringAfter("storage://").substringBefore(')')
            Assert.assertArrayEquals(bytes, model.fileCache().attachment(SampleIds.STUDIO, id)!!.readBytes())
            compose.onNodeWithTag("chat.send").performClick()
            compose.waitUntil(15000) { compose.onAllNodesWithTag("image.stored.$id").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("image.stored.$id").assertIsDisplayed()
            instrumentation.uiAutomation.executeShellCommand("screencap -p /sdcard/Download/image110-active.png").close()
            androidx.test.espresso.Espresso.closeSoftKeyboard()
            compose.onNodeWithTag("nav.back").performClick()
            compose.waitUntil(10000) { compose.onAllNodesWithTag("chat.inbox").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("chat.inbox.rows").performScrollToNode(hasTestTag("chat.inbox.row.${row.id}"))
            compose.onNodeWithTag("chat.inbox.row.${row.id}").performClick()
            compose.waitUntil(10000) { compose.onAllNodesWithTag("image.stored.$id").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("image.stored.$id").assertIsDisplayed()
            compose.onNodeWithTag("image.stored.$id").performClick()
            instrumentation.uiAutomation.executeShellCommand("screencap -p /sdcard/Download/image110-reopen.png").close()
        }
    }
}
