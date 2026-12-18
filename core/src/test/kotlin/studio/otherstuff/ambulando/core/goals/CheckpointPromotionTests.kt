package studio.otherstuff.ambulando.core.goals

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CheckpointPromotionTests {
    private val id = "11111111-1111-4111-8111-111111111111"
    private val other = "22222222-2222-4222-8222-222222222222"
    private val target = checkpointTarget(id, id, id, "AbC")
    private val checkpoint = GoalCheckpoint("AbC", "Review", "2027-02-14", "Keep notes", true,
        buildJsonObject { put("extension", 11) })
    private val goal = plannedGoal("Ship").copy(checkpoints = listOf(checkpoint, GoalCheckpoint("other", "Review")))

    @Test fun stableIdentityScopedToSourceAndCaseSensitiveCheckpoint() {
        assertEquals("d6617d7d-25d7-5a83-8554-55a5db9763d9", target)
        assertNotEquals(target, checkpointTarget(id, id, id, "abc"))
        assertNotEquals(target, checkpointTarget(id, other, id, "AbC"))
        assertNotEquals(target, checkpointTarget(other, id, id, "AbC"))
        assertNotEquals(target, checkpointTarget(id, id, other, "AbC"))
    }

    @Test fun preserveOriginalAfterReloadAndSuppressStaleChecklistEdits() {
        val (source, child) = goal.promote(id, "AbC", target)
        val saved = Goal.parse(source.encode().toByteArray())
        assertEquals(goal.checkpoints, saved.checkpoints)
        assertEquals(mapOf("AbC" to target), saved.checkpointTargets)
        assertEquals("other", saved.nextCheckpointId)
        assertEquals(0, saved.reachedCount)
        assertEquals(1, saved.activeCheckpoints.size)
        assertEquals(setOf(target), saved.tree!!.before)
        assertEquals(setOf(id), child.tree!!.parents)
        assertTrue(child.tree!!.before.isEmpty())
        assertEquals(GoalStatus.COMPLETED, child.status)
        assertEquals(checkpoint.description, child.displayDescription)
        assertEquals(checkpoint.date, child.targetDate)
        assertThrows(GoalError.Conflict::class.java) { saved.promote(id, "AbC", target) }
        assertThrows(GoalError.Conflict::class.java) { GoalEdit.RemoveCheckpoint("AbC").apply(saved) }
        assertThrows(GoalError.Conflict::class.java) { GoalEdit.SetReached("AbC", true, false).apply(saved) }
        assertThrows(GoalError.Invalid::class.java) { GoalTree(phase = GoalPhase.DONE).write(goal).promote(id, "other", target) }
    }

    @Test fun sameChildSupportsTwoParentsAndTwoDependantsIndependently() {
        val (source, child) = goal.promote(id, "AbC", target)
        val graph = GoalGraph(mapOf(id to source.tree!!, target to child.tree!!, other to GoalTree()))
        val shared = child.tree!!.copy(parents = setOf(id, other))
        val grouped = GoalGraph(graph.nodes + graph.transition(target, shared))
        assertTrue(grouped.predecessors(other).isEmpty())
        val reused = GoalGraph(grouped.nodes + grouped.transition(other, GoalTree(before = setOf(target))))
        assertEquals(3, reused.nodes.size)
        assertTrue(reused.ready(id) && reused.ready(other))
        val reopened = GoalGraph(reused.nodes + reused.transition(target, shared.copy(phase = GoalPhase.WAIT)))
        assertFalse(reopened.ready(id) || reopened.ready(other))
    }
}
