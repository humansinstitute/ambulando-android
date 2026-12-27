package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.JsonObject
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import studio.otherstuff.ambulando.core.transport.string

/** The reviewed schema updates this build can apply to a typed workspace's NStack App Data. */
enum class NStackSchemaKind(val title: String) { INBOX("Personal Inbox tables"), CHIEF_OF_STAFF("Chief of Staff topic index tables"), ROUTINES("Routines channel tables"), STEP_DATA("Optional Routine step data"), APPROVALS("Agent proposal review"), AGENTS("Agent settings tables"), QUICK_DATA("Quick Data") }

enum class NStackSchemaStatus {
    /** The workspace's installed manifest is exactly this one (version and checksum read from NStack). */
    APPLIED_CURRENT,
    /** An earlier link of the chain. NStack installs only `version + 1`, so a later installed version implies this one was approved. */
    APPLIED_EARLIER,
    /** Reviewed in this build, built over exactly the installed manifest: the owner or a manager may approve it. */
    PENDING,
    /** Reviewed in this build but over a manifest that is not installed yet; an earlier update must be approved first. */
    WAITING_FOR_EARLIER,
}

/** One link of the bundled schema chain. [kind] is null for the base the first reviewed update extends. */
data class NStackSchemaEntry(val version: Long, val sha256: String, val kind: NStackSchemaKind?, val status: NStackSchemaStatus, val addedTables: List<String> = emptyList(), val addedColumns: List<String> = emptyList())

/**
 * What the owner reads before approving, from the bundled profile only (never a server-supplied manifest). [adds] and [keeps] are
 * tables, [permits] is the exact permission set per principal.
 */
data class NStackSchemaReview(
    val kind: NStackSchemaKind, val version: Long, val sha256: String, val baseVersion: Long, val baseSha256: String,
    val adds: List<String>, val keeps: List<String>, val ownerPermissions: Set<String>, val chiefOfStaffPermissions: Set<String>,
    /** `table.column` entries added to tables that already exist (a column-only update adds no tables). */
    val addedColumns: List<String> = emptyList(),
    val channelPermissions: String? = null,
)

sealed interface NStackSchemaState {
    /** The installed manifest is on this build's chain. [pending] is the one update that can be approved now, if any. */
    data class Known(val installedVersion: Long, val installedSha256: String, val entries: List<NStackSchemaEntry>, val pending: NStackSchemaReview?) : NStackSchemaState
    /** An installed manifest this build has no reviewed relation to; never guessed, never downgraded. */
    data class Unsupported(val installedVersion: Long, val installedSha256: String, val outdated: Boolean) : NStackSchemaState {
        val code: String get() = if (outdated) "app_outdated" else "unsupported_base"
    }
    data object NotInstalled : NStackSchemaState
    /** Not a member, not enabled or refused: nothing is concluded. [code] is shown with Retry. */
    data class Unavailable(val code: String) : NStackSchemaState
}

class NStackSchemaException(val code: String) : Exception(code, null, false, false)

/** Decides whether the load pop-up may appear again for a pending schema, so it never nags and is never required to continue. */
object NStackSchemaPrompt {
    const val REMIND_LATER_MS = 24L * 60 * 60 * 1000
    const val REVIEWED_MS = 7L * 24 * 60 * 60 * 1000

    /** [record] is [snooze]'s output for this workspace. A different pending checksum always prompts. */
    fun shouldPrompt(record: String?, pendingSha256: String, nowMs: Long): Boolean {
        val parts = record?.split('|') ?: return true
        val until = parts.getOrNull(1)?.toLongOrNull()
        return !(parts.getOrNull(0) == pendingSha256 && until != null && nowMs < until)
    }

    fun snooze(pendingSha256: String, nowMs: Long, forMs: Long) = "$pendingSha256|${nowMs + forMs}"
}

/**
 * Reads where a typed workspace's NStack schema stands (read-only `capabilities`) and relates it to the bundled chain
 * (Deck base → Inbox → Chief of Staff). NStack has no manifest history read, so applied earlier versions are implied by the chain.
 */
