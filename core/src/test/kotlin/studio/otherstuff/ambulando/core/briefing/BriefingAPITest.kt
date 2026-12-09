package studio.otherstuff.ambulando.core.briefing

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.sample.SampleSigners
import studio.otherstuff.ambulando.core.transport.*
import java.net.URI
import java.net.ConnectException
import java.nio.file.Files
import studio.otherstuff.ambulando.core.store.*

class BriefingAPITest {
    private val bytes=javaClass.getResourceAsStream("/briefing/v1.json")!!.readBytes()
    private val d=Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
    private val w=d.string("workspace_id")!!; private val owner=d.string("owner_npub")!!;private val author=d.string("author_npub")!!
    private val s="44444444-4444-4444-8444-444444444444";private val dm="55555555-5555-4555-8555-555555555555"
    private val ch="66666666-6666-4666-8666-666666666666";private val f="77777777-7777-4777-8777-777777777777";private val v="88888888-8888-4888-8888-888888888888"
    private inner class Harness(var unsafe:Boolean=false,var corrupt:Boolean=false,val duplicate:Boolean=false,val denied:Boolean=false,val partial:Boolean=false,val publicObject:Boolean=false,val missingScopes:Boolean=false) {
        val paths=ArrayList<String>()
        var offline = false
        var gate: suspend (String) -> Unit = {}
        val api=TowerAPI(TowerClient(TowerOrigin("https://synthetic.invalid"),object:HttpTransport {
            override suspend fun send(request:HttpRequest):HttpResponse {
                val p=URI(request.url).path;paths+=p
                if (offline) throw ConnectException("fixture offline")
                gate(p)
                fun json(value:JsonObject)=HttpResponse(200,value.toString().toByteArray())
                fun obj(vararg p:Pair<String,Any?>)=jsonObjectOf(*p)
                val meta=obj("briefing" to obj("schema_version" to 1,"owner_npub" to owner,"author_npub" to author))
                fun file()=obj("id" to f,"workspace_id" to w,"channel_id" to ch,"content_type" to Briefing.MIME,"metadata" to meta,"current_version_id" to v,"object" to obj("storage_object" to obj("is_public" to publicObject,"size_bytes" to bytes.size,"sha256_hex" to Sha256Hex.of(bytes))))
                return when {
                    p.endsWith("/me") -> json(obj("identity" to obj("workspace_id" to w, "app_npub" to "app", "workspace_owner_npub" to owner)))
                    p.endsWith("/scopes") -> json(obj("scopes" to JsonArray(listOf(obj("id" to s,"workspace_id" to w,"kind" to "scope"),obj("id" to dm,"workspace_id" to w,"kind" to "dm")))))
                    p.endsWith("/channels/$ch") -> json(obj("channel" to obj("id" to ch,"workspace_id" to w,"scope_id" to s,"kind" to "channel","metadata" to JsonObject(meta+("system_key" to JsonPrimitive(Briefing.SYSTEM_KEY))))))
                    p.endsWith("/scopes/$s/channels") -> {
                        val channel=obj("id" to ch,"workspace_id" to w,"scope_id" to s,"kind" to "channel","metadata" to JsonObject(meta+("system_key" to JsonPrimitive(Briefing.SYSTEM_KEY))))
                        json(obj("channels" to JsonArray(if(duplicate)listOf(channel,channel) else listOf(channel))))
                    }
                    p.endsWith("/members") -> json(obj("members" to JsonArray(listOf(obj("actor" to obj("id" to "o","npub" to owner,"kind" to "human")),obj("actor" to obj("id" to "a","npub" to author,"kind" to "human"))))))
                    p.endsWith("/grants") -> json(obj("partial" to partial,"grants" to JsonArray(listOf(obj("principal_type" to "person","stored_principal_type" to "actor","principal_id" to "o","access_level" to "manage","permissions" to JsonArray(listOf("channel.read","file.read","file.write","channel.manage","channel.grants.manage").map(::JsonPrimitive))),obj("principal_type" to (if(unsafe)"group" else "person"),"stored_principal_type" to "actor","principal_id" to "a","access_level" to "custom","permissions" to JsonArray((if(missingScopes)listOf("file.read") else listOf("doc.write","doc.read","task.create","task.comment","file.read","channel.manage","audio_note.write","comment.create","audio_note.read","channel.read","channel.grants.manage","task.update","file.write","channel.grants.read","channel.write","task.read","channel.grant")).map(::JsonPrimitive)))))))
                    p.endsWith("/channels/$ch/files") -> json(obj("files" to JsonArray(listOf(file()))))
                    p.endsWith("/files/$f") -> if(denied)HttpResponse(403,"{}".toByteArray()) else json(obj("file" to file()))
                    p.endsWith("/versions/$v/object") -> HttpResponse(200,if(corrupt)"{}".toByteArray() else bytes)
                    else -> error("Unexpected route $p")
                }
            }
        },SampleSigners.primary))
    }
    @Test fun currentVersionReadsWithoutHistoryOrNotesToSelf()= runBlocking {
        val h=Harness();assertNotNull(h.api.personalBriefing(w,"app",owner))
        assertFalse(h.paths.any {it.contains("/scopes/$dm/")||it.endsWith("/versions")})
        assertEquals(2,h.paths.count {it.endsWith("/grants")})
    }
    @Test fun pinnedRefreshDoesNotRescanUnrelatedScopesOrFiles()=runBlocking {
        val h=Harness();val first=h.api.personalBriefing(w,"app",owner)!!;h.paths.clear()
        assertNotNull(h.api.personalBriefing(w,"app",owner,first.location))
        assertFalse(h.paths.any {it.endsWith("/scopes")||it.endsWith("/files")})
        assertTrue(h.paths.any {it.endsWith("/channels/$ch")})
    }
    @Test fun unsafeGrantsFailBeforeFileContent()= runBlocking {
        val h=Harness(unsafe=true)
        assertThrows(IllegalArgumentException::class.java){runBlocking {h.api.personalBriefing(w,"app",owner)}}
        assertFalse(h.paths.any {it.endsWith("/object")||it.endsWith("/files")})
    }
    @Test fun customAuthorScopesRestoreYesterdayAndKeepOwnerIsolation()=runBlocking {
        val h=Harness();val saved=h.api.personalBriefing(w,"app",owner)!!
        assertNotNull(saved.entries[java.time.LocalDate.parse("2026-11-27")])
        assertFalse(saved.entries.containsKey(java.time.LocalDate.parse("2026-11-28")))
        h.paths.clear()
        assertThrows(IllegalArgumentException::class.java) { runBlocking { h.api.personalBriefing(w,"app",author) } }
        assertFalse(h.paths.any {it.endsWith("/object")})
    }
    @Test fun duplicateSpacesAndCorruptOrDeniedContentAreUnavailable()= runBlocking {
        for(h in listOf(Harness(duplicate=true),Harness(corrupt=true),Harness(denied=true),Harness(partial=true),Harness(publicObject=true),Harness(missingScopes=true))) {
            assertThrows(Exception::class.java){runBlocking {h.api.personalBriefing(w,"app",owner)}}
        }
    }

