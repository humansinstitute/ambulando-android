package studio.otherstuff.ambulando.core.routines

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import studio.otherstuff.ambulando.core.transport.isUUID
import studio.otherstuff.ambulando.core.transport.string

/**
 * The latest `/execution` ledger event for one Routine, as returned by the `inspect` action. Assignment, claim,
 * renew and completion events all carry the decision and version they run, so the head shows which approved
 * version the Routine Mac currently holds.
 */
data class RoutineAssignmentHead(
    val eventId: String,
    val action: String,
    val decisionId: String?,
    val versionId: String?,
    val bindingId: String?,
    val raw: JsonObject,
) {
    val isCancelled: Boolean get() = action == "cancel"

    companion object {
        /** Null for an empty head; throws for a head that does not belong to [channelId]/[routineId]. */
        fun parse(head: JsonElement?, channelId: String, routineId: String): RoutineAssignmentHead? {
            if (head == null || head is JsonNull) return null
            val obj = head as? JsonObject ?: throw RoutineClientException("invalid_head")
            val id = obj.string("id")?.takeIf { isUUID(it) } ?: throw RoutineClientException("invalid_head")
            val intent = obj["intent"] as? JsonObject ?: throw RoutineClientException("invalid_head")
            val action = intent.string("action") ?: throw RoutineClientException("invalid_head")
            if (intent.string("channel_id")?.let { it != channelId } == true ||
                intent.string("subject_id")?.let { it != routineId } == true
            ) throw RoutineClientException("invalid_head")
            return RoutineAssignmentHead(id, action, intent.string("decision_id"), intent.string("version_id"), intent.string("binding_id"), obj)
        }
    }
}

/**
 * Whether a Routine will actually run on schedule. Each step is owned by a different person or device:
 * a separate human reviewer approves the version, a channel custodian assigns it to the enrolled Routine Mac, and
 * someone on that Mac turns its schedule on (the Agent Host keeps that consent locally per approved version, so
 * NStack cannot report it). Android sees the schedule as armed only from evidence: a scheduled run of the assigned
 * version in the ledger. Active/Paused ([RoutineRecord.isEnabled]) is separate and only pauses or resumes runs.
 */
data class RoutineReadiness(
    val stage: Stage,
    val active: Boolean,
    val scheduled: Boolean,
    val approved: RoutineProposal?,
    val assignedVersionNo: Int?,
    val deviceName: String?,
    /** `recorded_at` of the latest scheduled run of the assigned version, when [stage] is [Stage.ARMED]. */
    val lastScheduledRunAt: String?,
) {
    enum class Stage {
        AWAITING_APPROVAL,
        AWAITING_ASSIGNMENT,
        /** The approved version is newer than the one the Mac holds. */
        OLDER_VERSION_ASSIGNED,
        ASSIGNMENT_UNKNOWN,
        /** Assigned with a schedule, but no scheduled run of this version has been recorded yet. */
        AWAITING_MAC_SCHEDULE,
        ARMED,
        /** Assigned without a schedule: runs only when started on the Routine Mac or by an approved trigger. */
        ON_DEMAND,
    }

    val isArmed: Boolean get() = stage == Stage.ARMED

    companion object {
        fun of(library: RoutineLibrary, routine: RoutineRecord): RoutineReadiness {
            val versions = library.versionsByRoutine[routine.id].orEmpty()
            val approved = versions.mapNotNull { library.proposals[it.id] }.firstOrNull { it.decisionId != null }
            val draft = approved?.draft ?: library.editableDraft(routine.id)
            val scheduled = draft?.schedule != null
            val deviceId = approved?.draft?.deviceId ?: routine.assignedDeviceId
            val deviceName = library.devices.firstOrNull { it.id == deviceId }?.name
            fun result(stage: Stage, assignedNo: Int? = null, last: String? = null) =
                RoutineReadiness(stage, routine.isEnabled, scheduled, approved, assignedNo, deviceName, last)
            if (approved == null) return result(Stage.AWAITING_APPROVAL)
            if (!library.assignmentHeads.containsKey(routine.id)) return result(Stage.ASSIGNMENT_UNKNOWN)
            val head = library.assignmentHeads[routine.id]
            if (head == null || head.isCancelled || head.decisionId == null) return result(Stage.AWAITING_ASSIGNMENT)
            if (head.decisionId != approved.decisionId) {
                val heldNo = library.proposals.values.firstOrNull { it.decisionId == head.decisionId }?.versionNo
                return result(Stage.OLDER_VERSION_ASSIGNED, heldNo)
            }
            if (!scheduled) return result(Stage.ON_DEMAND, approved.versionNo)
            val lastScheduled = library.ledgerHistory[routine.channelId]?.items.orEmpty()
                .filter { it.routineId == routine.id && it.versionId == approved.versionId && it.triggerKind == "schedule" }
                .maxOfOrNull { it.recordedAt }
            return if (lastScheduled != null) result(Stage.ARMED, approved.versionNo, lastScheduled)
            else result(Stage.AWAITING_MAC_SCHEDULE, approved.versionNo)
        }
    }
}
