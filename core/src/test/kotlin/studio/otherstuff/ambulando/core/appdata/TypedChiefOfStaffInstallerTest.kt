package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.jsonObjectOf
import java.net.URI

/** The Chief of Staff table profile (version 4 over Inbox version 3): exact digests, access shape, and approval-gated state. */
class TypedChiefOfStaffInstallerTest {
    private val pkg = TypedChiefOfStaffPackage.bundled()
    private val profile = pkg.profiles.first { it.version == 4L }
    private val inbox = TypedInboxPackage.bundled().profiles.single()
    private val workspace = "00000000-0000-4000-8000-000000000001"
    private val app = TestKeys.syntheticNpub(0x33)
    private val secret = TestKeys.SECRET_HEX.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val manifest = TowerJson.parseToJsonElement(profile.manifestJson).jsonObject
    private fun table(name: String) = manifest.getValue("tables").jsonObject.getValue(name).jsonObject

    private inner class Host(var version: Long, var sha: String, var tablesActive: Boolean = true) : HttpTransport {
        var corrupt = false
        val calls = mutableListOf<String>()
        private fun bound(name: String, active: Boolean) = mapOf("name" to name, "profile" to "MR", "binding" to mapOf("state" to if (active) "active" else "missing", "verified" to active))
        override suspend fun send(request: HttpRequest): HttpResponse {
            val path = URI(request.url).path.substringAfter("/apps/$app/"); calls += "${request.method} $path"
            check(request.method == "GET" && path == "capabilities") { "unexpected $path" }
            val reader = request.headers[TypedInboxInstaller.PROFILE_HEADER]?.toLong()
            val tables = if (reader != null && reader >= profile.version && version >= profile.version) pkg.tables.map { bound(it, tablesActive) } else listOf(bound("resource_view_states", true))
            return HttpResponse(200, jsonObjectOf("contract" to "app-data-v5", "app_slug" to "ambulando",
                        "manifest_version" to version.toString(), "read_profile" to mapOf("verified" to true, "version" to version.toString()),
                        "storage_manifest_version" to version.toString(), "storage_manifest_sha256" to sha, "manifest_sha256" to if (corrupt) "wrong" else sha, "ready" to tablesActive, "tables" to tables).toString().toByteArray())
        }
    }

    private fun installer(host: Host) = TypedChiefOfStaffInstaller(TowerClient(TowerOrigin("https://typed.example"), host, EventSigner { NostrKeys.sign(it, secret) }), workspace, app, pkg)

    @Test fun theProfileIsVersionFourOverTheExactInboxVersionThreeAndNeverACombinedVersionThree() {
        assertEquals(4L, profile.version)
        assertEquals("68a182d539eebf124b346edcf2c269afe5c083d63c6e982bd5ed6177f9809ea5", profile.sha256)
        assertEquals(inbox.version, profile.base.version); assertEquals(inbox.sha256, profile.base.sha256)
        assertTrue(inbox.sha256.startsWith("45e24eef"))
    }

    @Test fun versionFiveIsColumnOnlyOverTheInstalledVersionFourAndKeepsEveryOlderColumnByteForByte() {
        val v5 = pkg.profiles.first { it.version == 5L }
        assertEquals("088ba18c34087c594741212f2fc410a7da47decceb75d54f10b76b9ed7837abd", v5.sha256)
        assertEquals(profile.version, v5.base.version); assertEquals(profile.sha256, v5.base.sha256)
        val before = manifest.getValue("tables").jsonObject
        val after = TowerJson.parseToJsonElement(v5.manifestJson).jsonObject.getValue("tables").jsonObject
        assertEquals(before.keys, after.keys)
        val added = mutableListOf<String>()
        for ((name, t) in before) {
            val old = t.jsonObject.getValue("columns").jsonObject; val next = after.getValue(name).jsonObject.getValue("columns").jsonObject
            for ((c, d) in old) if (name != "cos_corrections" || c != "kind") assertEquals("$name.$c", d, next.getValue(c))
            next.keys.filter { it !in old }.forEach { added += "$name.$it" }
            assertEquals(name, t.jsonObject.getValue("policy"), after.getValue(name).jsonObject.getValue("policy"))
        }
        assertEquals(listOf("cos_evidence.source_author_kind", "cos_topics.broader_topic_key", "cos_topics.keywords_json", "cos_topics.last_human_activity_at"), added.sorted())
        // Every added column is nullable or has a default, so existing rows stay valid.
        for (c in added) { val (t, n) = c.split('.'); val d = after.getValue(t).jsonObject.getValue("columns").jsonObject.getValue(n).jsonObject; assertTrue(c, d.containsKey("default") || d["nullable"]?.jsonPrimitive?.content == "true") }
    }

