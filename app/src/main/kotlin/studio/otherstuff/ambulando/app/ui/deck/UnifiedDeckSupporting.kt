package studio.otherstuff.ambulando.app.ui.deck

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Tag
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.app.ui.chat.ChatTime
import studio.otherstuff.ambulando.app.ui.nav.LocalAppServices
import studio.otherstuff.ambulando.app.ui.nav.ScreenScope
import studio.otherstuff.ambulando.app.ui.nav.WorkRoute
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.app.ui.theme.IconButton
import studio.otherstuff.ambulando.app.ui.theme.OutlinedButton
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import studio.otherstuff.ambulando.core.deck.DeckActivity
import studio.otherstuff.ambulando.core.goals.Goal
import studio.otherstuff.ambulando.core.goals.GoalDocument
import studio.otherstuff.ambulando.core.goals.GoalFormat
import studio.otherstuff.ambulando.core.goals.GoalsSpaceState
import studio.otherstuff.ambulando.core.store.PinnedItem
import studio.otherstuff.ambulando.core.surfaces.CanvasRecord
import studio.otherstuff.ambulando.core.surfaces.PinRecord
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Which supporting section sheet is currently open on compact phones. */
internal enum class DeckSupportingSheet { GOALS, PINNED, ACTIVE, CANVASES }

/** View model snapshot for the Workspace Deck's Goals supporting section. */
@Immutable
data class DeckGoalsModel(
    val focus: List<GoalDocument> = emptyList(),
    val loaded: Boolean = true,
    val ready: Boolean = false,
    val error: String? = null,
    val moveError: String? = null,
    val moving: Boolean = false,
    val canCreate: Boolean = false,
    val setupBanner: (@Composable () -> Unit)? = null,
    val onNewGoal: () -> Unit = {},
    val onAllGoals: () -> Unit = {},
    val onOpenGoal: (String) -> Unit = {},
    val onMoveGoal: (String, Int) -> Unit = { _, _ -> },
)

/**
 * Compact mobile row of supporting controls with live counts:
 * - Workspace Deck: `Goals N`, `Pinned N`, `Active N` (+ `Canvases N` when canvas flag is enabled).
 * - Channel Deck: `Pinned N`, `In progress N`.
 */
@Composable
internal fun DeckSupportingPills(
    isWorkspaceDeck: Boolean,
    goalsCount: Int?,
    pinnedCount: Int,
    inProgressCount: Int,
    canvasCount: Int?,
    onOpenSheet: (DeckSupportingSheet) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth()
            .then(if (isWorkspaceDeck) Modifier.horizontalScroll(rememberScrollState()) else Modifier.height(IntrinsicSize.Min))
            .testTag("deck.supporting.bar"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isWorkspaceDeck && goalsCount != null) {
            DeckCountPill("Goals", goalsCount, "deck.pill.goals") { onOpenSheet(DeckSupportingSheet.GOALS) }
        }
        val pill = if (isWorkspaceDeck) Modifier else Modifier.weight(1f).fillMaxHeight()
        DeckCountPill("Pinned", pinnedCount, "deck.pill.pinned", modifier = pill) { onOpenSheet(DeckSupportingSheet.PINNED) }
        DeckCountPill(
            label = if (isWorkspaceDeck) "Active" else "In progress",
            count = inProgressCount,
            tag = "deck.pill.active",
            accentCount = inProgressCount > 0,
            modifier = pill,
        ) { onOpenSheet(DeckSupportingSheet.ACTIVE) }
        if (isWorkspaceDeck && canvasCount != null) {
            DeckCountPill("Canvases", canvasCount, "deck.pill.canvas") { onOpenSheet(DeckSupportingSheet.CANVASES) }
        }
    }
}

