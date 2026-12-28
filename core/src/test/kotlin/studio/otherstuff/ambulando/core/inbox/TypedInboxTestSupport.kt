package studio.otherstuff.ambulando.core.inbox

import kotlinx.serialization.json.JsonObject
import studio.otherstuff.ambulando.core.management.metadata
import studio.otherstuff.ambulando.core.transport.ChannelRecord
import studio.otherstuff.ambulando.core.transport.MemberRecord
import studio.otherstuff.ambulando.core.transport.ScopeRecord
import studio.otherstuff.ambulando.core.transport.jsonObjectOf

/** In-memory typed Tower for the Inbox space: grants are exact bundles and the creator receives Tower's default bundle. */
class MemoryTypedInboxPort(val members: List<MemberRecord>, val creator: MemberRecord) : TypedInboxPort {
    val scopes = mutableListOf<ScopeRecord>(); val channels = mutableListOf<ChannelRecord>()
    val grants = linkedMapOf<String, MutableMap<String, Set<String>>>()
    val writes = mutableListOf<String>()
    var foreign: Map<String, Set<String>> = emptyMap()
    var groupGrant = false
    override suspend fun scopes() = scopes.toList()
    override suspend fun channels(scopeId: String) = channels.filter { it.scopeId == scopeId }
    override suspend fun members() = members
    var hiddenScopeNames = setOf<String>()
    override suspend fun createScope(name: String, description: String): ScopeRecord {
        if (name in hiddenScopeNames) throw studio.otherstuff.ambulando.core.transport.TowerError.Http(409, "scope_name_taken", null)
        writes += "scope"; val s = ScopeRecord(creator.workspaceId, "b0000000-0000-4000-8000-00000000000${scopes.size + 1}", name, "custom", description, null, 1, "t", jsonObjectOf("created_at" to "2026-01-0${scopes.size + 1}"))
        scopes += s; return s
    }
    override suspend fun createChannel(scopeId: String, name: String, description: String, metadata: JsonObject, grants: Map<String, Set<String>>): ChannelRecord {
        writes += "channel"
        val c = ChannelRecord(creator.workspaceId, "c0000000-0000-4000-8000-00000000000${channels.size + 1}", scopeId, name, "channel", null, 1, "t", jsonObjectOf("metadata" to metadata, "created_at" to "2026-01-0${channels.size + 1}"))
        channels += c
        this.grants[c.id] = (mutableMapOf(creator.actorId to setOf("channel.read", "channel.write", "channel.manage", "channel.grants.read", "channel.grants.manage", "comment.create", "task.create")) + grants + foreign).toMutableMap()
        return c
    }
    override suspend fun grants(channelId: String) = grants.getValue(channelId).map { (actor, perms) -> ChannelGrantBundle(actor, members.firstOrNull { it.actorId == actor }?.npub, false, perms) } +
        (if (groupGrant) listOf(ChannelGrantBundle(null, null, true, setOf("channel.read"))) else emptyList())
    override suspend fun replaceGrant(channelId: String, actorId: String, permissions: Set<String>) { writes += "replace:$actorId"; grants.getValue(channelId)[actorId] = permissions }
    override suspend fun saveContextPrompt(channel: ChannelRecord, prompt: String): ChannelRecord {
        writes += "prompt"
        val saved = channel.copy(raw = jsonObjectOf(*(channel.raw + ("metadata" to studio.otherstuff.ambulando.core.management.AgentChatConfig.write(channel.metadata, prompt))).toList().toTypedArray()))
        channels[channels.indexOfFirst { it.id == channel.id }] = saved
        return saved
    }
    var rejectRemoval = false
    override suspend fun removeGrant(channelId: String, actorId: String) { check(!rejectRemoval); writes += "remove:$actorId"; grants.getValue(channelId).remove(actorId) }
}

