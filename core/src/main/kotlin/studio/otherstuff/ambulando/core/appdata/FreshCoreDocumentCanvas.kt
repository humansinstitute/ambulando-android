package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.transport.*

/** Read native canvas frames and exact canonical File references without making canvas meaning a backend enum. */
internal suspend fun FreshCoreDocumentClient.canvasSnapshot(id: String): JsonObject {
    val canvas = row("canvases",id)
    val elements = rows("canvas_elements","canvas_id",id)
    val linked = rows("canvas_naplets","canvas_id",id)
    if(linked.any { link -> elements.none { it.string("id") == link.string("element_id") } }) throw TowerError.Malformed("canvas naplet element")
    val naplets = mutableListOf<JsonObject>(); val native = mutableListOf<JsonObject>()
    val projection = projection()
    for(element in elements) {
        val geometry = element.obj("geometry") ?: throw TowerError.Malformed("canvas geometry")
        val metadata = element.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"canvas element metadata") } ?: JsonObject(emptyMap())
        val layout = JsonObject((metadata.obj("layout") ?: JsonObject(emptyMap())) + geometry + ("z" to (element["sort_order"] ?: JsonPrimitive(0))))
        val link = linked.singleOrNull { it.string("element_id") == element.string("id") }
        val fileId = link?.string("file_id") ?: if(element.string("source_type") in setOf("file","html","excalidraw")) element.string("source_record_id") else null
        if(fileId == null) {
            if(element.string("kind") == "naplet") {
                val frame = jsonObjectOf("id" to element.string("id"),"layout" to layout,"row_version" to element["row_version"])
                try {
                    val sourceId = element.string("source_record_id") ?: throw TowerError.Malformed("canvas source id")
                    val type = element.string("source_type") ?: throw TowerError.Malformed("canvas source type")
                    val source = when(type) {
                        "document" -> row("docs",sourceId)
                        "task_list","task_tree" -> row("channels",sourceId)
                        "chat_thread" -> row("threads",sourceId)
                        "canvas" -> row("canvases",sourceId)
                        else -> throw TowerError.Http(501,"fresh_canvas_source_unsupported",null)
                    }
                    val content = when(type) {
                        "document" -> {
                            if(source.string("content_state") != "ready") {naplets += JsonObject(frame+jsonObjectOf("access" to "pending"));continue}
                            val bytes = objectBytes("docs",sourceId,source.string("storage_object_id") ?: throw TowerError.Malformed("canvas doc object"),
                                source.string("sha256_hex") ?: throw TowerError.Malformed("canvas doc digest"),flexibleLong(source["size_bytes"]) ?: throw TowerError.Malformed("canvas doc size"))
                            jsonObjectOf("body" to bytes.toString(Charsets.UTF_8))
                        }
                        "task_tree" -> {
                            val channel = materialize("channels",source,projection)
                            jsonObjectOf("channel_id" to sourceId,"channel_title" to source.string("name"),"scope_id" to channel.string("scope_id"),"can_create" to fileCommentPermissions(source,projection).bool("can_edit_source"))
                        }
                        "task_list" -> {
                            val tasks = rows("tasks","container_id",sourceId)
                            if(tasks.size > 200) throw TowerError.Http(413,"fresh_canvas_task_preview_limit",null)
                            jsonObjectOf("tasks" to tasks.map { jsonObjectOf("id" to it.string("id"),"title" to it.string("title"),"state" to it.string("state")) })
                        }
                        "chat_thread" -> {
                            val messages = rows("messages","thread_id",sourceId)
                            if(messages.size > 50) throw TowerError.Http(413,"fresh_canvas_chat_preview_limit",null)
                            jsonObjectOf("messages" to materializeRows("messages",messages).map { jsonObjectOf("id" to it.string("id"),"author" to it.string("sender_npub"),"body" to it.string("body"),"created_at" to it.string("created_at")) })
                        }
                        else -> JsonObject(emptyMap())
                    }
                    naplets += JsonObject(frame+jsonObjectOf("access" to "ready","title" to (element.string("title") ?: source.string("title") ?: source.string("name")),"source" to jsonObjectOf("type" to type,"id" to sourceId),"content" to content))
                } catch(e: CancellationException) {throw e}
                catch(e: TowerError.Http) {if(e.status !in setOf(403,404)) throw e;naplets += JsonObject(frame+jsonObjectOf("access" to "denied"))}
                continue
            }
            // Unknown element kinds remain in the native codec, which reports unsupported counts to the user.
            native += JsonObject(element + jsonObjectOf("layout" to layout,"data" to (metadata.obj("data") ?: metadata)))
            continue
        }
        val frame = jsonObjectOf("id" to (link?.string("id") ?: element.string("id")),"layout" to layout,"row_version" to element["row_version"])
        try {
            val file = row("files",fileId)
            val versionId = link?.string("file_version_id") ?: element.string("source_version_id") ?: file.string("current_version_id") ?: throw TowerError.Malformed("canvas file version")
            val version = row("file_versions",versionId)
            if(version.string("file_id") != fileId) throw TowerError.Malformed("canvas file version parent")
            val type = when(version.string("content_type")) { "text/html","application/xhtml+xml" -> "html"; "application/vnd.excalidraw+json" -> "excalidraw"; else -> "file" }
            val permissions = fileCommentPermissions(file,projection)
            naplets += JsonObject(frame + jsonObjectOf("access" to "ready","title" to (link?.string("title") ?: file.string("display_name")),
                "source" to jsonObjectOf("type" to type,"id" to fileId,"version_id" to versionId),"content" to jsonObjectOf("file_id" to fileId,
                    "current_version_id" to versionId,"current_version_number" to version["saved_row_version"],"sha256" to version.string("sha256_hex"),
                    "size_bytes" to version["size_bytes"],"can_write" to permissions.bool("can_edit_source"))))
        } catch(e: CancellationException) { throw e }
        catch(e: TowerError.Http) {
            if(e.status !in setOf(403,404)) throw e
            naplets += JsonObject(frame + jsonObjectOf("access" to "denied"))
        }
    }
    return jsonObjectOf("workspace_id" to boundary.workspaceId,"complete" to true,"canvas" to materialize("canvases",canvas,projection),"naplets" to naplets,"elements" to native)
}
