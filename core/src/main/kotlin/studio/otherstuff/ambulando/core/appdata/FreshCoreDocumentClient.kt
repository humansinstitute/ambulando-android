package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.crypto.NIP98
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.util.UUID

/** App-owned Docs/Files persistence. The client supplied here is the original signed network client, not an adapter.
 * Every object remains bound to its original live record; version and asset rows retain that exact identity.
 * No lease is simulated by this client. A canonical document edit needs an actual fenced backend session.
 */
class FreshCoreDocumentClient(
    internal val client: TowerClient,
    val boundary: WorkspaceBoundary,
    internal val backend: CoreBackendApi,
    schemaJson: String,
    private val currentBoundary: suspend () -> WorkspaceBoundary?,
    private val intents: FreshCoreIntentStore,
) {
    internal val base = "/api/v5/workspaces/${boundary.workspaceId}/apps/${boundary.appNpub}"
    private val manifest: JsonObject
    internal val profile: String
    internal val signer: EventSigner
    private val tables = setOf("docs", "doc_versions", "doc_comments", "doc_comment_resolutions", "doc_recovery_versions", "private_document_uploads", "files", "file_versions", "file_assets", "file_comments", "file_comment_resolutions", "file_folders", "canvases", "canvas_elements", "canvas_naplets", "channels", "threads", "messages", "tasks")
    init {
        require(client.origin.url == boundary.origin && TowerOrigin(boundary.origin).url == boundary.origin)
        uuid(boundary.workspaceId); require(AppDataKeys.isAppNpub(boundary.appNpub))
        require(backend.boundary == CoreBackendBoundary(boundary.origin, boundary.signerNpub))
        val bundle = parseJsonObject(schemaJson.toByteArray(), "fresh document schema")
        require(bundle.string("contract") == "org.ambulando.schema.v1" && bundle.string("deployment_mode") == "fresh_app")
        manifest = bundle.obj("manifest") ?: throw TowerError.Malformed("fresh document manifest")
        require(AppSchemaManifestDigest.of(manifest.toString()) == bundle.string("manifest_sha256"))
        profile = manifest["version"]?.jsonPrimitive?.content?.takeIf { Regex("[1-9][0-9]{0,8}").matches(it) }
            ?: throw TowerError.Malformed("fresh document profile")
        val inner = requireNotNull(client.signer)
        signer = EventSigner { template ->
            guard(); val event = inner.sign(template); guard()
            if (NostrKeys.npub(event.pubkey) != boundary.signerNpub) throw TowerError.Malformed("fresh document signer")
            event
        }
    }
    internal suspend fun commentMetadata(table:String,parent:String,channel:String,id:String,resultVersion:String,body:String,metadata:JsonObject,supplied:JsonElement?):JsonObject {
        guard()
        return FreshCoreCommentProtocol.prepare(boundary,table,parent,channel,id,resultVersion,body,metadata,supplied,signer).also {guard()}
    }
    internal suspend fun guard() {
        currentCoroutineContext().ensureActive()
        if (currentBoundary() != boundary) throw TowerError.Malformed("fresh document boundary changed")
    }
    internal fun requireDocumentFencing() {
        if(manifest.obj("tables")?.obj("docs")?.bool("edit_session_required") != true) throw TowerError.Http(501,"fresh_document_schema_upgrade_required",null)
    }
    internal fun requirePrivateDocumentUploads() {
        val upload = manifest.obj("tables")?.obj("private_document_uploads")
        if(upload?.string("key_scope") != "actor" || upload.obj("policy")?.string("mode") != "owner_only" ||
            manifest.obj("tables")?.obj("doc_recovery_versions")?.obj("columns")?.obj("private_upload_id")?.string("type") != "uuid")
            throw TowerError.Http(501,"fresh_private_document_uploads_unavailable",null)
    }
    internal suspend fun verifyPrivateDocumentCapabilities() {
        requirePrivateDocumentUploads(); guard()
        try {
            backend.capabilities(boundary.workspaceId).requireSupported(mapOf("app-owner-storage.v1" to 1L,"app-object-publication.v1" to 1L,"app-edit-sessions.v1" to 1L))
        } catch(e: CoreBackendError) {
            if(e.code == "required_core_capability_unavailable") throw TowerError.Http(501,"fresh_private_document_uploads_unavailable",null)
            throw e
        }
        guard()
    }
    /** All document uploads start private; the eventual CAS outcome can never retroactively leak a draft. */
    internal suspend fun documentUpload(context: FreshCoreDocumentContext,identity: JsonObject): FreshCoreDocumentContext {
        verifyPrivateDocumentCapabilities(); require(context.boundary == boundary && context.table == "docs")
        row("docs",context.recordId)
        val id = UUID.nameUUIDFromBytes((boundary.id+"|private-document-upload|"+context.clientMutationId).toByteArray()).toString()
        val data = jsonObjectOf("doc_id" to context.recordId,"client_mutation_id" to context.clientMutationId,"storage_object_id" to null,
            "content_type" to identity.string("content_type"),"sha256_hex" to identity.string("sha256_hex"),"size_bytes" to identity["size_bytes"],
            "file_name" to identity.string("file_name"),"content_state" to "uploading","metadata_json" to "{}")
        val existing = try {row("private_document_uploads",id)} catch(e: TowerError.Http) {if(e.status != 404) throw e;null}
        if(existing != null) {
            for(key in listOf("doc_id","client_mutation_id","content_type","sha256_hex","file_name")) if(existing.string(key) != data.string(key)) throw TowerError.Http(409,"fresh_private_upload_intent_reused",null)
            if(flexibleLong(existing["size_bytes"]) != flexibleLong(data["size_bytes"])) throw TowerError.Http(409,"fresh_private_upload_intent_reused",null)
        } else {
            transaction("private-upload:${context.clientMutationId}",jsonObjectOf("target_doc_id" to context.recordId,"identity" to identity)) {
                listOf(rowOperation("private_document_uploads",id,data,null))
            }
        }
        return FreshCoreDocumentContext(boundary,"private_document_uploads",id,context.clientMutationId)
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
        if (!allowErrors && response.status !in 200..299) throw TowerError.Http(response.status, parseJsonObjectOrNull(response.body)?.string("code"), "fresh documents")
        if (response.body.size > 8_388_608) throw TowerError.Malformed("fresh document response size")
        return response
    }
    private suspend fun json(method: String, suffix: String, body: JsonObject? = null) =
        parseJsonObject(exchange(method, suffix, body?.toString()?.toByteArray()).body, "fresh documents")

    internal suspend fun prepareObject(context: FreshCoreDocumentContext, identity: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        require(context.boundary == boundary)
        json("POST", "/tables/${table(context.table)}/rows/${uuid(context.recordId)}/objects",
            JsonObject(identity + ("client_mutation_id" to JsonPrimitive(context.clientMutationId))))
    }
    internal suspend fun uploadObject(table: String, id: String, objectId: String, bytes: ByteArray): JsonObject = withContext(Dispatchers.IO) {
        parseJsonObject(exchange("PUT", "/tables/${table(table)}/rows/${uuid(id)}/objects/${uuid(objectId)}", bytes, true).body, "fresh object upload")
    }
    internal suspend fun loadIntent(key: String): String? { guard(); return intents.load(boundary,"documents:$key").also { guard() } }
    internal suspend fun persistIntent(key: String, expected: String?, value: String) {
        guard()
        if (!intents.compareAndSet(boundary,"documents:$key",expected,value)) throw TowerError.Http(409,"fresh_document_intent_conflict",null)
        guard()
    }

    suspend fun row(table: String, id: String): JsonObject = withContext(Dispatchers.IO) {
        val row = json("GET", "/tables/${table(table)}/rows/${uuid(id)}").obj("row") ?: throw TowerError.Malformed("fresh document row")
        validate(table,row, id); row
    }
    private fun validate(table: String,row: JsonObject, id: String? = null) {
        if (row.string("workspace_id") != boundary.workspaceId || (id != null && row.string("id") != id)) throw TowerError.Malformed("fresh document row boundary")
        uuid(row.string("id") ?: throw TowerError.Malformed("fresh document id"))
        if(manifest.obj("tables")!!.obj(table)!!.obj("policy")!!.string("mode") == "owner_only") {
            if(row.string("container_id") != null) throw TowerError.Malformed("fresh private row container")
        } else uuid(row.string("container_id") ?: throw TowerError.Malformed("fresh document container"))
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
            val page = result.objects("rows") ?: throw TowerError.Malformed("fresh document page")
            if(page.size > 200) throw TowerError.Malformed("fresh document page size")
            page.forEach { row -> validate(table,row); if (column != null && row.string(column) != value) throw TowerError.Malformed("fresh document predicate") }
            if (page.any { row -> output.any { it.string("id") == row.string("id") } }) throw TowerError.Malformed("fresh document duplicate page")
            output += page
            val next = result.string("after")
            val more = result.bool("has_more") ?: throw TowerError.Malformed("fresh document continuation")
            if (!more) {
                if(next != null) throw TowerError.Malformed("fresh document unexpected cursor")
                return@withContext output
            }
            if(next == null) throw TowerError.Malformed("fresh document missing cursor")
            if (!cursors.add(next)) throw TowerError.Malformed("fresh document repeated cursor")
            cursor = next
        }
        throw TowerError.ListLimitReached("fresh documents")
    }
    suspend fun projection(): FreshCoreDocumentProjection = withContext(Dispatchers.IO) {
        val graph = json("GET","/resources/graph")
        val authority = backend.authority(boundary.workspaceId)
        if(graph.string("workspace_id") != boundary.workspaceId || graph.string("app_npub") != boundary.appNpub || authority.workspaceId != boundary.workspaceId) throw TowerError.Malformed("fresh document projection boundary")
        guard(); FreshCoreDocumentProjection(boundary,authority,graph)
    }
    suspend fun materializeRows(table: String,rows: List<JsonObject>): List<JsonObject> = withContext(Dispatchers.IO) {
        guard()
        if(rows.isEmpty()) return@withContext emptyList()
        val snapshot = projection()
        rows.map { materialize(table,it,snapshot) }
    }
    /** Project a provided row without fetching bodies/versions/assets; pass one projection for the whole sync page. */
    suspend fun materialize(table: String, row: JsonObject, snapshot: FreshCoreDocumentProjection? = null): JsonObject = withContext(Dispatchers.IO) {
        table(table); validate(table,row)
        val context = snapshot ?: projection()
        if(context.boundary != boundary || context.authority.workspaceId != boundary.workspaceId) throw TowerError.Malformed("fresh document projection changed")
        val graph = context.graph
        if (graph.string("workspace_id") != boundary.workspaceId || graph.string("app_npub") != boundary.appNpub) throw TowerError.Malformed("fresh document graph")
        val container = row.string("container_id")
        val resource = if(container == null) null else {
            graph.objects("resources")?.firstOrNull { it.string("id") == container } ?: throw TowerError.Malformed("fresh document resource")
        }
        val authority = context.authority
        val currentActor = authority.members.firstOrNull { it.npub == boundary.signerNpub }?.actorId
        val owner = currentActor != null && (resource?.string("owner_actor_id") ?: row.string("created_by_actor_id")) == currentActor
        val rights = resource?.obj("effective_permissions")
        val canWrite = rights?.bool("write") ?: owner
        val author = authority.members.firstOrNull { it.actorId == row.string("created_by_actor_id") }?.npub
        val metadata = row.string("metadata_json")?.let { parseJsonObject(it.toByteArray(), "fresh document metadata") } ?: JsonObject(emptyMap())
        val normalizedMetadata = if(table == "doc_comments") listOfNotNull(
            row["anchor_version"]?.takeIf { it != JsonNull }?.let { "anchor_doc_row_version" to JsonPrimitive(flexibleLong(it) ?: throw TowerError.Malformed("fresh comment anchor version")) },
            row["anchor_from"]?.takeIf { it != JsonNull }?.let { "anchor_start_offset" to it },
            row["anchor_to"]?.takeIf { it != JsonNull }?.let { "anchor_end_offset" to it },
            row["anchor_quote"]?.takeIf { it != JsonNull }?.let { "anchor_quote" to it }).toMap() else emptyMap()
        val projected = mutableMapOf<String,JsonElement>("metadata" to JsonObject(metadata + normalizedMetadata + listOfNotNull(
                row["status"]?.let { "comment_status" to it }, row["client_record_id"]?.let { "client_record_id" to it }).toMap()),
            "created_by_actor_npub" to (author?.let(::JsonPrimitive) ?: JsonNull), "sender_npub" to (author?.let(::JsonPrimitive) ?: JsonNull),
            "record_state" to JsonPrimitive(if (row.string("deleted_at") != null) "deleted" else if (row.string("archived_at") != null) "archived" else "active"))
        if(container != null) {
            projected["channel_id"] = JsonPrimitive(container)
            projected["scope_id"] = resource?.get("parent_resource_id") ?: JsonNull
            if(snapshot==null && projected["scope_id"]==JsonNull) {
                val channel=try {this@FreshCoreDocumentClient.row("channels",container)} catch(error:TowerError.Http) {if(error.status in setOf(403,404)) null else throw error}
                if(channel?.string("kind")=="dm") projected["scope_id"]=JsonPrimitive(FreshCoreCanonicalIds.directMessageScope(boundary.workspaceId,boundary.appNpub,boundary.signerNpub))
            }
        }
        if(table in setOf("files","docs")) {
            projected["can_write"] = JsonPrimitive(canWrite)
            projected["can_read"] = JsonPrimitive(rights?.bool("read") ?: owner)
            projected["can_manage"] = JsonPrimitive(rights?.bool("manage") ?: owner)
        }
        if (table == "files") projected["current_version"] = jsonObjectOf("id" to row.string("current_version_id"), "size_bytes" to row["size_bytes"], "sha256_hex" to row.string("sha256_hex"),"content_type" to row.string("content_type"))
        if (table == "file_versions") projected["version_number"] = row["saved_row_version"] ?: throw TowerError.Malformed("fresh file version")
        if (table == "file_versions") for(key in listOf("summary","base_version_id","operation")) metadata[key]?.let { projected[key] = it }
        if (table == "file_comments") {
            projected["comment_status"] = row["status"] ?: throw TowerError.Malformed("fresh comment status")
            projected["anchor"] = metadata["anchor"] ?: JsonNull
            val authored = currentActor != null && row.string("created_by_actor_id") == currentActor
            val moderate = rights?.bool("manage") ?: owner
            projected["can_edit"] = JsonPrimitive(canWrite && (authored || moderate))
            projected["can_delete"] = JsonPrimitive(canWrite && (authored || moderate))
            projected["can_resolve"] = JsonPrimitive(canWrite && row.string("parent_comment_id") == null)
        }
        if(table == "canvases") {
            projected["visibility"] = jsonObjectOf("mode" to row.string("visibility_mode"))
            projected["can_manage"] = JsonPrimitive(rights?.bool("manage") ?: owner)
        }
        guard(); JsonObject(row + projected)
    }
    internal suspend fun fileCommentPermissions(row: JsonObject,snapshot: FreshCoreDocumentProjection? = null): JsonObject = withContext(Dispatchers.IO) {
        val context = snapshot ?: projection()
        if(context.boundary != boundary) throw TowerError.Malformed("fresh file permission boundary")
        val graph = context.graph
        if(graph.string("workspace_id") != boundary.workspaceId || graph.string("app_npub") != boundary.appNpub) throw TowerError.Malformed("fresh file permission graph")
        val actor = context.authority.members.firstOrNull { it.npub == boundary.signerNpub }?.actorId
        val resource = graph.objects("resources")?.firstOrNull { it.string("id") == row.string("container_id") } ?: throw TowerError.Malformed("fresh file permission resource")
        val owner = resource.string("owner_actor_id")?.let { it == actor } == true
        val rights = resource.obj("effective_permissions")
        val write = rights?.bool("write") ?: owner
        val manage = rights?.bool("manage") ?: owner
        guard()
        // Older graph contracts expose only ownership; never infer write from read access.
        jsonObjectOf("can_read" to true,"can_comment" to write,"can_resolve_any" to write,"can_edit_source" to write,"can_moderate" to manage)
    }

    /** New immutable bytes for exactly this live record. Stable mutation identity makes prepare/upload safe to retry. */
    suspend fun putObject(table: String, id: String, bytes: ByteArray, type: String, name: String, mutationId: String): JsonObject = withContext(Dispatchers.IO) {
        require(table in setOf("files","doc_recovery_versions","private_document_uploads")); table(table); uuid(id); uuid(mutationId)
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
        if (bytes.size.toLong() != size || Sha256Hex.of(bytes) != sha256) throw DocumentBodyError.Integrity
        bytes
    }

    /** Durable exact transaction bytes survive lost replies and SQLite reopen. No stale row/version is rebased. */
    suspend fun transaction(key: String, input: JsonObject, ops: suspend () -> List<JsonObject>): JsonObject = withContext(Dispatchers.IO) {
        guard()
        val storageKey = "documents:$key"
        val fingerprint = Sha256Hex.of(input.toString().toByteArray())
        var saved = intents.load(boundary, storageKey)
        guard()
        if (saved == null) {
            val graph = json("GET", "/resources/graph")
            if(graph.string("workspace_id") != boundary.workspaceId || graph.string("app_npub") != boundary.appNpub || graph.string("access_revision")?.matches(Regex("0|[1-9][0-9]{0,18}")) != true) throw TowerError.Malformed("fresh document transaction graph")
            val operations = ops()
            require(operations.size in 1..100)
            val body = jsonObjectOf("client_mutation_id" to UUID.randomUUID().toString(), "expected_access_revision" to graph.string("access_revision"),"ops" to operations)
            val next = jsonObjectOf("fingerprint" to fingerprint,"body" to body).toString()
            guard()
            if (!intents.compareAndSet(boundary,storageKey,null,next)) throw TowerError.Http(409,"fresh_document_intent_conflict",null)
            saved = next
        }
        val intent = parseJsonObject(saved.toByteArray(), "fresh document intent")
        if (intent.string("fingerprint") != fingerprint) throw TowerError.Http(409,"fresh_document_intent_reused",null)
        var body = intent.obj("body") ?: throw TowerError.Malformed("fresh document intent body")
        val result = try { json("POST","/resources/transaction",body) } catch(e: TowerError.Http) {
            // Only this definitive pre-write refusal permits changing the access pin. Unknown outcomes replay exact bytes.
            if(e.status != 409 || e.code != "resource_access_conflict") throw e
            val graph = json("GET","/resources/graph")
            if(graph.string("workspace_id") != boundary.workspaceId || graph.string("app_npub") != boundary.appNpub) throw TowerError.Malformed("fresh document retry graph")
            val revision = graph.string("access_revision") ?: throw TowerError.Malformed("fresh document access pin")
            body = JsonObject(body + ("expected_access_revision" to JsonPrimitive(revision)))
            val replacement = jsonObjectOf("fingerprint" to fingerprint,"body" to body).toString()
            guard()
            if(!intents.compareAndSet(boundary,storageKey,saved,replacement)) throw TowerError.Http(409,"fresh_document_intent_conflict",null)
            guard(); json("POST","/resources/transaction",body)
        }
        guard(); result
    }
    fun rowOperation(table: String, id: String, data: JsonObject, container: String?, version: String = "0"): JsonObject {
        val columns = manifest.obj("tables")!!.obj(table(table))!!.obj("columns")!!
        require(data.keys.all { it in columns }) { "Unsupported document columns" }
        require(data.string("id") == null || data.string("id") == id)
        uuid(id); container?.let(::uuid)
        require(Regex("0|[1-9][0-9]{0,18}").matches(version))
        val encoded = JsonObject((data - "id").mapValues { (key,value) ->
            if(columns.obj(key)?.string("type") == "bigint" && value != JsonNull) {
                val number = flexibleLong(value) ?: throw TowerError.Malformed("fresh document bigint $key")
                JsonPrimitive(number.toString())
            } else value
        })
        return jsonObjectOf("kind" to if(version == "0") "row_insert" else "row_update", "table" to table,"key" to id,
            "expected_row_version" to version,"data" to encoded, *listOfNotNull(container?.let { "container_id" to it }).toTypedArray())
    }

    /** Allocate a stable app-owned uploading head before the native prepare call. Retrying uses the same context. */
    suspend fun begin(context: FreshCoreDocumentContext, channelId: String, name: String, contentType: String, metadata: JsonObject = JsonObject(emptyMap())) {
        require(context.boundary == boundary && context.table in setOf("docs","files"))
        val data = jsonObjectOf("id" to context.recordId,(if(context.table == "docs") "title" else "display_name") to name,
            "storage_object_id" to null,"content_type" to contentType,"sha256_hex" to "","size_bytes" to 0,
            "current_version_id" to null,"content_state" to "uploading","metadata_json" to metadata.toString())
        transaction("begin:${context.clientMutationId}",jsonObjectOf("table" to context.table,"container" to channelId,"data" to data)) {
            listOf(rowOperation(context.table,context.recordId,data,channelId))
        }
    }
}
