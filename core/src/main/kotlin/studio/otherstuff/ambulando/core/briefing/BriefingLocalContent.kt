package studio.otherstuff.ambulando.core.briefing

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.surfaces.localContentOwner
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/** A slot in the existing private workspace database. Only the verified reader can supply content. */
class BriefingLocalContent(
    private val store: LocalStore,
    connection: ConnectionRecord,
    private val workspace: WorkspaceRecord,
    private val current: () -> Boolean,
) {
    private val owner = connection.signerNpub
    private val binding = WorkspaceBoundary.digest(listOf(
        WorkspaceBoundary.of(connection, workspace).id, localContentOwner(connection, workspace),
    ))

    fun epoch(): Long = store.changes.revisions.value(LiveQuery.ACCESS_CHANGES + StoreTable.BRIEFING_AUTHORITY)

    suspend fun read(): Briefing? {
        if (!current()) return null
        val epoch = epoch()
        val saved = store.reader.read {
            val header = briefingHeader() ?: return@read null
            if (header.binding != binding || header.owner != owner || header.workspace != workspace.id ||
                !briefingDependenciesValid(header)) return@read null
            val body = stateValue(BODY) ?: return@read null
            header to body
        } ?: return null
        val (header, body) = saved
        val result = try {
            val bytes = body.toByteArray(Charsets.UTF_8)
            require(Sha256Hex.of(bytes) == header.digest)
            Briefing.parse(bytes, workspace.id, owner, header.location.author)
                .copy(location = header.location, authorName = header.authorName, version = header.version)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        return result.takeIf { current() && epoch == epoch() }
    }

    suspend fun refresh(api: TowerAPI, pinned: BriefingLocation?): Briefing? {
        val started = epoch()
        if (!current()) throw CancellationException("Briefing workspace changed")
        val savedHeader = store.reader.read { stateValue(HEADER) }
        val verified = try {
            api.readVerifiedBriefing(workspace.id, workspace.appNpub, owner, pinned)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!briefingTemporarilyUnavailable(e)) discard(savedHeader)
            throw e
        }
        if (verified == null) {
            discard(savedHeader)
            return null
        }
        return replace(verified, started)
    }

    /** A denial can clear the exact evidence it disproves across an unrelated access change. */
    private suspend fun discard(expected: String?) {
        if (expected == null) return
        store.writer.write {
            if (!current()) throw CancellationException("Briefing workspace changed")
            if (db.stateValue(HEADER) == expected && db.briefingHeader()?.binding == binding) clearBriefing()
        }
    }

    private suspend fun replace(verified: VerifiedBriefing, started: Long): Briefing {
        val header = BriefingHeader(binding, workspace.id, owner, verified.scope, requireNotNull(verified.content.location),
            verified.version, verified.digest, verified.content.authorName, workspace.raw.obj("identity"))
        val metadata = header.encode()
        val body = verified.bytes.toString(Charsets.UTF_8)
        val jobContext = currentCoroutineContext()
        store.writer.write {
            jobContext.ensureActive()
            if (!current() || started != epoch() || !db.briefingDependenciesValid(header)) {
                throw CancellationException("Briefing access changed")
            }
            db.run("INSERT OR REPLACE INTO app_state(key,value) VALUES (?,?),(?,?)", HEADER, metadata, BODY, body)
        }
        if (!current() || started != epoch()) throw CancellationException("Briefing access changed")
        return verified.content
    }
}

/** Invalid or denied evidence removes the saved copy. Intermittent connectivity leaves it readable. */
fun briefingTemporarilyUnavailable(e: Exception): Boolean =
    ConnectionFailure.isTransient(e) ||
        e is TowerError.Http && e.status in setOf(408, 429, 500)

private const val HEADER = "daily-briefing.v1:header"
private const val BODY = "daily-briefing.v1:body"

private data class BriefingHeader(
    val binding: String,
    val workspace: String,
    val owner: String,
    val scope: String,
    val location: BriefingLocation,
    val version: String,
    val digest: String,
    val authorName: String?,
    val workspaceIdentity: JsonObject?,
) {
    fun encode() = buildJsonObject {
        put("binding", binding)
        put("workspace", workspace)
        put("owner", owner)
        put("scope", scope)
        put("channel", location.channelId)
        put("file", location.fileId)
        put("author", location.author)
        put("version", version)
        put("sha256", digest)
        put("author_name", authorName)
        put("identity", workspaceIdentity ?: JsonNull)
    }.toString()
}

private fun SqlConnection.stateValue(key: String): String? =
    first("SELECT value FROM app_state WHERE key = ?", key) { it.text(0) }

