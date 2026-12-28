package studio.otherstuff.ambulando.core.inbox

import kotlinx.serialization.json.JsonObject
import studio.otherstuff.ambulando.core.management.AgentChatConfig
import studio.otherstuff.ambulando.core.management.contextPrompt
import studio.otherstuff.ambulando.core.transport.ChannelRecord
import studio.otherstuff.ambulando.core.transport.MemberRecord
import studio.otherstuff.ambulando.core.transport.ScopeRecord
import studio.otherstuff.ambulando.core.transport.TowerError
import studio.otherstuff.ambulando.core.transport.bool
import studio.otherstuff.ambulando.core.transport.jsonObjectOf
import studio.otherstuff.ambulando.core.transport.obj
import studio.otherstuff.ambulando.core.transport.string

/** One principal's whole permission set on a channel (typed Tower serialises grants as bundles). */
data class ChannelGrantBundle(val actorId: String?, val npub: String?, val isGroup: Boolean, val permissions: Set<String>)

/** The typed Tower operations the Inbox space needs; the production adapter signs them, tests use memory. */
interface TypedInboxPort {
    suspend fun scopes(): List<ScopeRecord>
    suspend fun channels(scopeId: String): List<ChannelRecord>
    suspend fun members(): List<MemberRecord>
    suspend fun createScope(name: String, description: String): ScopeRecord
    /** Creates the channel; [grants] are explicit custom permission sets (actor id -> permissions). The creator also receives Tower's default bundle. */
    suspend fun createChannel(scopeId: String, name: String, description: String, metadata: JsonObject, grants: Map<String, Set<String>>): ChannelRecord
    suspend fun grants(channelId: String): List<ChannelGrantBundle>
    /** Replaces one actor's whole bundle with exactly [permissions]. */
    suspend fun replaceGrant(channelId: String, actorId: String, permissions: Set<String>)
    suspend fun removeGrant(channelId: String, actorId: String)
    /** Saves [prompt] as the channel's `agent_chat.context_prompt`; Tower merges the key into the channel's other metadata. */
    suspend fun saveContextPrompt(channel: ChannelRecord, prompt: String): ChannelRecord
}

sealed interface TypedInboxSpaceState {
    /** The private Inbox channel exists and carries exactly the owner's and the assigned Chief of Staff's reviewed grants. */
    data class Ready(val channel: ChannelRecord, val cosActorId: String?) : TypedInboxSpaceState
    /** No Inbox channel of this owner exists yet. */
    data class NeedsProvision(val inboxScope: ScopeRecord?) : TypedInboxSpaceState
    /** A channel claims to be the Inbox but is shared beyond the owner and the assigned agent, or cannot be checked. Never used. */
    data class Unsafe(val reason: String) : TypedInboxSpaceState
}

/**
 * The owner's private Inbox channel on a typed workspace. Tower authorises a channel only through grants on that exact channel,
 * so the channel is as private as its grants. The client therefore reads the grants before every use and refuses the channel if
 * anyone other than the owner and one workspace agent holds access, or if either holds a permission outside the reviewed set;
 * it repairs only those two principals' bundles, never anyone else's.
 */
