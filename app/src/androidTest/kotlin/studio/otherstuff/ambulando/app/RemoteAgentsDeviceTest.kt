package studio.otherstuff.ambulando.app

import android.content.ContentValues
import android.graphics.Bitmap
import android.provider.MediaStore
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.agentconfig.AgentConfigAvailability
import studio.otherstuff.ambulando.core.agentconfig.AgentConfigRemote
import studio.otherstuff.ambulando.core.agentconfig.AgentConfigServerRows
import studio.otherstuff.ambulando.core.agentconfig.AgentConfigSnapshot
import studio.otherstuff.ambulando.core.agentconfig.AgentConfigStore
import studio.otherstuff.ambulando.core.agentconfig.AgentConfigSync
import studio.otherstuff.ambulando.core.agentconfig.AgentEdition
import studio.otherstuff.ambulando.core.agentconfig.AgentEditionKind
import studio.otherstuff.ambulando.core.agentconfig.AgentMachine
import studio.otherstuff.ambulando.core.agentconfig.AgentMachineOffer
import studio.otherstuff.ambulando.core.agentconfig.AgentMember
import studio.otherstuff.ambulando.core.agentconfig.AgentSendResult
import studio.otherstuff.ambulando.core.agentconfig.AgentStatus
import studio.otherstuff.ambulando.core.agentconfig.PendingAgentEdition
import studio.otherstuff.ambulando.core.agentconfig.RemoteAgent
import studio.otherstuff.ambulando.core.appdata.TypedWrite
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.ScreenInvalidation
import studio.otherstuff.ambulando.core.store.liveQuery
import studio.otherstuff.ambulando.core.sync.SyncEngine
import studio.otherstuff.ambulando.core.sync.SyncPriority
import studio.otherstuff.ambulando.core.sync.SyncScheduler
import studio.otherstuff.ambulando.core.sync.SyncSnapshot
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.io.File
import java.util.UUID

/**
 * The real remote-agent UI (section, editor, Chief of Staff dialog) on a device, over the real local-first store and
 * sync, with an in-memory stand-in for the owner-private NStack storage 7 tables. Each signer sees only what NStack
 * would return to it. Screenshots go to `Download/ambulando-visual/remote-agents-<step>.png`.
 */
class RemoteAgentsDeviceTest {
    @get:Rule val compose = createComposeRule()

    private val owner = "a7777777-7777-4777-8777-777777777777"
    private val rick = "a6666666-6666-4666-8666-666666666666"
    private val ownerNpub = "npub10xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqpkge6d"
    private val rickNpub = "npub10elfcs4fr0l0r8af98jlmgdh9c8tcxjvz9qkw038js35mp4dma8qzvjptg"
    private val app = "npub1hd37reqgfcnz3pvzj4grknd2nkzc94p9ercmunrxx22razr2rfxsw6dns5"
    private val home = "2e5caefd-dd65-45d2-b747-ee874e8e5fc9"
    private val spare = "3e5caefd-dd65-45d2-b747-ee874e8e5fc9"
    private val machine = "a3333333-3333-4333-8333-333333333333"
    private val spareMachine = "a3333333-3333-4333-8333-33333333333b"
    private val members = listOf(AgentMember(owner, ownerNpub, false, "Pete"), AgentMember(rick, rickNpub, false, "Rick"))
    private val people = members.map { RemoteAgentPerson(it.actorId, it.npub, it.name) }
    private val models = listOf("claude_code/claude-opus-5-5", "claude_code/claude-sonnet-5-5", "claude_code/claude-haiku-5-5", "claude_code/claude-fable-5-2", "pi")
    private val root = File(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir, "remote-agents-device").apply { deleteRecursively(); mkdirs() }

    @After fun cleanUp() { root.deleteRecursively() }

