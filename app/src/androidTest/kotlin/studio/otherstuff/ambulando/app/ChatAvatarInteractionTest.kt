package studio.otherstuff.ambulando.app

import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.core.sample.SampleIds

/** Real shared inbox/thread UI against isolated synthetic identities only. */
@RunWith(AndroidJUnit4::class)
class ChatAvatarInteractionTest {
    @get:Rule val compose = createEmptyComposeRule()
    @Test fun participantAvatarOpensCardWithoutNavigatingThenThreadSenderOpensExactCard() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)
            .putExtra(AppEnvironment.SAMPLE_EXTRA, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).use {
            val app = context.applicationContext as AmbulandoApplication
            compose.waitUntil(30_000) { app.activeModel?.workspaces?.any { it.id == SampleIds.STUDIO } == true }
            val model = app.activeModel!!
            compose.runOnIdle { model.entries.forEach { model.setWorkspaceEnabled(it, true) } }
            compose.waitUntil(30_000) { model.enabledEntries.size == 2 && model.enabledEntries.all { it.runtime?.canSend == true } }
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
            compose.waitUntil(30_000) { model.channels.any { it.id == SampleIds.GENERAL } }
            compose.runOnIdle { model.selectContext(SampleIds.SCOPE_AMBULANDO, SampleIds.GENERAL); model.section = AppSection.CHAT }
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("chat.inbox.rows").fetchSemanticsNodes().isNotEmpty() }
            val row = "chat.inbox.row.${SampleIds.thread(39)}"
            compose.onNodeWithTag("chat.inbox.rows").performScrollToNode(hasTestTag(row))
            val avatar = hasClickAction() and hasTestTag("chat.avatar.${SampleIds.ANA}") and hasAnyAncestor(hasTestTag(row))
            // The seeded thread's participants include Ana. Child click must consume the parent row click.
            compose.onNode(avatar, useUnmergedTree = true).performClick()
            compose.onNodeWithTag("chat.profile.npub").assertTextEquals(SampleIds.ANA)
            compose.onNodeWithTag("chat.profile.copy").performClick()
            compose.onNodeWithText("Close").performClick()
            compose.onNodeWithTag("chat.inbox").assertExists()
            compose.onNodeWithTag(row).performClick()
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("chat.messages").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("chat.messages").performScrollToNode(hasTestTag("chat.avatar.${SampleIds.ANA}"))
            compose.onAllNodesWithTag("chat.avatar.${SampleIds.ANA}", useUnmergedTree = true).onFirst().performClick()
            compose.onNodeWithTag("chat.profile.npub").assertTextEquals(SampleIds.ANA)
            compose.onNodeWithTag("chat.profile.open").assertIsEnabled()
        }
    }
}
