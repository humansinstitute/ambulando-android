package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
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
                request.method == "GET" && path == "capabilities" -> reply(200, jsonObjectOf("contract" to "app-data-v5", "app_slug" to "ambulando",
                        "manifest_version" to version.toString(), "read_profile" to mapOf("verified" to true, "version" to version.toString()),
                        "manifest_sha256" to sha, "storage_manifest_version" to version.toString(), "storage_manifest_sha256" to sha, "ready" to true,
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
    private fun reader(h: Host, routines: RoutinesSchema? = null) = NStackSchemaReader(TowerClient(origin, h, signer), ws, app, inbox, cos, routines)
    private fun approval(h: Host, routines: RoutinesSchema? = null) = NStackSchemaApproval(origin, h, signer, ws, app, inbox, cos, routines)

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

    // Synthetic edge only. No release number or production pin.
    private val before = TowerJson.parseToJsonElement(v5.manifestJson).jsonObject
    private val next = v5.version + 1
    private val target = JsonObject(before + mapOf("version" to JsonPrimitive(next),
        "tables" to JsonObject(before.getValue("tables").jsonObject + ("fixture" to
            jsonObjectOf("policy" to mapOf("approval" to mapOf("kind" to "decision")))))))
    private val pin = AppSchemaManifestDigest.of(target.toString())
    private fun fixture(source: String = target.toString(), base: String = v5.sha256, digest: String = pin) =
        RoutinesSchema.reviewed(cos, v5.version, base, next, digest, source, "Only channel grantees can decide")

    // Tower stagedManifests on disposable PostgreSQL, with the synthetic edge above and one further append.
    private val inventories = TowerJson.parseToJsonElement(
        checkNotNull(javaClass.getResource("/staged-manifests.json")).readText()
    ).jsonArray

    private inner class ChannelHost(var fault: String = "") : HttpTransport {
        var staged = false
        val pendingVersions = mutableSetOf<Long>()
        var done = false
        var current = true
        var puts = 0
        val posts = mutableListOf<String>()
        override suspend fun send(request: HttpRequest): HttpResponse {
            fun ok(o: JsonObject) = HttpResponse(200, o.toString().toByteArray())
            val route = request.url.substringAfter("/api/v5/workspaces/$ws/apps/$app/")
            val event = parseJsonObjectOrNull(java.util.Base64.getDecoder().decode(request.header("Authorization")!!.removePrefix("Nostr ")))!!
            val signed = TowerJson.decodeFromString(studio.otherstuff.ambulando.core.nostr.NostrEvent.serializer(), event.toString())
            assertTrue(studio.otherstuff.ambulando.core.nostr.SignatureVerifier.verify(signed))
            assertEquals(27235, signed.kind)
            assertEquals(1, signed.tags.count { it.first() == "u" })
            assertEquals(if (request.body == null) 0 else 1, signed.tags.count { it.first() == "payload" })
            val tags = event.getValue("tags").jsonArray
            assertTrue(toJsonElement(listOf("u", request.url)) in tags)
            assertTrue(toJsonElement(listOf("method", request.method)) in tags)
            request.body?.let { assertTrue(toJsonElement(listOf("payload", Sha256Hex.of(it))) in tags) }
            return when (route) {
                "capabilities" -> {
                    val version = (if (done && fault == "superseded") next + 1 else if (done) next else v5.version).toString()
                    val sha = if (done && fault in listOf("superseded", "wrongActiveHash")) deckSha else if (done) pin else if (fault == "base") deckSha else v5.sha256
                    if (request.header(TypedInboxInstaller.PROFILE_HEADER) == null) {
                        return ok(jsonObjectOf("contract" to "app-data-v5", "app_slug" to "ambulando", "manifest_version" to "1",
                            "storage_manifest_version" to version, "storage_manifest_sha256" to sha))
                    }
                    assertEquals(version, request.header(TypedInboxInstaller.PROFILE_HEADER))
                    val tables = (if (done) target else before).getValue("tables").jsonObject.keys.map {
                        jsonObjectOf("name" to it, "binding" to mapOf("state" to "active", "verified" to !(done && fault == "binding")))
                    }
                    ok(jsonObjectOf("contract" to "app-data-v5", "app_slug" to "ambulando", "manifest_version" to version, "manifest_sha256" to sha,
                        "storage_manifest_version" to version, "storage_manifest_sha256" to sha, "tables" to tables,
                        "ready" to !(done && fault == "ready"), "features" to listOf("channel_approval_v1"),
                        "read_profile" to mapOf("verified" to true, "version" to version)))
                }
                "manifests?status=staged" -> {
                    if (fault == "denied") return HttpResponse(403, "{}".toByteArray())
                    val row = inventories[if (staged) 1 else 0].jsonObject
                    ok(when {
                        fault == "extra" && staged -> inventories[2].jsonObject
                        fault == "occupied" && staged -> JsonObject(row + ("staged" to JsonArray(listOf(
                            jsonObjectOf("manifest_version" to next, "checksum" to deckSha)))))
                        fault == "badEmpty" && !staged -> JsonObject(row + ("snapshot" to JsonPrimitive(deckSha)))
                        fault == "drift" && staged -> JsonObject(row + ("snapshot" to inventories[2].jsonObject.getValue("snapshot")))
                        fault == "more" -> JsonObject(row + ("next_after_version" to JsonPrimitive(next)))
                        else -> row
                    })
                }
                "manifest" -> {
                    puts++
                    assertEquals("PUT", request.method)
                    assertEquals(jsonObjectOf("expected_manifest_version" to v5.version, "manifest" to target),
                        parseJsonObjectOrNull(request.body!!))
                    staged = true
                    if (fault == "switch") current = false
                    if (fault == "lostPut") throw java.io.IOException()
                    ok(jsonObjectOf("manifest_version" to next, "checksum" to if (fault == "stage") "" else pin, "approved" to false))
                }
                "manifest/approve" -> {
                    assertEquals("POST", request.method)
                    posts += request.body!!.decodeToString()
                    assertEquals(jsonObjectOf("manifest_version" to next, "manifest_sha256" to pin), parseJsonObjectOrNull(request.body!!))
                    if (fault == "offline") throw java.io.IOException()
                    if (fault == "append") {
                        pendingVersions += next
                        pendingVersions += next + 1
                        pendingVersions.remove(parseJsonObjectOrNull(request.body!!)!!.getValue("manifest_version").jsonPrimitive.long)
                    }
                    done = fault != "pending"
                    if (fault == "lostPost") throw java.io.IOException()
                    ok(jsonObjectOf("manifest_version" to if (fault == "version") v5.version else next,
                        "checksum" to if (fault == "digest") null else pin, "approved" to true))
                }
                else -> error(route)
            }
        }
    }

    private fun channel(h: ChannelHost, pkg: RoutinesSchema? = fixture()) =
        NStackSchemaApproval(origin, h, signer, ws, app, inbox, cos, pkg) { h.current }

    @Test fun signingFixtureCannotAdmitUnreviewedConsumers() {
        val bundled = checkNotNull(RoutinesSchema.bundled)
        assertEquals(RoutinesSchema.VERSION, bundled.review.version)
        assertEquals(RoutinesSchema.SHA256, bundled.review.sha256)
        assertEquals(v5.version, bundled.review.baseVersion)
        assertEquals(v5.sha256, bundled.review.baseSha256)
        assertTrue(bundled.review.adds.containsAll(listOf("routines", "routine_versions", "routine_steps", "routine_triggers", "routine_editions", "routine_assignments", "routine_decisions", "routine_runs", "step_results")))
        // Reviewed v6 storage is admitted cleanly by v2, v3, and v5 consumers.
        assertTrue(InboxProfiles.supported.any { it.read == InboxProfiles.profile2 && it.storage == InboxProfiles.Identity("6", RoutinesSchema.SHA256) })
        assertTrue(inbox.resolve(RoutinesSchema.VERSION, RoutinesSchema.SHA256, cos.inboxSuccessors) is TypedInboxPackage.Resolution.Current)
        assertTrue(cos.resolve(RoutinesSchema.VERSION, RoutinesSchema.SHA256) is TypedChiefOfStaffPackage.Resolution.Current)
        // Unreviewed synthetic pin at v6 MUST remain rejected across all consumers.
        assertNotEquals(RoutinesSchema.SHA256, pin)
        assertEquals(TypedInboxPackage.Resolution.Unsupported, inbox.resolve(next, pin, cos.inboxSuccessors))
        assertEquals(TypedChiefOfStaffPackage.Resolution.Unsupported, cos.resolve(next, pin))
        assertFalse(InboxProfiles.supported.any { it.storage == InboxProfiles.Identity(next.toString(), pin) })
        assertFalse(InboxProfiles.supported.any { it.read.version == "4" })
        // Bundled NStackSchemaReader offers Routines v6 pending over v5 and marks v6 applied current.
        val defaultReader = NStackSchemaReader(TowerClient(origin, ChannelHost(), signer), ws, app, inbox, cos)
        val atV5 = defaultReader.relate(v5.version, v5.sha256) as NStackSchemaState.Known
        assertEquals(NStackSchemaKind.ROUTINES, atV5.pending?.kind)
        assertEquals(RoutinesSchema.SHA256, atV5.pending?.sha256)
        val atV6 = defaultReader.relate(RoutinesSchema.VERSION, RoutinesSchema.SHA256) as NStackSchemaState.Known
        assertNull(atV6.pending)
        assertEquals(NStackSchemaStatus.APPLIED_CURRENT, atV6.entries.last().status)
    }

    @Test fun eachOfferedSuccessorNeedsSeparateExactConfirmation() = runBlocking {
        for (review in listOf(RoutinesSchema.stepData!!.review, RoutinesSchema.approvals!!.review, RoutinesSchema.quickData!!.review, RoutinesSchema.quickHistory!!.review)) {
            var staged = false
            var drift = false
            var done = false
            val writes = mutableListOf<String>()
            val server = object : HttpTransport {
                override suspend fun send(request: HttpRequest): HttpResponse {
                    val version = if (done) review.version else review.baseVersion
                    val sha = if (done) review.sha256 else review.baseSha256
                    val body = when (request.url.substringAfter("/apps/$app/")) {
                        "capabilities" -> {
                            assertEquals("GET", request.method)
                            val tables = review.keeps + (if (done) review.adds else emptyList())
                            jsonObjectOf("contract" to "app-data-v5", "app_slug" to "ambulando", "ready" to true,
                                "storage_manifest_version" to version.toString(), "storage_manifest_sha256" to sha,
                                "manifest_version" to version.toString(), "manifest_sha256" to sha,
                                "read_profile" to mapOf("verified" to true, "version" to version.toString()),
                                "tables" to tables.map { jsonObjectOf("name" to it, "binding" to mapOf("verified" to true, "state" to "active")) })
                        }
                        "manifests?status=staged" -> {
                            val head = if (staged) review.version else review.baseVersion
                            val hashes = listOf(if (staged) review.sha256 else sha, sha)
                            jsonObjectOf("approved_head" to review.baseVersion, "all_head" to if (drift) head + 1 else head, "next_after_version" to null,
                                "snapshot" to Sha256Hex.of(toJsonElement(listOf(ws, app, review.baseVersion, head, hashes)).toString()),
                                "staged" to if (staged) listOf(jsonObjectOf("manifest_version" to review.version, "checksum" to review.sha256)) else emptyList())
                        }
                        "manifest" -> {
                            writes += request.method
                            val payload = parseJsonObjectOrNull(request.body!!)!!
                            assertEquals(JsonPrimitive(review.baseVersion), payload["expected_manifest_version"])
                            assertEquals(review.sha256, AppSchemaManifestDigest.of(payload["manifest"].toString()))
                            staged = true
                            jsonObjectOf("manifest_version" to review.version, "checksum" to review.sha256, "approved" to false)
                        }
                        "manifest/approve" -> {
                            assertTrue(staged)
                            writes += request.method
                            assertEquals(jsonObjectOf("manifest_version" to review.version, "manifest_sha256" to review.sha256), parseJsonObjectOrNull(request.body!!))
                            done = true
                            jsonObjectOf("manifest_version" to review.version, "checksum" to review.sha256, "approved" to true)
                        }
                        else -> error(request.url)
                    }
                    return HttpResponse(200, body.toString().encodeToByteArray())
                }
            }
            val reader = NStackSchemaReader(TowerClient(origin, server, signer), ws, app, inbox, cos)
            repeat(2) { assertEquals(review, (reader.read() as NStackSchemaState.Known).pending) }
            assertTrue(writes.isEmpty())
            val approval = NStackSchemaApproval(origin, server, signer, ws, app, inbox, cos)
            drift = true
            assertTrue(runCatching { approval.approve(review) }.exceptionOrNull() is NStackSchemaException)
            assertTrue(writes.isEmpty())
            drift = false
            val next = when (review.version) {
                8L -> RoutinesSchema.approvals!!.review
                11L -> RoutinesSchema.quickHistory!!.review
                else -> null
            }
            repeat(2) { assertEquals(next, (approval.approve(review) as NStackSchemaState.Known).pending) }
            assertEquals(listOf("PUT", "POST"), writes)
        }
    }

    @Test fun agentsStorage7KeepsInboxChiefOfStaffAndRoutinesReadableAtTheExactDigestOnly() {
        val seven = 7L
        val digest = "2ab2003e2a4ec6eca74598be63bf9f889925e124aa3c52f420fb3e6860a163f9"
        val bundled = TypedChiefOfStaffPackage.bundled()
        val inboxPkg = TypedInboxPackage.bundled()
        // The v5 Chief of Staff profile and the Inbox profile keep reading storage 7, exactly as they read v6.
        val cosCurrent = bundled.resolve(seven, digest) as TypedChiefOfStaffPackage.Resolution.Current
        assertEquals(5L, cosCurrent.profile.version)
        assertTrue(inboxPkg.resolve(seven, digest, bundled.inboxSuccessors) is TypedInboxPackage.Resolution.Current)
        assertTrue(bundled.resolve(RoutinesSchema.VERSION, RoutinesSchema.SHA256) is TypedChiefOfStaffPackage.Resolution.Current)
        // Void or unreviewed version 7 digests stay unsupported everywhere.
        for (void in listOf("30bd03121ca0f9884c1e34057ee5f2d8f43568cc41e27df25eb3ba054b30cc06", "387af586c9e9b8edbb3ff2208618cc7291920cefdec8f71a2f030c92713bff92")) {
            assertEquals(TypedChiefOfStaffPackage.Resolution.Unsupported, bundled.resolve(seven, void))
            assertEquals(TypedInboxPackage.Resolution.Unsupported, inboxPkg.resolve(seven, void, bundled.inboxSuccessors))
            assertFalse(InboxProfiles.supported.any { it.storage == InboxProfiles.Identity("7", void) })
        }
        // NStack Schema recognises storage 7 once applied but never offers to stage it (the owner activates it on the Mac).
        val reader = NStackSchemaReader(TowerClient(origin, ChannelHost(), signer), ws, app, inboxPkg, bundled)
        val atV6 = reader.relate(RoutinesSchema.VERSION, RoutinesSchema.SHA256) as NStackSchemaState.Known
        assertNull(atV6.pending)
        assertTrue(atV6.entries.none { it.kind == NStackSchemaKind.AGENTS })
        val atV7 = reader.relate(seven, digest) as NStackSchemaState.Known
        val next = RoutinesSchema.stepData!!.review
        assertEquals(next, atV7.pending)
        assertEquals(listOf("routine_step_data"), next.adds)
        val current = reader.relate(8, next.sha256) as NStackSchemaState.Known
        val nine = RoutinesSchema.approvals!!.review
        assertEquals(nine, current.pending)
        assertEquals(listOf("agent_remote_events"), nine.adds)
        assertTrue(reader.relate(9, "0".repeat(64)) is NStackSchemaState.Unsupported)
        assertTrue(bundled.resolve(9, nine.sha256) is TypedChiefOfStaffPackage.Resolution.Current)
        assertTrue(inboxPkg.resolve(9, nine.sha256, bundled.inboxSuccessors) is TypedInboxPackage.Resolution.Current)
        assertTrue(reader.relate(8, "0".repeat(64)) is NStackSchemaState.Unsupported)
        assertTrue(bundled.resolve(8, next.sha256) is TypedChiefOfStaffPackage.Resolution.Current)
        assertTrue(inboxPkg.resolve(8, next.sha256, bundled.inboxSuccessors) is TypedInboxPackage.Resolution.Current)
        assertEquals(NStackSchemaKind.AGENTS to NStackSchemaStatus.APPLIED_CURRENT, atV7.entries.single { it.kind == NStackSchemaKind.AGENTS }.kind to atV7.entries.single { it.kind == NStackSchemaKind.AGENTS }.status)
        assertEquals(NStackSchemaStatus.APPLIED_EARLIER, atV7.entries.single { it.kind == NStackSchemaKind.ROUTINES }.status)
        assertTrue(reader.relate(seven, "30bd03121ca0f9884c1e34057ee5f2d8f43568cc41e27df25eb3ba054b30cc06") is NStackSchemaState.Unsupported)
    }

    @Test fun freshConfirmationUsesTowerInventoryAndExistingStageSkipsPut() = runBlocking {
        for (existing in listOf(false, true)) {
            val h = ChannelHost().apply { staged = existing }
            channel(h).approve(fixture().review)
            assertEquals(if (existing) 0 else 1, h.puts)
            assertEquals(1, h.posts.size)
            assertTrue(h.done)
        }
    }

    @Test fun switchDuringSigningPreventsDispatch() = runBlocking {
        val h = ChannelHost()
        val switching = EventSigner { template ->
            val event = signer.sign(template)
            if (template.tags.contains(listOf("method", "POST"))) h.current = false
            event
        }
        val approval = NStackSchemaApproval(origin, h, switching, ws, app, inbox, cos, fixture()) { h.current }
        assertTrue(runCatching { approval.approve(fixture().review) }.exceptionOrNull() is NStackSchemaException)
        assertEquals(1, h.puts)
        assertTrue(h.posts.isEmpty())
    }

    @Test fun onlyBundledExactReviewCanReachStage() = runBlocking {
        val pkg = fixture()
        val reader = NStackSchemaReader(TowerClient(origin, ChannelHost(), signer), ws, app, inbox, cos, pkg)
        assertEquals(pkg.review, (reader.relate(v5.version, v5.sha256) as NStackSchemaState.Known).pending)
        assertThrows(IllegalArgumentException::class.java) { fixture(base = deckSha) }
        assertThrows(IllegalArgumentException::class.java) { fixture(digest = "") }
        assertThrows(IllegalArgumentException::class.java) { fixture(source = before.toString()) }
        val h = ChannelHost()
        assertTrue(runCatching { channel(h, null).approve(pkg.review) }.isFailure)
        assertTrue(runCatching { channel(h).approve(pkg.review.copy(channelPermissions = "changed")) }.isFailure)
        assertEquals(0, h.puts)
    }

    @Test fun stopBeforeApprovalOnDriftOrLostAuthority() = runBlocking {
        for (fault in listOf("base", "denied", "occupied", "extra", "badEmpty", "more", "switch", "drift", "stage")) {
            val h = ChannelHost(fault)
            h.staged = fault in listOf("occupied", "extra")
            assertTrue(fault, runCatching { channel(h).approve(fixture().review) }.exceptionOrNull() is NStackSchemaException)
            assertEquals(fault, 0, h.posts.size)
            if (fault in listOf("base", "denied", "occupied", "extra", "badEmpty", "more")) assertEquals(0, h.puts)
        }
    }

    @Test fun aStageAppendedAfterFinalReadIsNeverApprovedByThisReview() = runBlocking {
        val h = ChannelHost("append")
        val review = fixture().review
        val result = channel(h).approve(review) as NStackSchemaState.Known
        assertEquals(next, result.installedVersion)
        assertEquals(pin, result.installedSha256)
        assertEquals(setOf(next + 1), h.pendingVersions)
        channel(h).approve(review)
        assertEquals(1, h.posts.size)
    }

    @Test fun historicalApprovalCannotProveTheActiveHead() = runBlocking {
        for (fault in listOf("superseded", "pending")) {
            val h = ChannelHost(fault)
            val review = fixture().review
            suspend fun checkHead() {
                val error = runCatching { channel(h).approve(review) }.exceptionOrNull()
                assertEquals("schema_$fault", (error as NStackSchemaException).code)
            }
            checkHead()
            if (fault == "superseded") checkHead()
            assertEquals(1, h.posts.size)
        }
    }

    @Test fun requireVerifiedReplyAndBindings() = runBlocking {
        for (fault in listOf("digest", "version", "binding", "ready", "wrongActiveHash")) {
            val h = ChannelHost(fault)
            assertTrue(fault, runCatching { channel(h).approve(fixture().review) }.exceptionOrNull() is NStackSchemaException)
            assertEquals(fault, 1, h.posts.size)
        }
    }

    @Test fun explicitRetryReconcilesAndSignsTheIdenticalDigest() = runBlocking {
        for (fault in listOf("lostPut", "offline", "lostPost")) {
            val h = ChannelHost(fault)
            val review = fixture().review
            assertTrue(fault, runCatching { channel(h).approve(review) }.exceptionOrNull() is java.io.IOException)
            h.fault = ""
            val result = channel(h).approve(review) as NStackSchemaState.Known
            assertEquals(pin, result.installedSha256)
            assertEquals(1, h.puts)
            assertEquals(if (fault == "offline") 2 else 1, h.posts.size)
            assertEquals(1, h.posts.distinct().size)
        }
    }
}
