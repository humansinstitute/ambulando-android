package studio.otherstuff.ambulando.app

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.otherstuff.ambulando.app.ui.chat.ChatProfileAvatar
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.profiles.*
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class ChatProfileAvatarTest {
    @get:Rule val compose = createComposeRule()
    private val human = NostrKeys.npub("11".repeat(32))!!
    private val agent = NostrKeys.npub("22".repeat(32))!!
    private val fallback = NostrKeys.npub("33".repeat(32))!!

    @Test fun everyIdentityOpensItsOwnCardCopiesExactNpubAndOpensItsProfile() {
        var opened = ""
        val profile = ProfileRecord("11".repeat(32), human, "Alice Profile", "alice", nip05 = "alice@example.com",
            status = ProfileRecord.Status.FOUND, checkedAt = Instant.now(), about = "Profile biography")
        val directory = PeopleDirectory(listOf(DirectoryMember(human, "Alice")), mapOf(agent to PeopleDirectory.AgentInfo("Helper", null)), listOf(profile))
        compose.setContent { AmbulandoTheme { Column {
            listOf(human, agent, fallback).forEach { id -> ChatProfileAvatar(directory.person(id), "channel", profile) { opened = it } }
        } } }
        for (id in listOf(human, agent, fallback)) {
            compose.onNodeWithTag("chat.avatar.$id").performClick()
            compose.onNodeWithTag("chat.profile.npub").assertTextEquals(id)
            if (id == human) {
                compose.onNodeWithText("alice@example.com").assertIsDisplayed()
                compose.onNodeWithText("Profile biography").assertIsDisplayed()
            } else {
                compose.onNodeWithText("alice@example.com").assertDoesNotExist()
                compose.onNodeWithText("Profile biography").assertDoesNotExist()
            }
            compose.onNodeWithTag("chat.profile.copy").performClick()
            compose.runOnIdle {
                val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                assertEquals(id, clipboard.primaryClip!!.getItemAt(0).text.toString())
            }
            compose.onNodeWithTag("chat.profile.open").performClick()
            compose.runOnIdle { assertEquals("https://njump.me/$id", opened) }
            compose.onNodeWithText("Close").performClick()
            compose.onNodeWithTag("chat.profile.card").assertDoesNotExist()
        }
    }

    @Test fun switchingSenderOrWorkspaceDismissesCardAndMissingIdentityNeverCopiesAnotherKey() {
        var person by mutableStateOf(PersonDisplay.unknown(human))
        var scope by mutableStateOf("workspace-a:thread")
        compose.setContent { AmbulandoTheme { ChatProfileAvatar(person, scope) {} } }
        compose.onNodeWithTag("chat.avatar.$human").performClick()
        compose.runOnIdle { person = PersonDisplay.unknown(agent) }
        compose.onNodeWithTag("chat.profile.card").assertDoesNotExist()
        compose.onNodeWithTag("chat.avatar.$agent").performClick()
        compose.runOnIdle { scope = "workspace-b:thread" }
        compose.onNodeWithTag("chat.profile.card").assertDoesNotExist()
        compose.runOnIdle { person = PersonDisplay.unknown("") }
        compose.onNodeWithTag("chat.avatar.").performClick()
        compose.onNodeWithText("Nostr identity unavailable").assertIsDisplayed()
        compose.onNodeWithTag("chat.profile.copy").assertIsNotEnabled()
        compose.onNodeWithTag("chat.profile.open").assertIsNotEnabled()
    }
}