    /** One workspace's owner-private agent tables, shared by every signer's device. */
    private inner class Server(val workspace: String, machineId: String) {
        val editions = mutableListOf<JsonObject>()
        val statuses = mutableListOf<JsonObject>()
        val grants = mutableListOf<JsonObject>()
        val offers = mutableListOf<JsonObject>()
        val machines = listOf(AgentMachine(machineId, if (workspace == home) "Mac mini" else "MacBook Pro", ownerNpub, false, models, "2026-12-20T00:00:00Z"))
        var clock = 0
        fun now() = "2026-12-20T00:%02d:%02dZ".format(clock / 60, clock++ % 60)
        fun isDelegate(actor: String) = grants.any { it["grantee_id"] == JsonPrimitive(actor) }

        var availability: AgentConfigAvailability = AgentConfigAvailability.Ready

        fun remote(actor: String, npub: String) = object : AgentConfigRemote {
            override suspend fun availability() = this@Server.availability
            override suspend fun fetch(): AgentConfigServerRows {
                val isOwner = actor == owner
                val visible = isOwner || isDelegate(actor)
                return AgentConfigServerRows(if (visible) editions.toList() else emptyList(), if (visible) statuses.toList() else emptyList(),
                    if (isOwner) grants.toList() else emptyList(), if (visible) offers.toList() else emptyList(),
                    if (isOwner) machines else emptyList(), members, owner, ownerNpub, actor, !isOwner && visible)
            }
            override suspend fun send(pending: PendingAgentEdition): AgentSendResult {
                if (actor != owner && !isDelegate(actor)) return AgentSendResult.Refused(403, "forbidden")
                editions.firstOrNull { it["id"] == JsonPrimitive(pending.edition.id) }?.let { return AgentSendResult.Committed(it) }
                val row = JsonObject(pending.edition.rowData() + mapOf("id" to JsonPrimitive(pending.edition.id),
                    "created_by_actor_id" to JsonPrimitive(actor), "created_at" to JsonPrimitive(now()), "row_version" to JsonPrimitive("1")))
                editions += row
                return AgentSendResult.Committed(row)
            }
            override suspend fun grantDelegation(id: String, granteeActorId: String, mutationId: String): TypedWrite {
                grants += JsonObject(mapOf("id" to JsonPrimitive(id), "owner_id" to JsonPrimitive(owner), "grantee_id" to JsonPrimitive(granteeActorId),
                    "can_read" to JsonPrimitive(true), "can_write" to JsonPrimitive(true), "created_by_actor_id" to JsonPrimitive(actor), "row_version" to JsonPrimitive("1")))
                return TypedWrite.Committed(emptyList(), false)
            }
            override suspend fun revokeDelegation(row: JsonObject, mutationId: String): TypedWrite {
                grants.removeAll { it["id"] == row["id"] }
                return TypedWrite.Committed(emptyList(), false)
            }
        }

        /** What the owner session on the machine writes after applying (owner-written status). */
        fun applied(edition: AgentEdition) {
            statuses += JsonObject(mapOf("id" to JsonPrimitive(UUID.randomUUID().toString()), "owner_id" to JsonPrimitive(owner),
                "agent_id" to JsonPrimitive(edition.agentId), "created_by_actor_id" to JsonPrimitive(owner), "created_at" to JsonPrimitive(now()),
                "payload" to JsonObject(linkedMapOf("schema" to JsonPrimitive(AgentStatus.SCHEMA), "agent_id" to JsonPrimitive(edition.agentId),
                    "machine_binding_id" to JsonPrimitive(edition.machineBindingId), "requested_edition_id" to JsonPrimitive(edition.id),
                    "requested_revision_no" to JsonPrimitive(edition.revisionNo), "applied_edition_id" to JsonPrimitive(edition.id),
                    "applied_revision_no" to JsonPrimitive(edition.revisionNo), "state" to JsonPrimitive("applied"), "reason" to JsonPrimitive(""),
                    "agent_npub" to JsonPrimitive("")))))
        }

        fun offer(binding: String) {
            offers += JsonObject(mapOf("id" to JsonPrimitive(UUID.randomUUID().toString()), "owner_id" to JsonPrimitive(owner), "binding_id" to JsonPrimitive(binding),
                "created_by_actor_id" to JsonPrimitive(owner), "created_at" to JsonPrimitive(now()),
                "payload" to JsonObject(linkedMapOf("schema" to JsonPrimitive(AgentMachineOffer.SCHEMA), "binding_id" to JsonPrimitive(binding),
                    "label" to JsonPrimitive("Mac mini"), "offered" to JsonPrimitive(true),
                    "model_ids" to kotlinx.serialization.json.JsonArray(models.map { JsonPrimitive(it) }), "models_reported_at" to JsonPrimitive("2026-12-20T00:00:00Z")))))
        }

        /** A row written straight to the table by [actor] (another device), as NStack would store it. */
        fun write(edition: AgentEdition, actor: String) {
            editions += JsonObject(edition.rowData() + mapOf("id" to JsonPrimitive(edition.id), "created_by_actor_id" to JsonPrimitive(actor),
                "created_at" to JsonPrimitive(now()), "row_version" to JsonPrimitive("1")))
        }
    }

