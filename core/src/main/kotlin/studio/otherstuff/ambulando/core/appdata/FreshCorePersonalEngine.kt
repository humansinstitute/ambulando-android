package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import studio.otherstuff.ambulando.core.crypto.NIP98
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.util.UUID

/** Shared app-owned mechanics for the optional fresh personal/task wrappers. Never accepts a network route from a caller. */
internal class FreshCorePersonalEngine(
    val client: TowerClient, val boundary: WorkspaceBoundary, val backend: CoreBackendApi, schemaJson: String,
    val currentBoundary: suspend () -> WorkspaceBoundary?, val intents: FreshCoreIntentStore,
) {
    val legacy = TowerAPI.base(boundary.workspaceId)
    private val manifest: JsonObject
    private val profile: String
    private val signer: EventSigner
    init {
        require(client.origin.url == boundary.origin && TowerOrigin(boundary.origin).url == boundary.origin)
        uuid(boundary.workspaceId); require(AppDataKeys.isAppNpub(boundary.appNpub))
        require(backend.boundary == CoreBackendBoundary(boundary.origin,boundary.signerNpub))
        val bundle = parseJsonObject(schemaJson.toByteArray(),"fresh personal schema")
        require(bundle.string("contract") == "org.ambulando.schema.v1" && bundle.string("deployment_mode") == "fresh_app")
        manifest = bundle.obj("manifest") ?: throw TowerError.Malformed("fresh manifest")
        require(AppSchemaManifestDigest.of(manifest.toString()) == bundle.string("manifest_sha256"))
        profile = manifest.getValue("version").jsonPrimitive.content
        val inner = requireNotNull(client.signer)
        signer = EventSigner { template ->
            guard(); val event = inner.sign(template); guard()
            if (NostrKeys.npub(event.pubkey) != boundary.signerNpub || !SignatureVerifier.verify(event)) throw TowerError.Malformed("fresh personal signer")
            event
        }
    }
    suspend fun guard() { currentCoroutineContext().ensureActive(); if (currentBoundary() != boundary) throw TowerError.Malformed("fresh personal boundary changed") }
    fun uuid(value: String): String = value.also { if (!isUUID(it) || it != it.lowercase()) throw TowerError.UnsafePath }
    fun stable(kind: String, key: String): String = UUID.nameUUIDFromBytes("${boundary.id}|fresh-personal|$kind|$key".toByteArray()).toString()
    fun input(request: HttpRequest): JsonObject = request.body?.let {
        if (it.size > 1_000_000) throw TowerError.Malformed("fresh personal request size")
        parseJsonObject(it,"fresh personal request")
    } ?: JsonObject(emptyMap())
    fun url(request: HttpRequest): HttpUrl {
        val u = request.url.toHttpUrlOrNull() ?: throw TowerError.UnsafePath
        val origin = "${u.scheme}://${u.host}" + if (u.port == 443 && u.scheme == "https") "" else ":${u.port}"
        if (origin != boundary.origin || u.username.isNotEmpty() || u.password.isNotEmpty() || u.fragment != null ||
            request.header(TowerClient.APP_NPUB_HEADER)?.let { it != boundary.appNpub } == true ||
            !(u.encodedPath == legacy || u.encodedPath.startsWith("$legacy/"))) throw TowerError.UnsafePath
        if (u.queryParameterNames.any { u.queryParameterValues(it).size != 1 }) throw TowerError.UnsafePath
        return u
    }
    fun fields(input: JsonObject, allowed: Set<String>) { if ((input.keys - allowed).isNotEmpty()) unsupported("fields") }
    fun unsupported(what: String): Nothing = throw TowerError.Http(501,"fresh_${what}_unsupported",null)
    fun response(body: JsonObject, status: Int = 200) = HttpResponse(status,body.toString().toByteArray())
    suspend fun directory(): List<JsonObject> {
        val response = request("GET",boundary.origin+"/api/v5/workspaces/${boundary.workspaceId}/authority",null,false)
        if(response.string("workspace_id") != boundary.workspaceId) throw TowerError.Malformed("fresh authority workspace")
        val members = response.objects("members") ?: throw TowerError.Malformed("fresh authority members")
        if(members.size > 1000 || members.map { it.string("actor_id") }.toSet().size != members.size || members.map { it.string("npub") }.toSet().size != members.size) throw TowerError.Malformed("fresh authority identities")
        members.forEach { uuid(it.string("actor_id") ?: throw TowerError.Malformed("fresh authority actor")) }
        return members
    }
    suspend fun actor(): String = directory().singleOrNull { it.string("npub") == boundary.signerNpub }?.string("actor_id") ?: throw TowerError.Http(403,"unavailable",null)
    suspend fun generic(method: String, suffix: String, body: JsonObject? = null): JsonObject {
        guard()
        require(suffix in setOf("/resources/graph","/resources/transaction","/batch") || method=="POST" && Regex("/resources/[a-f0-9-]{36}/move-preview").matches(suffix) || method=="GET" && Regex("/resources/[a-f0-9-]{36}/grants").matches(suffix) || Regex("/tables/[a-z][a-z0-9_]*/(query|rows/[a-f0-9-]{36})").matches(suffix))
        val url = "${boundary.origin}/api/v5/workspaces/${boundary.workspaceId}/apps/${boundary.appNpub}$suffix"
        return request(method,url,body,true)
    }
    private suspend fun request(method: String, url: String, body: JsonObject?, appProfile: Boolean): JsonObject {
        guard()
        val bytes = body?.toString()?.toByteArray()
        val requestSigner = studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceGuard.checkUrl(
            client, url, method, bytes, boundary, signer,
        )
        val auth = NIP98.authorization(url,method,bytes,requestSigner); guard()
        val r = client.transport.send(HttpRequest(method,url,mapOf("Authorization" to auth,"Accept" to "application/json","Content-Type" to "application/json") + if(appProfile) mapOf(AppDataApi.PROFILE_HEADER to profile) else emptyMap(),bytes))
        guard()
        if (r.status !in 200..299) throw TowerError.Http(r.status,parseJsonObjectOrNull(r.body)?.string("code"),"fresh personal")
        if (r.body.size > 8_388_608) throw TowerError.Malformed("fresh personal response size")
        return parseJsonObject(r.body,"fresh personal")
    }
    private fun table(table: String) = manifest.obj("tables")?.obj(table) ?: throw TowerError.Malformed("fresh personal table")
    suspend fun validate(table: String, row: JsonObject, owner: String? = null): JsonObject {
        uuid(row.string("id") ?: throw TowerError.Malformed("fresh personal id"))
        if (row.string("workspace_id") != boundary.workspaceId) throw TowerError.Malformed("fresh personal workspace")
        if (table(table).string("key_scope") == "actor" && row.string("created_by_actor_id") != (owner ?: actor())) throw TowerError.Malformed("fresh personal actor")
        AppDataRow(row) // exact decimal version validation
        return row
    }
    suspend fun graph(): JsonObject = generic("GET","/resources/graph").also {
        if (it.string("workspace_id") != boundary.workspaceId || it.string("app_npub") != boundary.appNpub) throw TowerError.Malformed("fresh personal graph")
    }
    suspend fun read(table: String, id: String): JsonObject = validate(table,generic("GET","/tables/$table/rows/${uuid(id)}").obj("row") ?: throw TowerError.Malformed("fresh personal row")).also {
        if (it.string("id") != id || it.string("deleted_at") != null) throw TowerError.Http(404,"unavailable",null)
    }
    suspend fun page(table: String, column: String? = null, value: JsonElement? = null, cursor: String? = null, limit: Int = 200): JsonObject {
        val spec = table(table)
        if (column != null && spec["indexes"]?.jsonArray?.none { it.jsonArray.firstOrNull()?.jsonPrimitive?.content == column } != false) throw TowerError.Malformed("fresh unindexed query")
        require(limit in 1..200)
        val owner = if (spec.string("key_scope") == "actor") actor() else null
        val index = if(column == null || column == "container_id") null else spec["indexes"]?.jsonArray?.map {it.jsonArray.map {v->v.jsonPrimitive.content}}?.filter {it.firstOrNull()==column}?.minByOrNull {it.size}
        val orderColumn = index?.getOrNull(1) ?: "id"
        val r = generic("POST","/tables/$table/query",jsonObjectOf("where" to if(column == null) emptyList<JsonObject>() else listOf(jsonObjectOf("column" to column,"op" to "eq","value" to value)),
            "order" to listOf(jsonObjectOf("column" to orderColumn,"direction" to "asc")),"limit" to limit,"after" to cursor))
        val rows = r.objects("rows") ?: throw TowerError.Malformed("fresh personal rows")
        val more = r.bool("has_more") ?: throw TowerError.Malformed("fresh personal more")
        val after = r.string("after")
        if (more && (after.isNullOrEmpty() || after == cursor) || !more && after != null) throw TowerError.Malformed("fresh personal cursor")
        rows.forEach { validate(table,it,owner); if(column != null && it[column] != value) throw TowerError.Malformed("fresh personal predicate") }
        if(rows.map { it.string("id") }.toSet().size != rows.size) throw TowerError.Malformed("fresh duplicate page row")
        if(owner != null && actor() != owner) throw TowerError.Malformed("fresh personal actor changed")
        return r
    }
    suspend fun sequenceRange(table:String,parentColumn:String,parent:String,after:Long,through:Long):List<JsonObject> {
        require(after>=0 && through>=after && through-after<=100)
        val spec=table(table)
        require(spec["indexes"]?.jsonArray?.any {it.jsonArray.map {v->v.jsonPrimitive.content}==listOf(parentColumn,"sequence")}==true)
        val result=generic("POST","/tables/$table/query",jsonObjectOf("where" to listOf(jsonObjectOf("column" to parentColumn,"op" to "eq","value" to uuid(parent)),
            jsonObjectOf("column" to "sequence","op" to "gt","value" to after.toString()),jsonObjectOf("column" to "sequence","op" to "lte","value" to through.toString())),
            "order" to listOf(jsonObjectOf("column" to "sequence","direction" to "asc")),"limit" to 100,"after" to null))
        val rows=result.objects("rows") ?: throw TowerError.Malformed("commentary sequence range")
        if(result.bool("has_more")!=false || result.string("after")!=null || rows.size!=(through-after).toInt()) throw TowerError.Http(409,"commentary_sequence_gap",null)
        rows.forEachIndexed {index,row->validate(table,row);if(row.string(parentColumn)!=parent || InboxCommands.counter(row["sequence"]).toLong()!=after+index+1) throw TowerError.Http(409,"commentary_sequence_gap",null)}
        return rows
    }
    suspend fun historyPage(table:String,id:String,after:String="0",limit:Int=100):JsonObject {
        require(table in setOf("messages","task_comments","doc_comments","file_comments"));uuid(id);InboxCommands.counter(JsonPrimitive(after));require(limit in 1..100)
        table(table)
        val result=request("GET","${boundary.origin}/api/v5/workspaces/${boundary.workspaceId}/apps/${boundary.appNpub}/tables/$table/rows/$id/history?after_version=$after&limit=$limit",null,true)
        val entries=result.objects("revisions") ?: throw TowerError.Malformed("source history")
        var previous=after.toBigInteger()
        for(entry in entries) {
            val row=entry.obj("row") ?: throw TowerError.Malformed("source history row")
            validate(table,row)
            val version=AppDataRow(row).rowVersionText.toBigInteger()
            if(row.string("id")!=id || version<=previous || entry["row_version"]?.jsonPrimitive?.content!=version.toString()) throw TowerError.Malformed("source history identity")
            previous=version
        }
        return result
    }
    suspend fun all(table: String, column: String? = null, value: JsonElement? = null): List<JsonObject> {
        val result = ArrayList<JsonObject>(); val cursors = HashSet<String>(); var cursor: String? = null
        val revision = graph().string("access_revision")
        repeat(100) {
            val p = page(table,column,value,cursor)
            val rows = p.objects("rows")!!
            if(rows.any { row -> result.any { it["id"] == row["id"] } }) throw TowerError.Malformed("fresh repeated page row")
            result += rows
            if(graph().string("access_revision") != revision) throw TowerError.Http(409,"reset_required",null)
            if(p.bool("has_more") == false) return result.filter { it.string("deleted_at") == null }
            cursor = p.string("after"); if (!cursors.add(cursor!!)) throw TowerError.Malformed("fresh repeated cursor")
        }
        throw TowerError.ListLimitReached("fresh personal")
    }
    suspend fun find(table: String, column: String, value: String, predicate: (JsonObject) -> Boolean = {true}): JsonObject? =
        all(table,column,JsonPrimitive(value)).filter(predicate).let { if(it.size > 1) throw TowerError.Malformed("fresh natural key"); it.singleOrNull() }
    fun op(table: String, id: String, data: JsonObject, current: JsonObject? = null, container: String? = null): JsonObject {
        val columns = table(table).obj("columns") ?: throw TowerError.Malformed("fresh columns")
        if ((data.keys - columns.keys).isNotEmpty() || "id" in data) throw TowerError.Malformed("fresh unknown column")
        return jsonObjectOf("kind" to if(current == null) "row_insert" else "row_update","table" to table,"key" to uuid(id),
            "expected_row_version" to (current?.get("row_version")?.jsonPrimitive?.content ?: "0"),"data" to data,
            *listOfNotNull(container?.let { "container_id" to uuid(it) }).toTypedArray())
    }
    /** Preserve selection across an unknown multi-batch result and process restart. */
    suspend fun freeze(key: String,input: JsonObject,prepare: suspend () -> JsonObject): JsonObject {
        guard();val owner=actor();val storageKey="personal-selection:"+Sha256Hex.of(key)
        val fingerprint=Sha256Hex.of(input.toString())
        var saved=intents.load(boundary,storageKey);guard()
        if(saved==null) {
            val value=prepare();val encoded=jsonObjectOf("actor" to owner,"fingerprint" to fingerprint,"value" to value).toString()
            guard();if(actor()!=owner) throw TowerError.Malformed("fresh selection actor changed")
            saved=if(intents.compareAndSet(boundary,storageKey,null,encoded)) encoded else intents.load(boundary,storageKey)
        }
        val envelope=saved?.let {parseJsonObject(it.toByteArray(),"fresh selection")} ?: throw TowerError.Malformed("fresh selection")
        if(envelope.string("actor")!=owner || envelope.string("fingerprint")!=fingerprint) throw TowerError.Http(409,"mutation_id_reused",null)
        guard();return envelope.obj("value") ?: throw TowerError.Malformed("fresh selection value")
    }
    /** Input and identity freeze before the network write. A reopened store replays exact operations, including CAS. */
    suspend fun transact(key: String, input: JsonObject, batch: Boolean = false, beforeSend: suspend () -> Unit = {}, prepare: suspend () -> List<JsonObject>): JsonObject {
        guard(); val owner = actor(); val storageKey = "personal:"+(if(batch) "batch:" else "")+Sha256Hex.of(key)
        val fingerprint = Sha256Hex.of(input.toString())
        var saved = intents.load(boundary,storageKey); guard()
        if(saved == null) {
            val revision = graph().getValue("access_revision").jsonPrimitive.content
            val prepared = prepare()
            val ops = if(batch) prepared.map { op -> JsonObject(op + ("kind" to JsonPrimitive(when(op.string("kind")) { "row_insert" -> "insert"; "row_update" -> "update"; "row_delete" -> "delete"; else -> throw TowerError.Malformed("fresh batch kind") }))) } else prepared
            if(ops.isEmpty() || ops.size > 100) throw TowerError.Malformed("fresh empty transaction")
            val body = if(batch) jsonObjectOf("client_mutation_id" to stable("mutation",key),"ops" to ops) else jsonObjectOf("client_mutation_id" to stable("mutation",key),"expected_access_revision" to revision,"ops" to ops)
            val encoded = jsonObjectOf("actor" to owner,"fingerprint" to fingerprint,"body" to body).toString()
            guard(); if(actor() != owner) throw TowerError.Malformed("fresh actor changed")
            if(intents.compareAndSet(boundary,storageKey,null,encoded)) saved = encoded else saved = intents.load(boundary,storageKey)
            guard()
        }
        val intent = saved?.let { parseJsonObject(it.toByteArray(),"fresh personal intent") } ?: throw TowerError.Http(409,"fresh_intent_conflict",null)
        if(intent.string("actor") != owner || intent.string("fingerprint") != fingerprint) throw TowerError.Http(409,"fresh_intent_reused",null)
        var body = intent.obj("body") ?: throw TowerError.Malformed("fresh personal intent")
        beforeSend()
        val result = try { generic("POST",if(batch) "/batch" else "/resources/transaction",body) } catch(e: TowerError.Http) {
            if(batch || e.status != 409 || e.code != "resource_access_conflict") throw e
            body = JsonObject(body + ("expected_access_revision" to graph().getValue("access_revision")))
            val encoded = JsonObject(intent + ("body" to body)).toString()
            guard(); if(actor() != owner) throw TowerError.Malformed("fresh actor changed")
            if(!intents.compareAndSet(boundary,storageKey,saved,encoded)) throw TowerError.Http(409,"fresh_intent_conflict",null)
            guard(); beforeSend(); generic("POST",if(batch) "/batch" else "/resources/transaction",body)
        }
        if(result.string("status") != "committed" || result.string("client_mutation_id") != stable("mutation",key)) throw TowerError.Malformed("fresh personal receipt")
        if(actor() != owner) throw TowerError.Malformed("fresh actor changed")
        guard(); return result
    }
    suspend fun receipt(result: JsonObject, table: String, id: String): JsonObject {
        val row = result.objects("results")?.singleOrNull { it.string("table") == table && (it.string("key") == id || it.obj("row")?.string("id") == id) }?.obj("row") ?: throw TowerError.Malformed("fresh personal receipt row")
        if(row.string("id") != id) throw TowerError.Malformed("fresh personal receipt id")
        return validate(table,row)
    }
    fun version(input: JsonObject, key: String = "expected_row_version"): String = InboxCommands.counter(input[key])
    fun expect(current: JsonObject?, expected: String, code: String) {
        if ((current?.get("row_version")?.jsonPrimitive?.content ?: "0") != expected) throw TowerError.Http(409,code,null)
    }
    suspend fun source(type: String, id: String): JsonObject {
        val table = when(type) { "thread" -> "threads"; "task" -> "tasks"; "document" -> "docs"; "file" -> "files"; "channel" -> "channels"; else -> unsupported("resource_type") }
        val row = read(table,id); val graph = graph()
        val container = uuid(row.string("container_id") ?: throw TowerError.Malformed("fresh source container"))
        val resource = (graph.objects("resources").orEmpty()+graph.objects("ancestor_links").orEmpty()).firstOrNull { it.string("id") == container } ?: throw TowerError.Http(404,"unavailable",null)
        val dm=if(type=="channel") row.string("kind")=="dm" else if(resource.string("parent_resource_id")==null) {
            val channel=try {read("channels",container)} catch(error:TowerError.Http) {if(error.status in setOf(403,404)) null else throw error}
            channel?.string("kind")=="dm"
        } else false
        return projectSource(type,id,row,resource,dm)
    }
    fun projectSource(type: String, id: String, row: JsonObject, resource: JsonObject, dmChannel:Boolean=false): JsonObject {
        val container = uuid(row.string("container_id") ?: throw TowerError.Malformed("fresh source container"))
        return JsonObject(row + mapOf("channel_id" to JsonPrimitive(if(type == "channel") id else container),"scope_id" to (if(dmChannel || type=="channel" && row.string("kind")=="dm") JsonPrimitive(FreshCoreCanonicalIds.directMessageScope(boundary.workspaceId,boundary.appNpub,boundary.signerNpub)) else resource["parent_resource_id"] ?: JsonNull),
            "metadata" to (row.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"fresh source metadata") } ?: JsonObject(emptyMap()))))
    }
}
