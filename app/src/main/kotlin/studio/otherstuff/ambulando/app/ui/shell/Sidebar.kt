package studio.otherstuff.ambulando.app.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Topic
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.UnfoldMore
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import studio.otherstuff.ambulando.app.ui.theme.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.core.context.NavChannel
import studio.otherstuff.ambulando.core.context.NavScope
import studio.otherstuff.ambulando.core.context.NavigationLoadState
import studio.otherstuff.ambulando.core.context.SidebarGroup
import studio.otherstuff.ambulando.core.context.SidebarNavigation
import studio.otherstuff.ambulando.core.context.WorkContext

/** Everything the sidebar draws, read from the store by the app model. */
@Immutable
data class SidebarState(
    val workspaceLabel: String,
    val selectedWorkspaceId: String?,
    val workspaces: List<Pair<String, String>>,
    val workspacesLoaded: Boolean,
    val groups: List<SidebarGroup>,
    val unread: Set<String>,
    val collapsed: Set<String>,
    val context: WorkContext,
    /** Channel id → display label (DM labels resolved, "Note to self"). */
    val labels: Map<String, String>,
    /** Scope ids where the member may create channels (sol `.sidebar-scope-add-channel`). */
    val canCreateChannelIn: Set<String>,
    val loadState: NavigationLoadState,
    /** The identity exists but cannot be opened right now (device locked), as opposed to locked by the user. */
    val identityUnavailable: Boolean,
    /** Every enabled workspace, in the saved order, when more than one is enabled (the column then stacks them). */
    val stacked: List<SidebarWorkspace> = emptyList(),
    /** Display label of the active workspace's assigned Chief of Staff agent, or null when unassigned. */
    val chiefOfStaffLabel: String? = null,
    val destination: String = "home",
    /** Full connection/account/workspace boundary, not just the server workspace UUID. */
    val boundaryId: String? = selectedWorkspaceId,
    val conversationActivity: Map<String, Long> = emptyMap(),
    val now: () -> Long = System::currentTimeMillis,
    val chiefOfStaffUnread: Boolean = false,
    val showAgentsShortcut: Boolean = false,
    val workspaceAvatarUrl: String? = null,
)

/** One enabled workspace in the stacked column; actions carry its [id] (the full-boundary id), never "the current workspace". */
@Immutable
data class SidebarWorkspace(
    val id: String,
    val label: String,
    /** Tower host, shown only where it tells two similarly named workspaces apart. */
    val towerLabel: String,
    val colour: studio.otherstuff.ambulando.core.workspaces.WorkspaceColour,
    val collapsed: Boolean,
    val active: Boolean,
    val accessRemoved: Boolean,
    val groups: List<SidebarGroup>,
    val scopeCollapsed: Set<String>,
    val unread: Set<String>,
    val labels: Map<String, String>,
    val loaded: Boolean,
)

interface SidebarActions {
    fun reminders() {}
    fun destination(workspaceId: String?, name: String) { when (name) { "home" -> chooseHome(); "reminders" -> reminders() } }
    /** Opens the viewer's own authorized DM with the workspace's assigned Chief of Staff. */
    fun openChiefOfStaffDm() {}
    /** Opens the native Chief of Staff searchable topic reference and status screen. */
    fun openChiefOfStaffTopics() {}
    fun openNoteToSelf() {}
    fun chooseHome()
    fun chooseScope(scopeId: String)
    fun chooseChannel(scopeId: String, channelId: String)
    fun toggleCollapsed(scopeId: String)
    fun newChannel(scope: NavScope)
    fun channelSettings(channel: NavChannel)
    fun manageScopes()
    fun selectWorkspace(workspaceId: String)
    fun retry()
    fun close()
    /** Opens the workspace chooser (enable, pause, colour, add a Tower). */
    fun chooseWorkspaces() {}
    /** Brings workspace [id] in front and optionally opens a scope or channel of it. */
    fun openIn(id: String, scopeId: String?, channelId: String?) {}
    fun toggleWorkspaceCollapsed(id: String) {}
    fun toggleScopeIn(id: String, scopeId: String) {}
    fun moveWorkspace(id: String, offset: Int) {}
    fun pauseWorkspace(id: String) {}
    /** Opens Manage Workspace for exactly this workspace (it is brought to the front first). */
    fun manageWorkspace(id: String) {}
}

