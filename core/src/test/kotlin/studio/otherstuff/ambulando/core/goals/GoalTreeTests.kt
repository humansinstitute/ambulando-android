package studio.otherstuff.ambulando.core.goals

import org.junit.Assert.*
import kotlinx.serialization.json.*
import org.junit.Test
import java.util.UUID

class GoalTreeTests {
    private val root = UUID.randomUUID().toString()
    private val sets = UUID.randomUUID().toString()
    private val rigs = UUID.randomUUID().toString()
    private val launch = UUID.randomUUID().toString()
    private val done = GoalTree(phase = GoalPhase.DONE)
    private val path = done.copy(before = setOf(root), parents = setOf(launch))
    private val join = GoalTree(before = setOf(sets, rigs), x = -18.5f, y = 310f, deliverable = true)
    private val nodes = mapOf(root to done, sets to path, rigs to path, launch to join)

    @Test fun choicesExcludeCyclesDuplicatesSelfAndIncompletePredecessorsInBothDirections() {
        val graph = GoalGraph(nodes + ("waiting" to GoalTree()) + ("finished" to done))
        assertEquals(setOf(rigs, "finished"), graph.eligibleEndpoints(sets, parent = false, choosingSource = true))
        assertEquals(setOf("waiting"), graph.eligibleEndpoints(launch, parent = false, choosingSource = false))
        assertFalse(sets in graph.eligibleEndpoints(launch, parent = true, choosingSource = true))
        assertFalse(launch in graph.eligibleEndpoints(sets, parent = true, choosingSource = false))
        assertTrue("waiting" in graph.eligibleEndpoints(sets, parent = true, choosingSource = true))
    }

    @Test fun launchVideosNeedsBothParallelPathsAfterReload() {
        val saved = join.write(plannedGoal("Launch Videos", deadline = "2027-02-01"))
        val loaded = Goal.parse(saved.encode().toByteArray())
        assertEquals(join, loaded.tree)
        assertEquals("", loaded.displayDescription)
        assertEquals("2027-02-01", loaded.targetDate)
        val completed = GoalEdit.SetStatus(GoalStatus.ACTIVE, GoalStatus.COMPLETED).apply(loaded)
        assertEquals(GoalPhase.DONE, completed.tree?.phase)
        assertEquals(join, GoalEdit.SetStatus(GoalStatus.COMPLETED, GoalStatus.ACTIVE).apply(completed).tree)
        assertEquals(mapOf(root to 0, sets to 1, rigs to 1, launch to 2), GoalGraph(nodes).levels())
        GoalGraph(nodes).validate()
        assertTrue(GoalGraph(nodes).ready(launch))
        assertFalse(GoalGraph(nodes - sets).ready(launch))
        assertFalse(GoalGraph(nodes + (rigs to path.copy(phase = GoalPhase.BLOCK, blocker = "Rig"))).ready(launch))
    }

    @Test fun guardBothPathsOnceAndRejectHierarchyAndDependencyCycles() {
        val graph = GoalGraph(nodes)
        assertEquals(nodes.keys, graph.guards("new", GoalTree(before = setOf(launch))))
        assertThrows(GoalError.Invalid::class.java) { graph.checkChange(root, done.copy(before = setOf(launch))) }
        assertThrows(GoalError.Invalid::class.java) { graph.checkChange(launch, join.copy(parents = setOf(sets))) }
        assertThrows(GoalError.Invalid::class.java) { graph.checkChange(launch, join.copy(before = setOf("hidden"))) }
        assertThrows(GoalError.Invalid::class.java) { GoalGraph(nodes - root).guards("new", GoalTree(before = setOf(sets))) }
    }

