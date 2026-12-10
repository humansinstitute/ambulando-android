package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.transport.*
import java.net.URI

/** The NStack Schema screen's model: where the workspace stands on the bundled chain, and the one approval path for each pending update. */
class NStackSchemaTest {
    private val inbox = TypedInboxPackage.bundled(); private val cos = TypedChiefOfStaffPackage.bundled()
    private val v3 = inbox.profiles.single(); private val v4 = cos.profiles.first { it.version == 4L }; private val v5 = cos.profiles.first { it.version == 5L }
    private val deckSha = v3.base.sha256!!
    private val ws = "00000000-0000-4000-8000-000000000001"; private val app = TestKeys.syntheticNpub(0x33)
    private val signer = EventSigner { NostrKeys.sign(it, TestKeys.SECRET_HEX.chunked(2).map { h -> h.toInt(16).toByte() }.toByteArray()) }
    private val origin = TowerOrigin("https://typed.example")

    private inner class Host(var version: Long, var sha: String, var manager: Boolean = true, var status: Int = 200, var code: String? = null) : HttpTransport {
        val calls = mutableListOf<String>(); private var staged: Pair<Long, String>? = null
        private fun reply(status: Int, o: JsonObject) = HttpResponse(status, o.toString().toByteArray())
        override suspend fun send(request: HttpRequest): HttpResponse {
            val path = URI(request.url).path.substringAfter("/apps/$app/"); calls += "${request.method} $path"
            return when {
                request.method == "GET" && path == "capabilities" && status != 200 -> reply(status, if (code == null) jsonObjectOf() else jsonObjectOf("code" to code!!))
                request.method == "GET" && path == "capabilities" -> reply(200, jsonObjectOf("contract" to "app-data-v5", "storage_manifest_version" to version.toString(), "storage_manifest_sha256" to sha, "ready" to true,
                    "tables" to (inbox.tables + cos.tables + "resource_view_states").map { mapOf("name" to it, "binding" to mapOf("state" to "active", "verified" to true)) }))
                request.method == "PUT" && path == "manifest" -> if (!manager) reply(404, jsonObjectOf("code" to "unavailable")) else {
                    val expected = parseJsonObjectOrNull(request.body!!)!!["expected_manifest_version"].toString().toLong()
                    val p = when (expected) { v3.base.version -> 3L to v3.sha256; v4.base.version -> 4L to v4.sha256; else -> 5L to v5.sha256 }
                    staged = p; reply(200, jsonObjectOf("manifest_version" to p.first, "checksum" to p.second, "approved" to false))
                }
                request.method == "POST" && path == "manifest/approve" -> { version = staged!!.first; sha = staged!!.second; reply(200, jsonObjectOf("manifest_version" to version, "checksum" to sha, "approved" to true)) }
                else -> error("unexpected $path")
            }
        }
    }
    private fun reader(h: Host) = NStackSchemaReader(TowerClient(origin, h, signer), ws, app, inbox, cos)
    private fun approval(h: Host) = NStackSchemaApproval(origin, h, signer, ws, app, inbox, cos)

    @Test fun deckBaseOffersTheInboxUpdateFirstAndHoldsTheTopicIndexBehindIt() = runBlocking {
        val s = reader(Host(2, deckSha)).read() as NStackSchemaState.Known
        assertEquals(listOf(2L, 3L, 4L, 5L), s.entries.map { it.version })
        assertEquals(listOf(NStackSchemaStatus.APPLIED_CURRENT, NStackSchemaStatus.PENDING, NStackSchemaStatus.WAITING_FOR_EARLIER, NStackSchemaStatus.WAITING_FOR_EARLIER), s.entries.map { it.status })
        assertEquals(NStackSchemaKind.INBOX, s.pending!!.kind); assertEquals(v3.sha256, s.pending!!.sha256)
        assertEquals(inbox.tables.sorted(), s.pending!!.adds)
    }

    @Test fun inboxInstalledOffersTheChiefOfStaffUpdateWithItsReview() = runBlocking {
        val s = reader(Host(3, v3.sha256)).read() as NStackSchemaState.Known
        assertEquals(listOf(NStackSchemaStatus.APPLIED_EARLIER, NStackSchemaStatus.APPLIED_CURRENT, NStackSchemaStatus.PENDING, NStackSchemaStatus.WAITING_FOR_EARLIER), s.entries.map { it.status })
        val p = s.pending!!
        assertEquals(NStackSchemaKind.CHIEF_OF_STAFF, p.kind); assertEquals(4L, p.version); assertEquals(3L, p.baseVersion); assertEquals(cos.tables.sorted(), p.adds)
        assertTrue(p.keeps.contains("inbox_bindings")); assertEquals(cos.ownerPermissions, p.ownerPermissions)
    }

    @Test fun everythingAppliedHasNothingPending() = runBlocking {
        val s = reader(Host(5, v5.sha256)).read() as NStackSchemaState.Known
        assertNull(s.pending); assertEquals(NStackSchemaStatus.APPLIED_CURRENT, s.entries.last().status)
        assertTrue(s.entries.dropLast(1).all { it.status == NStackSchemaStatus.APPLIED_EARLIER })
    }

