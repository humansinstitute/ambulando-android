package studio.otherstuff.ambulando.app.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.outlined.AlternateEmail
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import studio.otherstuff.ambulando.app.ui.theme.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.core.chat.Mention
import studio.otherstuff.ambulando.core.chat.MentionCodec
import studio.otherstuff.ambulando.core.chat.MentionType
import studio.otherstuff.ambulando.core.store.MentionCandidate

/** Composer text edits made by the app (not the keyboard). */
object ComposerInsert {
    /**
     * Inserts upload placeholders at the caret (replacing a selection), each on its own line, so the image or file lands
     * where the person is writing and its Markdown stays editable and movable. The caret goes after the insertion.
     */
    fun placeholders(value: TextFieldValue, tokens: List<String>): TextFieldValue {
        if (tokens.isEmpty()) return value
        val text = value.text
        val start = value.selection.min.coerceIn(0, text.length)
        val end = value.selection.max.coerceIn(0, text.length)
        val before = text.substring(0, start)
        val after = text.substring(end)
        val lead = if (before.isEmpty() || before.endsWith("\n")) "" else "\n"
        val trail = if (after.isEmpty() || after.startsWith("\n")) "" else "\n"
        val inserted = lead + tokens.joinToString("\n") + trail
        return TextFieldValue(before + inserted + after, TextRange(before.length + inserted.length))
    }

    /** Starts an `@` lookahead at the caret (a space first when it would otherwise join a word). */
    fun at(value: TextFieldValue): TextFieldValue {
        val text = value.text
        val start = value.selection.min.coerceIn(0, text.length)
        val end = value.selection.max.coerceIn(0, text.length)
        val before = text.substring(0, start)
        val insert = if (before.isEmpty() || before.last().isWhitespace() || before.last() == '(') "@" else " @"
        return TextFieldValue(before + insert + text.substring(end), TextRange(start + insert.length))
    }

    /** Completes the `@query` at the caret with a chosen mention. */
    fun mention(value: TextFieldValue, mention: Mention): TextFieldValue {
        val (text, caret) = MentionCodec.complete(value.text, value.selection.end, mention)
        return TextFieldValue(text, TextRange(caret))
    }
}

/** The short type badge of a lookahead row (the web popover's). */
fun MentionType.badge(): String = when (this) {
    MentionType.PERSON, MentionType.AGENT -> "@"
    MentionType.DOC -> "DOC"
    MentionType.FILE -> "FILE"
    MentionType.TASK -> "TASK"
    MentionType.CHAT -> "CHAT"
    MentionType.CHANNEL -> "CHAN"
    MentionType.SCOPE -> "SCOPE"
    MentionType.ROUTINE -> "ROUTINE"
}

/**
 * The selected mentions' visible `@Label` text drawn as pills in the composer. The text itself is unchanged (offsets map
 * one to one), so editing and the caret behave as in plain text; a pill whose text is edited simply stops being one.
 */
class MentionPills(private val mentions: List<Mention>, private val style: SpanStyle) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        if (mentions.isEmpty()) return TransformedText(text, OffsetMapping.Identity)
        val builder = AnnotatedString.Builder(text)
        for (mention in mentions.distinctBy { it.visible }) {
            MentionCodec.visibleRanges(mention, text.text).forEach { range -> builder.addStyle(style, range.first, range.last + 1) }
        }
        return TransformedText(builder.toAnnotatedString(), OffsetMapping.Identity)
    }

    override fun equals(other: Any?): Boolean = other is MentionPills && other.mentions == mentions && other.style == style
    override fun hashCode(): Int = mentions.hashCode() * 31 + style.hashCode()
}

