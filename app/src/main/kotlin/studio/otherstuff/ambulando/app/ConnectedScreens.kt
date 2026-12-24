@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package studio.otherstuff.ambulando.app

import studio.otherstuff.ambulando.core.routines.routineLink

import studio.otherstuff.ambulando.app.ui.chat.OutboxActions
import studio.otherstuff.ambulando.app.ui.chat.statusLabel
import studio.otherstuff.ambulando.core.store.conversationAgentActivities
import studio.otherstuff.ambulando.core.surfaces.refreshAgentActivity
import studio.otherstuff.ambulando.core.surfaces.turnId
import studio.otherstuff.ambulando.core.surfaces.matchesReply
import studio.otherstuff.ambulando.core.surfaces.triggerMessageId
import studio.otherstuff.ambulando.core.surfaces.historyBefore
import studio.otherstuff.ambulando.core.surfaces.progressStatus
import studio.otherstuff.ambulando.core.surfaces.compactAgentProgress
import studio.otherstuff.ambulando.core.surfaces.belongsToTrigger
import studio.otherstuff.ambulando.core.sync.openLargeAttachment
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.content.*
import studio.otherstuff.ambulando.app.ui.chat.ComposerRichInput
import studio.otherstuff.ambulando.app.ui.chat.composerImagePasteMenu
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.semantics.contentDescription
import studio.otherstuff.ambulando.app.ui.chat.ConversationCard
import studio.otherstuff.ambulando.app.ui.chat.ThreadReplySurface
import studio.otherstuff.ambulando.app.ui.chat.DaySeparator
import studio.otherstuff.ambulando.app.ui.chat.MessageRowLayout
import studio.otherstuff.ambulando.app.ui.chat.RepliesBar
import studio.otherstuff.ambulando.app.ui.chat.readingWidth
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.app.ui.theme.Amb
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.foundation.border
import androidx.compose.ui.draw.shadow
import androidx.compose.material3.*
import studio.otherstuff.ambulando.app.ui.theme.Button
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import studio.otherstuff.ambulando.app.ui.theme.IconButton
import androidx.compose.runtime.*
import studio.otherstuff.ambulando.app.media.readBounded
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.app.ui.nav.*
import studio.otherstuff.ambulando.app.ui.rich.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.chat.*
import studio.otherstuff.ambulando.core.surfaces.ensureThread
import studio.otherstuff.ambulando.core.sync.*
import studio.otherstuff.ambulando.core.docs.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.deck.DeckActivity

/**
 * Deck's New thread: the channel's own composer with no conversation above it (iOS `DeckThreadComposer` reuses `Composer`). The
 * channel is the one the member chose, not the current context; [onEnqueued] gets the request id of exactly the send made here.
 */
internal class ComposeOnly(val channelId: String, val unsent: String, val consumed: () -> Unit, val onEnqueued: (String) -> Unit)

/** Only local database reads occur in these native surfaces. */
@Composable internal fun ConnectedChat(model: AppModel, threadId: String?, composeOnly: ComposeOnly? = null, family: Boolean = false, writeAllowed: Boolean = true, channelOverride: String? = null, hitMessageId: String? = null) {
    // This full-screen route has no Material Surface ancestor. Supply the established theme ink to
    // header/pin/menu controls as well as body content; the default LocalContentColor is black.
    CompositionLocalProvider(LocalContentColor provides Amb.colors.foreground) {
        ConnectedChatContent(model, threadId, composeOnly, family, writeAllowed, channelOverride, hitMessageId)
    }
}

@Composable private fun ConnectedChatContent(model: AppModel, threadId: String?, composeOnly: ComposeOnly?, family: Boolean, writeAllowed: Boolean, channelOverride: String?, hitMessageId: String?) {
    val w = model.workspace ?: return
    val c = model.connection ?: return
    val labels = channelLabels(model)
    val threadChannel by remember(w.id, threadId) { model.store.liveQuery(ScreenInvalidation.thread(w.id)) { threadId?.let { model.store.reader.thread(w.id, it)?.channelId } } }.collectAsState(null)
    LaunchedEffect(w.id, threadId) { if (threadId != null) model.sync.ensureThread(c, w, threadId) }
    val channel = if (threadId != null) threadChannel ?: channelOverride else composeOnly?.channelId ?: channelOverride ?: model.context.channelId
    if (channel == null) {
        if (threadId != null) { Text("Opening conversation…"); return }
        LazyColumn { items(model.channels.filter { model.context.scopeId == null || it.scopeId == model.context.scopeId }, key = { it.id }) { row ->
            TextButton(onClick = { model.selectContext(row.scopeId, row.id) }) { Text("#${labels[row.id] ?: "Channel"}") }
        } }; return
    }
    val target = remember(c.id, w.id, channel, threadId) { ChatTarget(c.id, w.id, channel, threadId) }
    if ((threadId != null || composeOnly != null) && !family) {
        val artefacts = remember(target) { model.threadArtefacts.getOrPut(target.draftKey) { ThreadArtefacts() } }
        ThreadArtefactLayout(model, target, artefacts) { ConnectedConversation(model, target, composeOnly, family, writeAllowed, hitMessageId) }
    } else ConnectedConversation(model, target, composeOnly, family, writeAllowed, hitMessageId)
}

