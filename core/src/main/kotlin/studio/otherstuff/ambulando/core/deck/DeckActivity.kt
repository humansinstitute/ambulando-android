package studio.otherstuff.ambulando.core.deck

import studio.otherstuff.ambulando.core.context.WorkContext
import studio.otherstuff.ambulando.core.surfaces.AgentActivityRecord
import studio.otherstuff.ambulando.core.surfaces.currentAgentProgress
import studio.otherstuff.ambulando.core.surfaces.progressStatus
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/**
 * Deck's Inbox and Recent cards, built from stored records with the web app's overview rules (threads, tasks,
 * documents and files, the inbox filter and recent channels).
 *
 * Deck's Inbox is an activity feed for the current Scope | Channel: conversations, open tasks (finished ones only while
 * unread), documents and files, newest first. Unread comes from Tower's view states, "working" from agent activity that
 * has not ended.
 *
 * The input rows below are the seam to the store: its readers fill them from stored task, document, file and view
 * state records.
 */
object DeckActivity {
    enum class Kind(val wire: String) { CHAT("chat"), TASK("task"), DOCUMENT("document"), FILE("file") }

    /** Quick scope shortcuts on both Workspace Deck and Channel Deck. */
    enum class FilterScope(val wire: String, val label: String) {
        ALL("all", "All"),
        UNREAD("unread", "Unread"),
        MINE("mine", "Mine"),
    }

    /** Maximum number of tasks shown directly in the Deck's In progress supporting section. */
    const val IN_PROGRESS_LIMIT = 5

    data class Item(
        val kind: Kind,
        val recordId: String,
        val channelId: String?,
        val scopeId: String?,
        val title: String,
        /** Chat: latest message; task: state label; document: summary; file: description or type. */
        val subtitle: String,
        /** Why it is here ("2 recent comments", "Task updated", …). */
        val reason: String,
        val activityAt: String,
        val isUnread: Boolean,
        /**
         * The viewer's personal "done with this" for Home and Deck. Never touches the record, anyone else's inbox, chat or
         * channel badges, Activity or notifications.
         */
        val isDismissed: Boolean,
        val isWorking: Boolean,
        val taskState: String?,
        /** Chat: false for a saved legacy message awaiting explicit canonical thread adoption. */
        val isThread: Boolean = true,
        /** Lower-cased text searched by the Inbox search field. */
        val searchText: String,
        /** Observed source revision for a legacy message deletion. */
        val sourceRowVersion: Long? = null,
        /** True when the record directly involves the viewer (assigned, authored, participated or mentioned). */
        val isMine: Boolean = false,
        /** Resolved display name of an active agent currently working on this item, when known. */
        val workingActorName: String? = null,
        /** Thread: display name of the latest message sender, when known. */
        val latestSenderName: String? = null,
        /** Thread: reply count (messages after the opening post). */
        val replyCount: Int = 0,
        /** Thread: resolved participant display names (bounded). */
        val participantNames: List<String> = emptyList(),
        /** Task: resolved assignee display name, when known. */
        val assigneeName: String? = null,
        /** File: size in bytes when known. */
        val fileSizeBytes: Long? = null,
        /** File: MIME/content type when known. */
        val fileContentType: String? = null,
        /** Latest comment excerpt (for tasks/docs) when available. */
        val latestCommentBody: String? = null,
    ) {
        val id: String get() = "${kind.wire}:$recordId"
    }

    /** One task row in the Deck's In progress supporting summary (independent of the 5-day feed window). */
    data class InProgressTask(
        val taskId: String,
        val title: String,
        val state: String,
        val channelId: String,
        val scopeId: String?,
        val actorNpub: String?,
        val actorName: String?,
        val activityAt: String,
        /** True when an agent has an active non-terminal work lease on this task's linked thread or record. */
        val isAgentWorking: Boolean,
    )

    /** Bounded summary of work currently in progress at the current Workspace or Channel location. */
    data class InProgressSummary(
        val items: List<InProgressTask> = emptyList(),
        val totalCount: Int = 0,
    )

