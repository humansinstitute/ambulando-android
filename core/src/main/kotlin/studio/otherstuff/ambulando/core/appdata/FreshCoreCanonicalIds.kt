package studio.otherstuff.ambulando.core.appdata

import studio.otherstuff.ambulando.core.nostr.NostrKeys
import java.util.UUID

/** App record identities are independent of the transport and the actor's local cache partition.
 * UUIDv3 here is RFC 4122 MD5 over these exact UTF-8 name bytes (no namespace UUID prefix). */
object FreshCoreCanonicalIds {
    fun directMessageName(workspace: String, app: String, participants: List<String>): String {
        FreshCoreMessagingProtocol.uuid(workspace)
        require(NostrKeys.isValidNpub(app) && participants.size in 1..2 && participants.distinct().size==participants.size && participants.all(NostrKeys::isValidNpub))
        return "ambulando.dm.v1|$workspace|$app|${participants.sorted().joinToString("|")}"
    }
    fun directMessage(workspace: String, app: String, participants: List<String>): String =
        UUID.nameUUIDFromBytes(directMessageName(workspace,app,participants).toByteArray(Charsets.UTF_8)).toString()
    fun directMessageScope(workspace:String,app:String,viewer:String):String {
        FreshCoreMessagingProtocol.uuid(workspace)
        require(NostrKeys.isValidNpub(app) && NostrKeys.isValidNpub(viewer))
        return UUID.nameUUIDFromBytes("ambulando.dm-scope.v1|$workspace|$app|$viewer".toByteArray(Charsets.UTF_8)).toString()
    }
    internal fun lineage(workspace: String, app: String, key: String): String =
        UUID.nameUUIDFromBytes("ambulando.text-lineage.v1|$workspace|$app|$key".toByteArray(Charsets.UTF_8)).toString()
    fun personalInboxScope(workspace: String, app: String): String {
        FreshCoreMessagingProtocol.uuid(workspace)
        require(NostrKeys.isValidNpub(app))
        return UUID.nameUUIDFromBytes("ambulando.personal-inbox-scope.v1|$workspace|$app".toByteArray(Charsets.UTF_8)).toString()
    }
    fun personalInboxChannel(workspace: String, app: String, ownerNpub: String): String {
        FreshCoreMessagingProtocol.uuid(workspace)
        require(NostrKeys.isValidNpub(app) && NostrKeys.isValidNpub(ownerNpub))
        return UUID.nameUUIDFromBytes("ambulando.personal-inbox-channel.v1|$workspace|$app|$ownerNpub".toByteArray(Charsets.UTF_8)).toString()
    }
    fun personalInboxBinding(workspace: String, app: String, ownerNpub: String): String {
        FreshCoreMessagingProtocol.uuid(workspace)
        require(NostrKeys.isValidNpub(app) && NostrKeys.isValidNpub(ownerNpub))
        return UUID.nameUUIDFromBytes("ambulando.personal-inbox-binding.v1|$workspace|$app|$ownerNpub".toByteArray(Charsets.UTF_8)).toString()
    }
}