    /** Runs posted background jobs only when the test drains them, so each step is observable. */
    private class StepScheduler : SyncScheduler {
        val posted = java.util.concurrent.ConcurrentLinkedDeque<SyncEngine.Work>()
        override val status = MutableStateFlow(SyncSnapshot())
        override suspend fun snapshot() = status.value
        override suspend fun enqueue(key: String, priority: SyncPriority, force: Boolean, delayMillis: Long?, work: SyncEngine.Work) { posted += work }
        override suspend fun enqueueRead(key: String, priority: SyncPriority, force: Boolean, delayMillis: Long?, work: SyncEngine.Work) { posted += work }
        override suspend fun recovered(key: String) {}
        override fun post(key: String, priority: SyncPriority, force: Boolean, delayMillis: Long?, work: SyncEngine.Work) { posted += work }
        override suspend fun cancel(key: String) {}
        override suspend fun cancelPrefix(prefix: String) {}
        override suspend fun cancelAll() {}
        override suspend fun waitUntilIdle() {}
        override suspend fun failureCount(key: String) = 0
        override suspend fun <T> perform(key: String, priority: SyncPriority, work: suspend () -> T): T = work()
        /** Runs every posted job; a retry is expected, anything else fails the test. */
        fun drain() = runBlocking {
            while (true) {
                val work = posted.pollFirst() ?: break
                try { work.run() } catch (_: studio.otherstuff.ambulando.core.agentconfig.AgentConfigRetryException) {}
            }
        }
    }

    private class Device(val host: RemoteAgentsHost, val scheduler: StepScheduler, val store: LocalStore, val workspace: String)

    private fun device(store: LocalStore, server: Server, actor: String, npub: String): Device {
        val boundary = WorkspaceBoundary("https://sb4.example", npub, app, server.workspace)
        val scheduler = StepScheduler()
        val sync = AgentConfigSync(store, scheduler, boundary.id, server.workspace, AgentConfigStore.key(boundary), npub, { server.remote(actor, npub) })
        return Device(RemoteAgentsHost(sync, boundary, npub, actor == owner), scheduler, store, server.workspace)
    }

    /** The same composition AgentsScreen uses for the remote section and its dialogs, observing local state only. */
    @Composable private fun Screen(d: Device, backups: List<RemoteAgentBackupTarget>) {
        val snapshot by remember(d) { d.store.liveQuery(ScreenInvalidation.agents(d.workspace)) { d.host.sync.snapshot() } }.collectAsState(null)
        var form by remember { mutableStateOf<Pair<RemoteAgent?, RemoteAgentForm>?>(null) }
        var delegates by remember { mutableStateOf(false) }
        AmbulandoTheme {
            LazyColumn(Modifier.testTag("remote.screen")) {
                remoteAgentsSection(snapshot, d.host.localOwner, open = { a -> form = a to RemoteAgentForm.of(a) },
                    create = { form = null to RemoteAgentForm() }, delegates = { delegates = true })
            }
            val snap = snapshot
            if (snap != null) {
                form?.let { (agent, f) ->
                    RemoteAgentEditor(d.host, snap, agent, f, people, backups, close = { form = null }, copy = { a -> form = null to RemoteAgentForm.copyOf(a) })
                }
                if (delegates) RemoteAgentDelegates(d.host, snap, people) { delegates = false }
            }
        }
    }