    /** One conversation with its latest stored message (a Deck chat card or a Recent channel row). */
    data class ThreadActivity(
        val threadId: String,
        val channelId: String,
        /** False for a saved legacy message awaiting explicit canonical thread adoption. */
        val isThread: Boolean,
        val title: String?,
        val rootBody: String?,
        val latestBody: String,
        val latestAt: String,
        val messageCount: Int,
        val sourceRowVersion: Long? = null,
        val latestSenderNpub: String? = null,
        val latestSenderLabel: String? = null,
        val participantNpubs: Set<String> = emptySet(),
    )

    /** Comment activity per parent record: count and newest time (tasks: comments by others; documents: open comments). */
    data class CommentActivity(
        val count: Int,
        val latestAt: String?,
        val latestBody: String? = null,
        val latestSenderNpub: String? = null,
        val involvesViewer: Boolean = false,
    )

    data class TaskRow(
        val id: String,
        val scopeId: String?,
        val channelId: String,
        val title: String,
        val description: String?,
        val state: String,
        val createdAt: String,
        val updatedAt: String,
        val assignedToNpub: String? = null,
        val createdByNpub: String? = null,
        val threadId: String? = null,
    )

    data class DocRow(
        val id: String,
        val scopeId: String?,
        val channelId: String?,
        val title: String,
        val summary: String?,
        val archived: Boolean,
        val createdAt: String,
        val updatedAt: String,
        val createdByNpub: String? = null,
        val updatedByNpub: String? = null,
    )

    data class FileRow(
        val id: String,
        val scopeId: String?,
        val channelId: String?,
        val displayName: String,
        val description: String?,
        val contentType: String?,
        val archived: Boolean,
        val createdAt: String,
        val updatedAt: String,
        val createdByNpub: String? = null,
        val sizeBytes: Long? = null,
    )

    /** The viewer's read position for one resource. `resourceType` is `task`, `document`, `thread` or `file`. */
    data class ViewStateRow(val resourceType: String, val resourceId: String, val unread: Boolean, val dismissed: Boolean = false)

    data class Sources(
        val threads: List<ThreadActivity> = emptyList(),
        val tasks: List<TaskRow> = emptyList(),
        val docs: List<DocRow> = emptyList(),
        val files: List<FileRow> = emptyList(),
        val viewStates: List<ViewStateRow> = emptyList(),
        val taskComments: Map<String, CommentActivity> = emptyMap(),
        val docComments: Map<String, CommentActivity> = emptyMap(),
        val activities: List<AgentActivityRecord> = emptyList(),
        /** Channel → scope, for records stored without a scope id. */
        val channelScopes: Map<String, String> = emptyMap(),
        /** Viewer's npub for the "Mine" filter. */
        val viewerNpub: String? = null,
        /** Resolved member/agent display names by npub. */
        val memberNames: Map<String, String> = emptyMap(),
    )

    /** Task states the web counts as "completed": shown only while unread. */
    internal val completedStates: Set<String> = setOf("done", "complete", "completed")
    internal val terminalStates: Set<String> = setOf("done", "complete", "completed", "archive", "archived", "cancelled", "canceled")

    /** True when a task state is non-terminal (open work). */
    fun isOpenTaskState(state: String): Boolean = state.lowercase() !in terminalStates

    /** Board labels of Tower's task states; other states are shown capitalised. */
    fun taskStateLabel(state: String): String = when (state) {
        "new" -> "New"
        "backlog" -> "Backlog"
        "ready" -> "Ready"
        "in_progress" -> "In progress"
        "review" -> "Review"
        "blocked" -> "Blocked"
        "done" -> "Done"
        "archive", "archived" -> "Archived"
        else -> state.split(Regex("(?<=\\s)|(?=\\s)")).joinToString("") { word ->
            word.lowercase().replaceFirstChar { it.titlecase() }
        }
    }

    /** Deck and Home show the latest five days of activity; older records stay reachable from Activity and search. */
    const val WINDOW_DAYS = 5
    private const val WINDOW_MILLIS = WINDOW_DAYS * 24L * 60 * 60 * 1000

    /**
     * True when `activityAt` is inside the window ending at `now` (inclusive: exactly five days old is still shown). A
     * time that cannot be read or lies in the future is excluded from this bounded feed.
     */
    fun withinWindow(activityAt: String, now: Long): Boolean {
        val at = runCatching { java.time.Instant.parse(activityAt).toEpochMilli() }.getOrNull() ?: return false
        return at >= now - WINDOW_MILLIS && at <= now
    }

