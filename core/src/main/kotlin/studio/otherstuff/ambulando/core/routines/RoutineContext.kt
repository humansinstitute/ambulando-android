package studio.otherstuff.ambulando.core.routines

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.transport.MessageRecord
import studio.otherstuff.ambulando.core.transport.isUUID
import studio.otherstuff.ambulando.core.transport.string

data class RoutineLink(val scope: String, val channel: String, val routine: String, val version: String, val run: String) {
    fun matches(record: RoutineRunRecord) = record.routineId == routine && record.channelId == channel &&
        record.versionId == version && (record.occurrenceId ?: record.id) == run
}

fun MessageRecord.routineLink(scope: String?): RoutineLink? {
    if (deleted || accessRemoved || scope == null) return null
    val link = (raw["metadata"] as? JsonObject)?.get("routine_run") as? JsonObject ?: return null
    val ids = listOf("workspace_id", "scope_id", "channel_id", "routine_id", "version_id", "run_id")
        .map { key -> link.string(key)?.takeIf { isUUID(it) } ?: return null }
    if (ids[0] != workspaceId || ids[1] != scope || ids[2] != channelId) return null
    return RoutineLink(scope, channelId, ids[3], ids[4], ids[5])
}

fun RoutineDraft.terminals() = steps.filter { step -> steps.none { step.key in it.dependencies } }

fun RoutineDraft.pinContext(scope: String): RoutineDraft {
    require(isUUID(scope) && isUUID(channelId))
    val leaves = terminals()
    val output = leaves.singleOrNull()?.key ?: leaves.singleOrNull {
        JsonPrimitive(it.key) == manualTriggerConfig["output_step_id"]
    }?.key ?: throw RoutineCodecException("output_required", "Choose a final output step.")
    return copy(manualTriggerConfig = manualTriggerConfig + mapOf(
        "scope_id" to JsonPrimitive(scope), "channel_id" to JsonPrimitive(channelId),
        "output_step_id" to JsonPrimitive(output),
        "post_to_chat" to (manualTriggerConfig["post_to_chat"] ?: JsonPrimitive(true)),
    ))
}
