package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.transport.*
import java.util.Base64

/** Fresh-only composable wrapper. Unowned routes go to FreshCoreTransport, never to a typed network backend. */
class FreshCoreDocumentTransport(private val delegate: HttpTransport, val documents: FreshCoreDocumentClient) : HttpTransport {
    private val boundary get() = documents.boundary
    private val legacy get() = TowerAPI.base(boundary.workspaceId)
    private fun reply(value: JsonObject, status: Int = 200) = HttpResponse(status, value.toString().toByteArray())
    private fun uuid(value: String): String = TowerAPI.uuid(value).also { if (it != value) throw TowerError.UnsafePath }
    private fun number(row: JsonObject, field: String) = flexibleLong(row[field]) ?: throw TowerError.Malformed("fresh document $field")
    private suspend fun projected(table: String, id: String) = documents.materialize(table, documents.row(table,id))
    private suspend fun bytes(table: String, id: String, row: JsonObject): ByteArray = documents.objectBytes(table,id,
        row.string("storage_object_id") ?: throw TowerError.Malformed("fresh document object"),
        row.string("sha256_hex") ?: throw TowerError.Malformed("fresh document digest"),number(row,"size_bytes"))
    private fun encoded(row: JsonObject, bytes: ByteArray) = jsonObjectOf("encoding" to "base64", "base64_data" to Base64.getEncoder().encodeToString(bytes),
        "object_id" to row.string("storage_object_id"),"content_type" to row.string("content_type"),"sha256_hex" to row.string("sha256_hex"),"size_bytes" to row["size_bytes"])