/** Fixed current-workspace shortcuts and Solo, with only the scopes/DM directory scrolling. */
@Composable
fun SidebarContent(state: SidebarState, actions: SidebarActions, modifier: Modifier = Modifier) {
    val amb = Amb.colors
    val now by produceState(state.now(), state.boundaryId, state.conversationActivity) {
        while (true) {
            value = state.now()
            val next = state.conversationActivity.values.map { it + 72L * 60 * 60 * 1000 + 1 }
                .filter { it > value }.minOrNull()
            kotlinx.coroutines.delay(next?.minus(value)?.coerceIn(1L, 60_000L) ?: 60_000L)
        }
    }
    BoxWithConstraints(modifier.fillMaxHeight().widthIn(max = 340.dp).background(amb.card).testTag("sidebar")) {
        // A two-column shortcut grid leaves room for the directory on short screens and at large text sizes.
        val compact = maxHeight < 760.dp * LocalDensity.current.fontScale
        Column {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp).testTag("sidebar.fixed")) {
                WorkspaceDestinations(state, state.boundaryId, state.workspaceLabel, true, actions, compact)
                SidebarHeading("Solo")
                SoloRow(state.chiefOfStaffLabel ?: "Chief of Staff", "sidebar.chiefOfStaff.dm",
                    state.chiefOfStaffLabel?.let { "Open $it’s Deck" } ?: "Chief of Staff is not assigned",
                    Icons.Outlined.People, state.chiefOfStaffLabel != null, actions::openChiefOfStaffDm, compact, unread = state.chiefOfStaffUnread)
                SoloRow("Note to self", "sidebar.noteToSelf", "Open your private Note to self", Icons.Outlined.EditNote,
                    state.selectedWorkspaceId != null, actions::openNoteToSelf, compact)
                SoloRow("Topics", "sidebar.chiefOfStaff.topics", "Open Chief of Staff topics", Icons.Outlined.Topic,
                    state.selectedWorkspaceId != null, actions::openChiefOfStaffTopics, compact)
                HorizontalDivider(color = amb.border)
            }
            key(state.boundaryId) {
                var directoryOpen by remember { mutableStateOf(false) }
                val scopeGroups = state.groups.filter { !it.isDirectMessages }
                val dms = state.groups.flatMap { group -> group.channels.filter { group.isDirectMessages || SidebarNavigation.isDirectMessageChannel(it) } }.distinctBy { it.id }
                val dmIds = dms.map { it.id }.toSet()
                LazyColumn(Modifier.weight(1f).padding(horizontal = 12.dp).testTag("sidebar.scroll")) {
                    item { NavigationStatus(state.loadState, compact = true, identityUnavailable = state.identityUnavailable, onRetry = actions::retry) }
                    val unread = SidebarNavigation.unreadChannels(state.groups, state.unread)
                    if (unread.isNotEmpty()) item { SidebarHeading("Unread & Active") }
                    items(unread, key = { "unread:${it.id}" }) { channel ->
                        ChannelRow(channel, state.labels[channel.id] ?: channel.name, true, state.context.channelId == channel.id,
                            "sidebar.unread", { actions.chooseChannel(channel.scopeId, channel.id) })
                    }
                    item { SidebarHeading("Scopes") }
                    scopeDirectory(scopeGroups, state.collapsed, dmIds, state.labels, state.unread, state.context, actions::toggleCollapsed,
                        actions::chooseScope, actions::chooseChannel, state.canCreateChannelIn, actions::newChannel, actions::channelSettings)
                    item { HorizontalDivider(Modifier.padding(vertical = 8.dp)); SidebarHeading("DMs") }
                    val recent = SidebarNavigation.recentDirectMessages(state.groups, state.conversationActivity, now)
                    items(recent, key = { "recent:${it.id}" }) { channel ->
                        ChannelRow(channel, state.labels[channel.id] ?: channel.name, channel.id in state.unread, state.context.channelId == channel.id,
                            "sidebar.recent", { actions.chooseChannel(channel.scopeId, channel.id) })
                    }
                    item {
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { directoryOpen = !directoryOpen }
                            .semantics { contentDescription = "${if (directoryOpen) "Collapse" else "Expand"} all direct messages" }
                            .testTag("sidebar.dmDirectory"), verticalAlignment = Alignment.CenterVertically) {
                            Icon(if (directoryOpen) Icons.Outlined.KeyboardArrowDown else Icons.Outlined.KeyboardArrowRight, null, Modifier.padding(12.dp))
                            Text("All DMs", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    if (directoryOpen) {
                        if (dms.isEmpty()) item { Text("No direct messages visible", style = MaterialTheme.typography.labelSmall) }
                        items(dms, key = { "dm:${it.id}" }) { channel ->
                            ChannelRow(channel, state.labels[channel.id] ?: channel.name, channel.id in state.unread, state.context.channelId == channel.id,
                                "sidebar.dm", { actions.chooseChannel(channel.scopeId, channel.id) })
                        }
                    }
                    if (state.selectedWorkspaceId != null) item {
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { actions.manageScopes() }
                            .testTag("sidebar.manageScopes").padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.Tune, null, Modifier.padding(end = 8.dp)); Text("Manage workspace")
                        }
                    }
                }
            }
            WorkspaceFooter(state, actions, compact)
        }
    }
}

