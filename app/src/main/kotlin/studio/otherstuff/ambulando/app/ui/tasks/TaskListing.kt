package studio.otherstuff.ambulando.app.ui.tasks

import studio.otherstuff.ambulando.core.transport.TaskPriority
import studio.otherstuff.ambulando.core.transport.TaskState

/** How the task list is ordered inside each group. Order is a view choice on this device; it is never sent to Tower. */
enum class TaskSort(val wire: String, val label: String) {
    UPDATED("updated", "Updated"), SIZE("size", "Size"), TITLE("title", "Title");

    companion object { fun from(wire: String?): TaskSort = entries.firstOrNull { it.wire == wire } ?: UPDATED }
}

/** What the task list is grouped by. */
enum class TaskGroup(val wire: String, val label: String) {
    STATUS("status", "Status"), SIZE("size", "Size"), ASSIGNEE("assignee", "Assignee"), CHANNEL("channel", "Channel"), NONE("none", "None");

    companion object { fun from(wire: String?): TaskGroup = entries.firstOrNull { it.wire == wire } ?: STATUS }
}

/** One labelled run of tasks. [state] is set for the Status grouping so a group can start a new task with that status. */
data class TaskSection(val key: String, val label: String, val rows: List<TaskRow>, val state: TaskState? = null)

/** Search, sort and grouping of the task list: pure, so every combination is unit tested. */
object TaskListing {
    /** Everything the lists show except archived tasks (they have never been listed or put on the board). */
    fun listed(rows: List<TaskRow>): List<TaskRow> = rows.filter { it.taskState?.let { s -> s != TaskState.ARCHIVE && s != TaskState.ARCHIVED } ?: true }

    /** A task matches when every word of [query] is in its title, description, channel, assignee or size. */
    fun matches(row: TaskRow, query: String, assigneeName: String?, channelName: String?): Boolean {
        val words = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return true
        val haystack = listOfNotNull(row.title, row.task.description, channelName, assigneeName, sizeLabel(row.priority)).joinToString("\n")
        return words.all { haystack.contains(it, ignoreCase = true) }
    }

    fun sizeLabel(priority: String): String = TaskPriority.from(priority)?.label ?: priority.replaceFirstChar { it.uppercase() }

    /** Rock, Pebble, Sand first; other values after, by name. */
    private fun sizeRank(priority: String): Int = when (priority) {
        "rock" -> 0
        "pebble" -> 1
        "sand" -> 2
        else -> 3
    }

    fun sorted(rows: List<TaskRow>, sort: TaskSort): List<TaskRow> = when (sort) {
        TaskSort.UPDATED -> rows.sortedWith(compareByDescending<TaskRow> { it.task.updatedAt }.thenBy { it.title.lowercase() })
        TaskSort.SIZE -> rows.sortedWith(compareBy<TaskRow> { sizeRank(it.priority) }.thenByDescending { it.task.updatedAt })
        TaskSort.TITLE -> rows.sortedWith(compareBy<TaskRow> { it.title.lowercase() }.thenByDescending { it.task.updatedAt })
    }

    /**
     * The sections for [group]. Status keeps the board's order (Backlog first when it has tasks); Size runs Rock to Sand;
     * Assignee and Channel run by name with the unassigned/unknown group last. Empty groups are left out.
     */
    fun sections(
        rows: List<TaskRow>, group: TaskGroup, sort: TaskSort, assigneeName: (String?) -> String, channelName: (String) -> String,
    ): List<TaskSection> {
        val ordered = sorted(rows, sort)
        return when (group) {
            TaskGroup.NONE -> if (ordered.isEmpty()) emptyList() else listOf(TaskSection("all", "Tasks", ordered))
            TaskGroup.STATUS -> {
                val byState = ordered.groupBy { it.taskState ?: TaskState.NEW }
                val order = buildList {
                    if (!byState[TaskState.BACKLOG].isNullOrEmpty()) add(TaskState.BACKLOG)
                    addAll(TaskState.board)
                }
                order.mapNotNull { s -> byState[s]?.takeIf { it.isNotEmpty() }?.let { TaskSection("status.${s.wire}", s.label, it, s) } }
            }
            TaskGroup.SIZE -> ordered.groupBy { it.priority }.entries.sortedWith(compareBy({ sizeRank(it.key) }, { it.key }))
                .map { (priority, list) -> TaskSection("size.$priority", sizeLabel(priority), list) }
            TaskGroup.ASSIGNEE -> ordered.groupBy { it.assignee }.entries
                .sortedWith(compareBy<Map.Entry<String?, List<TaskRow>>>({ it.key == null }, { assigneeName(it.key).lowercase() }))
                .map { (npub, list) -> TaskSection("assignee.${npub ?: "none"}", if (npub == null) "Unassigned" else assigneeName(npub), list) }
            TaskGroup.CHANNEL -> ordered.groupBy { it.task.channelId }.entries.sortedBy { channelName(it.key).lowercase() }
                .map { (id, list) -> TaskSection("channel.$id", "#" + channelName(id), list) }
        }
    }
}
