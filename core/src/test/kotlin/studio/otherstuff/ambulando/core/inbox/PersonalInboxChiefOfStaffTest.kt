package studio.otherstuff.ambulando.core.inbox

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffAssignment
import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffRuntimeBinding
import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffStore
import studio.otherstuff.ambulando.core.nostr.Bech32
import studio.otherstuff.ambulando.core.store.LocalStore
import java.io.File
import java.nio.file.Files

/** One Chief of Staff per user per workspace: Settings assigns it, the Inbox derives it and never asks again. */
class PersonalInboxChiefOfStaffTest {
    private val wsA = "11111111-1111-4111-8111-111111111111"
    private val wsB = "22222222-2222-4222-8222-222222222222"
    private val ownerNpub = Bech32.encode("npub", ByteArray(32) { 1 })
    private val rickNpub = Bech32.encode("npub", ByteArray(32) { 2 })
    private val brickNpub = Bech32.encode("npub", ByteArray(32) { 3 })
    private val appNpub = Bech32.encode("npub", ByteArray(32) { 4 })

    private fun assignment(ws: String = wsA, agent: String? = rickNpub, name: String? = "Rick", revision: Int = 2, runtime: ChiefOfStaffRuntimeBinding? = null) =
        ChiefOfStaffAssignment(
            ws, ownerNpub, appNpub, revision, agent?.let { "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2" }, agent, name, null,
            "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1", ownerNpub, "2026-11-28T00:34:59.188Z", runtime,
        )

    private fun binding(cos: String?, name: String? = null, runtime: String? = null, ws: String = wsA) = PersonalInboxBinding(
        "b1", ws, "c1", "a-owner", ownerNpub, "s1", cos?.let { "a-cos" }, cos, name, if (cos != null) 1L else 0L, runtime,
        "processing-inbox.v1", 1, if (cos != null) "active" else "unassigned", 1L,
    )

    private val autopilot = ChiefOfStaffRuntimeBinding("https://autopilot.invalid", "pipe", ownerNpub, wsA, "sub")

    // Pete's report: Settings shows Rick assigned; Inbox had no binding at all and asked to assign.
    @Test fun preexistingSettingsAssignmentAppearsInInboxWithoutBindingOrSelection() {
        val cos = PersonalInboxChiefOfStaff.derive(wsA, assignment(), binding = null)
        assertTrue(cos.isAssigned)
        assertEquals(rickNpub, cos.npub)
        assertEquals("Rick", cos.displayName)
        assertTrue("must provision/reconcile the binding from the assignment", cos.reconcile)
        assertTrue(cos.fromWorkspaceAssignment)
        assertNull("no runtime chosen yet: a connection problem, not an assignment", cos.runtimeKind)
    }

    @Test fun assignmentWithAutopilotBindingDerivesAutopilotAndNeverInventsARuntime() {
        assertEquals("autopilot", PersonalInboxChiefOfStaff.derive(wsA, assignment(runtime = autopilot), null).runtimeKind)
        assertNull(PersonalInboxChiefOfStaff.derive(wsA, assignment(runtime = null), null).runtimeKind)
        // An existing runtime for the same agent is preserved.
        assertEquals("cloud", PersonalInboxChiefOfStaff.derive(wsA, assignment(), binding(rickNpub, "Rick", "cloud")).runtimeKind)
    }

    @Test fun legacyConflictingBindingIsReconciledToTheWorkspaceAssignment() {
        val legacy = binding(brickNpub, "Brick", "cloud")
        val cos = PersonalInboxChiefOfStaff.derive(wsA, assignment(), legacy)
        assertEquals(rickNpub, cos.npub)
        assertEquals("Rick", cos.displayName)
        assertTrue(cos.reconcile)
        assertNull("another agent's runtime must not carry over", cos.runtimeKind)
    }

