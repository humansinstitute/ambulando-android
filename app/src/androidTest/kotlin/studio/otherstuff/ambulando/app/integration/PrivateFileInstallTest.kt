package studio.otherstuff.ambulando.app.integration

import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import studio.otherstuff.ambulando.app.*
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.transport.*
import java.util.UUID
import studio.otherstuff.ambulando.core.store.cacheVerifiedArtefact
import studio.otherstuff.ambulando.core.browser.PrivateSite

class PrivateFileInstallTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun channelFileTrustAppsAndAlias() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG)
        val input = context.cacheDir.resolve("deployment.zip")
        org.junit.Assume.assumeTrue(input.exists())
        val bytes = input.readBytes()
        val site = PrivateSite.verify(bytes,input.length(),InstrumentationRegistry.getArguments().getString("digest"))
        val intent = Intent(context,MainActivity::class.java).putExtra(AppEnvironment.SAMPLE_EXTRA,true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<MainActivity>(intent).use {
            val application = context.applicationContext as AmbulandoApplication
            compose.waitUntil(30000) { application.activeModel?.workspaces?.size == 2 }
            val model = application.activeModel!!
            check(model.environment.isSample)
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
            compose.waitUntil(30000) { model.channels.any { it.id == SampleIds.GENERAL } && model.active?.canSend == true }
            val w = model.workspace!!
            val channel = model.channels.first { it.id == SampleIds.GENERAL }
            val name = "${UUID.randomUUID()}.zip"
            val fixture = requireNotNull(model.sampleTower).work
            val id = fixture.seedFile(channel.id,channel.scopeId,name,bytes,"application/zip")
            val file = FileRecord.parse(fixture.files().single { it.string("id") == id })
            check(file.workspaceId == w.id)
            runBlocking { model.store.writer.cacheVerifiedArtefact(file) { true } }
            compose.runOnIdle {
                model.selectContext(file.scopeId,file.channelId)
                model.section = AppSection.FILES
            }
            fun tap(label: String) {
                compose.waitUntil(15000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
                val node = compose.onNodeWithText(label)
                if (label == name || label == "Install private NSite" || label == site.manifest.alias) node.performScrollTo()
                node.performClick()
            }
            tap(name)
            tap("Install private NSite")
            tap("Cancel")
            assertTrue(model.browser.installations.none { it.file == file.id })
            tap("Install private NSite")
            tap("Trust and install")
            compose.waitUntil(10000) { model.browser.installations.any { it.file == file.id } }
            compose.runOnIdle { model.section = AppSection.TOOLBOX }
            tap(site.manifest.alias)
            compose.waitUntil(10000) { model.browser.selected?.site?.file == file.id }
            compose.runOnIdle {
                val tab = model.browser.selected!!
                model.browser.handleLink("https://${site.manifest.alias}/")
                assertSame(tab,model.browser.selected)
                model.browser.hide()
            }
            val original = model.browser.installations.single { it.file == file.id }
            assertNotNull(original.installation)
            compose.onNodeWithTag("apps.manage").performScrollTo().performClick()
            compose.onNodeWithText("Remove from Apps").performScrollTo().performClick()
            compose.waitUntil(10000) {
                original !in model.browser.installations && model.browser.tabs.none { it.site == original } &&
                    !original.archive(model.environment.baseDir).exists()
            }
            compose.runOnIdle { model.section = AppSection.FILES }
            compose.waitUntil(15000) {
                compose.onAllNodesWithText("Install private NSite").fetchSemanticsNodes().isNotEmpty() ||
                    compose.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty()
            }
            if (compose.onAllNodesWithText("Install private NSite").fetchSemanticsNodes().isEmpty()) tap(name)
            tap("Install private NSite")
            tap("Trust and install")
            compose.waitUntil(10000) { model.browser.installations.any { it.file == file.id } }
            val fresh = model.browser.installations.single { it.file == file.id }
            assertNotEquals(original.profile,fresh.profile)
            assertEquals(original.digest,fresh.digest)
        }
    }
}
