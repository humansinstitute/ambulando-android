package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.management.ScopeOrder
import studio.otherstuff.ambulando.core.surfaces.PinRecord
import studio.otherstuff.ambulando.core.transport.ViewStateRecord
import studio.otherstuff.ambulando.core.transport.bool
import studio.otherstuff.ambulando.core.transport.string
import studio.otherstuff.ambulando.core.transport.strings

/**
 * Typed record <-> generic row, per family. The generic column names, bounds and invariants are the schema worker's
 * (`ambulando/sol` `src/app-data/mapping.js`); the parity fixtures in `core/src/test/resources/appdata/parity.json` are
 * generated from that code and pinned by tests. Everything here is pure.
 */
object AppDataCodecs {
    // MARK: personal_pin

    /** The generic table only carries these four types; Android's typed `file` pin has no generic column value (reported gap). */
    private val PIN_TYPES = setOf("thread", "task", "document", "channel")

    private fun pinInvariant(type: String, resourceId: String, threadId: String?) {
        if (type !in PIN_TYPES) throw AppDataFormatError("bad_pin_type", type)
        if (if (type == "thread") threadId != resourceId else threadId != null) throw AppDataFormatError("pin_thread_invariant", "$type:$resourceId")
    }

    /** Whether the generic personal_pins table can hold this pin (a file pin cannot). */
    fun canPin(type: PinRecord.ResourceType): Boolean = type.wire in PIN_TYPES

    /** The deterministic key a client uses the first time it creates the pin row for a resource. */
    fun newPinKey(type: PinRecord.ResourceType, resourceId: String): String =
        AppDataKeys.derivedRowId(AppDataFamily.PERSONAL_PIN, type.wire, AppDataKeys.requireUuid(resourceId, "resource_id"))

    fun pinData(
        type: PinRecord.ResourceType, resourceId: String, channelId: String?, scopeId: String?, rootRecordId: String?,
        pinned: Boolean, pinnedAt: String?, orderPosition: Int?,
    ): JsonObject {
        val resource = AppDataKeys.requireUuid(resourceId, "resource_id")
        val thread = if (type == PinRecord.ResourceType.THREAD) resource else null
        pinInvariant(type.wire, resource, thread)
        return JsonObject(linkedMapOf(
            "resource_type" to JsonPrimitive(type.wire), "resource_id" to JsonPrimitive(resource), "thread_id" to nullableString(thread),
            "channel_id" to optionalUuid(channelId, "channel_id"), "scope_id" to optionalUuid(scopeId, "scope_id"),
            "root_record_id" to optionalUuid(rootRecordId, "root_record_id"),
            "pinned" to JsonPrimitive(pinned), "pinned_at" to nullableString(pinnedAt),
            "order_position" to (orderPosition?.let { JsonPrimitive(it) } ?: JsonNull),
        ))
    }

    /** The typed pin a generic row stands for (the shape [PinRecord.parse] reads). Tombstones are not pins. */
    fun pinFromRow(row: AppDataRow): PinRecord {
        if (row.tombstone) throw AppDataFormatError("tombstone_has_no_typed_row", "personal_pin")
        val o = row.raw
        val type = o.string("resource_type") ?: throw AppDataFormatError("bad_pin_type")
        val resourceId = o.string("resource_id") ?: throw AppDataFormatError("bad_uuid", "resource_id")
        pinInvariant(type, resourceId, o.string("thread_id"))
        return PinRecord.parse(typedShape(row, linkedMapOf(
            "thread_id" to (o["thread_id"] ?: JsonNull), "resource_type" to JsonPrimitive(type), "resource_id" to JsonPrimitive(resourceId),
            "channel_id" to (o["channel_id"] ?: JsonNull), "scope_id" to (o["scope_id"] ?: JsonNull), "root_record_id" to (o["root_record_id"] ?: JsonNull),
            "pinned" to JsonPrimitive(o.bool("pinned") ?: throw AppDataFormatError("bad_pin")), "pinned_at" to (o["pinned_at"] ?: JsonNull),
            "order_position" to (o["order_position"] ?: JsonNull),
        ), actorKey = "actor_id", idKey = "id"))
    }

    // MARK: resource_view_state

    private val VIEW_TYPES = setOf("thread", "task", "document")

    fun canMarkViewed(type: ViewStateRecord.ResourceType): Boolean = type.wire in VIEW_TYPES

    fun newViewStateKey(type: ViewStateRecord.ResourceType, resourceId: String): String =
        AppDataKeys.derivedRowId(AppDataFamily.RESOURCE_VIEW_STATE, type.wire, AppDataKeys.requireUuid(resourceId, "resource_id"))

