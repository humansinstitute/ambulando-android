package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.surfaces.PinRecord
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.time.Instant

/** Compose outside FreshCoreTransport. [client] is the raw network client; [next] is another app-owned adapter. */
class FreshCorePersonalTransport(
    client: TowerClient, boundary: WorkspaceBoundary, backend: CoreBackendApi, schemaJson: String,
    currentBoundary: suspend () -> WorkspaceBoundary?, intents: FreshCoreIntentStore, private val next: HttpTransport,
) : HttpTransport {
    private val e = FreshCorePersonalEngine(client,boundary,backend,schemaJson,currentBoundary,intents)
    private val inbox = FreshCoreInbox(e)
    private val agents = FreshCoreAgents(e)
    override suspend fun send(request: HttpRequest): HttpResponse = withContext(Dispatchers.IO) {
        e.guard(); val url = e.url(request)
        val p = url.encodedPath.removePrefix(e.legacy+"/").split('/')
        val owns = p.firstOrNull() in setOf("notifications","workspace-agents","agent-activities") || p.firstOrNull() == "feed-subscriptions" || p.firstOrNull() == "personal-wapps" ||
            p.take(2) in listOf(listOf("me","pins"),listOf("me","pin-order"),listOf("me","scope-order"),listOf("me","preferences")) ||
            p == listOf("record-sync","priority") && url.queryParameter("family") == "personal_pin" ||
            p == listOf("record-sync") && url.queryParameterNames == setOf("protocol_version","limit") && url.queryParameter("limit") == "1"
        if(!owns) return@withContext next.send(request).also { e.guard() }
        try {
            val allowedQuery = when {
                request.method != "GET" -> emptySet()
                p.firstOrNull() == "agent-activities" -> setOf("channel_id","thread_id","activity_id","cursor","limit","history_limit","before_sequence","after_commentary_cursor")
                p.firstOrNull() == "notifications" && p.getOrNull(1) !in setOf("preferences","channel-preferences") -> setOf("view","limit","cursor","category","source_app_id","client_app_id","after_seq","rules_revision","installation_id")
                p == listOf("record-sync","priority") -> setOf("cursor","limit","family")
                p == listOf("record-sync") -> setOf("protocol_version","limit")
                p == listOf("personal-wapps") || p.firstOrNull() == "feed-subscriptions" && p.size != 2 -> setOf("cursor","limit")
                else -> emptySet()
            }
            if((url.queryParameterNames - allowedQuery).isNotEmpty()) e.unsupported("query")
            if(p == listOf("record-sync") && url.queryParameter("protocol_version") != "1") e.unsupported("record_sync_version")
            val input = e.input(request)
            val cursor = url.queryParameter("cursor")
            val limit = url.queryParameter("limit")?.let { it.toIntOrNull()?.takeIf { n -> n in 1..200 } ?: throw TowerError.Malformed("fresh limit") } ?: 200
            val result = when {
                p == listOf("record-sync") && request.method == "GET" -> jsonObjectOf("personal_pin_order_version" to 1)
                p == listOf("record-sync","priority") && request.method == "GET" -> {
                    val page = e.page("personal_pins",cursor=cursor,limit=limit)
                    jsonObjectOf("protocol_version" to 1,"changes" to page.objects("rows")!!.map { row -> jsonObjectOf("family" to "personal_pin","id" to row["id"],"workspace_id" to e.boundary.workspaceId,
                        "operation" to if(row.string("deleted_at") == null) "upsert" else "delete","row" to pin(row)) },"has_more" to page["has_more"],"next_cursor" to page["after"])
                }
                p.size == 4 && p.take(2) == listOf("me","pins") && request.method == "PUT" -> setPin(p[2],e.uuid(p[3]),input)
                p == listOf("me","pin-order") && request.method == "POST" -> orderPins(input)
                p == listOf("me","scope-order") -> scopeOrder(request.method,input)
                p.size == 3 && p.take(2) == listOf("me","preferences") -> preference(request.method,p[2],input)
                p == listOf("personal-wapps") && request.method == "GET" -> {
                    val page = e.page("personal_wapps",cursor=cursor,limit=limit)
                    jsonObjectOf("personal_wapps" to page.objects("rows")!!.filter { it.string("deleted_at") == null }.map { row -> JsonObject(row + ("metadata" to metadata(row))) },"next_cursor" to page["after"])
                }
                p.first() in setOf("workspace-agents","agent-activities") -> agents.route(request.method,p,url.queryParameterNames.associateWith {url.queryParameter(it)!!},input)
                p.first() == "notifications" -> if(p.getOrNull(1) in setOf("preferences","channel-preferences")) FreshCorePersonalNotifications(e).route(request.method,p,input)
                    else inbox.route(request.method,p,url.queryParameterNames.associateWith {url.queryParameter(it)!!},input)
                p.first() == "feed-subscriptions" -> feed(request.method,p,input,cursor,limit)
                else -> e.unsupported("personal_operation")
            }
            e.guard(); e.response(result)
        } catch(error: TowerError.Http) { e.response(jsonObjectOf("code" to error.code),error.status) }
    }
    private fun metadata(row: JsonObject) = row.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"fresh personal metadata") } ?: JsonObject(emptyMap())
    private fun pin(row: JsonObject): JsonObject = JsonObject(row + mapOf("actor_id" to row.getValue("created_by_actor_id"),
        "thread_id" to if(row.string("resource_type") == "thread") row.getValue("resource_id") else JsonNull,"metadata" to metadata(row))).also { PinRecord.parse(it) }
    private suspend fun setPin(type: String, id: String, input: JsonObject): JsonObject {
        e.fields(input,setOf("pinned","expected_row_version","mutation_id"))
        if(PinRecord.ResourceType.from(type) == null) e.unsupported("pin_type")
        val expected = e.version(input); val mutation = input.string("mutation_id")?.let(e::uuid) ?: throw TowerError.Malformed("fresh pin mutation")
        val pinned = input.bool("pinned") ?: throw TowerError.Malformed("fresh pinned")
        var key: String? = null
        val result = e.transact("pin:$mutation",jsonObjectOf("type" to type,"id" to id,"input" to input)) {
            val source = e.source(type,id)
            val current = e.find("personal_pins","resource_id",id) { it.string("resource_type") == type }
            e.expect(current,expected,"thread_pin_conflict")
            val rowId = current?.string("id") ?: e.stable("pin","$type:$id"); key = rowId
            listOf(e.op("personal_pins",rowId,jsonObjectOf("resource_type" to type,"resource_id" to id,"scope_id" to source["scope_id"],"channel_id" to source["channel_id"],
                "pinned" to pinned,"pinned_at" to if(pinned) Instant.now().toString() else current?.string("pinned_at"),"order_position" to current?.get("order_position")),current))
        }
        val row = result.objects("results")?.singleOrNull { it.string("table") == "personal_pins" }?.obj("row") ?: throw TowerError.Malformed("fresh pin receipt")
        if(row.string("resource_type") != type || row.string("resource_id") != id || key?.let { it != row.string("id") } == true) throw TowerError.Malformed("fresh pin identity")
        return jsonObjectOf("pin" to pin(e.validate("personal_pins",row)))
    }
    private suspend fun orderPins(input: JsonObject): JsonObject {
        e.fields(input,setOf("resource_type","resource_id","expected_row_version","before","mutation_id"))
        val mutation = input.string("mutation_id")?.let(e::uuid) ?: throw TowerError.Malformed("fresh pin order mutation")
        val result = e.transact("pin-order:$mutation",input) {
            val rows = e.all("personal_pins").filter { it.bool("pinned") == true }.sortedWith { a,b -> PinRecord.displayOrder.compare(PinRecord.parse(pin(a)),PinRecord.parse(pin(b))) }.toMutableList()
            fun matches(row: JsonObject, ref: JsonObject) = row["resource_type"] == ref["resource_type"] && row["resource_id"] == ref["resource_id"]
            val moved = rows.singleOrNull { matches(it,input) } ?: throw TowerError.Http(409,"thread_pin_conflict",null)
            e.expect(moved,e.version(input),"thread_pin_conflict")
            rows.remove(moved)
            val before = input.obj("before")
            val at = if(before == null) rows.size else rows.indexOfFirst { matches(it,before) }.also { if(it < 0) throw TowerError.Http(409,"thread_pin_conflict",null) }
            before?.let { e.fields(it,setOf("resource_type","resource_id","expected_row_version")); e.expect(rows[at],e.version(it),"thread_pin_conflict") }
            rows.add(at,moved)
            if(rows.size > 100) e.unsupported("pin_order_size")
            rows.mapIndexed { index,row -> e.op("personal_pins",row.string("id")!!,jsonObjectOf("order_position" to index),row) }
        }
        return jsonObjectOf("pins" to result.objects("results")!!.map { entry -> pin(e.validate("personal_pins",entry.obj("row")!!)) })
    }
    private suspend fun preference(method: String, key: String, input: JsonObject): JsonObject {
        if(!Regex("[A-Za-z0-9._:-]{1,128}").matches(key)) throw TowerError.UnsafePath
        var row: JsonObject? = null
        if(method == "GET") row = e.find("private_preferences","preference_key",key)
        else if(method == "PUT") {
            e.fields(input,setOf("value","expected_row_version","mutation_id"))
            val mutation = input.string("mutation_id")?.let(e::uuid) ?: throw TowerError.Malformed("fresh preference mutation")
            if(input["value"] !is JsonPrimitive || input["value"]?.jsonPrimitive?.isString != true) throw TowerError.Malformed("fresh preference value")
            val result = e.transact("preference:$mutation",jsonObjectOf("key" to key,"input" to input)) {
                val current = e.find("private_preferences","preference_key",key); e.expect(current,e.version(input),"private_preference_conflict")
                listOf(e.op("private_preferences",current?.string("id") ?: e.stable("preference",key),jsonObjectOf("preference_key" to key,"value_text" to input["value"]),current))
            }
            row = result.objects("results")?.singleOrNull()?.obj("row")?.let { e.validate("private_preferences",it) } ?: throw TowerError.Malformed("fresh preference receipt")
            if(row.string("preference_key") != key) throw TowerError.Malformed("fresh preference key")
        } else e.unsupported("preference_operation")
        return jsonObjectOf("identity" to jsonObjectOf("workspace_id" to e.boundary.workspaceId),"preference" to row?.let { JsonObject(it + mapOf("actor_id" to it.getValue("created_by_actor_id"),"value" to (it["value_text"] ?: JsonNull))) })
    }
    private suspend fun scopeOrder(method: String, input: JsonObject): JsonObject {
        val key = "ambulando.scope-order.v1"
        if(method == "GET") {
            val rows = e.all("scope_orders").filter { metadata(it).bool("scope_order_included") != false }.sortedWith(compareBy({ it.getValue("order_position").jsonPrimitive.int },{it.string("scope_id")}))
            val token = e.find("private_preferences","preference_key",key)
            return jsonObjectOf("scope_order" to jsonObjectOf("scope_ids" to rows.map { it.getValue("scope_id") },"row_version" to (token?.get("row_version") ?: JsonPrimitive(0))))
        }
        if(method != "PUT") e.unsupported("scope_order_operation")
        e.fields(input,setOf("scope_ids","expected_row_version","mutation_id"))
        val ids = input.strings("scope_ids")?.map(e::uuid) ?: throw TowerError.Malformed("fresh scope order")
        if(ids.size > 90 || ids.toSet().size != ids.size) throw TowerError.Malformed("fresh scope order bound")
        val mutation = input.string("mutation_id")?.let(e::uuid) ?: throw TowerError.Malformed("fresh scope order mutation")
        val result = e.transact("scope-order:$mutation",input) {
            val token = e.find("private_preferences","preference_key",key); e.expect(token,e.version(input),"scope_order_conflict")
            val rows = e.all("scope_orders")
            val omitted = rows.filter { it.string("scope_id") !in ids && metadata(it).bool("scope_order_included") != false }
            if(ids.size+omitted.size+1 > 100) e.unsupported("scope_order_size")
            ids.mapIndexed { index,id ->
                e.read("scopes",id)
                val current = rows.singleOrNull { it.string("scope_id") == id }
                e.op("scope_orders",current?.string("id") ?: e.stable("scope-order",id),jsonObjectOf("scope_id" to id,"order_position" to index,
                    "metadata_json" to JsonObject((current?.let(::metadata) ?: JsonObject(emptyMap())) + ("scope_order_included" to JsonPrimitive(true))).toString()),current)
            } + omitted.map { row -> e.op("scope_orders",row.string("id")!!,jsonObjectOf("metadata_json" to JsonObject(metadata(row) + ("scope_order_included" to JsonPrimitive(false))).toString()),row) } + e.op("private_preferences",token?.string("id") ?: e.stable("preference",key),jsonObjectOf("preference_key" to key,"value_text" to JsonArray(ids.map(::JsonPrimitive)).toString()),token)
        }
        val token = result.objects("results")!!.single { it.string("table") == "private_preferences" }.obj("row")!!
        e.validate("private_preferences",token)
        return jsonObjectOf("scope_order" to jsonObjectOf("scope_ids" to ids,"row_version" to token["row_version"]))
    }
    private suspend fun feed(method: String, p: List<String>, input: JsonObject, cursor: String?, limit: Int): JsonObject {
        val id = p.getOrNull(1)?.let(e::uuid)
        val states = p.size == 3 && p[2] == "item-states"
        if(p.size > 3 || p.size == 3 && !states) e.unsupported("feed_operation")
        if(method == "GET") {
            if(states) e.read("feed_subscriptions",id!!)
            if(id != null && !states) return jsonObjectOf("subscription" to subscription(e.read("feed_subscriptions",id)))
            val page = e.page(if(states) "feed_item_states" else "feed_subscriptions",if(states) "subscription_id" else null,id?.let(::JsonPrimitive),cursor,limit)
            return jsonObjectOf((if(states) "item_states" else "subscriptions") to page.objects("rows")!!.filter { it.string("deleted_at") == null }.map { if(states) itemState(it) else subscription(it) },"next_cursor" to page["after"])
        }
        val mutation = input.string("mutation_id")?.let(e::uuid) ?: throw TowerError.Malformed("fresh feed mutation")
        val table = if(states) "feed_item_states" else "feed_subscriptions"
        e.fields(input,when(method) { "POST" -> setOf("mutation_id","expected_row_version","source","title"); "PATCH" -> setOf("mutation_id","expected_row_version","patch"); "DELETE" -> setOf("mutation_id","expected_row_version"); "PUT" -> setOf("mutation_id","expected_row_version","item_id","patch"); else -> e.unsupported("feed_operation") })
        val result = e.transact("feed:$mutation",jsonObjectOf("method" to method,"path" to p,"input" to input)) {
            if(states && method == "PUT") {
                val sub = e.read("feed_subscriptions",id!!); if(sub.bool("enabled") != true) throw TowerError.Http(409,"subscription_inactive",null)
                val item = input.string("item_id")?.takeIf { it.isNotEmpty() && it.toByteArray().size <= 1024 } ?: throw TowerError.Malformed("fresh feed item bound")
                val patch = input.obj("patch") ?: throw TowerError.Malformed("fresh feed patch"); e.fields(patch,setOf("read","saved","dismissed"))
                if(patch.isEmpty() || patch.values.any { (it as? JsonPrimitive)?.booleanOrNull == null }) throw TowerError.Malformed("fresh feed flags")
                val current = e.find(table,"subscription_id",id) { it.string("item_key") == item }; e.expect(current,e.version(input),"state_conflict")
                val values = jsonObjectOf("subscription_id" to id,"item_key" to item,"read" to (patch["read"] ?: current?.get("read") ?: JsonPrimitive(false)),
                    "starred" to (patch["saved"] ?: current?.get("starred") ?: JsonPrimitive(false)),"archived" to (patch["dismissed"] ?: current?.get("archived") ?: JsonPrimitive(false)))
                listOf(e.op(table,current?.string("id") ?: e.stable("feed-item","$id:$item"),values,current))
            } else if(p.size == 1 && method == "POST") {
                val source = input.obj("source") ?: throw TowerError.Malformed("fresh feed source")
                if(source.string("kind") != "public") e.unsupported("feed_wapp_authority")
                e.fields(source,setOf("kind","url","format"))
                if(source.string("format") !in setOf("rss","jsonfeed-1.1")) throw TowerError.Malformed("fresh feed format")
                val sourceUrl = source.string("url") ?: throw TowerError.Malformed("fresh feed url")
                val uri = java.net.URI(sourceUrl)
                if(uri.scheme !in setOf("http","https") || uri.host.isNullOrBlank() || uri.rawUserInfo != null || uri.rawFragment != null || sourceUrl.length > 2048) throw TowerError.Malformed("fresh feed url")
                val current = e.find(table,"source_url",sourceUrl)
                e.expect(current,e.version(input),"state_conflict")
                val values = jsonObjectOf("source_url" to sourceUrl,"title" to (input.string("title") ?: ""),"enabled" to true,"metadata_json" to jsonObjectOf("source" to source).toString())
                listOf(e.op(table,current?.string("id") ?: e.stable("feed-source",sourceUrl),values,current))
            } else if(id != null && !states && method in setOf("PATCH","DELETE")) {
                val current = e.read(table,id); e.expect(current,e.version(input),"state_conflict")
                val patch = if(method == "DELETE") jsonObjectOf("status" to "unsubscribed") else input.obj("patch") ?: throw TowerError.Malformed("fresh feed patch")
                e.fields(patch,setOf("status","title"))
                val values = buildMap<String,JsonElement> {
                    patch["status"]?.let { if(it.jsonPrimitive.content !in setOf("active","unsubscribed")) throw TowerError.Malformed("fresh feed status"); put("enabled",JsonPrimitive(it.jsonPrimitive.content == "active")) }
                    patch["title"]?.let { put("title",if(it == JsonNull) JsonPrimitive("") else it) }
                }
                if(values.isEmpty()) throw TowerError.Malformed("fresh feed patch")
                listOf(e.op(table,id,JsonObject(values),current))
            } else e.unsupported("feed_operation")
        }
        val row = result.objects("results")?.singleOrNull()?.obj("row")?.let { e.validate(table,it) } ?: throw TowerError.Malformed("fresh feed receipt")
        return jsonObjectOf((if(states) "item_state" else "subscription") to if(states) itemState(row) else subscription(row))
    }
    private fun subscription(row: JsonObject): JsonObject = JsonObject(row + mapOf("schema_version" to JsonPrimitive(1),"reader_actor_id" to row.getValue("created_by_actor_id"),
        "source" to (metadata(row)["source"] ?: throw TowerError.Malformed("fresh feed source missing")),"status" to JsonPrimitive(if(row.bool("enabled") == true) "active" else "unsubscribed")))
    private fun itemState(row: JsonObject): JsonObject = JsonObject(row + mapOf("schema_version" to JsonPrimitive(1),"reader_actor_id" to row.getValue("created_by_actor_id"),
        "item_id" to row.getValue("item_key"),"saved" to row.getValue("starred"),"dismissed" to row.getValue("archived")))
}
