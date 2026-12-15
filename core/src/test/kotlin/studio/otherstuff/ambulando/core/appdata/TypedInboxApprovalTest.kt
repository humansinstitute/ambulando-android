package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.transport.*
import java.net.URI

class TypedInboxApprovalTest {
    private val pkg = TypedInboxPackage.bundled(); private val profile = pkg.profiles.single()
    private val ws = "00000000-0000-4000-8000-000000000001"; private val app = TestKeys.syntheticNpub(0x33)
    private val signer = EventSigner { NostrKeys.sign(it, TestKeys.SECRET_HEX.chunked(2).map { h -> h.toInt(16).toByte() }.toByteArray()) }
    private val origin = TowerOrigin("https://typed.example")

    private inner class Host(var manager: Boolean = true, var corrupt: Boolean = false) : HttpTransport {
        var conflict = false; var approveConflict = false; var readBackDifferent = false
        val calls = mutableListOf<String>(); var installedVersion = 2L; var installedSha = profile.base.sha256!!; var stagedBody: JsonObject? = null
        private fun reply(status: Int, o: JsonObject) = HttpResponse(status, o.toString().toByteArray())
        override suspend fun send(request: HttpRequest): HttpResponse {
            val path = URI(request.url).path.substringAfter("/apps/$app/"); calls += "${request.method} $path"
            return when {
                request.method == "PUT" && path == "manifest" && conflict -> reply(409, jsonObjectOf("code" to "manifest_conflict"))
                request.method == "POST" && path == "manifest/approve" && approveConflict -> reply(409, jsonObjectOf("code" to "approval_order_conflict"))
                request.method == "PUT" && path == "manifest" -> if (!manager) reply(404, jsonObjectOf("code" to "unavailable")) else { stagedBody = parseJsonObjectOrNull(request.body!!); reply(200, jsonObjectOf("manifest_version" to profile.version, "checksum" to if (corrupt) "e".repeat(64) else profile.sha256, "approved" to false)) }
                request.method == "POST" && path == "manifest/approve" -> if (!manager) reply(404, jsonObjectOf("code" to "unavailable")) else { installedVersion = profile.version; installedSha = if (readBackDifferent) "d".repeat(64) else profile.sha256; reply(200, jsonObjectOf("manifest_version" to profile.version, "checksum" to profile.sha256, "approved" to true)) }
                request.method == "GET" && path == "capabilities" -> {
                    val readsInbox = request.headers[TypedInboxInstaller.PROFILE_HEADER] != null && installedVersion >= profile.version
                    reply(200, jsonObjectOf("contract" to "app-data-v5", "app_slug" to "ambulando",
                        "manifest_version" to installedVersion.toString(), "read_profile" to mapOf("verified" to true, "version" to installedVersion.toString()),
                        "manifest_sha256" to installedSha, "storage_manifest_version" to installedVersion.toString(), "storage_manifest_sha256" to installedSha, "ready" to true,
                        "tables" to (if (readsInbox) pkg.tables else listOf("resource_view_states")).map { mapOf("name" to it, "binding" to mapOf("state" to "active", "verified" to true)) }))
                }
                else -> error("unexpected $path")
            }
        }
    }
    private fun approval(h: Host) = TypedInboxApproval(origin, h, signer, ws, app, pkg)

    @Test fun summaryNamesExactlyWhatIsAddedKeptAndPermitted() {
        val s = pkg.summary(profile)
        assertEquals(3L, s.version); assertEquals(profile.sha256, s.sha256); assertEquals(2L, s.baseVersion)
        assertEquals(pkg.tables.sorted(), s.addedTables); assertEquals(listOf("file_resource_view_states", "resource_view_states"), s.preservedTables)
        assertEquals(setOf("ambulando.inbox_human", "ambulando.inbox_producer", "ambulando.inbox_read"), s.verbs.keys); assertFalse("comment.create" in s.ownerPermissions)
    }

