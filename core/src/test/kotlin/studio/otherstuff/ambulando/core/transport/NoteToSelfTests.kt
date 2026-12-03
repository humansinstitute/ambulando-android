package studio.otherstuff.ambulando.core.transport

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.support.*
import kotlinx.serialization.json.*

class NoteToSelfTests {
    private val w = Fixtures.WORKSPACE_ID
    private val s = Fixtures.SCOPE_A
    private val ch = Fixtures.CHANNEL_1
    private val human = TestKeys.NPUB
    private class Journal : SelfNoteJournal {
        var value = false
        override suspend fun uncertain() = value
        override suspend fun setUncertain(value: Boolean) { this.value = value }
    }
    private fun channel() = mapOf("id" to ch, "workspace_id" to w, "scope_id" to s, "kind" to "dm", "participant_npubs" to listOf(human))
    private fun scope() = mapOf("id" to s, "workspace_id" to w, "kind" to "dm")
    private fun me() = mapOf("actor" to mapOf("npub" to human, "kind" to "human"), "identity" to mapOf("workspace_id" to w))
    private suspend fun api(t: HttpTransport) = TowerAPI(TowerClient(TowerOrigin(Fixtures.ORIGIN), t, makeIdentity()))

    @Test fun completePagedDiscoveryFindsExistingSelfWithoutCreatingOrChoosingByName() = runBlocking {
        val journal = Journal()
        val t = StubTransport { request ->
            val path = pathOf(request.url)
            when {
                path.endsWith("/me") -> 200 to me()
                path.endsWith("/scopes") -> 200 to mapOf("scopes" to listOf(scope()), "next_cursor" to null)
                path.endsWith("/channels") && request.url.contains("cursor=") -> 200 to mapOf("channels" to listOf(channel()), "next_cursor" to null)
                path.endsWith("/channels") -> 200 to mapOf("channels" to listOf(channel() + mapOf("id" to Fixtures.CHANNEL_2, "name" to "Note to self", "participant_npubs" to listOf("other"))), "next_cursor" to "second")
                else -> error("Unexpected create")
            }
        }
        assertEquals(ch, api(t).openSelfConversation(w, Fixtures.APP_NPUB, human, journal) {}.channel.id)
        assertTrue(t.recorded.all { it.method == "GET" })
    }
    @Test fun lostCreateReplyIsRediscoveredAndLaterEntryNeverPostsAgain() = runBlocking {
        val journal = Journal(); var created = false; var posts = 0
        val t = StubTransport { request ->
            when {
                request.method == "POST" -> {
                    assertTrue(journal.value); posts++; created = true
                    throw java.io.IOException("Lost reply after commit")
                }
                pathOf(request.url).endsWith("/me") -> 200 to me()
                pathOf(request.url).endsWith("/scopes") -> 200 to mapOf("scopes" to listOf(scope()))
                else -> 200 to mapOf("channels" to if (created) listOf(channel()) else emptyList<Any>())
            }
        }
        val api = api(t)
        repeat(2) { assertEquals(ch, api.openSelfConversation(w, Fixtures.APP_NPUB, human, journal) {}.channel.id) }
        assertEquals(1, posts); assertFalse(journal.value)
    }
    @Test fun unresolvedCreateDoesNotReplayAfterFreshCompleteDiscovery() = runBlocking {
        val journal = Journal(); var posts = 0
        val t = StubTransport { request ->
            when {
                request.method == "POST" -> { posts++; throw java.io.IOException("Lost response") }
                pathOf(request.url).endsWith("/me") -> 200 to me()
                pathOf(request.url).endsWith("/scopes") -> 200 to mapOf("scopes" to listOf(scope()))
                else -> 200 to mapOf("channels" to emptyList<Any>())
            }
        }
        val api = api(t)
        try { api.openSelfConversation(w, Fixtures.APP_NPUB, human, journal) {}; fail() } catch (_: java.io.IOException) {}
        assertTrue(journal.value)
        try { api.openSelfConversation(w, Fixtures.APP_NPUB, human, journal) {}; fail() } catch (_: IllegalStateException) {}
        assertEquals(1, posts)
    }
    @Test fun changedBoundaryOrIncompleteDiscoveryNeverCreates() = runBlocking {
        for (failDiscovery in listOf(false, true)) {
            var current = true
            val t = StubTransport { request ->
                when {
                    pathOf(request.url).endsWith("/me") -> 200 to me()
                    pathOf(request.url).endsWith("/scopes") -> {
                        if (failDiscovery) throw java.io.IOException("Partial directory")
                        current = false
                        200 to mapOf("scopes" to listOf(scope()))
                    }
                    else -> error("Must not create")
                }
            }
            try { api(t).openSelfConversation(w, Fixtures.APP_NPUB, human, Journal()) { check(current) }; fail() }
            catch (_: IllegalStateException) {} catch (_: java.io.IOException) {}
            assertTrue(t.recorded.all { it.method == "GET" })
        }
    }
}
