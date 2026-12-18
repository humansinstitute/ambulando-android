package studio.otherstuff.ambulando.core.goals

/**
 * One user or agent change to a goal, expressed against the values the editor was looking at. A save that loses a
 * compare-and-swap race re-applies its edits to the newest version: an edit whose expectation no longer holds throws
 * [GoalError.Conflict] instead of overwriting someone else's change. Edits already in effect are accepted (idempotent).
 */
sealed class GoalEdit {
    abstract fun apply(goal: Goal): Goal

    data class Details(val base: Goal, val name: String, val description: String, val start: String?, val target: String?) : GoalEdit() {
        override fun apply(goal: Goal): Goal {
            goal.requireEditable()
            fun <T> merge(old: T, current: T, next: T): T = when {
                old == next -> current
                current == old || current == next -> next
                else -> throw GoalError.Conflict("Goal details changed elsewhere. Reload before saving.")
            }
            return goal.copy(startDate = merge(base.startDate, goal.startDate, start),
                targetDate = merge(base.targetDate, goal.targetDate, target)).withDescription(
                merge(base.name, goal.name, name.trim()),
                merge(base.displayDescription, goal.displayDescription, description.trim()))
        }
    }

    data class SetName(val expected: String, val value: String) : GoalEdit() {
        override fun apply(goal: Goal) = goal.setting("name", goal.name, expected, value.trim()) { copy(name = it) }
    }

    data class SetDescription(val expected: String, val value: String) : GoalEdit() {
        override fun apply(goal: Goal) = goal.setting("description", goal.description, expected, value.trim()) { copy(description = it) }
    }

    data class SetStartDate(val expected: String?, val value: String?) : GoalEdit() {
        override fun apply(goal: Goal) = goal.setting("start date", goal.startDate, expected, value?.trim()?.ifEmpty { null }) { copy(startDate = it) }
    }

    data class SetTargetDate(val expected: String?, val value: String?) : GoalEdit() {
        override fun apply(goal: Goal) = goal.setting("target date", goal.targetDate, expected, value?.trim()?.ifEmpty { null }) { copy(targetDate = it) }
    }

    data class SetDefaultChannel(val expected: String?, val value: String?) : GoalEdit() {
        override fun apply(goal: Goal) = goal.setting("default discussion channel", goal.defaultChannelId, expected, value) { copy(defaultChannelId = it) }
    }

    /**
     * Places the goal in the focus order (see [GoalFocus]); [value] null clears it. Only this goal changes. [expected] is
     * the valid rank the mover saw (null for unranked), so a goal reordered elsewhere is a conflict, never a silent move.
     */
    data class SetFocusRank(val expected: String?, val value: String?) : GoalEdit() {
        override fun apply(goal: Goal): Goal {
            goal.requireEditable()
            if (value != null && !GoalFocus.isValid(value)) throw GoalError.Invalid("A focus rank is invalid.")
            val current = GoalFocus.rank(goal)
            if (current == value) return goal
            if (current != expected) throw GoalError.Conflict("The goal order was changed elsewhere.")
            return GoalFocus.setting(goal, value)
        }
    }

    /** Completing is explicit and reversible; archiving keeps every checkpoint and link, and linked work is never touched. */
    data class SetStatus(val expected: GoalStatus, val value: GoalStatus) : GoalEdit() {
        override fun apply(goal: Goal): Goal {
            if (goal.status == value) return goal
            if (goal.status != expected) throw GoalError.Conflict("This goal was ${goal.status.wire} elsewhere.")
            if (TREE_KEY in goal.extra && value != GoalStatus.ARCHIVED) {
                val tree = goal.tree ?: throw GoalError.Unsupported
                return tree.copy(phase = if (value == GoalStatus.COMPLETED) GoalPhase.DONE else GoalPhase.WAIT).write(goal)
            }
            return goal.copy(status = value).validated()
        }
    }

    /** Appended, or placed after [afterId] when that checkpoint still exists. */
    data class AddCheckpoint(val checkpoint: GoalCheckpoint, val afterId: String? = null) : GoalEdit() {
        override fun apply(goal: Goal): Goal {
            goal.requireEditable()
            if (goal.checkpoints.any { it.id == checkpoint.id }) return goal
            val at = goal.checkpoints.indexOfFirst { it.id == afterId }.let { if (it < 0) goal.checkpoints.size else it + 1 }
            return goal.copy(checkpoints = goal.checkpoints.toMutableList().apply { add(at, checkpoint) }).validated()
        }
    }

