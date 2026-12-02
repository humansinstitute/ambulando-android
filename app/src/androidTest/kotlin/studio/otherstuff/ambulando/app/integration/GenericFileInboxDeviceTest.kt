package studio.otherstuff.ambulando.app.integration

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

/** File cards use the ordinary file record's row_version as the activity token, through the same profile-2 CAS as other kinds. Synthetic fixture, no live claim. */
@RunWith(AndroidJUnit4::class)
class GenericFileInboxDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val name = "Exact file fixture.txt"
    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size
    private fun waitCount(tag: String, n: Int) = compose.waitUntil(30_000) { count(tag) == n }
    private fun waitFor(block: () -> Boolean) = compose.waitUntil(30_000, block)

    @Test fun fileControlsUseTheRecordRowVersionAndANewRevisionResurfaces() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as AmbulandoApplication
        val root = File(app.cacheDir, "generic-file-inbox-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(app) { override fun getCacheDir() = root }
        val environment = AppEnvironment.Sample(context)
        var vaultKey: ByteArray? = null
        val identity = IdentityService(File(root, "identity/vault").also { it.parentFile!!.mkdirs() }, object : VaultSecretStore {
            override fun read() = vaultKey
            override fun write(data: ByteArray) { vaultKey = data.copyOf() }
        })
        val signer = runBlocking { identity.createIdentity("123456").npub!! }
        val sources = SampleTower(File(root, "sources")).also { it.prepare(signer) }
        val fileId = sources.work.seedFile(SampleIds.GENERAL, SampleIds.SCOPE_AMBULANDO, name, "Exact file preview content".toByteArray(), "text/plain")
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
                compose.onNodeWithTag("deck.inbox.search").performTextReplacement("Exact file fixture")
                waitCount("deck.inbox.item", 1)
                fun rowVersion() = sources.work.files().single { it.string("id") == fileId }["row_version"]!!.jsonPrimitive.content
                fun dismissedThrough() = fixture.fileState(fileId)["inbox_dismissed_activity_version"]
                fun menu(action: String) {
                    compose.onNodeWithTag("deck.inbox.more").performClick()
                    compose.onNodeWithTag("deck.inbox.$action").performClick()
                }
                val shown = runBlocking { model.store.reader.viewState(SampleIds.STUDIO, ViewStateRecord.ResourceType.FILE, fileId) }!!
                assertEquals(rowVersion().toLong(), shown.activityVersion)
                menu("done.update"); waitCount("deck.inbox.item", 0)
                waitFor { dismissedThrough() == JsonPrimitive(rowVersion()) }
                compose.onNodeWithTag("deck.inbox.undo").performClick(); waitCount("deck.inbox.item", 1)
                waitFor { dismissedThrough() == JsonNull }
                menu("done.update"); waitCount("deck.inbox.item", 0)
                waitFor { dismissedThrough() == JsonPrimitive(rowVersion()) }
                val first = rowVersion()
                // A new revision (the file record's row_version moves) resurfaces the dismissed card; the old cursor stays as written.
                sources.work.externalFilePolicy(fileId, metadata = buildJsonObject { put("revision", "two") })
                assertNotEquals(first, rowVersion())
                compose.runOnIdle { model.refresh(force = true) }
                waitCount("deck.inbox.item", 1)
                assertEquals(JsonPrimitive(first), dismissedThrough())
                menu("done.update"); waitCount("deck.inbox.item", 0)
                waitFor { dismissedThrough() == JsonPrimitive(rowVersion()) }
                compose.onNodeWithTag("deck.inbox.dismissedToggle").performClick(); waitCount("deck.inbox.item", 1)
                menu("markUnread")
                waitFor { fixture.fileState(fileId)["inbox_unread_activity_version"] == JsonPrimitive(rowVersion()) }
                assertTrue("No typed inbox/read write may be sent", fixture.typedWrites.isEmpty())
                assertTrue(fixture.signatureFailures.isEmpty())
                val writes = fixture.mutations()
                assertTrue(writes.isNotEmpty() && writes.all { it.header(AppDataApi.PROFILE_HEADER) == "2" && it.url.contains("/tables/file_resource_view_states/") })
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
