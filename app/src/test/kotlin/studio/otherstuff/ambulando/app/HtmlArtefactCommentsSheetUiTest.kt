package studio.otherstuff.ambulando.app

import androidx.compose.ui.test.*
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.otherstuff.ambulando.core.surfaces.*

@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
class HtmlArtefactCommentsSheetUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun displaysOriginVersionDetachedTargetAndPermissionsAndSubmitsComment() {
        val v1 = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1"
        val v2 = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa2"
        val detachedRoot = FileCommentRecord(
            id = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbb1",
            workspaceId = "11111111-1111-1111-1111-111111111111",
            fileId = "22222222-2222-2222-2222-222222222222",
            fileVersionId = v1,
            fileVersionNumber = 1,
            parentCommentId = null,
            body = "Old banner was misaligned",
            commentStatus = "open",
            anchor = HtmlCommentAnchor(kind = "html_element", elementId = "old-banner", selector = "#old-banner", tagName = "div", textQuote = "Banner v1", fileVersionId = v1, fileVersionNumber = 1),
            createdByActorId = "33333333-3333-3333-3333-333333333333",
            createdByActorNpub = "npub1alice00000000000000000000000000000000000000000000000000000",
            updatedByActorId = "33333333-3333-3333-3333-333333333333",
            updatedByActorNpub = "npub1alice00000000000000000000000000000000000000000000000000000",
            rowVersion = 1,
            createdAt = "2026-11-25T00:00:00Z",
            updatedAt = "2026-11-25T00:00:00Z",
            canEdit = true,
            canResolve = true,
            canDelete = true,
        )
        val threads = listOf(
            FileCommentThread(
                root = detachedRoot,
                replies = emptyList(),
                originVersionId = v1,
                originVersionNumber = 1,
                fromEarlierVersion = true,
            )
        )
        var postedBody: String? = null
        var jumpedVersion: String? = null
        val pending = HtmlCommentAnchor(kind = "html_element", elementId = "hero", selector = "#hero", tagName = "h1", textQuote = "Welcome v2", fileVersionId = v2, fileVersionNumber = 2)

        compose.setContent {
            HtmlArtefactCommentsSheetContent(
                viewedVersionId = v2,
                viewedVersionNumber = 2,
                isViewingLatest = true,
                threads = threads,
                permissions = FileCommentPermissions(canRead = true, canComment = true, canResolveAny = false, canEditSource = false),
                anchorMatches = mapOf(detachedRoot.id to false),
                pendingTarget = pending,
                focusedThreadId = null,
                showEarlierUnresolved = true,
                onToggleShowEarlier = {},
                drafts = emptyMap(),
                busy = false,
                error = null,
                authorLabel = { "Alice" },
                onClearPendingTarget = {},
                folder = java.io.File("."), loadImage = { error("unexpected image") },
                onDraftChange = { _, _, _, _, _ -> },
                onSubmitRoot = { _, body, _ -> postedBody = body },
                onSubmitReply = { _, _, _ -> },
                onToggleResolve = {},
                onEditComment = { _, _ -> },
                onDeleteComment = {},
                onJumpToVersion = { jumpedVersion = it },
                onFocusTarget = {},
                onRefresh = {},
                onDismiss = {},
            )
        }

        compose.onNodeWithTag("artefacts.comments.title").assertTextContains("Comments · v2", substring = true)
        compose.onNodeWithTag("artefacts.comments.permissions").assertTextContains("Comment access", substring = true)
        compose.onNodeWithTag("artefacts.comments.rootInput").performTextInput("Looks sharper in v2")
        compose.onNodeWithTag("artefacts.comments.postRoot").performClick()
        assertEquals("Looks sharper in v2", postedBody)
        compose.onNodeWithTag("artefacts.comments.list").performScrollToKey(detachedRoot.id)
        compose.onNodeWithTag("artefacts.thread.detached.${detachedRoot.id}").assertExists()
        compose.onNodeWithTag("artefacts.thread.origin.${detachedRoot.id}").performScrollTo().performClick()
        assertEquals(v1, jumpedVersion)
    }

    @Test
    fun wrapsCapsAtSevenAndDragsBothWays() {
        var value by mutableStateOf("")
        compose.setContent {
            Column { CommentInput("input", value, true, emptyList(), java.io.File("."), {}) { text, _ -> value = text } }
        }
        val input = compose.onNodeWithTag("input")
        fun height() = input.fetchSemanticsNode().size.height
        val one = height()
        input.performClick()
        input.performTextReplacement("wrapped words ".repeat(40))
        assertTrue(height() > one)
        input.performTextReplacement(List(7) { "row" }.joinToString("\n"))
        val seven = height()
        input.performTextReplacement(List(12) { "row" }.joinToString("\n"))
        assertEquals(seven, height())
        val handle = compose.onNodeWithTag("input.resize")
        handle.performTouchInput { swipe(center, center.copy(y = center.y - 320f)) }
        assertTrue(height() > seven)
        handle.performTouchInput { swipe(center, center.copy(y = center.y + 420f)) }
        assertEquals(seven, height())
        input.performTextReplacement("short")
        assertEquals(one, height())
    }

    @Test
    fun pastePreviewRemoveAndReopen() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val dir = java.io.File(context.cacheDir, "AmbulandoFiles").apply { mkdirs() }
        val file = java.io.File(dir, "paste.png")
        file.outputStream().use {
            android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
                .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        val uri = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".files", file)
        context.getSystemService(android.content.ClipboardManager::class.java)
            .setPrimaryClip(android.content.ClipData.newUri(context.contentResolver, "shot", uri))
        var images by mutableStateOf(emptyList<String>())
        var opened by mutableStateOf(true)
        compose.setContent {
            if (opened) Column {
                CommentInput("input", "keep", true, images, dir, {}) { text, next ->
                    assertEquals("keep", text)
                    images = next
                }
            }
        }
        compose.onNodeWithContentDescription("Paste screenshot").performClick()
        compose.waitUntil(5000) { images.size == 1 }
        assertArrayEquals(file.readBytes(), java.io.File(dir, images.single()).readBytes())
        val objectId = "11111111-1111-1111-1111-111111111111"
        kotlinx.coroutines.runBlocking {
            val failed = runCatching { commentPostBody("keep", images, dir) { error("offline") } }
            assertTrue(failed.isFailure)
            val posted = commentPostBody("keep", images, dir) {
                assertArrayEquals(file.readBytes(), it.readBytes())
                objectId
            }
            assertEquals("keep\n\n![screenshot.png](storage://$objectId)", posted)
            assertEquals(posted, commentPostBody("keep", images, dir) { error("duplicate upload") })
        }
        compose.runOnIdle { opened = false }
        compose.waitForIdle()
        compose.runOnIdle { opened = true }
        compose.waitUntil(5000) { compose.onAllNodesWithContentDescription("Screenshot").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Remove screenshot").performClick()
        compose.runOnIdle { assertTrue(images.isEmpty()) }
    }
}
