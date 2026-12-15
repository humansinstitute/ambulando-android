package studio.otherstuff.ambulando.core.surfaces

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.sample.SampleHarness
import studio.otherstuff.ambulando.core.sample.SampleSigners
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.WorkspaceSync
import studio.otherstuff.ambulando.core.transport.*
import java.net.URI
import java.util.UUID

/** Host runtime 4: generic File/media bridge (docs/napplet-media-bridge.md). */
class NappletFileBridgeTest {
    private fun id() = UUID.randomUUID().toString()
    private fun bundle(name: String) = javaClass.getResourceAsStream("/napplets/$name")!!.readBytes().decodeToString()
    private val screening = NappletRuntimeProtocol.parse(bundle("screening-room.html"))
    private val viewer = NappletRuntimeProtocol.parse(bundle("media-viewer-sample.html"))
    private val session = "0123456789abcdef0123456789abcdef"

    private fun manifest(caps: String, minHost: Int = 4) = NappletRuntimeProtocol.manifest(GenericJson.decode(
        """{"version":3,"napplet_id":"probe","bundle_version":"1","title":"Probe","icon":"P","runtime":{"protocol":3,"min_host":$minHost},"collections":{},"capabilities":{$caps}}"""))
    private val files = """"channel_files":{"version":1,"resources":["channels:accessible","mime:application/json","suffix:.probe.json"],"operations":["discover","read"]}"""
    private val media = """"file_media":{"version":1,"resources":["source:channel_files","list:items","file:f","version:v","mime:video/mp4"],"operations":["resolve","present"]}"""