internal fun androidx.compose.foundation.lazy.LazyListScope.scopeDirectory(
    scopeGroups: List<SidebarGroup>, collapsedScopes: Set<String>, dmIds: Set<String>, labels: Map<String, String>,
    unread: Set<String>, context: WorkContext, toggleCollapsed: (String) -> Unit, chooseScope: (String) -> Unit,
    chooseChannel: (String, String) -> Unit, canCreateChannelIn: Set<String> = emptySet(),
    newChannel: ((NavScope) -> Unit)? = null, channelSettings: ((NavChannel) -> Unit)? = null,
) {
    for (group in scopeGroups) {
        val collapsed = group.id in collapsedScopes
        item(key = "scope:${group.id}") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(48.dp).clickable { toggleCollapsed(group.id) }
                    .semantics { contentDescription = "${if (collapsed) "Expand" else "Collapse"} ${group.scope.name} channels" }
                    .testTag("sidebar.collapse.${group.scope.name}"), contentAlignment = Alignment.Center) {
                    Icon(if (collapsed) Icons.Outlined.KeyboardArrowRight else Icons.Outlined.KeyboardArrowDown, null)
                }
                Text(group.scope.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).clickable { chooseScope(group.id) }
                        .semantics { contentDescription = "Open ${group.scope.name} home"; selected = context.scopeId == group.id && context.channelId == null }
                        .testTag("sidebar.scope.${group.scope.name}").padding(vertical = 12.dp))
                if (group.id in canCreateChannelIn) Box(Modifier.size(48.dp).clickable { newChannel?.invoke(group.scope) }
                    .semantics { contentDescription = "Create channel in ${group.scope.name}" }.testTag("sidebar.addChannel.${group.scope.name}"), contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.Add, null)
                }
            }
        }
        if (!collapsed) {
            if (group.channels.isEmpty()) item { Text("No channels visible", style = MaterialTheme.typography.labelSmall) }
            items(group.channels.filter { it.id !in dmIds }, key = { "channel:${it.id}" }) { channel ->
                val label = labels[channel.id] ?: channel.name
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { ChannelRow(channel, label, channel.id in unread, context.channelId == channel.id,
                        "sidebar.channel", { chooseChannel(channel.scopeId, channel.id) }) }
                    if (channelSettings != null) Box(Modifier.size(48.dp).clickable { channelSettings(channel) }
                        .semantics { contentDescription = "Channel settings for $label" }.testTag("sidebar.channelSettings.$label"), contentAlignment = Alignment.Center) { Icon(Icons.Outlined.MoreHoriz, null) }
                }
            }
        }
    }
}

@Composable
private fun SoloRow(label: String, tag: String, description: String, icon: androidx.compose.ui.graphics.vector.ImageVector, enabled: Boolean, action: () -> Unit, compact: Boolean = false, unread: Boolean = false) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = enabled, onClick = action)
        .semantics { contentDescription = description + if (unread) ", unread" else "" }.testTag(tag).padding(horizontal = 10.dp, vertical = if (compact) 0.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(icon, null, Modifier.size(20.dp), tint = Amb.colors.mutedForeground)
        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (unread) FontWeight.Bold else FontWeight.Normal, modifier = Modifier.weight(1f),
            color = if (enabled) Amb.colors.foreground else Amb.colors.mutedForeground)
        if (unread) Box(Modifier.size(7.dp).background(Amb.colors.primary, CircleShape).testTag("$tag.unread"))
    }
}

