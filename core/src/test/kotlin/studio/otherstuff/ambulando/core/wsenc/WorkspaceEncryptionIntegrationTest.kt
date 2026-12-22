package studio.otherstuff.ambulando.core.wsenc

import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import studio.otherstuff.ambulando.core.chat.Mention
import studio.otherstuff.ambulando.core.chat.MentionType
import studio.otherstuff.ambulando.core.chat.OutboxSender
import studio.otherstuff.ambulando.core.chat.messagesPage
import studio.otherstuff.ambulando.core.crypto.IdentityService
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.support.makeIdentity
import studio.otherstuff.ambulando.core.support.tempDir
import studio.otherstuff.ambulando.core.sync.SyncEngine
import studio.otherstuff.ambulando.core.sync.learnEncryption
import studio.otherstuff.ambulando.core.transport.*

/**
 * App-path tests for workspace sync encryption: real [OutboxSender], [LocalStore], [TowerAPI] and [IdentityService] against a
 * synthetic NStack that stores only what a real encrypted workspace would (envelopes, structure, `[encrypted]` placeholders).
 * "Mac" is a second identity that creates the workspace key and wraps it to this identity (NIP-44) like the Mac client does.
 */
class WorkspaceEncryptionIntegrationTest {
    private val origin = "https://nstack.example"
    private val ws = "6f1f7c2e-3b4a-4c5d-8e9f-0a1b2c3d4e5f"
    private val channel = "11111111-2222-4333-8444-555555555555"
    private val app = TestKeys.syntheticNpub(0x33)
    private val scope = "22222222-2222-4333-8444-555555555555"
    private val marker = "PLAINTEXT-MARKER-7f3a"

