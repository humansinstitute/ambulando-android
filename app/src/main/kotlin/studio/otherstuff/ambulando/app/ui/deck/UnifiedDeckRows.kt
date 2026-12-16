package studio.otherstuff.ambulando.app.ui.deck

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Drafts
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.MarkEmailUnread
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.app.ui.chat.ChatTime
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.app.ui.theme.Button
import studio.otherstuff.ambulando.app.ui.theme.IconButton
import studio.otherstuff.ambulando.app.ui.theme.OutlinedButton
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import studio.otherstuff.ambulando.core.deck.DeckActivity
import studio.otherstuff.ambulando.core.surfaces.PinRecord

/**
 * Small coloured task status glyph (hollow ring for ready/new, half-filled amber circle for in-progress,
 * half-filled green circle for review, red ring with core for blocked, solid green check for done).
 */
@Composable
internal fun TaskStatusGlyph(state: String?, size: Dp = 15.dp, modifier: Modifier = Modifier) {
    val amb = Amb.colors
    val normalized = state?.lowercase() ?: "new"
    val color = when (normalized) {
        "in_progress" -> amb.warning
        "review", "done", "complete", "completed" -> amb.success
        "blocked" -> amb.destructive
        "ready" -> amb.info
        else -> amb.mutedForeground
    }
    Canvas(modifier.size(size)) {
        val stroke = 1.6.dp.toPx()
        val inset = stroke / 2f
        val diameter = this.size.minDimension - stroke
        val topLeft = Offset(inset, inset)
        val arcSize = Size(diameter, diameter)
        when (normalized) {
            "in_progress" -> {
                drawArc(color, startAngle = 90f, sweepAngle = 180f, useCenter = true, topLeft = topLeft, size = arcSize)
                drawOval(color, topLeft = topLeft, size = arcSize, style = Stroke(width = stroke))
            }
            "review" -> {
                drawArc(color, startAngle = -90f, sweepAngle = 180f, useCenter = true, topLeft = topLeft, size = arcSize)
                drawOval(color, topLeft = topLeft, size = arcSize, style = Stroke(width = stroke))
            }
            "done", "complete", "completed" -> {
                drawOval(color, topLeft = topLeft, size = arcSize)
            }
            "blocked" -> {
                drawOval(color, topLeft = topLeft, size = arcSize, style = Stroke(width = stroke))
                drawCircle(color, radius = diameter * 0.22f, center = center)
            }
            else -> {
                drawOval(color, topLeft = topLeft, size = arcSize, style = Stroke(width = stroke))
            }
        }
    }
}

