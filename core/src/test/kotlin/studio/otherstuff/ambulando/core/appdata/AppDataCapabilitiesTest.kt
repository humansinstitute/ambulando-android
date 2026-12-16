package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.support.FakeAppDataTower
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.support.makeIdentity
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerAPI
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/** Capability negotiation per boundary and family: generic only when advertised and answered; otherwise typed, with no v5 traffic to a Tower that does not serve it. */
class AppDataCapabilitiesTest {
    private val ws = "00000000-0000-4000-8000-0000000000a1"
    private val app = TestKeys.NPUB
    private val other = "00000000-0000-4000-8000-0000000000b2"
    private val boundary = WorkspaceBoundary("https://tower.example.com", TestKeys.NPUB, app, ws)

    private fun api(transport: HttpTransport) = TowerAPI(TowerClient(TowerOrigin("https://tower.example.com"), transport, runBlocking { makeIdentity() }))

    private class Memory : AppDataRouteStore {
        var value: String? = null
        override suspend fun load() = value
        override suspend fun save(value: String) { this.value = value }
    }

    @Test fun overlappingValidationAndRetryCannotDowngradeGenericRoutes() = runBlocking {
        val memory = Memory()
        val caps = AppDataCapabilities(boundary, memory, holdUntilResolved = true)
        val older = FakeAppDataTower(ws, app, advertised = false)
        val newer = FakeAppDataTower(ws, app)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val slow = api(object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val response = older.send(request)
                entered.complete(Unit)
                release.await()
                return response
            }
        })
        val fresh = api(newer)
        withTimeout(10_000) {
            val validation = launch { caps.resolve(slow, force = true) }
            entered.await()
            val recovery = launch(start = CoroutineStart.UNDISPATCHED) { caps.resolve(fresh, force = true) }
            assertTrue(newer.requests.isEmpty())
            release.complete(Unit)
            validation.join()
            recovery.join()
        }
        val restarted = AppDataCapabilities(boundary, memory, holdUntilResolved = true)
        restarted.restore()
        for (family in AppDataFamily.entries) {
            assertEquals(AppDataRoute.GENERIC, caps.route(family, ws, app))
            assertEquals(AppDataRoute.GENERIC, restarted.route(family, ws, app))
        }
        caps.resolve(api(older), force = true)
        for (family in AppDataFamily.entries) assertEquals(AppDataRoute.HELD, caps.route(family, ws, app))
    }

    @Test fun everyFamilyIsTypedBeforeAnythingIsResolved() {
        val caps = AppDataCapabilities(boundary)
        for (f in AppDataFamily.entries) assertEquals(AppDataRoute.TYPED, caps.route(f, ws, app))
    }

    @Test fun aTowerThatDoesNotAdvertiseAppDataIsNeverSentAV5Request() = runBlocking {
        val tower = FakeAppDataTower(ws, app, advertised = false)
        val caps = AppDataCapabilities(boundary)
        caps.resolve(api(tower), force = true)
        for (f in AppDataFamily.entries) assertEquals(AppDataRoute.TYPED, caps.route(f, ws, app))
        // Not even a probe: a Home Tower sees the public descriptor read and nothing else.
        assertTrue(tower.v5Requests().isEmpty())
        assertEquals("not advertised", caps.decision(AppDataFamily.PERSONAL_PIN)!!.reason)
    }

    @Test fun anAdvertisingTowerThatAnswersEveryFamilyIsGeneric() = runBlocking {
        val tower = FakeAppDataTower(ws, app)
        val caps = AppDataCapabilities(boundary)
        caps.resolve(api(tower), force = true)
        for (f in AppDataFamily.entries) assertEquals(AppDataRoute.GENERIC, caps.route(f, ws, app))
        // One read-only status request; no POST probe of any table.
        assertEquals(1, tower.v5Requests().size)
        assertTrue(tower.v5Requests().single().let { it.method == "GET" && it.url.endsWith("/capabilities") })
    }

    @Test fun advertisedButNotRegisteredForThisWorkspaceFallsBackToTyped() = runBlocking {
        val tower = FakeAppDataTower(ws, app, active = false) // neutral 404 for registration, manifest or membership
        val caps = AppDataCapabilities(boundary)
        caps.resolve(api(tower), force = true)
        for (f in AppDataFamily.entries) assertEquals(AppDataRoute.TYPED, caps.route(f, ws, app))
        assertEquals("not installed", caps.decision(AppDataFamily.SCOPE_ORDER)!!.reason)
    }

    @Test fun aFamilyIsDecidedOnItsOwn() = runBlocking {
        val tower = FakeAppDataTower(ws, app)
        // The manifest approved on this workspace has no resource_view_states table: that one family stays typed.
        tower.missingTables.add("resource_view_states")
        val caps = AppDataCapabilities(boundary)
        caps.resolve(api(tower), force = true)
        assertEquals(AppDataRoute.GENERIC, caps.route(AppDataFamily.PERSONAL_PIN, ws, app))
        assertEquals(AppDataRoute.TYPED, caps.route(AppDataFamily.RESOURCE_VIEW_STATE, ws, app))
        assertEquals(AppDataRoute.GENERIC, caps.route(AppDataFamily.SCOPE_ORDER, ws, app))
    }

    @Test fun anUnverifiedBindingOrAnotherTableShapeIsHeldNeverTyped() = runBlocking {
        val tower = FakeAppDataTower(ws, app)
        tower.unverifiedTables.add("personal_pins")
        val caps = AppDataCapabilities(boundary)
        caps.resolve(api(tower), force = true)
        assertEquals(AppDataRoute.HELD, caps.route(AppDataFamily.PERSONAL_PIN, ws, app))
        assertTrue(caps.decision(AppDataFamily.PERSONAL_PIN)!!.reason.startsWith("binding missing"))
        assertEquals(AppDataRoute.GENERIC, caps.route(AppDataFamily.SCOPE_ORDER, ws, app))
    }

    @Test fun aManifestThatActivatesOnlyReadPositionsLeavesPinsAndScopeOrderTyped() = runBlocking {
        val tower = FakeAppDataTower(ws, app)
        tower.missingTables.addAll(listOf("personal_pins", "scope_orders"))
        val caps = AppDataCapabilities(boundary)
        caps.resolve(api(tower), force = true)
        assertEquals(AppDataRoute.GENERIC, caps.route(AppDataFamily.RESOURCE_VIEW_STATE, ws, app))
        assertEquals(AppDataRoute.TYPED, caps.route(AppDataFamily.PERSONAL_PIN, ws, app))
        assertEquals(AppDataRoute.TYPED, caps.route(AppDataFamily.SCOPE_ORDER, ws, app))
    }

    @Test fun aNeutralUnavailableOrATransientFirstAnswerIsNotNotInstalled() = runBlocking {
        val tower = FakeAppDataTower(ws, app)
        // 503 on first contact: unresolved (the write gate stays closed), never typed.
        tower.failures.addLast(Triple({ r: HttpRequest -> r.url.endsWith("/capabilities") }, 503, "app_data_unavailable"))
        val caps = AppDataCapabilities(boundary)
        try { caps.resolve(api(tower), force = true); org.junit.Assert.fail("expected Unresolved") } catch (_: AppDataError.Unresolved) {}
        assertEquals(null, caps.decision(AppDataFamily.RESOURCE_VIEW_STATE))
        // Offline on first contact is the same.
        val offline = object : HttpTransport { override suspend fun send(request: HttpRequest): HttpResponse = throw java.io.IOException("offline") }
        try { caps.resolve(api(offline), force = true); org.junit.Assert.fail("expected Unresolved") } catch (_: AppDataError.Unresolved) {}
        caps.resolve(api(tower), force = true)
        assertEquals(AppDataRoute.GENERIC, caps.route(AppDataFamily.RESOURCE_VIEW_STATE, ws, app))
        // A later neutral 404 `unavailable` is not `not_installed`: the family is held, never typed.
        tower.failures.addLast(Triple({ r: HttpRequest -> r.url.endsWith("/capabilities") }, 404, "unavailable"))
        caps.resolve(api(tower), force = true)
        assertEquals(AppDataRoute.HELD, caps.route(AppDataFamily.RESOURCE_VIEW_STATE, ws, app))
    }

    @Test fun aCapabilityResolvedForOneWorkspaceNeverRoutesAnother() = runBlocking {
        val caps = AppDataCapabilities(boundary)
        caps.resolve(api(FakeAppDataTower(ws, app)), force = true)
        assertEquals(AppDataRoute.GENERIC, caps.route(AppDataFamily.PERSONAL_PIN, ws, app))
        assertEquals(AppDataRoute.TYPED, caps.route(AppDataFamily.PERSONAL_PIN, other, app))
        assertEquals(AppDataRoute.TYPED, caps.route(AppDataFamily.PERSONAL_PIN, ws, TestKeys.syntheticNpub(7)))
    }

    @Test fun beingOfflineKeepsTheLastKnownRoutesInsteadOfFlippingThem() = runBlocking {
        val tower = FakeAppDataTower(ws, app)
        val caps = AppDataCapabilities(boundary)
        caps.resolve(api(tower), force = true)
        val offline = object : HttpTransport { override suspend fun send(request: HttpRequest): HttpResponse = throw java.io.IOException("offline") }
        caps.resolve(api(offline), force = true)
        assertEquals(AppDataRoute.GENERIC, caps.route(AppDataFamily.PERSONAL_PIN, ws, app))
        // A throttled or failing probe says nothing about registration either.
        tower.failures.addLast(Triple({ r: HttpRequest -> r.url.endsWith("/capabilities") }, 503, "app_data_unavailable"))
        caps.resolve(api(tower), force = true)
        assertEquals(AppDataRoute.GENERIC, caps.route(AppDataFamily.SCOPE_ORDER, ws, app))
        // A definite drift answer holds the family; it never flips back to typed.
        tower.unverifiedTables.add("scope_orders")
        caps.resolve(api(tower), force = true)
        assertEquals(AppDataRoute.HELD, caps.route(AppDataFamily.SCOPE_ORDER, ws, app))
        assertEquals(AppDataRoute.GENERIC, caps.route(AppDataFamily.PERSONAL_PIN, ws, app))
    }

    @Test fun aGenericFamilyIsHeldNeverTypedWhenTheCapabilityDisappearsOrDrifts() = runBlocking {
        val tower = FakeAppDataTower(ws, app)
        val caps = AppDataCapabilities(boundary)
        caps.resolve(api(tower), force = true)
        // Descriptor stops advertising.
        tower.advertised = false
        caps.resolve(api(tower), force = true)
        for (f in AppDataFamily.entries) assertEquals(AppDataRoute.HELD, caps.route(f, ws, app))
        // Held is sticky: not installed, a missing table or a shape change cannot make it typed.
        tower.advertised = true
        tower.missingTables.add("personal_pins")
        tower.active = false
        caps.resolve(api(tower), force = true)
        for (f in AppDataFamily.entries) assertEquals(AppDataRoute.HELD, caps.route(f, ws, app))
        tower.active = true
        caps.resolve(api(tower), force = true)
        assertEquals(AppDataRoute.HELD, caps.route(AppDataFamily.PERSONAL_PIN, ws, app)) // table removed
        assertEquals(AppDataRoute.GENERIC, caps.route(AppDataFamily.SCOPE_ORDER, ws, app)) // confirmed again
    }

    @Test fun refusalsHoldKnownGenericFamiliesAndTransientFailuresKeepThem() = runBlocking {
        for ((status, code) in listOf(404 to "unavailable", 403 to "forbidden", 401 to "unauthorized")) {
            val tower = FakeAppDataTower(ws, app)
            val caps = AppDataCapabilities(boundary)
            caps.resolve(api(tower), force = true)
            tower.failures.addLast(Triple({ r: HttpRequest -> r.url.endsWith("/capabilities") }, status, code))
            caps.resolve(api(tower), force = true)
            for (f in AppDataFamily.entries) assertEquals("$status", AppDataRoute.HELD, caps.route(f, ws, app))
        }
        for ((status, code) in listOf(503 to "app_data_unavailable", 503 to "app_data_bad_config", 429 to "rate_limited")) {
            val tower = FakeAppDataTower(ws, app)
            val caps = AppDataCapabilities(boundary)
            caps.resolve(api(tower), force = true)
            tower.failures.addLast(Triple({ r: HttpRequest -> r.url.endsWith("/capabilities") }, status, code))
            caps.resolve(api(tower), force = true)
            for (f in AppDataFamily.entries) assertEquals("$status", AppDataRoute.GENERIC, caps.route(f, ws, app))
        }
    }

    @Test fun refusalsOnFirstContactAreUnresolvedNotTyped() = runBlocking {
        for ((status, code) in listOf(404 to "unavailable", 403 to "forbidden", 401 to "unauthorized", 503 to "app_data_unavailable", 429 to "rate_limited")) {
            val tower = FakeAppDataTower(ws, app)
            tower.failures.addLast(Triple({ r: HttpRequest -> r.url.endsWith("/capabilities") }, status, code))
            val caps = AppDataCapabilities(boundary)
            try { caps.resolve(api(tower), force = true); org.junit.Assert.fail("expected Unresolved for $status") } catch (_: AppDataError.Unresolved) {}
            assertEquals(null, caps.decision(AppDataFamily.RESOURCE_VIEW_STATE))
        }
    }

    @Test fun aMalformedOrRejectedDescriptorIsUnresolvedNotTyped() = runBlocking {
        val good = FakeAppDataTower(ws, app)
        val bad = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse =
                if (request.url.endsWith("/.well-known/nstack.json")) HttpResponse(200, "{not json".toByteArray(), mapOf("Content-Type" to "application/json"))
                else good.send(request)
        }
        val first = AppDataCapabilities(boundary)
        try { first.resolve(api(bad), force = true); org.junit.Assert.fail("expected Unresolved") } catch (_: AppDataError.Unresolved) {}
        assertEquals(null, first.decision(AppDataFamily.PERSONAL_PIN))
        // A known-generic family stays generic (not held, not typed) through a descriptor that cannot be read.
        val known = AppDataCapabilities(boundary)
        known.resolve(api(good), force = true)
        known.resolve(api(bad), force = true)
        assertEquals(AppDataRoute.GENERIC, known.route(AppDataFamily.RESOURCE_VIEW_STATE, ws, app))
    }

    @Test fun heldFamiliesRefuseBothRoutesAndSurviveARestart() = runBlocking {
        val memory = Memory()
        val tower = FakeAppDataTower(ws, app)
        val caps = AppDataCapabilities(boundary, memory)
        caps.resolve(api(tower), force = true)
        tower.advertised = false
        caps.resolve(api(tower), force = true)
        val restarted = AppDataCapabilities(boundary, memory)
        restarted.restore()
        assertEquals(AppDataRoute.HELD, restarted.route(AppDataFamily.RESOURCE_VIEW_STATE, ws, app))
        val towerApi = api(tower).also { it.appData = restarted }
        try { towerApi.isGeneric(AppDataFamily.RESOURCE_VIEW_STATE, ws, app); org.junit.Assert.fail("held must not be typed") } catch (_: AppDataError.Unresolved) {}
    }

    @Test fun lastRoutesSurviveARestartWhileOffline() = runBlocking {
        val memory = Memory()
        AppDataCapabilities(boundary, memory).resolve(api(FakeAppDataTower(ws, app)), force = true)
        assertTrue(memory.value!!.contains("GENERIC"))
        val restarted = AppDataCapabilities(boundary, memory)
        assertEquals(AppDataRoute.TYPED, restarted.route(AppDataFamily.PERSONAL_PIN, ws, app)) // not loaded yet
        restarted.restore()
        assertEquals(AppDataRoute.GENERIC, restarted.route(AppDataFamily.PERSONAL_PIN, ws, app))
        val offline = object : HttpTransport { override suspend fun send(request: HttpRequest): HttpResponse = throw java.io.IOException("offline") }
        restarted.resolve(api(offline))
        assertEquals(AppDataRoute.GENERIC, restarted.route(AppDataFamily.PERSONAL_PIN, ws, app))
    }

    @Test fun resolutionIsCachedUntilItGoesStaleOrIsForced() = runBlocking {
        var clock = 1_000L
        val tower = FakeAppDataTower(ws, app)
        val caps = AppDataCapabilities(boundary, now = { clock }, ttlMillis = 60_000)
        caps.resolve(api(tower))
        val first = tower.requests.size
        caps.resolve(api(tower))
        assertEquals(first, tower.requests.size)
        clock += 61_000
        caps.resolve(api(tower))
        assertTrue(tower.requests.size > first)
        val second = tower.requests.size
        caps.resolve(api(tower), force = true)
        assertTrue(tower.requests.size > second)
        caps.reset()
        assertFalse(caps.route(AppDataFamily.PERSONAL_PIN, ws, app) == AppDataRoute.GENERIC)
    }
}
