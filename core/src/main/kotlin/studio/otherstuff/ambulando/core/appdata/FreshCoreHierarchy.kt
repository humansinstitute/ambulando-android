package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/** A move is reviewed against an exact read-only server preview; confirmation never refreshes its access delta. */
class FreshCoreHierarchy(
    client: TowerClient, private val boundary: WorkspaceBoundary, backend: CoreBackendApi, schema: String,
    current: suspend () -> WorkspaceBoundary?, intents: FreshCoreIntentStore,
) {
    private val engine=FreshCorePersonalEngine(client,boundary,backend,schema,current,intents)
    class Review internal constructor(internal val boundary:WorkspaceBoundary,internal val body:JsonObject) {
        val resourceId get()=body.string("resource_id")!!
        val parentId get()=body.string("parent_resource_id")
        val affectedCount get()=body.strings("affected_resource_ids")!!.size
        val gained get()=body.obj("access_changes")!!.objects("gained")!!
        val lost get()=body.obj("access_changes")!!.objects("lost")!!
        val digest get()=body.string("confirmation_sha256")!!
    }
    suspend fun previewPreservingInheritance(resourceId:String,parentId:String?):Review {
        val source=engine.graph().objects("resources")?.singleOrNull {it.string("id")==resourceId} ?: throw TowerError.Http(404,"unavailable",null)
        return preview(resourceId,parentId,source.strings("inherit_permissions") ?: throw TowerError.Malformed("resource inheritance"))
    }
    suspend fun preview(resourceId:String,parentId:String?,inherit:List<String>):Review=withContext(Dispatchers.IO) {
        engine.guard();engine.uuid(resourceId);parentId?.let(engine::uuid)
        require(inherit.distinct()==inherit && inherit.all {it in setOf("read","write","manage")})
        val input=jsonObjectOf("parent_resource_id" to parentId,"inherit_permissions" to inherit)
        val result=engine.generic("POST","/resources/$resourceId/move-preview",input).obj("preview") ?: throw TowerError.Malformed("move preview")
        if(result.string("workspace_id")!=boundary.workspaceId || result.string("app_npub")!=boundary.appNpub || result.string("requested_by_actor_id")!=engine.actor() ||
            result.string("resource_id")!=resourceId || result.string("parent_resource_id")!=parentId || result.strings("inherit_permissions")!=inherit ||
            result.string("confirmation_sha256")!=AppSchemaManifestDigest.of(JsonObject(result-"confirmation_sha256").toString()) ||
            result.strings("affected_resource_ids").isNullOrEmpty() || result.obj("access_changes")?.objects("gained")==null || result.obj("access_changes")?.objects("lost")==null)
            throw TowerError.Malformed("move preview binding")
        engine.guard();Review(boundary,result)
    }
    suspend fun confirm(review:Review):Unit=withContext(Dispatchers.IO) {
        require(review.boundary==boundary)
        engine.guard()
        val result=engine.transact("move:${review.digest}",review.body) {listOf(jsonObjectOf("kind" to "resource_move","resource_id" to review.resourceId,
            "parent_resource_id" to review.parentId,"inherit_permissions" to review.body["inherit_permissions"],"confirmation_sha256" to review.digest))}
        val moved=result.objects("results")?.singleOrNull {it.string("kind")=="resource_move"}?.obj("resource") ?: throw TowerError.Malformed("move receipt")
        if(moved.string("id")!=review.resourceId || moved.string("parent_resource_id")!=review.parentId) throw TowerError.Malformed("move receipt identity")
        engine.guard()
    }
}
