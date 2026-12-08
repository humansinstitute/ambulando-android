package studio.otherstuff.ambulando.core.inbox

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import studio.otherstuff.ambulando.core.chat.Mention
import studio.otherstuff.ambulando.core.chat.MentionCodec
import studio.otherstuff.ambulando.core.chat.MentionType
import studio.otherstuff.ambulando.core.transport.TowerJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Quick Capture tagging (Mac build 218 parity): picked references persist as canonical tokens in the signed body and the
 * durable outbox payload, while the structured routing list stays the bound Chief of Staff alone.
 */
class InboxCaptureMentionTest {
    private val cos = "npub1llwrq3rtah3rg3r2dyfyht55ek7aa0ey7z47ujju407pzfp38shqa7zcvr"
    private val other = "npub1hd37reqgfcnz3pvzj4grknd2nkzc94p9ercmunrxx22razr2rfxsw6dns5"

    @Test
    fun pickedReferencesOfEveryKindBecomeCanonicalTokensAndOnlyCosIsRouted() {
        val picks = listOf(
            Mention(MentionType.AGENT, other, "Scout"), Mention(MentionType.PERSON, cos, "Ann"),
            Mention(MentionType.DOC, "doc-1", "Plan"), Mention(MentionType.TASK, "task-1", "Fix it"),
            Mention(MentionType.CHAT, "chan#msg", "Thread"), Mention(MentionType.CHANNEL, "chan-1", "General"),
            Mention(MentionType.SCOPE, "scope-1", "Home"), Mention(MentionType.FILE, "file-1", "a.png"),
        )
        val canonical = MentionCodec.encode("Ask " + picks.joinToString(" ") { it.visible }, picks).body
        picks.forEach { assertTrue(it.token, canonical.contains(it.token)) }

        val (_, mentions) = PersonalInboxProtocol.buildCaptureMessagePayload(canonical, cos, "Rick")
        assertEquals(listOf(PersonalInboxMention("agent", cos, "Rick")), mentions)
        assertEquals(listOf(other), PersonalInboxProtocol.contextAgents(canonical, cos).map { it.npub })
        assertEquals(picks.size, PersonalInboxProtocol.captureReferences(canonical).size)
    }

    @Test
    fun manualCanonicalTokenWorksAsInChatAndPlainAtNameNeverRoutes() {
        val manual = "@[Scout](mention:agent:$other) look at this"
        assertEquals(listOf(other), PersonalInboxProtocol.captureReferences(manual).map { it.npub })
        val plain = PersonalInboxProtocol.buildCaptureMessagePayload("ask @Scout", cos, "Rick")
        assertEquals(listOf(cos), plain.second.map { it.npub })
        assertTrue(PersonalInboxProtocol.captureReferences("ask @Scout").isEmpty())
    }

    @Test
    fun chiefOfStaffTaggedByHandUnderAnyLabelIsNotTaggedTwice() {
        val body = "@[Boss](mention:agent:$cos) plan my week"
        val (built, mentions) = PersonalInboxProtocol.buildCaptureMessagePayload(body, cos, "Rick")
        assertEquals(body, built)
        assertEquals(listOf(PersonalInboxMention("agent", cos, "Boss")), mentions)
    }

    /** The checks Autopilot's message-source.ts applies to a routed mention, run over a really signed capture. */
    private fun autopilotAccepts(signed: studio.otherstuff.ambulando.core.crypto.MessageInstructionSignature.Signed, body: String, mentions: List<PersonalInboxMention>): Boolean {
        val event = signed.event
        if (!studio.otherstuff.ambulando.core.nostr.SignatureVerifier.verify(event) || event.content != body) return false
        if (signed.bodySha256 != studio.otherstuff.ambulando.core.nostr.Sha256Hex.of(event.content)) return false
        val structured = mentions.filter { it.type == "agent" && it.npub == cos }
        val label = structured.singleOrNull()?.label ?: return false
        return label.isNotEmpty() && label.length <= 256 && label.none { it == ']' || it == '\r' || it == '\n' } &&
            event.content.contains("@[$label](mention:agent:$cos)")
    }

