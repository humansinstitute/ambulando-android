package studio.otherstuff.ambulando.core.appdata

import studio.otherstuff.ambulando.core.surfaces.PersonalPins
import studio.otherstuff.ambulando.core.transport.TowerError
import studio.otherstuff.ambulando.core.transport.ViewStateRecord
import studio.otherstuff.ambulando.core.transport.isUUID
import studio.otherstuff.ambulando.core.transport.string

/**
 * Whole-set reads of the Stage-1 families through App Data, by keyset paging (`limit` 200, index order, no offset, no
 * 2,000-row snapshot bound). They return what the typed readers return, so the stores, screens and completeness
 * rules (`complete = true` replaces the local set) are unchanged.
 */
object AppDataReads {
    private fun <T> mapped(what: String, block: () -> T): T =
        try { block() } catch (e: AppDataFormatError) { throw TowerError.Malformed(what) } catch (e: AppDataError.Malformed) { throw TowerError.Malformed(what) }
            catch (e: AppDataError.TooManyPages) { throw TowerError.ListLimitReached(what) }

    /** The caller's pins; tombstoned rows are reported as deleted ids (a pin is normally unpinned, not deleted). */
    suspend fun pins(api: AppDataApi, workspaceId: String): PersonalPins {
        val rows = api.queryAll(AppDataFamily.PERSONAL_PIN)
        return mapped("personal pins") {
            val live = rows.filterNot { it.tombstone }.map { AppDataCodecs.pinFromRow(it) }
            if (live.any { it.workspaceId != workspaceId }) throw AppDataFormatError("wrong_workspace")
            PersonalPins(live, rows.filter { it.tombstone }.map { it.id })
        }
    }

    /** The caller's own scope order (one row per actor); no row means the default order. */
    suspend fun scopeOrder(api: AppDataApi): List<String> {
        val rows = api.queryAll(AppDataFamily.SCOPE_ORDER).filterNot { it.tombstone }
        return mapped("scope order") { rows.firstOrNull()?.let { AppDataCodecs.scopeOrderFromRow(it).scopeIds.filter(::isUUID) } ?: emptyList() }
    }

    /**
     * The viewed watermarks of the caller. The generic row has only `viewed_activity_version`; activity and attention
     * versions are server-derived typed facts and are merged in by the caller (see [mergeViewed]).
     */
    suspend fun viewed(api: AppDataApi, workspaceId: String): List<ViewStateRecord> {
        val rows = api.queryAll(AppDataFamily.RESOURCE_VIEW_STATE).filterNot { it.tombstone }
        return mapped("view states") {
            // A resource type this build does not know (a newer manifest adds one, e.g. files) is skipped, never a failed read.
            rows.filter { ViewStateRecord.ResourceType.from(it.raw.string("resource_type")) != null }.map { AppDataCodecs.viewStateFromRow(it) }.also { list -> if (list.any { it.workspaceId != workspaceId }) throw AppDataFormatError("wrong_workspace") }
        }
    }

    /**
     * Typed rows carry the activity and attention counters the inbox needs; generic rows carry the watermark. The result
     * holds the typed counters with the larger of the two watermarks (a watermark only ever moves forward), plus resources
     * that only have a generic watermark (their counters stay what the device already stored).
     */
    fun mergeViewed(typed: List<ViewStateRecord>, generic: List<ViewStateRecord>): List<ViewStateRecord> {
        val byId = generic.associateBy { it.id }
        val merged = typed.map { t ->
            val g = byId[t.id]
            if (g == null) t else t.copy(viewedActivityVersion = maxOf(t.viewedActivityVersion, g.viewedActivityVersion), rowVersion = maxOf(t.rowVersion, g.rowVersion))
        }
        val typedIds = typed.mapTo(HashSet()) { it.id }
        return merged + generic.filter { it.id !in typedIds }
    }
}