    @Test fun concurrentDescriptionSurvivesNameOnlyRenameAndConflictingChangesFail() {
        val base = plannedGoal("Sets")
        val rename = GoalEdit.Details(base, "Sets and Assets", "", null, null)
        assertEquals("Sets and Assets", rename.apply(base).description)
        val manual = base.copy(description = "Build sets")
        assertEquals("Build sets", rename.apply(manual).displayDescription)
        assertThrows(GoalError.Conflict::class.java) { rename.apply(plannedGoal("Other")) }
    }
    @Test fun launchFiveNodesReopenCascadesAndPromotionGuardsTransitivePredecessors() {
        val approach = UUID.randomUUID().toString()
        // Marketing Video Approach → Sets and Assets → Storyboards, in parallel with Rigs.
        val storyboards = UUID.randomUUID().toString()
        val finish = join.copy(before = setOf(storyboards, rigs))
        val graph = GoalGraph(mapOf(
            approach to done.copy(parents = setOf(launch)),
            sets to path.copy(before = setOf(approach)),
            storyboards to path.copy(before = setOf(sets)),
            rigs to path.copy(before = setOf(approach)),
            launch to finish.copy(phase = GoalPhase.DONE)
        ))
        assertEquals(3, graph.levels()[launch])
        assertEquals(5, graph.component(launch).size)
        val reopened = graph.transition(approach, GoalTree())
        assertEquals(5, reopened.size)
        assertTrue(reopened.values.all { it.phase == GoalPhase.WAIT })
        val blocked = GoalGraph(graph.nodes + (rigs to graph.nodes.getValue(rigs).copy(phase = GoalPhase.BLOCK)) + (launch to finish))
        assertThrows(GoalError.Invalid::class.java) { blocked.transition(launch, finish.copy(phase = GoalPhase.DONE)) }
        assertEquals(GoalPhase.WORK, blocked.transition(launch, finish.copy(phase = GoalPhase.WORK))[launch]?.phase)
        val ready = GoalGraph(graph.nodes + (launch to finish))
        assertEquals(graph.nodes.keys, ready.transition(launch, finish.copy(phase = GoalPhase.DONE)).keys)
        assertFalse(GoalGraph(graph.nodes + (rigs to graph.nodes.getValue(rigs).copy(phase = GoalPhase.BLOCK)) +
            ("downstream" to GoalTree(before = setOf(launch)))).ready("downstream"))
    }

    @Test fun threeUnderwayStagesSurviveMovesAndReopenWithoutCertifyingCompletion() {
        val first = GoalTree(phase = GoalPhase.WORK)
        val second = first.copy(before = setOf(root))
        val last = first.copy(before = setOf(sets))
        val graph = GoalGraph(mapOf(root to first, sets to second, launch to last))
        val moved = GoalGraph(graph.nodes + graph.transition(sets, second.copy(x = 40f, y = -8f)))
        assertTrue(moved.nodes.values.all { it.phase == GoalPhase.WORK })
        assertFalse(moved.ready(launch))
        assertThrows(GoalError.Invalid::class.java) { moved.transition(launch, last.copy(phase = GoalPhase.DONE)) }
        val reset = GoalGraph(moved.nodes + moved.transition(root, GoalTree()))
        assertEquals(GoalPhase.WORK, reset.nodes[sets]?.phase)
        assertEquals(GoalPhase.WORK, reset.nodes[launch]?.phase)
        assertThrows(GoalError.Invalid::class.java) { reset.transition(root, first.copy(before = setOf(launch))) }
    }

    @Test fun remoteRenameDuringDialogSurvivesLocalDeadline() {
        val opening = plannedGoal("Storyboards")
        val edit = GoalEdit.Details(opening, opening.name, "", null, "2027-01-04")
        val saved = edit.apply(plannedGoal("New storyboards"))
        assertEquals("New storyboards", saved.name)
        assertEquals("2027-01-04", saved.targetDate)
    }
    @Test fun invalidCoordinatesFallBackToLayoutBeforeRendering() {
        fun read(raw: String): GoalTree {
            val data = Json.parseToJsonElement("""{"x":$raw,"y":-1e40}""")
            return requireNotNull(plannedGoal("Rigs").copy(extra = JsonObject(mapOf(TREE_KEY to data))).tree)
        }
        for (value in listOf("\"NaN\"", "\"Infinity\"", "null", "1e999", "{}", "true")) {
            assertNull(read(value).x)
        }
        assertEquals(100000f, read("1e40").x)
        assertEquals(-100000f, read("0").y)
        assertThrows(IllegalArgumentException::class.java) { GoalTree(x = Float.NaN).write(plannedGoal("Rigs")) }
    }
}