/**
 * Flat unified activity row for both Workspace Deck and Channel Deck: hairline separation, subtle unread purple dot,
 * lightweight type/status glyph, compact scannable metadata, and an expandable elevated action bar (via trailing `⋯`
 * or long-press) plus TalkBack custom actions so "Done with this update" stays distinct from "Complete task".
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun UnifiedActivityRow(
    item: DeckActivity.Item,
    channelLabels: Map<String, String>,
    showChannelLabel: Boolean,
    removed: Boolean,
    pins: PinsSnapshot,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onSetPinned: ((Boolean, PinRecord.ResourceType, String) -> Unit)?,
    onMarkDone: (() -> Unit)?,
    onMarkRead: (() -> Unit)?,
    onDone: (() -> Unit)?,
    onMarkUnread: (() -> Unit)?,
    convertConversation: (suspend () -> Unit)? = null,
    deleteConversation: (suspend () -> Unit)? = null,
    checked: Boolean? = null,
    onCheck: (() -> Unit)? = null,
    onOpen: () -> Unit,
) {
    val amb = Amb.colors
    val scope = rememberCoroutineScope()
    var busy by remember(item.id) { mutableStateOf(false) }
    var error by remember(item.id) { mutableStateOf<String?>(null) }
    var deleting by remember(item.id) { mutableStateOf(false) }

    fun run(action: suspend () -> Unit) {
        if (busy || removed) return
        busy = true; error = null
        scope.launch {
            try { action() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "Could not update this conversation. Try again." }
            finally { busy = false }
        }
    }

    val open: () -> Unit = { if (checked != null) onCheck?.invoke() else if (!item.isThread && convertConversation != null) run(convertConversation) else onOpen() }
    val pinType = item.pinResourceType
    val pinned = pinType?.let { pins.isPinned(it, item.recordId) } == true
    val channelName = item.channelId?.let { id -> channelLabels[id]?.let { "# $it" } ?: DeckActivity.UNAVAILABLE_SOURCE }
    val hasAnyAction = onDone != null || onMarkUnread != null || (pinType != null && onSetPinned != null) ||
        onMarkDone != null || onMarkRead != null || (!item.isThread && (convertConversation != null || deleteConversation != null))

    val rowShape = RoundedCornerShape(Amb.radiusPanel)
    val rowBg = if (expanded) amb.selectedFill else Color.Transparent

    Column(Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth()
                .background(rowBg, rowShape)
                .then(if (expanded) Modifier.border(0.8.dp, amb.border, rowShape) else Modifier)
                .padding(horizontal = if (expanded) 10.dp else 4.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                Modifier.fillMaxWidth()
                    .testTag(deckTag("item"))
                    .combinedClickable(
                        enabled = !busy && !removed && (checked == null || onCheck != null),
                        role = if (checked == null) Role.Button else Role.Checkbox,
                        onClick = open,
                        onLongClick = if (checked == null && hasAnyAction) onToggleExpand else null,
                    )
                    .semantics(mergeDescendants = true) {
                        val parts = buildList {
                            add(DeckActivity.sourceLabel(item, channelLabels))
                            add(item.title)
                            if (item.isUnread) add("unread")
                            if (item.isDismissed) add("dismissed")
                            if (item.isWorking) add("${item.workingActorName ?: "Agent"} is working")
                        }
                        contentDescription = parts.joinToString(", ")
                        if (checked != null) toggleableState = androidx.compose.ui.state.ToggleableState(checked)
                        customActions = if (checked != null) emptyList() else buildList {
                            onDone?.let { add(CustomAccessibilityAction("Done with this update") { it(); true }) }
                            if (pinType != null && onSetPinned != null) {
                                add(CustomAccessibilityAction(if (pinned) "Unpin ${item.title}" else "Pin ${item.title}") {
                                    onSetPinned(!pinned, pinType, item.recordId); true
                                })
                            }
                            onMarkUnread?.let { add(CustomAccessibilityAction("Mark unread") { it(); true }) }
                            onMarkRead?.let { add(CustomAccessibilityAction("Mark read") { it(); true }) }
                            onMarkDone?.let { add(CustomAccessibilityAction("Complete task") { it(); true }) }
                        }
                    },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top,
            ) {
                if (checked != null) {
                    androidx.compose.material3.Checkbox(checked, onCheckedChange = null, enabled = !removed && onCheck != null)
                }
                // Leading unread dot + lightweight kind/status glyph.
                Row(
                    Modifier.padding(top = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(
                        Modifier.size(6.dp).background(if (item.isUnread) amb.primary else Color.Transparent, CircleShape)
                            .then(if (item.isUnread) Modifier.testTag(deckTag("unreadDot")) else Modifier),
                    )
                    when (item.kind) {
                        DeckActivity.Kind.TASK -> TaskStatusGlyph(item.taskState, size = 15.dp)
                        DeckActivity.Kind.CHAT -> Icon(Icons.Outlined.ChatBubbleOutline, null, Modifier.size(16.dp), tint = amb.mutedForeground)
                        DeckActivity.Kind.DOCUMENT -> Icon(Icons.Outlined.Description, null, Modifier.size(16.dp), tint = amb.mutedForeground)
                        DeckActivity.Kind.FILE -> Icon(Icons.Outlined.AttachFile, null, Modifier.size(16.dp), tint = amb.mutedForeground)
                    }
                }

                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            item.title,
                            Modifier.weight(1f),
                            fontSize = AmbType.subheadline,
                            fontWeight = if (item.isUnread) FontWeight.SemiBold else FontWeight.Medium,
                            color = amb.foreground,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            ChatTime.label(item.activityAt),
                            fontSize = AmbType.caption,
                            color = amb.mutedForeground,
                            maxLines = 1,
                        )
                    }

                    val preview = activityPreviewLine(item)
                    if (preview.isNotBlank()) {
                        Text(
                            preview,
                            fontSize = AmbType.footnote,
                            color = amb.secondaryForeground,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    // Compact metadata line: originating channel (on Workspace/Scope Deck), type/replies/state, active agent.
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        val meta = buildAnnotatedString {
                            var first = true
                            fun appendSegment(text: String, style: SpanStyle? = null) {
                                if (!first) withStyle(SpanStyle(color = amb.faint)) { append(" · ") }
                                first = false
                                if (style != null) withStyle(style) { append(text) } else append(text)
                            }
                            if (showChannelLabel && channelName != null) {
                                appendSegment(channelName, SpanStyle(color = amb.secondaryForeground, fontWeight = FontWeight.Medium))
                            }
                            when (item.kind) {
                                DeckActivity.Kind.CHAT -> {
                                    val countLabel = when {
                                        item.replyCount > 1 -> "${item.replyCount} replies"
                                        item.replyCount == 1 -> "1 reply"
                                        else -> "No replies"
                                    }
                                    appendSegment(countLabel)
                                }
                                DeckActivity.Kind.TASK -> {
                                    appendSegment("Task · ${item.subtitle}")
                                    item.assigneeName?.let { appendSegment(it) }
                                }
                                DeckActivity.Kind.DOCUMENT -> appendSegment("Document")
                                DeckActivity.Kind.FILE -> appendSegment("File")
                            }
                        }
                        Text(
                            meta,
                            fontSize = AmbType.caption,
                            color = amb.mutedForeground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (item.isWorking) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.testTag(deckTag("working")),
                            ) {
                                Icon(Icons.Outlined.AutoAwesome, null, Modifier.size(12.dp), tint = amb.primaryText)
                                Text(
                                    "${item.workingActorName ?: "Agent"} is working",
                                    fontSize = AmbType.caption,
                                    fontWeight = FontWeight.Medium,
                                    color = amb.primaryText,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    if (removed) AccessRemovedNote()
                }

                if (checked == null && hasAnyAction) {
                    IconButton(
                        onClick = onToggleExpand,
                        modifier = Modifier.testTag(deckTag("more")),
                    ) {
                        Icon(
                            Icons.Outlined.MoreHoriz,
                            contentDescription = "Actions for ${item.title}",
                            tint = if (expanded) amb.foreground else amb.mutedForeground,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            if (expanded && hasAnyAction) {
                FlowRow(
                    Modifier.fillMaxWidth().padding(start = 28.dp).testTag(deckTag("actions")),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (onDone != null || onMarkUnread != null) {
                        DeckQuickActionChip(
                            label = "Done",
                            contentDescription = "Done with this update",
                            icon = Icons.Outlined.Check,
                            enabled = onDone != null,
                            tag = deckTag("done.update"),
                            onClick = { onDone?.invoke() },
                        )
                    }
                    if (pinType != null && onSetPinned != null) {
                        DeckQuickActionChip(
                            label = if (pinned) "Unpin" else "Pin",
                            contentDescription = if (pinned) "Unpin ${item.title}" else "Pin ${item.title}",
                            icon = if (pinned) Icons.Filled.PushPin else Icons.Outlined.PushPin,
                            enabled = true,
                            tint = if (pinned) amb.primaryText else null,
                            tag = "deck.pin",
                            onClick = { onSetPinned(!pinned, pinType, item.recordId) },
                        )
                    }
                    if (onDone != null || onMarkUnread != null) {
                        DeckQuickActionChip(
                            label = "Mark unread",
                            contentDescription = "Mark unread",
                            icon = Icons.Outlined.MarkEmailUnread,
                            enabled = onMarkUnread != null,
                            tag = deckTag("markUnread"),
                            onClick = { onMarkUnread?.invoke() },
                        )
                    }
                    if (onMarkRead != null) {
                        DeckQuickActionChip(
                            label = "Mark read",
                            contentDescription = "Mark read",
                            icon = Icons.Outlined.Drafts,
                            enabled = true,
                            tag = deckTag("read"),
                            onClick = onMarkRead,
                        )
                    }
                    if (onMarkDone != null) {
                        DeckQuickActionChip(
                            label = "Complete task",
                            contentDescription = "Complete task",
                            icon = Icons.Outlined.CheckBox,
                            enabled = true,
                            tint = amb.success,
                            tag = deckTag("done"),
                            onClick = onMarkDone,
                        )
                    }
                    if (!item.isThread && convertConversation != null) {
                        DeckQuickActionChip(
                            label = "Open thread",
                            contentDescription = "Open thread",
                            icon = Icons.Outlined.ChatBubbleOutline,
                            enabled = !busy && !removed,
                            tag = deckTag("openThread"),
                            onClick = { run(convertConversation) },
                        )
                    }
                    if (!item.isThread && deleteConversation != null) {
                        DeckQuickActionChip(
                            label = "Delete",
                            contentDescription = "Delete message",
                            icon = Icons.Outlined.Delete,
                            enabled = !busy && !removed,
                            tint = amb.destructive,
                            tag = deckTag("deleteMessage"),
                            onClick = { deleting = true },
                        )
                    }
                }
            }

            if (busy) Text("Opening conversation…", fontSize = AmbType.caption, color = amb.mutedForeground, modifier = Modifier.padding(start = 28.dp))
            error?.let { Text(it, Modifier.padding(start = 28.dp).testTag(deckTag("conversationError")), fontSize = AmbType.caption, color = amb.destructive) }
        }
        HorizontalDivider(thickness = 0.5.dp, color = amb.border)
    }

    if (deleting && deleteConversation != null) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text("Delete message?") },
            text = { Text("This removes the message for everyone in the channel.") },
            confirmButton = { TextButton(destructive = true, onClick = { deleting = false; run(deleteConversation) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text("Cancel") } },
        )
    }
}

private fun activityPreviewLine(item: DeckActivity.Item): String = when (item.kind) {
    DeckActivity.Kind.CHAT -> {
        val body = item.subtitle.ifBlank { item.reason }
        item.latestSenderName?.takeIf { it.isNotBlank() && body.isNotBlank() }?.let { "$it: $body" } ?: body
    }
    DeckActivity.Kind.TASK -> item.latestCommentBody ?: DeckActivity.updateLine(item)
    DeckActivity.Kind.DOCUMENT -> item.latestCommentBody ?: DeckActivity.updateLine(item)
    DeckActivity.Kind.FILE -> {
        val rawSub = item.fileContentType?.substringAfterLast('/')?.substringBefore(';')?.trim()
        val typeShort = when {
            rawSub.isNullOrBlank() -> null
            rawSub.contains("excalidraw", ignoreCase = true) -> "Excalidraw"
            rawSub == "plain" -> "TXT"
            rawSub == "octet-stream" -> null
            rawSub.startsWith("vnd.", ignoreCase = true) -> rawSub.removePrefix("vnd.").substringBefore('+').uppercase().take(12)
            else -> rawSub.uppercase().take(12)
        }
        val size = DeckActivity.formatFileSize(item.fileSizeBytes)
        val spec = listOfNotNull(typeShort, size).joinToString(", ").takeIf { it.isNotBlank() }
        val desc = item.subtitle.takeIf { it.isNotBlank() && it != "File" && it != item.fileContentType }
        listOfNotNull(item.reason.takeIf { it.isNotBlank() }, desc, spec).joinToString(" · ")
    }
}

@Composable
private fun DeckQuickActionChip(
    label: String,
    contentDescription: String,
    icon: ImageVector,
    enabled: Boolean,
    tag: String,
    tint: Color? = null,
    onClick: () -> Unit,
) {
    val amb = Amb.colors
    val shape = RoundedCornerShape(Amb.radiusControl)
    val fg = when {
        !enabled -> amb.mutedForeground.copy(alpha = 0.45f)
        tint != null -> tint
        else -> amb.foreground
    }
    Row(
        Modifier.heightIn(min = Amb.touchTarget)
            .background(amb.raised, shape)
            .border(0.8.dp, amb.borderStrong, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription }
            .testTag(tag)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(15.dp))
        Text(label, fontSize = AmbType.caption, fontWeight = FontWeight.Medium, color = fg, maxLines = 1)
    }
}

/** Segmented shortcut control for All / Unread / Mine. */
@Composable
internal fun DeckScopeSegments(
    selectedScope: DeckActivity.FilterScope,
    onSelect: (DeckActivity.FilterScope) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val amb = Amb.colors
    val outerShape = RoundedCornerShape(Amb.radiusControl)
    Row(
        modifier.background(amb.muted, outerShape).border(0.8.dp, amb.border, outerShape).padding(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DeckActivity.FilterScope.entries.forEach { option ->
            val on = option == selectedScope
            Box(
                Modifier.defaultMinSize(minWidth = if (compact) 48.dp else 0.dp, minHeight = if (compact) 48.dp else 36.dp)
                    .background(if (on) amb.raised else Color.Transparent, RoundedCornerShape(4.dp))
                    .then(if (on) Modifier.border(0.5.dp, amb.borderStrong, RoundedCornerShape(4.dp)) else Modifier)
                    .clickable(role = Role.Tab) { onSelect(option) }
                    .semantics { selected = on; contentDescription = "Filter ${option.label}" }
                    .testTag("deck.scope.${option.wire}")
                    .padding(horizontal = if (compact) 6.dp else 12.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    option.label,
                    fontSize = AmbType.caption,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (on) amb.foreground else amb.secondaryForeground,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * Filter dropdown button (`Everything · 5 days ▾` / `☷`) matching the Show types + From window popover.
 */
@Composable
internal fun DeckFilterDropdownButton(
    kinds: Set<DeckActivity.Kind>,
    windowed: Boolean,
    typeCounts: Map<DeckActivity.Kind, Int>,
    onToggleKind: (DeckActivity.Kind) -> Unit,
    onSetWindowed: (Boolean) -> Unit,
    compact: Boolean,
    onSelect: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val amb = Amb.colors
    var open by remember { mutableStateOf(false) }
    val allKinds = kinds.size == DeckActivity.Kind.entries.size
    val summary = when {
        kinds.isEmpty() -> "Nothing"
        allKinds -> "Everything"
        kinds.size == 1 -> kindPluralLabel(kinds.first())
        else -> "${kinds.size} types"
    }
    val windowLabel = if (windowed) "5 days" else "All"
    val shape = RoundedCornerShape(Amb.radiusControl)

    Box(modifier) {
        Row(
            Modifier.heightIn(min = Amb.touchTarget)
                .background(if (!allKinds || !windowed) amb.selectedFill else amb.muted, shape)
                .border(0.8.dp, amb.border, shape)
                .clickable(role = Role.Button) { open = true }
                .semantics { contentDescription = "Activity filter: $summary, $windowLabel" }
                .testTag("deck.filter.button")
                .defaultMinSize(minWidth = Amb.touchTarget)
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
        ) {
            Icon(Icons.Outlined.FilterList, contentDescription = null, tint = amb.secondaryForeground, modifier = Modifier.size(16.dp))
            if (!compact) {
                Text(summary, fontSize = AmbType.caption, fontWeight = FontWeight.Medium, color = amb.foreground, maxLines = 1)
                Text("· $windowLabel", fontSize = AmbType.caption, color = amb.mutedForeground, maxLines = 1)
                Icon(Icons.Outlined.KeyboardArrowDown, contentDescription = null, tint = amb.mutedForeground, modifier = Modifier.size(16.dp))
            } else if (!allKinds || !windowed) {
                Text(if (!windowed) "All" else "${kinds.size}", fontSize = AmbType.caption, fontWeight = FontWeight.SemiBold, color = amb.foreground, maxLines = 1)
            }
        }

        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            modifier = Modifier.background(amb.raised).testTag("deck.filter.menu"),
        ) {
            Text(
                "Show",
                fontSize = AmbType.caption2,
                fontWeight = FontWeight.SemiBold,
                color = amb.mutedForeground,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            )
            DeckActivity.Kind.entries.forEach { kind ->
                val checked = kind in kinds
                val count = typeCounts[kind] ?: 0
                DropdownMenuItem(
                    modifier = Modifier.testTag("deck.filter.type.${kind.wire}"),
                    text = {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(Modifier.width(16.dp), contentAlignment = Alignment.Center) {
                                if (checked) Icon(Icons.Outlined.Check, null, Modifier.size(15.dp), tint = amb.primaryText)
                            }
                            Icon(deckKindIcon(kind), null, Modifier.size(16.dp), tint = amb.mutedForeground)
                            Text(kindPluralLabel(kind), Modifier.weight(1f), fontSize = AmbType.footnote, color = amb.foreground)
                            Text("$count", fontSize = AmbType.caption, color = amb.mutedForeground)
                        }
                    },
                    onClick = { onToggleKind(kind) },
                )
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp), color = amb.border)
            Text(
                "From",
                fontSize = AmbType.caption2,
                fontWeight = FontWeight.SemiBold,
                color = amb.mutedForeground,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            )
            DropdownMenuItem(
                modifier = Modifier.testTag("deck.filter.window.5d"),
                text = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.width(16.dp), contentAlignment = Alignment.Center) {
                            if (windowed) Icon(Icons.Outlined.Check, null, Modifier.size(15.dp), tint = amb.primaryText)
                        }
                        Text("Last ${DeckActivity.WINDOW_DAYS} days", fontSize = AmbType.footnote, color = amb.foreground)
                    }
                },
                onClick = { onSetWindowed(true); open = false },
            )
            DropdownMenuItem(
                modifier = Modifier.testTag("deck.filter.window.all"),
                text = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.width(16.dp), contentAlignment = Alignment.Center) {
                            if (!windowed) Icon(Icons.Outlined.Check, null, Modifier.size(15.dp), tint = amb.primaryText)
                        }
                        Text("All activity", fontSize = AmbType.footnote, color = amb.foreground)
                    }
                },
                onClick = { onSetWindowed(false); open = false },
            )
            if (onSelect != null) {
                androidx.compose.material3.HorizontalDivider()
                DropdownMenuItem(
                    modifier = Modifier.testTag("deck.filter.select"),
                    text = { Text("Select [ ]", fontSize = AmbType.footnote, color = amb.foreground) },
                    onClick = { open = false; onSelect() },
                )
            }
        }
    }
}

