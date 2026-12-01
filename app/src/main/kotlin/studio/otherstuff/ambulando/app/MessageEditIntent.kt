package studio.otherstuff.ambulando.app

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.chat.EncodedMentions
import studio.otherstuff.ambulando.core.store.WriteIntent
import studio.otherstuff.ambulando.core.store.WriteKind
import studio.otherstuff.ambulando.core.transport.MessageRecord

/** Same canonical update as before: original identity/version and mentions; existing attachments are retained. */
internal fun messageEditIntent(message: MessageRecord, encoded: EncodedMentions) = WriteIntent(WriteKind.MESSAGE_EDIT, message.id, buildJsonObject {
    put("channel_id", message.channelId)
    message.threadId?.let { put("thread_id", it) }
    put("body", encoded.body)
    put("row_version", message.rowVersion)
    put("mentions", JsonArray(encoded.mentions.map { m -> buildJsonObject { m.requestObject.forEach { (k, v) -> put(k, v) } } }))
})

/** Append only; retain structured entries (including unknown metadata) exactly as received. */
internal fun chiefTagIntent(message: MessageRecord, agent: studio.otherstuff.ambulando.core.chat.Mention): WriteIntent? {
    val top = (message.raw["mentions"] as? JsonArray).orEmpty()
    val metadata = ((message.raw["metadata"] as? JsonObject)?.get("mentions") as? JsonArray).orEmpty()
    val entries = linkedMapOf<String, JsonElement>()
    for (entry in top + metadata) {
        val obj = entry as? JsonObject
        val key = obj?.let { "${it["type"]}:${it["npub"]}" } ?: entry.toString()
        val prior = entries[key] as? JsonObject
        entries[key] = if (prior != null && obj != null) JsonObject(obj + prior) else entry
    }
    val existing = JsonArray(entries.values.toList())
    val visible = studio.otherstuff.ambulando.core.chat.MentionCodec.segments(message.body)
        .filterIsInstance<studio.otherstuff.ambulando.core.chat.BodySegment.MentionSegment>()
        .any { it.mention.type == agent.type && it.mention.npub == agent.npub }
    val structured = existing.any { (it as? JsonObject)?.let { m -> m["type"]?.jsonPrimitive?.content == "agent" && m["npub"]?.jsonPrimitive?.content == agent.npub } == true }
    if (visible && structured) return null
    val body = if (visible) message.body else message.body + (if (message.body.isBlank()) "" else "\n\n") + agent.token
    val base = messageEditIntent(message, EncodedMentions(body, emptyList()))
    return base.copy(payload = buildJsonObject {
        base.payload.forEach { (k, v) -> put(k, v) }
        put("mentions", JsonArray(existing + if (structured) emptyList() else listOf(buildJsonObject { agent.requestObject.forEach { (k,v) -> put(k,v) } })))
    })
}

internal fun canTagChiefMessage(message: MessageRecord, signerNpub: String?): Boolean =
    signerNpub != null && message.senderNpub == signerNpub && !message.deleted && !message.readOnly && !message.accessRemoved &&
        message.raw["read_only"]?.jsonPrimitive?.booleanOrNull != true &&
        message.raw["inherited"]?.jsonPrimitive?.booleanOrNull != true &&
        (message.raw["record_state"]?.jsonPrimitive?.contentOrNull?.let { it == "active" } ?: true)

/** Keep profile priority and the unknown-profile fallback identical in the menu and saved token. */
internal fun chiefTagName(npub: String, profile: studio.otherstuff.ambulando.core.profiles.PersonDisplay?, assignedName: String?): String =
    profile?.takeIf { it.nameSource != studio.otherstuff.ambulando.core.profiles.PersonDisplay.NameSource.NPUB }?.name
        ?: assignedName?.takeIf { it.isNotBlank() } ?: studio.otherstuff.ambulando.core.transport.shortLabel(npub)