    /**
     * Every Deck Inbox item in `context`, newest first: the latest five days for Deck and Home, or the full history
     * (`windowed = false`) for Activity.
     */
    fun inbox(sources: Sources, context: WorkContext, now: Long = System.currentTimeMillis(), windowed: Boolean = true): List<Item> {
        val unread = HashMap<String, Boolean>()
        val dismissed = HashMap<String, Boolean>()
        for (v in sources.viewStates) {
            val key = "${v.resourceType}:${v.resourceId}"
            unread[key] = (unread[key] ?: false) || v.unread
            dismissed[key] = (dismissed[key] ?: false) || v.dismissed
        }
        val workingActors = workingActors(sources.activities, now)
        val working = workingActors.keys
        val viewer = sources.viewerNpub?.takeIf { it.isNotBlank() }
        fun nameFor(npub: String?, fallback: String? = null): String? =
            npub?.let { sources.memberNames[it] }?.takeIf { it.isNotBlank() } ?: fallback?.takeIf { it.isNotBlank() }
        fun mentionsViewer(vararg texts: String?): Boolean {
            if (viewer == null) return false
            return texts.any { text ->
                text != null && (text.contains("mention:person:$viewer") || text.contains("mention:agent:$viewer") || text.contains(viewer))
            }
        }
        fun scope(scopeId: String?, channelId: String?): String? = scopeId ?: channelId?.let { sources.channelScopes[it] }
        fun matches(scopeId: String?, channelId: String?): Boolean {
            context.channelId?.let { return channelId == it }
            val wanted = context.scopeId ?: return true
            return scope(scopeId, channelId) == wanted
        }
        val items = ArrayList<Item>()
        for (thread in sources.threads) {
            if (!matches(null, thread.channelId)) continue
            val title = threadTitle(thread)
            val threadKey = "thread:${thread.threadId}"
            val workingNpub = workingActors[threadKey]
            val mine = viewer != null && (
                viewer in thread.participantNpubs ||
                    thread.latestSenderNpub == viewer ||
                    mentionsViewer(thread.title, thread.rootBody, thread.latestBody)
                )
            val senderName = nameFor(thread.latestSenderNpub, thread.latestSenderLabel)
            val participants = thread.participantNpubs.mapNotNull { nameFor(it) }.distinct().take(4)
            items.add(Item(Kind.CHAT, thread.threadId, thread.channelId, scope(null, thread.channelId), title, plainMentions(thread.latestBody),
                if (thread.messageCount == 1) "1 message" else "${thread.messageCount} messages", thread.latestAt,
                unread[threadKey] == true, dismissed[threadKey] == true, threadKey in working, null, thread.isThread,
                listOf(title, thread.latestBody, thread.rootBody ?: "", senderName ?: "").joinToString(" ").lowercase(), thread.sourceRowVersion,
                isMine = mine, workingActorName = nameFor(workingNpub), latestSenderName = senderName,
                replyCount = (thread.messageCount - 1).coerceAtLeast(0), participantNames = participants))
        }
        for (task in sources.tasks) {
            if (!matches(task.scopeId, task.channelId)) continue
            val state = task.state.lowercase()
            val isUnread = unread["task:${task.id}"] == true
            if (state in terminalStates && !(state in completedStates && isUnread)) continue
            val comments = sources.taskComments[task.id]
            val updated = task.updatedAt.ifEmpty { task.createdAt }
            val commentDrove = (comments?.latestAt ?: "") > updated
            val activity = maxOf(updated, comments?.latestAt ?: "")
            if (activity.isEmpty()) continue
            val label = taskStateLabel(task.state)
            val reason = if (commentDrove) "${comments!!.count} recent ${if (comments.count == 1) "comment" else "comments"}"
            else if (task.updatedAt.isEmpty()) "Task created" else "Task updated"
            val workingNpub = workingActors["task:${task.id}"] ?: task.threadId?.let { workingActors["thread:$it"] }
            val isTaskWorking = workingNpub != null
            val assigneeName = nameFor(task.assignedToNpub)
            val mine = viewer != null && (
                task.assignedToNpub == viewer ||
                    task.createdByNpub == viewer ||
                    comments?.involvesViewer == true ||
                    mentionsViewer(task.title, task.description)
                )
            items.add(Item(Kind.TASK, task.id, task.channelId, scope(task.scopeId, task.channelId), task.title.ifEmpty { "Untitled task" }, label,
                reason, activity, isUnread, dismissed["task:${task.id}"] == true, isTaskWorking, task.state,
                searchText = listOf(task.title, task.description ?: "", task.state, label, assigneeName ?: "").joinToString(" ").lowercase(),
                isMine = mine, workingActorName = nameFor(workingNpub), assigneeName = assigneeName,
                latestCommentBody = comments?.latestBody?.takeIf { it.isNotBlank() }?.let(::plainMentions)))
        }
        for (doc in sources.docs) {
            if (doc.archived || !matches(doc.scopeId, doc.channelId)) continue
            val comments = sources.docComments[doc.id]
            val updated = doc.updatedAt.ifEmpty { doc.createdAt }
            val activity = maxOf(updated, comments?.latestAt ?: "")
            if (activity.isEmpty()) continue
            val open = comments?.count ?: 0
            val mine = viewer != null && (
                doc.createdByNpub == viewer ||
                    doc.updatedByNpub == viewer ||
                    comments?.involvesViewer == true ||
                    mentionsViewer(doc.title, doc.summary)
                )
            val docKey = "document:${doc.id}"
            val workingNpub = workingActors[docKey]
            items.add(Item(Kind.DOCUMENT, doc.id, doc.channelId, scope(doc.scopeId, doc.channelId), doc.title.ifEmpty { "Untitled document" },
                doc.summary ?: "Document",
                if (open > 0) "$open unresolved ${if (open == 1) "comment" else "comments"}" else if (doc.updatedAt.isEmpty()) "Document created" else "Document updated",
                activity, unread[docKey] == true, dismissed[docKey] == true, workingNpub != null, null,
                searchText = listOf(doc.title, doc.summary ?: "").joinToString(" ").lowercase(),
                isMine = mine, workingActorName = nameFor(workingNpub),
                latestCommentBody = comments?.latestBody?.takeIf { it.isNotBlank() }?.let(::plainMentions)))
        }
        for (file in sources.files) {
            if (file.archived || !matches(file.scopeId, file.channelId)) continue
            val activity = file.updatedAt.ifEmpty { file.createdAt }
            val mine = viewer != null && (file.createdByNpub == viewer || mentionsViewer(file.displayName, file.description))
            items.add(Item(Kind.FILE, file.id, file.channelId, scope(file.scopeId, file.channelId), file.displayName,
                file.description ?: file.contentType ?: "File",
                if (file.updatedAt.isEmpty() || file.updatedAt == file.createdAt) "Uploaded file" else "Edited file",
                activity, unread["file:${file.id}"] == true, dismissed["file:${file.id}"] == true, false, null,
                searchText = listOf(file.displayName, file.description ?: "", file.contentType ?: "").joinToString(" ").lowercase(),
                isMine = mine, fileSizeBytes = file.sizeBytes, fileContentType = file.contentType))
        }
        return items.filter { !windowed || withinWindow(it.activityAt, now) }
            .sortedWith { a, b -> if (a.activityAt != b.activityAt) b.activityAt.compareTo(a.activityAt) else a.id.compareTo(b.id) }
    }

