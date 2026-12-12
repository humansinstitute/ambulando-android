package studio.otherstuff.ambulando.app.ui.deck

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.UnfoldMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.ui.chat.readingWidth
import studio.otherstuff.ambulando.app.ui.nav.ScreenScope
import studio.otherstuff.ambulando.app.ui.shell.ConversationKeyboardOwner
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.core.deck.DeckCompose
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.StoreTable
import studio.otherstuff.ambulando.core.store.liveQuery
import studio.otherstuff.ambulando.core.store.outbox
import studio.otherstuff.ambulando.core.store.ChatTarget
import studio.otherstuff.ambulando.core.store.OutboxItem
import studio.otherstuff.ambulando.core.store.OutboxRemoval
import studio.otherstuff.ambulando.core.chat.MentionCodec
import studio.otherstuff.ambulando.app.ui.chat.OutboxActions
import studio.otherstuff.ambulando.app.ui.chat.statusLabel
import studio.otherstuff.ambulando.core.store.outboxItem
import studio.otherstuff.ambulando.core.store.sentMessage

/**
 * Deck's New thread (iOS `DeckThreadComposer`): choose a channel of the context Deck shows (preselected when the context
 * names one or has only one), write the first message, and open the thread Tower creates for it. The composer is the
 * channel's own, handed in as [composer] so pasting, mentions, attachments, drafts and the IME behave exactly as in Chat.
 *
 * The workspace and connection are those Deck showed when it opened ([opened]); if either changes underneath, the
 * composer closes instead of writing somewhere else. Once the first message is saved, the request id of exactly that send
 * is followed: the saved copy (or the failure the outbox records) is shown, and the thread is opened when Tower answers,
 * whether that takes a moment or a retry after an uncertain reply (the same `client_request_id` replays, so no duplicate).
 */
