package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.jsonObjectOf
import java.io.IOException
import java.net.URI

/** Production path: the real CoreBackendApi against a synthetic combined host that lists typed and core workspaces together. */
class CombinedHostDiscoveryTest {
    private val boundary = CoreBackendBoundary("https://combined.example", TestKeys.NPUB)
    private val service = TestKeys.syntheticNpub(0x22)
    private val secret = TestKeys.SECRET_HEX.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val bundled = AmbulandoCorePackage.bundled()
    private val v2 = bundled.profile(2, bundled.profiles.single { it.version == 2L }.sha256)!!
    private fun id(n: Int) = "00000000-0000-4000-8000-%012d".format(n)

    private enum class Kind { CORE_CURRENT, CORE_OLD_SCHEMA, CORE_NOT_INSTALLED, CORE_CAPABILITY_MISSING, TYPED, CORE_TRANSPORT_FAIL, CORE_AUTH_FAIL }

    private inner class Host(val kinds: Map<Int, Kind>, var routersMounted: Boolean = true, var listStatus: Int = 200) : HttpTransport {
        val paths = mutableListOf<String>()
        private fun row(n: Int, typed: Boolean) = jsonObjectOf(
            "workspace_id" to id(n), "service_npub" to service,
            // A typed workspace carries a namespace that is not the core derivation.
            "workspace_service_npub" to if (typed) TestKeys.syntheticNpub(0x77) else CoreBackendApi.namespaceIdentity(service, boundary.signerNpub, id(n)),
            "workspace_owner_npub" to boundary.signerNpub, "name" to "Workspace $n", "description" to "",
        )
        private fun reply(status: Int, value: JsonObject) = HttpResponse(status, value.toString().toByteArray())
        override suspend fun send(request: HttpRequest): HttpResponse {
            val path = URI(request.url).path; paths += path
            if (!routersMounted) return HttpResponse(404, "404 Not Found".toByteArray())
            if (path == "/api/v5/workspaces") {
                if (listStatus != 200) return reply(listStatus, jsonObjectOf("code" to "workspace_service_unavailable"))
                return reply(200, jsonObjectOf("workspaces" to kinds.keys.sorted().map { row(it, kinds.getValue(it) == Kind.TYPED) }, "has_more" to false, "next_after" to null))
            }
            val n = path.substringAfter("/api/v5/workspaces/").substringBefore('/').takeLast(12).toInt()
            val kind = kinds.getValue(n)
            if (path.endsWith("/capabilities")) {
                if (kind == Kind.TYPED) return reply(404, jsonObjectOf("code" to "unavailable"))
                if (kind == Kind.CORE_TRANSPORT_FAIL) throw IOException("offline")
                if (kind == Kind.CORE_AUTH_FAIL) return reply(401, jsonObjectOf("code" to "invalid_auth"))
                val ready = kind != Kind.CORE_CAPABILITY_MISSING
                val features = bundled.required.map { (feature, version) -> mapOf("id" to feature, "version" to version, "ready" to ready) }
                return reply(200, jsonObjectOf("contract" to "nstack-core-capabilities-v1", "workspace_id" to id(n), "ready" to ready, "features" to features,
                    "limits" to mapOf("app_tables" to 100, "resource_count" to 1000, "resource_grants" to 256, "atomic_rows" to 100, "object_bytes" to 8388608),
                    "resource_inheritance" to true, "private_content_encryption" to false))
            }
            check(path.endsWith("/installations")) { path }
            val installed = when (kind) {
                Kind.CORE_CURRENT -> listOf(mapOf("app_npub" to bundled.appNpub, "app_slug" to "ambulando", "manifest_version" to v2.version, "manifest_sha256" to v2.sha256))
                Kind.CORE_OLD_SCHEMA -> listOf(mapOf("app_npub" to bundled.appNpub, "app_slug" to "ambulando", "manifest_version" to 1, "manifest_sha256" to "3c4629a17273f92b199f5657d9b081dbd5bc59ecfc405093fab2daf2bbd01113"))
                else -> emptyList()
            }
            return reply(200, jsonObjectOf("apps" to installed))
        }
    }