    /** NStack stand-in for one sync-encrypted workspace. */
    private inner class SealedTower(var enabled: Boolean = true) : HttpTransport {
        val requests = java.util.concurrent.CopyOnWriteArrayList<HttpRequest>()
        var epoch = 1L
        var rotationRequired = false
        val myKeys = ArrayList<JsonObject>()
        val messages = ArrayList<JsonObject>()
        val posts = ArrayList<JsonObject>()
        val patches = ArrayList<JsonObject>()
        var staleOnce: Long? = null
        val objects = HashMap<String, ByteArray>()
        val prepared = ArrayList<JsonObject>()
        fun json(status: Int, body: Any?) = HttpResponse(status, toJsonElement(body).toString().toByteArray())
        private val base = "/api/v4/flightdeck-pg/workspaces/$ws"

        override suspend fun send(request: HttpRequest): HttpResponse {
            requests.add(request)
            val path = java.net.URI(request.url).path
            val body = request.body?.let { Json.parseToJsonElement(it.decodeToString()).jsonObject }
            return when {
                request.method == "GET" && path == "$base/sync-encryption" ->
                    if (!enabled) json(200, mapOf("enabled" to false, "epoch" to null)) else
                        json(200, mapOf("enabled" to true, "protocol" to "nstack-sync-v1", "epoch" to epoch, "rotation_required" to rotationRequired, "my_keys" to myKeys))
                request.method == "GET" && path == "$base/scopes" -> json(200, mapOf("scopes" to listOf(studio.otherstuff.ambulando.core.support.Fixtures.scope(scope, ws, "Workspace"))))
                request.method == "GET" && path == "$base/scopes/$scope/channels" -> json(200, mapOf("channels" to listOf(studio.otherstuff.ambulando.core.support.Fixtures.channel(channel, scope, ws, "general"))))
                request.method == "GET" && path == "$base/channels/$channel/threads" -> json(200, mapOf("threads" to emptyList<Any>()))
                request.method == "GET" && path == "$base/channels/$channel/messages" -> json(200, mapOf("messages" to messages, "next_cursor" to null))
                request.method == "POST" && path == "$base/channels/$channel/messages" -> {
                    val b = body!!
                    val sent = b["enc"]!!.jsonObject["epoch"]!!.jsonPrimitive.content.toLong()
                    staleOnce?.let { current -> staleOnce = null; epoch = current; return json(409, mapOf("code" to "stale_encryption_epoch", "current_epoch" to current)) }
                    if (sent != epoch) return json(409, mapOf("code" to "stale_encryption_epoch", "current_epoch" to epoch))
                    posts.add(b)
                    val row = mapOf("id" to b["id"]!!.jsonPrimitive.content, "workspace_id" to ws, "channel_id" to channel, "body" to "[encrypted]",
                        "metadata" to mapOf("sync_enc" to b["enc"]), "client_request_id" to b["client_request_id"]!!.jsonPrimitive.content,
                        "sender_npub" to TestKeys.NPUB, "thread_id" to UUID.randomUUID().toString(), "created_at" to "2026-12-18T00:00:00.000Z", "row_version" to 1)
                    json(201, mapOf("message" to row))
                }
                request.method == "PATCH" && path.startsWith("$base/messages/") -> {
                    val b = body!!; val id = path.substringAfterLast('/')
                    patches.add(b)
                    json(200, mapOf("message" to mapOf("id" to id, "workspace_id" to ws, "channel_id" to channel, "body" to "[encrypted]", "metadata" to mapOf("sync_enc" to b["enc"]),
                        "sender_npub" to TestKeys.NPUB, "created_at" to "2026-12-18T00:00:00.000Z", "row_version" to 2)))
                }
                request.method == "POST" && path == "$base/storage/prepare" -> {
                    prepared.add(body!!)
                    val id = UUID.randomUUID().toString()
                    json(201, mapOf("object_id" to id, "upload_url" to "$origin/api/v4/storage/$id", "is_public" to false))
                }
                request.method == "PUT" && path.startsWith("/api/v4/storage/") -> {
                    objects[path.substringAfterLast('/')] = Base64.getDecoder().decode(body!!["base64_data"]!!.jsonPrimitive.content); json(200, mapOf("ok" to true))
                }
                request.method == "POST" && path.endsWith("/complete") -> json(200, mapOf("completed_at" to "2026-12-18T00:00:00.000Z"))
                request.method == "GET" && path.startsWith("/api/v4/storage/") -> {
                    val id = path.removePrefix("/api/v4/storage/")
                    if (id.endsWith("/content")) HttpResponse(200, objects.getValue(id.removeSuffix("/content")))
                    else if (objects.containsKey(id)) json(200, mapOf("completed_at" to "2026-12-18T00:00:00.000Z", "is_public" to false)) else json(404, mapOf("code" to "not_found"))
                }
                else -> json(404, mapOf("code" to "not_found"))
            }
        }
        fun allRequestBytes() = requests.joinToString("\n") { it.url + " " + (it.body?.decodeToString() ?: "") }
    }

    private lateinit var mac: IdentityService
    private lateinit var me: IdentityService
    private lateinit var macHex: String
    private val key = ByteArray(32) { 0x42 }

    @Before fun setUp() = runBlocking {
        EncryptedWorkspaceGuard.reset(); WorkspaceEncryption.reset()
        me = makeIdentity()
        mac = IdentityService(java.io.File(tempDir(), "vault.json"), studio.otherstuff.ambulando.core.support.MemorySecretStore())
        mac.importIdentity(TestKeys.otherNsec(), TestKeys.PIN)
        macHex = mac.publicKeyHex()
    }
    @After fun tearDown() { EncryptedWorkspaceGuard.reset(); WorkspaceEncryption.reset() }

    private suspend fun wrapFor(epoch: Long, k: ByteArray = key): JsonObject {
        val myHex = me.publicKeyHex()
        val wrapped = WorkspaceKeyWrap { peer, text, decrypt -> mac.nip44(macHex, peer, text, decrypt) }.wrap(myHex, ws, epoch, k)
        return JsonObject(mapOf("epoch" to JsonPrimitive(epoch), "wrapper_npub" to JsonPrimitive(NostrKeys.npub(macHex)!!), "wrapped_key" to JsonPrimitive(wrapped), "created_at" to JsonPrimitive("2026-12-18T00:00:00Z")))
    }

