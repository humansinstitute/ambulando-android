package studio.otherstuff.ambulando.core.transport

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.support.*

class SelfChannelAccessTest {
    private val w = Fixtures.WORKSPACE_ID
    private val c = "22222222-2222-2222-2222-222222222222"
    private val s = "33333333-3333-3333-3333-333333333333"
    private fun channel(human: String, workspace: String = w, kind: String = "dm", participants: List<String> = listOf(human)) = ChannelRecord.parse(jsonObjectOf(
        "id" to c, "workspace_id" to workspace, "scope_id" to s, "kind" to kind, "name" to "Note to self", "participant_npubs" to participants))
    @Test fun neverUsesNameAsPersonalAuthority() {
        assertTrue(SelfChannelAccess.isSelf(channel("alice"), w, "alice"))
        assertFalse(SelfChannelAccess.isSelf(channel("bob"), w, "alice"))
        assertFalse(SelfChannelAccess.isSelf(channel("alice", kind = "public"), w, "alice"))
        assertFalse(SelfChannelAccess.isSelf(channel("alice", participants = listOf("alice", "bob")), w, "alice"))
        assertFalse(SelfChannelAccess.isSelf(channel("alice"), "66666666-6666-6666-6666-666666666666", "alice"))
        assertFalse(SelfChannelAccess.isSelf(channel("alice").copy(accessRemoved = true), w, "alice"))
    }
    @Test fun humanVerificationRejectsBotOwnerAndWrongWorkspace() {
        fun me(npub: String, kind: String = "human", workspace: String = w) = jsonObjectOf("actor" to mapOf("npub" to npub, "kind" to kind), "identity" to mapOf("workspace_id" to workspace))
        SelfChannelAccess.requireHuman(me("alice"), "alice", w)
        for (row in listOf(me("bot", "agent"), me("owner"), me("alice", workspace = "other"))) {
            try { SelfChannelAccess.requireHuman(row, "alice", w); fail() } catch (_: IllegalArgumentException) { }
        }
        for (state in listOf("archived", "deleted", "unavailable")) {
            assertFalse(SelfChannelAccess.isSelf(channel("alice").copy(raw = JsonObject(channel("alice").raw + ("record_state" to JsonPrimitive(state)))), w, "alice"))
        }
        assertFalse(SelfChannelAccess.active(jsonObjectOf("archived_at" to "2026-01-01")))
        assertFalse(SelfChannelAccess.active(jsonObjectOf("deleted_at" to "2026-01-01")))
    }
}
