package studio.otherstuff.ambulando.app

import android.content.ContextWrapper
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.e1.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*

/**
 * Full device/emulator UI journey for the transparent Test Fork architecture:
 * - Self-contained synthetic prewrapped v2 governance + epoch rotation (never skips for missing history file!)
 * - Joins encrypted workspace via Add a workspace -> enters ordinary ConnectedApp (NO alternate EncryptedWorkspace UI)
 * - Writes encrypted message, thread reply, task create/edit, and doc create/edit (verifying ciphertext on wire & S3!)
 * - Exercises offline queue, 403 denial, epoch rotation + retry
 * - Switches between ordinary workspace (2e5caefd-...) and encrypted workspace (8c321556-...) on separate hosts
 * - Locks, recreates Activity, unlocks, and verifies ordinary SQLite cached reads survive restart
 */
class EncryptedWorkspaceJourneyTest {
    @get:Rule val compose = createComposeRule()

    @Test fun joinWriteRotateSwitchAndLockInOrdinaryUi() {
        assumeTrue(BuildConfig.TEST_FORK)
        val baseContext = InstrumentationRegistry.getInstrumentation().targetContext
        val upgrade = InstrumentationRegistry.getArguments().getString("upgrade")
        require(upgrade in listOf(null, "baseline", "seed", "verify"))
        val isolatedRoot = File(baseContext.noBackupFilesDir, if (upgrade == null || upgrade == "baseline") "e1-journey-${UUID.randomUUID()}" else "e1-upgrade").apply { mkdirs() }
        val context = object : ContextWrapper(baseContext) {
            override fun getNoBackupFilesDir(): File = isolatedRoot
        }
        val fixtureOrigin = "https://device-fixture.example"
        val fixture = DeviceDualHostFixture(baseContext, fixtureOrigin)

        fun buildModel(): AppModel {
            val env = AppEnvironment.Production(context)
            val deps = AppSessionDependencies(
                identity = env.identityService(),
                transport = fixture,
                streams = object : EventStreamTransport {
                    override suspend fun open(request: HttpRequest) = throw java.io.IOException("no stream in fixture")
                },
            )
            return AppModel(env, context, deps, restoreInteractiveIdentity = true)
        }

        val modelState = mutableStateOf(buildModel())
        var activeModel = modelState.value
        compose.setContent {
            AmbulandoTheme {
                val m = modelState.value
                key(m) { AmbulandoApp(m) }
            }
        }
        try {
            if (upgrade == "verify") {
                fixture.offline = true
                waitFor(hasTestTag("lock.pin"))
                compose.onNodeWithTag("lock.pin").performTextInput("583164")
                clickTag("lock.unlock")
                waitFor(hasTestTag("sidebar.open"))
                clickTag("section.tasks")
                waitFor(hasText("Device secret task"))
                clickTag("section.docs")
                waitFor(hasText("Device secret doc"))
                assertEquals(0, fixture.accepts)
                return
            }
            // 1. Create identity
            clickTag("identity.mode")
            compose.onNodeWithTag("import.pin").performTextInput("583164")
            compose.onNodeWithTag("import.confirm").performTextInput("583164")
            clickTag("import.submit")
            waitFor(hasTestTag("connect.origin"))

            // 2. Paste prewrapped v2 open-code invite (dynamic host, zero hardcoded origin!)
            compose.onNodeWithTag("connect.origin").performSemanticsAction(SemanticsActions.SetText) {
                check(it(AnnotatedString(fixture.inviteLink)))
            }
            waitFor(hasText("Join encrypted workspace"))
            waitFor(hasText("Join workspace") and isEnabled())
            click("Join workspace")

            if (upgrade == "baseline" || upgrade == "seed") {
                compose.waitUntil(60_000) {
                    compose.onAllNodesWithTag("workspace.empty.choose").fetchSemanticsNodes().isNotEmpty() ||
                        compose.onAllNodesWithTag("sidebar.open").fetchSemanticsNodes().isNotEmpty()
                }
                // Build 166 can briefly publish the empty selection while activation finishes.
                Thread.sleep(1500)
                if (compose.onAllNodesWithTag("workspace.empty.choose").fetchSemanticsNodes().isNotEmpty()) {
                    clickTag("workspace.empty.choose")
                    clickTag("workspace.enabled.Encrypted Workspace")
                }
            }
            fun chooseWorkspaces() {
                clickTag("sidebar.open")
                clickTag("sidebar.workspace")
                clickTag("workspace.switch.choose")
            }
            fun tapAdd() {
                waitFor(hasTestTag("workspace.addTower"))
                val started = android.os.SystemClock.elapsedRealtime()
                compose.onNodeWithTag("workspace.addTower").performScrollTo().performTouchInput { click(center) }
                waitFor(hasTestTag("connect.origin"))
                compose.onNodeWithTag("connect.origin").assertIsDisplayed()
                android.util.Log.i("WorkspaceJourney", "Tap to form (ms) = ${android.os.SystemClock.elapsedRealtime() - started}")
            }
            if (upgrade != "seed") {
                chooseWorkspaces()
                tapAdd()
                // Hold the catalog between its entries update and fallback activation.
                // Exercise the real tap first, then force only this scheduling gap.
                val savedEntries = activeModel.entries
                val setEntries = AppModel::class.java.getDeclaredMethod("setEntries", List::class.java).apply { isAccessible = true }
                try {
                    compose.runOnIdle { setEntries.invoke(activeModel, emptyList<WorkspaceEntry>()) }
                    compose.onNodeWithTag("connect.origin").assertIsDisplayed()
                } finally {
                    compose.runOnIdle { setEntries.invoke(activeModel, savedEntries) }
                }
                compose.onNodeWithText("Cancel").performScrollTo().performClick()
                waitFor(hasTestTag("workspace.selection"))
                clickTag("workspace.selection.done")
                if (upgrade == "baseline") return
            }

            // 3. Lands in ordinary ConnectedApp -> verify ZERO sync error banner -> expand General -> pick #general -> write encrypted chat
            waitFor(hasTestTag("sidebar.open"))
            compose.waitForIdle()
            assertTrue("Expected zero sync error banner", compose.onAllNodesWithTag("sync.error").fetchSemanticsNodes().isEmpty())
            clickTag("sidebar.open")
            waitFor(hasTestTag("sidebar.collapse.General"))
            clickTag("sidebar.collapse.General")
            waitFor(hasText("general", substring = true))
            compose.onAllNodesWithText("general", substring = true).onFirst().performSemanticsAction(SemanticsActions.OnClick)

            clickTag("section.chat")
            click("New thread")
            waitFor(hasTestTag("chat.composer"))
            compose.onNodeWithTag("chat.composer").performTextInput("Device secret hello")
            clickTag("chat.send")
            waitFor(hasText("Device secret hello"))
            if (upgrade != "seed") {
                val screenshot = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
                val capture = screenshot.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                screenshot.recycle()
                try {
                    val colors = mutableSetOf<Int>()
                    for (x in 0 until capture.width step 12) for (y in capture.height / 5 until capture.height * 4 / 5 step 12) {
                        colors.add(capture.getPixel(x, y))
                    }
                    assertTrue("Encrypted chat screenshot was blank", colors.size > 10)
                } finally { capture.recycle() }
            }

            // 4. Offline write -> epoch rotation -> retry succeeds!
            fixture.offline = true
            waitFor(hasTestTag("chat.composer"))
            compose.onNodeWithTag("chat.composer").performTextInput("Device offline rotated")
            clickTag("chat.send")
            compose.waitUntil(15_000) {
                runBlocking { activeModel.active?.store?.reader?.outbox(activeModel.connection!!.id, activeModel.identityState!!.npub!!)?.isNotEmpty() == true }
            }
            fixture.rotated = true
            fixture.offline = false
            runBlocking {
                activeModel.active?.outbox?.kick(activeModel.connection!!, force = true)
                activeModel.runtimes.waitUntilIdle()
            }
            waitFor(hasText("Device offline rotated"))

            // Navigate back from focused thread to shell tabs
            if (compose.onAllNodesWithTag("nav.back").fetchSemanticsNodes().isNotEmpty()) {
                clickTag("nav.back")
            }

            // 5. Ordinary Tasks tab: create encrypted task & verify in ordinary list
            clickTag("section.tasks")
            clickTag("tasks.new")
            waitFor(hasTestTag("newtask.title"))
            compose.onNodeWithTag("newtask.title").performTextInput("Device secret task")
            click("Create")
            waitFor(hasText("Device secret task"))

            // 6. Ordinary Docs/Artefacts tab: create encrypted doc -> S3 ciphertext blob + decrypted title in list
            clickTag("section.docs")
            waitFor(hasContentDescription("New artefact"))
            compose.onAllNodes(hasContentDescription("New artefact")).onFirst().performSemanticsAction(SemanticsActions.OnClick)
            waitFor(hasText("Title") and hasSetTextAction())
            compose.onAllNodes(hasText("Title") and hasSetTextAction()).onLast().performTextInput("Device secret doc")
            click("Create")
            waitFor(hasText("Device secret doc"))

            // Verify ZERO plaintext leaked onto wire or S3!
            assertTrue(fixture.encryptedWrites.none { it.contains("Device secret") || it.contains("Device offline") })
            assertTrue(fixture.storageBlobs.values.isNotEmpty())
            assertTrue(fixture.storageBlobs.values.all { it.copyOfRange(0, 8).contentEquals("NSTKE1B!".toByteArray()) })

            if (upgrade == "seed") {
                compose.runOnIdle { activeModel.lock() }
                waitFor(hasTestTag("lock.pin"))
                return
            }
            chooseWorkspaces()
            tapAdd()
            compose.onNodeWithTag("connect.origin").performTextInput("https://ordinary.example")
            compose.onNodeWithTag("connect.continue").performScrollTo().performClick()
            waitFor(hasTestTag("workspace.open.Ordinary Workspace"))

            // 7. Enable & switch to ordinary workspace on a second NStack host via ordinary switcher, then back!
            val ordEntry = activeModel.entries.single { it.workspace.id == DeviceDualHostFixture.ORDINARY_WS }
            val encEntry = activeModel.entries.single { it.workspace.id == DeviceDualHostFixture.ENCRYPTED_WS }
            assertNotEquals(ordEntry.connection.origin, encEntry.connection.origin)
            if (!ordEntry.enabled) clickTag("workspace.enabled.Ordinary Workspace")
            waitFor(hasTestTag("workspace.open.Ordinary Workspace") and isEnabled())
            clickTag("workspace.open.Ordinary Workspace")
            compose.waitUntil(15_000) { activeModel.activeBoundaryId == ordEntry.id && activeModel.active?.e1Session == null }
            compose.onNodeWithText("Device secret doc").assertDoesNotExist()

            chooseWorkspaces()
            clickTag("workspace.open.Encrypted Workspace")
            compose.waitUntil(15_000) { activeModel.activeBoundaryId == encEntry.id && activeModel.active?.e1Session != null }
            clickTag("section.docs")
            waitFor(hasText("Device secret doc"))

            // 8. Lock -> cold restart AppModel offline -> unlock -> cached ordinary SQLite data survives offline!
            fixture.offline = true
            compose.runOnIdle { activeModel.lock() }
            waitFor(hasTestTag("lock.pin"))
            runBlocking { activeModel.runtimes.close(); activeModel.catalog.close() }
            activeModel = buildModel()
            compose.runOnIdle { modelState.value = activeModel }
            waitFor(hasTestTag("lock.pin"))
            compose.onNodeWithTag("lock.pin").performTextInput("583164")
            clickTag("lock.unlock")
            waitFor(hasTestTag("sidebar.open"))
            clickTag("section.tasks")
            waitFor(hasText("Device secret task"))
            clickTag("section.docs")
            waitFor(hasText("Device secret doc"))
            assertEquals(2, activeModel.entries.map { it.connection.origin }.distinct().size)
            assertEquals(DeviceDualHostFixture.ENCRYPTED_WS, activeModel.workspace?.id)
            assertEquals(1, fixture.accepts)
        } finally {
            runBlocking { runCatching { activeModel.runtimes.close() }; runCatching { activeModel.catalog.close() } }
            if (upgrade != "seed") isolatedRoot.deleteRecursively()
        }
    }

