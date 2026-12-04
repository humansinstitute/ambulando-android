package studio.otherstuff.ambulando.app

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.*
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.nostr.Bech32
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.sample.SampleTower
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import java.io.File
import java.nio.file.Files

/**
 * Remote artefact preparation for one Send never holds another conversation's (or the same conversation's newer)
 * durable draft, and the earlier send never deletes what was typed after it was pressed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ComposerIsolationTest {
    @get:Rule val compose = createComposeRule()
    private class Memory : VaultSecretStore {
        private var data: ByteArray? = null
        override fun read() = data?.copyOf()
        override fun write(bytes: ByteArray) { data = bytes.copyOf() }
    }

    private lateinit var root: File
    private lateinit var model: AppModel

    @Before fun open() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        compose.setContent { androidx.compose.material3.Text("Composer isolation fixture") }
        root = Files.createTempDirectory("composer-isolation").toFile()
        val base = RuntimeEnvironment.getApplication() as Context
        val context = object : ContextWrapper(base) { override fun getCacheDir() = File(root, "cache").also { it.mkdirs() } }
        val identity = IdentityService(File(root, "vault"), Memory())
        val npub = runBlocking { identity.importIdentity(Bech32.encode("nsec", ByteArray(32) { 31 }), "123456").npub!! }
        val tower = SampleTower(File(root, "tower")).also { it.prepare(npub) }
        // Message creation is refused (retryable), so every queued row stays observable in the outbox with its attachments.
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse =
                if (request.method == "POST" && java.net.URI(request.url).path.matches(Regex(".*/channels/[^/]+/messages"))) HttpResponse(503, "{\"error\":\"held\"}".toByteArray())
                else tower.send(request)
        }
        compose.runOnUiThread { model = AppModel(AppEnvironment.Sample(context), context, AppSessionDependencies(identity, transport, tower.events), restoreInteractiveIdentity = false) }
        compose.waitUntil(30_000) { model.active?.validated == true }
        compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
        compose.waitUntil(10_000) { model.workspace?.id == SampleIds.STUDIO && model.active?.validated == true }
        runBlocking { model.sharedEngine.waitUntilIdle() }
    }

    @After fun close() {
        compose.runOnUiThread { (AppModel::class.java.getDeclaredField("viewModelScope").apply { isAccessible = true }.get(model) as CoroutineScope).cancel() }
        runBlocking { model.runtimes.close() }; model.sharedEngine.close(); model.catalog.close()
        Dispatchers.resetMain()
        root.deleteRecursively()
    }

    private fun target(channel: String) = ChatTarget(model.connection!!.id, SampleIds.STUDIO, channel)
    private fun draft(t: ChatTarget) = runBlocking { model.store.reader.draft(t) }
    private fun outbox(t: ChatTarget) = runBlocking { model.store.reader.outbox(t) }.map { it.body }

    /** Starts a Send whose remote artefact preparation waits for [gate]. */
    private fun heldSend(t: ChatTarget, body: String, gate: CompletableDeferred<Unit>, finished: CompletableDeferred<Unit> = CompletableDeferred(), failed: (Exception) -> Unit = {}) =
        compose.runOnIdle {
            model.send(t, body, model.connection!!, model.workspace!!, prepareArtefacts = { gate.await(); null },
                sendFinished = { finished.complete(Unit) }, sendFailed = failed) {}
        }

    @Test fun heldPreparationInOneChatDoesNotHoldAnotherChatsDraftOrSend() {
        val a = target(SampleIds.GENERAL); val b = target(SampleIds.DESIGN)
        val gate = CompletableDeferred<Unit>()
        heldSend(a, "to general", gate)
        compose.runOnIdle { model.saveDraft(b, "typed in design") }
        compose.waitUntil(3_000) { draft(b)?.text == "typed in design" }
        compose.runOnIdle { model.send(b, "to design", model.connection!!, model.workspace!!) {} }
        compose.waitUntil(3_000) { outbox(b).contains("to design") }
        Assert.assertFalse("A is still preparing", outbox(a).contains("to general"))
        gate.complete(Unit)
        compose.waitUntil(3_000) { outbox(a).contains("to general") }
    }

    @Test fun textTypedAfterSendIsKeptWhenTheEarlierSendEnqueues() {
        val a = target(SampleIds.GENERAL)
        val gate = CompletableDeferred<Unit>(); val finished = CompletableDeferred<Unit>()
        compose.runOnIdle { model.saveDraft(a, "hello") }
        heldSend(a, "hello", gate, finished)
        compose.runOnIdle { model.saveDraft(a, "hello and more") }
        compose.waitUntil(3_000) { draft(a)?.text == "hello and more" }
        gate.complete(Unit)
        compose.waitUntil(3_000) { finished.isCompleted }
        Assert.assertEquals(listOf("hello"), outbox(a))
        Assert.assertEquals("the newer draft survives the earlier send", "hello and more", draft(a)?.text)
    }

    @Test fun anAttachmentStagedDuringPreparationStaysInTheDraft() {
        val a = target(SampleIds.GENERAL)
        val gate = CompletableDeferred<Unit>(); val finished = CompletableDeferred<Unit>()
        heldSend(a, "with nothing attached", gate, finished)
        val staged = CompletableDeferred<PendingAttachment>()
        compose.runOnIdle { model.addPastedText(a, "pasted after Send") { staged.complete(it) } }
        compose.waitUntil(3_000) { staged.isCompleted && draft(a)?.attachments?.isNotEmpty() == true }
        gate.complete(Unit)
        compose.waitUntil(3_000) { finished.isCompleted }
        val sent = runBlocking { model.store.reader.outbox(a) }.single { it.body == "with nothing attached" }
        Assert.assertTrue(sent.attachments.isEmpty())
        Assert.assertEquals(listOf(runBlocking { staged.await() }.id), draft(a)!!.attachments.map { it.id })
    }

    @Test fun heldPreparationDoesNotHoldADraftOrSendInAnotherWorkspace() {
        val a = target(SampleIds.GENERAL)
        val lab = model.entries.first { it.workspace.id == SampleIds.LAB }
        compose.runOnIdle { model.setWorkspaceEnabled(lab, true) }
        compose.waitUntil(30_000) { lab.runtime?.validated == true }
        runBlocking { model.sharedEngine.waitUntilIdle() }
        val labRuntime = lab.runtime!!
        val labChannel = runBlocking { labRuntime.store.reader.channels(SampleIds.LAB) }.first { !it.accessRemoved }.id
        val other = ChatTarget(lab.connection.id, SampleIds.LAB, labChannel)
        val gate = CompletableDeferred<Unit>()
        heldSend(a, "to studio", gate)
        compose.runOnIdle { model.saveDraft(other, "typed in lab") }
        compose.waitUntil(3_000) { runBlocking { labRuntime.store.reader.draft(other) }?.text == "typed in lab" }
        compose.runOnIdle { model.send(other, "to lab", lab.connection, lab.workspace) {} }
        compose.waitUntil(3_000) { runBlocking { labRuntime.store.reader.outbox(other) }.any { it.body == "to lab" } }
        Assert.assertFalse(outbox(a).contains("to studio"))
        gate.complete(Unit)
        compose.waitUntil(3_000) { outbox(a).contains("to studio") }
    }

    @Test fun cancellingAPreparingSendQueuesNothingAndKeepsTheDraft() {
        val a = target(SampleIds.GENERAL)
        val gate = CompletableDeferred<Unit>(); val finished = CompletableDeferred<Unit>()
        compose.runOnIdle { model.saveDraft(a, "cancel me") }
        val pending = heldSend(a, "cancel me", gate, finished)
        compose.waitUntil(3_000) { draft(a)?.revision?.let { it > 0 } == true }
        compose.runOnIdle { pending.cancel() }
        compose.waitUntil(3_000) { finished.isCompleted }
        gate.complete(Unit)
        compose.runOnIdle { model.saveDraft(target(SampleIds.DESIGN), "lane still works") }
        compose.waitUntil(3_000) { draft(target(SampleIds.DESIGN))?.text == "lane still works" }
        Assert.assertTrue(outbox(a).isEmpty())
        Assert.assertEquals("cancel me", draft(a)?.text)
        // The same conversation's lane keeps working after a cancelled Send.
        compose.runOnIdle { model.send(a, "cancel me", model.connection!!, model.workspace!!) {} }
        compose.waitUntil(3_000) { outbox(a) == listOf("cancel me") }
        Assert.assertNull(draft(a))
    }

    @Test fun failedPreparationKeepsTheDraftAndReleasesOnlyThatChat() {
        val a = target(SampleIds.GENERAL)
        val gate = CompletableDeferred<Unit>(); val finished = CompletableDeferred<Unit>()
        var failure: Exception? = null
        compose.runOnIdle { model.saveDraft(a, "keep me") }
        compose.runOnIdle {
            model.send(a, "keep me", model.connection!!, model.workspace!!, prepareArtefacts = { gate.await(); error("membership removed") },
                sendFinished = { finished.complete(Unit) }, sendFailed = { failure = it }) {}
        }
        gate.complete(Unit)
        compose.waitUntil(3_000) { finished.isCompleted }
        Assert.assertEquals("membership removed", failure?.message)
        Assert.assertTrue(outbox(a).isEmpty())
        Assert.assertEquals("keep me", draft(a)?.text)
    }

    // MARK: Authority at commit, one Send per target, and the cancel boundary

    @Test fun lockDuringHeldPreparationQueuesNothingAndKeepsTheDraft() {
        val a = target(SampleIds.GENERAL)
        val gate = CompletableDeferred<Unit>(); val finished = CompletableDeferred<Unit>()
        var failure: Exception? = null
        val store = model.store
        compose.runOnIdle { model.saveDraft(a, "locked out") }
        val pending = heldSend(a, "locked out", gate, finished) { failure = it }
        compose.waitUntil(3_000) { runBlocking { store.reader.draft(a) }?.revision?.let { it > 0 } == true }
        compose.runOnIdle { model.lock() }
        compose.waitUntil(5_000) { model.identityState !is IdentityState.Unlocked }
        gate.complete(Unit)
        compose.waitUntil(5_000) { finished.isCompleted }
        Assert.assertEquals(AppModel.PendingSend.Phase.FAILED, runBlocking { pending.outcome.await() })
        Assert.assertNotNull(failure)
        Assert.assertTrue(runBlocking { store.reader.outbox(a) }.isEmpty())
        Assert.assertEquals("locked out", runBlocking { store.reader.draft(a) }?.text)
    }

    @Test fun pausingTheOriginalWorkspaceQueuesNothingThereOrInTheVisibleOne() {
        val lab = model.entries.first { it.workspace.id == SampleIds.LAB }
        compose.runOnIdle { model.setWorkspaceEnabled(lab, true) }
        compose.waitUntil(30_000) { lab.runtime?.validated == true }
        runBlocking { model.sharedEngine.waitUntilIdle() }
        val labStore = lab.runtime!!.store
        val labChannel = runBlocking { labStore.reader.channels(SampleIds.LAB) }.first { !it.accessRemoved }.id
        val other = ChatTarget(lab.connection.id, SampleIds.LAB, labChannel)
        compose.waitUntil(5_000) { model.workspace?.id == SampleIds.STUDIO }
        val gate = CompletableDeferred<Unit>(); val finished = CompletableDeferred<Unit>()
        compose.runOnIdle { model.saveDraft(other, "for the lab") }
        compose.waitUntil(3_000) { runBlocking { labStore.reader.draft(other) }?.text == "for the lab" }
        val pending = compose.runOnIdle {
            model.send(other, "for the lab", lab.connection, lab.workspace, prepareArtefacts = { gate.await(); null }, sendFinished = { finished.complete(Unit) }, sendFailed = {}) {}
        }
        compose.runOnIdle { model.setWorkspaceEnabled(lab, false) }
        gate.complete(Unit)
        compose.waitUntil(5_000) { finished.isCompleted }
        Assert.assertEquals(AppModel.PendingSend.Phase.FAILED, runBlocking { pending.outcome.await() })
        Assert.assertTrue(runBlocking { labStore.reader.outbox(other) }.isEmpty())
        Assert.assertEquals("for the lab", runBlocking { labStore.reader.draft(other) }?.text)
        Assert.assertTrue("never retargeted to the visible workspace", runBlocking { model.store.reader.outbox(target(labChannel)) }.isEmpty())
        Assert.assertTrue(outbox(target(SampleIds.GENERAL)).isEmpty())
    }

    @Test fun conversationRevokedDuringHeldPreparationQueuesNothingAndKeepsTheDraft() {
        val a = target(SampleIds.GENERAL)
        val gate = CompletableDeferred<Unit>(); val finished = CompletableDeferred<Unit>()
        var failure: Exception? = null
        compose.runOnIdle { model.saveDraft(a, "revoked") }
        val pending = heldSend(a, "revoked", gate, finished) { failure = it }
        compose.waitUntil(3_000) { draft(a)?.revision?.let { it > 0 } == true }
        runBlocking { model.store.writer.markAccessRemoved(SampleIds.STUDIO, AccessTarget.Channel(SampleIds.GENERAL)) }
        gate.complete(Unit)
        compose.waitUntil(5_000) { finished.isCompleted }
        Assert.assertEquals(AppModel.PendingSend.Phase.FAILED, runBlocking { pending.outcome.await() })
        Assert.assertTrue(failure?.message.orEmpty().contains("no longer available"))
        Assert.assertTrue(outbox(a).isEmpty())
        Assert.assertEquals("revoked", draft(a)?.text)
    }

    @Test fun aSecondSendForTheSameTargetWhilePendingIsRefused() {
        val a = target(SampleIds.GENERAL); val b = target(SampleIds.DESIGN)
        val gate = CompletableDeferred<Unit>(); val finished = CompletableDeferred<Unit>()
        val first = heldSend(a, "once", gate, finished)
        // A recreated composer (or a repeated tap) finds the same pending Send instead of starting another.
        Assert.assertSame(first, compose.runOnIdle { model.pendingSend(a, model.connection!!, model.workspace!!) })
        val second = compose.runOnIdle { model.send(a, "once", model.connection!!, model.workspace!!) {} }
        Assert.assertSame(first, second)
        // Another conversation stays independent.
        compose.runOnIdle { model.send(b, "elsewhere", model.connection!!, model.workspace!!) {} }
        compose.waitUntil(3_000) { outbox(b) == listOf("elsewhere") }
        gate.complete(Unit)
        compose.waitUntil(3_000) { finished.isCompleted }
        Assert.assertEquals(listOf("once"), outbox(a))
        Assert.assertNull(compose.runOnIdle { model.pendingSend(a, model.connection!!, model.workspace!!) })
    }

    @Test fun cancelDuringAHeldCommitIsRefusedAndTheMessageIsQueuedOnce() {
        val a = target(SampleIds.GENERAL)
        val committing = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val finished = CompletableDeferred<Unit>()
        model.sendCommitProbe = { committing.complete(Unit); release.await() }
        compose.runOnIdle { model.saveDraft(a, "too late") }
        val pending = heldSend(a, "too late", CompletableDeferred(Unit), finished)
        compose.waitUntil(3_000) { committing.isCompleted }
        Assert.assertEquals(AppModel.PendingSend.Phase.COMMITTING, pending.phase)
        Assert.assertFalse("a committing Send cannot be cancelled", compose.runOnIdle { model.cancelSend(pending) })
        Assert.assertFalse(model.notice.orEmpty().contains("Nothing was sent"))
        release.complete(Unit)
        compose.waitUntil(3_000) { finished.isCompleted }
        Assert.assertEquals(AppModel.PendingSend.Phase.ENQUEUED, runBlocking { pending.outcome.await() })
        Assert.assertEquals(listOf("too late"), outbox(a))
        Assert.assertNull(draft(a))
    }

    @Test fun cancelBeforeTheCommitClaimQueuesNothingEvenWithTheLaneHeld() {
        val a = target(SampleIds.GENERAL)
        val gate = CompletableDeferred<Unit>(); val finished = CompletableDeferred<Unit>()
        compose.runOnIdle { model.saveDraft(a, "stopped") }
        val pending = heldSend(a, "stopped", gate, finished)
        compose.waitUntil(3_000) { draft(a)?.revision?.let { it > 0 } == true }
        Assert.assertTrue(compose.runOnIdle { model.cancelSend(pending) })
        Assert.assertTrue(model.notice.orEmpty().contains("Nothing was sent"))
        gate.complete(Unit)
        compose.waitUntil(3_000) { finished.isCompleted }
        Assert.assertEquals(AppModel.PendingSend.Phase.CANCELLED, runBlocking { pending.outcome.await() })
        Assert.assertTrue(outbox(a).isEmpty())
        Assert.assertEquals("stopped", draft(a)?.text)
    }

    @Test fun aFailedCommitKeepsTheDraftAndTheLaneAlive() {
        val a = target(SampleIds.GENERAL)
        val finished = CompletableDeferred<Unit>()
        var failure: Exception? = null
        model.sendCommitProbe = { error("disk full") }
        compose.runOnIdle { model.saveDraft(a, "retry me") }
        val pending = heldSend(a, "retry me", CompletableDeferred(Unit), finished) { failure = it }
        compose.waitUntil(3_000) { finished.isCompleted }
        Assert.assertEquals(AppModel.PendingSend.Phase.FAILED, runBlocking { pending.outcome.await() })
        Assert.assertEquals("disk full", failure?.message)
        Assert.assertTrue(outbox(a).isEmpty())
        Assert.assertEquals("retry me", draft(a)?.text)
        model.sendCommitProbe = null
        compose.runOnIdle { model.saveDraft(a, "retry me now") }
        compose.waitUntil(3_000) { draft(a)?.text == "retry me now" }
        compose.runOnIdle { model.send(a, "retry me now", model.connection!!, model.workspace!!) {} }
        compose.waitUntil(3_000) { outbox(a) == listOf("retry me now") }
        Assert.assertNull(draft(a))
    }

    @Test fun identicalTextRetypedDuringPreparationSurvivesTheEarlierSend() {
        val a = target(SampleIds.GENERAL)
        val gate = CompletableDeferred<Unit>(); val finished = CompletableDeferred<Unit>()
        compose.runOnIdle { model.saveDraft(a, "same") }
        heldSend(a, "same", gate, finished)
        compose.runOnIdle { model.saveDraft(a, ""); model.saveDraft(a, "same") }
        compose.waitUntil(3_000) { draft(a)?.text == "same" && outbox(a).isEmpty() }
        gate.complete(Unit)
        compose.waitUntil(3_000) { finished.isCompleted }
        Assert.assertEquals(listOf("same"), outbox(a))
        Assert.assertEquals("a newer identical draft is never deleted by content equality", "same", draft(a)?.text)
    }
}
