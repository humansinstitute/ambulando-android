package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.transport.*
import java.util.UUID

/** Recipient-side inbox projection. Durable delivery is produced by an explicitly
 * enrolled runtime; an inbox row is only a hint, never authority to its source. */
internal class FreshCoreInbox(private val e: FreshCorePersonalEngine) {
    companion object {
        val categories = linkedMapOf("mention" to "Mentions", "task_assignment" to "Task assignments", "comment_tag" to "Comment tags")
        fun id(name: String) = UUID.nameUUIDFromBytes(name.toByteArray(Charsets.UTF_8)).toString()
    }
    private fun number(row: JsonObject,key: String): Long = InboxCommands.counter(row[key]).toLongOrNull() ?: throw TowerError.Malformed("inbox counter overflow")
    private suspend fun own(table: String,actor: String): List<JsonObject> = e.all(table,"owner_actor_id",JsonPrimitive(actor)).also { rows ->
        if(rows.any {it.string("owner_actor_id") != actor}) throw TowerError.Malformed("inbox recipient")
    }
    private suspend fun head(actor: String): JsonObject {
        val rows=own("notification_heads",actor)
        val row=rows.singleOrNull() ?: throw TowerError.Http(503,"fresh_inbox_not_initialized",null)
        if(row.string("id") != id("ambulando:fresh-notification:head:${e.boundary.workspaceId}:$actor") || row.string("created_by_actor_id") != actor)
            throw TowerError.Malformed("inbox head provenance")
        return row
    }
    /** Explicit recipient initialization; no producer may import pre-activation history. */
    suspend fun initialize(): JsonObject {
        val actor=e.actor(); val current=own("notification_heads",actor)
        if(current.isNotEmpty()) return head(actor)
        val key=id("ambulando:fresh-notification:head:${e.boundary.workspaceId}:$actor")
        val result=e.transact("inbox-initialize:$key",jsonObjectOf("owner" to actor),batch=true) {
            listOf(e.op("notification_heads",key,jsonObjectOf("owner_actor_id" to actor,"head_seq" to "0","rules_revision" to "1","inbox_started_at" to java.time.Instant.now().toString())))
        }
        return e.receipt(result,"notification_heads",key)
    }
    private suspend fun project(row: JsonObject): JsonObject {
        val sourceTable=row.string("source_table") ?: throw TowerError.Malformed("inbox source")
        val sourceId=e.uuid(row.string("source_id") ?: throw TowerError.Malformed("inbox source id"))
        var source: JsonObject?=null
        if(row.string("source_app_id") == NOTIFICATION_CLIENT_APP_ID && row.string("category") in categories &&
            sourceTable in setOf("messages","tasks","task_comments","doc_comments","file_comments")) {
            try {
                source=e.read(sourceTable,sourceId)
                // The current row is fetched under the RECIPIENT signer, not a cached
                // producer snapshot. A removed parent must not leave comment text visible.
                when(sourceTable) {
                    "task_comments" -> e.read("tasks",e.uuid(source.string("task_id")!!))
                    "doc_comments" -> e.read("docs",e.uuid(source.string("doc_id")!!))
                    "file_comments" -> e.read("files",e.uuid(source.string("file_id")!!))
                }
                if(source.string(if(sourceTable.endsWith("_comments")) "updated_by_actor_id" else "created_by_actor_id") != row.string("source_actor_id") || number(source,"row_version") < number(row,"source_row_version")) source=null
                if(source != null && row.string("category") == "task_assignment" && (sourceTable != "tasks" || source.string("assigned_to_actor_id") != row.string("owner_actor_id"))) source=null
                if(source != null && row.string("category") == "comment_tag") {
                    val updater=e.directory().singleOrNull {it.string("actor_id")==source.string("updated_by_actor_id")}?.string("npub")
                    val verified=if(updater==null || sourceTable !in setOf("task_comments","doc_comments","file_comments")) null else try {FreshCoreCommentProtocol.verify(e.boundary,sourceTable,source,updater)} catch(_:TowerError.Malformed) {null}
                    if(verified==null || verified.event.id!=row.string("source_event_id") || verified.mentions.none {it.string("npub")==e.boundary.signerNpub}) source=null
                }
                if(source != null && row.string("category") == "mention") {
                    if(sourceTable != "messages") source=null else {
                        val mentions=e.all("message_mentions","message_id",JsonPrimitive(sourceId)).filter {it.string("mentioned_npub")==e.boundary.signerNpub}
                        val message=source
                        val valid=mentions.any { mention ->
                            try {FreshCoreMessagingRouting.verifyMention(e.boundary,message,mention).id == row.string("source_event_id")}
                            catch(_:TowerError.Malformed) {false}
                        }
                        if(!valid) source=null
                    }
                }
            } catch(error: TowerError.Http) {if(error.status in setOf(403,404)) source=null else throw error}
        }
        val accessible=source != null
        val target=source?.let { current ->
            val container=current.string("container_id")?.let(e::uuid)
            when(sourceTable) {
                "messages" -> jsonObjectOf("kind" to "message","channel_id" to container,"thread_id" to current["thread_id"],"message_id" to sourceId)
                "tasks" -> jsonObjectOf("kind" to "task","channel_id" to container,"task_id" to sourceId)
                "task_comments" -> jsonObjectOf("kind" to "task","channel_id" to container,"task_id" to current["task_id"])
                "doc_comments" -> jsonObjectOf("kind" to "document","channel_id" to container,"doc_id" to current["doc_id"])
                else -> jsonObjectOf("kind" to "file","channel_id" to container,"file_id" to current["file_id"])
            }
        }
        // Ignore persisted target/presentation strings. Target IDs and visible text
        // derive only from the current authorized source row.
        return jsonObjectOf("schema" to NotificationItem.SCHEMA,"version" to 1,"id" to row["id"],"workspace_id" to e.boundary.workspaceId,
            "change_seq" to row["change_seq"],"row_version" to row["row_version"],"category" to row["category"],"status" to row["status"],
            "source" to jsonObjectOf("app_id" to NOTIFICATION_CLIENT_APP_ID,"label" to "Ambulando"),"reasons" to emptyList<String>(),"severity" to "normal","origin" to "live",
            "presentation" to jsonObjectOf("title" to if(accessible) categories[row.string("category")] else NotificationItem.UNAVAILABLE_TITLE,
                "body" to (source?.string("title") ?: source?.string("body") ?: "")),
            "action" to jsonObjectOf("target" to target),"access" to if(accessible) "ok" else "unavailable",
            "state" to jsonObjectOf("read" to row["read"],"dismissed" to row["dismissed"],"archived" to row["archived"],"read_reason" to row["read_reason"]),
            "occurred_at" to row["occurred_at"],"updated_at" to row["updated_at"])
    }
    private fun enabled(item:JsonObject,rules:List<JsonObject>):Boolean {
        val category=item.string("category") ?: return false
        val matches=rules.filter {it.string("channel")=="inbox" && it.string("mode")!="default" && it.string("source_app_id") in setOf("*",NOTIFICATION_CLIENT_APP_ID) && it.string("category") in setOf("*",category) && it.string("client_app_id") in setOf("*",NOTIFICATION_CLIENT_APP_ID)}
        val best=matches.maxByOrNull {(if(it.string("source_app_id")==NOTIFICATION_CLIENT_APP_ID) 4 else 0)+(if(it.string("category")==category) 2 else 0)+(if(it.string("client_app_id")==NOTIFICATION_CLIENT_APP_ID) 1 else 0)}
        return best?.string("mode")?.let {it=="on"} ?: (category in categories)
    }
    private fun selected(row:JsonObject,view:String?,category:String?):Boolean {
        val item=NotificationItem.parse(row)
        if(category != null && item.category != category) return false
        return when(view ?: "inbox") {"all"->true;"archived"->item.state.archived;"unread"->item.unread;"inbox"->!item.state.archived && !item.state.dismissed && item.status=="active";else->throw TowerError.Malformed("inbox view")}
    }
    private fun tombstone(item:String,seq:JsonElement?,reason:String?)=jsonObjectOf("schema" to NotificationChange.TOMBSTONE_SCHEMA,"change_type" to "remove","id" to item,"change_seq" to seq,"removal_reason" to (reason ?: "unavailable"))
    suspend fun route(method:String,p:List<String>,q:Map<String,String>,input:JsonObject):JsonObject {
        if(p == listOf("notifications","initialize") && method=="POST") return jsonObjectOf("head" to initialize())
        if(p == listOf("notifications","categories") && method=="GET") return jsonObjectOf("sources" to listOf(jsonObjectOf("app_id" to NOTIFICATION_CLIENT_APP_ID,"label" to "Ambulando","registry_version" to 1,
            "categories" to categories.map {(key,label)->jsonObjectOf("category" to key,"label" to label,"default_severity" to "normal","default_inbox" to "on","default_alert" to "off","mandatory" to false)})))
        if(method=="POST" && p!=listOf("notifications","bulk")) e.unsupported("inbox_operation")
        val actor=e.actor(); val head=head(actor)
        if(p == listOf("notifications","rules")) return rules(method,actor,head,input)
        if(method=="POST" && p==listOf("notifications","bulk")) return bulk(actor,head,input)
        if(method=="PATCH" && p.size==3 && p[1]=="items") return patch(actor,head,e.uuid(p[2]),input)
        if(method != "GET") e.unsupported("inbox_operation")
        if(q["client_app_id"] != NOTIFICATION_CLIENT_APP_ID) throw TowerError.Malformed("inbox client app")
        if(q["source_app_id"]?.let {it != NOTIFICATION_CLIENT_APP_ID} == true) throw TowerError.Malformed("inbox source app")
        val seq=number(head,"head_seq");val revision=number(head,"rules_revision")
        val currentRules=own("notification_rules",actor)
        if(currentRules.any {it.string("created_by_actor_id")!=actor || it.string("updated_by_actor_id")!=actor}) throw TowerError.Malformed("recipient rule provenance")
        val result=when {
            p == listOf("notifications","changes") -> {
                val after=q["after_seq"]?.toLongOrNull()?.takeIf {it>=0} ?: throw TowerError.Malformed("inbox after")
                if(after>seq || q["rules_revision"]?.toLongOrNull()?.let {it!=revision}==true) throw TowerError.Http(410,"reset_required",null)
                val changes=own("notification_changes",actor).filter {number(it,"change_seq")>after && number(it,"change_seq")<=seq}.sortedBy {number(it,"change_seq")}
                val limit=q["limit"]?.toIntOrNull()?.coerceIn(1,200) ?: 200
                val page=changes.take(limit);val projected=ArrayList<JsonObject>()
                for(change in page) {
                    val itemId=e.uuid(change.string("item_id")!!)
                    if(change.string("change_type")=="remove") projected+=tombstone(itemId,change["change_seq"],change.string("removal_reason"))
                    else {
                        val item=try {e.read("notification_items",itemId)} catch(error:TowerError.Http) {if(error.status==404) null else throw error}
                        if(item==null) projected+=tombstone(itemId,change["change_seq"],"unavailable")
                        else {
                            if(item.string("owner_actor_id")!=actor) throw TowerError.Malformed("inbox change recipient")
                            // Superseded changes are consumed without returning newer state
                            // beyond this page's sequence boundary; its current change follows.
                            if(number(item,"change_seq")==number(change,"change_seq")) projected+=if(enabled(item,currentRules)) project(item) else tombstone(itemId,change["change_seq"],"rules_changed")
                        }
                    }
                }
                val more=changes.size>page.size
                jsonObjectOf("changes" to projected,"head_seq" to seq,"rules_revision" to revision,"through_seq" to if(more) number(page.last(),"change_seq") else seq,"has_more" to more)
            }
            p.size==3 && p[1]=="items" -> {
                val item=e.read("notification_items",e.uuid(p[2]));if(item.string("owner_actor_id")!=actor) throw TowerError.Http(404,"unavailable",null)
                jsonObjectOf("item" to if(enabled(item,currentRules)) project(item) else tombstone(item.string("id")!!,item["change_seq"],"rules_changed"))
            }
            else -> {
                val items=own("notification_items",actor).filter {number(it,"change_seq")<=seq && enabled(it,currentRules)}.map {project(it)}
                val unread=items.filter {NotificationItem.parse(it).unread}
                val counts=jsonObjectOf("unread_total" to unread.size,"by_category" to unread.groupingBy {it.string("category")!!}.eachCount(),"by_source_app" to mapOf(NOTIFICATION_CLIENT_APP_ID to unread.size),"head_seq" to seq,"rules_revision" to revision,"inbox_started_at" to head["inbox_started_at"])
                if(p==listOf("notifications","counts")) counts
                else if(p==listOf("notifications","items")) {
                    val cursor=q["cursor"]?.split(':')
                    if(cursor != null && (cursor.size!=3 || cursor[0]!=seq.toString() || cursor[1]!=revision.toString() || cursor[2].toLongOrNull()==null)) throw TowerError.Http(410,"reset_required",null)
                    val before=cursor?.get(2)?.toLong() ?: Long.MAX_VALUE
                    val visible=items.filter {number(it,"change_seq")<before && selected(it,q["view"],q["category"])}.sortedByDescending {number(it,"change_seq")}
                    val limit=q["limit"]?.toIntOrNull()?.coerceIn(1,100) ?: 50
                    val page=visible.take(limit)
                    jsonObjectOf("items" to page,"head_seq" to seq,"rules_revision" to revision,"inbox_started_at" to head["inbox_started_at"],"counts" to counts,"next_cursor" to if(visible.size>page.size) "$seq:$revision:${number(page.last(),"change_seq")}" else null)
                } else e.unsupported("inbox_read")
            }
        }
        if(head(actor)["row_version"] != head["row_version"]) throw TowerError.Http(409,"fresh_inbox_snapshot_changed",null)
        return result
    }
    private suspend fun patch(actor:String,head:JsonObject,id:String,input:JsonObject):JsonObject {
        e.fields(input,setOf("mutation_id","expected_row_version","observed_change_seq","patch"))
        val mutation=e.uuid(input.string("mutation_id") ?: throw TowerError.Malformed("inbox mutation"))
        val flags=input.obj("patch") ?: throw TowerError.Malformed("inbox patch")
        e.fields(flags,setOf("read","dismissed","archived"));if(flags.isEmpty() || flags.values.any {(it as? JsonPrimitive)?.booleanOrNull==null}) throw TowerError.Malformed("inbox flags")
        val result=e.transact("inbox-state:$mutation",input,batch=true) {
            val item=e.read("notification_items",id)
            if(item.string("owner_actor_id")!=actor) throw TowerError.Http(404,"unavailable",null)
            e.expect(item,e.version(input),"state_conflict")
            if(InboxCommands.counter(input["observed_change_seq"]) != InboxCommands.counter(item["change_seq"])) throw TowerError.Http(409,"state_conflict",null)
            val seq=Math.addExact(number(head,"head_seq"),1).toString()
            listOf(e.op("notification_heads",head.string("id")!!,jsonObjectOf("head_seq" to seq),head),
                e.op("notification_items",id,JsonObject(flags+jsonObjectOf("change_seq" to seq)),item),
                e.op("notification_changes",Companion.id("ambulando:fresh-notification:change:${e.boundary.workspaceId}:$actor:$seq"),jsonObjectOf("owner_actor_id" to actor,"change_seq" to seq,"item_id" to id,"change_type" to "upsert","item_row_version" to (number(item,"row_version")+1).toString(),"removal_reason" to null)))
        }
        return jsonObjectOf("item" to project(e.receipt(result,"notification_items",id)))
    }
    private suspend fun bulk(actor:String,observedHead:JsonObject,input:JsonObject):JsonObject {
        e.fields(input,setOf("mutation_id","op","selector"))
        val mutation=e.uuid(input.string("mutation_id") ?: throw TowerError.Malformed("inbox bulk mutation"))
        val selector=input.obj("selector") ?: throw TowerError.Malformed("inbox selector")
        e.fields(selector,setOf("ids","client_app_id","up_to_seq","view","category"))
        if(selector.string("client_app_id")!=NOTIFICATION_CLIENT_APP_ID) throw TowerError.Malformed("inbox client app")
        val op=NotificationBulkOp.from(input.string("op")) ?: throw TowerError.Malformed("inbox bulk op")
        val flags=when(op) {NotificationBulkOp.MARK_READ->jsonObjectOf("read" to true);NotificationBulkOp.MARK_UNREAD->jsonObjectOf("read" to false);NotificationBulkOp.DISMISS->jsonObjectOf("dismissed" to true);NotificationBulkOp.ARCHIVE->jsonObjectOf("archived" to true);NotificationBulkOp.UNARCHIVE->jsonObjectOf("archived" to false)}
        val limit=selector["up_to_seq"]?.let {number(selector,"up_to_seq")} ?: number(observedHead,"head_seq")
        val ids=selector.strings("ids")?.map(e::uuid)?.toSet()
        if(ids==null && selector["up_to_seq"]==null) throw TowerError.Malformed("inbox bulk boundary")
        // Capture exact rows before chunking. A changed item fails CAS, rather than
        // applying an old bulk action to activity arriving after the user's view.
        val selection=e.freeze("inbox-bulk:$mutation",input) {
            val rows=own("notification_items",actor).filter {number(it,"change_seq")<=limit && (ids==null || it.string("id") in ids)}
            val chosen=ArrayList<JsonObject>()
            for(row in rows) if(ids!=null || selected(project(row),selector.string("view"),selector.string("category"))) chosen+=row
            jsonObjectOf("rows" to chosen,"up_to_seq" to limit)
        }
        val chosen=selection.objects("rows") ?: throw TowerError.Malformed("inbox bulk selection")
        var affected=0
        for((chunkIndex,chunk) in chosen.chunked(49).withIndex()) {
            val currentHead=head(actor)
            val result=e.transact("inbox-bulk:$mutation:$chunkIndex",jsonObjectOf("input" to input,"ids" to chunk.map {it["id"]}),batch=true) {
                var seq=number(currentHead,"head_seq")
                val operations=ArrayList<JsonObject>()
                for(row in chunk) {
                    seq=Math.addExact(seq,1);val itemId=row.string("id")!!
                    operations+=e.op("notification_items",itemId,JsonObject(flags+jsonObjectOf("change_seq" to seq.toString())),row)
                    operations+=e.op("notification_changes",id("ambulando:fresh-notification:change:${e.boundary.workspaceId}:$actor:$seq"),jsonObjectOf("owner_actor_id" to actor,"change_seq" to seq.toString(),"item_id" to itemId,"change_type" to "upsert","item_row_version" to Math.addExact(number(row,"row_version"),1).toString(),"removal_reason" to null))
                }
                operations+e.op("notification_heads",currentHead.string("id")!!,jsonObjectOf("head_seq" to seq.toString()),currentHead)
            }
            affected+=result.objects("results")?.count {it.string("table")=="notification_items"} ?: throw TowerError.Malformed("bulk receipt")
        }
        return jsonObjectOf("affected" to affected,"through_seq" to selection["up_to_seq"])
    }
    private suspend fun rules(method:String,actor:String,head:JsonObject,input:JsonObject):JsonObject {
        if(method=="PUT") {
            e.fields(input,setOf("mutation_id","rules"));val mutation=e.uuid(input.string("mutation_id") ?: throw TowerError.Malformed("inbox rules mutation"))
            val requested=input.objects("rules")?.takeIf {it.size in 1..50} ?: throw TowerError.Malformed("inbox rules")
            e.transact("inbox-rules:$mutation",input,batch=true) {
                val current=own("notification_rules",actor)
                val ops=requested.map { rule ->
                    e.fields(rule,setOf("source_app_id","category","client_app_id","channel","mode","expected_row_version"))
                    val source=rule.string("source_app_id")!!;val category=rule.string("category")!!;val client=rule.string("client_app_id")!!;val channel=rule.string("channel")!!
                    if(source !in setOf("*",NOTIFICATION_CLIENT_APP_ID) || category !in categories.keys+"*" || client !in setOf("*",NOTIFICATION_CLIENT_APP_ID) || channel !in setOf("inbox","alert") || rule.string("mode") !in setOf("on","off","default")) throw TowerError.Malformed("inbox rule key")
                    val found=current.filter {it.string("source_app_id")==source && it.string("category")==category && it.string("client_app_id")==client && it.string("channel")==channel}
                    if(found.size>1) throw TowerError.Malformed("inbox rule natural key")
                    val old=found.singleOrNull();e.expect(old,e.version(rule),"rules_conflict")
                    e.op("notification_rules",old?.string("id") ?: id("ambulando:fresh-notification:rule:${e.boundary.workspaceId}:$actor:$source:$category:$client:$channel"),JsonObject(rule.filterKeys {it!="expected_row_version"}+jsonObjectOf("owner_actor_id" to actor)),old)
                }
                ops+e.op("notification_heads",head.string("id")!!,jsonObjectOf("rules_revision" to Math.addExact(number(head,"rules_revision"),1).toString()),head)
            }
        } else if(method!="GET") e.unsupported("inbox_rules_operation")
        val currentHead=head(actor);val rules=own("notification_rules",actor)
        if(rules.any {it.string("created_by_actor_id")!=actor || it.string("updated_by_actor_id")!=actor}) throw TowerError.Malformed("recipient rule provenance")
        if(head(actor)["row_version"]!=currentHead["row_version"]) throw TowerError.Http(409,"rules_conflict",null)
        return jsonObjectOf("rules" to rules,"rules_revision" to currentHead["rules_revision"])
    }
}
