package studio.otherstuff.ambulando.app.integration

import studio.otherstuff.ambulando.app.*

import android.content.ContextWrapper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry

import studio.otherstuff.ambulando.app.ui.nav.*
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.nostr.Bech32
import studio.otherstuff.ambulando.core.sample.SampleTower
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sample.SampleIds
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class SoloDeckNavigationDeviceTest {
    @get:Rule val compose = createComposeRule()
    private class Memory : VaultSecretStore {
        private var data: ByteArray? = null
        override fun read() = data?.copyOf()
        override fun write(bytes: ByteArray) { data = bytes.copyOf() }
    }
    @Test fun cachedSoloOpensDeckOfflineAndReconnects() = scenario(true)
    @Test fun uncachedSoloDiscoversExistingDeckWithoutCreating() = scenario(false)
    @Test fun changedAssignmentRejectsDelayedNavigation() = scenario(false, changedAssignment = true)
    private fun scenario(cached: Boolean, changedAssignment: Boolean = false) {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "solo-deck-navigation-${java.util.UUID.randomUUID()}").also { it.mkdirs() }
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val context = object : ContextWrapper(base) { override fun getCacheDir() = File(root, "cache").also { it.mkdirs() } }
        val identity = IdentityService(File(root, "vault"), Memory())
        val npub = runBlocking { identity.importIdentity(Bech32.encode("nsec", ByteArray(32) { 29 }), "123456").npub!! }
        val tower = SampleTower(File(root, "tower")).also { it.prepare(npub) }
        val scope = "88888888-8888-4888-8888-888888888888"
        val board = "99999999-9999-4999-8999-999999999999"
        val source = "77777777-7777-4777-8777-777777777777"
        val agent = Bech32.encode("npub", ByteArray(32) { 31 })
        val reads = java.util.Collections.synchronizedList(mutableListOf<String>())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var offline = false
        var ready = false
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val path = java.net.URI(request.url).path
                fun reply(body: JsonObject) = HttpResponse(200, body.toString().toByteArray())
                if (ready && cached && offline) throw java.io.IOException("Offline test transport")
                if (ready) {
                    check(request.method == "GET") { "Solo navigation attempted a mutation" }
                    reads.add(path)
                }
                if (ready && path.endsWith("/tasks")) return reply(jsonObjectOf("tasks" to if (path.endsWith("/channels/$board/tasks")) listOf(mapOf("id" to source, "workspace_id" to tower.workspacesForTest(), "scope_id" to scope, "channel_id" to board, "title" to "Personal reminder", "state" to "ready", "assigned_to_npub" to npub)) else emptyList<Any>()))
                if (ready && changedAssignment && path.endsWith("/scopes")) { entered.complete(Unit); release.await() }
                if (ready && path.endsWith("/scopes")) return reply(jsonObjectOf("scopes" to listOf(mapOf("id" to scope, "workspace_id" to tower.workspacesForTest(), "kind" to "dm"))))
                if (ready && path.endsWith("/scopes/$scope/channels")) return reply(jsonObjectOf("channels" to listOf(mapOf("id" to board, "scope_id" to scope, "workspace_id" to tower.workspacesForTest(), "kind" to "dm", "participant_npubs" to listOf(npub, agent)))))
                if (ready && path.endsWith("/messages/$source")) return reply(jsonObjectOf("message" to mapOf("id" to source, "workspace_id" to tower.workspacesForTest(), "channel_id" to board, "body" to "**Read** [article](https://example.com)")))
                val response = tower.send(request)
                if (path.endsWith("/me")) {
                    val o = Json.parseToJsonElement(response.body.decodeToString()).jsonObject
                    val actor = o.obj("actor") ?: JsonObject(emptyMap())
                    return reply(JsonObject(o + ("actor" to JsonObject(actor + ("kind" to JsonPrimitive("human"))))))
                }
                return response
            }
        }
        lateinit var model: AppModel
        compose.runOnUiThread { model = AppModel(AppEnvironment.Sample(context), context, AppSessionDependencies(identity, transport, tower.events), restoreInteractiveIdentity = false) }
        try {
            compose.waitUntil(30_000) { model.active?.validated == true }
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == tower.workspacesForTest() }) }
            compose.waitUntil(10_000) { model.workspace?.id == tower.workspacesForTest() && model.active?.validated == true }
            runBlocking { model.sharedEngine.waitUntilIdle() }
            val w = model.workspace!!.id
            Assert.assertEquals(tower.workspacesForTest(), w)
            compose.setContent { AmbulandoTheme { AmbulandoApp(model) } }
            compose.waitForIdle()
            runBlocking { model.sharedEngine.waitUntilIdle() }
            // This navigation fixture has no remote assignment file; freeze its unrelated assignment observer.
            compose.runOnUiThread {
                (AppModel::class.java.getDeclaredField("chiefOfStaffObservation").apply { isAccessible = true }.get(model) as? Job)?.cancel()
            }
            val channel = ChannelRecord(w, board, scope, "Old agent name", kind = "dm", updatedAt = "",
                raw = jsonObjectOf("participant_npubs" to listOf(npub, agent)))
            val assignment = studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffAssignment(
                w, model.workspace!!.ownerNpub!!, model.workspace!!.appNpub, 1, scope, agent, "Rick", null,
                scope, npub, "2026-11-29T00:00:00Z")
            runBlocking {
                studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffStore.saveAssignment(model.store,
                    model.connection!!.id, w, model.workspace!!.appNpub, assignment)
                if (cached) {
                    model.store.writer.upsertScopes(w, listOf(ScopeRecord(w, scope, "Private", kind = "dm", updatedAt = "")), complete = false)
                    model.store.writer.upsertChannels(w, scope, listOf(channel), complete = false)
                }
            }
            compose.runOnIdle { model.chiefOfStaffAssignment = assignment }
            ready = true
            offline = cached
            compose.onNodeWithTag("sidebar.open").performClick()
            if (cached) {
                // No network is available: persisted incoming activity must update the actual fixed shortcut.
                val state = ViewStateRecord(w, ViewStateRecord.ResourceType.THREAD, source, scope, board,
                    2, 1, rowVersion = 1, updatedAt = "2026-12-07T00:00:00Z")
                runBlocking { model.store.writer.upsertViewStates(w, listOf(state)) }
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("sidebar.chiefOfStaff.dm.unread", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithContentDescription("Open Rick’s Deck, unread").assertIsDisplayed()
                val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                compose.onNodeWithText("Rick", useUnmergedTree = true).performSemanticsAction(
                    androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
                Assert.assertEquals(androidx.compose.ui.text.font.FontWeight.Bold, layouts.single().layoutInput.style.fontWeight)
                runBlocking { model.store.writer.markViewedLocally(w, listOf(ViewedResource(state.resourceType, source, 2))) }
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("sidebar.chiefOfStaff.dm.unread", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
                // An acknowledged own update has no unread cursor gap.
                runBlocking { model.store.writer.upsertViewStates(w, listOf(state.copy(activityVersion = 3, viewedActivityVersion = 3, rowVersion = 2))) }
                compose.waitForIdle()
                compose.onNodeWithTag("sidebar.chiefOfStaff.dm.unread", useUnmergedTree = true).assertDoesNotExist()
            }
            val start = System.nanoTime()
            compose.onNodeWithTag("sidebar.chiefOfStaff.dm").performClick()
            if (changedAssignment) {
                runBlocking {
                    withTimeout(5_000) { entered.await() }
                    studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffStore.saveAssignment(model.store,
                        model.connection!!.id, w, model.workspace!!.appNpub, assignment.copy(assignedNpub = npub, assignmentRevision = 2))
                    release.complete(Unit)
                    model.sharedEngine.waitUntilIdle()
                }
                compose.waitForIdle()
                Assert.assertNotEquals(board, model.context.channelId)
                return
            }
            compose.waitUntil(5_000) { model.context.channelId == board && model.section == studio.otherstuff.ambulando.app.ui.shell.AppSection.DECK }
            println("SOLO_DECK cached=$cached offline=$offline elapsedMs=${(System.nanoTime()-start)/1_000_000}")
            compose.onNodeWithTag("deck.track").assertIsDisplayed()
            Assert.assertEquals(scope, model.context.scopeId)
            Assert.assertEquals(w, model.workspace!!.id)
            Assert.assertFalse("Solo did broad metadata hydration with a cached target", cached && reads.any { it.endsWith("/scopes") })
            offline = false
            compose.runOnIdle { model.act { model.openSoloDeck(model.activeEntry!!, channel) } }
            runBlocking { model.sharedEngine.waitUntilIdle() }
        } finally {
            ready = false
            compose.runOnUiThread { (AppModel::class.java.getDeclaredField("viewModelScope").apply { isAccessible = true }.get(model) as CoroutineScope).cancel() }
            runBlocking { model.runtimes.close() }; model.sharedEngine.close(); model.catalog.close()
            root.deleteRecursively()
        }
    }
    private fun SampleTower.workspacesForTest() = SampleIds.STUDIO
}
