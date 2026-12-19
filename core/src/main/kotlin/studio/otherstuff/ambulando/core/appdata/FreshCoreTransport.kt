package studio.otherstuff.ambulando.core.appdata

import studio.otherstuff.ambulando.core.workspaces.sitePath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import studio.otherstuff.ambulando.core.crypto.NIP98
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.util.UUID

/**
 * Ambulando's fresh-install compatibility seam. Existing TowerAPI codecs, local reads and durable outboxes keep
 * their interface; only this explicitly selected transport translates app meaning into generic core requests.
 * The supplied client MUST use the underlying network transport, never this adapter (which would recurse).
 */
class FreshCoreTransport(
    private val client: TowerClient,
    val boundary: WorkspaceBoundary,
    private val backend: CoreBackendApi,
    schemaJson: String,
    private val currentBoundary: suspend () -> WorkspaceBoundary?,
    private val intents: FreshCoreIntentStore,
) : HttpTransport {
    private val base = "/api/v5/workspaces/${boundary.workspaceId}/apps/${boundary.appNpub}"
    private val legacy = TowerAPI.base(boundary.workspaceId)
    private val privateProjection = FreshCorePersonalProjection(schemaJson, boundary)
    private val manifest: JsonObject
    private val profile: String
    private val signer: EventSigner
    init {
        require(client.origin.url == boundary.origin && TowerOrigin(boundary.origin).url == boundary.origin)
        require(isUUID(boundary.workspaceId) && boundary.workspaceId == boundary.workspaceId.lowercase())
        require(AppDataKeys.isAppNpub(boundary.appNpub))
        require(backend.boundary == CoreBackendBoundary(boundary.origin, boundary.signerNpub))
        val bundle = parseJsonObject(schemaJson.toByteArray(), "fresh schema")
        require(bundle.string("contract") == "org.ambulando.schema.v1" && bundle.string("deployment_mode") == "fresh_app")
        manifest = bundle.obj("manifest") ?: throw TowerError.Malformed("fresh schema")
        require(AppSchemaManifestDigest.of(manifest.toString()) == bundle.string("manifest_sha256"))
        profile = (manifest["version"] as? JsonPrimitive)?.content?.takeIf { Regex("[1-9][0-9]{0,8}").matches(it) }
            ?: throw TowerError.Malformed("fresh schema version")
        val inner = requireNotNull(client.signer)
        signer = EventSigner { template ->
            guard(); val event = inner.sign(template); guard()
            if (NostrKeys.npub(event.pubkey) != boundary.signerNpub) throw TowerError.Malformed("fresh signer changed")
            event
        }
    }
    private suspend fun guard() {
        currentCoroutineContext().ensureActive()
        if (currentBoundary() != boundary) throw TowerError.Malformed("fresh boundary changed")
    }
    private fun failure(status: Int, code: String) = HttpResponse(status, jsonObjectOf("code" to code).toString().toByteArray())
    private fun response(value: JsonObject) = HttpResponse(200, value.toString().toByteArray())
    private fun uuid(value: String): String {
        if (!isUUID(value) || value != value.lowercase()) throw TowerError.UnsafePath
        return value
    }
    private fun stable(kind: String, request: String) = UUID.nameUUIDFromBytes("${boundary.id}|$kind|$request".toByteArray()).toString()
    private suspend fun generic(method: String, suffix: String, body: JsonObject? = null): JsonObject {
        guard()
        // Closed construction: no caller-supplied URL, query, Authorization, app header or legacy path escapes.
        require(suffix == "/resources/graph" || suffix == "/resources/transaction" || suffix == "/sync" ||
            Regex("/tables/[a-z][a-z0-9_]*/(?:query|rows/[A-Za-z0-9._:-]{1,128})").matches(suffix))
        val url = boundary.origin + base + suffix
        val bytes = body?.toString()?.toByteArray()
        val requestSigner = studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceGuard.checkUrl(
            client, url, method, bytes, boundary, signer,
        )
        val auth = NIP98.authorization(url, method, bytes, requestSigner)
        guard()
        val r = client.transport.send(HttpRequest(method, url, mapOf("Authorization" to auth, "Accept" to "application/json",
            "Content-Type" to "application/json", AppDataApi.PROFILE_HEADER to profile), bytes))
        guard()
        if (r.status !in 200..299) throw TowerError.Http(r.status, parseJsonObjectOrNull(r.body)?.string("code"), "fresh core")
        if (r.body.size > 8_388_608) throw TowerError.Malformed("fresh response size")
        return parseJsonObject(r.body, "fresh core")
    }
    private suspend fun authority() = backend.authority(boundary.workspaceId)
    private suspend fun graph(): JsonObject {
        val result = generic("GET","/resources/graph")
        if (result.string("workspace_id") != boundary.workspaceId || result.string("app_npub") != boundary.appNpub) throw TowerError.Malformed("fresh graph boundary")
        return result
    }
    private fun parent(graph: JsonObject, id: String): String? {
        val resource = (graph.objects("resources") ?: throw TowerError.Malformed("fresh graph resources")).firstOrNull { it.string("id") == id }
            ?: graph.objects("ancestor_links")?.firstOrNull { it.string("id") == id } ?: throw TowerError.Malformed("fresh resource missing")
        return resource.string("parent_resource_id")
    }
    private suspend fun materialize(table: String, row: JsonObject, members: CoreAuthoritySnapshot? = null, resourceGraph: JsonObject? = null): JsonObject {
        if (row.string("workspace_id") != boundary.workspaceId) throw TowerError.Malformed("fresh row boundary")
        val directory = members ?: authority()
        val state = JsonPrimitive(if (row.string("deleted_at") != null) "deleted" else if (row.string("archived_at") != null) "archived" else "active")
        if (privateProjection.supports(table)) {
            val actor = directory.members.singleOrNull { it.npub == boundary.signerNpub }?.actorId
                ?: throw TowerError.Malformed("fresh private actor")
            return JsonObject(privateProjection.project(table, row, actor) + ("record_state" to state))
        }
        val declaration = manifest.obj("tables")?.obj(table) ?: throw TowerError.Malformed("fresh row table")
        if(declaration.obj("policy")?.string("mode") != "container") throw TowerError.Malformed("fresh row policy")
        val key = row.string("id") ?: throw TowerError.Malformed("fresh row key")
        when (declaration.obj("columns")?.obj("id")?.string("type")) {
            "uuid" -> uuid(key)
            "text" -> if (!AppDataKeys.SAFE_ID.matches(key) || key.length > (declaration.obj("columns")!!.obj("id")!!["max_len"]?.jsonPrimitive?.intOrNull ?: 128)) throw TowerError.Malformed("fresh row text key")
            else -> throw TowerError.Malformed("fresh row key declaration")
        }
        AppDataRow(row)
        val hierarchy = resourceGraph ?: graph()
        val container = row.string("container_id")?.let(::uuid) ?: throw TowerError.Malformed("fresh row container")
        val structural = when (table) {
            "scopes" -> mapOf("parent_scope_id" to (parent(hierarchy,container)?.let(::JsonPrimitive) ?: JsonNull))
            "channels" -> mapOf("scope_id" to JsonPrimitive(parent(hierarchy,container) ?: if(row.string("kind") == "dm")
                FreshCoreCanonicalIds.directMessageScope(boundary.workspaceId,boundary.appNpub,boundary.signerNpub)
                else throw TowerError.Malformed("fresh channel parent")))
            "threads","messages","tasks","task_comments","docs","files","file_folders" -> mapOf("channel_id" to JsonPrimitive(container),
                "scope_id" to (parent(hierarchy,container)?.let(::JsonPrimitive) ?: JsonNull))
            else -> emptyMap()
        }
        fun npub(key: String) = directory.members.firstOrNull { it.actorId == row.string(key) }?.npub
        val metadata = row.string("metadata_json")?.let { parseJsonObjectOrNull(it.toByteArray()) } ?: JsonObject(emptyMap())
        return JsonObject(row + structural + mapOf(
            "metadata" to JsonObject(metadata + listOfNotNull(row["client_record_id"]?.let { "client_record_id" to it }, row["status"]?.let { "comment_status" to it }).toMap()),
            "sender_npub" to (npub("created_by_actor_id")?.let(::JsonPrimitive) ?: JsonNull),
            "created_by_actor_npub" to (npub("created_by_actor_id")?.let(::JsonPrimitive) ?: JsonNull),
            "assigned_to_npub" to (npub("assigned_to_actor_id")?.let(::JsonPrimitive) ?: JsonNull),
            "can_write" to (hierarchy.objects("resources")?.singleOrNull {it.string("id")==container}?.obj("effective_permissions")?.get("write") ?: JsonPrimitive(false)),
            "can_manage" to (hierarchy.objects("resources")?.singleOrNull {it.string("id")==container}?.obj("effective_permissions")?.get("manage") ?: JsonPrimitive(false)),
            "record_state" to JsonPrimitive(if (row.string("deleted_at") != null) "deleted" else if (row.string("archived_at") != null) "archived" else "active")))
    }
    private suspend fun read(table: String, key: String): JsonObject {
        columns(table)
        val value = generic("GET", "/tables/$table/rows/${uuid(key)}").obj("row") ?: throw TowerError.Malformed("fresh row")
        if (value.string("id") != key) throw TowerError.Malformed("fresh row key")
        return materialize(table,value)
    }
    private suspend fun query(table: String, column: String? = null, value: String? = null, after: String? = null, limit: Int = 200): JsonObject {
        columns(table)
        val hierarchy = graph()
        // Structural scope is app meaning derived from resource parents, never a duplicate mutable row column.
        val scanScope = table == "channels" && column == "scope_id"
        val where = if (column == null || scanScope) emptyList() else listOf(jsonObjectOf("column" to (if (column == "channel_id") "container_id" else column), "op" to "eq", "value" to value))
        val members = authority()
        var cursor = after
        val seen = HashSet<String>()
        repeat(100) {
            val result = generic("POST", "/tables/$table/query", jsonObjectOf("where" to where, "order" to listOf(jsonObjectOf("column" to "id", "direction" to "asc")), "limit" to limit, "after" to cursor))
            if (graph().string("access_revision") != hierarchy.string("access_revision")) throw TowerError.Http(409,"reset_required",null)
            val rows = result.objects("rows") ?: throw TowerError.Malformed("fresh query")
            val more = result.bool("has_more") ?: throw TowerError.Malformed("fresh query more")
            val next = result.string("after")
            if (more && (next == null || !seen.add(next)) || !more && next != null) throw TowerError.Malformed("fresh query cursor")
            val mapped = rows.map { materialize(table,it,members,hierarchy) }.filter { !scanScope || it.string("scope_id") == value }
            if (mapped.isNotEmpty() || !more) return JsonObject(result + ("rows" to JsonArray(mapped)))
            cursor = next
        }
        throw TowerError.ListLimitReached("fresh scoped channels")
    }
    private fun columns(table: String) = manifest.obj("tables")?.obj(table)?.obj("columns") ?: throw TowerError.Malformed("fresh table")
    private fun data(table: String, values: JsonObject): JsonObject {
        val allowed = columns(table)
        return JsonObject(values.filterKeys { it in allowed && it != "id" })
    }
    private fun op(table: String, key: String, values: JsonObject, container: String?, version: String = "0", delete: Boolean = false): JsonObject =
        jsonObjectOf("kind" to if (delete) "row_delete" else if (version == "0") "row_insert" else "row_update", "table" to table,
            "key" to uuid(key), "expected_row_version" to version, *listOfNotNull(
                if (!delete) "data" to data(table, values) else null,
                if (version == "0" && container != null) "container_id" to uuid(container) else null).toTypedArray())
    private fun resource(id: String, parent: String?) = jsonObjectOf("kind" to "resource_create", "resource_id" to uuid(id),
        "parent_resource_id" to parent?.let(::uuid), "inherit_permissions" to if (parent == null) emptyList<String>() else listOf("read", "write", "manage"))

    /** Freeze before dispatch. Unknown outcomes replay exact bytes; only a definitive pre-write access conflict may refresh its pin. */
    private suspend fun transact(key: String, input: JsonObject, prepare: suspend () -> List<JsonObject>): JsonObject {
        guard()
        val storageKey = Sha256Hex.of(key)
        val fingerprint = Sha256Hex.of(input.toString())
        var saved = intents.load(boundary, storageKey)
        guard()
        if (saved == null) {
            val graph = generic("GET", "/resources/graph")
            if (graph.string("workspace_id") != boundary.workspaceId || graph.string("app_npub") != boundary.appNpub) throw TowerError.Malformed("fresh graph boundary")
            val revision = graph.string("access_revision")?.takeIf { Regex("(0|[1-9][0-9]{0,18})").matches(it) } ?: throw TowerError.Malformed("fresh access revision")
            val body = jsonObjectOf("client_mutation_id" to stable("mutation", key), "expected_access_revision" to revision, "ops" to prepare())
            val encoded = jsonObjectOf("fingerprint" to fingerprint, "body" to body).toString()
            guard()
            if (!intents.compareAndSet(boundary, storageKey, null, encoded)) saved = intents.load(boundary, storageKey) else saved = encoded
        }
        guard()
        val intent = saved?.let { parseJsonObject(it.toByteArray(), "fresh intent") } ?: throw TowerError.Malformed("fresh intent CAS")
        if (intent.string("fingerprint") != fingerprint) throw TowerError.Http(409, "fresh_intent_reused", null)
        var transaction = intent.obj("body") ?: throw TowerError.Malformed("fresh intent")
        val result = try { generic("POST", "/resources/transaction", transaction) } catch (error: TowerError.Http) {
            if (error.status != 409 || error.code != "resource_access_conflict") throw error
            // This exact server rejection precedes all writes/receipt creation. Refresh only its access pin;
            // row CAS, resource IDs and the frozen durable signature remain unchanged.
            val graph = generic("GET", "/resources/graph")
            if (graph.string("workspace_id") != boundary.workspaceId || graph.string("app_npub") != boundary.appNpub) throw TowerError.Malformed("fresh graph boundary")
            val revision = graph.string("access_revision")?.takeIf { Regex("(0|[1-9][0-9]{0,18})").matches(it) } ?: throw TowerError.Malformed("fresh access revision")
            transaction = JsonObject(transaction + ("expected_access_revision" to JsonPrimitive(revision)))
            val refreshed = jsonObjectOf("fingerprint" to fingerprint,"body" to transaction).toString()
            guard()
            if (!intents.compareAndSet(boundary,storageKey,saved,refreshed)) throw TowerError.Http(409,"fresh_intent_conflict",null)
            generic("POST", "/resources/transaction", transaction)
        }
        if (result.string("status") != "committed" || result.string("client_mutation_id") != stable("mutation", key)) throw TowerError.Malformed("fresh receipt")
        return result
    }
    private suspend fun receipt(result: JsonObject, table: String, id: String): JsonObject {
        val row = result.objects("results")?.firstOrNull { it.string("table") == table && (it.string("key") == id || it.obj("row")?.string("id") == id) }?.obj("row")
            ?: throw TowerError.Malformed("fresh transaction row")
        if (row.string("id") != id) throw TowerError.Malformed("fresh receipt key")
        return materialize(table,row)
    }
    override suspend fun send(request: HttpRequest): HttpResponse = withContext(Dispatchers.IO) {
        guard()
        val url = request.url.toHttpUrlOrNull() ?: throw TowerError.UnsafePath
        if ("${url.scheme}://${url.host}" + (if (url.port == 443 && url.scheme == "https") "" else ":${url.port}") != boundary.origin || url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) throw TowerError.UnsafePath
        if (request.header(TowerClient.APP_NPUB_HEADER)?.let { it != boundary.appNpub } == true) throw TowerError.UnsafePath
        try {
            route(request, url.encodedPath, url.queryParameterNames.associateWith { name ->
                if (url.queryParameterValues(name).size != 1) throw TowerError.UnsafePath
                url.queryParameter(name)!!
            })
        } catch (error: TowerError.Http) { failure(error.status, error.code ?: "fresh_core_unavailable") }
    }
    private suspend fun route(request: HttpRequest, path: String, q: Map<String,String>): HttpResponse {
        val method = request.method
        // TowerClient must resolve workspace protection before it signs a v4 create.
        if (method == "GET" && (path == "$legacy/sync-encryption" || path == "$legacy/encryption/state") && q.isEmpty() && request.body == null)
            return client.transport.send(request)
        if (path == boundary.sitePath()) {
            val allowed = when (method) {
                "GET" -> q["visibility"] == "private" && q["owner_npub"] == boundary.signerNpub &&
                    q.keys.all { it in setOf("visibility","owner_npub","limit","offset") }
                "POST" -> {
                    val body = request.body?.let(::parseJsonObjectOrNull) ?: throw TowerError.UnsafePath
                    val link = Json.decodeFromJsonElement<studio.otherstuff.ambulando.core.workspaces.SiteLink>(body.getValue("data"))
                    q.isEmpty() && link.workspace == boundary.workspaceId && body == link.create(boundary.signerNpub)
                }
                else -> false
            }
            if (!allowed || request.header(TowerClient.APP_NPUB_HEADER) != boundary.appNpub) throw TowerError.UnsafePath
            return client.transport.send(request)
        }
        if (method != "GET" && q.keys.any { it != "row_version" }) return failure(501,"fresh_query_unsupported")
        if (method == "GET" && (path == TowerAPI.WORKSPACES_PATH || path == legacy)) {
            val w = backend.read(boundary.workspaceId)
            val workspace = jsonObjectOf("identity" to jsonObjectOf("workspace_id" to w.workspaceId, "app_npub" to boundary.appNpub,
                "workspace_owner_npub" to w.ownerNpub, "workspace_service_npub" to w.namespaceNpub, "tower_service_npub" to w.serviceNpub),
                "label" to w.name, "tower_base_url" to boundary.origin, "membership" to jsonObjectOf("role" to authority().members.firstOrNull { it.npub == boundary.signerNpub }?.role))
            return response(if (path == legacy) jsonObjectOf("workspace" to workspace) else jsonObjectOf("workspaces" to listOf(workspace), "next_cursor" to null))
        }
        if (!path.startsWith("$legacy/")) throw TowerError.UnsafePath
        val p = path.removePrefix("$legacy/").split('/')
        val input = request.body?.let { if (it.size > 1_000_000) throw TowerError.Malformed("fresh request size"); parseJsonObject(it, "fresh request") } ?: JsonObject(emptyMap())
        if (method == "GET" && p == listOf("me")) {
            val me = authority().members.firstOrNull { it.npub == boundary.signerNpub } ?: return failure(403,"unavailable")
            return response(jsonObjectOf("actor" to jsonObjectOf("actor_id" to me.actorId,"npub" to me.npub,"kind" to me.kind),
                "identity" to jsonObjectOf("workspace_id" to boundary.workspaceId,"app_npub" to boundary.appNpub),"fresh_app" to true,
                "membership" to jsonObjectOf("role" to me.role),"permissions" to if (me.role == "owner") listOf("scope.create","channel.create","scope.manage","channel.manage","workspace.manage") else emptyList<String>()))
        }
        if (method == "GET" && p == listOf("members")) return response(jsonObjectOf("members" to authority().members.map {
            jsonObjectOf("actor" to jsonObjectOf("actor_id" to it.actorId, "npub" to it.npub, "kind" to it.kind), "role" to it.role)
        }))
        if (method == "GET") {
            if (p.size == 2 && p[0] in setOf("tasks", "messages", "threads", "scopes", "channels")) return response(jsonObjectOf(p[0].dropLast(1) to read(p[0], p[1])))
            val spec = when {
                p == listOf("scopes") -> Triple("scopes", null, null)
                p.size == 3 && p[0] == "scopes" && p[2] == "channels" -> Triple("channels", "scope_id", uuid(p[1]))
                p.size == 3 && p[0] == "channels" && p[2] in setOf("messages", "threads", "tasks") -> Triple(p[2], "channel_id", uuid(p[1]))
                p.size == 3 && p[0] == "tasks" && p[2] == "comments" -> Triple("task_comments", "task_id", uuid(p[1]))
                else -> null
            }
            if (spec != null) {
                if (q.keys.any { it !in setOf("limit","cursor","thread_id","include_archived") }) return failure(501,"fresh_query_unsupported")
                // Thread filter has its own schema index; verify channel after reading rather than combining unindexed predicates.
                val thread = q["thread_id"]?.let(::uuid)
                val page = query(spec.first, if (thread != null && spec.first == "messages") "thread_id" else spec.second,
                    thread ?: spec.third, q["cursor"], q["limit"]?.toIntOrNull()?.coerceIn(1,200) ?: 200)
                val rows = page.objects("rows")!!
                if (spec.second == "channel_id" && rows.any { it.string("channel_id") != spec.third }) throw TowerError.Malformed("fresh channel boundary")
                val key = if (spec.first == "task_comments") "comments" else spec.first
                return response(jsonObjectOf(key to rows, "next_cursor" to page["after"], "has_more" to page["has_more"]))
            }
        }
        if (method == "POST" && (p == listOf("scopes") || p.size == 3 && p[0] == "scopes" && p[2] == "channels")) {
            val table = if (p.size == 1) "scopes" else "channels"
            // Existing management forms are confirmed online and deliberately carry no retry key. Allocate once
            // for this invocation; their existing attempted/recover flow handles an unknown outcome.
            val requestId = input.string("client_request_id") ?: input.string("id") ?: UUID.randomUUID().toString()
            if (table=="channels" && (input.string("kind") == "dm" || "participant_npubs" in input)) return failure(501,"fresh_dm_unsupported")
            val id = input.string("id")?.let(::uuid) ?: stable(table,requestId)
            val parent = if (table == "channels") uuid(p[1]) else input.string("parent_scope_id")?.let(::uuid)
            val managedInput = JsonObject(input + ("metadata_json" to JsonPrimitive((input.obj("metadata") ?: JsonObject(emptyMap())).toString())))
            val values = JsonObject(managedInput + if (table == "channels") mapOf("scope_id" to JsonPrimitive(parent!!), "kind" to (input["kind"] ?: JsonPrimitive("channel"))) else mapOf("kind" to (input["kind"] ?: JsonPrimitive("project"))))
            val result = transact("create:$table:$requestId", input) {
                val grants = input.objects("grants") ?: emptyList()
                val mapped = grants.map { grant ->
                    val type = grant.string("principal_type") ?: throw TowerError.Malformed("fresh grant")
                    val principal = grant.string("principal_id") ?: throw TowerError.Malformed("fresh grant")
                    val access = grant.string("access_level") ?: throw TowerError.Malformed("fresh grant")
                    if (type !in setOf("actor","group") || access !in setOf("view","contribute","manage")) throw TowerError.Malformed("fresh grant")
                    jsonObjectOf("principal_type" to type,"principal_id" to uuid(principal),"read" to true,"write" to (access != "view"),"manage" to (access == "manage"))
                }
                // Explicit initial channel grants do not inherit additional scope readers.
                val placement = if (table == "channels") JsonObject(resource(id,parent) + ("inherit_permissions" to JsonArray(emptyList()))) else resource(id,parent)
                listOf(placement, op(table,id,values,id)) + if (mapped.isEmpty()) emptyList() else listOf(jsonObjectOf(
                    "kind" to "resource_grants","resource_id" to id,"expected_revision" to "1","grants" to mapped))
            }
            return response(jsonObjectOf(table.dropLast(1) to receipt(result,table,id)))
        }
        if (method == "POST" && p.size == 3 && p[0] == "channels" && p[2] == "messages") return sendMessage(uuid(p[1]), input)
        if (method == "POST" && p.size == 3 && p[0] == "channels" && p[2] == "tasks") {
            read("channels",p[1]); val requestId = input.string("client_request_id") ?: return failure(422,"fresh_durable_request_id_required")
            val id = stable("tasks",requestId)
            val values = taskValues(input)
            val result = transact("task:$requestId",input) { listOf(op("tasks",id,values,p[1])) }
            return response(jsonObjectOf("task" to receipt(result,"tasks",id)))
        }
        if (method == "POST" && p.size == 3 && p[0] == "tasks" && p[2] == "comments") {
            val task = read("tasks",p[1]); val requestId = input.obj("metadata")?.string("client_record_id") ?: return failure(422,"fresh_durable_request_id_required")
            val id = uuid(requestId)
            val values = JsonObject(input + mapOf("task_id" to JsonPrimitive(p[1]), "channel_id" to task.getValue("channel_id"),"scope_id" to task.getValue("scope_id"),
                "client_record_id" to JsonPrimitive(id),"status" to JsonPrimitive("open"),"metadata_json" to JsonPrimitive((input.obj("metadata") ?: JsonObject(emptyMap())).toString())))
            val result = transact("comment:$requestId",input) {
                val body=input.string("body") ?: throw TowerError.Malformed("comment body")
                val metadata=FreshCoreCommentProtocol.prepare(boundary,"task_comments",p[1],task.string("channel_id")!!,id,"1",body,input.obj("metadata") ?: JsonObject(emptyMap()),input["mentions"] ?: input.obj("metadata")?.get("mentions"),signer)
                listOf(op("task_comments",id,JsonObject(values+("metadata_json" to JsonPrimitive(metadata.toString()))),task.string("channel_id")))
            }
            return response(jsonObjectOf("comment" to receipt(result,"task_comments",id)))
        }
        if (p.size in 2..3 && p[0] == "tasks" && (method == "PATCH" && p.size == 2 || method == "DELETE" && p.size == 2 || method == "POST" && p.getOrNull(2) == "state")) {
            val current = read("tasks",p[1]); val version = input["row_version"]?.let { (it as? JsonPrimitive)?.content } ?: q["row_version"] ?: current["row_version"]?.jsonPrimitive?.content ?: throw TowerError.Malformed("fresh task version")
            val key = "task-edit:${p[1]}:$method:$version:${Sha256Hex.of(input.toString())}"
            val values = taskValues(input)
            val result = transact(key,input) { listOf(op("tasks",p[1],values,null,version,method == "DELETE")) }
            return response(jsonObjectOf("task" to receipt(result,"tasks",p[1])))
        }
        return failure(501,"fresh_operation_unsupported")
    }
    private suspend fun taskValues(input: JsonObject): JsonObject {
        val unsupported = input.keys - columns("tasks").keys - setOf("assigned_to_npub","metadata","row_version")
        if (unsupported.isNotEmpty()) throw TowerError.Http(501,"fresh_task_fields_unsupported",null)
        val values = input.toMutableMap()
        if ("assigned_to_npub" in input) {
            val npub = input.string("assigned_to_npub")
            values["assigned_to_actor_id"] = if (npub == null) JsonNull else JsonPrimitive(authority().members.firstOrNull { it.npub == npub }?.actorId ?: throw TowerError.Http(422,"fresh_assignee_unavailable",null))
        }
        input.obj("metadata")?.let { values["metadata_json"] = JsonPrimitive(it.toString()) }
        return JsonObject(values)
    }
    private suspend fun sendMessage(channelId: String, input: JsonObject): HttpResponse {
        if (input.obj("metadata")?.get("agent_direct_recipient_npub") != null || input.obj("metadata")?.get("attachments") != null || input["attachments"] != null || input.objects("mentions")?.isNotEmpty() == true) return failure(501,"fresh_message_metadata_unsupported")
        val requestId = input.string("client_request_id") ?: return failure(422,"fresh_durable_request_id_required")
        val id = stable("message",requestId)
        val threadId = input.string("thread_id")?.let(::uuid) ?: stable("thread",requestId)
        val channel = read("channels",channelId)
        val scope = channel.string("scope_id") ?: throw TowerError.Malformed("fresh channel scope")
        val body = input.string("body") ?: return failure(422,"fresh_message_body_required")
        val result = transact("message:$requestId",input) {
            val original = input.obj("message_signature")?.obj("nostr_event") ?: throw TowerError.Malformed("durable message signature")
            val sourceEvent = try { WireJson.decodeFromString<NostrEvent>(original.toString()) } catch (_: Exception) { throw TowerError.Malformed("durable message signature") }
            val expectedTags = listOf(listOf("protocol","flightdeck_pg_message_instruction"),listOf("workspace_id",boundary.workspaceId),listOf("channel_id",channelId)) +
                (input.string("thread_id")?.let { listOf(listOf("thread_id",it)) } ?: emptyList())
            if (sourceEvent.kind != 33358 || expectedTags.any { expected -> sourceEvent.tags.filter { it.firstOrNull() == expected[0] } != listOf(expected) } || !SignatureVerifier.verify(sourceEvent)) throw TowerError.Malformed("durable message signature")
            if (original.string("content") != body || NostrKeys.npub(original.string("pubkey") ?: "") != boundary.signerNpub) throw TowerError.Malformed("durable message signer")
            val createdAt = flexibleLong(original["created_at"]) ?: throw TowerError.Malformed("durable message time")
            val tags = listOf(listOf("protocol","flightdeck_pg_message_instruction"),listOf("workspace_id",boundary.workspaceId),listOf("app_npub",boundary.appNpub),
                listOf("record_id",id),listOf("channel_id",channelId),listOf("thread_id",threadId))
            val signed = signer.sign(NostrEventTemplate(33358,tags,body,createdAt))
            val ops = mutableListOf<JsonObject>()
            val root = if (input.string("thread_id") == null) id else read("threads",threadId).string("source_message_id")
            if (input.string("thread_id") == null) ops += op("threads",threadId,jsonObjectOf("scope_id" to scope,"channel_id" to channelId,"source_message_id" to id),channelId)
            ops += op("messages",id,jsonObjectOf("scope_id" to scope,"channel_id" to channelId,"thread_id" to threadId,"thread_source_message_id" to root,
                "body" to body,"client_request_id" to requestId,"instruction_event_json" to signed.toJson(),"metadata_json" to (input.obj("metadata") ?: JsonObject(emptyMap())).toString()),channelId)
            ops
        }
        return response(jsonObjectOf("message" to receipt(result,"messages",id),"replayed" to result["replayed"],
            "thread" to if (input.string("thread_id") == null) receipt(result,"threads",threadId) else null))
    }

    /** Existing local-store codecs can apply each complete page and persist this opaque cursor in their boundary. */
    suspend fun syncPage(cursor: String? = null, limit: Int = 200): FreshCoreSyncPage = withContext(Dispatchers.IO) {
        require(limit in 1..200)
        val before = graph()
        val result = generic("POST","/sync",jsonObjectOf("cursor" to cursor,"limit" to limit))
        if (result.bool("reset_required") == true) throw TowerError.Http(409,"reset_required",null)
        val members = authority()
        val hierarchy = graph()
        if (before.string("access_revision") != hierarchy.string("access_revision")) throw TowerError.Http(409,"reset_required",null)
        val rows = result.objects("rows") ?: throw TowerError.Malformed("fresh sync rows")
        val materialized = rows.map { entry ->
            val table = entry.string("logical_table") ?: throw TowerError.Malformed("fresh sync table")
            val row = entry.obj("row") ?: throw TowerError.Malformed("fresh sync row")
            FreshCoreSyncRow(table, materialize(table,row,members,hierarchy), entry.string("operation"))
        }
        guard()
        FreshCoreSyncPage(result.string("phase")?.takeIf { it in setOf("snapshot","delta") } ?: throw TowerError.Malformed("fresh sync phase"),materialized,
            result.string("cursor") ?: throw TowerError.Malformed("fresh sync cursor"),result.bool("has_more") ?: throw TowerError.Malformed("fresh sync more"), members, hierarchy)
    }
}