    override suspend fun send(request: HttpRequest): HttpResponse = withContext(Dispatchers.IO) {
        documents.guard()
        val url = request.url.toHttpUrlOrNull() ?: throw TowerError.UnsafePath
        if (url.scheme + "://" + url.host + (if (url.port == 443 && url.scheme == "https") "" else ":${url.port}") != boundary.origin ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null ||
            request.header(TowerClient.APP_NPUB_HEADER)?.let { it != boundary.appNpub } == true) throw TowerError.UnsafePath
        val q = url.queryParameterNames.associateWith { name ->
            if (url.queryParameterValues(name).size != 1) throw TowerError.UnsafePath
            url.queryParameter(name)!!
        }
        val path = url.encodedPath
        val owned = path.startsWith("$legacy/docs/") || path.startsWith("$legacy/files/") ||
            path == "$legacy/storage/prepare" || path.startsWith("/api/v4/storage/") || path.startsWith("$legacy/edit-leases") ||
            path == "$legacy/canvases" || path.startsWith("$legacy/canvases/") ||
            Regex("${Regex.escape(legacy)}/channels/[^/]+/(docs|files|file-folders)").matches(path)
        if (!owned) return@withContext delegate.send(request)
        try { route(request,path,q) } catch (e: TowerError.Http) { reply(jsonObjectOf("code" to e.code), e.status) }
    }
    private suspend fun route(request: HttpRequest, path: String, q: Map<String,String>): HttpResponse {
        val method = request.method
        if (q.keys.any { it !in setOf("limit","cursor","version_id","entity_type","entity_id","status","row_version") }) return reply(jsonObjectOf("code" to "fresh_document_query_unsupported"),501)
        val input = request.body?.let {
            if (it.size > 12_000_000) throw TowerError.Malformed("fresh document request size")
            parseJsonObject(it,"fresh document input")
        } ?: JsonObject(emptyMap())
        if (path == "$legacy/storage/prepare" && method == "POST") return prepare(input)
        if (path.startsWith("/api/v4/storage/")) return storage(method,path,input)
        if (path.startsWith("$legacy/edit-leases")) return sessions(method,path,q,input)
        val p = path.removePrefix("$legacy/").split('/')
        if(p[0] == "canvases") {
            if(method == "GET" && p.size == 1) return reply(jsonObjectOf("workspace_id" to boundary.workspaceId,"complete" to true,
                "canvases" to documents.materializeRows("canvases",documents.rows("canvases"))))
            if(method == "GET" && p.size == 3 && p[2] == "snapshot") return reply(documents.canvasSnapshot(uuid(p[1])))
            if(method == "GET" && p.size == 5 && p[2] == "naplets" && p[4] == "html") {
                val canvasId = uuid(p[1]); val napletId = uuid(p[3])
                documents.row("canvases",canvasId)
                val link = try { documents.row("canvas_naplets",napletId) } catch(e: TowerError.Http) {
                    if(e.status != 404) throw e
                    val element = documents.row("canvas_elements",napletId)
                    if(element.string("kind") != "naplet" || element.string("source_type") != "html") throw TowerError.UnsafePath
                    JsonObject(element+jsonObjectOf("file_id" to element.string("source_record_id"),"file_version_id" to element.string("source_version_id")))
                }
                if(link.string("canvas_id") != canvasId) throw TowerError.UnsafePath
                val content = html(uuid(link.string("file_id")!!),link.string("file_version_id"))
                if(content.status !in 200..299) return content
                val payload = parseJsonObject(content.body,"canvas html")
                return reply(JsonObject(payload + jsonObjectOf("naplet_id" to napletId,"title" to link.string("title"))))
            }
            return reply(jsonObjectOf("code" to "fresh_canvas_operation_unsupported"),501)
        }
        if (p.size == 3 && p[0] == "channels" && p[2] in setOf("docs","files") && method == "POST") {
            val context = currentCoroutineContext()[FreshCoreDocumentContext] ?: return reply(jsonObjectOf("code" to "fresh_document_record_context_required"),409)
            if(context.boundary != boundary || context.table != p[2]) throw TowerError.UnsafePath
            val head = documents.row(context.table,context.recordId)
            if(head.string("container_id") != uuid(p[1])) throw TowerError.UnsafePath
            if(context.table == "files") return publishFile(context.recordId,input,true)
            if(input.keys.any { it !in setOf("title","summary","storage_object_id","metadata") }) return reply(jsonObjectOf("code" to "fresh_doc_create_fields_unsupported"),501)
            if(input.obj("metadata")?.toString()?.let { it != head.string("metadata_json") } == true) return reply(jsonObjectOf("code" to "fresh_doc_create_metadata_mismatch"),409)
            if(head.string("content_state") == "ready") {
                if(head.string("storage_object_id") != input.string("storage_object_id") || head.string("title") != input.string("title")) return reply(jsonObjectOf("code" to "fresh_doc_create_conflict"),409)
                bytes("docs",context.recordId,head)
                return reply(jsonObjectOf("doc" to documents.materialize("docs",head)))
            }
            val acquired = sessions("POST","$legacy/edit-leases/acquire",emptyMap(),jsonObjectOf("entity_type" to "document","entity_id" to context.recordId,
                "editor_session_id" to context.clientMutationId,"document_edit_protocol" to DOCUMENT_EDIT_PROTOCOL,"ttl_seconds" to 120))
            if(acquired.status !in 200..299) return acquired
            val lease = parseJsonObject(acquired.body,"fresh create lease").obj("lease")!!
            try {
                return patchDocument(context.recordId,JsonObject(input - "metadata" + jsonObjectOf("row_version" to head["row_version"],"base_available" to true,
                    "base_body_sha256_hex" to head.string("sha256_hex"),"lease_token" to lease.string("lease_token"))))
            } finally {
                withContext(NonCancellable) { runCatching { sessions("POST","$legacy/edit-leases/${lease.string("id")}/release",emptyMap(),jsonObjectOf("lease_token" to lease.string("lease_token"))) } }
            }
        }
        if (p.size == 3 && p[0] == "channels" && method == "GET") {
            val table = when(p[2]) { "docs" -> "docs"; "files" -> "files"; "file-folders" -> "file_folders"; else -> throw TowerError.UnsafePath }
            val rows = documents.rows(table,"container_id",uuid(p[1])).filter { it.string("content_state") != "uploading" }
            val result = documents.materializeRows(table,rows)
            return reply(jsonObjectOf((if(table == "file_folders") "folders" else table) to result,"next_cursor" to null))
        }
        if (p.size < 2 || p[0] !in setOf("docs","files")) throw TowerError.UnsafePath
        val table = p[0]; val id = uuid(p[1])
        if (table == "docs" && p.size == 2 && method == "PATCH") {
            return if (input.keys == setOf("title", "row_version", "lease_token")) renameDocument(id, input)
            else patchDocument(id, input)
        }
        if(table == "files" && p.size == 2 && method == "PATCH") return renameFile(id,input)
        if(table == "files" && p.size == 3 && p[2] == "versions" && method == "POST") return publishFile(id,input,false)
        if (p.size == 2 && method == "GET") return reply(jsonObjectOf((if(table == "docs") "doc" else "file") to projected(table,id)))
        if (p.size == 3 && method == "GET" && p[2] in setOf("body","object")) {
            val row = documents.row(table,id); val content = bytes(table,id,row)
            return reply(jsonObjectOf((if(table == "docs") "doc" else "file") to documents.materialize(table,row),
                (if(table == "docs") "body" else "object") to encoded(row,content)))
        }
        if (p.size == 3 && p[2] == "versions" && method == "GET") {
            val head = documents.row(table,id)
            if(q["cursor"]!=null) return reply(jsonObjectOf("code" to "fresh_version_cursor_unsupported"),501)
            val latest=table=="files" && q["limit"]=="1"
            val versions = if(latest) listOf(documents.row("file_versions",uuid(head.string("current_version_id") ?: throw TowerError.Malformed("current file version")))).also {
                if(it.single().string("file_id")!=id) throw TowerError.Malformed("current file version parent")
            } else documents.rows(if(table == "docs") "doc_versions" else "file_versions",if(table == "docs") "doc_id" else "file_id",id)
            if(versions.size > 200 || (table == "docs" && versions.sumOf { number(it,"size_bytes") } > 33_554_432)) throw TowerError.Http(413,"fresh_document_history_limit",null)
            return if (table == "files") reply(jsonObjectOf("file_id" to id,"current_version_id" to head.string("current_version_id"),
                "versions" to documents.materializeRows("file_versions",versions),"next_cursor" to null))
            else reply(jsonObjectOf("versions" to versions.map { row ->
                val content = bytes("docs",id,row)
                jsonObjectOf("workspace_id" to boundary.workspaceId,"doc_id" to id,"row_version" to row["saved_row_version"],
                    "title" to row.string("title"),"storage_object_id" to row.string("storage_object_id"),
                    "content" to jsonObjectOf("raw" to content.toString(Charsets.UTF_8),"content_type" to row.string("content_type")))
            },"next_cursor" to null))
        }
        if (table == "files" && p.size == 5 && p[2] == "versions" && p[4] == "object" && method == "GET") {
            val version = documents.row("file_versions",uuid(p[3]))
            if (version.string("file_id") != id) throw TowerError.Malformed("fresh file version parent")
            return HttpResponse(200,bytes("files",id,version))
        }
        if (p.size == 3 && p[2] == "comments" && method == "GET") {
            val comments = if(table == "docs") "doc_comments" else "file_comments"
            val parent = if(table == "docs") "doc_id" else "file_id"
            documents.row(table,id) // Current parent authority as well as each comment row is required.
            val head = documents.row(table,id)
            val rows = documents.rows(comments,parent,id).filter { row ->
                (q["version_id"] == null || row.string("file_version_id") == q["version_id"]) && (table in setOf("files","docs") || q["status"] == null || row.string("status") == q["status"])
            }
            val projectedComments = if(table in setOf("files","docs")) {
                val states = documents.rows(if(table=="files") "file_comment_resolutions" else "doc_comment_resolutions","container_id",head.string("container_id")!!)
                documents.materializeRows(comments,rows).map { row -> resolvedComment(row,states) }
                    .filter { q["status"] == null || it.string("comment_status") == q["status"] }
            } else documents.materializeRows(comments,rows)
            return reply(jsonObjectOf("file_id" to if(table == "files") id else null,"current_version_id" to head.string("current_version_id"),
                "comments" to projectedComments,"next_cursor" to null,"has_more" to false,"permissions" to if(table == "files") documents.fileCommentPermissions(head) else null))
        }
        if(table == "docs" && p.getOrNull(2) == "recoveries") return recoveries(id,p.drop(3),method,input)
        if(p.size in 3..4 && p[2] == "comments" && method in setOf("POST","PATCH")) return comment(table,id,p.getOrNull(3),input,method)
        if(p.size == 4 && p[2] == "comments" && method == "DELETE") {
            val comments = if(table == "docs") "doc_comments" else "file_comments"
            val cid = uuid(p[3]); val version = q["row_version"]?.toLongOrNull()?.takeIf { it > 0 } ?: throw TowerError.Malformed("fresh comment delete version")
            documents.transaction("comment-delete:$cid:$version",jsonObjectOf("parent" to id,"version" to version)) {
                documents.row(table,id)
                val prior = documents.row(comments,cid)
                if(prior.string(if(table == "docs") "doc_id" else "file_id") != id) throw TowerError.UnsafePath
                listOf(jsonObjectOf("kind" to "row_delete","table" to comments,"key" to cid,"expected_row_version" to version.toString()))
            }
            return reply(jsonObjectOf("deleted" to true))
        }
        if (table == "files" && p.size == 3 && p[2] == "html" && method == "GET") return html(id,q["version_id"])
        return reply(jsonObjectOf("code" to "fresh_document_operation_unsupported"),501)
    }
    private suspend fun renameFile(id: String,input: JsonObject): HttpResponse {
        if(input.keys.any { it !in setOf("display_name","description","folder_id","metadata","row_version") }) return reply(jsonObjectOf("code" to "fresh_file_fields_unsupported"),501)
        val result = documents.transaction("file-metadata:${stable("$id:$input")}",jsonObjectOf("id" to id,"input" to input)) {
            val head = documents.row("files",id)
            input.string("folder_id")?.let { folder -> if(documents.row("file_folders",uuid(folder)).string("container_id") != head.string("container_id")) throw TowerError.UnsafePath }
            val data = input.filterKeys { it in setOf("display_name","description","folder_id") }.toMutableMap()
            input.obj("metadata")?.let { data["metadata_json"] = JsonPrimitive(it.toString()) }
            listOf(documents.rowOperation("files",id,JsonObject(data),null,(input["row_version"]?.let(::flexibleLong) ?: number(head,"row_version")).toString()))
        }
        val row = result.objects("results")?.firstOrNull { it.string("table") == "files" && it.string("key") == id }?.obj("row") ?: throw TowerError.Malformed("fresh renamed file")
        return reply(jsonObjectOf("file" to documents.materialize("files",row)))
    }

