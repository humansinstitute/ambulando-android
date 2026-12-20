package studio.otherstuff.ambulando.app.ui.shell

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CloudSync
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import studio.otherstuff.ambulando.app.BuildConfig
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.Icon
import studio.otherstuff.ambulando.app.ui.theme.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.ui.nav.PersonAvatar
import studio.otherstuff.ambulando.app.ui.nav.WorkRoute
import studio.otherstuff.ambulando.app.ui.nav.fullScreen
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.core.profiles.PersonDisplay

/** Only external entry lacks an originating section; legacy Home resolves to Deck. */
fun chatEntrySection(origin: AppSection?): AppSection = when (origin) {
    null -> AppSection.CHAT
    AppSection.HOME -> AppSection.DECK
    else -> origin
}

/**
 * Per-section navigation stacks, kept while the app runs so switching sections returns to the same screen.
 * Deck-opened chat routes stay above Deck; Chat-list entry keeps its independent conversation stack.
 */
@Stable
class SectionStacks {
    private val stacks = mutableStateMapOf<AppSection, SnapshotStateList<WorkRoute>>()

    fun of(section: AppSection): SnapshotStateList<WorkRoute> = stacks.getOrPut(section) { mutableStateListOf() }
    /** Told of every record the person navigates to (restoring saved stacks is not navigation and does not call it). */
    var onNavigate: (WorkRoute) -> Unit = {}
    private var generation = 0L
    fun invalidateLinks() { generation++ }
    fun beginLink(): Long = ++generation
    fun currentLink(ticket: Long) = generation == ticket

    fun openLink(section: AppSection, workspace: String, route: WorkRoute) {
        if (route.workspaceId != workspace) return
        val target = when (route) {
            is WorkRoute.Thread, is WorkRoute.Channel -> chatEntrySection(section)
            else -> section
        }
        if (of(target).lastOrNull() != route) push(target, route)
    }

    fun push(section: AppSection, route: WorkRoute) { invalidateLinks(); of(section).add(route); onNavigate(route) }
    fun pop(section: AppSection): Boolean { invalidateLinks(); return of(section).removeLastOrNull() != null }
    fun popToRoot(section: AppSection) { invalidateLinks(); of(section).clear() }

    /** A new sidebar choice starts the context-bound sections over (an open record would belong to the old context). */
    fun resetContextBound() { invalidateLinks(); AppSection.entries.filter { it.contextBound && it != AppSection.CHAT }.forEach { of(it).clear() } }
    fun clearAll() { invalidateLinks(); stacks.values.forEach { it.clear() } }

    /**
     * Every section's stack by section key, read for saving. It only reads (never creates a stack), so it is safe inside a
     * snapshot observer, and reading registers with Compose so changes can be observed.
     */
    fun snapshot(): Map<String, List<WorkRoute>> = AppSection.entries.associate { it.key to (stacks[it]?.toList() ?: emptyList()) }

    /** Puts saved stacks back; sections that already hold a screen (opened since launch) are left as they are. */
    fun restore(saved: Map<String, List<WorkRoute>>) {
        AppSection.entries.forEach { section -> if (of(section).isEmpty()) saved[section.key]?.let { of(section).addAll(it) } }
    }
}

/**
 * Leaves the record on top of the current section's stack (a full-screen record draws its own exit). Null where a
 * screen is not shown from a section stack.
 */
val LocalRouteExit = staticCompositionLocalOf<(() -> Unit)?> { null }

/** A mounted editor owns both its chrome and Back handling; scoped to its section host. */
@Stable
internal class EditorNavigationState {
    var owner by mutableStateOf<Any?>(null)
}
/** Whether this section is the one in front; hidden section roots stay composed, and their reads pause (see `rememberShownQuery`). */
internal val LocalEditorActive = staticCompositionLocalOf { true }
internal val LocalEditorNavigation = staticCompositionLocalOf<EditorNavigationState?> { null }

@Composable
internal fun OwnEditorNavigation() {
    val navigation = LocalEditorNavigation.current
    androidx.compose.runtime.DisposableEffect(navigation) {
        val owner = Any()
        navigation?.owner = owner
        onDispose { if (navigation?.owner === owner) navigation.owner = null }
    }
}