class TypedInboxSpace(
    private val port: TypedInboxPort,
    private val viewerNpub: String,
    private val owner: Set<String>,
    private val chiefOfStaff: Set<String>,
    private val defaultInstructions: String = TypedInboxChannelDefaults.bundled(),
) {
    companion object {
        const val CHANNEL_KEY = "ambulando.inbox"
        const val SCOPE_NAME = "Inbox"
        const val CHANNEL_NAME = "Inbox"

        fun channelMetadata(owner: String, instructions: String = TypedInboxChannelDefaults.bundled()) = AgentChatConfig.write(
            jsonObjectOf("system_key" to CHANNEL_KEY, "personal_inbox" to jsonObjectOf("schema_version" to 1, "owner_npub" to owner)), instructions,
        )

        fun isChannelOf(channel: ChannelRecord, viewer: String): Boolean {
            if (channel.kind != "channel" || channel.accessRemoved || channel.raw.string("record_state") == "deleted" || channel.raw.string("archived_at") != null) return false
            val meta = channel.raw.obj("metadata") ?: return false
            return meta.string("system_key") == CHANNEL_KEY && meta.obj("personal_inbox")?.string("owner_npub") == viewer
        }
        /** Any typed Inbox channel by its marker, whoever owns it (only the owner's is ever visible); used to keep it out of Deck activity. */
        fun isAnyInboxChannel(channel: ChannelRecord) = channel.raw.obj("metadata")?.string("system_key") == CHANNEL_KEY

        /** Tower scopes carry no metadata, so the shared scope is found by name; the channel's privacy never depends on it. */
        fun isInboxScope(scope: ScopeRecord) = !scope.accessRemoved && scope.raw.string("archived_at") == null && scope.kind != "dm" && (scope.name == SCOPE_NAME || scope.name.startsWith("$SCOPE_NAME ("))
    }

    private suspend fun findScope(): ScopeRecord? = port.scopes().filter(::isInboxScope).minWithOrNull(compareBy({ it.raw.string("created_at") ?: "" }, { it.id }))

    private suspend fun findChannel(): ChannelRecord? {
        val scopes = port.scopes().filter { it.kind != "dm" && !it.accessRemoved && it.raw.string("archived_at") == null }
        return scopes.flatMap { s -> port.channels(s.id).filter { it.scopeId == s.id && isChannelOf(it, viewerNpub) } }
            .minWithOrNull(compareBy({ it.raw.string("created_at") ?: "" }, { it.id }))
    }

    /** Reads without writing. */
    suspend fun resolve(): TypedInboxSpaceState {
        val channel = findChannel() ?: return TypedInboxSpaceState.NeedsProvision(findScope())
        return verify(channel)
    }

    /** Settings removal may retry after the grant was removed but the binding write failed. */
    suspend fun disconnect(channelId: String, actorId: String): TypedInboxSpaceState.Ready {
        val ready = resolve() as? TypedInboxSpaceState.Ready ?: error("Inbox unavailable")
        check(ready.channel.id == channelId)
        if (ready.cosActorId != null) {
            check(ready.cosActorId == actorId) { "Inbox assignment changed" }
            port.removeGrant(channelId, actorId)
        }
        val result = verify(ready.channel) as? TypedInboxSpaceState.Ready ?: error("Inbox unavailable")
        check(result.cosActorId == null)
        return result
    }

    private suspend fun verify(channel: ChannelRecord): TypedInboxSpaceState {
        val me = port.members().firstOrNull { it.npub == viewerNpub }
        val agents = port.members().filter { it.isAgent }.associateBy { it.actorId }
        val grants = try { port.grants(channel.id) } catch (e: Exception) { return TypedInboxSpaceState.Unsafe("The Inbox could not be checked, so it was not used.") }
        var owned = false
        var cos: String? = null
        for (g in grants) {
            when {
                g.isGroup -> return TypedInboxSpaceState.Unsafe("The Inbox is shared with a group, so it was not used.")
                g.npub == viewerNpub || (g.actorId != null && g.actorId == me?.actorId) -> {
                    if (g.permissions != owner) return TypedInboxSpaceState.Unsafe("Your Inbox grant is not the reviewed one.")
                    owned = true
                }
                g.actorId != null && g.actorId in agents -> {
                    if (cos != null) return TypedInboxSpaceState.Unsafe("More than one agent can reach the Inbox.")
                    if (g.permissions != chiefOfStaff) return TypedInboxSpaceState.Unsafe("The agent's Inbox grant is not the reviewed one.")
                    cos = g.actorId
                }
                else -> return TypedInboxSpaceState.Unsafe("The Inbox is shared with someone other than you and one agent, so it was not used.")
            }
        }
        if (!owned) return TypedInboxSpaceState.Unsafe("You do not hold the Inbox, so it was not used.")
        return TypedInboxSpaceState.Ready(channel, cos)
    }

    /**
     * Fills an empty channel default so an owner mention reaches the agent with the app contract. A saved prompt, including one the
     * owner edited, is never replaced. Tower merges channel metadata but has no row-version check, so the channel is read again
     * immediately before the single write rather than relying on the earlier read.
     */
    private suspend fun withDefaultInstructions(channel: ChannelRecord): ChannelRecord {
        if (channel.contextPrompt.isNotBlank()) return channel
        val fresh = port.channels(channel.scopeId).firstOrNull { it.id == channel.id } ?: return channel
        if (fresh.contextPrompt.isNotBlank()) return fresh
        return port.saveContextPrompt(fresh, defaultInstructions)
    }

    /** Idempotently provisions the scope (when none) and channel, then makes both principals' bundles exactly the reviewed ones. */
    suspend fun ensure(cosNpub: String?): TypedInboxSpaceState {
        val members = port.members()
        val me = members.firstOrNull { it.npub == viewerNpub } ?: return TypedInboxSpaceState.Unsafe("You are not a member of this workspace.")
        val cos = cosNpub?.let { npub -> members.firstOrNull { it.npub == npub && it.isAgent } ?: return TypedInboxSpaceState.Unsafe("The Chief of Staff is not an agent of this workspace.") }
        var channel = findChannel()
        if (channel == null) {
            // A scope of this name that another member created may not be visible to this person; take a distinct name rather than fail.
            val scope = findScope() ?: try { port.createScope(SCOPE_NAME, "Personal capture Inbox") }
                catch (e: TowerError.Http) { if (e.status == 409) port.createScope("$SCOPE_NAME (${viewerNpub.takeLast(6)})", "Personal capture Inbox") else throw e }
            channel = port.createChannel(
                scope.id, CHANNEL_NAME, "Private Inbox: visible only to you and your Chief of Staff.", channelMetadata(viewerNpub, defaultInstructions),
                buildMap { cos?.let { put(it.actorId, chiefOfStaff) } },
            )
        }
        else channel = withDefaultInstructions(channel)
        // Tower gives a channel's creator its default bundle; the reviewed owner bundle excludes the producer permission.
        val grants = port.grants(channel.id)
        val mine = grants.firstOrNull { !it.isGroup && (it.actorId == me.actorId || it.npub == viewerNpub) }
        if (mine == null || mine.permissions != owner) port.replaceGrant(channel.id, me.actorId, owner)
        val agents = members.filter { it.isAgent }.map { it.actorId }.toSet()
        for (g in grants) {
            val id = g.actorId ?: continue
            if (g.isGroup || id == me.actorId || id !in agents) continue
            if (cos == null || id != cos.actorId) port.removeGrant(channel.id, id)   // a previously assigned agent
        }
        if (cos != null && grants.firstOrNull { it.actorId == cos.actorId }?.permissions != chiefOfStaff) port.replaceGrant(channel.id, cos.actorId, chiefOfStaff)
        return verify(channel)
    }
}
