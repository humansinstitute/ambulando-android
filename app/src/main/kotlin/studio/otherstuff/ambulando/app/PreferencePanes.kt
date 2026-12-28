package studio.otherstuff.ambulando.app

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.ui.theme.Amb

internal enum class PreferencePage(val group: String, val title: String, val hint: String) {
    Profile("Personal", "Profile", "Name, picture and public Nostr profiles"),
    Appearance("Personal", "Appearance", "Theme · system, light or dark"),
    Notifications("Personal", "Notifications", "Push and inbox preferences"),
    Navigation("Personal", "Navigation", "Sections · Chat, Agents and Context"),
    Documents("Personal", "Documents", "Open in View or Edit"),
    Identity("Personal", "Identity", "Public key, lock or remove identity"),
    Manage("Workspace", "Manage Workspace", "Members, permissions and administration"),
    Chief("Personal", "Chief of Staff", "Choose or remove your agent for this workspace"),
    Attention("Workspace", "Unread and Mentions", "Badges for chats, tasks, documents and files"),
    Hosted("Workspace", "Hosted workspace", "Invitation and hosted account credit"),
    Credit("Personal", "Managed Tinfoil", "AI usage, billing and available credit"),
    Voice("System", "Ambulando Voice", "Garmin watch setup"),
    Connection("System", "Connection", "NStack status, retry, disconnect and diagnostics"),
    Background("System", "Background", "Refresh while locked"),
    Advanced("System", "Advanced", "Queue, FIPS, VPN and Nostr Browser"),
    About("System", "About", "Version, build and platform");

    val icon get() = when (this) {
        Profile -> Icons.Outlined.Person
        Appearance -> Icons.Outlined.Palette
        Notifications -> Icons.Outlined.Notifications
        Navigation -> Icons.Outlined.Menu
        Documents -> Icons.Outlined.Description
        Identity -> Icons.Outlined.Lock
        Manage -> Icons.Outlined.Group
        Chief -> Icons.Outlined.Person
        Attention -> Icons.Outlined.AlternateEmail
        Hosted -> Icons.Outlined.Email
        Credit -> Icons.Outlined.Payments
        Voice -> Icons.Outlined.Mic
        Connection -> Icons.Outlined.Cloud
        Background -> Icons.Outlined.Sync
        Advanced -> Icons.Outlined.Tune
        About -> Icons.Outlined.Info
    }

    fun matches(query: String): Boolean {
        val aliases = when (this) {
            Notifications -> "sound alerts"
            Connection -> "history export clear transport"
            Navigation -> "sidebar drawer"
            Advanced -> "see queue outbox uploads stuck failed"
            else -> ""
        }
        return query.trim().split(' ').all { "$group $title $hint $aliases".contains(it, ignoreCase = true) }
    }
}

@Composable internal fun PreferencePanes(
    selected: Boolean, back: () -> Unit, index: @Composable () -> Unit, detail: @Composable () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 660.dp
        BackHandler(enabled = selected && !wide, onBack = back)
        Row(Modifier.fillMaxSize()) {
            if (wide || !selected) Box(if (wide) Modifier.width(308.dp) else Modifier.fillMaxWidth()) { index() }
            if (wide) VerticalDivider(color = Amb.colors.border)
            if (selected) Column(Modifier.weight(1f)) {
                if (!wide) TextButton(onClick = back, modifier = Modifier.testTag("detail.back")) { Text("‹  Back") }
                detail()
            } else if (wide) Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = androidx.compose.ui.Alignment.Center) {
                Text("Select an item to see details", color = Amb.colors.mutedForeground)
            }
        }
    }
}