    private val connection = ConnectionRecord.create(TowerOrigin("https://synthetic.invalid"), owner, null)
    private val workspace = WorkspaceRecord(w, "app", "Workspace", null, null, null, owner,
        jsonObjectOf("identity" to jsonObjectOf("workspace_id" to w, "app_npub" to "app", "workspace_owner_npub" to owner)))

    @Test fun durableSnapshotRequiresExactBoundaryAndSurvivesHydrationAndOffline() = runBlocking {
        val directory = Files.createTempDirectory("briefing-test").toFile()
        val source = Harness()
        try {
            LocalStore(directory).use { store ->
                store.writer.saveConnection(connection)
                store.writer.replaceWorkspaces(connection.id, listOf(workspace))
                val cached = BriefingLocalContent(store, connection, workspace) { true }
                assertNotNull(cached.refresh(source.api, null))
                store.writer.replaceWorkspaces(connection.id, listOf(workspace.copy(label = "Updated label")))
                store.writer.upsertScopes(w, listOf(ScopeRecord(w, s, "Briefing scope", updatedAt = "")), complete = true)
                store.writer.upsertChannels(w, dm, emptyList(), complete = true)
                assertNotNull(cached.read())
            }
            LocalStore(directory).use { store ->
                val cached = BriefingLocalContent(store, connection, workspace) { true }
                val restored = requireNotNull(cached.read())
                source.offline = true
                assertThrows(ConnectException::class.java) { runBlocking { cached.refresh(source.api, restored.location) } }
                assertEquals(restored, cached.read())
                assertNull(BriefingLocalContent(store, connection, workspace) { false }.read())
                assertNull(BriefingLocalContent(store, connection.copy(signerNpub = author), workspace) { true }.read())
                assertNull(BriefingLocalContent(store, connection.copy(origin = "https://other.invalid"), workspace) { true }.read())
                assertNull(BriefingLocalContent(store, connection, workspace.copy(appNpub = "other")) { true }.read())
                assertNull(BriefingLocalContent(store, connection, workspace.copy(id = dm)) { true }.read())
            }
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }

    @Test fun deniedOrInvalidVerificationRemovesPreviouslyVerifiedBytes() = runBlocking {
        val directory = Files.createTempDirectory("briefing-test").toFile()
        try {
            LocalStore(directory).use { store ->
                val cached = BriefingLocalContent(store, connection, workspace) { true }
                for (badEvidence in listOf(Harness(unsafe = true), Harness(corrupt = true), Harness(denied = true))) {
                    val snapshot = requireNotNull(cached.refresh(Harness().api, null))
                    assertThrows(Exception::class.java) { runBlocking { cached.refresh(badEvidence.api, snapshot.location) } }
                    assertNull(cached.read())
                }
            }
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }

    @Test fun unrelatedAccessChangeDoesNotMaskConfirmedDenial() = runBlocking {
        val directory = Files.createTempDirectory("briefing-test").toFile()
        try {
            LocalStore(directory).use { store ->
                store.writer.upsertChannels(w, s, listOf(ChannelRecord(w, dm, s, "Unrelated", updatedAt = "")), complete = false)
                val cached = BriefingLocalContent(store, connection, workspace) { true }
                val snapshot = requireNotNull(cached.refresh(Harness().api, null))
                val source = Harness(denied = true)
                source.gate = { path ->
                    if (path.endsWith("/files/$f")) {
                        store.writer.markAccessRemoved(w, AccessTarget.Channel(dm))
                        assertNotNull(cached.read())
                    }
                }
                assertThrows(TowerError.Http::class.java) { runBlocking { cached.refresh(source.api, snapshot.location) } }
                assertNull(cached.read())
            }
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }

    @Test fun revokedDependenciesCannotBeRestoredByALateVerifiedResponse() = runBlocking {
        val directory = Files.createTempDirectory("briefing-test").toFile()
        try {
            LocalStore(directory).use { store ->
                val cached = BriefingLocalContent(store, connection, workspace) { true }
                val revocations: List<suspend () -> Unit> = listOf(
                    { store.writer.markAccessRemoved(w, AccessTarget.File(f)) },
                    { store.writer.markAccessRemoved(w, AccessTarget.Channel(ch)) },
                    { store.writer.markAccessRemoved(w, AccessTarget.Scope(s)) },
                    { store.writer.markWorkspaceAccessRemoved(connection.id, w) },
                    { store.writer.applyTombstones(w, setOf(Tombstone.File(f))) },
                    { store.writer.invalidateBriefingAuthority(w, setOf(ch)) },
                    { store.writer.upsertFiles(w, emptyList(), completeChannel = ch) },
                )
                for (revoke in revocations) {
                    val source = Harness()
                    val snapshot = requireNotNull(cached.refresh(source.api, null))
                    val reached = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    var grants = 0
                    source.gate = {
                        if (it.endsWith("/grants") && ++grants == 2) {
                            reached.complete(Unit)
                            release.await()
                        }
                    }
                    val inFlight = async { cached.refresh(source.api, snapshot.location) }
                    withTimeout(5_000) { reached.await() }
                    revoke()
                    assertNull(cached.read())
                    release.complete(Unit)
                    try {
                        inFlight.await()
                        fail("A response begun before access loss must be discarded")
                    } catch (_: CancellationException) {
                        assertNull(cached.read())
                    }
                }
            }
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }

}
