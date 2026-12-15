package studio.otherstuff.ambulando.app.ui.deck

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Drafts
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.MarkEmailUnread
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import studio.otherstuff.ambulando.core.store.InboxChange
import studio.otherstuff.ambulando.core.transport.ViewStateRecord
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Icon
import studio.otherstuff.ambulando.app.ui.theme.IconButton
import androidx.compose.material3.Text
import kotlinx.coroutines.launch
import androidx.compose.runtime.*
import androidx.compose.material3.AlertDialog
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.ui.chat.ChatTime
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.core.deck.DeckActivity

/** Existing pinnable update kinds; files and channel-only posts have no pin contract. */
internal val DeckActivity.Item.pinResourceType: studio.otherstuff.ambulando.core.surfaces.PinRecord.ResourceType?
    get() = when (kind) {
        DeckActivity.Kind.CHAT -> if (isThread) studio.otherstuff.ambulando.core.surfaces.PinRecord.ResourceType.THREAD else null
        DeckActivity.Kind.TASK -> studio.otherstuff.ambulando.core.surfaces.PinRecord.ResourceType.TASK
        DeckActivity.Kind.DOCUMENT -> studio.otherstuff.ambulando.core.surfaces.PinRecord.ResourceType.DOCUMENT
        DeckActivity.Kind.FILE -> null
    }

/** A quiet colour per record type, so chats, tasks, documents and files can be told apart at a glance (iOS `DeckInbox.tint`). */
@Composable internal fun deckKindTint(kind: DeckActivity.Kind): Color = Amb.colors.let {
    when (kind) { DeckActivity.Kind.CHAT -> it.info; DeckActivity.Kind.TASK -> it.warning; DeckActivity.Kind.DOCUMENT -> it.success; DeckActivity.Kind.FILE -> it.mutedForeground }
}

internal fun deckKindIcon(kind: DeckActivity.Kind): ImageVector = when (kind) {
    DeckActivity.Kind.CHAT -> Icons.AutoMirrored.Outlined.Chat
    DeckActivity.Kind.TASK -> Icons.Outlined.Checklist
    DeckActivity.Kind.DOCUMENT -> Icons.Outlined.Description
    DeckActivity.Kind.FILE -> Icons.Outlined.AttachFile
}

internal fun deckKindToggleLabel(kind: DeckActivity.Kind): String = when (kind) {
    DeckActivity.Kind.CHAT -> "Show chats"; DeckActivity.Kind.TASK -> "Show tasks"
    DeckActivity.Kind.DOCUMENT -> "Show documents"; DeckActivity.Kind.FILE -> "Show files"
}

/** The Inbox kicker: what the record is and where it lives (core `DeckActivity.sourceLabel`). */
internal fun deckKicker(item: DeckActivity.Item, channelLabels: Map<String, String>): String = DeckActivity.sourceLabel(item, channelLabels)

/** A card row tinted by its kind at 6%, with an accent edge while unread (iOS `DeckRowStyle`). */
@Composable internal fun Modifier.tintedDeckRow(tint: Color?, unread: Boolean): Modifier {
    val amb = Amb.colors
    val shape = RoundedCornerShape(Amb.radiusPanel)
    return fillMaxWidth().background(amb.card, shape).let { if (tint != null) it.background(tint.copy(alpha = 0.06f), shape) else it }
        .border(BorderStroke(if (unread) 1.2.dp else 0.8.dp, if (unread) Amb.colors.primary.copy(alpha = 0.7f) else amb.border), shape)
        .padding(horizontal = 12.dp, vertical = 10.dp)
}

