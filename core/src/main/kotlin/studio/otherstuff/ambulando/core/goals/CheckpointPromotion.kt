package studio.otherstuff.ambulando.core.goals

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.json.*

internal const val CHECKPOINT_TARGETS = "checkpoint_goal_ids"

// UUIDv5, DNS namespace. Checkpoint identifiers are case sensitive and local to the source goal.
internal fun checkpointTarget(workspace: String, channel: String, source: String, checkpoint: String): String {
    val dns = UUID.fromString("6ba7b810-9dad-11d1-80b4-00c04fd430c8")
    val digest = MessageDigest.getInstance("SHA-1")
    digest.update(ByteBuffer.allocate(16).putLong(dns.mostSignificantBits).putLong(dns.leastSignificantBits).array())
    val name = "ambulando:checkpoint:v1:${workspace.lowercase()}:${channel.lowercase()}:${source.lowercase()}:$checkpoint"
    val bytes = ByteBuffer.wrap(digest.digest(name.toByteArray()))
    return UUID((bytes.long and -0xf001L) or 0x5000L, (bytes.long and 0x3fffffffffffffffL) or Long.MIN_VALUE).toString()
}

internal data class Promotion(val source: Goal, val target: Goal)

internal fun Goal.promote(sourceId: String, checkpointId: String, targetId: String, existing: Goal? = null): Promotion {
    val node = tree ?: throw GoalError.Unsupported
    val cp = activeCheckpoints.singleOrNull { it.id == checkpointId }
        ?: throw GoalError.Conflict("This checkpoint changed. Refresh the goal.")
    if (status == GoalStatus.ARCHIVED || existing?.status == GoalStatus.ARCHIVED)
        throw GoalError.Invalid("Restore archived goals before linking them.")
    val completed = existing?.let { it.status == GoalStatus.COMPLETED } ?: cp.reached
    if (!completed && node.phase == GoalPhase.DONE)
        throw GoalError.Invalid("Return the goal to Waiting before adding an unfinished predecessor.")
    val data = extra[TREE_KEY]?.jsonObject ?: JsonObject(emptyMap())
    val links = data[CHECKPOINT_TARGETS]?.jsonObject ?: JsonObject(emptyMap())
    if (checkpointId in links || targetId == sourceId || (existing == null && targetId in node.before) || targetId in node.parents)
        throw GoalError.Conflict("Check the existing goal links before promoting.")
    val mapped = JsonObject(data + (CHECKPOINT_TARGETS to JsonObject(links + (checkpointId to JsonPrimitive(targetId)))))
    val source = node.copy(before = node.before + targetId).write(copy(extra = JsonObject(extra + (TREE_KEY to mapped))))
    val target = if (existing != null) {
        val original = existing.tree ?: throw GoalError.Unsupported
        original.copy(parents = original.parents + sourceId).write(existing)
    } else GoalTree(parents = setOf(sourceId), phase = if (cp.reached) GoalPhase.DONE else GoalPhase.WAIT)
        .write(plannedGoal(cp.title, cp.description.orEmpty(), deadline = cp.date))
    return Promotion(source, target)
}