class NStackSchemaReader(
    private val client: TowerClient, workspaceId: String, appNpub: String, private val inbox: TypedInboxPackage, private val cos: TypedChiefOfStaffPackage,
    private val routines: RoutinesSchema? = RoutinesSchema.bundled,
    private val agents: studio.otherstuff.ambulando.core.agentconfig.AgentConfigProfile? = studio.otherstuff.ambulando.core.agentconfig.AgentConfigProfile.bundled,
) {
    private val base = "/api/v5/workspaces/${workspaceId.lowercase()}/apps/$appNpub"

    /** [offered]: false for an update this app recognises once applied but never stages (Agents v7 is activated by its owner on the Mac). */
    private class Link(val version: Long, val sha: String, val baseVersion: Long, val baseSha: String, val kind: NStackSchemaKind, val tables: List<String>, val columns: List<String>, val review: NStackSchemaReview, val offered: Boolean = true)

    private fun links(): List<Link> =
        inbox.profiles.map { p ->
            val s = inbox.summary(p)
            Link(p.version, p.sha256, p.base.version, p.base.sha256 ?: "", NStackSchemaKind.INBOX, s.addedTables, emptyList(),
                NStackSchemaReview(NStackSchemaKind.INBOX, p.version, p.sha256, p.base.version, p.base.sha256 ?: "", s.addedTables, s.preservedTables, s.ownerPermissions, s.chiefOfStaffPermissions))
        } + cos.profiles.map { p ->
            val s = cos.summary(p)
            Link(p.version, p.sha256, p.base.version, p.base.sha256 ?: "", NStackSchemaKind.CHIEF_OF_STAFF, s.addedTables, s.addedColumns,
                NStackSchemaReview(NStackSchemaKind.CHIEF_OF_STAFF, p.version, p.sha256, p.base.version, p.base.sha256 ?: "", s.addedTables, s.preservedTables, s.ownerPermissions, s.chiefOfStaffPermissions, s.addedColumns))
        } + listOfNotNull(routines?.review?.let {
            Link(it.version, it.sha256, it.baseVersion, it.baseSha256, it.kind, it.adds, it.addedColumns, it)
        }) + listOfNotNull(agents?.let { a ->
            val adds = studio.otherstuff.ambulando.core.agentconfig.AgentConfigProfile.TABLES
            Link(a.version, a.sha256, RoutinesSchema.VERSION, RoutinesSchema.SHA256, NStackSchemaKind.AGENTS, adds, emptyList(),
                NStackSchemaReview(NStackSchemaKind.AGENTS, a.version, a.sha256, RoutinesSchema.VERSION, RoutinesSchema.SHA256, adds, emptyList(), emptySet(), emptySet()),
                offered = false)
        })

    suspend fun read(): NStackSchemaState {
        val r = client.exchange("GET", "$base/capabilities", null, null)
        val o: JsonObject? = parseJsonObjectOrNull(r.body)
        if (r.status == 404 && o?.string("code") == "not_installed") return NStackSchemaState.NotInstalled
        if (r.status !in 200..299 || o == null || o.string("contract") != "app-data-v5") return NStackSchemaState.Unavailable(o?.string("code") ?: "http_${r.status}")
        val version = o.string("storage_manifest_version")?.toLongOrNull()
        val sha = o.string("storage_manifest_sha256")
        if (version == null || sha == null) return NStackSchemaState.Unavailable("malformed_capabilities")
        return relate(version, sha)
    }

    fun relate(version: Long, sha: String): NStackSchemaState {
        // A link this app never stages appears only once it (or a later one) is applied.
        val chain = links().filter { it.offered || it.version <= version }.toMutableList()
        val step = RoutinesSchema.stepData?.review
        if (step != null && version >= step.baseVersion && agents?.sha256 == step.baseSha256 && agents.version == step.baseVersion) {
            chain += Link(step.version, step.sha256, step.baseVersion, step.baseSha256, step.kind, step.adds, emptyList(), step)
        }
        if (version >= 8 && chain.any { it.kind == NStackSchemaKind.STEP_DATA }) {
            RoutinesSchema.approvals?.review?.let {
                chain += Link(it.version, it.sha256, it.baseVersion, it.baseSha256, it.kind, it.adds, emptyList(), it)
            }
        }
        if (version >= 10) RoutinesSchema.quickData?.review?.let {
            chain += Link(it.version, it.sha256, it.baseVersion, it.baseSha256, it.kind, it.adds, emptyList(), it)
        }
        if (version >= 11) RoutinesSchema.quickHistory?.review?.let {
            chain += Link(it.version, it.sha256, it.baseVersion, it.baseSha256, it.kind, it.adds, emptyList(), it)
        }
        chain.sortBy { it.version }
        val onChain = chain.any { (it.version == version && it.sha == sha) || (it.baseVersion == version && it.baseSha == sha) }
        if (!onChain) return NStackSchemaState.Unsupported(version, sha, outdated = version >= (chain.maxOfOrNull { it.version } ?: 0))
        val entries = mutableListOf<NStackSchemaEntry>()
        // The base the first link extends is the installed Deck manifest; it is not one of this build's updates.
        chain.firstOrNull { l -> chain.none { it.version == l.baseVersion && it.sha == l.baseSha } }?.let {
            entries += NStackSchemaEntry(it.baseVersion, it.baseSha, null, if (it.baseVersion == version && it.baseSha == sha) NStackSchemaStatus.APPLIED_CURRENT else NStackSchemaStatus.APPLIED_EARLIER)
        }
        if (version >= 10 && chain.any { it.kind == NStackSchemaKind.QUICK_DATA }) {
            entries += NStackSchemaEntry(10, RoutinesSchema.LOCAL_SHA, null,
                if (version == 10L) NStackSchemaStatus.APPLIED_CURRENT else NStackSchemaStatus.APPLIED_EARLIER)
        }
        var pending: NStackSchemaReview? = null
        for (l in chain) {
            val status = when {
                l.version == version && l.sha == sha -> NStackSchemaStatus.APPLIED_CURRENT
                l.version < version -> NStackSchemaStatus.APPLIED_EARLIER
                l.baseVersion == version && l.baseSha == sha -> NStackSchemaStatus.PENDING.also { pending = l.review }
                else -> NStackSchemaStatus.WAITING_FOR_EARLIER
            }
            entries += NStackSchemaEntry(l.version, l.sha, l.kind, status, l.tables, l.columns)
        }
        return NStackSchemaState.Known(version, sha, entries.sortedBy { it.version }, pending)
    }
}

