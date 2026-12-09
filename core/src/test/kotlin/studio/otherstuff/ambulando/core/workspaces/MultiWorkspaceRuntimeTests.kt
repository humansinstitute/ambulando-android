package studio.otherstuff.ambulando.core.workspaces

import kotlinx.coroutines.async
import studio.otherstuff.ambulando.core.store.state
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.crypto.IdentityService
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.sample.SampleTower
import studio.otherstuff.ambulando.core.store.ChatTarget
import studio.otherstuff.ambulando.core.store.ConnectionRecord
import studio.otherstuff.ambulando.core.store.WriteIntent
import studio.otherstuff.ambulando.core.store.WriteKind
import studio.otherstuff.ambulando.core.store.connections
import studio.otherstuff.ambulando.core.store.writes
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.WorkspaceStorePool
import studio.otherstuff.ambulando.core.store.latestMessages
import studio.otherstuff.ambulando.core.store.outbox
import studio.otherstuff.ambulando.core.store.waitFor
import studio.otherstuff.ambulando.core.store.workspaces
import studio.otherstuff.ambulando.core.sync.SyncEngine
import studio.otherstuff.ambulando.core.sync.SyncPriority
import studio.otherstuff.ambulando.core.sync.WorkspaceSync
import studio.otherstuff.ambulando.core.sync.catchUpEventsAndWait
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.support.makeIdentity
import studio.otherstuff.ambulando.core.support.tempDir
import studio.otherstuff.ambulando.core.transport.EventChunks
import studio.otherstuff.ambulando.core.transport.EventStreamTransport
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpResponseHead
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import java.io.File
import java.net.URI
import java.util.Collections

/**
 * Two synthetic Towers serving the SAME workspace ids to the same identity, driven through real stores, partitions, a shared
 * scheduler and real signing. Nothing here is evidence of live Tower behaviour.
 */
