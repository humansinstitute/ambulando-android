package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Draft identities are fixture inputs; these tests never approve a live read/storage pair. */
class InboxProfilesTest {
    private val two = InboxProfiles.profile2
    private val three = InboxProfiles.Identity("3", "835d0fa72e64f168213251594d6dfe12c0a6b0e94b7f4a9290cda34617adadbc")
    private val one = InboxProfiles.Identity("1", "2aa33c758776e0cbf3c77a102ea17495b07646085f37901ce30e0a67aec9fe91")
    private val fixturePairs = listOf(InboxProfiles.Pair(three, three), InboxProfiles.Pair(two, three), InboxProfiles.Pair(two, two))
    private fun caps(read: InboxProfiles.Identity, storage: InboxProfiles.Identity? = read) = buildJsonObject {
        put("contract", "app-data-v5"); put("app_slug", "ambulando"); put("ready", true)
        put("manifest_version", read.version); put("manifest_sha256", read.checksum)
        storage?.let { put("storage_manifest_version", it.version); put("storage_manifest_sha256", it.checksum) }
        put("read_profile", buildJsonObject { put("version", read.version); put("verified", true) })
        put("tables", buildJsonArray { for (table in InboxProtocol.tables) add(buildJsonObject {
            put("name", table); put("key_scope", "actor"); put("policy_mode", "owner_only")
            put("binding", buildJsonObject { put("state", "active"); put("verified", true) })
        }) })
    }
    private fun held(action: () -> Unit) {
        try { action(); fail("unapproved identity must hold") } catch (e: AppDataFormatError) { assertEquals("inbox_profile_mismatch", e.code) }
    }
    @Test fun legacyStorageKeepsExplicitWatermarkOnlyMode() {
        assertEquals(InboxProfiles.Discovery.LegacyWatermarkOnly, InboxProfiles.discover(caps(one)))
        assertEquals(InboxProfiles.Discovery.LegacyWatermarkOnly, InboxProfiles.discover(caps(one, null)))
    }
    @Test fun storage2OnlyProposesVerifiedProfile2EvenWithFutureFixturePairs() {
        val result = InboxProfiles.discover(caps(one, two), fixturePairs) as InboxProfiles.Discovery.Verify
        assertEquals(two, result.pair.read)
        assertEquals(InboxProfiles.Pair(two, two), InboxProfiles.verify(caps(two)))
    }
    @Test fun immutableLegacyReadProfileDoesNotMakeStorage3AvailableToOldClient() {
        held { InboxProfiles.discover(caps(one, three)) }
        held { InboxProfiles.verify(caps(two, three)) }
        held { InboxProfiles.verify(caps(three, three)) }
    }
    @Test fun draftPairsRequireExplicitFixtureInjection() {
        assertEquals(InboxProfiles.Pair(two, three), InboxProfiles.verify(caps(two, three), fixturePairs))
        assertEquals(InboxProfiles.Pair(three, three), InboxProfiles.verify(caps(three, three), fixturePairs))
        val next = InboxProfiles.discover(caps(one, three), fixturePairs) as InboxProfiles.Discovery.Verify
        assertEquals(three, next.pair.read)
    }
    @Test fun readOrStorageDigestDriftHolds() {
        held { InboxProfiles.verify(caps(two.copy(checksum = "0".repeat(64)), two)) }
        held { InboxProfiles.verify(caps(two, two.copy(checksum = "0".repeat(64)))) }
        held { InboxProfiles.discover(caps(one, three.copy(checksum = "0".repeat(64))), fixturePairs) }
    }
    @Test fun fullProtocolStillRequiresExplicitFuturePairsAndKeepsProfileOnRebase() {
        held { InboxProtocol.verify(caps(three, three)) }
        InboxProtocol.verify(caps(three, three), fixturePairs)
        val fixture = Json.parseToJsonElement(javaClass.getResourceAsStream("/appdata/inbox-commands.v1.json")!!.readBytes().decodeToString()).jsonObject
        val command = fixture["vectors"]!!.jsonArray.first().jsonObject["input"]!!.jsonObject
        val previous = InboxProtocol.prepare("00000000-0000-4000-8000-000000000002", "npub1" + "q".repeat(58), command, null, profile = "3")
        val canonical = buildJsonObject {
            put("id", previous.plan["key"]!!); put("resource_type", command["resourceType"]!!); put("resource_id", command["resourceId"]!!)
            put("row_version", "1"); put("viewed_activity_version", "0"); put("inbox_version", 0)
        }
        val rebased = InboxProtocol.rebase("00000000-0000-4000-8000-000000000002", "npub1" + "q".repeat(58), previous, canonical, "new.fixture.id")
        assertEquals("3", rebased.profile); assertEquals("3", rebased.request!!.profile)
        assertNotEquals(previous.plan["mutationId"], rebased.plan["mutationId"])
    }

}
