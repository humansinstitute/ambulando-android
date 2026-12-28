package studio.otherstuff.ambulando.core.inbox

import kotlinx.coroutines.runBlocking
import studio.otherstuff.ambulando.core.sync.selectedChief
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


    private val selected = studio.otherstuff.ambulando.core.transport.MemberRecord(wsA, "a-cos", brickNpub, "agent", "Brick")

    @Test fun queuedCaptureCannotFollowAReplacement() {
        assertThrows(PersonalInboxValidationException::class.java) { PersonalInboxProtocol.verifyRecipient("{}", null) }
        val pinned = PersonalInboxProtocol.pinRecipient("{}", brickNpub)
        PersonalInboxProtocol.verifyRecipient(pinned, brickNpub)
        assertThrows(PersonalInboxValidationException::class.java) { PersonalInboxProtocol.verifyRecipient(pinned, null) }
        assertThrows(PersonalInboxValidationException::class.java) { PersonalInboxProtocol.verifyRecipient(pinned, rickNpub) }
        assertThrows(PersonalInboxValidationException::class.java) { PersonalInboxProtocol.verifyRecipient("{}", rickNpub) }
    }

    @Test fun legacyMirrorNeverSelectsAnAgent() {
        assertFalse(PersonalInboxChiefOfStaff.derive(wsA, null, binding(rickNpub)).isAssigned)
        assertFalse(PersonalInboxChiefOfStaff.derive(wsB, selected, binding(rickNpub)).isAssigned)
        assertFalse(PersonalInboxChiefOfStaff.derive(wsA, selected.copy(kind = "person"), null).isAssigned)
    }

    @Test fun onlyMatchingAgentInheritsConnection() {
        val choice = PersonalInboxChiefOfStaff.derive(wsA, selected, binding(rickNpub, runtime = "cloud"))
        assertEquals(brickNpub, choice.npub)
        assertNull(choice.runtimeKind)
        assertEquals("cloud", PersonalInboxChiefOfStaff.derive(wsA, selected, binding(brickNpub, runtime = "cloud")).runtimeKind)
    }

    @Test fun clearPendingAndFailedSyncDisableRouting() {
        fun state(value: String) = studio.otherstuff.ambulando.core.sync.AttentionPreferenceState(
            kotlinx.serialization.json.buildJsonObject { put("value", kotlinx.serialization.json.JsonPrimitive(value)) }, ready = true)
        assertEquals(brickNpub, state(brickNpub).selectedChief())
        assertNull(state("").selectedChief())
        assertNull(state(brickNpub).copy(pending = state("").row).selectedChief())
        assertNull(state(brickNpub).copy(message = "offline").selectedChief())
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
            assertEquals(rickNpub, cached?.assignedNpub)

            // Switching workspace or connection never reads Rick's assignment.
            assertNull(ChiefOfStaffStore.loadAssignment(reopened, "conn1", wsB, ownerNpub, appNpub))
            assertNull(ChiefOfStaffStore.loadAssignment(reopened, "conn2", wsA, ownerNpub, appNpub))

            // Reassignment rewrites the cache for workspace topics.
            ChiefOfStaffStore.saveAssignment(reopened, "conn1", wsA, appNpub, assignment(agent = brickNpub, name = "Brick", revision = 3))

            // Access loss clears it: unknown, so existing Inbox state is kept rather than unassigned.
            ChiefOfStaffStore.clearAssignment(reopened, "conn1", wsA, appNpub)
            assertNull(ChiefOfStaffStore.loadAssignment(reopened, "conn1", wsA, ownerNpub, appNpub))
            reopened.close()
        } finally {
            dir.deleteRecursively()
        }
    }
}
