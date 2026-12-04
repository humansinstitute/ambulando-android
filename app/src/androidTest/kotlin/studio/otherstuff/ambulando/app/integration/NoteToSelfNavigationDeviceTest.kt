package studio.otherstuff.ambulando.app.integration

import studio.otherstuff.ambulando.app.*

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
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class NoteToSelfNavigationDeviceTest {
    @get:Rule val compose = createComposeRule()
    private class Memory : VaultSecretStore {
        private var data: ByteArray? = null
        override fun read() = data?.copyOf()
        override fun write(bytes: ByteArray) { data = bytes.copyOf() }
    }
    @Test fun repeatedEntryOnlyRefreshesPersonalList() = scenario(false)
    @Test fun soloOpensExistingSelfChannelDeck() = scenario(false, solo = true)
    private fun scenario(offline: Boolean, solo: Boolean = false) {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "note-self-navigation-${java.util.UUID.randomUUID()}").also { it.mkdirs() }
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val context = object : ContextWrapper(base) { override fun getCacheDir() = File(root, "cache").also { it.mkdirs() } }
        val identity = IdentityService(File(root, "vault"), Memory())
        val npub = runBlocking { identity.importIdentity(Bech32.encode("nsec", ByteArray(32) { 29 }), "123456").npub!! }
        val tower = SampleTower(File(root, "tower")).also { it.prepare(npub) }
        val scope = "88888888-8888-4888-8888-888888888888"
        val board = "99999999-9999-4999-8999-999999999999"
        val source = "77777777-7777-4777-8777-777777777777"
        val savedId = "66666666-6666-4666-8666-666666666666"
        val reads = java.util.Collections.synchronizedList(mutableListOf<String>())
        var ready = false
        var gate: CompletableDeferred<Unit>? = null
        var entered: CompletableDeferred<Unit>? = null
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val path = java.net.URI(request.url).path
                fun reply(body: JsonObject) = HttpResponse(200, body.toString().toByteArray())
                if (ready && offline) throw java.io.IOException("Offline test transport")
                if (ready && request.method == "GET") reads.add(path)
                if (ready && path.endsWith("/tasks")) { entered?.complete(Unit); gate?.await() }
                if (ready && path.endsWith("/tasks")) return reply(jsonObjectOf("tasks" to if (path.endsWith("/channels/$board/tasks")) listOf(mapOf("id" to source, "workspace_id" to tower.workspacesForTest(), "scope_id" to scope, "channel_id" to board, "title" to "Personal reminder", "state" to "ready", "assigned_to_npub" to npub)) else emptyList<Any>()))
                if (ready && path.endsWith("/scopes")) return reply(jsonObjectOf("scopes" to listOf(mapOf("id" to scope, "workspace_id" to tower.workspacesForTest(), "kind" to "dm"))))
                if (ready && path.endsWith("/scopes/$scope/channels")) return reply(jsonObjectOf("channels" to listOf(mapOf("id" to board, "scope_id" to scope, "workspace_id" to tower.workspacesForTest(), "kind" to "dm", "participant_npubs" to listOf(npub)))))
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
            val cached = TaskRecord.parse(jsonObjectOf("id" to savedId, "workspace_id" to w, "scope_id" to SampleIds.SCOPE_AMBULANDO, "channel_id" to SampleIds.GENERAL, "title" to "Cached assigned reminder", "state" to "ready", "assigned_to_npub" to npub))
            runBlocking {
                model.store.writer.upsertScopes(w, listOf(ScopeRecord(w, scope, "Private", kind = "dm", updatedAt = "")), complete = false)
                model.store.writer.upsertChannels(w, scope, listOf(ChannelRecord(w, board, scope, "Note to Self", kind = "dm", updatedAt = "", raw = jsonObjectOf("participant_npubs" to listOf(npub)))), complete = false)
            }
            runBlocking { model.store.writer.upsertTasks(w, (0 until 600).map { cached.copy(id = java.util.UUID.nameUUIDFromBytes("unassigned-$it".toByteArray()).toString(), title = "Unassigned $it", assignedToNpub = null, updatedAt = "2026-11-28T01:00:00Z") } + cached + cached.copy(id = source, channelId = board, scopeId = scope, title = "Personal reminder")) }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("sidebar.open").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("sidebar.open").performClick()
            ready = true
            if (solo) {
                compose.onNodeWithTag("sidebar.noteToSelf").performClick()
                compose.waitUntil(10_000) { model.section == studio.otherstuff.ambulando.app.ui.shell.AppSection.DECK && model.context.channelId == board }
                compose.onNodeWithTag("deck.track").assertIsDisplayed()
                Assert.assertEquals(board, model.context.channelId)
                Assert.assertEquals(w, model.workspace!!.id)
                return
            }
            val start = System.nanoTime()
            compose.onNodeWithContentDescription("Reminders in ${model.workspace!!.label}").performClick()
            var navigationFailure: Throwable? = null
            try {
                compose.waitUntil(750) { compose.onAllNodesWithTag("reminders.list").fetchSemanticsNodes().isNotEmpty() }
            } catch (failure: Throwable) { navigationFailure = failure
            } finally {
                println("REMINDERS_NAV elapsedMs=" + (System.nanoTime()-start)/1_000_000 +
                    " sidebarVisible=" + compose.onAllNodesWithContentDescription("Reminders in ${model.workspace!!.label}").fetchSemanticsNodes().isNotEmpty())
            }
            if (navigationFailure != null) {
                compose.waitUntil(10_000) { model.section == studio.otherstuff.ambulando.app.ui.shell.AppSection.TASKS }
                println("REMINDERS_BASELINE actualDestinationMs=" + (System.nanoTime()-start)/1_000_000)
                throw navigationFailure!!
            }
            compose.onNodeWithTag("reminders.list").assertIsDisplayed()
            compose.waitUntil(750) { compose.onAllNodesWithTag("reminder.$source").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("reminder.$source").assertIsDisplayed()
            println("REMINDERS_CACHED populatedMs=" + (System.nanoTime()-start)/1_000_000 + " tasks=602 offline=$offline")
            runBlocking { model.sharedEngine.waitUntilIdle() }
            compose.waitForIdle()
            val observers = model.store.changes.observerCount
            repeat(5) { cycle ->
                runBlocking { model.sharedEngine.waitUntilIdle() }
                compose.onNodeWithTag("nav.back").performClick()
                compose.waitForIdle()
                compose.onNodeWithTag("sidebar.open").performClick()
                val entered = System.nanoTime()
                compose.onNodeWithContentDescription("Reminders in ${model.workspace!!.label}").performClick()
                compose.onNodeWithTag("reminders.list").assertIsDisplayed()
                compose.waitForIdle()
                println("NOTE_SELF_NAV cycle=$cycle elapsedMs=${(System.nanoTime()-entered)/1_000_000} observers=${model.store.changes.observerCount}")
                Assert.assertTrue("Observers accumulated", model.store.changes.observerCount <= observers)
            }
            runBlocking { model.sharedEngine.waitUntilIdle() }
            val taskReads = reads.filter { it.endsWith("/tasks") }
            println("NOTE_SELF_READS total=${reads.size} tasks=$taskReads")
            Assert.assertTrue("Reminders fetched unrelated channel tasks: $taskReads", taskReads.all { it.endsWith("/channels/$board/tasks") })
            Assert.assertTrue("Repeated entry accumulated refreshes: $taskReads", taskReads.size <= 1)
            compose.onNodeWithText("Other tasks").assertDoesNotExist()
            val pending = runBlocking { model.active!!.engine.snapshot() }
            Assert.assertTrue(pending.running.isEmpty() && pending.queued.isEmpty())
            compose.onNodeWithText("Refresh").performClick()
            runBlocking { model.sharedEngine.waitUntilIdle() }
            Assert.assertEquals(2, reads.count { it.endsWith("/channels/$board/tasks") })
            val evidence = File(base.filesDir, "note-self-evidence").also { it.mkdirs() }
            File(evidence, "list.png").outputStream().use { out -> InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out) }
            gate = CompletableDeferred(); entered = CompletableDeferred()
            compose.onNodeWithText("Refresh").performClick()
            runBlocking { withTimeout(5_000) { entered!!.await() } }
            // A slow shared refresh must not block Back, or resurrect a channel revoked while it was in flight.
            compose.onNodeWithTag("nav.back").performClick()
            runBlocking { model.store.writer.markAccessRemoved(w, AccessTarget.Channel(board)) }
            gate!!.complete(Unit)
            runBlocking { model.sharedEngine.waitUntilIdle() }
            Assert.assertTrue(runBlocking { model.store.reader.channels(w).first { it.id == board }.accessRemoved })
            Assert.assertEquals(3, reads.count { it.endsWith("/channels/$board/tasks") })
            Assert.assertTrue(runBlocking { model.active!!.engine.snapshot() }.scheduled.isEmpty())
        } finally {
            ready = false
            compose.runOnUiThread { (AppModel::class.java.getDeclaredField("viewModelScope").apply { isAccessible = true }.get(model) as CoroutineScope).cancel() }
            runBlocking { model.runtimes.close() }; model.sharedEngine.close(); model.catalog.close()
            root.deleteRecursively()
        }
    }
    private fun SampleTower.workspacesForTest() = studio.otherstuff.ambulando.core.sample.SampleIds.STUDIO
}