data class FreshCoreSyncRow(val table: String, val record: JsonObject, val operation: String?)
data class FreshCoreSyncPage(val phase: String, val rows: List<FreshCoreSyncRow>, val cursor: String, val hasMore: Boolean, val authority: CoreAuthoritySnapshot? = null, val graph: JsonObject? = null)

/** Reuse the exact authorized journal page graph for metadata-only document projection. */
fun FreshCoreSyncPage.documentProjection(boundary: WorkspaceBoundary): FreshCoreDocumentProjection =
    FreshCoreDocumentProjection(boundary, checkNotNull(authority), checkNotNull(graph))

/** One fresh-only composition shared by the host and actual backend integration tests.
 * Every adapter receives the original client and the same durable intent store. */
class FreshCoreComposition(
    client: TowerClient, boundary: WorkspaceBoundary, backend: CoreBackendApi, schema: String,
    currentBoundary: suspend () -> WorkspaceBoundary?, intents: FreshCoreIntentStore,
) {
    val journal = FreshCoreTransport(client,boundary,backend,schema,currentBoundary,intents)
    val documents = FreshCoreDocumentClient(client,boundary,backend,schema,currentBoundary,intents)
    private val docs = FreshCoreDocumentTransport(journal,documents)
    private val canvases = FreshCoreCanvasTransport(client,boundary,backend,schema,currentBoundary,intents,docs)
    private val tasks = FreshCoreTaskSurfaceTransport(client,boundary,backend,schema,currentBoundary,intents,canvases)
    private val personal = FreshCorePersonalTransport(client,boundary,backend,schema,currentBoundary,intents,tasks)
    private val storageDispatcher = object : HttpTransport {
        override suspend fun send(request: HttpRequest): HttpResponse {
            val path = runCatching { java.net.URI(request.url).rawPath }.getOrNull()
            return if (path?.startsWith("/api/v4/storage/") == true) docs.send(request) else personal.send(request)
        }
    }
    private val domains = FreshCoreDomainTransport(client,boundary,backend,schema,currentBoundary,intents,storageDispatcher)
    private val authority = FreshCoreAuthorityTransport(client,boundary,backend,schema,currentBoundary,intents,domains)
    val messaging = FreshCoreMessagingTransport(client,boundary,backend,schema,currentBoundary,intents,authority)
    val transfers = WorkspaceTransfers(documents,messaging)
    val transport: HttpTransport = messaging
}

typealias FreshCoreDocumentBegin = suspend (FreshCoreDocumentContext, String, String, String, JsonObject) -> Unit
