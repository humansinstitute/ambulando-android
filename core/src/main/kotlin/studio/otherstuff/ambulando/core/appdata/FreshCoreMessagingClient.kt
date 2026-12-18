package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.crypto.NIP98
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.util.UUID

/** Generic persistence for app-owned native messaging; original signed network client only. */
class FreshCoreMessagingClient(
    private val client: TowerClient,
    val boundary: WorkspaceBoundary,
    private val backend: CoreBackendApi,
    schemaJson: String,
    private val currentBoundary: suspend () -> WorkspaceBoundary?,
    private val intents: FreshCoreIntentStore,
) {
    private val base = "/api/v5/workspaces/${boundary.workspaceId}/apps/${boundary.appNpub}"
    private val manifest: JsonObject
    private val profile: String
    private val signer: EventSigner
    private val tables = setOf(
        "scopes", "channels", "channel_participants", "threads", "thread_adoptions", "messages", "message_mentions",
        "message_attachments", "message_signatures", "reactions", "audio_notes", "files", "file_versions",
        "private_message_uploads", "message_routing_intents",
        "inbox_bindings", "capture_items", "capture_preparations", "capture_proposals", "proposal_options",
        "capture_selections", "capture_handoffs",
    )
    init {
        require(client.origin.url == boundary.origin && TowerOrigin(boundary.origin).url == boundary.origin)
        uuid(boundary.workspaceId); require(AppDataKeys.isAppNpub(boundary.appNpub))
        require(backend.boundary == CoreBackendBoundary(boundary.origin, boundary.signerNpub))
        val bundle = parseJsonObject(schemaJson.toByteArray(), "fresh messaging schema")
        require(bundle.string("contract") == "org.ambulando.schema.v1" && bundle.string("deployment_mode") == "fresh_app")
        manifest = bundle.obj("manifest") ?: throw TowerError.Malformed("fresh messaging manifest")
        require(AppSchemaManifestDigest.of(manifest.toString()) == bundle.string("manifest_sha256"))
        profile = manifest["version"]?.jsonPrimitive?.content?.takeIf { Regex("[1-9][0-9]{0,8}").matches(it) }
            ?: throw TowerError.Malformed("fresh messaging profile")
        val inner = requireNotNull(client.signer)
        signer = EventSigner { template ->
            guard(); val event = inner.sign(template); guard()
            if (NostrKeys.npub(event.pubkey) != boundary.signerNpub) throw TowerError.Malformed("fresh messaging signer")
            event
        }
    }
    internal suspend fun guard() {
        currentCoroutineContext().ensureActive()
        if (currentBoundary() != boundary) throw TowerError.Malformed("fresh messaging boundary changed")
    }
    internal suspend fun authority(): CoreAuthoritySnapshot {
        guard(); return backend.authority(boundary.workspaceId).also { guard(); require(it.workspaceId == boundary.workspaceId) }
    }
    internal suspend fun graph(): JsonObject {
        val graph = json("GET", "/resources/graph")
        if (graph.string("workspace_id") != boundary.workspaceId || graph.string("app_npub") != boundary.appNpub) throw TowerError.Malformed("fresh messaging graph boundary")
        return graph
    }
    /** Direct grants of a resource the viewer manages (NStack requires resource.manage to read them). */
    internal suspend fun grants(resourceId: String): List<JsonObject> {
        val result = json("GET", "/resources/$resourceId/grants")
        if (result.obj("resource")?.string("id") != resourceId) throw TowerError.Malformed("fresh messaging grants resource")
        return result.objects("grants") ?: throw TowerError.Malformed("fresh messaging grants")
    }
    internal fun declaration(table: String) = manifest.obj("tables")?.obj(table)
    internal suspend fun sign(template: NostrEventTemplate): NostrEvent = signer.sign(template)
    internal suspend fun hasTransaction(key: String): Boolean { guard(); return (intents.load(boundary,"messaging:$key") != null).also { guard() } }
    internal suspend fun load(key: String): String? { guard(); return intents.load(boundary,"messaging-object:$key").also { guard() } }
    internal suspend fun save(key: String,value: String) {
        guard(); val existing = intents.load(boundary,"messaging-object:$key"); guard()
        if(existing != null && existing != value) throw TowerError.Http(409,"fresh_messaging_object_intent_reused",null)
        if(existing == null && !intents.compareAndSet(boundary,"messaging-object:$key",null,value)) throw TowerError.Http(409,"fresh_messaging_object_intent_conflict",null)
        guard()
    }
    internal suspend fun prepareObject(id: String, identity: JsonObject): JsonObject =
        json("POST","/tables/private_message_uploads/rows/${uuid(id)}/objects",identity)
    internal suspend fun uploadObject(id: String, objectId: String,bytes: ByteArray): JsonObject =
        parseJsonObject(exchange("PUT","/tables/private_message_uploads/rows/${uuid(id)}/objects/${uuid(objectId)}",bytes,true).body,"fresh messaging upload")
    internal suspend fun privateCapabilities() {
        val table = declaration("private_message_uploads")
        if(table?.string("key_scope") != "actor" || table.obj("policy")?.string("mode") != "owner_only") throw TowerError.Http(501,"fresh_messaging_private_upload_schema_required",null)
        guard()
        try { backend.capabilities(boundary.workspaceId).requireSupported(mapOf("app-owner-storage.v1" to 1L,"app-object-publication.v1" to 1L)) }
        catch(e: CoreBackendError) { if(e.code == "required_core_capability_unavailable") throw TowerError.Http(501,"fresh_messaging_private_storage_unavailable",null); throw e }
        guard()
    }
    private fun uuid(value: String): String {
        if (!Regex("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}").matches(value)) throw TowerError.UnsafePath
        return value
    }
    private fun table(value: String): String {
        require(value in tables && manifest.obj("tables")?.obj(value) != null)
        return value
    }
    internal suspend fun exchange(method: String, suffix: String, bytes: ByteArray? = null, binary: Boolean = false, allowErrors: Boolean = false): HttpResponse {
        guard()
        require(suffix == "/resources/graph" || suffix == "/resources/transaction" ||
            method == "GET" && Regex("/resources/[a-f0-9-]{36}/grants").matches(suffix) ||
            Regex("/tables/[a-z_]+/(?:query|rows/[a-f0-9-]{36}(?:/objects(?:/[a-f0-9-]{36})?|/edit-sessions(?:/acquire|/[a-f0-9-]{36}/(?:renew|release))?)?)").matches(suffix))
        val url = boundary.origin + base + suffix
        val requestSigner = studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceGuard.checkUrl(
            client, url, method, bytes, boundary, signer,
        )
        val auth = NIP98.authorization(url, method, bytes, requestSigner)
        guard()
        val response = client.transport.send(HttpRequest(method, url, mapOf("Authorization" to auth,
            "Accept" to if (binary && method == "GET") "application/octet-stream" else "application/json",
            "Content-Type" to if (binary && method == "PUT") "application/octet-stream" else "application/json",
            AppDataApi.PROFILE_HEADER to profile), bytes))
        guard()
        if (!allowErrors && response.status !in 200..299) throw TowerError.Http(response.status, parseJsonObjectOrNull(response.body)?.string("code"), "fresh messaging")
        if (response.body.size > 8_388_608) throw TowerError.Malformed("fresh messaging response size")
        return response
    }
    private suspend fun json(method: String, suffix: String, body: JsonObject? = null) =
        parseJsonObject(exchange(method, suffix, body?.toString()?.toByteArray()).body, "fresh messaging")

    suspend fun row(table: String, id: String): JsonObject = withContext(Dispatchers.IO) {
        val row = json("GET", "/tables/${table(table)}/rows/${uuid(id)}").obj("row") ?: throw TowerError.Malformed("fresh messaging row")
        validate(table,row, id); row
    }
    private fun validate(table: String,row: JsonObject, id: String? = null) {
        if (row.string("workspace_id") != boundary.workspaceId || (id != null && row.string("id") != id)) throw TowerError.Malformed("fresh messaging row boundary")
        uuid(row.string("id") ?: throw TowerError.Malformed("fresh messaging id"))
        if(manifest.obj("tables")!!.obj(table)!!.obj("policy")!!.string("mode") == "owner_only") {
            if(row.string("container_id") != null) throw TowerError.Malformed("fresh private row container")
        } else uuid(row.string("container_id") ?: throw TowerError.Malformed("fresh messaging container"))
        require((flexibleLong(row["row_version"]) ?: 0) > 0)
    }
    /** Complete bounded query; never silently treats a full page as a complete collection. */
    suspend fun rows(table: String, column: String? = null, value: String? = null): List<JsonObject> = withContext(Dispatchers.IO) {
        val columns = manifest.obj("tables")!!.obj(table(table))!!.obj("columns")!!
        require((column == null && value == null) || (value != null && (column == "container_id" || column in columns)))
        value?.let(::uuid)
        val output = mutableListOf<JsonObject>(); val cursors = mutableSetOf<String>(); var cursor: String? = null
        repeat(100) {
            val result = json("POST", "/tables/$table/query", jsonObjectOf("where" to if(column == null) emptyList<Any>() else listOf(jsonObjectOf("column" to column,"op" to "eq","value" to value)),
                "order" to listOf(jsonObjectOf("column" to "id","direction" to "asc")), "limit" to 200, "after" to cursor))
            val page = result.objects("rows") ?: throw TowerError.Malformed("fresh messaging page")
            if(page.size > 200) throw TowerError.Malformed("fresh messaging page size")
            page.forEach { row -> validate(table,row); if (column != null && row.string(column) != value) throw TowerError.Malformed("fresh messaging predicate") }
            if (page.any { row -> output.any { it.string("id") == row.string("id") } }) throw TowerError.Malformed("fresh messaging duplicate page")
            output += page
            val next = result.string("after")
            val more = result.bool("has_more") ?: throw TowerError.Malformed("fresh messaging continuation")
            if (!more) {
                if(next != null) throw TowerError.Malformed("fresh messaging unexpected cursor")
                return@withContext output
            }
            if(next == null) throw TowerError.Malformed("fresh messaging missing cursor")
            if (!cursors.add(next)) throw TowerError.Malformed("fresh messaging repeated cursor")
            cursor = next
        }
        throw TowerError.ListLimitReached("fresh messaging")
    }
    /** New immutable bytes for exactly this live record. Stable mutation identity makes prepare/upload safe to retry. */
    suspend fun putObject(table: String, id: String, bytes: ByteArray, type: String, name: String, mutationId: String): JsonObject = withContext(Dispatchers.IO) {
        require(table == "private_message_uploads"); table(table); uuid(id); uuid(mutationId)
        require(bytes.size in 1..8_388_608)
        val path = "/tables/$table/rows/$id/objects"
        val prepared = json("POST", path, jsonObjectOf("client_mutation_id" to mutationId,"sha256_hex" to Sha256Hex.of(bytes),"size_bytes" to bytes.size,"file_name" to name,"content_type" to type))
        fun check(value: JsonObject) {
            if (value.string("logical_table") != table || value.string("row_key") != id || value.string("sha256_hex") != Sha256Hex.of(bytes) || flexibleLong(value["size_bytes"]) != bytes.size.toLong()) throw TowerError.Malformed("fresh object binding")
            uuid(value.string("object_id") ?: throw TowerError.Malformed("fresh object identity"))
        }
        check(prepared)
        val completed = parseJsonObject(exchange("PUT", "$path/${prepared.string("object_id")}", bytes, true).body, "fresh object completion")
        check(completed)
        if (completed.string("object_id") != prepared.string("object_id") || completed.string("completed_at") == null) throw TowerError.Malformed("fresh object completion")
        completed
    }
    suspend fun objectBytes(table: String, id: String, objectId: String, sha256: String, size: Long): ByteArray = withContext(Dispatchers.IO) {
        table(table); uuid(id); uuid(objectId); require(size in 1..8_388_608 && Regex("[a-f0-9]{64}").matches(sha256))
        val bytes = exchange("GET", "/tables/$table/rows/$id/objects/$objectId", binary = true).body
        if (bytes.size.toLong() != size || Sha256Hex.of(bytes) != sha256) throw TowerError.Malformed("fresh messaging object integrity")
        bytes
    }

    /** Durable exact transaction bytes survive lost replies and SQLite reopen. No stale row/version is rebased. */
    suspend fun transaction(key: String, input: JsonObject, ops: suspend () -> List<JsonObject>): JsonObject = withContext(Dispatchers.IO) {
        guard()
        val storageKey = "messaging:$key"
        val fingerprint = Sha256Hex.of(input.toString().toByteArray())
        var saved = intents.load(boundary, storageKey)
        guard()
        if (saved == null) {
            val graph = json("GET", "/resources/graph")
            if(graph.string("workspace_id") != boundary.workspaceId || graph.string("app_npub") != boundary.appNpub || graph.string("access_revision")?.matches(Regex("0|[1-9][0-9]{0,18}")) != true) throw TowerError.Malformed("fresh messaging transaction graph")
            val operations = ops()
            require(operations.size in 1..100)
            val body = jsonObjectOf("client_mutation_id" to UUID.randomUUID().toString(), "expected_access_revision" to graph.string("access_revision"),"ops" to operations)
            val next = jsonObjectOf("fingerprint" to fingerprint,"body" to body).toString()
            guard()
            if (!intents.compareAndSet(boundary,storageKey,null,next)) throw TowerError.Http(409,"fresh_messaging_intent_conflict",null)
            saved = next
        }
        val intent = parseJsonObject(saved.toByteArray(), "fresh messaging intent")
        if (intent.string("fingerprint") != fingerprint) throw TowerError.Http(409,"fresh_messaging_intent_reused",null)
        var body = intent.obj("body") ?: throw TowerError.Malformed("fresh messaging intent body")
        val result = try { json("POST","/resources/transaction",body) } catch(e: TowerError.Http) {
            // Only this definitive pre-write refusal permits changing the access pin. Unknown outcomes replay exact bytes.
            if(e.status != 409 || e.code != "resource_access_conflict") throw e
            val graph = json("GET","/resources/graph")
            if(graph.string("workspace_id") != boundary.workspaceId || graph.string("app_npub") != boundary.appNpub) throw TowerError.Malformed("fresh messaging retry graph")
            val revision = graph.string("access_revision") ?: throw TowerError.Malformed("fresh messaging access pin")
            body = JsonObject(body + ("expected_access_revision" to JsonPrimitive(revision)))
            val replacement = jsonObjectOf("fingerprint" to fingerprint,"body" to body).toString()
            guard()
            if(!intents.compareAndSet(boundary,storageKey,saved,replacement)) throw TowerError.Http(409,"fresh_messaging_intent_conflict",null)
            guard(); json("POST","/resources/transaction",body)
        }
        guard()
        if (result.string("status") != "committed" || result.string("client_mutation_id") != body.string("client_mutation_id")) throw TowerError.Malformed("fresh messaging receipt")
        result
    }
    fun rowOperation(table: String, id: String, data: JsonObject, container: String?, version: String = "0"): JsonObject {
        val columns = manifest.obj("tables")!!.obj(table(table))!!.obj("columns")!!
        require(data.keys.all { it in columns }) { "Unsupported messaging columns" }
        require(data.string("id") == null || data.string("id") == id)
        uuid(id); container?.let(::uuid)
        require(Regex("0|[1-9][0-9]{0,18}").matches(version))
        val encoded = JsonObject((data - "id").mapValues { (key,value) ->
            if(columns.obj(key)?.string("type") == "bigint" && value != JsonNull) {
                val number = flexibleLong(value) ?: throw TowerError.Malformed("fresh messaging bigint $key")
                JsonPrimitive(number.toString())
            } else value
        })
        return jsonObjectOf("kind" to if(version == "0") "row_insert" else "row_update", "table" to table,"key" to id,
            "expected_row_version" to version,"data" to encoded, *listOfNotNull(container?.let { "container_id" to it }).toTypedArray())
    }

}