/** One Inbox row (iOS `DeckInboxCard.row`): kind tile, kicker and time, title, one-line detail, and the row's own actions. */
@Composable internal fun DeckInboxRow(
    item: DeckActivity.Item, channelLabels: Map<String, String>, removed: Boolean, canMarkRead: Boolean,
    pin: (@Composable () -> Unit)?, onMarkDone: (() -> Unit)?, onMarkRead: (() -> Unit)?,
    /** Done with this update: dismisses the card for this viewer only (null: this Tower cannot keep that, so no control). */
    onDone: (() -> Unit)? = null,
    /** Mark unread, which also brings back a dismissed card. */
    onMarkUnread: (() -> Unit)? = null,
    convertConversation: (suspend () -> Unit)? = null,
    deleteConversation: (suspend () -> Unit)? = null,
    onOpen: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busy by remember(item.id) { mutableStateOf(false) }
    var error by remember(item.id) { mutableStateOf<String?>(null) }
    var deleting by remember(item.id) { mutableStateOf(false) }
    fun run(action: suspend () -> Unit) {
        if (busy || removed) return
        busy = true; error = null
        scope.launch { try { action() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { error = e.message ?: "Could not update this conversation. Try again." } finally { busy = false } }
    }
    val open = { if (!item.isThread && convertConversation != null) run(convertConversation) else onOpen() }
    val amb = Amb.colors
    val tint = deckKindTint(item.kind)
    val kicker = deckKicker(item, channelLabels)
    Column(Modifier.tintedDeckRow(tint, item.isUnread), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            Modifier.fillMaxWidth().testTag(deckTag("item")).clickable(enabled = !busy && !removed, role = Role.Button, onClick = open)
                .semantics(mergeDescendants = true) {
                    contentDescription = "$kicker: ${item.title}" + (if (item.isUnread) ", unread" else "") + (if (item.isDismissed) ", dismissed" else "")
                    customActions = listOfNotNull(
                        onDone?.let { CustomAccessibilityAction("Done with this update") { it(); true } },
                        onMarkUnread?.let { CustomAccessibilityAction("Mark unread") { it(); true } },
                    )
                },
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.size(28.dp).background(tint.copy(alpha = 0.12f), RoundedCornerShape(7.dp)), contentAlignment = Alignment.Center) {
                Icon(deckKindIcon(item.kind), null, Modifier.size(18.dp), tint = tint)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(kicker, Modifier.weight(1f), fontSize = AmbType.caption, fontWeight = FontWeight.SemiBold, color = tint, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(ChatTime.label(item.activityAt), fontSize = AmbType.caption2, color = amb.mutedForeground, maxLines = 1)
                }
                Text(item.title, fontSize = AmbType.subheadline, fontWeight = if (item.isUnread) FontWeight.SemiBold else FontWeight.Normal, color = amb.foreground, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(DeckActivity.updateLine(item), fontSize = AmbType.caption, color = amb.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (item.isWorking) Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.AutoAwesome, null, Modifier.size(12.dp), tint = amb.primary)
                    Text("Agent working", fontSize = AmbType.caption2, color = amb.primaryText)
                }
                if (removed) AccessRemovedNote()
            }
        }
        // Keep text full-width, with separate 48dp targets even on a narrow phone.
        Row(Modifier.fillMaxWidth().testTag(deckTag("actions")), horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically) {
            if (!item.isThread && convertConversation != null) DeckUpdateAction("Open thread", "openThread", Icons.Outlined.ChatBubbleOutline, { run(convertConversation) }.takeUnless { busy || removed })
            if (!item.isThread && deleteConversation != null) DeckUpdateAction("Delete message", "deleteMessage", Icons.Outlined.Delete, { deleting = true }.takeUnless { busy || removed }, amb.destructive)
            if (onDone != null || onMarkUnread != null) DeckUpdateAction(
                "Done with this update", "done.update", Icons.Outlined.CheckCircle, onDone)
            pin?.invoke()
            if (onDone != null || onMarkUnread != null) DeckUpdateAction(
                "Mark unread", "markUnread", Icons.Outlined.MarkEmailUnread, onMarkUnread)
            if (onMarkDone != null) DeckUpdateAction("Mark task done", "done", Icons.Outlined.CheckBox, onMarkDone, amb.success)
            if (onMarkRead != null) DeckUpdateAction("Mark read", "read", Icons.Outlined.Drafts, onMarkRead, amb.info)
        }
        if (busy) Text("Opening conversation…", fontSize = AmbType.caption, color = amb.mutedForeground)
        error?.let { Text(it, Modifier.testTag(deckTag("conversationError")), fontSize = AmbType.caption, color = amb.destructive) }
    }
    if (deleting && deleteConversation != null) AlertDialog(onDismissRequest = { deleting = false }, title = { Text("Delete message?") },
        text = { Text("This removes the message for everyone in the channel.") },
        confirmButton = { TextButton(destructive = true, onClick = { deleting = false; run(deleteConversation) }) { Text("Delete") } },
        dismissButton = { TextButton(onClick = { deleting = false }) { Text("Cancel") } })
}

