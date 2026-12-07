package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.io.IOException

/** Installation profiles of the bundled package against exact installed states, with NStack's version rules. */
class CoreAppProfileTest {
    private val legacy60 = "3c4629a17273f92b199f5657d9b081dbd5bc59ecfc405093fab2daf2bbd01113"
    private val inboxV1 = "27e264507703e01a5496ea7b0ffa1c81e911d7a7ceda8b93f6d824ea10c46100"
    private val inboxV2 = "fedf80bf8452b7030cd300a6881eddba56baf7cbe73f23955b7a1dc22ff7238a"
    private val source = javaClass.getResource("/app-schema/ambulando-core-v1.json")!!.readText()
    private val bundled = CoreAppPackage.parse(source)
    private fun status(version: Long, sha: String?) = AppSchemaInstallationStatus(version > 0, version, sha)

    @Test fun bundledPackageDeclaresTheFrozenProfileChain() {
        assertEquals(1L, bundled.version); assertEquals(inboxV1, bundled.sha256)
        assertEquals(listOf(
            CoreAppProfile(1, inboxV1, listOf(CoreAppInstallBase(0, null))),
            CoreAppProfile(2, inboxV2, listOf(CoreAppInstallBase(1, legacy60))),
        ), bundled.profiles)
        // The frozen released base is the exact 60-table manifest an older client installed.
        val frozen = TowerJson.parseToJsonElement(java.io.File("../tools/app-schema-baselines/ambulando-core-v1-60-tables.json").readText()).jsonObject
        assertEquals(legacy60, AppSchemaManifestDigest.of(frozen.getValue("manifest").toString()))
        assertEquals(60, frozen.getValue("manifest").jsonObject.getValue("tables").jsonObject.size)
    }

    @Test fun exactInstalledStatesResolveToOneProfileAndUnknownStatesFailClosed() {
        val fresh = bundled.resolve(status(0, null)) as CoreAppResolution.Install
        assertEquals(1L to inboxV1, fresh.app.version to fresh.app.sha256); assertEquals(CoreAppInstallBase(0, null), fresh.base)
        val upgrade = bundled.resolve(status(1, legacy60)) as CoreAppResolution.Install
        assertEquals(2L to inboxV2, upgrade.app.version to upgrade.app.sha256); assertEquals(CoreAppInstallBase(1, legacy60), upgrade.base)
        assertEquals(1L, (bundled.resolve(status(1, inboxV1)) as CoreAppResolution.Current).app.version)
        assertEquals(2L, (bundled.resolve(status(2, inboxV2)) as CoreAppResolution.Current).app.version)
        assertEquals(CoreAppResolution.Unsupported(newer = false), bundled.resolve(status(1, "a".repeat(64))))
        assertEquals(CoreAppResolution.Unsupported(newer = true), bundled.resolve(status(2, "b".repeat(64))))
        assertEquals(CoreAppResolution.Unsupported(newer = true), bundled.resolve(status(3, "c".repeat(64))))
        // A profile is never derived for an undeclared pair, even with a correct digest.
        val undeclared = JsonObject(TowerJson.parseToJsonElement(bundled.manifest).jsonObject + ("version" to JsonPrimitive(3)))
        assertNull(bundled.profile(3, AppSchemaManifestDigest.of(undeclared.toString())))
    }

    @Test fun derivedProfileTextDrivesRuntimeHeaderAndEvidence() {
        val v2 = bundled.profile(2, inboxV2)!!
        val reparsed = CoreAppPackage.parse(v2.schemaJson)
        assertEquals(2L to inboxV2, reparsed.version to reparsed.sha256)
        val root = TowerJson.parseToJsonElement(v2.schemaJson).jsonObject
        assertEquals("2", root.getValue("manifest").jsonObject.getValue("version").jsonPrimitive.content)
        assertEquals(inboxV2, root.getValue("manifest_sha256").jsonPrimitive.content)
        // Only the version differs: the reviewed tables are byte-identical.
        assertEquals(TowerJson.parseToJsonElement(bundled.manifest).jsonObject.getValue("tables"), root.getValue("manifest").jsonObject.getValue("tables"))
        assertEquals(bundled.profiles, reparsed.profiles)
        assertSame(bundled.profile(1, inboxV1)!!.schemaJson, bundled.schemaJson)
        assertEquals(v2, AmbulandoCorePackage.verified(2, inboxV2))
        assertNull(AmbulandoCorePackage.verified(1, legacy60)); assertNull(AmbulandoCorePackage.verified(null, inboxV1))
    }

