package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import java.util.UUID

/** Process-local freshness fences; the existing sync service alone creates captures. Cold start restores no lease. */
object FileInboxSources {
    /** Unrelated task/message events must not strand fresh file controls without a file recovery job. */
    fun requiresRecapture(events: List<TowerEvent>, workspace: String): Boolean = events.any {
        it.workspaceId == workspace && (it.entityType in setOf("file", "file_comment", "file_folder", "scope", "channel") ||
            it.entityType in studio.otherstuff.ambulando.core.sync.EventPlan.ACCESS_TYPES)
    }
    data class Fence(val session: String, val generation: Long)
    private data class Lease(val fence: Fence, val parentVersion: Long, val until: Long, val observation: JsonObject)
    private val session = UUID.randomUUID().toString()
    private val generations = HashMap<String, Long>()
    private val leases = HashMap<String, Lease>()
    @Synchronized fun hold(store: LocalStore, workspace: String, file: String) { leases.remove(key(store, workspace, file)) }
    private fun namespace(store: LocalStore, workspace: String) = "${store.path}:$workspace"
    private fun key(store: LocalStore, workspace: String, file: String) = "${namespace(store, workspace)}:$file"
    @Synchronized fun fence(store: LocalStore, workspace: String) = Fence(session, generations[namespace(store, workspace)] ?: 0)
    @Synchronized fun invalidate(store: LocalStore, workspace: String) {
        val n = namespace(store, workspace)
        generations[n] = Math.addExact(generations[n] ?: 0, 1)
        leases.keys.removeAll { it.startsWith("$n:") }
    }
    private fun selection(s: SourceSnapshots.Selection) = buildJsonObject {
        put("alias", s.alias); put("profile", s.profileVersion); put("profile_sha256", s.profileChecksum)
        put("provider", s.providerId); put("provider_version", s.providerVersion); put("provider_sha256", s.providerChecksum)
    }
    /** Only used for an already-durable command. Freshness is checked separately before enqueueing a new action. */
    fun permitsQueued(observation: JsonObject?, workspace: String, app: String, id: String, activity: String,
        installation: InboxInstallation): Boolean = observation != null && observation.string("workspace") == workspace &&
        observation.string("app") == app && observation.string("parent") == id && observation.string("activity") == activity &&
        observation.string("head")?.isNotEmpty() == true && observation.obj("selection") in installation.sources.map(::selection)

    @Synchronized fun fresh(store: LocalStore, workspace: String, file: FileRecord, now: Long = System.currentTimeMillis()): JsonObject? {
        val lease = leases[key(store, workspace, file.id)] ?: return null
        return lease.observation.takeIf { !file.accessRemoved && !file.archived && lease.fence == fence(store, workspace) &&
            lease.parentVersion == file.rowVersion && now < lease.until }
    }
    @Synchronized fun observedStillFresh(store: LocalStore, workspace: String, file: FileRecord, observation: JsonObject?): Boolean {
        val current = fresh(store, workspace, file) ?: return false
        return observation != null && current["selection"] == observation["selection"] && current["activity"] == observation["activity"] &&
            current["parent_version"] == observation["parent_version"] && current["parent"] == observation["parent"]
    }
    @Synchronized fun isFresh(store: LocalStore, workspace: String, file: FileRecord, observation: JsonObject?): Boolean =
        observation != null && fresh(store, workspace, file) == observation

    /** The compact complete-head evidence and joined private state commit in one SQLite transaction. */
    suspend fun commit(store: LocalStore, workspace: String, app: String, file: FileRecord, capture: SourceSnapshots.Capture,
        selected: SourceSnapshots.Selection, started: Fence, state: ViewStateRecord, now: Long = System.currentTimeMillis()): Boolean {
        if (capture.deleted || capture.parentId != file.id || started != fence(store, workspace)) return false
        val parent = capture.rows.single { it.string("source_role") == "parent" }
        if (InboxCommands.counter(parent["revision"]) != file.rowVersion.toString()) return false
        val observation = buildJsonObject {
            put("workspace", workspace); put("app", app); put("parent", file.id); put("head", capture.head)
            put("activity", capture.activityVersion); put("parent_version", file.rowVersion.toString()); put("selection", selection(selected))
        }
        store.writer.write {
            // Hint invalidation can race network completion. No partial capture or stale lease becomes visible.
            if (started != fence(store, workspace)) return@write
            db.run("INSERT INTO app_state(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                "inbox.file-source:$workspace:${file.id}", observation.toString())
            upsertViewStatesInTransaction(workspace, listOf(state.copy(activityVersion = capture.activityVersion.toLong(), scopeId = file.scopeId, channelId = file.channelId)))
            emit(StoreTable.VIEW_STATES, workspace)
        }
        synchronized(this) {
            if (started == fence(store, workspace)) leases[key(store, workspace, file.id)] = Lease(started, file.rowVersion, now + 60_000, observation)
        }
        store.writer.touch(setOf(ChangeKey(StoreTable.VIEW_STATES, workspace)))
        return fresh(store, workspace, file, now) == observation
    }
}