@Composable private fun ConnectedConversation(model: AppModel, target: ChatTarget, composeOnly: ComposeOnly?, family: Boolean, writeAllowed: Boolean, hitMessageId: String?) {
    val w = model.workspace ?: return
    val c = model.connection ?: return
    val channel = target.channelId; val threadId = target.threadId
    val labels = channelLabels(model)
    val artefacts = LocalThreadArtefacts.current
    val agentProgress by remember(target, c.id, c.signerNpub, w.id) { model.store.liveQuery(ScreenInvalidation.agentProgress(w.id, channel)) {
        model.store.reader.conversationAgentActivities(w.id, channel, threadId).filter { activity ->
            activity.triggerMessageId?.let { model.store.reader.message(w.id, it) }?.let { !it.accessRemoved && activity.belongsToTrigger(it, threadId) } == true
        }
    } }.collectAsState(emptyList())
    var agentNow by remember(target) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(target, composeOnly) {
        var first = true
        if (composeOnly == null) while (true) {
            model.sync.refreshAgentActivity(c, w, channel, force = first, threadId = threadId)
            first = false
            repeat(20) { kotlinx.coroutines.delay(1000); agentNow = System.currentTimeMillis() }
        }
    }
    val progressSync by model.engine.status.collectAsState()
    val progressPrefix = studio.otherstuff.ambulando.core.surfaces.agentActivitySyncPrefix(c.id, w.id, channel, threadId)
    val progressError = (progressSync.errors.keys + progressSync.connectionFailures).any { it.startsWith(progressPrefix) }
    val visibleProgress = compactAgentProgress(agentProgress, agentNow)
    val uploads = remember(c.id, w.id) { model.uploads }
    val services = LocalAppServices.current
    val scopedTextAttachments = remember(c.id, c.origin, c.signerNpub, w.id) { model.textAttachments(c, w.id) }
    var visibleMessageLimit by remember(target) { mutableIntStateOf(50) }
    var windowEndOffset by remember(target) { mutableIntStateOf(0) }
    // A second visit to the same conversation can be on top of this one. Keep the
    // actual viewport per stack entry, ahead of the initial link and shared resume point.
    var anchor by androidx.compose.runtime.saveable.rememberSaveable(target) { mutableStateOf<String?>(null) }
    var offset by androidx.compose.runtime.saveable.rememberSaveable(target) { mutableIntStateOf(0) }
    val initialPosition = remember(target, hitMessageId) {
        anchor?.let { ChatPosition(it, offset, false) }
            ?: hitMessageId?.let { ChatPosition(it, 0, false) }
            ?: model.chatPositions[target.draftKey]
    }
    val wantedMessageId = initialPosition?.takeUnless { it.follow }?.key as? String
    LaunchedEffect(target, wantedMessageId) {
        if (threadId != null && wantedMessageId != null) {
            windowEndOffset = model.store.reader.threadMessageWindowOffset(w.id, threadId, wantedMessageId) ?: 0
        }
    }
    // Channels whose rows this conversation shows: an effective thread may include inherited messages stored elsewhere.
    val shownChannels = remember(target) { java.util.concurrent.atomic.AtomicReference(setOf(channel)) }
    val conversationChanges = remember(target) { ScreenInvalidation.conversation(w.id, channel) { shownChannels.get() } }
    // Returning to a conversation draws its last rows at once (same store and boundary, no access change since).
    val snapshots = model.screenSnapshots
    val boundary = model.activeBoundaryId
    val countKey = "count|${target.draftKey}"
    val threadCount by remember(target) { model.store.liveQuery(conversationChanges) {
        val ticket = snapshots.ticket(model.store)
        (threadId?.let { model.store.reader.threadMessageCount(w.id, it) } ?: 0).also { snapshots.put(model.store, boundary, countKey, it, ticket) }
    } }.collectAsState(remember(target) { snapshots.get<Int>(model.store, boundary, countKey) ?: 0 })
    // One Messages list (no separate Threads view): channel posts carry their thread's reply count and open the thread.
    val feedKey = "feed|${target.draftKey}|$visibleMessageLimit|$windowEndOffset"
    val feed by remember(target, visibleMessageLimit, windowEndOffset) { model.store.liveQuery(conversationChanges) {
        val ticket = snapshots.ticket(model.store)
        (if (threadId == null) model.store.reader.channelFeed(w.id, channel, 300) else model.store.reader.threadMessages(w.id, threadId, visibleMessageLimit, windowEndOffset).map { FeedPost(it, 0, null) })
            .also { rows ->
                shownChannels.set(ScreenInvalidation.conversationChannels(model.store.reader, w.id, channel, threadId, rows.map { it.message }))
                // Parse here, off the main thread, so composing rows (scrolling, typing) finds the blocks ready.
                rows.forEach { if (!it.message.deleted && it.message.body.isNotBlank()) studio.otherstuff.ambulando.app.ui.rich.MarkdownCache.blocks(it.message.body) }
                snapshots.put(model.store, boundary, feedKey, rows, ticket)
            }
    } }.collectAsState(remember(target, visibleMessageLimit, windowEndOffset) { snapshots.get<List<FeedPost>>(model.store, boundary, feedKey) })
    val posts = feed ?: emptyList()
    val earlierCount = (threadCount - posts.size - windowEndOffset).coerceAtLeast(0)
    val messages = posts.map { it.message }
    val agentDirectory by remember(w.id) { model.store.liveQuery(ScreenInvalidation.agents(w.id)) { model.store.reader.workspaceAgents(w.id) } }.collectAsState(emptyList())
    val people = rememberPeople(model, c.id, w.id)
    // One read each for the reactions and queued writes of every post on screen, instead of one live query per row.
    val postIds = remember(posts) { posts.map { it.id } }
    val reactionsKey = "reactions|${target.draftKey}"
    val reactionsByPost by remember(w.id, postIds) { model.store.liveQuery(ScreenInvalidation.reactions(w.id)) {
        val ticket = snapshots.ticket(model.store)
        model.store.reader.reactions(w.id, postIds).groupBy { it.targetId }.also { snapshots.put(model.store, boundary, reactionsKey, it, ticket) }
    } }.collectAsState(remember(target) { snapshots.get<Map<String, List<ReactionRecord>>>(model.store, boundary, reactionsKey) })
    val writesByTarget by remember(c.id, w.id) { model.store.liveQuery(ScreenInvalidation.writes(w.id)) {
        model.store.reader.workspaceWrites(c.id, w.id).filter { it.targetId != null }.groupBy { it.targetId!! }
    } }.collectAsState(null)
    val profileScope = "${c.id}:${w.id}:${target.draftKey}"
    val profiles by remember(c.id, w.id) { model.store.liveQuery({ it.table == StoreTable.PROFILES }) {
        model.store.reader.profiles(c.id)
    } }.collectAsState(emptyList())
    fun progressAgentName(npub: String): String = people?.person(npub)
        ?.takeIf { it.nameSource != studio.otherstuff.ambulando.core.profiles.PersonDisplay.NameSource.NPUB }?.name
        ?: agentDirectory.firstOrNull { it.agentNpub == npub }?.displayName ?: "Agent"
    val dayStarts = remember(posts) { studio.otherstuff.ambulando.app.ui.chat.ChatDay.breaks(posts, { it.id }, { it.message.createdAt }).first }
    val pending by remember(target) { model.store.liveQuery({ it.table == StoreTable.OUTBOX }) { model.store.reader.outbox(target) } }.collectAsState(emptyList())
    val field = remember(target) { ComposerField() }
    var text by field::text
    val draftAttachments by remember(target) { model.store.liveQuery({ it.table == StoreTable.DRAFTS }) { model.store.reader.draft(target)?.attachments ?: emptyList() } }.collectAsState(emptyList())
    var openDraft by remember(target) { mutableStateOf<PendingAttachment?>(null) }
    var justAdded by remember(target) { mutableStateOf<PendingAttachment?>(null) }
    var openSent by remember(target) { mutableStateOf<Pair<String, MessageAttachment>?>(null) }
    LaunchedEffect(justAdded) { if (justAdded != null) { kotlinx.coroutines.delay(8000); justAdded = null } }
    var ready by remember(target) { mutableStateOf(false) }
    var sent by remember(target) { mutableLongStateOf(0L) }
    val draftScope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    var mentions by remember(target) { mutableStateOf(emptyList<Mention>()) }
    // The `@` lookahead combines the local directory with verified personal goal discovery.
    // A query that is just a chosen mention's own text (right after picking it) is not a new search.
    val activeMention = field.value.selection.takeIf { it.collapsed }?.let { MentionCodec.activeQuery(field.value.text, it.end) }
        ?.takeIf { active -> mentions.none { field.value.text.startsWith(it.visible, active.start) } }
    val mentionLookup = studio.otherstuff.ambulando.app.ui.chat.rememberMentionLookup(activeMention?.query, model.activeBoundaryId to target, model::localMentionCandidates) { model.mentionCandidates(it) }

    val threadRemoved by remember(w.id, threadId) { model.store.liveQuery(ScreenInvalidation.thread(w.id)) { threadId?.let { model.store.reader.isAccessRemoved(w.id, FlaggedTable.THREADS, it) } ?: false } }.collectAsState(false)
    var editing by remember(target) { mutableStateOf<MessageRecord?>(null) }
    var replyValue by remember(target) { mutableStateOf<androidx.compose.ui.text.input.TextFieldValue?>(null) }
    var replyMentions by remember(target) { mutableStateOf(emptyList<Mention>()) }
    var editSession by remember(target) { mutableStateOf<String?>(null) }
    var editSaving by remember(target) { mutableStateOf(false) }
    val editUploads = remember(target) { mutableSetOf<String>() }
    // Counts the person's own composer edits, so completing a Send never decides by comparing text (identical text
    // composed after Send is a newer draft and must survive).
    var composerEdits by remember(target) { mutableLongStateOf(0L) }
    fun persistComposer() { if (editing == null) { composerEdits++; model.saveDraft(target, text, mentions) } }
    fun finishEdit() {
        // Remove edit-owned jobs before restoring the reply. A late completion cannot find its token there.
        editUploads.toList().forEach { uploads.remove(it) }; editUploads.clear()
        replyValue?.let { field.value = it }; mentions = replyMentions
        editing = null; editSession = null; editSaving = false; replyValue = null; justAdded = null
    }
    fun beginEdit(message: MessageRecord) {
        if (!ready || message.readOnly || message.accessRemoved || message.deleted || message.senderNpub != c.signerNpub) return
        if (editing != null) finishEdit()
        replyValue = field.value; replyMentions = mentions
        editing = message; editSession = java.util.UUID.randomUUID().toString()
        val decoded = MentionCodec.decode(message.body)
        text = decoded.text; mentions = decoded.mentions
    }
    val uploadRows by uploads.items.collectAsState()
    var preview by remember(target, editSession) { mutableStateOf<String?>(null) }
    val uploadHost = remember(target, editSession) { object : studio.otherstuff.ambulando.core.chat.UploadTokenHost {
        override val uploadTarget = target
        override val uploadText get() = text
        override fun replaceUploadToken(token: String, replacement: String): Boolean {
            // The finished upload's Markdown takes the placeholder's place; the caret stays where the person is typing.
            val current = field.value
            val selection = studio.otherstuff.ambulando.core.docs.TextRange(current.selection.min, current.selection.length)
            val edit = ComposerText.replacing(token, replacement, current.text, selection)
            if (edit == null) {
                // A reply upload may finish while its draft is suspended behind a message edit.
                val reply = replyValue ?: return false
                val changed = ComposerText.replacing(token, replacement, reply.text, studio.otherstuff.ambulando.core.docs.TextRange(reply.selection.min, reply.selection.length)) ?: return false
                replyValue = reply.copy(text = changed.text, selection = changed.selection?.let { androidx.compose.ui.text.TextRange(it.location, it.end) } ?: reply.selection)
                model.saveDraft(target, changed.text, replyMentions); return true
            }
            if (preview == token) preview = replacement.takeIf { it.isNotEmpty() }
            field.value = current.copy(text = edit.text, selection = edit.selection?.let { androidx.compose.ui.text.TextRange(it.location, it.end) } ?: current.selection)
            persistComposer(); return true
        }
    } }
    LaunchedEffect(ready, uploadHost) { if (ready) uploads.attach(uploadHost) }
    DisposableEffect(uploadHost) { onDispose { uploads.detach(uploadHost) } }
    fun insertUploads(items: List<PastedItem>) {
        val tokens = uploads.paste(items, target, w.appNpub, "message")
        if (editing != null) tokens.flatMap { UploadToken.ids(it) }.forEach { editUploads.add(it.id) }
        field.value = studio.otherstuff.ambulando.app.ui.chat.ComposerInsert.placeholders(field.value, tokens)
        persistComposer()
    }
    fun pasteUri(uri: android.net.Uri, release: () -> Unit = {}): Boolean {
        if (!ready || !writeAllowed || w.accessRemoved || model.channels.firstOrNull { it.id == channel }?.accessRemoved == true ||
            threadRemoved) return false
        if (uri.scheme != "content") return false
        // Provider queries, reads and image decoding all run in the upload coordinator's IO staging step.
        insertUploads(listOf(PastedItem(UploadToken.Kind.IMAGE, read = {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBounded(32 * 1024 * 1024) } ?: error("Cannot read attachment")
            studio.otherstuff.ambulando.app.media.ImagePrivacy.strippedPng(bytes)
        }, release = release)))
        return true
    }
    fun pastedText(value: String) {
        if (editing == null) model.addPastedText(target, value) { justAdded = it }
        else insertUploads(listOf(PastedItem(UploadToken.Kind.FILE, suggestedName = "Pasted text.txt", mimeType = "text/plain; charset=utf-8", read = { value.toByteArray(Charsets.UTF_8) })))
    }
    fun changeValue(value: androidx.compose.ui.text.input.TextFieldValue) {
        if (value.text == field.value.text) { field.value = value; return }
        var decision = ComposerPaste.decide(field.value.text, value.text, selectionStart = field.value.selection.start, selectionEnd = field.value.selection.end)
        if (decision == ComposerPaste.Decision.Reject) {
            val clip = context.getSystemService(android.content.ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
            decision = ComposerPaste.decide(field.value.text, value.text, clip, field.value.selection.start, field.value.selection.end)
        }
        when (decision) {
            ComposerPaste.Decision.Accept -> { field.value = value; if (ready) persistComposer() }
            ComposerPaste.Decision.Reject -> Unit
            is ComposerPaste.Decision.Attach -> if (ready) pastedText(decision.text)
        }
    }
    val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
    fun pasteClipboard() {
        if (!ready) return
        val clip = clipboard.primaryClip ?: return
        val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        if (uris.isNotEmpty()) uris.take(ComposerUploads.MAX_ITEMS_PER_PASTE).forEach { pasteUri(it) }
        else clip.getItemAt(0).text?.toString()?.let { pasted ->
            val current = field.value
            val next = current.text.replaceRange(current.selection.min, current.selection.max, pasted)
            when (val decision = ComposerPaste.decide(current.text, next, pasted, current.selection.start, current.selection.end)) {
                ComposerPaste.Decision.Accept -> changeValue(androidx.compose.ui.text.input.TextFieldValue(next, androidx.compose.ui.text.TextRange(current.selection.min + pasted.length)))
                is ComposerPaste.Decision.Attach -> pastedText(decision.text)
                ComposerPaste.Decision.Reject -> Unit
            }
        }
    }
    var pickerOwner by remember { mutableStateOf<Pair<ChatTarget, String?>?>(null) }
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val owner = pickerOwner; pickerOwner = null
        val session = editSession
        val runtime=model.active
        if (ready && owner == (target to session)) draftScope.launch {
          for(uri in uris) {
            if(uri.scheme!="content") continue
            if(runtime!==model.active) return@launch
            val type = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { context.contentResolver.getType(uri) ?: "application/octet-stream" }
            if (session != editSession || !writeAllowed || threadRemoved || w.accessRemoved) return@launch
            if (type.startsWith("image/")) pasteUri(uri)
            else if(runtime?.largeTransfers!=null) {
                val name=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    context.contentResolver.query(uri,arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
                        if(it.moveToFirst()) it.getString(0) else null
                    }
                }
                if(session!=editSession || runtime!==model.active) return@launch
                insertUploads(listOf(PastedItem(UploadToken.Kind.FILE,suggestedName=name?.let { studio.otherstuff.ambulando.core.sync.FileCache.safeName(it) },mimeType=type,
                    stream={requireNotNull(context.contentResolver.openInputStream(uri))},read={error("Stream required")})))
            } else insertUploads(listOf(PastedItem(UploadToken.Kind.FILE, mimeType = type, read = {
                context.contentResolver.openInputStream(uri)?.use { it.readBounded(32 * 1024 * 1024) } ?: error("Cannot read attachment")
            })))
          }
        }
    }
    val receiver = ReceiveContentListener { content -> content.consume { item -> item.uri?.let { pasteUri(it) } ?: false } }
    DisposableEffect(target) { onDispose { editUploads.toList().forEach { uploads.remove(it) } } }
    LaunchedEffect(target) {
        val saved = if (composeOnly == null) model.store.reader.draft(target) else model.settledDraft(target)
        mentions = saved?.mentions.orEmpty()
        text = saved?.text.orEmpty()
        if (composeOnly != null && composeOnly.unsent.isNotEmpty()) {
            text = if (text.isEmpty()) composeOnly.unsent else text + "\n" + composeOnly.unsent
            persistComposer()
            composeOnly.consumed()
        }
        ready = true
        if (threadId != null) model.sync.refreshThread(c, w, channel, threadId) else model.sync.catchUpChannel(c, w, channel)
    }
    LaunchedEffect(sent) { if (sent > 0) windowEndOffset = 0 }
    val ids = messages.map { it.id }
    LaunchedEffect(target, ids) { if (threadId != null) model.markViewed(ViewStateRecord.ResourceType.THREAD, threadId); if (!w.accessRemoved && model.channels.firstOrNull { it.id == channel }?.accessRemoved != true) model.sync.refreshReactions(c, w, threadId ?: channel, ids) }
    val outboxActivity = model.active?.writeActivity
    val outboxGate = outboxActivity?.state?.collectAsState()
    val removed = (composeOnly != null && !model.canStartThread(target)) || !writeAllowed || threadRemoved || w.accessRemoved || model.channels.firstOrNull { it.id == channel }?.accessRemoved == true
    var selectedSession by remember(target, c.id, c.signerNpub, w.id) { mutableStateOf<Pair<String, String?>?>(null) }
    val sessions = remember(agentProgress) { agentProgress.groupBy { it.triggerMessageId } }
    val replies = remember(agentProgress) { agentProgress.groupBy { it.agentNpub } }
    val selected = selectedSession
    if (selected != null) key(selected) {
        val run = agentProgress.singleOrNull { it.id == selected.first && it.turnId == selected.second }
        if (run == null || removed) {
            LaunchedEffect(Unit) { selectedSession = null }
        } else {
            val messages by remember(run.id) {
                model.store.liveQuery(ScreenInvalidation.agentProgress(w.id, channel)) {
                    val prompt = run.triggerMessageId?.let { model.store.reader.message(w.id, it) }
                        ?.takeIf { !it.accessRemoved && run.belongsToTrigger(it, threadId) }
                    prompt to model.store.reader.sessionReply(run)
                }
            }.collectAsState(null)
            AgentSessionDialog(run, progressAgentName(run.agentNpub), agentNow, messages?.first, messages?.second,
                onDismiss = { selectedSession = null },
                loadEarlier = {
                    draftScope.launch { model.sync.refreshAgentActivity(c, w, channel, force = true,
                        threadId = threadId, activityId = run.activityId, beforeSequence = run.historyBefore) }
                })
        }
    }

    val richActions = storedRichActions(model, !removed)
    // Editing and delete confirmation belong to the screen, independently of recycled message rows.
    var deleting by remember(target) { mutableStateOf<MessageRecord?>(null) }
    LaunchedEffect(removed) { if (removed && editing != null) finishEdit() }
    // The model owns this target's pending Send, so a recreated composer still waits for (and can cancel) it.
    val pendingSend = model.pendingSend(target, c, w)
    // Typing, pasting and attaching stay available while an artefact Send prepares; only Send (and artefact actions)
    // wait. That Send was captured when pressed, so anything composed now stays in the draft for the next one.
    var restoringSend by remember(target) { mutableStateOf(false) }
    val typing = ready && !removed && !editSaving && !restoringSend
    // Once a Send is queued the composer shows the stored draft: empty, or whatever was composed after Send was pressed.
    // Send stays unavailable until then, so the text just sent is never offered for sending again.
    var settling by remember(target) { mutableStateOf<AppModel.PendingSend?>(null) }
    LaunchedEffect(pendingSend) { if (pendingSend != null) settling = pendingSend }
    LaunchedEffect(settling) {
        val send = settling ?: return@LaunchedEffect
        try {
            if (send.outcome.await() != AppModel.PendingSend.Phase.ENQUEUED) return@LaunchedEffect
            val edits = composerEdits; val editingBefore = editing
            val saved = runCatching { model.settledDraft(target) }.getOrElse { return@LaunchedEffect }
            // Applied only if nothing was edited while reading (any such edit was itself saved after this read).
            if (composerEdits != edits || editing !== editingBefore) return@LaunchedEffect
            if (editing == null) { text = saved?.text ?: ""; mentions = saved?.mentions ?: emptyList() }
            else { replyValue = androidx.compose.ui.text.input.TextFieldValue(saved?.text ?: ""); replyMentions = saved?.mentions ?: emptyList() }
        } finally { if (settling === send) settling = null }
    }
    val composing = pendingSend == null && settling == null && artefacts?.busy != true && typing
    suspend fun restoreSavedSend(item: OutboxItem) {
        if (restoringSend || editing != null) return
        val edits = composerEdits
        restoringSend = true
        try {
            val draft = model.removeSavedSend(item, restoreDraft = true)?.draft ?: return
            if (composerEdits == edits && editing == null) {
                text = draft.text
                mentions = draft.mentions
            }
        } finally { restoringSend = false }
    }
    val voiceAction = if (!family) studio.otherstuff.ambulando.app.voice.rememberVoiceRecorderAction(model, c, w, target, composing) else null
    val amb = studio.otherstuff.ambulando.app.ui.theme.Amb.colors
    val composerFocus = remember(target) { androidx.compose.ui.focus.FocusRequester() }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val pills = remember(mentions, amb) {
        studio.otherstuff.ambulando.app.ui.chat.MentionPills(mentions, androidx.compose.ui.text.SpanStyle(color = amb.primaryText, background = amb.muted, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold))
    }
    val listState = remember(target) { androidx.compose.foundation.lazy.LazyListState() }
    SideEffect { artefacts?.editingMessage = editing != null; artefacts?.checkpointChat = {
        val position = ChatPosition(listState.layoutInfo.visibleItemsInfo.firstOrNull()?.key, listState.firstVisibleItemScrollOffset, !listState.canScrollForward)
        artefacts.chatPosition = position; model.chatPositions[target.draftKey] = position
    } }
    DisposableEffect(artefacts, target) { onDispose { artefacts?.editingMessage = false; artefacts?.checkpointChat = null } }
    val activityDisclosures = remember(target) { mutableMapOf<String, AgentProgressDisclosure>() }
    var activityInteraction by remember(target) { mutableLongStateOf(0L) }
    val activityTail = visibleProgress.map { "${it.activityId}:${it.turnId}:${it.sequence}:${it.progressStatus(agentNow)}" }
    LaunchedEffect(listState) {
        snapshotFlow { (listState.layoutInfo.visibleItemsInfo.firstOrNull()?.key as? String) to listState.firstVisibleItemScrollOffset }
            .collect { (key, pixels) -> if (key != null) { anchor = key; offset = pixels } }
    }
    ChatFollowsNewest(listState, target, feed != null, (if (threadId != null && earlierCount > 0) listOf("earlier-messages") else emptyList()) + posts.map { it.id } + (if (windowEndOffset > 0) listOf("later-messages") else emptyList()) + pending.map { it.id } + (if (visibleProgress.isEmpty()) emptyList() else listOf("agent-activity-tail")), initialPosition, sent, activityTail, activityInteraction, anchorKey = wantedMessageId) {
        model.chatPositions[target.draftKey] = it
    }
    studio.otherstuff.ambulando.app.ui.chat.ChatComposerLayout(
        ownsNavigationBar = threadId != null && artefacts == null,
        header = {
            Column {
                if (threadId != null && !family) ThreadHeader(model, threadId, !removed, channel)
                if (progressError && composeOnly == null) {
                    Text("Activity updates unavailable · retrying", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground,
                        modifier = Modifier.fillMaxWidth().background(amb.muted).padding(horizontal = 16.dp, vertical = 6.dp).testTag("chat.agent.recoveryError"))
                    HorizontalDivider(color = amb.border)
                }

            }
        },
        messages = {
        if (composeOnly != null) Spacer(Modifier.fillMaxSize())
        else ConversationMessages(feed != null, posts.isEmpty() && pending.isEmpty(), threadId != null, listState) {
            if (threadId != null && earlierCount > 0) item(key = "earlier-messages") {
                TextButton(onClick = { visibleMessageLimit += 50 }, modifier = Modifier.fillMaxWidth().testTag("chat.loadEarlier")) {
                    Text("Load earlier messages ($earlierCount)")
                }
            }
            items(posts, key = { it.id }) { post ->
                val message = post.message
                val replyRun = if (removed) null else replies[message.senderNpub]?.singleOrNull { it.matchesReply(message) }
                val sender = people?.person(message.senderNpub, message.senderLabel)
                    ?: studio.otherstuff.ambulando.core.profiles.PersonDisplay.unknown(message.senderNpub ?: "")
                Column(Modifier.fillMaxWidth(), horizontalAlignment = if (message.senderNpub == c.signerNpub) androidx.compose.ui.Alignment.End else androidx.compose.ui.Alignment.Start) {
                dayStarts[post.id]?.let { DaySeparator(it.label) }
                MessageSurface(threadId != null, message.senderNpub == c.signerNpub, Modifier.padding(start = if (threadId != null && message.senderNpub == c.signerNpub) 28.dp else 0.dp,
                    end = if (threadId != null && message.senderNpub != c.signerNpub) 20.dp else 0.dp)
                    .then(if (message.id == hitMessageId) Modifier.background(amb.primary.copy(alpha = 0.12f)) else Modifier).testTag("chat.message.${message.id}").clickable(enabled = threadId == null && !removed, onClickLabel = "Open conversation") {
                    val conversationId = message.threadId
                    if (conversationId != null) services.open(WorkRoute.Thread(w.id, channel, conversationId))
                    else model.act { model.openChannelConversation(message.id, services) }
                }) {
                    Column {
                        MessageRowLayout(sender, studio.otherstuff.ambulando.app.ui.chat.ChatTime.label(message.createdAt), own = threadId != null && message.senderNpub == c.signerNpub, avatar = { studio.otherstuff.ambulando.app.ui.chat.ChatProfileAvatar(sender, profileScope, profiles.firstOrNull { it.npub == sender.npub }, openUrl = services.openUrl) }) {
                    if (!removed && !family && message.workspaceId == w.id && message.channelId == channel) {
                        val scope = model.channels.firstOrNull { it.id == channel && it.workspaceId == w.id && !it.accessRemoved }?.scopeId
                        message.routineLink(scope)?.let { link ->
                            RoutinePills { action -> services.open(WorkRoute.Loops(w.id, link.routine, link, action)) }
                        }
                    }
                    if (message.inherited) Text("Inherited history · read only", style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.testTag("chat.inherited.${message.id}"))
                    if (message.deleted) Text("Message deleted", fontSize = AmbType.footnote, color = studio.otherstuff.ambulando.app.ui.theme.Amb.colors.mutedForeground) else {
                        val attachments = remember(message.raw) { MessageAttachment.from(message.raw) }
                        val large=attachments.filter { (it.sizeBytes ?: 0)>8_388_608 && it.kind=="file" }
                        val actions=if(large.isEmpty() || removed) richActions else remember(richActions,large,message.channelId,model.active) {
                            val runtime=model.active
                            val cache=model.fileCache()
                            studio.otherstuff.ambulando.app.ui.rich.RichActions(richActions.openMention,{ url ->
                                val id=studio.otherstuff.ambulando.app.ui.rich.RichLinks.storageObjectId(url)
                                val item=large.singleOrNull { it.storageObjectId==id }
                                if(item==null || runtime?.largeTransfers==null) richActions.openUrl(url)
                                else model.act {
                                    val local=runtime.sync.openLargeAttachment(c,w,message.channelId,item,cache)
                                    if(model.active!==runtime || model.viewLocked) return@act
                                    val uri=androidx.core.content.FileProvider.getUriForFile(context,"${context.packageName}.files",local)
                                    val intent=android.content.Intent(android.content.Intent.ACTION_VIEW)
                                        .setDataAndType(uri,item.mimeType ?: "application/octet-stream")
                                        .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    context.startActivity(android.content.Intent.createChooser(intent,"Open attachment"))
                                }
                            },richActions.storageImage,richActions.openWiki)
                        }
                        if (message.body.isNotBlank()) studio.otherstuff.ambulando.app.ui.rich.ChatMessageBody(message.id, message.body, actions)
                        attachments.filter { it.isText }.forEach { attachment ->
                            val preview by produceState<String?>(null, c.id, c.origin, w.id, attachment.storageObjectId) {
                                value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    scopedTextAttachments.cache.peek(attachment.storageObjectId, 8192)?.let { TextAttachments.firstLinePreview(String(it, Charsets.UTF_8)) }
                                }
                            }
                            TextAttachmentCard(
                                attachment.filename, attachment.sizeBytes, attachment.textAttachment?.lines,
                                preview, null, "chat.attachment.${attachment.storageObjectId}",
                                onOpen = { openSent = message.id to attachment },
                            )
                        }
                        // Attachments not already placed in the body (as on the web, an inline image is never shown twice).
                        StorageMarkdown.standalone(attachments, message.body).filter { !it.isText }.forEach { attachment ->
                            if (attachment.kind == "image" || attachment.mimeType?.startsWith("image/") == true) {
                                StoredImage(model, attachment.storageObjectId, attachment.filename, !removed)
                            } else TextButton(onClick = { actions.openUrl("storage://${attachment.storageObjectId}") }, enabled = !removed,
                                modifier = Modifier.testTag("chat.file.${attachment.storageObjectId}")) { Text(attachment.filename) }
                        }
                    }
                        }
                        if (threadId == null && message.threadId != null && post.replyCount > 0) RepliesBar(post.replyCount, post.lastReplyAt, Modifier.testTag("chat.thread.${message.threadId}"))
                        val runs = if (!removed && !message.inherited && !message.accessRemoved && !message.deleted)
                            sessions[message.id].orEmpty() + listOfNotNull(replyRun) else emptyList()
                        val reactions: @Composable () -> Unit = {
                            if (!family && !message.deleted) ChatMessageReactions(model, message, !removed,
                                if (runs.isNotEmpty()) Modifier.padding(horizontal = 4.dp)
                                else Modifier.padding(start = if (threadId != null && message.senderNpub == c.signerNpub) 16.dp else studio.otherstuff.ambulando.app.ui.chat.MessageTextInset, end = 16.dp),
                                showActions = threadId == null,
                                stored = reactionsByPost?.get(message.id) ?: emptyList())
                        }
                        if (runs.isEmpty()) reactions() else MessageSessionRow(reactions) {
                            runs.forEach { run ->
                                TextButton(onClick = { selectedSession = run.id to run.turnId },
                                    modifier = Modifier.testTag("chat.session.${message.id}.${run.id}")) {
                                    Text(if (runs.size == 1) "View session" else "View session · ${progressAgentName(run.agentNpub)} · ${studio.otherstuff.ambulando.app.ui.chat.ChatTime.label(run.createdAt)}")
                                }
                            }
                        }
                    }
                    if (!family) ChatMessageControls(model, message, !removed, onEdit = { beginEdit(it); composerFocus.requestFocus(); keyboard?.show() }, onDelete = { deleting = it },
                        extraItems = if (replyRun == null) null else { dismiss ->
                            DropdownMenuItem(text = { Text("View session") },
                                modifier = Modifier.testTag("chat.session.menu.${message.id}"),
                                onClick = { dismiss(); selectedSession = replyRun.id to replyRun.turnId })
                        },
                        stored = writesByTarget?.get(message.id) ?: emptyList(),
                        modifier = Modifier.align(if (threadId != null && message.senderNpub == c.signerNpub) androidx.compose.ui.Alignment.TopStart else androidx.compose.ui.Alignment.TopEnd).padding(horizontal = 4.dp))
                }
                ChatMessageEditStatus(model, message, writesByTarget?.get(message.id) ?: emptyList())
                }
            }
            if (windowEndOffset > 0) item(key = "later-messages") {
                TextButton(onClick = { windowEndOffset = (windowEndOffset - 50).coerceAtLeast(0) }, modifier = Modifier.fillMaxWidth().testTag("chat.loadLater")) {
                    Text("Load newer messages ($windowEndOffset)")
                }
            }
            items(pending, key = { it.id }) { item ->
                val me = people?.person(c.signerNpub) ?: studio.otherstuff.ambulando.core.profiles.PersonDisplay.unknown(c.signerNpub ?: "")
                ConversationCard {
                  MessageRowLayout(me, "", own = threadId != null, avatar = { studio.otherstuff.ambulando.app.ui.chat.ChatProfileAvatar(me, profileScope, profiles.firstOrNull { it.npub == me.npub }, openUrl = services.openUrl) }) {
                    if (item.body.isNotBlank()) Text(item.body, color = studio.otherstuff.ambulando.app.ui.theme.Amb.colors.mutedForeground)
                    item.attachments.filter { it.isText }.forEach { a ->
                        TextAttachmentCard(a.filename, a.sizeBytes, a.text?.lines, null, if (a.complete) "Uploaded" else "Waiting to upload", "chat.pending.attachment.${a.id}", onOpen = null)
                    }
                    val canSend = outboxGate?.value?.open == true && !removed
                    Text(item.statusLabel(canSend), fontSize = AmbType.caption, color = amb.mutedForeground)
                    OutboxActions(item, canSend, model::retrySavedSend,
                        onEdit = if (composing && editing == null) ::restoreSavedSend else null,
                        onCancel = if (family) null else { selected -> model.removeSavedSend(selected, restoreDraft = false) },
                        actionScope = draftScope,
                    )
                  }
                }
            }
            if (visibleProgress.isNotEmpty()) item(key = "agent-activity-tail") {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    visibleProgress.forEach { activity ->
                        key(activity.activityId, activity.turnId) {
                            AgentProgressCard(activity, agentNow, true, progressAgentName(activity.agentNpub), onDisclosure = { activityInteraction++ },
                                openSession = if (removed) null else ({ selectedSession = activity.id to activity.turnId }),
                                disclosure = activityDisclosures.getOrPut("${activity.activityId}:${activity.turnId}") { AgentProgressDisclosure() }) {
                                draftScope.launch { model.sync.refreshAgentActivity(c, w, channel, force = true,
                                    threadId = threadId, activityId = activity.activityId, beforeSequence = activity.historyBefore) }
                            }
                        }
                    }
                }
            }

        }
        },
        details = {
        if (removed) Text("No longer available to you", Modifier.padding(12.dp))
        uploadRows.filter { it.kind != UploadToken.Kind.IMAGE && it.target == target && it.markdown == null && (editing == null || it.id in editUploads) }.forEach { upload ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(upload.filename + " · " + uploadPhase(upload.phase), style = MaterialTheme.typography.labelSmall, maxLines = 1, modifier = Modifier.weight(1f).testTag("chat.upload.${upload.id}"))
                if (upload.retryable) TextButton(onClick = { uploads.retry(upload.id) }) { Text("Retry") }
                TextButton(onClick = { uploads.remove(upload.id) }) { Text("Remove") }
            }
        }
        draftAttachments.filter { editing == null && it.isText }.forEach { a ->
            val preview = rememberStagedPreview(model, a)
            TextAttachmentCard(
                a.filename, a.sizeBytes, a.text?.lines, preview, if (a.complete) "Uploaded" else "Saved on this device", "chat.draft.attachment.${a.id}",
                onOpen = { openDraft = a }, onRemove = { model.removeDraftAttachment(target, a.id); if (justAdded?.id == a.id) justAdded = null },
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
        if (editing == null) draftAttachments.filterNot { it.isText }.forEach { attachment ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(attachment.filename, Modifier.weight(1f), maxLines = 1)
                TextButton(onClick = { model.removeDraftAttachment(target, attachment.id) }) { Text("Remove") }
            }
        }
        justAdded?.takeIf { editing == null }?.let { added -> Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("${added.filename} added from your paste", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f).testTag("chat.paste.notice"))
            TextButton(onClick = { model.removeDraftAttachment(target, added.id); justAdded = null }, modifier = Modifier.testTag("chat.paste.undo")) { Text("Undo") }
        } }
        if (!family && typing && activeMention != null) mentionLookup.let { result ->
            studio.otherstuff.ambulando.app.ui.chat.MentionLookahead(result.candidates, status = if (result.loading) "Searching…" else result.error, onPick = { mention ->
                field.value = studio.otherstuff.ambulando.app.ui.chat.ComposerInsert.mention(field.value, mention)
                mentions = (mentions.filter { it.npub != mention.npub || it.type != mention.type } + mention)
                persistComposer()
            })
        }
        if (!family && editing == null) studio.otherstuff.ambulando.app.voice.VoiceRecorderUi(model, c, target, composing, voiceAction?.error) { composeOnly?.onEnqueued?.invoke(it) }
        if (!family) studio.otherstuff.ambulando.app.ui.workspaces.WorkspaceComposerContext(model)
        },
        composer = {
        Column(Modifier.fillMaxWidth().background(amb.card)) {
        if (artefacts?.discuss == true) {
            val tab = artefacts.tabs.firstOrNull { it.id == artefacts.selected && it.attached && !it.publicationHeld }
            if (tab != null) Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp).testTag("thread.artefacts.target")) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                TextButton(onClick = { artefacts.shown = true }, modifier = Modifier.weight(1f)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text("Selected: ${tab.title}", Modifier.weight(1f), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        Text(tab.versionLabel, Modifier.padding(start = 6.dp), maxLines = 1, style = MaterialTheme.typography.labelSmall)
                    }
                }
                }
                Row {
                TextButton(onClick = {
                    val mention = Mention(if (tab.kind == "doc") MentionType.DOC else MentionType.FILE, tab.id, tab.title)
                    field.value = studio.otherstuff.ambulando.app.ui.chat.ComposerInsert.at(field.value)
                    field.value = studio.otherstuff.ambulando.app.ui.chat.ComposerInsert.mention(field.value, mention)
                    mentions = mentions.filter { it.type != mention.type || it.id != mention.id } + mention
                    persistComposer()
                }, enabled = composing && !artefacts.busy, modifier = Modifier.testTag("thread.artefacts.tag")) { Text("Tag") }
                TextButton(onClick = { artefacts.listing = true }) { Text("Switch") }
                TextButton(onClick = { artefacts.discuss = false }) { Text("Clear Send target") }
                }
            }
        }
        if (pendingSend != null && artefacts?.sending == true) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).testTag("chat.send.pending"), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            val preparing = pendingSend.phase == AppModel.PendingSend.Phase.PREPARING
            Text(if (preparing) "Preparing attached artefacts for Send… You can keep typing." else "Queuing your message…", modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            // Cancel is offered only before the Send starts committing, so it can always keep its promise.
            if (preparing) TextButton(onClick = { model.cancelSend(pendingSend) }, modifier = Modifier.testTag("chat.send.cancel")) { Text("Cancel") }
        }
        editing?.let { message -> Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).testTag("chat.edit.banner"), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("Editing message", modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            TextButton(onClick = { finishEdit() }, modifier = Modifier.testTag("chat.edit.cancel")) { Text("Cancel") }
        } }
        HorizontalDivider(thickness = 1.dp, color = amb.border)
        if (!removed) key(target, editSession) {
            ComposerPills(model, target, text, mentions, uploadRows, preview, { preview = it }) { token ->
                uploadHost.replaceUploadToken(token, "")
            }
        }
        Row(Modifier.readingWidth().align(androidx.compose.ui.Alignment.CenterHorizontally).clickable(enabled = typing) { composerFocus.requestFocus(); keyboard?.show() }.testTag("chat.composer.area").padding(start = 6.dp, end = 10.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = androidx.compose.ui.Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (family) TextButton(onClick = { pickerOwner = target to editSession; picker.launch(arrayOf("image/*")) }, enabled = typing) { Text("Photo") }
            else studio.otherstuff.ambulando.app.ui.chat.ComposerControls(typing, onRecord = { voiceAction?.record?.invoke() }, recordEnabled = editing == null && voiceAction?.available == true, onPick = { pickerOwner = target to editSession; picker.launch(arrayOf("image/*", "*/*")) }, onPaste = { pasteClipboard() }, onMention = { composerFocus.requestFocus(); keyboard?.show(); field.value = studio.otherstuff.ambulando.app.ui.chat.ComposerInsert.at(field.value); persistComposer() })
            val channelName = labels[channel]
            Column(Modifier.weight(1f)) {
            ComposerRichInput(typing, { uri, release -> pasteUri(uri, release) }, { pasteClipboard() }) {
            ConversationInput(field.value, ::changeValue, typing, if (family) 3 else 8, pills,
                if (composeOnly != null) "Start a new thread…" else if (threadId == null) channelName?.let { "Message #$it" } ?: "Message" else "Reply",
                Modifier.focusRequester(composerFocus).composerImagePasteMenu(clipboard, typing) { pasteClipboard() }.contentReceiver(receiver))

            }
            if (PastedTextPolicy.showsCounter(text)) Text("${PastedTextPolicy.remaining(text)} characters left", fontSize = AmbType.caption, color = amb.mutedForeground, modifier = Modifier.padding(start = 12.dp, top = 2.dp).testTag("chat.counter"))
            }
            val sendEnabled = composing && (text.isNotBlank() || (editing == null && draftAttachments.isNotEmpty())) && !UploadToken.containsAny(text)
            val sendAction = send@{
                if (composeOnly != null && !model.canStartThread(target)) return@send
                val body = text
                val message = editing
                if (message != null) {
                    if (!removed && !message.readOnly && !message.accessRemoved && message.senderNpub == c.signerNpub) {
                        val encoded = MentionCodec.encode(body.trim(), mentions)
                        val session = editSession
                        editSaving = true
                        model.enqueueMessageEdit(target, message, encoded) { queued ->
                            if (editSession == session) { editSaving = false; if (queued) finishEdit() }
                        }
                    }
                } else {
                    val savingArtefacts = artefacts?.tabs?.any { it.open } == true
                    if (savingArtefacts) artefacts?.sending = true
                    val editsAtSend = composerEdits
                    model.send(target, body, c, w, mentions, prepareArtefacts = { artefacts?.prepare(target) }, sendFinished = { artefacts?.busy = false; artefacts?.sending = false }, sendFailed = artefacts?.let { state -> { e -> state.failure = "Send paused: ${e.message}. Resolve the tab and press Send to retry; your draft is retained." } }, enqueued = { composeOnly?.onEnqueued?.invoke(it) }) {
                    // Cleared at once only when not edited since Send; the stored draft then decides what is shown.
                    if (editing == null && composerEdits == editsAtSend) { text = ""; mentions = emptyList() }
                    sent++
                }
                }
                Unit
            }
            if (editing != null) Button(onClick = sendAction, enabled = sendEnabled, modifier = Modifier.testTag("chat.edit.save")) { Text("Save") }
            else if (family) Button(onClick = sendAction, enabled = sendEnabled, modifier = Modifier.heightIn(min = 56.dp).testTag("chat.send")) { Text("Send", style = MaterialTheme.typography.titleMedium) }
            else studio.otherstuff.ambulando.app.ui.chat.SendButton(sendEnabled, sendAction)
        }
        }
        },
    )
    openDraft?.let { a -> draftAttachments.firstOrNull { it.id == a.id }?.let { current -> DraftTextDialog(model, target, current) { openDraft = null } } ?: run { openDraft = null } }
    ChatMessageDeleteDialog(model, deleting.takeIf { !removed }, onDeleteDone = { deleting = null })
    openSent?.let { (messageId, attachment) -> SentTextDialog(model, messageId, channel, attachment, editable = !removed && !family) { openSent = null } }

}