    /** Replaces title, date and description; [reached] is never changed here. */
    data class UpdateCheckpoint(val id: String, val expected: GoalCheckpoint, val value: GoalCheckpoint) : GoalEdit() {
        override fun apply(goal: Goal): Goal {
            goal.requireEditable()
            val current = goal.activeCheckpoints.firstOrNull { it.id == id } ?: throw GoalError.Conflict("That checkpoint was removed elsewhere.")
            fun GoalCheckpoint.body() = Triple(title, date, description)
            val next = current.copy(title = value.title.trim(), date = value.date?.trim()?.ifEmpty { null }, description = value.description?.trim()?.ifEmpty { null })
            if (current.body() == next.body()) return goal
            if (current.body() != expected.body()) throw GoalError.Conflict("“${current.title}” was changed elsewhere.")
            return goal.copy(checkpoints = goal.checkpoints.map { if (it.id == id) next else it }).validated()
        }
    }

    data class SetReached(val id: String, val expected: Boolean, val reached: Boolean) : GoalEdit() {
        override fun apply(goal: Goal): Goal {
            goal.requireEditable()
            val current = goal.activeCheckpoints.firstOrNull { it.id == id } ?: throw GoalError.Conflict("That checkpoint was removed elsewhere.")
            if (current.reached == reached) return goal
            if (current.reached != expected) throw GoalError.Conflict("“${current.title}” was changed elsewhere.")
            return goal.copy(checkpoints = goal.checkpoints.map { if (it.id == id) it.copy(reached = reached) else it })
        }
    }

    data class RemoveCheckpoint(val id: String) : GoalEdit() {
        override fun apply(goal: Goal): Goal {
            goal.requireEditable()
            if (id in goal.checkpointTargets) throw GoalError.Conflict("Checkpoint already promoted.")
            return goal.copy(checkpoints = goal.checkpoints.filterNot { it.id == id })
        }
    }

    /** Moves a checkpoint to [toIndex] among the checkpoints that remain (clamped). */
    data class MoveCheckpoint(val id: String, val toIndex: Int) : GoalEdit() {
        override fun apply(goal: Goal): Goal {
            goal.requireEditable()
            val item = goal.activeCheckpoints.firstOrNull { it.id == id } ?: throw GoalError.Conflict("That checkpoint was removed elsewhere.")
            val rest = goal.activeCheckpoints.filterNot { it.id == id }.toMutableList()
            rest.add(toIndex.coerceIn(0, rest.size), item)
            val mapped = goal.checkpointTargets
            val reordered = rest.iterator()
            return goal.copy(checkpoints = goal.checkpoints.map { if (it.id in mapped) it else reordered.next() })
        }
    }

    data class Link(val link: GoalLink) : GoalEdit() {
        override fun apply(goal: Goal): Goal {
            goal.requireEditable()
            if (goal.links.any { it.type == link.type && it.recordId == link.recordId }) return goal
            return goal.copy(links = goal.links + link).validated()
        }
    }

    /** Removes only the reference; the source record, its location and its access are untouched. */
    data class Unlink(val type: GoalLinkType, val recordId: String) : GoalEdit() {
        override fun apply(goal: Goal): Goal {
            goal.requireEditable()
            return goal.copy(links = goal.links.filterNot { it.type == type && it.recordId == recordId })
        }
    }

    /** Pins a reference without changing associated work or the source record. */
    data class Pin(val link: GoalLink) : GoalEdit() {
        override fun apply(goal: Goal): Goal {
            goal.requireEditable()
            if (goal.pinnedRefs.any { it.type == link.type && it.recordId == link.recordId }) return goal
            return goal.copy(pinnedRefs = goal.pinnedRefs + link).validated()
        }
    }

    /** Removes only the pin, preserving the associated-work link if one exists. */
    data class Unpin(val type: GoalLinkType, val recordId: String) : GoalEdit() {
        override fun apply(goal: Goal): Goal {
            goal.requireEditable()
            return goal.copy(pinnedRefs = goal.pinnedRefs.filterNot { it.type == type && it.recordId == recordId })
        }
    }

    companion object {
        fun applyAll(goal: Goal, edits: List<GoalEdit>): Goal = edits.fold(goal) { g, e -> e.apply(g) }
    }
}

private fun Goal.requireEditable() {
    if (status == GoalStatus.ARCHIVED) throw GoalError.Conflict("This goal is archived. Restore it to change it.")
}

private fun <T> Goal.setting(label: String, current: T, expected: T, next: T, write: Goal.(T) -> Goal): Goal {
    requireEditable()
    if (current == next) return this
    if (current != expected) throw GoalError.Conflict("The $label was changed elsewhere.")
    return write(next).validated()
}
