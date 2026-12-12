package studio.otherstuff.ambulando.app.ui.shell

import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Handyman
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.ViewCarousel
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import studio.otherstuff.ambulando.app.ui.theme.Amb

/** The app's sections, in the web client's mobile order and labels. */
enum class AppSection(val title: String, val icon: ImageVector, val contextBound: Boolean, val lockable: Boolean) {
    /** Workspace Home (the strip's globe and the sidebar's Home): goals, the briefing and latest chats. Never a strip button of its own. */
    HOME("Home", Icons.Outlined.Public, contextBound = false, lockable = false),
    DECK("Deck", Icons.Outlined.ViewCarousel, contextBound = true, lockable = false),
    CHAT("Chat", Icons.Outlined.Forum, contextBound = true, lockable = true),
    TASKS("Tasks", Icons.Outlined.Checklist, contextBound = true, lockable = true),
    DOCS("Artefacts", Icons.Outlined.Description, contextBound = true, lockable = true),
    FILES("Files", Icons.Outlined.Folder, contextBound = true, lockable = true),
    AGENTS("Agents", Icons.Outlined.AutoAwesome, contextBound = true, lockable = false),
    CONTEXT("Context", Icons.Outlined.AccountTree, contextBound = true, lockable = false),
    TOOLBOX("Apps", Icons.Outlined.Handyman, contextBound = false, lockable = false);

    val key: String get() = name.lowercase()

    companion object {
        /** Chat, Agents and Context are optional (Settings › Sections). Only Context starts hidden. */
        fun visible(showAgents: Boolean, showContext: Boolean, showChat: Boolean = true): List<AppSection> =
            entries.filter { it != HOME && it != TOOLBOX && (it != CHAT || showChat) && (it != AGENTS || showAgents) && (it != CONTEXT || showContext) }

        fun fromKey(key: String?): AppSection? = entries.firstOrNull { it.key == key }

        /**
         * Where a workspace opens when nothing more specific was asked for: Home for the unfiltered workspace, Deck when a
         * scope or channel is chosen. Restored sections, deep links and notifications still open where they point.
         */
        fun landing(context: studio.otherstuff.ambulando.core.context.WorkContext): AppSection = if (context.isHome) HOME else DECK
    }
}

