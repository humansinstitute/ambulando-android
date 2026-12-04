package studio.otherstuff.ambulando.core.workspaces

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.support.decodeAuthorization
import studio.otherstuff.ambulando.core.transport.*
import java.net.URI
import java.nio.file.Files

class CoreApplicationRuntimeTest {
    private fun id(n:Int)="00000000-0000-4000-8000-%012d".format(n)
    @Test fun delayedWriterChecksBoundaryAtTransactionAndMetadataVersionsNeverRegress()=runBlocking {
        val directory=Files.createTempDirectory("core-writer-fence-").toFile()
        val store=LocalStore(directory)
        val boundary=WorkspaceBoundary("https://core.example",TestKeys.NPUB,AmbulandoCorePackage.APP_NPUB,id(1))
        val entered=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1)
        try {
            val blocker=kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).async {
                store.writer.exclusive { entered.countDown();check(release.await(10,java.util.concurrent.TimeUnit.SECONDS)) }
            }
            assertTrue(entered.await(10,java.util.concurrent.TimeUnit.SECONDS))
            var valid=true
            val queued=kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).async {
                kotlinx.coroutines.withContext(StoreWriteFence { check(valid) { "boundary changed" } }) { store.writer.saveCoreCursor(boundary,"stale") }
            }
            kotlinx.coroutines.delay(20);valid=false;release.countDown();blocker.await()
            try{queued.await();fail("delayed stale transaction must not write")}catch(_:IllegalStateException){}
            assertNull(store.reader.state("ambulando.core.all-families.cursor.v3:"+boundary.id))
            val newer=jsonObjectOf("id" to id(9),"workspace_id" to boundary.workspaceId,"row_version" to "9007199254740993","value_text" to "new")
            store.writer.upsertCoreMetadata(boundary,"private_preferences",newer)
            store.writer.upsertCoreMetadata(boundary,"private_preferences",JsonObject(newer+jsonObjectOf("row_version" to "9007199254740992","value_text" to "old")))
            assertEquals("new",store.reader.coreMetadata(boundary,"private_preferences",id(9))?.string("value_text"))
        } finally {release.countDown();store.close();directory.deleteRecursively()}
    }

    @Test fun realAdapterPagesPersistAfterProjectionAndResetFlagsRevokedCachedContent()=runBlocking {
        val directory=Files.createTempDirectory("core-projection-test-").toFile()
        val store=LocalStore(directory)
        val w=id(1);val scope=id(2);val channel=id(3);val actor=id(4)
        val boundary=WorkspaceBoundary("https://core.example",TestKeys.NPUB,AmbulandoCorePackage.APP_NPUB,w)
        val service=TestKeys.syntheticNpub(0x44)
        val cursorKey="ambulando.core.all-families.cursor.v3:"+boundary.id
        var revoked=false;var failDelta=false;var invalid=false
        var boundaryChanged=false;var flipOnFetch=false
        val cursors=mutableListOf<String?>()
        fun row(key:String,container:String,data:JsonObject)=JsonObject(data+jsonObjectOf("id" to key,"workspace_id" to w,"container_id" to container,
            "row_version" to "1","created_by_actor_id" to actor,"created_at" to "2026-12-01T00:00:00Z","updated_at" to "2026-12-01T00:00:00Z"))
        val network=object:HttpTransport {
            override suspend fun send(request:HttpRequest):HttpResponse {
                val event=decodeAuthorization(request)
                assertTrue(SignatureVerifier.verify(event));assertTrue(event.tags.contains(listOf("u",request.url)))
                val path=URI(request.url).path
                assertTrue(path.startsWith("/api/v5/"))
                fun reply(status:Int=200,body:JsonObject)=HttpResponse(status,body.toString().toByteArray())
                if(path.endsWith("/authority"))return reply(body=jsonObjectOf("workspace_id" to w,"revision" to "0","members" to listOf(jsonObjectOf("actor_id" to actor,"npub" to TestKeys.NPUB,"kind" to "human","role" to "owner")),"groups" to emptyList<Any>(),"group_memberships" to emptyList<Any>()))
                if(path.endsWith("/resources/graph"))return reply(body=jsonObjectOf("workspace_id" to w,"app_npub" to boundary.appNpub,"access_revision" to "0","resources" to listOf(jsonObjectOf("id" to scope,"parent_resource_id" to null),jsonObjectOf("id" to channel,"parent_resource_id" to scope)),"ancestor_links" to emptyList<Any>()))
                check(path.endsWith("/sync"))
                val cursor=parseJsonObject(request.body!!,"sync").string("cursor");cursors+=cursor
                if(flipOnFetch)boundaryChanged=true
                if(revoked && cursor=="tail") return reply(409,jsonObjectOf("code" to "reset_required"))
                if(cursor!=null && failDelta)error("network unavailable after materializing snapshot")
                val rows=if(cursor==null && !revoked)listOf(
                    jsonObjectOf("logical_table" to "scopes","row" to row(scope,scope,jsonObjectOf("name" to "Project","kind" to "project"))),
                    jsonObjectOf("logical_table" to "channels","row" to row(channel,channel,jsonObjectOf("name" to "Chat","kind" to "channel"))),
                    jsonObjectOf("logical_table" to "reactions","row" to row(id(10),channel,jsonObjectOf("target_type" to "message","target_id" to id(11),"reaction" to "thumbs_up","metadata_json" to "{}"))),
                    jsonObjectOf("logical_table" to "private_preferences", "row" to JsonObject(row(id(9),channel,jsonObjectOf("preference_key" to "theme","value_text" to "dark","metadata_json" to "{}")) + ("container_id" to JsonNull))))else emptyList()
                return reply(body=jsonObjectOf("phase" to if(cursor==null)"snapshot" else "delta","rows" to rows,"cursor" to if(revoked)"revoked-tail" else "tail","has_more" to false))
            }
        }
        val secret=Hex.decode(TestKeys.SECRET_HEX)!!
        val client=TowerClient(TowerOrigin(boundary.origin),network,EventSigner { NostrKeys.sign(it,secret) })
        val backendBoundary=CoreBackendBoundary(boundary.origin,boundary.signerNpub)
        val backend=CoreBackendApi(client,backendBoundary,service){backendBoundary}
        val schema=javaClass.getResource("/app-schema/ambulando-core-v1.json")!!.readText()
        val adapter=FreshCoreTransport(client,boundary,backend,schema,{boundary},FreshCoreSqliteIntentStore(store))
        val runtime=CoreApplicationRuntime(adapter,store,boundary,guard={check(!boundaryChanged){"boundary changed"}},project={page,table,value ->
            if(table=="reactions") FreshCoreMessagingProjection(boundary,page.authority!!,page.graph!!).project(table,value) else value
        }){check(!invalid){"schema changed"}}
        try {
            failDelta=true
            try{runtime.catchUp();fail("delta failure must close validation")}catch(_:IllegalStateException){}
            assertEquals("tail",store.reader.state(cursorKey))
            assertEquals("Chat",store.reader.channels(w).single().name)
            assertEquals("thumbs_up",store.reader.reactions(w,listOf(id(11))).single().emoji)
            store.writer.upsertReaction(ReactionRecord(w,id(10),"message",id(11),"heart",TestKeys.NPUB,false,3,"2026-12-02T00:00:00Z"))
            store.writer.upsertReaction(ReactionRecord(w,id(10),"message",id(11),"old",TestKeys.NPUB,false,2,"2026-12-03T00:00:00Z"))
            assertEquals("heart",store.reader.reactions(w,listOf(id(11))).single().emoji)
            assertEquals("dark", store.reader.coreMetadata(boundary,"private_preferences",id(9))?.string("value_text"))
            assertNull(store.reader.coreMetadata(boundary.copy(signerNpub=TestKeys.syntheticNpub(0x55)),"private_preferences",id(9)))
            failDelta=false
            runtime.catchUp()
            assertEquals(listOf(null,"tail","tail"),cursors)
            assertFalse(store.reader.channels(w).single().accessRemoved)
            revoked=true
            runtime.catchUp()
            assertEquals("revoked-tail",store.reader.state(cursorKey))
            assertTrue("cached content retained and labelled after access change",store.reader.channels(w).single().accessRemoved)
            assertTrue(store.reader.scopes(w).single().accessRemoved)
            val before=cursors.size;invalid=true
            try{runtime.catchUp();fail("changed installation must stop before network")}catch(_:IllegalStateException){}
            assertEquals(before,cursors.size)
            invalid=false;flipOnFetch=true;store.writer.setState(cursorKey,null)
            try{runtime.catchUp();fail("changed boundary must not publish a fetched cursor")}catch(_:IllegalStateException){}
            assertNull(store.reader.state(cursorKey))
        }finally{store.close();directory.deleteRecursively()}
    }
}
