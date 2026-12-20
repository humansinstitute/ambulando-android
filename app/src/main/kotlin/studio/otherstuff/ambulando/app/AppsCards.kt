package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.ui.deck.LauncherLogo
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.core.surfaces.LauncherLogoSource

internal val LocalAppsManaging = staticCompositionLocalOf { false }

private val LocalAppCardWidth = staticCompositionLocalOf { 280.dp }

/** All launcher sources share one wrapping layout and minimum touch target. */
@Composable internal fun AppsGrid(content: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = ((maxWidth.value + 12) / 272).toInt().coerceAtLeast(1)
        val width = (maxWidth - 12.dp * (columns - 1)) / columns
        CompositionLocalProvider(LocalAppCardWidth provides width) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
        }
    }
}

@Composable internal fun AppsCard(
    title: String, description: String?, kind: String, tag: String, enabled: Boolean = true,
    logos: List<LauncherLogoSource> = emptyList(), icon: String? = null,
    onOpen: () -> Unit, actions: @Composable (() -> Unit)? = null,
) {
    Card(onClick = onOpen, enabled = enabled,
        modifier = Modifier.width(LocalAppCardWidth.current).heightIn(min = 164.dp).testTag(tag),
        shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = Amb.colors.card)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (icon.isNullOrBlank()) LauncherLogo(logos, title, 40.dp) else Text(icon, style = MaterialTheme.typography.headlineMedium)
            Text(title, color = Amb.colors.foreground, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            description?.takeIf { it.isNotBlank() }?.let { Text(it, color = Amb.colors.mutedForeground, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis) }
            if (kind.isNotEmpty()) Text(kind, color = Amb.colors.mutedForeground, style = MaterialTheme.typography.labelSmall)
            actions?.invoke()
        }
    }
}
