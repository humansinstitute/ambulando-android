package studio.otherstuff.ambulando.app

import androidx.compose.foundation.clickable
import studio.otherstuff.ambulando.core.transport.string
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import studio.otherstuff.ambulando.app.ui.chat.ChatTime
import studio.otherstuff.ambulando.core.transport.MessageRecord
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.core.surfaces.*

/** Owned by the open conversation so recycling a tail row cannot close an explicit disclosure. */
internal class AgentProgressDisclosure {
    private var phase: Pair<Boolean, Boolean>? = null
    var expanded by mutableStateOf(false)
    fun update(live: Boolean, terminal: Boolean) {
        val next = live to terminal
        if (phase != next) { phase = next; expanded = false }
    }
}

/** Public updates at the conversation tail. Finishing or expiring a turn resets its disclosure. */
@Composable internal fun AgentProgressCard(activity: AgentActivityRecord, now: Long, current: Boolean, agentName: String = "Agent", onDisclosure: () -> Unit = {}, disclosure: AgentProgressDisclosure? = null, openSession: (() -> Unit)? = null, loadEarlier: () -> Unit) {
    val status = activity.progressStatus(now)
    val live = current && !activity.isTerminal && status != "Stopped responding"
    val state = disclosure ?: remember(activity.activityId, activity.turnId) { AgentProgressDisclosure() }
    state.update(live, activity.isTerminal)
    var expanded by state::expanded
    val history = activity.commentary
    val latest = history.lastOrNull()?.body ?: activity.body ?: activity.summary
    val amb = Amb.colors
    val tint = if (status == "Stopped responding" || activity.state == "failed") amb.destructive else amb.mutedForeground
    val label = if (activity.isTerminal) "Earlier activity · ${status.lowercase()}" else status
    Surface(color = amb.muted.copy(alpha = if (live) 0.6f else 0.3f), shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth().testTag("chat.agent.${activity.id}")) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth().testTag("chat.agent.history.${activity.id}")
                .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
                .clickable(role = Role.Button, onClickLabel = if (expanded) "Collapse activity" else "Expand activity") { onDisclosure(); expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (live && activity.state == "working") CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp, color = amb.primary)
                else Icon(when {
                    status == "Stopped responding" -> Icons.Outlined.ErrorOutline
                    activity.state == "failed" -> Icons.Outlined.Cancel
                    activity.state == "queued" -> Icons.Outlined.Schedule
                    activity.state == "waiting" -> Icons.Outlined.PanTool
                    else -> Icons.Outlined.CheckCircle
                }, null, Modifier.size(14.dp), tint = tint)
                Text(agentName, fontSize = AmbType.caption, fontWeight = FontWeight.SemiBold, color = amb.foreground, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 110.dp))
                Text(label, fontSize = AmbType.caption, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false).testTag("chat.agent.current.${activity.id}"))
                if (!expanded && live && !latest.isNullOrBlank()) {
                    Text(latest, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = AmbType.caption,
                        color = amb.foreground, modifier = Modifier.weight(2f).testTag("chat.agent.latest.${activity.id}"))
                } else Spacer(Modifier.weight(0.1f))
                if (openSession != null) Text("View session", maxLines = 1, fontSize = AmbType.caption, color = amb.primaryText,
                    modifier = Modifier.clickable(role = Role.Button, onClick = openSession).padding(6.dp))
                Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, Modifier.size(14.dp), tint = amb.mutedForeground)
            }
            if (expanded) {
                Column(Modifier.padding(start = 20.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    history.asReversed().forEach { entry ->
                        Text(entry.body, fontSize = AmbType.caption, color = if (live) amb.foreground else amb.mutedForeground,
                            modifier = Modifier.testTag("chat.agent.update.${activity.id}.${entry.sequence}"))
                    }
                    if (history.isEmpty()) latest?.takeIf { it.isNotBlank() }?.let { Text(it, fontSize = AmbType.caption, color = amb.mutedForeground) }
                    if (activity.state in setOf("failed", "cancelled")) (activity.body ?: activity.summary)?.takeIf { it != latest }?.let {
                        Text(it, fontSize = AmbType.caption, color = tint)
                    }
                    if (activity.historyBefore != null) Text("Earlier updates", fontSize = AmbType.caption, color = amb.primaryText,
                        modifier = Modifier.clickable(role = Role.Button, onClick = loadEarlier).padding(vertical = 4.dp))
                }
            }
        }
    }
}

