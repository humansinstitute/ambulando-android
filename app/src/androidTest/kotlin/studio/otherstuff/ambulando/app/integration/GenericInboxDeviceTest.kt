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
import studio.otherstuff.ambulando.core.transport.*
import java.io.File
import java.util.UUID

/** Real Compose, AppModel, runtime/store/queue and NIP98, against isolated synthetic profile2. No live acceptance claim. */
@RunWith(AndroidJUnit4::class)
class GenericInboxDeviceTest {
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

    @Test fun profile2HomeDeckControlsAndActualViewUseOnlyGenericCas() {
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
        val fixture = GenericInboxFixture(sources, signer)
        lateinit var model: AppModel
        @Suppress("UNCHECKED_CAST")
        val models = AmbulandoApplication::class.java.getDeclaredField("models").apply { isAccessible = true }.get(app) as MutableMap<Boolean, AppModel>
        val previous = models[true]
        instrumentation.runOnMainSync {
            model = AppModel(environment, app, AppSessionDependencies(identity, fixture, sources.events), restoreInteractiveIdentity = false)
            models[true] = model
        }
        try {
            ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java).putExtra(AppEnvironment.SAMPLE_EXTRA, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).use {
                waitFor { model.workspaces.any { it.id == SampleIds.STUDIO } }
                compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
                waitFor { model.active?.canSend == true && model.active?.appData?.decision(AppDataFamily.RESOURCE_VIEW_STATE)?.route == AppDataRoute.GENERIC }
                compose.runOnIdle { model.selectContext(SampleIds.SCOPE_AMBULANDO, null); model.section = AppSection.DECK; model.refresh(force = true) }
                waitFor { count("deck.inbox.item") > 0 }
                compose.onNodeWithTag("deck.inbox.search").performTextReplacement(title)
                waitCount("deck.inbox.item", 1)
                fun token(n: Int) = waitFor { fixture.state(taskId)["inbox_version"] == JsonPrimitive(n) }
                fun action(action: String) {
                    compose.onNodeWithTag("deck.inbox.$action").performScrollTo().performClick()
                }
                action("done.update"); waitCount("deck.inbox.item", 0); token(1)
                compose.onNodeWithTag("deck.inbox.undo").performClick(); waitCount("deck.inbox.item", 1); token(2)
                action("done.update"); waitCount("deck.inbox.item", 0); token(3)
                compose.onNodeWithTag("deck.inbox.dismissedToggle").performClick(); waitCount("deck.inbox.item", 1)
                action("markUnread"); token(4); waitCount("deck.inbox.dismissedToggle", 0)
                assertNotEquals(JsonNull, fixture.state(taskId)["inbox_unread_activity_version"])
                shoot("deck-marked-unread")
                compose.runOnIdle { model.refresh(force = true); model.section = AppSection.HOME }
                waitFor { count("home.goals") > 0 }
                compose.onNodeWithTag("home.goals").performScrollToNode(hasText(title))
                waitFor { compose.onAllNodes(hasText(title)).fetchSemanticsNodes().isNotEmpty() }
                val homePin = hasTestTag("deck.pin") and
                    hasAnyAncestor(hasTestTag("home.latest.row") and hasAnyDescendant(hasText(title)))
                compose.onNode(homePin, useUnmergedTree = true).performScrollTo().assertIsDisplayed().performClick()
                fun savedPin() = runBlocking { model.store.reader.pin(model.connection!!.id, SampleIds.STUDIO,
                    studio.otherstuff.ambulando.core.surfaces.PinRecord.ResourceType.TASK, taskId)?.pinned }
                waitFor { savedPin() == true }
                compose.onNode(homePin, useUnmergedTree = true).assertContentDescriptionEquals("Unpin $title").performClick()
                waitFor { savedPin() == false }
                shoot("home-marked-unread")
                val homeDone = hasTestTag("home.latest.done.update") and
                    hasAnyAncestor(hasTestTag("home.latest.row") and hasAnyDescendant(hasText(title)))
                compose.onNode(homeDone, useUnmergedTree = true).performScrollTo().performClick(); token(5)
                compose.onNodeWithTag("home.goals").performScrollToNode(hasTestTag("home.latest.undo"))
                compose.onNodeWithTag("home.latest.undo").performClick(); token(6)
                compose.onNodeWithTag("home.goals").performScrollToNode(hasText(title))
                // Real task navigation calls AppModel.markViewed; viewed cursor is already at this source version.
                val beforeView = fixture.state(taskId)["viewed_activity_version"]
                compose.onNodeWithText(title).performClick(); token(7)
                assertEquals(beforeView, fixture.state(taskId)["viewed_activity_version"])
                assertEquals(JsonNull, fixture.state(taskId)["inbox_unread_activity_version"])
                compose.runOnIdle { model.section = AppSection.DECK }
                waitCount("deck.inbox.item", 1)
                action("done.update"); token(8)
                // The earlier explicit "show dismissed" preference is retained when its toggle temporarily disappears.
                compose.onNodeWithTag("deck.inbox.dismissedToggle").performClick()
                waitCount("deck.inbox.item", 0)
                val dismissedThrough = fixture.state(taskId)["inbox_dismissed_activity_version"]
                sources.work.seedViewState("task", taskId, SampleIds.SCOPE_AMBULANDO, SampleIds.GENERAL,
                    activity = dismissedThrough!!.jsonPrimitive.int + 1, viewed = 0, inbox = true)
                sources.work.externalTaskEdit(taskId, mapOf("description" to "New authorized activity after dismissal"))
                compose.runOnIdle { model.refresh(force = true) }
                waitCount("deck.inbox.item", 1)
                assertEquals(dismissedThrough, fixture.state(taskId)["inbox_dismissed_activity_version"])
                assertEquals(JsonPrimitive(8), fixture.state(taskId)["inbox_version"])
                shoot("deck-new-activity")
                assertEquals("review", sources.work.task(taskId)!!.string("state"))
                assertTrue("No typed inbox/read write may be sent", fixture.typedWrites.isEmpty())
                assertTrue("Every v5 request uses the ephemeral native signer", fixture.signatureFailures.isEmpty())
                val writes = fixture.mutations().filter { it.url.contains("/tables/resource_view_states/") }
                assertTrue(writes.size >= 8)
                assertTrue(writes.all { it.method == "PATCH" && it.header(AppDataApi.PROFILE_HEADER) == "2" })
                assertEquals(writes.size, writes.map { Json.parseToJsonElement(it.body!!.decodeToString()).jsonObject["client_mutation_id"] }.toSet().size)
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
