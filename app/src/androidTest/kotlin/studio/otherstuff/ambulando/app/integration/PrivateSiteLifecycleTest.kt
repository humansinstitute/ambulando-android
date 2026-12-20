package studio.otherstuff.ambulando.app.integration

import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import studio.otherstuff.ambulando.app.*
import studio.otherstuff.ambulando.app.browser.BrowserModel
import studio.otherstuff.ambulando.app.browser.BrowserTab
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.core.browser.siteHash
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.checkInstalledSites
import studio.otherstuff.ambulando.core.workspaces.siteHighWater
import studio.otherstuff.ambulando.core.workspaces.siteHighWaterKey
import studio.otherstuff.ambulando.core.sync.refreshFiles
import studio.otherstuff.ambulando.core.crypto.AppDefinition
import studio.otherstuff.ambulando.core.crypto.AppEntry

/**
 * Private `.nsite` lifecycle on the sample service with generated fixtures (no private packages):
 * install and App card, direct launch, source File, offline launch, Tracker-like revision updates with an
 * unchanged manifest, rollback and substitution refusal, failed viewer, collisions, legacy ZIPs and alias
 * cards, uninstall and revocation.
 */
class PrivateSiteLifecycleTest {
    @get:Rule val compose = createEmptyComposeRule()

    // App data survives between runs, so each run uses its own aliases.
    private val runId = UUID.randomUUID().toString().filter { it.isLetterOrDigit() }.take(8)
    private val main = "l$runId.ambulando"
    private val legacyAlias = "g$runId.ambulando"

    private fun pkg(html: String, alias: String = main, name: String = "Lifecycle") =
        java.io.ByteArrayOutputStream().apply {
            java.util.zip.ZipOutputStream(this).use { zip ->
                for ((member, text) in listOf("index.html" to html,
                    "nsite.json" to """{"version":1,"name":"$name","alias":"$alias","origins":[]}""")) {
                    zip.putNextEntry(java.util.zip.ZipEntry(member)); zip.write(text.toByteArray()); zip.closeEntry()
                }
            }
        }.toByteArray()

    private fun page(label: String) = "<html><body><p id=\"v\">$label</p></body></html>"

    private fun session(block: (AppModel) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG)
        val intent = Intent(context,MainActivity::class.java).putExtra(AppEnvironment.SAMPLE_EXTRA,true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<MainActivity>(intent).use {
            val application = context.applicationContext as AmbulandoApplication
            compose.waitUntil(30000) { application.activeModel?.workspaces?.size == 2 }
            val model = application.activeModel!!
            check(model.environment.isSample)
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
            compose.waitUntil(30000) { model.channels.any { it.id == SampleIds.GENERAL } && model.active?.canSend == true }
            block(model)
        }
    }

    private fun AppModel.seed(name: String, bytes: ByteArray, type: String): FileRecord {
        val channel = channels.first { it.id == SampleIds.GENERAL }
        val fixture = requireNotNull(sampleTower).work
        val id = fixture.seedFile(channel.id,channel.scopeId,name,bytes,type)
        val file = FileRecord.parse(fixture.files().single { it.string("id") == id })
        runBlocking { store.writer.cacheVerifiedArtefact(file) { true } }
        return file
    }

    private fun AppModel.refresh(id: String) {
        val file = FileRecord.parse(requireNotNull(sampleTower).work.files().single { it.string("id") == id })
        runBlocking { store.writer.upsertFiles(file.workspaceId,listOf(file)) }
    }