@Composable internal fun ConnectedDocuments(model: AppModel, docId: String?) {
    val w = model.workspace ?: return
    val services = LocalAppServices.current
    if (docId != null) {
        val record by remember(w.id, docId) { model.store.liveQuery(ScreenInvalidation.docBody(w.id)) { model.store.reader.doc(w.id, docId) } }.collectAsState(null)
        val body by remember(w.id, docId) { model.store.liveQuery(ScreenInvalidation.docBody(w.id)) { model.store.reader.docBody(w.id, docId) } }.collectAsState(null)
        LaunchedEffect(w.id, docId) { model.sync.refreshDoc(model.connection!!, w, docId); model.markViewed(ViewStateRecord.ResourceType.DOCUMENT, docId) }
        // Edit as the default opening mode: start editing once per visit when the document can be edited.
        val editable = body != null && record?.accessRemoved == false && !w.accessRemoved
        LaunchedEffect(docId, editable, model.documentOpensInEdit) {
            if (model.documentOpensInEdit && editable && model.autoEditedDoc != docId) { model.autoEditedDoc = docId; model.editorDoc = docId }
        }
        val c0 = model.connection
        val drafts by remember(c0?.id, w.id) { model.store.liveQuery({ it.table == StoreTable.DOC_DRAFTS }) { if (c0 == null) emptySet() else model.store.reader.docDraftIds(c0.id, w.id) } }.collectAsState(emptySet())
        val hasDraft = docId in drafts
        val amb = studio.otherstuff.ambulando.app.ui.theme.Amb.colors
        var actionsMenu by remember { mutableStateOf(false) }
        var openMove by remember { mutableStateOf<(() -> Unit)?>(null) }
        var addToGoal by remember(docId) { mutableStateOf(false) }
        if (addToGoal) AddToGoalSheet(model, studio.otherstuff.ambulando.core.goals.GoalLinkType.DOC, docId, record?.channelId) { addToGoal = false }
        val canEdit = body != null && record?.accessRemoved == false && !w.accessRemoved
        Column(Modifier.fillMaxSize().background(studio.otherstuff.ambulando.app.ui.theme.Amb.paperSurround)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp, androidx.compose.ui.Alignment.End)) {
                record?.let { doc ->
                    MoveDocument(model, doc, !doc.accessRemoved && !w.accessRemoved) { open -> SideEffect { openMove = open } }
                    Box {
                        IconButton(onClick = { actionsMenu = true }, modifier = Modifier.testTag("doc.actions")) { Icon(Icons.Outlined.MoreHoriz, "Document actions") }
                        DropdownMenu(expanded = actionsMenu, onDismissRequest = { actionsMenu = false }) {
                            DropdownMenuItem(text = { Text("Move…") }, enabled = !doc.accessRemoved && !w.accessRemoved && services.unlocked, modifier = Modifier.testTag("doc.move"),
                                onClick = { actionsMenu = false; openMove?.invoke() })
                            DropdownMenuItem(text = { Text("Add to goal…") }, enabled = !doc.accessRemoved && !w.accessRemoved && services.unlocked, modifier = Modifier.testTag("doc.addToGoal"),
                                onClick = { actionsMenu = false; addToGoal = true })
                        }
                    }
                }
                TextButton(onClick = { model.editorDoc = docId }, enabled = canEdit, modifier = Modifier.testTag("doc.edit")) { Text(if (hasDraft) "Continue editing" else "Edit", fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold) }
            }
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) { item {
                val c = model.connection
                val readerScope = rememberCoroutineScope()
                val epoch = remember(docId) { mutableIntStateOf(0) }
                val readerWiki = if (c != null) remember(docId, c.id, w.id) {
                    studio.otherstuff.ambulando.core.docs.WikiLinkController(docId, appWikiEnvironment(model, c, w, docId,
                        visit = { studio.otherstuff.ambulando.core.docs.WikiVisit(model.connection?.id, model.workspace?.id ?: "", true, epoch.intValue, c.signerNpub, model.wikiContextEpoch) },
                        beforeLeaving = { true }, navigate = { id -> services.openMention("document", id) }))
                } else null
                DisposableEffect(docId) { onDispose { epoch.intValue++ } }
                // The paper: white, 4dp corners, a hairline and a soft shadow, as on the iPhone's reader.
                Column(Modifier.fillMaxWidth().shadow(3.dp, androidx.compose.foundation.shape.RoundedCornerShape(4.dp), ambientColor = amb.primary.copy(alpha = 0.06f), spotColor = amb.primary.copy(alpha = 0.06f))
                    .background(androidx.compose.ui.graphics.Color.White, androidx.compose.foundation.shape.RoundedCornerShape(4.dp))
                    .border(1.dp, androidx.compose.ui.graphics.Color(0xFFDCDCE1), androidx.compose.foundation.shape.RoundedCornerShape(4.dp)).padding(horizontal = 14.dp, vertical = 12.dp).testTag("doc.paper"),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    record?.let { doc ->
                        val place = model.channels.firstOrNull { it.id == doc.channelId }
                        val meta = listOfNotNull(place?.let { ch -> model.scopes.firstOrNull { it.id == ch.scopeId }?.name }, place?.let { "#" + it.name },
                            studio.otherstuff.ambulando.app.ui.chat.ChatTime.label(doc.updatedAt).takeIf { it.isNotBlank() }).joinToString(" · ")
                        if (meta.isNotEmpty()) Text(meta, fontSize = studio.otherstuff.ambulando.app.ui.theme.AmbType.footnote, color = amb.mutedForeground, modifier = Modifier.testTag("doc.meta"))
                        if (hasDraft && canEdit) Box(Modifier.clickable { model.editorDoc = docId }.testTag("doc.draftNotice")) {
                            studio.otherstuff.ambulando.app.ui.theme.Notice(studio.otherstuff.ambulando.app.ui.theme.NoticeTone.INFO, "You have unsaved edits on this phone. Continue editing to save or discard them.")
                        }
                        if (doc.accessRemoved) studio.otherstuff.ambulando.app.ui.theme.Notice(studio.otherstuff.ambulando.app.ui.theme.NoticeTone.INFO, "You can no longer edit this document. Open it on the web to edit.")
                    }
                    body?.let { RichDocument(model, it, record?.accessRemoved == false, readerWiki) } ?: Text("Document body not cached yet", color = amb.mutedForeground)
                    LinkedFrom(model, docId)
                }
                DocumentComments(model, docId, record?.accessRemoved == false && !w.accessRemoved)
            } }
        }
    } else {
        DocsList(model)
    }
}

