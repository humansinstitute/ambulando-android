package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.sync.DurableWriteContext
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.time.Instant
import java.util.UUID

/** Normal app metadata operations, using the same durable generic coordinator as content writes. */
class FreshCoreDomainTransport(
    client: TowerClient, private val boundary: WorkspaceBoundary, backend: CoreBackendApi, schema: String,
    currentBoundary: suspend () -> WorkspaceBoundary?, intents: FreshCoreIntentStore,
    private val next: HttpTransport,
) : HttpTransport {
    private val engine = FreshCorePersonalEngine(client,boundary,backend,schema,currentBoundary,intents)
    private fun fail(code: String, status: Int = 422): Nothing = throw TowerError.Http(status,code,null)
    private fun uuid(value: String) = engine.uuid(value)
    private fun metadata(row: JsonObject) = row.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"app metadata") } ?: JsonObject(emptyMap())
    private suspend fun manage(id: String) {
        val resource = engine.graph().objects("resources")?.singleOrNull { it.string("id") == id } ?: fail("unavailable",404)
        if(resource.obj("effective_permissions")?.bool("manage") != true) fail("resource_manage_required",403)
    }
    private suspend fun project(table: String,row: JsonObject): JsonObject {
        val graph=engine.graph()
        val container=row.string("container_id") ?: throw TowerError.Malformed("app metadata container")
        val resource=graph.objects("resources")?.singleOrNull { it.string("id")==container } ?: fail("unavailable",404)
        return JsonObject(row + jsonObjectOf("metadata" to metadata(row),"record_state" to if(row.string("archived_at")!=null) "archived" else "active",
            "channel_id" to container,"scope_id" to if(table=="context_components" || table=="context_references") container else resource.string("parent_resource_id"),
            "parent_scope_id" to if(table=="scopes") resource.string("parent_resource_id") else null,"can_write" to resource.obj("effective_permissions")?.bool("write"),"can_manage" to resource.obj("effective_permissions")?.bool("manage")))
    }
    private suspend fun key(input: JsonObject): String {
        currentCoroutineContext()[DurableWriteContext]?.let { if(it.boundary!=boundary) throw TowerError.UnsafePath; return it.itemId }
        return input.string("client_request_id") ?: input.string("mutation_id") ?: UUID.randomUUID().toString()
    }
    private suspend fun change(table: String,id: String,input: JsonObject,data: JsonObject,manager: Boolean=false): JsonObject {
        val request=key(input)
        val result=engine.transact("domain:$table:$id:$request",input) {
            val current=engine.read(table,id)
            if(manager) manage(current.string("container_id") ?: fail("unavailable",404))
            val expected=input["row_version"]?.jsonPrimitive?.content
            if(expected!=null && expected!=current["row_version"]?.jsonPrimitive?.content) fail("row_conflict",409)
            val values=if(input.obj("metadata")!=null) JsonObject(data + ("metadata_json" to JsonPrimitive(JsonObject(metadata(current)+input.obj("metadata")!!).toString()))) else data
            listOf(engine.op(table,id,values,current))
        }
        return project(table,engine.receipt(result,table,id))
    }
    override suspend fun send(request: HttpRequest): HttpResponse = withContext(Dispatchers.IO) {
        engine.guard()
        if(runCatching {java.net.URI(request.url).rawPath.startsWith("/api/v4/storage/")}.getOrDefault(false)) return@withContext next.send(request)
        val url=engine.url(request)
        val p=url.encodedPath.removePrefix(engine.legacy+"/").split('/')
        val method=request.method
        val fileMetadata = method=="PATCH" && p.size==2 && p[0]=="files" && request.body?.let {parseJsonObjectOrNull(it)?.keys?.none { key -> key in setOf("storage_object_id","base_version_id") }}==true
        val owned=fileMetadata || (p.size==2 && p[0] in setOf("scopes","channels","threads") && method in setOf("PATCH","DELETE")) ||
            (p.size==3 && p[0]=="channels" && p[2]=="reorder") ||
            (p.size==3 && p[0]=="channels" && p[2]=="file-folders" && method=="POST") || p.firstOrNull()=="file-folders" ||
            (p.size>=4 && p[0]=="scopes" && p[2]=="context" && p[3]=="components")
        if(!owned) return@withContext next.send(request)
        try {
            if(url.queryParameterNames.any { it !in setOf("limit","cursor","row_version") }) throw TowerError.UnsafePath
            val input=engine.input(request)
            if(fileMetadata) {
                engine.fields(input,setOf("display_name","description","folder_id","metadata","archived_at","row_version","client_request_id"))
                val id=uuid(p[1]);val current=engine.read("files",id)
                input.string("folder_id")?.let { folder -> if(engine.read("file_folders",uuid(folder)).string("container_id")!=current.string("container_id")) fail("folder_channel") }
                val row=change("files",id,input,JsonObject(input.filterKeys {it in setOf("display_name","description","folder_id","archived_at")}))
                return@withContext engine.response(jsonObjectOf("file" to row))
            }
            if(p.size==2 && p[0] in setOf("scopes","channels","threads")) {
                val table=p[0];val id=uuid(p[1])
                engine.fields(input,if(table=="threads") setOf("title","metadata","row_version","client_request_id") else setOf("name","description","metadata","row_version","client_request_id"))
                val data=if(method=="DELETE") jsonObjectOf("archived_at" to Instant.now().toString()) else JsonObject(input.filterKeys { it in setOf("name","description","title") })
                val result=change(table,id,input,data,manager=table!="threads")
                return@withContext engine.response(jsonObjectOf(table.dropLast(1) to result))
            }
            if(p.size==3 && p[0]=="channels" && p[2]=="reorder") {
                if(method!="POST") throw TowerError.UnsafePath
                engine.fields(input,setOf("position"));val id=uuid(p[1]);val position=flexibleLong(input["position"])?.toInt()?.takeIf {it>0} ?: fail("invalid_position")
                val graph=engine.graph();val channel=engine.read("channels",id)
                val parent=graph.objects("resources")!!.single {it.string("id")==id}.string("parent_resource_id") ?: fail("channel_scope_required")
                val siblings=engine.all("channels").filter { row -> graph.objects("resources")!!.any {it.string("id")==row.string("id") && it.string("parent_resource_id")==parent} }.sortedWith(compareBy({flexibleLong(it["position"]) ?: Long.MAX_VALUE},{it.string("id")})).toMutableList()
                if(siblings.size>100 || position>siblings.size) fail("invalid_position")
                siblings.removeAll {it.string("id")==id};siblings.add(position-1,channel)
                val result=engine.transact("reorder:$id:${key(input)}",input) { siblings.mapIndexed { index,row -> manage(row.string("id")!!);engine.op("channels",row.string("id")!!,jsonObjectOf("position" to index+1),row) } }
                return@withContext engine.response(jsonObjectOf("channel" to project("channels",engine.receipt(result,"channels",id))))
            }
            if(p[0]=="file-folders" || p.size==3 && p[2]=="file-folders") {
                val create=p[0]=="channels"
                if(create && method!="POST" || !create && p.size!=2) throw TowerError.UnsafePath
                engine.fields(input,setOf("title","description","parent_folder_id","archived_at","metadata","row_version","client_request_id"))
                if(!create && method=="GET") return@withContext engine.response(jsonObjectOf("folder" to project("file_folders",engine.read("file_folders",uuid(p[1])))))
                val id=if(create) engine.stable("folder",key(input)) else uuid(p[1])
                if(!create && method=="DELETE") {
                    val current=engine.read("file_folders",id)
                    input["row_version"]?.jsonPrimitive?.content?.let {if(it!=current["row_version"]?.jsonPrimitive?.content) fail("row_conflict",409)}
                    if(engine.all("file_folders","parent_folder_id",JsonPrimitive(id)).isNotEmpty() || engine.all("files","folder_id",JsonPrimitive(id)).isNotEmpty()) fail("folder_not_empty",409)
                    engine.transact("folder-delete:$id:${key(input)}",input) { listOf(jsonObjectOf("kind" to "row_delete","table" to "file_folders","key" to id,"expected_row_version" to current["row_version"])) }
                    return@withContext engine.response(jsonObjectOf("deleted" to true,"id" to id))
                }
                if(!create && method!="PATCH") throw TowerError.UnsafePath
                val channel=if(create) uuid(p[1]).also {engine.read("channels",it)} else engine.read("file_folders",id).string("container_id")!!
                val parent=input.string("parent_folder_id")
                if(parent!=null) {
                    val seen=hashSetOf(id);var next:String?=uuid(parent)
                    repeat(100) { if(next!=null) {if(!seen.add(next!!)) fail("folder_cycle");val row=engine.read("file_folders",next!!);if(row.string("container_id")!=channel) fail("folder_channel");next=row.string("parent_folder_id")} }
                    if(next!=null) fail("folder_depth")
                }
                val data=JsonObject(input.filterKeys {it in setOf("title","description","parent_folder_id","archived_at") } + if(create) mapOf("metadata_json" to JsonPrimitive((input.obj("metadata") ?: JsonObject(emptyMap())).toString())) else emptyMap())
                val row=if(create) {
                    val result=engine.transact("folder-create:$id",input) {listOf(engine.op("file_folders",id,data,container=channel))}
                    project("file_folders",engine.receipt(result,"file_folders",id))
                } else change("file_folders",id,input,data)
                return@withContext engine.response(jsonObjectOf("folder" to row))
            }
            context(p,method,input)
        } catch(e: TowerError.Http) {engine.response(jsonObjectOf("code" to e.code),e.status)}
    }
    private suspend fun context(p: List<String>,method: String,input: JsonObject): HttpResponse {
        val scope=uuid(p[1]);engine.read("scopes",scope)
        val references=p.size>=6 && p[5]=="references"
        val table=if(references) "context_references" else "context_components"
        val collectionSize=if(references) 6 else 4
        val parent=if(references) engine.read("context_components",uuid(p[4])).also {if(it.string("container_id")!=scope) fail("unavailable",404)} else null
        if(method=="GET" && p.size==collectionSize) {
            val rows=engine.all(table,if(references) "component_id" else "container_id",JsonPrimitive(if(references) p[4] else scope))
            return engine.response(jsonObjectOf((if(references) "references" else "components") to rows.map { row ->
                if(row.string("container_id")!=scope) throw TowerError.Malformed("context scope")
                contextProjection(table,row)
            },"next_cursor" to null))
        }
        if(method !in setOf("POST","PATCH","DELETE") || p.size !in setOf(collectionSize,collectionSize+1)) throw TowerError.UnsafePath
        val create=method=="POST" && p.size==collectionSize
        if(!create && p.size!=collectionSize+1) throw TowerError.UnsafePath
        engine.fields(input,if(references) setOf("target_type","target","sort_order","client_request_id","row_version") else setOf("title","description","parent_id","sort_order","metadata","client_request_id","row_version"))
        val id=if(create) engine.stable(table,key(input)) else uuid(p.last())
        val current=if(create) null else engine.read(table,id).also {if(it.string("container_id")!=scope) fail("unavailable",404)}
        if(current!=null && input["row_version"]?.jsonPrimitive?.content?.let {it!=current["row_version"]?.jsonPrimitive?.content}==true) fail("row_conflict",409)
        if(method=="DELETE") {
            if(table=="context_components" && (engine.all("context_components","parent_id",JsonPrimitive(id)).isNotEmpty() || engine.all("context_references","component_id",JsonPrimitive(id)).isNotEmpty())) fail("context_component_not_empty",409)
            engine.transact("context-delete:$id:${key(input)}",input) { listOf(jsonObjectOf("kind" to "row_delete","table" to table,"key" to id,"expected_row_version" to current!!["row_version"])) }
            return engine.response(jsonObjectOf("deleted" to true,"id" to id))
        }
        val data=if(references) {
            val type=input.string("target_type") ?: fail("context_target_required")
            val target=input.obj("target") ?: fail("context_target_required")
            if(type !in setOf("task","doc","file")) fail("context_external_target_unsupported",501)
            engine.fields(target,setOf("record_id"));val targetId=uuid(target.string("record_id") ?: fail("context_target_required"))
            engine.read(when(type){"task"->"tasks";"doc"->"docs";else->"files"},targetId)
            jsonObjectOf("component_id" to parent!!.string("id"),"target_type" to type,"target_record_id" to targetId,"sort_order" to (input["sort_order"] ?: JsonPrimitive(0)))
        } else {
            val parentId=input.string("parent_id")
            if(parentId!=null) {
                var next:String?=uuid(parentId);val seen=hashSetOf(id)
                repeat(100) {if(next!=null) {if(!seen.add(next!!)) fail("context_cycle");val row=engine.read(table,next!!);if(row.string("container_id")!=scope) fail("context_scope");next=row.string("parent_id")}}
                if(next!=null) fail("context_depth")
            }
            JsonObject(input.filterKeys {it in setOf("title","description","parent_id","sort_order")} + if(create) mapOf("metadata_json" to JsonPrimitive((input.obj("metadata") ?: JsonObject(emptyMap())).toString())) else emptyMap())
        }
        val result=engine.transact("context:$id:${key(input)}",input) {listOf(engine.op(table,id,data,current,if(create) scope else null))}
        return engine.response(jsonObjectOf((if(references) "reference" else "component") to contextProjection(table,engine.receipt(result,table,id))))
    }
    private suspend fun contextProjection(table: String,row: JsonObject): JsonObject {
        val base=project(table,row)
        if(table!="context_references") return base
        val type=row.string("target_type")
        val target=row.string("target_record_id")
        val source=if(type in setOf("task","doc","file") && target!=null) try {engine.read(when(type){"task"->"tasks";"doc"->"docs";else->"files"},target)} catch(e:TowerError.Http) {if(e.status !in setOf(403,404)) throw e;null} else null
        return JsonObject(base+jsonObjectOf("target" to jsonObjectOf("record_id" to target),"resolution" to jsonObjectOf("status" to if(source==null) "unavailable" else "available","title" to source?.let {it.string("title") ?: it.string("display_name")})))
    }
}
