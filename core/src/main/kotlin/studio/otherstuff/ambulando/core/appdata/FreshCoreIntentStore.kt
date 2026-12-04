package studio.otherstuff.ambulando.core.appdata

import studio.otherstuff.ambulando.core.store.state
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.compareAndSetCoreState
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/** Exact generic transaction bytes survive process death and an unknown HTTP outcome. */
interface FreshCoreIntentStore {
    suspend fun load(boundary: WorkspaceBoundary, key: String): String?
    suspend fun compareAndSet(boundary: WorkspaceBoundary, key: String, expected: String?, replacement: String): Boolean
}

class FreshCoreSqliteIntentStore(private val store: LocalStore) : FreshCoreIntentStore {
    private fun key(boundary: WorkspaceBoundary, key: String) = "ambulando.fresh.intent:${boundary.id}:$key"
    override suspend fun load(boundary: WorkspaceBoundary, key: String) = store.reader.state(key(boundary, key))
    override suspend fun compareAndSet(boundary: WorkspaceBoundary, key: String, expected: String?, replacement: String) =
        store.writer.compareAndSetCoreState(key(boundary, key), expected, replacement)
}
