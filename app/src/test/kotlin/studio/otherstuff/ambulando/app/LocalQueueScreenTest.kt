package studio.otherstuff.ambulando.app

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.chat.ComposerUpload
import studio.otherstuff.ambulando.core.chat.PastedItem
import studio.otherstuff.ambulando.core.chat.UploadToken
import studio.otherstuff.ambulando.core.crypto.IdentityService
import studio.otherstuff.ambulando.core.crypto.VaultSecretStore
import studio.otherstuff.ambulando.core.nostr.Bech32
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.sample.SampleTower
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpTransport
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Verifies Avatar -> Advanced -> See queue: offline access during failed workspace refresh,
 * safe removal of stalled signed/unsigned sends and failed uploads while protecting active sends
 * and drafts, restart persistence, and distinguishing an empty queue from a workspace sync failure.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class LocalQueueScreenTest {
    @get:Rule val compose = createComposeRule()

    private class MemoryVault : VaultSecretStore {
        private var stored: ByteArray? = null
        override fun read() = stored?.copyOf()
        override fun write(data: ByteArray) { stored = data.copyOf() }
    }

    private fun newModel(
        root: File,
        identity: IdentityService,
        tower: SampleTower,
        transport: HttpTransport,
    ): AppModel {
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication() as Context) {
            override fun getCacheDir() = File(root, "cache").also { it.mkdirs() }
        }
        lateinit var model: AppModel
        compose.runOnUiThread {
            model = AppModel(
                AppEnvironment.Sample(context),
                context,
                AppSessionDependencies(identity, transport, tower.events),
                restoreInteractiveIdentity = false,
            )
        }
        return model
    }

    private fun dispose(model: AppModel) {
        compose.runOnUiThread {
            (AppModel::class.java.getDeclaredField("viewModelScope").apply { isAccessible = true }.get(model) as CoroutineScope).cancel()
        }
        runBlocking { model.runtimes.close() }
        model.sharedEngine.close()
        model.catalog.close()
    }

    @Test fun advancedSeeQueueRemovesStalledSendAndFailedUploadAcrossRestartAndPreservesDrafts() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val root = Files.createTempDirectory("local-queue-screen").toFile()
        val vault = MemoryVault()
        val identity = IdentityService(File(root, "vault"), vault)
        val npub = runBlocking { identity.importIdentity(Bech32.encode("nsec", ByteArray(32) { 52 }), "123456").npub!! }
        val tower = SampleTower(File(root, "tower")).also { it.prepare(npub) }
        val offline = AtomicBoolean(false)
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                if (offline.get()) throw java.net.ConnectException("offline")
                return tower.send(request)
            }
        }
        var model = newModel(root, identity, tower, transport)
        try {
            compose.waitUntil(30_000) { model.workspaces.any { it.id == SampleIds.STUDIO } }
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
            compose.waitUntil(30_000) { model.workspace?.id == SampleIds.STUDIO && model.active?.validated == true && model.channels.any { it.id == SampleIds.GENERAL } }
            val c = model.connection!!
            val w = model.workspace!!
            val rt = model.active!!
            val target = ChatTarget(c.id, w.id, SampleIds.GENERAL)

            // Go offline and pause validation so workspace sync/refresh fails, then seed local queue items + draft.
            offline.set(true)
            runBlocking { rt.pause() }
            runBlocking { rt.start(foreground = true, force = true) }

            val signedBytes = byteArrayOf(1, 2, 3, 4)
            lateinit var stalledSigned: OutboxItem
            lateinit var keptUnsigned: OutboxItem
            lateinit var activeSending: OutboxItem
            runBlocking {
                stalledSigned = rt.store.writer.enqueueSend(target, c.origin, c.signerNpub, w.appNpub, "Stuck signed send", emptyList())
                rt.store.writer.freezeOutbox(stalledSigned.id, signedBytes)
                rt.store.writer.markOutbox(stalledSigned.id, OutboxState.RETRYING, error = "Waiting for workspace connection")

                keptUnsigned = rt.store.writer.enqueueSend(target, c.origin, c.signerNpub, w.appNpub, "Unrelated pending send", emptyList())

                activeSending = rt.store.writer.enqueueSend(target, c.origin, c.signerNpub, w.appNpub, "In-flight send", emptyList())
                rt.store.writer.freezeOutbox(activeSending.id, byteArrayOf(9, 9))
                rt.store.writer.claimOutboxSend(activeSending.id, byteArrayOf(9, 9))
            }

            // Stage a failed composer upload alongside user draft text that must survive upload removal.
            val pngBytes = ByteArrayOutputStream().also { out ->
                Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.RED) }.compress(Bitmap.CompressFormat.PNG, 100, out)
            }.toByteArray()
            var uploadToken = ""
            compose.runOnIdle {
                uploadToken = model.uploads.paste(listOf(PastedItem(UploadToken.Kind.IMAGE, read = { pngBytes })), target, w.appNpub, "message").single()
            }
            compose.waitUntil(10_000) { model.uploads.items.value.any { it.phase is ComposerUpload.Phase.Failed } }
            val failedUpload = model.uploads.items.value.single()
            runBlocking { rt.store.writer.saveDraft(target, Draft("Keep my draft $uploadToken", emptyList())) }

            compose.setContent {
                AmbulandoTheme {
                    NativeSettings(model, done = {})
                }
            }
            // Navigate Avatar (Settings) -> Advanced -> See queue offline while workspace is failing.
            compose.onNodeWithTag("settings.page.Advanced").performScrollTo().performClick()
            compose.onNodeWithTag("settings.advanced.queue").performClick()

            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("queue.item.outbox:${stalledSigned.id}").fetchSemanticsNodes().isNotEmpty()
            }
            // Workspace sync failure status is shown distinctly from the local queue items.
            compose.onNodeWithTag("queue.workspaceIssues").assertExists()

            // Active sending row is protected (no remove button).
            compose.onNodeWithTag("queue.item.outbox:${activeSending.id}.active").assertExists()
            compose.onNodeWithTag("queue.item.outbox:${activeSending.id}.remove").assertDoesNotExist()

            // Signed stalled send requires explicit uncertain-delivery confirmation.
            compose.onNodeWithTag("queue.item.outbox:${stalledSigned.id}.remove").performScrollTo().performClick()
            compose.onNodeWithText("may already have been delivered", substring = true).assertExists()
            compose.onNodeWithTag("queue.keep").performClick()
            compose.onNodeWithTag("queue.item.outbox:${stalledSigned.id}").assertExists()

            compose.onNodeWithTag("queue.item.outbox:${stalledSigned.id}.remove").performScrollTo().performClick()
            compose.onNodeWithTag("queue.confirmRemove").performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("queue.item.outbox:${stalledSigned.id}").fetchSemanticsNodes().isEmpty()
            }

            // Failed composer upload can be removed while keeping draft text and unrelated queued sends.
            compose.onNodeWithTag("queue.item.upload:${failedUpload.id}.remove").performScrollTo().performClick()
            compose.onNodeWithTag("queue.confirmRemove").performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("queue.item.upload:${failedUpload.id}").fetchSemanticsNodes().isEmpty()
            }

            // Verify draft text preserved (token stripped), unrelated send preserved, removed items gone.
            runBlocking {
                assertNull(rt.store.reader.outboxItem(stalledSigned.id))
                assertEquals("Unrelated pending send", rt.store.reader.outboxItem(keptUnsigned.id)?.body)
                val savedDraft = rt.store.reader.draft(target)?.text?.trim()
                assertEquals("Keep my draft", savedDraft)
            }

            // Restart app offline and verify removed items stay gone and remaining queue item is still visible.
            dispose(model)
            val restartedIdentity = IdentityService(File(root, "vault"), vault)
            runBlocking { restartedIdentity.unlock("123456") }
            model = newModel(root, restartedIdentity, tower, transport)
            compose.waitUntil(15_000) { model.active != null }
            val restarted = model.active!!
            runBlocking {
                assertNull(restarted.store.reader.outboxItem(stalledSigned.id))
                assertEquals("Unrelated pending send", restarted.store.reader.outboxItem(keptUnsigned.id)?.body)
                assertEquals("Keep my draft", restarted.store.reader.draft(target)?.text?.trim())
                assertTrue(restarted.uploads.inspectPending(c.id, w.id, w.appNpub).isEmpty())
            }
        } finally {
            dispose(model)
            Dispatchers.resetMain()
            root.deleteRecursively()
        }
    }

    @Test fun emptyQueueClearlyDistinguishesWorkspaceSyncFailureFromEmptySendQueue() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val root = Files.createTempDirectory("local-queue-empty").toFile()
        val vault = MemoryVault()
        val identity = IdentityService(File(root, "vault"), vault)
        val npub = runBlocking { identity.importIdentity(Bech32.encode("nsec", ByteArray(32) { 53 }), "123456").npub!! }
        val tower = SampleTower(File(root, "tower")).also { it.prepare(npub) }
        val failWorkspace = AtomicBoolean(false)
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                if (failWorkspace.get()) return HttpResponse(500, """{"code":"server_error"}""".toByteArray())
                return tower.send(request)
            }
        }
        val model = newModel(root, identity, tower, transport)
        try {
            compose.waitUntil(30_000) { model.active?.validated == true }
            val rt = model.active!!

            // Trigger a workspace sync failure while local queue is completely empty.
            failWorkspace.set(true)
            runBlocking { rt.pause(); rt.start(foreground = true, force = true); rt.awaitStarted() }

            compose.setContent {
                AmbulandoTheme {
                    LocalQueueScreen(model, onBack = {})
                }
            }
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("queue.empty").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithTag("queue.workspaceIssues").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("queue.empty").assertTextContains("separate from your send queue", substring = true)

            // Recover workspace: empty queue remains empty without sync failure notice.
            failWorkspace.set(false)
            runBlocking { rt.start(foreground = true, force = true); rt.awaitStarted(); model.sharedEngine.waitUntilIdle() }
            compose.waitUntil(15_000) {
                compose.onAllNodesWithTag("queue.workspaceIssues").fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithTag("queue.empty").assertTextContains("No messages or uploads are waiting to send", substring = true)
        } finally {
            dispose(model)
            Dispatchers.resetMain()
            root.deleteRecursively()
        }
    }
}
