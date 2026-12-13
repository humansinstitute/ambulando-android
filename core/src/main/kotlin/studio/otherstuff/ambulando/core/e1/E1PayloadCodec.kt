package studio.otherstuff.ambulando.core.e1

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.chat.Mention
import studio.otherstuff.ambulando.core.chat.MentionType
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.transport.obj
import studio.otherstuff.ambulando.core.transport.string

/** Strict v1 encrypted payload codecs shared between read projection and write sealing. */
internal object E1PayloadCodec {
    private val MESSAGE_KEYS = setOf("v", "family", "body", "mentions", "thread_title", "metadata")
    private val TASK_KEYS = setOf("v", "family", "title", "description", "priority", "mentions", "metadata")
    private val DOCUMENT_KEYS = setOf("v", "family", "title", "body", "mentions", "metadata")
    private val MENTION_KEYS = setOf("type", "npub", "label")

    data class DecodedMessage(
        val body: String,
        val threadTitle: String,
        val mentions: List<JsonObject>,
        val metadata: JsonObject,
    )

    data class DecodedTask(
        val title: String,
        val description: String,
        val priority: String,
        val mentions: List<JsonObject>,
        val metadata: JsonObject,
    )

    data class DecodedDocument(
        val title: String,
        val body: String,
        val mentions: List<JsonObject>,
        val metadata: JsonObject,
    )

    fun decodeMessage(bytes: ByteArray): DecodedMessage {
        val obj = decodeRoot(bytes, "message", MESSAGE_KEYS)
        return DecodedMessage(
            body = obj.string("body").orEmpty(),
            threadTitle = obj.string("thread_title").orEmpty(),
            mentions = decodeMentions(obj["mentions"]),
            metadata = obj.obj("metadata") ?: JsonObject(emptyMap()),
        )
    }

    fun decodeTask(bytes: ByteArray): DecodedTask {
        val obj = decodeRoot(bytes, "task", TASK_KEYS)
        return DecodedTask(
            title = obj.string("title").orEmpty(),
            description = obj.string("description").orEmpty(),
            priority = obj.string("priority").orEmpty(),
            mentions = decodeMentions(obj["mentions"]),
            metadata = obj.obj("metadata") ?: JsonObject(emptyMap()),
        )
    }

    fun decodeDocument(bytes: ByteArray): DecodedDocument {
        val obj = decodeRoot(bytes, "document", DOCUMENT_KEYS)
        return DecodedDocument(
            title = obj.string("title").orEmpty(),
            body = obj.string("body").orEmpty(),
            mentions = decodeMentions(obj["mentions"]),
            metadata = obj.obj("metadata") ?: JsonObject(emptyMap()),
        )
    }

    fun encodeMessage(body: String, mentions: List<Mention>, threadTitle: String = "", metadata: JsonObject = JsonObject(emptyMap())): Pair<ByteArray, List<String>> {
        val (mentionJson, notify) = encodeMentions(mentions)
        val payload = buildJsonObject {
            put("v", 1)
            put("family", "message")
            put("body", body)
            put("mentions", mentionJson)
            put("thread_title", threadTitle)
            put("metadata", stripLocalE1Keys(metadata))
        }
        return payload.toString().toByteArray(Charsets.UTF_8) to notify
    }

    fun encodeTask(title: String, description: String, priority: String, mentions: List<Mention> = emptyList(), metadata: JsonObject = JsonObject(emptyMap())): Pair<ByteArray, List<String>> {
        val (mentionJson, notify) = encodeMentions(mentions)
        val payload = buildJsonObject {
            put("v", 1)
            put("family", "task")
            put("title", title)
            put("description", description)
            put("priority", priority)
            put("mentions", mentionJson)
            put("metadata", stripLocalE1Keys(metadata))
        }
        return payload.toString().toByteArray(Charsets.UTF_8) to notify
    }

    fun encodeDocument(title: String, body: String, mentions: List<Mention> = emptyList(), metadata: JsonObject = JsonObject(emptyMap())): Pair<ByteArray, List<String>> {
        val (mentionJson, notify) = encodeMentions(mentions)
        val payload = buildJsonObject {
            put("v", 1)
            put("family", "document")
            put("title", title)
            put("body", body)
            put("mentions", mentionJson)
            put("metadata", stripLocalE1Keys(metadata))
        }
        return payload.toString().toByteArray(Charsets.UTF_8) to notify
    }

    fun mentionsFromJson(array: JsonArray?): List<Mention> {
        if (array == null) return emptyList()
        return array.map { el ->
            val obj = el.jsonObject
            val type = when (obj.string("type")) {
                "person" -> MentionType.PERSON
                "agent" -> MentionType.AGENT
                else -> throw E1WriteRefused("Unsupported mention type in encrypted item.")
            }
            val npub = obj.string("npub") ?: throw E1WriteRefused("Invalid mention npub.")
            require(NostrKeys.isValidNpub(npub))
            Mention(type, npub, obj.string("label").orEmpty())
        }
    }

    private fun encodeMentions(mentions: List<Mention>): Pair<JsonArray, List<String>> {
        if (mentions.any { it.type == MentionType.AGENT }) {
            throw E1WriteRefused("Agent mentions are not supported in encrypted workspaces yet.")
        }
        val notify = linkedSetOf<String>()
        val items = mentions.map { m ->
            val hex = NostrKeys.publicKeyHex(m.npub)
                ?: throw E1WriteRefused("A mention in this item is not a valid account.")
            if (m.type == MentionType.PERSON) notify.add(hex)
            buildJsonObject {
                put("type", if (m.type == MentionType.PERSON) "person" else "agent")
                put("npub", m.npub)
                put("label", m.label)
            }
        }
        return JsonArray(items) to notify.sorted()
    }

    private fun decodeRoot(bytes: ByteArray, expectedFamily: String, allowedKeys: Set<String>): JsonObject {
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        val obj = Json.parseToJsonElement(text).jsonObject
        require(obj["v"] == JsonPrimitive(1) && obj.string("family") == expectedFamily) { "Unsupported E1 payload version or family" }
        require(obj.keys.all { it in allowedKeys }) { "Unsupported E1 payload keys" }
        return obj
    }

    private fun decodeMentions(element: JsonElement?): List<JsonObject> {
        if (element == null || element is JsonNull) return emptyList()
        val arr = element.jsonArray
        return arr.map { item ->
            val obj = item.jsonObject
            require(obj.keys.all { it in MENTION_KEYS })
            val type = obj.string("type")
            require(type == "agent" || type == "person")
            val npub = obj.string("npub")
            require(npub != null && NostrKeys.isValidNpub(npub))
            buildJsonObject {
                put("type", type)
                put("npub", npub)
                put("label", obj.string("label").orEmpty())
            }
        }
    }

    internal fun stripLocalE1Keys(metadata: JsonObject): JsonObject =
        JsonObject(metadata.filterKeys { it != "e1" && it != "e1_rev" && it != "e1_state" && it != "mentions" })
}
