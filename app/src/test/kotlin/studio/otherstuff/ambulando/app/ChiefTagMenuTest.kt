package studio.otherstuff.ambulando.app
import studio.otherstuff.ambulando.core.store.*

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.*
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import studio.otherstuff.ambulando.app.ui.nav.*
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.nostr.Bech32
import studio.otherstuff.ambulando.core.sample.SampleTower
import studio.otherstuff.ambulando.core.transport.*
import java.io.File
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ChiefTagMenuTest {
    @get:Rule val compose = createComposeRule()
    private class Memory : VaultSecretStore {
        private var data: ByteArray? = null
        override fun read() = data?.copyOf()
        override fun write(bytes: ByteArray) { data = bytes.copyOf() }
    }
    @Test fun menuUsesResolvedProfileAndHidesForMissingAssignmentAndInheritedMessage() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val root = Files.createTempDirectory("chief-menu-ui").toFile()
        val base = RuntimeEnvironment.getApplication() as Context
        val context = object : ContextWrapper(base) { override fun getCacheDir() = File(root, "cache").also { it.mkdirs() } }
        val identity = IdentityService(File(root, "vault"), Memory())
        val npub = runBlocking { identity.importIdentity(Bech32.encode("nsec", ByteArray(32) { 29 }), "123456").npub!! }
        val tower = SampleTower(File(root, "tower")).also { it.prepare(npub) }
        lateinit var model: AppModel
        compose.runOnUiThread { model = AppModel(AppEnvironment.Sample(context), context, AppSessionDependencies(identity, tower, tower.events), restoreInteractiveIdentity = false) }
        try {
            compose.waitUntil(30_000) { model.active?.validated == true }
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == studio.otherstuff.ambulando.core.sample.SampleIds.STUDIO }) }
            compose.waitUntil(10_000) { model.workspace?.id == studio.otherstuff.ambulando.core.sample.SampleIds.STUDIO && model.active?.validated == true }
            runBlocking { model.sharedEngine.waitUntilIdle() }
            // Freeze background assignment refreshes; this fixture tests menu state, not transport.
            compose.runOnUiThread { (AppModel::class.java.getDeclaredField("viewModelScope").apply { isAccessible = true }.get(model) as CoroutineScope).cancel() }
            val w = model.workspace!!
            val own = MessageRecord(w.id, "77777777-7777-4777-8777-777777777777", "99999999-9999-4999-8999-999999999999", body = "Original", senderNpub = npub, createdAt = "")
            var message by androidx.compose.runtime.mutableStateOf(own)
            compose.setContent { AmbulandoTheme { CompositionLocalProvider(LocalAppServices provides AppServices(null, {}, {}, {}, { _, _ -> }, unlocked = true, sample = true)) {
                Box(Modifier.fillMaxSize()) { MessageMenu(model, message, message.id, "mock-reference", null, true, "test", "Message actions") }
            } } }
            compose.onNodeWithTag("test.actions").performClick()
            compose.onNodeWithTag("test.menu.tagChiefOfStaff").assertDoesNotExist()
            compose.onNodeWithTag("test.menu.ref").assertTextEquals("Copy reference")
            compose.onNodeWithTag("test.menu.copy").performClick()
            compose.runOnIdle {
                model.chiefOfStaffAssignment = studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffAssignment(
                    workspaceId = w.id, workspaceOwnerNpub = w.ownerNpub ?: npub, appNpub = w.appNpub,
                    assignmentRevision = 1, assignedActorId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2",
                    assignedNpub = Bech32.encode("npub", ByteArray(32) { 91 }), assignedDisplayName = "Nominated agent",
                    previousAssignedNpub = null, updatedByActorId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1", updatedByNpub = npub, updatedAt = "2026-12-01T00:00:00Z")
            }
            compose.onNodeWithTag("test.actions").performClick()
            compose.runOnIdle {
                Assert.assertNotNull("assignment must remain nominated", model.chiefOfStaffAssignment)
                Assert.assertEquals("own message signer", model.connection!!.signerNpub, message.senderNpub)
                Assert.assertEquals("assignment workspace", model.workspace!!.id, model.chiefOfStaffAssignment!!.workspaceId)
                Assert.assertTrue("assigned actor", model.chiefOfStaffAssignment!!.isAssigned)
                Assert.assertTrue("message eligible", canTagChiefMessage(message, model.connection!!.signerNpub))
                Assert.assertEquals("assignment app", model.workspace!!.appNpub, model.chiefOfStaffAssignment!!.appNpub)
            }
            // Even a valid workspace nomination cannot opt a member in.
            compose.onNodeWithTag("test.menu.tagChiefOfStaff").assertDoesNotExist()
            compose.onNodeWithTag("test.menu.copy").performClick()
            val runtime = model.active!!
            val chosen = model.chiefOfStaffAssignment!!.assignedNpub!!
            runBlocking {
                val c = runtime.connection
                runtime.store.writer.replaceMembers(w.id, listOf(studio.otherstuff.ambulando.core.transport.MemberRecord(
                    w.id, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2", chosen, "agent", "Orbit (sample agent)")))
                val key = "ambulando.chief-of-staff.v1:${c.id}:${c.signerNpub}:${w.appNpub}:${w.id}"
                runtime.store.writer.setState(key, """{"ready":true,"row":{"value":"$chosen","row_version":1}}""")
            }
            compose.onNodeWithTag("test.actions").performClick()
            compose.waitUntil(5000) { compose.onAllNodesWithTag("test.menu.tagChiefOfStaff").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Tag: Orbit (sample agent)").assertIsDisplayed()
            compose.onNodeWithTag("test.menu.tagChiefOfStaff").assertHasClickAction()
            compose.onNodeWithTag("test.menu.ref").assertTextEquals("Copy reference")
            compose.onNodeWithTag("test.menu.copy").performClick()
            compose.runOnIdle { message = own.copy(threadId = "original", effectiveThreadId = "branch") }
            compose.onNodeWithTag("test.actions").performClick()
            compose.onNodeWithTag("test.menu.tagChiefOfStaff").assertDoesNotExist()
        } finally {
            compose.runOnUiThread { (AppModel::class.java.getDeclaredField("viewModelScope").apply { isAccessible = true }.get(model) as CoroutineScope).cancel() }
            runBlocking { model.runtimes.close() }; model.sharedEngine.close(); model.catalog.close()
            Dispatchers.resetMain(); root.deleteRecursively()
        }
    }
}
