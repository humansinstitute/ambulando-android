package studio.otherstuff.ambulando.core.goals

import kotlinx.serialization.json.*
import java.util.UUID

const val TREE_KEY = "goal_tree_v1"

enum class GoalPhase(val wire: String, val label: String) {
    WAIT("not_started", "Waiting"), BLOCK("blocked", "Blocked"),
    WORK("in_progress", "Underway"), DONE("completed", "Done")
}

data class GoalTree(
    val parents: Set<String> = emptySet(),
    val before: Set<String> = emptySet(),
    val phase: GoalPhase = GoalPhase.WAIT,
    val blocker: String = "",
    val x: Float? = null,
    val y: Float? = null,
    val deliverable: Boolean = false
) {
    fun write(goal: Goal): Goal {
        require(listOfNotNull(x, y).all { it in -100000f..100000f })
        val data = buildJsonObject {
            (goal.extra[TREE_KEY] as? JsonObject)?.forEach { (key, value) ->
                if (key !in fields) put(key, value)
            }
            fun ids(key: String, values: Set<String>) = put(key, JsonArray(values.map(::JsonPrimitive)))
            ids("parent_ids", parents)
            ids("predecessor_ids", before)
            put("status", phase.wire)
            if (blocker.isNotBlank()) put("blocker", blocker)
            x?.let { put("x", it) }
            y?.let { put("y", it) }
            put("deliverable", deliverable)
        }
        return goal.copy(extra = JsonObject(goal.extra + (TREE_KEY to data)),
            status = if (phase == GoalPhase.DONE) GoalStatus.COMPLETED else GoalStatus.ACTIVE).validated()
    }

    companion object {
        private val fields = setOf("parent_ids","predecessor_ids","status","blocker","x","y","deliverable")
        fun read(goal: Goal): GoalTree {
            val data = goal.extra[TREE_KEY]?.jsonObject ?: JsonObject(emptyMap())
            require("successor_ids" !in data)
            fun ids(key: String) = data[key]?.jsonArray.orEmpty().map {
                it.jsonPrimitive.content.also { id -> require(UUID.fromString(id).toString() == id) }
            }.toSet()
            fun coordinate(key: String): Float? {
                val number = data[key] as? JsonPrimitive ?: return null
                if (number.isString) return null
                return number.doubleOrNull?.takeIf { it.isFinite() }?.coerceIn(-100000.0, 100000.0)?.toFloat()
            }
            val saved = data["status"]?.jsonPrimitive?.content?.let { wire -> GoalPhase.entries.first { it.wire == wire } }
            val phase = if (goal.status == GoalStatus.COMPLETED) GoalPhase.DONE
                else saved?.takeUnless { it == GoalPhase.DONE } ?: GoalPhase.WAIT
            return GoalTree(ids("parent_ids"), ids("predecessor_ids"), phase,
                data["blocker"]?.jsonPrimitive?.content.orEmpty(), coordinate("x"), coordinate("y"),
                data["deliverable"]?.jsonPrimitive?.boolean ?: false)
        }
    }
}

val Goal.tree get() = runCatching { GoalTree.read(this) }.getOrNull()

/** Only visible rows in one channel participate. Missing prerequisites never count as done. */
class GoalGraph(val nodes: Map<String, GoalTree>) {
    fun predecessors(id: String): Set<String> = nodes[id]?.before.orEmpty()

    /** Every upstream row must participate in the same compare-and-swap as the changed row. */
    fun guards(id: String, next: GoalTree, promotion: Boolean = false): Set<String> {
        val result = mutableSetOf<String>()
        val old = nodes[id] ?: GoalTree()
        for (parent in listOf(false, true)) {
            fun links(tree: GoalTree) = if (parent) tree.parents else tree.before
            val stack = ArrayDeque(if (promotion && !parent) next.before else links(next) - links(old))
            val seen = mutableSetOf<String>()
            while (stack.isNotEmpty()) {
                val current = stack.removeLast()
                if (current == id) throw GoalError.Invalid("These links form a cycle.")
                if (!seen.add(current)) continue
                val node = nodes[current] ?: throw GoalError.Invalid("An upstream goal is unavailable.")
                stack.addAll(links(node))
            }
            result.addAll(seen)
        }
        return result
    }
    fun component(id: String): Set<String> {
        val adjacent = mutableMapOf<String, MutableSet<String>>()
        for ((key, node) in nodes) for (other in node.before + node.parents) {
            if (other !in nodes) continue
            adjacent.getOrPut(key) { mutableSetOf() }.add(other)
            adjacent.getOrPut(other) { mutableSetOf() }.add(key)
        }
        val result = mutableSetOf<String>()
        val queue = ArrayDeque(listOf(id))
        while (queue.isNotEmpty()) {
            val key = queue.removeFirst()
            if (result.add(key)) queue.addAll(adjacent[key].orEmpty())
        }
        return result
    }

    private val completed by lazy {
        val valid = mutableSetOf<String>()
        for (id in levels().keys) {
            val node = nodes.getValue(id)
            if (node.phase == GoalPhase.DONE && valid.containsAll(node.before)) valid.add(id)
        }
        valid
    }
    fun canStart(id: String) = runCatching { completed.containsAll(nodes.getValue(id).before) }.getOrDefault(false)
    fun ready(id: String) = nodes[id]?.phase == GoalPhase.WAIT && canStart(id)

