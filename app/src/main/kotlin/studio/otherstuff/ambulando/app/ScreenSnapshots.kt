package studio.otherstuff.ambulando.app

import studio.otherstuff.ambulando.core.store.LiveQuery
import studio.otherstuff.ambulando.core.store.LocalStore
import java.lang.ref.WeakReference

/**
 * The last rows a screen read, kept in memory while the app runs, so returning to the screen draws them at once while
 * its fresh read runs (no empty "Loading" frame, no jump of the reading position).
 *
 * A snapshot is handed back only for the same open store instance (not merely the same file) and workspace boundary,
 * and only when nothing was deleted or lost access since it was read: the store's access revision, taken before the
 * read, must be unchanged. Lock and switching the workspace in front clear every snapshot and start a new epoch, so a
 * read that was in flight across the clear cannot put its rows back. Values are never written to disk.
 */
class ScreenSnapshots(private val capacity: Int = 16) {
    private class Entry(val store: WeakReference<LocalStore>, val boundary: String, val accessRevision: Long, val value: Any)

    /** What a read captures before it starts; [put] accepts its rows only if nothing was cleared or removed since. */
    class Ticket internal constructor(internal val epoch: Long, internal val accessRevision: Long)

    private var epoch = 0L
    private val entries = object : LinkedHashMap<String, Entry>(capacity, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean = size > capacity
    }

    private fun accessRevision(store: LocalStore): Long = store.changes.revisions.value(LiveQuery.ACCESS_CHANGES)

    /** Take before the read that produces the value passed to [put]. */
    @Synchronized fun ticket(store: LocalStore): Ticket = Ticket(epoch, accessRevision(store))

    @Synchronized fun <T : Any> get(store: LocalStore, boundary: String?, key: String): T? {
        if (boundary == null) return null
        val entry = entries[key] ?: return null
        if (entry.store.get() !== store || entry.boundary != boundary || entry.accessRevision != accessRevision(store)) {
            entries.remove(key)
            return null
        }
        @Suppress("UNCHECKED_CAST")
        return entry.value as? T
    }

    @Synchronized fun put(store: LocalStore, boundary: String?, key: String, value: Any, ticket: Ticket) {
        if (boundary == null || ticket.epoch != epoch || ticket.accessRevision != accessRevision(store)) return
        entries[key] = Entry(WeakReference(store), boundary, ticket.accessRevision, value)
    }

    @Synchronized fun clear() {
        epoch += 1
        entries.clear()
    }

    @get:Synchronized val size: Int get() = entries.size
}
