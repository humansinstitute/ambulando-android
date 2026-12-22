package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.*
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.app.ui.work.GroupedRow
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.surfaces.AgentDirectory
import studio.otherstuff.ambulando.core.sync.SyncEngine
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.surfaces.AgentSection
import java.io.File
import java.nio.file.Files

/** Cached offline editing of a v2 owner profile, read-only review of an earlier version's draft on a v1 host, filters and panes. Isolated store. */
class AccountAgentsDeviceTest {
    @get:Rule val compose = createComposeRule()

    private class Server(val identity: IdentityService, val owner: String, val namespace: String, val hostKey: String, snapshot: String) : HttpTransport {
        var offline = false
        var acknowledge = false
        var delivery: JsonObject? = null
        private val cipher = runBlocking { identity.nip44(owner, owner, snapshot, false) }
        fun item(slot: String, revision: String, sealed: String) = buildJsonObject {
            put("key", slot); put("revision", revision); put("ciphertext", sealed)
            put("updated_at", java.time.Instant.now().toString())
        }
        override suspend fun send(request: HttpRequest): HttpResponse {
            if (offline) throw java.io.IOException()
            fun response(body: JsonObject) = HttpResponse(200, body.toString().toByteArray())
            // Only this test's namespace holds records; the other namespace is empty.
            if (!request.url.contains("/$namespace")) return response(buildJsonObject { put("items", JsonArray(emptyList())); put("next_after", JsonNull) })
            if (request.method == "PUT") {
                val body = Json.parseToJsonElement(request.body!!.decodeToString()).jsonObject
                val edit = item(request.url.substringAfterLast('/'), "1", body.getValue("ciphertext").jsonPrimitive.content)
                delivery = edit
                return response(edit)
            }
            val snapshot = if (!acknowledge) item(hostKey, "1", cipher) else {
                val sealed = requireNotNull(delivery).getValue("ciphertext").jsonPrimitive.content
                val pending = Json.parseToJsonElement(identity.nip44(owner, owner, sealed, true)).jsonObject
                val receipt = buildJsonObject {
                    pending.forEach { (k, v) -> put(k, v) }
                    put("key", hostKey); put("revision", "2"); put("status", "applied"); put("base", "3".repeat(64))
                }
                item(hostKey, "2", identity.nip44(owner, owner, receipt.toString(), false))
            }
            return response(buildJsonObject {
                put("items", JsonArray(listOfNotNull(delivery, snapshot).sortedBy { it.getValue("key").jsonPrimitive.content }))
                put("next_after", JsonNull)
            })
        }
    }

    @Test fun olderHostKeepsEarlierDraftForReviewWithoutSending() = run(AgentSlots.V1)
    @Test fun cachedOfflineOwnerProfileCanBeEditedAndReopened() = run(AgentSlots.V2)

