package studio.otherstuff.ambulando.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.app.ui.shell.SectionBar
import studio.otherstuff.ambulando.app.ui.shell.SectionStacks
import studio.otherstuff.ambulando.app.ui.shell.ShellChromeState
import studio.otherstuff.ambulando.app.ui.shell.ShellNavigation
import studio.otherstuff.ambulando.app.ui.shell.WorkspaceAvatar
import studio.otherstuff.ambulando.app.ui.shell.WorkspaceShell
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme

/** JVM Compose tests (Robolectric) for the unified two-line header and horizontal underlined tabs. */
@RunWith(RobolectricTestRunner::class)
class ShellChromeTest {
    @get:Rule val compose = createComposeRule()

    @Test fun chatVisibilityOnlyChangesTheButtonAndRestoresOrder() {
        assertTrue(AppSection.CHAT in AppSection.visible(false, false))
        val showChat = mutableStateOf(false)
        val selected = AppSection.CHAT
        compose.setContent {
            AmbulandoTheme {
                SectionBar(AppSection.visible(false, false, showChat.value), selected, {}, {})
            }
        }
        compose.onNodeWithTag("section.chat").assertDoesNotExist()
        assertEquals(
            listOf(AppSection.DECK, AppSection.TASKS, AppSection.DOCS, AppSection.FILES),
            AppSection.visible(false, false, showChat = false),
        )
        compose.runOnIdle { showChat.value = true }
        compose.onNodeWithTag("section.chat").assertIsSelected()
        assertEquals(AppSection.entries.filter { it != AppSection.HOME && it != AppSection.TOOLBOX }, AppSection.visible(true, true, true))
        compose.runOnIdle { showChat.value = false }
        compose.onNodeWithTag("section.chat").assertDoesNotExist()
        assertEquals(AppSection.CHAT, AppSection.fromKey("chat"))
    }

    @Test fun sectionBarSelectsAndReselects() {
        val events = mutableListOf<String>()
        compose.setContent {
            AmbulandoTheme {
                SectionBar(
                    AppSection.visible(showAgents = false, showContext = false, showChat = true),
                    AppSection.CHAT,
                    onSelect = { events += "select:${it.key}" },
                    onReselect = { events += "reselect:${it.key}" },
                )
            }
        }
        compose.onNodeWithTag("section.deck").assertIsDisplayed().performClick()
        compose.onNodeWithTag("section.chat").performClick()
        assertEquals(listOf("select:deck", "reselect:chat"), events)
    }

    @Test fun routeIdentityResetsHorizontalScrollOffsetButLiveUpdatesKeepOffset() {
        val route = mutableStateOf("workspace1/scope1/tasks")
        val optional = mutableStateOf(true)
        compose.setContent {
            AmbulandoTheme {
                Box(Modifier.width(220.dp)) {
                    SectionBar(
                        AppSection.visible(optional.value, optional.value),
                        AppSection.TASKS,
                        {},
                        {},
                        navigationIdentity = route.value,
                    )
                }
            }
        }
        fun offset() = compose.onNodeWithTag("section.scroll").fetchSemanticsNode()
            .config[SemanticsProperties.HorizontalScrollAxisRange].value()
        compose.onNodeWithTag("section.scroll").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        val before = offset()
        assertTrue("expected horizontal scroll offset > 0, got $before", before > 0f)
        compose.runOnIdle { optional.value = false }
        compose.waitForIdle()
        compose.runOnIdle { optional.value = true }
        compose.waitForIdle()
        compose.runOnIdle { route.value = "workspace2/scope1/tasks" }
        compose.waitForIdle()
        assertEquals(0f, offset(), 1f)
        compose.onNodeWithTag("section.deck").assertIsDisplayed()
    }