private fun kindPluralLabel(kind: DeckActivity.Kind): String = when (kind) {
    DeckActivity.Kind.CHAT -> "Threads"
    DeckActivity.Kind.TASK -> "Tasks"
    DeckActivity.Kind.DOCUMENT -> "Docs"
    DeckActivity.Kind.FILE -> "Files"
}

/** Compact flat search input for Workspace Deck and Channel Deck. */
@Composable
internal fun UnifiedDeckSearchField(
    value: String,
    placeholder: String,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val amb = Amb.colors
    val shape = RoundedCornerShape(Amb.radiusControl)
    BasicTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        textStyle = TextStyle(color = amb.foreground, fontSize = AmbType.footnote),
        cursorBrush = SolidColor(amb.primary),
        modifier = modifier.heightIn(min = Amb.touchTarget)
            .semantics { contentDescription = placeholder }
            .testTag(deckTag("search")),
        decorationBox = { inner ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = if (compact) 48.dp else 38.dp)
                    .background(amb.muted, shape)
                    .border(0.8.dp, amb.border, shape)
                    .padding(horizontal = if (compact) 6.dp else 10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!compact || value.isEmpty()) Icon(Icons.Outlined.Search, null, Modifier.size(16.dp), tint = amb.mutedForeground)
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty()) Text(placeholder, fontSize = AmbType.footnote, color = amb.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    inner()
                }
                if (value.isNotEmpty()) {
                    Box(
                        Modifier.size(28.dp).clickable { onChange("") }.semantics { contentDescription = "Clear search" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Outlined.Close, null, Modifier.size(14.dp), tint = amb.mutedForeground)
                    }
                }
            }
        },
    )
}

