package studio.otherstuff.ambulando.core.goals

import kotlinx.serialization.json.*
import kotlinx.coroutines.CancellationException
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.surfaces.*
import studio.otherstuff.ambulando.core.sync.FileCache

/** Content in the existing workspace partition, never a grant for server requests or writes. */
class GoalsLocalContent(private val store: LocalStore, private val workspace: String, private val viewer: String, private val binding: String = "", private val fileCache: FileCache? = null, private val allAccessible: Boolean = false) {
    private val key = if (allAccessible) "goals.workspace.content.v1:$viewer:$workspace:$binding" else "goals.content.v1:$viewer:$workspace:$binding"
    var lastLoadIssue: String? = null; private set
    suspend fun load(): GoalsController.State? = runCatching {
        val raw = store.reader.state(key) ?: return if (allAccessible) {
            val personal = GoalsLocalContent(store,workspace,viewer,binding,fileCache).load()
            val canonical = canonical()
            if (personal == null) canonical else personal.copy(goals=(personal.goals+canonical?.goals.orEmpty()).distinctBy { it.id }.sortedWith(GoalFocus.comparator))
        } else canonical()
        val o = Json.parseToJsonElement(raw).jsonObject
        require(o.string("viewer") == viewer && o.string("workspace") == workspace) { "snapshot identity" }
        val storedChannel = o.obj("channel")?.let(ChannelRecord::parse)
        require(storedChannel == null || storedChannel.workspaceId == workspace) { "channel boundary" }
        val channel = storedChannel?.takeUnless { allAccessible && channelHidden(it.id) }
        if (channel != null) {
            require(channel.workspaceId == workspace && !channel.accessRemoved) { "channel boundary" }
            require(!store.reader.isChannelAccessRemoved(workspace, channel.id)) { "channel access removed" }
            val known = store.reader.channel(workspace, channel.id)
            require(known == null || !known.accessRemoved && known.raw.string("record_state") != "deleted" && known.raw.string("archived_at") == null) { "channel tombstone" }
            val ownerOnly = o.bool("ownerOnly") == true
            require(if (ownerOnly) channel.kind == "dm" && channel.raw["participant_npubs"] == JsonArray(listOf(JsonPrimitive(viewer))) else GoalsSpace.isOwnedBy(channel, viewer)) { "location mode" }
        } else require(allAccessible) { "missing personal location" }
        val ownerOnly = o.bool("ownerOnly") == true
        val goals = o.getValue("goals").jsonArray.mapNotNull { entry ->
            val item = entry.jsonObject
            val file = FileRecord.parse(item.getValue("file").jsonObject)
            require(file.workspaceId == workspace && (allAccessible || file.channelId == channel?.id) && GoalFiles.isGoal(file) && !file.accessRemoved)
            if (hidden(file) || obsolete(file)) null
            else GoalDocument(file, item.getValue("version").jsonPrimitive.content, Goal.parse(item.getValue("goal").toString().toByteArray()))
        }
        GoalsController.State(loaded = true, goals = goals.sortedWith(GoalFocus.comparator), space = channel?.let { GoalsSpaceState.Ready(it, o.getValue("agents").jsonArray.map { entry ->
            val a=entry.jsonObject
            GoalsAgent(MemberRecord(workspace, a.getValue("id").jsonPrimitive.content, a.getValue("npub").jsonPrimitive.content, "agent", a.string("name")), a.string("access"))
        }, ownerOnly) })
    }.onFailure { if(it is CancellationException) throw it; lastLoadIssue=it.message ?: it.javaClass.simpleName }.getOrNull()