    @Test fun readinessFollowsDeclaredProfilesForOwnersAndMembers() {
        val app = bundled.copy(runtimeEnabled = true)
        val legacy = AppSchemaInstallationStatus(true, 1, legacy60)
        assertEquals(CoreWorkspaceReadiness.NEEDS_SETUP, CoreConnectionFlow.readiness(true, legacy, app))
        assertEquals(CoreWorkspaceReadiness.OWNER_MUST_SET_UP, CoreConnectionFlow.readiness(false, legacy, app))
        // An older install this build has no declared path from is never offered for setup.
        val unknownOlder = AppSchemaInstallationStatus(true, 1, "c".repeat(64))
        assertEquals(CoreAppResolution.Unsupported(newer = false), app.resolve(unknownOlder))
        assertEquals(CoreWorkspaceReadiness.UPDATE_NEEDED, CoreConnectionFlow.readiness(true, unknownOlder, app))
        assertEquals(CoreWorkspaceReadiness.READY, CoreConnectionFlow.readiness(false, AppSchemaInstallationStatus(true, 2, inboxV2), app))
    }

    @Test fun inconsistentDeclaredProfilesAreRejected() {
        val root = TowerJson.parseToJsonElement(source).jsonObject
        fun withProfiles(value: String) = JsonObject(root + ("installation_profiles" to TowerJson.parseToJsonElement(value))).toString()
        assertThrows(IllegalArgumentException::class.java) { CoreAppPackage.parse(withProfiles("""[{"manifest_version":2,"manifest_sha256":"$inboxV2","install_from":[{"manifest_version":1,"manifest_sha256":"$legacy60"}]}]""")) }
        assertThrows(IllegalArgumentException::class.java) { CoreAppPackage.parse(withProfiles("""[{"manifest_version":1,"manifest_sha256":"$inboxV1","install_from":[{"manifest_version":0,"manifest_sha256":null}]},{"manifest_version":2,"manifest_sha256":"${"d".repeat(64)}","install_from":[{"manifest_version":1,"manifest_sha256":"$legacy60"}]}]""")) }
        assertThrows(IllegalArgumentException::class.java) { CoreAppPackage.parse(withProfiles("""[{"manifest_version":1,"manifest_sha256":"$inboxV1","install_from":[{"manifest_version":0,"manifest_sha256":null}]},{"manifest_version":2,"manifest_sha256":"$inboxV2","install_from":[{"manifest_version":0,"manifest_sha256":null}]}]""")) }
    }

    // --- Connection flow against NStack's installation rules -------------------------------------------------------

