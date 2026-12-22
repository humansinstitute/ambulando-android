package studio.otherstuff.ambulando.app


import android.content.ContextWrapper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.*
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain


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
@RunWith(RobolectricTestRunner::class)
class SelfDeckNavigationTest {
    @get:Rule val compose = createComposeRule()
    private class Memory : VaultSecretStore {
        private var data: ByteArray? = null
        override fun read() = data?.copyOf()
        override fun write(bytes: ByteArray) { data = bytes.copyOf() }
    }
    @Test fun cachedSelfOpensDeckOfflineAndReconnects() = scenario(true)
    @Test fun uncachedSelfDiscoversExistingDeckWithoutCreating() = scenario(false)
    @Test fun absentSelfNeverCreatesAReplacement() = scenario(false, absent = true)
    @Test fun ambiguousSelfNeverChoosesByName() = scenario(true, ambiguous = true)
    @Test fun lockRejectsDelayedDiscovery() = scenario(false, lockDuringDiscovery = true)
    // Main state stays on Android's looper; pre-composition waits must explicitly drain its Robolectric queue.
    private fun awaitModel(timeoutMillis: Long, condition: () -> Boolean) {
        compose.waitUntil(timeoutMillis) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            condition()
        }
    }
    private fun scenario(cached: Boolean, absent: Boolean = false, ambiguous: Boolean = false, lockDuringDiscovery: Boolean = false) {
        Dispatchers.setMain(android.os.Handler(android.os.Looper.getMainLooper()).asCoroutineDispatcher())
        val root = java.nio.file.Files.createTempDirectory("self-deck-navigation").toFile()
        val base = RuntimeEnvironment.getApplication() as android.content.Context
        val context = object : ContextWrapper(base) { override fun getCacheDir() = File(root, "cache").also { it.mkdirs() } }
        val identity = IdentityService(File(root, "vault"), Memory())
        val npub = runBlocking { identity.importIdentity(Bech32.encode("nsec", ByteArray(32) { 29 }), "123456").npub!! }
        val tower = SampleTower(File(root, "tower")).also { it.prepare(npub) }
        val scope = "88888888-8888-4888-8888-888888888888"
        val board = "99999999-9999-4999-8999-999999999999"
        val source = "77777777-7777-4777-8777-777777777777"
        val reads = java.util.Collections.synchronizedList(mutableListOf<String>())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var offline = false
        var ready = false
        val startupReads = CompletableDeferred<Unit>()
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val path = java.net.URI(request.url).path
                if (path.contains("/workspaces/${tower.workspacesForTest()}/notifications/")) startupReads.complete(Unit)
                fun reply(body: JsonObject) = HttpResponse(200, body.toString().toByteArray())
                if (ready) {
                    check(request.method == "GET") { "Solo navigation attempted a mutation" }
                    reads.add(path)
                    if (cached && offline) throw java.io.IOException("Offline test transport")
                }
                if (ready && path.endsWith("/tasks")) return reply(jsonObjectOf("tasks" to if (path.endsWith("/channels/$board/tasks")) listOf(mapOf("id" to source, "workspace_id" to tower.workspacesForTest(), "scope_id" to scope, "channel_id" to board, "title" to "Personal reminder", "state" to "ready", "assigned_to_npub" to npub)) else emptyList<Any>()))
                if (ready && lockDuringDiscovery && path.endsWith("/scopes")) {
                    entered.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                }
                if (ready && path.endsWith("/scopes")) return reply(jsonObjectOf("scopes" to listOf(mapOf("id" to scope, "workspace_id" to tower.workspacesForTest(), "kind" to "dm"))))
                if (ready && path.endsWith("/scopes/$scope/channels")) return reply(jsonObjectOf("channels" to if (absent) emptyList<Any>() else listOf(mapOf("id" to board, "scope_id" to scope, "workspace_id" to tower.workspacesForTest(), "kind" to "dm", "participant_npubs" to listOf(npub)))))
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
            awaitModel(30_000) { model.active?.validated == true }
            // Selecting the already active workspace schedules another asynchronous Home refresh.
            // Drain startup reads before seeding offline rows and measuring Solo traffic.
            if (model.workspace?.id != tower.workspacesForTest()) {
                val opening = compose.runOnIdle { model.openWorkspace(model.entries.first { it.workspace.id == tower.workspacesForTest() }) }
                awaitModel(10_000) { opening.isCompleted }
            }
            awaitModel(10_000) { startupReads.isCompleted }
            awaitModel(10_000) { model.workspace?.id == tower.workspacesForTest() && model.active?.validated == true }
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
            val channel = ChannelRecord(w, board, scope, "Renamed private channel", kind = "dm", updatedAt = "",
                raw = jsonObjectOf("participant_npubs" to listOf(npub)))
            runBlocking {
                if (cached) {
                    model.store.writer.upsertScopes(w, listOf(ScopeRecord(w, scope, "Private", kind = "dm", updatedAt = "")), complete = false)
                    model.store.writer.upsertChannels(w, scope, listOf(channel) + if (ambiguous) listOf(channel.copy(id = source, name = "Note to Self")) else emptyList(), complete = false)
                }
            }
            ready = true
            offline = cached
            compose.onNodeWithTag("sidebar.open").performClick()
            val start = System.nanoTime()
            compose.onNodeWithTag("sidebar.noteToSelf").performClick()
            if (lockDuringDiscovery) {
                awaitModel(5_000) { entered.isCompleted }
                compose.runOnIdle { model.lock() }
                awaitModel(5_000) { model.identityState !is IdentityState.Unlocked }
                release.complete(Unit)
                runBlocking { model.sharedEngine.waitUntilIdle() }
                Assert.assertNotEquals(board, model.context.channelId)
                return
            }
            if (absent || ambiguous) {
                awaitModel(5_000) { model.notice?.contains(if (absent) "unavailable" else "More than one") == true }
                Assert.assertNotEquals(board, model.context.channelId)
                return
            }
            awaitModel(5_000) { model.context.channelId == board && model.section == studio.otherstuff.ambulando.app.ui.shell.AppSection.DECK }
            println("SELF_DECK cached=$cached offline=$offline elapsedMs=${(System.nanoTime()-start)/1_000_000}")
            compose.onNodeWithTag("deck.track").assertIsDisplayed()
            Assert.assertEquals(scope, model.context.scopeId)
            Assert.assertEquals(w, model.workspace!!.id)
            Assert.assertFalse("Cached navigation fetched metadata: $reads", cached && reads.any { it.endsWith("/scopes") || it.endsWith("/channels") || it.endsWith("/me") })
            Assert.assertTrue("Navigation fetched unrelated tasks $reads", reads.filter { it.endsWith("/tasks") }.all { it.endsWith("/channels/$board/tasks") })
            offline = false
            compose.runOnIdle { model.act { model.openSoloDeck(model.activeEntry!!, channel) } }
            runBlocking { model.sharedEngine.waitUntilIdle() }
        } finally {
            release.complete(Unit)
            ready = false
            compose.runOnUiThread { (AppModel::class.java.getDeclaredField("viewModelScope").apply { isAccessible = true }.get(model) as CoroutineScope).cancel() }
            runBlocking { model.runtimes.close() }; model.sharedEngine.close(); model.catalog.close()
            Dispatchers.resetMain()
            root.deleteRecursively()
        }
    }
    private fun SampleTower.workspacesForTest() = SampleIds.STUDIO
}