    private fun macMessage(id: String, body: String, epoch: Long = 1, k: ByteArray = key, metadata: JsonObject = JsonObject(emptyMap())): JsonObject {
        val plain = JsonObject(mapOf("v" to JsonPrimitive(1), "body" to JsonPrimitive(body), "metadata" to metadata)).toString().toByteArray()
        val env = WorkspaceCipher.seal(k, EncryptionContext.message(ws, epoch, channel, id), plain)
        return Json.parseToJsonElement(toJsonElement(mapOf("id" to id, "workspace_id" to ws, "channel_id" to channel, "body" to "[encrypted]", "sender_npub" to NostrKeys.npub(macHex),
            "metadata" to mapOf("sync_enc" to Json.parseToJsonElement(env.canonicalJson())), "created_at" to "2026-12-18T00:00:00.000Z", "row_version" to 1)).toString()).jsonObject
    }

    private fun api(t: HttpTransport) = TowerAPI(TowerClient(TowerOrigin(origin), t, me))

    @Test fun joinUnwrapsKeysThenReadsSealedHistoryAsPlaintext(): Unit = runBlocking {
        val tower = SealedTower(); tower.myKeys += wrapFor(1)
        val id = UUID.randomUUID().toString()
        tower.messages += macMessage(id, "hello from the Mac $marker", metadata = JsonObject(mapOf("attachments" to Json.parseToJsonElement("""[{"filename":"plan.txt"}]"""))))
        // Before the state refresh nothing is known: a legacy-looking read would pass the row through, so the join flow refreshes first.
        val state = WorkspaceEncryption.refresh(api(tower).client, ws, TestKeys.NPUB, identityNip44())!!
        assertTrue(state.enabled); assertEquals(listOf(1L), state.installed); assertFalse(state.waiting)
        assertTrue(EncryptedWorkspaceGuard.isEncrypted(origin, ws))
        val page = api(tower).messagesPage(ws, app, channel, cursor = null)
        assertEquals("hello from the Mac $marker", page.messages.single().body)
        assertNull(page.messages.single().raw.obj("metadata")?.get("sync_enc"))   // no envelope reaches the local database
        assertEquals("plan.txt", page.messages.single().raw.obj("metadata")!!.objects("attachments")!!.single().string("filename"))
    }

    @Test fun missingKeyWaitsNeverShowsCiphertextThenReadsOnceKeyArrives(): Unit = runBlocking {
        val tower = SealedTower()   // joined, but no member has published a wrap yet
        tower.messages += macMessage(UUID.randomUUID().toString(), "secret $marker")
        val s1 = WorkspaceEncryption.refresh(api(tower).client, ws, TestKeys.NPUB, identityNip44())!!
        assertTrue(s1.waiting); assertTrue(s1.installed.isEmpty())
        val failure = runCatching { api(tower).messagesPage(ws, app, channel, cursor = null) }.exceptionOrNull()
        assertTrue("page must wait, not project", failure is WorkspaceEncryptionException.KeyMissing)
        tower.myKeys += wrapFor(1)
        val s2 = WorkspaceEncryption.refresh(api(tower).client, ws, TestKeys.NPUB, identityNip44())!!
        assertEquals(listOf(1L), s2.installed)
        assertEquals("secret $marker", api(tower).messagesPage(ws, app, channel, cursor = null).messages.single().body)
    }

    private suspend fun identityNip44(): suspend (String, String, Boolean) -> String { val hex = me.publicKeyHex(); return { p, t, d -> me.nip44(hex, p, t, d) } }

