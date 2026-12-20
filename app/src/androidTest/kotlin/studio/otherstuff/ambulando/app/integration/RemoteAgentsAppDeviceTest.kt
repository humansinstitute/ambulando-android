package studio.otherstuff.ambulando.app.integration

import android.content.ContextWrapper
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import studio.otherstuff.ambulando.app.*
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.crypto.IdentityService
import studio.otherstuff.ambulando.core.crypto.VaultSecretStore
import studio.otherstuff.ambulando.core.nostr.Bech32
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.sample.SampleTower
import studio.otherstuff.ambulando.core.store.*
import java.io.File

/**
 * The real Agents screen in the full app with the bundled storage 7 profile loaded. The sample Tower's workspace owner
 * is a synthetic key, so this signer is a plain member: the remote agent section must stay hidden (no disclosure, no
 * writes). The owner and Chief of Staff paths run in [studio.otherstuff.ambulando.app.RemoteAgentsDeviceTest].
 */
class RemoteAgentsAppDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun aMemberWithoutAGrantSeesNoRemoteAgentSectionWithTheProfileBundled() {
        assertNotNull(studio.otherstuff.ambulando.core.agentconfig.AgentConfigProfile.bundled)
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(base.noBackupFilesDir, "remote-agents-app").apply { deleteRecursively(); mkdirs() }
        val context = object : ContextWrapper(base) {
            override fun getNoBackupFilesDir() = root
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        }
        val environment = AppEnvironment.Production(context)
        val identity = IdentityService(File(root, "vault"), object : VaultSecretStore {
            private var data: ByteArray? = null
            override fun read() = data?.copyOf()
            override fun write(bytes: ByteArray) { data = bytes.copyOf() }
        })
        val npub = runBlocking { identity.importIdentity(Bech32.encode("nsec", ByteArray(32) { 29 }), "123456").npub!! }
        val tower = SampleTower(File(root, "tower")).also { it.prepare(npub) }
        lateinit var model: AppModel
        compose.runOnUiThread {
            model = AppModel(environment, context, AppSessionDependencies(identity, tower, tower.events), restoreInteractiveIdentity = false)
        }
        try {
            compose.waitUntil(10_000) { model.identityState != null }
            runBlocking { withContext(Dispatchers.Main) { model.connect(tower.origin.url) } }
            compose.waitUntil(30_000) { model.entries.any { it.workspace.id == SampleIds.STUDIO } }
            compose.runOnIdle {
                val entry = model.entries.first { it.workspace.id == SampleIds.STUDIO }
                model.setWorkspaceEnabled(entry, true)
                model.openWorkspace(entry, null, null)
            }
            compose.waitUntil(30_000) { model.workspace?.id == SampleIds.STUDIO && model.active?.validated == true }
            val owner = model.active!!.workspace.ownerNpub == model.active!!.boundary.signerNpub
            assertEquals(false, owner)
            compose.setContent { AmbulandoTheme { AmbulandoApp(model) } }
            compose.runOnIdle { model.section = AppSection.AGENTS }
            compose.onNodeWithTag("agents.filter.mine").assertIsDisplayed()
            if (owner) {
                compose.waitUntil(30_000) { compose.onAllNodes(hasTestTag("agents.remote.note")).fetchSemanticsNodes().any {
                    it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.joinToString()?.let { t -> t.isNotBlank() && t != "Loading…" } == true } }
                compose.onNodeWithText("Set up from here").assertExists()
                compose.onNodeWithTag("agents.remote.create").assertIsNotEnabled()
            } else {
                compose.waitForIdle()
                compose.onNodeWithText("Set up from here").assertDoesNotExist()
            }
            android.util.Log.i("RemoteAgentsApp", "owner=$owner note=" + compose.onAllNodes(hasTestTag("agents.remote.note")).fetchSemanticsNodes()
                .joinToString { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.joinToString().orEmpty() })
        } finally {
            compose.runOnUiThread {
                (AppModel::class.java.getDeclaredField("viewModelScope").apply { isAccessible = true }.get(model) as CoroutineScope).cancel()
            }
            runBlocking { model.runtimes.close() }
            model.sharedEngine.close()
            model.catalog.close()
            root.deleteRecursively()
        }
    }
}
