package studio.otherstuff.ambulando.app.ui.work

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.ui.deck.UnifiedDeckSearchField
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.app.ui.theme.Button

/** Measure real labels before allocating search space. Keep the same field and menu
 * instances across resizes so focus, selection and open menus survive. */
@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun ChannelToolbar(
    query: String, onQuery: (String) -> Unit, placeholder: String, searchTag: String,
    horizontalInset: Dp = 16.dp,
    action: @Composable () -> Unit,
    controls: @Composable () -> Unit,
) {
    Layout(
        content = {
            UnifiedDeckSearchField(query, placeholder, onQuery, compact = true, tag = searchTag)
            Box { action() }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically) { controls() }
        },
        modifier = Modifier.fillMaxWidth().padding(horizontal = horizontalInset, vertical = 8.dp),
    ) { children, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val width = constraints.maxWidth
        val gap = 8.dp.roundToPx()
        val actionBox = children[1].measure(loose)
        val filters = children[2].measure(loose)
        val remaining = width - actionBox.width - if (actionBox.width > 0) gap else 0
        val stack = remaining < 128.dp.roundToPx()
        val inline = !stack && remaining - filters.width - gap >= 180.dp.roundToPx()
        val fieldWidth = when {
            stack -> width
            inline -> remaining - filters.width - gap
            else -> remaining
        }
        val field = children[0].measure(loose.copy(minWidth = fieldWidth, maxWidth = fieldWidth))
        val first = maxOf(field.height, if (stack) 0 else actionBox.height, if (inline) filters.height else 0)
        val next = first + if (stack) gap + actionBox.height else 0
        layout(width, if (inline) first else next + gap + filters.height) {
            field.placeRelative(0, (first - field.height) / 2)
            actionBox.placeRelative(width - actionBox.width, if (stack) first + gap else (first - actionBox.height) / 2)
            if (inline) filters.placeRelative(field.width + gap, (first - filters.height) / 2)
            else filters.placeRelative(0, next + gap)
        }
    }
}

@Composable
internal fun ChannelAction(label: String, tag: String, enabled: Boolean = true, icon: ImageVector = Icons.Filled.Add, onClick: () -> Unit) {
    Button(onClick, Modifier.testTag(tag), enabled) {
        Icon(icon, null, Modifier.size(16.dp))
        Spacer(Modifier.width(4.dp))
        Text(label)
    }
}

@Composable
internal fun <T> ChannelSegments(
    options: List<T>, current: T, label: (T) -> String, tag: (T) -> String,
    modifier: Modifier = Modifier, onSelect: (T) -> Unit,
) {
    val amb = Amb.colors
    val shape = RoundedCornerShape(Amb.radiusControl)
    Row(modifier.background(amb.muted, shape).border(0.8.dp, amb.border, shape).padding(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        options.forEach { option ->
            val active = current == option
            val title = label(option)
            Box(
                Modifier.sizeIn(minWidth = Amb.touchTarget, minHeight = Amb.touchTarget)
                    .background(if (active) amb.raised else Color.Transparent, RoundedCornerShape(4.dp))
                    .clickable(role = Role.Tab) { onSelect(option) }
                    .semantics { selected = active; contentDescription = "Filter $title" }
                    .testTag(tag(option)).padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(title, fontSize = AmbType.caption, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (active) amb.foreground else amb.secondaryForeground)
            }
        }
    }
}
