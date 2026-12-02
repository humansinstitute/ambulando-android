package studio.otherstuff.ambulando.core.goals

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import java.nio.file.Files
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.FileCache
import kotlinx.serialization.json.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.sample.*
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.transport.*

/** Real controller/repository/verified bytes; virtual network time is deliberately synthetic. */
@OptIn(ExperimentalCoroutinesApi::class)
class GoalsEntryLatencyTest {
    @Test fun firstGoalDoesNotWaitForLastAsset() = delayedAsset(2)
    @Test fun firstGoalDoesNotWaitForFirstAsset() = delayedAsset(0)
    @Test fun firstGoalDoesNotWaitForMiddleAsset() = delayedAsset(1)
    private fun delayedAsset(slowIndex:Int) = runTest {
        val h=SampleHarness(); val w=SampleIds.STUDIO
        val seed=GoalsController(h.api,w,h.app,TestKeys.NPUB) { true }
        seed.refresh(); seed.setUp(null,emptyList())
        val docs=(0..2).map { seed.create(Goal.create("Goal $it","Verified bytes")) }
        val ordered=h.api.goalFiles(w,h.app,docs.first().file.channelId)
        val last=docs.first {it.id==ordered[slowIndex].id};val first=docs.first {it.id!=last.id}
        val calls=mutableListOf<String>()
        val api=TowerAPI(TowerClient(h.client.origin,object:HttpTransport {
            override suspend fun send(request:HttpRequest):HttpResponse {
                calls+=request.url.substringBefore('?')
                delay(if(request.url.contains("/files/${last.id}/") && request.url.endsWith("/object"))30_000 else 50)
                return h.tower.send(request)
            }
        },SampleSigners.primary))
        val c=GoalsController(api,w,h.app,TestKeys.NPUB,allAccessible=true) { true }
        var firstMs:Long?=null
        val observer=backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            c.state.collect { if(firstMs==null && it.goals.any { g->g.id==first.id })firstMs=testScheduler.currentTime }
        }
        val refresh=launch { c.refresh() }
        advanceTimeBy(2_000);runCurrent()
        val promptlyVisible=c.goal(first.id)!=null
        advanceUntilIdle();refresh.join()
        println("GOALS_ENTRY cold slowIndex=$slowIndex firstContentMs=$firstMs completeMs=${testScheduler.currentTime} requests=${calls.size} promptAt2000=$promptlyVisible")
        assertNull(c.state.value.error)
        assertEquals(docs.map{it.id}.toSet(),c.state.value.goals.map{it.id}.toSet())
        observer.cancel()
        assertTrue("Blank Goals body for ${firstMs}ms: one slow goal asset held every available card",promptlyVisible)
    }
    @Test fun workspaceCacheHydratesColdAndSixEntriesWhileOfflineOrRefreshing() = runBlocking {
        val h=SampleHarness(); val w=SampleIds.STUDIO
        val directory=Files.createTempDirectory("goals-entry-cache").toFile()
        try {
            val seed=GoalsController(h.api,w,h.app,TestKeys.NPUB) { true }
            seed.refresh(); seed.setUp(null,emptyList())
            val own=seed.create(Goal.create("Personal cached goal","Progress"))
            val shared=h.api.createGoal(w,h.app,SampleIds.GENERAL,Goal.create("Shared cached goal","All channels"))
            LocalStore(directory).use { store ->
                val local=GoalsLocalContent(store,w,TestKeys.NPUB,allAccessible=true)
                val c=GoalsController(h.api,w,h.app,TestKeys.NPUB,local,allAccessible=true) { true }
                c.refresh(); assertEquals(setOf(own.id,shared.id),c.state.value.goals.map{it.id}.toSet())
            }
            LocalStore(directory).use { store ->
                val local=GoalsLocalContent(store,w,TestKeys.NPUB,allAccessible=true)
                var requests=0
                val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
                h.tower.requestGate={requests++;entered.complete(Unit);release.await()}
                val c=GoalsController(h.api,w,h.app,TestKeys.NPUB,local,allAccessible=true) { true }
                val start=System.nanoTime();c.hydrate()
                val hydrationMs=(System.nanoTime()-start)/1_000_000
                assertEquals(setOf(own.id,shared.id),c.state.value.goals.map{it.id}.toSet())
                assertEquals(0,requests)
                val refresh=launch {c.refresh()};entered.await()
                repeat(6) { entry ->
                    val opened=System.nanoTime();c.refresh()
                    println("GOALS_ENTRY warm=${entry+1} usableMs=${(System.nanoTime()-opened)/1_000_000} requests=$requests networkBlocked=${!release.isCompleted}")
                    assertEquals(2,c.state.value.goals.size)
                }
                assertEquals("Overlapping entry must not queue another full refresh",1,requests)
                store.writer.markAccessRemoved(w,AccessTarget.File(shared.id));c.hydrate()
                assertEquals(listOf(own.id),c.state.value.goals.map{it.id})
                release.complete(Unit);refresh.join();h.tower.requestGate=null
                assertEquals("A delayed signed reply must not resurrect a locally revoked file",listOf(own.id),c.state.value.goals.map{it.id})
                h.tower.offline=true;c.refresh()
                assertNotNull(c.state.value.error);assertEquals(listOf(own.id),c.state.value.goals.map{it.id})
                store.writer.markAccessRemoved(w,AccessTarget.Channel(own.file.channelId));c.hydrate()
                assertTrue(c.state.value.goals.isEmpty())
                assertNull(GoalsLocalContent(store,w,"another-viewer",allAccessible=true).load())
                println("GOALS_ENTRY diskColdHydrationMs=$hydrationMs requestsAtHydration=0 persistedAcrossStoreReopen=true")
            }
        } finally {h.tower.requestGate=null;directory.deleteRecursively()}
    }

    @Test fun workspaceUpgradeUsesPersonalSnapshotAndCanonicalSharedBytesWithoutNetwork() = runBlocking {
        val h=SampleHarness();val w=SampleIds.STUDIO
        val directory=Files.createTempDirectory("goals-entry-upgrade").toFile()
        try {LocalStore(directory).use {store ->
            val personal=GoalsLocalContent(store,w,TestKeys.NPUB)
            val seed=GoalsController(h.api,w,h.app,TestKeys.NPUB,personal){true}
            seed.refresh();seed.setUp(null,emptyList())
            val own=seed.create(Goal.create("Existing personal","Upgrade"))
            val shared=h.api.createGoal(w,h.app,SampleIds.GENERAL,Goal.create("Existing shared","Upgrade"))
            val channel=h.api.scopes(w,h.app).flatMap { h.api.channels(w,it.id,h.app) }.first {it.id==SampleIds.GENERAL}
            store.writer.upsertChannels(w,channel.scopeId,listOf(channel),complete=false)
            store.writer.cacheVerifiedArtefact(shared.file){true}
            val cache=FileCache(directory.resolve("downloaded-files"));cache.store(shared.goal.encode().toByteArray(),shared.file)
            val local=GoalsLocalContent(store,w,TestKeys.NPUB,fileCache=cache,allAccessible=true)
            assertEquals(setOf(own.id,shared.id),local.load()!!.goals.map{it.id}.toSet())
            store.writer.markAccessRemoved(w,AccessTarget.Channel(shared.file.channelId))
            assertEquals(listOf(own.id),local.load()!!.goals.map{it.id})
        }} finally {directory.deleteRecursively()}
    }

    @Test fun newerLocalRevisionHidesOldSnapshotAndRemoteEditRefreshesIt() = runBlocking {
        val h=SampleHarness();val w=SampleIds.STUDIO
        val directory=Files.createTempDirectory("goals-newer-head").toFile()
        try {LocalStore(directory).use { store ->
            val local=GoalsLocalContent(store,w,TestKeys.NPUB,allAccessible=true)
            val c=GoalsController(h.api,w,h.app,TestKeys.NPUB,local,allAccessible=true){true}
            c.refresh();c.setUp(null,emptyList())
            val doc=c.create(Goal.create("Before edit","Revision"))
            val edited=h.api.editGoal(w,h.app,doc.id,listOf(GoalEdit.SetName("Before edit","Edited elsewhere")))
            store.writer.cacheVerifiedArtefact(edited.file){true}
            c.hydrate()
            assertNull("A known newer head must not hydrate stale content",c.goal(doc.id))
            c.refresh()
            assertEquals("Edited elsewhere",c.goal(doc.id)!!.goal.name)
            assertEquals(edited.versionId,c.goal(doc.id)!!.versionId)
        }} finally {directory.deleteRecursively()}
    }

    @Test fun largerWorkspaceHydratesOnlyGoalContentWithoutRequests() = runBlocking {
        val h=SampleHarness();val w=SampleIds.STUDIO
        val directory=Files.createTempDirectory("goals-large-cache").toFile()
        try {LocalStore(directory).use {store ->
            val seed=GoalsController(h.api,w,h.app,TestKeys.NPUB){true}
            seed.refresh();seed.setUp(null,emptyList())
            val source=seed.create(Goal.create("Seed","Local collection"))
            val docs=(0 until 200).map { index ->
                val id=java.util.UUID.randomUUID().toString()
                val raw=JsonObject(source.file.raw.toMutableMap().apply{put("id",JsonPrimitive(id))})
                GoalDocument(FileRecord.parse(raw),source.versionId,Goal.create("Goal $index","Persisted content"))
            }
            val local=GoalsLocalContent(store,w,TestKeys.NPUB,allAccessible=true)
            local.save(seed.state.value.copy(goals=docs))
            var requests=0;h.tower.requestGate={requests++}
            val c=GoalsController(h.api,w,h.app,TestKeys.NPUB,local,allAccessible=true){true}
            val start=System.nanoTime();c.hydrate();val elapsed=(System.nanoTime()-start)/1_000_000
            assertEquals(200,c.state.value.goals.size);assertEquals(0,requests)
            println("GOALS_ENTRY localGoals=200 hydrationMs=$elapsed requests=$requests")
        }} finally {h.tower.requestGate=null;directory.deleteRecursively()}
    }

    @Test fun freshRemoteHeadSuppressesOldCacheBeforeDelayedBytesAndAfterRehydrate() = runBlocking {
        val h=SampleHarness();val w=SampleIds.STUDIO
        val directory=Files.createTempDirectory("goals-remote-head").toFile()
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        try {LocalStore(directory).use {store ->
            val local=GoalsLocalContent(store,w,TestKeys.NPUB,allAccessible=true)
            val c=GoalsController(h.api,w,h.app,TestKeys.NPUB,local,allAccessible=true){true}
            c.refresh();c.setUp(null,emptyList())
            val doc=c.create(Goal.create("Old remote head","Will change"))
            val retained=c.create(Goal.create("Unaffected goal","Stays visible"))
            h.api.editGoal(w,h.app,doc.id,listOf(GoalEdit.SetName("Old remote head","New remote head")))
            h.tower.requestGate={request -> if(request.url.contains("/files/${doc.id}/") && request.url.endsWith("/object")){entered.complete(Unit);release.await()}}
            val job=launch{c.refresh()};entered.await()
            val hidden=c.goal(doc.id)==null
            assertNotNull(c.goal(retained.id))
            c.hydrate();val hiddenAfterHydrate=c.goal(doc.id)==null
            val reopened=GoalsController(h.api,w,h.app,TestKeys.NPUB,local,allAccessible=true){true}
            reopened.hydrate();val hiddenAfterReopen=reopened.goal(doc.id)==null
            release.complete(Unit);job.join()
            assertEquals("New remote head",c.goal(doc.id)!!.goal.name)
            println("GOALS_ENTRY newerRemoteHead hiddenBeforeBytes=$hidden hiddenAfterHydrate=$hiddenAfterHydrate hiddenAfterReopen=$hiddenAfterReopen")
            assertTrue("Fresh remote metadata must suppress a known obsolete cached revision while new bytes wait",hidden)
            assertTrue("Hydration must not restore a known obsolete revision",hiddenAfterHydrate)
            assertTrue("A new controller must not restore a known obsolete revision",hiddenAfterReopen)
        }} finally {release.complete(Unit);h.tower.requestGate=null;directory.deleteRecursively()}
    }

}
