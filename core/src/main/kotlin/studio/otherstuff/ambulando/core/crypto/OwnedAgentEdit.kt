package studio.otherstuff.ambulando.core.crypto

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.*

/** A private draft for one host-issued revision. Never serialize a host settings object here. */
class OwnedAgentEdit(
    val host: String, val agent: String, val revision: String,
    val name: String, val displayName: String, val about: String, val instructions: String,
) {
    init {
        require(listOf(host, agent, revision).all { it.matches(Regex("[0-9a-f]{64}")) })
        require(name.isNotBlank())
        listOf(name, displayName, about, instructions).zip(listOf(2048, 2048, 4096, 16384)).forEach { (s, limit) ->
            require(s.encodeToByteArray(throwOnInvalidSequence = true).size <= limit && '\u0000' !in s)
        }
    }

    suspend fun seal(identity: IdentityService, owner: String): NostrEvent {
        val body = JsonArray(listOf(protocol, host, agent, revision, name, displayName, about, instructions).map(::JsonPrimitive))
        val ciphertext = identity.nip44(owner, owner, body.toString(), false)
        return identity.signUnlockedFor(owner, NostrEventTemplate(0x414d42, tags, ciphertext))
    }

    companion object {
        private const val protocol = "org.ambulando.agent-edit.v1"
        private val tags = listOf(listOf("protocol", protocol))

        /** Owner and target come from trusted local state, never from the draft. */
        suspend fun open(identity: IdentityService, owner: String, event: NostrEvent,
                         host: String, agent: String, revision: String): OwnedAgentEdit {
            require(event.kind == 0x414d42 && event.tags == tags && event.pubkey == owner &&
                event.content.length <= 87472 && SignatureVerifier.verify(event))
            val body = identity.nip44(owner, owner, event.content, true)
            val fields = Json.parseToJsonElement(body).jsonArray.map { it.jsonPrimitive.also { p -> require(p.isString) }.content }
            require(fields.size == 8 && fields.take(4) == listOf(protocol, host, agent, revision))
            return OwnedAgentEdit(host, agent, revision, fields[4], fields[5], fields[6], fields[7])
        }
    }
}