/**
 * The one explicit approval of a pending schema from the NStack Schema screen: re-read the installation and require the pending
 * update to still sit exactly over it, then run the kind's staged approval (stage over the exact base, compare the returned
 * checksum with the bundled one, approve that version, read the installation back). Tower still enforces `workspace.manage`.
 */
class NStackSchemaApproval(
    private val origin: TowerOrigin, private val transport: HttpTransport, private val signer: EventSigner?,
    private val workspaceId: String, private val appNpub: String, private val inbox: TypedInboxPackage, private val cos: TypedChiefOfStaffPackage,
    private val routines: RoutinesSchema? = RoutinesSchema.bundled,
    private val stillCurrent: suspend () -> Boolean = { true },
) {
    suspend fun approve(review: NStackSchemaReview): NStackSchemaState {
        val reader = NStackSchemaReader(TowerClient(origin, transport, signer), workspaceId, appNpub, inbox, cos, routines)
        if (review.kind == NStackSchemaKind.QUICK_DATA || review.kind == NStackSchemaKind.APPROVALS || review.kind == NStackSchemaKind.ROUTINES || review.kind == NStackSchemaKind.STEP_DATA) {
            val selected = if (review.kind == NStackSchemaKind.QUICK_DATA && review.version == 12L) RoutinesSchema.quickHistory
            else if (review.kind == NStackSchemaKind.QUICK_DATA) RoutinesSchema.quickData else if (review.kind == NStackSchemaKind.APPROVALS) RoutinesSchema.approvals else if (review.kind == NStackSchemaKind.STEP_DATA) RoutinesSchema.stepData else routines
            if (selected == null || selected.review != review || signer == null) throw NStackSchemaException("base_mismatch")
            val base = "/api/v5/workspaces/${workspaceId.lowercase()}/apps/$appNpub"
            val guarded = object : HttpTransport {
                override suspend fun send(request: HttpRequest): HttpResponse {
                    // Signing may suspend while the user switches or locks the workspace.
                    if (!stillCurrent()) throw NStackSchemaException("base_mismatch")
                    val response = transport.send(request)
                    if (!stillCurrent()) throw NStackSchemaException("base_mismatch")
                    return response
                }
            }
            selected.confirm(TowerClient(origin, guarded, signer, typedManifestBase = base), workspaceId, appNpub, stillCurrent)
            return reader.relate(review.version, review.sha256)
        }
        val now = reader.read()
        val current = (now as? NStackSchemaState.Known)?.pending
        if (current != review || !stillCurrent()) throw NStackSchemaException("base_mismatch")
        try {
            when (review.kind) {
                NStackSchemaKind.APPROVALS, NStackSchemaKind.ROUTINES, NStackSchemaKind.STEP_DATA -> throw NStackSchemaException("base_mismatch")
                // Never staged from Android: the owner activates Agents storage 7 on the Mac once every machine reports models.
                NStackSchemaKind.QUICK_DATA, NStackSchemaKind.AGENTS -> throw NStackSchemaException("base_mismatch")
                NStackSchemaKind.INBOX -> {
                    val profile = inbox.profiles.single { it.version == review.version && it.sha256 == review.sha256 }
                    TypedInboxApproval(origin, transport, signer, workspaceId, appNpub, inbox).let { it.approve(it.stage(profile)) }
                }
                NStackSchemaKind.CHIEF_OF_STAFF -> {
                    val profile = cos.profiles.single { it.version == review.version && it.sha256 == review.sha256 }
                    TypedChiefOfStaffApproval(origin, transport, signer, workspaceId, appNpub, cos).let { it.approve(it.stage(profile)) }
                }
            }
        } catch (e: TypedInboxApprovalException) { throw NStackSchemaException(e.code) }
        catch (e: TypedChiefOfStaffApprovalException) { throw NStackSchemaException(e.code) }
        val after = reader.read()
        if ((after as? NStackSchemaState.Known)?.let { it.installedVersion == review.version && it.installedSha256 == review.sha256 } != true) throw NStackSchemaException("approved_readback_mismatch")
        return after
    }
}