/** The `@` lookahead list shown above the composer while a query is being typed. */
@Composable
fun MentionLookahead(candidates: List<MentionCandidate>, onPick: (Mention) -> Unit, modifier: Modifier = Modifier, status: String? = null) {
    val amb = Amb.colors
    Column(modifier.fillMaxWidth().background(amb.card).testTag("chat.mentions")) {
        HorizontalDivider(thickness = 0.5.dp, color = amb.border)
        status?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground, modifier = Modifier.padding(12.dp).testTag("chat.mentions.status")) }
        if (candidates.isEmpty() && status == null) {
            Text("No matches", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp).testTag("chat.mentions.empty"))
            return@Column
        }
        LazyColumn(Modifier.heightIn(max = 232.dp)) {
            items(candidates, key = { it.mention.type.raw + ":" + it.mention.id }) { candidate ->
                Row(
                    Modifier.fillMaxWidth().clickable { onPick(candidate.mention) }.padding(horizontal = 12.dp, vertical = 8.dp)
                        .testTag("chat.mention.${candidate.mention.type.raw}.${candidate.mention.id}"),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(Modifier.widthIn(min = 40.dp).background(amb.muted, RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 3.dp), contentAlignment = Alignment.Center) {
                        Text(candidate.badge ?: candidate.mention.type.badge(), fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = amb.primaryText, maxLines = 1)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(candidate.mention.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(candidate.sublabel, style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

/** Keep every control accessible while empty and short messages occupy one row. */
private val ComposerToolHeight = 48.dp

/** The field grows with its text, starting at a single accessible control height. */
val ComposerMinHeight = ComposerToolHeight

/** Explicit 48dp targets retain accessible controls in the compact row. */
@Composable
private fun ComposerTool(enabled: Boolean, label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, tag: String, onClick: () -> Unit) {
    val amb = Amb.colors
    Box(
        Modifier.size(48.dp, ComposerToolHeight).clickable(enabled = enabled, role = androidx.compose.ui.semantics.Role.Button, onClick = onClick)
            .semantics { contentDescription = label }.testTag(tag),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = if (enabled) amb.foreground else amb.mutedForeground, modifier = Modifier.size(22.dp)) }
}

/**
 * The composer's controls share one row at its left. Attach offers
 * the photo/file picker, microphone and pasting an attachment from the clipboard.
 */
@Composable
fun ComposerControls(enabled: Boolean, onPick: () -> Unit, onPaste: () -> Unit, onMention: () -> Unit, onRecord: () -> Unit, recordEnabled: Boolean) {
    var menu by remember { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(0.dp)) {
        Box {
            ComposerTool(enabled, "Attachments and voice", Icons.Outlined.Add, "chat.attach") { menu = true }
            DropdownMenu(expanded = menu && enabled, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Photo or file…") }, leadingIcon = { Icon(Icons.Outlined.Image, null) },
                    onClick = { menu = false; onPick() }, modifier = Modifier.heightIn(min = 48.dp).testTag("chat.attach.pick"))
                DropdownMenuItem(text = { Text("Record voice") }, leadingIcon = { Icon(Icons.Outlined.Mic, "Microphone") },
                    enabled = recordEnabled, onClick = { menu = false; onRecord() }, modifier = Modifier.heightIn(min = 48.dp).testTag("voice.record"))
                DropdownMenuItem(text = { Text("Paste attachment") }, leadingIcon = { Icon(Icons.Outlined.ContentPaste, null) },
                    onClick = { menu = false; onPaste() }, modifier = Modifier.heightIn(min = 48.dp).testTag("chat.attach.paste"))
            }
        }
        ComposerTool(enabled, "Mention", Icons.Outlined.AlternateEmail, "chat.mention", onMention)
    }
}

/** The round send button at the composer's right (iOS arrow-up circle): 30dp in primary, the border colour while there is nothing to send. */
@Composable
fun SendButton(enabled: Boolean, onSend: () -> Unit) {
    val amb = Amb.colors
    IconButton(onClick = onSend, enabled = enabled, modifier = Modifier.size(48.dp).testTag("chat.send")) {
        Box(Modifier.size(30.dp).background(if (enabled) amb.primaryButton else amb.border, CircleShape), contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.ArrowUpward, "Send", tint = if (enabled) amb.primaryForeground else amb.card, modifier = Modifier.size(18.dp))
        }
    }
}
