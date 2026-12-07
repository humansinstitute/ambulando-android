package studio.otherstuff.ambulando.core.store

import studio.otherstuff.ambulando.core.transport.string
import studio.otherstuff.ambulando.core.appdata.AppSchemaInstallationStore
import studio.otherstuff.ambulando.core.appdata.CoreConnectionDraftStore
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/** One SQLite transaction compares and replaces setup state; a competing screen
 * cannot overwrite a newer approval. Keys include every authority boundary. */
suspend fun StoreWriter.compareAndSetCoreState(key:String,expected:String?,replacement:String?):Boolean=write {
    if(db.textValue("SELECT value FROM app_state WHERE key=?",key)!=expected)return@write false
    if(replacement==null)db.run("DELETE FROM app_state WHERE key=?",key)
    else db.run("INSERT INTO app_state(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",key,replacement)
    emit(StoreTable.APP_STATE);true
}
class CatalogInstallationStore(private val store:LocalStore):AppSchemaInstallationStore {
    private fun key(boundary:WorkspaceBoundary)="ambulando.core.installation:"+boundary.id
    override suspend fun load(boundary:WorkspaceBoundary)=store.reader.state(key(boundary))
    override suspend fun compareAndSet(boundary:WorkspaceBoundary,expected:String?,replacement:String?)=store.writer.compareAndSetCoreState(key(boundary),expected,replacement)
}
class CatalogCoreConnectionDraft(private val store:LocalStore,origin:String,signer:String):CoreConnectionDraftStore {
    private val key="ambulando.core.connection:"+WorkspaceBoundary.digest(listOf(origin,signer))
    override suspend fun load()=store.reader.state(key)
    override suspend fun compareAndSet(expected:String?,replacement:String?)=store.writer.compareAndSetCoreState(key,expected,replacement)
}

/** An unfinished connection setup: the NStack, its pinned service identity and whether a workspace was chosen or a creation is pending. */
data class CoreConnectionDraftSummary(val origin: String, val service: String, val selectedWorkspaceId: String?, val creating: Boolean)

/** Drafts of this signer only, so a resume entry never exposes another identity's setup. Reading never contacts the network. */
suspend fun StoreReader.coreConnectionDrafts(signer: String): List<CoreConnectionDraftSummary> = read {
    query("SELECT value FROM app_state WHERE key LIKE ?", "ambulando.core.connection:%") { it.text(0) ?: "" }.mapNotNull { value ->
        runCatching {
            val root = studio.otherstuff.ambulando.core.transport.TowerJson.parseToJsonElement(value) as kotlinx.serialization.json.JsonObject
            fun text(name: String) = (root[name] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
            if (text("signer") != signer) return@runCatching null
            val selected = text("selected")
            val creating = root["creation"] is kotlinx.serialization.json.JsonObject
            if (selected == null && !creating) null else CoreConnectionDraftSummary(text("origin")!!, text("service")!!, selected, creating)
        }.getOrNull()
    }
}

/** Exact-boundary metadata journal cache; bodies remain targeted reads. */
suspend fun StoreWriter.upsertCoreMetadata(boundary: WorkspaceBoundary, table: String, row: kotlinx.serialization.json.JsonObject) = write {
    require(Regex("[a-z][a-z0-9_]*").matches(table))
    require(row.string("workspace_id") == boundary.workspaceId)
    val id = row.string("id") ?: error("Missing app row identity")
    val key = "ambulando.core.row.v1:${boundary.id}:$table:$id"
    val version = studio.otherstuff.ambulando.core.appdata.AppDataRow(row).rowVersionText.toBigInteger()
    val previous = db.textValue("SELECT value FROM app_state WHERE key=?", key)?.let {
        studio.otherstuff.ambulando.core.transport.parseJsonObject(it.toByteArray(), "cached app metadata")
    }
    if (previous != null && (previous == row || studio.otherstuff.ambulando.core.appdata.AppDataRow(previous).rowVersionText.toBigInteger() > version)) return@write
    db.run("INSERT INTO app_state(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", key, row.toString())
    if(table == "resource_view_states") {
        val type=row.string("resource_type") ?: error("Missing view resource type")
        val resource=row.string("resource_id") ?: error("Missing view resource identity")
        require(type in setOf("task","thread","document","file"))
        val alias="ambulando.core.view.v1:${boundary.id}:$type:$resource"
        val prior=db.textValue("SELECT value FROM app_state WHERE key=?",alias)?.let { studio.otherstuff.ambulando.core.transport.parseJsonObject(it.toByteArray(),"cached view identity") }
        require(prior == null || prior.string("id") == id || prior.string("deleted_at") != null) { "Duplicate private view identity" }
        db.run("INSERT INTO app_state(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",alias,row.toString())
    }
    if(table in setOf("doc_comment_resolutions","file_comment_resolutions")) {
        val comment=row.string("comment_id") ?: error("Missing resolution source")
        val alias="ambulando.core.resolution.v1:${boundary.id}:$table:$comment"
        val prior=db.textValue("SELECT value FROM app_state WHERE key=?",alias)?.let {studio.otherstuff.ambulando.core.transport.parseJsonObject(it.toByteArray(),"cached resolution")}
        require(prior==null || prior.string("id")==id || prior.string("deleted_at")!=null) {"Duplicate resolution identity"}
        db.run("INSERT INTO app_state(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",alias,row.toString())
    }
    emit(StoreTable.APP_STATE, boundary.workspaceId)
}
suspend fun StoreReader.coreMetadata(boundary: WorkspaceBoundary, table: String, id: String): kotlinx.serialization.json.JsonObject? =
    state("ambulando.core.row.v1:${boundary.id}:$table:$id")?.let { studio.otherstuff.ambulando.core.transport.parseJsonObject(it.toByteArray(), "cached app metadata") }

/** Sync cursor bookkeeping does not wake screens. Inherits StoreWriteFence from catch-up. */
suspend fun StoreWriter.saveCoreCursor(boundary: WorkspaceBoundary, cursor: String?) = write {
    val key = "ambulando.core.all-families.cursor.v3:" + boundary.id
    if(cursor == null) db.run("DELETE FROM app_state WHERE key=?",key)
    else db.run("INSERT INTO app_state(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",key,cursor)
}

suspend fun StoreReader.coreViewMetadata(boundary: WorkspaceBoundary, type: String, id: String): kotlinx.serialization.json.JsonObject? =
    state("ambulando.core.view.v1:${boundary.id}:$type:$id")?.let { studio.otherstuff.ambulando.core.transport.parseJsonObject(it.toByteArray(),"cached app view metadata") }

suspend fun StoreReader.coreResolutionMetadata(boundary:WorkspaceBoundary,table:String,comment:String):kotlinx.serialization.json.JsonObject? =
    state("ambulando.core.resolution.v1:${boundary.id}:$table:$comment")?.let {studio.otherstuff.ambulando.core.transport.parseJsonObject(it.toByteArray(),"cached resolution metadata")}