/** Same label for keyboard/accessibility and the long-press/hover tooltip. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun DeckActionTooltip(label: String, content: @Composable () -> Unit) {
    TooltipBox(positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState(), content = content)
}

@Composable private fun DeckUpdateAction(label: String, tag: String, icon: ImageVector, action: (() -> Unit)?, tint: Color? = null) {
    DeckActionTooltip(label) {
        IconButton(onClick = { action?.invoke() }, enabled = action != null,
            modifier = Modifier.size(Amb.touchTarget).testTag(deckTag(tag))) {
            Icon(icon, label, Modifier.size(20.dp), tint = tint ?: androidx.compose.material3.LocalContentColor.current)
        }
    }
}

/** The four type toggles (iOS `typeToggles`): a 38x36 icon in a bordered control inside a 44dp touch target. */
@Composable internal fun DeckTypeToggle(kind: DeckActivity.Kind, on: Boolean, onToggle: () -> Unit) {
    val amb = Amb.colors
    val shape = RoundedCornerShape(Amb.radiusControl)
    Box(
        Modifier.defaultMinSize(Amb.touchTarget, Amb.touchTarget).clickable(role = Role.Checkbox, onClick = onToggle)
            .semantics { contentDescription = deckKindToggleLabel(kind); stateDescription = if (on) "Shown" else "Hidden"; selected = on }
            .testTag(deckTag("type.${kind.wire}")),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(38.dp, 36.dp).background(if (on) amb.selectedFill else Color.Transparent, shape).border(0.8.dp, amb.border, shape), contentAlignment = Alignment.Center) {
            Icon(deckKindIcon(kind), null, Modifier.size(20.dp), tint = if (on) amb.selectedForeground else amb.mutedForeground)
        }
    }
}

/** The bordered Search field beside the toggles (iOS `searchField`). */
@Composable internal fun DeckSearchField(value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val amb = Amb.colors
    val shape = RoundedCornerShape(Amb.radiusControl)
    BasicTextField(
        value, onChange, singleLine = true, textStyle = TextStyle(color = amb.foreground, fontSize = AmbType.body), cursorBrush = SolidColor(amb.primary),
        modifier = modifier.heightIn(min = Amb.touchTarget).semantics { contentDescription = "Search Inbox" }.testTag(deckTag("search")),
        decorationBox = { inner ->
            Row(Modifier.fillMaxWidth().heightIn(min = 36.dp).background(amb.card, shape).border(0.8.dp, amb.border, shape).padding(horizontal = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Search, null, Modifier.size(20.dp), tint = amb.mutedForeground)
                Box(Modifier.weight(1f)) { if (value.isEmpty()) Text("Search", fontSize = AmbType.body, color = amb.mutedForeground); inner() }
            }
        },
    )
}

/** A Recent, Pinned or Canvas row's leading kind glyph and text: title (subheadline semibold), caption (iOS `DeckRecentCard`). */
@Composable internal fun DeckRowText(title: String, caption: String?, modifier: Modifier = Modifier) {
    val amb = Amb.colors
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, fontSize = AmbType.subheadline, fontWeight = FontWeight.SemiBold, color = amb.foreground, maxLines = 2, overflow = TextOverflow.Ellipsis)
        caption?.takeIf { it.isNotBlank() }?.let { Text(it, fontSize = AmbType.caption, color = amb.mutedForeground, maxLines = 2, overflow = TextOverflow.Ellipsis) }
    }
}