    /** `viewed_activity_version` is a bigint and travels as decimal text. */
    fun viewStateData(type: ViewStateRecord.ResourceType, resourceId: String, scopeId: String, channelId: String, viewedActivityVersion: Long): JsonObject {
        if (type.wire !in VIEW_TYPES) throw AppDataFormatError("bad_view_type", type.wire)
        if (viewedActivityVersion < 0) throw AppDataFormatError("bad_counter")
        return JsonObject(linkedMapOf(
            "resource_type" to JsonPrimitive(type.wire), "resource_id" to JsonPrimitive(AppDataKeys.requireUuid(resourceId, "resource_id")),
            "scope_id" to JsonPrimitive(AppDataKeys.requireUuid(scopeId, "scope_id")), "channel_id" to JsonPrimitive(AppDataKeys.requireUuid(channelId, "channel_id")),
            "viewed_activity_version" to JsonPrimitive(viewedActivityVersion.toString()),
        ))
    }

    /**
     * The viewed watermark of a generic row. The generic row carries no server activity counters, so [activityVersion]
     * and [attentionActivityVersion] come from the typed inbox listing (or the stored row) and are never invented here.
     */
    fun viewStateFromRow(row: AppDataRow, activityVersion: Long = 0, attentionActivityVersion: Long? = null): ViewStateRecord {
        if (row.tombstone) throw AppDataFormatError("tombstone_has_no_typed_row", "resource_view_state")
        val o = row.raw
        val viewed = (o["viewed_activity_version"] as? JsonPrimitive)?.content?.toLongOrNull()?.takeIf { it >= 0 }
            ?: throw AppDataFormatError("bad_counter", "viewed_activity_version")
        val type = ViewStateRecord.ResourceType.from(o.string("resource_type")) ?: throw AppDataFormatError("bad_view_type")
        return ViewStateRecord(
            workspaceId = row.workspaceId ?: throw AppDataFormatError("bad_row", "workspace_id"), resourceType = type,
            resourceId = AppDataKeys.requireUuid(o.string("resource_id"), "resource_id"),
            scopeId = o.string("scope_id")?.lowercase(), channelId = o.string("channel_id")?.lowercase(),
            activityVersion = activityVersion, viewedActivityVersion = viewed, attentionActivityVersion = attentionActivityVersion,
            rowVersion = InboxCommands.counter(JsonPrimitive(row.rowVersionText)).toLong(), updatedAt = row.updatedAt,
            inboxVersion = o["inbox_version"]?.let { InboxCommands.counter(it).toLong() },
            inboxDismissedActivityVersion = o["inbox_dismissed_activity_version"]?.takeUnless { it == JsonNull }?.let { InboxCommands.counter(it).toLong() },
            inboxUnreadActivityVersion = o["inbox_unread_activity_version"]?.takeUnless { it == JsonNull }?.let { InboxCommands.counter(it).toLong() },
            inboxDismissed = o["inbox_dismissed_activity_version"]?.takeUnless { it == JsonNull }?.let { InboxCommands.counter(it).toLong() >= activityVersion } ?: false,
        )
    }

    // MARK: scope_order

    /** One row per actor; the key is the same for every client of the actor. */
    fun newScopeOrderKey(): String = AppDataKeys.derivedRowId(AppDataFamily.SCOPE_ORDER)

    fun scopeOrderData(scopeIds: List<String>): JsonObject {
        val ids = scopeIds.mapIndexed { i, id -> AppDataKeys.requireUuid(id, "scope_ids[$i]") }
        if (ids.toSet().size != ids.size) throw AppDataFormatError("bad_scope_order")
        if (ids.size > 1000) throw AppDataFormatError("bad_scope_order", "more than 1000 scopes")
        return JsonObject(linkedMapOf("scope_ids" to JsonArray(ids.map { JsonPrimitive(it) })))
    }

    fun scopeOrderFromRow(row: AppDataRow): ScopeOrder {
        if (row.tombstone) throw AppDataFormatError("tombstone_has_no_typed_row", "scope_order")
        val ids = row.raw.strings("scope_ids") ?: throw AppDataFormatError("bad_scope_order")
        return ScopeOrder(ids.map { AppDataKeys.requireUuid(it, "scope_ids") }, row.rowVersion)
    }

    // MARK: helpers

    private fun nullableString(value: String?): JsonElement = value?.let { JsonPrimitive(it) } ?: JsonNull

    private fun optionalUuid(value: String?, label: String): JsonElement = value?.let { JsonPrimitive(AppDataKeys.requireUuid(it, label)) } ?: JsonNull

    /** The Tower-typed row shape ([PinRecord.parse] etc.) of a generic row: system fields from the row, owner as the actor. */
    private fun typedShape(row: AppDataRow, columns: LinkedHashMap<String, JsonElement>, actorKey: String, idKey: String): JsonObject {
        val shaped = LinkedHashMap<String, JsonElement>()
        shaped[idKey] = JsonPrimitive(row.id)
        shaped["workspace_id"] = JsonPrimitive(row.workspaceId ?: throw AppDataFormatError("bad_row", "workspace_id"))
        shaped[actorKey] = JsonPrimitive(row.createdByActorId ?: throw AppDataFormatError("bad_row", "created_by_actor_id"))
        shaped.putAll(columns)
        shaped["row_version"] = JsonPrimitive(row.rowVersion)
        shaped["updated_at"] = JsonPrimitive(row.updatedAt)
        return JsonObject(shaped)
    }
}
