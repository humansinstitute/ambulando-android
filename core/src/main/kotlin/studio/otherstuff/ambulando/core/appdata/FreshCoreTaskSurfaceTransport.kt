package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/** Native task-tree and personal read/inbox surfaces over app-owned rows. No notification or agent producer. */
class FreshCoreTaskSurfaceTransport(
    client: TowerClient, boundary: WorkspaceBoundary, backend: CoreBackendApi, schemaJson: String,
    currentBoundary: suspend () -> WorkspaceBoundary?, intents: FreshCoreIntentStore, private val next: HttpTransport,
) : HttpTransport {
    private val e = FreshCorePersonalEngine(client,boundary,backend,schemaJson,currentBoundary,intents)
    override suspend fun send(request: HttpRequest): HttpResponse = withContext(Dispatchers.IO) {
        e.guard(); val url = e.url(request)
        val p = url.encodedPath.removePrefix(e.legacy+"/").split('/')
        val owns = p.firstOrNull() == "resource-view-states" || p.size == 3 && p[0] == "tasks" && p[2] == "relationships" ||
            p.size == 2 && p[0] == "tasks" && request.method == "PATCH" || p.size == 3 && p[0] == "tasks" && p[2] == "state" && request.method == "POST"
        if(!owns) return@withContext next.send(request).also { e.guard() }
        try {
            if((url.queryParameterNames - if(request.method == "GET") setOf("limit","cursor") else emptySet()).isNotEmpty()) e.unsupported("task_surface_query")
            val input = e.input(request)
            val result = when {
                p.first() == "tasks" && request.method in setOf("PATCH","POST") -> editTask(request.method,e.uuid(p[1]),p.getOrNull(2),input)
                p.first() == "tasks" && request.method == "GET" -> {
                    val id = e.uuid(p[1]); val root = e.source("task",id)
                    val limit = url.queryParameter("limit")?.toIntOrNull()?.takeIf { it in 1..200 } ?: 200
                    var cursor = url.queryParameter("cursor"); val seen = HashSet<String>()
                    val revision = e.graph().string("access_revision")
                    var answer: JsonObject? = null
                    repeat(100) {
                        if(answer == null) {
                            val page = e.page("tasks",cursor=cursor,limit=limit)
                            val related = page.objects("rows")!!.filter { row ->
                                val metadata = metadata(row)
                                row.string("deleted_at") == null && (metadata.string("parent_task_id") == id || id in metadata.strings("predecessor_task_ids").orEmpty())
                            }.map { e.source("task",it.string("id")!!) }
                            if(e.graph().string("access_revision") != revision) throw TowerError.Http(409,"reset_required",null)
                            if(related.isNotEmpty() || page.bool("has_more") == false) answer = jsonObjectOf("workspace_id" to e.boundary.workspaceId,"task" to root,"tasks" to related,
                                "unavailable" to false,"has_more" to page["has_more"],"next_cursor" to page["after"])
                            else { cursor = page.string("after"); if(cursor == null || !seen.add(cursor!!)) throw TowerError.Malformed("fresh relationship cursor") }
                        }
                    }
                    answer ?: throw TowerError.ListLimitReached("fresh task relationships")
                }
                p == listOf("resource-view-states") && request.method == "GET" -> listStates(url.queryParameter("cursor"))
                p.size == 3 && p.first() == "resource-view-states" && request.method == "PUT" -> {
                    e.fields(input,setOf("viewed_activity_version"))
                    val type = p[1]; val id = e.uuid(p[2]); val version = InboxCommands.counter(input["viewed_activity_version"])
                    val result = mark(listOf(jsonObjectOf("resource_type" to type,"resource_id" to id,"viewed_activity_version" to version)),input)
                    jsonObjectOf("state" to result.single())
                }
                p == listOf("resource-view-states","mark-viewed") && request.method == "POST" -> {
                    e.fields(input,setOf("resources")); val resources = input.objects("resources") ?: throw TowerError.Malformed("fresh viewed resources")
                    if(resources.isEmpty() || resources.size > 90) throw TowerError.Malformed("fresh viewed bound")
                    resources.forEach { e.fields(it,setOf("resource_type","resource_id","viewed_activity_version")) }
                    jsonObjectOf("states" to mark(resources,input))
                }
                p.size == 4 && p.first() == "resource-view-states" && p[3] == "inbox" && request.method == "PUT" -> inbox(p[1],e.uuid(p[2]),input)
                else -> e.unsupported("task_surface_operation")
            }
            e.guard(); e.response(result)
        } catch(error: TowerError.Http) { e.response(jsonObjectOf("code" to error.code),error.status) }
    }
    /** Durable queue identity is read before any current row/CAS read. Unknown outcomes never re-plan. */
    private suspend fun editTask(method: String,id: String,action: String?,input: JsonObject): JsonObject {
        val context = kotlinx.coroutines.currentCoroutineContext()[studio.otherstuff.ambulando.core.sync.DurableWriteContext]
        if(context != null && context.boundary != e.boundary) throw TowerError.Malformed("fresh durable boundary")
        val explicitVersion = input["row_version"]?.let { InboxCommands.counter(it) }
        if(context == null && explicitVersion == null) throw TowerError.Http(422,"fresh_durable_request_id_required",null)
        e.fields(input,if(action == "state") setOf("state","row_version") else setOf("title","description","priority","state","assigned_to_npub","metadata","row_version"))
        val key = if(context != null) "task-queued:${context.itemId}" else "task-explicit:$id:$method:$explicitVersion:"+studio.otherstuff.ambulando.core.nostr.Sha256Hex.of(input.toString())
        val frozenInput = jsonObjectOf("task_id" to id,"method" to method,"action" to action,"input" to input)
        val result = e.transact(key,frozenInput) {
            val current = e.read("tasks",id)
            explicitVersion?.let { e.expect(current,it,"row_conflict") }
            val values = input.filterKeys { it !in setOf("metadata","row_version","assigned_to_npub") }.toMutableMap()
            input["metadata"]?.let {
                val metadata = it as? JsonObject ?: throw TowerError.Malformed("fresh task metadata")
                metadata.string("parent_task_id")?.let { parent -> if(parent == id) throw TowerError.Malformed("fresh task parent cycle"); e.read("tasks",e.uuid(parent)) }
                metadata.strings("predecessor_task_ids")?.forEach { predecessor -> if(predecessor == id) throw TowerError.Malformed("fresh predecessor cycle"); e.read("tasks",e.uuid(predecessor)) }
                values["metadata_json"] = JsonPrimitive(metadata.toString())
            }
            input["assigned_to_npub"]?.let {
                values["assigned_to_actor_id"] = if(it == JsonNull) JsonNull else {
                    val npub = (it as? JsonPrimitive)?.content ?: throw TowerError.Malformed("fresh task assignee")
                    JsonPrimitive(e.directory().singleOrNull { member -> member.string("npub") == npub }?.string("actor_id") ?: throw TowerError.Http(422,"fresh_assignee_unavailable",null))
                }
            }
            if(values.isEmpty()) throw TowerError.Malformed("fresh empty task edit")
            listOf(e.op("tasks",id,JsonObject(values),current))
        }
        val row = e.receipt(result,"tasks",id)
        val source = e.source("task",id)
        val members = e.directory()
        fun npub(column: String) = members.singleOrNull { it.string("actor_id") == row.string(column) }?.string("npub")
        val typed = JsonObject(row + mapOf("scope_id" to source.getValue("scope_id"),"channel_id" to source.getValue("channel_id"),"metadata" to metadata(row),
            "assigned_to_npub" to (npub("assigned_to_actor_id")?.let(::JsonPrimitive) ?: JsonNull),"created_by_actor_npub" to (npub("created_by_actor_id")?.let(::JsonPrimitive) ?: JsonNull)))
        TaskRecord.parse(typed)
        return jsonObjectOf("task" to typed)
    }
    private fun metadata(row: JsonObject) = row.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"fresh task metadata") } ?: JsonObject(emptyMap())
    private fun type(value: String): String = value.also { if(ViewStateRecord.ResourceType.from(it) == null) e.unsupported("view_type") }
    private suspend fun state(type: String,id: String) = e.find("resource_view_states","resource_id",id) { it.string("resource_type") == type }
    private fun activity(source: JsonObject): Long = InboxCommands.counter(source["activity_version"] ?: throw TowerError.Malformed("fresh activity version")).toLong()
    private fun typed(type: String, source: JsonObject, row: JsonObject?) = projectFreshCoreViewState(e.boundary,type,source,row)
    private suspend fun listStates(cursor: String?): JsonObject {
        if(cursor != null) throw TowerError.Malformed("fresh view state cursor")
        val hierarchy = e.graph()
        val revision = hierarchy.string("access_revision")
        val private = e.all("resource_view_states")
        if(private.map { it.string("resource_type") to it.string("resource_id") }.toSet().size != private.size) throw TowerError.Malformed("fresh private natural key")
        val structural = (hierarchy.objects("resources").orEmpty()+hierarchy.objects("ancestor_links").orEmpty()).associateBy { it.string("id") }
        val result = ArrayList<JsonObject>()
        // This native endpoint requests the workspace's authorized activity sources, not a private row access grant.
        for((type,table) in listOf("thread" to "threads","task" to "tasks","document" to "docs","file" to "files")) {
            for(row in e.all(table).filter { it.string("archived_at") == null }) {
                val id = row.string("id")!!
                val container = row.string("container_id") ?: throw TowerError.Malformed("fresh source container")
                val resource = structural[container] ?: throw TowerError.Http(404,"unavailable",null)
                val source = e.projectSource(type,id,row,resource)
                result += typed(type,source,private.singleOrNull { it.string("resource_type") == type && it.string("resource_id") == id })
            }
        }
        if(e.graph().string("access_revision") != revision) throw TowerError.Http(409,"reset_required",null)
        return jsonObjectOf("states" to result,"next_cursor" to null)
    }
    private suspend fun mark(resources: List<JsonObject>, input: JsonObject): List<JsonObject> {
        val refs = resources.map { type(it.string("resource_type") ?: "") to e.uuid(it.string("resource_id") ?: "") }
        if(refs.toSet().size != refs.size) throw TowerError.Malformed("fresh duplicate view resource")
        val context = kotlinx.coroutines.currentCoroutineContext()[studio.otherstuff.ambulando.core.sync.DurableWriteContext]
        if(context != null && context.boundary != e.boundary) throw TowerError.Malformed("fresh durable boundary")
        val frozenInput = jsonObjectOf("resources" to resources,"input" to input)
        // A queued batch's identity distinguishes a later 'read all' action from a retry with the same body.
        val key = "view:"+(context?.itemId ?: studio.otherstuff.ambulando.core.nostr.Sha256Hex.of(frozenInput.toString()))
        val result = e.transact(key,frozenInput) {
            refs.mapIndexed { index,(type,id) ->
                val source = e.source(type,id); val current = state(type,id)
                val observed = resources[index]["viewed_activity_version"]?.let { InboxCommands.counter(it).toLong() } ?: activity(source)
                if(observed > activity(source)) throw TowerError.Http(409,"fresh_activity_conflict",null)
                val version = maxOf(observed,InboxCommands.counter(current?.get("viewed_activity_version") ?: JsonPrimitive(0)).toLong())
                val meta = current?.let(::metadata) ?: JsonObject(emptyMap())
                val inbox = meta.obj("ambulando_inbox_v1") ?: JsonObject(emptyMap())
                val unread = inbox["unread_activity_version"]?.takeUnless { it == JsonNull }?.let { InboxCommands.counter(it).toLong() }
                val newInbox = if(unread != null && version >= unread) {
                    val token = InboxCommands.counter(inbox["version"] ?: JsonPrimitive(0)).toLong()
                    if(token >= Int.MAX_VALUE) throw TowerError.Malformed("fresh inbox version overflow")
                    JsonObject(inbox + mapOf("unread_activity_version" to JsonNull,"version" to JsonPrimitive(token+1)))
                } else inbox
                e.op("resource_view_states",current?.string("id") ?: e.stable("view","$type:$id"),jsonObjectOf("resource_type" to type,"resource_id" to id,
                    "scope_id" to source["scope_id"],"channel_id" to source["channel_id"],"viewed_activity_version" to version.toString(),
                    "metadata_json" to JsonObject(meta + ("ambulando_inbox_v1" to newInbox)).toString()),current)
            }
        }
        return refs.map { (type,id) ->
            val source = e.source(type,id)
            val row = result.objects("results")!!.mapNotNull { it.obj("row") }.singleOrNull { it.string("resource_type") == type && it.string("resource_id") == id }
                ?: throw TowerError.Malformed("fresh mark receipt")
            typed(type,source,e.validate("resource_view_states",row))
        }
    }
    private suspend fun inbox(type: String, id: String, input: JsonObject): JsonObject {
        type(type); e.fields(input,setOf("expected_inbox_version","dismissed_activity_version","unread"))
        val expected = e.version(input,"expected_inbox_version").toLong()
        if(expected > Int.MAX_VALUE || input.keys.none { it != "expected_inbox_version" }) throw TowerError.Malformed("fresh inbox input")
        val result = e.transact("inbox:$type:$id:$expected:"+studio.otherstuff.ambulando.core.nostr.Sha256Hex.of(input.toString()),input) {
            val source = e.source(type,id); val current = state(type,id)
            val meta = current?.let(::metadata) ?: JsonObject(emptyMap())
            val before = meta.obj("ambulando_inbox_v1") ?: JsonObject(emptyMap())
            val version = InboxCommands.counter(before["version"] ?: JsonPrimitive(0)).toLong()
            if(version != expected) throw TowerError.Http(409,"inbox_version_conflict",null)
            if(version == Int.MAX_VALUE.toLong()) throw TowerError.Malformed("fresh inbox version overflow")
            val next = before.toMutableMap()
            input["dismissed_activity_version"]?.let {
                if(it != JsonNull && InboxCommands.counter(it).toLong() > activity(source)) throw TowerError.Http(409,"fresh_activity_conflict",null)
                next["dismissed_activity_version"] = if(it == JsonNull) it else JsonPrimitive(InboxCommands.counter(it))
            }
            input["unread"]?.let {
                val unread = (it as? JsonPrimitive)?.booleanOrNull ?: throw TowerError.Malformed("fresh inbox unread")
                next["unread_activity_version"] = if(unread) JsonPrimitive(activity(source).toString()) else JsonNull
                if(unread) next["dismissed_activity_version"] = JsonNull
            }
            next["version"] = JsonPrimitive(version+1)
            listOf(e.op("resource_view_states",current?.string("id") ?: e.stable("view","$type:$id"),jsonObjectOf("resource_type" to type,"resource_id" to id,
                "scope_id" to source["scope_id"],"channel_id" to source["channel_id"],"viewed_activity_version" to (current?.get("viewed_activity_version") ?: JsonPrimitive("0")),
                "metadata_json" to JsonObject(meta + ("ambulando_inbox_v1" to JsonObject(next))).toString()),current))
        }
        val row = result.objects("results")?.singleOrNull()?.obj("row") ?: throw TowerError.Malformed("fresh inbox receipt")
        if(row.string("resource_type") != type || row.string("resource_id") != id) throw TowerError.Malformed("fresh inbox identity")
        return jsonObjectOf("state" to typed(type,e.source(type,id),e.validate("resource_view_states",row)))
    }
}

