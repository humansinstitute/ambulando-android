package studio.otherstuff.ambulando.core.workspaces

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.AppDataFamily
import studio.otherstuff.ambulando.core.appdata.AppDataRoute
import studio.otherstuff.ambulando.core.chat.ComposerUploadJob
import studio.otherstuff.ambulando.core.chat.ComposerUploadTransfer
import studio.otherstuff.ambulando.core.chat.refreshDirectory
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.sample.SampleTower
import studio.otherstuff.ambulando.core.store.ChatTarget
import studio.otherstuff.ambulando.core.store.ConnectionRecord
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.WorkspaceStorePool
import studio.otherstuff.ambulando.core.store.WriteIntent
import studio.otherstuff.ambulando.core.store.WriteKind
import studio.otherstuff.ambulando.core.store.eventCursor
import studio.otherstuff.ambulando.core.store.members
import studio.otherstuff.ambulando.core.store.message
import studio.otherstuff.ambulando.core.store.pin
import studio.otherstuff.ambulando.core.store.saveEventCursor
import studio.otherstuff.ambulando.core.store.sentMessage
import studio.otherstuff.ambulando.core.store.setState
import studio.otherstuff.ambulando.core.store.state
import studio.otherstuff.ambulando.core.store.upsertPins
import studio.otherstuff.ambulando.core.store.upsertViewStates
import studio.otherstuff.ambulando.core.store.viewStates
import studio.otherstuff.ambulando.core.store.waitFor
import studio.otherstuff.ambulando.core.store.workspaces
import studio.otherstuff.ambulando.core.support.FakeAppDataTower
import studio.otherstuff.ambulando.core.support.Fixtures
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.support.makeIdentity
import studio.otherstuff.ambulando.core.support.tempDir
import studio.otherstuff.ambulando.core.surfaces.PinRecord
import studio.otherstuff.ambulando.core.surfaces.refreshPins
import studio.otherstuff.ambulando.core.sync.SyncEngine
import studio.otherstuff.ambulando.core.sync.SyncPriority
import studio.otherstuff.ambulando.core.sync.WorkspaceSync
import studio.otherstuff.ambulando.core.sync.refreshInbox
import studio.otherstuff.ambulando.core.transport.EventChunks
import studio.otherstuff.ambulando.core.transport.EventStreamTransport
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpResponseHead
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.ViewStateRecord
import studio.otherstuff.ambulando.core.transport.jsonBody
import studio.otherstuff.ambulando.core.transport.jsonObjectOf
import java.io.File
import java.net.URI
import java.util.Collections

/**
 * Regression suite for App Data discovery, profile holds, and shared sync/write gate isolation:
 * an unresolved or held App Data family (including an unapproved newer storage manifest on
 * InboxTransport) must never block workspace validation, event replay, Home refresh, chat sends,
 * or composer uploads, and must automatically recover and catch up once confirmed.
 */
class AppDataIsolationRecoveryTest {
    private val workspaceId = SampleIds.LAB
    private val appNpub = SampleIds.APP
    private fun u(n: Int) = "00000000-0000-4000-8000-%012d".format(n)

