package studio.otherstuff.ambulando.app.ui.deck

import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.deck.DeckActivity
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.ViewStateRecord

enum class DeckAction(val label: String) { DONE("Done"), READ("Mark read"), UNREAD("Mark unread") }

internal class DeckSelection {
    var selecting by mutableStateOf(false)
    var busy by mutableStateOf(false)
        private set
    var ids by mutableStateOf(emptySet<String>())
        private set
    var message by mutableStateOf<String?>(null)
        private set

    fun toggle(id: String) {
        if (!selecting || busy) return
        ids = if (id in ids) ids - id else ids + id
        message = null
    }

    fun retain(visible: Set<String>) { ids = ids.intersect(visible) }

    fun cancel() {
        if (busy) return
        ids = emptySet()
        selecting = false
        message = null
    }

    suspend fun apply(rows: List<DeckActivity.Item>, send: suspend (List<DeckActivity.Item>) -> Set<String>) {
        if (!selecting || busy) return
        val batch = rows.filter { it.id in ids }.distinctBy { it.id }
        if (batch.isEmpty()) return
        busy = true
        try {
            val failed = send(batch)
            ids = ids.intersect(failed)
            if (failed.isEmpty()) {
                selecting = false
                message = null
            } else {
                message = "${failed.size} of ${batch.size} unconfirmed. Check access or sync and retry."
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message = "Could not confirm changes. Check sync and retry."
        } finally {
            busy = false
        }
    }
}

internal fun JsonObjectBuilder.dismissThrough(activity: Long, markRead: Boolean) {
    if (markRead) {
        put("viewed_activity_version", activity)
        put("unread", false)
    }
    put("dismissed_activity_version", activity)
}

// A task completion never generates a personal dismissal, even when permission is denied.
internal fun DeckAction.write(row: DeckActivity.Item, state: ViewStateRecord?): WriteIntent? {
    if (this == DeckAction.DONE && row.kind == DeckActivity.Kind.TASK) {
        return WriteIntent(WriteKind.TASK_STATE, row.recordId, buildJsonObject { put("state", "done") })
    }
    if (state == null || (!state.supportsInbox && (this != DeckAction.READ || state.inboxVersion != null))) return null
    return personalWrite(state)
}

internal fun DeckAction.personalWrite(state: ViewStateRecord, bulk: Boolean = false): WriteIntent {
    val resource = buildJsonObject {
        put("resource_type", state.resourceType.wire)
        put("resource_id", state.resourceId)
        put("expected_inbox_version", state.inboxVersion ?: 0L)
        if (this@personalWrite == DeckAction.READ) {
            put("viewed_activity_version", state.activityVersion.toString())
        } else {
            put("activity_version", state.activityVersion.toString())
            if (this@personalWrite == DeckAction.UNREAD) put("unread", true)
            else dismissThrough(state.activityVersion, state.resourceType == ViewStateRecord.ResourceType.THREAD)
        }
    }
    return if (this == DeckAction.READ) WriteIntent(WriteKind.VIEW_MARK, if (bulk) state.resourceId else null, buildJsonObject {
        if (bulk) {
            put("deck_bulk", true)
            state.channelId?.let { put("channel_id", it) }
        }
        put("resources", JsonArray(listOf(resource)))
    }) else WriteIntent(WriteKind.INBOX_STATE, state.resourceId, resource)
}

internal fun DeckAction.satisfied(row: DeckActivity.Item): Boolean = when (this) {
    DeckAction.DONE -> if (row.kind == DeckActivity.Kind.TASK) row.taskState?.lowercase() in setOf("done", "complete", "completed") else row.isDismissed && (row.kind != DeckActivity.Kind.CHAT || !row.isUnread)
    DeckAction.READ -> !row.isUnread
    DeckAction.UNREAD -> row.isUnread && !row.isDismissed
}

internal fun DeckAction.confirmed(observed: ViewStateRecord, current: ViewStateRecord?): Boolean {
    if (current == null || current.inboxLocal) return false
    return when (this) {
        DeckAction.READ -> current.viewedActivityVersion >= observed.activityVersion && current.inboxUnreadActivityVersion == null
        DeckAction.UNREAD -> current.inboxUnreadActivityVersion == observed.activityVersion && !current.inboxDismissed
        DeckAction.DONE -> (current.inboxDismissedActivityVersion ?: -1) >= observed.activityVersion &&
            (observed.resourceType != ViewStateRecord.ResourceType.THREAD ||
                (current.viewedActivityVersion >= observed.activityVersion &&
                    (current.inboxUnreadActivityVersion?.let { it > observed.activityVersion } ?: true)))
    }
}

// The personal index includes older activity even when the corresponding content page is absent.
internal fun DeckInboxSnapshot.unreadFor(
    workspace: String, scope: String?, channel: String?,
): List<ViewStateRecord> = viewStates.values.filter { row ->
    row.workspaceId == workspace && row.channelId !in excludedReadChannels && row.id !in removed &&
        (if (channel != null) row.channelId == channel else scope == null || row.scopeId == scope) &&
        (row.unread || row.inboxUnread) && (row.inboxVersion == null || row.supportsInbox)
}