    /** Filters and adaptive panes over merged owned + workspace rows, at phone and tablet widths. */
    @Test fun filtersAndAdaptivePanes() {
        val owned = NostrKeysForTest.npub("2")
        val coworker = NostrKeysForTest.npub("5")
        val rows = listOf(
            studio.otherstuff.ambulando.core.surfaces.WorkspaceAgentRecord("w", "a", coworker, "Coworker", null, emptyList(), 0, true, false, 1, "", buildJsonObject { }),
        )
        val entries = AgentDirectory.merge(emptyList(), rows, listOf(owned to "Helper"), true)
        val width = mutableStateOf(360)
        val filter = mutableStateOf(studio.otherstuff.ambulando.core.surfaces.AgentFilter.ALL)
        val selected = mutableStateOf<String?>(null)
        compose.setContent {
            AmbulandoTheme {
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.wrapContentWidth(androidx.compose.ui.Alignment.Start, unbounded = true).width(width.value.dp)) {
                    PreferencePanes(selected.value != null, { selected.value = null }, index = {
                        Column {
                            AgentFilterChips(filter.value) { filter.value = it }
                            AgentDirectory.visible(entries, filter.value, "").forEach { e ->
                                GroupedRow(true, true, onClick = { selected.value = e.id }, tag = "agents.row") {
                                    AgentRowBody(e.name, "Status unknown", e.badges(), selected.value == e.id)
                                }
                            }
                        }
                    }) { androidx.compose.material3.Text("Detail " + selected.value, androidx.compose.ui.Modifier.testTagFor("agents.detail")) }
                }
            }
        }
        compose.onAllNodesWithTag("agents.row").assertCountEquals(2)
        // Android cannot host agents, so This device is not offered.
        compose.onNodeWithTag("agents.filter.device").assertDoesNotExist()
        compose.onNodeWithTag("agents.filter.mine").performClick()
        compose.onAllNodesWithTag("agents.row").assertCountEquals(0)
        compose.onNodeWithTag("agents.filter.workspace").performClick()
        compose.onAllNodesWithTag("agents.row").assertCountEquals(2)
        compose.onAllNodesWithTag("agents.row").onFirst().performClick()
        // Phone: the detail replaces the list with a back control.
        compose.onNodeWithTag("detail.back").assertIsDisplayed()
        compose.onAllNodesWithTag("agents.row").assertCountEquals(0)
        // Tablet: list and detail side by side, no back control.
        compose.runOnIdle { width.value = 680 }
        compose.onNodeWithTag("agents.detail").assertIsDisplayed()
        compose.onAllNodesWithTag("agents.row").assertCountEquals(2)
        compose.onNodeWithTag("detail.back").assertDoesNotExist()
    }

    private object NostrKeysForTest { fun npub(digit: String) = studio.otherstuff.ambulando.core.nostr.NostrKeys.npub(digit.repeat(64))!! }
    private fun androidx.compose.ui.Modifier.testTagFor(tag: String) = this.then(androidx.compose.ui.Modifier.testTag(tag))

    /** An older host is read-only; a draft saved by an earlier build stays here, visible and discardable, and is never sent. */
    private fun legacyReview(account: AccountAgents, transport: Server, engine: SyncEngine) {
        runBlocking {
            val row = account.rows!!.single().legacy.single()
            account.agents.legacy.save(row, OwnedAgentEdit(row.host, row.agent, row.hostProfile.revision, "Test agent", "", "", "Earlier draft"))
            account.reload()
        }
        compose.onNodeWithText("Offline · Waiting for review (saved here)").assertIsDisplayed()
        compose.onNodeWithText("Mine · Edit saved here").assertIsDisplayed()
        compose.onNodeWithTag("agents.owned").performClick()
        compose.onNodeWithText("Review or edit profile").performClick()
        compose.onNodeWithText("This host runs an older version. Update it to edit this profile here.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Earlier draft").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Save edit").assertDoesNotExist()
        runBlocking {
            transport.offline = false
            account.refresh()
            engine.waitUntilIdle()
        }
        Assert.assertNull("legacy draft must not be sent", transport.delivery)
        Assert.assertTrue(account.rows!!.single().queued)
        compose.onNodeWithText("Discard local edit").performClick()
        compose.waitUntil(10000) { account.rows?.singleOrNull()?.queued == false }
        compose.onNodeWithText("Offline").assertIsDisplayed()
    }

    @Test fun signedRuntimeQueuesOnlyConfirmedHostControlOffline() {
        val root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath(), "owned").toFile()
        val engine = SyncEngine()
        try {
            val identity = IdentityService(File(root, "vault"), object : VaultSecretStore {
                private var data: ByteArray? = null
                override fun read() = data?.copyOf()
                override fun write(bytes: ByteArray) { data = bytes.copyOf() }
            })
            val owner = runBlocking { identity.createIdentity("123456"); identity.publicKeyHex() }
            val host = "1".repeat(64)
            val secret = ByteArray(32) { 2 }
            val agent = NostrKeys.publicKeyHex(secret)
            val key = AgentSlots.host(host, agent)
            val ownerNpub = checkNotNull(NostrKeys.npub(owner))
            val home = Server(identity, owner, AgentSlots.V2, key,
                """{"v":1,"owner":"$owner","host":"$host","agent":"$agent","base":"$agent","key":"$key",
                "revision":"1","name":"Fixture","displayName":"","about":"","instructions":"",
                "machine":"Test Mac","status":"online","request":""}""")
            val origin = "https://example.invalid"
            fun signed(runtime: Boolean): JsonObject {
                val data = if (runtime) listOf("", "", "", """{"desired":"enabled","connection":"online",
                    "version":"1","build":"42","provider":"local","model":"","cli":"pi","internet":"off",
                    "expires":0,"enrolled":1,"automatic":false,"routerAvailable":false,"claudeAvailable":false,
                    "piAvailable":true,"installed":["pi"],"trusted":["$ownerNpub"],"activity":[],"folders":{}}""", "")
                    else listOf("Fixture", "", "", "Signed", "")
                val fields = listOf(if (runtime) "runtime" else "snapshot", origin, AgentSlots.V3, owner, host,
                    agent, "workspace", "application", "1", agent, "", "online") + data
                val event = NostrKeys.sign(NostrEventTemplate(4279619, listOf(listOf("protocol", "org.ambulando.management.v1")),
                    JsonArray(fields.map(::JsonPrimitive)).toString()), secret)
                return home.item(if (runtime) "r_" + key.drop(2) else key, "1",
                    runBlocking { identity.nip44(owner, owner, event.toJson(), false) })
            }
            val items = JsonArray(listOf(signed(true), signed(false)))
            val server = object : HttpTransport {
                override suspend fun send(request: HttpRequest): HttpResponse {
                    if (home.offline || !request.url.contains(AgentSlots.V3)) return home.send(request)
                    check(request.method == "GET")
                    return HttpResponse(200, buildJsonObject {
                        put("items", items); put("next_after", JsonNull)
                    }.toString().toByteArray())
                }
            }
            fun client() = OwnedAgents(root, origin, owner, identity, server, { setOf("workspace" to "application") }) { true }
            val account = AccountAgents(ownerNpub, client(), engine)
            runBlocking { account.agents.sync(); account.reload() }
            home.offline = true
            compose.setContent {
                AmbulandoTheme {
                    Column {
                        val row = account.rows!!.single()
                        AgentRuntimeControls(account, row, AgentSection.OVERVIEW)
                        AgentSpendingControls(account, row)
                    }
                }
            }
            compose.onNodeWithText("Agent spending · Unavailable").assertExists()
            compose.onNodeWithText("Allow spending…").assertDoesNotExist()
            compose.onNodeWithText("Stop").performClick()
            compose.onNodeWithText("Cancel").performClick()
            Assert.assertFalse(runBlocking { client().read().single().queued })
            compose.onNodeWithText("Stop").performClick()
            compose.onNodeWithText("Sign and queue").performClick()
            compose.waitUntil(10000) { account.rows?.singleOrNull()?.queued == true }
            runBlocking {
                engine.waitUntilIdle()
                val saved = client().read().single()
                Assert.assertEquals(AgentControl("stop"), saved.runtimeCommand)
                Assert.assertEquals(ProfileState.PENDING, saved.runtimeState)
                Assert.assertEquals("Signed", saved.profile!!.instructions)
                Assert.assertNull(home.delivery)
            }
        } finally { engine.close(); root.deleteRecursively() }
    }

    private fun run(namespace: String) {
        val root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath(), "owned").toFile()
        val engine = SyncEngine()
        try {
            val identity = IdentityService(File(root, "vault"), object : VaultSecretStore {
                private var data: ByteArray? = null
                override fun read() = data?.copyOf()
                override fun write(bytes: ByteArray) { data = bytes.copyOf() }
            })
            val owner = runBlocking { identity.createIdentity("123456"); identity.publicKeyHex() }
            val host = "1".repeat(64)
            val agent = "2".repeat(64)
            val key = AgentSlots.host(host, agent)
            val json = """{"v":1,"owner":"$owner","host":"$host","agent":"$agent","base":"$agent","key":"$key",
                "revision":"1","name":"Test agent","displayName":"","about":"","instructions":"Old",
                "machine":"Test Mac","status":"offline","request":""}"""
            val transport = Server(identity, owner, namespace, key, json)
            fun agents() = OwnedAgents(root, "https://example.invalid", owner, identity, transport) { true }
            val account = AccountAgents(requireNotNull(studio.otherstuff.ambulando.core.nostr.NostrKeys.npub(owner)), agents(), engine)
            runBlocking { account.agents.sync(); transport.offline = true; account.reload() }
            Assert.assertEquals(namespace == AgentSlots.V2, account.rows!!.single().migrated)
            val selected = mutableStateOf(false)
            compose.setContent {
                AmbulandoTheme {
                    PreferencePanes(selected.value, { selected.value = false }, index = {
                        val now = rememberNow()
                        Column {
                            AgentDirectory.merge(account.rows.orEmpty(), emptyList(), emptyList(), true).forEach { e ->
                                GroupedRow(true, true, onClick = { selected.value = true }, tag = "agents.owned") {
                                    AgentRowBody(e.name, e.owned!!.statusLine(now), e.badges(), false)
                                }
                            }
                        }
                    }) {
                        OwnedAgentOverview(account, account.rows!!.single())
                    }
                }
            }
            if (namespace == AgentSlots.V1) {
                legacyReview(account, transport, engine)
                return
            }
            compose.onNodeWithText("Offline").assertIsDisplayed()
            compose.onNodeWithTag("agents.owned").performClick()
            compose.onNodeWithText("Review or edit profile").performClick()
            compose.onNodeWithText("Old").performScrollTo().performTextReplacement("Edited instructions")
            compose.onNodeWithText("Save edit").performClick()
            compose.waitUntil(10000) { account.rows?.singleOrNull()?.queued == true }
            compose.runOnIdle { selected.value = false }
            compose.onNodeWithText("Offline · Pending (saved here)").assertIsDisplayed()
            compose.onNodeWithText("Mine · Edit saved here").assertIsDisplayed()
            runBlocking {
                engine.waitUntilIdle()
                Assert.assertEquals("Edited instructions", agents().read().single().profile!!.instructions)
                transport.offline = false
                account.refresh()
                engine.waitUntilIdle()
            }
            compose.onNodeWithText("Offline · Pending").assertIsDisplayed()
            Assert.assertTrue(requireNotNull(transport.delivery).getValue("key").jsonPrimitive.content.startsWith("p_"))
            runBlocking {
                transport.acknowledge = true
                account.refresh()
                engine.waitUntilIdle()
            }
            compose.onNodeWithText("Online").assertIsDisplayed()
            Assert.assertEquals(ProfileState.UP_TO_DATE, account.rows!!.single().state)
        } finally { engine.close(); root.deleteRecursively() }
    }
}
