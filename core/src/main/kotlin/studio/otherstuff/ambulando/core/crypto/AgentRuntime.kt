package studio.otherstuff.ambulando.core.crypto

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.*
import java.time.Instant
import java.util.UUID

private fun workspaceId(id: String) = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)

@Serializable
data class AgentRuntime(
    val desired: String, val connection: String, val version: String, val build: String,
    val provider: String, val model: String, val cli: String, val internet: String,
    val expires: Long, val enrolled: Int, val automatic: Boolean, val routerAvailable: Boolean,
    val claudeAvailable: Boolean, val piAvailable: Boolean, val installed: List<String>,
    val trusted: List<String>, val activity: List<String>, val folders: Map<String, String>, val models: List<String> = emptyList(),
    val workspaces: List<String>? = null,
    val defaultDirectory: String? = null,
) {
    fun selectableModels(): List<String> = when (provider) {
        "managed_tinfoil", "byo_numes" -> models.filter { runCatching { AgentControl("model", it) }.isSuccess }
        else -> emptyList()
    }

    init {
        workspaces?.let { require(it.size <= 256 && it.distinct().size == it.size && it.all(::workspaceId)) }
        require(expires in 0..253402300799L && enrolled >= 0 && activity.size <= 100)
        val values = listOf(desired, connection, version, build, provider, model, cli, internet) +
            models + installed + trusted + activity + folders.keys + folders.values + listOfNotNull(defaultDirectory)
        require(values.all { it.length <= 2048 && !it.any(Char::isISOControl) && !sensitive.containsMatchIn(it) })
        require(models.size <= 64 && installed.size <= 64 && trusted.size <= 256 && folders.size <= 256)
        require(activity.all { it in setOf("queued", "running", "completed", "failed", "cancelled", "interrupted", "waiting", "unknown") })
        require(trusted.all { NostrKeys.publicKeyHex(it) != null })
    }
}

data class AgentControl(val action: String, val argument: String = "", val subject: String = "") {
    init {
        require(subject.toByteArray().size <= 4096 && subject == subject.trim())
        require(subject.isEmpty() || action == "folder" || action == "defaultDirectory")
        require(listOf(argument, subject).none(sensitive::containsMatchIn))
        require(when (action) {
            "enrolWorkspace", "revokeWorkspace" -> workspaceId(argument)
            "start", "stop", "ask" -> argument.isEmpty()
            "internet" -> argument in setOf("off", "24h", "7d", "always")
            "model", "cli" -> argument.matches(Regex("[A-Za-z0-9][A-Za-z0-9_./:@+-]{0,127}"))
            "removeAuthor", "addAuthor" -> NostrKeys.isValidNpub(argument)
            "folder", "defaultDirectory" -> (if (action == "folder") argument in setOf("read_only", "read_write", "remove") else argument.isEmpty()) && subject.startsWith("/") &&
                subject.length in 2..2048 && subject.split('/').drop(1).none { it in setOf("", ".", "..") } &&
                subject.none(Char::isISOControl)
            else -> false
        })
    }

    internal fun reflectedBy(runtime: AgentRuntime) = when (action) {
        "enrolWorkspace" -> runtime.workspaces?.contains(argument) == true
        "revokeWorkspace" -> runtime.workspaces?.contains(argument) == false
        "ask" -> !runtime.automatic
        "start" -> runtime.desired == "enabled"
        "stop" -> runtime.desired == "stopped"
        "internet" -> runtime.internet == argument
        "model" -> runtime.model == argument
        "cli" -> runtime.cli == argument
        "addAuthor" -> argument in runtime.trusted
        "removeAuthor" -> argument !in runtime.trusted
        "defaultDirectory" -> runtime.defaultDirectory == subject
        "folder" -> if (argument == "remove") subject !in runtime.folders else runtime.folders[subject] == argument
        else -> false
    }

    internal fun inScope(app: String, scopes: Set<Pair<String, String>>) =
        action !in setOf("enrolWorkspace", "revokeWorkspace") || (argument to app) in scopes

    internal fun allowed(runtime: AgentRuntime, target: ManagementTarget) = when (action) {
        "enrolWorkspace", "revokeWorkspace" -> argument != target.workspace &&
            runtime.workspaces?.contains(argument) == (action == "revokeWorkspace")
        "addAuthor", "removeAuthor" -> (argument in runtime.trusted) == (action == "removeAuthor") &&
            NostrKeys.publicKeyHex(argument) !in setOf(target.owner, target.agent)
        "defaultDirectory" -> runtime.defaultDirectory != null && runtime.folders[subject] == "read_write"
        "folder" -> subject in runtime.folders || (argument != "remove" &&
            subject.split('/').drop(1).none { it.startsWith(".") || it.equals("Library", true) } &&
            subject.startsWith("/Users/") && subject.split('/').size >= 4)
        "cli" -> !runtime.automatic && argument in runtime.installed
        "model" -> argument in runtime.selectableModels()
        else -> true
    }
}