/** What the shell's chrome shows, read by the app model. */
data class ShellChromeState(
    val section: AppSection,
    val sections: List<AppSection>,
    val workspaceLabel: String,
    val scopeName: String?,
    val channelLabel: String?,
    val isHome: Boolean,
    val viewLocked: Boolean,
    val syncing: Boolean,
    val browserTabs: Int,
    val me: PersonDisplay?,
    val identityLocked: Boolean,
    val sample: Boolean,
    val sidebarOpen: Boolean,
    val syncError: String? = null,
    /** Unread notifications for the bell (null: none to show). */
    val notificationBadge: String? = null,
    /** Saved colour of the workspace in front; set only while several workspaces are enabled (a faint 12% header tint). */
    val workspaceTint: Color? = null,
    /** Stable workspace/boundary and context IDs, independent of live labels and records. */
    val navigationContext: Any? = null,
    val workspaceTools: (@Composable () -> Unit)? = null,
    /** Workspace avatar URL (`storage://<uuid>` or `https://...`), falling back to the initial monogram when absent or unavailable. */
    val workspaceAvatarUrl: String? = null,
)

interface ShellNavigation {
    fun select(section: AppSection)
    fun reselect(section: AppSection)
    fun openSidebar()
    fun closeSidebar()
    fun workspaceHome() = chooseHome()
    fun chooseHome()
    fun toggleViewLock()
    fun refresh() {}
}

interface ShellActions : ShellNavigation {
    fun search()
    fun notifications()
    fun showBrowser()
    fun settings()
    val manageCurrentWorkspace: (() -> Unit)? get() = null
    fun unlock()
}

/**
 * Main navigation laid out like the web app on a phone: every section has its own stack, the bottom section bar stays
 * on every screen and no section covers another. Sections are created when first opened and kept, so switching back
 * returns to the same screen, scroll position, board position and composer draft; only the active one is placed (drawn,
 * touchable and in the accessibility tree).
 */