    private fun shoot(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        val resolver = instrumentation.targetContext.contentResolver
        instrumentation.uiAutomation.takeScreenshot()?.let { image ->
            val file = "remote-agents-$name.png"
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

    private fun waitText(text: String, substring: Boolean = true) = try {
        compose.waitUntil(10_000) { compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty() }
    } catch (e: Throwable) { shoot("failed-waiting-for-" + text.filter { it.isLetterOrDigit() }.take(30)); throw e }

    /** Dialog content scrolls; bring the item into view before tapping it. */
    private fun tapInDialog(text: String) {
        // Swipe the dialog as a person would until the item is on screen, then tap it.
        // Chips also sit in horizontally scrolling rows, which performScrollTo moves.
        var swipes = 0
        while (swipes++ < 8) {
            runCatching { compose.onNodeWithText(text).performScrollTo() }
            if (compose.onNodeWithText(text).isDisplayed()) break
            compose.onNodeWithTag("agents.remote.editor").performTouchInput { swipeUp() }
            compose.waitForIdle()
        }
        compose.onNodeWithText(text).performClick()
    }

    /** Taps a dialog action whose save runs in a UI coroutine, waits for its background job, then runs it. */
    private fun tapAndSync(tag: String, d: Device) {
        compose.onNodeWithTag(tag).performClick()
        compose.waitUntil(10_000) { d.scheduler.posted.isNotEmpty() }
        d.scheduler.drain()
        compose.waitForIdle()
    }

    /** Each chip in the rows lies wholly within its row's width: nothing is clipped or reachable only by scrolling. */
    private fun chipsInside(vararg rows: String) = rows.forEach { tag ->
        val row = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        val chips = row.children
        assertTrue("$tag has choices", chips.isNotEmpty())
        chips.forEach { c ->
            assertTrue("$tag chip ${c.boundsInRoot} inside ${row.boundsInRoot}",
                c.boundsInRoot.left >= row.boundsInRoot.left - 1f && c.boundsInRoot.right <= row.boundsInRoot.right + 1f)
        }
    }

    private fun snapshot(d: Device): AgentConfigSnapshot = runBlocking { d.host.sync.snapshot() }

    @Test fun beforeStorage7OnlyTheOwnerSeesWhyAndTheBundledProfileIsTheReviewedRelease() {
        // The APK carries the reviewed release-7 profile, verified by digest on this device.
        assertEquals(studio.otherstuff.ambulando.core.agentconfig.AgentConfigProfile(7, "2ab2003e2a4ec6eca74598be63bf9f889925e124aa3c52f420fb3e6860a163f9"),
            studio.otherstuff.ambulando.core.agentconfig.AgentConfigProfile.bundled)
        LocalStore(File(root, "preinstall")).use { store ->
            val server = Server(home, machine).apply { availability = AgentConfigAvailability.NeedsSchemaUpdate }
            val pete = device(store, server, owner, ownerNpub)
            val rickDevice = device(store, Server(spare, spareMachine).apply { availability = AgentConfigAvailability.NeedsSchemaUpdate }, rick, rickNpub)
            var who by mutableStateOf(pete)
            compose.setContent { androidx.compose.runtime.key(who) { Screen(who, emptyList()) } }
            pete.host.sync.refresh(SyncPriority.USER)
            pete.scheduler.drain()
            waitText("needs the agent settings schema update")
            compose.onNodeWithTag("agents.remote.create").assertIsNotEnabled()
            assertTrue(server.editions.isEmpty() && server.grants.isEmpty())   // nothing written before install
            shoot("preinstall-owner")
            // A member who isn't the owner sees no agent section and no note.
            who = rickDevice
            rickDevice.host.sync.refresh(SyncPriority.USER)
            rickDevice.scheduler.drain()
            compose.waitForIdle()
            assertTrue(compose.onAllNodes(hasText("Set up from here")).fetchSemanticsNodes().isEmpty())
            assertTrue(compose.onAllNodes(hasText("schema update", substring = true)).fetchSemanticsNodes().isEmpty())
            shoot("preinstall-member")
        }
    }

    @Test fun ownerCreatesEditsBacksUpPromotesCopiesAndGrants() {
        LocalStore(File(root, "owner")).use { store ->
            val homeServer = Server(home, machine)
            val spareServer = Server(spare, spareMachine)
            val d = device(store, homeServer, owner, ownerNpub)
            val backupDevice = device(store, spareServer, owner, ownerNpub)
            val target = RemoteAgentBackupTarget("Spare workspace", backupDevice.host.sync)
            var showing by mutableStateOf(d)
            compose.setContent { Screen(showing, if (showing === d) listOf(target) else emptyList()) }
            d.host.sync.refresh(); d.scheduler.drain(); backupDevice.host.sync.refresh(); backupDevice.scheduler.drain()
            waitText("Create agent on a machine")
            shoot("01-owner-section")

            // Create: only the models the machine reports for the chosen harness are offered.
            compose.onNodeWithTag("agents.remote.create").performClick()
            compose.onNodeWithTag("agents.remote.name").performTextInput("Researcher")
            tapInDialog("Mac mini")
            tapInDialog("claude-opus-5-5")
            assertTrue(compose.onAllNodes(hasText("gpt", substring = true)).fetchSemanticsNodes().isEmpty())
            // Creating is not the approval: the machine owner approves setup there.
            compose.onNodeWithTag("agents.remote.approval").assertTextEquals("The machine owner approves setup on the selected machine. Files, memory and keys stay there.")
            assertTrue(compose.onAllNodes(hasText("Saving is your approval", substring = true)).fetchSemanticsNodes().isEmpty())
            // Every harness, model and machine choice wraps inside the dialog instead of running off its edge.
            chipsInside("agents.remote.machine", "agents.remote.harness", "agents.remote.model", "agents.remote.internet")
            shoot("02-create-form")
            compose.onNodeWithTag("agents.remote.save").performClick()
            waitText("Saved here, not sent")
            shoot("03-saved-locally")
            compose.waitUntil(10_000) { d.scheduler.posted.isNotEmpty() }
            d.scheduler.drain()
            waitText("Waiting for the machine")
            val created = snapshot(d).agents().single()
            assertEquals(1, created.requested!!.revisionNo)
            homeServer.applied(created.requested!!)
            d.host.sync.refresh(); d.scheduler.drain()
            waitText("Applied revision 1")
            shoot("04-applied")

            // Edit as owner: revision 2 based on revision 1.
            compose.onNodeWithTag("agents.remote.row").performClick()
            compose.onNodeWithTag("agents.remote.name").performTextClearance()
            compose.onNodeWithTag("agents.remote.approval").assertTextContains("Saving is your approval", substring = true)   // an authorised edit
            compose.onNodeWithTag("agents.remote.name").performTextInput("Researcher Two")
            tapAndSync("agents.remote.save", d)
            waitText("Requested revision 2")
            val rev2 = snapshot(d).agents().single().requested!!
            assertEquals(created.requested!!.id, rev2.baseEditionId)

            // Stale sibling: another device saved revision 3 on the same base first; the owner's save wins it.
            homeServer.write(rev2.copy(id = UUID.randomUUID().toString(), revisionNo = 3, kind = AgentEditionKind.EDIT, baseEditionId = rev2.id,
                settings = rev2.settings.copy(name = "Rick's rename")), rick)
            homeServer.grants.clear()
            runBlocking { d.host.sync.grant(rick) }; d.scheduler.drain()
            homeServer.write(rev2.copy(id = UUID.randomUUID().toString(), revisionNo = 3, kind = AgentEditionKind.EDIT, baseEditionId = rev2.id,
                settings = rev2.settings.copy(name = "Owner's rename")), owner)
            d.host.sync.refresh(); d.scheduler.drain()
            waitText("1 superseded")
            assertEquals("Owner's rename", snapshot(d).agents().single().name)
            compose.onNodeWithTag("agents.remote.row").performClick()
            compose.onNodeWithTag("agents.remote.superseded").assertExists()
            shoot("05-superseded")

            // Backup into the spare workspace, then refresh it.
            tapInDialog("Spare workspace")
            try { compose.waitUntil(10_000) { backupDevice.scheduler.posted.isNotEmpty() } } catch (e: Throwable) {
                shoot("failed-backup")
                val problems = compose.onAllNodes(hasTestTag("agents.remote.problem")).fetchSemanticsNodes()
                    .map { it.config.getOrNull(SemanticsProperties.Text)?.joinToString() }
                throw AssertionError("backup not queued; editor says $problems; spare pending ${snapshot(backupDevice).pending}", e)
            }
            backupDevice.scheduler.drain()
            val backup = snapshot(backupDevice).agents().single()
            assertTrue(backup.isBackupOnly)
            assertEquals(1, backup.head!!.revisionNo)

            // Copy: the same portable settings for a new agent, with a new machine and model to choose.
            compose.onNodeWithTag("agents.remote.row").performClick()
            compose.onNodeWithText("Copy to another machine").performClick()
            waitText("Copy of Owner's rename")
            shoot("06-copy-form")
            compose.onNodeWithText("Close").performClick()

            // Chief of Staff grants are owner only, and listed.
            compose.onNodeWithTag("agents.remote.delegates").performClick()
            waitText("Remove")
            shoot("07-chief-of-staff")
            compose.onNodeWithText("Done").performClick()

            // In the spare workspace the backup is passive until its owner promotes it on a machine there.
            compose.runOnIdle { showing = backupDevice }
            waitText("Backup of an agent based in another workspace")
            compose.onNodeWithTag("agents.remote.row").performClick()
            tapInDialog("MacBook Pro")
            shoot("08-promote")
            tapAndSync("agents.remote.promote", backupDevice)
            val promoted = snapshot(backupDevice).agents().single()
            assertEquals(AgentEditionKind.PROMOTE, promoted.root!!.kind)
            assertEquals(spare, promoted.root!!.homeWorkspaceId)
            assertEquals(spareMachine, promoted.root!!.machineBindingId)
            waitText("Requested revision 2")
            shoot("09-promoted")
        }
    }

    @Test fun aChiefOfStaffEditsWithinTheOwnersLimitsAndKeepsAppliedWorkAfterRevocation() {
        LocalStore(File(root, "rick")).use { store ->
            val server = Server(home, machine)
            server.offer(machine)
            val ownerStore = LocalStore(File(root, "pete"))
            try {
                val pete = device(ownerStore, server, owner, ownerNpub)
                pete.host.sync.refresh(); pete.scheduler.drain()
                runBlocking { pete.host.sync.create(studio.otherstuff.ambulando.core.agentconfig.AgentSettings("Researcher",
                    studio.otherstuff.ambulando.core.agentconfig.AgentHarness.CLAUDE_CODE, "claude-opus-5-5", listOf(ownerNpub),
                    studio.otherstuff.ambulando.core.agentconfig.AgentInternet.OFF, emptyList(), "1"), server.machines.single()) }
                pete.scheduler.drain()
                runBlocking { pete.host.sync.grant(rick) }
            } finally { ownerStore.close() }
            val d = device(store, server, rick, rickNpub)
            compose.setContent { Screen(d, emptyList()) }
            d.host.sync.refresh(); d.scheduler.drain()
            waitText("Researcher")
            // No Chief of Staff management for a delegate.
            assertTrue(compose.onAllNodes(hasTestTag("agents.remote.delegates")).fetchSemanticsNodes().isEmpty())

            // Widening is refused in the editor; a narrow edit is sent.
            compose.onNodeWithTag("agents.remote.row").performClick()
            tapInDialog("Always")
            waitText("Only the workspace owner can add folders, internet access or instructors.")
            compose.onNodeWithTag("agents.remote.save").assertIsNotEnabled()
            shoot("10-delegate-widening-refused")
            tapInDialog("Off")
            compose.onNodeWithTag("agents.remote.name").performTextClearance()
            compose.onNodeWithTag("agents.remote.name").performTextInput("Researcher (Rick)")
            tapAndSync("agents.remote.save", d)
            val applied = snapshot(d).agents().single().requested!!
            assertEquals(2, applied.revisionNo)
            server.applied(applied)

            // A further edit is queued; then the owner revokes. Nothing rolls back; the queued edit is rejected.
            d.host.sync.refresh(); d.scheduler.drain()
            compose.onNodeWithTag("agents.remote.row").performClick()
            compose.onNodeWithTag("agents.remote.name").performTextClearance()
            compose.onNodeWithTag("agents.remote.name").performTextInput("After revocation")
            server.grants.clear()
            server.editions.size.let { before ->
                tapAndSync("agents.remote.save", d)
                assertEquals(before, server.editions.size)
            }
            // Without the grant NStack returns nothing to Rick; his unsent save stays visible, rejected, to discard.
            assertEquals(PendingAgentEdition.PendingState.FAILED, snapshot(d).agents().single().pending?.state)
            waitText("Not saved: you can't edit these agents")
            compose.onNodeWithTag("agents.remote.create").assertIsNotEnabled()
            shoot("11-delegate-after-revocation")
            // The owner still sees revision 2 (Rick's, applied) as requested: no rollback.
            val ownerView = LocalStore(File(root, "pete2")).use { s ->
                val pete = device(s, server, owner, ownerNpub)
                pete.host.sync.refresh(); pete.scheduler.drain()
                snapshot(pete).agents().single()
            }
            assertEquals(applied.id, ownerView.requested!!.id)
            assertEquals(3, ownerView.nextRevisionNo)
        }
    }
}
