package studio.otherstuff.ambulando.app.ui.deck

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.imePadding
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import kotlinx.coroutines.launch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import studio.otherstuff.ambulando.app.ui.chat.readingWidth
import studio.otherstuff.ambulando.app.ui.nav.LocalAppServices
import studio.otherstuff.ambulando.app.ui.nav.ScreenScope
import studio.otherstuff.ambulando.app.ui.nav.WorkRoute
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.app.ui.theme.Button
import studio.otherstuff.ambulando.app.ui.theme.IconButton
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import studio.otherstuff.ambulando.core.deck.DeckActivity
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.StoreTable
import studio.otherstuff.ambulando.core.store.liveQuery
import studio.otherstuff.ambulando.core.surfaces.PinRecord
import studio.otherstuff.ambulando.core.sync.attentionPreference
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Legacy Deck carousel enum retained for compatibility with targeted card-level tests;
 * the unified [DeckScreen] now replaces the multi-page carousel with one Deck experience at Workspace and Channel levels.
 */
enum class DeckCard(val key: String, val title: String) {
    HELLO("hello", "Hello and Links"),
    INBOX("inbox", "Activity"),
    ACTIVITY("activity", "All activity"),
    PINNED("pinned", "Pinned items"),
    CANVAS("canvas", "Canvas"),
    FEED("feed", "Feed"),
    RECENT("recent", "Recent channels");

    companion object {
        fun visible(hasPins: Boolean, canvasEnabled: Boolean = false): List<DeckCard> = entries.filter { (it != PINNED || hasPins) && (it != CANVAS || canvasEnabled) }
        fun fromKey(key: String?): DeckCard? = entries.firstOrNull { it.key == key }
    }
}

private val greetingDateFormat = DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.getDefault())

