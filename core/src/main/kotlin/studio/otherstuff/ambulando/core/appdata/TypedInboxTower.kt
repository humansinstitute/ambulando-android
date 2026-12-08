package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.chat.members
import studio.otherstuff.ambulando.core.chat.messagesPage
import studio.otherstuff.ambulando.core.inbox.ChannelGrantBundle
import studio.otherstuff.ambulando.core.inbox.TypedInboxPort
import studio.otherstuff.ambulando.core.management.ScopeChannelRequests
import studio.otherstuff.ambulando.core.transport.*

/** The typed Tower operations of [TypedInboxPort], signed with the workspace's existing client. */
class TowerTypedInboxPort(private val api: TowerAPI, private val workspaceId: String, private val appNpub: String) : TypedInboxPort {
    private val base = TowerAPI.base(workspaceId)

    private fun grantsPath(channelId: String) = "$base/channels/${TowerAPI.uuid(channelId)}/grants"

    override suspend fun scopes() = api.scopes(workspaceId, appNpub)
    override suspend fun channels(scopeId: String) = api.channels(workspaceId, scopeId, appNpub)
    override suspend fun members() = api.members(workspaceId, appNpub)

    override suspend fun createScope(name: String, description: String): ScopeRecord {
        val o = parseJsonObject(api.client.request(method = "POST", path = "$base/scopes", appNpub = appNpub, jsonBody = jsonBody(jsonObjectOf("name" to name, "description" to description, "kind" to "custom"))), "scope")
        return ScopeRecord.parse(o.obj("scope") ?: throw TowerError.Malformed("scope"))
    }

    override suspend fun createChannel(scopeId: String, name: String, description: String, metadata: JsonObject, grants: Map<String, Set<String>>): ChannelRecord {
        val body = jsonObjectOf(
            "name" to name, "kind" to "channel", "description" to description, "metadata" to metadata,
            "grants" to JsonArray(grants.map { (actor, permissions) -> jsonObjectOf("principal_type" to "person", "principal_id" to actor.lowercase(), "permissions" to JsonArray(permissions.sorted().map(::JsonPrimitive))) }),
        )
        val o = parseJsonObject(api.client.request(method = "POST", path = "$base/scopes/${TowerAPI.uuid(scopeId)}/channels", appNpub = appNpub, jsonBody = jsonBody(body)), "channel")
        return ChannelRecord.parse(o.obj("channel") ?: throw TowerError.Malformed("channel"))
    }

    override suspend fun grants(channelId: String): List<ChannelGrantBundle> {
        val o = parseJsonObject(api.client.request(path = grantsPath(channelId), appNpub = appNpub), "channel grants")
        return (o.objects("grants") ?: throw TowerError.Malformed("channel grants")).map { g ->
            val principal = g.obj("principal")
            val isGroup = g.string("principal_type") == "group" || principal?.string("type") == "group"
            ChannelGrantBundle(
                actorId = (principal?.string("actor_id") ?: principal?.string("id") ?: g.string("principal_id"))?.lowercase(), npub = principal?.string("npub"), isGroup = isGroup,
                permissions = (g["permissions"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }?.toSet() ?: throw TowerError.Malformed("channel grants"),
            )
        }
    }

    override suspend fun replaceGrant(channelId: String, actorId: String, permissions: Set<String>) {
        api.client.request(method = "PUT", path = "${grantsPath(channelId)}/person/${actorId.lowercase()}", appNpub = appNpub, jsonBody = jsonBody(jsonObjectOf("permissions" to JsonArray(permissions.sorted().map(::JsonPrimitive)))))
    }

    override suspend fun saveContextPrompt(channel: ChannelRecord, prompt: String): ChannelRecord {
        val request = ScopeChannelRequests.saveContextPrompt(workspaceId, channel, prompt)
        val o = parseJsonObject(api.client.request(method = request.method, path = request.path, appNpub = appNpub, jsonBody = jsonBody(request.body!!)), "channel")
        val saved = ChannelRecord.parse(o.obj("channel") ?: throw TowerError.Malformed("channel"))
        if (saved.workspaceId != workspaceId || saved.id != channel.id) throw TowerError.Malformed("channel")
        return saved
    }

    override suspend fun removeGrant(channelId: String, actorId: String) {
        api.client.request(method = "DELETE", path = "${grantsPath(channelId)}/person/${actorId.lowercase()}", appNpub = appNpub)
    }
}

/** Typed chat for the Inbox: idempotent sends by client request id, and the canonical direct conversation with the Chief of Staff. */
class TowerTypedInboxMessages(private val api: TowerAPI, private val workspaceId: String, private val appNpub: String, private val viewerNpub: String) : TypedInboxMessages {
    private val base = TowerAPI.base(workspaceId)

