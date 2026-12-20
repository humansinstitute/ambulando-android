package studio.otherstuff.ambulando.app.integration

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.workspaces.SiteLink
import studio.otherstuff.ambulando.core.workspaces.syncSiteLinks
import studio.otherstuff.ambulando.core.workspaces.discoveredSites
import studio.otherstuff.ambulando.core.browser.siteHash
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
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.browser.PrivateSite

class PrivateFileInstallTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun samplePackage(alias: String = "testtrack.ambulando") = java.io.ByteArrayOutputStream().apply {
            java.util.zip.ZipOutputStream(this).use { zip ->
                fun member(name: String, text: String) {
                    zip.putNextEntry(java.util.zip.ZipEntry(name))
                    zip.write(text.toByteArray())
                    zip.closeEntry()
                }
                member("index.html","<html>Sample tracker</html>")
                member("nsite.json","""{"version":1,"name":"Test Tracker","alias":"$alias","origins":[]}""")
            }
        }.toByteArray()

    @Test fun channelFileTrustAppsAndAlias() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG)
        val input = context.cacheDir.resolve("deployment.zip")
        val bytes = if (input.exists()) input.readBytes() else samplePackage()
        val digest = if (input.exists()) InstrumentationRegistry.getArguments().getString("digest") else siteHash(bytes)
        val site = PrivateSite.verify(bytes,bytes.size.toLong(),digest)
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
                if (label == name || label == "Install as private NSite" || label == site.manifest.alias) node.performScrollTo()
                node.performClick()
            }
            // A legacy ZIP package keeps working through the quieter ZIP action.
            tap(name)
            tap("Install as private NSite")
            tap("Cancel")
            assertTrue(model.browser.installations.none { it.file == file.id })
            tap("Install as private NSite")
            tap("Trust and install")
            compose.waitUntil(10000) { model.browser.installations.any { it.file == file.id } }
            // Trust opens the app and adds its File card, shown with the alias.
            compose.waitUntil(15000) { model.browser.selected?.site?.file == file.id }
            compose.runOnIdle { model.browser.hide(); model.section = AppSection.TOOLBOX }
            compose.waitUntil(20000) { compose.onAllNodesWithTag("apps.private").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("apps.review").assertDoesNotExist()
            compose.onNodeWithTag("options.file:${w.id}/${file.id}").assertExists()
            tap(site.manifest.alias)
            compose.waitUntil(10000) { model.browser.selected?.site?.file == file.id }
            compose.runOnIdle {
                val tab = model.browser.selected!!
                model.browser.handleLink("https://${site.manifest.alias}/")
                assertSame(tab,model.browser.selected)
                model.browser.hide()
            }
            val original = model.browser.installations.single { it.file == file.id }
            val deepLink = "https://${site.manifest.alias}/notes?view=day#today"
            compose.runOnIdle { model.browser.launchSite(original,deepLink) }
            compose.waitUntil(15000) { model.browser.selected?.url == deepLink }
            compose.runOnIdle { model.browser.hide() }
            assertNotNull(original.installation)
            compose.removeListing("file:${file.workspaceId}/${file.id}")
            assertTrue(original in model.browser.installations)
            assertTrue(original.archive(model.environment.baseDir).exists())
            compose.chooseApp("file:${file.workspaceId}/${file.id}","apps.private")
            val restored = model.browser.installations.single { it.file == file.id }
            assertEquals(original.profile,restored.profile)
            assertEquals(original.digest,restored.digest)
        }
    }

    @Test fun privateLinkDiscoversWithoutDownloadingAndRequiresLocalTrust() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bytes = samplePackage("linkedtrack.ambulando")
        val intent = Intent(context,MainActivity::class.java).putExtra(AppEnvironment.SAMPLE_EXTRA,true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<MainActivity>(intent).use {
            val application = context.applicationContext as AmbulandoApplication
            compose.waitUntil(30000) { application.activeModel?.workspaces?.size == 2 }
            val model = application.activeModel!!
            check(model.environment.isSample)
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
            compose.waitUntil(30000) { model.channels.any { it.id == SampleIds.GENERAL } && model.active?.canSend == true }
            val runtime = model.active!!
            val tower = model.sampleTower!!
            val channel = model.channels.first { it.id == SampleIds.GENERAL }
            val id = tower.work.seedFile(channel.id,channel.scopeId,"tracker.zip",bytes,"application/zip")
            val b = runtime.boundary
            val link = SiteLink(1,b.workspaceId,id,channel.id,"Test Tracker","linkedtrack.ambulando",1,siteHash(bytes))
            val collection = "ambulando_nsite_installs_v1"
            val row = JsonObject(link.create(b.signerNpub) + mapOf("app_npub" to JsonPrimitive(b.appNpub),"collection" to JsonPrimitive(collection)))
            val count = java.util.concurrent.atomic.AtomicInteger()
            val previous = link.copy(alias = "oldtracker.ambulando",sha256 = "b".repeat(64))
            val stale = java.util.concurrent.atomic.AtomicBoolean(false)
            val oldRow = JsonObject(row + previous.create(b.signerNpub))
            val denied = java.util.concurrent.atomic.AtomicBoolean(true)
            // A transient outage, unlike a confirmed 403, never records loss of access.
            val unavailable = java.util.concurrent.atomic.AtomicBoolean(false)
            val present = java.util.concurrent.atomic.AtomicBoolean(true)
            val created = java.util.concurrent.atomic.AtomicReference<JsonObject>()
            val prior = tower.nativeRelationalFixture
            tower.nativeRelationalFixture = { req ->
                if (req.url.contains("/files/$id/object")) count.incrementAndGet()
                if (req.url.endsWith("/workspaces/${b.workspaceId}/encryption/state"))
                    HttpResponse(200,jsonObjectOf("mode" to "standard","workspace_id" to b.workspaceId).toString().toByteArray())
                else if (req.url.endsWith("/workspaces/${b.workspaceId}/sync-encryption"))
                    HttpResponse(200,"""{"enabled":false}""".toByteArray())
                else if (req.url.endsWith("/files/$id") && denied.get()) HttpResponse(403,"{}".toByteArray())
                else if (req.url.endsWith("/files/$id") && unavailable.get()) HttpResponse(503,"{}".toByteArray())
                else if (req.url.endsWith("/db/$collection/rows") && req.method == "POST") {
                    val body = parseJsonObject(req.body!!,"create")
                    if (body.string("row_id") == link.rowId(b.signerNpub)) {
                        created.set(body)
                        present.set(true)
                    }
                    // Other installed sites may also be backfilled in this batch.
                    val accepted = JsonObject(body + mapOf("app_npub" to JsonPrimitive(b.appNpub),"collection" to JsonPrimitive(collection)))
                    HttpResponse(201,jsonObjectOf("workspace_id" to b.workspaceId,"app_npub" to b.appNpub,
                        "collection" to collection,"row" to accepted).toString().toByteArray())
                } else if (req.url.contains("/db/$collection/rows?")) {
                    check(req.method == "GET" && req.url.contains("owner_npub=${b.signerNpub}"))
                    HttpResponse(200,jsonObjectOf("workspace_id" to b.workspaceId,"app_npub" to b.appNpub,
                        "collection" to collection,"rows" to if (!present.get()) emptyList() else if (stale.get()) listOf(oldRow) else listOf(row,row)).toString().toByteArray())
                } else prior?.invoke(req)
            }
            try {
                runBlocking { runtime.syncSiteLinks(true) }
                compose.runOnIdle { model.section = AppSection.TOOLBOX }
                fun tap(label: String, scroll: Boolean = false) {
                    compose.waitUntil(20000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().size == 1 }
                    val node = compose.onNodeWithText(label)
                    if (scroll) node.performScrollTo()
                    node.performClick()
                }
                compose.chooseApp("file:${b.workspaceId}/$id","apps.private.link")
                compose.waitUntil(20000) { compose.onAllNodesWithText(link.alias).fetchSemanticsNodes().size == 1 }
                assertEquals(0,count.get())
                tap(link.alias,true)
                compose.waitUntil(10000) { compose.onAllNodesWithText("Cannot verify File access. Dismiss").fetchSemanticsNodes().isNotEmpty() }
                assertEquals(0,count.get())
                tap("Cannot verify File access. Dismiss")
                denied.set(false)
                val file = FileRecord.parse(tower.work.files().single { it.string("id") == id })
                runBlocking {
                    runtime.store.writer.upsertFiles(b.workspaceId,listOf(file))
                    runtime.store.writer.markAccessRemoved(b.workspaceId,AccessTarget.File(id))
                }
                compose.waitUntil(10000) { compose.onAllNodesWithTag("apps.private.link").fetchSemanticsNodes().isEmpty() }
                runBlocking { runtime.store.writer.upsertFiles(b.workspaceId,listOf(file)) }
                compose.waitUntil(15000) { compose.onAllNodesWithTag("apps.private.link").fetchSemanticsNodes().size == 1 }
                tap(link.alias,true)
                tap("Cancel")
                assertEquals(1,count.get())
                assertTrue(model.browser.installations.none { it.file == id })
                stale.set(true)
                runBlocking { runtime.syncSiteLinks(true) }
                compose.waitUntil(15000) { runBlocking { runtime.discoveredSites().any { it.alias == previous.alias } } }
                compose.waitForIdle()
                tap(link.alias,true)
                tap("Review latest")
                tap("Trust and install")
                compose.waitUntil(10000) { model.browser.installations.any { it.file == id } }
                compose.waitUntil(10000) { model.browser.selected?.site?.file == id }
                assertEquals(1,count.get())
                val old = model.browser.installations.single { it.file == id }
                compose.runOnIdle { model.browser.hide() }
                tap(link.alias,true)
                compose.waitUntil(10000) { model.browser.presented && model.browser.selected?.site?.file == id }
                compose.runOnIdle { model.browser.hide() }
                // Simulate an upgraded device whose durable install predates any server row.
                stale.set(false)
                present.set(false)
                runBlocking { runtime.syncSiteLinks(true) }
                compose.waitUntil(15000) { created.get() != null }
                assertEquals(link.create(b.signerNpub),created.get())
                assertEquals(old,model.browser.installations.single { it.file == id })
                assertEquals(1,count.get())
                runBlocking { runtime.syncSiteLinks(true) }
                val originalTab = model.browser.selected
                fun update() {
                    compose.onNodeWithTag("options.file:${b.workspaceId}/$id").performScrollTo().performClick()
                    tap("Update to latest")
                }
                unavailable.set(true)
                update()
                tap("Cannot verify File access. Dismiss")
                assertEquals(1,count.get())
                assertSame(originalTab,model.browser.selected)
                assertTrue(old in model.browser.installations)
                unavailable.set(false)
                update()
                tap("Trust and update")
                compose.waitUntil(15000) {
                    model.browser.presented && model.browser.selected !== originalTab && model.browser.selected?.site == old
                }
                assertEquals(2,count.get())
                assertEquals(old.profile,model.browser.selected?.site?.profile)
                compose.runOnIdle { model.browser.hide() }
                compose.removeListing("file:${b.workspaceId}/$id")
                assertTrue(old in model.browser.installations)
                runBlocking { runtime.syncSiteLinks(true) }
                compose.waitForIdle()
                compose.onNodeWithText(link.alias).assertDoesNotExist()
            } finally {
                tower.nativeRelationalFixture = prior
            }
        }
    }
}