@Composable internal fun ConnectedFiles(model: AppModel) {
    val w = model.workspace ?: return
    val rows by remember(w.id, model.context) { model.store.liveQuery(ScreenInvalidation.files(w.id)) { model.store.reader.files(w.id, model.context) } }.collectAsState(emptyList())
    LazyColumn(contentPadding = PaddingValues(16.dp)) { items(rows, key = { it.id }) { file ->
        Text(file.displayName); Text(file.contentType ?: "File", style = MaterialTheme.typography.labelSmall)
        if (file.accessRemoved) Text("No longer available to you")
    } }
}

@Composable internal fun ConnectedActivity(model: AppModel) {
    val w = model.workspace ?: return
    val services = LocalAppServices.current
    val snapshot by remember(w.id, model.context) { model.store.liveQuery({ it.workspaceId == w.id }) {
        studio.otherstuff.ambulando.app.ui.deck.DeckInbox.load(model.store, w.id, model.connection?.signerNpub, model.context,
            model.context.scopeId?.let { model.channels.filter { it.scopeId == model.context.scopeId && (model.context.channelId == null || it.id == model.context.channelId) }.map { it.id } })
    } }.collectAsState(studio.otherstuff.ambulando.app.ui.deck.DeckInboxSnapshot())
    LazyColumn(contentPadding = PaddingValues(12.dp)) { items(snapshot.items, key = { it.id }) { row ->
        TextButton(onClick = {
            when (row.kind) {
                DeckActivity.Kind.TASK -> services.open(WorkRoute.Task(w.id, row.recordId))
                DeckActivity.Kind.DOCUMENT -> services.open(WorkRoute.Doc(w.id, row.recordId))
                DeckActivity.Kind.FILE -> services.open(WorkRoute.File(w.id, row.recordId))
                DeckActivity.Kind.CHAT -> services.open(WorkRoute.Thread(w.id, row.channelId, row.recordId))
            }
        }) { Column { Text(row.title); Text(row.subtitle, style = MaterialTheme.typography.bodySmall) } }
    } }
}

