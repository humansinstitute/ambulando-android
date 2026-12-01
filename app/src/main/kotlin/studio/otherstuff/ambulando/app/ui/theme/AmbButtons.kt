package studio.otherstuff.ambulando.app.ui.theme

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/*
 * The UX lab's four-control set, on Material's behaviour (focus, ripple, semantics, the 48dp minimum interactive size):
 *   Button          primary: filled accent, white label. One per area, for the main action.
 *   OutlinedButton  secondary: quiet grey fill, ink label (red label for destructive actions, set by the caller's text colour).
 *   TextButton      ghost: no fill, ink label.
 *   IconButton      icon: muted glyph on no fill.
 * These share the Material names, so call sites keep their shape; import them from this package.
 */

private val ControlShape get() = RoundedCornerShape(Amb.radiusControl)
private val LabelPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
private const val DISABLED_ALPHA = 0.45f

@Composable
private fun labelStyle() = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium)

@Composable
fun Button(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = LabelPadding,
    content: @Composable RowScope.() -> Unit,
) {
    val amb = Amb.colors
    androidx.compose.material3.Button(
        onClick = onClick, enabled = enabled, modifier = modifier.heightIn(min = Amb.touchTarget), shape = ControlShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = amb.primaryButton, contentColor = amb.primaryForeground,
            disabledContainerColor = amb.primaryButton.copy(alpha = DISABLED_ALPHA), disabledContentColor = amb.primaryForeground.copy(alpha = 0.8f),
        ),
        contentPadding = contentPadding,
    ) { ProvideTextStyle(labelStyle()) { content() } }
}

/** Secondary: muted fill, ink label. */
@Composable
fun OutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
    contentPadding: PaddingValues = LabelPadding,
    content: @Composable RowScope.() -> Unit,
) {
    val amb = Amb.colors
    androidx.compose.material3.Button(
        onClick = onClick, enabled = enabled, modifier = modifier.heightIn(min = Amb.touchTarget), shape = ControlShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = amb.muted, contentColor = if (destructive) amb.destructive else amb.foreground,
            disabledContainerColor = amb.muted.copy(alpha = DISABLED_ALPHA), disabledContentColor = (if (destructive) amb.destructive else amb.foreground).copy(alpha = DISABLED_ALPHA),
        ),
        elevation = null, contentPadding = contentPadding,
    ) { ProvideTextStyle(labelStyle()) { content() } }
}

/** Ghost: no fill, ink label; `destructive` makes the label the destructive colour (delete, revoke, discard). */
@Composable
fun TextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
    contentPadding: PaddingValues = LabelPadding,
    content: @Composable RowScope.() -> Unit,
) {
    val amb = Amb.colors
    androidx.compose.material3.TextButton(
        onClick = onClick, enabled = enabled, modifier = modifier, shape = ControlShape,
        colors = ButtonDefaults.textButtonColors(contentColor = if (destructive) amb.destructive else amb.foreground, disabledContentColor = (if (destructive) amb.destructive else amb.foreground).copy(alpha = DISABLED_ALPHA)),
        contentPadding = contentPadding,
    ) { ProvideTextStyle(labelStyle()) { content() } }
}

/** Icon: muted glyph. Material keeps the 48dp interactive size, so callers must not shrink it with `Modifier.size`. */
@Composable
fun IconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val amb = Amb.colors
    androidx.compose.material3.IconButton(
        onClick = onClick, enabled = enabled, modifier = modifier,
        colors = IconButtonDefaults.iconButtonColors(contentColor = amb.mutedForeground, disabledContentColor = amb.mutedForeground.copy(alpha = DISABLED_ALPHA)),
        content = content,
    )
}

/** Full-width primary action (sign-in, continue, create). */
@Composable
fun PrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Button(onClick = onClick, enabled = enabled, modifier = modifier.fillMaxWidth()) { Text(text, fontWeight = FontWeight.SemiBold) }
}

/** Full-width secondary action beside a [PrimaryButton]. */
@Composable
fun SecondaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    OutlinedButton(onClick = onClick, enabled = enabled, modifier = modifier.fillMaxWidth()) { Text(text) }
}
