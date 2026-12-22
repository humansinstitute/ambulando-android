package studio.otherstuff.ambulando.core.crypto

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import java.util.UUID
import java.time.Instant

/** Supplied by the local account, workspace and pinned host binding, never learned from the event. */
internal data class ManagementTarget(
    val origin: String, val owner: String, val host: String, val agent: String,
    val workspace: String, val app: String,
) {
    init {
        require(TowerOrigin(origin).url == origin && app.isNotBlank() && workspace.isNotBlank())
        require(listOf(owner, host, agent).all { it.matches(Regex("[0-9a-f]{64}")) })
        require(owner != agent)
    }

    val fields get() = listOf(origin, AgentSlots.V3, owner, host, agent, workspace, app)
}

internal class ManagementProfile private constructor(
    val target: ManagementTarget,
    val edit: OwnedAgentEdit, val picture: String, val request: String, val status: String,
    val revision: Long, val timestamp: Long,
) {
    init {
        require(listOf(edit.name, edit.displayName, edit.about, picture).all { it == it.trim() })
        require(picture.toByteArray().size <= 2048)
        require(picture.isEmpty() || (picture.length <= 2048 && java.net.URI(picture).run {
            scheme == "https" && host != null && userInfo == null && rawQuery == null && fragment == null
        }))
        require(if (status == "online") request.isEmpty() else UUID.fromString(request).toString() == request)
        require(values().drop(2).none(sensitive::containsMatchIn))
    }

    fun confirms(command: ManagementProfile) = status == "applied" && command.status == "pending" &&
        target == command.target && request == command.request && timestamp >= command.timestamp && values() == command.values()

    private fun values() = listOf(edit.host, edit.agent, edit.name, edit.displayName, edit.about, edit.instructions, picture)

    companion object {
        private const val kind = 4279619
        private val tags = listOf(listOf("protocol", "org.ambulando.management.v1"))

        suspend fun seal(identity: IdentityService, target: ManagementTarget, edit: OwnedAgentEdit,
                         picture: String, revision: Long, request: UUID): AgentItem {
            require(edit.host == target.host && edit.agent == target.agent)
            val fields = listOf("profile") + target.fields + listOf(revision.toString(), edit.revision,
                request.toString(), "pending", edit.name, edit.displayName, edit.about, edit.instructions, picture)
            val event = identity.signUnlockedFor(target.owner, NostrEventTemplate(kind, tags,
                JsonArray(fields.map(::JsonPrimitive)).toString()))
            verify(event, target, false, revision, revision - 1, Instant.now().epochSecond)
            val cipher = identity.nip44(target.owner, target.owner, event.toJson(), false)
            return AgentItem(AgentSlots.profile(target.agent), revision.toString(), cipher, "")
        }

        suspend fun open(identity: IdentityService, target: ManagementTarget, item: AgentItem,
                         snapshot: Boolean, previous: Long, now: Long, historical: Boolean = false): ManagementProfile {
            require(item.key == if (snapshot) AgentSlots.host(target.host, target.agent) else AgentSlots.profile(target.agent))
            require(item.ciphertext.length in 132..87472 && item.revision.toLong().toString() == item.revision)
            val json = identity.nip44(target.owner, target.owner, item.ciphertext, true)
            return verify(Json.decodeFromString<NostrEvent>(json), target, snapshot, item.revision.toLong(), previous, now, historical)
        }

        fun verify(event: NostrEvent, target: ManagementTarget, snapshot: Boolean, revision: Long,
                   previous: Long, now: Long, historical: Boolean = false): ManagementProfile {
            require(previous >= 0 && revision > previous)
            require(event.content.toByteArray().size <= 48000)
            require(event.kind == kind && event.tags == tags && event.pubkey == (if (snapshot) target.agent else target.owner))
            require(event.createdAt in 0..now && (snapshot || historical || now - event.createdAt <= 86400))
            require(SignatureVerifier.verify(event))
            val f = Json.parseToJsonElement(event.content).jsonArray.map {
                require(it.jsonPrimitive.isString)
                it.jsonPrimitive.content
            }
            require(f.size == 17 && f[0] == (if (snapshot) "snapshot" else "profile"))
            require(f.subList(1, 8) == target.fields && f[8] == revision.toString())
            require(if (snapshot) f[11] in setOf("online", "applied", "rejected", "conflict") else f[11] == "pending")
            return ManagementProfile(target, OwnedAgentEdit(target.host, target.agent, f[9], f[12], f[13], f[14], f[15]),
                f[16], f[10], f[11], revision, event.createdAt)
        }
    }
}