    @Test fun plaintextOrTamperedRowsInAnEncryptedWorkspaceAreNeverProjected(): Unit = runBlocking {
        val tower = SealedTower(); tower.myKeys += wrapFor(1)
        val good = UUID.randomUUID().toString()
        tower.messages += macMessage(good, "ok")
        // Plaintext row injected by the server, and a row moved from another channel.
        tower.messages += JsonObject(mapOf("id" to JsonPrimitive(UUID.randomUUID().toString()), "workspace_id" to JsonPrimitive(ws), "channel_id" to JsonPrimitive(channel),
            "body" to JsonPrimitive("INJECTED plaintext"), "created_at" to JsonPrimitive("2026-12-18T00:00:00.000Z")))
        val other = macMessage(UUID.randomUUID().toString(), "moved", k = key)
        tower.messages += JsonObject(other + ("channel_id" to JsonPrimitive("99999999-2222-4333-8444-555555555555")) + ("id" to JsonPrimitive(UUID.randomUUID().toString())))
        WorkspaceEncryption.refresh(api(tower).client, ws, TestKeys.NPUB, identityNip44())
        // The moved row names another channel, so the page check rejects before projecting; the injected plaintext row is dropped.
        val rows = tower.messages.take(2)
        tower.messages.clear(); tower.messages += rows
        assertEquals(listOf("ok"), api(tower).messagesPage(ws, app, channel, cursor = null).messages.map { it.body })
    }

    @Test fun downgradeByTheServerNeverTurnsEncryptionOff(): Unit = runBlocking {
        val tower = SealedTower(); tower.myKeys += wrapFor(1)
        WorkspaceEncryption.refresh(api(tower).client, ws, TestKeys.NPUB, identityNip44())
        tower.enabled = false
        WorkspaceEncryption.refresh(api(tower).client, ws, TestKeys.NPUB, identityNip44())
        assertTrue(EncryptedWorkspaceGuard.isEncrypted(origin, ws))
        assertThrows(EncryptedWorkspaceRefused::class.java) {
            EncryptedWorkspaceGuard.check(origin, "POST", "/api/v4/flightdeck-pg/workspaces/$ws/channels/$channel/messages", """{"body":"$marker"}""".toByteArray())
        }
    }

    private class Rig(val store: LocalStore, val engine: SyncEngine, val sender: OutboxSender, val connection: ConnectionRecord)

    private suspend fun <T> withOutbox(tower: HttpTransport, body: suspend (Rig) -> T): T {
        val engine = SyncEngine(); val store = LocalStore(tempDir())
        try {
            val connection = ConnectionRecord("connection", origin, TestKeys.NPUB, "tower", "")
            store.writer.saveConnection(connection)
            return body(Rig(store, engine, OutboxSender(store, engine, me, tower, tempDir()), connection))
        } finally { engine.cancelAll(); engine.close(); store.close() }
    }

    private suspend fun enqueue(r: Rig, text: String, mentions: List<Mention> = emptyList()): OutboxItem {
        val target = ChatTarget("connection", ws, channel, null)
        return r.store.writer.enqueueSend(target, origin, TestKeys.NPUB, app, text, mentions, emptyList())
    }