/** An app as a card with its logo, title and description (iOS `AppLauncherCard`). */
@Composable internal fun AppLauncherCard(title: String, subtitle: String, logo: @Composable () -> Unit, onOpen: () -> Unit) {
    val amb = Amb.colors
    val shape = RoundedCornerShape(Amb.radiusPanel)
    Row(
        Modifier.fillMaxWidth().background(amb.card, shape).border(1.dp, amb.border, shape).clickable(role = Role.Button, onClick = onOpen)
            .padding(start = 10.dp, end = 12.dp, top = 9.dp, bottom = 9.dp).semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        logo()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = AmbType.subheadline, fontWeight = FontWeight.Bold, color = amb.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, fontSize = AmbType.caption, color = amb.mutedForeground, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.Outlined.ChevronRight, null, Modifier.size(18.dp), tint = amb.mutedForeground)
    }
}

/**
 * Done / Mark unread for the cards of one Inbox read (Deck and Home share it). A card offers them only when Tower keeps
 * the viewer's inbox state for it; a file has no read state, so it has none.
 */
internal class InboxRowActions(
    private val snapshot: DeckInboxSnapshot,
    private val change: (ViewStateRecord, InboxChange) -> Unit,
    private val channelDeck: Boolean = false,
    private val onDismissed: (DeckActivity.Item) -> Unit,
) {
    private fun state(item: DeckActivity.Item): ViewStateRecord? = snapshot.viewState(item)?.takeIf { it.supportsInbox }

    fun done(item: DeckActivity.Item): (() -> Unit)? {
        val state = state(item)?.takeIf { !item.isDismissed } ?: return null
        return { change(state, InboxChange.Dismiss(state.activityVersion, channelDeck && item.kind == DeckActivity.Kind.CHAT)); onDismissed(item) }
    }

    fun markUnread(item: DeckActivity.Item): (() -> Unit)? {
        val state = state(item)?.takeIf { !item.isUnread || item.isDismissed } ?: return null
        return { change(state, InboxChange.MarkUnread) }
    }

    /** Takes back a Done made a moment ago, leaving the card's read state as it was. */
    fun undo(item: DeckActivity.Item) { state(item)?.let { change(it, InboxChange.Restore) } }
}

/** "Dismissed" notice with Undo for a few seconds after Done (iPhone and Mac Notifications do the same). */
@Composable internal fun InboxUndoNotice(dismissed: DeckActivity.Item?, onUndo: (DeckActivity.Item) -> Unit, onExpire: () -> Unit) {
    val amb = Amb.colors
    androidx.compose.runtime.LaunchedEffect(dismissed?.id) { if (dismissed != null) { kotlinx.coroutines.delay(6000); onExpire() } }
    if (dismissed == null) return
    Row(Modifier.fillMaxWidth().background(amb.card, RoundedCornerShape(Amb.radiusPanel)).padding(start = 12.dp, end = 4.dp).testTag(deckTag("undoBar")),
        verticalAlignment = Alignment.CenterVertically) {
        Text("Dismissed from your inbox", Modifier.weight(1f), fontSize = AmbType.footnote, color = amb.foreground)
        studio.otherstuff.ambulando.app.ui.theme.TextButton(onClick = { onUndo(dismissed); onExpire() }, modifier = Modifier.testTag(deckTag("undo"))) { Text("Undo") }
    }
}

/** The dismissed cards of the latest five days, kept one tap away so Mark unread can bring any of them back. */
@Composable internal fun DismissedHeader(count: Int, open: Boolean, onToggle: () -> Unit) {
    val amb = Amb.colors
    studio.otherstuff.ambulando.app.ui.theme.TextButton(
        onClick = onToggle,
        modifier = Modifier.semantics { stateDescription = if (open) "Shown" else "Hidden" }.testTag(deckTag("dismissedToggle")),
    ) { Text((if (open) "Hide dismissed" else "Dismissed") + " ($count)", color = amb.mutedForeground, fontSize = AmbType.footnote) }
}

/**
 * Prefix of the test tags and automation names of an Inbox-style list. Deck's Inbox and Activity cards, and Home's Latest
 * updates, all stay composed at once, so each uses its own prefix and a tag is unique on screen.
 */
internal val LocalDeckTagPrefix = androidx.compose.runtime.compositionLocalOf { "deck.inbox" }

@Composable internal fun deckTag(suffix: String): String = "${LocalDeckTagPrefix.current}.$suffix"