@Composable
fun WorkspaceShell(
    chrome: ShellChromeState,
    actions: ShellNavigation,
    stacks: SectionStacks,
    sidebar: @Composable () -> Unit,
    sectionRoot: @Composable (AppSection) -> Unit,
    routeScreen: @Composable (AppSection, WorkRoute) -> Unit,
    overlay: @Composable () -> Unit = {},
    pinControl: @Composable (WorkRoute?) -> Unit = {},
) {
    val amb = Amb.colors
    val opened = remember { mutableStateListOf<AppSection>() }
    val editors = remember { AppSection.entries.associateWith { EditorNavigationState() } }
    val focusedEditor = editors.getValue(chrome.section).owner != null
    val keyboardOwners = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    if (chrome.section !in opened) opened.add(chrome.section)
    CompositionLocalProvider(LocalConversationKeyboardOwners provides keyboardOwners) {
    Box(Modifier.fillMaxSize().background(amb.background)) {
        // As on the iPad (`TabletNavigation`): a window this wide keeps the navigation beside the content; the menu button
        // then folds it away instead of opening the drawer. Resizing only moves the sidebar in or out of the Row, so the
        // section hosts, their stacks and any draft keep their state.
        // Read from the window's configuration, not measured: no subcomposition, so the section hosts compose in the ordinary pass.
        val tablet = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp >= TabletMinWidth
        var folded by rememberSaveable { mutableStateOf(false) }
        val sidebarShown = tablet && !folded && !focusedEditor
        val shellActions = remember(actions, tablet) {
            when {
                !tablet -> actions
                actions is ShellActions -> object : ShellActions by actions { override fun openSidebar() { folded = !folded } }
                else -> object : ShellNavigation by actions { override fun openSidebar() { folded = !folded } }
            }
        }
        LaunchedEffect(tablet, chrome.sidebarOpen) { if (tablet && chrome.sidebarOpen) { actions.closeSidebar(); folded = false } }
        Row(Modifier.fillMaxSize()) {
            if (sidebarShown) {
                TabletSidebar(sidebar)
                VerticalDivider(thickness = 1.dp, color = amb.border)
            }
            Column(Modifier.weight(1f).fillMaxHeight()) {
                val activeRoute = stacks.of(chrome.section).lastOrNull()
                val chatVisible = chrome.section == AppSection.CHAT || activeRoute is WorkRoute.Thread || activeRoute is WorkRoute.Channel ||
                    (chrome.section == AppSection.DECK && keyboardOwners.intValue > 0)
                val chatKeyboardOpen = chatVisible &&
                    androidx.compose.foundation.layout.WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current) > 0
                Layout(
                    content = {
                        opened.forEach { section ->
                            androidx.compose.runtime.key(section) {
                                val isActiveSection = section == chrome.section
                                Box(Modifier.fillMaxSize().then(if (!isActiveSection) Modifier.clearAndSetSemantics { } else Modifier)) {
                                    SectionStackView(
                                        section = section,
                                        chrome = chrome,
                                        actions = shellActions,
                                        stacks = stacks,
                                        sectionRoot = sectionRoot,
                                        routeScreen = routeScreen,
                                        pinControl = pinControl,
                                        editor = editors.getValue(section),
                                        chatKeyboardOpen = chatKeyboardOpen && isActiveSection,
                                        chatVisible = chatVisible && isActiveSection,
                                        tablet = tablet,
                                    )
                                }
                            }
                        }
                    },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                ) { measurables, constraints ->
                    val placeables = measurables.map { it.measure(constraints) }
                    layout(constraints.maxWidth, constraints.maxHeight) {
                        val index = opened.indexOf(chrome.section)
                        if (index >= 0) placeables[index].place(0, 0)
                    }
                }
            }
        }
        overlay()
        AnimatedVisibility(chrome.sidebarOpen && !tablet && !focusedEditor, enter = fadeIn(), exit = fadeOut()) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.32f)).clickable(onClick = actions::closeSidebar)
                .semantics { contentDescription = "Close navigation" }.testTag("sidebar.backdrop"))
        }
        AnimatedVisibility(chrome.sidebarOpen && !tablet && !focusedEditor, enter = slideInHorizontally { -it }, exit = slideOutHorizontally { -it }) {
            Box(Modifier.fillMaxHeight().statusBarsPadding()
                .pointerInput(Unit) { detectHorizontalDragGestures { _, drag -> if (drag < -24) actions.closeSidebar() } }) {
                sidebar()
            }
        }
        BackHandler(enabled = chrome.sidebarOpen && !tablet && !focusedEditor) { actions.closeSidebar() }
    }
    }
}

/** Counts overlays (Deck's New thread) that apply their own keyboard inset; the shell then hides its section bar with the keyboard up. */
private val LocalConversationKeyboardOwners = staticCompositionLocalOf<androidx.compose.runtime.MutableIntState?> { null }

/** Marks the calling composition as a conversation that owns the keyboard inset, for as long as it stays composed. */
@Composable
fun ConversationKeyboardOwner() {
    val owners = LocalConversationKeyboardOwners.current ?: return
    androidx.compose.runtime.DisposableEffect(owners) {
        owners.intValue++
        onDispose { owners.intValue-- }
    }
}

/** The window width from which the navigation stays beside the content (the iPad's rule). */
val TabletMinWidth = 760.dp

/**
 * The permanent location sidebar on a wide window: Home, shortcuts, Solo, scopes, channels, DMs and workspace switcher.
 * View tabs live in the unified two-line header beside it, so the sidebar owns location and the tabs own view.
 */
@Composable
private fun TabletSidebar(context: @Composable () -> Unit) {
    val amb = Amb.colors
    Column(Modifier.width(280.dp).fillMaxHeight().background(amb.sidebar).statusBarsPadding().navigationBarsPadding().testTag("tablet.sidebar")) {
        Box(Modifier.weight(1f).fillMaxWidth(), propagateMinConstraints = true) { context() }
    }
}

