package studio.otherstuff.ambulando.core.surfaces

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.WorkspaceSync
import studio.otherstuff.ambulando.core.transport.*
import java.security.SecureRandom
import java.util.Base64

/** A capability failure with a frame-visible code. Denied and missing are deliberately the same `unavailable`. */
class NappletBridgeError(val code: String) : Exception("Napplet bridge: $code") {
    init { require(code in NappletRuntimeProtocol.errorCodes) }
}

/** Taps observed by the host outside the frame's control. One tap authorizes at most one presentation. */
class NappletGestureGate(private val clock: () -> Long = System::currentTimeMillis) {
    @Volatile private var touched = Long.MIN_VALUE
    fun touched() { touched = clock() }
    @Synchronized fun consume(): Boolean {
        val ok = touched != Long.MIN_VALUE && clock() - touched in 0..WINDOW_MS
        touched = Long.MIN_VALUE; return ok
    }
    companion object { const val WINDOW_MS = 5000L }
}

/** The exact original a handle names, revalidated before each presentation. */
data class NappletMediaBinding(
    val handle: String,
    val viewer: String, val workspace: String, val napplet: String, val digest: String, val session: String,
    val channel: String, val sourceFile: String, val sourceVersion: String,
    val mediaFile: String, val mediaVersion: String, val size: Long, val contentType: String, val sha256: String,
    val expiresAt: Long,
)

class NappletMedia(val binding: NappletMediaBinding, val bytes: ByteArray)

/**
 * One mounted page's File and media bridge (host runtime 4). Refs and handles are random, bound to this session and
 * forgotten on [destroy]. Every operation fetches current NStack metadata; nothing is served from the offline cache.
 */
