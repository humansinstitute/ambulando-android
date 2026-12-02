package studio.otherstuff.ambulando.app.integration

import android.content.ContentValues
import android.graphics.Bitmap
import android.provider.MediaStore
import androidx.compose.ui.graphics.asAndroidBitmap
import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.*
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.sample.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.applyEvents
import studio.otherstuff.ambulando.core.transport.*
import java.io.File
import java.util.UUID

/** Real Compose, AppModel, runtime/store/queue and NIP98, against constructor-injected draft3. No live acceptance claim. */
@RunWith(AndroidJUnit4::class)
class GenericFileInboxDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val title = "Review the native inbox"
    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size
    private fun waitCount(tag: String, n: Int) = compose.waitUntil(30_000) { count(tag) == n }
    private fun waitFor(block: () -> Boolean) = compose.waitUntil(30_000, block)

    private fun shoot(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val tag = InstrumentationRegistry.getArguments().getString("visualTag") ?: return
        compose.waitForIdle()
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        val resolver = instrumentation.targetContext.contentResolver
        val file = "$tag-$name.png"
        resolver.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "${MediaStore.Downloads.DISPLAY_NAME} = ?", arrayOf(file))
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, file); put(MediaStore.Downloads.MIME_TYPE, "image/png")
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/ambulando-generic-inbox")
        }
        resolver.openOutputStream(requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)))!!.use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }

    @Test fun draft3HeldFileThenExactControlsAndSuccessfulCurrentPreview() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as AmbulandoApplication
        val root = File(app.cacheDir, "generic-inbox-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(app) { override fun getCacheDir() = root }
        val environment = AppEnvironment.Sample(context)
        var vaultKey: ByteArray? = null
        val identity = IdentityService(File(root, "identity/vault").also { it.parentFile!!.mkdirs() }, object : VaultSecretStore {
            override fun read() = vaultKey
            override fun write(data: ByteArray) { vaultKey = data.copyOf() }
        })
        val signer = runBlocking { identity.createIdentity("123456").npub!! }
        val sources = SampleTower(File(root, "sources")).also { it.prepare(signer) }
        val taskId = sources.work.viewStates().filter { it.string("resource_type") == "task" }.mapNotNull { it.string("resource_id") }.single { sources.work.task(it)?.string("title") == title }
        sources.work.externalTaskEdit(taskId, mapOf("description" to "Synthetic profile2 inbox fixture"))
        val fileId = sources.work.seedFile(SampleIds.GENERAL, SampleIds.SCOPE_AMBULANDO, "Exact file fixture.txt", "Exact file preview content".toByteArray(), "text/plain")
        val fixture = GenericInboxFixture(sources, signer, fileSnapshots = true).also { it.snapshotsWithheld = true }
        lateinit var model: AppModel
        @Suppress("UNCHECKED_CAST")
        val models = AmbulandoApplication::class.java.getDeclaredField("models").apply { isAccessible = true }.get(app) as MutableMap<Boolean, AppModel>
        val previous = models[true]
        instrumentation.runOnMainSync {
            model = AppModel(environment, app, AppSessionDependencies(identity, fixture, sources.events, inboxInstallation = GenericInboxFixture.draftInstallation), restoreInteractiveIdentity = false)
            models[true] = model
        }
        try {
            ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java).putExtra(AppEnvironment.SAMPLE_EXTRA, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).use {
                waitFor { model.workspaces.any { it.id == SampleIds.STUDIO } }
                compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
                waitFor { model.active?.canSend == true && model.active?.appData?.decision(AppDataFamily.RESOURCE_VIEW_STATE)?.route == AppDataRoute.GENERIC }
                compose.runOnIdle { model.selectContext(SampleIds.SCOPE_AMBULANDO, null); model.section = AppSection.DECK; model.refresh(force = true) }
                waitFor { count("deck.inbox.item") > 0 }
                compose.onNodeWithTag("deck.inbox.search").performTextReplacement("Exact file fixture")
                waitCount("deck.inbox.item", 1)
                assertEquals(0, count("deck.inbox.more"))
                assertEquals(JsonPrimitive(0), fixture.fileState(fileId)["inbox_version"])
                // A withheld exact file source must leave independent task controls usable.
                val task = runBlocking { model.store.reader.viewState(SampleIds.STUDIO, ViewStateRecord.ResourceType.TASK, taskId) }!!
                assertTrue(task.supportsInbox)
                compose.runOnIdle { model.changeInbox(task, InboxChange.MarkUnread) }
                waitFor { fixture.state(taskId)["inbox_version"] == JsonPrimitive(1) }
                fixture.snapshotsWithheld = false
                compose.runOnIdle { model.refresh(force = true) }
                waitFor { count("deck.inbox.more") == 1 && fixture.captures.get() > 0 }
                fun token(n: Int) = waitFor { fixture.fileState(fileId)["inbox_version"] == JsonPrimitive(n) }
                fun menu(action: String) {
                    compose.onNodeWithTag("deck.inbox.more").performClick()
                    compose.onNodeWithTag("deck.inbox.$action").performClick()
                }
                menu("done.update"); token(1); waitCount("deck.inbox.item", 0)
                compose.onNodeWithTag("deck.inbox.undo").performClick(); token(2); waitCount("deck.inbox.item", 1)
                menu("done.update"); token(3); waitCount("deck.inbox.item", 0)
                fixture.childDeleted = false; fixture.childRevision++ // New retained comment revision resurfaces the dismissed file.
                compose.runOnIdle { model.refresh(force = true) }
                waitCount("deck.inbox.item", 1)
                menu("done.update"); token(4); waitCount("deck.inbox.item", 0)
                fixture.childDeleted = true; fixture.childRevision++ // A tombstone revision also resurfaces it exactly.
                compose.runOnIdle { model.refresh(force = true) }
                waitCount("deck.inbox.item", 1)
                fixture.snapshotsWithheld = true
                runBlocking { model.sync.applyEvents(listOf(studio.otherstuff.ambulando.core.transport.TowerEvent(999, "fixture-file-hint", SampleIds.STUDIO, "file", fileId, "updated")), model.connection!!, model.workspace!!) }
                waitCount("deck.inbox.item", 1); waitCount("deck.inbox.more", 0)
                assertNotNull(runBlocking { model.store.reader.viewState(SampleIds.STUDIO, ViewStateRecord.ResourceType.FILE, fileId) }?.inboxDismissedActivityVersion)
                fixture.snapshotsWithheld = false
                compose.runOnIdle { model.refresh(force = true) }
                waitCount("deck.inbox.more", 1)
                // New comment/tombstone activity is already unread. Mark it read before testing an explicit override.
                compose.onNodeWithTag("deck.inbox.read").performClick()
                waitFor { fixture.fileState(fileId)["viewed_activity_version"] == JsonPrimitive(fixture.activity(sources.work.files().single { it.string("id") == fileId })) }
                menu("markUnread"); token(5)
                val before = fixture.fileState(fileId)["viewed_activity_version"]
                assertNotEquals(JsonNull, fixture.fileState(fileId)["inbox_unread_activity_version"])
                shoot("file-marked-unread")
                compose.onNodeWithText("Exact file fixture.txt").performClick()
                waitFor { compose.onAllNodesWithText("Exact file preview content", substring = true).fetchSemanticsNodes().isNotEmpty() }
                token(6)
                assertEquals(before, fixture.fileState(fileId)["viewed_activity_version"])
                assertEquals(JsonNull, fixture.fileState(fileId)["inbox_unread_activity_version"])
                shoot("file-current-preview")
                assertTrue(fixture.typedWrites.isEmpty()); assertTrue(fixture.signatureFailures.isEmpty())
                assertTrue(fixture.mutations().all { it.header(AppDataApi.PROFILE_HEADER) == "3" })
                assertTrue(fixture.mutations().any { it.url.contains("/tables/file_resource_view_states/") })
                assertTrue(SourceSnapshots.approvedInstallations.isEmpty())

            }
        } finally {
            if (previous == null) models.remove(true) else models[true] = previous
            (AppModel::class.java.getDeclaredField("viewModelScope").apply { isAccessible = true }.get(model) as CoroutineScope).cancel()
            runBlocking { model.runtimes.close(); identity.lock() }
            model.sharedEngine.close(); model.catalog.close()
            vaultKey?.fill(0); root.deleteRecursively()
        }
    }
}