@Composable
private fun DeckCountPill(
    label: String,
    count: Int,
    tag: String,
    accentCount: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val amb = Amb.colors
    val shape = RoundedCornerShape(Amb.radiusControl)
    Row(
        modifier.heightIn(min = Amb.touchTarget)
            .background(amb.muted, shape)
            .border(0.8.dp, amb.border, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "$label, $count" }
            .testTag(tag)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        Text(label, Modifier.weight(1f, fill = false), fontSize = AmbType.footnote, fontWeight = FontWeight.Medium, color = amb.foreground)
        Text(
            "$count",
            fontSize = AmbType.caption,
            fontWeight = FontWeight.SemiBold,
            color = if (accentCount) amb.primaryText else amb.secondaryForeground,
            maxLines = 1,
        )
    }
}

/**
 * Goals supporting section (wide column or mobile bottom sheet): compact flat list with checkpoint dots +
 * readable "2 of 5 checkpoints", target/overdue date indication, focus reorder menu, + New goal and All goals.
 */
@Composable
internal fun DeckGoalsSection(
    goals: DeckGoalsModel,
    today: LocalDate = LocalDate.now(),
    modifier: Modifier = Modifier,
) {
    val amb = Amb.colors
    var expandedAll by remember { mutableStateOf(false) }
    val visible = if (expandedAll) goals.focus else goals.focus.take(4)

    Column(modifier.fillMaxWidth().testTag("deck.goals.section"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                "Goals",
                fontSize = AmbType.subheadline,
                fontWeight = FontWeight.SemiBold,
                color = amb.foreground,
                modifier = Modifier.weight(1f).semantics { heading() }.testTag("home.goals.title"),
            )
            if (goals.ready) {
                TextButton(onClick = goals.onNewGoal, enabled = goals.canCreate, modifier = Modifier.testTag("home.goals.new")) {
                    Text("+ New goal", fontSize = AmbType.caption)
                }
            }
            TextButton(onClick = goals.onAllGoals, modifier = Modifier.testTag("home.goals.all")) {
                Text("All goals", fontSize = AmbType.caption, color = amb.mutedForeground)
            }
        }

        goals.error?.let { Text(it, color = amb.destructive, fontSize = AmbType.caption, modifier = Modifier.testTag("home.goals.error")) }
        goals.moveError?.let { Text(it, color = amb.destructive, fontSize = AmbType.caption, modifier = Modifier.testTag("home.goals.moveError")) }
        goals.setupBanner?.invoke()
        if (!goals.loaded && goals.error == null) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("home.goals.loading"))

        if (goals.ready && goals.loaded && goals.focus.isEmpty()) {
            Column(Modifier.padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("No active goals yet.", fontSize = AmbType.footnote, color = amb.mutedForeground, modifier = Modifier.testTag("home.goals.empty"))
                if (goals.canCreate) {
                    OutlinedButton(onClick = goals.onNewGoal, modifier = Modifier.testTag("home.goals.emptyNew")) {
                        Text("New goal")
                    }
                }
            }
        } else {
            visible.forEachIndexed { index, doc ->
                DeckGoalRow(
                    doc = doc,
                    index = index,
                    count = goals.focus.size,
                    enabled = goals.canCreate && !goals.moving,
                    today = today,
                    onOpen = { goals.onOpenGoal(doc.id) },
                    onMove = { to -> goals.onMoveGoal(doc.id, to) },
                )
                if (index < visible.lastIndex) HorizontalDivider(thickness = 0.5.dp, color = amb.border)
            }
            if (goals.focus.size > 4) {
                TextButton(onClick = { expandedAll = !expandedAll }, modifier = Modifier.testTag("home.goals.more")) {
                    Text(if (expandedAll) "Show fewer goals" else "Show all ${goals.focus.size} goals", fontSize = AmbType.caption, color = amb.mutedForeground)
                }
            }
        }
    }
}