/**
 * Unified Deck for both Workspace level (`navigation.context.isHome`) and Channel/Scope level.
 *
 * - **Workspace Deck**: greeting, collapsible private Daily Briefing, live-count supporting sections
 *   (Goals, Pinned, latest 5 In progress + View all to Kanban, optional Canvases) and unified Latest updates.
 * - **Channel Deck**: lean operational view with channel search, Show/From filter menu, `+ New thread`,
 *   channel pins (`Pinned here`), latest 5 In progress tasks + View all to Channel Kanban, and channel activity.
 * - **Responsive**: 68/32 two-column layout on wide screens (`>= 840dp`); single-column activity list with
 *   live-count pill controls opening bottom sheets on phones.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun DeckScreen(
    store: LocalStore,
    screen: ScreenScope,
    navigation: WorkNavigation,
    pins: PinsSnapshot,
    intents: DeckIntents,
    modifier: Modifier = Modifier,
    status: SurfaceStatusLookup = SurfaceStatusLookup.NONE,
    active: Boolean = true,
    inboxRequests: Int = 0,
    /** The workspace's `canvas` feature flag; Canvases appear only while it is on. */
    canvasEnabled: Boolean = false,
    /** Opens the active channel's existing management page when available. */
    onChannelOptions: (() -> Unit)? = null,
    /** Draws the New thread composer over Deck (null: the host cannot start threads, so no button is shown). */
    newThread: (@Composable (opened: Pair<String, String>, current: ScreenScope, onClose: () -> Unit) -> Unit)? = null,
    /** Private personal Daily Briefing card — rendered on Workspace Deck only, never on Channel Deck. */
    briefing: (@Composable () -> Unit)? = null,
    /** Personal workspace goals model — rendered on Workspace Deck only, never on Channel Deck. */
    goals: DeckGoalsModel? = null,
) {
    val amb = Amb.colors
    val services = LocalAppServices.current
    val isWorkspaceDeck = navigation.context.isHome
    val currentChannel = navigation.channel(navigation.context.channelId)
    val currentScope = navigation.scope(navigation.context.scopeId)
    val channelIds = navigation.context.scopeId?.let { navigation.channels().map { it.id } }

    var composing by rememberSaveable { mutableStateOf(false) }
    var windowed by rememberSaveable(screen.workspaceId, navigation.context.scopeId, navigation.context.channelId) { mutableStateOf(true) }
    var filterScopeName by rememberSaveable(screen.workspaceId, navigation.context.scopeId, navigation.context.channelId) { mutableStateOf(DeckActivity.FilterScope.ALL.name) }
    val filterScope = DeckActivity.FilterScope.entries.firstOrNull { it.name == filterScopeName } ?: DeckActivity.FilterScope.ALL
    var kinds by rememberSaveable(
        screen.workspaceId, navigation.context.scopeId, navigation.context.channelId,
        stateSaver = listSaver(
            save = { set: Set<DeckActivity.Kind> -> set.map { it.name } },
            restore = { names -> DeckActivity.Kind.entries.filter { it.name in names }.toSet() },
        ),
    ) { mutableStateOf(DeckActivity.Kind.entries.toSet()) }
    var search by rememberSaveable(screen.workspaceId, navigation.context.scopeId, navigation.context.channelId) { mutableStateOf("") }
    var searchOpen by rememberSaveable(screen.workspaceId, navigation.context.scopeId, navigation.context.channelId) { mutableStateOf(false) }
    var revealed by remember(screen, navigation.context, windowed) { mutableIntStateOf(DeckInbox.PAGE_SIZE) }
    var showDismissed by remember(screen, navigation.context) { mutableStateOf(false) }
    var undo by remember(screen, navigation.context) { mutableStateOf<DeckActivity.Item?>(null) }
    var expandedRowId by remember(screen, navigation.context) { mutableStateOf<String?>(null) }
    var optionsMenu by remember(screen, navigation.context) { mutableStateOf(false) }
    var openSheet by remember(screen, navigation.context) { mutableStateOf<DeckSupportingSheet?>(null) }

    val nowMillis = { if (services.sample) studio.otherstuff.ambulando.core.sample.SampleClock.NOW_MILLIS else System.currentTimeMillis() }

    val query by rememberPausableQuery(
        initial = DeckInboxSnapshot(),
        store = store,
        visible = active,
        key = "unified:$screen:${channelIds?.joinToString(",")}:$windowed",
        matches = DeckInbox.matches(screen.workspaceId),
        onFreshStart = { intents.refreshInbox(navigation.context) },
    ) {
        DeckInbox.load(store, screen.workspaceId, screen.signerNpub, navigation.context, channelIds, windowed = windowed, now = nowMillis())
    }

    val canvasesQuery by rememberPausableQuery(
        initial = DeckCanvasSnapshot(),
        store = store,
        visible = active && canvasEnabled && isWorkspaceDeck,
        key = "canvases:${screen.workspaceId}",
        matches = DeckCanvases.matches(screen.workspaceId),
        onFreshStart = { if (canvasEnabled) intents.refreshCanvases() },
    ) {
        DeckCanvases.load(store, screen.workspaceId)
    }

    val attention by remember(store, screen.connectionId, screen.workspaceId) {
        store.liveQuery({ it.table == StoreTable.APP_STATE }) {
            store.reader.attentionPreference(screen.connectionId, screen.workspaceId).types
        }
    }.collectAsState(studio.otherstuff.ambulando.core.preferences.AttentionTypes())

    var activityTick by remember(screen) { mutableLongStateOf(0L) }
    LaunchedEffect(active, query.value) {
        while (active && query.value.itemsAt(nowMillis()).any { it.isWorking }) {
            kotlinx.coroutines.delay(1000)
            activityTick++
        }
    }
    val currentNow = remember(activityTick, active, query.value) { nowMillis() }
    val snapshot = remember(query.value, activityTick, active) {
        query.value.copy(items = query.value.itemsAt(currentNow))
    }

    // Channel/scope-filtered pins for Channel Deck; full workspace pins for Workspace Deck.
    val locationPins = remember(pins.visibleItems, isWorkspaceDeck, navigation.context, channelIds) {
        if (isWorkspaceDeck) pins.visibleItems
        else {
            val chId = navigation.context.channelId
            val scId = navigation.context.scopeId
            val chSet = channelIds?.toSet() ?: emptySet()
            pins.visibleItems.filter { item ->
                when {
                    chId != null -> item.channelId == chId || (item.pin.resourceType == PinRecord.ResourceType.CHANNEL && item.pin.resourceId == chId)
                    scId != null -> item.scopeId == scId || item.channelId in chSet || (item.pin.resourceType == PinRecord.ResourceType.CHANNEL && item.pin.resourceId in chSet)
                    else -> true
                }
            }
        }
    }

    val attentionItems = remember(snapshot.items, attention) {
        snapshot.items.filter { attention.showsActivity(it.isUnread, it.kind.wire) }
    }
    val typeCounts = remember(attentionItems, windowed, filterScope, search) {
        val scoped = DeckActivity.filter(attentionItems, DeckActivity.Kind.entries.toSet(), search, filterScope)
            .filter { !windowed || !it.isDismissed }
        DeckActivity.Kind.entries.associateWith { kind -> scoped.count { it.kind == kind } }
    }
    val matching = remember(attentionItems, kinds, search, filterScope) {
        DeckActivity.filter(attentionItems, kinds, search, filterScope)
    }
    // Personal dismissal applies to the 5-day feed; "All activity" retains full history without hiding dismissed items.
    val shown = remember(matching, windowed) { if (windowed) matching.filter { !it.isDismissed } else matching }
    val dismissedRows = remember(matching, windowed) { if (windowed) matching.filter { it.isDismissed } else emptyList() }
    val pagedShown = remember(shown, windowed, revealed) { if (windowed) shown else shown.take(revealed) }
    val selection = remember(store, screen, navigation.context, active) { DeckSelection() }
    val selectionScope = androidx.compose.runtime.rememberCoroutineScope()
    val visible = remember(selection.selecting, pagedShown, dismissedRows, showDismissed, snapshot.removed) {
        if (!selection.selecting) emptyList() else
            (if (showDismissed) pagedShown + dismissedRows else pagedShown).filterNot { it.id in snapshot.removed }
    }
    val visibleIds = remember(visible) { visible.mapTo(hashSetOf()) { it.id } }
    LaunchedEffect(visibleIds) { selection.retain(visibleIds) }
    androidx.activity.compose.BackHandler(selection.selecting) { selection.cancel() }

    val dayBuckets = remember(pagedShown, currentNow) {
        val grouped = LinkedHashMap<String, MutableList<DeckActivity.Item>>()
        for (item in pagedShown) {
            val label = DeckActivity.dayBucket(item.activityAt, currentNow)
            grouped.getOrPut(label) { ArrayList() }.add(item)
        }
        grouped.entries.map { it.key to it.value.toList() }
    }

    val inboxActions = remember(snapshot, currentChannel, intents) { InboxRowActions(snapshot, intents::changeInbox, channelDeck = currentChannel != null) { undo = it } }
    val undoCard = undo?.takeIf { u -> snapshot.items.any { it.id == u.id && it.isDismissed } }

    fun markAll(of: Set<DeckActivity.Kind>) {
        val states = matching.filter { it.isUnread && it.kind in of }.mapNotNull { snapshot.viewState(it) }
        if (states.isNotEmpty()) intents.markRead(states)
    }

    val openRecord: (DeckActivity.Item) -> Unit = { row ->
        val w = screen.workspaceId
        services.open(when (row.kind) {
            DeckActivity.Kind.CHAT -> if (row.isThread) WorkRoute.Thread(w, row.channelId, row.recordId) else WorkRoute.Channel(w, row.channelId ?: row.recordId)
            DeckActivity.Kind.TASK -> WorkRoute.Task(w, row.recordId)
            DeckActivity.Kind.DOCUMENT -> WorkRoute.Doc(w, row.recordId)
            DeckActivity.Kind.FILE -> WorkRoute.File(w, row.recordId)
        })
    }

    val keyboardUp = androidx.compose.foundation.layout.WindowInsets.isImeVisible
    val openedIds = rememberSaveable(composing) { screen.connectionId to screen.workspaceId }
    val showChannelLabelOnRows = navigation.context.channelId == null
    val channelDisplayName = currentChannel?.let { navigation.label(it) }
    val searchPlaceholder = when {
        channelDisplayName != null -> "Search #$channelDisplayName"
        currentScope != null -> "Search ${currentScope.name}"
        else -> "Search updates"
    }
    val todayDate = remember(currentNow) { Instant.ofEpochMilli(currentNow).atZone(ZoneId.systemDefault()).toLocalDate() }

    val activitySection: LazyListScope.(wide: Boolean) -> Unit = { wide ->
        if (isWorkspaceDeck) {
            item("latest.header") {
                Row(
                    Modifier.fillMaxWidth().padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "Latest updates",
                                fontSize = 17.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = amb.foreground,
                                modifier = Modifier.semantics { heading() }.testTag("deck.latest.title"),
                            )
                            Text(
                                if (windowed) "last ${DeckActivity.WINDOW_DAYS} days" else "all activity",
                                fontSize = AmbType.caption,
                                color = amb.mutedForeground,
                            )
                        }
                    }
                    if (wide) {
                        DeckScopeSegments(filterScope, { filterScopeName = it.name })
                    }
                    DeckFilterDropdownButton(
                        kinds = kinds,
                        windowed = windowed,
                        typeCounts = typeCounts,
                        onToggleKind = { kind -> kinds = if (kind in kinds) kinds - kind else kinds + kind },
                        onSetWindowed = { windowed = it },
                        compact = !wide,
                    )
                    IconButton(
                        onClick = { searchOpen = !searchOpen; if (!searchOpen) search = "" },
                        modifier = Modifier.testTag("deck.search.toggle"),
                    ) {
                        Icon(Icons.Outlined.Search, "Search updates", tint = if (searchOpen || search.isNotEmpty()) amb.foreground else amb.mutedForeground, modifier = Modifier.size(18.dp))
                    }
                    DeckOptionsOverflow(
                        expanded = optionsMenu,
                        onExpand = { optionsMenu = true },
                        onDismiss = { optionsMenu = false },
                        channel = null,
                        channelLabel = null,
                        pins = pins,
                        onTogglePinChannel = null,
                        onChannelOptions = null,
                        onMarkAll = ::markAll,
                    )
                }
            }
            if (!wide) {
                item("latest.segments") {
                    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        DeckScopeSegments(filterScope, { filterScopeName = it.name })
                    }
                }
            }
            if (searchOpen || search.isNotEmpty()) {
                item("latest.search") {
                    UnifiedDeckSearchField(search, searchPlaceholder, { search = it }, Modifier.fillMaxWidth().padding(top = 6.dp))
                }
            }
        } else {
            item("channel.toolbar") {
                val options: @Composable () -> Unit = {
                    if (!selection.selecting) DeckOptionsOverflow(
                        expanded = optionsMenu,
                        onExpand = { optionsMenu = true },
                        onDismiss = { optionsMenu = false },
                        channel = currentChannel,
                        channelLabel = channelDisplayName,
                        pins = pins,
                        onTogglePinChannel = currentChannel?.let { ch ->
                            { on -> intents.setPinned(on, PinRecord.ResourceType.CHANNEL, ch.id) }
                        },
                        onChannelOptions = onChannelOptions,
                        onMarkAll = ::markAll,
                    )
                }
                val inline = !wide && LocalDensity.current.fontScale <= 1.3f
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (wide) 8.dp else 4.dp),
                ) {
                    UnifiedDeckSearchField(search, searchPlaceholder, { search = it }, Modifier.weight(1f), compact = inline)
                    if (inline) DeckScopeSegments(filterScope, { filterScopeName = it.name }, compact = true)
                    DeckFilterDropdownButton(
                        kinds = kinds,
                        windowed = windowed,
                        typeCounts = typeCounts,
                        onToggleKind = { kind -> kinds = if (kind in kinds) kinds - kind else kinds + kind },
                        onSetWindowed = { windowed = it },
                        compact = !wide,
                        onSelect = if (currentChannel == null || selection.selecting) null else ({
                            expandedRowId = null
                            undo = null
                            selection.selecting = true
                        }),
                    )
                    if (!selection.selecting && wide && newThread != null) {
                        Button(onClick = { composing = true }, modifier = Modifier.testTag("deck.newThread.button")) {
                            Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("New thread")
                        }
                    }
                    if (wide) options()
                }
                if (!inline && !wide) DeckScopeSegments(filterScope, { filterScopeName = it.name })
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (wide) DeckScopeSegments(filterScope, { filterScopeName = it.name })
                    Box(Modifier.weight(1f)) {
                        if (!wide) dayBuckets.firstOrNull()?.let { ActivityDayHeading(it.first) }
                    }
                    Text(
                        if (windowed) "Last ${DeckActivity.WINDOW_DAYS} days" else "All activity",
                        fontSize = AmbType.caption,
                        color = amb.mutedForeground,
                    )
                    if (!wide) options()
                }
            }
        }

        query.error?.let { err -> item("error") { DeckNote(err) } }

        if (windowed && undoCard != null) {
            item("undo") {
                Box(Modifier.padding(top = 8.dp)) {
                    InboxUndoNotice(undoCard, { inboxActions.undo(it) }) { undo = null }
                }
            }
        }

        if (pagedShown.isEmpty()) {
            item("empty") {
                val emptyText = when {
                    kinds.isEmpty() -> "All record types are hidden. Turn on a type in the filter menu to show activity."
                    !query.loaded -> "Loading activity…"
                    search.isNotBlank() && dismissedRows.isNotEmpty() -> "No other matches for “${search.trim()}”. Dismissed updates match too."
                    search.isNotBlank() -> "No matches for “${search.trim()}”."
                    filterScope == DeckActivity.FilterScope.UNREAD -> "Nothing unread here."
                    filterScope == DeckActivity.FilterScope.MINE -> "Nothing directly involving you here."
                    !windowed -> "No activity here yet."
                    dismissedRows.isNotEmpty() -> "All caught up. Updates you dismissed are under Dismissed."
                    channelDisplayName != null -> "Quiet in #$channelDisplayName over the last ${DeckActivity.WINDOW_DAYS} days."
                    else -> "Nothing new in the last ${DeckActivity.WINDOW_DAYS} days."
                }
                val offerAll = windowed && query.loaded && kinds.isNotEmpty() && search.isBlank() && filterScope == DeckActivity.FilterScope.ALL && dismissedRows.isEmpty()
                if (offerAll || (!isWorkspaceDeck && newThread != null && query.loaded && kinds.isNotEmpty())) {
                    DeckQuietState(
                        message = emptyText,
                        canShowAllActivity = offerAll,
                        onShowAllActivity = { windowed = false },
                        onNewThread = if (!isWorkspaceDeck && newThread != null) ({ composing = true }) else null,
                    )
                } else {
                    DeckNote(emptyText, Modifier.padding(top = 8.dp))
                }
            }
        } else {
            dayBuckets.forEach { (dayLabel, dayItems) ->
                if (wide || isWorkspaceDeck || dayLabel != dayBuckets.first().first) {
                    item(key = "day:$dayLabel") { ActivityDayHeading(dayLabel) }
                }
                items(dayItems, key = { it.id }) { row ->
                    val state = snapshot.viewState(row)
                    val actionable = windowed
                    UnifiedActivityRow(
                        item = row,
                        channelLabels = snapshot.channelLabels.ifEmpty { navigation.labels },
                        showChannelLabel = showChannelLabelOnRows,
                        removed = row.id in snapshot.removed,
                        pins = pins,
                        expanded = expandedRowId == row.id,
                        onToggleExpand = { expandedRowId = if (expandedRowId == row.id) null else row.id },
                        onSetPinned = { on, type, id -> intents.setPinned(on, type, id) },
                        onMarkDone = { intents.markDone(row.recordId) }.takeIf { row.kind == DeckActivity.Kind.TASK && row.taskState == "review" && row.isUnread },
                        onMarkRead = state?.takeIf { row.isUnread }?.let { vs -> { intents.markRead(listOf(vs)) } },
                        onDone = if (actionable) inboxActions.done(row) else null,
                        onMarkUnread = if (actionable) inboxActions.markUnread(row) else null,
                        convertConversation = if (row.kind == DeckActivity.Kind.CHAT && !row.isThread) ({ intents.openConversation(row.recordId) }) else null,
                        deleteConversation = if (row.kind == DeckActivity.Kind.CHAT && !row.isThread) ({ intents.deleteConversation(row.recordId, row.sourceRowVersion) }) else null,
                        checked = if (selection.selecting) row.id in selection.ids else null,
                        onCheck = if (selection.busy) null else ({ selection.toggle(row.id) }),
                        onOpen = { openRecord(row) },
                    )
                }
            }
        }

        if (windowed && dismissedRows.isNotEmpty()) {
            item("dismissed.header") {
                Box(Modifier.padding(top = 8.dp)) {
                    DismissedHeader(dismissedRows.size, showDismissed) { showDismissed = !showDismissed }
                }
            }
            if (showDismissed) {
                items(dismissedRows, key = { "dismissed:${it.id}" }) { row ->
                    val state = snapshot.viewState(row)
                    UnifiedActivityRow(
                        item = row,
                        channelLabels = snapshot.channelLabels.ifEmpty { navigation.labels },
                        showChannelLabel = showChannelLabelOnRows,
                        removed = row.id in snapshot.removed,
                        pins = pins,
                        expanded = expandedRowId == "dismissed:${row.id}",
                        onToggleExpand = { expandedRowId = if (expandedRowId == "dismissed:${row.id}") null else "dismissed:${row.id}" },
                        onSetPinned = { on, type, id -> intents.setPinned(on, type, id) },
                        onMarkDone = null,
                        onMarkRead = state?.takeIf { row.isUnread }?.let { vs -> { intents.markRead(listOf(vs)) } },
                        onDone = inboxActions.done(row),
                        onMarkUnread = inboxActions.markUnread(row),
                        checked = if (selection.selecting) row.id in selection.ids else null,
                        onCheck = if (selection.busy) null else ({ selection.toggle(row.id) }),
                        onOpen = { openRecord(row) },
                    )
                }
            }
        }

        if (!windowed && shown.size > revealed) {
            item("older") {
                TextButton(onClick = { revealed += DeckInbox.PAGE_SIZE }, modifier = Modifier.padding(top = 8.dp).testTag("deck.activity.older")) {
                    Text("Load older activity")
                }
            }
        }
    }

    val supportingColumnContent: @Composable (onDismissSheet: () -> Unit) -> Unit = { dismiss ->
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(24.dp)) {
            if (isWorkspaceDeck && goals != null) {
                DeckGoalsSection(goals, today = todayDate)
            }
            DeckPinnedSection(
                title = if (isWorkspaceDeck) "Pinned" else "Pinned here",
                items = locationPins,
                pins = pins,
                screen = screen,
                intents = intents,
                channelLabels = snapshot.channelLabels.ifEmpty { navigation.labels },
                allowReorder = isWorkspaceDeck,
                pinCurrentChannelAction = currentChannel?.let { ch ->
                    val isPinned = pins.isPinned(PinRecord.ResourceType.CHANNEL, ch.id)
                    isPinned to { intents.setPinned(!isPinned, PinRecord.ResourceType.CHANNEL, ch.id) }
                },
                onItemOpened = dismiss,
            )
            DeckInProgressSection(
                summary = snapshot.inProgress,
                onOpenTask = { taskId -> dismiss(); services.open(WorkRoute.Task(screen.workspaceId, taskId)) },
                onViewAllKanban = { dismiss(); intents.openTasksBoard() },
                now = currentNow,
            )
            if (isWorkspaceDeck && canvasEnabled) {
                DeckCanvasesSection(
                    canvases = canvasesQuery.value.canvases,
                    removed = canvasesQuery.value.removed,
                    onOpenCanvas = { canvasId -> dismiss(); services.open(WorkRoute.Canvas(screen.workspaceId, canvasId)) },
                    onCreateCanvas = intents::createCanvas,
                )
            }
        }
    }

    val bottomInset = if (newThread != null) DeckNewThreadButtonSize + 24.dp else 20.dp

    CompositionLocalProvider(LocalDeckTagPrefix provides "deck.inbox", LocalDeckBottomInset provides bottomInset) {
        Column(modifier.fillMaxSize()) {
            if (selection.selecting) {
                DeckSelectionBar(selection, selection.ids.count { it in visibleIds }) { action ->
                    selectionScope.launch {
                        selection.apply(visible) { batch -> intents.applySelection(action, batch, snapshot) }
                    }
                }
            }
            BoxWithConstraints(
                Modifier.weight(1f).fillMaxWidth().background(amb.background)
                    .testTag(if (isWorkspaceDeck) "deck.workspace" else "deck.channel"),
            ) {
                val wide = maxWidth >= 840.dp
                if (wide) {
                    Box(Modifier.fillMaxSize().testTag("deck.track"), contentAlignment = Alignment.TopCenter) {
                        Column(Modifier.widthIn(max = 1160.dp).fillMaxSize().padding(horizontal = 24.dp)) {
                            if (isWorkspaceDeck) {
                                Spacer(Modifier.height(16.dp))
                                WorkspaceGreeting(snapshot.viewerName, todayDate, inlineDate = true)
                                if (briefing != null) {
                                    Spacer(Modifier.height(12.dp))
                                    briefing()
                                }
                                Spacer(Modifier.height(16.dp))
                            } else {
                                Spacer(Modifier.height(14.dp))
                            }
                            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                                LazyColumn(
                                    Modifier.weight(0.68f).fillMaxHeight().testTag("deck.activity.list"),
                                    contentPadding = PaddingValues(bottom = 24.dp),
                                ) {
                                    activitySection(true)
                                }
                                LazyColumn(
                                    Modifier.weight(0.32f).fillMaxHeight().testTag("deck.supporting.column"),
                                    contentPadding = PaddingValues(bottom = 24.dp),
                                ) {
                                    item("supporting") { supportingColumnContent {} }
                                }
                            }
                        }
                    }
                } else {
                    Column(Modifier.fillMaxSize().imePadding().testTag("deck.track")) {
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            LazyColumn(
                                Modifier.fillMaxSize().testTag("deck.activity.list"),
                                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = bottomInset),
                            ) {
                                if (isWorkspaceDeck) {
                                    item("greeting") {
                                        WorkspaceGreeting(snapshot.viewerName, todayDate, inlineDate = false)
                                        Spacer(Modifier.height(12.dp))
                                    }
                                    if (briefing != null) {
                                        item("briefing") {
                                            briefing()
                                            Spacer(Modifier.height(12.dp))
                                        }
                                    }
                                    item("supporting.pills") {
                                        DeckSupportingPills(
                                            isWorkspaceDeck = true,
                                            goalsCount = goals?.focus?.size,
                                            pinnedCount = locationPins.size,
                                            inProgressCount = snapshot.inProgress.totalCount,
                                            canvasCount = if (canvasEnabled) canvasesQuery.value.canvases.size else null,
                                            onOpenSheet = { openSheet = it },
                                        )
                                        Spacer(Modifier.height(14.dp))
                                    }
                                }
                                activitySection(false)
                            }

                            if (!selection.selecting && newThread != null && !keyboardUp && !composing) {
                                DeckNewThreadButton(
                                    onClick = { composing = true },
                                    modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 14.dp),
                                )
                            }
                        }
                        if (!isWorkspaceDeck) {
                            DeckSupportingPills(
                                isWorkspaceDeck = false,
                                goalsCount = null,
                                pinnedCount = locationPins.size,
                                inProgressCount = snapshot.inProgress.totalCount,
                                canvasCount = null,
                                onOpenSheet = { openSheet = it },
                                modifier = Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                        }
                    }
                }

                if (composing && newThread != null) {
                    newThread(openedIds, screen) { composing = false }
                }
            }
        }
    }

    // Compact mobile bottom sheet for Goals, Pinned, In progress (Active), or Canvases.
    val sheet = openSheet
    if (sheet != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { openSheet = null },
            sheetState = sheetState,
            containerColor = amb.card,
            contentColor = amb.foreground,
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp)
                    .padding(bottom = 24.dp)
                    .testTag("deck.sheet.${sheet.name.lowercase()}"),
            ) {
                when (sheet) {
                    DeckSupportingSheet.GOALS -> goals?.let {
                        DeckGoalsSection(
                            it.copy(
                                onNewGoal = { openSheet = null; it.onNewGoal() },
                                onAllGoals = { openSheet = null; it.onAllGoals() },
                                onOpenGoal = { id -> openSheet = null; it.onOpenGoal(id) },
                            ),
                            today = todayDate,
                        )
                    }
                    DeckSupportingSheet.PINNED -> DeckPinnedSection(
                        title = if (isWorkspaceDeck) "Pinned" else "Pinned here",
                        items = locationPins,
                        pins = pins,
                        screen = screen,
                        intents = intents,
                        channelLabels = snapshot.channelLabels.ifEmpty { navigation.labels },
                        allowReorder = isWorkspaceDeck,
                        pinCurrentChannelAction = currentChannel?.let { ch ->
                            val isPinned = pins.isPinned(PinRecord.ResourceType.CHANNEL, ch.id)
                            isPinned to { intents.setPinned(!isPinned, PinRecord.ResourceType.CHANNEL, ch.id) }
                        },
                        onItemOpened = { openSheet = null },
                    )
                    DeckSupportingSheet.ACTIVE -> DeckInProgressSection(
                        summary = snapshot.inProgress,
                        onOpenTask = { taskId -> openSheet = null; services.open(WorkRoute.Task(screen.workspaceId, taskId)) },
                        onViewAllKanban = { openSheet = null; intents.openTasksBoard() },
                        now = currentNow,
                    )
                    DeckSupportingSheet.CANVASES -> DeckCanvasesSection(
                        canvases = canvasesQuery.value.canvases,
                        removed = canvasesQuery.value.removed,
                        onOpenCanvas = { canvasId -> openSheet = null; services.open(WorkRoute.Canvas(screen.workspaceId, canvasId)) },
                        onCreateCanvas = intents::createCanvas,
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkspaceGreeting(viewerName: String?, today: java.time.LocalDate, inlineDate: Boolean) {
    val amb = Amb.colors
    val hour = remember { LocalTime.now().hour }
    val salutation = when {
        hour < 12 -> "Good morning"
        hour < 18 -> "Good afternoon"
        else -> "Good evening"
    }
    val greetingText = viewerName?.takeIf { it.isNotBlank() }?.let { "$salutation, $it" } ?: salutation
    val dateText = remember(today) { today.format(greetingDateFormat) }

    if (inlineDate) {
        Row(
            Modifier.fillMaxWidth().testTag("deck.greeting"),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(greetingText, fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = amb.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(dateText, fontSize = AmbType.footnote, color = amb.mutedForeground, modifier = Modifier.padding(bottom = 3.dp))
        }
    } else {
        Column(Modifier.fillMaxWidth().testTag("deck.greeting"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(greetingText, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = amb.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(dateText, fontSize = AmbType.footnote, color = amb.mutedForeground)
        }
    }
}

@Composable
private fun DeckOptionsOverflow(
    expanded: Boolean,
    onExpand: () -> Unit,
    onDismiss: () -> Unit,
    channel: studio.otherstuff.ambulando.core.context.NavChannel?,
    channelLabel: String?,
    pins: PinsSnapshot,
    onTogglePinChannel: ((Boolean) -> Unit)?,
    onChannelOptions: (() -> Unit)?,
    onMarkAll: (Set<DeckActivity.Kind>) -> Unit,
) {
    Box {
        IconButton(onClick = onExpand, modifier = Modifier.testTag(deckTag("readMenu"))) {
            Icon(Icons.Outlined.MoreHoriz, "Deck options", modifier = Modifier.size(18.dp))
        }
        DropdownMenu(expanded, onDismiss) {
            if (channel != null && onTogglePinChannel != null) {
                val isPinned = pins.isPinned(PinRecord.ResourceType.CHANNEL, channel.id)
                DropdownMenuItem(
                    text = { Text(if (isPinned) "Unpin #${channelLabel ?: channel.name}" else "Pin #${channelLabel ?: channel.name}") },
                    onClick = { onDismiss(); onTogglePinChannel(!isPinned) },
                    modifier = Modifier.testTag(deckTag("pinChannel")),
                )
            }
            if (channel != null && onChannelOptions != null) {
                DropdownMenuItem(
                    text = { Text("Manage channel") },
                    onClick = { onDismiss(); onChannelOptions() },
                    modifier = Modifier.testTag(deckTag("channelOptions")),
                )
            }
            listOf(
                "Mark all tasks as read" to setOf(DeckActivity.Kind.TASK),
                "Mark all docs as read" to setOf(DeckActivity.Kind.DOCUMENT),
                "Mark all chats as read" to setOf(DeckActivity.Kind.CHAT),
                "Mark everything as read" to setOf(DeckActivity.Kind.CHAT, DeckActivity.Kind.TASK, DeckActivity.Kind.DOCUMENT),
            ).forEach { (label, of) ->
                DropdownMenuItem(text = { Text(label) }, onClick = { onDismiss(); onMarkAll(of) })
            }
        }
    }
}

/** The floating New thread button's side. */
internal val DeckNewThreadButtonSize = 56.dp

/** Room left under each list's last row so the floating button never sits on it for good. */
internal val LocalDeckBottomInset = androidx.compose.runtime.compositionLocalOf { 16.dp }

/** Deck's floating New thread button: a 56dp primary circle with a plus, lower right. */
@Composable
private fun DeckNewThreadButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val amb = Amb.colors
    Box(
        modifier.size(DeckNewThreadButtonSize).shadow(6.dp, CircleShape).background(amb.primaryButton, CircleShape).clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "New thread" }.testTag("deck.fab.new"),
        contentAlignment = Alignment.Center,
    ) { Icon(Icons.Filled.Add, null, tint = amb.primaryForeground, modifier = Modifier.size(28.dp)) }
}

/** A card's frame retained for legacy card-level tests. */
@Composable
internal fun DeckCardFrame(
    title: String,
    identifier: String,
    actions: @Composable () -> Unit = {},
    content: LazyListScope.() -> Unit,
) {
    val amb = Amb.colors
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.readingWidth().fillMaxSize().testTag("deck.card.$identifier")) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title, Modifier.weight(1f).semantics { heading() }.testTag("deck.card.title"),
                    fontSize = AmbType.body, fontWeight = FontWeight.SemiBold, color = amb.foreground,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(4.dp))
                actions()
            }
            LazyColumn(
                Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = LocalDeckBottomInset.current),
                verticalArrangement = Arrangement.spacedBy(8.dp), content = content,
            )
        }
    }
}

@Composable
internal fun DeckSelectionBar(selection: DeckSelection, count: Int, onAction: (DeckAction) -> Unit) {
    val amb = Amb.colors
    Column(Modifier.fillMaxWidth().background(amb.card).padding(horizontal = 12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(if (selection.busy) "Updating…" else "$count selected", Modifier.weight(1f), color = amb.foreground)
            androidx.compose.material3.TextButton(onClick = selection::cancel, enabled = !selection.busy) { Text("Cancel") }
        }
        selection.message?.let { Text(it, color = amb.foreground, fontSize = AmbType.caption) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            DeckAction.entries.forEach { action ->
                androidx.compose.material3.TextButton(
                    enabled = count > 0 && !selection.busy,
                    onClick = { onAction(action) },
                ) { Text(action.label, fontSize = AmbType.footnote) }
            }
        }
    }
    HorizontalDivider()
}