    override suspend fun send(channelId: String, body: String, threadId: String?, requestId: String, signature: JsonObject, mentions: List<JsonObject>): SentTypedMessage {
        val o = linkedMapOf<String, Any?>("body" to body, "client_request_id" to requestId, "message_signature" to signature)
        if (threadId != null) o["thread_id"] = threadId else o["create_thread"] = true
        if (mentions.isNotEmpty()) o["mentions"] = JsonArray(mentions)
        val reply = parseJsonObject(api.client.request(method = "POST", path = "$base/channels/${TowerAPI.uuid(channelId)}/messages", appNpub = appNpub, jsonBody = jsonBody(jsonObjectOf(*o.toList().toTypedArray()))), "message")
        val message = MessageRecord.parse(reply.obj("message") ?: throw TowerError.Malformed("message"))
        if (message.workspaceId != workspaceId || message.channelId != channelId) throw TowerError.Malformed("message")
        val thread = message.threadId ?: reply.obj("thread")?.string("id") ?: throw TowerError.Malformed("message thread")
        return SentTypedMessage(message.id, thread)
    }

    override suspend fun message(channelId: String, messageId: String): TypedMessageBrief? =
        messages(channelId).firstOrNull { it.id == messageId }

    override suspend fun messages(channelId: String): List<TypedMessageBrief> {
        val out = ArrayList<TypedMessageBrief>(); var cursor: String? = null; var pages = 0
        do {
            if (++pages > 50) throw TowerError.ListLimitReached("messages")
            val page = api.messagesPage(workspaceId, appNpub, channelId, null, cursor)
            out += page.messages.filter { !it.deleted }.map { TypedMessageBrief(it.id, it.body, it.rowVersion, it.threadId) }
            cursor = page.nextCursor
        } while (cursor != null)
        return out
    }

    override suspend fun chiefOfStaffChannel(cosNpub: String): String {
        val wanted = setOf(viewerNpub, cosNpub)
        val scopes = api.scopes(workspaceId, appNpub).filter { it.kind == "dm" && !it.accessRemoved }
        fun pair(c: ChannelRecord) = c.kind == "dm" && c.raw.string("archived_at") == null && c.raw.string("record_state") != "deleted" &&
            (c.raw["participant_npubs"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }?.toSet() == wanted
        for (s in scopes) api.channels(workspaceId, s.id, appNpub).firstOrNull(::pair)?.let { return it.id }
        val scope = scopes.firstOrNull() ?: ScopeRecord.parse(parseJsonObject(api.client.request(method = "POST", path = "$base/scopes", appNpub = appNpub,
            jsonBody = jsonBody(jsonObjectOf("name" to "DMs", "description" to "Direct message conversations", "kind" to "dm"))), "scope").obj("scope") ?: throw TowerError.Malformed("scope"))
        val request = ScopeChannelRequests.createDirectMessage(workspaceId, scope.id, viewerNpub, cosNpub)
        val channel = ChannelRecord.parse(parseJsonObject(api.client.request(method = "POST", path = request.path, appNpub = appNpub, jsonBody = jsonBody(request.body!!)), "channel").obj("channel") ?: throw TowerError.Malformed("channel"))
        if (!pair(channel)) throw TowerError.Malformed("channel")
        return channel.id
    }
}