/** The composer's text value, kept whole (text, selection and IME composition) so a keyboard is never disturbed. */
@Stable internal class ComposerField {
    var value by mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(""))
    /** Replaces the text from the app (a draft restore, a mention); the caret goes to the end. */
    var text: String
        get() = value.text
        set(next) { value = androidx.compose.ui.text.input.TextFieldValue(next, androidx.compose.ui.text.TextRange(next.length)) }
}

/** Where a conversation was left: the first visible row, its offset, and whether it was following the newest. */
data class ChatPosition(val key: Any?, val offset: Int, val follow: Boolean)

/**
 * Keeps a conversation readable from its first layout: it opens on its newest message (never an empty or stale scroll
 * position), or where the reader left it when they had scrolled back. While the reader is at the bottom it follows new
 * messages and rows that grow after they are drawn (images, previews); scrolling up stops following until they return to
 * the bottom. [keys] are the list's item keys in order.
 */
@Composable internal fun ChatFollowsNewest(
    state: androidx.compose.foundation.lazy.LazyListState, target: ChatTarget, loaded: Boolean, keys: List<Any>,
    saved: ChatPosition?, sent: Long = 0L, activityTail: Any? = null, activityInteraction: Long = 0L, anchorKey: Any? = null, onSave: (ChatPosition) -> Unit,
) {
    var follow by remember(target) { mutableStateOf(saved?.follow ?: true) }
    var placed by remember(target) { mutableStateOf(false) }
    val count = keys.size
    LaunchedEffect(sent) { if (sent > 0) { follow = true; if (count > 0) state.requestScrollToItem(count - 1, FOLLOW_OFFSET) } }
    LaunchedEffect(state) {
        var wasScrolling = false
        snapshotFlow { state.isScrollInProgress }.collect { scrolling ->
            if (scrolling) wasScrolling = true
            else if (wasScrolling && placed) { follow = !state.canScrollForward; wasScrolling = false }
        }
    }
    LaunchedEffect(activityInteraction) { if (activityInteraction > 0) follow = false }
    LaunchedEffect(state, loaded, count, activityTail) {
        if (!loaded || count == 0) return@LaunchedEffect
        if (!placed) {
            if (anchorKey != null && anchorKey !in keys) return@LaunchedEffect
            placed = true
            val index = saved?.takeIf { !it.follow }?.let { keys.indexOf(it.key) }?.takeIf { it >= 0 }
            if (index != null) { state.requestScrollToItem(index, saved.offset); return@LaunchedEffect }
            follow = true
        }
        if (follow) state.requestScrollToItem(count - 1, FOLLOW_OFFSET)
    }
    LaunchedEffect(state, loaded) {
        // The viewport height is observed too: the keyboard resizes the list in animated steps, a step can overwrite a pending
        // request, and canScrollForward then stays true, so no flip would ever ask again (the newest message stayed hidden).
        if (loaded) snapshotFlow { state.canScrollForward to state.layoutInfo.viewportSize.height }.collect { (more, _) ->
            val total = state.layoutInfo.totalItemsCount
            // A layout snapshot may arrive during measurement. Request the next layout instead of re-entering it.
            if (more && placed && follow && !state.isScrollInProgress && total > 0) state.requestScrollToItem(total - 1, FOLLOW_OFFSET)
        }
    }
    DisposableEffect(state) {
        onDispose { if (placed) onSave(ChatPosition(state.layoutInfo.visibleItemsInfo.firstOrNull()?.key, state.firstVisibleItemScrollOffset, follow)) }
    }
}