    @Test fun hostRuntimeFourAcceptsOnlyExactGenericDeclarations() {
        assertNull(NappletRuntimeProtocol.support(screening))
        assertNull(NappletRuntimeProtocol.support(viewer))
        assertNull(NappletRuntimeProtocol.support(manifest("$files,$media")))
        assertEquals(2, NappletCapabilities.parse(screening).descriptions().size)
        assertEquals("tracks", NappletCapabilities.parse(viewer).media!!.list)
        assertEquals("This napplet requires a newer host runtime.", NappletRuntimeProtocol.support(manifest(files, 5)))
        assertTrue(NappletRuntimeProtocol.support(manifest(""""nostr-dm":{"version":1,"resources":[],"operations":["read"]}"""))!!.contains("nostr-dm"))
        listOf(
            files.replace("channels:accessible\"", "channels:accessible\",\"channel:${id()}\""),
            files.replace(",\"suffix:.probe.json\"", ""),
            files.replace("suffix:.probe.json", "suffix:*"),
            files.replace("mime:application/json", "mime:text/html"),
            files.replace("\"mime:application/json\"", "\"mime:application/json\",\"url:https://example.invalid\""),
            files.replace("\"discover\",\"read\"", "\"read\""),
            files.replace("\"version\":1", "\"version\":2"),
            "$files,${media.replace("\"resolve\",\"present\"", "\"present\"")}",
            "$files,${media.replace("mime:video/mp4", "mime:application/x-mpegurl")}",
            "$files,${media.replace("\"source:channel_files\",", "")}",
            "${files.replace("\"discover\",\"read\"", "\"discover\"")},$media",
            media,
            """"files":{"version":1,"resources":[],"operations":["discover"]}""",
        ).forEach { assertNotNull(it, NappletRuntimeProtocol.support(manifest(it))) }
    }

    private fun envelope(fields: String) = """{"type":"wingman-napplet-data","version":3,"session":"$session","requestId":"r1",$fields}"""
    private fun parse(fields: String, m: JsonObject = screening) = runCatching { NappletRuntimeProtocol.request(envelope(fields), session, m) }

    @Test fun capabilityEnvelopesHaveExactKeysAndDeclaredOperations() {
        val ref = "a".repeat(32); val v = id()
        assertTrue(parse(""""operation":"discover","capability":"channel_files","limit":20,"cursor":null,"channel_id":null""").isSuccess)
        assertTrue(parse(""""operation":"read","capability":"channel_files","ref":"$ref","expected_version_id":null""").isSuccess)
        assertTrue(parse(""""operation":"resolve","capability":"file_media","ref":"$ref","version_id":"$v"""").isSuccess)
        assertTrue(parse(""""operation":"present","capability":"file_media","handle":"$ref"""").isSuccess)
        assertTrue(parse(""""operation":"list","collection":"feedback","limit":10,"cursor":null""").isSuccess)
        listOf(
            """"operation":"discover","capability":"channel_files","limit":21,"cursor":null,"channel_id":null""",
            """"operation":"discover","capability":"channel_files","limit":5,"cursor":null""",
            """"operation":"discover","capability":"channel_files","limit":5,"cursor":null,"channel_id":null,"file_id":"$v"""",
            """"operation":"read","capability":"channel_files","ref":"$v","expected_version_id":null""",
            """"operation":"read","capability":"channel_files","file_id":"$v","expected_version_id":null""",
            """"operation":"resolve","capability":"channel_files","ref":"$ref","version_id":"$v"""",
            """"operation":"present","capability":"file_media","handle":"$ref","url":"https://example.invalid"""",
            """"operation":"present","capability":"other","handle":"$ref"""",
            """"operation":"present","capability":"file_media","collection":"feedback","handle":"$ref"""",
        ).forEach { assertTrue(it, parse(it).isFailure) }
        assertTrue(parse(""""operation":"present","capability":"file_media","handle":"$ref"""", manifest(files)).isFailure)
    }

    @Test fun gestureWindowIsFiveSecondsAndConsumed() {
        var now = 1_000L
        val gate = NappletGestureGate { now }
        assertFalse(gate.consume())
        gate.touched(); now += 5_000
        assertTrue(gate.consume()); assertFalse(gate.consume())
        gate.touched(); now += 5_001
        assertFalse(gate.consume())
    }

    /** A fake NStack with channel Files, versions and immutable bytes. */
    private class Wire(val w: String) : HttpTransport {
        class F(val id: String, var channel: String, var name: String, var type: String, val versions: MutableList<Pair<String, ByteArray>>,
                var deny: Boolean = false, var tamper: Boolean = false, var types: MutableMap<String, String> = mutableMapOf())
        val files = mutableMapOf<String, F>()
        var offline = false
        val requested = mutableListOf<String>()
        fun add(f: F) { files[f.id] = f }
        private fun version(f: F, n: Int, v: Pair<String, ByteArray>) =
            """{"id":"${v.first}","file_id":"${f.id}","storage_object_id":"${UUID.nameUUIDFromBytes(v.first.toByteArray())}","version_number":$n,"content_type":"${f.types[v.first] ?: f.type}","size_bytes":${v.second.size},"sha256_hex":"${Sha256Hex.of(v.second)}","created_at":"2026-12-0${n}T00:00:00Z"}"""
        override suspend fun send(request: HttpRequest): HttpResponse {
            if (offline) throw java.io.IOException("offline")
            val uri = URI(request.url); val path = uri.path.substringAfter("/files/"); requested += path
            val f = files[path.substringBefore('/')] ?: return HttpResponse(404, "{}".toByteArray())
            if (f.deny) return HttpResponse(403, "{}".toByteArray())
            val head = f.versions.last()
            val body = when {
                path == f.id -> """{"file":{"id":"${f.id}","workspace_id":"$w","channel_id":"${f.channel}","content_type":"${f.type}","display_name":"${f.name}","current_version_id":"${head.first}","row_version":1,"updated_at":"2026-12-10T00:00:00Z"}}"""
                path == "${f.id}/versions" -> {
                    val rows = f.versions.mapIndexed { i, v -> version(f, i + 1, v) }.reversed()
                    val shown = if (uri.query == "limit=1") rows.take(1) else rows
                    """{"file_id":"${f.id}","current_version_id":"${head.first}","versions":[${shown.joinToString(",")}],"next_cursor":null}"""
                }
                path.endsWith("/object") -> {
                    val v = f.versions.first { it.first == path.split('/')[2] }
                    return HttpResponse(200, if (f.tamper) v.second + 1 else v.second)
                }
                else -> error(path)
            }
            return HttpResponse(200, body.toByteArray())
        }
    }

    private class World(val store: LocalStore, val wire: Wire, val bridge: () -> NappletFileBridge, var now: Long)

    private fun world(manifest: JsonObject = screening, block: suspend World.(c: String, other: String) -> Unit) = runBlocking {
        val h = SampleHarness()
        val w = StoreFixtures.W
        val workspace = WorkspaceRecord(w, h.app, "W", null, null, null, null, JsonObject(emptyMap()))
        val c = id(); val other = id(); val scope = id()
        StoreFixtures.store().use { store ->
            store.writer.upsertChannels(w, scope, listOf(StoreFixtures.channel(c, scope, "Studio"), StoreFixtures.channel(other, scope, "Elsewhere")), false)
            val wire = Wire(w)
            val api = TowerAPI(TowerClient(h.tower.origin, wire, SampleSigners.primary))
            lateinit var world: World
            var refreshed = 0
            world = World(store, wire, {
                NappletFileBridge(store.reader, workspace, "npub1viewer", "probe", "f".repeat(64), session, NappletCapabilities.parse(manifest),
                    api = { api }, current = { true }, refreshFiles = { refreshed++ }, maxMediaBytes = 64, clock = { world.now })
            }, 10_000L)
            world.block(c, other)
        }
    }

    private suspend fun World.local(f: Wire.F) {
        wire.add(f)
        store.writer.upsertFiles(StoreFixtures.W, listOf(FileRecord(StoreFixtures.W, f.id, null, f.channel, null, id(), f.name, contentType = f.type,
            sizeBytes = 1, sha256 = null, createdAt = "2026-12-01", updatedAt = "2026-12-1${wire.files.size % 10}")))
    }

    private fun discover(cursor: String? = null, channel: String? = null) = buildJsonObject {
        put("type", "wingman-napplet-data"); put("version", 3); put("session", session); put("requestId", "d"); put("operation", "discover")
        put("capability", "channel_files"); put("limit", 20); put("cursor", cursor?.let(::JsonPrimitive) ?: JsonNull); put("channel_id", channel?.let(::JsonPrimitive) ?: JsonNull)
    }
    private fun op(operation: String, capability: String, vararg fields: Pair<String, JsonElement>) = buildJsonObject {
        put("type", "wingman-napplet-data"); put("version", 3); put("session", session); put("requestId", "x"); put("operation", operation); put("capability", capability)
        fields.forEach { (k, v) -> put(k, v) }
    }
    private suspend fun code(block: suspend () -> Any?): String? = try { block(); null } catch (e: NappletBridgeError) { e.code }

    private fun doc(c: String, entries: String) = """{"schema":"any","channel_id":"$c","videos":[$entries]}""".toByteArray()

    @Test fun discoverRevalidatesEveryTitleAndReportsCompleteness() = world { c, other ->
        val project = Wire.F(id(), c, "Cut.screening.json", "application/json", mutableListOf(id() to doc(c, "")))
        val denied = Wire.F(id(), c, "Secret plans.screening.json", "application/json", mutableListOf(id() to doc(c, "")), deny = true)
        val moved = Wire.F(id(), c, "Moved.screening.json", "application/json", mutableListOf(id() to doc(c, "")))
        local(project); local(denied); local(moved)
        moved.channel = id()  // NStack now places it in an undeclared channel
        repeat(30) { local(Wire.F(id(), c, "Still $it.png", "image/png", mutableListOf(id() to byteArrayOf(1)))) }
        local(Wire.F(id(), c, "Notes.screening.json.txt", "application/json", mutableListOf(id() to byteArrayOf(1))))
        val b = bridge()
        val page = b.handle(discover())
        val names = page.getValue("files").jsonArray.map { it.jsonObject.getValue("title").jsonPrimitive.content }
        assertEquals(listOf("Cut.screening.json"), names)
        assertFalse(page.toString().contains("Secret plans"))
        assertFalse(page.toString().contains("Moved"))
        assertEquals("partial", page.getValue("index").jsonPrimitive.content)
        assertTrue(page.getValue("syncing").jsonPrimitive.boolean)
        // Png Files never reached NStack: filtered before paging.
        assertTrue(wire.requested.none { p -> wire.files[p]?.type == "image/png" })
        store.writer.saveListSync(StoreFixtures.W, WorkspaceSync.filesKey(StoreFixtures.W, c), true)
        store.writer.saveListSync(StoreFixtures.W, WorkspaceSync.filesKey(StoreFixtures.W, other), true)
        assertEquals("complete", b.handle(discover()).getValue("index").jsonPrimitive.content)
        assertEquals(0, b.handle(discover(channel = other)).getValue("files").jsonArray.size)
        store.writer.markAccessRemoved(StoreFixtures.W, AccessTarget.Channel(c))
        assertEquals(0, b.handle(discover()).getValue("files").jsonArray.size)
    }

    @Test fun discoverPagesWithOpaqueCursorAndFailsOfflineExplicitly() = world { c, _ ->
        repeat(25) { local(Wire.F(id(), c, "P$it.screening.json", "application/json", mutableListOf(id() to doc(c, "")))) }
        val b = bridge()
        val first = b.handle(discover())
        val cursor = first.getValue("next_cursor").jsonPrimitive.content
        val second = b.handle(discover(cursor))
        assertEquals(25, (first.getValue("files").jsonArray + second.getValue("files").jsonArray).map { it.jsonObject["file_id"] }.distinct().size)
        assertEquals(JsonNull, second["next_cursor"])
        assertEquals("unavailable", code { b.handle(discover("not-a-cursor")) })
        wire.offline = true
        assertEquals("offline", code { b.handle(discover()) })
    }

    private suspend fun World.openRef(b: NappletFileBridge): JsonObject = b.handle(discover()).getValue("files").jsonArray.single().jsonObject

    @Test fun readIsBoundedExactAndVerified() = world { c, _ ->
        val v1 = id()
        val project = Wire.F(id(), c, "A.screening.json", "application/json", mutableListOf(v1 to doc(c, "")))
        local(project)
        val b = bridge()
        val ref = openRef(b).getValue("ref")
        val read = b.handle(op("read", "channel_files", "ref" to ref, "expected_version_id" to JsonPrimitive(v1)))
        assertEquals("any", read.getValue("document").jsonObject.getValue("schema").jsonPrimitive.content)
        assertEquals("Studio", read.getValue("channel_name").jsonPrimitive.content)
        project.versions += id() to doc(c, "")
        assertEquals("changed", code { b.handle(op("read", "channel_files", "ref" to ref, "expected_version_id" to JsonPrimitive(v1))) })
        assertNull(code { b.handle(op("read", "channel_files", "ref" to ref, "expected_version_id" to JsonNull)) })
        project.tamper = true
        assertEquals("unavailable", code { b.handle(op("read", "channel_files", "ref" to ref, "expected_version_id" to JsonNull)) })
        project.tamper = false
        project.versions += id() to ByteArray(256 * 1024 + 1) { 32 }
        assertEquals("too_large", code { b.handle(op("read", "channel_files", "ref" to ref, "expected_version_id" to JsonNull)) })
        assertEquals("unavailable", code { b.handle(op("read", "channel_files", "ref" to JsonPrimitive("b".repeat(32)), "expected_version_id" to JsonNull)) })
        project.deny = true
        assertEquals("unavailable", code { b.handle(op("read", "channel_files", "ref" to ref, "expected_version_id" to JsonNull)) })
    }

    @Test fun resolveUsesOnlyTheDeclaredMappingAndNeverSubstitutesAPin() = world { c, other ->
        val cut1 = id(); val cut2 = id(); val big = id()
        val film = Wire.F(id(), c, "Film.mp4", "video/mp4", mutableListOf(cut1 to ByteArray(10) { 1 }, cut2 to ByteArray(12) { 2 }, big to ByteArray(65) { 3 }))
        val elsewhere = Wire.F(id(), other, "Other channel.mp4", "video/mp4", mutableListOf(id() to ByteArray(4)))
        val text = Wire.F(id(), c, "Script.txt", "text/plain", mutableListOf(id() to ByteArray(4)))
        val hidden = Wire.F(id(), c, "Hidden film.mp4", "video/mp4", mutableListOf(id() to ByteArray(4)), deny = true)
        listOf(film, elsewhere, text, hidden).forEach { wire.add(it) }
        val wrongParent = elsewhere.versions.single().first
        val entries = listOf(
            """{"file_id":"${film.id}","version_id":"$cut1"}""",
            """{"file_id":"${elsewhere.id}","version_id":"$wrongParent"}""",
            """{"file_id":"${text.id}","version_id":"${text.versions.single().first}"}""",
            """{"file_id":"${film.id}","version_id":"$wrongParent"}""",
            """{"file_id":"${hidden.id}","version_id":"${hidden.versions.single().first}"}""",
            """{"file_id":"https://example.invalid/x.m3u8","version_id":"$cut1"}""",
        ).joinToString(",")
        val pv = id()
        val project = Wire.F(id(), c, "P.screening.json", "application/json", mutableListOf(pv to doc(c, entries)))
        local(project)
        val b = bridge()
        val ref = openRef(b).getValue("ref")
        val r = b.handle(op("resolve", "file_media", "ref" to ref, "version_id" to JsonPrimitive(pv)))
        val items = r.getValue("items").jsonArray.map { it.jsonObject }
        assertEquals(listOf("ready", "unavailable", "unsupported", "ready", "unavailable", "unavailable"), items.map { it.getValue("status").jsonPrimitive.content })
        assertEquals("available", items[0].getValue("pinned").jsonPrimitive.content)
        assertEquals("missing", items[3].getValue("pinned").jsonPrimitive.content)
        assertTrue(items[3].getValue("revisions").jsonArray.none { it.jsonObject.getValue("pinned").jsonPrimitive.boolean })
        assertFalse(r.toString().contains("Other channel") || r.toString().contains("Hidden film"))
        val revisions = items[0].getValue("revisions").jsonArray.map { it.jsonObject }
        assertEquals(listOf(big, cut2, cut1), revisions.map { it.getValue("version_id").jsonPrimitive.content })
        assertEquals("too_large", revisions[0].getValue("reason").jsonPrimitive.content)
        assertNull(revisions[0]["handle"])
        assertTrue(revisions[0].getValue("latest").jsonPrimitive.boolean && revisions[2].getValue("pinned").jsonPrimitive.boolean)
        assertFalse(r.toString().contains("storage_object") || r.toString().contains("sha256"))
        // Resolve binds to the exact document version.
        project.versions += id() to doc(c, entries)
        assertEquals("changed", code { b.handle(op("resolve", "file_media", "ref" to ref, "version_id" to JsonPrimitive(pv))) })
    }

    @Test fun handlesAreSessionBoundExpiringRevalidatedAndDieWithThePage() = world { c, _ ->
        val cut = id()
        val film = Wire.F(id(), c, "Film.mp4", "video/mp4", mutableListOf(cut to ByteArray(10) { 7 }))
        wire.add(film)
        val pv = id()
        val project = Wire.F(id(), c, "P.screening.json", "application/json", mutableListOf(pv to doc(c, """{"file_id":"${film.id}","version_id":"$cut"}""")))
        local(project)
        val b = bridge()
        suspend fun handle() = b.handle(op("resolve", "file_media", "ref" to openRef(b).getValue("ref"), "version_id" to JsonPrimitive(project.versions.last().first)))
            .getValue("items").jsonArray[0].jsonObject.getValue("revisions").jsonArray[0].jsonObject.getValue("handle").jsonPrimitive.content
        val h = handle()
        val gate = NappletGestureGate { now }
        assertEquals("unavailable", code { b.present("c".repeat(32), session, NappletGestureGate { now }.also { it.touched() }) })
        assertEquals("gesture_required", code { b.present(h, session, gate) })
        gate.touched()
        assertEquals("unavailable", code { b.present(h, "f".repeat(32), gate) })
        val binding = b.present(h, session, gate)
        assertArrayEquals(ByteArray(10) { 7 }, b.load(binding).bytes)
        // Another page's bridge does not know this page's handles.
        assertEquals("unavailable", code { bridge().present(h, session, gate.also { it.touched() }) })
        film.tamper = true
        assertEquals("unavailable", code { b.load(binding) })
        film.tamper = false
        // Playback-time rechecks are metadata only: transient failure is offline, access loss is definite.
        val objectReads = wire.requested.count { it.endsWith("/object") }
        assertNull(code { b.recheck(binding) })
        assertEquals(objectReads, wire.requested.count { it.endsWith("/object") })
        wire.offline = true
        assertEquals("offline", code { b.recheck(binding) })
        wire.offline = false
        film.deny = true
        assertEquals("unavailable", code { b.recheck(binding) })
        film.deny = false
        project.deny = true
        assertEquals("unavailable", code { b.recheck(binding) })
        project.deny = false
        film.channel = id()
        assertEquals("unavailable", code { b.recheck(binding) })
        film.channel = c
        project.versions += id() to doc(c, """{"file_id":"${film.id}","version_id":"$cut"}""")
        assertEquals("changed", code { b.load(binding) })
        val fresh = handle()
        now += NappletFileBridge.HANDLE_TTL_MS + 1
        gate.touched()
        assertEquals("unavailable", code { b.present(fresh, session, gate) })
        val last = handle(); gate.touched()
        val kept = b.present(last, session, gate)
        b.destroy()
        assertEquals("unavailable", code { b.load(kept) })
        gate.touched()
        assertEquals("unavailable", code { b.present(last, session, gate) })
        assertEquals("unavailable", code { b.handle(discover()) })
    }

    @Test fun secondViewerUsesTheSameBridgeWithItsOwnMapping() = world(viewer) { c, _ ->
        val cut = id()
        val track = Wire.F(id(), c, "Song.m4a", "audio/mp4", mutableListOf(cut to ByteArray(5) { 4 }))
        wire.add(track)
        val pv = id()
        local(Wire.F(id(), c, "Mix.playlist.json", "application/json", mutableListOf(pv to """{"tracks":[{"media":"${track.id}","cut":"$cut"}]}""".toByteArray())))
        local(Wire.F(id(), c, "Ignored.screening.json", "application/json", mutableListOf(id() to doc(c, ""))))
        val b = bridge()
        val found = b.handle(discover()).getValue("files").jsonArray.single().jsonObject
        assertEquals("Mix.playlist.json", found.getValue("title").jsonPrimitive.content)
        val item = b.handle(op("resolve", "file_media", "ref" to found.getValue("ref"), "version_id" to JsonPrimitive(pv))).getValue("items").jsonArray.single().jsonObject
        assertEquals("ready", item.getValue("status").jsonPrimitive.content)
        assertTrue(item.getValue("revisions").jsonArray.single().jsonObject.getValue("playable").jsonPrimitive.boolean)
    }
}