@Composable
private fun DeckGoalRow(
    doc: GoalDocument,
    index: Int,
    count: Int,
    enabled: Boolean,
    today: LocalDate,
    onOpen: () -> Unit,
    onMove: (Int) -> Unit,
) {
    val amb = Amb.colors
    val goal = doc.goal
    var menu by remember { mutableStateOf(false) }
    val targetDate = remember(goal.targetDate) { goal.targetDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() } }
    val overdue = targetDate != null && targetDate.isBefore(today)
    val shortTarget = remember(goal.targetDate, today) { GoalFormat.short(goal.targetDate, today) }
    val progressShort = when (goal.checkpoints.size) {
        0 -> "No checkpoints yet"
        else -> "${goal.reachedCount} of ${goal.checkpoints.size} checkpoint${if (goal.checkpoints.size == 1) "" else "s"}"
    }

    Row(
        Modifier.fillMaxWidth()
            .clickable(role = Role.Button, onClickLabel = "Open goal", onClick = onOpen)
            .padding(vertical = 8.dp)
            .testTag("home.goal.${doc.id}"),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    goal.name,
                    fontSize = AmbType.footnote,
                    fontWeight = FontWeight.SemiBold,
                    color = amb.foreground,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).testTag("home.goal.name"),
                )
                CompactCheckpointDots(goal)
            }
            val meta = buildAnnotatedString {
                append(progressShort)
                if (shortTarget != null) {
                    append(" · ")
                    if (overdue) {
                        withStyle(SpanStyle(color = amb.warning, fontWeight = FontWeight.Medium)) {
                            append("target passed $shortTarget")
                        }
                    } else {
                        append("due $shortTarget")
                    }
                }
            }
            Text(meta, fontSize = AmbType.caption, color = amb.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (enabled && count > 1) {
            Box {
                IconButton(onClick = { menu = true }, modifier = Modifier.testTag("home.goal.menu")) {
                    Icon(Icons.Outlined.MoreVert, "Reorder ${goal.name}", tint = amb.mutedForeground, modifier = Modifier.size(16.dp))
                }
                DropdownMenu(menu, { menu = false }) {
                    if (index > 0) DropdownMenuItem({ Text("Move to top") }, { menu = false; onMove(0) }, modifier = Modifier.testTag("home.goal.top"))
                    if (index > 0) DropdownMenuItem({ Text("Move up") }, { menu = false; onMove((index - 1).coerceAtLeast(0)) }, modifier = Modifier.testTag("home.goal.up"))
                    if (index < count - 1) DropdownMenuItem({ Text("Move down") }, { menu = false; onMove((index + 1).coerceAtMost(count - 1)) }, modifier = Modifier.testTag("home.goal.down"))
                }
            }
        }
    }
}

@Composable
private fun CompactCheckpointDots(goal: Goal) {
    val amb = Amb.colors
    val shown = goal.checkpoints.take(6)
    if (shown.isEmpty()) return
    Row(
        Modifier.clearAndSetSemantics { contentDescription = GoalFormat.progress(goal) }.testTag("home.goal.dots"),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        shown.forEach { cp ->
            Box(
                Modifier.size(6.dp).then(
                    if (cp.reached) Modifier.background(amb.primary, CircleShape)
                    else Modifier.border(1.2.dp, amb.mutedForeground, CircleShape),
                ),
            )
        }
        if (goal.checkpoints.size > shown.size) {
            Text("+${goal.checkpoints.size - shown.size}", fontSize = 10.sp, color = amb.mutedForeground)
        }
    }
}

/**
 * Pinned supporting section for both Workspace Deck (`Pinned`) and Channel Deck (`Pinned here`).
 * Retains full tap-to-open, drag/Alt+key/TalkBack reorder, unpin in Edit mode, saving progress and retry/discard.
 */
