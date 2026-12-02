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

/** Real Compose, AppModel, runtime/store/queue and NIP98, against isolated synthetic profile2. No live acceptance claim. */
@RunWith(AndroidJUnit4::class)
class GenericInboxDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val title = "Review the native inbox"
    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size
    private fun waitCount(tag: String, n: Int) = compose.waitUntil(30_000) { count(tag) == n }
    private fun waitFor(block: () -> Boolean) = compose.waitUntil(30_000, block)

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
                fun menu(action: String) {
                    compose.onNodeWithTag("deck.inbox.more").performClick()
                    compose.onNodeWithTag("deck.inbox.$action").performClick()
                }
                menu("done.update"); waitCount("deck.inbox.item", 0); token(1)
                compose.onNodeWithTag("deck.inbox.undo").performClick(); waitCount("deck.inbox.item", 1); token(2)
                menu("done.update"); waitCount("deck.inbox.item", 0); token(3)
                compose.onNodeWithTag("deck.inbox.dismissedToggle").performClick(); waitCount("deck.inbox.item", 1)
                menu("markUnread"); token(4); waitCount("deck.inbox.dismissedToggle", 0)
                assertNotEquals(JsonNull, fixture.state(taskId)["inbox_unread_activity_version"])
                compose.runOnIdle { model.refresh(force = true); model.section = AppSection.HOME }
                waitFor { count("home.goals") > 0 }
                compose.onNodeWithTag("home.goals").performScrollToNode(hasText(title))
                waitFor { compose.onAllNodes(hasText(title)).fetchSemanticsNodes().isNotEmpty() }
                val homeMore = hasTestTag("home.latest.more") and hasAnyAncestor(hasTestTag("home.latest.row") and hasAnyDescendant(hasText(title)))
                compose.onNode(homeMore, useUnmergedTree = true).performClick()
                compose.onNodeWithTag("home.latest.done.update").performClick(); token(5)
                compose.onNodeWithTag("home.goals").performScrollToNode(hasTestTag("home.latest.undo"))
                compose.onNodeWithTag("home.latest.undo").performClick(); token(6)
                compose.onNodeWithTag("home.goals").performScrollToNode(hasText(title))
                // Real task navigation calls AppModel.markViewed; viewed cursor is already at this source version.
                val beforeView = fixture.state(taskId)["viewed_activity_version"]
                compose.onNodeWithText(title).performClick(); token(7)
                assertEquals(beforeView, fixture.state(taskId)["viewed_activity_version"])
                assertEquals(JsonNull, fixture.state(taskId)["inbox_unread_activity_version"])
                assertTrue("No typed inbox/read write may be sent", fixture.typedWrites.isEmpty())
                assertTrue("Every v5 request uses the ephemeral native signer", fixture.signatureFailures.isEmpty())
                val writes = fixture.mutations()
                assertTrue(writes.size >= 7)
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