    private val origin = TowerOrigin("https://core.example")
    private val service = TestKeys.syntheticNpub(0x22)
    private val workspace = "00000000-0000-4000-8000-000000000001"
    private val backendBoundary = CoreBackendBoundary(origin.toString(), TestKeys.NPUB)
    private val signer = EventSigner { NostrKeys.sign(it, TestKeys.SECRET_HEX.chunked(2).map { b -> b.toInt(16).toByte() }.toByteArray()) }
    private class Draft : CoreConnectionDraftStore {
        var value: String? = null
        override suspend fun load() = value
        override suspend fun compareAndSet(expected: String?, replacement: String?): Boolean { if (value != expected) return false; value = replacement; return true }
    }
    private class InstallationStore : AppSchemaInstallationStore {
        val values = mutableMapOf<WorkspaceBoundary, String>()
        override suspend fun load(boundary: WorkspaceBoundary) = values[boundary]
        override suspend fun compareAndSet(boundary: WorkspaceBoundary, expected: String?, replacement: String?): Boolean {
            if (values[boundary] != expected) return false
            if (replacement == null) values.remove(boundary) else values[boundary] = replacement
            return true
        }
    }
    /** Mirrors NStack: a version is never reused, previews and approvals require exactly current+1 over the exact current hash. */
    private inner class Backend(var version: Long, var sha: String?) : HttpTransport {
        val approvals = mutableListOf<String>(); var lose = false; var dropBeforeApply = false; var concurrent: Pair<Long, String>? = null
        private val ledger = mutableMapOf<Long, String>().also { if (version > 0) it[version] = sha!! }
        override suspend fun send(request: HttpRequest): HttpResponse {
            fun reply(value: JsonObject, status: Int = 200) = HttpResponse(status, value.toString().toByteArray())
            val row = jsonObjectOf("workspace_id" to workspace, "service_npub" to service, "workspace_service_npub" to CoreBackendApi.namespaceIdentity(service, TestKeys.NPUB, workspace),
                "workspace_owner_npub" to TestKeys.NPUB, "name" to "Upgrade", "description" to "")
            if (request.url.endsWith("/capabilities")) return reply(jsonObjectOf("contract" to "nstack-core-capabilities-v1", "workspace_id" to workspace, "ready" to true,
                "features" to bundled.required.map { (id, v) -> mapOf("id" to id, "version" to v, "ready" to true) }, "limits" to mapOf("app_tables" to 100, "resource_count" to 1000, "resource_grants" to 256, "atomic_rows" to 100, "object_bytes" to 8388608),
                "resource_inheritance" to false, "private_content_encryption" to false))
            if (request.url.contains("/installation")) {
                concurrent?.let { (v, s) -> version = v; sha = s; ledger[v] = s; concurrent = null }
                if (request.method == "GET") return reply(jsonObjectOf("workspace_id" to workspace, "app_npub" to bundled.appNpub, "installed" to (version > 0), "manifest_version" to version, "manifest_sha256" to sha))
                val body = TowerJson.parseToJsonElement(request.body!!.toString(Charsets.UTF_8)).jsonObject
                val manifest = body.getValue("manifest").jsonObject
                val target = manifest.getValue("version").jsonPrimitive.long
                val digest = AppSchemaManifestDigest.of(manifest.toString())
                if (request.url.endsWith("/preview")) {
                    if (target != version + 1) return reply(jsonObjectOf("code" to "installation_conflict"), 409)
                    return reply(jsonObjectOf("workspace_id" to workspace, "app_npub" to bundled.appNpub, "manifest" to manifest, "manifest_sha256" to digest,
                        "expected_version" to version, "expected_sha256" to sha, "changes" to emptyList<String>(), "added_verbs" to emptyMap<String, String>()))
                }
                approvals += request.body!!.toString(Charsets.UTF_8)
                if (dropBeforeApply) { dropBeforeApply = false; throw IOException("connection lost before the server applied it") }
                if (target == version && digest == sha) return reply(jsonObjectOf("approved" to true, "manifest_version" to version, "checksum" to sha, "replayed" to true))
                if (ledger[target]?.let { it != digest } == true) return reply(jsonObjectOf("code" to "manifest_version_reused"), 409)
                if (body.getValue("expected_version").jsonPrimitive.long != version || (body["expected_sha256"] as? JsonPrimitive)?.contentOrNull != sha || target != version + 1)
                    return reply(jsonObjectOf("code" to "installation_conflict"), 409)
                version = target; sha = digest; ledger[target] = digest
                if (lose) { lose = false; throw IOException("lost installation answer") }
                return reply(jsonObjectOf("approved" to true, "manifest_version" to version, "checksum" to sha, "replayed" to false))
            }
            if (request.url.contains("?limit=")) return reply(jsonObjectOf("workspaces" to listOf(row), "has_more" to false, "next_after" to null))
            return reply(jsonObjectOf("workspace" to row))
        }
    }
    private fun flow(backend: Backend, app: CoreAppPackage, draft: Draft = Draft(), store: InstallationStore = InstallationStore(), attach: (CoreAppPackage) -> Unit = {}): CoreConnectionFlow {
        val client = TowerClient(origin, backend, signer)
        val api = CoreBackendApi(client, backendBoundary, service) { backendBoundary }
        return CoreConnectionFlow(api, app, draft, store, { b -> AppSchemaInstallationApi(client, b) { b } }) { _, selected -> attach(selected) }
    }

    @Test fun originalChangedVersionOnePackageCannotUpgradeAnInstalledSixtyTableWorkspace() = runBlocking {
        // The 078d75b1 artifact: 67 tables at version 1 and no installation profiles.
        val original = CoreAppPackage.parse(JsonObject(TowerJson.parseToJsonElement(source).jsonObject - "installation_profiles").toString())
        val backend = Backend(1, legacy60)
        val flow = flow(backend, original)
        flow.restore(); flow.select(workspace)
        assertEquals(CoreIssueKind.UPDATE_NEEDED, flow.state.value.issueKind)
        assertTrue(flow.state.value.issue!!.contains("another Ambulando data model"))
        // Even sent directly, NStack refuses to reuse version 1 with different content.
        assertEquals(409, backend.send(HttpRequest("POST", "${origin}/api/v5/workspaces/$workspace/apps/${bundled.appNpub}/installation",
            emptyMap(), """{"manifest":${original.manifest},"manifest_sha256":"${original.sha256}","expected_version":1,"expected_sha256":"$legacy60"}""".toByteArray())).status)
        assertEquals(1L to legacy60, backend.version to backend.sha)
    }