@Composable
internal fun DeckPinnedSection(
    title: String,
    items: List<PinnedItem>,
    pins: PinsSnapshot,
    screen: ScreenScope,
    intents: DeckIntents,
    channelLabels: Map<String, String>,
    allowReorder: Boolean,
    pinCurrentChannelAction: Pair<Boolean, () -> Unit>? = null,
    onItemOpened: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val amb = Amb.colors
    val services = LocalAppServices.current
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var moving by remember { mutableStateOf(false) }
    var preview by remember(items) { mutableStateOf(items) }
    val currentRows by rememberUpdatedState(preview)
    val reorderEnabled = allowReorder && !moving && pins.orderWrite == null && pins.pending.isEmpty()

    fun saveOrder(target: PinnedItem, before: PinnedItem?) {
        moving = true
        scope.launch {
            intents.movePin(target.pin, before?.pin).onFailure { error = it.message }
            moving = false
            preview = items
        }
    }

    val bounds = remember { mutableMapOf<String, Rect>() }
    var dragging by remember { mutableStateOf<String?>(null) }
    var beforeId by remember { mutableStateOf<String?>(null) }

    Column(modifier.fillMaxWidth().testTag("deck.pinned.section"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                title,
                fontSize = AmbType.subheadline,
                fontWeight = FontWeight.SemiBold,
                color = amb.foreground,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            if (preview.isNotEmpty()) {
                TextButton(onClick = { editing = !editing }, modifier = Modifier.testTag("deck.pinned.edit")) {
                    Text(if (editing) "Done" else "Edit", fontSize = AmbType.caption, color = amb.mutedForeground)
                }
            }
        }

        error?.let { msg ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(msg, Modifier.weight(1f), fontSize = AmbType.caption, color = amb.destructive)
                TextButton(onClick = { error = null }) { Text("Dismiss", fontSize = AmbType.caption) }
            }
        }
        pins.orderWrite?.takeIf { !it.isPending }?.let { write ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(write.lastError ?: "Pin order not saved", fontSize = AmbType.caption, color = amb.warning)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { intents.retryPinWrite(write.id) }) { Text("Retry move", fontSize = AmbType.caption) }
                    TextButton(onClick = { intents.discardPinWrite(write.id) }) { Text("Discard move", fontSize = AmbType.caption) }
                }
            }
        }

        if (preview.isEmpty()) {
            Column(Modifier.padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("No pinned items yet.", fontSize = AmbType.footnote, color = amb.mutedForeground, modifier = Modifier.testTag("deck.pinned.empty"))
                pinCurrentChannelAction?.let { (isPinned, toggle) ->
                    if (!isPinned) {
                        TextButton(onClick = toggle, modifier = Modifier.testTag("deck.pinned.pinChannel")) {
                            Text("Pin this channel", fontSize = AmbType.caption)
                        }
                    }
                }
            }
        } else {
            preview.forEachIndexed { idx, row ->
                val rowTitle = if (row.pin.resourceType == PinRecord.ResourceType.CHANNEL && row.title != null)
                    channelLabels[row.pin.resourceId] ?: row.title else row.title
                val displayTitle = rowTitle ?: unavailablePinTitle(row.pin.resourceType.wire)
                var distance by remember(row.id) { mutableFloatStateOf(0f) }
                val contentTop = remember(row.id) { floatArrayOf(0f) }
                fun moveBy(offset: Int): Boolean {
                    val index = currentRows.indexOfFirst { it.id == row.id }
                    val destination = (index + offset).coerceIn(0, currentRows.lastIndex)
                    if (!reorderEnabled || index < 0 || index == destination) return false
                    val reordered = currentRows.toMutableList().apply { add(destination, removeAt(index)) }
                    saveOrder(row, reordered.getOrNull(destination + 1))
                    return true
                }
                val isDragging = dragging == row.id
                val insertionAbove = dragging != null && beforeId == row.id
                val insertionBelow = dragging != null && beforeId == null && row.id == preview.lastOrNull()?.id

                Row(
                    Modifier.fillMaxWidth()
                        .testTag("pin.row.${row.pin.resourceId}")
                        .onGloballyPositioned { bounds[row.id] = it.boundsInRoot() }
                        .zIndex(if (isDragging) 1f else 0f)
                        .drawWithContent {
                            drawContent()
                            val y = if (insertionAbove) 0f else size.height
                            if (insertionAbove || insertionBelow) {
                                drawLine(amb.primary.copy(alpha = 0.7f), Offset(0f, y), Offset(size.width, y), 2.dp.toPx())
                            }
                        }
                        .graphicsLayer { translationY = distance; alpha = if (isDragging) 0.8f else 1f },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        Modifier.weight(1f)
                            .heightIn(min = 44.dp)
                            .testTag("pin.drag.${row.pin.resourceId}")
                            .onGloballyPositioned { contentTop[0] = it.boundsInRoot().top }
                            .semantics {
                                if (reorderEnabled) customActions = listOf(
                                    CustomAccessibilityAction("Move up") { moveBy(-1) },
                                    CustomAccessibilityAction("Move down") { moveBy(1) },
                                    CustomAccessibilityAction("Move to start") { moveBy(-currentRows.size) },
                                    CustomAccessibilityAction("Move to end") { moveBy(currentRows.size) },
                                )
                            }
                            .onPreviewKeyEvent { event ->
                                if (event.type != KeyEventType.KeyDown || !event.isAltPressed) false
                                else when (event.key) {
                                    Key.DirectionUp -> moveBy(-1)
                                    Key.DirectionDown -> moveBy(1)
                                    Key.MoveHome -> moveBy(-currentRows.size)
                                    Key.MoveEnd -> moveBy(currentRows.size)
                                    else -> false
                                }
                            }
                            .pointerInput(row, reorderEnabled) {
                                if (reorderEnabled) {
                                    var fingerY = 0f
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = { start ->
                                            distance = 0f
                                            fingerY = contentTop[0] + start.y
                                            dragging = row.id
                                            beforeId = currentRows.getOrNull(currentRows.indexOfFirst { it.id == row.id } + 1)?.id
                                        },
                                        onDragCancel = { dragging = null; distance = 0f },
                                        onDragEnd = {
                                            val anchor = currentRows.firstOrNull { it.id == beforeId }
                                            val reordered = currentRows.filter { it.id != row.id }.toMutableList()
                                            val destination = anchor?.let { reordered.indexOf(it) } ?: reordered.size
                                            reordered.add(destination, row)
                                            if (reordered != currentRows) { preview = reordered; saveOrder(row, anchor) }
                                            dragging = null
                                            distance = 0f
                                        },
                                        onDrag = { change, drag ->
                                            change.consume()
                                            distance += drag.y
                                            fingerY += drag.y
                                            beforeId = currentRows.firstOrNull { candidate ->
                                                candidate.id != row.id && bounds[candidate.id]?.let { fingerY < it.center.y } == true
                                            }?.id
                                        },
                                    )
                                }
                            }
                            .clickable(role = Role.Button) {
                                val id = row.pin.resourceId
                                onItemOpened()
                                when (row.pin.resourceType.wire) {
                                    "task" -> services.open(WorkRoute.Task(screen.workspaceId, id))
                                    "document" -> services.open(WorkRoute.Doc(screen.workspaceId, id))
                                    "file" -> services.open(WorkRoute.File(screen.workspaceId, id))
                                    "thread" -> services.open(WorkRoute.Thread(screen.workspaceId, row.channelId, id))
                                    "channel" -> intents.openInChat(id)
                                }
                            }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            when (row.pin.resourceType.wire) {
                                "file" -> Icons.Outlined.AttachFile
                                "task" -> Icons.Outlined.TaskAlt
                                "document" -> Icons.Outlined.Description
                                "channel" -> Icons.Outlined.Tag
                                else -> Icons.Outlined.ChatBubbleOutline
                            },
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = amb.mutedForeground,
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                displayTitle,
                                fontSize = AmbType.footnote,
                                fontWeight = FontWeight.Medium,
                                color = if (row.title == null) amb.mutedForeground else amb.foreground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (row.accessRemoved) AccessRemovedNote()
                        }
                        if (pins.isSaving(row.pin.resourceType, row.pin.resourceId)) {
                            CircularProgressIndicator(Modifier.size(14.dp).semantics { contentDescription = "Saving pin" }, strokeWidth = 1.5.dp)
                        } else if (!editing) {
                            Text(
                                pinTypeLabel(row.pin.resourceType),
                                fontSize = AmbType.caption,
                                color = amb.mutedForeground,
                                maxLines = 1,
                            )
                        }
                    }
                    if (editing) {
                        PinButton(row.pin.resourceType, row.pin.resourceId, displayTitle, pins, onSetPinned = {
                            intents.setPinned(it, row.pin.resourceType, row.pin.resourceId)
                        })
                    }
                }
                if (idx < preview.lastIndex) HorizontalDivider(thickness = 0.5.dp, color = amb.border)
            }
        }
    }
}

