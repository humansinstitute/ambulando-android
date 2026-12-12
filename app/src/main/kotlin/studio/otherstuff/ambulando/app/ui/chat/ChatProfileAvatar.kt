package studio.otherstuff.ambulando.app.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import studio.otherstuff.ambulando.app.ui.nav.PersonAvatar
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.profiles.PersonDisplay
import studio.otherstuff.ambulando.core.profiles.ProfileRecord

/** Required chat interaction. State belongs to this exact sender and conversation, never a recycled row. */
@Suppress("DEPRECATION")
@Composable
fun ChatProfileAvatar(person: PersonDisplay, scope: String, profile: ProfileRecord? = null, size: Dp = 34.dp, openUrl: (String) -> Unit) {
    var showing by remember(scope, person.npub) { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val canonical = remember(person.npub) { NostrKeys.publicKeyHex(person.npub)?.let(NostrKeys::npub) }
    Box(Modifier.testTag("chat.avatar.${person.npub}").clickable(onClickLabel = "View ${person.name}'s profile") { showing = true }) {
        PersonAvatar(person, size)
    }
    if (showing) AlertDialog(
        modifier = Modifier.testTag("chat.profile.card"),
        onDismissRequest = { showing = false },
        title = { Text(person.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PersonAvatar(person, 56.dp)
                // A cached record may decorate only its own identity. No profile fetch happens on render or tap.
                profile?.takeIf { it.npub == canonical }?.let { cached ->
                    cached.displayName?.let { Text(it) }
                    cached.name?.let { Text("@$it") }
                    cached.nip05?.let { Text(it) }
                    cached.about?.let { Text(it) }
                }
                if (canonical != null) SelectionContainer { Text(canonical, Modifier.testTag("chat.profile.npub")) }
                else Text("Nostr identity unavailable")
            }
        },
        confirmButton = {
            TextButton(enabled = canonical != null, modifier = Modifier.testTag("chat.profile.copy"), onClick = {
                canonical?.let { clipboard.setText(AnnotatedString(it)) }
            }) { Text("Copy npub") }
        },
        dismissButton = {
            Row {
                TextButton(enabled = canonical != null, modifier = Modifier.testTag("chat.profile.open"), onClick = {
                    canonical?.let { openUrl("https://njump.me/$it") }
                }) { Text("Open Nostr profile") }
                TextButton(onClick = { showing = false }) { Text("Close") }
            }
        },
    )
}
