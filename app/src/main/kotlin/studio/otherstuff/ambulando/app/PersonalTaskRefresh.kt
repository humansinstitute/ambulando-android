package studio.otherstuff.ambulando.app

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import studio.otherstuff.ambulando.app.ui.tasks.ReminderSelection
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceRuntime

/** Successful reads are shared across visits; the scheduler owns cancellation, retries and coalescing. */
internal suspend fun AppModel.refreshPersonalTasks(runtime: WorkspaceRuntime, channelId: String, force: Boolean = false) {
    val workspace = runtime.workspace
    val store = runtime.store
    val key = WorkspaceSync.tasksKey(workspace.id, channelId)
    val freshness = "personal-task-refresh:v1:${workspace.id}:${runtime.connection.signerNpub}:$channelId"
    suspend fun fresh(): Boolean {
        val saved = store.reader.state(freshness)?.toLongOrNull() ?: return false
        return System.currentTimeMillis() - saved in 0 until 60_000
    }
    if (!force && fresh()) return
    runtime.engine.enqueueRead(key, SyncPriority.VISIBLE, force) {
        // A queued rerun after an overlapping visit must not fetch the same successful list twice.
        if (!force && fresh()) return@enqueueRead
        runtime.sync.identity.requireReader(runtime.connection.signerNpub)
        suspend fun permitted(): Boolean = !runtime.workspace.accessRemoved && ReminderSelection.personalChannel(
            workspace.id, runtime.connection.signerNpub, store.reader.directoryMembers(workspace.id),
            store.reader.scopes(workspace.id), store.reader.channels(workspace.id))?.id == channelId
        if (!permitted()) return@enqueueRead
        val readRevision = store.changes.revisions.value(TaskListReadGuard.tables)
        val tasks = try {
            runtime.sync.api(runtime.connection).channelTasks(workspace.id, workspace.appNpub, channelId)
        } catch (e: TowerError.Http) {
            if (!WorkspaceSync.lost(e)) throw e
            store.writer.markAccessRemoved(workspace.id, AccessTarget.ChannelTasks(channelId))
            return@enqueueRead
        }
        currentCoroutineContext().ensureActive()
        runtime.sync.identity.requireReader(runtime.connection.signerNpub)
        if (!permitted()) return@enqueueRead
        if (!store.writer.upsertTaskListIfAccessUnchanged(workspace.id, channelId, tasks, readRevision)) return@enqueueRead
        store.writer.saveListSync(workspace.id, key, complete = true)
        store.writer.setState(freshness, System.currentTimeMillis().toString())
    }
}
