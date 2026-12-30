package studio.otherstuff.ambulando.core.workspaces

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.*
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.browser.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.surfaces.artefactFile
import studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceGuard

@Serializable
data class InstalledSite(
    val boundary: String, val file: String, val channel: String, val sourceScope: String?,
    val revision: Long, val digest: String, val size: Long, val manifest: SiteManifest,
    val installation: String? = null, val versionAuthor: String? = null
) {
    fun canRenewApprovalsFrom(old: InstalledSite): Boolean =
        !installation.isNullOrBlank() && versionAuthor != null && revision > old.revision &&
            old.copy(revision = revision, digest = digest, size = size) == this

    val approvalScope get() = siteHash(Json.encodeToString(this).toByteArray())
    val profile get() = "site-" + siteHash(("$boundary/$file" + installation?.let { "/$it" }.orEmpty()).toByteArray())
    fun archive(root: File) = File(root,"$profile-$digest.zip")
    fun accessible(row: FileRecord?) = row != null && !row.accessRemoved && !row.archived &&
        row.channelId == channel && row.scopeId == sourceScope && row.storageObjectId != null &&
        row.raw.string("record_state") != "deleted" && row.raw.string("deleted_at") == null
}

internal const val SITE_COLLECTION = "ambulando_nsite_installs_v1"
internal fun WorkspaceBoundary.sitePath(): String {
    require(studio.otherstuff.ambulando.core.appdata.AppDataKeys.isAppNpub(appNpub))
    return TowerAPI.base(workspaceId) + "/apps/$appNpub/db/$SITE_COLLECTION/rows"
}

fun FileRecord.siteVersion() = lowerUUID(raw.string("current_version_id")) ?: lowerUUID(raw.obj("current_version")?.string("id"))

fun FileRecord.siteAuthor(): String? {
    val version = raw.obj("current_version") ?: return null
    val id = lowerUUID(raw.string("current_version_id")) ?: return null
    if (lowerUUID(version.string("id")) != id) return null
    return version.string("created_by_actor_npub")?.takeIf {
        studio.otherstuff.ambulando.core.nostr.NostrKeys.publicKeyHex(it) != null
    }
}

@Serializable
data class SiteLink(
    val schema: Int, @SerialName("workspace_id") val workspace: String,
    @SerialName("file_id") val file: String, @SerialName("channel_id") val channel: String,
    val title: String, val alias: String, val revision: Long, val sha256: String,
    @SerialName("version_id") val version: String? = null
) {
    init {
        require(schema == 1 && revision > 0 && sha256.matches(Regex("[a-f0-9]{64}")))
        require(listOfNotNull(workspace,file,channel,version).all { lowerUUID(it) == it })
        SiteManifest(1,title,alias,emptyList())
    }

    fun rowId(owner: String) = siteHash("$owner-$workspace-$file".toByteArray())

    fun create(owner: String) = buildJsonObject {
        put("row_id",rowId(owner))
        put("visibility","private")
        put("owner_npub",owner)
        put("data",Json.encodeToJsonElement(this@SiteLink))
    }

    fun matches(source: FileRecord) = source.workspaceId == workspace && source.id == file &&
        source.channelId == channel && source.rowVersion == revision && source.sha256 == sha256 &&
        (version == null || version == source.siteVersion())
}

internal fun WorkspaceBoundary.decodeSite(row: JsonObject): SiteLink? = runCatching {
    require(row.string("owner_npub") == signerNpub && row.string("visibility") == "private" &&
        row.string("app_npub") == appNpub && row.string("collection") == SITE_COLLECTION)
    val site = Json.decodeFromJsonElement<SiteLink>(row.getValue("data"))
    require(site.workspace == workspaceId && row.string("row_id") == site.rowId(signerNpub))
    site
}.getOrNull()

// E1 and sync encryption are independent. Missing or ambiguous status is not permission.
internal fun WorkspaceBoundary.standardSiteWorkspace(e1: JsonObject, sync: JsonObject): Boolean =
    e1.string("workspace_id") == workspaceId && e1.string("mode") == "standard" &&
        e1.isNullOrAbsent("active_epoch") && e1.isNullOrAbsent("key_id") &&
        sync["enabled"] == JsonPrimitive(false) && sync.isNullOrAbsent("epoch") &&
        sync.isNullOrAbsent("protocol") && sync.isNullOrAbsent("encryption_epoch")

/**
 * Private packages, their discovery rows and their updates are limited to standard workspaces. Encrypted
 * workspaces fail closed: no install, no update and no plaintext discovery row. A verified installation
 * still launches from local bytes while its File, channel and workspace remain accessible.
 */
fun WorkspaceRuntime.siteInstallsEnabled() = siteLinksEnabled()