private fun pinTypeLabel(type: PinRecord.ResourceType): String = when (type) {
    PinRecord.ResourceType.CHANNEL -> "Channel"
    PinRecord.ResourceType.THREAD -> "Thread"
    PinRecord.ResourceType.TASK -> "Task"
    PinRecord.ResourceType.DOCUMENT -> "Doc"
    PinRecord.ResourceType.FILE -> "File"
}

private fun unavailablePinTitle(type: String): String = when (type) {
    "thread" -> "Conversation not on this device"
    "task" -> "Task not on this device"
    "document" -> "Document not on this device"
    "file" -> "File not on this device"
    else -> "Channel not available"
}

/**
 * Bounded In progress supporting section for both Workspace Deck and Channel Deck:
 * - Shows total count in heading (`In progress  18`) + `View all →` button opening the full Kanban board.
 * - Shows at most 5 visible tasks ordered by most recent meaningful activity, independent of the 5-day feed window.
 * - Distinguishes genuinely active agent work (`isAgentWorking`) from ordinary In Progress tasks.
 */
@Composable
internal fun DeckInProgressSection(
    summary: DeckActivity.InProgressSummary,
    onOpenTask: (String) -> Unit,
    onViewAllKanban: () -> Unit,
    now: Long = System.currentTimeMillis(),
    modifier: Modifier = Modifier,
) {
    val amb = Amb.colors
    val shown = summary.items.take(DeckActivity.IN_PROGRESS_LIMIT)

    Column(modifier.fillMaxWidth().testTag("deck.inProgress.section"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                "In progress",
                fontSize = AmbType.subheadline,
                fontWeight = FontWeight.SemiBold,
                color = amb.foreground,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                "${summary.totalCount}",
                fontSize = AmbType.caption,
                fontWeight = FontWeight.Medium,
                color = amb.mutedForeground,
                modifier = Modifier.weight(1f).testTag("deck.inProgress.count"),
            )
            TextButton(onClick = onViewAllKanban, modifier = Modifier.testTag("deck.inProgress.viewAll")) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("View all", fontSize = AmbType.caption, color = amb.primaryText)
                    Icon(Icons.AutoMirrored.Outlined.ArrowForward, contentDescription = null, tint = amb.primaryText, modifier = Modifier.size(13.dp))
                }
            }
        }

        if (shown.isEmpty()) {
            Text(
                "Nothing currently in progress.",
                fontSize = AmbType.footnote,
                color = amb.mutedForeground,
                modifier = Modifier.padding(vertical = 4.dp).testTag("deck.inProgress.empty"),
            )
        } else {
            shown.forEachIndexed { idx, task ->
                Row(
                    Modifier.fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .clickable(role = Role.Button) { onOpenTask(task.taskId) }
                        .padding(vertical = 7.dp)
                        .testTag("deck.inProgress.row.${task.taskId}"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (task.isAgentWorking) {
                        Box(
                            Modifier.size(18.dp).background(amb.accent, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Outlined.AutoAwesome, contentDescription = "Agent active", tint = amb.primaryText, modifier = Modifier.size(11.dp))
                        }
                    } else {
                        TaskStatusGlyph(task.state, size = 15.dp)
                    }
                    Text(
                        task.title,
                        Modifier.weight(1f),
                        fontSize = AmbType.footnote,
                        fontWeight = FontWeight.Medium,
                        color = amb.foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val timeLabel = if (task.isAgentWorking) "now" else compactAgeLabel(task.activityAt, now)
                    val trailing = listOfNotNull(task.actorName?.substringBefore(' '), timeLabel.takeIf { it.isNotBlank() }).joinToString(" · ")
                    if (trailing.isNotBlank()) {
                        Text(
                            trailing,
                            fontSize = AmbType.caption,
                            color = if (task.isAgentWorking) amb.primaryText else amb.mutedForeground,
                            maxLines = 1,
                        )
                    }
                }
                if (idx < shown.lastIndex) HorizontalDivider(thickness = 0.5.dp, color = amb.border)
            }
        }
    }
}

