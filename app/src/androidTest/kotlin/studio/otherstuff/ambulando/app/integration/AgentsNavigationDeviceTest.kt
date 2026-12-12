package studio.otherstuff.ambulando.app.integration

import android.content.ContextWrapper
import androidx.compose.ui.test.*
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

class AgentsNavigationDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun fresh() = checkNavigation(existing = false, hidden = false)
    @Test fun upgrade() = checkNavigation(existing = true, hidden = false)
    @Test fun explicitOff() = checkNavigation(existing = true, hidden = true)

    private fun checkNavigation(existing: Boolean, hidden: Boolean) {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(base.noBackupFilesDir, "agents-navigation-$existing-$hidden").apply { mkdirs() }
        val context = object : ContextWrapper(base) {
            override fun getNoBackupFilesDir() = root
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        }
        // Sample mode suppresses account agents. Use the real account path with isolated storage and fake I/O.
        val environment = AppEnvironment.Production(context)
        val phase = InstrumentationRegistry.getArguments().getString("agentsPhase")
        if (existing) {
            LocalStore(environment.storeFile.parentFile!!).use { store ->
                runBlocking {
                    if (phase != "verify") {
                        store.writer.setState("settings.chat", "false")
                        store.writer.setState("settings.context", "true")
                        store.writer.setState("settings.agents", if (hidden) "false" else null)
                    }
                    assertEquals("false", store.reader.state("settings.chat"))
                    assertEquals("true", store.reader.state("settings.context"))
                    assertEquals(if (hidden) "false" else null, store.reader.state("settings.agents"))
                }
            }
            if (phase == "seed") return
        }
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
            val boundary = model.activeBoundaryId
            assertEquals(!existing, model.showChat)
            assertEquals(existing, model.showContext)
            assertEquals(!hidden, model.showAgents)
            compose.setContent { AmbulandoTheme { AmbulandoApp(model) } }
            val width = base.resources.configuration.screenWidthDp
            val tablet = width >= 760
            if (tablet) compose.onNodeWithTag("tablet.sidebar").assertIsDisplayed()
            else compose.onNodeWithTag("sidebar.open").assertIsDisplayed().performTouchInput { click() }
            compose.onNodeWithTag("sidebar.apps").assertIsDisplayed()
            val target = if (tablet) hasTestTag("section.agents") and hasAnyAncestor(hasTestTag("tablet.sidebar"))
                         else hasTestTag("sidebar.agents")
            if (hidden) {
                compose.onNodeWithTag("sidebar.agents").assertDoesNotExist()
                compose.onNodeWithTag("section.agents").assertDoesNotExist()
                return
            }
            if (tablet) compose.onNodeWithTag("sidebar.agents").assertDoesNotExist()
            val row = compose.onNode(target).assertIsDisplayed().assertTextEquals("Agents")
            val start = System.nanoTime()
            row.performTouchInput { click() }
            compose.onNodeWithText("My agents across machines").assertIsDisplayed()
            if (!tablet) compose.onNodeWithTag("sidebar.backdrop").assertDoesNotExist()
            assertEquals(AppSection.AGENTS, model.section)
            assertEquals(boundary, model.activeBoundaryId)
            assertEquals(npub, model.connection?.signerNpub)
            android.util.Log.i("AgentsNav", "width=$width existing=$existing tapToAssertionMs=${(System.nanoTime()-start)/1_000_000}")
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