    /**
     * Bounded In-progress task summary for Workspace Deck or Channel Deck, independent of the 5-day feed window.
     * Includes only tasks whose state is `in_progress`, ordered by most recent meaningful activity,
     * returning total count and at most [limit] visible items. Active agent status on a linked thread supplies
     * metadata only and never promotes non-`in_progress` tasks (such as backlog, ready, or review) into this list.
     */
    fun inProgressTasks(
        sources: Sources,
        context: WorkContext,
        now: Long = System.currentTimeMillis(),
        limit: Int = IN_PROGRESS_LIMIT,
    ): InProgressSummary {
        val workingByKey = workingActivitiesByKey(sources.activities, now)
        fun scope(scopeId: String?, channelId: String?): String? = scopeId ?: channelId?.let { sources.channelScopes[it] }
        fun matches(scopeId: String?, channelId: String?): Boolean {
            context.channelId?.let { return channelId == it }
            val wanted = context.scopeId ?: return true
            return scope(scopeId, channelId) == wanted
        }
        val qualifying = ArrayList<InProgressTask>()
        for (task in sources.tasks) {
            if (!matches(task.scopeId, task.channelId)) continue
            if (task.state.lowercase() != "in_progress") continue
            val activeAgent = task.threadId?.let { workingByKey["thread:$it"] }
            val comments = sources.taskComments[task.id]
            val updated = task.updatedAt.ifEmpty { task.createdAt }
            val activityAt = listOfNotNull(updated.takeIf { it.isNotEmpty() }, comments?.latestAt, activeAgent?.updatedAt)
                .maxOrNull() ?: ""
            val actorNpub = activeAgent?.agentNpub ?: task.assignedToNpub
            val actorName = actorNpub?.let { sources.memberNames[it] }?.takeIf { it.isNotBlank() }
            qualifying.add(InProgressTask(
                taskId = task.id,
                title = task.title.ifEmpty { "Untitled task" },
                state = task.state,
                channelId = task.channelId,
                scopeId = scope(task.scopeId, task.channelId),
                actorNpub = actorNpub,
                actorName = actorName,
                activityAt = activityAt,
                isAgentWorking = activeAgent != null,
            ))
        }
        val ordered = qualifying.sortedWith { a, b ->
            if (a.activityAt != b.activityAt) b.activityAt.compareTo(a.activityAt) else a.taskId.compareTo(b.taskId)
        }
        return InProgressSummary(items = ordered.take(limit.coerceAtLeast(0)), totalCount = ordered.size)
    }