    @Test fun anUnknownBaseIsNotSupportedAndOffersNothing() = runBlocking {
        val unknown = reader(Host(3, "a".repeat(64))).read()
        assertEquals(NStackSchemaState.Unsupported(3, "a".repeat(64), outdated = false), unknown); assertEquals("unsupported_base", (unknown as NStackSchemaState.Unsupported).code)
        val newer = reader(Host(6, "b".repeat(64))).read() as NStackSchemaState.Unsupported
        assertTrue(newer.outdated); assertEquals("app_outdated", newer.code)
    }

    @Test fun unavailableAndNotInstalledAreNamedNeverGuessed() = runBlocking {
        assertEquals(NStackSchemaState.NotInstalled, reader(Host(0, "", status = 404, code = "not_installed")).read())
        assertEquals(NStackSchemaState.Unavailable("forbidden"), reader(Host(0, "", status = 403, code = "forbidden")).read())
        assertEquals(NStackSchemaState.Unavailable("http_500"), reader(Host(0, "", status = 500)).read())
    }

    @Test fun approvingTheInboxThenTheTopicIndexWalksTheChainWithReadBack() = runBlocking {
        val h = Host(2, deckSha); val a = approval(h)
        val first = (reader(h).read() as NStackSchemaState.Known).pending!!
        val afterInbox = a.approve(first) as NStackSchemaState.Known
        assertEquals(3L, h.version); assertEquals(NStackSchemaKind.CHIEF_OF_STAFF, afterInbox.pending!!.kind)
        val afterCos = a.approve(afterInbox.pending!!) as NStackSchemaState.Known
        assertEquals(4L, h.version); assertEquals(5L, afterCos.pending!!.version)
        val afterKeywords = a.approve(afterCos.pending!!) as NStackSchemaState.Known
        assertEquals(5L, h.version); assertNull(afterKeywords.pending)
        assertEquals(3, h.calls.count { it == "POST manifest/approve" })
    }

    @Test fun theKeywordUpdateIsPendingOverAnInstalledVersionFourAndAddsFieldsNotTables() = runBlocking {
        val h = Host(4, v4.sha256)
        val s = reader(h).read() as NStackSchemaState.Known
        val p = s.pending!!
        assertEquals(5L, p.version); assertEquals(4L, p.baseVersion); assertEquals(v4.sha256, p.baseSha256); assertEquals(v5.sha256, p.sha256)
        assertTrue(p.adds.isEmpty())
        assertEquals(listOf("cos_evidence.source_author_kind", "cos_topics.broader_topic_key", "cos_topics.keywords_json", "cos_topics.last_human_activity_at"), p.addedColumns)
        assertTrue(p.keeps.containsAll(cos.tables))
        val after = approval(h).approve(p) as NStackSchemaState.Known
        assertEquals(5L, h.version); assertNull(after.pending)
        assertTrue(h.calls.indexOf("PUT manifest") in 1 until h.calls.indexOf("POST manifest/approve")); assertEquals("GET capabilities", h.calls.last())
    }

    @Test fun aStalePendingReviewIsRefusedBeforeAnythingIsStaged() = runBlocking {
        val h = Host(3, v3.sha256); val a = approval(h)
        val staleInbox = NStackSchemaReview(NStackSchemaKind.INBOX, 3, v3.sha256, 2, deckSha, emptyList(), emptyList(), emptySet(), emptySet())
        try { a.approve(staleInbox); fail() } catch (e: NStackSchemaException) { assertEquals("base_mismatch", e.code) }
        assertEquals(listOf("GET capabilities"), h.calls)
    }

    @Test fun aMemberWithoutManageIsRefusedByTowerAndNothingChanges() = runBlocking {
        val h = Host(3, v3.sha256, manager = false)
        val pending = (reader(h).read() as NStackSchemaState.Known).pending!!
        try { approval(h).approve(pending); fail() } catch (e: NStackSchemaException) { assertEquals("unavailable", e.code) }
        assertEquals(3L, h.version)
    }

    @Test fun thePopUpNeverNagsAndAlwaysReturnsForANewPendingSchema() {
        val now = 1_000_000L; val sha = "a".repeat(64)
        assertTrue(NStackSchemaPrompt.shouldPrompt(null, sha, now))
        val later = NStackSchemaPrompt.snooze(sha, now, NStackSchemaPrompt.REMIND_LATER_MS)
        assertFalse(NStackSchemaPrompt.shouldPrompt(later, sha, now + 1000))
        assertTrue(NStackSchemaPrompt.shouldPrompt(later, sha, now + NStackSchemaPrompt.REMIND_LATER_MS))
        assertTrue(NStackSchemaPrompt.shouldPrompt(later, "b".repeat(64), now + 1000))
        assertTrue(NStackSchemaPrompt.shouldPrompt("garbage", sha, now))
    }
}
