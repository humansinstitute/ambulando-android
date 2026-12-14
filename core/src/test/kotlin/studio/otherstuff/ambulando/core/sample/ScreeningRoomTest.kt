package studio.otherstuff.ambulando.core.sample

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.surfaces.*
import studio.otherstuff.ambulando.core.transport.*
import java.net.URI
import java.util.UUID

class ScreeningRoomTest {
    private fun id() = UUID.randomUUID().toString()
    private val w = StoreFixtures.W
    private val c = id()
    private val file = id()
    private val submitted = id()
    private val latest = id()
    private val project = id()
    private val projectVersion = id()
    private val row = """{"file_id":"$file","version_id":"$submitted","title":"Film","note":"Pacing"}"""
    private fun body(films: String = row) = """{"schema":"ambulando.screening.v1","workspace_id":"$w","channel_id":"$c","title":"Project","videos":[$films]}"""
    private fun parse(s: String) = ScreeningProject.parse(s.toByteArray(), w, c)

    @Test fun validatesBoundariesAndMalformedProjects() {
        assertEquals(submitted, parse(body()).videos.single().submitted)
        listOf(body(""), body().replace(w,id()), body().replace(c,id()), body().replace(file,"https://example.invalid"),
            body().replace("Film","x".repeat(121)), body().replace("Pacing","x".repeat(501)), body(List(33) { row }.joinToString()),
            body().replace("\"schema\"", "\"schema\":null,\"schema\"")).forEach {
            assertTrue(runCatching { parse(it) }.isFailure)
        }
    }

    @Test fun localIndexFiltersBeforeLimitsAndDropsRevokedChannels() = runBlocking {
        StoreFixtures.store().use { store ->
            val scope = id()
            store.writer.upsertChannels(w,scope,listOf(StoreFixtures.channel(c, scope, "Studio")),false)
            val entry = FileRecord(w,project,scope,c,null,id(),"Zed.screening.json",contentType="application/json",sizeBytes=5,
                sha256=null,createdAt="",updatedAt="")
            store.writer.upsertFiles(w, List(520) { entry.copy(id=id(),displayName="A$it.png") } + entry)
            assertEquals("Zed",store.reader.screeningEntries(w).single().label)
            store.writer.markAccessRemoved(w,AccessTarget.Channel(c))
            assertTrue(store.reader.screeningEntries(w).isEmpty())
        }
    }

    @Test fun exactVersionPlaybackRejectsCrossChannelDeniedUnknownAndCorruptBytes() = runBlocking {
        val h = SampleHarness()
        var channel = c
        var tamper = false
        var denied = false
        val storage = id()
        val wire = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val path = URI(request.url).path.substringAfter("/files/")
                val fid = path.substringBefore('/')
                check(fid in setOf(file,project))
                val manifest = fid == project
                if (denied && !manifest) return HttpResponse(403,"{}".toByteArray())
                val type = if (manifest) "application/json" else "video/mp4"
                val name = if (manifest) "Demo.screening.json" else "Show.mp4"
                val head = if (manifest) projectVersion else latest
                fun bytes(id: String) = if (manifest) body().toByteArray() else id.toByteArray()
                fun version(id: String,n: Int) = """{"id":"$id","file_id":"$fid","storage_object_id":"$storage","version_number":$n,"content_type":"$type","size_bytes":${bytes(id).size},"sha256_hex":"${Sha256Hex.of(bytes(id))}"}"""
                val history = if (manifest) version(head,1) else version(head,2)+","+version(submitted,1)
                val response = when {
                    path == fid -> """{"file":{"id":"$fid","workspace_id":"$w","channel_id":"${if (manifest) c else channel}","content_type":"$type","display_name":"$name","storage_object_id":"$storage","row_version":1}}"""
                    path == "$fid/versions" -> """{"current_version_id":"$head","versions":[$history]}"""
                    path.endsWith("/object") -> return HttpResponse(200,if (tamper) byteArrayOf(0) else bytes(path.split('/')[2]))
                    else -> error(path)
                }
                return HttpResponse(200,response.toByteArray())
            }
        }
        val reader = ScreeningReader(TowerAPI(TowerClient(h.tower.origin,wire,SampleSigners.primary)),w,h.app,ScreeningEntry(project,c,"Studio","Demo",1))
        val film = reader.project().videos.single()
        assertEquals(listOf(latest,submitted),reader.versions(film).map { it.id })
        assertArrayEquals(submitted.toByteArray(),reader.play(film,submitted))
        assertArrayEquals(latest.toByteArray(),reader.play(film,latest))
        assertTrue(runCatching { reader.play(film,id()) }.isFailure)
        channel = id()
        assertTrue(runCatching { reader.play(film,submitted) }.isFailure)
        channel = c
        tamper = true
        assertTrue(runCatching { reader.play(film,latest) }.isFailure)
        tamper = false
        denied = true
        assertTrue(runCatching { reader.play(film,submitted) }.isFailure)
    }
}