private val toolUpdate = Regex(
    """(Read file|Write file|Edit file|Search files|Run command|Fetch web page|Search the web|Check workspace|Tool) · (started|completed|failed)"""
)

@Composable internal fun AgentSessionDialog(
    activity: AgentActivityRecord,
    agent: String,
    now: Long,
    prompt: MessageRecord?,
    reply: MessageRecord?,
    onDismiss: () -> Unit,
    loadEarlier: () -> Unit,
) {
    val history = remember(activity) { activity.commentary }
    val colors = Amb.colors
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().testTag("chat.session.viewer")) {
            Column(Modifier.safeDrawingPadding().padding(horizontal = 18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Agent session", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = onDismiss) { Text("Close") }
                }
                Text(listOfNotNull(agent, activity.progressStatus(now), activity.sessionDuration(now)).joinToString(" · "),
                    color = if (activity.state == "failed") colors.destructive else colors.mutedForeground)
                Text("Started ${ChatTime.label(activity.createdAt)} · Available updates only",
                    fontSize = AmbType.caption, color = colors.mutedForeground, modifier = Modifier.padding(vertical = 8.dp))
                HorizontalDivider()
                LazyColumn(verticalArrangement = Arrangement.spacedBy(16.dp), contentPadding = PaddingValues(vertical = 16.dp)) {
                    prompt?.let { item("request") { SessionEntry("Request", it.createdAt, it.body) } }
                    if (activity.historyBefore != null) item("older") {
                        TextButton(onClick = loadEarlier) { Text("Load earlier updates") }
                    }
                    items(history, key = { it.sequence }) { entry ->
                        val kind = entry.raw.string("event_type") ?: entry.raw.string("kind")
                        val summary = entry.raw.string("summary")?.trim()?.takeIf { it.isNotEmpty() && it != entry.body }
                        val tool = kind in setOf("tool_call", "tool_use", "tool_result", "command_execution") ||
                            toolUpdate.matches(entry.body) || (summary != null && toolUpdate.matches(summary))
                        val label = when {
                            kind == "tool_result" -> "Tool result"
                            tool -> "Tool call"
                            else -> agent
                        }
                        SessionEntry(label, entry.createdAt, listOfNotNull(summary, entry.body).joinToString("\n"), tool)
                    }
                    val latest = (activity.body ?: activity.summary)?.takeIf { it.isNotBlank() && it != history.lastOrNull()?.body }
                    if (latest != null) {
                        item("status") { SessionEntry(activity.progressStatus(now), activity.updatedAt, latest) }
                    } else if (history.isEmpty()) item("empty") { Text("No progress updates available.") }
                    if (reply != null) item("reply") { SessionEntry("Response", reply.createdAt, reply.body) }
                    else if (activity.isTerminal) item("missing") { Text("No linked response available on this device.", color = colors.mutedForeground) }
                }
            }
        }
    }
}

@Composable private fun SessionEntry(label: String, timestamp: String, body: String, tool: Boolean = false) {
    Surface(shape = RoundedCornerShape(12.dp), color = if (tool) Amb.colors.muted else Amb.colors.muted.copy(alpha = 0.35f)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(listOf(label, ChatTime.label(timestamp)).filter { it.isNotBlank() }.joinToString(" · "),
                color = Amb.colors.primaryText, fontSize = AmbType.caption, fontWeight = FontWeight.SemiBold)
            Text(body.ifBlank { "No message text" }, fontFamily = if (tool) androidx.compose.ui.text.font.FontFamily.Monospace else null)
        }
    }
}