    private class Harness(
        val root: File,
        val tower: SampleTower,
        val appData: FakeAppDataTower,
        val customHandler: suspend (HttpRequest) -> HttpResponse? = { null },
    ) {
        val identity = runBlocking { makeIdentity() }
        val typedPersonalRequests = Collections.synchronizedList(ArrayList<String>())
        val http = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                customHandler(request)?.let { return it }
                val path = URI(request.url).path
                if (path.startsWith("/api/v5/") || path == "/.well-known/nstack.json") return appData.send(request)
                if (path.contains("/me/pins") || path.contains("/record-sync/priority") ||
                    path.endsWith("/me/scope-order") || path.endsWith("/resource-view-states")
                ) {
                    typedPersonalRequests.add("${request.method} $path")
                }
                return tower.send(request)
            }
        }
        val events = object : EventStreamTransport {
            override suspend fun open(request: HttpRequest): Pair<HttpResponseHead, EventChunks> {
                if (request.url.contains("cursor=seed-") || request.url.contains("cursor=outage-")) {
                    val chunks = object : EventChunks {
                        override suspend fun next(): ByteArray? = kotlinx.coroutines.awaitCancellation()
                        override fun cancel() {}
                    }
                    return HttpResponseHead(200, mapOf("Content-Type" to "text/event-stream")) to chunks
                }
                return tower.events.open(request)
            }
        }
        val engine = SyncEngine(maxConcurrent = 4, maxPerGroup = 3)
        val catalog = LocalStore(File(root, "catalog"))
        val pool = WorkspaceStorePool(catalog, File(root, "Workspaces"))
        val runtimes = WorkspaceRuntimes(catalog, pool) { hook ->
            RuntimeEnvironment(
                engine, identity, http, events, null,
                File(root, "attachments"), File(root, "uploads"), File(root, "composer"),
                null, Dispatchers.Unconfined, hook, fileCacheRoot = File(root, "files"),
            )
        }
        val catalogSync = WorkspaceSync(catalog, engine, identity, http)

        suspend fun connect(): ConnectionRecord {
            val c = catalogSync.connect(tower.origin)
            runtimes.discover(c, SyncPriority.USER, true)
            withTimeout(15_000) { engine.waitUntilIdle() }
            return c
        }

        suspend fun workspace(c: ConnectionRecord) = catalog.reader.workspaces(c.id).first { it.id == SampleIds.LAB }

        suspend fun close() {
            runCatching { runtimes.close() }
            engine.close()
            catalog.close()
        }
    }

    private fun eventsResponse(cursor: String, vararg events: Map<String, Any?>): HttpResponse =
        HttpResponse(200, Fixtures.json(mapOf("events" to events.toList(), "next_cursor" to cursor)), mapOf("Content-Type" to "application/json"))

    private fun messageResponse(id: String, body: String): HttpResponse =
        HttpResponse(
            200,
            Fixtures.json(
                mapOf(
                    "message" to mapOf(
                        "id" to id, "workspace_id" to workspaceId, "channel_id" to SampleIds.NOTES,
                        "thread_id" to id, "body" to body, "sender_npub" to TestKeys.NPUB,
                        "row_version" to 1, "created_at" to "2026-12-16T06:00:00Z", "updated_at" to "2026-12-16T06:00:00Z",
                    ),
                ),
            ),
            mapOf("Content-Type" to "application/json"),
        )

    private fun storageV6Capabilities(readVersion: String = "1"): HttpResponse {
        val tables = buildJsonArray {
            add(buildJsonObject {
                put("name", "resource_view_states"); put("profile", "MR")
                put("key_scope", "actor"); put("policy_mode", "owner_only")
                put("binding", buildJsonObject { put("state", "active"); put("verified", true) })
            })
            if (readVersion == "2") {
                add(buildJsonObject {
                    put("name", "file_resource_view_states"); put("profile", "MR")
                    put("key_scope", "actor"); put("policy_mode", "owner_only")
                    put("binding", buildJsonObject { put("state", "active"); put("verified", true) })
                })
            }
        }
        val body = buildJsonObject {
            put("contract", "app-data-v5")
            put("app_slug", "ambulando")
            put("manifest_version", readVersion)
            put("manifest_sha256", if (readVersion == "2") "a1372dc90a9ed00d504ca2f10c523891851beab08f3e412bf9bdfad08464c2bf" else "2aa33c758776e0cbf3c77a102ea17495b07646085f37901ce30e0a67aec9fe91")
            put("storage_manifest_version", "6")
            put("storage_manifest_sha256", "687eda7ca74f4dc323fb5510400b199b7c4d39afc58ce043bd33050fa91e724c")
            put("read_profile", buildJsonObject { put("version", readVersion); put("verified", true) })
            put("ready", true)
            put("tables", tables)
        }
        return HttpResponse(200, jsonBody(body), mapOf("Content-Type" to "application/json"))
    }

    @Test fun unapprovedStorageManifestDoesNotBlockValidationChatUploadsOrHomeBanner() = runBlocking {
        val root = tempDir()
        val tower = SampleTower(File(root, "tower"), originUrl = "https://one.sample.invalid").also { it.prepare(TestKeys.NPUB) }
        val fake = FakeAppDataTower(workspaceId, appNpub, origin = tower.origin.url, advertised = true)
        val liveMessageId = u(701)
        var servedEvents = false
        val h = Harness(root, tower, fake) { request ->
            val path = URI(request.url).path
            when {
                path.endsWith("/capabilities") -> storageV6Capabilities(request.header("x-nstack-app-data-manifest-version") ?: "1")
                path.endsWith("/events") && request.url.contains("cursor=seed-0") -> {
                    servedEvents = true
                    eventsResponse(
                        "seed-2",
                        mapOf("row_version" to 1, "cursor" to "seed-1", "workspace_id" to workspaceId, "entity_type" to "resource_view_state", "operation" to "updated"),
                        mapOf("row_version" to 2, "cursor" to "seed-2", "workspace_id" to workspaceId, "entity_type" to "message", "entity_id" to liveMessageId, "channel_id" to SampleIds.NOTES, "operation" to "created"),
                    )
                }
                path.endsWith("/events") && request.url.contains("cursor=seed-2") -> eventsResponse("seed-2")
                path.endsWith("/messages/$liveMessageId") -> messageResponse(liveMessageId, "Inbound message survives storage v6 hold")
                else -> null
            }
        }
        try {
            withTimeout(45_000) {
                val c = h.connect()
                val ws = h.workspace(c)
                val partition = h.pool.store(c, ws)
                val cachedView = ViewStateRecord(workspaceId, ViewStateRecord.ResourceType.TASK, u(99), SampleIds.SCOPE_RESEARCH, SampleIds.NOTES, 4, 2, updatedAt = "2026-12-16T05:00:00Z")
                partition.writer.upsertViewStates(workspaceId, listOf(cachedView), complete = true)
                partition.writer.saveEventCursor(c.id, workspaceId, "seed-0")
                val boundary = WorkspaceBoundary.of(c, ws)
                partition.writer.setState(AccessConfirmation.key(workspaceId), AccessConfirmation.encode(boundary.id, c.signerNpub, System.currentTimeMillis()))

                val rt = h.runtimes.enable(c, ws)
                rt.awaitStarted()
                assertTrue("event catch-up must have run", servedEvents)
                assertTrue("workspace validation must succeed despite unapproved inbox storage v6", rt.validated)
                assertTrue("write gate must stay open for verified chat and uploads", rt.canSend)
                assertNull("no validation error should block the workspace", rt.validationIssue.value)
                assertEquals("seed-2", rt.store.reader.eventCursor(c.id, workspaceId))
                assertEquals("Inbound message survives storage v6 hold", rt.store.reader.message(workspaceId, liveMessageId)?.body)
                assertEquals(listOf(u(99)), rt.store.reader.viewStates(workspaceId).map { it.resourceId })

                // Simulate Home refresh: workspace, inbox, pins, directory.
                rt.sync.refreshWorkspace(c, ws, SyncPriority.VISIBLE, force = true)
                rt.sync.refreshInbox(c, ws, SyncPriority.VISIBLE, force = true)
                rt.sync.refreshPins(c, ws, SyncPriority.VISIBLE, force = true)
                rt.sync.refreshDirectory(c, ws, SyncPriority.VISIBLE, force = true)
                h.engine.waitUntilIdle()

                assertEquals("Home refresh must not raise global yellow App Data banner", emptyMap<String, String>(), rt.engine.snapshot().errors)
                assertEquals("cached view state stays intact", listOf(u(99)), rt.store.reader.viewStates(workspaceId).map { it.resourceId })
                assertTrue("generic RESOURCE_VIEW_STATE must never fall back to typed /resource-view-states", h.typedPersonalRequests.none { it.contains("/resource-view-states") })

                // Verified chat send with attachment succeeds.
                val staged = rt.outbox.stage(byteArrayOf(7, 8, 9), "photo.png")
                val sent = rt.outbox.send("chat works during storage v6 hold", emptyList(), ChatTarget(c.id, workspaceId, SampleIds.NOTES), c, ws, listOf(staged))!!
                waitFor(15_000) { rt.store.reader.sentMessage(workspaceId, sent.id) != null }

                // Composer image upload succeeds.
                val uploadFile = File(root, "composer-test.png").apply { writeBytes(byteArrayOf(1, 2, 3, 4, 5)) }
                val transfer = ComposerUploadTransfer(rt.engine, h.identity, rt.directTransport)
                val objectId = transfer.upload(
                    ComposerUploadJob(u(702), ChatTarget(c.id, workspaceId, SampleIds.NOTES), ws.appNpub, uploadFile, "image/png", "upload.png", Sha256Hex.of(uploadFile.readBytes()), null) {},
                    c,
                )
                assertTrue("composer upload must return storage object id", objectId.isNotEmpty())
            }
        } finally {
            h.close()
            root.deleteRecursively()
        }
    }

    @Test fun unresolvedCapabilitiesWithPinAndInboxEventsStillOpensChatUploadsAndRecovers() = runBlocking {
        val root = tempDir()
        val tower = SampleTower(File(root, "tower"), originUrl = "https://one.sample.invalid").also { it.prepare(TestKeys.NPUB) }
        val fake = FakeAppDataTower(workspaceId, appNpub, origin = tower.origin.url, advertised = true)
        fake.seed("personal_pins", u(801), buildJsonObject {
            put("resource_type", "task"); put("resource_id", u(802)); put("pinned", true); put("order_position", 0)
        })
        fake.seed("scope_orders", u(803), buildJsonObject {
            put("scope_ids", JsonArray(listOf(JsonPrimitive(SampleIds.SCOPE_RESEARCH))))
        })
        val liveMessageId = u(804)
        val failCapabilities = java.util.concurrent.atomic.AtomicBoolean(true)
        val h = Harness(root, tower, fake) { request ->
            val path = URI(request.url).path
            when {
                failCapabilities.get() && path.endsWith("/capabilities") -> HttpResponse(503, """{"code":"app_data_unavailable"}""".toByteArray(), mapOf("Content-Type" to "application/json"))
                path.endsWith("/events") && request.url.contains("cursor=outage-0") -> eventsResponse(
                    "outage-3",
                    mapOf("row_version" to 1, "cursor" to "outage-1", "workspace_id" to workspaceId, "entity_type" to "personal_pin", "operation" to "updated"),
                    mapOf("row_version" to 2, "cursor" to "outage-2", "workspace_id" to workspaceId, "entity_type" to "resource_view_state", "operation" to "updated"),
                    mapOf("row_version" to 3, "cursor" to "outage-3", "workspace_id" to workspaceId, "entity_type" to "message", "entity_id" to liveMessageId, "channel_id" to SampleIds.NOTES, "operation" to "created"),
                )
                path.endsWith("/events") && request.url.contains("cursor=outage-3") -> eventsResponse("outage-3")
                path.endsWith("/messages/$liveMessageId") -> messageResponse(liveMessageId, "Message survives pin+inbox App Data 503")
                else -> null
            }
        }
        try {
            withTimeout(45_000) {
                val c = h.connect()
                val ws = h.workspace(c)
                val partition = h.pool.store(c, ws)
                val cachedPin = PinRecord.parse(buildJsonObject {
                    put("id", u(800)); put("workspace_id", workspaceId); put("resource_type", "task")
                    put("resource_id", u(805)); put("pinned", true); put("order_position", 0)
                    put("row_version", 1); put("updated_at", "2026-12-16T05:00:00Z")
                })
                partition.writer.upsertPins(c.id, workspaceId, listOf(cachedPin), complete = true)
                partition.writer.saveEventCursor(c.id, workspaceId, "outage-0")

                val rt = h.runtimes.enable(c, ws)
                rt.awaitStarted()
                assertTrue("validation must succeed despite App Data 503 with pin+inbox events", rt.validated)
                assertTrue("write gate must open for verified chat and uploads", rt.canSend)
                assertNull(rt.validationIssue.value)
                assertEquals("outage-3", rt.store.reader.eventCursor(c.id, workspaceId))
                assertEquals("Message survives pin+inbox App Data 503", rt.store.reader.message(workspaceId, liveMessageId)?.body)

                rt.sync.refreshWorkspace(c, ws, SyncPriority.VISIBLE, force = true)
                rt.sync.refreshInbox(c, ws, SyncPriority.VISIBLE, force = true)
                rt.sync.refreshPins(c, ws, SyncPriority.VISIBLE, force = true)
                rt.sync.refreshDirectory(c, ws, SyncPriority.VISIBLE, force = true)
                waitFor(10_000) { rt.store.reader.members(workspaceId).isNotEmpty() }

                assertEquals("no App Data Unresolved error banner during outage", emptyMap<String, String>(), rt.engine.snapshot().errors)
                assertEquals("cached pin preserved during hold", true, rt.store.reader.pin(c.id, workspaceId, PinRecord.ResourceType.TASK, u(805))?.pinned)
                assertTrue("zero typed personal requests while unresolved: ${h.typedPersonalRequests}", h.typedPersonalRequests.isEmpty())

                // Chat send & composer upload succeed while App Data is 503.
                val sent = rt.outbox.send("chat during 503", emptyList(), ChatTarget(c.id, workspaceId, SampleIds.NOTES), c, ws)!!
                waitFor(15_000) { rt.store.reader.sentMessage(workspaceId, sent.id) != null }
                val uploadFile = File(root, "outage-upload.png").apply { writeBytes(byteArrayOf(9, 8, 7, 6)) }
                val uploadedId = ComposerUploadTransfer(rt.engine, h.identity, rt.directTransport).upload(
                    ComposerUploadJob(u(806), ChatTarget(c.id, workspaceId, SampleIds.NOTES), ws.appNpub, uploadFile, "image/png", "outage.png", Sha256Hex.of(uploadFile.readBytes()), null) {},
                    c,
                )
                assertTrue(uploadedId.isNotEmpty())

                // Queue a pin write while still unresolved: must stay held (no typed fallback).
                rt.writes.submit(WriteIntent(WriteKind.PIN_SET, u(809), buildJsonObject {
                    put("resource_type", "task"); put("pinned", true); put("expected_row_version", 0); put("mutation_id", "99999999-9999-4999-8999-999999999999")
                }), c, ws)
                assertTrue("still zero typed personal requests", h.typedPersonalRequests.isEmpty())

                // Now App Data recovers: automatic retry resolves routes, catches up deferred pins/scope-order, and drains held pin write.
                failCapabilities.set(false)
                waitFor(25_000) {
                    rt.appData.route(AppDataFamily.PERSONAL_PIN, workspaceId, ws.appNpub) == AppDataRoute.GENERIC &&
                        rt.store.reader.pin(c.id, workspaceId, PinRecord.ResourceType.TASK, u(802))?.pinned == true &&
                        rt.store.reader.pin(c.id, workspaceId, PinRecord.ResourceType.TASK, u(809))?.pinned == true &&
                        rt.store.reader.state(WorkspaceSync.scopeOrderKey(workspaceId))?.contains(SampleIds.SCOPE_RESEARCH) == true
                }
                assertEquals(emptyMap<String, String>(), rt.engine.snapshot().errors)
                assertTrue(
                    "recovery must never use typed pin or scope-order routes: ${h.typedPersonalRequests}",
                    h.typedPersonalRequests.none { it.contains("/me/pins") || it.contains("/record-sync/priority") || it.endsWith("/me/scope-order") },
                )
            }
        } finally {
            h.close()
            root.deleteRecursively()
        }
    }

    @Test fun heldPreviouslyGenericWorkspaceRestoresHeldOnColdStartAndRecoversOnManualRetry() = runBlocking {
        val root = tempDir()
        val tower = SampleTower(File(root, "tower"), originUrl = "https://one.sample.invalid").also { it.prepare(TestKeys.NPUB) }
        val fake = FakeAppDataTower(workspaceId, appNpub, origin = tower.origin.url, advertised = true)
        fake.seed("personal_pins", u(901), buildJsonObject {
            put("resource_type", "task"); put("resource_id", u(902)); put("pinned", true); put("order_position", 0)
        })
        val refuseCapabilities = java.util.concurrent.atomic.AtomicBoolean(false)
        val first = Harness(root, tower, fake) { request ->
            if (refuseCapabilities.get() && URI(request.url).path.endsWith("/capabilities")) {
                HttpResponse(404, """{"code":"unavailable"}""".toByteArray(), mapOf("Content-Type" to "application/json"))
            } else null
        }
        val connection: ConnectionRecord
        try {
            withTimeout(30_000) {
                connection = first.connect()
                val ws = first.workspace(connection)
                val rt = first.runtimes.enable(connection, ws)
                waitFor(15_000) { rt.canSend && rt.appData.route(AppDataFamily.PERSONAL_PIN, workspaceId, ws.appNpub) == AppDataRoute.GENERIC }
                refuseCapabilities.set(true)
                rt.appData.resolve(rt.sync.api(connection), force = true)
                assertEquals(AppDataRoute.HELD, rt.appData.route(AppDataFamily.PERSONAL_PIN, workspaceId, ws.appNpub))
            }
        } finally {
            first.close()
        }

        // Cold restart on the same persisted catalog + workspace partition while capabilities is still refused.
        val workspacesGate = CompletableDeferred<Unit>()
        val second = Harness(root, tower, fake) { request ->
            val path = URI(request.url).path
            if (path == "/api/v4/flightdeck-pg/workspaces") workspacesGate.await()
            if (refuseCapabilities.get() && path.endsWith("/capabilities")) {
                HttpResponse(404, """{"code":"unavailable"}""".toByteArray(), mapOf("Content-Type" to "application/json"))
            } else null
        }
        try {
            withTimeout(45_000) {
                val ws = second.workspace(connection)
                val rt = second.runtimes.enable(connection, ws)
                // Immediately after enable() (before network workspaces() even finishes), persisted HELD must already be restored.
                assertEquals(AppDataRoute.HELD, rt.appData.route(AppDataFamily.PERSONAL_PIN, workspaceId, ws.appNpub))
                assertNotNull(rt.appData.decision(AppDataFamily.PERSONAL_PIN))
                workspacesGate.complete(Unit)
                rt.awaitStarted()

                assertTrue(rt.validated)
                assertTrue(rt.canSend)
                rt.sync.refreshPins(connection, ws, SyncPriority.VISIBLE, force = true)
                rt.sync.refreshInbox(connection, ws, SyncPriority.VISIBLE, force = true)
                rt.sync.refreshDirectory(connection, ws, SyncPriority.VISIBLE, force = true)
                assertEquals(emptyMap<String, String>(), rt.engine.snapshot().errors)
                assertTrue(
                    "recovery must never use typed pin or scope-order routes: ${second.typedPersonalRequests}",
                    second.typedPersonalRequests.none { it.contains("/me/pins") || it.contains("/record-sync/priority") || it.endsWith("/me/scope-order") },
                )

                // Chat send succeeds while held.
                val sent = rt.outbox.send("chat while held after restart", emptyList(), ChatTarget(connection.id, workspaceId, SampleIds.NOTES), connection, ws)!!
                waitFor(15_000) { rt.store.reader.sentMessage(workspaceId, sent.id) != null }

                // Capabilities recovers -> explicit manual refresh retry resolves HELD -> GENERIC and catches up pins.
                refuseCapabilities.set(false)
                rt.retryAppDataRoutes()
                waitFor(15_000) {
                    rt.appData.route(AppDataFamily.PERSONAL_PIN, workspaceId, ws.appNpub) == AppDataRoute.GENERIC &&
                        rt.store.reader.pin(connection.id, workspaceId, PinRecord.ResourceType.TASK, u(902))?.pinned == true
                }
                assertEquals(emptyMap<String, String>(), rt.engine.snapshot().errors)
                assertTrue(
                    "recovery must never use typed pin or scope-order routes: ${second.typedPersonalRequests}",
                    second.typedPersonalRequests.none { it.contains("/me/pins") || it.contains("/record-sync/priority") || it.endsWith("/me/scope-order") },
                )
            }
        } finally {
            workspacesGate.complete(Unit)
            second.close()
            root.deleteRecursively()
        }
    }

    @Test fun coldStartRestoresPersistedGenericRoutesBeforeRememberedReadsRun() = runBlocking {
        val root = tempDir()
        val tower = SampleTower(File(root, "tower"), originUrl = "https://one.sample.invalid").also { it.prepare(TestKeys.NPUB) }
        val fake = FakeAppDataTower(workspaceId, appNpub, origin = tower.origin.url, advertised = true)
        fake.seed("personal_pins", u(951), buildJsonObject {
            put("resource_type", "task"); put("resource_id", u(952)); put("pinned", true); put("order_position", 0)
        })
        val first = Harness(root, tower, fake)
        val connection: ConnectionRecord
        try {
            withTimeout(30_000) {
                connection = first.connect()
                val ws = first.workspace(connection)
                val rt = first.runtimes.enable(connection, ws)
                waitFor(15_000) { rt.canSend && rt.appData.route(AppDataFamily.PERSONAL_PIN, workspaceId, ws.appNpub) == AppDataRoute.GENERIC }
            }
        } finally {
            first.close()
        }

        val workspacesGate = CompletableDeferred<Unit>()
        val second = Harness(root, tower, fake) { request ->
            if (URI(request.url).path == "/api/v4/flightdeck-pg/workspaces") workspacesGate.await()
            null
        }
        try {
            withTimeout(30_000) {
                val ws = second.workspace(connection)
                val rt = second.runtimes.enable(connection, ws)
                // Before network validation completes, persisted GENERIC routes must already be active (never transiently HELD).
                assertEquals(AppDataRoute.GENERIC, rt.appData.route(AppDataFamily.PERSONAL_PIN, workspaceId, ws.appNpub))
                assertEquals(AppDataRoute.GENERIC, rt.appData.route(AppDataFamily.RESOURCE_VIEW_STATE, workspaceId, ws.appNpub))
                assertEquals(AppDataRoute.GENERIC, rt.appData.route(AppDataFamily.SCOPE_ORDER, workspaceId, ws.appNpub))
                rt.sync.refreshPins(connection, ws, SyncPriority.VISIBLE, force = true)
                waitFor(10_000) { rt.store.reader.pin(connection.id, workspaceId, PinRecord.ResourceType.TASK, u(952))?.pinned == true }
                assertEquals(emptyMap<String, String>(), rt.engine.snapshot().errors)
            }
        } finally {
            workspacesGate.complete(Unit)
            second.close()
            root.deleteRecursively()
        }
    }

    @Test fun nonAppDataErrorsStillPreserveEventReplayCursor() = runBlocking {
        val root = tempDir()
        val tower = SampleTower(File(root, "tower"), originUrl = "https://one.sample.invalid").also { it.prepare(TestKeys.NPUB) }
        val fake = FakeAppDataTower(workspaceId, appNpub, origin = tower.origin.url, advertised = false)
        val failTypedViewStates = java.util.concurrent.atomic.AtomicBoolean(true)
        val h = Harness(root, tower, fake) { request ->
            val path = URI(request.url).path
            when {
                path.endsWith("/events") && request.url.contains("cursor=seed-0") -> eventsResponse(
                    "seed-1",
                    mapOf("row_version" to 1, "cursor" to "seed-1", "workspace_id" to workspaceId, "entity_type" to "resource_view_state", "operation" to "updated"),
                )
                path.endsWith("/events") && request.url.contains("cursor=seed-1") -> eventsResponse("seed-1")
                failTypedViewStates.get() && path.endsWith("/resource-view-states") ->
                    HttpResponse(500, """{"code":"internal_error"}""".toByteArray(), mapOf("Content-Type" to "application/json"))
                else -> null
            }
        }
        try {
            withTimeout(30_000) {
                val c = h.connect()
                val ws = h.workspace(c)
                val partition = h.pool.store(c, ws)
                partition.writer.saveEventCursor(c.id, workspaceId, "seed-0")

                val rt = h.runtimes.enable(c, ws)
                rt.awaitStarted()
                // Real HTTP 500 on a resolved route must NOT advance the event cursor (exact replay preserved).
                assertEquals("seed-0", rt.store.reader.eventCursor(c.id, workspaceId))

                // Once the server recovers, the cursor advances and replays cleanly.
                failTypedViewStates.set(false)
                rt.start(foreground = true, force = true)
                rt.awaitStarted()
                assertEquals("seed-1", rt.store.reader.eventCursor(c.id, workspaceId))
                assertTrue(rt.validated)
                assertTrue(rt.canSend)
            }
        } finally {
            h.close()
            root.deleteRecursively()
        }
    }
}