    private fun discovery(host: Host, current: suspend () -> Boolean = { true }) =
        CombinedHostDiscovery(CoreBackendApi(TowerClient(TowerOrigin(boundary.origin), host, EventSigner { NostrKeys.sign(it, secret) }), boundary, service) { boundary }, bundled, current)

    private fun found(r: CombinedHostResult) = r as CombinedHostResult.Found

    @Test fun onlyAVerifiedCoreWorkspaceIsSelectedAndTypedOnesAreNeverProbedIntoCore() = runBlocking {
        val host = Host(mapOf(1 to Kind.TYPED, 2 to Kind.CORE_CURRENT, 3 to Kind.TYPED))
        val r = found(discovery(host).discover())
        assertEquals(listOf(id(2)), r.verified.map { it.workspace.workspaceId }); assertEquals(v2.sha256, r.verified.single().profile.sha256)
        assertTrue(r.pendingCore.isEmpty() && r.uncertain.isEmpty())
    }

    @Test fun combinedAdvertisementAloneProvesNothingForAWorkspaceThatOnlyHasTypedAnswers() = runBlocking {
        val r = found(discovery(Host(mapOf(1 to Kind.TYPED, 2 to Kind.TYPED))).discover())
        assertTrue(r.verified.isEmpty() && r.pendingCore.isEmpty() && r.uncertain.isEmpty())
    }

    @Test fun coreWorkspaceNeedingOwnerApprovalOrCapabilityIsPendingNotSelected() = runBlocking {
        val r = found(discovery(Host(mapOf(1 to Kind.CORE_OLD_SCHEMA, 2 to Kind.CORE_NOT_INSTALLED, 3 to Kind.CORE_CAPABILITY_MISSING, 4 to Kind.CORE_CURRENT))).discover())
        assertEquals(listOf(id(4)), r.verified.map { it.workspace.workspaceId })
        assertEquals(listOf(id(1), id(2), id(3)), r.pendingCore.map { it.workspaceId })
    }

    @Test fun transportAndAuthFailuresNeverFlipAModeAndAreReportedAsUncertain() = runBlocking {
        val r = found(discovery(Host(mapOf(1 to Kind.CORE_TRANSPORT_FAIL, 2 to Kind.CORE_AUTH_FAIL, 3 to Kind.CORE_CURRENT))).discover())
        assertEquals(setOf(id(1), id(2)), r.uncertain); assertEquals(listOf(id(3)), r.verified.map { it.workspace.workspaceId })
    }

    @Test fun hostWithoutCoreRoutersLeavesEverythingTypedAndListFailuresAreInconclusive() = runBlocking {
        assertEquals(CombinedHostResult.Unchanged(CombinedHostResult.Reason.BACKEND_WITHOUT_CORE), discovery(Host(mapOf(1 to Kind.TYPED), routersMounted = false)).discover())
        assertEquals(CombinedHostResult.Unchanged(CombinedHostResult.Reason.INCONCLUSIVE), discovery(Host(mapOf(1 to Kind.TYPED), listStatus = 503)).discover())
    }

    @Test fun aResultReadAfterTheBoundaryMovedIsDiscarded() = runBlocking {
        val r = discovery(Host(mapOf(1 to Kind.CORE_CURRENT)), current = { false }).discover()
        assertEquals(CombinedHostResult.Unchanged(CombinedHostResult.Reason.STALE), r)
    }

    @Test fun probeCountIsBoundedAndTheRestIsUncertainNotTyped() = runBlocking {
        val kinds = (1..4).associateWith { Kind.CORE_CURRENT }
        val r = found(CombinedHostDiscovery(CoreBackendApi(TowerClient(TowerOrigin(boundary.origin), Host(kinds), EventSigner { NostrKeys.sign(it, secret) }), boundary, service) { boundary }, bundled, { true }, maxProbes = 2).discover())
        assertEquals(2, r.verified.size); assertEquals(setOf(id(3), id(4)), r.uncertain)
    }
}
