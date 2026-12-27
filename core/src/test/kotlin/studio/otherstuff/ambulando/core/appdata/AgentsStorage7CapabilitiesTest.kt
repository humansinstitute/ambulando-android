package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import studio.otherstuff.ambulando.core.agentconfig.AgentConfigAvailability
import studio.otherstuff.ambulando.core.agentconfig.AgentConfigClient
import studio.otherstuff.ambulando.core.agentconfig.AgentConfigProfile
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.routines.RoutineClient
import studio.otherstuff.ambulando.core.routines.RoutineProfileStatus
import studio.otherstuff.ambulando.core.support.StubTransport
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceGuard

/**
 * Every existing Android storage gate against capabilities captured from a real Tower (3196628, sol 5abfb86) on storage 6
 * and after approving storage 7 (2ab2003e): legacy Inbox (read 2), Typed Inbox (read 3), Chief of Staff (read 5), Routines
 * (read 6) and agent settings (read 7). A void or unreviewed storage 7 digest is refused by every one of them.
 */
class AgentsStorage7CapabilitiesTest {
    private val ws = "2e5caefd-dd65-45d2-b747-ee874e8e5fc9"
    private val app = "npub1hd37reqgfcnz3pvzj4grknd2nkzc94p9ercmunrxx22razr2rfxsw6dns5"
    private val frozen = "2ab2003e2a4ec6eca74598be63bf9f889925e124aa3c52f420fb3e6860a163f9"
    private val void = "30bd03121ca0f9884c1e34057ee5f2d8f43568cc41e27df25eb3ba054b30cc06"
    private val signer = EventSigner { NostrKeys.sign(it, NostrKeys.secretKey(TestKeys.NSEC)!!) }
    private val inbox = TypedInboxPackage.bundled()
    private val cos = TypedChiefOfStaffPackage.bundled()

    @After fun reset() = EncryptedWorkspaceGuard.reset()

    /** `{status, body}` exactly as Tower served it; [digest] replaces the storage digest to build negatives. */
    private fun captured(storage: Int, header: String, digest: String? = null): Pair<Int, JsonObject> {
        val text = javaClass.classLoader!!.getResourceAsStream("agents/capabilities/capabilities-storage$storage-header-$header.json")!!.bufferedReader().readText()
        val o = TowerJson.parseToJsonElement(text).jsonObject
        var body = o.getValue("body").jsonObject
        if (digest != null && body["storage_manifest_sha256"] != null) body = JsonObject(body + ("storage_manifest_sha256" to JsonPrimitive(digest)))
        return o.getValue("status").jsonPrimitive.content.toInt() to body
    }

    private fun tower(storage: Int, digest: String? = null) = TowerClient(TowerOrigin("https://nstack.example"), StubTransport { r ->
        when {
            r.url.contains("/encryption/state") -> 200 to mapOf("workspace_id" to ws, "mode" to "standard")
            r.url.endsWith("/capabilities") -> captured(storage, r.header(TypedInboxInstaller.PROFILE_HEADER) ?: "none", digest)
            else -> 500 to null
        }
    }, signer)

    @Test fun legacyInboxReadProfile2() {
        for ((storage, sha) in listOf(6 to RoutinesSchema.SHA256, 7 to frozen)) {
            val pair = InboxProfiles.Pair(InboxProfiles.profile2, InboxProfiles.Identity("$storage", sha))
            assertEquals(pair, (InboxProfiles.discover(captured(storage, "none").second) as InboxProfiles.Discovery.Verify).pair)
            assertEquals(pair, InboxProfiles.verify(captured(storage, "2").second))
            // Header 1 is served exactly like no header: discovery proposes the same pair.
            assertEquals(pair, (InboxProfiles.discover(captured(storage, "1").second) as InboxProfiles.Discovery.Verify).pair)
        }
        for (bad in listOf(void, "0".repeat(64))) {
            try { InboxProfiles.discover(captured(7, "none", bad).second); fail("discovered $bad") } catch (_: AppDataFormatError) {}
            try { InboxProfiles.verify(captured(7, "2", bad).second); fail("verified $bad") } catch (_: AppDataFormatError) {}
        }
    }

    @Test fun typedInboxReadProfile3AndChiefOfStaffReadProfile5() = runBlocking {
        for ((storage, sha) in listOf(6L to RoutinesSchema.SHA256, 7L to frozen)) {
            val t = tower(storage.toInt())
            assertEquals(TypedInboxState.Ready(3), TypedInboxInstaller(t, ws, app, inbox, cos.inboxSuccessors).state())
            val ready = TypedChiefOfStaffInstaller(t, ws, app, cos).state() as TypedChiefOfStaffState.Ready
            assertEquals(listOf(5L, storage, sha), listOf(ready.profileVersion, ready.storageVersion, ready.storageSha))
        }
        val t = tower(7, void)
        assertEquals(TypedInboxState.Unsupported(7, void), TypedInboxInstaller(t, ws, app, inbox, cos.inboxSuccessors).state())
        assertEquals(TypedChiefOfStaffState.Unsupported(7, void), TypedChiefOfStaffInstaller(t, ws, app, cos).state())
    }