@Composable
private fun SidebarHeading(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.ExtraBold, color = Amb.colors.mutedForeground,
        modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 4.dp, bottom = 2.dp).semantics { heading() })
}

/** One channel in the sidebar (sol `.sidebar-scope-channel-row`): active rows are muted fill with bold primary text. */
@Composable
internal fun ChannelRow(
    channel: NavChannel, label: String, unread: Boolean, active: Boolean, tagPrefix: String, onClick: () -> Unit,
    /** Set on shared rows: the workspace this channel belongs to, kept in the label, description and a quiet suffix. */
    source: SidebarWorkspace? = null,
    dotColour: studio.otherstuff.ambulando.core.workspaces.WorkspaceColour? = null,
) {
    val amb = Amb.colors
    val dark = isSystemInDarkTheme()
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .background(if (active) amb.selectedFill else Color.Transparent, RoundedCornerShape(Amb.radiusControl))
            .clickable(onClick = onClick)
            .semantics { contentDescription = label + (source?.let { ", ${it.label}" + (if (it.towerLabel.isNotEmpty()) ", ${it.towerLabel}" else "") } ?: "") + if (unread) ", unread" else ""; selected = active }
            .testTag("$tagPrefix.$label")
            .padding(start = 28.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (SidebarNavigation.isDirectMessageChannel(channel)) Icon(Icons.Outlined.People, null, tint = if (active) amb.secondaryForeground else amb.mutedForeground, modifier = Modifier.size(14.dp))
        else Text("#", color = if (active) amb.secondaryForeground else amb.mutedForeground, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(14.dp))
        Text(
            label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
            fontWeight = when { active -> FontWeight.Bold; unread -> FontWeight.SemiBold; else -> FontWeight.Normal },
            color = when { active -> amb.selectedForeground; unread -> amb.foreground; else -> amb.mutedForeground },
            modifier = Modifier.weight(1f, fill = source == null),
        )
        if (source != null) Text(source.label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall, color = if (active) amb.secondaryForeground else amb.mutedForeground,
            modifier = Modifier.weight(1f, fill = false))
        val dot = (source?.colour ?: dotColour)?.let { WorkspaceTint.navigation(it, dark) } ?: amb.primary
        if (unread) Box(Modifier.size(7.dp).background(dot, CircleShape))
    }
}

/** Quick workspace focus, with the enable/add chooser kept as a secondary action. */
@Composable
private fun WorkspaceFooter(state: SidebarState, actions: SidebarActions, compact: Boolean = false) {
    WorkspaceFooter(state.workspaceLabel, state.boundaryId, state.stacked.size, compact, avatarUrl = state.workspaceAvatarUrl) { expanded, dismiss ->
        WorkspaceSwitchMenu(state, actions, expanded, dismiss)
    }
}

