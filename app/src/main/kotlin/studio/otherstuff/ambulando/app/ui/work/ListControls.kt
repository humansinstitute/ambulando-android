package studio.otherstuff.ambulando.app.ui.work

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType

/**
 * How a person left a list on this device: sort and group choices, remembered per workspace and list. These are
 * view settings only; nothing about them is sent to Tower or shared with another device.
 */
object ListPrefs {
    private const val FILE = "list-views"

    fun key(workspaceId: String, list: String, setting: String): String = "$workspaceId.$list.$setting"

    fun get(context: Context, key: String, default: String): String =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(key, null) ?: default

    fun put(context: Context, key: String, value: String) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(key, value).apply()
    }
}

internal val LocalPersistentListPreferences = androidx.compose.runtime.staticCompositionLocalOf { true }

/** A remembered string setting: reads once, writes through on change. */
@Composable
fun rememberListPref(key: String, default: String): MutableState<String> {
    if (!LocalPersistentListPreferences.current) return remember(key) { mutableStateOf(default) }
    val context = LocalContext.current.applicationContext
    val state = remember(key) { mutableStateOf(ListPrefs.get(context, key, default)) }
    return remember(key) {
        object : MutableState<String> {
            override var value: String
                get() = state.value
                set(v) { state.value = v; ListPrefs.put(context, key, v) }
            override fun component1() = value
            override fun component2(): (String) -> Unit = { value = it }
        }
    }
}

/** A small pick-one menu button for a list's Sort or Group choice: "Sort: Updated ⌄", 48dp tall, a tick on the current value. */
@Composable
fun ListMenuButton(title: String, options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit, tag: String, modifier: Modifier = Modifier) {
    val amb = Amb.colors
    var open by remember { mutableStateOf(false) }
    val current = options.firstOrNull { it.first == selected }?.second ?: ""
    Box(modifier) {
        Row(
            Modifier.heightIn(min = Amb.touchTarget).background(amb.muted, RoundedCornerShape(Amb.radiusControl))
                .clickable(role = Role.DropdownList) { open = true }
                .padding(horizontal = 12.dp).testTag(tag)
                .semantics { contentDescription = "$title: $current" },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("$title: $current", fontSize = AmbType.footnote, color = amb.secondaryForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Outlined.ExpandMore, null, Modifier.size(16.dp), tint = amb.secondaryForeground)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (wire, label) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    trailingIcon = { if (wire == selected) Icon(Icons.Outlined.Check, contentDescription = "Selected", Modifier.size(18.dp)) },
                    onClick = { open = false; onSelect(wire) },
                    modifier = Modifier.testTag("$tag.$wire"),
                )
            }
        }
    }
}
