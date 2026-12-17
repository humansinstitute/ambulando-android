package studio.otherstuff.ambulando.app

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.*
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import studio.otherstuff.ambulando.app.ui.nav.*
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.nostr.Bech32
import studio.otherstuff.ambulando.core.sample.SampleTower
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.store.message
import java.io.File
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ReplyReminderUiTest {
    @get:Rule val compose = createComposeRule()
    private class Memory : VaultSecretStore {
        private var data: ByteArray? = null
        override fun read() = data?.copyOf()
        override fun write(bytes: ByteArray) { data = bytes.copyOf() }
    }
    @Test fun replyMenuKeepsGetItDone() = menu(false)
    @Test fun threadMenuKeepsGetItDone() = menu(true)

    private fun menu(thread: Boolean) {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val root = Files.createTempDirectory("reminders-ui").toFile()
        val base = RuntimeEnvironment.getApplication() as Context
        val context = object : ContextWrapper(base) { override fun getCacheDir() = File(root, "cache").also { it.mkdirs() } }
        val identity = IdentityService(File(root, "vault"), Memory())
        val npub = runBlocking { identity.importIdentity(Bech32.encode("nsec", ByteArray(32) { 29 }), "123456").npub!! }
        val tower = SampleTower(File(root, "tower")).also { it.prepare(npub) }
        val source = studio.otherstuff.ambulando.core.sample.SampleIds.message(100)
        lateinit var model: AppModel
        compose.runOnUiThread { model = AppModel(AppEnvironment.Sample(context), context, AppSessionDependencies(identity, tower, tower.events), restoreInteractiveIdentity = false) }
        try {
            compose.waitUntil(30_000) { model.active?.validated == true }
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == tower.workspacesForTest() }) }
            compose.waitUntil(10_000) { model.workspace?.id == tower.workspacesForTest() && model.active?.validated == true }
            runBlocking { model.sharedEngine.waitUntilIdle() }
            val w = model.workspace!!.id
            Assert.assertEquals(tower.workspacesForTest(), w)
            compose.setContent { AmbulandoTheme { CompositionLocalProvider(LocalAppServices provides AppServices(null, {}, {}, {}, { _, _ -> }, unlocked = true, sample = true)) {
                ConnectedChat(model, studio.otherstuff.ambulando.core.sample.SampleIds.thread(39), channelOverride = studio.otherstuff.ambulando.core.sample.SampleIds.GENERAL)
            } } }
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("message.$source.actions").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("chat.messages").performScrollToNode(hasTestTag("message.$source.actions"))
            compose.onNodeWithText("Looks right on my phone").assertIsDisplayed()
            val prefix = if (thread) "thread" else "message.$source"
            compose.onNodeWithTag("$prefix.actions").performClick()
            compose.onNodeWithTag("$prefix.menu.remind").assertDoesNotExist()
            compose.onNodeWithText("Get it done").assertIsDisplayed()
        } finally {
            compose.runOnUiThread { (AppModel::class.java.getDeclaredField("viewModelScope").apply { isAccessible = true }.get(model) as CoroutineScope).cancel() }
            runBlocking { model.runtimes.close() }; model.sharedEngine.close(); model.catalog.close()
            Dispatchers.resetMain()
            root.deleteRecursively()
        }
    }
    private fun SampleTower.workspacesForTest() = studio.otherstuff.ambulando.core.sample.SampleIds.STUDIO
}