    @Test fun versionFiveWidensTheCorrectionKindsAndKeepsEveryVersionFourKind() {
        val old = table("cos_corrections").getValue("columns").jsonObject.getValue("kind").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content }
        val next = TowerJson.parseToJsonElement(pkg.profiles.first { it.version == 5L }.manifestJson).jsonObject.getValue("tables").jsonObject.getValue("cos_corrections").jsonObject.getValue("columns").jsonObject.getValue("kind").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content }
        assertTrue(next.containsAll(old)); assertEquals(setOf("add_keyword", "remove_keyword", "add_alias", "remove_alias"), (next - old.toSet()).toSet())
    }

    @Test fun installedVersionFourStaysReadyAndVersionFiveIsReadyToo() = runBlocking {
        val v5 = pkg.profiles.first { it.version == 5L }
        assertEquals(TypedChiefOfStaffState.Ready(4, profile.sha256, 4, profile.sha256), installer(Host(4, profile.sha256)).state())
        assertEquals(TypedChiefOfStaffState.Ready(5, v5.sha256, 5, v5.sha256), installer(Host(5, v5.sha256)).state())
        assertTrue(pkg.resolve(4, profile.sha256) is TypedChiefOfStaffPackage.Resolution.Current)
        // Version 5 still contains the Inbox tables: the Inbox resolves through the whole chain back to its own version 3.
        val successors = pkg.inboxSuccessors
        assertEquals(inbox.sha256, successors.getValue(AppSchemaInstallationStatus(true, 5, v5.sha256)).sha256)
        assertTrue(TypedInboxPackage.bundled().resolve(5, v5.sha256, successors) is TypedInboxPackage.Resolution.Current)
    }

    @Test fun theProfileAddsOnlyTheFiveTablesAndKeepsEveryInboxTableUntouched() {
        val inboxTables = TowerJson.parseToJsonElement(inbox.manifestJson).jsonObject.getValue("tables").jsonObject
        val added = manifest.getValue("tables").jsonObject.keys - inboxTables.keys
        assertEquals(setOf("cos_topics", "cos_evidence", "cos_corrections", "cos_job_status", "cos_coverage"), added)
        assertEquals(pkg.tables.toSet(), added)
        for ((name, t) in inboxTables) assertEquals(name, t, manifest.getValue("tables").jsonObject.getValue(name))
        // Clients that send no profile header keep reading exactly what they read before.
        assertEquals(TowerJson.parseToJsonElement(inbox.manifestJson).jsonObject["legacy_read_version"], manifest["legacy_read_version"])
    }

    @Test fun accessIsTheExistingOwnerAndAgentCohortChannelThroughFilePermissionsOnly() {
        val verbs = manifest.getValue("verbs").jsonObject.mapValues { it.value.jsonPrimitive.content }
        assertEquals("file.read", verbs["ambulando.cos_read"]); assertEquals("file.write", verbs["ambulando.cos_write"])
        for (name in pkg.tables) {
            val policy = table(name).getValue("policy").jsonObject
            assertEquals(name, "container", policy.getValue("mode").jsonPrimitive.content)
            assertEquals(name, "ambulando.cos_read", policy.getValue("read").jsonPrimitive.content)
            policy.filterKeys { it != "mode" && it != "read" }.values.forEach { assertEquals(name, "ambulando.cos_write", it.jsonPrimitive.content) }
        }
        assertEquals(setOf("channel.read", "file.read", "file.write", "channel.manage", "channel.grants.manage"), pkg.ownerPermissions)
        assertEquals(setOf("channel.read", "file.read", "file.write", "channel.grants.read"), pkg.chiefOfStaffPermissions)
        assertTrue(pkg.chiefOfStaffPermissions.intersect(setOf("channel.manage", "channel.grants.manage", "channel.grant")).isEmpty())
    }

    @Test fun correctionsAreAppendOnlyAndEvidenceHasNoForeignKeyToTopics() {
        val corrections = table("cos_corrections")
        assertEquals("IH", corrections.getValue("profile").jsonPrimitive.content)
        assertEquals(setOf("mode", "read", "insert"), corrections.getValue("policy").jsonObject.keys)
        for (name in pkg.tables) assertNull(name, table(name)["foreign_keys"])
        assertTrue(table("cos_evidence").getValue("unique").jsonArray.any { u -> u.jsonArray.map { it.jsonPrimitive.content } == listOf("container_id", "topic_key", "source_type", "record_id") })
        // Channels are metadata on evidence, never a scoping boundary or a topic.
        assertTrue("channel_id" in table("cos_evidence").getValue("columns").jsonObject)
        assertFalse("channel_id" in table("cos_topics").getValue("columns").jsonObject)
    }

    @Test fun everyRowWithinTheServersBoundsAndNoJsonIsPackedBeyondItsTextLimit() {
        for (name in pkg.tables) {
            var bytes = 0
            for ((column, def) in table(name).getValue("columns").jsonObject) {
                val d = def.jsonObject
                if (d.getValue("type").jsonPrimitive.content == "text") { val max = d.getValue("max_len").jsonPrimitive.content.toInt(); assertTrue("$name.$column", max in 1..32768); bytes += max * 4 }
            }
            assertTrue("$name worst-case row must fit the 256 KiB row cap: $bytes", bytes <= 256 * 1024)
        }
    }

    @Test fun readingStateOverInboxVersionThreeOffersTheReviewedProfileAndNeverWrites() = runBlocking {
        val host = Host(inbox.version, inbox.sha256)
        assertEquals(TypedChiefOfStaffState.NeedsApproval(profile), installer(host).state())
        assertTrue(host.calls.all { it.startsWith("GET") })
    }

    @Test fun aWorkspaceStillOnTheDeckManifestIsNotOfferedTheProfileUntilInboxVersionThreeIsApproved() = runBlocking {
        val v2 = inbox.base
        assertEquals(TypedChiefOfStaffState.Unsupported(2, v2.sha256!!), installer(Host(2, v2.sha256!!)).state())
    }

    @Test fun approvedAndVerifiedIsReadyWithTheProfileVersionButUnverifiedTablesAreNotReady() = runBlocking {
        assertEquals(TypedChiefOfStaffState.Ready(4, profile.sha256, 4, profile.sha256), installer(Host(4, profile.sha256)).state())
        assertEquals(TypedChiefOfStaffState.Unavailable("chief_of_staff_tables_unverified"), installer(Host(4, profile.sha256, tablesActive = false)).state())
    }

    @Test fun anApprovedChiefOfStaffManifestDoesNotBreakTheInboxWhichKeepsReadingWithItsOwnProfile() = runBlocking {
        val client = TowerClient(TowerOrigin("https://typed.example"), object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val reader = request.headers[TypedInboxInstaller.PROFILE_HEADER]?.toLong()
                val tables = TypedInboxPackage.bundled().tables.map { mapOf("name" to it, "binding" to mapOf("state" to "active", "verified" to true)) }
                    .let { if (reader != null && reader >= 3) it else emptyList() }
                return HttpResponse(200, jsonObjectOf("contract" to "app-data-v5", "app_slug" to "ambulando",
                    "manifest_version" to "3", "manifest_sha256" to inbox.sha256,
                    "read_profile" to mapOf("verified" to true, "version" to "3"), "storage_manifest_version" to "4", "storage_manifest_sha256" to profile.sha256, "ready" to true, "tables" to tables).toString().toByteArray())
            }
        }, EventSigner { NostrKeys.sign(it, secret) })
        val withoutSuccessors = TypedInboxInstaller(client, workspace, app, TypedInboxPackage.bundled()).state()
        assertTrue("without knowing the successor the Inbox would stop: $withoutSuccessors", withoutSuccessors is TypedInboxState.Unsupported)
        assertEquals(TypedInboxState.Ready(3), TypedInboxInstaller(client, workspace, app, TypedInboxPackage.bundled(), pkg.inboxSuccessors).state())
    }

    @Test fun refusesWrongReadHashDespiteActiveBindings() = runBlocking {
        val host = Host(4, profile.sha256).apply { corrupt = true }
        assertTrue(installer(host).state() is TypedChiefOfStaffState.Unavailable)
    }

    @Test fun inboxOnFiveRequiresTheSameStorageAndCurrentSessionUntilTheLastReply() = runBlocking {
        val v5 = pkg.profiles.single { it.version == 5L }
        val inboxPackage = TypedInboxPackage.bundled()
        for (fault in listOf("", "slug", "contract", "read", "digest", "profile", "verified", "storage", "switch")) {
            var current = true
            val host = object : HttpTransport {
                override suspend fun send(request: HttpRequest): HttpResponse {
                    val selected = request.header(TypedInboxInstaller.PROFILE_HEADER)
                    val change = if (selected == null) "" else fault
                    if (selected != null) assertEquals("3", selected)
                    val storage = if (change == "storage") profile else v5
                    val response = jsonObjectOf(
                        "contract" to if (change == "contract") "unknown" else "app-data-v5",
                        "app_slug" to if (change == "slug") "other" else "ambulando",
                        "ready" to true,
                        "manifest_version" to if (change == "read") "5" else "3",
                        "manifest_sha256" to if (change == "digest") v5.sha256 else inbox.sha256,
                        "storage_manifest_version" to storage.version.toString(),
                        "storage_manifest_sha256" to storage.sha256,
                        "read_profile" to mapOf("version" to if (change == "profile") "4" else "3", "verified" to (change != "verified")),
                        "tables" to inboxPackage.tables.map { mapOf("name" to it, "binding" to mapOf("state" to "active", "verified" to true)) },
                    )
                    if (change == "switch") current = false
                    return HttpResponse(200, response.toString().encodeToByteArray())
                }
            }
            val client = TowerClient(TowerOrigin("https://typed.example"), host, EventSigner { NostrKeys.sign(it, secret) })
                .guardedBy { current }
            val result = runCatching { TypedInboxInstaller(client, workspace, app, inboxPackage, pkg.inboxSuccessors).state() }
            when (fault) {
                "" -> assertEquals(TypedInboxState.Ready(3), result.getOrThrow())
                "switch" -> assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
                else -> assertTrue(fault, result.getOrThrow() is TypedInboxState.Unavailable)
            }
        }
    }
}