/** Day section heading inside the flat activity list ("Today", "Yesterday", "Friday"). */
@Composable
internal fun ActivityDayHeading(label: String) {
    Text(
        label,
        fontSize = AmbType.caption,
        fontWeight = FontWeight.Medium,
        color = Amb.colors.mutedForeground,
        modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 4.dp, start = 4.dp).testTag("deck.day.$label"),
    )
}

/**
 * Quiet state when a Workspace or Channel has no activity matching the active filters/5-day window.
 * Offers older activity and starting a new thread so quiet channels remain immediately useful.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DeckQuietState(
    message: String,
    canShowAllActivity: Boolean,
    onShowAllActivity: () -> Unit,
    onNewThread: (() -> Unit)?,
) {
    val amb = Amb.colors
    Column(
        Modifier.fillMaxWidth().padding(vertical = 24.dp, horizontal = 8.dp).testTag("deck.quiet"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(message, fontSize = AmbType.footnote, color = amb.mutedForeground)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (canShowAllActivity) {
                OutlinedButton(onClick = onShowAllActivity, modifier = Modifier.testTag("deck.quiet.allActivity")) {
                    Text("Show all activity")
                }
            }
            if (onNewThread != null) {
                Button(onClick = onNewThread, modifier = Modifier.testTag("deck.quiet.newThread")) {
                    Text("New thread")
                }
            }
        }
    }
}
