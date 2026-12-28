package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrKeys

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
    private val typedInboxThree = InboxProfiles.Identity("3", "45e24eefaab6f24fc589305d70531112219c2b22a18248d0bbec7d05f65900ab")
    private val chiefOfStaffFour = InboxProfiles.Identity("4", "68a182d539eebf124b346edcf2c269afe5c083d63c6e982bd5ed6177f9809ea5")
    private val chiefOfStaffFive = InboxProfiles.Identity("5", "088ba18c34087c594741212f2fc410a7da47decceb75d54f10b76b9ed7837abd")

    @Test fun productionAdmitsExactlyTheReviewedProfile2Pairs() {
        assertEquals(three, InboxProfiles.storage3)
        assertEquals(
            InboxProfiles.Pair(two, typedInboxThree),
            (InboxProfiles.discover(caps(one, typedInboxThree)) as InboxProfiles.Discovery.Verify).pair,
        )
        assertEquals(
            InboxProfiles.Pair(two, typedInboxThree),
            InboxProfiles.verify(caps(two, typedInboxThree)),
        )
        assertEquals(
            InboxProfiles.Pair(two, chiefOfStaffFour),
            (InboxProfiles.discover(caps(one, chiefOfStaffFour)) as InboxProfiles.Discovery.Verify).pair,
        )
        assertEquals(
            InboxProfiles.Pair(two, chiefOfStaffFour),
            InboxProfiles.verify(caps(two, chiefOfStaffFour)),
        )
        assertEquals(
            InboxProfiles.Pair(two, chiefOfStaffFive),
            InboxProfiles.verify(caps(two, chiefOfStaffFive)),
        )
        val nine = InboxProfiles.Identity("9", "3e9873ce354fb553d1c301665ec2d81e663a3fddb7ed1b9e2ef3022932b970b3")
        assertEquals(InboxProfiles.Pair(two, nine), InboxProfiles.verify(caps(two, nine)))
        val eight = InboxProfiles.Identity("8", "7f490205ddfcfd5a486dda6809de9a965a705f5113cb68ea0e4beefcdaf8dc09")
        assertEquals(InboxProfiles.Pair(two, eight), InboxProfiles.verify(caps(two, eight)))
        val routinesSix = InboxProfiles.Identity("6", RoutinesSchema.SHA256)
        // Agents storage 7 (frozen release-7 digest) keeps the Inbox read profile working.
        val agentsSeven = InboxProfiles.Identity("7", "2ab2003e2a4ec6eca74598be63bf9f889925e124aa3c52f420fb3e6860a163f9")
        assertEquals(InboxProfiles.Pair(two, agentsSeven), InboxProfiles.verify(caps(two, agentsSeven)))
        assertEquals(InboxProfiles.Pair(two, agentsSeven), (InboxProfiles.discover(caps(two, agentsSeven)) as InboxProfiles.Discovery.Verify).pair)
        try { InboxProfiles.verify(caps(two, InboxProfiles.Identity("7", "30bd03121ca0f9884c1e34057ee5f2d8f43568cc41e27df25eb3ba054b30cc06"))); org.junit.Assert.fail("void digest admitted") } catch (_: AppDataFormatError) {}
        assertEquals(
            InboxProfiles.Pair(two, routinesSix),
            InboxProfiles.verify(caps(two, routinesSix)),
        )
        assertEquals(
            listOf(
                InboxProfiles.Pair(two, three),
                InboxProfiles.Pair(two, typedInboxThree),
                InboxProfiles.Pair(two, chiefOfStaffFour),
                InboxProfiles.Pair(two, chiefOfStaffFive),
                InboxProfiles.Pair(two, routinesSix),
                InboxProfiles.Pair(two, agentsSeven),
                InboxProfiles.Pair(two, eight),
                InboxProfiles.Pair(two, nine),
                InboxProfiles.Pair(two, InboxProfiles.Identity("10", RoutinesSchema.LOCAL_SHA)),
                InboxProfiles.Pair(two, InboxProfiles.Identity("12", RoutinesSchema.HISTORY_SHA)),
                InboxProfiles.Pair(two, InboxProfiles.Identity("11", RoutinesSchema.QUICK_SHA)),
                InboxProfiles.Pair(two, two),
            ),
            InboxProfiles.supported,
        )
    }
    @Test fun additiveStorage3KeepsProfile2ReadAndLegacyFirstDiscovery() {
        // Discovery is headerless and proposes the immutable profile 2 read, never profile 3.
        val discovered = InboxProfiles.discover(caps(one, three)) as InboxProfiles.Discovery.Verify
        assertEquals(InboxProfiles.Pair(two, three), discovered.pair)
        assertEquals(InboxProfiles.Pair(two, three), InboxProfiles.verify(caps(two, three)))
        assertEquals(InboxProfiles.Pair(two, two), InboxProfiles.verify(caps(two)))
        assertEquals(InboxProfiles.Discovery.LegacyWatermarkOnly, InboxProfiles.discover(caps(one, one)))
    }
    @Test fun readProfile3IsStillUnavailableInProduction() {
        held { InboxProfiles.verify(caps(three, three)) }
        held { InboxProfiles.verify(caps(three, two)) }
        held { InboxProfiles.verify(caps(one, three)) }
        // Headerless discovery sees only storage 3 and proposes profile 2; the profile-2 read then reports read 3 and holds.
        assertEquals(InboxProfiles.Pair(two, three), (InboxProfiles.discover(caps(three, three)) as InboxProfiles.Discovery.Verify).pair)
        held { InboxProtocol.verify(caps(three, three)) }
        InboxProtocol.verify(caps(two, three))
    }
    @Test fun unknownStorageDigestOrProfileHolds() {
        held { InboxProfiles.discover(caps(one, three.copy(checksum = "0".repeat(64)))) }
        held { InboxProfiles.discover(caps(one, InboxProfiles.Identity("4", three.checksum))) }
        held { InboxProfiles.verify(caps(two, three.copy(checksum = "0".repeat(64)))) }
        held { InboxProfiles.verify(caps(two, InboxProfiles.Identity("4", "f".repeat(64)))) }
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


    @Test fun discoveryAndReadMustAgreeEvenAcrossSupportedStoragePairs() = kotlinx.coroutines.runBlocking {
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val body = if (request.header(AppDataApi.PROFILE_HEADER) == null) caps(one, typedInboxThree) else caps(two, chiefOfStaffFive)
                return HttpResponse(200, body.toString().encodeToByteArray())
            }
        }
        val client = TowerClient(TowerOrigin("https://typed.example"), transport, EventSigner { NostrKeys.sign(it, ByteArray(32) { 1 }) })
        val inbox = InboxTransport(client, "00000000-0000-4000-8000-000000000002", TestKeys.syntheticNpub(51))
        assertTrue(runCatching { inbox.verify() }.exceptionOrNull() is AppDataError.Unresolved)
        assertNull(inbox.capabilities)
    }
}