    @Test fun stageProvesTheServerHoldsExactlyTheBundledContentAndOnlyThenApprovalInstallsThatVersion() = runBlocking {
        val h = Host(); val a = approval(h)
        val review = a.stage(profile)
        assertEquals(listOf("PUT manifest"), h.calls); assertEquals("2", h.stagedBody!!["expected_manifest_version"]!!.toString()); assertFalse(review.alreadyApproved)
        val state = a.approve(review)
        assertEquals(TypedInboxState.Ready(3), state)
        assertEquals(listOf("PUT manifest", "POST manifest/approve", "GET capabilities", "GET capabilities"), h.calls)
        val out = System.getenv("TYPED_INBOX_APPROVAL_WIRE_OUT")
        if (!out.isNullOrBlank()) java.io.File(out).writeText(jsonObjectOf("stage" to h.stagedBody, "approve" to jsonObjectOf("manifest_version" to profile.version)).toString())
    }

    @Test fun differentContentOnTheServerIsNeverApproved() = runBlocking {
        val h = Host(corrupt = true)
        try { approval(h).stage(profile); fail() } catch (e: TypedInboxApprovalException) { assertEquals("staged_manifest_mismatch", e.code) }
        assertTrue(h.calls.none { it.contains("approve") })
    }

    @Test fun aMemberWhoIsNotTheManagerChangesNothing() = runBlocking {
        val h = Host(manager = false)
        try { approval(h).stage(profile); fail() } catch (e: TypedInboxApprovalException) { assertEquals("unavailable", e.code) }
        assertEquals(2L, h.installedVersion)
    }

    @Test fun onlyAnExactBundledProfileCanBeStaged() = runBlocking {
        val other = TypedInboxPackage.Profile(9, "a".repeat(64), profile.base, profile.manifestJson)
        try { approval(Host()).stage(other); fail() } catch (_: IllegalArgumentException) { }
    }

    @Test fun theApprovalFlagAdmitsOnlyThisWorkspacesAndThisAppsTwoRoutesAndNothingElse() = runBlocking {
        val general = TowerClient(origin, Host(), signer)
        val base = "/api/v5/workspaces/$ws/apps/$app"
        val scoped = TowerClient(origin, Host(), signer, typedManifestBase = base)
        for (p in listOf("$base/manifest", "$base/manifest/approve")) {
            try { general.exchange("PUT", p, null, ByteArray(2)); fail(p) } catch (_: TowerError.UnsafePath) { }
        }
        val otherWorkspace = "00000000-0000-4000-8000-000000000002"; val otherApp = TestKeys.syntheticNpub(0x34)
        for (p in listOf("$base/registration", "$base/manifest/other", "$base/manifest/approve/x", "/api/v5/workspaces/$ws/manifest",
            "/api/v5/workspaces/$otherWorkspace/apps/$app/manifest", "/api/v5/workspaces/$ws/apps/$otherApp/manifest", "/api/v5/workspaces/$otherWorkspace/apps/$app/manifest/approve",
            "/api/v5/workspaces/$ws/apps/$otherApp/manifest/approve", "/api/v5/workspaces/$ws/apps/$app/registration")) {
            try { scoped.exchange("POST", p, null, ByteArray(2)); fail(p) } catch (_: TowerError.UnsafePath) { } catch (e: IllegalStateException) { /* the fake host saw it: the guard let it through */ fail("admitted $p") }
        }
        // The approval class itself is bound to its own base.
        val host = Host(); val a = TypedInboxApproval(origin, host, signer, ws, app, pkg)
        a.stage(profile); assertTrue(host.calls.all { it == "PUT manifest" })
    }

    @Test fun aConcurrentChangeOfTheInstalledBaseAbortsStagingAndApprovalWritesNothing() = runBlocking {
        val h = Host(); h.conflict = true
        try { approval(h).stage(profile); fail() } catch (e: TypedInboxApprovalException) { assertEquals("manifest_conflict", e.code) }
        assertEquals(listOf("PUT manifest"), h.calls)   // no approve was attempted
        val h2 = Host(); val a = approval(h2); val review = a.stage(profile)
        h2.approveConflict = true
        try { a.approve(review); fail() } catch (e: TypedInboxApprovalException) { assertEquals("approval_order_conflict", e.code) }
        assertEquals(2L, h2.installedVersion)
    }

    @Test fun anApprovalThatDoesNotReadBackAsExactlyTheProfileIsNotReady() = runBlocking {
        val h = Host(); h.readBackDifferent = true; val a = approval(h)
        try { a.approve(a.stage(profile)); fail() } catch (e: TypedInboxApprovalException) { assertEquals("approved_readback_mismatch", e.code) }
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
        assertTrue(job.isCancelled); assertTrue(h.calls.none { it.contains("approve") }); assertEquals(2L, h.installedVersion)
    }
}
