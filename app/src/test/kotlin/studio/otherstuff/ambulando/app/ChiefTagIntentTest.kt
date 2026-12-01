package studio.otherstuff.ambulando.app

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.chat.*
import studio.otherstuff.ambulando.core.transport.MessageRecord

class ChiefTagIntentTest {
    private val agent = Mention(MentionType.AGENT, "npub1chief", "Chief [name]")
    private val old = buildJsonObject { put("type", "person"); put("npub", "npub1person"); put("label", "Person"); put("actor_id", "preserve") }
    private fun message(body: String = "Original **Markdown**", mentions: JsonArray = JsonArray(listOf(old))) = MessageRecord(
        "workspace", "message", "channel", body = body, createdAt = "", rowVersion = 12,
        raw = buildJsonObject { put("mentions", mentions); put("attachments", JsonArray(listOf(JsonPrimitive("untouched")))) })

    @Test fun appendsCanonicalAndStructuredWithoutReplacingExistingEntries() {
        val edit = chiefTagIntent(message(), agent)!!
        assertEquals("Original **Markdown**\n\n${agent.token}", edit.payload["body"]!!.jsonPrimitive.content)
        assertEquals(12, edit.payload["row_version"]!!.jsonPrimitive.int)
        assertEquals(old, edit.payload["mentions"]!!.jsonArray[0])
        assertEquals(agent.npub, edit.payload["mentions"]!!.jsonArray[1].jsonObject["npub"]!!.jsonPrimitive.content)
        assertFalse(edit.payload.containsKey("attachments")) // PATCH keeps server metadata.
        assertFalse(edit.payload.containsKey("metadata"))
    }
    @Test fun repeatedTapHasNoEditAndCannotDispatchAgain() {
        val first = chiefTagIntent(message(), agent)!!
        assertNull(chiefTagIntent(message(first.payload["body"]!!.jsonPrimitive.content, first.payload["mentions"]!!.jsonArray), agent))
    }
    @Test fun repairsVisibleOnlyMentionWithoutAppendingAnotherToken() {
        val edit = chiefTagIntent(message("Text ${agent.token}"), agent)!!
        assertEquals("Text ${agent.token}", edit.payload["body"]!!.jsonPrimitive.content)
        assertEquals(2, edit.payload["mentions"]!!.jsonArray.size)
    }
    @Test fun preservesStructuredOnlyAndAddsVisibleMentionOnce() {
        val mentions = JsonArray(listOf(old, buildJsonObject { agent.requestObject.forEach { (k,v) -> put(k,v) } }))
        val edit = chiefTagIntent(message(mentions = mentions), agent)!!
        assertEquals(mentions, edit.payload["mentions"])
        assertTrue(edit.payload["body"]!!.jsonPrimitive.content.endsWith(agent.token))
    }
    @Test fun onlyOwnActiveEditableMessagesQualify() {
        val own = message().copy(senderNpub = "viewer")
        assertTrue(canTagChiefMessage(own, "viewer"))
        assertFalse(canTagChiefMessage(own, "other"))
        assertFalse(canTagChiefMessage(own.copy(deleted = true), "viewer"))
        assertFalse(canTagChiefMessage(own.copy(accessRemoved = true), "viewer"))
        assertFalse(canTagChiefMessage(own.copy(threadId = "original", effectiveThreadId = "branch"), "viewer"))
        for (flag in listOf("read_only", "inherited")) assertFalse(canTagChiefMessage(own.copy(raw = buildJsonObject { put(flag, true) }), "viewer"))
        assertFalse(canTagChiefMessage(own.copy(raw = buildJsonObject { put("record_state", "archived") }), "viewer"))
    }

    @Test fun unionsTopLevelAndMetadataMentionsWithoutLosingEnrichment() {
        val extra = buildJsonObject { put("type", "agent"); put("npub", "npub1other"); put("label", "Other") }
        val m = message().copy(raw = buildJsonObject {
            put("mentions", JsonArray(listOf(old)))
            put("metadata", buildJsonObject { put("mentions", JsonArray(listOf(old, extra))) })
        })
        val entries = chiefTagIntent(m, agent)!!.payload["mentions"]!!.jsonArray
        assertEquals(listOf(old, extra), entries.take(2))
        assertEquals(3, entries.size)
    }

    @Test fun profileNameWinsAndUnknownProfileFallsBackToAssignment() {
        val profile = studio.otherstuff.ambulando.core.profiles.PersonDisplay(agent.npub, "Profile name", null, studio.otherstuff.ambulando.core.profiles.PersonDisplay.NameSource.NOSTR)
        assertEquals("Profile name", chiefTagName(agent.npub, profile, "Old assignment name"))
        assertEquals("Assigned name", chiefTagName(agent.npub, studio.otherstuff.ambulando.core.profiles.PersonDisplay.unknown(agent.npub), "Assigned name"))
        assertEquals("Assigned name", chiefTagName(agent.npub, null, "Assigned name"))
        assertEquals(studio.otherstuff.ambulando.core.transport.shortLabel(agent.npub), chiefTagName(agent.npub, null, " "))
    }

}