@Composable
private fun SectionStackView(
    section: AppSection,
    chrome: ShellChromeState,
    actions: ShellNavigation,
    stacks: SectionStacks,
    sectionRoot: @Composable (AppSection) -> Unit,
    routeScreen: @Composable (AppSection, WorkRoute) -> Unit,
    pinControl: @Composable (WorkRoute?) -> Unit,
    editor: EditorNavigationState,
    chatKeyboardOpen: Boolean,
    chatVisible: Boolean,
    tablet: Boolean,
) {
    val amb = Amb.colors
    val rootState = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    val stack = stacks.of(section)
    val top = stack.lastOrNull()
    // Depth distinguishes repeat visits. Record identity prevents same-depth replacements
    // from inheriting the old record's draft or scroll position.
    val keys = stack.mapIndexed { index, route -> "${section.key}:$index:$route" }
    val retained = remember { mutableSetOf<String>() }
    androidx.compose.runtime.SideEffect {
        (retained - keys.toSet()).forEach { rootState.removeState(it) }
        retained.clear()
        retained.addAll(keys)
    }
    val focusedEditor = editor.owner != null
    // Register before content so the active thread or editor can checkpoint first.
    BackHandler(enabled = !focusedEditor && top != null && chrome.section == section && !chrome.sidebarOpen) { stacks.pop(section) }
    val compactThread = top is WorkRoute.Thread && androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp < TabletMinWidth
    val headerBg = chrome.workspaceTint?.let { WorkspaceTint.blend(amb.background, it) } ?: amb.background
    val showHeader = !focusedEditor && !compactThread && top?.fullScreen != true
    val showTabs = showHeader && !chatKeyboardOpen && section == chrome.section
    Column(
        Modifier.fillMaxSize()
            .then(if (focusedEditor) Modifier else Modifier.statusBarsPadding())
            .then(if (!focusedEditor && top?.fullScreen != true && !chatVisible) Modifier.navigationBarsPadding() else Modifier),
    ) {
        if (showHeader) {
            TopBar(
                section = section,
                chrome = chrome,
                actions = actions,
                canGoBack = top != null,
                route = top,
                pinControl = pinControl,
                onBack = { stacks.pop(section) },
                background = headerBg,
                wide = tablet,
            )
        }
        if (showTabs) {
            SectionBar(
                sections = chrome.sections,
                current = chrome.section,
                onSelect = actions::select,
                onReselect = actions::reselect,
                navigationIdentity = listOf(chrome.navigationContext, chrome.section, stacks.of(chrome.section).toList()),
                lockable = top == null && section.lockable,
                locked = chrome.viewLocked && chrome.section == section,
                sectionTitle = section.title,
                onToggleLock = actions::toggleViewLock,
                background = headerBg,
            )
        } else if (showHeader) {
            HorizontalDivider(thickness = 0.5.dp, color = amb.border)
        }
        if (!focusedEditor) Banners(chrome, actions)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            CompositionLocalProvider(LocalEditorNavigation provides editor, LocalEditorActive provides (chrome.section == section)) {
                if (top == null) rootState.SaveableStateProvider(section.key) { sectionRoot(section) } else rootState.SaveableStateProvider(keys.last()) {
                    CompositionLocalProvider(LocalRouteExit provides { stacks.pop(section) }, LocalCompactChatActions provides if (compactThread) actions as? ShellActions else null) { routeScreen(section, top) }
                }
            }
        }
    }

}

