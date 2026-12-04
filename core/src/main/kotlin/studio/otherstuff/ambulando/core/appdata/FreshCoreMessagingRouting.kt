package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/** Consumer-side evidence check, not agent execution or notification delivery.
 * Caller must fetch both rows under CURRENT actor/resource ACL; cached rows alone are not authority. */
object FreshCoreMessagingRouting {
    fun verifyMention(boundary: WorkspaceBoundary,message: JsonObject,mention: JsonObject): NostrEvent {
        fun refuse(): Nothing = throw TowerError.Malformed("fresh mention source evidence")
        if(message.string("workspace_id") != boundary.workspaceId || mention.string("workspace_id") != boundary.workspaceId || message.string("deleted_at") != null ||
            mention.string("deleted_at") != null || mention.string("message_id") != message.string("id") || mention.string("container_id") != message.string("container_id") ||
            message.string("created_by_actor_id")==null || mention.string("created_by_actor_id") != message.string("created_by_actor_id") || mention.string("updated_by_actor_id") != message.string("created_by_actor_id")) refuse()
        val source = mention.string("metadata_json")?.let { parseJsonObjectOrNull(it.toByteArray()) } ?: refuse()
        val event = try { WireJson.decodeFromString<NostrEvent>(message.string("instruction_event_json") ?: refuse()) } catch (_: Exception) { refuse() }
        if(!SignatureVerifier.verify(event) || event.kind != 33358 || event.content != message.string("body") || source.string("source_author_npub") != NostrKeys.npub(event.pubkey) ||
            source.string("source_event_id") != event.id || source["source_row_version"]?.jsonPrimitive?.content != AppDataRow(message).rowVersionText || source.string("body_sha256") != Sha256Hex.of(event.content)) refuse()
        val tags = mapOf("protocol" to "flightdeck_pg_message_instruction","workspace_id" to boundary.workspaceId,"app_npub" to boundary.appNpub,
            "record_id" to message.string("id"),"channel_id" to message.string("container_id"),"thread_id" to message.string("thread_id"))
        for((key,value) in tags) if(value == null || event.tags.filter { it.firstOrNull() == key } != listOf(listOf(key,value))) refuse()
        val type = mention.string("mention_kind") ?: refuse(); val npub = mention.string("mentioned_npub") ?: refuse(); val label = mention.string("label") ?: refuse()
        if(type !in setOf("person","agent") || !NostrKeys.isValidNpub(npub) || !event.content.contains("@[$label](mention:$type:$npub)")) refuse()
        val metadata=message.string("metadata_json")?.let {parseJsonObjectOrNull(it.toByteArray())} ?: refuse()
        val structured=try {FreshCoreMessagingProtocol.mentions(event.content,jsonObjectOf("mentions" to metadata["mentions"]))} catch(_:TowerError) {refuse()}
        if(structured.none {it.string("type")==type && it.string("npub")==npub && it.string("label")==label}) refuse()
        return event
    }
    /** Child rows never borrow the signed source's authorship merely by naming its UUID. */
    fun verifyAttachment(boundary: WorkspaceBoundary, message: JsonObject, attachment: JsonObject) {
        if (message.string("workspace_id") != boundary.workspaceId || attachment.string("workspace_id") != boundary.workspaceId ||
            message.string("deleted_at") != null || attachment.string("deleted_at") != null ||
            attachment.string("message_id") != message.string("id") || attachment.string("container_id") != message.string("container_id") ||
            message.string("created_by_actor_id") == null || attachment.string("created_by_actor_id") != message.string("created_by_actor_id") ||
            attachment.string("updated_by_actor_id") != message.string("created_by_actor_id"))
            throw TowerError.Malformed("fresh attachment source evidence")
    }

}