/** Scrolling to the last row with a large offset lands on the end of the list (the offset is clamped). */
private const val FOLLOW_OFFSET = 1_000_000

/** An upload's state in words. */
internal fun uploadPhase(phase: ComposerUpload.Phase): String = when (phase) {
    ComposerUpload.Phase.Preparing -> "Preparing"
    ComposerUpload.Phase.Waiting -> "Waiting to upload"
    ComposerUpload.Phase.Uploading -> "Uploading"
    is ComposerUpload.Phase.Failed -> "Failed: ${phase.message}"
    is ComposerUpload.Phase.Done -> "Uploaded"
}

/** "Linked from": saved pages that link to this document, with how many saved pages could be checked on this device. */
@Composable internal fun LinkedFrom(model: AppModel, docId: String) {
    val w = model.workspace ?: return
    val services = LocalAppServices.current
    val amb = studio.otherstuff.ambulando.app.ui.theme.Amb.colors
    val links by remember(w.id, docId) { model.store.liveQuery({ it.workspaceId == w.id && (it.table == StoreTable.DOCS || it.table == StoreTable.DOC_BODIES) }) { model.store.reader.docBacklinks(w.id, docId) } }.collectAsState(null)
    val found = links ?: return
    var open by remember(docId) { mutableStateOf(false) }
    Column(Modifier.padding(top = 8.dp).testTag("doc.linkedfrom"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable { open = !open }.testTag("doc.linkedfrom.toggle"), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("Linked from", Modifier.weight(1f), fontSize = AmbType.subheadline, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, color = amb.foreground)
            Icon(if (open) androidx.compose.material.icons.Icons.Outlined.ExpandLess else androidx.compose.material.icons.Icons.Outlined.ExpandMore, null, tint = amb.mutedForeground)
        }
        if (open) {
            found.docs.forEach { page ->
                val place = model.channels.firstOrNull { it.id == page.channelId }?.let { channel ->
                    listOfNotNull(model.scopes.firstOrNull { it.id == channel.scopeId }?.name, "#" + channel.name).joinToString(" / ")
                }
                Column(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable { services.open(WorkRoute.Doc(w.id, page.id)) }.testTag("doc.linkedfrom.${page.id}"), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(page.title, fontSize = AmbType.body, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, color = amb.foreground)
                    place?.let { Text(it, fontSize = AmbType.caption, color = amb.mutedForeground) }
                }
            }
            if (found.docs.isEmpty()) Text("No page saved on this device links here.", fontSize = AmbType.footnote, color = amb.mutedForeground)
            Text("Checked ${found.checked} saved page" + (if (found.checked == 1) "" else "s") + " on this device.", fontSize = AmbType.caption, color = amb.mutedForeground)
        }
    }
}

