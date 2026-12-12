package studio.otherstuff.ambulando.app

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.*

class E1PilotUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun onboard() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        Assume.assumeTrue(BuildConfig.TEST_FORK && InstrumentationRegistry.getArguments().getString("pilotUi") == "join")
        val file = File(instrumentation.targetContext.noBackupFilesDir, "synthetic-invite")
        check(file.exists())
        fun waitFor(matcher: SemanticsMatcher) {
            compose.waitUntil(45000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(hasTestTag("identity.mode"))
            compose.onNodeWithTag("identity.mode").performScrollTo().performClick()
            compose.onNodeWithTag("import.pin").performTextInput("583164")
            compose.onNodeWithTag("import.confirm").performTextInput("583164")
            compose.onNodeWithTag("import.submit").performScrollTo().performClick()
            waitFor(hasTestTag("connect.origin"))
            compose.onNodeWithTag("connect.origin").performSemanticsAction(SemanticsActions.SetText) { set ->
                check(set(AnnotatedString(file.readText().trim())))
            }
            compose.onNodeWithText("Join workspace").performClick()
            waitFor(hasTestTag("chat.composer"))
            check(file.delete())
            compose.onNodeWithTag("section.tasks").performSemanticsAction(SemanticsActions.OnClick)
            waitFor(hasTestTag("tasks.new"))
            compose.onNodeWithTag("section.docs").performSemanticsAction(SemanticsActions.OnClick)
            waitFor(hasText("New document"))
            compose.onNodeWithText("Lock").performClick()
            waitFor(hasText("Locked"))
        }
    }

    @Test fun catchUpAfterRotation() {
        Assume.assumeTrue(BuildConfig.TEST_FORK && InstrumentationRegistry.getArguments().getString("pilotUi") == "rotation")
        fun visible(label: String) {
            compose.waitUntil(45000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            visible("Locked")
            compose.onNodeWithTag("lock.pin").performTextInput("583164")
            compose.onNodeWithTag("lock.unlock").performClick()
            visible("Before fork rotation")
            visible("After fork rotation")
            compose.waitUntil(45000) { compose.onAllNodesWithTag("chat.send").fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasSetTextAction()).performTextInput("Synthetic queued draft")
            compose.onNodeWithTag("chat.composer").performTextClearance()
            visible("Before fork rotation")
            compose.onNodeWithText("Lock").performClick()
            visible("Locked")
        }
    }
}