private fun SqlConnection.briefingHeader(): BriefingHeader? = stateValue(HEADER)?.let { raw ->
    runCatching {
        val o = Json.parseToJsonElement(raw).jsonObject
        fun text(key: String) = requireNotNull(o.string(key))
        fun id(key: String) = requireNotNull(lowerUUID(text(key)))
        BriefingHeader(text("binding"), id("workspace"), text("owner"), id("scope"),
            BriefingLocation(id("channel"), id("file"), text("author")), id("version"), text("sha256"),
            o.string("author_name"), o.obj("identity"))
    }.getOrNull()
}

private fun SqlConnection.briefingDependenciesValid(header: BriefingHeader): Boolean {
    val (channel, file, author) = header.location
    val workspace = header.workspace
    val workspaceRevoked = first("SELECT raw,access_removed FROM workspaces WHERE workspace_id = ?", workspace) {
        it.bool(1) || parseRaw(it.text(0)).obj("identity") != header.workspaceIdentity
    } == true
    if (workspaceRevoked) return false
    val scopeRevoked = first("SELECT raw,access_removed FROM scopes WHERE workspace_id = ? AND id = ?", workspace, header.scope) {
        it.bool(1) || !BriefingPrivacy.active(parseRaw(it.text(0)))
    } == true
    if (scopeRevoked) return false
    val channelRow = channelRow(workspace, channel)
    if (channelRow != null && (channelRow.scopeId != header.scope || !BriefingPrivacy.owns(channelRow, header.owner) ||
            channelRow.raw.obj("metadata")?.obj("briefing")?.string("author_npub") != author)) return false
    val fileRow = fileRow(workspace, file)
    return fileRow == null || fileRow.channelId == channel && BriefingPrivacy.owns(fileRow, header.owner, author)
}

private fun WriteTx.clearBriefing(): Boolean =
    db.run("DELETE FROM app_state WHERE key IN (?, ?)", HEADER, BODY) > 0

/** A complete list can confirm absence even before the corresponding generic rows have been hydrated. */
internal fun WriteTx.reconcileBriefingScopes(workspace: String, listed: Set<String>, complete: Boolean) =
    reconcileBriefing(workspace) { header ->
        header.scope in listed && !db.briefingDependenciesValid(header) || complete && header.scope !in listed
    }

internal fun WriteTx.reconcileBriefingChannels(workspace: String, scope: String, listed: Set<String>, complete: Boolean) =
    reconcileBriefing(workspace) { header ->
        header.location.channelId in listed && !db.briefingDependenciesValid(header) ||
            complete && header.scope == scope && header.location.channelId !in listed
    }

internal fun WriteTx.reconcileBriefingFiles(workspace: String, listed: Set<String>, completeChannel: String?) =
    reconcileBriefing(workspace) { header ->
        header.location.fileId in listed && !db.briefingDependenciesValid(header) ||
            completeChannel == header.location.channelId && header.location.fileId !in listed
    }

private fun WriteTx.reconcileBriefing(workspace: String, invalid: (BriefingHeader) -> Boolean) {
    val header = db.briefingHeader() ?: return
    if (header.workspace == workspace && invalid(header) && clearBriefing()) emit(StoreTable.ACCESS, workspace)
}

internal fun WriteTx.invalidateBriefingWorkspace(workspace: String) =
    invalidateBriefing(workspace) { true }

internal fun WriteTx.invalidateBriefingFile(workspace: String, file: String) =
    invalidateBriefing(workspace) { it.location.fileId == file }

internal fun WriteTx.invalidateBriefingChannel(workspace: String, channel: String) =
    invalidateBriefing(workspace) { it.location.channelId == channel }

internal fun WriteTx.invalidateBriefingScope(workspace: String, scope: String) =
    invalidateBriefing(workspace) { it.scope == scope }

private fun WriteTx.invalidateBriefing(workspace: String, matches: (BriefingHeader) -> Boolean) {
    val header = db.briefingHeader()
    if (header == null || header.workspace == workspace && matches(header)) {
        clearBriefing()
        emit(StoreTable.ACCESS, workspace)
    }
}


/** An authenticated access-change event makes the previous grant proof stale for its affected location. */
internal suspend fun StoreWriter.invalidateBriefingAuthority(workspace: String, channels: Set<String?>) = write {
    val header = db.briefingHeader()
    if (header == null || header.workspace == workspace && (null in channels || header.location.channelId in channels)) {
        clearBriefing()
        emit(StoreTable.BRIEFING_AUTHORITY, workspace)
    }
}
