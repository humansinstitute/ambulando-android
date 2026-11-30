package studio.otherstuff.ambulando.core.sync

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.appdata.AppDataApi
import studio.otherstuff.ambulando.core.appdata.AppDataCodecs
import studio.otherstuff.ambulando.core.appdata.AppDataError
import studio.otherstuff.ambulando.core.appdata.AppDataFamily
import studio.otherstuff.ambulando.core.appdata.AppDataFormatError
import studio.otherstuff.ambulando.core.appdata.AppDataKeys
import studio.otherstuff.ambulando.core.appdata.AppDataMutation
import studio.otherstuff.ambulando.core.appdata.AppDataPlan
import studio.otherstuff.ambulando.core.appdata.AppDataRow
import studio.otherstuff.ambulando.core.appdata.FailureKind
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.WriteAcknowledgement
import studio.otherstuff.ambulando.core.store.WriteItem
import studio.otherstuff.ambulando.core.store.channel
import studio.otherstuff.ambulando.core.store.doc
import studio.otherstuff.ambulando.core.store.task
import studio.otherstuff.ambulando.core.store.thread
import studio.otherstuff.ambulando.core.store.upsertPins
import studio.otherstuff.ambulando.core.store.viewState
import studio.otherstuff.ambulando.core.surfaces.PinRecord
import studio.otherstuff.ambulando.core.transport.TowerTime
import studio.otherstuff.ambulando.core.transport.ViewStateRecord
import studio.otherstuff.ambulando.core.transport.flexibleLong
import studio.otherstuff.ambulando.core.transport.newRequestId
import studio.otherstuff.ambulando.core.transport.obj
import studio.otherstuff.ambulando.core.transport.objects
import studio.otherstuff.ambulando.core.transport.string

/**
 * The queued personal writes (pin, pin order, read position) for a workspace whose families are served by NStack App
 * Data. They keep the typed writes' intent and outcomes (the same queue rows, states and acknowledgements) but send
 * compare-and-set row writes instead of `PUT /me/pins`, `POST /me/pin-order` and `PUT /resource-view-states`.
 *
 * Every attempt re-plans from the server's own row (read by its natural-key index), because the three writes are
 * idempotent statements of intent ("pinned", "this order", "read to this version"): a lost reply that did commit simply
 * finds nothing left to do. A CAS conflict is re-planned against the row the server returned; a reused mutation id
 * (the same id with a changed body) takes a fresh id. Nothing is ever force-overwritten and nothing is trimmed.
 */