    /** Pre-snapshot installs already have canonical rows and verified downloaded bytes. Read them in this partition;
     * do not promote channel metadata into a verified write location or persist an incomplete list as a snapshot. */
    private suspend fun canonical(): GoalsController.State? {
        val cache = fileCache ?: return null
        val channels = store.reader.channels(workspace).filter { channel ->
            !channel.accessRemoved && channel.raw.string("record_state") != "deleted" && channel.raw.string("archived_at") == null &&
                (allAccessible || GoalsSpace.isOwnedBy(channel, viewer) || channel.kind == "dm" && channel.raw["participant_npubs"] == JsonArray(listOf(JsonPrimitive(viewer))))
        }
        val goals = mutableListOf<GoalDocument>()
        for (channel in channels) {
            if (store.reader.isChannelAccessRemoved(workspace, channel.id)) continue
            for (file in store.reader.files(workspace, channel.id)) {
                if (!GoalFiles.isGoal(file) || file.accessRemoved || file.sha256 == null || (file.sizeBytes ?: 0) > Goal.MAX_BYTES) continue
                val version = lowerUUID(file.raw.string("current_version_id") ?: file.raw.obj("current_version")?.string("id")) ?: continue
                val document = runCatching {
                    val bytes = cache.cached(file)?.takeIf { it.length() <= Goal.MAX_BYTES }?.readBytes() ?: return@runCatching null
                    require(studio.otherstuff.ambulando.core.nostr.Sha256Hex.of(bytes) == file.sha256)
                    GoalDocument(file, version, Goal.parse(bytes))
                }.getOrNull() ?: continue
                // Access can be withdrawn while disk bytes are being read.
                val current = store.reader.file(workspace, file.id)
                if (store.reader.state(deletionKey(file.id)) == null && !store.reader.isChannelAccessRemoved(workspace, channel.id) && current?.accessRemoved == false && current.storageObjectId == file.storageObjectId && current.sha256 == file.sha256 && current.raw.string("current_version_id") == file.raw.string("current_version_id") && current.raw.obj("current_version")?.string("id") == file.raw.obj("current_version")?.string("id") && GoalFiles.isGoal(current)) goals += document
            }
        }
        return goals.takeIf { it.isNotEmpty() }?.let { GoalsController.State(loaded = true, goals = it.sortedWith(GoalFocus.comparator)) }
    }
    suspend fun save(state: GoalsController.State) {
        val space = state.space as? GoalsSpaceState.Ready
        if (space == null && !allAccessible) { store.writer.setState(key, null); return }
        if (space != null) {
            require(!store.reader.isChannelAccessRemoved(workspace,space.channel.id))
            if(store.reader.channel(workspace,space.channel.id)==null) store.writer.upsertChannels(workspace,space.channel.scopeId,listOf(space.channel),complete=false)
        }
        state.goals.filter { it.file.raw.string("goals_authority") != "relational" }.forEach { store.writer.cacheVerifiedArtefact(it.file) { true } }
        store.writer.setState(key, buildJsonObject {
            put("viewer", viewer); put("workspace", workspace); put("channel", space?.channel?.raw ?: JsonNull); put("ownerOnly", space?.ownerOnly ?: false)
            put("agents", JsonArray(space?.agents.orEmpty().map { agent -> buildJsonObject {
                put("id", agent.member.actorId); put("npub", agent.member.npub); put("name", agent.member.displayName); put("access", agent.access)
            } }))
            put("goals", JsonArray(state.goals.map { doc -> buildJsonObject {
                put("file", doc.file.raw); put("version", doc.versionId); put("goal", Json.parseToJsonElement(doc.goal.encode()))
            } }))
        }.toString())
    }
    /** Fresh signed metadata can invalidate old bytes before its replacement download finishes.
     * Prune only the snapshot we actually read; a concurrent local edit wins the comparison. */
    suspend fun discardObsolete(files: List<FileRecord>, expected: String?): Pair<Boolean,String?> {
        val heads=files.associateBy { it.id }
        if (expected == null) {
            if (allAccessible) {
                val personal=GoalsLocalContent(store,workspace,viewer,binding,fileCache)
                if (!personal.discardObsolete(files,personal.token()).first) return false to null
            }
            // A pre-snapshot install may only have canonical metadata/downloaded bytes. Advance that
            // verified metadata, never retained legacy File history for relational records.
            for (file in files.filter { it.raw.string("goals_authority")!="relational" }) {
                if (!hidden(file)) store.writer.cacheVerifiedArtefact(file) { true }
            }
            return true to null
        }
        val snapshot=runCatching { Json.parseToJsonElement(expected).jsonObject }.getOrNull() ?: return true to expected
        val items=snapshot["goals"] as? JsonArray ?: return true to expected
        val retained=JsonArray(items.filter { item ->
            val entry=item.jsonObject
            val old=GoalDocument(FileRecord.parse(entry.getValue("file").jsonObject),entry.getValue("version").jsonPrimitive.content,Goal.parse(entry.getValue("goal").toString().toByteArray()))
            heads[old.id]?.let { old.matchesHead(it) }==true
        })
        val next=JsonObject(snapshot.toMutableMap().apply { put("goals",retained) }).toString()
        val saved=store.writer.write {
            if (db.textValue("SELECT value FROM app_state WHERE key = ?",key)!=expected) false
            else {
                if(next!=expected) {
                    db.run("UPDATE app_state SET value = ? WHERE key = ?",next,key)
                    emit(StoreTable.APP_STATE)
                }
                true
            }
        }
        return saved to next
    }
    suspend fun token(): String? = store.reader.state(key)
    // Shared by Home and Workspace Goals. A retained legacy File must never revive a deleted SQL goal.
    private fun deletionKey(id: String) = "goals.deleted.v1:$viewer:$workspace:$binding:$id"
    suspend fun wasDeleted(id: String) = store.reader.state(deletionKey(id)) != null
    suspend fun markDeleted(id: String) {
        val key = deletionKey(id)
        if (store.reader.state(key) == null) store.writer.setState(key, "1")
    }

