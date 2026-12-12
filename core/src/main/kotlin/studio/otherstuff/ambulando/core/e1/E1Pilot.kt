package studio.otherstuff.ambulando.core.e1

import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import studio.otherstuff.ambulando.core.docs.DocumentBody
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*

private val io = Dispatchers.IO.limitedParallelism(2)
private val wire = Json { ignoreUnknownKeys = true }
private fun JsonObject.text(key: String) = get(key)?.jsonPrimitive?.contentOrNull.orEmpty()
private fun id() = UUID.randomUUID().toString()
private fun digest(bytes: ByteArray) = Hex.encode(MessageDigest.getInstance("SHA-256").digest(bytes))
private fun now() = System.currentTimeMillis() / 1000
private fun encode(data: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(data)

enum class PilotSection(internal val family: String, internal val route: String) {
    Chat("message", "messages"), Tasks("task", "tasks"), Documents("document", "docs")
}

class PilotItem internal constructor(
    val id: String, val title: String, val body: String, internal val revision: String,
    val version: String, internal val payload: JsonObject, internal val channel: String,
    val threadId: String?, val threadMode: String, val authorNpub: String, val updatedAt: String,
    val state: String, val priority: String
) {
    val document: DocumentBody? get() = if (payload.text("family") == "document")
        DocumentBody(payload.text("body").toByteArray(), null) else null
    val supportsEditing: Boolean get() = payload["mentions"]?.jsonArray.isNullOrEmpty() && document?.isEditable != false
}

interface PilotVault {
    fun read(): ByteArray?
    fun write(bytes: ByteArray)
}

/** One account and one invited workspace per pilot vault. No ordinary row store or attachment client. */
class E1Pilot(
    private val identity: IdentityService, private val actor: String, origin: String,
    private val app: String, private val vault: PilotVault, directory: File,
    transport: HttpTransport = OkHttpTransport()
) : AutoCloseable {
    private val client = TowerClient(TowerOrigin(origin), transport, identity)
    private val api = TowerAPI(client)
    private val boundary = listOf(client.origin.url, actor, app)
    private val root = File(directory, digest(Json.encodeToString(boundary).toByteArray()))
    @Volatile private var keys: E1JoinedKeys? = null
    private var workspace = ""
    private val base get() = "/api/v4/flightdeck-pg/workspaces/$workspace"
    private val cache get() = File(root, workspace)
    @Volatile private var closed = false

    private suspend fun authorized() {
        check(!closed && (identity.state() as? IdentityState.Unlocked)?.npub == NostrKeys.npub(actor))
    }

    @Synchronized override fun close() {
        closed = true
        keys?.close()
        keys = null
    }

    @Synchronized private fun attach(ws: String, joined: E1JoinedKeys) {
        if (closed || keys != null) {
            joined.close()
            error("Pilot session closed")
        }
        workspace = ws
        keys = joined
    }

    private fun save(joined: E1JoinedKeys) {
        val data = buildJsonObject {
            put("boundary", Json.encodeToJsonElement(boundary))
            put("policy", joined.policy.toJsonObject())
            put("ids", Json.encodeToJsonElement(joined.keyIds))
            put("keys", Json.encodeToJsonElement(joined.keys.mapValues { encode(it.value) }))
        }.toString().toByteArray()
        try { vault.write(data) } finally { data.fill(0) }
    }

    suspend fun resume(): Boolean = withContext(io) {
        authorized()
        val data = vault.read() ?: return@withContext false
        try {
            val state = Json.parseToJsonElement(data.decodeToString()).jsonObject
            require(state["boundary"] == Json.encodeToJsonElement(boundary))
            val policy = Json.decodeFromJsonElement<NostrEvent>(state.getValue("policy"))
            require(SignatureVerifier.verify(policy))
            val ws = Json.decodeFromString<List<String>>(policy.content)[2]
            require(uuid4.matches(ws))
            val ids = Json.decodeFromJsonElement<Map<Long,String>>(state.getValue("ids"))
            val bag = Json.decodeFromJsonElement<Map<Long,String>>(state.getValue("keys"))
            attach(ws, E1JoinedKeys(policy, bag.mapValues { decode32(it.value) }, ids))
            true
        } finally { data.fill(0) }
    }

    suspend fun join(link: String) = withContext(io) {
        authorized()
        check(keys == null && vault.read()?.also { it.fill(0) } == null)
        E1Invite.parse(link.trim(), client.origin.url).use { invite ->
            val result = invite.redeem(client, actor, app, now())
            val joined = invite.verifyJoin(Json.parseToJsonElement(result.decodeToString()).jsonObject, actor, now(), null, identity)
            try {
                authorized()
                synchronized(this@E1Pilot) {
                    check(!closed && keys == null)
                    save(joined)
                    attach(invite.workspace, joined)
                }
            } catch (e: Throwable) { joined.close(); throw e }
        }
    }

    private val governanceLock = Mutex()
    private fun denied(channel: String? = null) = File(cache, channel?.let { "$it.access-denied" } ?: "access-denied")

    private fun workspaceReadDenied() = denied().exists() || denied("governance").exists() || denied("governance-grants").exists()

    private suspend fun <T> guardedRead(channel: String? = null, request: suspend () -> T): T {
        val marker = denied(channel)
        try {
            val result = request()
            authorized()
            if (marker.exists()) check(marker.delete())
            return result
        } catch (e: TowerError.Http) {
            if (e.status == 401 || e.status == 403 || e.status == 404) AtomicFiles.write(marker, byteArrayOf(1))
            throw e
        }
    }

    suspend fun catchUp() = withContext(io) {
        governanceLock.withLock {
            authorized()
            val current = checkNotNull(keys)
            suspend fun fetch(path: String, query: List<Pair<String,String>> = emptyList()): JsonObject {
                val bytes = client.request(path = "$base/encryption/$path", query = query, appNpub = app)
                return Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            }
            val next = current.advance(guardedRead("governance") { fetch("state") }, actor, {
                guardedRead("governance-grants") { fetch("grants", listOf("role" to "recipient")).getValue("grants").jsonArray }
            }) { peer, text -> identity.nip44(actor, peer, text, true) }
            if (next !== current) {
                try {
                    authorized()
                    synchronized(this@E1Pilot) {
                        check(!closed && current === keys)
                        save(next)
                        keys = next
                        current.close()
                    }
                } catch (e: Throwable) { next.close(); throw e }
            }
        }
    }

    @Volatile var scopeNames: Map<String, String> = emptyMap()
        private set

    suspend fun channels(local: Boolean): List<ChannelRecord> = withContext(io) {
        authorized()
        check(keys != null)
        val path = File(cache, "channels")
        if (local) {
            if (workspaceReadDenied() || !path.exists()) return@withContext emptyList()
            val cached = Json.decodeFromString<List<List<String>>>(path.readText())
            scopeNames = cached.associate { it[1] to (it.getOrNull(3) ?: "Scope") }
            return@withContext cached.map {
                ChannelRecord(workspace, it[0], it[1], it[2], updatedAt = "")
            }
        }
        val (names, result) = guardedRead {
            val scopes = api.scopes(workspace, app)
            require(scopes.all { it.workspaceId == workspace && uuid4.matches(it.id) })
            val names = scopes.associate { it.id to it.name }
            val result = scopes.flatMap { scope ->
                api.channels(workspace, scope.id, app).also { list -> require(list.all { it.scopeId == scope.id }) }
            }
            require(result.all { it.workspaceId == workspace && uuid4.matches(it.id) && uuid4.matches(it.scopeId) })
            names to result
        }
        authorized()
        scopeNames = names
        AtomicFiles.write(path, Json.encodeToString(result.map { listOf(it.id, it.scopeId, it.name, names.getValue(it.scopeId)) }).toByteArray())
        result
    }

    private suspend fun project(channel: ChannelRecord, section: PilotSection, row: JsonObject, local: Boolean): PilotItem {
        val e1 = row.getValue("metadata").jsonObject.getValue("e1").jsonObject
        val event = wire.decodeFromJsonElement<NostrEvent>(e1.getValue("m_event"))
        require(event.content.length <= 65536 && SignatureVerifier.verify(event))
        val m = Json.parseToJsonElement(event.content).jsonArray
        val h = m[2].jsonArray.map { it.jsonPrimitive.content }
        val record = row.text("id")
        require(row.text("workspace_id") == workspace && row.text("channel_id") == channel.id)
        val claimed = listOf("sender_npub","created_by_actor_npub","created_by_npub","creator_npub","actor_npub")
            .map(row::text).firstOrNull { it.isNotBlank() }
        if (section == PilotSection.Chat || m[7].jsonPrimitive.content == "create") {
            if (claimed != null) require(NostrKeys.publicKeyHex(claimed) == event.pubkey)
        }
        val thread = if (section == PilotSection.Chat) row.text("owning_thread_id").ifBlank { row.text("thread_id") } else ""
        val mode = when {
            thread.isEmpty() -> "none"
            row.text("thread_source_message_id") == record -> "root"
            else -> "reply"
        }
        val revision = e1.text("revision_write_uuid").ifBlank { h[7] }
        val hash = m[3].jsonPrimitive.content
        require(hex64.matches(hash) && e1.text("content_digest").ifBlank { hash } == hash)
        val context = E1Revision(workspace, section.family, record, revision, event.pubkey, channel.id, channel.scopeId,
            thread, mode, m[5].jsonPrimitive.content, m[6].jsonPrimitive.content)
        val blob = File(cache, hash)
        val bytes = if (section == PilotSection.Documents) {
            if (blob.exists()) blob.readBytes() else {
                check(!local)
                api.storageContent(e1.text("storage_object_id"))
            }
        } else {
            val value = e1.text("container_b64url")
            require(value.length in 1..472000)
            Base64.getUrlDecoder().decode(value).also { require(encode(it) == value) }
        }
        val plain = context.open(checkNotNull(keys), event, bytes)
        val payload = try { Json.parseToJsonElement(plain.decodeToString(throwOnInvalidSequence = true)).jsonObject }
            finally { plain.fill(0) }
        val allowed = when (section) {
            PilotSection.Chat -> setOf("body","thread_title")
            PilotSection.Tasks -> setOf("title","description","priority")
            PilotSection.Documents -> setOf("title","body")
        }
        require(payload.keys.all { it in allowed || it in setOf("v","family","metadata","mentions") })
        require(payload["v"] == JsonPrimitive(1) && payload.text("family") == section.family)
        if (section == PilotSection.Documents && !blob.exists()) AtomicFiles.write(blob, bytes)
        val body = payload.text(if (section == PilotSection.Tasks) "description" else "body")
        val display = if (section == PilotSection.Documents) DocumentBody(body.toByteArray(), null).markdown else body
        return PilotItem(record, payload.text("title"), display,
            revision, row.text("row_version"), payload, channel.id, thread.ifEmpty { null }, mode,
            requireNotNull(NostrKeys.npub(event.pubkey)), row.text("updated_at"), row.text("state"), payload.text("priority"))
    }

    suspend fun read(channel: ChannelRecord, section: PilotSection, local: Boolean, threadId: String? = null): List<PilotItem> = withContext(io) {
        authorized()
        require(channel.workspaceId == workspace && uuid4.matches(channel.id))
        require(threadId == null || (section == PilotSection.Chat && uuid4.matches(threadId)))
        val path = File(cache, channel.id + "." + section.route + threadId?.let { ".$it" }.orEmpty())
        val rows = if (local) {
            if (workspaceReadDenied() || denied(channel.id + "." + section.route).exists() || !path.exists()) return@withContext emptyList()
            Json.parseToJsonElement(path.readText()).jsonArray
        } else {
            JsonArray(guardedRead(channel.id + "." + section.route) { api.pages("$base/channels/${channel.id}/${section.route}", app, section.route,
                threadId?.let { listOf("thread_id" to it) }.orEmpty()) })
        }
        val safe = mutableListOf<JsonObject>()
        val items = mutableListOf<PilotItem>()
        for (raw in rows) {
            val row = raw.jsonObject
            if (row.text("record_state") == "deleted") continue
            val item = project(channel, section, row, local)
            require(threadId == null || item.threadId == threadId)
            items.add(item)
            val fields = setOf("workspace_id","channel_id","id","thread_source_message_id","thread_id","owning_thread_id","row_version","updated_at","state")
            val envelope = row.getValue("metadata").jsonObject.getValue("e1").jsonObject
            val e1 = JsonObject(envelope.filterKeys { it in setOf("m_event","storage_object_id","container_b64url","revision_write_uuid","content_digest") })
            safe.add(JsonObject(row.filterKeys { it in fields } + ("metadata" to buildJsonObject { put("e1", e1) })))
        }
        authorized()
        if (!local) AtomicFiles.write(path, JsonArray(safe).toString().toByteArray())
        items
    }

    private val writes = Mutex()
    private val queue get() = File(cache, "outbox")

    suspend fun enqueue(channel: ChannelRecord, section: PilotSection, title: String, body: String, original: PilotItem?, replyTo: String? = null, documentSnapshot: String? = null) =
        withContext(io) {
            authorized()
            require(channel.workspaceId == workspace && uuid4.matches(channel.id))
            check(!workspaceReadDenied() && !denied(channel.id + "." + section.route).exists())
            require(original == null || (original.channel == channel.id && original.payload.text("family") == section.family))
            val chat = section == PilotSection.Chat
            require(if (chat) original == null && body.isNotBlank() else title.isNotBlank())
            require(replyTo == null || (chat && uuid4.matches(replyTo)))
            val prior = original?.payload
            require(prior?.get("mentions")?.jsonArray.isNullOrEmpty())
            val payload = buildJsonObject {
                put("v", 1)
                put("family", section.family)
                if (!chat) put("title", title)
                when (section) {
                    PilotSection.Chat -> { put("body", body); put("thread_title", "") }
                    PilotSection.Tasks -> { put("description", body); put("priority", prior?.text("priority").orEmpty()) }
                    PilotSection.Documents -> {
                        val raw = prior?.text("body")
                        val content = when {
                            documentSnapshot != null -> {
                                val source = raw?.toByteArray() ?: DocumentBody.newDocument("").bytes
                                val decoded = DocumentBody(source, null)
                                val encoded = if (decoded.editing == DocumentBody.Editing.ProseMirror) {
                                    decoded.encoded(requireNotNull(studio.otherstuff.ambulando.core.docs.JsonValue.parseOrNull(documentSnapshot.toByteArray())))
                                } else decoded.encoded(documentSnapshot)
                                encoded.bytes.decodeToString()
                            }
                            raw == null -> DocumentBody.newDocument(body).bytes.decodeToString()
                            original.body == body -> raw
                            else -> DocumentBody(raw.toByteArray(), null).encoded(body).bytes.decodeToString()
                        }
                        put("body", content)
                    }
                }
                put("mentions", JsonArray(emptyList()))
                put("metadata", prior?.get("metadata") ?: JsonObject(emptyMap()))
            }
            val context = E1Revision(workspace, section.family, original?.id ?: id(), id(), actor, channel.id, channel.scopeId,
                if (chat) replyTo ?: id() else "", if (replyTo != null) "reply" else if (chat) "root" else "none", original?.revision.orEmpty(), original?.version.orEmpty())
            val plain = payload.toString().toByteArray()
            val (event, bytes) = try { context.seal(checkNotNull(keys), plain, identity) } finally { plain.fill(0) }
            authorized()
            val pending = buildJsonObject {
                put("m_event", event.toJsonObject())
                put("container_b64url", encode(bytes))
            }
            AtomicFiles.write(File(queue, event.id), pending.toString().toByteArray())
        }

    suspend fun pending() = withContext(io) {
        authorized()
        check(keys != null)
        queue.listFiles()?.count { hex64.matches(it.name) } ?: 0
    }

    suspend fun flush() = withContext(io) {
        writes.withLock {
            catchUp()
            for (file in queue.listFiles().orEmpty().filter { hex64.matches(it.name) }.sortedBy { it.lastModified() }) {
                authorized()
                val entry = Json.parseToJsonElement(file.readText()).jsonObject
                val event = Json.decodeFromJsonElement<NostrEvent>(entry.getValue("m_event"))
                require(event.id == file.name && event.pubkey == actor && SignatureVerifier.verify(event))
                val m = Json.parseToJsonElement(event.content).jsonArray
                val h = m[2].jsonArray.map { it.jsonPrimitive.content }
                val section = PilotSection.entries.single { it.family == h[5] }
                val bytes = Base64.getUrlDecoder().decode(entry.text("container_b64url"))
                val current = checkNotNull(keys)
                val policy = Json.decodeFromString<List<String>>(current.policy.content)
                require(h[3] == workspace && h[11] == policy[3] && h[9] == policy[6])
                require(uuid4.matches(h[12]) && uuid4.matches(h[6]) && digest(bytes) == m[3].jsonPrimitive.content)
                val update = m[7].jsonPrimitive.content == "update"
                val document = section == PilotSection.Documents
                val lease = if (document && update) api.acquireLease(workspace, app, "document", h[6]) else null
                try {
                    val objectId = if (!document) null else {
                        entry.text("storage_object_id").ifEmpty {
                            val type = "application/octet-stream"
                            val prepared = api.prepareStorage(workspace, app, type, bytes.size.toLong(), "nstack-e1.bin", digest(bytes))
                            api.upload(prepared, bytes, type)
                            api.completeStorage(prepared.objectId, bytes.size.toLong(), digest(bytes))
                            AtomicFiles.write(file, JsonObject(entry + ("storage_object_id" to JsonPrimitive(prepared.objectId))).toString().toByteArray())
                            prepared.objectId
                        }
                    }
                    val request = buildJsonObject {
                        if (section == PilotSection.Chat) {
                            when (h[19]) {
                                "root" -> put("create_thread", true)
                                "reply" -> { require(uuid4.matches(h[13])); put("thread_id", h[13]) }
                                else -> error("Unsupported message routing")
                            }
                        }
                        if (section == PilotSection.Tasks && !update) put("state", "new")
                        if (lease != null) put("lease_token", lease.token)
                        put("expected_policy_generation", h[11].toLong())
                        put("e1", buildJsonObject {
                            put("m_event", event.toJsonObject())
                            if (objectId == null) put("container_b64url", encode(bytes)) else put("storage_object_id", objectId)
                        })
                    }
                    authorized()
                    val path = if (update) "$base/${section.route}/${h[6]}" else "$base/channels/${h[12]}/${section.route}"
                    client.request(if (update) "PATCH" else "POST", path, appNpub = app, jsonBody = request.toString().toByteArray())
                    check(file.delete())
                } finally {
                    if (lease != null) runCatching { api.releaseLease(workspace, app, lease) }
                }
            }
        }
    }
}
