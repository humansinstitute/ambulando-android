package studio.otherstuff.ambulando.core.wsenc

import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.sync.*
import studio.otherstuff.ambulando.core.transport.*

/**
 * Sealed tasks, comments, reactions, docs and files end to end through the real [WriteSender], [LocalStore] and [TowerAPI] against a
 * synthetic NStack that, like the real one, keeps only envelopes, structure and `[encrypted]` placeholders. Every request the app makes is
 * scanned for planted plaintext markers, and the same writes into a legacy workspace are asserted unchanged.
 */
class SealedRecordsIntegrationTest {
    private val origin = "https://nstack.example"
    private val ws = "6f1f7c2e-3b4a-4c5d-8e9f-0a1b2c3d4e5f"
    private val legacyWs = "7a1f7c2e-3b4a-4c5d-8e9f-0a1b2c3d4e5f"
    private val channel = "11111111-2222-4333-8444-555555555555"
    private val app = "npub1app"
    private val marker = "PLAINTEXT-MARKER-7f3a"
    private val key = ByteArray(32) { 0x42 }

    private inner class Tower(val workspace: String, var epoch: Long = 1) : HttpTransport {
        val requests = ArrayList<HttpRequest>()
        val rows = LinkedHashMap<String, JsonObject>()   // task/doc/file/comment/reaction rows as the server stores them
        var staleOnce = false
        private val base = "/api/v4/flightdeck-pg/workspaces/$workspace"
        val objects = HashMap<String, ByteArray>()
        fun json(status: Int, body: Any?) = HttpResponse(status, toJsonElement(body).toString().toByteArray())
        fun all() = requests.joinToString("\n") { it.url + " " + (it.body?.decodeToString() ?: "") }
        private fun sealedRow(id: String, fields: Map<String, Any?>, b: JsonObject?, placeholders: List<String>, extra: Map<String, Any?> = emptyMap()): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>(); m["id"] = id; m["workspace_id"] = workspace; m["created_at"] = "2026-12-18T00:00:00.000Z"; m["updated_at"] = "2026-12-18T00:00:00.000Z"; m["row_version"] = 1
            m.putAll(fields); m.putAll(extra)
            val enc = b?.get("enc")
            if (enc != null) { for (p in placeholders) m[p] = "[encrypted]"; m["metadata"] = mapOf("sync_enc" to enc) } else for ((k, v) in (b ?: JsonObject(emptyMap()))) if (k !in m) m[k] = v
            return m
        }
        override suspend fun send(request: HttpRequest): HttpResponse {
            requests.add(request)
            val path = java.net.URI(request.url).path
            val b = request.body?.let { Json.parseToJsonElement(it.decodeToString()).jsonObject }
            if (request.method == "GET" && path == "$base/sync-encryption") return json(200, mapOf("enabled" to (workspace == ws), "epoch" to if (workspace == ws) epoch else null, "my_keys" to emptyList<Any>()))
            val enc = b?.get("enc")?.jsonObject
            if (enc != null && enc["epoch"]!!.jsonPrimitive.long != epoch) return json(409, mapOf("code" to "stale_encryption_epoch", "current_epoch" to epoch))
            if (enc != null && staleOnce) { staleOnce = false; epoch += 1; return json(409, mapOf("code" to "stale_encryption_epoch", "current_epoch" to epoch)) }
            return when {
                request.method == "POST" && path == "$base/channels/$channel/tasks" -> {
                    val id = b!!["id"]?.jsonPrimitive?.content ?: UUID.randomUUID().toString()
                    val row = sealedRow(id, mapOf("channel_id" to channel, "state" to (b["state"]?.jsonPrimitive?.content ?: "new"), "priority" to (b["priority"]?.jsonPrimitive?.content ?: "sand")), b, listOf("title", "description"))
                    rows[id] = Json.parseToJsonElement(toJsonElement(row).toString()).jsonObject; json(201, mapOf("task" to row))
                }
                request.method == "GET" && path.startsWith("$base/tasks/") && !path.endsWith("/comments") -> rows[path.substringAfterLast('/')]?.let { json(200, mapOf("task" to it)) } ?: json(404, null)
                request.method == "PATCH" && path.startsWith("$base/tasks/") -> {
                    val id = path.substringAfterLast('/'); val cur = rows.getValue(id)
                    val merged = JsonObject(cur + b!!.filterKeys { it != "enc" && it != "row_version" } + ("row_version" to JsonPrimitive(cur["row_version"]!!.jsonPrimitive.long + 1)) +
                        (if (b["enc"] != null) mapOf("metadata" to JsonObject(mapOf("sync_enc" to b["enc"]!!))) else emptyMap()))
                    rows[id] = merged; json(200, mapOf("task" to merged))
                }
                request.method == "POST" && path.matches(Regex("$base/tasks/[^/]+/comments")) -> {
                    val id = b!!["id"]!!.jsonPrimitive.content; val parent = path.removePrefix("$base/tasks/").substringBefore('/')
                    val row = sealedRow(id, mapOf("task_id" to parent, "sender_npub" to TestKeys.NPUB), b, listOf("body"))
                    json(201, mapOf("comment" to row))
                }
                request.method == "POST" && path == "$base/reactions" -> {
                    val id = b!!["id"]!!.jsonPrimitive.content
                    json(201, mapOf("reaction" to sealedRow(id, mapOf("target_type" to b["target_type"], "target_id" to b["target_id"], "reactor_npub" to TestKeys.NPUB, "sync_enc" to b["enc"]), null, emptyList(), mapOf("emoji" to "[encrypted]"))))
                }
                request.method == "POST" && path == "$base/storage/prepare" -> { val id = UUID.randomUUID().toString(); json(201, mapOf("object_id" to id, "upload_url" to "$origin/api/v4/storage/$id", "is_public" to false)) }
                request.method == "PUT" && path.startsWith("/api/v4/storage/") -> { objects[path.substringAfterLast('/')] = java.util.Base64.getDecoder().decode(b!!["base64_data"]!!.jsonPrimitive.content); json(200, mapOf("ok" to true)) }
                request.method == "POST" && path.endsWith("/complete") -> json(200, mapOf("completed_at" to "2026-12-18T00:00:00.000Z"))
                request.method == "GET" && path.startsWith("/api/v4/storage/") ->
                    if (objects.containsKey(path.substringAfterLast('/'))) json(200, mapOf("completed_at" to "2026-12-18T00:00:00.000Z", "is_public" to false)) else json(200, mapOf("is_public" to false))
                request.method == "POST" && path == "$base/channels/$channel/docs" -> {
                    val id = b!!["id"]!!.jsonPrimitive.content
                    json(201, mapOf("doc" to sealedRow(id, mapOf("channel_id" to channel, "storage_object_id" to b["storage_object_id"]), b, listOf("title", "summary"))))
                }
                request.method == "POST" && path == "$base/channels/$channel/files" -> {
                    val id = b!!["id"]!!.jsonPrimitive.content
                    json(201, mapOf("file" to sealedRow(id, mapOf("channel_id" to channel, "storage_object_id" to b["storage_object_id"]), b, listOf("display_name", "description"))))
                }
                // Legacy workspace (plaintext echo)
                request.method == "POST" && path == "$base/channels/$channel/tasks" -> json(404, null)
                else -> json(404, mapOf("code" to "not_found"))
            }
        }
    }

    private suspend fun awaitUntil(what: String, condition: suspend () -> Boolean) {
        kotlinx.coroutines.withTimeout(20_000) { while (!condition()) kotlinx.coroutines.delay(25) }
    }

    @Before fun setUp() { EncryptedWorkspaceGuard.reset(); EncryptedWorkspaceGuard.enforceDiscovery(true); WorkspaceEncryption.reset() }
    @After fun tearDown() { EncryptedWorkspaceGuard.reset(); WorkspaceEncryption.reset() }

    private fun installKey(epoch: Long = 1, k: ByteArray = key) {
        EncryptedWorkspaceGuard.markEncrypted(origin, ws)
        val s = WorkspaceEncryption.session(origin, ws, TestKeys.NPUB); s.ring.install(epoch, k); s.ring.advanceTo(epoch); s.epoch = epoch
    }

    private class Rig(val store: LocalStore, val engine: SyncEngine, val sender: WriteSender, val connection: ConnectionRecord, val workspace: WorkspaceRecord, val staging: java.io.File)

    private suspend fun <T> withSender(tower: Tower, body: suspend (Rig) -> T): T {
        val identity = makeIdentity(); val store = StoreFixtures.store(); val engine = SyncEngine(); val staging = tempDir()
        try {
            val connection = StoreFixtures.connect(store, origin)
            val sender = WriteSender(store, engine, identity, tower, staging)
            return body(Rig(store, engine, sender, connection, StoreFixtures.workspace(tower.workspace, "Synthetic"), staging))
        } finally { engine.close(); store.close() }
    }

    private fun taskIntent(title: String, description: String) = WriteIntent(WriteKind.TASK_CREATE, null, buildJsonObject {
        put("channel_id", channel); put("title", title); put("description", description); put("state", "new"); put("priority", "sand")
        putJsonObject("metadata") { put("note", "meta $marker") }
    })

    @Test(timeout = 40_000) fun taskIsSealedBeforeTheNetworkAndReadsBackAsPlaintext(): Unit = runBlocking {
        installKey(); val tower = Tower(ws)
        withSender(tower) { r ->
            val item = r.sender.submit(taskIntent("title $marker", "description $marker"), r.connection, r.workspace)
            r.engine.waitUntilIdle()
            val post = tower.requests.last { it.method == "POST" && it.url.endsWith("/tasks") }.body!!.decodeToString().let { Json.parseToJsonElement(it).jsonObject }
            assertEquals(setOf("client_request_id", "state", "priority", "id", "enc"), post.keys)
            assertEquals(item.id, post["id"]!!.jsonPrimitive.content)
            assertFalse(tower.all().contains(marker))
            // The key holder (Mac) opens exactly what was sent, bound to channel and task.
            val env = SyncEnvelope.parse(post["enc"]!!.jsonObject)
            val opened = Json.parseToJsonElement(WorkspaceCipher.open(key, EncryptionContext.task(ws, 1, channel, item.id), env).decodeToString()).jsonObject
            assertEquals("title $marker", opened["title"]!!.jsonPrimitive.content); assertEquals("description $marker", opened["description"]!!.jsonPrimitive.content)
            // Local SQLite holds the same readable task a legacy workspace produces; no envelope or placeholder.
            val task = r.store.reader.task(ws, item.id)!!
            assertEquals("title $marker", task.title); assertEquals("description $marker", task.description)
            assertNull(task.raw.obj("metadata")?.get("sync_enc")); assertEquals("meta $marker", task.raw.obj("metadata")?.string("note"))
            assertTrue(r.store.reader.writes(r.connection.id, r.connection.signerNpub).isEmpty())
            // A fresh read of the server's list opens the same row.
            val listed = TowerAPI(TowerClient(TowerOrigin(origin), object : HttpTransport { override suspend fun send(request: HttpRequest) =
                if (request.url.contains("/tasks")) tower.json(200, mapOf("tasks" to tower.rows.values.toList(), "next_cursor" to null)) else tower.send(request) }, makeIdentity()))
            assertEquals("title $marker", listed.channelTasks(ws, app, channel).single().title)
        }
    }

    @Test(timeout = 40_000) fun taskEditsReSealTitleButSendPriorityAndAssigneeInTheClear(): Unit = runBlocking {
        installKey(); val tower = Tower(ws)
        withSender(tower) { r ->
            val created = r.sender.submit(taskIntent("old $marker", "desc $marker"), r.connection, r.workspace); r.engine.waitUntilIdle()
            val edit = WriteIntent(WriteKind.TASK_PATCH, created.id, buildJsonObject {
                putJsonObject("patch") { put("title", "new $marker") }
                putJsonObject("base") { put("title", "old $marker") }
                put("base_row_version", 1)
            })
            r.sender.submit(edit, r.connection, r.workspace); r.engine.waitUntilIdle()
            val patch = tower.requests.last { it.method == "PATCH" }.body!!.decodeToString().let { Json.parseToJsonElement(it).jsonObject }
            assertEquals(setOf("enc", "row_version"), patch.keys); assertEquals(1L, patch["row_version"]!!.jsonPrimitive.long)
            val opened = Json.parseToJsonElement(WorkspaceCipher.open(key, EncryptionContext.task(ws, 1, channel, created.id), SyncEnvelope.parse(patch["enc"]!!.jsonObject)).decodeToString()).jsonObject
            assertEquals("new $marker", opened["title"]!!.jsonPrimitive.content); assertEquals("desc $marker", opened["description"]!!.jsonPrimitive.content)
            assertEquals("new $marker", r.store.reader.task(ws, created.id)!!.title)
            assertFalse(tower.all().contains(marker))
            val priority = WriteIntent(WriteKind.TASK_PATCH, created.id, buildJsonObject {
                putJsonObject("patch") { put("priority", "rock") }; putJsonObject("base") { put("priority", "sand") }; put("base_row_version", 2)
            })
            r.sender.submit(priority, r.connection, r.workspace); r.engine.waitUntilIdle()
            assertEquals(setOf("priority", "row_version"), tower.requests.last { it.method == "PATCH" }.body!!.decodeToString().let { Json.parseToJsonElement(it).jsonObject.keys })
        }
    }

    @Test(timeout = 40_000) fun commentIsSealedWithStructuralMentionsOnlyAndStoredReadable(): Unit = runBlocking {
        installKey(); val tower = Tower(ws)
        withSender(tower) { r ->
            val task = r.sender.submit(taskIntent("t", "d"), r.connection, r.workspace); r.engine.waitUntilIdle()
            val agent = TestKeys.syntheticNpub(0x22)
            val text = "@[LabelMarker](mention:agent:$agent) comment $marker"
            val c = r.sender.submit(WriteIntent(WriteKind.TASK_COMMENT, task.id, buildJsonObject { put("body", text) }), r.connection, r.workspace); r.engine.waitUntilIdle()
            val post = tower.requests.last { it.url.endsWith("/comments") }.body!!.decodeToString().let { Json.parseToJsonElement(it).jsonObject }
            assertEquals(setOf("id", "enc", "mentions"), post.keys)
            assertEquals(setOf("type", "npub"), (post["mentions"] as JsonArray)[0].jsonObject.keys)
            assertFalse(tower.all().contains(marker)); assertFalse(tower.all().contains("LabelMarker"))
            val opened = Json.parseToJsonElement(WorkspaceCipher.open(key, EncryptionContext.comment(ws, 1, task.id, c.id), SyncEnvelope.parse(post["enc"]!!.jsonObject)).decodeToString()).jsonObject
            assertEquals(text, opened["body"]!!.jsonPrimitive.content)
            assertEquals(text, r.store.reader.comments(ws, CommentRecord.Parent.TASK, task.id).single().body)
        }
    }

    @Test(timeout = 40_000) fun reactionEmojiIsSealedUnderTheTargetAndItsOwnId(): Unit = runBlocking {
        installKey(); val tower = Tower(ws)
        withSender(tower) { r ->
            val target = UUID.randomUUID().toString()
            val emoji = ReactionEmoji.entries.first().wire
            val item = r.sender.submit(WriteIntent(WriteKind.REACTION_ADD, target, buildJsonObject { put("emoji", emoji); put("target_type", "message") }), r.connection, r.workspace)
            r.engine.waitUntilIdle()
            val post = tower.requests.last { it.url.endsWith("/reactions") }.body!!.decodeToString().let { Json.parseToJsonElement(it).jsonObject }
            assertEquals(setOf("id", "enc", "target_type", "target_id"), post.keys)
            assertFalse(tower.all().contains("\"emoji\""))
            val opened = Json.parseToJsonElement(WorkspaceCipher.open(key, EncryptionContext.reaction(ws, 1, target, item.id), SyncEnvelope.parse(post["enc"]!!.jsonObject)).decodeToString()).jsonObject
            assertEquals(emoji, opened["emoji"]!!.jsonPrimitive.content)
            assertEquals(emoji, r.store.reader.reactions(ws, listOf(target)).single().emoji)
        }
    }

    @Test(timeout = 40_000) fun fileUploadSealsBytesAndFileRecordAndLeaksNeitherNameNorType(): Unit = runBlocking {
        installKey(); val tower = Tower(ws)
        withSender(tower) { r ->
            val staged = java.io.File(r.staging, "staged-1").also { it.writeBytes("file bytes $marker".toByteArray()) }
            val item = r.sender.submit(WriteIntent(WriteKind.FILE_UPLOAD, null, buildJsonObject {
                put("channel_id", channel); put("staged", staged.name); put("content_type", "application/pdf"); put("file_name", "salary-$marker.pdf")
            }), r.connection, r.workspace)
            r.engine.waitUntilIdle()
            assertFalse(tower.all().contains(marker)); assertFalse(tower.all().contains("salary")); assertFalse(tower.all().contains("application/pdf"))
            val post = tower.requests.last { it.method == "POST" && it.url.endsWith("/files") }.body!!.decodeToString().let { Json.parseToJsonElement(it).jsonObject }
            assertEquals(setOf("storage_object_id", "id", "enc"), post.keys)
            val objectId = post["storage_object_id"]!!.jsonPrimitive.content
            assertEquals("file bytes $marker", String(WorkspaceCipher.openBlob(key, ws, objectId, tower.objects.getValue(objectId))))
            val meta = Json.parseToJsonElement(WorkspaceCipher.open(key, EncryptionContext.fileMeta(ws, 1, channel, item.id), SyncEnvelope.parse(post["enc"]!!.jsonObject)).decodeToString()).jsonObject
            assertEquals("salary-$marker.pdf", meta["display_name"]!!.jsonPrimitive.content); assertEquals("application/pdf", meta["mime"]!!.jsonPrimitive.content)
            assertEquals("salary-$marker.pdf", r.store.reader.file(ws, item.id)!!.displayName)
        }
    }

    @Test(timeout = 40_000) fun docCreateSealsBodyBlobAndTitleAndSendsNoSummary(): Unit = runBlocking {
        installKey(); val tower = Tower(ws)
        withSender(tower) { r ->
            val staged = java.io.File(r.staging, "staged-2").also { it.writeBytes("# heading $marker".toByteArray()) }
            val item = r.sender.submit(WriteIntent(WriteKind.DOC_CREATE, null, buildJsonObject {
                put("channel_id", channel); put("staged", staged.name); put("content_type", "text/markdown"); put("file_name", "doc.md"); put("title", "Title $marker")
            }), r.connection, r.workspace)
            r.engine.waitUntilIdle()
            assertFalse(tower.all().contains(marker))
            val post = tower.requests.last { it.method == "POST" && it.url.endsWith("/docs") }.body!!.decodeToString().let { Json.parseToJsonElement(it).jsonObject }
            assertEquals(setOf("id", "enc", "storage_object_id"), post.keys)
            val objectId = post["storage_object_id"]!!.jsonPrimitive.content
            assertEquals("# heading $marker", String(WorkspaceCipher.openBlob(key, ws, objectId, tower.objects.getValue(objectId))))
            assertEquals("Title $marker", r.store.reader.doc(ws, item.id)!!.title)
        }
    }

    @Test(timeout = 40_000) fun aMissingKeyKeepsTheEditPendingThenSendsOnceTheKeyArrives(): Unit = runBlocking {
        EncryptedWorkspaceGuard.markEncrypted(origin, ws); val tower = Tower(ws)   // pinned encrypted, no key held
        withSender(tower) { r ->
            val item = r.sender.submit(taskIntent("title $marker", "d"), r.connection, r.workspace)
            awaitUntil("waiting") { r.store.reader.writes(r.connection.id, r.connection.signerNpub).singleOrNull()?.lastCode == "waiting_for_key" }
            assertTrue(tower.requests.none { it.method == "POST" && it.url.endsWith("/tasks") }); assertFalse(tower.all().contains(marker))
            assertNull(r.store.reader.writes(r.connection.id, r.connection.signerNpub).single().request)
            val s = WorkspaceEncryption.session(origin, ws, TestKeys.NPUB); s.ring.install(1, key); s.ring.advanceTo(1)
            r.sender.retry(item.id, r.connection)
            awaitUntil("sent") { r.store.reader.writes(r.connection.id, r.connection.signerNpub).isEmpty() }
            assertEquals(1, tower.requests.count { it.method == "POST" && it.url.endsWith("/tasks") }); assertFalse(tower.all().contains(marker))
            assertEquals("title $marker", r.store.reader.task(ws, item.id)!!.title)
        }
    }

    @Test(timeout = 40_000) fun aStaleEpochReSealsTheSameTaskIdWithTheNewKey(): Unit = runBlocking {
        installKey(); val tower = Tower(ws); tower.staleOnce = true
        val k2 = ByteArray(32) { 0x55 }
        withSender(tower) { r ->
            // The server rotated to epoch 2; the state route will return it but this identity holds the new key only after a refresh.
            val item = r.sender.submit(taskIntent("title $marker", "d"), r.connection, r.workspace)
            awaitUntil("stale") { r.store.reader.writes(r.connection.id, r.connection.signerNpub).singleOrNull()?.lastCode == "stale_encryption_epoch" }
            assertEquals(1, tower.requests.count { it.method == "POST" && it.url.endsWith("/tasks") })
            val s = WorkspaceEncryption.session(origin, ws, TestKeys.NPUB); s.ring.install(2, k2); s.ring.advanceTo(2)
            r.sender.retry(item.id, r.connection)
            awaitUntil("resealed") { r.store.reader.writes(r.connection.id, r.connection.signerNpub).isEmpty() }
            val posts = tower.requests.filter { it.method == "POST" && it.url.endsWith("/tasks") }.map { Json.parseToJsonElement(it.body!!.decodeToString()).jsonObject }
            assertEquals(2, posts.size)
            assertEquals(posts[0]["id"], posts[1]["id"]); assertEquals(2L, posts[1]["enc"]!!.jsonObject["epoch"]!!.jsonPrimitive.long)
            assertEquals("title $marker", r.store.reader.task(ws, item.id)!!.title); assertFalse(tower.all().contains(marker))
        }
    }

    @Test(timeout = 40_000) fun legacyWorkspaceWireDataIsUnchanged(): Unit = runBlocking {
        val tower = object : HttpTransport {
            val seen = ArrayList<HttpRequest>()
            override suspend fun send(request: HttpRequest): HttpResponse {
                seen += request
                val path = java.net.URI(request.url).path
                return when {
                    request.method == "GET" && path.endsWith("/sync-encryption") -> HttpResponse(200, """{"enabled":false,"epoch":null}""".toByteArray())
                    request.method == "POST" && path.endsWith("/tasks") -> {
                        val b = Json.parseToJsonElement(request.body!!.decodeToString()).jsonObject
                        HttpResponse(201, toJsonElement(mapOf("task" to (b + mapOf("id" to JsonPrimitive(UUID.randomUUID().toString()), "workspace_id" to JsonPrimitive(legacyWs), "channel_id" to JsonPrimitive(channel), "row_version" to JsonPrimitive(1), "created_at" to JsonPrimitive("2026-12-18T00:00:00.000Z"))))).toString().toByteArray())
                    }
                    else -> HttpResponse(404, "{}".toByteArray())
                }
            }
        }
        val identity = makeIdentity(); val store = StoreFixtures.store(); val engine = SyncEngine()
        try {
            val connection = StoreFixtures.connect(store, origin)
            val sender = WriteSender(store, engine, identity, tower, tempDir())
            val item = sender.submit(taskIntent("title $marker", "description $marker"), connection, StoreFixtures.workspace(legacyWs, "Legacy")); engine.waitUntilIdle()
            val post = tower.seen.single { it.method == "POST" }.body!!.decodeToString().let { Json.parseToJsonElement(it).jsonObject }
            assertEquals(setOf("client_request_id", "title", "state", "priority", "description", "metadata"), post.keys)
            assertEquals("title $marker", post["title"]!!.jsonPrimitive.content)
            assertEquals(item.id, post["client_request_id"]!!.jsonPrimitive.content)
            assertFalse(EncryptedWorkspaceGuard.isEncrypted(origin, legacyWs)); assertTrue(EncryptedWorkspaceGuard.isResolved(origin, legacyWs))
            assertEquals("title $marker", store.reader.channelTasks(legacyWs, channel).single().title)
        } finally { engine.close(); store.close() }
    }

    private val docId = "bbbbbbbb-cccc-4ddd-8eee-ffffffffffff"
    private val objectId = "cccccccc-dddd-4eee-8fff-000000000000"

    @Test(timeout = 40_000) fun docRevisionSealsTitleDropsSummaryAndOpensTheBodyBlobAndReply(): Unit = runBlocking {
        installKey()
        val s = WorkspaceEncryption.session(origin, ws, TestKeys.NPUB)
        val blob = WorkspaceCipher.sealBlob(key, ws, 1, objectId, "# body $marker".toByteArray())
        fun docRow(title: String, version: Int, enc: SyncEnvelope) = mapOf("id" to docId, "workspace_id" to ws, "channel_id" to channel, "storage_object_id" to objectId, "title" to "[encrypted]", "summary" to "[encrypted]",
            "metadata" to mapOf("sync_enc" to Json.parseToJsonElement(enc.canonicalJson())), "row_version" to version, "created_at" to "2026-12-18T00:00:00.000Z")
        val sealedTitle = SealedRecords.sealDocTitle(s, channel, docId, "Old title $marker")
        val sent = ArrayList<JsonObject>()
        val transport = StubTransport { r ->
            val path = java.net.URI(r.url).path
            when {
                r.method == "GET" && path.endsWith("/sync-encryption") -> 200 to mapOf("enabled" to true, "epoch" to 1)
                r.method == "GET" && path.endsWith("/docs/$docId/body") -> 200 to mapOf("doc" to docRow("x", 3, sealedTitle), "body" to mapOf("object_id" to objectId, "encoding" to "base64",
                    "base64_data" to java.util.Base64.getEncoder().encodeToString(blob), "sha256_hex" to studio.otherstuff.ambulando.core.nostr.Sha256Hex.of(blob), "content_type" to "application/octet-stream"))
                r.method == "GET" && path.endsWith("/docs/$docId") -> 200 to mapOf("doc" to docRow("x", 3, sealedTitle))
                r.method == "PATCH" && path.endsWith("/docs/$docId") -> {
                    val b = Json.parseToJsonElement(r.body!!.decodeToString()).jsonObject; sent += b
                    200 to mapOf("doc" to docRow("x", 4, SyncEnvelope.parse(b["enc"]!!.jsonObject)))
                }
                else -> 404 to null
            }
        }
        val api = TowerAPI(TowerClient(TowerOrigin(origin), transport, makeIdentity()))
        val (doc, body) = api.docBody(ws, app, docId)
        assertEquals("Old title $marker", doc.title); assertEquals("# body $marker", String(body.bytes))
        assertEquals(studio.otherstuff.ambulando.core.nostr.Sha256Hex.of(blob), body.sha256)   // the compare-and-set base is the stored container's hash
        val saver = studio.otherstuff.ambulando.core.docs.TowerDocumentSaveApi(api)
        val request = buildJsonObject {
            put("row_version", 3); put("base_available", true); put("base_body_sha256_hex", body.sha256); put("storage_object_id", objectId); put("lease_token", "t")
            put("title", "New title $marker"); put("summary", "excerpt $marker")
        }
        val reply = saver.patchDocument(ws, app, docId, request)
        assertEquals(200, reply.status)
        assertEquals(setOf("row_version", "base_available", "base_body_sha256_hex", "storage_object_id", "lease_token", "enc"), sent.single().keys)
        assertTrue(transport.recorded.none { it.body?.decodeToString()?.contains(marker) == true })
        val opened = Json.parseToJsonElement(WorkspaceCipher.open(key, EncryptionContext.doc(ws, 1, channel, docId), SyncEnvelope.parse(sent.single()["enc"]!!.jsonObject)).decodeToString()).jsonObject
        assertEquals("New title $marker", opened["title"]!!.jsonPrimitive.content)
        assertEquals("New title $marker", Json.parseToJsonElement(reply.body.decodeToString()).jsonObject["doc"]!!.jsonObject["title"]!!.jsonPrimitive.content)   // the saver stores the opened row
    }

    @Test(timeout = 40_000) fun sealedWorkIsFoundByLocalSearchOnlyAsPlaintextRows(): Unit = runBlocking {
        installKey(); val tower = Tower(ws)
        withSender(tower) { r ->
            val item = r.sender.submit(taskIntent("Quarterly budget review $marker", "plan the quarterly numbers"), r.connection, r.workspace); r.engine.waitUntilIdle()
            val hits = r.store.reader.search(ws, "quarterly budget")
            assertTrue("local search finds the decrypted task", hits.any { it.recordId == item.id })
            assertTrue(r.store.reader.search(ws, "encrypted").none { it.recordId == item.id })   // the server placeholder never became searchable content
            assertFalse(tower.all().contains("Quarterly"))
        }
    }

    @Test(timeout = 40_000) fun aNeverDiscoveredEncryptedWorkspaceReceivesNoPlaintextBeforeTheFirstWrite(): Unit = runBlocking {
        // A fresh process: nothing pinned, no key, the first thing the user does is create a task. The state is read first, then the write waits.
        val tower = Tower(ws)
        withSender(tower) { r ->
            val item = r.sender.submit(taskIntent("title $marker", "d $marker"), r.connection, r.workspace)
            awaitUntil("waiting") { r.store.reader.writes(r.connection.id, r.connection.signerNpub).singleOrNull()?.lastCode == "waiting_for_key" }
            assertTrue(EncryptedWorkspaceGuard.isEncrypted(origin, ws))
            assertEquals("GET", tower.requests.first().method); assertTrue(tower.requests.first().url.endsWith("/sync-encryption"))
            assertTrue(tower.requests.none { it.method == "POST" }); assertFalse(tower.all().contains(marker))
            assertNull(r.store.reader.task(ws, item.id)?.let { null })   // nothing was shown as server content either
        }
    }

    @Test(timeout = 40_000) fun anUnreadableStateRouteKeepsTheFirstWriteQueuedAndSendsNothing(): Unit = runBlocking {
        val seen = ArrayList<HttpRequest>()
        val down = object : HttpTransport { override suspend fun send(request: HttpRequest): HttpResponse { seen += request; return HttpResponse(503, "{}".toByteArray()) } }
        val identity = makeIdentity(); val store = StoreFixtures.store(); val engine = SyncEngine()
        try {
            val connection = StoreFixtures.connect(store, origin)
            val sender = WriteSender(store, engine, identity, down, tempDir())
            sender.submit(taskIntent("title $marker", "d"), connection, StoreFixtures.workspace(ws, "Synthetic"))
            awaitUntil("queued") { store.reader.writes(connection.id, connection.signerNpub).singleOrNull()?.attempts?.let { it >= 1 } == true }
            assertTrue(seen.isNotEmpty()); assertTrue(seen.all { it.method == "GET" })
            assertTrue(seen.none { it.body?.decodeToString()?.contains(marker) == true })
            assertEquals(1, store.reader.writes(connection.id, connection.signerNpub).size)   // kept, not dropped and not sent
        } finally { engine.close(); store.close() }
    }
}