class NappletFileBridge(
    private val reader: StoreReader,
    private val workspace: WorkspaceRecord,
    private val viewer: String,
    private val napplet: String,
    private val digest: String,
    val session: String,
    private val declarations: NappletCapabilities,
    /** A TowerAPI whose every signing/HTTP boundary rechecks local access to the named File. */
    private val api: (fileId: String) -> TowerAPI,
    private val current: () -> Boolean,
    private val refreshFiles: suspend () -> Unit = {},
    private val maxMediaBytes: Long = MAX_DOWNLOAD_BYTES.toLong(),
    private val playable: Set<String> = PLAYABLE,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Ref(val file: String, val channel: String)
    private val random = SecureRandom()
    private val lock = Any()
    private val refs = bounded<String, Ref>()
    private val handles = bounded<String, NappletMediaBinding>()
    @Volatile private var destroyed = false
    @Volatile private var refreshedAt = Long.MIN_VALUE

    fun destroy() = synchronized(lock) { destroyed = true; refs.clear(); handles.clear() }
    val active get() = !destroyed

    private fun token() = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun live() { if (destroyed || !current()) throw NappletBridgeError("unavailable") }

    /** Dispatch a validated capability envelope; results follow the contract's exact shapes. */
    suspend fun handle(request: JsonObject): JsonObject {
        live()
        require(NappletRuntimeProtocol.text(request, "session") == session)
        return guard {
            when (NappletRuntimeProtocol.text(request, "operation")) {
                "discover" -> discover(request)
                "read" -> read(request)
                "resolve" -> resolve(request)
                else -> throw NappletBridgeError("unavailable")
            }
        }
    }

    /** Checks the handle and the host-observed gesture. Bytes are loaded separately by [load]. */
    fun present(handle: String, requestSession: String, gesture: NappletGestureGate): NappletMediaBinding {
        live()
        val binding = synchronized(lock) { handles[handle] }
        if (binding == null || binding.handle != handle || requestSession != session || binding.session != session || binding.viewer != viewer ||
            binding.workspace != workspace.id || binding.napplet != napplet || binding.digest != digest || clock() > binding.expiresAt) {
            throw NappletBridgeError("unavailable")
        }
        if (!gesture.consume()) throw NappletBridgeError("gesture_required")
        return binding
    }

    /**
     * Metadata-only recheck for a bound original: source File accessible in its channel with the bound head, media File
     * accessible in the same channel, exact version still in history with the same size, type and SHA-256. Used before
     * download and periodically during playback. Throws `offline` on a transient failure, otherwise a definite code.
     */
    suspend fun recheck(binding: NappletMediaBinding): FileVersionRecord = guard {
        live()
        if (synchronized(lock) { !handles.containsValue(binding) }) throw NappletBridgeError("unavailable")
        val source = fresh(binding.sourceFile)
        if (!sourceAllowed(source) || source.file.channelId != binding.channel) throw NappletBridgeError("unavailable")
        if (source.currentVersion != binding.sourceVersion) throw NappletBridgeError("changed")
        val media = fresh(binding.mediaFile)
        if (!media.usable || media.file.channelId != binding.channel) throw NappletBridgeError("unavailable")
        val (versions, _) = versions(binding.mediaFile)
        val v = versions.firstOrNull { it.id == binding.mediaVersion } ?: throw NappletBridgeError("unavailable")
        if (v.sizeBytes != binding.size || v.sha256 != binding.sha256 || mime(v.contentType) != binding.contentType) throw NappletBridgeError("unavailable")
        live()
        v
    }

    /** Rechecks, then downloads and verifies the exact original. Expiry applies to starting playback, not to rechecks. */
    suspend fun load(binding: NappletMediaBinding): NappletMedia {
        if (clock() > binding.expiresAt) throw NappletBridgeError("unavailable")
        val v = recheck(binding)
        return guard {
            if (binding.size > maxMediaBytes) throw NappletBridgeError("too_large")
            val bytes = reader.withArtefactAccess(workspace, binding.mediaFile, current) {
                api(binding.mediaFile).fileVersionBytes(workspace.id, workspace.appNpub, binding.mediaFile, v)
            }
            if (bytes.size.toLong() != binding.size || Sha256Hex.of(bytes) != binding.sha256) throw NappletBridgeError("unavailable")
            live()
            NappletMedia(binding, bytes)
        }
    }

    // MARK: discover

    private data class Candidate(val id: String, val channel: String, val channelName: String, val updatedAt: String)

    private suspend fun allowedChannels(): Map<String, String> {
        val accessible = reader.read {
            query("""SELECT c.id, c.name FROM channels c WHERE c.workspace_id=? AND c.access_removed=0
                AND NOT EXISTS (SELECT 1 FROM scopes s WHERE s.workspace_id=c.workspace_id AND s.id=c.scope_id AND s.access_removed=1)""",
                workspace.id) { it.text(0)!! to it.text(1).orEmpty() }
        }.toMap()
        val declared = declarations.files!!.channels
        return if (declared == null) accessible else accessible.filterKeys { it in declared }
    }

    private suspend fun discover(request: JsonObject): JsonObject {
        val files = declarations.files ?: throw NappletBridgeError("unavailable")
        val limit = NappletRuntimeProtocol.integer(request, "limit").toInt()
        var channels = allowedChannels()
        request["channel_id"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content?.let { narrow -> channels = channels.filterKeys { it == narrow } }
        val after = request["cursor"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content?.let(::decodeCursor)
        val first = after == null
        if (first && (refreshedAt == Long.MIN_VALUE || clock() - refreshedAt > REFRESH_INTERVAL_MS)) {
            refreshedAt = clock()
            runCatching { refreshFiles() }.onFailure { if (it is CancellationException) throw it }
        }
        val candidates = if (channels.isEmpty()) emptyList() else reader.read {
            val marks = channels.keys.joinToString(",") { "?" }
            val args = mutableListOf<Any?>(workspace.id, files.mime, files.mime + ";%", "%" + likeEscape(files.suffix))
            args.addAll(channels.keys)
            val cursorSql = if (after != null) { args.addAll(listOf(after.first, after.first, after.second)); "AND (f.updated_at < ? OR f.updated_at = ? AND f.id < ?)" } else ""
            args.add(limit + 1)
            query("""SELECT f.id, f.channel_id, f.updated_at FROM files f
                WHERE f.workspace_id=? AND f.archived=0 AND f.access_removed=0
                  AND (lower(f.content_type)=? OR lower(f.content_type) LIKE ?)
                  AND lower(f.display_name) LIKE ? ESCAPE '\'
                  AND f.channel_id IN ($marks) $cursorSql
                ORDER BY f.updated_at DESC, f.id DESC LIMIT ?""", *args.toTypedArray()) {
                Candidate(it.text(0)!!, it.text(1)!!, "", it.text(2)!!)
            }
        }
        val page = candidates.take(limit)
        val results = mutableListOf<JsonObject>()
        for (c in page) {
            live()
            // A title is shown only after NStack confirms the File is still eligible right now.
            val fresh = quietly { fresh(c.id) } ?: continue
            if (!sourceAllowed(fresh)) continue
            val channelId = fresh.file.channelId
            if (channelId !in channels) continue
            val version = fresh.currentVersion ?: continue
            val ref = token()
            synchronized(lock) { live(); refs[ref] = Ref(fresh.file.id, channelId) }
            results += buildJsonObject {
                put("ref", ref); put("file_id", fresh.file.id); put("version_id", version); put("title", fresh.file.displayName)
                put("channel_id", channelId); put("channel_name", channels.getValue(channelId)); put("updated_at", fresh.file.updatedAt)
            }
        }
        val complete = channels.keys.all { reader.listSyncComplete(workspace.id, WorkspaceSync.filesKey(workspace.id, it)) == true }
        return buildJsonObject {
            put("files", JsonArray(results))
            put("next_cursor", if (candidates.size > limit) JsonPrimitive(encodeCursor(page.last())) else JsonNull)
            put("index", if (complete) "complete" else "partial")
            put("syncing", refreshedAt != Long.MIN_VALUE && clock() - refreshedAt < SYNCING_MS)
        }
    }

    private fun encodeCursor(c: Candidate) = Base64.getUrlEncoder().withoutPadding().encodeToString((c.updatedAt + "\n" + c.id).toByteArray())
    private fun decodeCursor(s: String): Pair<String, String> = try {
        val parts = String(Base64.getUrlDecoder().decode(s)).split("\n")
        require(parts.size == 2 && GenericNapplet.uuid.matches(parts[1]) && parts[0].length in 1..64); parts[0] to parts[1]
    } catch (e: Exception) { throw NappletBridgeError("unavailable") }

    // MARK: read / resolve

    private class Fresh(val file: FileRecord, val currentVersion: String?, val usable: Boolean)

    private suspend fun fresh(fileId: String): Fresh {
        val file = reader.withArtefactAccess(workspace, fileId, current) { api(fileId).artefactFile(workspace.id, workspace.appNpub, fileId) }
        val deleted = file.raw["deleted_at"].let { it != null && it != JsonNull } || file.raw["record_state"] == JsonPrimitive("deleted")
        val currentVersion = (file.raw["current_version_id"] as? JsonPrimitive)?.contentOrNull?.lowercase()
            ?: ((file.raw["current_version"] as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull?.lowercase()
        return Fresh(file, currentVersion?.takeIf { GenericNapplet.uuid.matches(it) }, file.workspaceId == workspace.id && !file.archived && !deleted)
    }

    private suspend fun sourceAllowed(f: Fresh): Boolean {
        val decl = declarations.files ?: return false
        return f.usable && mime(f.file.contentType) == decl.mime && f.file.displayName.lowercase().endsWith(decl.suffix) &&
            f.file.channelId in allowedChannels()
    }

    private suspend fun document(ref: String, expected: String?, strict: Boolean): Pair<JsonObject, JsonObject> {
        val r = synchronized(lock) { refs[ref] } ?: throw NappletBridgeError("unavailable")
        val f = fresh(r.file)
        if (!sourceAllowed(f) || f.file.channelId != r.channel) throw NappletBridgeError("unavailable")
        val head = reader.withArtefactAccess(workspace, r.file, current) { api(r.file).genericNappletHead(workspace.id, workspace.appNpub, r.file) }.versions.single()
        if (f.currentVersion != null && f.currentVersion != head.id) throw NappletBridgeError("changed")
        if ((strict || expected != null) && head.id != expected) throw NappletBridgeError("changed")
        val size = head.sizeBytes ?: throw NappletBridgeError("unavailable")
        if (size > DOCUMENT_BYTES) throw NappletBridgeError("too_large")
        if (size < 1 || head.sha256 == null || mime(head.contentType).let { it != null && it != declarations.files!!.mime }) throw NappletBridgeError("unavailable")
        val bytes = reader.withArtefactAccess(workspace, r.file, current) { api(r.file).fileVersionBytes(workspace.id, workspace.appNpub, r.file, head) }
        if (bytes.size.toLong() != size || Sha256Hex.of(bytes) != head.sha256) throw NappletBridgeError("unavailable")
        val doc = try { GenericJson.validate(GenericJson.decode(bytes)) } catch (e: Exception) { throw NappletBridgeError("unavailable") }
        val name = allowedChannels()[f.file.channelId] ?: throw NappletBridgeError("unavailable")
        return doc to buildJsonObject {
            put("ref", ref); put("file_id", f.file.id); put("version_id", head.id); put("version_number", head.versionNumber)
            put("title", f.file.displayName); put("channel_id", f.file.channelId); put("channel_name", name)
            put("updated_at", f.file.updatedAt); put("size_bytes", size)
        }
    }

    private suspend fun read(request: JsonObject): JsonObject {
        val expected = request["expected_version_id"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
        val (doc, meta) = document(NappletRuntimeProtocol.text(request, "ref"), expected, false)
        return JsonObject(meta + ("document" to doc))
    }

    private suspend fun versions(fileId: String): Pair<List<FileVersionRecord>, Boolean> {
        val path = TowerAPI.base(workspace.id) + "/files/" + TowerAPI.uuid(fileId) + "/versions"
        val reply = reader.withArtefactAccess(workspace, fileId, current) {
            GenericJson.decode(api(fileId).client.request(path = path, query = listOf("limit" to "200"), appNpub = workspace.appNpub))
        }
        val rows = reply["versions"]?.jsonArray?.map { FileVersionRecord.parse(it.jsonObject) } ?: throw NappletBridgeError("unavailable")
        return rows.filter { it.fileId == fileId }.sortedByDescending { it.versionNumber } to (rows.size < 200)
    }

    private suspend fun resolve(request: JsonObject): JsonObject {
        val media = declarations.media ?: throw NappletBridgeError("unavailable")
        val ref = NappletRuntimeProtocol.text(request, "ref")
        val version = NappletRuntimeProtocol.text(request, "version_id")
        val (doc, meta) = document(ref, version, true)
        val source = synchronized(lock) { refs[ref] } ?: throw NappletBridgeError("unavailable")
        val entries = doc[media.list] as? JsonArray ?: throw NappletBridgeError("unsupported")
        if (entries.size > MAX_ITEMS) throw NappletBridgeError("unsupported")
        val items = entries.mapIndexed { index, entry ->
            live()
            val o = entry as? JsonObject
            val fileId = (o?.get(media.file) as? JsonPrimitive)?.takeIf { it.isString }?.content?.lowercase()?.takeIf { GenericNapplet.uuid.matches(it) }
            val pinned = (o?.get(media.version) as? JsonPrimitive)?.takeIf { it.isString }?.content?.lowercase()?.takeIf { GenericNapplet.uuid.matches(it) }
            fun unavailable() = buildJsonObject {
                put("index", index); put("file_id", fileId?.let(::JsonPrimitive) ?: JsonNull)
                put("pinned_version_id", pinned?.let(::JsonPrimitive) ?: JsonNull); put("status", "unavailable")
            }
            if (fileId == null || pinned == null) return@mapIndexed unavailable()
            val f = quietly { fresh(fileId) } ?: return@mapIndexed unavailable()
            if (!f.usable || f.file.channelId != source.channel) return@mapIndexed unavailable()
            val type = mime(f.file.contentType)
            if (type == null || type !in media.mimes) return@mapIndexed buildJsonObject {
                put("index", index); put("file_id", fileId); put("pinned_version_id", pinned); put("status", "unsupported"); put("title", f.file.displayName)
            }
            val (history, complete) = quietly { versions(fileId) } ?: return@mapIndexed unavailable()
            val head = f.currentVersion ?: history.firstOrNull()?.id
            buildJsonObject {
                put("index", index); put("file_id", fileId); put("pinned_version_id", pinned); put("status", "ready")
                put("title", f.file.displayName); put("content_type", type)
                // A missing pin stays missing: another version is never substituted.
                put("pinned", if (history.any { it.id == pinned }) "available" else "missing")
                put("revisions_complete", complete)
                put("revisions", JsonArray(history.map { v -> revision(v, v.id == head, v.id == pinned, source.channel, source.file, NappletRuntimeProtocol.text(meta, "version_id")) }))
            }
        }
        return buildJsonObject { put("ref", ref); put("version_id", version); put("items", JsonArray(items)) }
    }

    private fun revision(v: FileVersionRecord, latest: Boolean, pinned: Boolean, channel: String, sourceFile: String, sourceVersion: String): JsonObject {
        val type = mime(v.contentType)
        val size = v.sizeBytes ?: 0
        val media = declarations.media!!
        val supported = type != null && type in media.mimes && type in playable && v.sha256 != null && size > 0
        val reason = when { !supported -> "unsupported"; size > maxMediaBytes -> "too_large"; else -> null }
        return buildJsonObject {
            put("version_id", v.id); put("version_number", v.versionNumber); put("created_at", v.createdAt); put("size_bytes", size)
            put("content_type", type?.let(::JsonPrimitive) ?: JsonNull); put("latest", latest); put("pinned", pinned); put("playable", reason == null)
            if (reason == null && "present" in media.operations) {
                val handle = token()
                synchronized(lock) {
                    live()
                    handles[handle] = NappletMediaBinding(handle, viewer, workspace.id, napplet, digest, session, channel, sourceFile, sourceVersion,
                        v.fileId, v.id, size, type!!, v.sha256!!, clock() + HANDLE_TTL_MS)
                }
                put("handle", handle)
            }
            if (reason != null) put("reason", reason)
        }
    }

    /** Per-item checks: denial or absence omits the item; a lost connection fails the whole operation. */
    private suspend fun <T> quietly(block: suspend () -> T): T? = try { block() }
        catch (e: CancellationException) { throw e }
        catch (e: java.io.IOException) { throw NappletBridgeError("offline") }
        catch (e: NappletBridgeError) { if (e.code == "offline") throw e else null }
        catch (e: Exception) { null }

    private suspend fun <T> guard(block: suspend () -> T): T = try { block() } catch (e: NappletBridgeError) { throw e }
        catch (e: CancellationException) { throw e }
        catch (e: java.io.IOException) { throw NappletBridgeError("offline") }
        catch (e: FileTransferError) { throw NappletBridgeError(if (e == FileTransferError.TooLarge) "too_large" else "unavailable") }
        catch (e: Exception) { throw NappletBridgeError("unavailable") }

    companion object {
        const val HANDLE_TTL_MS = 15 * 60 * 1000L
        const val DOCUMENT_BYTES = 256 * 1024L
        const val MAX_ITEMS = 32
        const val REFRESH_INTERVAL_MS = 60_000L
        const val SYNCING_MS = 15_000L
        private const val MAX_ENTRIES = 2000
        /** Self-contained originals Android's MediaPlayer opens from memory. Playlists and streams are excluded. */
        val PLAYABLE = setOf("video/mp4", "video/x-m4v", "video/quicktime", "video/3gpp", "video/webm",
            "audio/mp4", "audio/x-m4a", "audio/mpeg", "audio/aac", "audio/ogg")
        fun mime(value: String?) = value?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        private fun likeEscape(s: String) = s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        private fun <K, V> bounded() = object : LinkedHashMap<K, V>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?) = size > MAX_ENTRIES
        }
    }
}