    @Test fun unknownAssignmentLeavesExistingInboxStateAloneAndNeverUnassigns() {
        val existing = binding(rickNpub, "Rick", "autopilot")
        val cos = PersonalInboxChiefOfStaff.derive(wsA, null, existing)
        assertEquals(rickNpub, cos.npub)
        assertEquals("autopilot", cos.runtimeKind)
        assertFalse("a cache miss must not rewrite or unassign anything", cos.reconcile)
        assertFalse(PersonalInboxChiefOfStaff.derive(wsA, null, null).isAssigned)
    }

    @Test fun anotherWorkspacesAssignmentIsIgnored() {
        val stale = assignment(ws = wsB, agent = brickNpub, name = "Brick")
        val cos = PersonalInboxChiefOfStaff.derive(wsA, stale, binding(rickNpub, "Rick", "autopilot"))
        assertEquals(rickNpub, cos.npub)
        assertFalse(cos.fromWorkspaceAssignment)
        assertFalse(cos.reconcile)
    }

    @Test fun explicitUnassignmentInSettingsUnassignsTheInbox() {
        val cos = PersonalInboxChiefOfStaff.derive(wsA, assignment(agent = null, name = null), binding(rickNpub, "Rick", "autopilot"))
        assertFalse(cos.isAssigned)
        assertTrue(cos.reconcile)
    }

    @Test fun reassignmentSwitchesTheInboxToTheNewAgentAndDropsTheOldRuntime() {
        val before = PersonalInboxChiefOfStaff.derive(wsA, assignment(runtime = autopilot), binding(rickNpub, "Rick", "autopilot"))
        assertEquals("autopilot", before.runtimeKind)
        val after = PersonalInboxChiefOfStaff.derive(wsA, assignment(agent = brickNpub, name = "Brick", revision = 3), binding(rickNpub, "Rick", "autopilot"))
        assertEquals(brickNpub, after.npub)
        assertEquals("Brick", after.displayName)
        assertNull(after.runtimeKind)
        assertTrue(after.reconcile)
    }

    // Offline + cold start: the assignment cache alone (no network, no binding) is enough.
    @Test fun cachedAssignmentSurvivesRelaunchAndIsIsolatedPerWorkspaceAndConnection() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("cos-derive").toFile()
        val db = File(dir, "partition.sqlite")
        try {
            val first = LocalStore(db)
            ChiefOfStaffStore.saveAssignment(first, "conn1", wsA, appNpub, assignment())
            first.close()

            val reopened = LocalStore(db)
            val cached = ChiefOfStaffStore.loadAssignment(reopened, "conn1", wsA, ownerNpub, appNpub)
            assertEquals(rickNpub, PersonalInboxChiefOfStaff.derive(wsA, cached, null).npub)

            // Switching workspace or connection never reads Rick's assignment.
            assertNull(ChiefOfStaffStore.loadAssignment(reopened, "conn1", wsB, ownerNpub, appNpub))
            assertNull(ChiefOfStaffStore.loadAssignment(reopened, "conn2", wsA, ownerNpub, appNpub))
            assertFalse(PersonalInboxChiefOfStaff.derive(wsB, ChiefOfStaffStore.loadAssignment(reopened, "conn1", wsB, ownerNpub, appNpub), null).isAssigned)

            // Reassignment rewrites the cache; the Inbox follows it on the next derivation.
            ChiefOfStaffStore.saveAssignment(reopened, "conn1", wsA, appNpub, assignment(agent = brickNpub, name = "Brick", revision = 3))
            assertEquals(brickNpub, PersonalInboxChiefOfStaff.derive(wsA, ChiefOfStaffStore.loadAssignment(reopened, "conn1", wsA, ownerNpub, appNpub), null).npub)

            // Access loss clears it: unknown, so existing Inbox state is kept rather than unassigned.
            ChiefOfStaffStore.clearAssignment(reopened, "conn1", wsA, appNpub)
            val afterClear = PersonalInboxChiefOfStaff.derive(wsA, ChiefOfStaffStore.loadAssignment(reopened, "conn1", wsA, ownerNpub, appNpub), null)
            assertFalse(afterClear.reconcile)
            reopened.close()
        } finally {
            dir.deleteRecursively()
        }
    }
}
