package studio.otherstuff.ambulando.core.goals

/** Both endpoints retain the exact revisions the user saw, including an unchanged source. */
data class GoalRelation(val source: GoalDocument, val target: GoalDocument, val parent: Boolean) {
    fun inputs(node: GoalTree) = if (parent) node.parents else node.before

    internal fun replace(docs: Map<String, GoalDocument>, next: GoalRelation?): Map<String, Goal> {
        val endpoints = listOfNotNull(source, target, next?.source, next?.target)
        for (doc in endpoints) {
            val current = docs[doc.id]
            if (current == null || current.versionId != doc.versionId ||
                current.file.channelId != doc.file.channelId || current.file.workspaceId != doc.file.workspaceId ||
                current.goal.status == GoalStatus.ARCHIVED)
                throw GoalError.Conflict("An endpoint changed or is unavailable. Reopen the link.")
        }
        val graph = GoalGraph.from(docs.values.toList())
        val nodes = graph.nodes.toMutableMap()
        val guards = endpoints.mapTo(mutableSetOf()) { it.id }
        fun setInputs(id: String, ids: Set<String>) {
            val node = nodes.getValue(id)
            nodes[id] = if (parent) node.copy(parents = ids) else node.copy(before = ids)
        }
        val old = inputs(nodes.getValue(target.id))
        if (source.id !in old) throw GoalError.Conflict("This link no longer exists.")
        setInputs(target.id, old - source.id)
        if (next != null) {
            val from = next.source.id
            val to = next.target.id
            if (parent != next.parent || from == to || from in inputs(graph.nodes.getValue(to)))
                throw GoalError.Invalid("Choose a different goal without an existing link.")
            val removed = GoalGraph(nodes.toMap())
            setInputs(to, inputs(nodes.getValue(to)) + from)
            val updated = GoalGraph(nodes)
            updated.validate()
            guards += removed.guards(to, nodes.getValue(to))
            if (!parent && nodes.getValue(to).phase == GoalPhase.DONE && !updated.canStart(to))
                throw GoalError.Invalid("Reopen the completed goal before adding an unfinished predecessor.")
        }
        return guards.associateWith { id ->
            val goal = docs.getValue(id).goal
            if (nodes[id] == graph.nodes[id]) goal else nodes.getValue(id).write(goal)
        }
    }
}

internal sealed interface PlanMutation {
    data class Add(val source: GoalDocument) : PlanMutation
    data class Replace(val link: GoalRelation, val next: GoalRelation?) : PlanMutation
    data class Details(val edit: GoalEdit.Details) : PlanMutation
    data object Delete : PlanMutation
}