    private suspend fun renameDocument(id: String, input: JsonObject): HttpResponse {
        documents.requireDocumentFencing()
        val version = number(input, "row_version")
        val title = input.string("title")
        require(version > 0 && !title.isNullOrBlank())
        val token = input.string("lease_token") ?: throw TowerError.Malformed("rename lease")
        val binding = documents.loadIntent("lease-token:${Sha256Hex.of(token.toByteArray())}")?.let {
            parseJsonObject(it.toByteArray(), "rename lease binding")
        } ?: return reply(jsonObjectOf("code" to "edit_session_invalid"), 409)
        if (binding.string("key") != id || binding.string("lease_token") != token) throw TowerError.UnsafePath
        val result = documents.transaction("doc-rename:${stable("$id:$input")}", input) {
            listOf(
                jsonObjectOf("kind" to "edit_session_assert", "table" to "docs", "key" to id,
                    "lease_id" to binding.string("id"), "lease_token" to token,
                    "editor_session_id" to binding.string("editor_session_id")),
                documents.rowOperation("docs", id, jsonObjectOf("title" to title), null, version.toString())
            )
        }
        val row = result.objects("results")?.firstOrNull { it.string("table") == "docs" && it.string("key") == id && it.obj("row") != null }
            ?.obj("row") ?: throw TowerError.Malformed("renamed document")
        return reply(jsonObjectOf("doc" to documents.materialize("docs", row)))
    }