@Composable
private fun TopBar(
    section: AppSection,
    chrome: ShellChromeState,
    actions: ShellNavigation,
    canGoBack: Boolean,
    route: WorkRoute?,
    pinControl: @Composable (WorkRoute?) -> Unit,
    onBack: () -> Unit,
    background: Color,
    wide: Boolean,
) {
    val amb = Amb.colors
    Column(Modifier.fillMaxWidth().background(background).testTag("context.strip")) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (canGoBack) IconButton(onClick = onBack, modifier = Modifier.testTag("nav.back")) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") }
            else IconButton(onClick = actions::openSidebar, modifier = Modifier.testTag("sidebar.open")) { Icon(Icons.Outlined.Menu, "Open navigation") }
            if (!canGoBack) {
                // Workspace avatar always returns home to the current Workspace Deck, from any channel or tab.
                Box(
                    Modifier.heightIn(min = Amb.touchTarget)
                        .clickable(onClick = actions::workspaceHome)
                        .semantics { contentDescription = "Workspace Home, ${chrome.workspaceLabel}" }
                        .testTag("context.home")
                        .padding(horizontal = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    WorkspaceAvatar(chrome.workspaceLabel, size = 24.dp, tint = chrome.workspaceTint, avatarUrl = chrome.workspaceAvatarUrl)
                }
            }
            LocationBreadcrumb(
                section = section,
                chrome = chrome,
                canGoBack = canGoBack,
                onOpenSidebar = actions::openSidebar,
                modifier = Modifier.weight(1f),
            )
            if (chrome.syncing) Icon(Icons.Outlined.CloudSync, contentDescription = "Syncing", tint = amb.mutedForeground,
                modifier = Modifier.padding(horizontal = 6.dp).size(18.dp).testTag("sync.indicator"))
            else if (wide && !canGoBack) IconButton(onClick = actions::refresh, modifier = Modifier.testTag("nav.refresh")) {
                Icon(Icons.Outlined.Refresh, "Refresh", modifier = Modifier.size(18.dp))
            }
            chrome.workspaceTools?.let { tools ->
                tools()
                return@Row
            }
            if (actions !is ShellActions) return@Row
            IconButton(onClick = actions::search, modifier = Modifier.testTag("search")) { Icon(Icons.Outlined.Search, "Search") }
            Box(contentAlignment = Alignment.TopEnd) {
                IconButton(onClick = actions::notifications, modifier = Modifier.semantics { contentDescription = chrome.notificationBadge?.let { "Notifications, $it unread" } ?: "Notifications" }.testTag("notifications.open")) {
                    Icon(Icons.Outlined.Notifications, null)
                }
                chrome.notificationBadge?.let { badge -> Text(badge, style = MaterialTheme.typography.labelSmall, color = amb.primaryForeground,
                    modifier = Modifier.padding(top = 6.dp, end = 4.dp).background(amb.primaryButton, CircleShape).padding(horizontal = 4.dp).testTag("notifications.badge")) }
            }
            pinControl(route)
            Box(contentAlignment = Alignment.TopEnd) {
                IconButton(onClick = actions::showBrowser, modifier = Modifier.semantics { contentDescription = if (chrome.browserTabs > 0) "Browser, ${chrome.browserTabs} tabs" else "Browser" }.testTag("browser.open")) {
                    Icon(Icons.Outlined.Public, null)
                }
                if (chrome.browserTabs > 0) Text("${chrome.browserTabs}", style = MaterialTheme.typography.labelSmall, color = amb.primaryForeground,
                    modifier = Modifier.padding(top = 6.dp, end = 6.dp).background(amb.primaryButton, CircleShape).padding(horizontal = 4.dp))
            }
            var expanded by remember(chrome.me, actions.manageCurrentWorkspace != null) { mutableStateOf(false) }
            Box(contentAlignment = Alignment.Center) {
                Box(Modifier.size(40.dp).clickable { expanded = true }.semantics { contentDescription = "Account menu" }.testTag("settings"), contentAlignment = Alignment.Center) {
                    val me = chrome.me
                    if (me != null) Box(Modifier.border(1.dp, amb.border, CircleShape)) { PersonAvatar(me, 28.dp) }
                    else InitialsAvatar("?", 28.dp)
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    DropdownMenuItem(text = { Text("App Settings") }, onClick = {
                        expanded = false
                        actions.settings()
                    })
                    val manage = actions.manageCurrentWorkspace
                    DropdownMenuItem(text = { Text("Manage Workspace") }, enabled = manage != null, onClick = {
                        expanded = false
                        manage?.invoke()
                    })
                    HorizontalDivider()
                    Text("Build: ${BuildConfig.VERSION_NAME}-${BuildConfig.VERSION_CODE}-Android",
                        Modifier.padding(horizontal = 16.dp, vertical = 12.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun LocationBreadcrumb(
    section: AppSection,
    chrome: ShellChromeState,
    canGoBack: Boolean,
    onOpenSidebar: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val amb = Amb.colors
    if (canGoBack) {
        Text(
            chrome.channelLabel?.let { "# $it" } ?: section.title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = amb.foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier.padding(horizontal = 4.dp),
        )
        return
    }
    val description = when {
        section == AppSection.TOOLBOX -> "Apps in ${chrome.workspaceLabel}"
        chrome.isHome -> "Home, ${chrome.workspaceLabel}"
        chrome.channelLabel != null -> "${chrome.scopeName ?: chrome.workspaceLabel}, channel ${chrome.channelLabel}"
        chrome.scopeName != null -> "${chrome.workspaceLabel}, scope ${chrome.scopeName}"
        else -> chrome.workspaceLabel
    }
    Row(
        modifier.heightIn(min = Amb.touchTarget)
            .clickable(onClick = onOpenSidebar)
            .semantics { contentDescription = description }
            .testTag("context.bar")
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        when {
            section == AppSection.TOOLBOX -> {
                Text("Apps", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = amb.foreground, maxLines = 1)
                Text("›", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
                Text(chrome.workspaceLabel, style = MaterialTheme.typography.bodyMedium, color = amb.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            }
            chrome.isHome -> {
                Text("Home", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = amb.foreground, maxLines = 1)
                Text("›", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
                Text(chrome.workspaceLabel, style = MaterialTheme.typography.bodyMedium, color = amb.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            }
            chrome.channelLabel != null -> {
                val parent = chrome.scopeName ?: chrome.workspaceLabel
                Text(parent, style = MaterialTheme.typography.bodyMedium, color = amb.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Text("›", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
                Text("# ${chrome.channelLabel}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = amb.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1.4f, fill = false))
            }
            chrome.scopeName != null -> {
                Text(chrome.workspaceLabel, style = MaterialTheme.typography.bodyMedium, color = amb.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Text("›", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
                Text(chrome.scopeName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = amb.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1.4f, fill = false))
            }
            else -> {
                Text(chrome.workspaceLabel, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = amb.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun Banners(chrome: ShellChromeState, actions: ShellNavigation) {
    val amb = Amb.colors
    chrome.syncError?.let { Text(it, Modifier.fillMaxWidth().background(amb.warningBackground).padding(8.dp).testTag("sync.error"), style = MaterialTheme.typography.labelSmall, color = amb.warning) }
    if (chrome.sample) Row(
        Modifier.fillMaxWidth().background(amb.infoBackground).padding(horizontal = 12.dp, vertical = 4.dp).testTag("fixture.banner"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(Icons.Outlined.Science, null, tint = amb.info, modifier = Modifier.size(14.dp))
        Text("Sample data on this device — nothing is sent to a Tower", style = MaterialTheme.typography.labelSmall, color = amb.info)
    }
    if (chrome.identityLocked && actions is ShellActions) Row(
        Modifier.fillMaxWidth().background(amb.warningBackground).clickable(onClick = actions::unlock).padding(horizontal = 12.dp, vertical = 6.dp).testTag("identity.banner"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(Icons.Outlined.Lock, null, tint = amb.warning, modifier = Modifier.size(14.dp))
        Text("Locked: showing saved data. Tap to unlock and sync.", style = MaterialTheme.typography.labelSmall, color = amb.warning)
    }
    HorizontalDivider(thickness = 0.dp, color = Color.Transparent)
}

/** Shell actions retained in the single mobile conversation menu. */
val LocalCompactChatActions = staticCompositionLocalOf<ShellActions?> { null }

@Composable
fun CompactChatMenuItems(actions: ShellActions, dismiss: () -> Unit) {
    listOf("Search" to actions::search, "Notifications" to actions::notifications,
        "Browser" to actions::showBrowser, "Settings" to actions::settings,
        "Open navigation" to actions::openSidebar).forEach { (label, action) ->
        androidx.compose.material3.DropdownMenuItem(text = { Text(label) }, onClick = { dismiss(); action() })
    }
}
