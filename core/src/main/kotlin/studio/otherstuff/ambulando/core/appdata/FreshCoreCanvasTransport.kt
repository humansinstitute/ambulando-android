package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.util.UUID

/** Confirmed native canvas edits over app-owned rows. Source links never grant source access.
 * Reads are owned by Docs; geometry, stacking and the complete native layout remain editable. */
class FreshCoreCanvasTransport(
    client: TowerClient, boundary: WorkspaceBoundary, backend: CoreBackendApi, schemaJson: String,
    currentBoundary: suspend () -> WorkspaceBoundary?, intents: FreshCoreIntentStore, private val next: HttpTransport,
) : HttpTransport {
    private val e = FreshCorePersonalEngine(client,boundary,backend,schemaJson,currentBoundary,intents)
    override suspend fun send(request: HttpRequest): HttpResponse = withContext(Dispatchers.IO) {
        e.guard(); val url=e.url(request)
        val parts=url.encodedPath.removePrefix(e.legacy+"/").split('/')
        if(parts.firstOrNull()!="canvases" || request.method=="GET") return@withContext next.send(request).also { e.guard() }
        try {
            if(url.queryParameterNames.isNotEmpty()) e.unsupported("canvas_query")
            e.response(edit(request.method,parts,e.input(request)))
        } catch(error: TowerError.Http) {
            e.response(jsonObjectOf("code" to if(error.code=="row_version_conflict") "stale_row_version" else error.code),error.status)
        }
    }
    private fun metadata(row: JsonObject)=row.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"canvas metadata") } ?: JsonObject(emptyMap())
    private fun layout(input: JsonObject): JsonObject {
        for(key in listOf("x","y","width","height","z")) {
            val n=input[key]?.jsonPrimitive?.doubleOrNull
            if(n==null || !n.isFinite()) throw TowerError.Http(422,"invalid_canvas_layout",null)
        }
        val width=input.getValue("width").jsonPrimitive.double;val height=input.getValue("height").jsonPrimitive.double
        val z=input.getValue("z").jsonPrimitive.intOrNull
        if(width !in 8.0..4000.0 || height !in 8.0..4000.0 || z==null || z !in 1..100000) throw TowerError.Http(422,"invalid_canvas_layout",null)
        if(input.toString().toByteArray().size>16000) throw TowerError.Http(422,"invalid_canvas_layout",null)
        return input
    }
    private fun geometry(layout: JsonObject)=JsonObject(layout.filterKeys { it in setOf("x","y","width","height","rotation","scale") })
    private suspend fun edit(method: String,p: List<String>,input: JsonObject): JsonObject {
        if(method=="POST" && p.size==1) {
            e.fields(input,setOf("title","visibility"))
            val title=input.string("title")?.trim()?.takeIf { it.isNotEmpty() && it.length<=200 } ?: throw TowerError.Http(422,"invalid_canvas_title",null)
            val visibility=input.obj("visibility") ?: throw TowerError.Http(422,"canvas_visibility_required",null)
            e.fields(visibility,setOf("mode","actor_ids","group_ids"))
            val mode=visibility.string("mode")
            val grants=when(mode) {
                "workspace" -> {
                    e.backend.capabilities(e.boundary.workspaceId).requireSupported(mapOf("app-resource-workspace-principal.v1" to 1L))
                    if(!visibility.strings("actor_ids").isNullOrEmpty() || !visibility.strings("group_ids").isNullOrEmpty()) throw TowerError.Http(422,"invalid_canvas_visibility",null)
                    listOf(jsonObjectOf("principal_type" to "workspace","principal_id" to e.boundary.workspaceId,"read" to true,"write" to false,"manage" to false))
                }
                "selected" -> listOf("actor_ids" to "actor","group_ids" to "group").flatMap { (field,type) ->
                    visibility.strings(field).orEmpty().map { id -> jsonObjectOf("principal_type" to type,"principal_id" to e.uuid(id),"read" to true,"write" to false,"manage" to false) }
                }
                else -> throw TowerError.Http(422,"invalid_canvas_visibility",null)
            }
            val id=UUID.randomUUID().toString()
            val result=e.transact("canvas-create:$id",input) {
                listOf(jsonObjectOf("kind" to "resource_create","resource_id" to id,"parent_resource_id" to null,"inherit_permissions" to emptyList<String>()),
                    e.op("canvases",id,jsonObjectOf("title" to title,"position" to 0,"visibility_mode" to mode,
                        "viewport" to jsonObjectOf("x" to 0,"y" to 0,"scale" to 1),"metadata_json" to "{}"),container=id)) +
                    if(grants.isEmpty()) emptyList() else listOf(jsonObjectOf("kind" to "resource_grants","resource_id" to id,"expected_revision" to "1","grants" to grants))
            }
            val row=e.receipt(result,"canvases",id)
            return jsonObjectOf("canvas" to JsonObject(row+jsonObjectOf("visibility" to visibility,"can_manage" to true)))
        }
        if(p.size<2) e.unsupported("canvas_operation")
        val canvasId=e.uuid(p[1]);val canvas=e.read("canvases",canvasId)
        val container=e.uuid(canvas.string("container_id") ?: throw TowerError.Malformed("canvas resource"))
        if(p.size==2 && method=="PATCH") {
            e.fields(input,setOf("title","expected_row_version"))
            e.expect(canvas,e.version(input),"stale_row_version")
            val title=input.string("title")?.trim()?.takeIf { it.isNotEmpty() && it.length<=200 } ?: throw TowerError.Http(422,"invalid_canvas_title",null)
            val result=e.transact("canvas-rename:$canvasId:${e.version(input)}",input) { listOf(e.op("canvases",canvasId,jsonObjectOf("title" to title),canvas)) }
            return jsonObjectOf("canvas" to e.receipt(result,"canvases",canvasId))
        }
        if(p.size !in 3..4 || p[2] !in setOf("naplets","elements")) e.unsupported("canvas_operation")
        val naplet=p[2]=="naplets"
        if(method=="POST" && p.size==3) {
            e.fields(input,if(naplet) setOf("source","title","layout") else setOf("kind","layout","data"))
            val frame=layout(input.obj("layout") ?: throw TowerError.Http(422,"invalid_canvas_layout",null))
            val source=if(naplet)input.obj("source") ?: throw TowerError.Http(422,"canvas_source_required",null) else JsonObject(emptyMap())
            val type=source.string("type") ?: "drawing"
            val sourceId=if(naplet)e.uuid(source.string("id") ?: throw TowerError.UnsafePath) else null
            if(naplet) {
                e.fields(source,setOf("type","id"))
                val table=when(type) {"document"->"docs";"task_tree","task_list"->"channels";"chat_thread"->"threads";"canvas"->"canvases";"html","excalidraw"->"files";else->e.unsupported("canvas_source")}
                e.read(table,sourceId!!) // Independently authorized; linking does not widen its resource.
            }
            val kind=if(naplet)"naplet" else input.string("kind")?.takeIf { it in setOf("text","rectangle","diamond","ellipse","arrow","line","draw","frame") } ?: throw TowerError.Http(422,"invalid_canvas_kind",null)
            val id=UUID.randomUUID().toString()
            val data=jsonObjectOf("canvas_id" to canvasId,"kind" to kind,"title" to input.string("title"),"source_type" to type,"source_record_id" to sourceId,
                "source_version_id" to null,"geometry" to geometry(frame),"sort_order" to frame["z"],
                "metadata_json" to jsonObjectOf("layout" to frame,"data" to (input.obj("data") ?: JsonObject(emptyMap()))).toString())
            val result=e.transact("canvas-item:$id",input) { listOf(e.op("canvas_elements",id,data,container=container)) }
            return jsonObjectOf((if(naplet)"naplet" else "element") to e.receipt(result,"canvas_elements",id))
        }
        if(p.size==4 && method in setOf("PATCH","DELETE")) {
            e.fields(input,if(method=="DELETE")setOf("expected_row_version") else if(naplet)setOf("layout","expected_row_version") else setOf("layout","data","expected_row_version"))
            val nativeId=e.uuid(p[3])
            var link: JsonObject? = null
            val row=try { e.read("canvas_elements",nativeId) } catch(error: TowerError.Http) {
                if(!naplet || error.status!=404) throw error
                val reference=e.read("canvas_naplets",nativeId)
                if(reference.string("canvas_id")!=canvasId || reference.string("container_id")!=container) throw TowerError.Http(404,"canvas_unavailable",null)
                link=reference
                e.read("canvas_elements",e.uuid(reference.string("element_id") ?: throw TowerError.Malformed("canvas naplet element")))
            }
            val id=e.uuid(row.string("id")!!)
            if(row.string("canvas_id")!=canvasId || row.string("container_id")!=container || (row.string("kind")=="naplet")!=naplet) throw TowerError.Http(404,"canvas_unavailable",null)
            e.expect(row,e.version(input),"stale_row_version")
            val meta=metadata(row)
            val saved=meta.obj("layout") ?: JsonObject((row.obj("geometry") ?: throw TowerError.Malformed("canvas saved geometry")) + ("z" to (row["sort_order"] ?: JsonPrimitive(1))))
            val frame=input.obj("layout")?.let(::layout) ?: saved
            val data=jsonObjectOf("geometry" to geometry(frame),"sort_order" to frame["z"],"metadata_json" to JsonObject(meta+jsonObjectOf("layout" to frame,"data" to (input.obj("data") ?: meta.obj("data") ?: JsonObject(emptyMap())))).toString())
            val result=e.transact("canvas-${method.lowercase()}:$id:${e.version(input)}",input) {
                listOfNotNull(
                    if(method=="DELETE" && link!=null) jsonObjectOf("kind" to "row_delete","table" to "canvas_naplets","key" to nativeId,"expected_row_version" to link!!.getValue("row_version").jsonPrimitive.content) else null,
                    if(method=="DELETE")jsonObjectOf("kind" to "row_delete","table" to "canvas_elements","key" to id,"expected_row_version" to e.version(input)) else e.op("canvas_elements",id,data,row))
            }
            return if(method=="DELETE")jsonObjectOf("deleted" to true) else jsonObjectOf((if(naplet)"naplet" else "element") to e.receipt(result,"canvas_elements",id))
        }
        e.unsupported("canvas_operation")
    }
}
