package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.sync.DurableWriteContext
import studio.otherstuff.ambulando.core.transport.*

/** Preferences only. These rows neither create notification items nor authorize a producer or push delivery. */
internal class FreshCorePersonalNotifications(private val e: FreshCorePersonalEngine) {
    private val categoryKeys = setOf("chat_threads_enabled","mentions_enabled","dms_enabled","comment_tags_enabled","task_assignments_enabled")
    private val defaults = JsonObject(categoryKeys.associateWith { JsonPrimitive(true) })
    private fun metadata(row: JsonObject) = row.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"fresh notification preferences") } ?: JsonObject(emptyMap())
    private suspend fun rows() = e.all("notification_preferences").filter { it.string("client_app_id") == NOTIFICATION_CLIENT_APP_ID }
    suspend fun route(method: String,p: List<String>,input: JsonObject): JsonObject {
        val global = p == listOf("notifications","preferences")
        val channel = p.getOrNull(2)?.let(e::uuid)
        if(!global && !(p.take(2) == listOf("notifications","channel-preferences") && p.size in 2..3)) e.unsupported("notification_operation")
        if(method != "GET") {
            if(global && method != "PATCH" || !global && (method != "PUT" || channel == null)) e.unsupported("notification_preference_operation")
            val context = currentCoroutineContext()[DurableWriteContext]
            if(context != null && context.boundary != e.boundary) throw TowerError.Malformed("fresh notification boundary")
            if(global && context == null) throw TowerError.Http(422,"fresh_durable_request_id_required",null)
            e.fields(input,if(global) categoryKeys else setOf("mode","expected_row_version"))
            if(global && (input.isEmpty() || input.values.any { (it as? JsonPrimitive)?.booleanOrNull == null })) throw TowerError.Malformed("fresh notification flags")
            if(!global && input.string("mode") !in setOf("all","mentions_only")) throw TowerError.Malformed("fresh notification mode")
            val key = "notification:"+(context?.itemId ?: "$channel:${e.version(input)}:${input.string("mode")}")
            e.transact(key,jsonObjectOf("path" to p,"input" to input)) {
                if(channel != null) {
                    val source = e.source("channel",channel)
                    if(source.string("kind") == "dm") throw TowerError.Http(400,"channel_mute_not_supported",null)
                }
                val found = rows().filter { it.string("channel_id") == channel }
                if(found.size > 1) throw TowerError.Malformed("fresh notification preference natural key")
                val current = found.singleOrNull()
                if(!global) e.expect(current,e.version(input),"channel_preference_conflict")
                val meta = current?.let(::metadata) ?: JsonObject(emptyMap())
                val categories = JsonObject(defaults + (meta.obj("categories_v1") ?: JsonObject(emptyMap())) + input.filterKeys { it in categoryKeys })
                val data = jsonObjectOf("channel_id" to channel,"client_app_id" to NOTIFICATION_CLIENT_APP_ID,"enabled" to true,
                    "mention_only" to (!global && input.string("mode") == "mentions_only"),
                    "metadata_json" to (if(global) JsonObject(meta + ("categories_v1" to categories)) else meta).toString())
                listOf(e.op("notification_preferences",current?.string("id") ?: e.stable("notification",channel ?: "workspace"),data,current))
            }
        }
        val own = rows()
        return if(global) {
            val found = own.filter { it.string("channel_id") == null }
            if(found.size > 1) throw TowerError.Malformed("fresh notification preference natural key")
            val categories = found.singleOrNull()?.let(::metadata)?.obj("categories_v1") ?: JsonObject(emptyMap())
            jsonObjectOf("identity" to jsonObjectOf("workspace_id" to e.boundary.workspaceId),"preferences" to JsonObject(defaults+categories))
        } else {
            val visible = ArrayList<JsonObject>()
            for(row in own.filter { it.string("channel_id") != null }) {
                val id = row.string("channel_id")!!
                try { e.source("channel",id) } catch(error: TowerError.Http) { if(error.status == 404 || error.status == 403) continue else throw error }
                visible += jsonObjectOf("channel_id" to id,"mode" to if(row.bool("mention_only") == true) "mentions_only" else "all","row_version" to row["row_version"])
            }
            // This app-owned revision covers the preference rows this implementation changes, not a producer cursor.
            val revision = own.fold(0L) { sum,row -> Math.addExact(sum,AppDataRow(row).rowVersion) }
            jsonObjectOf("identity" to jsonObjectOf("workspace_id" to e.boundary.workspaceId),"channel_preferences" to visible,"rules_revision" to revision)
        }
    }
}
