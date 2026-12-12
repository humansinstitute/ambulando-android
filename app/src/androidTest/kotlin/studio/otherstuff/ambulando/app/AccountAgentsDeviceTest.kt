package studio.otherstuff.ambulando.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.*
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.sync.SyncEngine
import studio.otherstuff.ambulando.core.transport.*
import java.io.File
import java.nio.file.Files

class AccountAgentsDeviceTest {
    @get:Rule val compose = createComposeRule()
    @Test fun cachedOfflineAgentCanBeEditedAndReopened() {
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
            val key = "s_" + Sha256Hex.of((host + agent).toByteArray()).take(60)
            val json = """{"v":1,"owner":"$owner","host":"$host","agent":"$agent","base":"$agent","key":"$key",
                "revision":"1","name":"Test agent","displayName":"","about":"","instructions":"Old",
                "machine":"Test Mac","status":"offline","request":""}"""
            val cipher = runBlocking { identity.nip44(owner, owner, json, false) }
            val transport = object : HttpTransport {
                var offline = false
                var delivery: JsonObject? = null
                var acknowledge = false
                fun item(slot: String, revision: String, sealed: String) = buildJsonObject {
                    put("key", slot); put("revision", revision); put("ciphertext", sealed)
                    put("updated_at", java.time.Instant.now().toString())
                }
                override suspend fun send(request: HttpRequest): HttpResponse {
                    if (offline) throw java.io.IOException()
                    fun response(body: JsonObject) = HttpResponse(200, body.toString().toByteArray())
                    if (request.method == "PUT") {
                        val body = Json.parseToJsonElement(request.body!!.decodeToString()).jsonObject
                        val edit = item(request.url.substringAfterLast('/'), "1", body.getValue("ciphertext").jsonPrimitive.content)
                        delivery = edit
                        return response(edit)
                    }
                    val snapshot = if (!acknowledge) item(key, "1", cipher) else {
                        val sealed = requireNotNull(delivery).getValue("ciphertext").jsonPrimitive.content
                        val pending = Json.parseToJsonElement(identity.nip44(owner, owner, sealed, true)).jsonObject
                        val receipt = buildJsonObject {
                            pending.forEach { (k, v) -> put(k, v) }
                            put("key", key); put("revision", "2"); put("status", "applied"); put("base", host)
                        }
                        item(key, "2", identity.nip44(owner, owner, receipt.toString(), false))
                    }
                    return response(buildJsonObject {
                        put("items", JsonArray(listOfNotNull(delivery, snapshot)))
                        put("next_after", JsonNull)
                    })
                }
            }
            fun mailbox() = AgentMailbox(root, "https://example.invalid", owner, identity, transport) { true }
            val account = AccountAgents(mailbox(), engine)
            runBlocking { account.box.sync(); transport.offline = true; account.reload() }
            val selected = androidx.compose.runtime.mutableStateOf<String?>(null)
            compose.setContent {
                AmbulandoTheme {
                    PreferencePanes(selected.value != null, { selected.value = null }, index = {
                        AccountAgentList(account, "", selected.value) { selected.value = it }
                    }) {
                        AccountAgentDetail(account, account.rows!!.single { it.selectionId == selected.value })
                    }
                }
            }
            compose.onNodeWithText("Offline").assertIsDisplayed()
            compose.onNodeWithTag("agents.owned").performClick()
            compose.onNodeWithText("Review or edit profile").performClick()
            compose.onNodeWithText("Old").performScrollTo().performTextReplacement("Edited instructions")
            compose.onNodeWithText("Save edit").performClick()
            compose.waitUntil(10000) { account.rows?.singleOrNull()?.queued == true }
            compose.runOnIdle { selected.value = null }
            compose.onNodeWithText("Offline · Pending (saved here)").assertIsDisplayed()
            runBlocking {
                engine.waitUntilIdle()
                Assert.assertEquals("Edited instructions", mailbox().read().single().profile.instructions)
                transport.offline = false
                account.refresh()
                engine.waitUntilIdle()
            }
            compose.onNodeWithText("Offline · Pending").assertIsDisplayed()
            runBlocking {
                transport.acknowledge = true
                account.refresh()
                engine.waitUntilIdle()
            }
            compose.onNodeWithText("Online · Applied").assertIsDisplayed()
        } finally { engine.close(); root.deleteRecursively() }
    }
}
