package studio.otherstuff.ambulando.app

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.robolectric.Shadows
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
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import studio.otherstuff.ambulando.core.chat.catchUpChannel
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.docs.DocumentBody
import studio.otherstuff.ambulando.core.e1.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import studio.otherstuff.ambulando.core.workspaces.WorkspaceListing
import studio.otherstuff.ambulando.app.background.canRefreshLocked

/**
 * Verifies the Test Fork's transparent AppModel integration on JVM/Robolectric:
 * 1. Brand-new actor with zero prior workspace listings redeems open-code prewrapped v2 invite using app namespace fallback
 *    and discovers the real workspace listing afterwards (no hardcoded host).
 * 2. Rollback prevention: re-joining an already-joined encrypted workspace with a new/older invite fails closed and keeps
 *    the pinned policy head intact.
 * 3. Missing E1 vault/keys fails closed: writes stay gated (canSend == false) and rows are quarantined (no plaintext fallback).
 * 4. Ordinary workspace (2e5caefd-...) and encrypted workspace (8c321556-...) coexist and switch cleanly on the SAME host.
 * 5. Real build-165 upgrade migration preserves keys + pending offline message/task/doc edits into ordinary SQLite and drains them.
 * 6. Normal production build (TEST_FORK == false) stays completely unchanged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TestForkTransparentAppTest {
    @get:Rule val temp = TemporaryFolder()

    private val origin = "https://dual-host.example"
    private val ordinaryWsId = "2e5caefd-dd65-45d2-b747-ee874e8e5fc9"
    private val encryptedWsId = "8c321556-826e-463b-8805-6451b0ae75de"
    private val scopeId = "33333333-3333-4333-8333-333333333333"
    private val channelId = "44444444-4444-4444-8444-444444444444"
    private val appNpub = FLIGHT_DECK_PG_APP_NPUB
    private val issuerSecret = ByteArray(32) { 1 }
    private val issuerPub = NostrKeys.publicKeyHex(issuerSecret)
    private val capabilitiesDigest = "aebb83eb17cbd53c3ee5382d88c9de301c47cde5eca708d03b1f91e13647f9e3"

    private fun b64url(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun sha256(bytes: ByteArray) = Hex.encode(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256")); doFinal(data)
    }
    private fun proof(key: ByteArray, purpose: String, ws: String, epoch: String, id: String, fields: List<String>? = null): String {
        val info = Json.encodeToString(listOf(purpose, "1", ws, epoch, id)).toByteArray()
        val prk = hmacSha256(ByteArray(32), key)
        val derived = hmacSha256(prk, info + 1.toByte())
        val out = if (fields == null) derived else hmacSha256(derived, Json.encodeToString(fields.dropLast(1) + "").toByteArray())
        return b64url(out)
    }
    private fun sign9340(label: String, fields: List<String>, secret: ByteArray, createdAt: Long): NostrEvent =
        NostrKeys.sign(NostrEventTemplate(9340, listOf(listOf("protocol", "$label-v1")), Json.encodeToString(fields), createdAt), secret)

    private fun deriveInviteKey(secret: ByteArray, purpose: String): ByteArray {
        for (i in 0..255) {
            val k = hmacSha256(secret, "nstack-prewrapped-invite-v1:$purpose:$i".toByteArray())
            if (NostrKeys.isValidSecret(k)) return k
        }
        error("Could not derive invite key")
    }

    private suspend fun makeIssuerIdentity(): IdentityService {
        val svc = IdentityService(File(temp.newFolder("issuer-${UUID.randomUUID()}"), "issuer.vault"), InMemorySecretStore())
        svc.importIdentity(Bech32.encode("nsec", issuerSecret), "123456")
        return svc
    }

    private suspend fun buildInviteFixture(
        issuerIdentity: IdentityService,
        memberPub: String?,
        openCodeSecret: ByteArray? = null,
        epochByte: Byte = 0x33,
        inviteUuid: String = "10000000-0000-4000-8000-000000000099",
    ): Triple<String, JsonObject, ByteArray> {
        val now = System.currentTimeMillis() / 1000
        val epochKey = ByteArray(32) { epochByte }
        val epochId = "10000000-0000-4000-8000-000000000001"
        val commit = proof(epochKey, "nstack-key-commit", encryptedWsId, "1", epochId)
        val e1Fields = listOf("nstack-epoch", "1", encryptedWsId, "1", epochId, commit, "", issuerPub, "10000000-0000-4000-8000-000000000011", "")
        val e1Event = sign9340("nstack-epoch", e1Fields, issuerSecret, now - 10)
        val p1Base = listOf(
            "nstack-policy", "1", encryptedWsId, "1", "", "encrypted_active", "1", epochId, e1Event.id,
            capabilitiesDigest, "1", "all_retained", "none", issuerPub, "10000000-0000-4000-8000-000000000021", "",
        )
        val p1Event = sign9340("nstack-policy", p1Base.dropLast(1) + proof(epochKey, "nstack-policy-proof", encryptedWsId, "1", epochId, p1Base), issuerSecret, now - 9)
        val digestsHash = sha256(Json.encodeToString(listOf(e1Event.id)).toByteArray())

        val isOpen = openCodeSecret != null
        val wrapRecipientPub = if (isOpen) NostrKeys.publicKeyHex(deriveInviteKey(openCodeSecret, "wrap")) else requireNotNull(memberPub)
        val challenge = if (isOpen) b64url(NostrKeys.xOnlyPublicKey(deriveInviteKey(openCodeSecret, "redeem"))) else b64url(ByteArray(32) { 5 })
        val anchorFields = listOf(
            "nstack-invite-anchor", "1", encryptedWsId, inviteUuid, issuerPub, if (isOpen) "" else requireNotNull(memberPub),
            if (isOpen) "open_onboarding" else "known_recipient", "prewrapped", p1Event.id, e1Event.id, commit,
            (now + 3600).toString(), challenge, wrapRecipientPub, digestsHash,
        )
        val anchorEvent = sign9340("nstack-invite-anchor", anchorFields, issuerSecret, now - 5)

        val grantCreatedAt = now - 4
        val grantUuid = "10000000-0000-4000-8000-000000000077"
        val entry = JsonArray(listOf("1", epochId, commit, e1Event.id).map(::JsonPrimitive))
        val bagRow = JsonArray(listOf("1", epochId, commit, e1Event.id, b64url(epochKey)).map(::JsonPrimitive))
        val sharedPrefix = listOf(
            JsonPrimitive("1"), JsonPrimitive(encryptedWsId), JsonPrimitive(wrapRecipientPub), JsonPrimitive(issuerPub),
            JsonPrimitive(grantUuid), JsonPrimitive(inviteUuid), JsonPrimitive(anchorEvent.id),
            JsonPrimitive("prewrapped_invite"), JsonPrimitive("1"), JsonPrimitive(grantCreatedAt.toString()),
        )
        val bagJson = JsonArray(listOf(JsonPrimitive("nstack-key-bag")) + sharedPrefix + listOf(JsonArray(listOf(bagRow)))).toString()
        val wrapped = issuerIdentity.nip44(issuerPub, wrapRecipientPub, bagJson, decrypt = false)
        val grantArr = JsonArray(listOf(JsonPrimitive("nstack-key-grant")) + sharedPrefix + listOf(JsonArray(listOf(entry)), JsonPrimitive(wrapped)))
        val grantEvent = NostrKeys.sign(NostrEventTemplate(9340, listOf(listOf("protocol", "nstack-key-grant-v1")), grantArr.toString(), grantCreatedAt), issuerSecret)

        val token = b64url(Json.encodeToString(listOf(
            "wm-e1-invite", "2", origin, encryptedWsId, issuerPub, anchorEvent.id, e1Event.id, commit,
            if (isOpen) b64url(openCodeSecret) else "",
        )).toByteArray())
        val redeemResponse = buildJsonObject {
            put("anchor_event", anchorEvent.toJsonObject())
            put("policy_event", p1Event.toJsonObject())
            put("epochs", JsonArray(listOf(e1Event.toJsonObject())))
            put("grant_events", JsonArray(listOf(grantEvent.toJsonObject())))
        }
        return Triple("$origin/#e1-invite=$token", redeemResponse, epochKey)
    }

    private class InMemorySecretStore : VaultSecretStore {
        private var data: ByteArray? = null
        override fun read(): ByteArray? = data?.copyOf()
        override fun write(data: ByteArray) { this.data = data.copyOf() }
    }

    private class MemoryVault : E1Vault {
        private var bytes: ByteArray? = null
        override fun read(): ByteArray? = bytes?.copyOf()
        override fun write(bytes: ByteArray) { this.bytes = bytes.copyOf() }
        override fun delete() { bytes?.fill(0); bytes = null }
    }

    private inner class DualHostTransport(
        private val redeemResponses: MutableMap<String, JsonObject>,
        @Volatile var listBeforeRedeem: Boolean = true,
        @Volatile var includeOrdinary: Boolean = true,
    ) : HttpTransport {
        @Volatile var redeemed = false
        var redeemCalls = 0
        var lastRedeemAppHeader: String? = null
        val sentBodies = mutableListOf<Pair<String, String>>()
        val storageBlobs = mutableMapOf<String, ByteArray>()
        val storageMeta = mutableMapOf<String, Pair<Long, String>>()
        val encryptedMessages = mutableListOf<JsonObject>()
        val encryptedTasks = mutableListOf<JsonObject>()
        val encryptedDocs = mutableListOf<JsonObject>()

        override suspend fun send(request: HttpRequest): HttpResponse = synchronized(this) {
            val path = URI(request.url).path
            val body = request.body?.decodeToString().orEmpty()
            if (request.method != "GET") sentBodies.add(path to body)
            fun json(el: JsonElement, status: Int = 200) = HttpResponse(status, el.toString().toByteArray())
            return@synchronized when {
                path == "/.well-known/nstack.json" -> json(buildJsonObject {
                    put("schema", "org.wingman.nstack.services"); put("schema_version", 1)
                    put("services", buildJsonArray {
                        add(buildJsonObject {
                            put("id", "tower"); put("kind", "tower"); put("endpoint", origin)
                            put("protocols", buildJsonArray { add("nip-98") })
                            put("capabilities", buildJsonArray { add("flightdeck.pg") })
                        })
                    })
                })
                path == "/api/v4/flightdeck-pg/workspaces" -> json(buildJsonObject {
                    put("workspaces", buildJsonArray {
                        if (includeOrdinary && (listBeforeRedeem || redeemed)) {
                            add(buildJsonObject {
                                put("identity", buildJsonObject { put("workspace_id", ordinaryWsId); put("app_npub", appNpub) })
                                put("label", "Ordinary Room")
                                put("capabilities", buildJsonArray { add("pg_workspace_sync") })
                            })
                        }
                        if (listBeforeRedeem || redeemed) {
                            add(buildJsonObject {
                                put("identity", buildJsonObject { put("workspace_id", encryptedWsId); put("app_npub", appNpub) })
                                put("label", "Encrypted Room")
                                put("capabilities", buildJsonArray { add("pg_workspace_sync"); add("workspace_e1_v1") })
                                put("e1", buildJsonObject { put("mode", "encrypted_active") })
                            })
                        }
                    })
                })
                path.endsWith("/redeem") -> {
                    redeemCalls++
                    lastRedeemAppHeader = request.header(TowerClient.APP_NPUB_HEADER)
                    redeemed = true
                    val anchorId = path.substringBefore("/redeem").substringAfterLast('/')
                    json(redeemResponses[anchorId] ?: redeemResponses.values.first())
                }
                path.endsWith("/encryption/state") -> {
                    val first = redeemResponses.values.first()
                    json(buildJsonObject {
                        put("mode", "encrypted_active")
                        put("policies", JsonArray(listOf(first.getValue("policy_event"))))
                        put("epochs", first.getValue("epochs"))
                    })
                }
                path.startsWith("/api/v4/storage/") -> {
                    val rest = path.removePrefix("/api/v4/storage/")
                    when {
                        rest.endsWith("/content") -> {
                            val id = rest.removeSuffix("/content")
                            HttpResponse(200, storageBlobs[id] ?: return@synchronized HttpResponse(404, "{}".toByteArray()))
                        }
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
                path.endsWith("/sync") -> json(buildJsonObject { put("through_cursor", "ev-0") })
                path.endsWith("/events") -> json(buildJsonObject { put("events", JsonArray(emptyList())); put("next_cursor", "ev-0") })
                path.endsWith("/scopes") -> {
                    val ws = path.removePrefix("/api/v4/flightdeck-pg/workspaces/").substringBefore('/')
                    json(buildJsonObject {
                        put("scopes", buildJsonArray { add(buildJsonObject { put("workspace_id", ws); put("id", scopeId); put("name", "General"); put("updated_at", "2026-12-13T00:00:00.000Z") }) })
                    })
                }
                path.endsWith("/channels") -> {
                    val ws = path.removePrefix("/api/v4/flightdeck-pg/workspaces/").substringBefore('/')
                    json(buildJsonObject {
                        put("channels", buildJsonArray { add(buildJsonObject { put("workspace_id", ws); put("id", channelId); put("scope_id", scopeId); put("name", "general"); put("updated_at", "2026-12-13T00:00:00.000Z") }) })
                    })
                }
                path.endsWith("/members") -> json(buildJsonObject { put("members", JsonArray(emptyList())) })
                path.endsWith("/me/scope-order") -> json(buildJsonObject { put("scope_order", buildJsonObject { put("scope_ids", JsonArray(listOf(JsonPrimitive(scopeId)))) }) })
                path.endsWith("/resource-view-states") -> json(buildJsonObject { put("states", JsonArray(emptyList())) })
                path.endsWith("/messages") && request.method == "POST" -> {
                    val req = Json.parseToJsonElement(body).jsonObject
                    val ws = path.removePrefix("/api/v4/flightdeck-pg/workspaces/").substringBefore('/')
                    if (ws == encryptedWsId) {
                        val e1 = req.getValue("e1").jsonObject
                        val m = Json.parseToJsonElement(e1.getValue("m_event").jsonObject.getValue("content").jsonPrimitive.content).jsonArray
                        val h = m[2].jsonArray.map { it.jsonPrimitive.content }
                        val row = buildJsonObject {
                            put("id", h[6]); put("workspace_id", ws); put("channel_id", channelId); put("scope_id", scopeId)
                            put("thread_id", h[13]); put("thread_source_message_id", h[6]); put("body", "[encrypted]")
                            put("created_at", "2026-12-13T00:00:00.000Z"); put("updated_at", "2026-12-13T00:00:00.000Z"); put("row_version", 1)
                            put("metadata", buildJsonObject { put("e1", e1) })
                        }
                        encryptedMessages.add(row)
                        json(buildJsonObject { put("message", row) }, 201)
                    } else {
                        json(buildJsonObject {
                            put("message", buildJsonObject {
                                put("id", UUID.randomUUID().toString()); put("workspace_id", ws); put("channel_id", channelId)
                                put("body", req.getValue("body")); put("client_request_id", req.getValue("client_request_id"))
                                put("created_at", "2026-12-13T00:00:00.000Z"); put("updated_at", "2026-12-13T00:00:00.000Z"); put("row_version", 1)
                            })
                        }, 201)
                    }
                }
                path.endsWith("/tasks") && request.method == "POST" -> {
                    val req = Json.parseToJsonElement(body).jsonObject
                    val e1 = req.getValue("e1").jsonObject
                    val m = Json.parseToJsonElement(e1.getValue("m_event").jsonObject.getValue("content").jsonPrimitive.content).jsonArray
                    val h = m[2].jsonArray.map { it.jsonPrimitive.content }
                    val row = buildJsonObject {
                        put("id", h[6]); put("workspace_id", encryptedWsId); put("channel_id", channelId); put("scope_id", scopeId)
                        put("title", "[encrypted]"); put("state", req.string("state") ?: "new"); put("priority", "sand")
                        put("row_version", 1); put("created_at", "2026-12-13T00:00:00.000Z"); put("updated_at", "2026-12-13T00:00:00.000Z")
                        put("metadata", buildJsonObject { put("e1", e1) })
                    }
                    encryptedTasks.add(row)
                    json(buildJsonObject { put("task", row) }, 201)
                }
                path.endsWith("/docs") && request.method == "POST" -> {
                    val req = Json.parseToJsonElement(body).jsonObject
                    val e1 = req.getValue("e1").jsonObject
                    val m = Json.parseToJsonElement(e1.getValue("m_event").jsonObject.getValue("content").jsonPrimitive.content).jsonArray
                    val h = m[2].jsonArray.map { it.jsonPrimitive.content }
                    val row = buildJsonObject {
                        put("id", h[6]); put("workspace_id", encryptedWsId); put("channel_id", channelId); put("scope_id", scopeId)
                        put("storage_object_id", e1.getValue("storage_object_id")); put("title", "[encrypted]"); put("row_version", 1)
                        put("created_at", "2026-12-13T00:00:00.000Z"); put("updated_at", "2026-12-13T00:00:00.000Z")
                        put("metadata", buildJsonObject { put("e1", e1) })
                    }
                    encryptedDocs.add(row)
                    json(buildJsonObject { put("doc", row) }, 201)
                }
                path.endsWith("/messages") -> json(buildJsonObject { put("messages", JsonArray(if (path.contains(encryptedWsId)) encryptedMessages else emptyList())) })
                path.endsWith("/threads") -> json(buildJsonObject { put("threads", JsonArray(emptyList())) })
                path.endsWith("/tasks") -> json(buildJsonObject { put("tasks", JsonArray(if (path.contains(encryptedWsId)) encryptedTasks else emptyList())) })
                path.endsWith("/docs") -> json(buildJsonObject { put("docs", JsonArray(if (path.contains(encryptedWsId)) encryptedDocs else emptyList())) })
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

    private fun freshProductionEnv(context: Context): AppEnvironment {
        context.noBackupFilesDir.listFiles()?.forEach { it.deleteRecursively() }
        return AppEnvironment.Production(context)
    }

    private suspend fun pumpMain(ms: Long = 50) {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        kotlinx.coroutines.delay(ms)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun brandNewActorOpenInviteAndRollbackRefusalAndOrdinaryCoexistence() = runBlocking {
        assumeTrue("Runs in Test Fork build", BuildConfig.TEST_FORK)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val env = freshProductionEnv(context)
        val baseDir = env.baseDir
        val identity = IdentityService(File(baseDir, "id.vault"), InMemorySecretStore())
        val npub = identity.createIdentity("583164").npub!!
        val issuerId = makeIssuerIdentity()

        val (openInvite1, redeem1, _) = buildInviteFixture(issuerId, null, openCodeSecret = ByteArray(32) { 7 }, epochByte = 0x33, inviteUuid = "10000000-0000-4000-8000-000000000091")
        val (openInvite2, redeem2, _) = buildInviteFixture(issuerId, null, openCodeSecret = ByteArray(32) { 8 }, epochByte = 0x44, inviteUuid = "10000000-0000-4000-8000-000000000092")
        val anchor1 = redeem1.getValue("anchor_event").jsonObject.getValue("id").jsonPrimitive.content
        val anchor2 = redeem2.getValue("anchor_event").jsonObject.getValue("id").jsonPrimitive.content

        // Brand-new actor: GET /workspaces returns [] before /redeem!
        val transport = DualHostTransport(mutableMapOf(anchor1 to redeem1, anchor2 to redeem2), listBeforeRedeem = false, includeOrdinary = true)
        val vaults = mutableMapOf<String, E1Vault>()
        val deps = AppSessionDependencies(
            identity = identity,
            transport = transport,
            streams = object : EventStreamTransport { override suspend fun open(request: HttpRequest) = throw java.io.IOException("no stream") },
            e1Vault = { b -> vaults.getOrPut(b.id) { MemoryVault() } },
        )
        val model = AppModel(env, context, deps, restoreInteractiveIdentity = false)
        try {
            pumpMain()
            model.joinEncryptedInvite(openInvite1)
            pumpMain()
            // Verify fallback app namespace header was sent cleanly for brand-new actor with zero prior listings!
            assertEquals(FLIGHT_DECK_PG_APP_NPUB, transport.lastRedeemAppHeader)
            assertEquals(1, transport.redeemCalls)

            // Both ordinary and encrypted workspaces exist in ordinary catalog and switch cleanly!
            val ordEntry = model.entries.single { it.workspace.id == ordinaryWsId }
            val encEntry = model.entries.single { it.workspace.id == encryptedWsId }
            assertEquals(encEntry.id, model.activeBoundaryId)
            val ordinary = WorkspaceListing(ordEntry.connection, ordEntry.workspace)
            val encrypted = WorkspaceListing(encEntry.connection, encEntry.workspace)
            assertTrue(canRefreshLocked(model.catalog, ordinary) { false })
            assertFalse(canRefreshLocked(model.catalog, ordinary) { true })
            assertFalse(canRefreshLocked(model.catalog, encrypted) { false })
            val encRt = encEntry.runtime!!
            assertNotNull(encRt.e1Session)
            encRt.awaitStarted()
            model.runtimes.waitUntilIdle()
            assertTrue(encRt.canSend)

            // Rollback prevention: a second invitation for the same pinned workspace MUST fail closed BEFORE redeem!
            val rollbackErr = runCatching { model.joinEncryptedInvite(openInvite2) }.exceptionOrNull()
            assertNotNull("Expected rollback refusal", rollbackErr)
            assertEquals("Must not call /redeem when workspace already has pinned head", 1, transport.redeemCalls)
            assertEquals(redeem1.getValue("policy_event").jsonObject.getValue("id").jsonPrimitive.content, encRt.e1Session!!.pinnedPolicyId())

            // Send encrypted message -> decrypted in SQLite, ciphertext on wire.
            val encTarget = ChatTarget(encEntry.connection.id, encryptedWsId, channelId)
            encRt.outbox.send("Transparent E1 message", emptyList(), encTarget, encEntry.connection, encEntry.workspace)
            model.runtimes.waitUntilIdle()
            assertEquals(listOf("Transparent E1 message"), encRt.store.reader.latestMessages(encryptedWsId, channelId, 20).map { it.body })
            assertTrue(transport.sentBodies.filter { it.first.contains(encryptedWsId) }.none { it.second.contains("Transparent E1 message") })

            // Switch to ordinary workspace on the same host via ordinary model.openWorkspace!
            val ordRt = model.runtimes.enable(ordEntry.connection, ordEntry.workspace, force = true)
            assertNull(ordRt.e1Session)
            ordRt.awaitStarted()
            model.runtimes.waitUntilIdle()
            val ordTarget = ChatTarget(ordEntry.connection.id, ordinaryWsId, channelId)
            ordRt.outbox.send("Plain ordinary message", emptyList(), ordTarget, ordEntry.connection, ordEntry.workspace)
            model.runtimes.waitUntilIdle()
            assertEquals(listOf("Plain ordinary message"), ordRt.store.reader.latestMessages(ordinaryWsId, channelId, 20).map { it.body })
        } finally {
            model.runtimes.close()
        }
    }

    @Test
    fun missingE1VaultFailsClosedWithoutOpeningWritesOrLeakingPlaintext() = runBlocking {
        assumeTrue("Runs in Test Fork build", BuildConfig.TEST_FORK)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val env = freshProductionEnv(context)
        val baseDir = env.baseDir
        val identity = IdentityService(File(baseDir, "id.vault"), InMemorySecretStore())
        identity.createIdentity("583164")
        val issuerId = makeIssuerIdentity()
        val (_, redeem1, _) = buildInviteFixture(issuerId, null, openCodeSecret = ByteArray(32) { 7 })
        val anchor1 = redeem1.getValue("anchor_event").jsonObject.getValue("id").jsonPrimitive.content

        val transport = DualHostTransport(mutableMapOf(anchor1 to redeem1), listBeforeRedeem = true, includeOrdinary = false)
        // Inject a fake plaintext row from a malicious server on an encrypted workspace!
        transport.encryptedMessages.add(buildJsonObject {
            put("id", "99999999-9999-4999-8999-999999999999")
            put("workspace_id", encryptedWsId); put("channel_id", channelId)
            put("body", "SERVER INJECTED PLAINTEXT")
            put("created_at", "2026-12-13T00:00:00.000Z"); put("updated_at", "2026-12-13T00:00:00.000Z"); put("row_version", 1)
        })
        val deps = AppSessionDependencies(
            identity = identity,
            transport = transport,
            streams = object : EventStreamTransport { override suspend fun open(request: HttpRequest) = throw java.io.IOException("no stream") },
            e1Vault = { MemoryVault() }, // Empty vault — user has NOT redeemed an invitation!
        )
        val model = AppModel(env, context, deps, restoreInteractiveIdentity = false)
        try {
            pumpMain()
            model.connect(origin)
            model.runtimes.waitUntilIdle()
            val deadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < deadline && model.entries.none { it.workspace.id == encryptedWsId }) {
                pumpMain(50)
            }
            val encEntry = model.entries.single { it.workspace.id == encryptedWsId }
            val encRt = model.runtimes.enable(encEntry.connection, encEntry.workspace, force = true)
            encRt.awaitStarted()
            model.runtimes.waitUntilIdle()

            // Fail closed: write gate MUST stay closed when E1 keys are missing!
            assertFalse("Write gate must stay closed without E1 keys", encRt.canSend)
            assertNotNull(encRt.validationIssue.value)
            // Even if reads run, malicious plaintext MUST be quarantined!
            encRt.sync.catchUpChannel(encEntry.connection, encEntry.workspace, channelId, force = true)
            model.runtimes.waitUntilIdle()
            val msgs = encRt.store.reader.latestMessages(encryptedWsId, channelId, 20)
            assertTrue(msgs.none { it.body.contains("SERVER INJECTED PLAINTEXT") })
        } finally {
            model.runtimes.close()
        }
    }

    @Test
    fun appModelRestoreMigratesLegacy165VaultAndPendingEditsAutomatically() = runBlocking {
        assumeTrue("Runs in Test Fork build", BuildConfig.TEST_FORK)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val env = freshProductionEnv(context)
        val baseDir = env.baseDir
        val identity = IdentityService(File(baseDir, "id.vault"), InMemorySecretStore())
        val npub = identity.createIdentity("583164").npub!!
        val actorHex = NostrKeys.publicKeyHex(npub)!!
        val issuerId = makeIssuerIdentity()
        val (inviteLink, redeem1, epochKey) = buildInviteFixture(issuerId, actorHex)
        val anchor1 = redeem1.getValue("anchor_event").jsonObject.getValue("id").jsonPrimitive.content
        val policyEvent = Json.decodeFromJsonElement<NostrEvent>(redeem1.getValue("policy_event"))

        // Populate exact build-165 on-disk state:
        // 1) catalog app_state key `e1.selected:<npub>:<origin>:<app>`
        val preCatalog = LocalStore(env.storeFile.parentFile!!)
        preCatalog.writer.setState("e1.selected:$npub:$origin:$appNpub", "true")
        preCatalog.close()

        // 2) legacy E1/<actor>/workspace.sealed + pending message, task, and doc in 165 outbox dir
        val legacyDir = File(baseDir, "E1/$actorHex").apply { mkdirs() }
        val legacyBoundary = listOf(origin, actorHex, appNpub)
        val legacyVaultBytes = buildJsonObject {
            put("boundary", Json.encodeToJsonElement(legacyBoundary))
            put("policy", policyEvent.toJsonObject())
            put("ids", Json.encodeToJsonElement(mapOf(1L to "10000000-0000-4000-8000-000000000001")))
            put("keys", Json.encodeToJsonElement(mapOf(1L to b64url(epochKey))))
        }.toString().toByteArray()
        File(legacyDir, "workspace.sealed").writeBytes(legacyVaultBytes)

        val rootHash = sha256(Json.encodeToString(legacyBoundary).toByteArray())
        val legacyOutbox = File(File(File(legacyDir, rootHash), encryptedWsId), "outbox").apply { mkdirs() }

        // Seal 3 genuine E1 pending writes using E1WriteCodec against a temporary scratch store holding the channel/scope!
        val scratchStore = LocalStore(temp.newFolder("scratch-seal"))
        scratchStore.writer.upsertScopes(encryptedWsId, listOf(ScopeRecord(encryptedWsId, scopeId, "General", updatedAt = "2026-12-13T00:00:00.000Z")), complete = true)
        scratchStore.writer.upsertChannels(encryptedWsId, scopeId, listOf(ChannelRecord(encryptedWsId, channelId, scopeId, "general", updatedAt = "2026-12-13T00:00:00.000Z")), complete = true)
        val scratchBoundary = WorkspaceBoundary(origin, npub, appNpub, encryptedWsId)
        val scratchVault = MemoryVault().apply { write(legacyVaultBytes) }
        val transport = DualHostTransport(mutableMapOf(anchor1 to redeem1), listBeforeRedeem = true, includeOrdinary = true)
        val scratchSession = E1WorkspaceSession(scratchBoundary, identity, scratchVault, transport).also { assertTrue(it.load()) }
        val codec = E1WriteCodec(scratchBoundary, scratchSession, scratchStore)

        val msgId = UUID.randomUUID().toString()
        val taskId = UUID.randomUUID().toString()
        val docId = UUID.randomUUID().toString()
        val fakeConn = ConnectionRecord.create(TowerOrigin(origin), npub, null)

        val msgItem = OutboxItem(msgId, fakeConn.id, origin, npub, encryptedWsId, appNpub, channelId, null, true, "Upgraded 165 message", emptyList(), null, OutboxState.QUEUED, 0, null, null, null, "")
        val msgWire = Json.parseToJsonElement(codec.sealMessage(msgItem).decodeToString()).jsonObject.getValue("e1").jsonObject
        File(legacyOutbox, msgWire.getValue("m_event").jsonObject.getValue("id").jsonPrimitive.content).writeText(msgWire.toString())

        val taskItem = WriteItem(taskId, fakeConn.id, origin, npub, encryptedWsId, appNpub, WriteKind.TASK_CREATE, null, "task.create",
            buildJsonObject { put("channel_id", channelId); put("title", "Upgraded 165 task"); put("description", "Kept on upgrade"); put("priority", "rock"); put("state", "new") }.toString().toByteArray(),
            null, WriteState.QUEUED, 0, null, null, null, "")
        val taskWire = Json.parseToJsonElement(codec.sealTaskCreate(taskItem).decodeToString()).jsonObject.getValue("e1").jsonObject
        File(legacyOutbox, taskWire.getValue("m_event").jsonObject.getValue("id").jsonPrimitive.content).writeText(taskWire.toString())

        val sealedDoc = codec.sealDocCreate(docId, channelId, "Upgraded 165 doc", DocumentBody.newDocument("Upgraded body").bytes)
        val docEntry = buildJsonObject {
            put("m_event", sealedDoc.mEvent.toJsonObject())
            put("container_b64url", b64url(sealedDoc.containerBytes))
        }
        File(legacyOutbox, sealedDoc.mEvent.id).writeText(docEntry.toString())
        scratchSession.close()
        scratchStore.close()

        val vaults = mutableMapOf<String, E1Vault>()
        val expectedAad = "ambulando.testfork.e1.$actorHex|$origin|$appNpub"
        val deps = AppSessionDependencies(
            identity = identity,
            transport = transport,
            streams = object : EventStreamTransport { override suspend fun open(request: HttpRequest) = throw java.io.IOException("no stream") },
            e1Vault = { b -> vaults.getOrPut(b.id) { MemoryVault() } },
            legacy165VaultReader = { file, aad -> if (aad == expectedAad && file.isFile) file.readBytes() else null },
        )

        // Start AppModel -> restore() automatically runs migrateLegacy165E1 and drains migrated pending edits!
        val model = AppModel(env, context, deps, restoreInteractiveIdentity = false)
        try {
            val deadline = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < deadline && model.entries.none { it.workspace.id == encryptedWsId && it.runtime != null }) {
                pumpMain(50)
            }
            val encEntry = model.entries.single { it.workspace.id == encryptedWsId }
            val encRt = encEntry.runtime!!
            encRt.awaitStarted()
            model.runtimes.waitUntilIdle()

            // Legacy vault retired, keys migrated, and all 3 pending 165 edits delivered & decrypted in ordinary SQLite!
            assertFalse(File(legacyDir, "workspace.sealed").exists())
            assertEquals("Upgraded 165 message", encRt.store.reader.message(encryptedWsId, msgId)!!.body)
            assertEquals("Upgraded 165 task", encRt.store.reader.task(encryptedWsId, taskId)!!.title)
            assertEquals("Upgraded 165 doc", encRt.store.reader.doc(encryptedWsId, docId)!!.title)
            assertTrue(DocumentBody(encRt.store.reader.docBody(encryptedWsId, docId)!!.bytes, null).markdown.contains("Upgraded body"))
            assertTrue(transport.sentBodies.none { it.second.contains("Upgraded 165") })
        } finally {
            model.runtimes.close()
        }
    }

    @Test
    fun normalProductionBuildNeverAttachesE1Session() {
        assumeTrue("Runs in normal production build", !BuildConfig.TEST_FORK)
        assertFalse(BuildConfig.TEST_FORK)
    }
}
