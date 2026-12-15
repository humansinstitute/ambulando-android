package studio.otherstuff.ambulando.core.chiefofstaff

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import studio.otherstuff.ambulando.core.appdata.TypedChiefOfStaffState
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.setState
import studio.otherstuff.ambulando.core.store.state
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.obj
import studio.otherstuff.ambulando.core.transport.string

/**
 * A local copy of the `cos_*` table rows of one cohort (the status row plus topics, evidence, corrections and coverage), so the
 * Chief of Staff screen renders what it last saw at once and refreshes by `changed_at` delta in the background. It is a copy of
 * the NStack tables' rows, never of a File. [high] is the largest order-column value seen per delta-capable table.
 */
class CosRowSnapshot(
    val profileVersion: Long,
    val cohortId: String,
    val channelId: String,
    /** The cohort channel's record, so the cached index can be shown without listing scopes first. */
    val channel: JsonObject,
    /** Wall-clock millis of the last full (non-delta) read; a periodic full read also picks up deletions a delta may not carry. */
    val fullAt: Long,
    val status: JsonObject,
    val tables: Map<String, Map<String, JsonObject>>,
    val high: Map<String, String>,
    val identity: TypedChiefOfStaffState.Ready? = null,
) {
    fun rows(table: String): Collection<JsonObject> = tables[table]?.values ?: emptyList()

    fun encode(): String = buildJsonObject {
        put("v", 1)
        identity?.let { put("identity", TowerJson.encodeToJsonElement(TypedChiefOfStaffState.Ready.serializer(), it)) }
        put("profile_version", profileVersion)
        put("cohort_id", cohortId)
        put("channel_id", channelId)
        put("channel", channel)
        put("full_at", fullAt)
        put("status", status)
        put("tables", JsonObject(tables.mapValues { (_, rows) -> JsonArray(rows.values.toList()) }))
        put("high", JsonObject(high.mapValues { JsonPrimitive(it.value) }))
    }.toString()

    companion object {
        fun decode(raw: String?): CosRowSnapshot? {
            if (raw.isNullOrBlank()) return null
            return try {
                val o = TowerJson.parseToJsonElement(raw) as? JsonObject ?: return null
                if ((o["v"] as? JsonPrimitive)?.longOrNull != 1L) return null
                CosRowSnapshot(
                    identity = o["identity"]?.let { TowerJson.decodeFromJsonElement(TypedChiefOfStaffState.Ready.serializer(), it) },
                    profileVersion = (o["profile_version"] as? JsonPrimitive)?.longOrNull ?: return null,
                    cohortId = o.string("cohort_id") ?: return null,
                    channelId = o.string("channel_id") ?: return null,
                    channel = o.obj("channel") ?: return null,
                    fullAt = (o["full_at"] as? JsonPrimitive)?.longOrNull ?: return null,
                    status = o.obj("status") ?: return null,
                    tables = (o["tables"] as? JsonObject)?.mapValues { (_, rows) ->
                        (rows as JsonArray).map { it as JsonObject }.associateBy { it.string("id") ?: return null }
                    } ?: return null,
                    high = (o["high"] as? JsonObject)?.mapValues { (it.value as JsonPrimitive).content } ?: emptyMap(),
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

/** Where a [CosRowSnapshot] lives between reads. */
interface CosRowStore {
    suspend fun load(): CosRowSnapshot?
    suspend fun save(snapshot: CosRowSnapshot)
    suspend fun clear()
}

/** The row copy in the boundary's own store partition (`APP_STATE`), keyed like the assignment cache by connection, workspace and app. */
class StoredCosRows(private val store: LocalStore, private val key: String) : CosRowStore {
    override suspend fun load(): CosRowSnapshot? = CosRowSnapshot.decode(store.reader.state(key))
    override suspend fun save(snapshot: CosRowSnapshot) { store.writer.setState(key, snapshot.encode()) }
    override suspend fun clear() { store.writer.setState(key, "") }
}

/** The `cos_*` row copy. */
object ChiefOfStaffRowCache {
    fun key(connectionId: String, workspaceId: String, appNpub: String): String =
        "chief-of-staff:rows:$connectionId:${workspaceId.lowercase()}:$appNpub"

    fun store(store: LocalStore, connectionId: String, workspaceId: String, appNpub: String): CosRowStore =
        StoredCosRows(store, key(connectionId, workspaceId, appNpub))

    /** Drops the private copy (access loss, assignment removed). */
    suspend fun clear(store: LocalStore, connectionId: String, workspaceId: String, appNpub: String) {
        store.writer.setState(key(connectionId, workspaceId, appNpub), "")
    }

    /**
     * The index as last seen, built from the local row copy only (no network). Null when nothing is cached, the cache belongs to
     * another cohort/epoch, or [viewerNpub] is not the owner or the assigned agent (private to those two).
     */
    suspend fun cachedCohort(
        store: LocalStore, connectionId: String, workspaceId: String, appNpub: String,
        ownerNpub: String, viewerNpub: String, agentNpub: String, assignmentEpoch: Int,
    ): CohortLoadResult.Ready? {
        if (viewerNpub != ownerNpub && viewerNpub != agentNpub) return null
        val snapshot = store(store, connectionId, workspaceId, appNpub).load() ?: return null
        val epoch = if (assignmentEpoch >= 1) assignmentEpoch else 1
        return cohortFromSnapshot(snapshot, workspaceId, ownerNpub, appNpub, agentNpub, epoch)
    }
}
