package studio.otherstuff.ambulando.core.sync

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*

/** Existing durable queue owns retries. Persist request bytes/id before the first network send. */
internal class GenericInboxWrites(private val store: LocalStore, private val installation: InboxInstallation = InboxInstallation()) {
    suspend fun send(item: WriteItem, client: TowerClient): WriteOutcome {
        val transport = InboxTransport(client, item.workspaceId, item.appNpub, installation)
        val sendFence = FileInboxSources.fence(store, item.workspaceId)
        val frozenProfile = item.payloadObject.entries.firstNotNullOfOrNull { (key, value) ->
            if (key.startsWith("generic_inbox_attempt_")) (value as? JsonObject)?.string("profile") else null
        }
        transport.verify(frozenProfile)
        val payload = item.payloadObject
        val commands = if (item.kind == WriteKind.INBOX_STATE) listOf(payload) else payload.objects("resources") ?: emptyList()
        val acknowledgements = ArrayList<ViewStateRecord>()
        for ((index, p) in commands.withIndex()) {
            val type = ViewStateRecord.ResourceType.from(p.string("resource_type")) ?: return permanent("Missing resource type.")
            val id = p.string("resource_id") ?: return permanent("Missing resource.")
            var known = store.reader.viewState(item.workspaceId, type, id) ?: return permanent("The source is no longer available.")
            if (type == ViewStateRecord.ResourceType.FILE) {
                val activity = if (item.kind == WriteKind.VIEW_MARK) p["viewed_activity_version"] else p["activity_version"]
                if (!FileInboxSources.permitsQueued(p.obj("file_observation"), item.workspaceId, item.appNpub, id,
                        activity?.let { InboxCommands.counter(it) } ?: "", installation))
                    return WriteOutcome.Retryable(null, "file_source_held", "File controls are waiting for exact activity recovery.")
                val file = store.reader.file(item.workspaceId, id)
                if (file == null || file.accessRemoved || file.archived || store.reader.isChannelAccessRemoved(item.workspaceId, file.channelId)) return WriteOutcome.Retryable(null, "file_source_held", "File access must be revalidated.")
                known = known.copy(scopeId = file.scopeId, channelId = file.channelId)
            }
            val slot = "generic_inbox_attempt_$index"
            val durable = store.reader.writeItem(item.id)?.payloadObject ?: payload
            var saved = durable[slot] as? JsonObject
            // Saved attempts retain their original selected profile across restart and uncertain replies.
            if (saved != null) transport.verify(saved.string("profile") ?: InboxProtocol.PROFILE)
            if (type == ViewStateRecord.ResourceType.FILE) {
                val file = store.reader.file(item.workspaceId, id)!!
                if (if (saved == null) !FileInboxSources.observedStillFresh(store, item.workspaceId, file, p.obj("file_observation"))
                    else FileInboxSources.fresh(store, item.workspaceId, file) == null)
                    return WriteOutcome.Retryable(null, "file_source_held", "File activity must be recaptured before sending this action.")
            }
            var command = saved?.obj("command") ?: buildJsonObject {
                put("resourceType", type.wire); put("resourceId", id)
                put("scopeId", known.scopeId ?: return permanent("Missing source scope."))
                put("channelId", known.channelId ?: return permanent("Missing source channel."))
                val activity = if (item.kind == WriteKind.VIEW_MARK) p["viewed_activity_version"] else p["activity_version"] ?: p["dismissed_activity_version"]?.takeUnless { it == JsonNull }
                if (activity == null) return permanent("This older queued action has no observed activity; refresh the card and try again.")
                put("activityVersion", JsonPrimitive(InboxCommands.counter(activity)))
                val observed = p["expected_inbox_version"] ?: return permanent("This older queued action has no observed inbox token; refresh and try again.")
                put("observedInboxVersion", JsonPrimitive(InboxCommands.counter(observed)))
                put("intent", if (item.kind == WriteKind.VIEW_MARK) "view" else if (p.bool("unread") == true) "unread" else if (p["dismissed_activity_version"] == JsonNull) "restore" else "dismiss")
                put("mutationId", newRequestId())
            }
            suspend fun sourceReady(requireOriginal: Boolean): Boolean {
                if (type != ViewStateRecord.ResourceType.FILE) return true
                val file = store.reader.file(item.workspaceId, id) ?: return false
                if (file.accessRemoved || file.archived || store.reader.isChannelAccessRemoved(item.workspaceId, file.channelId)) return false
                if (sendFence != FileInboxSources.fence(store, item.workspaceId)) return false
                return if (requireOriginal) FileInboxSources.observedStillFresh(store, item.workspaceId, file, p.obj("file_observation"))
                    else FileInboxSources.fresh(store, item.workspaceId, file) != null
            }
            var canonical: JsonObject? = null
            var done = false
            for (attempt in 0 until 3) {
                val planning = saved == null
                if (saved == null) {
                    if (type == ViewStateRecord.ResourceType.FILE) {
                        val file = store.reader.file(item.workspaceId, id)
                        if (file == null || !FileInboxSources.observedStillFresh(store, item.workspaceId, file, p.obj("file_observation")))
                            return WriteOutcome.Retryable(null, "file_source_held", "File activity must be recaptured before planning or rebasing.")
                    }
                    canonical = transport.natural(type.wire, id)
                    if (!sourceReady(requireOriginal = true)) return WriteOutcome.Retryable(null, "file_source_held", "Source changed during canonical read; preserving the observed action.")
                    val prepared = InboxProtocol.prepare(item.workspaceId, item.appNpub, command, canonical, profile = transport.profile)
                    when (prepared.plan.string("op")) {
                        "conflict" -> {
                            canonical?.let { row ->
                                store.writer.revertInboxLocally(item.workspaceId, type, id)
                                store.writer.upsertViewStates(item.workspaceId, listOf(AppDataCodecs.viewStateFromRow(AppDataRow(row), known.activityVersion, known.attentionActivityVersion).copy(scopeId = known.scopeId, channelId = known.channelId)), authoritative = true)
                            }
                            return WriteOutcome.Conflict("This card changed on another device; refresh before trying again.")
                        }
                        "noop" -> { done = true; break }
                    }
                    val request = prepared.request!!
                    saved = buildJsonObject {
                        put("command", command); put("method", request.method); put("path", request.path); put("body", request.body!!); put("profile", request.profile)
                    }
                    store.writer.updateWritePayload(item.id, mapOf(slot to saved))
                }
                val exact = saved
                // Last boundary after capabilities, canonical query and durable SQLite writes. Hints/expiry anywhere
                // in those awaits hold the frozen bytes instead of sending a plan from a stale source generation.
                if (!sourceReady(requireOriginal = planning)) return WriteOutcome.Retryable(null, "file_source_held", "Source freshness changed before send; exact request retained.")
                val response = transport.exchange(exact.string("method")!!, exact.string("path")!!, exact.string("body")!!, profile = exact.string("profile") ?: InboxProtocol.PROFILE)
                val body = parseJsonObjectOrNull(response.body)
                if (response.status == 200 && body?.string("status") == "committed") {
                    // Receipt replay may omit the row; canonical reread is safe only AFTER confirmed success.
                    canonical = body.obj("row") ?: transport.natural(type.wire, id)
                    done = true
                    break
                }
                if (response.status == 409 && body?.bool("conflict") == true || response.status == 422 && body?.string("code") == "constraint_violation" && exact.string("method") == "POST") {
                    // Exact attempt is explicitly rejected. Rebase may change the row CAS, never the observed domain token.
                    command = JsonObject(command + ("mutationId" to JsonPrimitive(newRequestId())))
                    saved = null
                    store.writer.updateWritePayload(item.id, mapOf(slot to JsonNull))
                    continue
                }
                // Uncertain responses retain exact serialized bytes and id for the next queue attempt.
                return if (response.status in 200..299 || response.status in setOf(404, 429) || response.status >= 500 || response.status == 409 && (body == null || body.string("code") == "unsupported_read_profile")) WriteOutcome.Retryable(response.status, body?.string("code"), "Inbox state could not be confirmed; retrying the same request.")
                    else WriteOutcome.Permanent(response.status, body?.string("code"), "This inbox change was refused.")
            }
            if (!done) return WriteOutcome.Retryable(409, "row_version_conflict", "Read position changed concurrently; retrying.")
            canonical?.let { row -> acknowledgements.add(AppDataCodecs.viewStateFromRow(AppDataRow(row), known.activityVersion, known.attentionActivityVersion).copy(scopeId = known.scopeId, channelId = known.channelId)) }
        }
        return WriteOutcome.Done(WriteAcknowledgement(viewStates = acknowledgements, viewStatesAuthoritative = true))
    }
    private fun permanent(message: String) = WriteOutcome.Permanent(null, "missing_observed_command", message)
}