class MultiWorkspaceRuntimeTests {
    private class World(val identity: IdentityService, val a: SampleTower, val b: SampleTower) {
        val posts = Collections.synchronizedList(ArrayList<String>())
        private fun route(url: String): SampleTower = if (URI(url).host == b.origin.host) b else a
        @Volatile var beforeRequest: suspend (HttpRequest) -> Unit = {}
        val http = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                beforeRequest(request)
                if (request.method == "POST" && request.url.substringBefore('?').endsWith("/messages")) posts.add(URI(request.url).host)
                return route(request.url).send(request)
            }
        }
        val events = object : EventStreamTransport {
            override suspend fun open(request: HttpRequest): Pair<HttpResponseHead, EventChunks> = route(request.url).events.open(request)
        }
        val engine = SyncEngine(maxConcurrent = 4, maxPerGroup = 3)
        val catalog: LocalStore = LocalStore(tempDir())
        val pool = WorkspaceStorePool(catalog, File(tempDir(), "Workspaces"))
        val cacheRoot = tempDir()
        var requireAppUpdate = false
        val runtimes = WorkspaceRuntimes(catalog, pool) { hook ->
            RuntimeEnvironment(engine, identity, http, events, null, tempDir(), tempDir(), tempDir(), null, Dispatchers.Unconfined, hook, fileCacheRoot = cacheRoot,
                applicationRuntime = { _,_,_ -> if(requireAppUpdate) AppUpdateRequiredRuntime("Owner approval is needed; cached work is preserved") else null })
        }
        val catalogSync = WorkspaceSync(catalog, engine, identity, http)

        suspend fun connect(tower: SampleTower): ConnectionRecord {
            val c = catalogSync.connect(tower.origin)
            runtimes.discover(c, SyncPriority.USER, true)
            withTimeout(15_000) { engine.waitUntilIdle() }
            return c
        }

        suspend fun studio(c: ConnectionRecord) = catalog.reader.workspaces(c.id).first { it.id == SampleIds.STUDIO }
    }

    private fun world(): World = runBlocking {
        val identity = makeIdentity()
        val a = SampleTower(tempDir(), originUrl = "https://one.sample.invalid").also { it.prepare(TestKeys.NPUB) }
        val b = SampleTower(tempDir(), originUrl = "https://two.sample.invalid").also { it.prepare(TestKeys.NPUB) }
        World(identity, a, b)
    }

    private fun <T> test(block: suspend World.() -> T): T = runBlocking { val w = world(); try { withTimeout(60_000) { w.block() } } finally { runCatching { w.runtimes.close() }; w.engine.close() } }

    private suspend fun World.settle() { withTimeout(20_000) { engine.waitUntilIdle() } }

    @Test fun appUpdateRequirementKeepsCachedWorkspaceAndRebuildsOnlyAfterVerifiedModeChanges() = test {
        val connection=connect(a);val workspace=studio(connection)
        val original=runtimes.enable(connection,workspace)
        waitFor(20_000) { original.canSend };settle()
        val cached=original.store.reader.latestMessages(workspace.id,SampleIds.GENERAL,20)
        val partition=original.store.path
        requireAppUpdate=true
        runtimes.invalidateApplication(original.boundary)
        assertFalse(original.canSend)
        val held=runtimes.enable(connection,workspace)
        held.awaitStarted();settle()
        assertFalse(held.canSend)
        assertFalse(held.workspace.accessRemoved)
        assertEquals(partition,held.store.path)
        assertEquals(cached,held.store.reader.latestMessages(workspace.id,SampleIds.GENERAL,20))
        assertTrue(catalog.reader.workspaces(connection.id).any { it.id==workspace.id && !it.accessRemoved })
        requireAppUpdate=false
        runtimes.invalidateApplication(held.boundary)
        val updated=runtimes.enable(connection,workspace)
        waitFor(20_000) {updated.canSend};settle()
        assertTrue(updated !== held);assertEquals(partition,updated.store.path)
        assertEquals(cached,updated.store.reader.latestMessages(workspace.id,SampleIds.GENERAL,20))
    }

    @Test fun uploadedBytesStayWithOriginatingBoundaryThroughFailureRetrySendAndReopen() = test {
        val ca = connect(a); val cb = connect(b)
        val ra = runtimes.enable(ca, studio(ca)); val rb = runtimes.enable(cb, studio(cb))
        waitFor(20_000) { ra.canSend && rb.canSend }; settle()
        val target = ChatTarget(ca.id, SampleIds.STUDIO, SampleIds.GENERAL)
        val bytes = byteArrayOf(1, 8, 3, 9)
        var draft = ""; var objectId: String? = null
        val host = object : studio.otherstuff.ambulando.core.chat.UploadTokenHost {
            override val uploadTarget = target
            override val uploadText get() = draft
            override fun replaceUploadToken(token: String, replacement: String): Boolean {
                if (!draft.contains(token)) return false
                val id = replacement.substringAfter("storage://").substringBefore(')')
                org.junit.Assert.assertArrayEquals(bytes, ra.fileCache!!.attachment(target.workspaceId, id)!!.readBytes())
                draft = draft.replace(token, replacement); objectId = id
                return true
            }
        }
        ra.uploads.attach(host)
        a.offline = true
        draft = ra.uploads.paste(listOf(studio.otherstuff.ambulando.core.chat.PastedItem(studio.otherstuff.ambulando.core.chat.UploadToken.Kind.IMAGE, read = { bytes })), target, ra.workspace.appNpub, "message").single()
        waitFor(10_000) { ra.uploads.items.value.any { it.phase is studio.otherstuff.ambulando.core.chat.ComposerUpload.Phase.Failed } }
        val failed = ra.uploads.items.value.single()
        assertTrue(failed.retryable); assertTrue(objectId == null)
        assertTrue(ra.fileCache!!.root.walkTopDown().none { it.isFile })
        a.offline = false; ra.uploads.retry(failed.id)
        waitFor(10_000) { objectId != null || ra.uploads.items.value.any { it.phase is studio.otherstuff.ambulando.core.chat.ComposerUpload.Phase.Failed } }
        org.junit.Assert.assertNotNull("Retry must complete: ${ra.uploads.items.value.map { it.phase }} draft=$draft", objectId)
        val id = objectId!!
        assertTrue(ra.uploads.items.value.isEmpty())
        assertTrue(rb.fileCache!!.attachment(target.workspaceId, id) == null)
        // Send/reopen does not depend on staging, coordinator state, or the server still being online.
        ra.outbox.send(draft, emptyList(), target, ca, ra.workspace); settle()
        assertTrue(ra.store.reader.latestMessages(target.workspaceId, target.channelId, 500).any { it.body == draft })
        val reopened = studio.otherstuff.ambulando.core.sync.FileCache(File(cacheRoot, ra.boundary.id))
        org.junit.Assert.assertArrayEquals(bytes, reopened.attachment(target.workspaceId, id)!!.readBytes())
        for (foreign in listOf(ra.boundary.copy(origin = b.origin.url), ra.boundary.copy(signerNpub = "another-identity"), ra.boundary.copy(appNpub = "another-app"))) {
            assertTrue(studio.otherstuff.ambulando.core.sync.FileCache(File(cacheRoot, foreign.id)).attachment(target.workspaceId, id) == null)
        }
        // A caller cannot route an upload into another workspace through this runtime, even on the same connection.
        val requests = java.util.concurrent.atomic.AtomicInteger()
        beforeRequest = { requests.incrementAndGet() }
        ra.uploads.paste(listOf(studio.otherstuff.ambulando.core.chat.PastedItem(studio.otherstuff.ambulando.core.chat.UploadToken.Kind.IMAGE, read = { bytes })), target.copy(workspaceId = "00000000-0000-4000-8000-000000000099"), ra.workspace.appNpub, "message")
        waitFor(10_000) { ra.uploads.items.value.any { it.phase is studio.otherstuff.ambulando.core.chat.ComposerUpload.Phase.Failed } }
        assertEquals(0, requests.get())
        ra.uploads.detach(host)
    }

    @Test fun reportWaitsForValidationThenObservesReadyWithoutChangingDirectGetOrPostGate() = test {
        val ca = connect(a)
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        beforeRequest = { request ->
            if (URI(request.url).path == "/api/v4/flightdeck-pg/workspaces") {
                entered.complete(Unit); release.await()
            }
        }
        val ra = runtimes.enable(ca, studio(ca))
        entered.await()
        assertFalse(ra.readinessSnapshot().ready)
        var directRequests = 0
        val previous = beforeRequest
        beforeRequest = { request -> directRequests++; previous(request) }
        val requestUrl = ca.origin + "/api/v4/flightdeck-pg/workspaces/" + ra.workspace.id + "/scopes"
        // A mutation is refused before any HTTP while the write gate is closed; a pure read only needs the (open) read gate.
        assertTrue(runCatching { ra.directTransport.send(HttpRequest("POST", requestUrl)) }.exceptionOrNull() is studio.otherstuff.ambulando.core.sync.WritesNotReady)
        assertEquals("closed direct write gate must refuse before HTTP", 0, directRequests)
        assertFalse(runCatching { ra.directTransport.send(HttpRequest("GET", requestUrl)) }.exceptionOrNull() is studio.otherstuff.ambulando.core.sync.WritesNotReady)
        assertEquals("a direct read passes the read gate", 1, directRequests)
        val observed = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.currentCoroutineContext()).async {
            ra.readiness.first { it.ready }
        }
        release.complete(Unit)
        val ready = observed.await()
        assertTrue(ready.ready)
        assertEquals(ra.readinessSnapshot(), ready)
        ra.closeGates()
        assertFalse(ra.readinessSnapshot().ready)
        assertNotEquals(ready.reads.generation, ra.readinessSnapshot().reads.generation)
        assertNotEquals(ready.writes.generation, ra.readinessSnapshot().writes.generation)
    }

    @Test fun reportReadinessExposesValidationFailureAndLaterRecovery() = test {
        val ca = connect(a)
        a.offline = true
        val ra = runtimes.enable(ca, studio(ca))
        ra.awaitStarted()
        assertFalse(ra.readinessSnapshot().ready)
        assertTrue(ra.readiness.first { it.issue != null }.issue != null)
        a.offline = false
        ra.start(foreground = false, force = true)
        val ready = ra.readiness.first { it.ready && it.issue == null }
        assertTrue(ready.ready)
    }

    @Test fun identicalWorkspaceIdsOnTwoTowersRunSideBySideWithSeparateStoresAndWrites() = test {
        val ca = connect(a); val cb = connect(b)
        assertNotEquals(ca.id, cb.id)
        val ra = runtimes.enable(ca, studio(ca)); val rb = runtimes.enable(cb, studio(cb))
        waitFor(20_000) { ra.canSend && rb.canSend }; settle()
        assertEquals(ra.workspace.id, rb.workspace.id)
        assertNotEquals(ra.boundary.id, rb.boundary.id)
        assertNotEquals(ra.store.path, rb.store.path)
        val general = SampleIds.GENERAL
        assertTrue(ra.store.reader.latestMessages(SampleIds.STUDIO, general, 50).isNotEmpty())
        assertTrue(rb.store.reader.latestMessages(SampleIds.STUDIO, general, 50).isNotEmpty())

        // A write composed in A's runtime is signed for and sent to A's Tower only.
        ra.outbox.send("only for tower one", emptyList(), ChatTarget(ca.id, SampleIds.STUDIO, general), ca, studio(ca))
        settle()
        assertEquals(listOf("one.sample.invalid"), posts.toList())
        assertTrue(ra.store.reader.latestMessages(SampleIds.STUDIO, general, 500).any { it.body == "only for tower one" })
        assertFalse(rb.store.reader.latestMessages(SampleIds.STUDIO, general, 500).any { it.body == "only for tower one" })
        assertTrue(rb.store.reader.outbox(cb.id, cb.signerNpub).isEmpty())
    }

    @Test fun pausingOneWorkspaceLeavesTheOtherSyncingAndKeepsPausedWorkSafe() = test {
        val ca = connect(a); val cb = connect(b)
        val ra = runtimes.enable(ca, studio(ca)); val rb = runtimes.enable(cb, studio(cb))
        waitFor(20_000) { ra.canSend && rb.canSend }; settle()
        runtimes.disable(ra.boundary.id)
        assertFalse(ra.canSend); assertFalse(ra.activity.isOpen)
        // A draft/outbox write while paused is local only: it is durable and nothing is sent.
        ra.outbox.send("queued while paused", emptyList(), ChatTarget(ca.id, SampleIds.STUDIO, SampleIds.GENERAL), ca, studio(ca))
        a.postAsMember(body = "tower one news")
        b.postAsMember(body = "tower two news")
        rb.sync.catchUpEventsAndWait(cb, rb.workspace)
        waitFor(20_000) { rb.store.reader.latestMessages(SampleIds.STUDIO, SampleIds.GENERAL, 500).any { it.body == "tower two news" } }
        assertFalse(ra.store.reader.latestMessages(SampleIds.STUDIO, SampleIds.GENERAL, 500).any { it.body == "tower one news" })
        assertTrue(posts.isEmpty())
        assertEquals("queued while paused", ra.store.reader.outbox(ca.id, ca.signerNpub).single().body)
        // Re-enable: revalidated and caught up first, then the queued message is sent exactly once.
        runtimes.enable(ca, studio(ca))
        waitFor(20_000) { ra.canSend }; settle()
        waitFor(20_000) { posts.size == 1 }
        assertEquals(listOf("one.sample.invalid"), posts.toList())
        assertTrue(ra.store.reader.latestMessages(SampleIds.STUDIO, SampleIds.GENERAL, 500).any { it.body == "tower one news" })
        waitFor(20_000) { ra.store.reader.outbox(ca.id, ca.signerNpub).isEmpty() }
        assertEquals(null, ra.validationIssue.value)
    }

    @Test fun lostAccessClosesWritesButKeepsReceivedContentAndPendingWork() = test {
        val ca = connect(a); val cb = connect(b)
        val ra = runtimes.enable(ca, studio(ca)); val rb = runtimes.enable(cb, studio(cb))
        waitFor(20_000) { ra.canSend && rb.canSend }; settle()
        a.revokedWorkspaces = setOf(SampleIds.STUDIO)
        runtimes.discover(ca, SyncPriority.USER, true); settle()
        assertTrue(ra.workspace.accessRemoved)
        assertFalse(ra.canSend)
        assertTrue("received content stays readable", ra.store.reader.latestMessages(SampleIds.STUDIO, SampleIds.GENERAL, 50).isNotEmpty())
        // A write attempted afterwards stays queued and is not sent with any connection.
        ra.outbox.send("after loss", emptyList(), ChatTarget(ca.id, SampleIds.STUDIO, SampleIds.GENERAL), ca, ra.workspace)
        settle()
        assertTrue(posts.isEmpty())
        assertEquals(1, ra.store.reader.outbox(ca.id, ca.signerNpub).size)
        // The other Tower is untouched and still sends.
        assertTrue(rb.canSend)
        rb.outbox.send("still fine", emptyList(), ChatTarget(cb.id, SampleIds.STUDIO, SampleIds.GENERAL), cb, studio(cb))
        settle()
        assertEquals(listOf("two.sample.invalid"), posts.toList())
        // Access returns: nothing is sent until the runtime revalidates, then the pending message goes to its own Tower.
        a.revokedWorkspaces = emptySet()
        runtimes.discover(ca, SyncPriority.USER, true); settle()
        assertFalse(ra.workspace.accessRemoved)
        assertFalse("write gate stays shut until revalidation", ra.canSend)
        runtimes.enable(ca, studio(ca))
        waitFor(20_000) { ra.canSend }; settle()
        waitFor(20_000) { posts.toList() == listOf("two.sample.invalid", "one.sample.invalid") }
    }

    private suspend fun World.coldRuntime(c: ConnectionRecord): WorkspaceRuntime {
        val first = runtimes.enable(c, studio(c))
        waitFor(20_000) { first.canSend }; settle()
        assertTrue("confirmation remembered", AccessConfirmation.isFresh(first.store.reader.state(AccessConfirmation.key(first.workspace.id)), first.boundary.id, c.signerNpub, System.currentTimeMillis()))
        runtimes.invalidateApplication(first.boundary)
        return first
    }

    @Test fun aColdStartOpensFromTheRememberedConfirmationWhileTheListingIsStillOutstanding() = test {
        val ca = connect(a)
        val first = coldRuntime(ca)
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        beforeRequest = { request -> if (URI(request.url).path == "/api/v4/flightdeck-pg/workspaces") { entered.complete(Unit); release.await() } }
        val cold = runtimes.enable(ca, studio(ca))
        assertTrue(cold !== first)
        entered.await()
        waitFor(20_000) { cold.canSend }
        assertTrue("write gate open before the background re-check answered", cold.readinessSnapshot().ready)
        assertEquals("a direct write is not refused", false, runCatching { cold.directTransport.send(HttpRequest("POST", ca.origin + "/api/v4/flightdeck-pg/workspaces/" + cold.workspace.id + "/scopes")) }.exceptionOrNull() is studio.otherstuff.ambulando.core.sync.WritesNotReady)
        release.complete(Unit); cold.awaitStarted(); settle()
        assertTrue(cold.canSend); assertEquals(null, cold.validationIssue.value)
    }

    @Test fun anUnreachableServerKeepsARememberedConfirmationOpenWithoutAnError() = test {
        val ca = connect(a)
        coldRuntime(ca)
        a.offline = true
        val cold = runtimes.enable(ca, studio(ca))
        cold.awaitStarted(); settle()
        assertTrue(cold.canSend); assertEquals(null, cold.validationIssue.value)
    }

    @Test fun aBackgroundRecheckThatFindsAccessGoneClosesTheGatesAndForgetsTheConfirmation() = test {
        val ca = connect(a)
        val first = coldRuntime(ca)
        a.revokedWorkspaces = setOf(SampleIds.STUDIO)
        val cold = runtimes.enable(ca, studio(ca))
        waitFor(20_000) { cold.workspace.accessRemoved }; settle()
        assertFalse(cold.canSend); assertFalse(cold.activity.isOpen)
        assertFalse(AccessConfirmation.isFresh(first.store.reader.state(AccessConfirmation.key(cold.workspace.id)), cold.boundary.id, ca.signerNpub, System.currentTimeMillis()))
    }

    @Test fun aRememberedConfirmationLapsesAfterAWeekAndIsBoundToItsAccountAndBoundary() {
        val now = 10_000_000_000L
        val fresh = AccessConfirmation.encode("b1", "npubA", now - AccessConfirmation.LIFETIME_MILLIS + 1_000)
        assertTrue(AccessConfirmation.isFresh(fresh, "b1", "npubA", now))
        assertFalse("expired", AccessConfirmation.isFresh(AccessConfirmation.encode("b1", "npubA", now - AccessConfirmation.LIFETIME_MILLIS), "b1", "npubA", now))
        assertFalse("other account", AccessConfirmation.isFresh(fresh, "b1", "npubB", now))
        assertFalse("other boundary", AccessConfirmation.isFresh(fresh, "b2", "npubA", now))
        assertFalse("from the future", AccessConfirmation.isFresh(AccessConfirmation.encode("b1", "npubA", now + 3_600_000), "b1", "npubA", now))
        assertFalse("cleared", AccessConfirmation.isFresh("", "b1", "npubA", now))
        assertFalse("garbage", AccessConfirmation.isFresh("{", "b1", "npubA", now))
    }

    @Test fun nothingIsSentUntilTheBoundaryHasBeenRevalidatedAfterAResume() = test {
        val ca = connect(a)
        a.offline = true
        val ra = runtimes.enable(ca, studio(ca))
        kotlinx.coroutines.delay(500)
        assertTrue("reads are open for cached navigation", ra.activity.isOpen)
        assertFalse("but access could not be revalidated", ra.canSend)
        ra.awaitStarted()
        assertTrue(ra.validationIssue.value?.contains("validation failed") == true)
        ra.outbox.send("composed offline", emptyList(), ChatTarget(ca.id, SampleIds.STUDIO, SampleIds.GENERAL), ca, studio(ca))
        a.offline = false
        // Even a direct kick (not through the runtime) cannot send through the closed write gate.
        ra.outbox.kick(ca); kotlinx.coroutines.delay(500); settle()
        assertTrue(posts.isEmpty())
        assertEquals(1, ra.store.reader.outbox(ca.id, ca.signerNpub).size)
        // A resume revalidates, catches up, opens the gate and only then sends - once.
        runtimes.enable(ca, studio(ca))
        waitFor(20_000) { posts.size == 1 }; settle()
        assertEquals(listOf("one.sample.invalid"), posts.toList())
        waitFor(20_000) { ra.store.reader.outbox(ca.id, ca.signerNpub).isEmpty() }
    }

    @Test fun disconnectRetiresOnlyThatTowerAndAReconnectStartsFresh() = test {
        val ca = connect(a); val cb = connect(b)
        val ra = runtimes.enable(ca, studio(ca)); val rb = runtimes.enable(cb, studio(cb))
        waitFor(20_000) { ra.canSend && rb.canSend }; settle()
        a.offline = true
        ra.outbox.send("never to be resurrected", emptyList(), ChatTarget(ca.id, SampleIds.STUDIO, SampleIds.GENERAL), ca, studio(ca))
        runtimes.removeConnection(ca)
        // An offline attempt before disconnect is legitimate; only a later attempt would resurrect retired work.
        val postsAtDisconnect = posts.size
        a.offline = false
        assertTrue(runtimes.runtime(ra.boundary.id) == null)
        assertTrue(rb.canSend)
        val ca2 = connect(a)
        val ra2 = runtimes.enable(ca2, studio(ca2))
        waitFor(20_000) { ra2.canSend }; settle()
        assertTrue(ra2.store.reader.outbox(ca2.id, ca2.signerNpub).isEmpty())
        assertEquals("Disconnected work must never post again", postsAtDisconnect, posts.size)
    }

    @Test fun aListingThatArrivesAfterDisconnectCannotReopenTheConnection() = test {
        val ca = connect(a)
        val workspace = studio(ca)
        val ra = runtimes.enable(ca, workspace)
        waitFor(20_000) { ra.canSend }; settle()
        runtimes.removeConnection(ca)
        // The catalog listing that was already being applied reaches enable() after the runtimes were closed.
        val late = runCatching { runtimes.enable(ca, workspace) }.exceptionOrNull()
        assertTrue(late is kotlinx.coroutines.CancellationException)
        assertTrue(runtimes.runtime(ra.boundary.id) == null)
        assertFalse(ra.boundary.id in pool.openBoundaryIds())
        assertTrue(catalog.reader.connections().none { it.id == ca.id })
    }

    @Test fun aScreenThatKeptAnotherWorkspaceCannotQueueWorkInThisOne() = test {
        val ca = connect(a); val cb = connect(b)
        val ra = runtimes.enable(ca, studio(ca))
        waitFor(20_000) { ra.canSend }; settle()
        // The same workspace id on the other Tower: a late callback from a screen that was showing it names B's connection.
        val refusedMessage = runCatching { ra.outbox.send("wrong place", emptyList(), ChatTarget(cb.id, SampleIds.STUDIO, SampleIds.GENERAL), cb, studio(cb)) }.exceptionOrNull()
        assertTrue(refusedMessage is BoundaryViolation)
        val reaction = WriteIntent(WriteKind.REACTION_ADD, SampleIds.GENERAL, kotlinx.serialization.json.buildJsonObject {
            put("target_type", kotlinx.serialization.json.JsonPrimitive("message")); put("emoji", kotlinx.serialization.json.JsonPrimitive("heart"))
        })
        val refusedWrite = runCatching { ra.writes.submit(reaction, cb, studio(cb)) }.exceptionOrNull()
        assertTrue(refusedWrite is BoundaryViolation)
        assertTrue(ra.store.reader.outbox(ca.id, ca.signerNpub).isEmpty() && ra.store.reader.outbox(cb.id, cb.signerNpub).isEmpty())
        assertTrue(ra.store.reader.writes(ca.id, ca.signerNpub).isEmpty() && ra.store.reader.writes(cb.id, cb.signerNpub).isEmpty())
        // Its own workspace is unaffected.
        ra.writes.submit(reaction, ca, studio(ca))
        assertEquals(1, ra.store.reader.writes(ca.id, ca.signerNpub).size)
    }

    @Test fun theBoundaryGuardRefusesAnyRequestOutsideItsOwnOriginWorkspaceAndApplication() = runBlocking {
        val boundary = WorkspaceBoundary("https://one.sample.invalid", TestKeys.NPUB, "npub1app", SampleIds.STUDIO)
        val reached = Collections.synchronizedList(ArrayList<String>())
        val guard = BoundaryGuardTransport(object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse { reached.add(request.url); return HttpResponse(200, ByteArray(0)) }
        }, boundary)
        val ok = "https://one.sample.invalid/api/v4/flightdeck-pg/workspaces/${SampleIds.STUDIO}/scopes"
        guard.send(HttpRequest("GET", ok))
        for (bad in listOf(
            "https://two.sample.invalid/api/v4/flightdeck-pg/workspaces/${SampleIds.STUDIO}/scopes",
            "https://one.sample.invalid/api/v4/flightdeck-pg/workspaces/${SampleIds.LAB}/scopes",
        )) {
            val failure = runCatching { guard.send(HttpRequest("GET", bad)) }.exceptionOrNull()
            assertTrue(bad, failure is BoundaryViolation)
        }
        guard.send(HttpRequest("GET", "https://one.sample.invalid/api/v4/flightdeck-pg/workspaces"))
        assertTrue(runCatching { guard.send(HttpRequest("POST", "https://one.sample.invalid/api/v4/flightdeck-pg/workspaces")) }.exceptionOrNull() is BoundaryViolation)
        val wrongApp = runCatching { guard.send(HttpRequest("GET", ok, mapOf("x-flightdeck-pg-app-npub" to "npub1other"))) }.exceptionOrNull()
        assertTrue(wrongApp is BoundaryViolation)
        assertEquals(listOf(ok, "https://one.sample.invalid/api/v4/flightdeck-pg/workspaces"), reached.toList())
    }
}