internal class GenericPersonalWrites(
    private val store: LocalStore,
    private val clock: () -> String = { TowerTime.now() },
    private val newId: () -> String = { newRequestId() },
) {
    // MARK: Pin / unpin

    suspend fun setPin(item: WriteItem, api: AppDataApi): WriteOutcome {
        val p = item.payloadObject
        val type = PinRecord.ResourceType.from(p.string("resource_type"))
        val resource = item.targetId?.lowercase()
        val pinned = (p["pinned"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.let { it == "true" }
        var mutation = p.string("mutation_id")?.takeIf { AppDataKeys.SAFE_ID.matches(it) } ?: newId()
        if (type == null || resource == null || pinned == null) return permanent("Missing pin.")
        if (!AppDataCodecs.canPin(type)) {
            return WriteOutcome.Permanent(null, "unsupported_pin_type", "Items of this kind can't be pinned in this workspace yet.")
        }
        repeat(MAX_ATTEMPTS) {
            val current = pinRow(api, type, resource)
            val existing = current?.takeUnless { it.tombstone }?.let { AppDataCodecs.pinFromRow(it) }
            if (existing != null && existing.pinned == pinned) return WriteOutcome.Done(WriteAcknowledgement(pins = listOf(existing)))
            if (existing == null && !pinned && current == null) return WriteOutcome.Done(WriteAcknowledgement())
            val plan = if (current == null || current.tombstone) {
                // Unreadable tombstones are never reused; a new pin starts at the deterministic key.
                val hints = hintsFor(item.workspaceId, type, resource)
                AppDataPlan(
                    AppDataPlan.Op.INSERT, AppDataFamily.PERSONAL_PIN, AppDataCodecs.newPinKey(type, resource), "0",
                    AppDataCodecs.pinData(type, resource, hints.channelId, hints.scopeId, hints.rootRecordId, pinned, if (pinned) clock() else null, null), mutation,
                )
            } else {
                val data = if (pinned) JsonObject(linkedMapOf("pinned" to JsonPrimitive(true), "pinned_at" to JsonPrimitive(clock()), "order_position" to JsonNull))
                else JsonObject(linkedMapOf("pinned" to JsonPrimitive(false)))
                AppDataPlan(AppDataPlan.Op.UPDATE, AppDataFamily.PERSONAL_PIN, current.id, current.rowVersionText, data, mutation)
            }
            when (val result = api.mutate(plan)) {
                is AppDataMutation.Committed ->
                    return WriteOutcome.Done(WriteAcknowledgement(pins = listOfNotNull(result.row?.takeUnless { it.tombstone }?.let { AppDataCodecs.pinFromRow(it) })))
                is AppDataMutation.Conflict -> Unit // Re-read and re-plan against what the server has now.
                is AppDataMutation.Failed -> {
                    if (result.kind == FailureKind.REFUSED && result.code == "mutation_id_reused") mutation = newId()
                    else return failed(result, item.attempts + 1, "change this pin")
                }
            }
        }
        return WriteOutcome.Conflict("Your pin changed on another device; tap Retry to apply this change.")
    }

    /** The caller's own pin row for a resource (pinned or tombstoned), by its natural-key index. */
    private suspend fun pinRow(api: AppDataApi, type: PinRecord.ResourceType, resource: String): AppDataRow? =
        api.query(AppDataFamily.PERSONAL_PIN, listOf(AppDataApi.Filter.eq("resource_type", type.wire), AppDataApi.Filter.eq("resource_id", resource)), limit = 2)
            .rows.firstOrNull { it.raw.string("resource_type") == type.wire && it.raw.string("resource_id")?.lowercase() == resource }

    private data class Hints(val channelId: String?, val scopeId: String?, val rootRecordId: String?)

    /** The routing hints Tower derived for a typed pin (channel, scope, root); generic rows carry them from the client. */
    private suspend fun hintsFor(workspaceId: String, type: PinRecord.ResourceType, id: String): Hints = when (type) {
        PinRecord.ResourceType.CHANNEL -> store.reader.channel(workspaceId, id).let { Hints(it?.id ?: id, it?.scopeId, id) }
        PinRecord.ResourceType.TASK -> store.reader.task(workspaceId, id).let { Hints(it?.channelId, it?.scopeId, id) }
        PinRecord.ResourceType.DOCUMENT -> store.reader.doc(workspaceId, id).let { Hints(it?.channelId, it?.scopeId, id) }
        PinRecord.ResourceType.THREAD -> store.reader.thread(workspaceId, id).let { t ->
            if (t == null) Hints(null, null, id) else {
                val root = if (t.raw.string("parent_thread_id") != null) id else t.sourceMessageId ?: id
                Hints(t.channelId, store.reader.channel(workspaceId, t.channelId)?.scopeId, root)
            }
        }
        PinRecord.ResourceType.FILE -> Hints(null, null, null) // Refused earlier (no generic column value).
    }

    // MARK: Pin order

    /**
     * Moves one pin before another (or to the end) with the typed contract's meaning: the move was made against specific
     * row versions, and any other version is a conflict that keeps the newer order. Every changed position is written in
     * one atomic batch (up to 100 pins); a server without the batch route is written one CAS row at a time instead.
     */
    suspend fun orderPins(item: WriteItem, api: AppDataApi): WriteOutcome {
        val p = item.payloadObject
        val type = PinRecord.ResourceType.from(p.string("resource_type"))
        val resource = p.string("resource_id")?.lowercase()
        val expected = flexibleLong(p["expected_row_version"])
        val before = p.obj("before")
        val beforeType = before?.let { PinRecord.ResourceType.from(it.string("resource_type")) }
        val beforeResource = before?.string("resource_id")?.lowercase()
        val beforeExpected = before?.let { flexibleLong(it["expected_row_version"]) }
        if (type == null || resource == null || expected == null || (before != null && (beforeType == null || beforeResource == null || beforeExpected == null))) {
            return permanent("Missing pin move.")
        }
        var mutation = p.string("mutation_id")?.takeIf { AppDataKeys.SAFE_ID.matches(it) } ?: newId()
        repeat(MAX_ATTEMPTS) {
            val rows = api.queryAll(AppDataFamily.PERSONAL_PIN, listOf(AppDataApi.Filter("pinned", "eq", JsonPrimitive(true))))
                .filterNot { it.tombstone }
            val pins = rows.associateBy { it.id }.mapValues { AppDataCodecs.pinFromRow(it.value) }
            val ordered = pins.values.sortedWith(PinRecord.displayOrder).toMutableList()
            fun keyOf(pin: PinRecord) = pin.resourceType.wire + ":" + pin.resourceId
            val moving = ordered.firstOrNull { keyOf(it) == "${type.wire}:$resource" }
            val anchor = if (before == null) null else ordered.firstOrNull { keyOf(it) == "${beforeType!!.wire}:$beforeResource" }
            // Already where the move asked for (a reply that was lost after the commit): nothing left to do.
            if (moving != null && (before == null || anchor != null)) {
                val target = if (anchor == null) ordered.size - 1 else ordered.indexOf(anchor) - 1
                if (ordered.indexOf(moving) == target) return WriteOutcome.Done(WriteAcknowledgement(pins = ordered))
            }
            if (moving == null || (before != null && anchor == null) || moving.rowVersion != expected || (anchor != null && anchor.rowVersion != beforeExpected)) {
                // The newer order is what the server holds; keep it locally and let the person move again.
                runCatching { store.writer.upsertPins(item.connectionId, item.workspaceId, ordered, complete = false) }
                return WriteOutcome.Conflict("Pin order changed on another device. Latest order kept; discard this move and move again.")
            }
            ordered.remove(moving)
            ordered.add(anchor?.let { ordered.indexOf(it) } ?: ordered.size, moving)
            val changes = ordered.withIndex().filter { (index, pin) -> pin.orderPosition != index }
            if (changes.isEmpty()) return WriteOutcome.Done(WriteAcknowledgement(pins = ordered))
            val plans = changes.map { (index, pin) ->
                AppDataPlan(
                    AppDataPlan.Op.UPDATE, AppDataFamily.PERSONAL_PIN, pin.id, pin.rowVersion.toString(),
                    JsonObject(linkedMapOf("order_position" to JsonPrimitive(index))), "$mutation.$index",
                )
            }
            val written = LinkedHashMap<String, PinRecord>()
            fun accept(row: AppDataRow) { AppDataCodecs.pinFromRow(row).let { written[it.id] = it } }
            if (plans.size <= AppDataApi.MAX_BATCH) {
                when (val result = api.batch(mutation, plans)) {
                    is AppDataApi.AppDataBatch.Committed -> { result.rows.forEach(::accept); return done(ordered, written) }
                    is AppDataApi.AppDataBatch.Conflict -> return@repeat
                    is AppDataApi.AppDataBatch.Failed -> {
                        val f = result.failure
                        if (f.kind == FailureKind.REFUSED && f.code == "mutation_id_reused") { mutation = newId(); return@repeat }
                        // A server that does not have the batch route answers like a missing table; one row at a time is still safe.
                        if (!(f.kind == FailureKind.UNAVAILABLE || f.kind == FailureKind.INVALID)) return failed(f, item.attempts + 1, "reorder pins")
                    }
                }
            }
            for (plan in plans) {
                when (val result = api.mutate(plan)) {
                    is AppDataMutation.Committed -> result.row?.let(::accept)
                    is AppDataMutation.Conflict -> return@repeat
                    is AppDataMutation.Failed -> return failed(result, item.attempts + 1, "reorder pins")
                }
            }
            return done(ordered, written)
        }
        return WriteOutcome.Conflict("Pin order changed on another device. Latest order kept; discard this move and move again.")
    }

    private fun done(ordered: List<PinRecord>, written: Map<String, PinRecord>): WriteOutcome.Done =
        WriteOutcome.Done(WriteAcknowledgement(pins = ordered.map { written[it.id] ?: it }))

    // MARK: Read position

    /**
     * Raises the viewed watermark of each resource to the version the person saw; never lowers it (the typed server used
     * GREATEST). Resources whose scope and channel this device does not know yet are skipped: the generic row needs
     * them, and the next inbox refresh teaches them.
     */
    suspend fun markViewed(item: WriteItem, api: AppDataApi): WriteOutcome {
        val resources = item.payloadObject.objects("resources") ?: emptyList()
        if (resources.isEmpty()) return WriteOutcome.Done(WriteAcknowledgement())
        val wanted = resources.take(500).mapNotNull { o ->
            val type = ViewStateRecord.ResourceType.from(o.string("resource_type")) ?: return@mapNotNull null
            val id = o.string("resource_id")?.lowercase() ?: return@mapNotNull null
            val version = flexibleLong(o["viewed_activity_version"]) ?: return@mapNotNull null
            if (!AppDataCodecs.canMarkViewed(type)) null else Triple(type, id, version)
        }.distinctBy { it.first to it.second }
        val existing = viewStateRows(api, wanted.map { it.first to it.second })
        val plans = ArrayList<Watermark>()
        for ((type, id, version) in wanted) {
            val row = existing[type to id]
            val viewed = row?.raw?.get("viewed_activity_version")?.let { (it as? JsonPrimitive)?.content?.toLongOrNull() } ?: -1L
            if (row != null && viewed >= version) continue
            if (row != null) {
                plans.add(Watermark(AppDataPlan(AppDataPlan.Op.UPDATE, AppDataFamily.RESOURCE_VIEW_STATE, row.id, row.rowVersionText,
                    JsonObject(linkedMapOf("viewed_activity_version" to JsonPrimitive(version.toString()))), newId()), type, id))
            } else {
                val known = store.reader.viewState(item.workspaceId, type, id)
                val scope = known?.scopeId
                val channel = known?.channelId
                if (scope == null || channel == null) continue
                plans.add(Watermark(AppDataPlan(AppDataPlan.Op.INSERT, AppDataFamily.RESOURCE_VIEW_STATE, AppDataCodecs.newViewStateKey(type, id), "0",
                    AppDataCodecs.viewStateData(type, id, scope, channel, version), newId()), type, id))
            }
        }
        val acknowledged = ArrayList<ViewStateRecord>()
        for (chunk in plans.chunked(AppDataApi.MAX_BATCH)) {
            when (val sent = sendWatermarks(api, chunk, item)) {
                is Sent.Out -> return sent.outcome
                is Sent.Rows -> for (row in sent.rows) {
                    val type = ViewStateRecord.ResourceType.from(row.raw.string("resource_type")) ?: continue
                    val known = store.reader.viewState(item.workspaceId, type, row.raw.string("resource_id")?.lowercase() ?: continue)
                    acknowledged.add(AppDataCodecs.viewStateFromRow(row, known?.activityVersion ?: 0, known?.attentionActivityVersion))
                }
            }
        }
        return WriteOutcome.Done(WriteAcknowledgement(viewStates = acknowledged))
    }

    private sealed class Sent {
        data class Rows(val rows: List<AppDataRow>) : Sent()
        data class Out(val outcome: WriteOutcome) : Sent()
    }

    private data class Watermark(val plan: AppDataPlan, val type: ViewStateRecord.ResourceType, val resource: String)

    /** Individual opens stay bounded; bulk Mark read keeps the existing paginated-read budget instead of N lookups. */
    private suspend fun viewStateRows(api: AppDataApi, targets: List<Pair<ViewStateRecord.ResourceType, String>>): Map<Pair<ViewStateRecord.ResourceType, String>, AppDataRow> {
        if (targets.size <= TARGETED_READ_LIMIT) return targets.mapNotNull { (type, id) -> viewStateRow(api, type, id)?.let { (type to id) to it } }.toMap()
        val wanted = targets.toSet()
        val found = api.queryAll(AppDataFamily.RESOURCE_VIEW_STATE).filterNot { it.tombstone }.mapNotNull { row ->
            val type = ViewStateRecord.ResourceType.from(row.raw.string("resource_type")) ?: return@mapNotNull null
            val id = row.raw.string("resource_id")?.lowercase() ?: return@mapNotNull null
            val key = type to id
            if (key !in wanted) null else key to row
        }
        if (found.map { it.first }.toSet().size != found.size) throw AppDataError.Malformed("view state natural key")
        return found.toMap()
    }

    /** The actor-scoped natural-key index finds imported rows too; row ids are not necessarily deterministic. */
    private suspend fun viewStateRow(api: AppDataApi, type: ViewStateRecord.ResourceType, resource: String): AppDataRow? {
        val page = api.query(AppDataFamily.RESOURCE_VIEW_STATE,
            listOf(AppDataApi.Filter.eq("resource_type", type.wire), AppDataApi.Filter.eq("resource_id", resource)), limit = 5)
        val rows = page.rows.filterNot { it.tombstone }
        if (page.hasMore || rows.size > 1 || rows.any { it.raw.string("resource_type") != type.wire || it.raw.string("resource_id")?.lowercase() != resource }) {
            throw AppDataError.Malformed("view state natural key")
        }
        return rows.singleOrNull()
    }

    /** One chunk, written atomically; a CAS conflict is re-planned against the rows the server holds now (never forced over them). */
    private suspend fun sendWatermarks(api: AppDataApi, chunk: List<Watermark>, item: WriteItem): Sent {
        var pending = chunk
        repeat(MAX_ATTEMPTS) {
            val plans = pending.map { it.plan }
            val result = if (plans.size == 1) {
                when (val single = api.mutate(plans.single())) {
                    is AppDataMutation.Committed -> AppDataApi.AppDataBatch.Committed(listOfNotNull(single.row), single.replayed, 0)
                    is AppDataMutation.Conflict -> AppDataApi.AppDataBatch.Conflict(single.currentRowVersion, 0, single.current)
                    is AppDataMutation.Failed -> AppDataApi.AppDataBatch.Failed(single)
                }
            } else api.batch(newId(), plans)
            when (result) {
                is AppDataApi.AppDataBatch.Committed -> return Sent.Rows(result.rows)
                is AppDataApi.AppDataBatch.Failed -> return Sent.Out(failed(result.failure, item.attempts + 1, "mark this read"))
                is AppDataApi.AppDataBatch.Conflict -> {
                    // Another device moved a watermark: take its version where it is already far enough, else go on top of it.
                    val fresh = viewStateRows(api, pending.map { it.type to it.resource })
                    pending = pending.mapNotNull { watermark ->
                        val plan = watermark.plan
                        val row = fresh[watermark.type to watermark.resource]
                        val wanted = (plan.data["viewed_activity_version"] as? JsonPrimitive)?.content?.toLongOrNull() ?: return@mapNotNull watermark
                        val have = (row?.raw?.get("viewed_activity_version") as? JsonPrimitive)?.content?.toLongOrNull()
                        when {
                            row != null && have != null && have >= wanted -> null
                            row != null -> watermark.copy(plan = plan.copy(op = AppDataPlan.Op.UPDATE, key = row.id, expectedRowVersion = row.rowVersionText,
                                data = JsonObject(linkedMapOf("viewed_activity_version" to JsonPrimitive(wanted.toString()))), mutationId = newId()))
                            else -> watermark
                        }
                    }
                    if (pending.isEmpty()) return Sent.Rows(emptyList())
                }
            }
        }
        return Sent.Out(WriteOutcome.Conflict("Your read position changed on another device; it will be refreshed."))
    }

    // MARK: Outcomes

    private fun permanent(message: String) = WriteOutcome.Permanent(null, null, message)

    companion object {
        const val MAX_ATTEMPTS = 3
        private const val TARGETED_READ_LIMIT = 5

        /** One mapping from a generic refusal to what the queue does with the row (retry, fail with a reason, or ask the person). */
        fun failed(f: AppDataMutation.Failed, attempts: Int, what: String): WriteOutcome = when (f.kind) {
            FailureKind.DENIED ->
                if (f.status == 401 && attempts < 3) WriteOutcome.Retryable(f.status, f.code, "Tower did not accept the signature; retrying with a fresh one.")
                else if (f.status == 401) WriteOutcome.Permanent(f.status, f.code, "Tower did not accept this identity's signature.")
                else WriteOutcome.Permanent(f.status, f.code, "You do not have permission to $what.")
            FailureKind.UNAVAILABLE -> WriteOutcome.Permanent(f.status, f.code, "This workspace can't $what right now; it may have changed or you may have lost access.")
            FailureKind.PAYMENT_REQUIRED -> WriteOutcome.Permanent(f.status, f.code, "This workspace's hosting is blocked from saving changes, so you can't $what yet. Reading still works.")
            FailureKind.TOO_LARGE -> WriteOutcome.Permanent(f.status, f.code, "This change is too large to $what.")
            FailureKind.RATE_LIMITED, FailureKind.TRANSIENT -> WriteOutcome.Retryable(f.status, f.code, "Tower is unavailable (HTTP ${f.status}); will retry.")
            FailureKind.CONSTRAINT, FailureKind.REFUSED, FailureKind.INVALID ->
                WriteOutcome.Permanent(f.status, f.code, "Tower rejected this (HTTP ${f.status}${f.code?.let { ", $it" } ?: ""}).")
        }

        /** A thrown App Data failure, mapped like the typed ones: refusals by kind, unreadable or over-long answers as retryable. */
        fun failedFor(error: Throwable, attempts: Int): WriteOutcome = when (error) {
            is AppDataError.Http -> failed(error.failure, attempts, "make this change")
            is AppDataFormatError -> WriteOutcome.Permanent(null, error.code, "This change can't be saved in this workspace (${error.code}).")
            is AppDataError.Malformed -> WriteOutcome.Retryable(null, null, "Tower's ${error.what} reply could not be read; will check again.")
            is AppDataError.Unresolved -> WriteOutcome.Retryable(null, null, "Waiting for Tower to confirm this workspace's App Data; will check again.")
            is AppDataError.TooManyPages, is AppDataError.SnapshotTooLarge -> WriteOutcome.Retryable(null, null, "Tower's reply was too long to read in one pass; will check again.")
            else -> WriteOutcome.Retryable(null, null, studio.otherstuff.ambulando.core.chat.OutboxSender.networkMessage(error))
        }
    }
}