private fun WorkspaceRuntime.siteLinksEnabled() =
    !workspace.accessRemoved && !EncryptedWorkspaceGuard.isEncrypted(boundary.origin,workspace.id) &&
        listOf("encryption","e1").all { workspace.raw.isNullOrAbsent(it) || workspace.raw.obj(it)?.string("mode") == "standard" }

private suspend fun WorkspaceBoundary.requireStandardSites(client: TowerClient) {
    suspend fun status(route: String) = parseJsonObject(client.request(
        path = TowerAPI.base(workspaceId) + route, appNpub = appNpub), "workspace protection")
    val e1 = status("/encryption/state")
    val sync = status("/sync-encryption")
    require(standardSiteWorkspace(e1,sync))
}

// The durable installed list is the retry source. There is no conditional PATCH on this route.
suspend fun WorkspaceRuntime.syncSiteLinks(force: Boolean = false) {
    if (!canSend || !siteLinksEnabled()) return
    engine.enqueue("private-sites", SyncPriority.BACKGROUND, force) {
        try {
            val b = boundary
            val owner = b.signerNpub
            val client = TowerClient(TowerOrigin(b.origin),directTransport,sync.identity)
            suspend fun request(body: JsonObject? = null, offset: Int = 0): JsonObject {
                b.requireOwns(connection,workspace)
                require(canSend && siteLinksEnabled())
                sync.identity.requireSigner(owner)
                if (offset == 0) b.requireStandardSites(client)
                require(canSend && siteLinksEnabled())
                sync.identity.requireSigner(owner)
                val query = if (body == null) listOf("visibility" to "private","owner_npub" to owner,
                    "limit" to "100","offset" to offset.toString()) else emptyList()
                val bytes = client.request(if (body == null) "GET" else "POST",b.sitePath(),query,b.appNpub,body?.let(::jsonBody))
                val result = parseJsonObject(bytes,"private sites")
                require(result.string("workspace_id") == b.workspaceId && result.string("app_npub") == b.appNpub &&
                    result.string("collection") == SITE_COLLECTION)
                return result
            }
            val links = linkedMapOf<String,SiteLink>()
            val occupied = mutableSetOf<String>()
            var offset = 0
            do {
                val page = requireNotNull(request(offset = offset).objects("rows"))
                require(page.size <= 100)
                for (row in page) {
                    row.string("row_id")?.let(occupied::add)
                    b.decodeSite(row)?.let { links.putIfAbsent(it.file,it) }
                }
                offset += page.size
                require(offset <= 10000)
            } while (page.size == 100)
            val key = "private-sites:${b.id}"
            val encoded = Json.encodeToString(links.values.toList())
            if (store.reader.state("$key:links") != encoded) store.writer.setState("$key:links",encoded)
            val snapshot = store.reader.state(key) ?: return@enqueue
            val local = Json.decodeFromString<List<InstalledSite>>(snapshot)
            for (site in local.distinctBy { it.file }) {
                if (site.boundary != b.id) continue
                val file = store.reader.file(b.workspaceId,site.file)
                if (!site.accessible(file) || store.reader.isChannelAccessRemoved(b.workspaceId,site.channel) ||
                    store.reader.channel(b.workspaceId,site.channel)?.accessRemoved != false) continue
                val version = file?.takeIf { it.rowVersion == site.revision && it.sha256 == site.digest }?.siteVersion()
                val link = SiteLink(1,b.workspaceId,site.file,site.channel,site.manifest.name,site.manifest.alias,site.revision,site.digest,version)
                if (link.rowId(owner) in occupied) continue
                if (store.reader.state(key) != snapshot) break
                try {
                    require(b.decodeSite(requireNotNull(request(link.create(owner)).obj("row"))) == link)
                } catch (e: TowerError.Http) {
                    if (e.status !in listOf(400,409)) throw e
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            // Unsupported or offline servers retain cached links. Retry on the next workspace resume.
        }
    }
}

// Explicit refresh must bypass both the export cache and the installed archive.
suspend fun WorkspaceRuntime.freshSiteBytes(file: FileRecord): ByteArray =
    engine.perform("site-download:${file.id}") {
        boundary.requireOwns(connection,workspace)
        require(canSend && siteLinksEnabled() && file.workspaceId == workspace.id)
        sync.identity.requireSigner(connection.signerNpub)
        require(!store.reader.isChannelAccessRemoved(workspace.id,file.channelId))
        require(store.reader.channel(workspace.id,file.channelId)?.accessRemoved == false)
        sync.api(connection).fileObject(workspace.id,workspace.appNpub,file.id).bytes
    }

suspend fun WorkspaceRuntime.siteSource(link: SiteLink): FileRecord = engine.perform("site-source:${link.file}") {
    require(workspace.id == link.workspace)
    readSiteSource(link.file,link.channel).also { refuseOlderRevision(it.rowVersion,link.revision) }
}

/** Current metadata for a known package File, e.g. a saved App card on a device without the installation. */
suspend fun WorkspaceRuntime.siteFile(fileId: String): FileRecord = engine.perform("site-source:$fileId") {
    val channel = requireNotNull(store.reader.file(workspace.id,fileId)?.channelId)
    readSiteSource(fileId,channel)
}

private suspend fun WorkspaceRuntime.readSiteSource(fileId: String, channel: String): FileRecord {
    require(siteLinksEnabled() && canSend)
    sync.identity.requireSigner(connection.signerNpub)
    require(!store.reader.isChannelAccessRemoved(workspace.id,channel))
    require(store.reader.channel(workspace.id,channel)?.accessRemoved == false)
    val file = sync.api(connection).artefactFile(workspace.id,workspace.appNpub,fileId)
    require(file.channelId == channel && !file.archived && !file.accessRemoved && file.storageObjectId != null &&
        file.raw.string("record_state") != "deleted" && file.raw.string("deleted_at") == null &&
        file.sha256 != null && (file.sizeBytes ?: 0) in 1..8388608L)
    store.writer.cacheVerifiedArtefact(file) { canSend && !workspace.accessRemoved }
    return file
}

/**
 * Targeted, coalesced background check of installed packages' current File metadata. Launch never waits for it.
 * A newer revision only marks an update as available. Confirmed loss of access is recorded locally so the
 * installation stops launching. Offline or transient failures keep the cached state.
 */
suspend fun WorkspaceRuntime.checkInstalledSites(sites: List<InstalledSite>) {
    if (!canSend || !siteLinksEnabled()) return
    for (site in sites.filter { it.boundary == boundary.id }.distinctBy { it.file }) {
        engine.enqueue("site-check:${site.file}", SyncPriority.BACKGROUND) {
            try {
                boundary.requireOwns(connection,workspace)
                require(canSend && siteLinksEnabled())
                sync.identity.requireSigner(connection.signerNpub)
                val file = try { sync.api(connection).artefactFile(workspace.id,workspace.appNpub,site.file) }
                    catch (e: TowerError.Http) {
                        if (e.status in setOf(403,404)) store.writer.markAccessRemoved(workspace.id,AccessTarget.File(site.file))
                        return@enqueue
                    }
                // A moved, archived or deleted record is kept as received, so local checks refuse the launch.
                store.writer.cacheVerifiedArtefact(file) { canSend && !workspace.accessRemoved }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                // Offline or unsupported: the installation keeps launching from verified local bytes.
            }
        }
    }
}

fun siteHighWaterKey(boundary: String, file: String) = "private-sites:$boundary:high:$file"

suspend fun LocalStore.siteHighWater(boundary: String, file: String): SiteHighWater? =
    reader.state(siteHighWaterKey(boundary,file))?.let { runCatching { Json.decodeFromString<SiteHighWater>(it) }.getOrNull() }

// A removal must survive both process death and a racing discovery response.
suspend fun StoreWriter.saveSiteSelection(key: String, sites: List<InstalledSite>, file: String, hide: Boolean,
    highWater: SiteHighWater? = null) = write {
    val marker = "$key:hidden:$file"
    db.run("INSERT OR REPLACE INTO app_state(key,value) VALUES(?,?)",key,Json.encodeToString(sites))
    // The trusted revision mark commits with the installation it describes.
    highWater?.let { db.run("INSERT OR REPLACE INTO app_state(key,value) VALUES(?,?)","$key:high:$file",Json.encodeToString(it)) }
    if (hide) db.run("INSERT OR REPLACE INTO app_state(key,value) VALUES(?,?)",marker,"1")
    else db.run("DELETE FROM app_state WHERE key = ?",marker)
    emit(StoreTable.APP_STATE)
}

suspend fun WorkspaceRuntime.discoveredSites(): List<SiteLink> {
    val key = "private-sites:${boundary.id}"
    if (!siteLinksEnabled()) return emptyList()
    val rows = store.reader.state("$key:links") ?: return emptyList()
    val prefix = "$key:hidden:"
    val hidden = store.reader.read {
        query("SELECT key FROM app_state WHERE key GLOB ?", "$prefix*") { it.text(0)!!.removePrefix(prefix) }.toSet()
    }
    val installed = store.reader.state(key)?.let { Json.decodeFromString<List<InstalledSite>>(it) }.orEmpty()
    return Json.decodeFromString<List<SiteLink>>(rows).filter { link ->
        link.workspace == workspace.id && installed.none { it.file == link.file || it.manifest.alias == link.alias } &&
            link.file !in hidden && !store.reader.isChannelAccessRemoved(link.workspace,link.channel) &&
            store.reader.file(link.workspace,link.file)?.let { file ->
                !file.accessRemoved && !file.archived && file.channelId == link.channel &&
                    file.raw.string("record_state") != "deleted" && file.raw.string("deleted_at") == null
            } != false
    }.distinctBy { it.file }.distinctBy { it.alias }
}
