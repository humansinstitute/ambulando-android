package studio.otherstuff.ambulando.app.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Ambulando visual-foundations tokens: the UX lab's Phase 1 palette (final values, Linear dark), neutral surfaces with a
 * single violet accent. See `docs/visual-foundations.md` for the mapping and the contrast adjustments.
 */
@Immutable
data class AmbColors(
    /** Page surface: white in light mode, Linear's level-1 grey in dark. */
    val background: Color,
    /** Recessed grey for grouped forms and nested cards (the window chrome in dark mode). */
    val canvas: Color,
    val foreground: Color,
    val card: Color,
    val muted: Color,
    /** Supporting content you still read: previews, snippets. */
    val secondaryForeground: Color,
    /** Metadata you scan. */
    val mutedForeground: Color,
    /** Hints, placeholders, empty states. 4.5:1 or more on the page and card surfaces only. */
    val faint: Color,
    val border: Color,
    /** A firmer line for focused fields and popover edges. */
    val borderStrong: Color,
    /** The one accent: controls, focus, cursor, mentions and unread. Never headings. */
    val primary: Color,
    val primaryForeground: Color,
    /** Filled primary-button container; in dark a step deeper than [primary] so the white label reaches 4.5:1. */
    val primaryButton: Color,
    val accent: Color,
    val accentForeground: Color,
    /** Accent used as text or a small label: `primary` in light, the soft-accent ink in dark (`primary` is 4.4:1 on dark cards). */
    val primaryText: Color,
    val sidebar: Color,
    val raised: Color,
    /** Hover and pressed overlay: black 4% / white 5%, so it sits one quiet step above any surface. */
    val hoverFill: Color,
    val selectedFill: Color,
    /** Fallback avatars and property chips: neutral, so they do not read as buttons. */
    val monogram: Color,
    val monogramForeground: Color,
    val link: Color,
    val destructive: Color,
    val destructiveBackground: Color,
    val success: Color,
    val successBackground: Color,
    val warning: Color,
    val warningBackground: Color,
    val info: Color,
    val infoBackground: Color,
) {
    /** Selected rows are shaded, with ink text. */
    val selectedForeground get() = foreground

    /** Prominent Daily Briefing surface: elevated charcoal in dark mode, soft light neutral grey in light mode. */
    val briefingSurface: Color get() = if (background.luminance() < 0.5f) raised else canvas
}

private fun c(hex: Long) = Color(0xFF000000 or hex)

val AmbLight = AmbColors(
    background = c(0xFFFFFF), canvas = c(0xF7F7F8), foreground = c(0x1B1C1F), card = c(0xFFFFFF),
    muted = c(0xF0F0F2), secondaryForeground = c(0x45474D), mutedForeground = c(0x6B6E75), faint = c(0x72757C),
    border = c(0xEBEBEE), borderStrong = c(0xDCDCE1),
    primary = c(0x6E56CF), primaryForeground = c(0xFFFFFF), primaryButton = c(0x6E56CF),
    accent = c(0xF0EDFC), accentForeground = c(0x5A43B8), primaryText = c(0x6E56CF),
    sidebar = c(0xF7F7F8), raised = c(0xFFFFFF), hoverFill = Color(0x0A000000), selectedFill = c(0xE9E9ED),
    monogram = c(0xE4E4E8), monogramForeground = c(0x3A3B40), link = c(0x0B5CC7),
    destructive = c(0xB42318), destructiveBackground = c(0xFEECEB), success = c(0x25613E), successBackground = c(0xE6F2E9),
    warning = c(0x805400), warningBackground = c(0xFFF3D6), info = c(0x215C85), infoBackground = c(0xE8F1F9),
)

val AmbDark = AmbColors(
    background = c(0x0F1011), canvas = c(0x08090A), foreground = c(0xF7F8F8), card = c(0x141516),
    muted = c(0x191A1B), secondaryForeground = c(0xD0D6E0), mutedForeground = c(0x8A8F98), faint = c(0x7A7F88),
    border = c(0x23252A), borderStrong = c(0x34343A),
    primary = c(0x7C6AE6), primaryForeground = c(0xFFFFFF), primaryButton = c(0x6E5BDC),
    accent = c(0x24203A), accentForeground = c(0xC6BBFF), primaryText = c(0xC6BBFF),
    sidebar = c(0x08090A), raised = c(0x1C1C1F), hoverFill = Color(0x0DFFFFFF), selectedFill = c(0x232326),
    monogram = c(0x2A2B30), monogramForeground = c(0xD0D1D6), link = c(0x8CC4FF),
    destructive = c(0xFCA59D), destructiveBackground = c(0x411710), success = c(0xA4D1B5), successBackground = c(0x203D2C),
    warning = c(0xF3CF80), warningBackground = c(0x40331C), info = c(0xADD2F0), infoBackground = c(0x20384C),
)

object Amb {
    /** Around a document's white page: a faint neutral grey in both appearances. */
    val paperSurround = c(0xF4F4F6)
    /** Ink on the white document page in both appearances. */
    val paperInk = c(0x10162B)
    val brandOrange = c(0xBF4D0D)
    val brandNavy = c(0x10162B)

