package studio.otherstuff.ambulando.core.e1

import java.net.URI
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.docs.DocumentBody
import studio.otherstuff.ambulando.core.nostr.NostrEvent
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

private val wireJson = Json { ignoreUnknownKeys = true }

/**
 * Transparent E1 transport adapter for an encrypted workspace's ordinary `WorkspaceRuntime`.
 *
 * - **Egress**: every outgoing request passes [E1RequestGate] BEFORE touching [base]; unsupported writes and plaintext
 *   leaks fail closed immediately.
 * - **Ingress**: every `2xx` response for messages, tasks, docs, and doc bodies is cryptographically verified and
 *   decrypted in the background BEFORE returning to `TowerClient` / `WorkspaceSync` / ordinary SQLite ingestion.
 *   Document list/detail responses also fetch and decrypt S3 `doc-body` containers so titles and bodies enter SQLite
 *   verified and decrypted. Unsigned or unverifiable rows are quarantined (never falling back to server placeholders).
 */
class E1WorkspaceTransport(
    private val base: HttpTransport,
    val boundary: WorkspaceBoundary,
    val session: E1WorkspaceSession,
    private val store: LocalStore,
) : HttpTransport {
    init { store.writer.encryptedWorkspace = boundary.workspaceId }

    val gate = E1RequestGate(boundary, session.actorHex)
    private val origin = TowerOrigin(boundary.origin)
    private val rawClient = TowerClient(origin, base, session.identity)
    private val prefix = "/api/v4/flightdeck-pg/workspaces/${boundary.workspaceId}"

    override suspend fun send(request: HttpRequest): HttpResponse {
        gate.checkOutgoing(request)
        val uri = URI(request.url)
        val path = uri.rawPath.orEmpty()
        val method = request.method.uppercase()

        // Short-circuit unqualified / unsupported read families BEFORE network using each route's exact typed empty schema,
        // preventing untrusted host plaintext ingestion AND preventing malformed-response / 403 hot-retry loops in SyncEngine.
        if (method == "GET" && path.startsWith("$prefix/")) {
            val subRead = path.removePrefix(prefix)
            when {
                subRead.startsWith("/files/") && subRead.endsWith("/object") ->
                    return HttpResponse(403, """{"code":"e1_unsupported","error":"Files are not supported in encrypted workspaces"}""".toByteArray())
                subRead == "/canvases" ->
                    return HttpResponse(200, """{"workspace_id":"${boundary.workspaceId}","complete":true,"canvases":[]}""".toByteArray())
                subRead.endsWith("/comments") ->
                    return HttpResponse(200, """{"comments":[]}""".toByteArray())
                CHANNEL_FILES.matches(subRead) ->
                    return HttpResponse(200, """{"files":[]}""".toByteArray())
                CHANNEL_FOLDERS.matches(subRead) ->
                    return HttpResponse(200, """{"folders":[]}""".toByteArray())
                subRead == "/reactions" ->
                    return HttpResponse(200, """{"reactions":[]}""".toByteArray())
                subRead == "/personal-wapps" ->
                    return HttpResponse(200, """{"personal_wapps":[]}""".toByteArray())
                subRead == "/workspace-agents" ->
                    return HttpResponse(200, """{"workspace_agents":[]}""".toByteArray())
                subRead == "/agent-activities" ->
                    return HttpResponse(200, """{"agent_activities":[]}""".toByteArray())
                CONTEXT_COMPONENTS.matches(subRead) ->
                    return HttpResponse(200, """{"components":[]}""".toByteArray())
                CONTEXT_REFERENCES.matches(subRead) ->
                    return HttpResponse(200, """{"references":[]}""".toByteArray())
                subRead == "/record-sync/priority" && uri.rawQuery.orEmpty().contains("family=personal_pin") ->
                    return HttpResponse(200, """{"protocol_version":1,"changes":[],"has_more":false}""".toByteArray())
                subRead.startsWith("/me/preferences/") ->
                    return HttpResponse(200, """{"identity":{"workspace_id":"${boundary.workspaceId}"},"preference":null}""".toByteArray())
            }
        }

        val response = base.send(request)
        if (response.status !in 200..299) return response

        if (method == "POST" && path == "$prefix/storage/prepare") {
            gate.notePreparedStorage(request.body, response.body)
            return response
        }

        if (!path.startsWith("$prefix/")) return response
        val sub = path.removePrefix(prefix)

        // Ensure held keys are loaded from local vault before projecting any content.
        if (!session.hasKeys) {
            runCatching { session.load() }.onFailure { if (it is CancellationException) throw it }
        }

        session.requireUnlocked()
        val parsed = parseJsonObjectOrNull(response.body) ?: return response

        // A relationship page feeds the same task store as list and live reads.
        if (method == "GET" && TASK_RELATIONSHIPS.matches(sub)) {
            val page = parsed.toMutableMap()
            parsed.obj("task")?.let { page["task"] = projectTask(it, null) }
            parsed["tasks"]?.jsonArray?.let { rows ->
                page["tasks"] = JsonArray(rows.map { projectTask(it.jsonObject, null) })
            }
            return HttpResponse(response.status, JsonObject(page).toString().toByteArray(), response.headers)
        }

        // Messages: GET /channels/:c/messages, GET /messages/:m, POST /channels/:c/messages
        CHANNEL_MESSAGES.matchEntire(sub)?.let { m ->
            val channelId = m.groupValues[1].lowercase()
            if (method == "GET" && parsed["messages"] is JsonArray) {
                val rows = parsed.getValue("messages").jsonArray.map { projectMessage(it.jsonObject, channelId) }
                val rewritten = JsonObject(parsed + ("messages" to JsonArray(rows)))
                return HttpResponse(response.status, rewritten.toString().toByteArray(), response.headers)
            }
            if (method == "POST") {
                val map = parsed.toMutableMap()
                parsed.obj("message")?.let { msg ->
                    val decrypted = projectMessage(msg, channelId)
                    map["message"] = decrypted
                    parsed.obj("thread")?.let { th -> map["thread"] = sanitizeThread(th, decrypted) }
                }
                return HttpResponse(response.status, JsonObject(map).toString().toByteArray(), response.headers)
            }
        }
        MESSAGE_SINGLE.matchEntire(sub)?.let {
            if (method == "GET" && parsed.obj("message") != null) {
                val msg = projectMessage(parsed.obj("message")!!, null)
                val rewritten = JsonObject(parsed + ("message" to msg))
                return HttpResponse(response.status, rewritten.toString().toByteArray(), response.headers)
            }
        }

        // Threads: GET /channels/:c/threads, GET /threads/:t
        if (method == "GET" && CHANNEL_THREADS.matches(sub) && parsed["threads"] is JsonArray) {
            val rows = parsed.getValue("threads").jsonArray.map { sanitizeThread(it.jsonObject, null) }
            val rewritten = JsonObject(parsed + ("threads" to JsonArray(rows)))
            return HttpResponse(response.status, rewritten.toString().toByteArray(), response.headers)
        }
        if (method == "GET" && THREAD_SINGLE.matches(sub) && parsed.obj("thread") != null) {
            val th = sanitizeThread(parsed.obj("thread")!!, null)
            val rewritten = JsonObject(parsed + ("thread" to th))
            return HttpResponse(response.status, rewritten.toString().toByteArray(), response.headers)
        }

        // Tasks: GET /channels/:c/tasks, GET /tasks/:t, POST /channels/:c/tasks, PATCH /tasks/:t
        CHANNEL_TASKS.matchEntire(sub)?.let { m ->
            val channelId = m.groupValues[1].lowercase()
            if (method == "GET" && parsed["tasks"] is JsonArray) {
                val rows = parsed.getValue("tasks").jsonArray.map { projectTask(it.jsonObject, channelId) }
                val rewritten = JsonObject(parsed + ("tasks" to JsonArray(rows)))
                return HttpResponse(response.status, rewritten.toString().toByteArray(), response.headers)
            }
            if (method == "POST" && parsed.obj("task") != null) {
                val task = projectTask(parsed.obj("task")!!, channelId)
                val rewritten = JsonObject(parsed + ("task" to task))
                return HttpResponse(response.status, rewritten.toString().toByteArray(), response.headers)
            }
        }
        TASK_SINGLE.matchEntire(sub)?.let {
            if ((method == "GET" || method == "PATCH") && parsed.obj("task") != null) {
                val task = projectTask(parsed.obj("task")!!, null)
                val rewritten = JsonObject(parsed + ("task" to task))
                return HttpResponse(response.status, rewritten.toString().toByteArray(), response.headers)
            }
        }

        // Docs: GET /channels/:c/docs, POST /channels/:c/docs, GET /docs/:d, PATCH /docs/:d, GET /docs/:d/body
        CHANNEL_DOCS.matchEntire(sub)?.let { m ->
            val channelId = m.groupValues[1].lowercase()
            if (method == "GET" && parsed["docs"] is JsonArray) {
                val rows = parsed.getValue("docs").jsonArray.map { projectDoc(it.jsonObject, channelId, ciphertext = null, persistBody = true).first }
                val rewritten = JsonObject(parsed + ("docs" to JsonArray(rows)))
                return HttpResponse(response.status, rewritten.toString().toByteArray(), response.headers)
            }
            if (method == "POST" && parsed.obj("doc") != null) {
                val (doc, _) = projectDoc(parsed.obj("doc")!!, channelId, ciphertext = null, persistBody = true)
                val rewritten = JsonObject(parsed + ("doc" to doc))
                return HttpResponse(response.status, rewritten.toString().toByteArray(), response.headers)
            }
        }
        DOC_BODY.matchEntire(sub)?.let {
            if (method == "GET" && parsed.obj("doc") != null) {
                val docRow = parsed.obj("doc")!!
                val bodyBlock = parsed.obj("body")
                val inlineCipher = bodyBlock?.string("base64_data")?.let { b64 ->
                    runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
                }
                val (doc, plainBody) = projectDoc(docRow, null, ciphertext = inlineCipher, persistBody = false)
                if (plainBody == null) {
                    throw E1WriteRefused("This encrypted document could not be verified or decrypted on this device.", "doc body decrypt failed")
                }
                val storageId = doc.string("storage_object_id") ?: bodyBlock?.string("object_id")
                    ?: throw E1WriteRefused("Missing storage identity for encrypted document.")
                val plainSha = Sha256Hex.of(plainBody)
                val rewrittenBody = buildJsonObject {
                    put("object_id", storageId)
                    put("encoding", "base64")
                    put("base64_data", Base64.getEncoder().encodeToString(plainBody))
                    put("sha256_hex", plainSha)
                    put("content_type", "application/vnd.wingman.document+json")
                }
                val rewritten = JsonObject(parsed + ("doc" to doc) + ("body" to rewrittenBody))
                return HttpResponse(response.status, rewritten.toString().toByteArray(), response.headers)
            }
        }
        DOC_SINGLE.matchEntire(sub)?.let {
            if ((method == "GET" || method == "PATCH") && parsed.obj("doc") != null) {
                val (doc, _) = projectDoc(parsed.obj("doc")!!, null, ciphertext = null, persistBody = true)
                val rewritten = JsonObject(parsed + ("doc" to doc))
                return HttpResponse(response.status, rewritten.toString().toByteArray(), response.headers)
            }
        }

        return response
    }

    private suspend fun keysForEpoch(epoch: Long): E1JoinedKeys {
        session.readEpoch(epoch)?.let { return it }
        // Unknown epoch: catch up governance once (serialized under governanceLock) and recheck.
        runCatching { session.catchUp() }.onFailure { if (it is CancellationException) throw it }
        // Interrupt the page so its cursor cannot advance past unread content. Never
        // write a temporary notice over an acknowledged row or replay cached data.
        return session.readEpoch(epoch)
            ?: throw java.io.IOException("Workspace keys are not available yet")
    }

    private suspend fun resolveScopeId(row: JsonObject, channelId: String): String? {
        row.string("scope_id")?.lowercase()?.takeIf { uuid4.matches(it) }?.let { return it }
        return store.reader.channel(boundary.workspaceId, channelId)?.scopeId
    }

    private suspend fun projectMessage(row: JsonObject, expectedChannelId: String?): JsonObject {
        if (row.string("record_state") == "deleted") {
            return keepStructural(row, MESSAGE_STRUCTURAL) + ("body" to JsonPrimitive(""))
        }
        val recordId = row.string("id")?.lowercase()
        val workspaceId = row.string("workspace_id")?.lowercase()
        val channelId = row.string("channel_id")?.lowercase()
        val e1 = row.obj("metadata")?.obj("e1")
        if (recordId == null || workspaceId != boundary.workspaceId || channelId == null ||
            (expectedChannelId != null && channelId != expectedChannelId) || e1 == null) {
            return quarantineMessage(row, "verify_failed", NOTICE_UNVERIFIED_MESSAGE)
        }
        val mEvent = runCatching { wireJson.decodeFromJsonElement<NostrEvent>(e1.getValue("m_event")) }.getOrNull()
            ?: return quarantineMessage(row, "verify_failed", NOTICE_UNVERIFIED_MESSAGE)
        val manifest = runCatching { E1Revision.verifyManifest(mEvent) }.getOrNull()
            ?: return quarantineMessage(row, "verify_failed", NOTICE_UNVERIFIED_MESSAGE)
        val claimed = listOf("sender_npub", "created_by_actor_npub", "created_by_npub", "creator_npub", "actor_npub")
            .mapNotNull { row.string(it)?.takeIf { s -> s.isNotBlank() } }.firstOrNull()
        if (claimed != null && NostrKeys.publicKeyHex(claimed) != mEvent.pubkey) {
            return quarantineMessage(row, "verify_failed", NOTICE_UNVERIFIED_MESSAGE)
        }
        val scopeId = resolveScopeId(row, channelId)
            ?: return quarantineMessage(row, "verify_failed", NOTICE_UNVERIFIED_MESSAGE)
        val thread = (row.string("owning_thread_id")?.takeIf { it.isNotBlank() }
            ?: row.string("thread_id")).orEmpty().lowercase()
        // Effective history can omit the root hint. Only the signed owning thread
        // may supply it, never the effective transcript in which it was viewed.
        val source = row.string("thread_source_message_id")?.lowercase()?.takeIf { it.isNotBlank() }
        val mode = when {
            thread.isEmpty() -> "none"
            source == recordId || (source == null && manifest.threadMode == "root") -> "root"
            else -> "reply"
        }
        val revision = e1.string("revision_write_uuid")?.takeIf { it.isNotBlank() } ?: manifest.revisionUuid
        val digest = e1.string("content_digest")?.takeIf { it.isNotBlank() } ?: manifest.contentDigest
        if (digest != manifest.contentDigest) return quarantineMessage(row, "verify_failed", NOTICE_UNVERIFIED_MESSAGE)
        val b64 = e1.string("container_b64url") ?: return quarantineMessage(row, "verify_failed", NOTICE_UNVERIFIED_MESSAGE)
        val container = runCatching {
            Base64.getUrlDecoder().decode(b64).also { require(Base64.getUrlEncoder().withoutPadding().encodeToString(it) == b64) }
        }.getOrNull() ?: return quarantineMessage(row, "verify_failed", NOTICE_UNVERIFIED_MESSAGE)
        val keys = keysForEpoch(manifest.epoch)
        val plain = try {
            E1Revision(
                boundary.workspaceId, "message", recordId, revision, mEvent.pubkey,
                channelId, scopeId, thread, mode, manifest.previousRevision, manifest.baseRowVersion,
            ).open(keys, mEvent, container)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return quarantineMessage(row, "verify_failed", NOTICE_UNVERIFIED_MESSAGE)
        } finally {
            keys.close()
        }
        val payload = try {
            E1PayloadCodec.decodeMessage(plain)
        } catch (_: Exception) {
            return quarantineMessage(row, "unsupported", NOTICE_UNSUPPORTED_MESSAGE)
        } finally {
            plain.fill(0)
        }
        val authorNpub = NostrKeys.npub(mEvent.pubkey)
            ?: return quarantineMessage(row, "verify_failed", NOTICE_UNVERIFIED_MESSAGE)
        val revMeta = buildJsonObject {
            put("state", "decrypted")
            put("m_event_id", mEvent.id)
            put("revision_write_uuid", revision)
            put("content_digest", manifest.contentDigest)
            put("epoch", manifest.epoch)
            put("author_pubkey", mEvent.pubkey)
            put("operation", manifest.operation)
            if (payload.threadTitle.isNotBlank()) put("thread_title", payload.threadTitle)
        }
        val metadata = JsonObject(
            E1PayloadCodec.stripLocalE1Keys(payload.metadata) +
                ("mentions" to JsonArray(payload.mentions)) +
                ("e1_rev" to revMeta)
        )
        val canonical = keepStructural(row, MESSAGE_STRUCTURAL).toMutableMap()
        canonical["scope_id"] = JsonPrimitive(scopeId)
        if (mode == "root") canonical["thread_source_message_id"] = JsonPrimitive(recordId)
        return JsonObject(canonical) + mapOf(
            "body" to JsonPrimitive(payload.body),
            "sender_npub" to JsonPrimitive(authorNpub),
            "metadata" to metadata,
        )
    }

    private suspend fun sanitizeThread(row: JsonObject, rootMessage: JsonObject?): JsonObject {
        val structural = keepStructural(row, THREAD_STRUCTURAL).toMutableMap()
        val sourceId = row.string("source_message_id")?.lowercase()
        if (sourceId != null && row.string("workspace_id")?.lowercase() == boundary.workspaceId &&
            row.string("record_state") != "deleted") {
            val root = rootMessage?.let { MessageRecord.parse(it) } ?: store.reader.message(boundary.workspaceId, sourceId)
            if (root != null && root.id == sourceId && root.workspaceId == boundary.workspaceId &&
                root.channelId == row.string("channel_id")?.lowercase() && root.threadId == row.string("id")?.lowercase() &&
                !store.reader.isChannelAccessRemoved(boundary.workspaceId, root.channelId)) {
                root.verifiedRootTitle()?.let { structural["title"] = JsonPrimitive(it) }
            }
        }
        structural["metadata"] = buildJsonObject { put("e1_sanitized", true) }
        return JsonObject(structural)
    }

    private suspend fun projectTask(row: JsonObject, expectedChannelId: String?): JsonObject {
        if (row.string("record_state") == "deleted") {
            return keepStructural(row, TASK_STRUCTURAL) + ("title" to JsonPrimitive(""))
        }
        val recordId = row.string("id")?.lowercase()
        val workspaceId = row.string("workspace_id")?.lowercase()
        val channelId = row.string("channel_id")?.lowercase()
        val e1 = row.obj("metadata")?.obj("e1")
        if (recordId == null || workspaceId != boundary.workspaceId || channelId == null ||
            (expectedChannelId != null && channelId != expectedChannelId) || e1 == null) {
            return quarantineTask(row, "verify_failed", NOTICE_UNVERIFIED_TASK)
        }
        val mEvent = runCatching { wireJson.decodeFromJsonElement<NostrEvent>(e1.getValue("m_event")) }.getOrNull()
            ?: return quarantineTask(row, "verify_failed", NOTICE_UNVERIFIED_TASK)
        val manifest = runCatching { E1Revision.verifyManifest(mEvent) }.getOrNull()
            ?: return quarantineTask(row, "verify_failed", NOTICE_UNVERIFIED_TASK)
        if (manifest.operation == "create") {
            val claimed = listOf("created_by_actor_npub", "created_by_npub", "creator_npub", "sender_npub", "actor_npub")
                .mapNotNull { row.string(it)?.takeIf { s -> s.isNotBlank() } }.firstOrNull()
            if (claimed != null && NostrKeys.publicKeyHex(claimed) != mEvent.pubkey) {
                return quarantineTask(row, "verify_failed", NOTICE_UNVERIFIED_TASK)
            }
        }
        val scopeId = resolveScopeId(row, channelId)
            ?: return quarantineTask(row, "verify_failed", NOTICE_UNVERIFIED_TASK)
        val revision = e1.string("revision_write_uuid")?.takeIf { it.isNotBlank() } ?: manifest.revisionUuid
        val digest = e1.string("content_digest")?.takeIf { it.isNotBlank() } ?: manifest.contentDigest
        if (digest != manifest.contentDigest) return quarantineTask(row, "verify_failed", NOTICE_UNVERIFIED_TASK)
        val b64 = e1.string("container_b64url") ?: return quarantineTask(row, "verify_failed", NOTICE_UNVERIFIED_TASK)
        val container = runCatching {
            Base64.getUrlDecoder().decode(b64).also { require(Base64.getUrlEncoder().withoutPadding().encodeToString(it) == b64) }
        }.getOrNull() ?: return quarantineTask(row, "verify_failed", NOTICE_UNVERIFIED_TASK)
        val keys = keysForEpoch(manifest.epoch)
        val plain = try {
            E1Revision(
                boundary.workspaceId, "task", recordId, revision, mEvent.pubkey,
                channelId, scopeId, "", "none", manifest.previousRevision, manifest.baseRowVersion,
            ).open(keys, mEvent, container)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return quarantineTask(row, "verify_failed", NOTICE_UNVERIFIED_TASK)
        } finally {
            keys.close()
        }
        val payload = try {
            E1PayloadCodec.decodeTask(plain)
        } catch (_: Exception) {
            return quarantineTask(row, "unsupported", NOTICE_UNSUPPORTED_TASK)
        } finally {
            plain.fill(0)
        }
        val authorNpub = NostrKeys.npub(mEvent.pubkey)
            ?: return quarantineTask(row, "verify_failed", NOTICE_UNVERIFIED_TASK)
        val revMeta = buildJsonObject {
            put("state", "decrypted")
            put("m_event_id", mEvent.id)
            put("revision_write_uuid", revision)
            put("content_digest", manifest.contentDigest)
            put("epoch", manifest.epoch)
            put("author_pubkey", mEvent.pubkey)
            put("operation", manifest.operation)
        }
        val metadata = JsonObject(
            E1PayloadCodec.stripLocalE1Keys(payload.metadata) +
                ("mentions" to JsonArray(payload.mentions)) +
                ("e1_rev" to revMeta)
        )
        val extras = linkedMapOf<String, JsonElement>(
            "scope_id" to JsonPrimitive(scopeId),
            "title" to JsonPrimitive(payload.title.ifBlank { "Untitled task" }),
            "description" to JsonPrimitive(payload.description),
            "priority" to JsonPrimitive(payload.priority.ifBlank { "sand" }),
            "metadata" to metadata,
        )
        if (manifest.operation == "create") extras["created_by_actor_npub"] = JsonPrimitive(authorNpub)
        return keepStructural(row, TASK_STRUCTURAL) + extras
    }

    private suspend fun projectDoc(
        row: JsonObject,
        expectedChannelId: String?,
        ciphertext: ByteArray?,
        persistBody: Boolean,
    ): Pair<JsonObject, ByteArray?> {
        if (row.string("record_state") == "deleted") {
            return (keepStructural(row, DOC_STRUCTURAL) + ("title" to JsonPrimitive(""))) to null
        }
        val recordId = row.string("id")?.lowercase()
        val workspaceId = row.string("workspace_id")?.lowercase()
        val channelId = row.string("channel_id")?.lowercase()
        val e1 = row.obj("metadata")?.obj("e1")
        if (recordId == null || workspaceId != boundary.workspaceId || channelId == null ||
            (expectedChannelId != null && channelId != expectedChannelId) || e1 == null) {
            return quarantineDoc(row, "verify_failed", NOTICE_UNVERIFIED_DOC) to null
        }
        val mEvent = runCatching { wireJson.decodeFromJsonElement<NostrEvent>(e1.getValue("m_event")) }.getOrNull()
            ?: return quarantineDoc(row, "verify_failed", NOTICE_UNVERIFIED_DOC) to null
        val manifest = runCatching { E1Revision.verifyManifest(mEvent) }.getOrNull()
            ?: return quarantineDoc(row, "verify_failed", NOTICE_UNVERIFIED_DOC) to null
        if (manifest.operation == "create") {
            val claimed = listOf("created_by_actor_npub", "created_by_npub", "creator_npub", "sender_npub", "actor_npub")
                .mapNotNull { row.string(it)?.takeIf { s -> s.isNotBlank() } }.firstOrNull()
            if (claimed != null && NostrKeys.publicKeyHex(claimed) != mEvent.pubkey) {
                return quarantineDoc(row, "verify_failed", NOTICE_UNVERIFIED_DOC) to null
            }
        }
        val scopeId = resolveScopeId(row, channelId)
            ?: return quarantineDoc(row, "verify_failed", NOTICE_UNVERIFIED_DOC) to null
        val revision = e1.string("revision_write_uuid")?.takeIf { it.isNotBlank() } ?: manifest.revisionUuid
        val digest = e1.string("content_digest")?.takeIf { it.isNotBlank() } ?: manifest.contentDigest
        if (digest != manifest.contentDigest) return quarantineDoc(row, "verify_failed", NOTICE_UNVERIFIED_DOC) to null
        val storageObjectId = (e1.string("storage_object_id") ?: row.string("storage_object_id"))?.lowercase()
            ?.takeIf { uuid4.matches(it) }
            ?: return quarantineDoc(row, "verify_failed", NOTICE_UNVERIFIED_DOC) to null

        // Fast path: reuse verified decrypted doc + body already stored in ordinary SQLite for this exact immutable revision.
        if (ciphertext == null) {
            val cachedDoc = store.reader.doc(boundary.workspaceId, recordId)
            val cachedRev = cachedDoc?.raw?.obj("metadata")?.obj("e1_rev")
            val cachedBody = store.reader.docBody(boundary.workspaceId, recordId)
            if (cachedDoc != null && cachedBody != null && cachedRev != null &&
                !cachedDoc.accessRemoved && cachedDoc.channelId == channelId &&
                cachedDoc.raw.string("scope_id") == scopeId &&
                !store.reader.isChannelAccessRemoved(boundary.workspaceId, channelId) &&
                cachedRev.string("state") == "decrypted" &&
                cachedRev.string("m_event_id") == mEvent.id &&
                cachedRev.string("revision_write_uuid") == revision &&
                cachedRev.string("content_digest") == manifest.contentDigest &&
                cachedRev.string("storage_object_id") == storageObjectId &&
                cachedBody.storageObjectId == storageObjectId) {
                val reused = keepStructural(row, DOC_STRUCTURAL) + mapOf(
                    "scope_id" to JsonPrimitive(scopeId),
                    "storage_object_id" to JsonPrimitive(storageObjectId),
                    "title" to JsonPrimitive(cachedDoc.title),
                    "summary" to JsonPrimitive(cachedDoc.summary.orEmpty()),
                    "metadata" to (cachedDoc.raw.obj("metadata") ?: JsonObject(emptyMap())),
                )
                return reused to cachedBody.bytes
            }
        }

        val bytes = ciphertext ?: try {
            rawClient.request(path = "/api/v4/storage/$storageObjectId/content")
        } catch (e: CancellationException) {
            throw e
        } catch (failure: TowerError.Http) {
            if (failure.status !in setOf(401, 403, 404, 410)) throw failure
            return quarantineDoc(row, "unavailable", NOTICE_UNAVAILABLE_DOC) to null
        }

        val keys = keysForEpoch(manifest.epoch)
        val plain = try {
            E1Revision(
                boundary.workspaceId, "document", recordId, revision, mEvent.pubkey,
                channelId, scopeId, "", "none", manifest.previousRevision, manifest.baseRowVersion,
            ).open(keys, mEvent, bytes)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return quarantineDoc(row, "verify_failed", NOTICE_UNVERIFIED_DOC) to null
        } finally {
            keys.close()
        }

        val payload = try {
            E1PayloadCodec.decodeDocument(plain)
        } catch (_: Exception) {
            return quarantineDoc(row, "unsupported", NOTICE_UNSUPPORTED_DOC) to null
        } finally {
            plain.fill(0)
        }

        val bodyBytes = payload.body.toByteArray(Charsets.UTF_8)
        val parsedDocBody = runCatching { DocumentBody(bodyBytes, null) }.getOrNull()
            ?: return quarantineDoc(row, "unsupported", NOTICE_UNSUPPORTED_DOC) to null
        val markdown = parsedDocBody.markdown
        val plainSha = Sha256Hex.of(bodyBytes)
        val authorNpub = NostrKeys.npub(mEvent.pubkey)
            ?: return quarantineDoc(row, "verify_failed", NOTICE_UNVERIFIED_DOC) to null

        val revMeta = buildJsonObject {
            put("state", "decrypted")
            put("m_event_id", mEvent.id)
            put("revision_write_uuid", revision)
            put("content_digest", manifest.contentDigest)
            put("storage_object_id", storageObjectId)
            put("epoch", manifest.epoch)
            put("author_pubkey", mEvent.pubkey)
            put("operation", manifest.operation)
            put("plaintext_sha256", plainSha)
        }
        val metadata = JsonObject(
            E1PayloadCodec.stripLocalE1Keys(payload.metadata) +
                ("mentions" to JsonArray(payload.mentions)) +
                ("e1_rev" to revMeta)
        )
        val extras = linkedMapOf<String, JsonElement>(
            "scope_id" to JsonPrimitive(scopeId),
            "storage_object_id" to JsonPrimitive(storageObjectId),
            "title" to JsonPrimitive(payload.title.ifBlank { "Untitled document" }),
            "summary" to JsonPrimitive(markdown.take(500)),
            "metadata" to metadata,
        )
        if (manifest.operation == "create") extras["created_by_actor_npub"] = JsonPrimitive(authorNpub)
        val decryptedRow = keepStructural(row, DOC_STRUCTURAL) + extras

        // Save decrypted body into ordinary SQLite so offline opens and local search work immediately.
        if (persistBody) {
            runCatching {
                val docRecord = DocRecord.parse(decryptedRow)
                val bodyRecord = DocBodyRecord(
                    workspaceId = boundary.workspaceId,
                    docId = docRecord.id,
                    storageObjectId = storageObjectId,
                    sha256 = plainSha,
                    contentType = "application/vnd.wingman.document+json",
                    docRowVersion = docRecord.rowVersion,
                    bytes = bodyBytes,
                    fetchedAt = TowerTime.now(),
                )
                store.writer.saveDocBody(bodyRecord, docRecord, searchText = markdown)
            }.onFailure { if (it is CancellationException) throw it }
        }

        return decryptedRow to bodyBytes
    }

    private fun quarantineMessage(row: JsonObject, state: String, notice: String): JsonObject =
        keepStructural(row, MESSAGE_STRUCTURAL) + mapOf(
            "body" to JsonPrimitive(notice),
            "metadata" to buildJsonObject { put("e1_rev", buildJsonObject { put("state", state) }) },
        )

    private fun quarantineTask(row: JsonObject, state: String, notice: String): JsonObject =
        keepStructural(row, TASK_STRUCTURAL) + mapOf(
            "title" to JsonPrimitive(notice),
            "description" to JsonPrimitive(""),
            "metadata" to buildJsonObject { put("e1_rev", buildJsonObject { put("state", state) }) },
        )

    private fun quarantineDoc(row: JsonObject, state: String, notice: String): JsonObject =
        keepStructural(row, DOC_STRUCTURAL) + mapOf(
            "title" to JsonPrimitive(notice),
            "summary" to JsonPrimitive(""),
            "metadata" to buildJsonObject { put("e1_rev", buildJsonObject { put("state", state) }) },
        )

    private fun keepStructural(row: JsonObject, keys: Set<String>): JsonObject =
        JsonObject(row.filterKeys { it in keys })

    private operator fun JsonObject.plus(entry: Pair<String, JsonElement>): JsonObject =
        JsonObject(this.toMutableMap().apply { put(entry.first, entry.second) })

    private operator fun JsonObject.plus(entries: Map<String, JsonElement>): JsonObject =
        JsonObject(this.toMutableMap().apply { putAll(entries) })

    companion object {
        const val NOTICE_MISSING_KEY_MESSAGE = "Encrypted message unavailable on this device."
        const val NOTICE_UNVERIFIED_MESSAGE = "Could not verify this encrypted message."
        const val NOTICE_UNSUPPORTED_MESSAGE = "Unsupported encrypted message format."
        const val NOTICE_MISSING_KEY_TASK = "Encrypted task unavailable"
        const val NOTICE_UNVERIFIED_TASK = "Unverified encrypted task"
        const val NOTICE_UNSUPPORTED_TASK = "Unsupported encrypted task"
        const val NOTICE_MISSING_KEY_DOC = "Encrypted document unavailable"
        const val NOTICE_UNVERIFIED_DOC = "Unverified encrypted document"
        const val NOTICE_UNSUPPORTED_DOC = "Unsupported encrypted document"
        const val NOTICE_UNAVAILABLE_DOC = "Encrypted document unavailable offline"

        private val MESSAGE_STRUCTURAL = setOf(
            "id", "workspace_id", "channel_id", "scope_id", "thread_id", "owning_thread_id",
            "effective_thread_id", "thread_source_message_id", "client_request_id",
            "row_version", "created_at", "updated_at", "record_state",
        )
        private val THREAD_STRUCTURAL = setOf(
            "id", "workspace_id", "channel_id", "source_message_id",
            "row_version", "created_at", "updated_at", "record_state",
        )
        private val TASK_STRUCTURAL = setOf(
            "id", "workspace_id", "channel_id", "scope_id", "state",
            "row_version", "activity_version", "created_at", "updated_at", "record_state",
        )
        private val DOC_STRUCTURAL = setOf(
            "id", "workspace_id", "channel_id", "scope_id", "storage_object_id",
            "row_version", "activity_version", "created_at", "updated_at", "record_state", "archived_at",
        )

        private const val UUID = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
        private val CHANNEL_MESSAGES = Regex("^/channels/($UUID)/messages$")
        private val MESSAGE_SINGLE = Regex("^/messages/($UUID)$")
        private val CHANNEL_THREADS = Regex("^/channels/($UUID)/threads$")
        private val THREAD_SINGLE = Regex("^/threads/($UUID)$")
        private val CHANNEL_TASKS = Regex("^/channels/($UUID)/tasks$")
        private val TASK_RELATIONSHIPS = Regex("^/tasks/($UUID)/relationships$")
        private val TASK_SINGLE = Regex("^/tasks/($UUID)$")
        private val CHANNEL_DOCS = Regex("^/channels/($UUID)/docs$")
        private val DOC_SINGLE = Regex("^/docs/($UUID)$")
        private val DOC_BODY = Regex("^/docs/($UUID)/body$")
        private val CHANNEL_FILES = Regex("^/channels/($UUID)/files$")
        private val CHANNEL_FOLDERS = Regex("^/channels/($UUID)/file-folders$")
        private val CONTEXT_COMPONENTS = Regex("^/scopes/($UUID)/context/components$")
        private val CONTEXT_REFERENCES = Regex("^/scopes/($UUID)/context/components/($UUID)/references$")
    }
}
