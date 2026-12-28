package studio.otherstuff.ambulando.app


import android.content.ContextWrapper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain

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
class SoloUnreadCallSiteTest {
    @get:Rule val compose = createComposeRule()
    private class Memory : VaultSecretStore {
        private var data: ByteArray? = null
        override fun read() = data?.copyOf()
        override fun write(bytes: ByteArray) { data = bytes.copyOf() }
    }
    @Test fun sqliteIncomingActivityMakesAssignedSoloBoldAndUnreadThenClearsOffline() = scenario()
    private fun scenario() {
        Dispatchers.setMain(android.os.Handler(android.os.Looper.getMainLooper()).asCoroutineDispatcher())
        val root = java.nio.file.Files.createTempDirectory("solo-unread-callsite").toFile()
        val base = RuntimeEnvironment.getApplication() as android.content.Context
        val context = object : ContextWrapper(base) { override fun getCacheDir() = File(root, "cache").also { it.mkdirs() } }
        val identity = IdentityService(File(root, "vault"), Memory())
        val npub = runBlocking { identity.importIdentity(Bech32.encode("nsec", ByteArray(32) { 29 }), "123456").npub!! }
        val tower = SampleTower(File(root, "tower")).also { it.prepare(npub) }
        val scope = "88888888-8888-4888-8888-888888888888"
        val board = "99999999-9999-4999-8999-999999999999"
        val source = "77777777-7777-4777-8777-777777777777"
        val agent = Bech32.encode("npub", ByteArray(32) { 31 })
        val reads = java.util.Collections.synchronizedList(mutableListOf<String>())
        var offline = false
        var ready = false
        val startupReads = CompletableDeferred<Unit>()
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val path = java.net.URI(request.url).path
                if (path.contains("/workspaces/${tower.workspacesForTest()}/notifications/")) startupReads.complete(Unit)
                fun reply(body: JsonObject) = HttpResponse(200, body.toString().toByteArray())
                if (ready && offline) throw java.io.IOException("Offline test transport")
                if (ready) {
                    check(request.method == "GET") { "Solo navigation attempted a mutation" }
                    reads.add(path)
                }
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
            val channel = ChannelRecord(w, board, scope, "Old agent name", kind = "dm", updatedAt = "",
                raw = jsonObjectOf("participant_npubs" to listOf(npub, agent)))
            val assignment = studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffAssignment(
                w, model.workspace!!.ownerNpub!!, model.workspace!!.appNpub, 1, scope, agent, "Rick", null,
                scope, npub, "2026-11-29T00:00:00Z")
            runBlocking {
                studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffStore.saveAssignment(model.store,
                    model.connection!!.id, w, model.workspace!!.appNpub, assignment)
                run {
                    model.store.writer.upsertScopes(w, listOf(ScopeRecord(w, scope, "Private", kind = "dm", updatedAt = "")), complete = false)
                    model.store.writer.upsertChannels(w, scope, listOf(channel), complete = false)
                }
            }
            compose.runOnIdle { model.chiefOfStaffAssignment = assignment }
            val c = model.connection!!
            fun choose(value: String, workspace: String = w, app: String = model.workspace!!.appNpub) = runBlocking {
                model.store.writer.setState("ambulando.chief-of-staff.v1:${c.id}:${c.signerNpub}:$app:$workspace",
                    """{"ready":true,"row":{"value":"$value","row_version":1}}""")
            }
            runBlocking { model.store.writer.replaceMembers(w, listOf(
                studio.otherstuff.ambulando.core.transport.MemberRecord(w, scope, agent, "agent", "Rick"))) }
            choose(agent)
            ready = true
            offline = true
            compose.onNodeWithTag("sidebar.open").performClick()
            run {
                // No network is available: persisted incoming activity must update the actual fixed shortcut.
                val state = ViewStateRecord(w, ViewStateRecord.ResourceType.THREAD, source, scope, board,
                    2, 1, rowVersion = 1, updatedAt = "2026-12-07T00:00:00Z")
                runBlocking { model.store.writer.upsertViewStates(w, listOf(state)) }
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("sidebar.chiefOfStaff.dm.unread", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithContentDescription("Open Rick’s Deck, unread").assertIsDisplayed()
                assertRickWeight(androidx.compose.ui.text.font.FontWeight.Bold)
                runBlocking { model.store.writer.markViewedLocally(w, listOf(ViewedResource(state.resourceType, source, 2))) }
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("sidebar.chiefOfStaff.dm.unread", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
                assertRickWeight(androidx.compose.ui.text.font.FontWeight.Normal)
                // An acknowledged own update has no unread cursor gap.
                runBlocking { model.store.writer.upsertViewStates(w, listOf(state.copy(activityVersion = 3, viewedActivityVersion = 3, rowVersion = 2))) }
                compose.waitForIdle()
                compose.onNodeWithTag("sidebar.chiefOfStaff.dm.unread", useUnmergedTree = true).assertDoesNotExist()
            }
            // Persist another incoming update and exercise the same mounted sidebar through mapping changes.
            runBlocking { model.store.writer.upsertViewStates(w, listOf(ViewStateRecord(w,
                ViewStateRecord.ResourceType.THREAD, source, scope, board, 4, 3, rowVersion = 3, updatedAt = "2026-12-07T00:01:00Z"))) }
            assertUnread(true)
            val preferenceKey = studio.otherstuff.ambulando.core.sync.AttentionPreferenceState.key(model.connection!!.id, w)
            runBlocking { model.store.writer.setState(preferenceKey,
                studio.otherstuff.ambulando.core.sync.AttentionPreferenceState(desired =
                    studio.otherstuff.ambulando.core.preferences.AttentionTypes().withEnabled("chat", false).encode()).encode()) }
            assertUnread(false)
            runBlocking { model.store.writer.setState(preferenceKey, studio.otherstuff.ambulando.core.sync.AttentionPreferenceState().encode()) }
            assertUnread(true)
            choose("")
            assertUnread(false)
            choose(agent)
            assertUnread(true)
            // Same channel label/ID cannot substitute another viewer's DM.
            runBlocking { model.store.writer.upsertChannels(w, scope, listOf(channel.copy(rowVersion = 2,
                raw = jsonObjectOf("participant_npubs" to listOf(Bech32.encode("npub", ByteArray(32) { 33 }), agent)))), complete = false) }
            assertUnread(false)
            runBlocking { model.store.writer.upsertChannels(w, scope, listOf(channel.copy(rowVersion = 3)), complete = false) }
            assertUnread(true)
            runBlocking { model.store.writer.markAccessRemoved(w, AccessTarget.Channel(board)) }
            assertUnread(false)
            runBlocking { model.store.writer.upsertChannels(w, scope, listOf(channel.copy(rowVersion = 4)), complete = false) }
            assertUnread(true)
            choose("")
            assertUnread(false)
            choose(agent, workspace = "other-workspace")
            choose(agent, app = Bech32.encode("npub", ByteArray(32) { 34 }))
            assertUnread(false)
            choose(agent)
            assertUnread(true)
            Assert.assertTrue("The fixture remained offline", offline)
        } finally {
            ready = false
            compose.runOnUiThread { (AppModel::class.java.getDeclaredField("viewModelScope").apply { isAccessible = true }.get(model) as CoroutineScope).cancel() }
            runBlocking { model.runtimes.close() }; model.sharedEngine.close(); model.catalog.close()
            Dispatchers.resetMain()
            root.deleteRecursively()
        }
    }
    private fun assertUnread(expected: Boolean) {
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("sidebar.chiefOfStaff.dm.unread", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() == expected
        }
        compose.waitForIdle()
        if (expected) assertRickWeight(androidx.compose.ui.text.font.FontWeight.Bold)
    }
    private fun assertRickWeight(expected: androidx.compose.ui.text.font.FontWeight) {
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithText("Rick", useUnmergedTree = true).performSemanticsAction(
            androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
        Assert.assertEquals(expected, layouts.single().layoutInput.style.fontWeight)
    }
    private fun awaitModel(timeout: Long, condition: () -> Boolean) {
        compose.waitUntil(timeout) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            condition()
        }
    }
    private fun SampleTower.workspacesForTest() = SampleIds.STUDIO
}
