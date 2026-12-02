package studio.otherstuff.ambulando.core.store

import studio.otherstuff.ambulando.core.transport.TaskRecord

/** Local authorization changes invalidate a list read even when they land after its caller's final check. */
object TaskListReadGuard {
    val tables = setOf(StoreTable.ACCESS, StoreTable.MEMBERS, StoreTable.CHANNELS, StoreTable.SCOPES, StoreTable.WORKSPACES)
}

/** Checks and writes on the serialized writer, so a suspended read cannot resurrect revoked tasks. */
suspend fun StoreWriter.upsertTaskListIfAccessUnchanged(
    workspaceId: String, channelId: String, records: List<TaskRecord>, expectedRevision: Long,
): Boolean = write {
    require(records.all { it.workspaceId == workspaceId && it.channelId == channelId }) { "Task list boundary mismatch" }
    if (changes.revisions.value(TaskListReadGuard.tables) != expectedRevision || channelId in db.removedChannelIds(workspaceId)) return@write false
    val changed = writeTasks(records) + flagMissing("tasks", workspaceId, "channel_id", channelId, records.mapTo(HashSet()) { it.id })
    if (changed > 0) emit(StoreTable.TASKS, workspaceId)
    true
}