/** Whole-strip scrolling, including Home. Route identity resets position; live content never does. */
@Composable
fun SectionBar(
    sections: List<AppSection>, current: AppSection,
    onSelect: (AppSection) -> Unit, onReselect: (AppSection) -> Unit,
    homeSelected: Boolean = false, onHome: () -> Unit = {}, navigationIdentity: Any? = current,
) {
    val amb = Amb.colors
    // Deliberately not saveable: reload starts at the left, even when record navigation is restored.
    val scroll = key(navigationIdentity) { remember { ScrollState(0) } }
    Column(Modifier.fillMaxWidth().background(amb.card).navigationBarsPadding().testTag("section.bar")) {
        HorizontalDivider(thickness = 0.5.dp, color = amb.border)
        BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 2.dp)) {
            val buttonWidth = (maxWidth / 4.5f).coerceIn(72.dp, 96.dp)
            Row(Modifier.fillMaxWidth().horizontalScroll(scroll).testTag("section.scroll")) {
                SectionButton("Home", Icons.Outlined.Public, homeSelected, "section.home", buttonWidth, onHome)
                sections.forEach { section ->
                    val active = section == current
                    SectionButton(section.title, section.icon, active, "section.${section.key}", buttonWidth) {
                        if (active) onReselect(section) else onSelect(section)
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionButton(title: String, icon: ImageVector, active: Boolean, tag: String,
                          width: androidx.compose.ui.unit.Dp, onClick: () -> Unit) {
    val amb = Amb.colors
    Column(
        Modifier.width(width).heightIn(min = 56.dp)
            .clickable(role = Role.Tab, onClick = onClick)
            .semantics { selected = active; contentDescription = if (tag == "section.home") "Workspace Home" else title }
            .testTag(tag).padding(horizontal = 2.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = if (active) amb.foreground else amb.mutedForeground, modifier = Modifier.size(24.dp).testTag("$tag.icon"))
        Text(title, modifier = Modifier.testTag("$tag.label"), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            color = if (active) amb.foreground else amb.mutedForeground)
    }
}

/** Square-ish workspace badge with the workspace's initial (sol `.workspace-avatar`). */
@Composable
fun WorkspaceAvatar(label: String, size: androidx.compose.ui.unit.Dp = 26.dp) {
    val amb = Amb.colors
    Box(Modifier.size(size).background(amb.monogram, RoundedCornerShape(size * 0.25f)), contentAlignment = Alignment.Center) {
        Text(label.trim().firstOrNull()?.uppercase() ?: "A", color = amb.monogramForeground, fontWeight = FontWeight.SemiBold, fontSize = with(androidx.compose.ui.platform.LocalDensity.current) { (size * 0.5f).toSp() })
    }
}

/**
 * The context strip under the top bar: workspace badge (show everything), the current "Scope | #channel" opening the
 * sidebar, and the view lock that keeps Chat/Tasks/Docs/Files when another scope or channel is chosen.
 */
@Composable
fun ContextBar(
    workspaceLabel: String,
    scopeName: String?,
    channelLabel: String?,
    isHome: Boolean,
    lockable: Boolean,
    locked: Boolean,
    sectionTitle: String,
    onHome: () -> Unit,
    onOpenSidebar: () -> Unit,
    onToggleLock: () -> Unit,
    /** The saved colour of the workspace in front, blended faintly into this existing strip when several workspaces are enabled. */
    tint: Color? = null,
) {
    val amb = Amb.colors
    Column(Modifier.fillMaxWidth().background(tint?.let { WorkspaceTint.blend(amb.background, it) } ?: amb.background).testTag("context.strip")) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.clickable(onClick = onHome).semantics { contentDescription = "Show all in $workspaceLabel" }.testTag("context.home")) {
                WorkspaceAvatar(workspaceLabel)
            }
            Row(
                Modifier.weight(1f).clickable(onClick = onOpenSidebar).testTag("context.bar")
                    .semantics { contentDescription = describe(scopeName, channelLabel) },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(scopeName ?: "All scopes", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = amb.foreground,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Text("|", color = amb.border, style = MaterialTheme.typography.bodyMedium)
                Text(channelLabel?.let { "#$it" } ?: if (isHome) "Everything" else "All channels",
                    style = MaterialTheme.typography.bodyMedium, color = amb.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false))
                Icon(Icons.Outlined.KeyboardArrowDown, contentDescription = null, tint = amb.mutedForeground, modifier = Modifier.size(18.dp))
            }
            if (lockable) {
                Box(
                    Modifier.size(width = 32.dp, height = 28.dp).clickable(onClick = onToggleLock).testTag("context.lock")
                        .semantics { selected = locked; contentDescription = if (locked) "Unlock $sectionTitle view" else "Keep $sectionTitle when changing scope or channel" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(if (locked) Icons.Filled.Lock else Icons.Outlined.LockOpen, contentDescription = null,
                        tint = if (locked) amb.primary else amb.mutedForeground, modifier = Modifier.size(16.dp))
                }
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = amb.border.copy(alpha = 0.6f))
    }
}

private fun describe(scope: String?, channel: String?): String = when {
    scope == null -> "Current context: all scopes"
    channel != null -> "Current scope: $scope, channel: $channel"
    else -> "Current scope: $scope, all channels"
}

/** Initials avatar used when no picture is available (sol `getInitials`: first letter of each word, up to two). */
@Composable
fun InitialsAvatar(name: String, size: androidx.compose.ui.unit.Dp, container: androidx.compose.ui.graphics.Color? = null, content: androidx.compose.ui.graphics.Color? = null) {
    val amb = Amb.colors
    val initials = studio.otherstuff.ambulando.core.profiles.PersonInitials.of(name)
    Box(Modifier.size(size).background(container ?: amb.monogram, CircleShape), contentAlignment = Alignment.Center) {
        Text(initials, color = content ?: amb.monogramForeground, fontSize = with(androidx.compose.ui.platform.LocalDensity.current) { (size * 0.4f).toSp() }, fontWeight = FontWeight.SemiBold)
    }
}

