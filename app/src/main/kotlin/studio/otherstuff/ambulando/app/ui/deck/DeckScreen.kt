package studio.otherstuff.ambulando.app.ui.deck

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.app.ui.nav.ScreenScope
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.app.ui.chat.readingWidth
import studio.otherstuff.ambulando.core.store.LocalStore

/**
 * Deck's cards in the web's order (sol `DECK_MOBILE_CARDS`). Pinned items is present only while the member has pins, Canvas
 * only while the workspace's `canvas` feature flag is on; Inbox is the default.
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

/**
 * Deck on a phone (iOS `DeckView`): full-width cards you swipe between, with dots below. The chosen card and each
 * card's scroll position are kept (every card stays composed); records open on top of Deck, so Back returns to the same
 * card. A card out of sight pauses its store query. Deck reads the sidebar's Scope | Channel context.
 *
 * @param active Deck is the current section (out of sight, every card pauses).
 * @param inboxRequests Incremented by the app model when a sidebar choice should show the Inbox card.
 */
@OptIn(ExperimentalLayoutApi::class)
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
    /** The workspace's `canvas` feature flag; the Canvas card exists only while it is on. */
    canvasEnabled: Boolean = false,
    /** Opens the active Inbox channel's existing management page when available. */
    onChannelOptions: (() -> Unit)? = null,
    /** Draws the New thread composer over Deck (null: the host cannot start threads, so no button is shown). */
    newThread: (@Composable (opened: Pair<String, String>, current: ScreenScope, onClose: () -> Unit) -> Unit)? = null,
) {
    var composing by rememberSaveable { mutableStateOf(false) }
    val keyboardUp = androidx.compose.foundation.layout.WindowInsets.isImeVisible
    val cards = DeckCard.visible(pins.visibleItems.isNotEmpty(), canvasEnabled)
    var stored by rememberSaveable { mutableStateOf(DeckCard.INBOX.key) }
    val initial = cards.indexOf(DeckCard.fromKey(stored) ?: DeckCard.INBOX).takeIf { it >= 0 } ?: cards.indexOf(DeckCard.INBOX)
    val pager = rememberPagerState(initialPage = initial) { cards.size }
    val scope = rememberCoroutineScope()
    val currentCards by androidx.compose.runtime.rememberUpdatedState(cards)

    // The settled page names the chosen card.
    LaunchedEffect(pager) {
        snapshotFlow { pager.settledPage }.collect { page -> currentCards.getOrNull(page)?.let { stored = it.key } }
    }
    // Pins appearing, the last pin going or the Canvas flag changing: keep the chosen card, or show Inbox in place of a card that went away.
    LaunchedEffect(cards) {
        val target = cards.indexOf(DeckCard.fromKey(stored)).takeIf { it >= 0 } ?: cards.indexOf(DeckCard.INBOX)
        if (pager.currentPage != target) pager.scrollToPage(target)
        cards.getOrNull(target)?.let { stored = it.key }
    }
    // A sidebar choice shows the Inbox card.
    LaunchedEffect(inboxRequests) {
        if (inboxRequests > 0) {
            stored = DeckCard.INBOX.key
            pager.animateScrollToPage(cards.indexOf(DeckCard.INBOX))
        }
    }
    val shown = cards.getOrNull(pager.currentPage)
    val openedIds = rememberSaveable(composing) { screen.connectionId to screen.workspaceId }
    Box(modifier.fillMaxSize().background(Amb.colors.background)) {
    Column(Modifier.fillMaxSize()) {
        // Above the dots, so it never covers them or the section bar; hidden while the keyboard is up (iOS `DeckNewThreadButton`).
        Box(Modifier.weight(1f).fillMaxWidth()) {
            CompositionLocalProvider(LocalDeckBottomInset provides if (newThread != null) DeckNewThreadButtonSize + 24.dp else 16.dp) {
                HorizontalPager(
                    state = pager, beyondViewportPageCount = DeckCard.entries.size,
                    key = { cards[it].key }, modifier = Modifier.fillMaxSize().testTag("deck.track"),
                ) { page ->
                    val card = cards[page]
                    val visible = active && shown == card
                    when (card) {
                        DeckCard.HELLO -> DeckHelloCard(store, screen, navigation, intents, status, visible)
                        DeckCard.INBOX -> DeckInboxCard(store, screen, navigation, pins, intents, status, visible, onNewThread = newThread?.let { { composing = true } }, onChannelOptions = onChannelOptions)
                        DeckCard.ACTIVITY -> CompositionLocalProvider(LocalDeckTagPrefix provides "deck.activity") { DeckInboxCard(store, screen, navigation, pins, intents, status, visible, history = true) }
                        DeckCard.PINNED -> DeckPinnedCard(screen, pins, intents, navigation.labels)
                        DeckCard.CANVAS -> DeckCanvasCard(store, screen, intents, status, visible)
                        DeckCard.FEED -> DeckFeedCard()
                        DeckCard.RECENT -> DeckRecentCard(store, screen, navigation, intents, visible)
                    }
                }
            }
            if (newThread != null && !keyboardUp && !composing) DeckNewThreadButton({ composing = true }, Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 12.dp))
        }
        DeckPagination(cards, shown) { card -> scope.launch { pager.animateScrollToPage(cards.indexOf(card)) } }
    }
    if (composing && newThread != null) newThread(openedIds, screen) { composing = false }
    }
}

/** The floating New thread button's side. */
internal val DeckNewThreadButtonSize = 56.dp

/** Room left under each card's last row so the floating button never sits on it for good. */
internal val LocalDeckBottomInset = androidx.compose.runtime.compositionLocalOf { 16.dp }

/** Deck's floating New thread button (iOS `DeckNewThreadButton`): a 56dp primary circle with a plus, lower right. */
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

/** The dots under Deck (sol `.deck-mobile-pagination`). Each is a button labelled with its card. */
@Composable
private fun DeckPagination(cards: List<DeckCard>, selection: DeckCard?, onSelect: (DeckCard) -> Unit) {
    val amb = Amb.colors
    Row(
        Modifier.fillMaxWidth().background(amb.background).padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
    ) {
        cards.forEach { card ->
            val on = selection == card
            Box(
                Modifier.size(48.dp)
                    .clickable(role = Role.Button) { onSelect(card) }
                    .semantics { contentDescription = "Show ${card.title}"; selected = on }
                    .testTag("deck.page.${card.key}"),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(8.dp).background(if (on) amb.primary else amb.muted, CircleShape))
            }
        }
    }
}

/** A card's frame (iOS `DeckCardFrame`): heading row with its actions, and the card's own vertical scroll. */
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
