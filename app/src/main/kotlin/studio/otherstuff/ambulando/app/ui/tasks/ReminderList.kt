package studio.otherstuff.ambulando.app.ui.tasks

import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import kotlinx.serialization.json.*

/** A projection of the existing personal channel's canonical tasks, never a second collection. */
data class ReminderList(val self: List<TaskRow> = emptyList(), val viewer: String? = null, val channelId: String? = null)

object ReminderSelection {
    fun personalChannel(workspace: String, signer: String, members: List<MemberRecord>, scopes: List<ScopeRecord>, channels: List<ChannelRecord>): ChannelRecord? {
        if (members.singleOrNull { it.workspaceId == workspace && it.npub == signer && it.kind == "human" } == null) return null
        val openScopes = scopes.filter { it.workspaceId == workspace && !it.accessRemoved && visible(it.raw) }.map { it.id }.toSet()
        return channels.filter { it.scopeId in openScopes && visible(it.raw) && Reminders.isSelf(it, workspace, signer) }.distinctBy { it.id }.singleOrNull()
    }

    fun select(workspace: String, signer: String, members: List<MemberRecord>, scopes: List<ScopeRecord>, channels: List<ChannelRecord>, tasks: List<TaskRow>, showCompleted: Boolean = false): ReminderList {
        val human = members.singleOrNull { it.workspaceId == workspace && it.npub == signer && it.kind == "human" } ?: return ReminderList()
        val channel = personalChannel(workspace, signer, members, scopes, channels) ?: return ReminderList(viewer = human.npub)
        val rows = TaskListing.listed(tasks).filter { row ->
            row.task.workspaceId == workspace && row.task.channelId == channel.id && !row.task.accessRemoved && visible(row.task.raw) &&
                (showCompleted || row.taskState?.isTerminal != true)
        }.distinctBy { it.id }
        return ReminderList(rows, human.npub, channel.id)
    }

    private fun visible(raw: JsonObject): Boolean = Reminders.active(raw) && raw.bool("deleted") != true && raw.string("record_state") !in setOf("revoked", "removed")
}