internal data class RuntimeEvent(
    val base: String, val revision: Long, val request: String, val status: String, val signedAt: Long,
    val runtime: AgentRuntime?, val control: AgentControl?,
)

internal data class RuntimeRow(
    val target: ManagementTarget, val snapshot: RuntimeEvent, val command: RuntimeEvent?,
    val queued: Boolean, val collision: Boolean, val now: Long,
) {
    val runtime get() = checkNotNull(snapshot.runtime)
    val state get() = when {
        collision -> ProfileState.CONFLICT
        command == null -> ProfileState.UP_TO_DATE
        command.request == snapshot.request && snapshot.signedAt >= command.signedAt -> when (snapshot.status) {
            "applied" -> if (command.control?.reflectedBy(runtime) == true) ProfileState.UP_TO_DATE else ProfileState.CONFLICT
            "conflict" -> ProfileState.CONFLICT
            else -> ProfileState.FAILED
        }
        now - command.signedAt > 180 -> ProfileState.FAILED
        snapshot.base != command.base -> ProfileState.CONFLICT
        else -> ProfileState.PENDING
    }
    val base get() = listOf(target, snapshot.base, command?.revision, command?.request, state)
    val ownerBound get() = runtime.trusted.firstOrNull()?.let(NostrKeys::publicKeyHex) == target.owner
    val editable get() = ownerBound && !queued && state != ProfileState.PENDING && now - snapshot.signedAt <= 180
}

internal object RuntimeWire {
    private const val kind = 4279619
    private val tags = listOf(listOf("protocol", "org.ambulando.management.v1"))
    fun commandKey(agent: String) = "c_" + AgentSlots.profile(agent).drop(2)
    fun snapshotKey(target: ManagementTarget) = "r_" + AgentSlots.host(target.host, target.agent).drop(2)

    suspend fun seal(identity: IdentityService, row: RuntimeRow, control: AgentControl): AgentItem {
        val t = row.target
        require(row.editable && control.allowed(row.runtime, t))
        val revision = Math.addExact(row.command?.revision ?: 0L, 1L).toString()
        val fields = listOf("control") + t.fields + listOf(revision, row.snapshot.base, UUID.randomUUID().toString(),
            "pending", control.action, control.argument, control.subject, "", "")
        val event = identity.signUnlockedFor(t.owner, NostrEventTemplate(kind, tags,
            JsonArray(fields.map(::JsonPrimitive)).toString()))
        return AgentItem(commandKey(t.agent), revision, identity.nip44(t.owner, t.owner, event.toJson(), false), "")
    }

    suspend fun open(identity: IdentityService, t: ManagementTarget, item: AgentItem, snapshot: Boolean): RuntimeEvent {
        require(item.key == if (snapshot) snapshotKey(t) else commandKey(t.agent))
        require(item.ciphertext.length in 132..87472)
        val event = Json.decodeFromString<NostrEvent>(identity.nip44(t.owner, t.owner, item.ciphertext, true))
        return verify(event, t, item.revision, snapshot)
    }

    fun verify(event: NostrEvent, t: ManagementTarget, wireRevision: String, snapshot: Boolean): RuntimeEvent {
        require(event.content.toByteArray().size <= 48000)
        require(event.kind == kind && event.tags == tags && event.pubkey == (if (snapshot) t.agent else t.owner))
        require(event.createdAt in 0..Instant.now().epochSecond && SignatureVerifier.verify(event))
        val f = Json.parseToJsonElement(event.content).jsonArray.map {
            require(it.jsonPrimitive.isString)
            it.jsonPrimitive.content
        }
        require(f.size == 17 && f[0] == (if (snapshot) "runtime" else "control") && f.subList(1, 8) == t.fields)
        val revision = wireRevision.toLong()
        require(revision > 0 && revision.toString() == wireRevision && wireRevision == f[8])
        require(f[9].matches(Regex("[a-f0-9]{64}")) && f[16].isEmpty())
        require(if (f[11] == "online") f[10].isEmpty() else UUID.fromString(f[10]).toString() == f[10])
        if (snapshot) {
            require(f[11] in setOf("online", "applied", "conflict", "rejected") && f.subList(12, 15).all(String::isEmpty))
            require(f[15].toByteArray().size <= 16384)
            val runtime = Json.decodeFromString<AgentRuntime>(f[15])
            require(runtime.trusted.isEmpty() || runtime.trusted.firstOrNull()?.let(NostrKeys::publicKeyHex) == t.owner)
            return RuntimeEvent(f[9], revision, f[10], f[11], event.createdAt, runtime, null)
        }
        require(f[11] == "pending" && f[15].isEmpty())
        return RuntimeEvent(f[9], revision, f[10], f[11], event.createdAt, null, AgentControl(f[12], f[13], f[14]))
    }
}