    val radiusPanel = 10.dp    // --radius-panel 0.625rem
    val radiusControl = 6.dp   // --radius-control 0.375rem
    /** Mobile hit target; the UX lab's 44pt, raised to Android's 48dp. */
    val touchTarget = 48.dp

    /** Spacing scale (dp). New and reworked views use these instead of literal paddings. */
    object Space {
        val xxs = 2.dp
        val xs = 4.dp
        val s = 8.dp
        val m = 12.dp
        val l = 16.dp
        val xl = 24.dp
        val xxl = 32.dp
    }

    val colors: AmbColors @Composable get() = LocalAmbColors.current
}

/** The iOS text styles the Swift views use (`.subheadline`, `.caption`, …) at their default size, in `sp` so the user's font scale applies. */
object AmbType {
    val body = 17.sp
    val subheadline = 15.sp
    val footnote = 13.sp
    val caption = 12.sp
    val caption2 = 11.sp
}

val LocalAmbColors = staticCompositionLocalOf { AmbLight }

enum class AppearancePreference { SYSTEM, LIGHT, DARK }

@Composable
fun AmbulandoTheme(appearance: AppearancePreference = AppearancePreference.SYSTEM, content: @Composable () -> Unit) {
    val dark = when (appearance) {
        AppearancePreference.SYSTEM -> isSystemInDarkTheme()
        AppearancePreference.LIGHT -> false
        AppearancePreference.DARK -> true
    }
    val amb = if (dark) AmbDark else AmbLight
    val scheme = if (dark) {
        darkColorScheme(
            primary = amb.primary, onPrimary = amb.primaryForeground, secondary = amb.primary, onSecondary = amb.primaryForeground,
            background = amb.background, onBackground = amb.foreground, surface = amb.card, onSurface = amb.foreground,
            surfaceVariant = amb.muted, onSurfaceVariant = amb.mutedForeground, outline = amb.borderStrong, outlineVariant = amb.border,
            error = amb.destructive, onError = amb.destructiveBackground, errorContainer = amb.destructiveBackground,
            secondaryContainer = amb.selectedFill, onSecondaryContainer = amb.foreground, primaryContainer = amb.accent,
            onPrimaryContainer = amb.accentForeground, surfaceContainer = amb.card, surfaceContainerHigh = amb.raised,
            surfaceContainerLow = amb.card, surfaceContainerLowest = amb.card, surfaceContainerHighest = amb.muted,
        )
    } else {
        lightColorScheme(
            primary = amb.primary, onPrimary = amb.primaryForeground, secondary = amb.primary, onSecondary = amb.primaryForeground,
            background = amb.background, onBackground = amb.foreground, surface = amb.card, onSurface = amb.foreground,
            surfaceVariant = amb.muted, onSurfaceVariant = amb.mutedForeground, outline = amb.borderStrong, outlineVariant = amb.border,
            error = amb.destructive, onError = amb.primaryForeground, errorContainer = amb.destructiveBackground,
            secondaryContainer = amb.selectedFill, onSecondaryContainer = amb.foreground, primaryContainer = amb.accent,
            onPrimaryContainer = amb.accentForeground, surfaceContainer = amb.card, surfaceContainerHigh = amb.raised,
            surfaceContainerLow = amb.card, surfaceContainerLowest = amb.card, surfaceContainerHighest = amb.muted,
        )
    }
    CompositionLocalProvider(LocalAmbColors provides amb) {
        MaterialTheme(colorScheme = scheme, typography = AmbTypography) {
            // No Surface sits at the root, so without this the default content colour stays black (unreadable on the dark page).
            CompositionLocalProvider(LocalContentColor provides amb.foreground, content = content)
        }
    }
}

/** Editorial heading (`--font-editorial`): Geist semibold; the lab's type system has one sans everywhere. */
val EditorialStyle @Composable get() = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold)
val CodeStyle @Composable get() = MaterialTheme.typography.bodySmall.copy(fontFamily = GeistMono, fontSize = 13.sp)

fun Modifier.ambCard(colors: AmbColors): Modifier = this
    .background(colors.card, RoundedCornerShape(Amb.radiusPanel))
    .border(BorderStroke(1.dp, colors.border), RoundedCornerShape(Amb.radiusPanel))
    .padding(16.dp)

enum class NoticeTone { INFO, WARNING, ERROR, SUCCESS }

/** Inline notice using the semantic status palettes. */
@Composable
fun Notice(tone: NoticeTone, text: String, modifier: Modifier = Modifier) {
    val amb = Amb.colors
    val (fg, bg, icon) = when (tone) {
        NoticeTone.INFO -> Triple(amb.info, amb.infoBackground, Icons.Outlined.Info)
        NoticeTone.WARNING -> Triple(amb.warning, amb.warningBackground, Icons.Outlined.WarningAmber)
        NoticeTone.ERROR -> Triple(amb.destructive, amb.destructiveBackground, Icons.Outlined.ErrorOutline)
        NoticeTone.SUCCESS -> Triple(amb.success, amb.successBackground, Icons.Outlined.CheckCircle)
    }
    Row(
        modifier.fillMaxWidth().background(bg, RoundedCornerShape(Amb.radiusControl)).padding(10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = fg)
        Text(text, color = fg, style = MaterialTheme.typography.bodySmall)
    }
}
