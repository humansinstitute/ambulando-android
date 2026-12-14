package studio.otherstuff.ambulando.core.surfaces

import kotlinx.serialization.json.JsonObject
import studio.otherstuff.ambulando.core.store.StoreReader
import studio.otherstuff.ambulando.core.transport.*

/** An agent submits an ordinary channel File. No script or external URL is ever evaluated. */
data class ScreeningEntry(val id: String, val channel: String, val channelName: String, val label: String, val revision: Long)
data class ScreeningVideo(val fileId: String, val submitted: String, val title: String, val note: String?)
data class ScreeningProject(val title: String, val description: String?, val videos: List<ScreeningVideo>) {
    companion object {
        const val MAX_BYTES = 256 * 1024
        fun parse(bytes: ByteArray, workspace: String, channel: String): ScreeningProject {
            require(bytes.size <= MAX_BYTES)
            val root = GenericJson.decode(bytes)
            require(root.string("schema") == "ambulando.screening.v1")
            require(lowerUUID(root.string("workspace_id")) == workspace && lowerUUID(root.string("channel_id")) == channel)
            fun JsonObject.label(key: String, limit: Int): String? {
                if (key !in this) return null
                val value = requireNotNull(string(key)).trim()
                require(value.codePointCount(0, value.length) <= limit)
                return value.ifBlank { null }
            }
            val rows = requireNotNull(root.objects("videos"))
            require(rows.size in 1..32)
            val films = rows.map {
                ScreeningVideo(requireNotNull(lowerUUID(it.string("file_id"))), requireNotNull(lowerUUID(it.string("version_id"))),
                    requireNotNull(it.label("title", 120)), it.label("note", 500))
            }
            return ScreeningProject(requireNotNull(root.label("title", 120)), root.label("description", 1000), films)
        }
    }
}

/** Filter before applying any UI limit. A busy channel can hold many unrelated images and source files. */
suspend fun StoreReader.screeningEntries(workspace: String): List<ScreeningEntry> = read {
    query(
        """SELECT f.id, f.channel_id, c.name, f.display_name, f.row_version FROM files f
           JOIN channels c ON c.workspace_id=f.workspace_id AND c.id=f.channel_id
           WHERE f.workspace_id=? AND f.archived=0 AND f.access_removed=0 AND c.access_removed=0
             AND NOT EXISTS (SELECT 1 FROM scopes s WHERE s.workspace_id=c.workspace_id AND s.id=c.scope_id AND s.access_removed=1)
             AND lower(f.content_type)='application/json' AND f.display_name LIKE '%.screening.json'
           ORDER BY f.updated_at DESC,f.id""", workspace,
    ) { ScreeningEntry(it.text(0)!!, it.text(1)!!, it.text(2).orEmpty(), it.text(3)!!.dropLast(".screening.json".length), it.long(4)) }
}

/** Each call uses an authenticated, boundary-fenced client. Submissions convey no media access. */
class ScreeningReader(private val api: TowerAPI, private val workspace: String, private val app: String, private val entry: ScreeningEntry) {
    private suspend fun verified(id: String): FileRecord = api.artefactFile(workspace, app, id).also {
        require(it.channelId == entry.channel && !it.archived && !it.accessRemoved && it.raw.string("record_state") != "deleted")
    }

    private suspend fun projectFile(): FileRecord = verified(entry.id).also {
        require(it.displayName.endsWith(".screening.json", true) && it.contentType.equals("application/json", true))
        require(it.rowVersion == entry.revision)
    }

    suspend fun project(): ScreeningProject {
        val file = projectFile()
        val head = api.genericNappletHead(workspace, app, file.id).versions.single()
        require(head.storageObjectId == file.storageObjectId && (head.sizeBytes ?: 0L) in 1L..ScreeningProject.MAX_BYTES.toLong())
        require(head.sha256 != null)
        return ScreeningProject.parse(api.fileVersionBytes(workspace, app, entry.id, head), workspace, entry.channel)
    }

    suspend fun versions(video: ScreeningVideo): List<FileVersionRecord> {
        projectFile()
        val file = verified(video.fileId)
        require(file.contentType?.startsWith("video/") == true)
        val history = api.fileVersions(workspace, app, video.fileId)
        return history.versions.filter { it.contentType?.startsWith("video/") == true }.sortedByDescending { it.versionNumber }
            .also { cuts -> require(cuts.any { it.id == video.submitted }) }
    }

    suspend fun play(video: ScreeningVideo, version: String): ByteArray {
        val cut = versions(video).single { it.id == version }
        require((cut.sizeBytes ?: 0L) in 1L..MAX_DOWNLOAD_BYTES.toLong() && cut.sha256 != null)
        return api.fileVersionBytes(workspace, app, video.fileId, cut).also { require(it.size.toLong() == cut.sizeBytes) }
    }
}
