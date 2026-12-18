package studio.otherstuff.ambulando.core.workspaces

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import studio.otherstuff.ambulando.core.appdata.FreshCoreTransport
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.surfaces.PinRecord
import studio.otherstuff.ambulando.core.surfaces.PersonalWappRecord
import studio.otherstuff.ambulando.core.appdata.projectFreshCoreViewState
import studio.otherstuff.ambulando.core.transport.*

/** App-owned projection of the generic snapshot/delta journal into the existing partition.
 * A cursor advances only after every supported row has been written. Replaying a partial
 * page is safe because the local codecs compare canonical row versions. */
class CoreApplicationRuntime(
    private val adapter: FreshCoreTransport,
    private val store: LocalStore,
    private val boundary: WorkspaceBoundary,
    private val guard: suspend () -> Unit = {},
    override val transport: HttpTransport = adapter,
    private val connectionId: String? = null,
    private val project: suspend (studio.otherstuff.ambulando.core.appdata.FreshCoreSyncPage, String, kotlinx.serialization.json.JsonObject) -> kotlinx.serialization.json.JsonObject = { _, _, row -> row },
    override val largeTransfers: studio.otherstuff.ambulando.core.appdata.WorkspaceTransfers? = null,
    private val beginUpload: (suspend (studio.otherstuff.ambulando.core.appdata.FreshCoreDocumentContext, WriteItem) -> Unit)? = null,
    private val documentCreate: studio.otherstuff.ambulando.core.appdata.FreshCoreDocumentBegin? = null,
    private val pendingWrites: (suspend () -> Boolean)? = null,
    private val drainWrites: (suspend () -> Unit)? = null,
    private val validate: suspend () -> Unit,
) : WorkspaceApplicationRuntime {
    override suspend fun hasPendingWrites(): Boolean = pendingWrites?.invoke() == true
    /** App-owned queues send outside the catch-up lock, through the owning runtime's write-gated scheduler. */
    override suspend fun drainPendingWrites() {
        val drain = drainWrites ?: return
        withContext(StoreWriteFence(guard)) { guard(); drain(); guard() }
    }
    override suspend fun beginDocument(context: studio.otherstuff.ambulando.core.appdata.FreshCoreDocumentContext, channelId: String, name: String, contentType: String, metadata: kotlinx.serialization.json.JsonObject) {
        guard();check(context.boundary == boundary)
        checkNotNull(documentCreate) { "Document allocation is unavailable" }.invoke(context,channelId,name,contentType,metadata)
        guard()
    }
    override suspend fun beginDocumentUpload(context: studio.otherstuff.ambulando.core.appdata.FreshCoreDocumentContext, item: WriteItem) {
        guard()
        check(context.boundary == boundary)
        checkNotNull(beginUpload) { "Document upload allocation is unavailable" }.invoke(context,item)
        guard()
    }
    private val mutex = Mutex()
    private val cursorKey = "ambulando.core.all-families.cursor.v3:" + boundary.id
    override suspend fun catchUp() = kotlinx.coroutines.withContext(StoreWriteFence(guard)) { mutex.withLock {
        guard(); validate(); guard()
        var cursor = store.reader.state(cursorKey)
        var pages = 0
        var reset = false
        suspend fun flagPreviousProjection() {
            val w=boundary.workspaceId
            val targets = store.reader.scopes(w).map { AccessTarget.Scope(it.id) } + store.reader.channels(w).map { AccessTarget.Channel(it.id) }
            guard()
            store.writer.markAccessRemoved(w, targets)
            connectionId?.let {store.writer.resetFreshNotificationAccess(it,w)}
        }
        if(cursor==null) flagPreviousProjection()
        do {
            check(++pages <= 100) { "App catch-up exceeded this validation window" }
            val page = try { adapter.syncPage(cursor) } catch(error: TowerError.Http) {
                if(error.status!=409 || error.code!="reset_required" || reset) throw error
                reset=true
                flagPreviousProjection()
                guard()
                store.writer.saveCoreCursor(boundary,null)
                cursor=null
                adapter.syncPage(null)
            }
            guard()
            val dmChannels=(store.reader.channels(boundary.workspaceId).filter {it.kind=="dm"}.map {it.id}+
                page.rows.filter {it.table=="channels" && it.record.string("kind")=="dm"}.mapNotNull {it.record.string("id")}).toSet()
            for (entry in page.rows) {
                guard()
                val projected = project(page, entry.table, entry.record)
                val shaped = if(entry.table!="channels" && projected.string("container_id") in dmChannels && projected.string("scope_id")==null)
                    kotlinx.serialization.json.JsonObject(projected+("scope_id" to kotlinx.serialization.json.JsonPrimitive(studio.otherstuff.ambulando.core.appdata.FreshCoreCanonicalIds.directMessageScope(boundary.workspaceId,boundary.appNpub,boundary.signerNpub)))) else projected
                // Sync-encrypted workspace: open sealed messages before anything is stored; never keep ciphertext rows or unsupported sealed records.
                val row = studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption.openCoreRow(boundary.origin, boundary.workspaceId, entry.table, shaped) ?: continue
                guard()
                val w = boundary.workspaceId
                check(row.string("workspace_id") == w) { "App row belongs to another workspace" }
                // Keep every authorized metadata family durably in this exact partition before
                // publishing the cursor. Bodies/assets remain targeted reads on open.
                val id = row.string("id") ?: error("Missing app row key")
                guard()
                val prior=store.reader.coreMetadata(boundary,entry.table,id)
                if(prior!=null && studio.otherstuff.ambulando.core.appdata.AppDataRow(prior).rowVersionText.toBigInteger() >
                    studio.otherstuff.ambulando.core.appdata.AppDataRow(row).rowVersionText.toBigInteger()) continue
                store.writer.upsertCoreMetadata(boundary, entry.table, row)
                guard()
                if (row.string("record_state") == "deleted") {
                    val id = row.string("id") ?: error("Missing app tombstone key")
                    val tombstone = when (entry.table) {
                        "messages" -> Tombstone.Message(id)
                        "threads" -> Tombstone.Thread(id)
                        "tasks" -> Tombstone.Task(id)
                        "task_comments", "doc_comments" -> Tombstone.Comment(id)
                        "docs" -> Tombstone.Doc(id)
                        "files" -> Tombstone.File(id)
                        "reactions" -> Tombstone.Reaction(id)
                        else -> null
                    }
                    if (tombstone != null) { store.writer.applyTombstones(w, setOf(tombstone)); continue }
                    when(entry.table) {
                        "scopes" -> store.writer.markAccessRemoved(w,AccessTarget.Scope(id))
                        "channels" -> store.writer.markAccessRemoved(w,AccessTarget.Channel(id))
                        "canvases" -> store.writer.removeCanvas(w,id)
                        "agent_activities" -> store.writer.removeCoreAgentActivity(w,id)
                        "file_folders" -> store.writer.upsertFolders(w,row.string("channel_id") ?: error("Folder channel missing"),listOf(FolderRecord.parse(row)),complete=false)
                        "context_components" -> store.writer.removeContextComponent(w,id)
                        "context_references" -> store.writer.removeCoreContextReference(w,id)
                        "personal_pins" -> connectionId?.let { store.writer.upsertPins(it,w,listOf(PinRecord.parse(kotlinx.serialization.json.JsonObject(row+("pinned" to kotlinx.serialization.json.JsonPrimitive(false))))),complete=false) }
                        in PERSONAL_INBOX_CORE_TABLES -> store.writer.upsertPersonalInboxRow(w, entry.table, row)
                    }
                    continue
                }
                when (entry.table) {
                    "scopes" -> store.writer.upsertScopes(w, listOf(ScopeRecord.parse(row)), complete = false)
                    "channels" -> {
                        val channel = ChannelRecord.parse(row)
                        store.writer.upsertChannels(w, channel.scopeId, listOf(channel), complete = false)
                    }
                    "threads" -> store.writer.upsertThreads(w, listOf(ThreadRecord.parse(row)))
                    "messages" -> store.writer.upsertMessages(listOf(MessageRecord.parse(row)))
                    "reactions" -> store.writer.upsertReaction(ReactionRecord.parse(row))
                    "tasks" -> store.writer.upsertTasks(w, listOf(TaskRecord.parse(row)))
                    "task_comments" -> store.writer.upsertComments(w, listOf(CommentRecord.parse(row, CommentRecord.Parent.TASK)))
                    "canvases" -> store.writer.replaceCanvases(w,listOf(studio.otherstuff.ambulando.core.surfaces.CanvasRecord.parse(row,w)),complete=false)
                    "file_folders" -> {
                        val folder=FolderRecord.parse(row)
                        store.writer.upsertFolders(w,folder.channelId,listOf(folder),complete=false)
                    }
                    "docs" -> store.writer.upsertDocs(w, listOf(DocRecord.parse(row)))
                    "files" -> store.writer.upsertFiles(w, listOf(FileRecord.parse(row)))
                    "doc_comments" -> {
                        val state=store.reader.coreResolutionMetadata(boundary,"doc_comment_resolutions",id)?.takeIf {it.string("deleted_at")==null && it.string("container_id")==row.string("container_id")}
                        val metadata=row.obj("metadata") ?: kotlinx.serialization.json.JsonObject(emptyMap())
                        val resolved=if(state==null) row else kotlinx.serialization.json.JsonObject(row+jsonObjectOf("status_row_version" to state["row_version"],"metadata" to kotlinx.serialization.json.JsonObject(metadata+("comment_status" to state.getValue("status")))))
                        store.writer.upsertComments(w,listOf(CommentRecord.parse(resolved,CommentRecord.Parent.DOC)))
                    }
                    "doc_comment_resolutions" -> {
                        val sourceId=row.string("comment_id") ?: error("Missing resolution comment")
                        val source=store.reader.coreMetadata(boundary,"doc_comments",sourceId)
                        if(source!=null && source.string("record_state")!="deleted" && source.string("container_id")==row.string("container_id") &&
                            page.graph?.objects("resources")?.any {it.string("id")==source.string("container_id")}==true) {
                            val metadata=source.obj("metadata") ?: kotlinx.serialization.json.JsonObject(emptyMap())
                            val resolved=kotlinx.serialization.json.JsonObject(source+jsonObjectOf("status_row_version" to row["row_version"],"metadata" to kotlinx.serialization.json.JsonObject(metadata+("comment_status" to row.getValue("status")))))
                            store.writer.upsertComments(w,listOf(CommentRecord.parse(resolved,CommentRecord.Parent.DOC)))
                        }
                    }
                    "personal_pins" -> connectionId?.let { store.writer.upsertPins(it, w, listOf(PinRecord.parse(row)), complete = false) }
                    "personal_wapps" -> connectionId?.let { store.writer.replacePersonalWapps(it,w,listOf(PersonalWappRecord.parse(row)),complete=false) }
                    in PERSONAL_INBOX_CORE_TABLES -> store.writer.upsertPersonalInboxRow(w, entry.table, row)
                    // Remaining app-owned metadata is retained above, including owner-private
                    // rows and immutable version/asset descriptors. No eager byte hydration.
                }
            }
            // Private watermarks are never source authority. Join only independently cached
            // source rows whose container is in this page's current authorized graph.
            val sources=page.rows.mapNotNull { entry ->
                when(entry.table) {
                    "tasks" -> "task" to entry.record.string("id")!!
                    "threads" -> "thread" to entry.record.string("id")!!
                    "docs" -> "document" to entry.record.string("id")!!
                    "files" -> "file" to entry.record.string("id")!!
                    "resource_view_states" -> entry.record.string("resource_type")?.let { type -> entry.record.string("resource_id")?.let { type to it } }
                    else -> null
                }
            }.distinct()
            for((type,id) in sources) {
                guard()
                val table=when(type) {"task"->"tasks";"thread"->"threads";"document"->"docs";"file"->"files";else->continue}
                val source=store.reader.coreMetadata(boundary,table,id) ?: continue
                if(source.string("record_state") in setOf("deleted","archived")) continue
                if(page.graph?.objects("resources")?.none { it.string("id")==source.string("container_id") } != false) continue
                val view=store.reader.coreViewMetadata(boundary,type,id)?.takeIf { it.string("deleted_at")==null }
                if(source["activity_version"] == null || source["activity_version"] == kotlinx.serialization.json.JsonNull) continue // Unknown activity is not a zero counter.
                val joined=ViewStateRecord.parse(projectFreshCoreViewState(boundary,type,source,view))
                guard()
                store.writer.upsertViewStates(boundary.workspaceId,listOf(joined),complete=false)
            }
            guard()
            store.writer.saveCoreCursor(boundary, page.cursor)
            guard()
            cursor = page.cursor
        } while (page.hasMore || page.phase=="snapshot")
    } }
}

/** A known app connection can keep its cached partition open while an update is reviewed.
 * It never falls back to a legacy network route and never opens the write gate. */
class AppUpdateRequiredRuntime(private val message: String) : WorkspaceApplicationRuntime {
    override val transport = object : HttpTransport {
        override suspend fun send(request: HttpRequest): HttpResponse = throw IllegalStateException(message)
    }
    override suspend fun catchUp(): Unit = throw IllegalStateException(message)
}