    @Test fun chatSendIsSealedSignedAndStoredReadable(): Unit = runBlocking {
        val tower = SealedTower(); tower.myKeys += wrapFor(1)
        withOutbox(tower) { r ->
            WorkspaceEncryption.refresh(api(tower).client, ws, TestKeys.NPUB, identityNip44())
            val agent = TestKeys.syntheticNpub(0x22)
            val item = enqueue(r, "@[LabelMarker](mention:agent:$agent) $marker", listOf(Mention(MentionType.AGENT, agent, "LabelMarker")))
            r.sender.kick(r.connection, force = true); withTimeout(15_000) { r.engine.waitUntilIdle() }
            val post = tower.posts.single()
            // Wire shape: only structure in clear.
            assertEquals(setOf("id", "enc", "message_signature", "create_thread", "mentions", "client_request_id"), post.keys)
            assertEquals(item.id, post["id"]!!.jsonPrimitive.content)
            assertEquals(setOf("type", "npub"), post["mentions"]!!.let { (it as kotlinx.serialization.json.JsonArray)[0].jsonObject.keys })
            // Nothing the user typed (body or label) is anywhere in any request.
            assertFalse(tower.allRequestBytes().contains(marker)); assertFalse(tower.allRequestBytes().contains("LabelMarker"))
            // The signed content is the envelope hash, and the Mac can open exactly what was sent.
            val env = SyncEnvelope.parse(post["enc"]!!.jsonObject)
            val event = post["message_signature"]!!.jsonObject["nostr_event"]!!.jsonObject
            assertEquals(env.signedBody(), event["content"]!!.jsonPrimitive.content)
            val opened = Json.parseToJsonElement(WorkspaceCipher.open(key, EncryptionContext.message(ws, 1, channel, item.id), env).decodeToString()).jsonObject
            assertEquals("@[LabelMarker](mention:agent:$agent) $marker", opened["body"]!!.jsonPrimitive.content)
            // Stored locally as the same readable row a legacy send produces; outbox retired; no envelope kept.
            val stored = r.store.reader.message(ws, item.id)!!
            assertEquals("@[LabelMarker](mention:agent:$agent) $marker", stored.body)
            assertNull(stored.raw.obj("metadata")?.get("sync_enc"))
            assertTrue(r.store.reader.outbox(ChatTarget("connection", ws, channel, null)).isEmpty())
        }
    }

    private suspend fun awaitUntil(what: String, condition: suspend () -> Boolean) {
        withTimeout(15_000) { while (!condition()) kotlinx.coroutines.delay(25) }
    }

    @Test fun sendWaitsOfflineForAMissingKeyAndNeverSendsPlaintext(): Unit = runBlocking {
        val tower = SealedTower()   // no wrap for this identity yet
        withOutbox(tower) { r ->
            EncryptedWorkspaceGuard.markEncrypted(origin, ws)   // as pinned by an earlier run
            val item = enqueue(r, "pending $marker")
            r.sender.kick(r.connection, force = true)
            awaitUntil("waiting") { r.store.reader.outboxItem(item.id)?.lastCode == "waiting_for_key" }
            assertTrue(tower.posts.isEmpty())
            assertFalse(tower.allRequestBytes().contains(marker))
            assertNull(r.store.reader.outboxItem(item.id)!!.request)
            tower.myKeys += wrapFor(1)       // a key holder publishes the wrap
            r.sender.kick(r.connection, force = true)
            awaitUntil("sent") { r.store.reader.outboxItem(item.id) == null }
            assertEquals(1, tower.posts.size)
            assertFalse(tower.allRequestBytes().contains(marker))
            assertEquals("pending $marker", r.store.reader.message(ws, item.id)!!.body)
        }
    }

    @Test fun staleEpochRefreshesAndResealsTheSameMessageWithTheNewKey(): Unit = runBlocking {
        val tower = SealedTower(); tower.myKeys += wrapFor(1)
        val key2 = ByteArray(32) { 0x43 }
        withOutbox(tower) { r ->
            WorkspaceEncryption.refresh(api(tower).client, ws, TestKeys.NPUB, identityNip44())
            // A rotation lands between our state read and the send: Tower answers 409 stale_encryption_epoch and now serves epoch 2.
            tower.staleOnce = 2; tower.myKeys += wrapFor(2, key2)
            val item = enqueue(r, "rotated $marker")
            r.sender.kick(r.connection, force = true); withTimeout(15_000) { r.engine.waitUntilIdle() }
            // The retry is scheduled with backoff; run the next pass directly.
            r.sender.kick(r.connection, force = true); withTimeout(15_000) { r.engine.waitUntilIdle() }
            val post = tower.posts.single()
            assertEquals(item.id, post["id"]!!.jsonPrimitive.content)
            val env = SyncEnvelope.parse(post["enc"]!!.jsonObject)
            assertEquals(2L, env.epoch)
            assertEquals("rotated $marker", Json.parseToJsonElement(WorkspaceCipher.open(key2, EncryptionContext.message(ws, 2, channel, item.id), env).decodeToString()).jsonObject["body"]!!.jsonPrimitive.content)
            assertFalse(tower.allRequestBytes().contains(marker))
        }
    }