    @Test fun sixtyTableWorkspaceUpgradesToVersionTwoWithExactReviewAndLostAnswerReplay() = runBlocking {
        val backend = Backend(1, legacy60); val draft = Draft(); val store = InstallationStore(); var opened: CoreAppPackage? = null
        var flow = flow(backend, bundled, draft, store) { opened = it }
        flow.restore(); flow.select(workspace)
        assertNull(flow.state.value.issue); assertFalse(flow.state.value.installed)
        assertEquals(2L to inboxV2, flow.state.value.target!!.version to flow.state.value.target!!.sha256)
        flow.preview()
        val review = flow.state.value.review!!
        assertEquals(listOf(1L, 2L), listOf(review.expectedVersion, review.manifestVersion))
        assertEquals(legacy60 to inboxV2, review.expectedSha256 to review.manifestSha256)
        backend.lose = true; flow.approve(review.approvalSha256)
        assertEquals(AppSchemaInstallationPhase.SUBMITTED, flow.state.value.phase)
        // Process death after the server applied it: the recreated flow reconciles the unknown outcome by a read when the
        // saved setup is shown. It never signs or sends again.
        flow = flow(backend, bundled, draft, store) { opened = it }; flow.restore()
        assertNull(flow.state.value.issue); assertTrue(flow.state.value.installed)
        assertEquals(AppSchemaInstallationPhase.INSTALLED, flow.state.value.phase)
        assertEquals(listOf(review.approvalBody), backend.approvals)
        assertEquals(2L to inboxV2, backend.version to backend.sha)
        flow.open()
        assertEquals(2L to inboxV2, opened!!.version to opened!!.sha256)
        assertEquals("2", TowerJson.parseToJsonElement(opened!!.schemaJson).jsonObject.getValue("manifest").jsonObject.getValue("version").jsonPrimitive.content)
    }

    @Test fun anApprovalLostBeforeTheServerAppliedItIsReplayedWithTheExactSavedBody() = runBlocking {
        val backend = Backend(1, legacy60); val draft = Draft(); val store = InstallationStore()
        var flow = flow(backend, bundled, draft, store)
        flow.restore(); flow.select(workspace); flow.preview()
        val review = flow.state.value.review!!
        backend.dropBeforeApply = true; flow.approve(review.approvalSha256)
        assertEquals(AppSchemaInstallationPhase.SUBMITTED, flow.state.value.phase)
        assertEquals(1L to legacy60, backend.version to backend.sha)
        // Recreated: the read shows nothing applied, so the outcome stays pending and restore sends nothing.
        flow = flow(backend, bundled, draft, store); flow.restore()
        assertEquals(AppSchemaInstallationPhase.SUBMITTED, flow.state.value.phase); assertFalse(flow.state.value.installed)
        assertEquals(1, backend.approvals.size)
        flow.retry(review.approvalSha256)
        assertNull(flow.state.value.issue); assertTrue(flow.state.value.installed)
        assertEquals(listOf(review.approvalBody, review.approvalBody), backend.approvals)
        assertEquals(2L to inboxV2, backend.version to backend.sha)
    }

    @Test fun freshAndAlreadyCurrentWorkspacesAttachIdempotently() = runBlocking {
        val fresh = Backend(0, null); var opened: CoreAppPackage? = null
        val flow = flow(fresh, bundled) { opened = it }
        flow.restore(); flow.select(workspace); flow.preview()
        val review = flow.state.value.review!!
        assertEquals(0L to 1L, review.expectedVersion to review.manifestVersion); assertEquals(inboxV1, review.manifestSha256)
        flow.approve(review.approvalSha256); flow.open()
        assertEquals(1L to inboxV1, opened!!.version to opened!!.sha256)
        for ((version, sha) in listOf(1L to inboxV1, 2L to inboxV2)) {
            val backend = Backend(version, sha); var attached: CoreAppPackage? = null
            val existing = flow(backend, bundled) { attached = it }
            existing.restore(); existing.select(workspace)
            assertTrue(existing.state.value.installed); existing.preview()
            assertTrue(existing.state.value.issue!!.contains("already has the current"))
            existing.open(); existing.open()
            assertEquals(version to sha, attached!!.version to attached!!.sha256)
            assertTrue(backend.approvals.isEmpty())
        }
    }

    @Test fun concurrentUpgradeOrChangedBaseRequiresNewReview() = runBlocking {
        // Another device upgrades between selection and preview: the preview's base no longer matches.
        val raced = Backend(1, legacy60)
        val first = flow(raced, bundled)
        first.restore(); first.select(workspace)
        raced.concurrent = 2L to inboxV2
        first.preview()
        assertNotNull(first.state.value.issue); assertNull(first.state.value.review); assertTrue(raced.approvals.isEmpty())
        // A saved review whose base changed before approval is held, never overwrites the newer state.
        val stale = Backend(1, legacy60); val store = InstallationStore(); val draft = Draft()
        val second = flow(stale, bundled, draft, store)
        second.restore(); second.select(workspace); second.preview()
        val review = second.state.value.review!!
        stale.concurrent = 2L to "e".repeat(64)
        second.approve(review.approvalSha256)
        assertEquals(AppSchemaInstallationPhase.HELD, second.state.value.phase)
        assertEquals(2L to "e".repeat(64), stale.version to stale.sha)
        second.reconcile(); assertTrue(second.state.value.issue!!.contains("another Ambulando data model"))
        second.open(); assertFalse(second.state.value.installed)
    }
}
