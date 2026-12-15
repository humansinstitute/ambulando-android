package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.transport.*
import java.net.URI

/** The owner's in-app approval of the Chief of Staff tables (version 4): base-verified, staged, digest-compared, then approved. */
class TypedChiefOfStaffApprovalTest {
    private val pkg = TypedChiefOfStaffPackage.bundled(); private val profile = pkg.profiles.first { it.version == 4L }
    private val ws = "00000000-0000-4000-8000-000000000001"; private val app = TestKeys.syntheticNpub(0x33)
    private val signer = EventSigner { NostrKeys.sign(it, TestKeys.SECRET_HEX.chunked(2).map { h -> h.toInt(16).toByte() }.toByteArray()) }
    private val origin = TowerOrigin("https://typed.example")

    private inner class Host(var manager: Boolean = true, var corrupt: Boolean = false, var installedVersion: Long = 3L, var installedSha: String = profile.base.sha256!!) : HttpTransport {
        var conflict = false; var readBackNotVerified = false
        val calls = mutableListOf<String>(); var stagedBody: JsonObject? = null
        private fun reply(status: Int, o: JsonObject) = HttpResponse(status, o.toString().toByteArray())
        override suspend fun send(request: HttpRequest): HttpResponse {
            val path = URI(request.url).path.substringAfter("/apps/$app/"); calls += "${request.method} $path"
            return when {
                request.method == "PUT" && path == "manifest" && conflict -> reply(409, jsonObjectOf("code" to "manifest_conflict"))
                request.method == "PUT" && path == "manifest" -> if (!manager) reply(404, jsonObjectOf("code" to "unavailable")) else { stagedBody = parseJsonObjectOrNull(request.body!!); reply(200, jsonObjectOf("manifest_version" to profile.version, "checksum" to if (corrupt) "e".repeat(64) else profile.sha256, "approved" to false)) }
                request.method == "POST" && path == "manifest/approve" -> if (!manager) reply(404, jsonObjectOf("code" to "unavailable")) else { installedVersion = profile.version; installedSha = profile.sha256; reply(200, jsonObjectOf("manifest_version" to profile.version, "checksum" to profile.sha256, "approved" to true)) }
                request.method == "GET" && path == "capabilities" -> {
                    val reads = request.headers[TypedInboxInstaller.PROFILE_HEADER] != null && installedVersion >= profile.version
                    reply(200, jsonObjectOf("contract" to "app-data-v5", "app_slug" to "ambulando",
                        "manifest_version" to installedVersion.toString(), "read_profile" to mapOf("verified" to true, "version" to installedVersion.toString()),
                        "manifest_sha256" to installedSha, "storage_manifest_version" to installedVersion.toString(), "storage_manifest_sha256" to installedSha, "ready" to !readBackNotVerified,
                        "tables" to (if (reads) pkg.tables else listOf("resource_view_states")).map { mapOf("name" to it, "binding" to mapOf("state" to if (readBackNotVerified) "missing" else "active", "verified" to !readBackNotVerified)) }))
                }
                else -> error("unexpected $path")
            }
        }
    }
    private fun approval(h: Host) = TypedChiefOfStaffApproval(origin, h, signer, ws, app, pkg)

    @Test fun summaryNamesExactlyWhatIsAddedKeptAndPermitted() {
        val s = pkg.summary(profile)
        assertEquals(4L, s.version); assertEquals(3L, s.baseVersion); assertTrue(s.baseSha256.startsWith("45e24eef"))
        assertEquals(pkg.tables.sorted(), s.addedTables)
        assertTrue(s.preservedTables.containsAll(listOf("inbox_bindings", "capture_items", "resource_view_states")) && s.preservedTables.none { it.startsWith("cos_") })
        assertEquals(pkg.ownerPermissions, s.ownerPermissions); assertEquals(pkg.chiefOfStaffPermissions, s.chiefOfStaffPermissions)
    }

    @Test fun theExactBaseIsVerifiedThenStagedThenApprovedAndReadBack() = runBlocking {
        val h = Host(); val a = approval(h)
        val review = a.stage(profile)
        assertEquals(listOf("GET capabilities", "PUT manifest"), h.calls); assertEquals("3", h.stagedBody!!["expected_manifest_version"]!!.toString()); assertFalse(review.alreadyApproved)
        assertEquals(TypedChiefOfStaffState.Ready(4, profile.sha256, 4, profile.sha256), a.approve(review))
        assertEquals(listOf("GET capabilities", "PUT manifest", "POST manifest/approve", "GET capabilities", "GET capabilities"), h.calls)
    }

    @Test fun anyOtherInstalledBaseFailsClosedBeforeAnythingIsStaged() = runBlocking {
        val bases = listOf(Host(installedVersion = 3, installedSha = "a".repeat(64)), Host(installedVersion = 2, installedSha = TypedInboxPackage.bundled().profiles.single().base.sha256!!), Host(installedVersion = 5, installedSha = "b".repeat(64)), Host(installedVersion = 4, installedSha = "c".repeat(64)))
        for (h in bases) {
            try { approval(h).stage(profile); fail("${h.installedVersion}") } catch (e: TypedChiefOfStaffApprovalException) { assertEquals("base_mismatch", e.code) }
            assertEquals(listOf("GET capabilities"), h.calls)
        }
    }

    @Test fun differentContentOnTheServerIsNeverApproved() = runBlocking {
        val h = Host(corrupt = true)
        try { approval(h).stage(profile); fail() } catch (e: TypedChiefOfStaffApprovalException) { assertEquals("staged_manifest_mismatch", e.code) }
        assertTrue(h.calls.none { it.contains("approve") })
    }

    @Test fun aMemberWhoIsNotTheManagerChangesNothing() = runBlocking {
        val h = Host(manager = false)
        try { approval(h).stage(profile); fail() } catch (e: TypedChiefOfStaffApprovalException) { assertEquals("unavailable", e.code) }
        assertEquals(3L, h.installedVersion)
    }

    @Test fun onlyTheExactBundledProfileCanBeStaged() = runBlocking {
        val other = TypedChiefOfStaffPackage.Profile(9, "a".repeat(64), profile.base, profile.manifestJson)
        val h = Host()
        try { approval(h).stage(other); fail() } catch (_: IllegalArgumentException) { }
        assertTrue(h.calls.isEmpty())
    }

    @Test fun aConcurrentChangeAbortsStagingAndApprovalWritesNothing() = runBlocking {
        val h = Host(); h.conflict = true
        try { approval(h).stage(profile); fail() } catch (e: TypedChiefOfStaffApprovalException) { assertEquals("manifest_conflict", e.code) }
        assertTrue(h.calls.none { it.contains("approve") })
    }

    @Test fun anApprovedManifestWhoseTablesAreNotYetVerifiedIsReportedNotReadyNeverReady() = runBlocking {
        val h = Host(); val a = approval(h); val review = a.stage(profile)
        h.readBackNotVerified = true
        val state = a.approve(review)
        assertTrue(state is TypedChiefOfStaffState.Unavailable)
    }

    @Test fun cancellationBetweenStageAndApproveNeverApproves() = runBlocking {
        val h = Host(); val a = approval(h)
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
            val review = a.stage(profile)
            kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!.cancel()
            kotlinx.coroutines.yield()
            a.approve(review)
        }
        job.join()
        assertTrue(job.isCancelled); assertTrue(h.calls.none { it.contains("approve") }); assertEquals(3L, h.installedVersion)
    }
}
