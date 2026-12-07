package studio.otherstuff.ambulando.app

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.*
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.appdata.FreshCoreCanonicalIds
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.inbox.PersonalInboxKeys
import studio.otherstuff.ambulando.core.nostr.Bech32
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.sample.SampleTower
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.ChannelRecord
import studio.otherstuff.ambulando.core.transport.ScopeRecord
import java.io.File
import java.nio.file.Files

/**
 * The connected Inbox host captures the exact runtime (boundary, partition, scoped scheduler) when the person taps,
 * before the queued action runs. A workspace switch landing in between must not write the capture into the store now
 * in front. Synthetic Tower; the workspace has no verified generic installation, so the capture stays queued locally.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ConnectedPersonalInboxBoundaryTest {
    @get:Rule val compose = createComposeRule()
    private class Memory : VaultSecretStore {
        private var data: ByteArray? = null
        override fun read() = data?.copyOf()
        override fun write(bytes: ByteArray) { data = bytes.copyOf() }
    }
    // Main state stays on Android's looper; pre-composition waits must explicitly drain its Robolectric queue.
    private fun awaitModel(timeoutMillis: Long, condition: () -> Boolean) {
        compose.waitUntil(timeoutMillis) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            condition()
        }
    }

    /** Sample app with Studio in front and, when [text] is given, the Inbox capture modal open with it typed. */
    private fun withStudioCapture(text: String?, block: (model: AppModel, studio: studio.otherstuff.ambulando.core.workspaces.WorkspaceRuntime, npub: String) -> Unit) {
        Dispatchers.setMain(android.os.Handler(android.os.Looper.getMainLooper()).asCoroutineDispatcher())
        val root = Files.createTempDirectory("inbox-boundary-ui").toFile()
        val base = RuntimeEnvironment.getApplication() as Context
        val context = object : ContextWrapper(base) { override fun getCacheDir() = File(root, "cache").also { it.mkdirs() } }
        val identity = IdentityService(File(root, "vault"), Memory())
        val npub = runBlocking { identity.importIdentity(Bech32.encode("nsec", ByteArray(32) { 31 }), "123456").npub!! }
        val tower = SampleTower(File(root, "tower")).also { it.prepare(npub) }
        lateinit var model: AppModel
        compose.runOnUiThread { model = AppModel(AppEnvironment.Sample(context), context, AppSessionDependencies(identity, tower, tower.events), restoreInteractiveIdentity = false) }
        try {
            awaitModel(30_000) { model.active?.validated == true }
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
            awaitModel(10_000) { model.workspace?.id == SampleIds.STUDIO && model.active?.validated == true }
            val studio = model.active!!
            compose.setContent { AmbulandoTheme { AmbulandoApp(model) } }
            if (text != null) {
                compose.runOnIdle { model.pendingQuickCapture = true }
                awaitModel(10_000) { compose.onAllNodesWithTag("inbox.capture.input").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("inbox.capture.input").performTextInput(text)
            }
            block(model, studio, npub)
        } finally {
            compose.mainClock.autoAdvance = true
            compose.runOnUiThread { (AppModel::class.java.getDeclaredField("viewModelScope").apply { isAccessible = true }.get(model) as CoroutineScope).cancel() }
            runBlocking { model.runtimes.close() }; model.sharedEngine.close(); model.catalog.close()
            Dispatchers.resetMain()
            root.deleteRecursively()
        }
    }

    @Test fun normalNavigationShowsInboxOnlyAsItsShortcut() = withStudioCapture(null) { model, studio, npub ->
        val inboxScope = FreshCoreCanonicalIds.personalInboxScope(SampleIds.STUDIO, studio.workspace.appNpub)
        val inboxChannel = FreshCoreCanonicalIds.personalInboxChannel(SampleIds.STUDIO, studio.workspace.appNpub, npub)
        runBlocking {
            studio.store.writer.upsertScopes(SampleIds.STUDIO, listOf(ScopeRecord(SampleIds.STUDIO, inboxScope, "Inbox", kind = "custom", updatedAt = "")), complete = false)
            studio.store.writer.upsertChannels(SampleIds.STUDIO, inboxScope, listOf(ChannelRecord(SampleIds.STUDIO, inboxChannel, inboxScope, npub, kind = "system", updatedAt = "")), complete = false)
        }
        // Stored and synced as usual; only the navigation presentation leaves them out.
        awaitModel(10_000) { model.scopes.isNotEmpty() && runBlocking { studio.store.reader.scopes(SampleIds.STUDIO) }.any { it.id == inboxScope } }
        Thread.sleep(300); org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        Assert.assertTrue(model.scopes.none { it.id == inboxScope }); Assert.assertTrue(model.channels.none { it.id == inboxChannel })
        compose.onNodeWithTag("sidebar.open").performClick()
        awaitModel(10_000) { compose.onAllNodesWithTag("sidebar.inbox").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("sidebar.scope.Inbox").assertCountEquals(0)
        compose.onAllNodesWithText(npub).assertCountEquals(0)
        // Deck and pickers present model.scopes: ordinary scopes remain, only the canonical Inbox scope is left out.
        Assert.assertTrue(model.scopes.map { it.name }.containsAll(listOf("Operations", "Ambulando")))
    }

    @Test fun aFailedLocalSaveKeepsTheModalAndTheThought() = withStudioCapture("Thought that must not vanish") { _, studio, npub ->
        // Only the Inbox write fails (as on a full disk); the rest of the partition keeps working.
        androidx.sqlite.driver.bundled.BundledSQLiteDriver().open(studio.store.path).let { connection ->
            connection.prepare("CREATE TRIGGER inbox_save_fails BEFORE INSERT ON personal_inbox_outbox BEGIN SELECT RAISE(ABORT, 'Simulated storage failure'); END").use { it.step() }
            connection.close()
        }
        compose.onNodeWithTag("inbox.capture.submit").performClick()
        awaitModel(10_000) { compose.onAllNodesWithTag("inbox.capture.error").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("inbox.capture.modal").assertIsDisplayed()
        compose.onNodeWithTag("inbox.capture.input").assertTextContains("Thought that must not vanish")
        compose.onNodeWithTag("inbox.capture.submit").assertIsEnabled()
        // Nothing partial was stored: the capture and its operation commit together or not at all.
        Assert.assertTrue(runBlocking { studio.store.reader.retryablePersonalInboxOutbox(SampleIds.STUDIO, includeFailed = true) }.isEmpty())
        Assert.assertTrue(runBlocking { studio.store.reader.personalInboxActiveCards(PersonalInboxKeys.of(SampleIds.STUDIO, studio.workspace.appNpub, npub), emptyMap()) }.isEmpty())
    }

    @Test fun captureQueuedJustBeforeAWorkspaceSwitchStaysInItsOriginalPartition() = withStudioCapture("Thought captured in Studio") { model, studio, npub ->
        // Freeze recomposition: the Inbox on screen (and its captured runtime) is still Studio's while the model
        // switches to Lab underneath it. The tap then queues its action with Lab already in front.
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        val lab = model.workspaces.first { it.id == SampleIds.LAB }
        compose.runOnUiThread { model.selectWorkspace(lab) }
        val deadline = System.currentTimeMillis() + 10_000
        while (!(model.workspace?.id == SampleIds.LAB && model.active !== studio && model.active != null)) {
            check(System.currentTimeMillis() < deadline) { "Lab never came to the front" }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        Assert.assertEquals(SampleIds.LAB, model.workspace?.id)
        // The semantics click runs the button's onClick synchronously; a pointer gesture would need a frame.
        compose.onNodeWithTag("inbox.capture.submit").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        compose.mainClock.autoAdvance = true
        val labRuntime = model.active!!
        awaitModel(10_000) { runBlocking { studio.store.reader.retryablePersonalInboxOutbox(SampleIds.STUDIO, includeFailed = true) }.isNotEmpty() }

        val queued = runBlocking { studio.store.reader.retryablePersonalInboxOutbox(SampleIds.STUDIO, includeFailed = true) }.single()
        Assert.assertEquals(SampleIds.STUDIO, queued.workspaceId)
        Assert.assertTrue(queued.payloadJson.contains("Thought captured in Studio"))
        val studioCard = runBlocking { studio.store.reader.personalInboxActiveCards(PersonalInboxKeys.of(SampleIds.STUDIO, studio.workspace.appNpub, npub), emptyMap()) }.single()
        Assert.assertEquals(
            FreshCoreCanonicalIds.personalInboxChannel(SampleIds.STUDIO, studio.workspace.appNpub, npub),
            studioCard.capture.channelId,
        )
        Assert.assertNotEquals(studio.store.path, labRuntime.store.path)
        Assert.assertTrue(runBlocking { labRuntime.store.reader.retryablePersonalInboxOutbox(SampleIds.LAB, includeFailed = true) }.isEmpty())
        Assert.assertTrue(runBlocking { labRuntime.store.reader.retryablePersonalInboxOutbox(SampleIds.STUDIO, includeFailed = true) }.isEmpty())
        Assert.assertTrue(runBlocking { labRuntime.store.reader.personalInboxActiveCards(PersonalInboxKeys.of(SampleIds.LAB, labRuntime.workspace.appNpub, npub), emptyMap()) }.isEmpty())
    }
}