internal fun projectFreshCoreViewState(boundary: WorkspaceBoundary, type: String, source: JsonObject, row: JsonObject?): JsonObject {
        val meta = row?.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"fresh view metadata") } ?: JsonObject(emptyMap())
        val inbox = meta.obj("ambulando_inbox_v1") ?: JsonObject(emptyMap())
        val viewed = InboxCommands.counter(row?.get("viewed_activity_version") ?: JsonPrimitive(0)).toLong()
        val dismissed = inbox["dismissed_activity_version"]?.takeUnless { it == JsonNull }?.let { InboxCommands.counter(it).toLong() }
        val token = InboxCommands.counter(inbox["version"] ?: JsonPrimitive(0)).toLong()
        if(token > Int.MAX_VALUE) throw TowerError.Malformed("fresh inbox token")
        val result = jsonObjectOf("workspace_id" to boundary.workspaceId,"resource_type" to type,"resource_id" to source["id"],"scope_id" to source["scope_id"],"channel_id" to source["channel_id"],
            "activity_version" to InboxCommands.counter(source["activity_version"] ?: throw TowerError.Malformed("fresh activity version")).toLong().toString(),"viewed_activity_version" to viewed.toString(),
            "row_version" to (row?.get("row_version") ?: JsonPrimitive(0)),"updated_at" to (row?.get("updated_at") ?: source["updated_at"]),
            "inbox_version" to token,"inbox_dismissed_activity_version" to dismissed?.toString(),"inbox_unread_activity_version" to inbox["unread_activity_version"],
            "inbox_dismissed" to (dismissed != null && dismissed >= InboxCommands.counter(source["activity_version"] ?: throw TowerError.Malformed("fresh activity version")).toLong()))
        ViewStateRecord.parse(result)
        return result
    }
