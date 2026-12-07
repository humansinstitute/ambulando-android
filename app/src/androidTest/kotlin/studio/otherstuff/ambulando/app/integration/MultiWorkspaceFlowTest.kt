package studio.otherstuff.ambulando.app.integration

import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.*
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceColour

/**
 * Several workspaces enabled at once, on one Tower and on two Towers that serve the same workspace ids, against the in-process
 * synthetic Towers of sample data. Nothing here is evidence of live Tower or physical-phone behaviour.
 */
@RunWith(AndroidJUnit4::class)
class MultiWorkspaceFlowTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun launch(block: (AppModel, ActivityScenario<MainActivity>) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(context, MainActivity::class.java).putExtra(AppEnvironment.SAMPLE_EXTRA, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            val app = context.applicationContext as AmbulandoApplication
            compose.waitUntil(30_000) { app.activeModel?.entries?.size == 2 }
            val model = app.activeModel!!
            try { block(model, scenario) } finally { restore(model) }
        }
    }

    private fun AppModel.entry(label: String, host: String? = null) =
        entries.first { it.workspace.label == label && (host == null || it.connection.origin.contains(host)) }

    private fun enableAll(model: AppModel) {
        compose.runOnIdle { model.entries.forEach { model.setWorkspaceEnabled(it, true) } }
        compose.waitUntil(30_000) { model.enabledEntries.size == model.entries.size && model.enabledEntries.all { it.runtime?.canSend == true } }
    }

    private fun shot(name: String) {
        // Compose capture also works when the app's secure-window policy redacts shell screenshots.
        val node = if (compose.onAllNodesWithTag("workspace.switch.menu").fetchSemanticsNodes().isNotEmpty())
            compose.onNodeWithTag("workspace.switch.menu") else compose.onAllNodes(isRoot()).onFirst()
        val file = java.io.File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "mw-$name.png")
        file.outputStream().use { node.captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** The synthetic Towers and the stored sample data outlive a test inside one run, so every test puts back what it changed. */
    private fun restore(model: AppModel) {
        model.sampleTower!!.offline = false
        model.sampleTower!!.revokedWorkspaces = emptySet()
        runBlocking { model.connections.filter { it.origin.contains("second.sample") }.forEach { model.disconnect(it) } }
        compose.runOnIdle { model.retryConnection() }
        compose.waitUntil(30_000) { model.entries.size == 2 && model.entries.none { it.workspace.accessRemoved } }
        compose.runOnIdle { model.entries.forEach { model.setWorkspaceEnabled(it, true) } }
        compose.waitUntil(30_000) { model.enabledEntries.size == 2 && model.enabledEntries.all { it.runtime?.canSend == true } }
    }

    private fun openSidebar() {
        compose.onNodeWithTag("context.bar").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("sidebar").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun chooserDoneClearsSystemBarsAndDismissesWithoutLosingWorkspaceChanges() = launch { model, scenario ->
        enableAll(model)
        val lab = model.entry("Sample Lab")
        compose.runOnIdle { model.openWorkspace(model.entry("Sample Studio")) }
        compose.waitUntil(20_000) { model.activeBoundaryId == model.entry("Sample Studio").id }
        val originalColour = lab.colour
        val before = runBlocking { lab.runtime!!.store.reader.latestMessages(SampleIds.LAB, SampleIds.GENERAL, 500).size }
        try {
            openSidebar()
            compose.onNodeWithTag("sidebar.workspace").performClick()
            compose.onNodeWithTag("workspace.switch.choose").performClick()
            compose.onNodeWithTag("workspace.enabled.Sample Lab").performScrollTo().performClick()
            compose.onNodeWithTag("workspace.colour.Sample Lab.purple").performScrollTo().performClick()
            compose.waitUntil(10_000) { !lab.enabled && lab.colour == WorkspaceColour.PURPLE }
            // Scrolling the list must never scroll dismissal behind the status bar or off screen.
            compose.onNodeWithTag("workspace.addTower").performScrollTo()
            val done = compose.onNodeWithTag("workspace.selection.done").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            scenario.onActivity { activity ->
                val insets = androidx.core.view.ViewCompat.getRootWindowInsets(activity.window.decorView)!!
                    .getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.displayCutout())
                assertTrue("Done must clear the status bar/cutout", done.top >= insets.top)
                assertTrue("Done must clear the navigation bar", done.bottom <= activity.window.decorView.height - insets.bottom)
            }
            shot("chooser-done-insets")
            // Inject a real touch; a semantics action alone could pass even under a system overlay.
            compose.onNodeWithTag("workspace.selection.done").performTouchInput { click() }
            compose.onNodeWithTag("workspace.selection").assertDoesNotExist()
            assertFalse(lab.enabled)
            assertEquals(WorkspaceColour.PURPLE, lab.colour)
            assertEquals(before, runBlocking { lab.runtime!!.store.reader.latestMessages(SampleIds.LAB, SampleIds.GENERAL, 500).size })
            scenario.recreate()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("context.bar").fetchSemanticsNodes().isNotEmpty() }
            openSidebar()
            compose.onNodeWithTag("sidebar.workspace").performClick()
            compose.onNodeWithTag("workspace.switch.choose").performClick()
            compose.onNodeWithTag("workspace.enabled.Sample Lab").performScrollTo().assertIsNotSelected()
            compose.onNodeWithTag("workspace.colour.Sample Lab.purple").assertIsSelected()
            compose.onNodeWithTag("workspace.selection.done").performTouchInput { click() }
            compose.onNodeWithTag("workspace.selection").assertDoesNotExist()
        } finally {
            compose.runOnIdle { model.setWorkspaceColour(lab, originalColour) }
        }
    }

    @Test fun selectedWorkspaceSidebarSwitchesDirectlyWithoutStoppingOtherWorkspaces() = launch { model, _ ->
        enableAll(model)
        val studio = model.entry("Sample Studio"); val lab = model.entry("Sample Lab")
        assertNotEquals(studio.runtime!!.store.path, lab.runtime!!.store.path)
        compose.runOnIdle { model.openWorkspace(studio) }
        compose.waitUntil(20_000) { model.activeBoundaryId == studio.id && model.channels.any { it.id == SampleIds.GENERAL } }
        compose.runOnIdle { model.setWorkspaceColour(lab, WorkspaceColour.PURPLE) }
        openSidebar()
        compose.onNodeWithTag("sidebar.home").assertExists()
        compose.onNodeWithTag("workspace.home.Sample Lab").assertDoesNotExist()
        shot("selected-workspace-sidebar")
        compose.onNodeWithTag("sidebar.workspace").performClick()
        compose.onNodeWithTag("workspace.switch.${studio.id}").assertIsSelected()
        compose.onNodeWithTag("workspace.switch.${lab.id}").assertIsNotSelected().performClick()
        compose.waitUntil(20_000) { model.activeBoundaryId == lab.id }
        val labChannel = lab.nav.groups.flatMap { it.channels }.first()
        compose.runOnIdle { model.selectContext(labChannel.scopeId, labChannel.id) }
        assertTrue(studio.runtime!!.canSend && studio.runtime!!.activity.isOpen)
        assertEquals(setOf(studio.id, lab.id), model.enabledEntries.map { it.id }.toSet())
        // The destination is always visible where something is composed, and the header carries the workspace colour.
        compose.runOnIdle { model.section = AppSection.CHAT }
        compose.onNodeWithTag("chat.inbox.new").performClick()
        compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag("chat.composer") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("composer.workspace", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Workspace: Sample Lab", useUnmergedTree = true).assertIsDisplayed()
        shot("working-in-lab")
    }

    @Test fun cachedQuickSwitchAToBToAIsOfflineAndPreservesPartitionsAndDrafts() = launch { model, scenario ->
        enableAll(model)
        val studio = model.entry("Sample Studio"); val lab = model.entry("Sample Lab")
        val targets = listOf(studio, lab).associateWith {
            ChatTarget(it.connection.id, it.workspace.id, SampleIds.GENERAL)
        }
        runBlocking {
            for ((entry, target) in targets) entry.runtime!!.store.writer.saveDraft(target, Draft("draft ${entry.id}", emptyList()))
        }
        compose.runOnIdle { model.openWorkspace(studio) }
        compose.waitUntil(20_000) { model.activeBoundaryId == studio.id }
        // Enable a second configured workspace without implicitly focusing it.
        compose.runOnIdle { model.setWorkspaceEnabled(lab, false) }
        compose.waitUntil(20_000) { !lab.enabled }
        openSidebar()
        compose.onNodeWithTag("sidebar.workspace").performClick()
        compose.onNodeWithTag("workspace.switch.choose").performClick()
        compose.onNodeWithTag("workspace.enabled.Sample Lab").performScrollTo().performClick()
        compose.waitUntil(20_000) { lab.enabled && lab.runtime?.canSend == true }
        assertEquals(studio.id, model.activeBoundaryId)
        compose.onNodeWithTag("workspace.selection.done").performClick()
        model.sampleTower!!.offline = true
        val paths = listOf(studio, lab).map { it.runtime!!.store.path }
        val wrongWorkspaceDrawn = java.util.concurrent.atomic.AtomicBoolean()
        val boundaryObserver = androidx.compose.runtime.snapshots.Snapshot.registerApplyObserver { _, _ ->
            val current = model.activeEntry?.workspace?.id
            if (current != null && model.channels.any { it.workspaceId != current }) wrongWorkspaceDrawn.set(true)
        }
        try {
            for (entry in listOf(lab, studio)) {
                openSidebar()
                compose.onNodeWithTag("sidebar.workspace").performClick()
                shot("quick-switch-menu")
                val switchedAt = java.util.concurrent.atomic.AtomicLong()
                val observer = androidx.compose.runtime.snapshots.Snapshot.registerApplyObserver { _, _ ->
                    if (model.activeBoundaryId == entry.id) switchedAt.compareAndSet(0L, android.os.SystemClock.elapsedRealtime())
                }
                val start = android.os.SystemClock.elapsedRealtime()
                try {
                    compose.onNodeWithTag("workspace.switch.${entry.id}").performClick()
                    compose.waitUntil(2_000) { model.activeBoundaryId == entry.id && switchedAt.get() > 0 }
                } finally { observer.dispose() }
                // Measure publication of the selected partition, excluding Compose's post-action idle/animation wait.
                val elapsed = switchedAt.get() - start
                println("WORKSPACE_SWITCH cached offline ${entry.workspace.label}: ${elapsed}ms")
                assertTrue("Cached switch must not wait for network", elapsed < 2_000)
                assertEquals(runBlocking { entry.runtime!!.store.reader.channels(entry.workspace.id) }, model.channels)
                assertEquals(listOf(studio, lab).map { it.id }.toSet(), model.enabledEntries.map { it.id }.toSet())
                assertEquals(paths, listOf(studio, lab).map { it.runtime!!.store.path })
                for ((owner, target) in targets) {
                    assertEquals("draft ${owner.id}", runBlocking { owner.runtime!!.store.reader.draft(target) }?.text)
                }
            }
        } finally { boundaryObserver.dispose() }
        assertFalse("A navigation snapshot must never pair channels with another workspace", wrongWorkspaceDrawn.get())
        scenario.recreate()
        compose.waitUntil(20_000) { model.activeBoundaryId == studio.id }
        assertEquals(runBlocking { studio.runtime!!.store.reader.channels(studio.workspace.id) }, model.channels)
    }

    @Test fun aSendGoesOnlyToItsOwnWorkspaceAndPendingWorkSurvivesPauseAndReEnable() = launch { model, _ ->
        enableAll(model)
        val studio = model.entry("Sample Studio"); val lab = model.entry("Sample Lab")
        compose.runOnIdle { model.openWorkspace(studio) }
        compose.waitUntil(20_000) { model.activeBoundaryId == studio.id && model.channels.any { it.id == SampleIds.GENERAL } }
        compose.runOnIdle { val c = model.channels.first { it.id == SampleIds.GENERAL }; model.selectContext(c.scopeId, c.id); model.section = AppSection.CHAT }
        compose.onNodeWithTag("chat.inbox.new").performClick()
        compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag("chat.composer") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        val body = "Only in Studio ${System.nanoTime()}"
        compose.onNodeWithTag("chat.composer").performTextReplacement(body)
        compose.onNodeWithTag("chat.send").performClick()
        compose.waitUntil(20_000) { runBlocking { studio.runtime!!.store.reader.latestMessages(SampleIds.STUDIO, SampleIds.GENERAL, 500).any { it.body == body } } }
        assertTrue(runBlocking { lab.runtime!!.store.reader.latestMessages(SampleIds.LAB, SampleIds.GENERAL, 500).none { it.body == body } })

        // Offline: a message queued in Studio stays pending, Studio is paused, then re-enabled: it is sent exactly once.
        val sample = model.sampleTower!!
        sample.offline = true
        val pending = "Queued offline ${System.nanoTime()}"
        compose.onNodeWithTag("chat.composer").performTextReplacement(pending)
        compose.onNodeWithTag("chat.send").performClick()
        compose.waitUntil(20_000) { runBlocking { studio.runtime!!.store.reader.outbox(studio.connection.id, studio.connection.signerNpub).any { it.body == pending } } }
        val runtimeBefore = studio.runtime!!
        compose.runOnIdle { model.setWorkspaceEnabled(studio, false) }
        compose.waitUntil(20_000) { !studio.enabled && model.activeBoundaryId == lab.id }
        assertFalse(runtimeBefore.canSend)
        assertEquals(1, runBlocking { runtimeBefore.store.reader.outbox(studio.connection.id, studio.connection.signerNpub).size })
        sample.offline = false
        compose.runOnIdle { model.setWorkspaceEnabled(studio, true) }
        compose.waitUntil(30_000) { studio.runtime?.canSend == true }
        compose.waitUntil(30_000) { runBlocking { studio.runtime!!.store.reader.latestMessages(SampleIds.STUDIO, SampleIds.GENERAL, 500).count { it.body == pending } == 1 } }
        compose.waitUntil(30_000) { runBlocking { studio.runtime!!.store.reader.outbox(studio.connection.id, studio.connection.signerNpub).isEmpty() } }
    }

    @Test fun aSecondTowerWithTheSameWorkspaceIdsIsAddedThroughTheChooserAndStaysIsolated() = launch { model, _ ->
        compose.runOnIdle { model.setWorkspaceEnabled(model.entry("Sample Studio"), true) }
        compose.waitUntil(30_000) { model.entry("Sample Studio").runtime?.canSend == true }
        openSidebar()
        compose.onNodeWithTag("sidebar.workspace").performClick()
        compose.onNodeWithTag("workspace.switch.choose").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("workspace.selection").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("workspace.addTower").performClick()
        compose.onNodeWithTag("connect.origin").performTextReplacement("https://second.sample.invalid")
        compose.onNodeWithTag("connect.check").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("connect.go").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("connect.go").performClick()
        compose.waitUntil(30_000) { model.connections.size == 2 && model.entries.size == 4 }
        shot("chooser-two-towers")
        // Same workspace id on both Towers: distinct boundaries, distinct partitions, both enabled.
        val a = model.entry("Sample Studio", "sample.tower"); val b = model.entry("Sample Studio", "second.sample")
        assertEquals(a.workspace.id, b.workspace.id)
        assertNotEquals(a.id, b.id)
        compose.runOnIdle { model.setWorkspaceEnabled(b, true) }
        compose.waitUntil(30_000) { a.runtime?.canSend == true && b.runtime?.canSend == true }
        assertNotEquals(a.runtime!!.store.path, b.runtime!!.store.path)
        // A write composed in the second Tower's workspace is stored and sent there only.
        compose.runOnIdle { model.openWorkspace(b) }
        compose.waitUntil(20_000) { model.activeBoundaryId == b.id && model.channels.any { it.id == SampleIds.GENERAL } }
        compose.runOnIdle { val c = model.channels.first { it.id == SampleIds.GENERAL }; model.selectContext(c.scopeId, c.id); model.section = AppSection.CHAT }
        compose.onNodeWithTag("chat.inbox.new").performClick()
        compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag("chat.composer") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        val body = "For the second Tower ${System.nanoTime()}"
        compose.onNodeWithTag("chat.composer").performTextReplacement(body)
        compose.onNodeWithTag("chat.send").performClick()
        try {
            compose.waitUntil(20_000) { runBlocking { b.runtime!!.store.reader.latestMessages(SampleIds.STUDIO, SampleIds.GENERAL, 500).any { it.body == body } } }
        } catch (failure: Throwable) {
            val rt = b.runtime!!
            throw AssertionError("Not stored in B. outbox=${runBlocking { rt.store.reader.outbox(b.connection.id, b.connection.signerNpub) }.map { it.state to it.lastError }} " +
                "canSend=${rt.canSend} validated=${rt.validated} active=${model.activeBoundaryId == b.id} notice=${model.notice} workspace=${model.workspace?.label}@${model.connection?.origin} " +
                "aSaw=${runBlocking { a.runtime!!.store.reader.latestMessages(SampleIds.STUDIO, SampleIds.GENERAL, 500).any { it.body == body } }}", failure)
        }
        assertTrue(runBlocking { a.runtime!!.store.reader.latestMessages(SampleIds.STUDIO, SampleIds.GENERAL, 500).none { it.body == body } })
        assertTrue(model.secondSampleTower!!.messageBodies(SampleIds.STUDIO).contains(body))
        assertFalse(model.sampleTower!!.messageBodies(SampleIds.STUDIO).contains(body))
    }

    @Test fun lostAccessLabelsTheWorkspaceKeepsItsContentAndClosesItsWritesWhileOthersWork() = launch { model, _ ->
        enableAll(model)
        val studio = model.entry("Sample Studio"); val lab = model.entry("Sample Lab")
        compose.runOnIdle { model.openWorkspace(studio) }
        compose.waitUntil(20_000) { model.activeBoundaryId == studio.id }
        val before = runBlocking { lab.runtime!!.store.reader.latestMessages(SampleIds.LAB, SampleIds.GENERAL, 500).size }
        model.sampleTower!!.revokedWorkspaces = setOf(SampleIds.LAB)
        compose.runOnIdle { model.retryConnection() }
        compose.waitUntil(30_000) { lab.workspace.accessRemoved && lab.runtime?.canSend == false }
        openSidebar()
        compose.onNodeWithTag("sidebar.workspace").performClick()
        compose.onNodeWithTag("workspace.switch.${lab.id}").assertIsNotEnabled()
        compose.onNodeWithText("No longer available to you").assertIsDisplayed()
        shot("access-lost")
        assertEquals(before, runBlocking { lab.runtime!!.store.reader.latestMessages(SampleIds.LAB, SampleIds.GENERAL, 500).size })
        assertTrue(studio.runtime!!.canSend)
    }
}