@Composable internal fun WorkspaceFooter(label: String, boundaryId: String?, count: Int, compact: Boolean, avatarUrl: String? = null,
    menu: @Composable (Boolean, () -> Unit) -> Unit) {
    val amb = Amb.colors
    var switching by remember(boundaryId) { mutableStateOf(false) }
    Column {
        HorizontalDivider(thickness = 0.5.dp, color = amb.border)
        Box(Modifier.padding(12.dp)) {
            Row(
                Modifier.fillMaxWidth().background(amb.muted, RoundedCornerShape(Amb.radiusControl)).clickable { switching = true }
                    .semantics { contentDescription = "Switch workspace, current ${label}" + if (count > 1) ", ${count} enabled" else "" }
                    .testTag("sidebar.workspace").padding(10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                WorkspaceAvatar(label, 32.dp, avatarUrl = avatarUrl)
                Column(Modifier.weight(1f)) {
                    if (!compact) Text(if (count > 1) "Workspace · ${count} enabled" else "Workspace", style = MaterialTheme.typography.labelSmall, color = amb.secondaryForeground)
                    Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = amb.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Icon(Icons.Outlined.UnfoldMore, null, tint = amb.secondaryForeground, modifier = Modifier.size(18.dp))
            }
            menu(switching) { switching = false }
        }
    }
}

/**
 * The sidebar's (and the Chat channel list's) account of scopes and channels when they are not simply listed: loading,
 * a failure with Retry, a locked identity, or a list that may be out of date. An empty list is never shown without one.
 */
@Composable
fun NavigationStatus(state: NavigationLoadState, compact: Boolean, identityUnavailable: Boolean, onRetry: () -> Unit) {
    val amb = Amb.colors
    when (state) {
        is NavigationLoadState.Ready -> state.refreshError?.let {
            StatusMessage(amb.warning, amb.warningBackground, "Couldn't refresh; showing scopes saved on this device. $it", "sidebar.state.stale", true, compact, onRetry)
        }
        NavigationLoadState.Loading, NavigationLoadState.FindingWorkspaces -> Row(
            Modifier.fillMaxWidth().padding(horizontal = if (compact) 10.dp else 0.dp, vertical = 6.dp),
            horizontalArrangement = if (compact) Arrangement.spacedBy(8.dp) else Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            Text(if (state == NavigationLoadState.Loading) "Loading scopes and channels…" else "Finding your workspaces…",
                style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground, modifier = Modifier.testTag("sidebar.state.loading"))
        }
        is NavigationLoadState.Failed -> StatusMessage(amb.destructive, amb.destructiveBackground, "Couldn't load scopes and channels. ${state.error}", "sidebar.state.error", true, compact, onRetry)
        is NavigationLoadState.WorkspacesFailed -> StatusMessage(amb.destructive, amb.destructiveBackground, "Couldn't load your workspaces. ${state.error}", "sidebar.state.error", true, compact, onRetry)
        NavigationLoadState.Locked -> StatusMessage(amb.mutedForeground, amb.muted,
            if (identityUnavailable) "Scopes and channels load once this device is unlocked." else "Unlock your identity to load scopes and channels.",
            "sidebar.state.locked", false, compact, onRetry)
        NavigationLoadState.Empty -> StatusMessage(amb.mutedForeground, amb.muted, "No scopes are shared with you in this workspace yet.", "sidebar.state.empty", true, compact, onRetry)
        NavigationLoadState.NoWorkspaces -> StatusMessage(amb.mutedForeground, amb.muted, "This identity isn't a member of any workspace on this Tower yet.", "sidebar.state.empty", true, compact, onRetry)
    }
}

@Composable
private fun StatusMessage(fg: Color, bg: Color, text: String, tag: String, retry: Boolean, compact: Boolean, onRetry: () -> Unit) {
    Column(
        Modifier.then(if (compact) Modifier.fillMaxWidth() else Modifier.widthIn(max = 360.dp)).padding(bottom = if (compact) 6.dp else 0.dp)
            .background(bg, RoundedCornerShape(Amb.radiusControl)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(text, style = MaterialTheme.typography.bodySmall, color = fg, modifier = Modifier.testTag(tag))
        if (retry) OutlinedButton(onClick = onRetry, modifier = Modifier.testTag("sidebar.retry")) {
            Icon(Icons.Outlined.Refresh, null, modifier = Modifier.size(14.dp)); Spacer(Modifier.width(4.dp)); Text("Retry", style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable private fun WorkspaceDestinations(state: SidebarState, id: String?, label: String, active: Boolean, actions: SidebarActions, compact: Boolean = false) {
    val names = buildList {
        addAll(listOf("home", "inbox", "goals", "reminders", "loops", "apps"))
        if (state.showAgentsShortcut) add("agents")
    }
    Column {
        for (chunk in names.chunked(if (compact) 2 else 1)) Row {
            for (name in chunk) {
                val chosen = active && state.destination == name
                val title = if (name == "loops") "Routines" else name.replaceFirstChar { it.uppercase() }
                Row(Modifier.weight(1f).heightIn(min = 48.dp)
                    .background(if (chosen) Amb.colors.selectedFill else Color.Transparent, RoundedCornerShape(Amb.radiusControl))
                    .clickable { actions.destination(id, name) }
                    .semantics { contentDescription = "$title in $label"; selected = chosen }
                    .testTag("sidebar.$name").padding(horizontal = if (compact) 4.dp else 10.dp, vertical = if (compact) 0.dp else 8.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!compact) Icon(when (name) { "home" -> Icons.Outlined.Home; "inbox" -> Icons.Outlined.Inbox; "goals" -> Icons.Outlined.Flag; "reminders" -> Icons.Outlined.Notifications; "apps" -> Icons.Outlined.Widgets; "agents" -> AppSection.AGENTS.icon; else -> Icons.Outlined.Refresh }, null, Modifier.size(20.dp))
                    Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = if (chosen) FontWeight.Bold else FontWeight.SemiBold,
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