    @Test fun routinesReadProfile6AndAgentSettingsReadProfile7() = runBlocking {
        val profile = checkNotNull(AgentConfigProfile.bundled)
        for (storage in listOf(6, 7)) {
            val t = tower(storage)
            assertEquals(RoutineProfileStatus.Ready, RoutineClient(t, ws, app, TestKeys.NPUB).verifyProfile())
            val agents = AgentConfigClient(t, ws, app, TestKeys.NPUB, profile, RoutineClient(t, ws, app, TestKeys.NPUB), TestKeys.NPUB).availability()
            assertEquals(if (storage == 6) AgentConfigAvailability.NeedsSchemaUpdate else AgentConfigAvailability.Ready, agents)
        }
        val t = tower(7, void)
        assertTrue(RoutineClient(t, ws, app, TestKeys.NPUB).verifyProfile() is RoutineProfileStatus.Unavailable)
        val agents = AgentConfigClient(t, ws, app, TestKeys.NPUB, profile, RoutineClient(t, ws, app, TestKeys.NPUB), TestKeys.NPUB).availability()
        assertEquals(AgentConfigAvailability.Unavailable("agent_profile_unavailable"), agents)
    }

    @Test fun routineReadTenOnAdditiveQuickDataStorageRequiresBothDigests() = runBlocking {
        val names = studio.otherstuff.ambulando.core.routines.RoutineLibrary.TABLE_NAMES + listOf("routine_history", "routine_declarations")
        for (version in listOf(10, 11, 12)) for (correctRead in listOf(true, false)) for (correctStorage in listOf(true, false)) {
            val storage = when (version) {
                10 -> RoutinesSchema.LOCAL_SHA
                11 -> RoutinesSchema.QUICK_SHA
                else -> RoutinesSchema.HISTORY_SHA
            }
            val client = TowerClient(TowerOrigin("https://nstack.example"), StubTransport { request ->
                if (request.url.endsWith("/encryption/state")) 200 to mapOf("workspace_id" to ws, "mode" to "standard")
                else {
                    request.header(TypedInboxInstaller.PROFILE_HEADER)?.let { assertEquals("10", it) }
                    200 to mapOf("contract" to "app-data-v5", "app_slug" to "ambulando", "ready" to true,
                        "storage_manifest_version" to version.toString(),
                        "storage_manifest_sha256" to if (correctStorage) storage else void,
                        "manifest_version" to "10", "manifest_sha256" to if (correctRead) RoutinesSchema.LOCAL_SHA else void,
                        "read_profile" to mapOf("verified" to true, "version" to "10"),
                        "tables" to names.map { mapOf("name" to it, "binding" to mapOf("state" to "active", "verified" to true)) })
                }
            }, signer)
            assertEquals(correctRead && correctStorage, RoutineClient(client, ws, app, TestKeys.NPUB).verifyProfile() == RoutineProfileStatus.Ready)
        }
    }

    @Test fun quickDataReadElevenRequiresBothDigests() = runBlocking {
        val names = listOf("quick_data_values", "quick_data_responses")
        for (version in listOf(11, 12)) for (correctRead in listOf(true, false)) for (correctStorage in listOf(true, false)) {
            val storage = when (version) {
                11 -> RoutinesSchema.QUICK_SHA
                else -> RoutinesSchema.HISTORY_SHA
            }
            val client = TowerClient(TowerOrigin("https://nstack.example"), StubTransport { request ->
                if (request.url.endsWith("/encryption/state")) 200 to mapOf("workspace_id" to ws, "mode" to "standard")
                else {
                    request.header(TypedInboxInstaller.PROFILE_HEADER)?.let { assertEquals("11", it) }
                    200 to mapOf("contract" to "app-data-v5", "app_slug" to "ambulando", "ready" to true,
                        "storage_manifest_version" to version.toString(),
                        "storage_manifest_sha256" to if (correctStorage) storage else void,
                        "manifest_version" to "11", "manifest_sha256" to if (correctRead) RoutinesSchema.QUICK_SHA else void,
                        "read_profile" to mapOf("verified" to true, "version" to "11"),
                        "tables" to names.map { mapOf("name" to it, "binding" to mapOf("state" to "active", "verified" to true)) })
                }
            }, signer)
            assertEquals(correctRead && correctStorage, runCatching {
                TypedInboxTables(client, ws, app, 11).verifyQuickDataProfile()
            }.isSuccess)
        }
    }

    @Test fun refusedReadProfilesStayRefused() {
        // Header 4 is never a safe read profile, and storage 6 has no read profile 7.
        assertEquals(409 to "unsafe_read_profile", captured(7, "4").let { it.first to it.second["code"]!!.jsonPrimitive.content })
        assertEquals(409 to "unsupported_read_profile", captured(6, "7").let { it.first to it.second["code"]!!.jsonPrimitive.content })
        assertTrue(InboxProfiles.supported.none { it.read.version == "4" || it.read.version == "7" })
    }
}