    /** Shown where a record's channel cannot be named (not synced yet, or no longer visible to this person). */
    const val UNAVAILABLE_SOURCE = "Unavailable channel"

    /**
     * The source line of a card: what it is, then where it lives, so a row reads at a glance in Deck, Home and Activity
     * ("Thread · #design", "Task · Review · #launch"). A channel this person cannot name gets a neutral fallback, never
     * the record's id or private text.
     */
    fun sourceLabel(item: Item, channelLabels: Map<String, String>): String {
        val channel = item.channelId?.let { "#" + (channelLabels[it] ?: return@let UNAVAILABLE_SOURCE) }
        val kind = when (item.kind) {
            Kind.CHAT -> "Thread"
            Kind.TASK -> "Task · ${item.subtitle}"
            Kind.DOCUMENT -> "Document"
            Kind.FILE -> "File"
        }
        return listOfNotNull(kind, channel).joinToString(" · ")
    }

    /** What changed, in one line: a conversation's latest words, otherwise the reason it is here with the document or file summary. */
    fun updateLine(item: Item): String = when (item.kind) {
        Kind.CHAT -> item.subtitle.ifBlank { item.reason }
        Kind.TASK -> item.reason
        Kind.DOCUMENT, Kind.FILE -> if (item.subtitle.isBlank() || item.subtitle == "Document" || item.subtitle == "File") item.reason else "${item.reason} · ${item.subtitle}"
    }

    private val whitespace = Regex("\\s+")

    /** The web's type toggles and search: any combination of kinds, then a case-insensitive substring match. */
    fun filter(items: List<Item>, kinds: Set<Kind>, query: String, scope: FilterScope = FilterScope.ALL): List<Item> {
        val needle = query.lowercase().split(whitespace).filter { it.isNotEmpty() }.joinToString(" ")
        return items.filter { item ->
            val scopeOk = when (scope) {
                FilterScope.ALL -> true
                FilterScope.UNREAD -> item.isUnread
                FilterScope.MINE -> item.isMine
            }
            scopeOk && item.kind in kinds && (needle.isEmpty() || item.searchText.split(whitespace).filter { it.isNotEmpty() }.joinToString(" ").contains(needle))
        }
    }

    private val dayMonthFormat = DateTimeFormatter.ofPattern("d MMM", Locale.getDefault())
    private val dayMonthYearFormat = DateTimeFormatter.ofPattern("d MMM uuuu", Locale.getDefault())