    private suspend fun patchDocument(id: String,input: JsonObject,recoveryToResolve: JsonObject? = null,privateReceipt: JsonObject? = null): HttpResponse {
        documents.requireDocumentFencing()
        documents.verifyPrivateDocumentCapabilities()
        if(input.keys.any { it !in setOf("row_version","base_available","base_body_sha256_hex","storage_object_id","lease_token","title","summary") }) return reply(jsonObjectOf("code" to "fresh_doc_fields_unsupported"),501)
        val objectId = uuid(input.string("storage_object_id") ?: throw TowerError.Malformed("fresh doc storage"))
        val receipt = privateReceipt ?: descriptor(objectId)
        if(receipt.string("table") != "private_document_uploads" || receipt.string("target_doc_id") != id) throw TowerError.Malformed("fresh private doc object binding")
        val uploadId = uuid(receipt.string("key") ?: throw TowerError.Malformed("fresh private upload key"))
        val upload = documents.row("private_document_uploads",uploadId)
        if(upload.string("doc_id") != id || upload.string("storage_object_id") != objectId || upload.string("content_state") != "ready") throw TowerError.Malformed("fresh private upload ready")
        val identity = receipt.obj("identity")!!
        if(upload.string("sha256_hex") != identity.string("sha256_hex") || number(upload,"size_bytes") != number(identity,"size_bytes") || upload.string("content_type") != identity.string("content_type")) throw TowerError.Malformed("fresh private upload identity")
        val requestId = stable("doc-save:$id:$objectId:${input}:${recoveryToResolve?.string("id")}")
        val head = documents.row("docs",id)
        val replay = documents.loadIntent("doc-save:$requestId") != null
        if(!replay && (input.bool("base_available") == false || number(head,"row_version") != number(input,"row_version") || head.string("sha256_hex") != input.string("base_body_sha256_hex"))) return saveRecovery(id,input,receipt)
        val token = input.string("lease_token") ?: throw TowerError.Malformed("fresh doc lease")
        val binding = documents.loadIntent("lease-token:${Sha256Hex.of(token.toByteArray())}")?.let { parseJsonObject(it.toByteArray(),"fresh lease binding") }
            ?: return reply(jsonObjectOf("code" to "edit_session_invalid"),409)
        if(binding.string("key") != id || binding.string("lease_token") != token) throw TowerError.UnsafePath
        val versionId = stable("doc-version:$requestId")
        val result = try {
            documents.transaction("doc-save:$requestId",jsonObjectOf("id" to id,"input" to input)) {
                bytes("private_document_uploads",uploadId,JsonObject(identity + ("storage_object_id" to JsonPrimitive(objectId))))
                val version = jsonObjectOf("id" to versionId,"doc_id" to id,"saved_row_version" to number(input,"row_version")+1,
                    "title" to input.string("title"),"storage_object_id" to objectId,"content_type" to identity.string("content_type"),
                    "sha256_hex" to identity.string("sha256_hex"),"size_bytes" to identity["size_bytes"],"save_reason" to null,"metadata_json" to "{}")
                val values = jsonObjectOf("title" to input.string("title"),"summary" to input.string("summary"),"storage_object_id" to objectId,
                    "content_type" to identity.string("content_type"),"sha256_hex" to identity.string("sha256_hex"),"size_bytes" to identity["size_bytes"],
                    "current_version_id" to versionId,"content_state" to "ready")
                listOf(jsonObjectOf("kind" to "edit_session_assert","table" to "docs","key" to id,"lease_id" to binding.string("id"),
                    "lease_token" to token,"editor_session_id" to binding.string("editor_session_id")),
                    jsonObjectOf("kind" to "object_publish","source_table" to "private_document_uploads","source_key" to uploadId,"object_id" to objectId,"table" to "docs","key" to id),
                    documents.rowOperation("doc_versions",versionId,version,head.string("container_id")),
                    documents.rowOperation("docs",id,values,null,number(input,"row_version").toString())) + listOfNotNull(recoveryToResolve?.let {
                        documents.rowOperation("doc_recovery_versions",it.string("id")!!,jsonObjectOf("recovered" to true),null,number(it,"row_version").toString())
                    })
            }
        } catch(e: TowerError.Http) {
            if(e.status == 409 && e.code in setOf("row_conflict","stale_row_version","row_version_conflict")) return saveRecovery(id,input,receipt)
            if(e.status == 409 && e.code == "edit_session_invalid") {
                val preserved = parseJsonObject(saveRecovery(id,input,receipt).body,"private expired-session recovery")
                return reply(jsonObjectOf("code" to "edit_session_invalid","recovery" to preserved.obj("recovery")),409)
            }
            throw e
        }
        val row = result.objects("results")?.firstOrNull { it.string("table") == "docs" && it.string("key") == id && it.obj("row") != null }?.obj("row") ?: throw TowerError.Malformed("fresh saved doc")
        return reply(jsonObjectOf("doc" to documents.materialize("docs",row)))
    }
    private suspend fun saveRecovery(id: String,input: JsonObject,receipt: JsonObject): HttpResponse {
        val objectId = receipt.string("object_id")!!; val identity = receipt.obj("identity")!!
        val recoveryId = stable("recovery:$id:$objectId:${input}")
        val result = documents.transaction("recovery:$recoveryId",jsonObjectOf("doc" to id,"input" to input)) {
            val head = documents.row("docs",id)
            bytes("private_document_uploads",receipt.string("key")!!,JsonObject(identity + ("storage_object_id" to JsonPrimitive(objectId))))
            val data = jsonObjectOf("id" to recoveryId,"doc_id" to id,"base_row_version" to number(input,"row_version"),
                "private_upload_id" to receipt.string("key"),
                "storage_object_id" to objectId,"content_type" to identity.string("content_type"),"sha256_hex" to identity.string("sha256_hex"),
                "size_bytes" to identity["size_bytes"],"edit_session_id" to stable("recovery-editor:$recoveryId"),"recovered" to false,
                "metadata_json" to jsonObjectOf("title" to input.string("title"),"summary" to input.string("summary")).toString())
            listOf(documents.rowOperation("doc_recovery_versions",recoveryId,data,null))
        }
        val row = result.objects("results")?.firstOrNull { it.string("table") == "doc_recovery_versions" }?.obj("row") ?: throw TowerError.Malformed("fresh recovery result")
        return reply(jsonObjectOf("code" to "document_recovery_created","recovery" to recoveryProjection(row)),409)
    }
    private fun recoveryProjection(row: JsonObject): JsonObject {
        val meta = row.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"fresh recovery metadata") } ?: JsonObject(emptyMap())
        return JsonObject(row + jsonObjectOf("submitted_patch" to jsonObjectOf("title" to meta.string("title")),
            "submitted_body" to jsonObjectOf("storage_object_id" to row.string("storage_object_id")),"provenance" to jsonObjectOf("created_at" to row.string("created_at"))))
    }
    private suspend fun recoveries(id: String,p: List<String>,method: String,input: JsonObject): HttpResponse {
        documents.row("docs",id)
        if(p.isEmpty() && method == "GET") return reply(jsonObjectOf("recoveries" to documents.rows("doc_recovery_versions","doc_id",id).filter { it.bool("recovered") != true }.map(::recoveryProjection),"next_cursor" to null))
        if(p.size != 2) return reply(jsonObjectOf("code" to "fresh_recovery_operation_unsupported"),501)
        val rid = uuid(p[0]); val recovery = documents.row("doc_recovery_versions",rid)
        if(recovery.string("doc_id") != id) throw TowerError.UnsafePath
        val uploadId = uuid(recovery.string("private_upload_id") ?: throw TowerError.Http(501,"fresh_private_recovery_reference_required",null))
        val upload = documents.row("private_document_uploads",uploadId)
        if(upload.string("doc_id") != id || upload.string("storage_object_id") != recovery.string("storage_object_id") || upload.string("sha256_hex") != recovery.string("sha256_hex") || number(upload,"size_bytes") != number(recovery,"size_bytes")) throw TowerError.Malformed("fresh private recovery binding")
        if(p[1] == "body" && method == "GET") return reply(jsonObjectOf("recovery" to recoveryProjection(recovery),"body" to encoded(recovery,bytes("private_document_uploads",uploadId,recovery))))
        if(p[1] in setOf("promote","discard") && method == "POST") {
            if(p[1] == "promote") {
                val meta = recovery.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"fresh recovery metadata") } ?: JsonObject(emptyMap())
                val receipt = jsonObjectOf("table" to "private_document_uploads","key" to uploadId,"target_doc_id" to id,"object_id" to recovery.string("storage_object_id"),
                    "identity" to jsonObjectOf("sha256_hex" to upload.string("sha256_hex"),"size_bytes" to upload["size_bytes"],"content_type" to upload.string("content_type"),"file_name" to upload.string("file_name")))
                return patchDocument(id,JsonObject(input + jsonObjectOf("base_available" to true,"storage_object_id" to recovery.string("storage_object_id"),"title" to meta.string("title"),"summary" to meta.string("summary"))),recovery,receipt)
            }
            documents.transaction("recovery-resolve:$rid:${p[1]}",jsonObjectOf("id" to rid,"action" to p[1],"input" to input)) {
                listOf(documents.rowOperation("doc_recovery_versions",rid,jsonObjectOf("recovered" to true),null,number(recovery,"row_version").toString()))
            }
            return reply(jsonObjectOf("resolved" to true))
        }
        return reply(jsonObjectOf("code" to "fresh_recovery_operation_unsupported"),501)
    }

    private suspend fun sessions(method: String,path: String,q: Map<String,String>,input: JsonObject): HttpResponse {
        documents.requireDocumentFencing()
        val p = path.removePrefix("$legacy/edit-leases").trim('/').split('/').filter { it.isNotEmpty() }
        var doc: String
        var suffix: String
        val body: JsonObject?
        var protocol = DOCUMENT_EDIT_PROTOCOL
        var editor: String? = null
        if(method == "GET" && p.isEmpty()) {
            if(q["entity_type"] != "document") return reply(jsonObjectOf("code" to "fresh_edit_entity_unsupported"),501)
            doc = uuid(q["entity_id"] ?: throw TowerError.UnsafePath); suffix = ""; body = null
        } else if(method == "POST" && p == listOf("acquire")) {
            if(input.keys.any { it !in setOf("entity_type","entity_id","ttl_seconds","document_edit_protocol","editor_session_id","takeover","expected_lease_id") } || input.string("entity_type") != "document") return reply(jsonObjectOf("code" to "fresh_edit_fields_unsupported"),501)
            doc = uuid(input.string("entity_id") ?: throw TowerError.UnsafePath)
            protocol = input.string("document_edit_protocol") ?: DOCUMENT_EDIT_PROTOCOL
            if(protocol !in setOf(DOCUMENT_EDIT_PROTOCOL,CONCURRENT_DOCUMENT_EDIT_PROTOCOL)) return reply(jsonObjectOf("code" to "fresh_edit_protocol_unsupported"),501)
            editor = uuid(input.string("editor_session_id") ?: stable("default-editor:$doc"))
            val mode = if(protocol == CONCURRENT_DOCUMENT_EDIT_PROTOCOL) "concurrent" else "exclusive"
            if(input.bool("takeover") == true && input.string("expected_lease_id") == null) throw TowerError.Malformed("fresh takeover identity")
            body = jsonObjectOf("editor_session_id" to editor,"mode" to mode,"ttl_seconds" to (input["ttl_seconds"] ?: JsonPrimitive(120)),
                "client_mutation_id" to stable("acquire:$doc:$editor:${input.string("expected_lease_id")}:$mode"),
                *listOfNotNull(input.string("expected_lease_id")?.let { "expected_lease_id" to uuid(it) }).toTypedArray())
            suffix = "/acquire"
        } else if(method == "POST" && p.size == 2 && p[1] in setOf("renew","release")) {
            val leaseId = uuid(p[0]); val token = input.string("lease_token") ?: throw TowerError.Malformed("fresh lease token")
            val saved = documents.loadIntent("lease:$leaseId")?.let { parseJsonObject(it.toByteArray(),"fresh lease binding") }
                ?: return reply(jsonObjectOf("code" to "edit_session_invalid"),409)
            if(saved.string("lease_token") != token) return reply(jsonObjectOf("code" to "edit_session_invalid"),409)
            doc = uuid(saved.string("key")!!); protocol = saved.string("protocol")!!; editor = saved.string("editor_session_id")
            suffix = "/$leaseId/${p[1]}"
            body = jsonObjectOf("lease_token" to token,"client_mutation_id" to java.util.UUID.randomUUID().toString(),
                *listOfNotNull(if(p[1] == "renew") "ttl_seconds" to (input["ttl_seconds"] ?: JsonPrimitive(120)) else null).toTypedArray())
        } else return reply(jsonObjectOf("code" to "fresh_edit_operation_unsupported"),501)
        val response = documents.exchange(method,"/tables/docs/rows/$doc/edit-sessions$suffix",body?.toString()?.toByteArray(),allowErrors = true)
        if(response.status !in 200..299) return response
        val result = parseJsonObject(response.body,"fresh edit session")
        if(method == "GET") {
            val modes = result["modes"] as? JsonArray ?: throw TowerError.Malformed("fresh edit modes")
            val sessions = result.objects("sessions") ?: throw TowerError.Malformed("fresh edit sessions")
            if(sessions.any { it.containsKey("lease_token") }) throw TowerError.Malformed("fresh inspect token exposure")
            return reply(jsonObjectOf("document_edit_protocol" to DOCUMENT_EDIT_PROTOCOL,
                "document_edit_protocols" to listOfNotNull(DOCUMENT_EDIT_PROTOCOL,if(modes.any { it.jsonPrimitive.content == "concurrent" }) CONCURRENT_DOCUMENT_EDIT_PROTOCOL else null),
                "lease" to sessions.firstOrNull()))
        }
        if(p.lastOrNull() == "release") return reply(result)
        val lease = result.obj("session") ?: throw TowerError.Malformed("fresh acquired session")
        val leaseId = uuid(lease.string("id") ?: throw TowerError.Malformed("fresh lease id"))
        val token = lease.string("lease_token")?.takeIf { it.isNotEmpty() } ?: throw TowerError.Malformed("fresh lease token")
        if(lease.string("editor_session_id") != editor || lease.string("holder_actor_npub") != boundary.signerNpub || lease.string("expires_at").isNullOrEmpty() || lease.string("mode") != if(protocol == CONCURRENT_DOCUMENT_EDIT_PROTOCOL) "concurrent" else "exclusive") throw TowerError.Malformed("fresh lease acknowledgement")
        val binding = jsonObjectOf("table" to "docs","key" to doc,"id" to leaseId,"lease_token" to token,"editor_session_id" to editor,"protocol" to protocol)
        val previous = documents.loadIntent("lease:$leaseId")
        documents.persistIntent("lease:$leaseId",previous,binding.toString())
        val tokenKey = "lease-token:${Sha256Hex.of(token.toByteArray())}"
        val old = documents.loadIntent(tokenKey)
        documents.persistIntent(tokenKey,old,binding.toString())
        return reply(jsonObjectOf("document_edit_protocol" to protocol,"lease" to JsonObject(lease + jsonObjectOf("entity_type" to "document","entity_id" to doc))))
    }

    private fun stable(value: String) = java.util.UUID.nameUUIDFromBytes((boundary.id+"|documents|"+value).toByteArray()).toString()
    private suspend fun publishFile(id: String,input: JsonObject,create: Boolean): HttpResponse {
        val allowed = if(create) setOf("storage_object_id","display_name","description","folder_id","metadata","client_mutation_id","client_request_id")
            else setOf("storage_object_id","base_version_id","summary","client_mutation_id","metadata","operation")
        if(input.keys.any { it !in allowed }) return reply(jsonObjectOf("code" to "fresh_file_fields_unsupported"),501)
        val objectId = uuid(input.string("storage_object_id") ?: throw TowerError.Malformed("fresh file storage"))
        val receipt = descriptor(objectId)
        if(receipt.string("table") != "files" || receipt.string("key") != id || receipt.string("completed_at") == null) throw TowerError.Malformed("fresh file object binding")
        val identity = receipt.obj("identity")!!
        val requestId = input.string("client_mutation_id") ?: input.string("client_request_id") ?: stable("publish:$id:$objectId")
        val versionId = stable("version:$id:$requestId")
        val result = documents.transaction("file-publish:$requestId",jsonObjectOf("id" to id,"input" to input)) {
            val head = documents.row("files",id)
            if(create && head.string("content_state") != "uploading") throw TowerError.Http(409,"stale_base_version",null)
            if(!create && input.string("base_version_id") != head.string("current_version_id")) throw TowerError.Http(409,"stale_base_version",null)
            if(receipt.bool("multipart")!=true) bytes("files",id,JsonObject(identity + ("storage_object_id" to JsonPrimitive(objectId)))) // actual private bytes, size/hash checked
            val rowVersion = number(head,"row_version")
            val versionNumber = if(create) 1L else {
                val current = documents.row("file_versions",uuid(head.string("current_version_id")!!))
                if(current.string("file_id") != id) throw TowerError.Malformed("fresh file current parent")
                number(current,"saved_row_version") + 1
            }
            val name = input.string("display_name") ?: head.string("display_name")!!
            val meta = input.obj("metadata") ?: head.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"fresh file metadata") } ?: JsonObject(emptyMap())
            val versionMeta = jsonObjectOf("summary" to input.string("summary"),"operation" to input.string("operation"),"base_version_id" to head.string("current_version_id"))
            val version = jsonObjectOf("id" to versionId,"file_id" to id,"saved_row_version" to versionNumber,"display_name" to name,
                "storage_object_id" to objectId,"content_type" to identity.string("content_type"),"sha256_hex" to identity.string("sha256_hex"),
                "size_bytes" to identity["size_bytes"],"metadata_json" to versionMeta.toString())
            val values = jsonObjectOf("display_name" to name,"storage_object_id" to objectId,"content_type" to identity.string("content_type"),
                "sha256_hex" to identity.string("sha256_hex"),"size_bytes" to identity["size_bytes"],"current_version_id" to versionId,"content_state" to "ready",
                "metadata_json" to meta.toString(),"description" to (input["description"] ?: head["description"] ?: JsonNull),"folder_id" to (input["folder_id"] ?: head["folder_id"] ?: JsonNull))
            val priorAssets = if(create) emptyList() else documents.rows("file_assets","file_version_id",head.string("current_version_id")!!)
            if(priorAssets.size > 64 || priorAssets.any { it.string("file_id") != id }) throw TowerError.Malformed("fresh file version assets")
            listOf(documents.rowOperation("file_versions",versionId,version,head.string("container_id"))) + priorAssets.map { asset ->
                val path = asset.string("asset_path") ?: throw TowerError.Malformed("fresh asset path")
                val data = JsonObject(asset.filterKeys { it in setOf("file_id","asset_path","storage_object_id","content_type","sha256_hex","size_bytes","metadata_json") } + ("file_version_id" to JsonPrimitive(versionId)))
                documents.rowOperation("file_assets",stable("asset:$versionId:$path"),data,head.string("container_id"))
            } + documents.rowOperation("files",id,values,null,rowVersion.toString())
        }
        val rows = result.objects("results") ?: throw TowerError.Malformed("fresh file transaction")
        val head = rows.firstOrNull { it.string("table") == "files" && it.string("key") == id }?.obj("row") ?: throw TowerError.Malformed("fresh saved file")
        val version = rows.firstOrNull { it.string("table") == "file_versions" && it.string("key") == versionId }?.obj("row") ?: throw TowerError.Malformed("fresh saved version")
        return reply(jsonObjectOf("file" to documents.materialize("files",head),"version" to documents.materialize("file_versions",version),"replayed" to result.bool("replayed")),if(create)200 else 201)
    }

    private fun resolvedComment(row: JsonObject, states: List<JsonObject>): JsonObject {
        val found = states.filter { it.string("comment_id") == row.string("id") }
        if(found.size > 1) throw TowerError.Malformed("comment resolution natural key")
        val state = found.singleOrNull()
        if(state != null && state.string("container_id") != row.string("container_id")) throw TowerError.Malformed("comment resolution container")
        val status=state?.string("status") ?: row.string("comment_status") ?: row.obj("metadata")?.string("comment_status") ?: "open"
        return JsonObject(row + jsonObjectOf("comment_status" to status,"metadata" to JsonObject((row.obj("metadata") ?: JsonObject(emptyMap())) + ("comment_status" to JsonPrimitive(status))),
            "status_row_version" to (state?.get("row_version") ?: JsonPrimitive("0"))))
    }
    private suspend fun resolution(table: String, fileId: String, cid: String, input: JsonObject): HttpResponse {
        if(input.keys != setOf("row_version","comment_status","expected_status_row_version")) throw TowerError.Malformed("fresh comment status-only fields")
        val comments=if(table=="files") "file_comments" else "doc_comments"
        val states=if(table=="files") "file_comment_resolutions" else "doc_comment_resolutions"
        val parentField=if(table=="files") "file_id" else "doc_id"
        val status = input.string("comment_status")?.takeIf { it in setOf("open","resolved") } ?: throw TowerError.Malformed("comment status")
        val expected = InboxCommands.counter(input["expected_status_row_version"])
        val result = documents.transaction("$states:$cid:$expected:$status",jsonObjectOf("file" to fileId,"input" to input)) {
            val file = documents.row(table,fileId)
            val comment = documents.row(comments,cid)
            if(comment.string(parentField) != fileId || comment.string("container_id") != file.string("container_id") || table=="files" && comment.string("parent_comment_id") != null) throw TowerError.UnsafePath
            if(documents.fileCommentPermissions(file).bool("can_edit_source") != true) throw TowerError.Http(403,"source_write_required",null)
            val found = documents.rows(states,"comment_id",cid)
            if(found.size > 1) throw TowerError.Malformed("comment resolution natural key")
            val current = found.singleOrNull()
            if((current?.get("row_version")?.jsonPrimitive?.content ?: "0") != expected) throw TowerError.Http(409,"comment_status_conflict",null)
            val key = current?.string("id") ?: stable("comment-resolution:$cid")
            listOf(documents.rowOperation(states,key,jsonObjectOf("comment_id" to cid,"status" to status),
                if(current == null) file.string("container_id") else null,expected))
        }
        val row = documents.materialize(comments,documents.row(comments,cid))
        val state = result.objects("results")?.singleOrNull { it.string("table") == states }?.obj("row") ?: throw TowerError.Malformed("comment status receipt")
        return reply(jsonObjectOf("comment" to resolvedComment(row,listOf(state))))
    }
    private suspend fun comment(table: String,id: String,commentId: String?,input: JsonObject,method: String): HttpResponse {
        if(table in setOf("files","docs") && method == "PATCH" && input["comment_status"] != null) return resolution(table,id,uuid(commentId ?: throw TowerError.UnsafePath),input)
        val comments = if(table == "docs") "doc_comments" else "file_comments"
        val allowed = setOf("body","metadata","parent_comment_id","file_version_id","client_request_id","row_version","comment_status","anchor","mentions")
        if(input.keys.any { it !in allowed }) return reply(jsonObjectOf("code" to "fresh_comment_fields_unsupported"),501)
        val requestId = input.string("client_request_id") ?: input.obj("metadata")?.string("client_record_id")
            ?: if(method == "PATCH") stable("comment-edit:$commentId:${input}") else throw TowerError.Malformed("fresh comment retry identity")
        val cid = commentId?.let(::uuid) ?: stable("comment:$id:$requestId")
        val result = documents.transaction("comment:$cid:$requestId",jsonObjectOf("parent" to id,"input" to input)) {
            val head = documents.row(table,id)
            val prior = if(method == "PATCH") documents.row(comments,cid) else null
            val parentField = if(table == "docs") "doc_id" else "file_id"
            if(prior != null && prior.string(parentField) != id) throw TowerError.UnsafePath
            input.string("parent_comment_id")?.let { parent ->
                if(documents.row(comments,uuid(parent)).string(parentField) != id) throw TowerError.UnsafePath
            }
            val metadata = input.obj("metadata") ?: prior?.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"fresh comment metadata") } ?: JsonObject(emptyMap())
            val anchor = input.obj("anchor")
            val normalizedKeys = if(table == "docs") setOf("client_record_id","comment_status","anchor_doc_row_version","anchor_start_offset","anchor_end_offset","anchor_quote") else setOf("client_record_id","comment_status")
            val canonicalMetadata = JsonObject(metadata.filterKeys { it !in normalizedKeys } + listOfNotNull(anchor?.let { "anchor" to it }).toMap())
            val values = mutableMapOf<String,JsonElement>("body" to (input["body"] ?: prior?.get("body") ?: throw TowerError.Malformed("fresh comment body")),
                "status" to (input["comment_status"] ?: metadata["comment_status"] ?: prior?.get("status") ?: JsonPrimitive("open")),
                "metadata_json" to JsonPrimitive(canonicalMetadata.toString()))
            if(table == "docs") for((source,column) in listOf("anchor_doc_row_version" to "anchor_version","anchor_start_offset" to "anchor_from","anchor_end_offset" to "anchor_to","anchor_quote" to "anchor_quote")) metadata[source]?.let { values[column] = it }
            if(method == "POST") {
                values["id"] = JsonPrimitive(cid); values[parentField] = JsonPrimitive(id); values["client_record_id"] = JsonPrimitive(uuid(requestId))
                values["parent_comment_id"] = input["parent_comment_id"] ?: JsonNull
                if(table == "files") {
                    val versionId = uuid(input.string("file_version_id") ?: head.string("current_version_id") ?: throw TowerError.Malformed("fresh comment version"))
                    if(documents.row("file_versions",versionId).string("file_id") != id) throw TowerError.UnsafePath
                    values["file_version_id"] = JsonPrimitive(versionId)
                }
            }
            val expected=if(method=="POST") "0" else number(input,"row_version").toString()
            val proof=documents.commentMetadata(comments,id,head.string("container_id")!!,cid,(expected.toBigInteger()+java.math.BigInteger.ONE).toString(),values.getValue("body").jsonPrimitive.content,canonicalMetadata,input["mentions"] ?: input.obj("metadata")?.get("mentions"))
            values["metadata_json"]=JsonPrimitive(proof.toString())
            listOf(documents.rowOperation(comments,cid,JsonObject(values),if(method == "POST") head.string("container_id") else null,expected))
        }
        val row = result.objects("results")?.firstOrNull { it.string("table") == comments && it.string("key") == cid }?.obj("row") ?: throw TowerError.Malformed("fresh saved comment")
        val projected = documents.materialize(comments,row)
        return reply(jsonObjectOf("comment" to resolvedComment(projected,documents.rows(if(table=="files") "file_comment_resolutions" else "doc_comment_resolutions","comment_id",cid))))
    }

    private suspend fun prepare(input: JsonObject): HttpResponse {
        if (input.keys != setOf("content_type","size_bytes","file_name","sha256_hex","is_public") || input.bool("is_public") != false) throw TowerError.Malformed("fresh object prepare fields")
        if(number(input,"size_bytes") !in 1..8_388_608) return reply(jsonObjectOf("code" to "fresh_record_object_size_limit"),413)
        val context = currentCoroutineContext()[FreshCoreDocumentContext] ?: return reply(jsonObjectOf("code" to "fresh_document_record_context_required"),409)
        if (context.boundary != boundary) throw TowerError.UnsafePath
        // Provider labels have a smaller bound than native display names. The canonical Doc/File title stays intact.
        val identity = JsonObject(input.filterKeys { it != "is_public" } + ("file_name" to JsonPrimitive(input.string("file_name")?.take(128) ?: throw TowerError.Malformed("fresh object filename"))))
        val uploadContext = if(context.table == "docs") documents.documentUpload(context,identity) else context
        val objectRow = documents.prepareObject(uploadContext,identity)
        val id = uuid(objectRow.string("object_id") ?: throw TowerError.Malformed("fresh prepared object"))
        if (objectRow.string("logical_table") != uploadContext.table || objectRow.string("row_key") != uploadContext.recordId ||
            objectRow.string("sha256_hex") != input.string("sha256_hex") || number(objectRow,"size_bytes") != number(input,"size_bytes")) throw TowerError.Malformed("fresh prepared binding")
        val descriptor = jsonObjectOf("table" to uploadContext.table,"key" to uploadContext.recordId,"target_doc_id" to if(context.table == "docs") context.recordId else null,
            "object_id" to id,"identity" to identity,"completed_at" to objectRow.string("completed_at"))
        if(uploadContext.table == "private_document_uploads" && objectRow.string("completed_at") != null) {
            documents.objectBytes(uploadContext.table,uploadContext.recordId,id,identity.string("sha256_hex")!!,number(identity,"size_bytes"))
            privateUploadReady(descriptor)
        }
        val old = documents.loadIntent("object:$id")
        if (old == null) documents.persistIntent("object:$id",null,descriptor.toString())
        else {
            val previous = parseJsonObject(old.toByteArray(),"fresh object receipt")
            if (previous.string("table") != uploadContext.table || previous.string("key") != uploadContext.recordId || previous.obj("identity") != identity || previous.string("target_doc_id") != descriptor.string("target_doc_id")) throw TowerError.Malformed("fresh object receipt identity")
        }
        return reply(jsonObjectOf("object_id" to id,"upload_url" to "${boundary.origin}/api/v4/storage/$id","is_public" to false))
    }
    private suspend fun descriptor(id: String): JsonObject = documents.loadIntent("object:${uuid(id)}")?.let { parseJsonObject(it.toByteArray(),"fresh object receipt") }
        ?: throw TowerError.Http(409,"fresh_document_object_binding_required",null)
    private suspend fun privateUploadReady(desc: JsonObject) {
        val table = desc.string("table")!!;val key = desc.string("key")!!;val id = desc.string("object_id")!!;val identity = desc.obj("identity")!!
        val current = documents.row(table,key)
        if(current.string("doc_id") != desc.string("target_doc_id") || current.string("sha256_hex") != identity.string("sha256_hex") || number(current,"size_bytes") != number(identity,"size_bytes")) throw TowerError.Malformed("fresh private upload identity")
        if(current.string("content_state") == "ready") {
            if(current.string("storage_object_id") != id) throw TowerError.Malformed("fresh private upload pointer")
            return
        }
        documents.transaction("private-upload-ready:$id",jsonObjectOf("table" to table,"key" to key,"object_id" to id,"identity" to identity)) {
            listOf(documents.rowOperation(table,key,jsonObjectOf("storage_object_id" to id,"content_state" to "ready"),null,number(current,"row_version").toString()))
        }
    }
    private suspend fun storage(method: String,path: String,input: JsonObject): HttpResponse {
        val p = path.removePrefix("/api/v4/storage/").split('/')
        if(p.size !in 1..2) throw TowerError.UnsafePath
        val id = uuid(p[0]); val desc = descriptor(id); val identity = desc.obj("identity")!!
        val table = desc.string("table")!!; val key = desc.string("key")!!
        if (method == "PUT" && p.size == 1) {
            if (input.keys != setOf("base64_data")) throw TowerError.Malformed("fresh upload fields")
            val content = try { Base64.getDecoder().decode(input.string("base64_data")) } catch (_: IllegalArgumentException) { throw TowerError.Malformed("fresh upload encoding") }
            if(content.size.toLong() != number(identity,"size_bytes") || Sha256Hex.of(content) != identity.string("sha256_hex")) throw DocumentBodyError.Integrity
            val result = documents.uploadObject(table,key,id,content)
            if(result.string("object_id") != id || result.string("logical_table") != table || result.string("row_key") != key || result.string("sha256_hex") != identity.string("sha256_hex") || number(result,"size_bytes") != content.size.toLong() || result.string("completed_at") == null) throw TowerError.Malformed("fresh uploaded identity")
            if(table == "private_document_uploads") {
                privateUploadReady(desc)
            }
            val previous = documents.loadIntent("object:$id")!!
            val next = JsonObject(parseJsonObject(previous.toByteArray(),"fresh upload receipt") + ("completed_at" to result.getValue("completed_at")))
            documents.persistIntent("object:$id",previous,next.toString())
            return reply(result)
        }
        if(method == "POST" && p.getOrNull(1) == "complete") {
            if(input.keys != setOf("size_bytes","sha256_hex") || number(input,"size_bytes") != number(identity,"size_bytes") || input.string("sha256_hex") != identity.string("sha256_hex")) throw DocumentBodyError.Integrity
            // Completion is real only after the provider PUT succeeded and its receipt was durably saved.
            if(desc.string("completed_at") == null) throw TowerError.Http(409,"fresh_object_not_uploaded",null)
            documents.objectBytes(table,key,id,identity.string("sha256_hex")!!,number(identity,"size_bytes"))
            return reply(jsonObjectOf("object_id" to id,"completed_at" to desc.string("completed_at")))
        }
        if(method == "GET" && p.size == 1) {
            documents.row(table,key) // Reauthorize, never return a receipt as current authority.
            return reply(JsonObject(identity + jsonObjectOf("id" to id,"is_public" to false,"completed_at" to desc.string("completed_at"))))
        }
        if(method == "GET" && p.getOrNull(1) == "content") return HttpResponse(200,documents.objectBytes(table,key,id,identity.string("sha256_hex")!!,number(identity,"size_bytes")))
        return reply(jsonObjectOf("code" to "fresh_storage_operation_unsupported"),501)
    }
    private suspend fun html(id: String, requested: String?): HttpResponse {
        val head = documents.row("files",id)
        val versionId = uuid(requested ?: head.string("current_version_id") ?: throw TowerError.Malformed("fresh html version"))
        val version = documents.row("file_versions",versionId)
        if(version.string("file_id") != id) throw TowerError.Malformed("fresh html version parent")
        val html = bytes("files",id,version).toString(Charsets.UTF_8)
        // Persisted native source representations are kept byte-exact; assets are described by the app manifest.
        val assets = documents.rows("file_assets","file_version_id",versionId)
        if(assets.any { it.string("file_id") != id }) throw TowerError.Malformed("fresh html asset parent")
        val (manifestAssets,manifestError) = documents.htmlAssets(html)
        if(assets.isNotEmpty() && manifestAssets.isNotEmpty()) return reply(jsonObjectOf("code" to "fresh_html_mixed_asset_namespaces_unsupported"),501)
        val rendered = documents.inlineFileAssets(html,id,versionId,assets)
        return reply(jsonObjectOf("workspace_id" to boundary.workspaceId,"source" to jsonObjectOf("id" to id),
            "content" to jsonObjectOf("html" to rendered,"version_id" to versionId,"version_number" to version["saved_row_version"],
                "current_version_id" to head.string("current_version_id"),"digest" to version.string("sha256_hex"),"assets" to manifestAssets,"manifest_error" to manifestError),
            "versions" to documents.materializeRows("file_versions",documents.rows("file_versions","file_id",id))))
    }
}
