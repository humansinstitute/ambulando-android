package studio.otherstuff.ambulando.core.transport

import kotlinx.serialization.json.*

object SelfChannelAccess {
    fun isSelf(channel: ChannelRecord, workspace: String, human: String): Boolean =
        channel.workspaceId == workspace && channel.kind == "dm" && !channel.accessRemoved &&
            active(channel.raw) &&
            channel.raw["participant_npubs"] == JsonArray(listOf(JsonPrimitive(human)))

    fun active(raw: JsonObject): Boolean = raw.bool("is_archived") != true &&
        raw.string("record_state") !in setOf("deleted", "archived", "unavailable") &&
        raw.string("archived_at") == null && raw.string("deleted_at") == null && raw.bool("access_removed") != true

    fun requireHuman(me: JsonObject, human: String, workspace: String) {
        val actor = me.obj("actor")
        require(actor?.string("npub") == human && actor.string("kind") == "human" &&
            (me.obj("identity")?.string("workspace_id")?.let { it == workspace } != false)) {
            "Note to self is available to the signed-in human only."
        }
    }
}