private fun compactAgeLabel(iso: String, now: Long): String {
    val at = runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull() ?: return ""
    val diffSec = ((now - at) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60L -> "now"
        diffSec < 3600L -> "${diffSec / 60L}m"
        diffSec < 86400L -> "${diffSec / 3600L}h"
        diffSec < 7L * 86400L -> "${diffSec / 86400L}d"
        else -> ChatTime.label(iso)
    }
}

/** Canvases supporting section (shown only when workspace canvas feature flag is enabled). */
@Composable
internal fun DeckCanvasesSection(
    canvases: List<CanvasRecord>,
    removed: Set<String>,
    onOpenCanvas: (String) -> Unit,
    onCreateCanvas: suspend (String) -> Result<String>,
    modifier: Modifier = Modifier,
) {
    val amb = Amb.colors
    val scope = rememberCoroutineScope()
    var creating by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    if (creating) {
        AlertDialog(
            onDismissRequest = { creating = false },
            title = { Text("New canvas") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Everyone in the workspace can see it.")
                    OutlinedTextField(title, { title = it }, singleLine = true, label = { Text("Title") }, modifier = Modifier.testTag("canvas.new.title"))
                }
            },
            confirmButton = {
                TextButton(enabled = title.isNotBlank() && !working, modifier = Modifier.testTag("canvas.new.create"), onClick = {
                    creating = false; working = true
                    scope.launch {
                        onCreateCanvas(title).onSuccess(onOpenCanvas).onFailure { error = it.message ?: "Canvas not created" }
                        working = false
                    }
                }) { Text("Create") }
            },
            dismissButton = { TextButton(onClick = { creating = false }) { Text("Cancel") } },
        )
    }

    Column(modifier.fillMaxWidth().testTag("deck.canvases.section"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Canvases",
                fontSize = AmbType.subheadline,
                fontWeight = FontWeight.SemiBold,
                color = amb.foreground,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            IconButton(onClick = { title = ""; creating = true }, enabled = !working, modifier = Modifier.testTag("canvas.new")) {
                if (working) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                else Icon(Icons.Filled.Add, "New canvas", modifier = Modifier.size(18.dp))
            }
        }
        error?.let { Text("Canvas not created: $it", fontSize = AmbType.caption, color = amb.destructive) }
        if (canvases.isEmpty()) {
            Text("No canvases yet.", fontSize = AmbType.footnote, color = amb.mutedForeground)
        } else {
            canvases.forEachIndexed { idx, canvas ->
                Row(
                    Modifier.fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .clickable(role = Role.Button) { onOpenCanvas(canvas.id) }
                        .padding(vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Outlined.Dashboard, null, Modifier.size(16.dp), tint = amb.primaryText)
                    Column(Modifier.weight(1f)) {
                        Text(canvas.title, fontSize = AmbType.footnote, fontWeight = FontWeight.Medium, color = amb.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (canvas.id in removed) AccessRemovedNote()
                    }
                    Text("Canvas", fontSize = AmbType.caption, color = amb.mutedForeground)
                }
                if (idx < canvases.lastIndex) HorizontalDivider(thickness = 0.5.dp, color = amb.border)
            }
        }
    }
}