    /** Day section header label for an activity timestamp ("Today", "Yesterday", weekday within a week, or "14 Dec"). */
    fun dayBucket(iso: String, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
        val instant = runCatching { Instant.parse(iso) }.getOrNull() ?: return "Earlier"
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val date = instant.atZone(zone).toLocalDate()
        val daysAgo = java.time.temporal.ChronoUnit.DAYS.between(date, today)
        return when {
            daysAgo <= 0L -> "Today"
            daysAgo == 1L -> "Yesterday"
            daysAgo in 2L..6L -> date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault())
            date.year == today.year -> date.format(dayMonthFormat)
            else -> date.format(dayMonthYearFormat)
        }
    }

    /** Human-readable file size for file activity rows ("240 KB", "1.4 MB"). */
    fun formatFileSize(bytes: Long?): String? {
        if (bytes == null || bytes < 0L) return null
        return when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> "${(bytes + 512L) / 1024L} KB"
            else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        }
    }

    /**
     * Recent channels: each channel's newest conversation in the scope (the channel choice is ignored, as on the web),
     * at most `limit`.
     */
    fun recentChannels(threads: List<ThreadActivity>, scopeId: String?, channelScopes: Map<String, String>, limit: Int = 10): List<ThreadActivity> {
        val seen = HashSet<String>()
        val rows = ArrayList<ThreadActivity>()
        for (thread in threads.sortedWith { a, b -> if (a.latestAt != b.latestAt) b.latestAt.compareTo(a.latestAt) else a.threadId.compareTo(b.threadId) }) {
            if (scopeId != null && channelScopes[thread.channelId] != scopeId) continue
            if (!seen.add(thread.channelId)) continue
            rows.add(thread)
            if (rows.size == limit) break
        }
        return rows
    }

    private val newline = Regex("[\n\r\u000B\u000C\u0085\u2028\u2029]")

    fun threadTitle(thread: ThreadActivity): String {
        val source = listOfNotNull(thread.title, thread.rootBody, thread.latestBody).map(::plainMentions).firstOrNull { it.isNotBlank() } ?: "Conversation"
        var line = source.split(newline).firstOrNull { it.isNotEmpty() } ?: source
        // A Markdown heading's marks are not part of the title.
        if (line.startsWith("#")) line = line.dropWhile { it == '#' }.trim(' ', '\t')
        return if (line.codePointCount(0, line.length) > 90) line.substring(0, line.offsetByCodePoints(0, 90)) + "…" else line
    }

    private fun workingActivitiesByKey(activities: List<AgentActivityRecord>, now: Long): Map<String, AgentActivityRecord> {
        val current = currentAgentProgress(activities, now)
        val out = LinkedHashMap<String, AgentActivityRecord>()
        for (a in activities) {
            if (a.id !in current || a.isTerminal || a.progressStatus(now) == "Stopped responding") continue
            val key = a.threadId?.let { "thread:$it" } ?: continue
            val existing = out[key]
            if (existing == null || a.updatedAt > existing.updatedAt) out[key] = a
        }
        return out
    }

    /** Active working agent npub keyed by `thread:<id>`. */
    fun workingActors(activities: List<AgentActivityRecord>, now: Long = System.currentTimeMillis()): Map<String, String> =
        workingActivitiesByKey(activities, now).mapValues { it.value.agentNpub }

    /** Records an agent is working on now (activity not ended): `thread:<id>`. */
    fun workingKeys(activities: List<AgentActivityRecord>, now: Long = System.currentTimeMillis()): Set<String> =
        workingActivitiesByKey(activities, now).keys

    // Mention tokens: `@[Label](mention:kind:id)`, shown as `@Label` for people and agents and as the label for records.
    private val mentionToken = Regex("@\\[([^\\]]+)\\]\\(mention:([A-Za-z_][A-Za-z0-9_-]*):([^)\\s]+)\\)")
    private val labelDelimiters = Regex("[\\[\\]()\\n\\r]")

    /**
     * Plain-text preview of a message body with mention tokens shown as `@Label` (records as their label). Seam: the
     * chat module's mention codec provides the same once it is ported.
     */
    fun plainMentions(body: String): String = mentionToken.replace(body) { m ->
        val label = m.groupValues[1]; val kind = m.groupValues[2]; val id = m.groupValues[3]
        if (kind == "agent" || kind == "person") {
            val cleaned = label.replace(labelDelimiters, " ").split(' ').filter { it.isNotEmpty() }.joinToString(" ")
            "@" + (if (cleaned.isEmpty()) id else cleaned).take(80)
        } else label
    }
}
