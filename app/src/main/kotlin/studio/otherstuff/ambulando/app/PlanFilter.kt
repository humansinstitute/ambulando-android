package studio.otherstuff.ambulando.app

import kotlinx.serialization.json.JsonObject
import studio.otherstuff.ambulando.core.goals.*

internal enum class PlanFilter(val label: String) {
    ALL("All"), OUTPUT("Deliverables only"), READY("Ready to build"), DONE("Completed"), BLOCK("Blocked");

    fun applyTo(docs: List<GoalDocument>, graph: GoalGraph): List<GoalDocument> {
        if (this == ALL) return docs
        val upstream = graph.nodes.values.flatMapTo(hashSetOf()) { it.before }
        return docs.filter { doc ->
            val node = graph.nodes[doc.id]
            val imported = (doc.goal.extra[TREE_KEY] as? JsonObject)?.containsKey("whiteboard_source_id") == true
            doc.goal.status != GoalStatus.ARCHIVED && when (this) {
                OUTPUT -> node != null && node.parents.isEmpty() && (node.deliverable ||
                    (!imported && doc.id !in upstream))
                READY -> doc.goal.status == GoalStatus.ACTIVE && graph.ready(doc.id)
                DONE -> doc.goal.status == GoalStatus.COMPLETED
                BLOCK -> node?.phase == GoalPhase.BLOCK
                ALL -> true
            }
        }
    }
}
