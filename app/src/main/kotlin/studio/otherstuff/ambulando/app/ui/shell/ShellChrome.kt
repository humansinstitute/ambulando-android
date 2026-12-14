package studio.otherstuff.ambulando.app.ui.shell

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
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

/** The app's view tabs, shared identically across Workspace and Channel locations. */
enum class AppSection(val title: String, val icon: ImageVector, val contextBound: Boolean, val lockable: Boolean) {
    /** Legacy key preserved for saved route migration; Home now resolves to the Workspace Deck ([DECK] at Home). */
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
        /** Chat, Agents and Context are optional (Settings › Navigation). Only Context starts hidden. */
        fun visible(showAgents: Boolean, showContext: Boolean, showChat: Boolean = true): List<AppSection> =
            entries.filter { it != HOME && it != TOOLBOX && (it != CHAT || showChat) && (it != AGENTS || showAgents) && (it != CONTEXT || showContext) }

        /** Restores saved section keys; legacy `"home"` resolves to [DECK] (Workspace Deck). */
        fun fromKey(key: String?): AppSection? = when (key) {
            "home" -> DECK
            else -> entries.firstOrNull { it.key == key }
        }

        /** Every workspace and every channel opens on its Deck by default. */
        fun landing(@Suppress("UNUSED_PARAMETER") context: studio.otherstuff.ambulando.core.context.WorkContext): AppSection = DECK
    }
}

/**
 * Horizontal underlined view tabs (Line 2 of the unified two-line header): Deck, Chat, Tasks, Docs, Files (plus
 * optional Agents/Context). Route identity resets horizontal scroll offset; live content updates do not.
 */
@Composable
fun SectionBar(
    sections: List<AppSection>,
    current: AppSection,
    onSelect: (AppSection) -> Unit,
    onReselect: (AppSection) -> Unit,
    @Suppress("UNUSED_PARAMETER") homeSelected: Boolean = false,
    @Suppress("UNUSED_PARAMETER") onHome: () -> Unit = {},
    navigationIdentity: Any? = current,
    lockable: Boolean = false,
    locked: Boolean = false,
    sectionTitle: String = current.title,
    onToggleLock: (() -> Unit)? = null,
    background: Color? = null,
) {
    val amb = Amb.colors
    // Deliberately not saveable: reload starts at the left, even when record navigation is restored.
    val scroll = key(navigationIdentity) { remember { ScrollState(0) } }
    val activeSection = if (current == AppSection.HOME) AppSection.DECK else current
    Column(Modifier.fillMaxWidth().background(background ?: amb.background).testTag("section.bar")) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).horizontalScroll(scroll).padding(horizontal = 12.dp).testTag("section.scroll"),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                sections.forEach { section ->
                    val active = section == activeSection
                    SectionTab(section.title, active, "section.${section.key}") {
                        if (active) onReselect(section) else onSelect(section)
                    }
                }
            }
            if (lockable && onToggleLock != null) {
                Box(
                    Modifier.size(Amb.touchTarget).clickable(onClick = onToggleLock).testTag("context.lock")
                        .semantics { selected = locked; contentDescription = if (locked) "Unlock $sectionTitle view" else "Keep $sectionTitle when changing scope or channel" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (locked) Icons.Filled.Lock else Icons.Outlined.LockOpen,
                        contentDescription = null,
                        tint = if (locked) amb.primary else amb.mutedForeground,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = amb.border)
    }
}

@Composable
private fun SectionTab(title: String, active: Boolean, tag: String, onClick: () -> Unit) {
    val amb = Amb.colors
    val underline = amb.foreground
    Box(
        Modifier.heightIn(min = Amb.touchTarget)
            .clickable(role = Role.Tab, onClick = onClick)
            .semantics { selected = active; contentDescription = title }
            .testTag(tag)
            .padding(horizontal = 10.dp)
            .drawBehind {
                if (active) {
                    val stroke = 2.dp.toPx()
                    drawLine(
                        color = underline,
                        start = Offset(0f, size.height - stroke / 2f),
                        end = Offset(size.width, size.height - stroke / 2f),
                        strokeWidth = stroke,
                    )
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            title,
            modifier = Modifier.testTag("$tag.label"),
            fontSize = 14.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            color = if (active) amb.foreground else amb.mutedForeground,
        )
    }
}

/** Square-ish workspace badge (sol `.workspace-avatar`): shows the real workspace avatar image (`https://` or `storage://`) when available, otherwise its initial monogram. */
@Composable
fun WorkspaceAvatar(
    label: String,
    size: androidx.compose.ui.unit.Dp = 26.dp,
    tint: Color? = null,
    avatarUrl: String? = null,
) {
    val amb = Amb.colors
    val avatars = studio.otherstuff.ambulando.app.ui.nav.LocalAvatars.current
    val storage = studio.otherstuff.ambulando.app.ui.deck.LocalStorageLogoLoader.current
    val source = remember(avatarUrl) {
        avatarUrl?.takeIf { it.isNotBlank() }?.let(studio.otherstuff.ambulando.core.surfaces.LauncherLogoSource::parse)
    }
    var image by remember(source, avatars) {
        mutableStateOf<ImageBitmap?>(
            (source as? studio.otherstuff.ambulando.core.surfaces.LauncherLogoSource.Web)?.let { avatars?.memoryImage(it.url.toString()) },
        )
    }
    LaunchedEffect(source, avatars, storage) {
        if (image != null || source == null) return@LaunchedEffect
        image = when (source) {
            is studio.otherstuff.ambulando.core.surfaces.LauncherLogoSource.Web -> avatars?.image(source.url.toString())
            is studio.otherstuff.ambulando.core.surfaces.LauncherLogoSource.Storage -> storage?.image(source.objectId)
        }
    }
    val shape = RoundedCornerShape(size * 0.25f)
    val container = tint?.let { WorkspaceTint.blend(amb.monogram, it) } ?: amb.monogram
    val loaded = image
    Box(Modifier.size(size).clip(shape).background(container, shape), contentAlignment = Alignment.Center) {
        if (loaded != null) {
            Image(
                bitmap = loaded,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(size).testTag("workspace.avatar.image"),
            )
        } else {
            Text(
                label.trim().firstOrNull()?.uppercase() ?: "A",
                color = amb.monogramForeground,
                fontWeight = FontWeight.SemiBold,
                fontSize = with(androidx.compose.ui.platform.LocalDensity.current) { (size * 0.5f).toSp() },
                modifier = Modifier.testTag("workspace.avatar.monogram"),
            )
        }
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