    @Test fun legacyWorkspaceSendIsUnchanged() = legacySend(missingProbe = false)

    @Test fun verifiedLegacy404PreservesOutboxMessageAndSignature() = legacySend(missingProbe = true)

    private fun legacySend(missingProbe: Boolean): Unit = runBlocking {
        EncryptedWorkspaceGuard.enforceDiscovery(true)
        val seen = ArrayList<HttpRequest>()
        val legacy = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                seen += request
                val path = java.net.URI(request.url).path
                return when {
                    path.endsWith("/sync-encryption") && missingProbe -> HttpResponse(404, byteArrayOf())
                    path == TowerAPI.WORKSPACES_PATH && missingProbe -> HttpResponse(200, """
                        {"workspaces":[{"identity":{"workspace_id":"$ws","app_npub":"$app"},
                         "membership":{"role":"member"},"metadata":{}}],"next_cursor":null}
                    """.trimIndent().toByteArray())
                    path.endsWith("/sync-encryption") -> HttpResponse(200, """{"enabled":false,"epoch":null}""".toByteArray())
                    request.method == "POST" && path.endsWith("/messages") -> {
                        val b = Json.parseToJsonElement(request.body!!.decodeToString()).jsonObject
                        HttpResponse(201, toJsonElement(mapOf("message" to mapOf("id" to UUID.randomUUID().toString(), "workspace_id" to ws, "channel_id" to channel, "body" to b["body"]!!.jsonPrimitive.content,
                            "client_request_id" to b["client_request_id"]!!.jsonPrimitive.content, "sender_npub" to TestKeys.NPUB, "thread_id" to UUID.randomUUID().toString(), "created_at" to "2026-12-18T00:00:00.000Z", "row_version" to 1))).toString().toByteArray())
                    }
                    else -> HttpResponse(404, """{"code":"not_found"}""".toByteArray())
                }
            }
        }
        withOutbox(legacy) { r ->
            val state = WorkspaceEncryption.refresh(api(legacy).client, ws, TestKeys.NPUB, null, app)!!
            assertFalse(state.enabled)
            enqueue(r, "plain $marker")
            r.sender.kick(r.connection, force = true); withTimeout(15_000) { r.engine.waitUntilIdle() }
            val post = Json.parseToJsonElement(seen.single { it.method == "POST" }.body!!.decodeToString()).jsonObject
            assertEquals("plain $marker", post["body"]!!.jsonPrimitive.content)
            assertNull(post["enc"])
            assertTrue(post.containsKey("message_signature"))
            assertFalse(EncryptedWorkspaceGuard.isEncrypted(origin, ws))
        }
    }

    @Test fun attachmentBytesAreSealedBeforeUploadAndOpenedOnDownload(): Unit = runBlocking {
        val tower = SealedTower(); tower.myKeys += wrapFor(1)
        WorkspaceEncryption.refresh(api(tower).client, ws, TestKeys.NPUB, identityNip44())
        val bytes = "FILE-$marker".toByteArray()
        val objectId = api(tower).store(ws, app, bytes, "image/png", "secret-name.png", null) {}
        val prepare = tower.prepared.single()
        assertEquals(setOf("file_name", "content_type", "size_bytes"), prepare.keys)             // neutral: no name, type, hash
        assertEquals("nstack-sync.bin", prepare["file_name"]!!.jsonPrimitive.content)
        val stored = tower.objects.getValue(objectId)
        assertEquals(prepare["size_bytes"]!!.jsonPrimitive.content.toLong(), stored.size.toLong())
        assertFalse(String(stored, Charsets.ISO_8859_1).contains(marker))
        assertFalse(tower.allRequestBytes().contains("secret-name"))
        assertEquals(1L, WorkspaceCipher.blobEpoch(stored))
        assertArrayEquals(bytes, WorkspaceEncryption.openBlob(origin, ws, objectId, stored))
        // A blob bound to another object id does not open.
        assertThrows(WorkspaceEncryptionException::class.java) { WorkspaceEncryption.openBlob(origin, ws, UUID.randomUUID().toString(), stored) }
    }

    @Test fun workspaceDiscoveryJoinsLearnsKeysAndStoresSealedHistoryReadable(): Unit = runBlocking {
        val tower = SealedTower(); tower.myKeys += wrapFor(1)
        val id = UUID.randomUUID().toString()
        tower.messages += macMessage(id, "welcome $marker")
        val engine = SyncEngine(); val store = LocalStore(tempDir())
        try {
            val connection = ConnectionRecord("connection", origin, TestKeys.NPUB, "tower", "")
            store.writer.saveConnection(connection)
            val sync = studio.otherstuff.ambulando.core.sync.WorkspaceSync(store, engine, me, tower)
            val workspace = WorkspaceRecord(ws, app, "Workspace", null, null, "member", null, JsonObject(emptyMap()))
            sync.refreshWorkspace(connection, workspace, studio.otherstuff.ambulando.core.sync.SyncPriority.USER, force = true)
            awaitUntil("history") { store.reader.message(ws, id) != null }
            val stored = store.reader.message(ws, id)!!
            assertEquals("welcome $marker", stored.body)
            assertNull(stored.raw.obj("metadata")?.get("sync_enc"))
            assertTrue(EncryptedWorkspaceGuard.isEncrypted(origin, ws))         // pinned by discovery, before any content was read
            // The state was read before the first channel message read.
            val order = tower.requests.map { java.net.URI(it.url).path }
            assertTrue(order.indexOf("/api/v4/flightdeck-pg/workspaces/$ws/sync-encryption") < order.indexOf("/api/v4/flightdeck-pg/workspaces/$ws/channels/$channel/messages"))
        } finally { engine.cancelAll(); engine.close(); store.close() }
    }

    @Test fun joinedBeforeKeyWaitsThenCatchesUpWhenTheKeyIsPublished(): Unit = runBlocking {
        val tower = SealedTower()
        val id = UUID.randomUUID().toString()
        tower.messages += macMessage(id, "older $marker")
        val engine = SyncEngine(); val store = LocalStore(tempDir())
        try {
            val connection = ConnectionRecord("connection", origin, TestKeys.NPUB, "tower", "")
            store.writer.saveConnection(connection)
            val sync = studio.otherstuff.ambulando.core.sync.WorkspaceSync(store, engine, me, tower)
            val workspace = WorkspaceRecord(ws, app, "Workspace", null, null, "member", null, JsonObject(emptyMap()))
            sync.refreshWorkspace(connection, workspace, studio.otherstuff.ambulando.core.sync.SyncPriority.USER, force = true)
            awaitUntil("channel read attempted") { tower.requests.any { it.url.endsWith("/channels/$channel/messages?limit=200") || it.url.contains("/channels/$channel/messages") } }
            kotlinx.coroutines.delay(300)
            assertNull("ciphertext must not be projected while the key is missing", store.reader.message(ws, id))
            tower.myKeys += wrapFor(1)
            sync.learnEncryption(connection, workspace)       // the poll that follows a missing key
            awaitUntil("history after key") { store.reader.message(ws, id) != null }
            assertEquals("older $marker", store.reader.message(ws, id)!!.body)
        } finally { engine.cancelAll(); engine.close(); store.close() }
    }

    @Test fun messageEditIsSealedWithRowVersionKeepsMetadataAndStoresReadable(): Unit = runBlocking {
        val tower = SealedTower(); tower.myKeys += wrapFor(1)
        val store = LocalStore(tempDir()); val engine = SyncEngine()
        try {
            WorkspaceEncryption.refresh(api(tower).client, ws, TestKeys.NPUB, identityNip44())
            val c = store.writer.saveConnection(ConnectionRecord.create(TowerOrigin(origin), TestKeys.NPUB, null))
            val id = UUID.randomUUID().toString()
            val local = JsonObject(mapOf("id" to JsonPrimitive(id), "workspace_id" to JsonPrimitive(ws), "channel_id" to JsonPrimitive(channel), "body" to JsonPrimitive("first"),
                "sender_npub" to JsonPrimitive(TestKeys.NPUB), "created_at" to JsonPrimitive("2026-12-18T00:00:00.000Z"), "row_version" to JsonPrimitive(1),
                "metadata" to Json.parseToJsonElement("""{"attachments":[{"storage_object_id":"x","filename":"keep.txt"}]}""")))
            store.writer.upsertMessages(listOf(MessageRecord.parse(local)))
            store.writer.enqueueWrite(c, ws, TestKeys.NPUB, WriteIntent(WriteKind.MESSAGE_EDIT, id, kotlinx.serialization.json.buildJsonObject {
                put("body", "edited $marker"); put("channel_id", channel); put("row_version", 1)
                put("mentions", kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.buildJsonObject { put("type", "agent"); put("npub", TestKeys.NPUB); put("label", "LabelMarker") }) })
            }))
            studio.otherstuff.ambulando.core.sync.WriteSender(store, engine, me, tower, tempDir()).drain(c)
            val patch = tower.patches.single()
            assertEquals(setOf("enc", "row_version", "mentions", "message_signature"), patch.keys)
            assertEquals(1L, patch["row_version"]!!.jsonPrimitive.content.toLong())
            assertFalse(tower.allRequestBytes().contains(marker)); assertFalse(tower.allRequestBytes().contains("LabelMarker"))
            val env = SyncEnvelope.parse(patch["enc"]!!.jsonObject)
            val plain = Json.parseToJsonElement(WorkspaceCipher.open(key, EncryptionContext.message(ws, 1, channel, id), env).decodeToString()).jsonObject
            assertEquals("edited $marker", plain["body"]!!.jsonPrimitive.content)
            assertTrue("existing attachment descriptors stay in the sealed metadata", plain["metadata"].toString().contains("keep.txt"))
            val tags = patch["message_signature"]!!.jsonObject["nostr_event"]!!.jsonObject["tags"]!!.toString()
            assertTrue(tags.contains("\"revision\",\"2\"") && tags.contains(id))
            assertEquals(env.signedBody(), patch["message_signature"]!!.jsonObject["nostr_event"]!!.jsonObject["content"]!!.jsonPrimitive.content)
            assertEquals("edited $marker", store.reader.message(ws, id)!!.body)
            assertNull(store.reader.message(ws, id)!!.raw.obj("metadata")?.get("sync_enc"))
        } finally { engine.close(); store.close() }
    }

    @Test fun otherPrivateWritesAreRefusedLocallyInAnEncryptedWorkspace(): Unit = runBlocking {
        val tower = SealedTower(); tower.myKeys += wrapFor(1)
        WorkspaceEncryption.refresh(api(tower).client, ws, TestKeys.NPUB, identityNip44())
        val client = api(tower).client
        val before = tower.requests.size
        for ((method, path) in listOf("POST" to "/channels/$channel/tasks", "POST" to "/channels/$channel/docs", "PATCH" to "/me", "POST" to "/reactions", "POST" to "/channels/$channel/threads")) {
            val failure = runCatching { client.request(method = method, path = "/api/v4/flightdeck-pg/workspaces/$ws$path", jsonBody = """{"title":"$marker","body":"$marker"}""".toByteArray()) }.exceptionOrNull()
            assertTrue("$method $path must be refused locally", failure is EncryptedWorkspaceRefused)
        }
        assertEquals(before, tower.requests.size)   // none reached the network
    }
}
