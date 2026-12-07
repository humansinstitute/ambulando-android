package studio.otherstuff.ambulando.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.inbox.PersonalInboxKeys
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.upsertPersonalInboxRow
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.transport.jsonObjectOf
import java.nio.file.Files

/** The chat icon opens the confirmed CoS conversation only from the Inbox still in front of the same boundary. */
class PersonalInboxChatHandoffTest {
    private val workspace = "5a000000-0000-4000-8000-000000000001"
    private val keys = PersonalInboxKeys.of(workspace, SampleIds.APP, SampleIds.ANA)
    private val capture = "11111111-1111-4111-8111-111111111111"
    private val dmChannel = "22222222-2222-4222-8222-222222222222"
    private val dmThread = "33333333-3333-4333-8333-333333333333"

    private fun store(disposition: String, handoffStatus: String?, actionKind: String = "send_cos_dm_thread") = runBlocking {
        LocalStore(Files.createTempDirectory("inbox-chat-handoff").toFile()).also { store ->
            store.writer.upsertPersonalInboxRow(workspace, "capture_items", jsonObjectOf(
                "id" to capture, "container_id" to keys.channelId, "source_message_id" to "44444444-4444-4444-8444-444444444444",
                "source_thread_id" to "55555555-5555-4555-8555-555555555555", "source_row_version" to "1",
                "captured_at" to "2026-12-01T08:00:00Z", "processing_generation" to "1", "disposition" to disposition,
                "processed_at" to if (disposition == "processed") "2026-12-01T08:05:00Z" else null, "row_version" to "2"))
            if (handoffStatus != null) store.writer.upsertPersonalInboxRow(workspace, "capture_handoffs", jsonObjectOf(
                "id" to "66666666-6666-4666-8666-666666666666", "container_id" to keys.channelId, "capture_item_id" to capture,
                "selection_id" to "77777777-7777-4777-8777-777777777777", "operation_id" to "op-1", "action_kind" to actionKind,
                "status" to handoffStatus, "destination_channel_id" to dmChannel, "destination_thread_id" to dmThread,
                "destination_label" to "Chief of Staff DM", "row_version" to "1"))
        }
    }

    private fun open(store: LocalStore, current: Boolean): List<Pair<String, String?>> = runBlocking {
        val opened = mutableListOf<Pair<String, String?>>()
        openConfirmedChatHandoff(store, keys, capture, { current }) { c, t -> opened += c to t }
        opened
    }

    @Test fun confirmedHandoffOpensTheNewCosThreadOnlyWhileStillInFront() {
        val confirmed = store("processed", "confirmed")
        assertEquals(listOf(dmChannel to dmThread), open(confirmed, current = true))
        assertEquals(emptyList<Pair<String, String?>>(), open(confirmed, current = false))
        confirmed.close()
    }

    @Test fun uncertainOrNonChatOutcomesNeverNavigate() {
        for (s in listOf(store("active", null), store("active", "pending"), store("processed", "confirmed", actionKind = "send_channel_message"))) {
            assertEquals(emptyList<Pair<String, String?>>(), open(s, current = true))
            s.close()
        }
    }
}