    private fun tap(text: String, scroll: Boolean = false) {
        try { compose.waitUntil(20000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() } }
        catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            val screen = runCatching { compose.onAllNodes(isRoot()).printToString(Int.MAX_VALUE) }.getOrDefault("")
            throw AssertionError("No \"$text\" on screen:\n" + screen.lines().filter { "Text" in it }.joinToString("\n"), e)
        }
        val node = compose.onAllNodesWithText(text).onFirst()
        if (scroll) node.performScrollTo()
        node.performClick()
    }

    private fun openFile(model: AppModel, file: FileRecord) {
        compose.runOnIdle {
            model.browser.hide()
            model.selectContext(file.scopeId,file.channelId)
            model.section = AppSection.FILES
        }
        // Files keeps the last opened File on its stack; go back to the list first.
        repeat(3) {
            compose.waitForIdle()
            if (compose.onAllNodesWithText(file.displayName).fetchSemanticsNodes().isNotEmpty() ||
                compose.onAllNodesWithText("Install",substring = true).fetchSemanticsNodes().isEmpty() &&
                compose.onAllNodesWithTag("site.open").fetchSemanticsNodes().isEmpty()) return@repeat
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        }
        tap(file.displayName,true)
    }

    private fun apps(model: AppModel) {
        compose.runOnIdle { model.browser.hide(); model.section = AppSection.TOOLBOX }
        compose.waitUntil(30000) { compose.onAllNodesWithTag("apps.add").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun options(id: String, action: String) {
        compose.waitUntil(20000) { compose.onAllNodesWithTag("options.$id").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("options.$id").performScrollTo().performClick()
        tap(action)
    }

    // The card whose options menu is [id]; titles and aliases can repeat across cards.
    private fun card(id: String) = compose.onNode(hasClickAction() and hasAnyDescendant(hasTestTag("options.$id")))

    private fun AppModel.saveCard(definition: AppDefinition) = runBlocking {
        val sync = appsSync(active!!)
        val snapshot = sync.local()
        sync.edit(snapshot,snapshot.entries + AppEntry(definition,order = (snapshot.entries.maxOfOrNull { it.order } ?: -1) + 1),listOf(AppEntry(definition)))
        sync.refresh()
    }

    private fun js(tab: BrowserTab, script: String): String {
        val latch = CountDownLatch(1)
        var result = ""
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            tab.webView.evaluateJavascript(script) { result = it; latch.countDown() }
        }
        check(latch.await(10,TimeUnit.SECONDS))
        return result
    }

    private fun waitForText(tab: BrowserTab, label: String) {
        compose.waitUntil(15000) { js(tab,"document.getElementById('v')&&document.getElementById('v').textContent") == "\"$label\"" }
    }

    @Test fun installUpdateRollbackFailureAndRevocation() = session { model ->
        val v1 = pkg(page("Version one"))
        val file = model.seed("lifecycle-${UUID.randomUUID()}.nsite",v1,"application/octet-stream")
        val cardId = "file:${file.workspaceId}/${file.id}"
        val tower = requireNotNull(model.sampleTower)
        val runtime = model.active!!

        // A `.nsite` stored as octet-stream selects the installer; first consent opens the app and adds its card.
        openFile(model,file)
        compose.onNodeWithText("NSite package",substring = true).assertExists()
        tap("Install private NSite",true)
        tap("Cancel")
        assertTrue(model.browser.installations.none { it.file == file.id })
        tap("Install private NSite",true)
        tap("Trust and install")
        // The new viewer is selected while it loads; the installation commits only after the page finishes.
        compose.waitUntil(20000) { model.browser.presented && model.browser.selected?.site?.file == file.id &&
            model.browser.installations.any { it.file == file.id } }
        val first = model.browser.selected!!
        waitForText(first,"Version one")
        js(first,"localStorage.setItem('kept','yes')")
        val installed = model.browser.installations.single { it.file == file.id }
        assertEquals(1,installed.revision)

        apps(model)
        compose.waitUntil(20000) { compose.onAllNodesWithTag("options.$cardId").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(main).assertExists()
        compose.onNodeWithTag("apps.review").assertDoesNotExist()

        // The card launches the installed version directly: no review and no File details.
        compose.onNodeWithText(main).performScrollTo().performClick()
        compose.waitUntil(10000) { model.browser.presented }
        assertSame(first,model.browser.selected)
        compose.onAllNodesWithText("Trust $main?").assertCountEquals(0)

        // Options → Open source File returns to the File with its installed actions.
        apps(model)
        options(cardId,"Open source File")
        compose.waitUntil(15000) { compose.onAllNodesWithTag("site.open").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(file.displayName).assertExists()
        // Back returns from the source File to Apps.
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        compose.waitUntil(15000) { compose.onAllNodesWithTag("options.$cardId").fetchSemanticsNodes().isNotEmpty() }

        // Offline: launch from verified local bytes without any network.
        val prior = tower.nativeRelationalFixture
        val requests = java.util.concurrent.atomic.AtomicInteger()
        tower.nativeRelationalFixture = { req -> requests.incrementAndGet(); throw java.io.IOException("offline ${req.url}") }
        try {
            compose.runOnIdle { model.browser.hide(); model.browser.close(first) }
            apps(model)
            compose.onNodeWithText(main).performScrollTo().performClick()
            compose.waitUntil(15000) { model.browser.presented && model.browser.selected?.site == installed }
            waitForText(model.browser.selected!!,"Version one")
        } finally { tower.nativeRelationalFixture = prior }
        val warm = model.browser.selected!!

        // Tracker-like 1 → 2: unchanged manifest, changed HTML. A background check marks the update; Open keeps the current version.
        val v2 = pkg(page("Version two"))
        assertTrue(tower.work.externalFileRevision(file.id,v2))
        runBlocking { runtime.checkInstalledSites(listOf(installed)) }
        apps(model)
        compose.waitUntil(20000) { compose.onAllNodesWithText("Update available · revision 2",substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(main).performScrollTo().performClick()
        compose.waitUntil(10000) { model.browser.presented }
        assertSame(warm,model.browser.selected)
        apps(model)
        options(cardId,"Update to revision 2")
        tap("Trust and update")
        compose.waitUntil(20000) { model.browser.selected?.site?.revision == 2L && model.browser.installations.any { it.file == file.id && it.revision == 2L } }
        val updated = model.browser.selected!!
        waitForText(updated,"Version two")
        assertEquals("\"yes\"",js(updated,"localStorage.getItem('kept')"))
        val v2site = model.browser.installations.single { it.file == file.id }
        assertEquals(installed.profile,v2site.profile)
        assertNotEquals(installed.approvalScope,v2site.approvalScope)
        assertTrue(model.browser.tabs.none { it.site == installed })
        assertFalse(installed.archive(model.environment.baseDir).exists())
        assertTrue(v2site.archive(model.environment.baseDir).exists())
        assertEquals(2L,runBlocking { model.store.siteHighWater(v2site.boundary,file.id) }?.revision)

        // Same-revision substitution is refused before trust and leaves the installation unchanged.
        assertTrue(tower.work.externalFileRevision(file.id,pkg(page("Forged two")),rowVersion = 2))
        model.refresh(file.id)
        apps(model)
        options(cardId,"Update to latest")
        compose.waitUntil(20000) { compose.onAllNodesWithText("Revision 2 changed without a new revision.").fetchSemanticsNodes().isNotEmpty() }
        tap("Dismiss and retry from Apps")
        assertEquals(v2site,model.browser.installations.single { it.file == file.id })

        // A rollback to an older revision is refused with the revisions named, not as an access problem.
        assertTrue(tower.work.externalFileRevision(file.id,v1,rowVersion = 1))
        apps(model)
        options(cardId,"Update to latest")
        compose.waitUntil(20000) { compose.onAllNodesWithText("Revision 1 is older than trusted revision 2.").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Cannot verify File access. Dismiss").assertCountEquals(0)
        tap("Dismiss")
        assertEquals(v2site,model.browser.installations.single { it.file == file.id })

        // A viewer that fails while loading keeps revision 2, its tab and its archive.
        assertTrue(tower.work.externalFileRevision(file.id,pkg("<html><body><script>const t=Date.now();while(Date.now()-t<4000){}</script><p id=\"v\">Slow three</p></body></html>"),rowVersion = 3))
        model.refresh(file.id)

        // With every tab in use and no viewer of this app to replace, the update is declined: no live tab is evicted.
        val filler = compose.runOnIdle {
            model.browser.tabs.filter { it.site?.file == file.id }.forEach(model.browser::close)
            val before = model.browser.tabs.toList()
            repeat(BrowserModel.MAX_TABS - model.browser.tabs.size) { model.browser.open(null) }
            model.browser.hide()
            model.browser.tabs - before.toSet()
        }
        val full = compose.runOnIdle { model.browser.tabs.toList() }
        apps(model)
        options(cardId,"Update to revision 3")
        tap("Trust and update")
        compose.waitUntil(20000) { compose.onAllNodesWithText("Close a browser tab, then update again",substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle {
            assertEquals(full,model.browser.tabs.toList())
            assertEquals(v2site,model.browser.installations.single { it.file == file.id })
            model.clearNotice()
            filler.forEach(model.browser::close)
        }
        assertTrue(v2site.archive(model.environment.baseDir).exists())

        compose.runOnIdle { model.browser.launchSite(v2site) }
        compose.waitUntil(10000) { model.browser.selected?.site == v2site }
        val kept = model.browser.selected!!
        apps(model)
        options(cardId,"Update to revision 3")
        tap("Trust and update")
        compose.waitUntil(15000) { model.browser.tabs.any { it.site?.revision == 3L } }
        compose.runOnIdle { model.browser.tabs.filter { it.site?.revision == 3L }.forEach(model.browser::close) }
        compose.waitUntil(20000) { compose.onAllNodesWithText("The previous version is kept",substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { model.clearNotice() }
        assertEquals(v2site,model.browser.installations.single { it.file == file.id })
        assertTrue(kept in model.browser.tabs)
        assertTrue(v2site.archive(model.environment.baseDir).exists())
        assertEquals(1,model.environment.baseDir.listFiles()!!.count { it.name.startsWith(v2site.profile) })

        // A workspace switch while the new viewer loads closes it at once and keeps revision 2.
        apps(model)
        options(cardId,"Update to revision 3")
        tap("Trust and update")
        compose.waitUntil(15000) { model.browser.tabs.any { it.site?.revision == 3L } }
        compose.runOnIdle { model.browser.hide(); model.selectWorkspace(model.workspaces.first { it.id != SampleIds.STUDIO }) }
        compose.waitUntil(30000) { model.active?.workspace?.id != SampleIds.STUDIO }
        compose.waitUntil(10000) { model.browser.tabs.none { it.site != null } }
        Thread.sleep(5000) // Longer than the slow page; nothing of the other workspace may come back.
        compose.runOnIdle {
            assertTrue(model.browser.tabs.none { it.site != null })
            assertTrue(model.browser.installations.isEmpty())
            model.clearNotice()
        }
        compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
        compose.waitUntil(30000) { model.active?.workspace?.id == SampleIds.STUDIO && v2site in model.browser.installations }
        assertEquals(v2site,model.browser.installations.single { it.file == file.id })
        assertEquals(2L,runBlocking { model.store.siteHighWater(v2site.boundary,file.id) }?.revision)
        assertTrue(v2site.archive(model.environment.baseDir).exists())

        // Revocation: confirmed loss of access closes the app and stops offline launch.
        tower.nativeRelationalFixture = { req ->
            if (req.url.endsWith("/files/${file.id}")) HttpResponse(403,"{}".toByteArray()) else prior?.invoke(req)
        }
        try {
            // The check is a coalesced background job; one already in flight from Apps may predate the 403, so ask again.
            compose.waitUntil(20000) {
                if (model.browser.installations.any { it.file == file.id }) runBlocking { model.active!!.checkInstalledSites(listOf(v2site)) }
                model.browser.installations.none { it.file == file.id } && model.browser.tabs.none { it.site?.file == file.id }
            }
            compose.runOnIdle { model.browser.launchSite(v2site) }
            compose.waitForIdle()
            assertTrue(model.browser.tabs.none { it.site?.file == file.id })
            assertTrue(v2site.archive(model.environment.baseDir).exists())
        } finally { tower.nativeRelationalFixture = prior }
        // A re-grant reaches the device through ordinary File sync, which restores the kept installation.
        runBlocking { model.sync.refreshFiles(model.connection!!,model.workspace!!,force = true) }
        compose.waitUntil(20000) { v2site in model.browser.installations }
        compose.runOnIdle { model.browser.launchSite(v2site) }
        compose.waitUntil(15000) { model.browser.selected?.site == v2site }
    }

    @Test fun collisionsLegacyZipAliasCardsUninstallAndOtherWorkspace() = session { model ->
        val tower = requireNotNull(model.sampleTower)
        // An ordinary ZIP stays an ordinary archive and is never installed.
        val ordinary = java.io.ByteArrayOutputStream().apply {
            java.util.zip.ZipOutputStream(this).use { zip -> zip.putNextEntry(java.util.zip.ZipEntry("photo.jpg")); zip.write(ByteArray(64)); zip.closeEntry() }
        }.toByteArray()
        val photos = model.seed("photos-${UUID.randomUUID()}.zip",ordinary,"application/zip")
        openFile(model,photos)
        compose.onAllNodesWithText("Install private NSite").assertCountEquals(0)
        tap("Install as private NSite",true)
        compose.waitUntil(20000) { compose.onAllNodesWithText("This ZIP is not a verifiable private NSite package.").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(model.browser.installations.none { it.file == photos.id })

        // A saved File card of an ordinary ZIP opens File details: no download, verification or install prompt.
        val photosCard = AppDefinition("file","${photos.workspaceId}/${photos.id}","Photos $runId")
        model.saveCard(photosCard)
        apps(model)
        compose.waitUntil(20000) { compose.onAllNodesWithTag("options.${photosCard.id}").fetchSemanticsNodes().isNotEmpty() }
        card(photosCard.id).performScrollTo().performClick()
        compose.waitUntil(15000) { compose.onAllNodesWithText("Source · ${photosCard.ref}",substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Checking access…").assertCountEquals(0)
        compose.onAllNodesWithText("Install unavailable").assertCountEquals(0)
        assertFalse(model.browser.presented)
        tap("Done")

        // A legacy alias card saved before installation converts to the File card on first consent.
        apps(model)
        compose.onNodeWithTag("apps.add").performScrollTo().performClick()
        tap("From link")
        compose.onNode(hasSetTextAction()).performTextInput("https://$legacyAlias/")
        tap("Continue")
        tap("Add to library")
        compose.waitUntil(20000) { compose.onAllNodesWithTag("options.nsite:https://$legacyAlias/").fetchSemanticsNodes().isNotEmpty() }

        // A valid legacy ZIP package still installs.
        val legacy = model.seed("legacy-${UUID.randomUUID()}.zip",pkg(page("Legacy"),legacyAlias,"Legacy"),"application/zip")
        openFile(model,legacy)
        tap("Install as private NSite",true)
        tap("Trust and install")
        compose.waitUntil(20000) { model.browser.selected?.site?.file == legacy.id && model.browser.installations.any { it.file == legacy.id } }
        val site = model.browser.installations.single { it.file == legacy.id }
        val cardId = "file:${legacy.workspaceId}/${legacy.id}"
        apps(model)
        compose.waitUntil(20000) { compose.onAllNodesWithTag("options.$cardId").fetchSemanticsNodes().isNotEmpty() }
        // The alias card stays in the shared library for other clients; this device shows only the File card.
        compose.onAllNodesWithTag("options.nsite:https://$legacyAlias/").assertCountEquals(0)
        assertTrue(runBlocking { model.appsSync(model.active!!).local().entries }.any { it.id == "nsite:https://$legacyAlias/" && it.state == "active" })
        compose.onAllNodesWithTag("options.nsite:https://$legacyAlias/").assertCountEquals(0)

        // A second File claiming the same alias is refused and cannot reach the first app's profile.
        val rival = model.seed("rival-${UUID.randomUUID()}.nsite",pkg(page("Rival"),legacyAlias,"Rival"),"application/octet-stream")
        openFile(model,rival)
        tap("Install private NSite",true)
        compose.waitUntil(20000) { compose.onAllNodesWithText("already uses $legacyAlias",substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(model.browser.installations.none { it.file == rival.id })
        compose.runOnIdle { model.browser.open("https://$legacyAlias/") }
        compose.waitUntil(10000) { model.browser.selected?.site == site }

        // Permissions, then uninstall: the card stays and offers a fresh install with a new profile.
        apps(model)
        options(cardId,"Permissions")
        tap("Done")
        // An installation from before high-water marks still leaves one behind, so a reinstall cannot roll back.
        runBlocking { model.store.writer.setState(siteHighWaterKey(site.boundary,legacy.id),null) }
        options(cardId,"Uninstall from this device")
        compose.onNodeWithTag("site.uninstall.confirm").performClick()
        compose.waitUntil(15000) { model.browser.installations.none { it.file == legacy.id } && !site.archive(model.environment.baseDir).exists() }
        val tabs=compose.runOnIdle { model.browser.tabs.map { it.site to it.url } }
        assertTrue(tabs.joinToString { "${it.first?.revision}/${it.first == site}/${it.second}" },
            tabs.none { it.first?.file == legacy.id })
        assertEquals(site.revision,runBlocking { model.store.siteHighWater(site.boundary,legacy.id) }?.revision)
        compose.waitUntil(15000) { compose.onAllNodesWithTag("options.$cardId").fetchSemanticsNodes().isNotEmpty() }
        card(cardId).performScrollTo().performClick()
        tap("Trust and install")
        compose.waitUntil(20000) { model.browser.installations.any { it.file == legacy.id } }
        val reinstalled = model.browser.installations.single { it.file == legacy.id }
        assertNotEquals(site.profile,reinstalled.profile)

        // The File card belongs to its workspace and never opens another workspace's installation.
        val studio = model.active!!
        compose.runOnIdle { model.browser.hide(); model.selectWorkspace(model.workspaces.first { it.id != SampleIds.STUDIO }) }
        compose.waitUntil(30000) { model.active?.workspace?.id != SampleIds.STUDIO }
        val other = compose.runOnIdle { model.activeBoundaryId!! }
        compose.waitUntil(10000) { model.browser.observes(other) }
        // An uninstall delayed until after the switch removes its own installation but leaves this boundary observed.
        runBlocking { uninstallSite(model,studio,reinstalled) }
        compose.runOnIdle {
            assertTrue(model.browser.observes(other))
            assertTrue(model.browser.installations.all { it.boundary == other })
        }
        assertFalse(reinstalled.archive(model.environment.baseDir).exists())
        apps(model)
        // Here the alias card is not shadowed: no File card of this workspace claims the alias.
        compose.waitUntil(20000) { compose.onAllNodesWithTag("options.nsite:https://$legacyAlias/").fetchSemanticsNodes().isNotEmpty() }
        card(cardId).performScrollTo().performClick()
        compose.waitUntil(10000) { compose.onAllNodesWithText("belongs to another workspace",substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertFalse(model.browser.presented)
        compose.runOnIdle { model.browser.open("https://$legacyAlias/") }
        compose.waitForIdle()
        assertTrue(model.browser.tabs.none { it.site != null })
    }
}
