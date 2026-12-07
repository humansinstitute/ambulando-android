package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.Hex
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.transport.*
import java.net.URI

/** The exact typed requests the Inbox sends: custom permission sets, idempotent message ids and the pair direct conversation. */
class TypedInboxTowerTest {
    private val ws = "00000000-0000-4000-8000-000000000001"
    private val app = studio.otherstuff.ambulando.core.sample.SampleIds.APP
    private val cos = TestKeys.syntheticNpub(0x44)
    private val signer = EventSigner { NostrKeys.sign(it, Hex.decode(TestKeys.SECRET_HEX)!!) }
    private val channel = "c0000000-0000-4000-8000-000000000001"
    private fun reply(o: JsonObject) = HttpResponse(200, o.toString().toByteArray())

    private class Log { val calls = mutableListOf<Triple<String, String, JsonObject?>>() }

    private fun api(log: Log, handler: (String, String) -> JsonObject): TowerAPI = TowerAPI(TowerClient(TowerOrigin("https://typed.example"), object : HttpTransport {
        override suspend fun send(request: HttpRequest): HttpResponse {
            val path = URI(request.url).path; log.calls += Triple(request.method, path, request.body?.let { parseJsonObjectOrNull(it) })
            return reply(handler(request.method, path))
        }
    }, signer))

    private fun channelJson(id: String, kind: String = "channel", participants: List<String>? = null) = jsonObjectOf(
        "workspace_id" to ws, "id" to id, "scope_id" to "b0000000-0000-4000-8000-000000000001", "name" to "n", "kind" to kind, "updated_at" to "2026-12-01T00:00:00Z",
        "participant_npubs" to participants,
    )

    @Test fun channelCreationCarriesTheCustomPermissionSetsAndGrantReplacementIsAWholeBundle() = runBlocking {
        val log = Log()
        val port = TowerTypedInboxPort(api(log) { m, p -> if (p.endsWith("/channels")) jsonObjectOf("channel" to channelJson(channel)) else jsonObjectOf("grants" to emptyList<JsonObject>()) }, ws, app)
        port.createChannel("b0000000-0000-4000-8000-000000000001", "Inbox", "d", jsonObjectOf("system_key" to "ambulando.inbox"), mapOf("a0000000-0000-4000-8000-000000000002" to setOf("comment.create", "channel.read")))
        val create = log.calls.single { it.first == "POST" }
        val grant = create.third!!["grants"]!!.jsonArray.single().jsonObject
        assertEquals("person", grant["principal_type"]!!.jsonPrimitive.content)
        assertEquals(listOf("channel.read", "comment.create"), grant["permissions"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertNull(grant["access_level"])
        port.replaceGrant(channel, "A0000000-0000-4000-8000-000000000001", setOf("channel.read", "channel.write"))
        val put = log.calls.last()
        assertEquals("PUT", put.first); assertTrue(put.second.endsWith("/channels/$channel/grants/person/a0000000-0000-4000-8000-000000000001"))
        assertEquals(listOf("channel.read", "channel.write"), put.third!!["permissions"]!!.jsonArray.map { it.jsonPrimitive.content })
        port.removeGrant(channel, "a0000000-0000-4000-8000-000000000002")
        assertEquals("DELETE", log.calls.last().first)
    }

    @Test fun aMessageIsSentWithItsRequestIdSignatureAndANewThreadUnlessOneIsGiven() = runBlocking {
        val log = Log()
        val msg = jsonObjectOf("workspace_id" to ws, "id" to "e0000000-0000-4000-8000-000000000001", "channel_id" to channel, "thread_id" to "f0000000-0000-4000-8000-000000000001", "body" to "b", "created_at" to "2026-12-01T00:00:00Z")
        val chat = TowerTypedInboxMessages(api(log) { _, _ -> jsonObjectOf("message" to msg) }, ws, app, TestKeys.NPUB)
        val sig = jsonObjectOf("version" to 1, "signer_npub" to TestKeys.NPUB)
        val sent = chat.send(channel, "b", null, "op-1", sig, listOf(jsonObjectOf("type" to "agent", "npub" to cos, "label" to "Rick")))
        val body = log.calls.single().third!!
        assertEquals("op-1", body["client_request_id"]!!.jsonPrimitive.content); assertEquals(true, body["create_thread"]!!.jsonPrimitive.boolean); assertNull(body["thread_id"]); assertEquals(sig, body["message_signature"])
        assertEquals("e0000000-0000-4000-8000-000000000001" to "f0000000-0000-4000-8000-000000000001", sent.messageId to sent.threadId)
        chat.send(channel, "b", "f0000000-0000-4000-8000-000000000001", "op-2", sig, emptyList())
        assertNull(log.calls.last().third!!["create_thread"]); assertEquals("f0000000-0000-4000-8000-000000000001", log.calls.last().third!!["thread_id"]!!.jsonPrimitive.content)
    }

    @Test fun theChiefOfStaffConversationIsReusedByParticipantPairAndOtherPairsAreNeverUsed() = runBlocking {
        val log = Log()
        val dmScope = jsonObjectOf("workspace_id" to ws, "id" to "b0000000-0000-4000-8000-0000000000d1", "name" to "DMs", "kind" to "dm", "updated_at" to "2026-12-01T00:00:00Z")
        val other = channelJson("c0000000-0000-4000-8000-0000000000aa", "dm", listOf(TestKeys.NPUB, TestKeys.syntheticNpub(0x99)))
        val mine = channelJson("c0000000-0000-4000-8000-0000000000bb", "dm", listOf(TestKeys.NPUB, cos))
        val chat = TowerTypedInboxMessages(api(log) { _, p -> if (p.endsWith("/scopes")) jsonObjectOf("scopes" to listOf(dmScope)) else jsonObjectOf("channels" to listOf(other, mine)) }, ws, app, TestKeys.NPUB)
        assertEquals("c0000000-0000-4000-8000-0000000000bb", chat.chiefOfStaffChannel(cos))
        assertTrue(log.calls.none { it.first == "POST" })
    }
}
