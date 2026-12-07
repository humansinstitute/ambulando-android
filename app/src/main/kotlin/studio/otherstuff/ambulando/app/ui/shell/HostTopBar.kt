package studio.otherstuff.ambulando.app.ui.shell

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.app.ui.theme.IconButton

/** One secondary action offered from a host's top row menu. */
internal data class HostMenuAction(val label: String, val tag: String, val enabled: Boolean = true, val onClick: () -> Unit)

/**
 * The single top row of a full-screen host: back/close, the title, an optional short status, and one overflow menu holding every
 * secondary action. A host never shows a second row of buttons; notices and actions that used to sit under the title live in [actions].
 */
@Composable
internal fun HostTopBar(
    title: String,
    onBack: () -> Unit,
    backTag: String,
    menuTag: String,
    actions: List<HostMenuAction>,
    modifier: Modifier = Modifier,
    backEnabled: Boolean = true,
    status: String? = null,
    showMenu: Boolean = true,
    extraMenu: @Composable (dismiss: () -> Unit) -> Unit = {},
) {
    var menu by remember { mutableStateOf(false) }
    Row(modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(enabled = backEnabled, onClick = onBack, modifier = Modifier.testTag(backTag)) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Close") }
        Text(title, Modifier.weight(1f), fontSize = AmbType.body, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (status != null) Text(status, Modifier.padding(horizontal = 8.dp), fontSize = AmbType.caption, color = Amb.colors.mutedForeground, maxLines = 1)
        if (showMenu) Box {
            IconButton(onClick = { menu = true }, modifier = Modifier.testTag(menuTag)) { Icon(Icons.Outlined.MoreHoriz, "More options") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                extraMenu { menu = false }
                actions.forEach { action ->
                    DropdownMenuItem(text = { Text(action.label) }, enabled = action.enabled, modifier = Modifier.testTag(action.tag),
                        onClick = { menu = false; action.onClick() })
                }
            }
        }
    }
}