    /** Traverse once per picker, including hidden and archived nodes in the cycle check. */
    fun eligibleEndpoints(fixed: String, parent: Boolean, choosingSource: Boolean, removing: GoalRelation? = null): Set<String> {
        if (fixed !in nodes) return emptySet()
        fun links(node: GoalTree) = if (parent) node.parents else node.before
        val adjacent = mutableMapOf<String, MutableList<String>>()
        for ((target, node) in nodes) for (source in links(node)) {
            if (removing != null && removing.parent == parent && removing.source.id == source && removing.target.id == target) continue
            val start = if (choosingSource) source else target
            adjacent.getOrPut(start) { mutableListOf() }.add(if (choosingSource) target else source)
        }
        val blocked = mutableSetOf<String>()
        val queue = ArrayDeque(listOf(fixed))
        while (queue.isNotEmpty()) {
            val key = queue.removeFirst()
            if (blocked.add(key)) queue.addAll(adjacent[key].orEmpty())
        }
        return nodes.keys.filterTo(mutableSetOf()) { id ->
            val source = if (choosingSource) id else fixed
            val target = nodes.getValue(if (choosingSource) fixed else id)
            id !in blocked && source !in links(target) &&
                (parent || target.phase != GoalPhase.DONE || runCatching { source in completed }.getOrDefault(false))
        }
    }

    /** Return changed rows plus all revision guards, including prerequisites of a status promotion. */
    fun transition(id: String, next: GoalTree): Map<String, GoalTree> {
        val old = nodes.getValue(id)
        val promotion = next.phase != old.phase && next.phase in setOf(GoalPhase.WORK, GoalPhase.DONE)
        val updated = GoalGraph(nodes + (id to next))
        updated.validate()
        // Work can begin early. Only completion certifies the entire predecessor chain.
        if (promotion && next.phase == GoalPhase.DONE && !updated.canStart(id)) throw GoalError.Invalid("Finish all predecessors first.")
        val writes = guards(id, next, promotion).associateWith { nodes.getValue(it) }.toMutableMap()
        writes[id] = next
        val affected = mutableSetOf(id)
        for (key in updated.levels().keys) {
            val node = updated.nodes.getValue(key)
            if (key != id && node.before.none { it in affected }) continue
            if (node.phase == GoalPhase.DONE && !updated.canStart(key)) {
                writes[key] = node.copy(phase = GoalPhase.WAIT)
                affected.add(key)
            }
        }
        return writes
    }

    /** Topological layers also place parallel paths side by side and the join beneath them. */
    fun levels(parents: Boolean = false): Map<String, Int> {
        val outgoing = mutableMapOf<String, MutableList<String>>()
        val counts = nodes.mapValues { (id, tree) ->
            val sources = if (parents) tree.parents else predecessors(id)
            val visible = sources.filter { it in nodes }
            for (source in visible) outgoing.getOrPut(source) { mutableListOf() }.add(id)
            visible.size
        }.toMutableMap()
        val queue = ArrayDeque(counts.filterValues { it == 0 }.keys)
        val depths = mutableMapOf<String, Int>()
        val ordered = linkedMapOf<String, Int>()
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            val depth = depths.getOrPut(id) { 0 }
            ordered[id] = depth
            for (child in outgoing[id].orEmpty()) {
                depths[child] = maxOf(depths[child] ?: 0, depth + 1)
                counts[child] = counts.getValue(child) - 1
                if (counts[child] == 0) queue.addLast(child)
            }
        }
        if (counts.values.any { it != 0 }) throw GoalError.Invalid("These links form a cycle.")
        return ordered
    }

    fun validate() {
        levels()
        levels(parents = true)
    }

    fun checkChange(id: String, value: GoalTree) {
        val old = nodes[id] ?: GoalTree()
        val added = (value.parents - old.parents) + (value.before - old.before)
        if (!nodes.keys.containsAll(added)) throw GoalError.Invalid("Choose an available goal in this channel.")
        GoalGraph(nodes + (id to value)).validate()
    }

    companion object {
        fun from(docs: List<GoalDocument>) = GoalGraph(docs.associate {
            it.id to (it.goal.tree ?: throw GoalError.Invalid("Update Ambulando to edit this tree."))
        })
    }
}

val Goal.displayDescription: String
    get() = if (description == name && (extra[TREE_KEY] as? JsonObject)?.get("description_auto") == JsonPrimitive(true)) "" else description

fun Goal.withDescription(name: String, text: String): Goal {
    val auto = text.isBlank()
    val data = extra[TREE_KEY]?.jsonObject ?: JsonObject(emptyMap())
    val updated = if (auto) data + ("description_auto" to JsonPrimitive(true)) else data - "description_auto"
    val fields = if (updated.isEmpty()) extra - TREE_KEY else extra + (TREE_KEY to JsonObject(updated))
    return copy(name = name.trim(), description = if (auto) name.trim() else text.trim(), extra = JsonObject(fields)).validated()
}

fun plannedGoal(name: String, text: String = "", start: String? = null, deadline: String? = null) =
    Goal.create(name, text.ifBlank { name }, start, deadline).withDescription(name, text)
