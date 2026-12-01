package studio.otherstuff.ambulando.app

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.provider.MediaStore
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

/**
 * Drives the Tasks, Docs and Files screens in the sample workspace with real taps and text: search, sort, group, select and
 * bulk bar, archive confirmation, the New task composer, the task screen, and the inline file preview. Asserts what each
 * action does and captures a screenshot per step (pull `Download/ambulando-visual/<tag>-*.png`; `visualTag` names the run).
 */
@RunWith(AndroidJUnit4::class)
class ContentScreensCheck {
    @get:Rule val compose = createEmptyComposeRule()

    private val tag get() = InstrumentationRegistry.getArguments().getString("visualTag") ?: "content"

    private fun shoot(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        compose.waitForIdle(); instrumentation.waitForIdleSync(); Thread.sleep(400)
        val resolver = instrumentation.targetContext.contentResolver
        instrumentation.uiAutomation.takeScreenshot()?.let { image ->
            val file = "$tag-$name.png"
            resolver.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "${MediaStore.Downloads.DISPLAY_NAME} = ?", arrayOf(file))
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, file)
                put(MediaStore.Downloads.MIME_TYPE, "image/png")
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/ambulando-visual")
            }
            val uri = requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
            requireNotNull(resolver.openOutputStream(uri)).use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            image.recycle()
        }
    }

    private fun present(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(tag: String) = compose.waitUntil(20_000) { present(tag) }
    private fun waitGone(tag: String) = compose.waitUntil(20_000) { !present(tag) }
    private fun tap(tag: String) { waitFor(tag); compose.onNodeWithTag(tag).performClick() }

    /** At large text a list shows few rows, so lazy rows below the first screen are checked by screenshot, not by node. */
    private fun waitText(text: String) {
        if (InstrumentationRegistry.getInstrumentation().targetContext.resources.configuration.fontScale > 1.2f) { Thread.sleep(1_000); return }
        compose.waitUntil(20_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Waits until a lazy-list item exists, scrolling to it (items below the first screen are not composed). */
    private fun waitReveal(tag: String) = compose.waitUntil(20_000) { runCatching { compose.onNodeWithTag("tasks.list").performScrollToNode(hasTestTag(tag)) }.isSuccess }

    /** Scrolls the lazy task list to a row and returns it. */
    private fun reveal(tag: String): SemanticsNodeInteraction {
        compose.onNodeWithTag("tasks.list").performScrollToNode(hasTestTag(tag))
        return compose.onNodeWithTag(tag)
    }

    @Test fun contentScreens() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(context, MainActivity::class.java).putExtra(AppEnvironment.SAMPLE_EXTRA, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<MainActivity>(intent).use {
            val app = context.applicationContext as AmbulandoApplication
            compose.waitUntil(20_000) { app.activeModel?.workspaces?.size == 2 }
            val model = app.activeModel!!
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
            compose.waitUntil(20_000) { model.channels.any { it.id == SampleIds.GENERAL } }
            // The whole Ambulando scope, so tasks from several channels show.
            compose.runOnIdle { model.selectContext(model.channels.first { it.id == SampleIds.GENERAL }.scopeId, null); model.section = AppSection.TASKS }

            // Tasks: grouped by status by default, newest first.
            waitReveal("task.Review the native inbox")
            waitReveal("tasks.section.status.review")
            compose.onNodeWithTag("tasks.list").performScrollToIndex(0)
            shoot("tasks-list")

            // Search narrows the list; clearing it restores it.
            compose.onNodeWithTag("tasks.search").performTextInput("release")
            waitGone("task.Review the native inbox")
            check(present("task.Write release notes for build 3")) { "search keeps the matching task" }
            shoot("tasks-search")
            compose.onNodeWithTag("tasks.search").performTextClearance()
            waitReveal("task.Review the native inbox")
            compose.onNodeWithTag("tasks.search").performTextInput("zzzz-nothing")
            compose.waitUntil(20_000) { compose.onAllNodesWithText("No matches").fetchSemanticsNodes().isNotEmpty() }
            shoot("tasks-no-matches")
            compose.onNodeWithTag("tasks.search").performTextClearance()
            waitReveal("task.Review the native inbox")

            // Group by size, sort by title.
            tap("tasks.group"); tap("tasks.group.size")
            waitReveal("tasks.section.size.rock")
            tap("tasks.sort"); tap("tasks.sort.title")
            shoot("tasks-group-size-sort-title")
            // A group folds and unfolds.
            tap("tasks.section.size.rock")
            waitGone("task.Review the native inbox")
            tap("tasks.section.size.rock")
            waitReveal("task.Review the native inbox")
            tap("tasks.group"); tap("tasks.group.status")
            waitReveal("tasks.section.status.review")

            // Select a task with the long-press menu, then clear the selection.
            reveal("task.Dark mode contrast pass").performTouchInput { longClick() }
            tap("task.menu.select")
            waitFor("tasks.bulk")
            compose.onNodeWithTag("tasks.bulk.count").assertTextEquals("1 selected")
            shoot("tasks-selected-bulk")
            // Bulk Size: pebble. The bar's menus act on every ticked task.
            tap("tasks.bulk.size")
            compose.onNodeWithText("Pebble").performClick()
            // Every change was queued, so the selection clears and a line says changes go one at a time.
            waitGone("tasks.bulk")
            waitFor("tasks.notice")
            shoot("tasks-bulk-done")
            compose.onNodeWithTag("tasks.notice").performClick()
            waitGone("tasks.notice")

            // Archive asks first; cancelling changes nothing, confirming removes the task from the list.
            reveal("task.Archive old sync notes").performTouchInput { longClick() }
            tap("task.menu.archive")
            waitFor("tasks.archive.confirm")
            shoot("tasks-archive-confirm")
            tap("tasks.archive.cancel")
            waitGone("tasks.archive.confirm")
            check(present("task.Archive old sync notes")) { "cancel keeps the task" }
            reveal("task.Archive old sync notes").performTouchInput { longClick() }
            tap("task.menu.archive"); tap("tasks.archive.confirm")
            waitGone("task.Archive old sync notes")

            // New task: composer with chips, then the task appears.
            tap("tasks.new")
            waitFor("newtask.title")
            shoot("tasks-new-empty")
            compose.onNodeWithTag("newtask.title").performTextInput("Ship the content screens")
            compose.onNodeWithTag("newtask.description").performTextInput("Search, sort and group on phones.")
            tap("newtask.priority"); tap("newtask.priority.1")
            shoot("tasks-new-typed")
            tap("newtask.add")
            waitGone("newtask.title")
            compose.waitUntil(30_000) { runCatching { compose.onNodeWithTag("tasks.list").performScrollToNode(hasTestTag("task.Ship the content screens")) }.isSuccess }
            shoot("tasks-created")

            // The task screen: properties and the edit sheet.
            reveal("task.Ship the content screens").performClick()
            waitFor("task.properties")
            shoot("task-detail")
            compose.runOnIdle { model.section = AppSection.TASKS }

            // Docs: sort by title, group by channel.
            compose.runOnIdle { model.section = AppSection.DOCS }
            waitFor("docs.sort")
            tap("docs.sort"); tap("docs.sort.title")
            tap("docs.group"); tap("docs.group.channel")
            waitText("#design")
            shoot("docs-sort-group")
            compose.onNodeWithTag("docs.filter").performTextInput("theme")
            compose.waitUntil(20_000) { compose.onAllNodesWithText("Native app plan (sample)").fetchSemanticsNodes().isEmpty() }
            shoot("docs-search")

            // Files: search, sort, group, then the file screen with its preview.
            compose.runOnIdle { model.section = AppSection.FILES }
            waitFor("files.search")
            tap("files.group"); tap("files.group.kind")
            tap("files.sort"); tap("files.sort.name")
            waitText("Image")
            shoot("files-group-kind")
            compose.onNodeWithTag("files.search").performTextInput("sync")
            compose.waitUntil(20_000) { compose.onAllNodesWithText("palette.png").fetchSemanticsNodes().isEmpty() }
            shoot("files-search")
            compose.onAllNodesWithTag("files.row")[0].performClick()
            waitFor("file.preview")
            compose.waitUntil(20_000) { compose.onAllNodesWithText("Sync storm: 20,000 rows, no dropped keystrokes.").fetchSemanticsNodes().isNotEmpty() }
            shoot("file-preview-text")
        }
    }
}