    @Test
    fun signedCaptureWithAlternateCosLabelPassesSourceValidation() = kotlinx.coroutines.runBlocking {
        val secret = studio.otherstuff.ambulando.core.nostr.Hex.decode(studio.otherstuff.ambulando.core.support.TestKeys.SECRET_HEX)!!
        val signer = studio.otherstuff.ambulando.core.nostr.EventSigner { studio.otherstuff.ambulando.core.nostr.NostrKeys.sign(it, secret) }
        for (text in listOf("@[Boss](mention:agent:$cos) plan my week with @[Scout](mention:agent:$other)", "plan my week", "@[Scout](mention:agent:$other) check")) {
            val (body, mentions) = PersonalInboxProtocol.buildCaptureMessagePayload(text, cos, "Rick")
            val signed = studio.otherstuff.ambulando.core.crypto.MessageInstructionSignature.sign(body, "w", "c", null, signer = signer)
            assertTrue(body, autopilotAccepts(signed, body, mentions))
            assertEquals(listOf(cos), mentions.map { it.npub })
        }
        // The old behaviour (default label beside a different hand-typed label) is exactly what the validator refuses.
        val body = "@[Boss](mention:agent:$cos) hi"
        val signed = studio.otherstuff.ambulando.core.crypto.MessageInstructionSignature.sign(body, "w", "c", null, signer = signer)
        assertTrue(!autopilotAccepts(signed, body, listOf(PersonalInboxMention("agent", cos, "Rick"))))
    }

    @Test
    fun cosRoutingIsPrependedOnceWhenNotTaggedAndAbsentWithoutACos() {
        val (built, mentions) = PersonalInboxProtocol.buildCaptureMessagePayload("see @[Plan](mention:doc:doc-1)", cos, "Rick")
        assertEquals("@[Rick](mention:agent:$cos) see @[Plan](mention:doc:doc-1)", built)
        assertEquals(1, mentions.size)
        val none = PersonalInboxProtocol.buildCaptureMessagePayload("see @[Scout](mention:agent:$other)", null, null)
        assertTrue(none.second.isEmpty())
    }

    @Test
    fun outboxPayloadCarriesCanonicalTextAndDerivedReferences() {
        val doc = Mention(MentionType.DOC, "doc-1", "Plan")
        val canonical = MentionCodec.encode("Read ${doc.visible} and ${doc.visible}", listOf(doc)).body
        val parsed = TowerJson.parseToJsonElement(PersonalInboxProtocol.captureOutboxPayload(canonical, "op-1", "2026-12-08T00:00:00Z")).jsonObject
        assertEquals(canonical, parsed["raw_text"]!!.jsonPrimitive.content)
        assertEquals("op-1", parsed["operation_id"]!!.jsonPrimitive.content)
        val refs = parsed["references"]!!.jsonArray
        assertEquals(1, refs.size)
        assertEquals("doc", refs[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("doc-1", refs[0].jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals("Plan", refs[0].jsonObject["label"]!!.jsonPrimitive.content)
        val bare = TowerJson.parseToJsonElement(PersonalInboxProtocol.captureOutboxPayload("hi", "o", "t")).jsonObject
        assertEquals("hi", bare["raw_text"]!!.jsonPrimitive.content)
        assertEquals(0, bare["references"]!!.jsonArray.size)
    }

    @Test
    fun cardsShowEveryTokenKindAsFriendlyAtNameAndLeavePlainTextAlone() {
        val body = "Read @[Plan](mention:doc:doc-1) with @[Scout](mention:agent:$other), cc @Ann [x](y)"
        assertEquals("Read @Plan with @Scout, cc @Ann [x](y)", PersonalInboxProtocol.friendlyCaptureBody(body))
    }
}