    @Test fun workspaceAvatarShortcutAlwaysRoutesHomeAndSupportsKeyboardActivation() {
        var homes = 0
        var sidebarOpens = 0
        val actions = object : ShellNavigation {
            override fun select(section: AppSection) {}
            override fun reselect(section: AppSection) {}
            override fun openSidebar() { sidebarOpens++ }
            override fun closeSidebar() {}
            override fun workspaceHome() { homes++ }
            override fun chooseHome() { homes++ }
            override fun toggleViewLock() {}
        }
        compose.setContent {
            AmbulandoTheme {
                WorkspaceShell(
                    chrome = ShellChromeState(
                        section = AppSection.TASKS,
                        sections = AppSection.visible(false, false),
                        workspaceLabel = "Studio",
                        scopeName = "Ambulando",
                        channelLabel = "general",
                        isHome = false,
                        viewLocked = false,
                        syncing = false,
                        browserTabs = 0,
                        me = null,
                        identityLocked = false,
                        sample = false,
                        sidebarOpen = false,
                    ),
                    actions = actions,
                    stacks = SectionStacks(),
                    sidebar = {},
                    sectionRoot = {},
                    routeScreen = { _, _ -> },
                )
            }
        }
        compose.onNodeWithTag("context.home").assertIsDisplayed()
        compose.onNodeWithTag("context.bar").assertIsDisplayed().performClick()
        assertEquals(1, sidebarOpens)
        compose.onNodeWithTag("context.home").performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.onNodeWithTag("context.home").performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Enter) }
        assertEquals(1, homes)
        compose.onNodeWithTag("context.home").performClick()
        assertEquals(2, homes)
    }

    @Test @Config(qualifiers = "w1000dp-h800dp")
    fun wideWindowKeepsSingleTabBarInHeaderAndLocationOnlySidebar() {
        val actions = object : ShellNavigation {
            override fun select(section: AppSection) {}
            override fun reselect(section: AppSection) {}
            override fun openSidebar() {}
            override fun closeSidebar() {}
            override fun chooseHome() {}
            override fun toggleViewLock() {}
        }
        compose.setContent {
            AmbulandoTheme {
                WorkspaceShell(
                    chrome = ShellChromeState(
                        section = AppSection.DECK,
                        sections = AppSection.visible(false, false),
                        workspaceLabel = "Pete",
                        scopeName = null,
                        channelLabel = null,
                        isHome = true,
                        viewLocked = false,
                        syncing = false,
                        browserTabs = 0,
                        me = null,
                        identityLocked = false,
                        sample = false,
                        sidebarOpen = false,
                    ),
                    actions = actions,
                    stacks = SectionStacks(),
                    sidebar = {},
                    sectionRoot = {},
                    routeScreen = { _, _ -> },
                )
            }
        }
        compose.onNodeWithTag("tablet.sidebar").assertIsDisplayed()
        compose.onAllNodesWithTag("section.bar").assertCountEquals(1)
        compose.onNodeWithTag("section.deck").assertIsDisplayed().assertIsSelected()
        compose.onNodeWithTag("section.docs").assertIsDisplayed()
        compose.onNodeWithTag("context.home").assertIsDisplayed()
        compose.onNodeWithTag("section.toolbox").assertDoesNotExist()
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun largeTextTabsKeepAccessibleTargetsAndReachEveryDestination() {
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f, 2f),
            ) {
                AmbulandoTheme {
                    Box(Modifier.width(320.dp)) {
                        SectionBar(AppSection.visible(true, true), AppSection.TASKS, {}, {})
                    }
                }
            }
        }
        for (section in AppSection.visible(true, true)) {
            val tag = "section.${section.key}"
            compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
            val button = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
            assertTrue("expected >= 48dp height for $tag, got ${button.height}", button.height >= 48f)
            compose.onNodeWithTag("$tag.label", useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action ->
                    val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                    action(results)
                    assertTrue(results.isNotEmpty() && results.all { it.lineCount == 1 })
                }
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun workspaceAvatarShowsRealStorageImageAndFallsBackToMonogramWhenUnavailable() {
        val objectId = "11111111-1111-4111-8111-111111111111"
        val realBitmap = androidx.compose.ui.graphics.ImageBitmap(4, 4)
        var avatarUrl by androidx.compose.runtime.mutableStateOf<String?>("storage://$objectId")
        val loader = studio.otherstuff.ambulando.app.ui.deck.StorageLogoLoader { id ->
            if (id == objectId) realBitmap else null
        }
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(
                studio.otherstuff.ambulando.app.ui.deck.LocalStorageLogoLoader provides loader,
            ) {
                AmbulandoTheme {
                    WorkspaceAvatar(label = "Ambulando", size = 24.dp, avatarUrl = avatarUrl)
                }
            }
        }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("workspace.avatar.image", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("workspace.avatar.image", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("workspace.avatar.monogram", useUnmergedTree = true).assertDoesNotExist()

        // Missing or unresolvable avatar URL falls back cleanly to the workspace initial monogram.
        compose.runOnIdle { avatarUrl = null }
        compose.waitForIdle()
        compose.onNodeWithTag("workspace.avatar.image", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("workspace.avatar.monogram", useUnmergedTree = true).assertIsDisplayed().assertTextEquals("A")

        compose.runOnIdle { avatarUrl = "storage://22222222-2222-4222-8222-222222222222" }
        compose.waitForIdle()
        compose.onNodeWithTag("workspace.avatar.image", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("workspace.avatar.monogram", useUnmergedTree = true).assertIsDisplayed().assertTextEquals("A")
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun workspaceAvatarLoadsHttpsImageFromAvatarStoreAndFallsBackOnFailure() {
        val root = java.nio.file.Files.createTempDirectory("workspace-avatar-test").toFile()
        try {
            val pngBytes = java.io.ByteArrayOutputStream().also { out ->
                android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888)
                    .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
            }.toByteArray()
            val avatars = studio.otherstuff.ambulando.app.media.AvatarStore(
                root,
                studio.otherstuff.ambulando.app.media.AvatarTransport { uri, _ ->
                    if (uri.toString().endsWith("/valid.png")) pngBytes to "image/png"
                    else throw java.io.IOException("404")
                },
            )
            var url by mutableStateOf<String?>("https://example.com/valid.png")
            compose.setContent {
                androidx.compose.runtime.CompositionLocalProvider(
                    studio.otherstuff.ambulando.app.ui.nav.LocalAvatars provides avatars,
                ) {
                    AmbulandoTheme {
                        WorkspaceAvatar(label = "Studio", size = 24.dp, avatarUrl = url)
                    }
                }
            }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag("workspace.avatar.image", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("workspace.avatar.image", useUnmergedTree = true).assertIsDisplayed()

            compose.runOnIdle { url = "https://example.com/missing.png" }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag("workspace.avatar.monogram", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("workspace.avatar.monogram", useUnmergedTree = true).assertIsDisplayed().assertTextEquals("S")
        } finally {
            root.deleteRecursively()
        }
    }
}