    suspend fun remove(file: String) = store.writer.markAccessRemoved(workspace,AccessTarget.File(file))
    suspend fun visible(state: GoalsController.State): GoalsController.State {
        val space=state.space as? GoalsSpaceState.Ready
        val locationRemoved=space != null && channelHidden(space.channel.id)
        if (locationRemoved && !allAccessible) return GoalsController.State()
        return state.copy(space=if(locationRemoved)null else state.space,
            goals=state.goals.filterNot { hidden(it.file) || obsolete(it.file) })
    }
    private suspend fun obsolete(file: FileRecord): Boolean {
        val known=store.reader.file(workspace,file.id) ?: return false
        // Relational revisions live in the app's snapshot, independently of retained File history.
        if (known.raw.string("goals_authority")=="relational" || file.raw.string("goals_authority")=="relational") return false
        // A remote verified read can be ahead of the local sync row; only a newer known head invalidates it.
        if (known.rowVersion < file.rowVersion) return false
        return known.storageObjectId != file.storageObjectId || known.raw.string("current_version_id") != file.raw.string("current_version_id") ||
            known.raw.obj("current_version")?.string("id") != file.raw.obj("current_version")?.string("id")
    }
    private suspend fun channelHidden(channelId:String):Boolean {
        val channel=store.reader.channel(workspace,channelId)
        return store.reader.isChannelAccessRemoved(workspace,channelId) || channel?.accessRemoved==true ||
            channel?.raw?.string("record_state")=="deleted" || channel?.raw?.string("archived_at")!=null
    }
    private suspend fun hidden(file: FileRecord): Boolean {
        if (wasDeleted(file.id)) return true
        val known = store.reader.file(workspace,file.id)
        val channel = store.reader.channel(workspace,file.channelId)
        return store.reader.isChannelAccessRemoved(workspace,file.channelId) || channel?.accessRemoved == true ||
            channel?.raw?.string("record_state") == "deleted" || channel?.raw?.string("archived_at") != null ||
            known?.accessRemoved == true || known?.archived == true || known?.raw?.string("record_state") == "deleted"
    }
    suspend fun clear() = store.writer.setState(key, null)
}

/** A signed list cannot supersede a newer locally verified revision; otherwise its content head must match. */
internal fun GoalDocument.matchesHead(current: FileRecord): Boolean {
    if (id!=current.id || file.channelId!=current.channelId || file.workspaceId!=current.workspaceId) return false
    if (current.raw.string("goals_authority")=="relational") return file.raw.string("goals_authority")=="relational" && versionId=="sql:${file.rowVersion}" && file.rowVersion>=current.rowVersion
    if (file.raw.string("goals_authority")=="relational") return false
    if (file.rowVersion>current.rowVersion) return true
    val version=current.raw.string("current_version_id") ?: current.raw.obj("current_version")?.string("id")
    return (version==null || versionId==version) && file.storageObjectId==current.storageObjectId && file.sha256==current.sha256
}