@Composable internal fun MessageSurface(thread: Boolean, own: Boolean, modifier: Modifier, content: @Composable BoxScope.() -> Unit) {
    if (thread) ThreadReplySurface(own, modifier, content) else ConversationCard(modifier, content)
}


@Composable internal fun ConversationMessages(loaded: Boolean, empty: Boolean, thread: Boolean,
    listState: androidx.compose.foundation.lazy.LazyListState, content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit) {
    if (!loaded || empty) Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) {
        Text(if (!loaded) "Loading conversation…" else if (thread) "No replies yet" else "No messages yet",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag(if (loaded) "chat.empty" else "chat.loading"))
    } else Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.TopCenter) {
        LazyColumn(Modifier.readingWidth().fillMaxHeight().testTag("chat.messages"), state = listState,
            contentPadding = PaddingValues(vertical = 8.dp), content = content)
    }
}

@Composable internal fun ConversationInput(value: androidx.compose.ui.text.input.TextFieldValue,
    change: (androidx.compose.ui.text.input.TextFieldValue) -> Unit, enabled: Boolean, lines: Int,
    transformation: androidx.compose.ui.text.input.VisualTransformation, placeholder: String, modifier: Modifier = Modifier) {
    val amb = studio.otherstuff.ambulando.app.ui.theme.Amb.colors
    androidx.compose.foundation.text.BasicTextField(value, change, enabled = enabled, maxLines = lines, visualTransformation = transformation,
        textStyle = androidx.compose.ui.text.TextStyle(color = amb.foreground, fontSize = AmbType.body),
        cursorBrush = androidx.compose.ui.graphics.SolidColor(amb.primary), decorationBox = { inner ->
            Box(Modifier.fillMaxWidth().heightIn(min = studio.otherstuff.ambulando.app.ui.chat.ComposerMinHeight)
                .background(amb.muted, androidx.compose.foundation.shape.RoundedCornerShape(18.dp)).padding(horizontal = 12.dp, vertical = 10.dp),
                contentAlignment = androidx.compose.ui.Alignment.TopStart) {
                if (value.text.isEmpty()) Text(placeholder, fontSize = AmbType.body, color = amb.mutedForeground)
                inner()
            }
        }, modifier = Modifier.fillMaxWidth().then(modifier).testTag("chat.composer"))
}

/** Keep the button centred across the whole message. Crowded reaction bars wrap above it. */
@Composable
private fun MessageSessionRow(reactions: @Composable () -> Unit, sessions: @Composable () -> Unit) {
    androidx.compose.ui.layout.Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            Box { reactions() }
            Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) { sessions() }
        },
    ) { children, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val bar = children[0].measure(loose)
        val links = children[1].measure(loose)
        val width = constraints.maxWidth
        val (start, stacked) = sessionPlacement(width, bar.width, links.width)
        val height = if (stacked) bar.height + links.height else maxOf(bar.height, links.height)
        layout(width, height) {
            bar.placeRelative(0, if (stacked) 0 else (height - bar.height) / 2)
            links.placeRelative(start,
                if (stacked) bar.height else (height - links.height) / 2)
        }
    }
}

internal fun sessionPlacement(width: Int, reactions: Int, links: Int): Pair<Int, Boolean> {
    val centre = (width - links) / 2
    return if (reactions + links > width) centre to true else maxOf(centre, reactions) to false
}