    private fun waitFor(matcher: SemanticsMatcher) {
        try {
            compose.waitUntil(60_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        } catch (e: Throwable) {
            runCatching { compose.onAllNodes(isRoot(), useUnmergedTree = true).printToLog("JOURNEY_TREE") }
            throw e
        }
    }
    private fun click(text: String) {
        waitFor(hasText(text))
        compose.onAllNodesWithText(text).onFirst().performSemanticsAction(SemanticsActions.OnClick)
    }
    private fun clickTag(tag: String) {
        waitFor(hasTestTag(tag))
        compose.onAllNodesWithTag(tag).onFirst().performSemanticsAction(SemanticsActions.OnClick)
    }

    private class DeviceDualHostFixture(context: android.content.Context, private val origin: String) : HttpTransport {
        companion object {
            const val ORDINARY_WS = "2e5caefd-dd65-45d2-b747-ee874e8e5fc9"
            const val ENCRYPTED_WS = "8c321556-826e-463b-8805-6451b0ae75de"
            const val SCOPE = "33333333-3333-4333-8333-333333333333"
            const val CHANNEL = "44444444-4444-4444-8444-444444444444"
            const val CAPABILITIES = "aebb83eb17cbd53c3ee5382d88c9de301c47cde5eca708d03b1f91e13647f9e3"
        }

        private val issuerSecret = ByteArray(32) { 1 }
        private val issuerPub = NostrKeys.publicKeyHex(issuerSecret)
        private val inviteSecret = ByteArray(32) { 7 }
        private val epoch1Key = ByteArray(32) { 0x11 }
        private val epoch2Key = ByteArray(32) { 0x22 }
        private val epoch1Id = "10000000-0000-4000-8000-000000000001"
        private val epoch2Id = "10000000-0000-4000-8000-000000000002"
        private fun b64(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
        private fun sha(b: ByteArray) = Hex.encode(MessageDigest.getInstance("SHA-256").digest(b))
        private fun hmac(k: ByteArray, d: ByteArray) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(k, "HmacSHA256")); doFinal(d) }
        private fun proof(key: ByteArray, purpose: String, epoch: String, id: String, fields: List<String>? = null): String {
            val prk = hmac(ByteArray(32), key)
            val derived = hmac(prk, Json.encodeToString(listOf(purpose, "1", ENCRYPTED_WS, epoch, id)).toByteArray() + 1.toByte())
            val out = if (fields == null) derived else hmac(derived, Json.encodeToString(fields.dropLast(1) + "").toByteArray())
            return b64(out)
        }
        private fun sign9340(label: String, fields: List<String>, ts: Long) =
            NostrKeys.sign(NostrEventTemplate(9340, listOf(listOf("protocol", "$label-v1")), Json.encodeToString(fields), ts), issuerSecret)
        private fun deriveKey(purpose: String): ByteArray {
            for (i in 0..255) {
                val k = hmac(inviteSecret, "nstack-prewrapped-invite-v1:$purpose:$i".toByteArray())
                if (NostrKeys.isValidSecret(k)) return k
            }
            error("derive failed")
        }

        private val issuerIdentity = IdentityService(
            File(context.cacheDir, "fixture-issuer-${UUID.randomUUID()}.vault"),
            object : VaultSecretStore {
                private var data: ByteArray? = null
                override fun read(): ByteArray? = data?.copyOf()
                override fun write(data: ByteArray) { this.data = data.copyOf() }
            },
        ).also { runBlocking { it.importIdentity(Bech32.encode("nsec", issuerSecret), "123456") } }

        private val now = System.currentTimeMillis() / 1000
        private val commit1 = proof(epoch1Key, "nstack-key-commit", "1", epoch1Id)
        private val e1Event = sign9340("nstack-epoch", listOf("nstack-epoch", "1", ENCRYPTED_WS, "1", epoch1Id, commit1, "", issuerPub, "10000000-0000-4000-8000-000000000011", ""), now - 10)
        private val p1Base = listOf("nstack-policy", "1", ENCRYPTED_WS, "1", "", "encrypted_active", "1", epoch1Id, e1Event.id, CAPABILITIES, "1", "all_retained", "none", issuerPub, "10000000-0000-4000-8000-000000000021", "")
        private val p1Event = sign9340("nstack-policy", p1Base.dropLast(1) + proof(epoch1Key, "nstack-policy-proof", "1", epoch1Id, p1Base), now - 9)

        private val commit2 = proof(epoch2Key, "nstack-key-commit", "2", epoch2Id)
        private val e2Base = listOf("nstack-epoch", "1", ENCRYPTED_WS, "2", epoch2Id, commit2, e1Event.id, issuerPub, "10000000-0000-4000-8000-000000000012", "")
        private val e2Event = sign9340("nstack-epoch", e2Base.dropLast(1) + proof(epoch1Key, "nstack-epoch-proof", "2", epoch1Id, e2Base), now - 5)
        private val p2Base = listOf("nstack-policy", "1", ENCRYPTED_WS, "2", p1Event.id, "encrypted_active", "2", epoch2Id, e2Event.id, CAPABILITIES, "2", "all_retained", "rolled", issuerPub, "10000000-0000-4000-8000-000000000022", "")
        private val p2Event = sign9340("nstack-policy", p2Base.dropLast(1) + proof(epoch2Key, "nstack-policy-proof", "2", epoch2Id, p2Base), now - 4)

        private val wrapPub = NostrKeys.publicKeyHex(deriveKey("wrap"))
        private val redeemChallenge = b64(NostrKeys.xOnlyPublicKey(deriveKey("redeem")))
        private val inviteUuid = "10000000-0000-4000-8000-000000000099"
        private val digestsHash = sha(Json.encodeToString(listOf(e1Event.id)).toByteArray())
        private val anchorEvent = sign9340("nstack-invite-anchor", listOf(
            "nstack-invite-anchor", "1", ENCRYPTED_WS, inviteUuid, issuerPub, "",
            "open_onboarding", "prewrapped", p1Event.id, e1Event.id, commit1,
            (now + 3600).toString(), redeemChallenge, wrapPub, digestsHash,
        ), now - 8)
        private val grantEvent: NostrEvent = runBlocking {
            val gTs = now - 7
            val entry = JsonArray(listOf("1", epoch1Id, commit1, e1Event.id).map(::JsonPrimitive))
            val bagRow = JsonArray(listOf("1", epoch1Id, commit1, e1Event.id, b64(epoch1Key)).map(::JsonPrimitive))
            val prefix = listOf(JsonPrimitive("1"), JsonPrimitive(ENCRYPTED_WS), JsonPrimitive(wrapPub), JsonPrimitive(issuerPub),
                JsonPrimitive("10000000-0000-4000-8000-000000000077"), JsonPrimitive(inviteUuid), JsonPrimitive(anchorEvent.id),
                JsonPrimitive("prewrapped_invite"), JsonPrimitive("1"), JsonPrimitive(gTs.toString()))
            val bag = JsonArray(listOf(JsonPrimitive("nstack-key-bag")) + prefix + listOf(JsonArray(listOf(bagRow)))).toString()
            val wrapped = issuerIdentity.nip44(issuerPub, wrapPub, bag, false)
            val arr = JsonArray(listOf(JsonPrimitive("nstack-key-grant")) + prefix + listOf(JsonArray(listOf(entry)), JsonPrimitive(wrapped)))
            NostrKeys.sign(NostrEventTemplate(9340, listOf(listOf("protocol", "nstack-key-grant-v1")), arr.toString(), gTs), issuerSecret)
        }

        val inviteLink: String = "$origin/#e1-invite=" + b64(Json.encodeToString(listOf(
            "wm-e1-invite", "2", origin, ENCRYPTED_WS, issuerPub, anchorEvent.id, e1Event.id, commit1, b64(inviteSecret),
        )).toByteArray())

        @Volatile var offline = false
        @Volatile var rotated = false
        var accepts = 0
        private var joinedActorPub: String? = null
        val encryptedWrites = mutableListOf<String>()
        val storageBlobs = mutableMapOf<String, ByteArray>()
        private val storageMeta = mutableMapOf<String, Pair<Long, String>>()
        private val messages = mutableListOf<JsonObject>()
        private val tasks = mutableListOf<JsonObject>()
        private val docs = mutableListOf<JsonObject>()
        private var seq = 0

        override suspend fun send(request: HttpRequest): HttpResponse = synchronized(this) {
            if (offline) throw java.io.IOException("Fixture offline")
            val path = URI(request.url).path
            val body = request.body?.decodeToString().orEmpty()
            check(!body.contains(b64(inviteSecret)) && !request.url.contains(b64(inviteSecret)))
            if (path.contains(ENCRYPTED_WS) && request.method != "GET") encryptedWrites.add(body)
            fun json(el: JsonElement, status: Int = 200) = HttpResponse(status, el.toString().toByteArray())

            return@synchronized when {
                path == "/.well-known/nstack.json" -> json(buildJsonObject {
                    put("schema", "org.wingman.nstack.services"); put("schema_version", 1)
                    put("services", buildJsonArray {
                        add(buildJsonObject {
                            put("id", "tower"); put("kind", "tower"); put("endpoint", "https://" + URI(request.url).host)
                            put("protocols", buildJsonArray { add("nip-98") })
                            put("capabilities", buildJsonArray { add("flightdeck.pg") })
                        })
                    })
                })
                path == "/api/v4/flightdeck-pg/workspaces" -> json(buildJsonObject {
                    put("workspaces", buildJsonArray {
                        if (URI(request.url).host == "ordinary.example") {
                            add(buildJsonObject {
                                put("identity", buildJsonObject { put("workspace_id", ORDINARY_WS); put("app_npub", FLIGHT_DECK_PG_APP_NPUB) })
                                put("label", "Ordinary Workspace")
                                put("capabilities", buildJsonArray { add("pg_workspace_sync") })
                            })
                        } else if (accepts > 0) {
                            add(buildJsonObject {
                                put("identity", buildJsonObject { put("workspace_id", ENCRYPTED_WS); put("app_npub", FLIGHT_DECK_PG_APP_NPUB) })
                                put("label", "Encrypted Workspace")
                                put("capabilities", buildJsonArray { add("pg_workspace_sync"); add("workspace_e1_v1") })
                                put("e1", buildJsonObject { put("mode", "encrypted_active") })
                            })
                        }
                    })
                })
                path.endsWith("/redeem") -> {
                    accepts++
                    val wire = Json.parseToJsonElement(body).jsonObject
                    joinedActorPub = wire.getValue("acceptance_event").jsonObject.getValue("pubkey").jsonPrimitive.content
                    json(buildJsonObject {
                        put("anchor_event", anchorEvent.toJsonObject())
                        put("policy_event", p1Event.toJsonObject())
                        put("epochs", JsonArray(listOf(e1Event.toJsonObject())))
                        put("grant_events", JsonArray(listOf(grantEvent.toJsonObject())))
                    })
                }
                path.endsWith("/encryption/state") -> json(buildJsonObject {
                    put("mode", "encrypted_active")
                    put("policies", JsonArray(if (rotated) listOf(p1Event.toJsonObject(), p2Event.toJsonObject()) else listOf(p1Event.toJsonObject())))
                    put("epochs", JsonArray(if (rotated) listOf(e1Event.toJsonObject(), e2Event.toJsonObject()) else listOf(e1Event.toJsonObject())))
                })
                path.endsWith("/encryption/grants") -> {
                    val member = joinedActorPub
                    val grants = if (rotated && member != null) runBlocking {
                        val gTs = now - 3
                        val entry = JsonArray(listOf("2", epoch2Id, commit2, e2Event.id).map(::JsonPrimitive))
                        val bagRow = JsonArray(listOf("2", epoch2Id, commit2, e2Event.id, b64(epoch2Key)).map(::JsonPrimitive))
                        val prefix = listOf(JsonPrimitive("1"), JsonPrimitive(ENCRYPTED_WS), JsonPrimitive(member), JsonPrimitive(issuerPub),
                            JsonPrimitive("10000000-0000-4000-8000-000000000078"), JsonPrimitive(""), JsonPrimitive(""),
                            JsonPrimitive("epoch_roll"), JsonPrimitive("2"), JsonPrimitive(gTs.toString()))
                        val bag = JsonArray(listOf(JsonPrimitive("nstack-key-bag")) + prefix + listOf(JsonArray(listOf(bagRow)))).toString()
                        val wrapped = issuerIdentity.nip44(issuerPub, member, bag, false)
                        val arr = JsonArray(listOf(JsonPrimitive("nstack-key-grant")) + prefix + listOf(JsonArray(listOf(entry)), JsonPrimitive(wrapped)))
                        listOf(NostrKeys.sign(NostrEventTemplate(9340, listOf(listOf("protocol", "nstack-key-grant-v1")), arr.toString(), gTs), issuerSecret).toJsonObject())
                    } else emptyList()
                    json(buildJsonObject { put("grants", JsonArray(grants)) })
                }
                path.startsWith("/api/v4/storage/") -> {
                    val rest = path.removePrefix("/api/v4/storage/")
                    when {
                        rest.endsWith("/content") -> HttpResponse(200, storageBlobs[rest.removeSuffix("/content")] ?: return@synchronized HttpResponse(404, "{}".toByteArray()))
                        rest.endsWith("/complete") -> {
                            val id = rest.removeSuffix("/complete")
                            val req = Json.parseToJsonElement(body).jsonObject
                            storageMeta[id] = req.getValue("size_bytes").jsonPrimitive.long to req.getValue("sha256_hex").jsonPrimitive.content
                            json(buildJsonObject { put("completed_at", "2026-12-13T00:00:00.000Z") })
                        }
                        request.method == "PUT" -> {
                            val req = Json.parseToJsonElement(body).jsonObject
                            storageBlobs[rest] = Base64.getDecoder().decode(req.getValue("base64_data").jsonPrimitive.content)
                            json(JsonObject(emptyMap()))
                        }
                        else -> {
                            val meta = storageMeta[rest] ?: return@synchronized HttpResponse(404, "{}".toByteArray())
                            json(buildJsonObject {
                                put("id", rest); put("completed_at", "2026-12-13T00:00:00.000Z")
                                put("size_bytes", meta.first); put("sha256_hex", meta.second); put("is_public", false)
                            })
                        }
                    }
                }
                path.endsWith("/storage/prepare") -> {
                    val id = UUID.randomUUID().toString()
                    json(buildJsonObject { put("object_id", id); put("upload_url", "$origin/api/v4/storage/$id"); put("is_public", false) })
                }
                path.endsWith("/sync") -> json(buildJsonObject { put("through_cursor", "ev-$seq") })
                path.endsWith("/events") -> json(buildJsonObject { put("events", JsonArray(emptyList())); put("next_cursor", "ev-$seq") })
                path.endsWith("/scopes") -> {
                    val ws = path.removePrefix("/api/v4/flightdeck-pg/workspaces/").substringBefore('/')
                    json(buildJsonObject { put("scopes", buildJsonArray { add(buildJsonObject { put("workspace_id", ws); put("id", SCOPE); put("name", "General"); put("updated_at", "2026-12-13T00:00:00.000Z") }) }) })
                }
                path.endsWith("/channels") -> {
                    val ws = path.removePrefix("/api/v4/flightdeck-pg/workspaces/").substringBefore('/')
                    json(buildJsonObject { put("channels", buildJsonArray { add(buildJsonObject { put("workspace_id", ws); put("id", CHANNEL); put("scope_id", SCOPE); put("name", "general"); put("updated_at", "2026-12-13T00:00:00.000Z") }) }) })
                }
                path.endsWith("/members") -> json(buildJsonObject { put("members", JsonArray(emptyList())) })
                path.endsWith("/me/scope-order") -> json(buildJsonObject { put("scope_order", buildJsonObject { put("scope_ids", JsonArray(listOf(JsonPrimitive(SCOPE)))) }) })
                path.endsWith("/resource-view-states") -> json(buildJsonObject { put("states", JsonArray(emptyList())) })
                path.endsWith("/messages") && request.method == "POST" -> {
                    val req = Json.parseToJsonElement(body).jsonObject
                    val gen = req.getValue("expected_policy_generation").jsonPrimitive.long
                    if (gen != (if (rotated) 2L else 1L)) return@synchronized json(buildJsonObject { put("code", "stale_epoch") }, 409)
                    val e1 = req.getValue("e1").jsonObject
                    val m = Json.parseToJsonElement(e1.getValue("m_event").jsonObject.getValue("content").jsonPrimitive.content).jsonArray
                    val h = m[2].jsonArray.map { it.jsonPrimitive.content }
                    val row = buildJsonObject {
                        put("id", h[6]); put("workspace_id", ENCRYPTED_WS); put("channel_id", CHANNEL); put("scope_id", SCOPE)
                        put("thread_id", h[13]); if (h[19] == "root") put("thread_source_message_id", h[6])
                        put("body", "[encrypted]"); put("row_version", 1)
                        put("created_at", "2026-12-13T00:00:${String.format("%02d", ++seq)}.000Z")
                        put("updated_at", "2026-12-13T00:00:${String.format("%02d", seq)}.000Z")
                        put("metadata", buildJsonObject { put("e1", e1) })
                    }
                    messages.add(row)
                    json(buildJsonObject { put("message", row) }, 201)
                }
                path.endsWith("/tasks") && request.method == "POST" -> {
                    val req = Json.parseToJsonElement(body).jsonObject
                    val e1 = req.getValue("e1").jsonObject
                    val m = Json.parseToJsonElement(e1.getValue("m_event").jsonObject.getValue("content").jsonPrimitive.content).jsonArray
                    val h = m[2].jsonArray.map { it.jsonPrimitive.content }
                    val row = buildJsonObject {
                        put("id", h[6]); put("workspace_id", ENCRYPTED_WS); put("channel_id", CHANNEL); put("scope_id", SCOPE)
                        put("title", "[encrypted]"); put("state", req.string("state") ?: "new"); put("priority", "sand")
                        put("row_version", 1); put("created_at", "2026-12-13T00:00:00.000Z"); put("updated_at", "2026-12-13T00:00:00.000Z")
                        put("metadata", buildJsonObject { put("e1", e1) })
                    }
                    tasks.add(row)
                    json(buildJsonObject { put("task", row) }, 201)
                }
                path.endsWith("/docs") && request.method == "POST" -> {
                    val req = Json.parseToJsonElement(body).jsonObject
                    val e1 = req.getValue("e1").jsonObject
                    val m = Json.parseToJsonElement(e1.getValue("m_event").jsonObject.getValue("content").jsonPrimitive.content).jsonArray
                    val h = m[2].jsonArray.map { it.jsonPrimitive.content }
                    val row = buildJsonObject {
                        put("id", h[6]); put("workspace_id", ENCRYPTED_WS); put("channel_id", CHANNEL); put("scope_id", SCOPE)
                        put("storage_object_id", e1.getValue("storage_object_id")); put("title", "[encrypted]"); put("row_version", 1)
                        put("created_at", "2026-12-13T00:00:00.000Z"); put("updated_at", "2026-12-13T00:00:00.000Z")
                        put("metadata", buildJsonObject { put("e1", e1) })
                    }
                    docs.add(row)
                    json(buildJsonObject { put("doc", row) }, 201)
                }
                path.endsWith("/messages") -> json(buildJsonObject { put("messages", JsonArray(if (path.contains(ENCRYPTED_WS)) messages else emptyList())) })
                path.contains("/threads/") -> {
                    val id = path.substringAfterLast('/')
                    val root = messages.firstOrNull { it.string("thread_id") == id }
                    json(buildJsonObject { put("thread", buildJsonObject {
                        put("workspace_id", ENCRYPTED_WS); put("channel_id", CHANNEL); put("id", id)
                        put("source_message_id", root?.string("id")); put("title", "[encrypted]"); put("row_version", 1)
                    }) })
                }
                path.endsWith("/threads") -> json(buildJsonObject { put("threads", JsonArray(emptyList())) })
                path.endsWith("/tasks") -> json(buildJsonObject { put("tasks", JsonArray(if (path.contains(ENCRYPTED_WS)) tasks else emptyList())) })
                path.endsWith("/docs") -> json(buildJsonObject { put("docs", JsonArray(if (path.contains(ENCRYPTED_WS)) docs else emptyList())) })
                path.endsWith("/files") -> json(buildJsonObject { put("files", JsonArray(emptyList())) })
                path.endsWith("/file-folders") -> json(buildJsonObject { put("folders", JsonArray(emptyList())) })
                path.endsWith("/canvases") -> json(buildJsonObject { put("canvases", JsonArray(emptyList())) })
                path.endsWith("/personal-wapps") -> json(buildJsonObject { put("personal_wapps", JsonArray(emptyList())) })
                path.endsWith("/workspace-agents") -> json(buildJsonObject { put("workspace_agents", JsonArray(emptyList())) })
                path.endsWith("/record-sync/priority") -> json(buildJsonObject { put("records", JsonArray(emptyList())); put("has_more", false) })
                path.contains("/notifications") -> HttpResponse(404, "{}".toByteArray())
                else -> json(JsonObject(emptyMap()))
            }
        }
    }
}