@Composable
internal fun DeckNewThread(
    store: LocalStore,
    /** The connection and workspace Deck showed when the composer opened. */
    opened: Pair<String, String>,
    current: ScreenScope,
    navigation: WorkNavigation,
    onClose: () -> Unit,
    canSend: Boolean,
    channelError: Boolean,
    onRetry: suspend (OutboxItem) -> Unit,
    onRemove: suspend (OutboxItem, restoreDraft: Boolean) -> OutboxRemoval.Removed?,
    onCreated: (channelId: String, threadId: String) -> Unit,
    composer: @Composable (channelId: String, unsent: String, consumed: () -> Unit, onEnqueued: (String) -> Unit) -> Unit,
) {
    val amb = Amb.colors
    val actionScope = rememberCoroutineScope()
    val bound = opened.first == current.connectionId && opened.second == current.workspaceId
    if (!bound) { LaunchedEffect(Unit) { onClose() }; return }
    var unsent by rememberSaveable(opened, navigation.context.scopeId) { mutableStateOf("") }
    val openedContext = remember { navigation.context }
    val channels = navigation.channels()
    val eligible = channels.map { it.id }
    // Saved across a rotation or window resize (the activity is recreated): a started thread is still followed afterwards.
    var channelId by rememberSaveable { mutableStateOf(DeckCompose.initialChannel(navigation.context, eligible)) }
    // Asked for only when no channel is known on entry; once true it stays, so the choice can be changed.
    var needsDestination by rememberSaveable { mutableStateOf(channelId == null) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    var requestId by rememberSaveable { mutableStateOf<String?>(null) }
    var openedRequest by rememberSaveable { mutableStateOf<String?>(null) }
    var from by remember { mutableStateOf(openedContext) }
    // A scope change while open asks again; a chosen channel within the same scope is kept. Nothing moves once a send is saved.
    LaunchedEffect(navigation.context, eligible) {
        if (requestId == null) channelId = DeckCompose.reconcile(channelId, from, navigation.context, eligible)
        if (channelId == null) {
            needsDestination = true
            choosing = false
        }
        from = navigation.context
    }
    val workspaceId = opened.second
    val recoverable by remember(channelId) {
        store.liveQuery({ it.table == StoreTable.OUTBOX }) {
            channelId?.let { store.reader.outbox(ChatTarget(opened.first, workspaceId, it)) } ?: emptyList()
        }
    }.collectAsState(emptyList())
    val sent by remember(requestId) { store.liveQuery({ it.workspaceId == workspaceId && it.table == StoreTable.MESSAGES }) { requestId?.let { store.reader.sentMessage(workspaceId, it) } } }.collectAsState(null)
    val pending by remember(requestId) { store.liveQuery({ it.workspaceId == workspaceId && it.table == StoreTable.OUTBOX }) { requestId?.let { store.reader.outboxItem(it) } } }.collectAsState(null)
    LaunchedEffect(sent, requestId) {
        val message = sent ?: return@LaunchedEffect
        val thread = message.threadId ?: return@LaunchedEffect
        if (openedRequest == requestId) return@LaunchedEffect
        openedRequest = requestId
        onCreated(message.channelId, thread)
        onClose()
    }
    BackHandler(onBack = onClose)
    // The composer applies its own keyboard inset, so the shell's section bar must not reserve height under it.
    ConversationKeyboardOwner()
    // Covers Deck and swallows touches, so nothing underneath answers while the composer is open.
    Column(
        Modifier.fillMaxSize().background(amb.background).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}.testTag("deck.compose"),
    ) {
        val selected = channels.firstOrNull { it.id == channelId }
        Row(Modifier.fillMaxWidth().background(amb.card).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                Text("New thread", Modifier.semantics { heading() }, fontSize = AmbType.body, fontWeight = FontWeight.SemiBold, color = amb.foreground)
                // The channel is already known (the Deck's context, or the only one): shown as the destination, never asked for.
                if (!needsDestination && selected != null) {
                    Text("in #" + navigation.label(selected), Modifier.testTag("deck.compose.destination"), fontSize = AmbType.subheadline, color = amb.mutedForeground)
                }
            }
            TextButton(onClick = onClose, modifier = Modifier.heightIn(min = Amb.touchTarget).testTag("deck.compose.cancel")) { Text(if (requestId == null) "Cancel" else "Close") }
        }
        HorizontalDivider(thickness = 1.dp, color = amb.border)
        Column(Modifier.readingWidth().align(Alignment.CenterHorizontally).weight(1f)) {
            // Only when the entry context names no channel: the destination is genuinely a choice.
            if (needsDestination) {
                Row(
                    Modifier.padding(horizontal = 16.dp).heightIn(min = Amb.touchTarget)
                        .clickable(enabled = requestId == null) { choosing = selected != null }
                        .semantics { contentDescription = "Channel" }.testTag("deck.compose.channel"),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("To", fontSize = AmbType.subheadline, color = amb.mutedForeground)
                    Text(selected?.let { "#" + navigation.label(it) } ?: "Choose channel", fontSize = AmbType.body, color = amb.primaryText)
                    Icon(Icons.Outlined.UnfoldMore, null, tint = amb.primary)
                }
                HorizontalDivider(thickness = 0.5.dp, color = amb.border)
            }
            // Never mount a stale target in the frame before reconciliation runs.
            val id = if (requestId != null) channelId else selected?.id?.takeIf { from.scopeId == navigation.context.scopeId }
            if (id != null && !choosing) {
                if (requestId == null) {
                    Text("Write the first message to start a thread.", Modifier.padding(horizontal = 16.dp, vertical = 12.dp), fontSize = AmbType.subheadline, color = amb.mutedForeground)
                }
                val request = requestId
                if (request == null) {
                    val previous = recoverable.filter { it.target == ChatTarget(opened.first, workspaceId, id) }
                    // Bound recovery actions so an offline backlog cannot crowd the editor off screen.
                    if (previous.isNotEmpty()) LazyColumn(Modifier.heightIn(max = 96.dp)) {
                        items(previous, key = { it.id }) { saved ->
                            TextButton(onClick = { requestId = saved.id }, modifier = Modifier.testTag("deck.compose.recover")) {
                                val preview = remember(saved.body) { MentionCodec.decode(saved.body).text.lineSequence().firstOrNull()?.take(60).orEmpty() }
                                val label = preview.ifBlank { saved.attachments.firstOrNull()?.filename.orEmpty() }
                                Text(if (label.isBlank()) "Review saved send" else "Review saved send · $label", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                if (request == null) Box(Modifier.weight(1f).fillMaxWidth()) { key(id) { composer(id, unsent, { unsent = "" }) { requestId = it } } }
                else Column {
                    val item = pending?.takeIf { it.id == request && it.target == ChatTarget(opened.first, workspaceId, id) }
                    if (item != null) {
                        val body = remember(item.body) { MentionCodec.decode(item.body).text }
                        if (body.isNotBlank()) Text(body, Modifier.padding(horizontal = 16.dp), color = amb.foreground,
                            maxLines = 4, overflow = TextOverflow.Ellipsis)
                        if (item.attachments.isNotEmpty()) {
                            Text(item.attachments.joinToString { it.filename }, Modifier.padding(horizontal = 16.dp),
                                color = amb.foreground, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Text(
                        item?.statusLabel(canSend) ?: "Starting thread…",
                        Modifier.padding(horizontal = 16.dp).testTag("deck.compose.pending"), fontSize = AmbType.subheadline, color = amb.mutedForeground,
                    )
                    if (item != null) key(item.id) {
                        OutboxActions(item, canSend, onRetry,
                            onEdit = { if (onRemove(it, true) != null) requestId = null },
                            onCancel = { if (onRemove(it, false) != null) requestId = null },
                            inlineRetryTag = "deck.compose.retry",
                            actionScope = actionScope,
                        )
                    }
                }
            } else {
                Text(
                    when {
                        channels.isNotEmpty() -> "Choose a channel here to start your thread."
                        channelError -> "Channels couldn’t load. You can draft here until they’re available."
                        else -> "No channel available yet. You can draft here while you wait."
                    },
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp), fontSize = AmbType.subheadline, color = amb.mutedForeground,
                )
                if (id == null) {
                    androidx.compose.material3.OutlinedTextField(
                        value = unsent, onValueChange = { unsent = it }, maxLines = 4,
                        placeholder = { Text("Start a new thread…") },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("chat.composer"),
                    )
                }
                LazyColumn(Modifier.weight(1f)) {
                    items(channels, key = { it.id }) { channel ->
                        Text(
                            "#" + navigation.label(channel),
                            Modifier.fillMaxWidth().heightIn(min = Amb.touchTarget).clickable { channelId = channel.id; choosing = false }
                                .padding(horizontal = 16.dp, vertical = 12.dp).testTag("deck.compose.option.${channel.id}"),
                            fontSize = AmbType.body, color = amb.foreground,
                        )
                        HorizontalDivider(thickness = 0.5.dp, color = amb.border)
                    }
                }
            }
        }
    }
}
