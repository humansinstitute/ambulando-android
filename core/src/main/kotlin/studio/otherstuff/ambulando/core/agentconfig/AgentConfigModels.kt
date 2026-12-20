package studio.otherstuff.ambulando.core.agentconfig

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.transport.isUUID

/**
 * Ambulando agent configuration (App Data storage 7: `agent_grants`, `agent_machines`, `agent_editions`,
 * `agent_status`), private to the workspace owner and the people they explicitly grant. Portable settings only:
 * purpose, personality, `AGENTS.md`, memory, files, keys, credentials, skills and harness versions are never part of
 * these records. The wire has no nulls: an empty string or zero means "none" (for `model_id`, the harness CLI default).
 */
class AgentConfigException(val code: String) : Exception(code, null, false, false)

private fun fail(code: String): Nothing = throw AgentConfigException(code)

/**
 * Harness-qualified model identifiers a machine reports with its own key: `<harness>/<model id>` for an explicit model,
 * or `<harness>` alone when that harness CLI only supports its own default.
 */
object AgentModelIds {
    private val PATTERN = Regex("^[A-Za-z0-9][A-Za-z0-9._:/@+-]{0,127}$")
    const val MAX = 256

    fun valid(id: String) = PATTERN.matches(id)

    /** A machine's reported list, or null when absent, malformed or never reported. A malformed list is not trusted at all. */
    fun parse(value: JsonElement?): List<String>? {
        val array = value as? JsonArray ?: return null
        if (array.size > MAX) return null
        val ids = array.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: return null }
        if (ids.any { !valid(it) } || ids.toSet().size != ids.size) return null
        return ids
    }
}

enum class AgentHarness(val wire: String, val label: String) {
    PI("pi", "Pi"),
    CLAUDE_CODE("claude_code", "Claude Code"),
    CODEX("codex", "Codex"),
    OPENCODE("opencode", "OpenCode"),
    ANTIGRAVITY("antigravity", "Antigravity");

    companion object { fun from(wire: String?) = entries.firstOrNull { it.wire == wire } }
}

/** Ordered least to most permissive, as the machine compares them (`off < 24h < 7d < always`). */
enum class AgentInternet(val wire: String, val label: String) {
    OFF("off", "Off"),
    DAY("24h", "For 24 hours"),
    WEEK("7d", "For 7 days"),
    ALWAYS("always", "Always");

    companion object { fun from(wire: String?) = entries.firstOrNull { it.wire == wire } }
}

enum class AgentFolderMode(val wire: String, val label: String) {
    READ_ONLY("read_only", "Read only"),
    READ_WRITE("read_write", "Read and write");

    companion object { fun from(wire: String?) = entries.firstOrNull { it.wire == wire } }
}

/** An absolute folder on the machine, normalised as the Mac host stores it (no `.`/`..`, single slashes). */
data class AgentFolder(val path: String, val mode: AgentFolderMode) {
    companion object {
        fun of(path: String, mode: AgentFolderMode): AgentFolder {
            val parts = path.split('/').filter { it.isNotEmpty() }
            if (!path.startsWith("/") || path.toByteArray().size > 1024 || path.contains('\u0000') || parts.any { it == "." || it == ".." }) fail("invalid_folder")
            return AgentFolder("/" + parts.joinToString("/"), mode)
        }
    }
}

enum class AgentEditionKind(val wire: String) {
    CREATE("create"),
    /** An agent the machine already hosts, described by the owner session there. Android never writes it. */
    ADOPT("adopt"),
    EDIT("edit"),
    /** A passive snapshot of an agent based in another workspace; never applied. */
    BACKUP("backup"),
    /** The owner makes this workspace the agent's home; becomes the new root. */
    PROMOTE("promote");

    val isRoot get() = this == CREATE || this == ADOPT || this == PROMOTE

    companion object { fun from(wire: String?) = entries.firstOrNull { it.wire == wire } }
}

/** The portable, remotely editable settings of one agent. */
data class AgentSettings(
    val name: String,
    val harness: AgentHarness,
    /** Empty: the harness CLI default, usable only where the machine reports that harness as default-only. */
    val modelId: String,
    val instructors: List<String>,
    val internet: AgentInternet,
    val folders: List<AgentFolder>,
    val templateVersion: String,
) {
    /** Client-side checks mirroring the closed payload schema and the Mac host; the server and machine check again. */
    fun validate() {
        if (name.trim() != name || name.codePointCount(0, name.length) !in 1..80 || name.any { it.isISOControl() }) fail("invalid_name")
        if (modelId.isNotEmpty() && !AgentModelIds.valid(modelId)) fail("invalid_model_id")
        if (instructors.size > 50 || instructors.toSet().size != instructors.size ||
            instructors.any { it != it.lowercase() || NostrKeys.publicKeyHex(it) == null }) fail("invalid_instructors")
        if (folders.size > 50 || folders.map { it.path }.toSet().size != folders.size ||
            folders.any { runCatching { AgentFolder.of(it.path, it.mode) }.getOrNull() != it }) fail("invalid_folders")
        if (templateVersion.isEmpty() || templateVersion.length > 32) fail("invalid_template")
    }

    /**
     * The contract's `expandsAccess` relative to [applied], with reasons: a more permissive internet mode, a folder path
     * not already granted (or `read_only` → `read_write`), or a new instructor. Only an owner-authored edition may widen.
     */
    fun widens(applied: AgentSettings?): List<String> {
        val reasons = mutableListOf<String>()
        if (internet.ordinal > (applied?.internet ?: AgentInternet.OFF).ordinal) reasons += "internet"
        val base = applied?.folders.orEmpty().associate { it.path to it.mode }
        if (folders.any { f -> base[f.path].let { it == null || it == AgentFolderMode.READ_ONLY && f.mode == AgentFolderMode.READ_WRITE } }) reasons += "folders"
        if (instructors.any { it !in applied?.instructors.orEmpty() }) reasons += "instructors"
        return reasons
    }
}

/** One immutable `agent_editions` row: columns `id`, `owner_id`, `agent_id`, `payload`. */
data class AgentEdition(
    val id: String,
    val ownerId: String,
    val agentId: String,
    val revisionNo: Int,
    val kind: AgentEditionKind,
    val baseEditionId: String?,
    val homeWorkspaceId: String,
    val machineBindingId: String,
    val settings: AgentSettings,
    val createdByActorId: String?,
    val createdAt: String?,
) {
    fun payload(): JsonObject = JsonObject(linkedMapOf(
        "schema" to JsonPrimitive(SCHEMA),
        "agent_id" to JsonPrimitive(agentId),
        "revision_no" to JsonPrimitive(revisionNo),
        "kind" to JsonPrimitive(kind.wire),
        "base_edition_id" to JsonPrimitive(baseEditionId ?: ""),
        "home_workspace_id" to JsonPrimitive(homeWorkspaceId),
        "machine_binding_id" to JsonPrimitive(machineBindingId),
        "name" to JsonPrimitive(settings.name),
        "harness" to JsonPrimitive(settings.harness.wire),
        "model_id" to JsonPrimitive(settings.modelId),
        "instructors" to JsonArray(settings.instructors.map { JsonPrimitive(it) }),
        "internet" to JsonPrimitive(settings.internet.wire),
        "folders" to JsonArray(settings.folders.map { JsonObject(linkedMapOf("path" to JsonPrimitive(it.path), "mode" to JsonPrimitive(it.mode.wire))) }),
        "template" to JsonObject(linkedMapOf("ref" to JsonPrimitive(TEMPLATE_REF), "version" to JsonPrimitive(settings.templateVersion))),
    ))

    /** The row data written to `agent_editions` (the row key is [id]). */
    fun rowData(): JsonObject = JsonObject(linkedMapOf("owner_id" to JsonPrimitive(ownerId), "agent_id" to JsonPrimitive(agentId), "payload" to payload()))

    companion object {
        const val SCHEMA = "ambulando.agent-edition.v1"
        const val TEMPLATE_REF = "ambulando-agent"
        /**
         * The Ambulando agent template a new agent is seeded from. It equals the Mac host's `AgentDefinitions.templateVersion`;
         * an edit carries the version already recorded for that agent.
         */
        const val TEMPLATE_VERSION = "1"
        const val TABLE = "agent_editions"
        private val PAYLOAD_KEYS = setOf("schema", "agent_id", "revision_no", "kind", "base_edition_id", "home_workspace_id",
            "machine_binding_id", "name", "harness", "model_id", "instructors", "internet", "folders", "template")

        /** Parses a live server row strictly; tombstoned or malformed rows are rejected, never repaired. */
        fun parse(row: JsonObject): AgentEdition {
            if (row.text("deleted_at") != null) fail("invalid_edition")
            val payload = row["payload"] as? JsonObject ?: fail("invalid_edition")
            val e = parsePayload(payload, row.uuid("id"), row.uuid("owner_id"), row.text("created_by_actor_id"), row.text("created_at"))
            if (row.uuid("agent_id") != e.agentId) fail("invalid_edition")
            return e
        }

        internal fun parsePayload(p: JsonObject, id: String, ownerId: String, createdBy: String?, createdAt: String?): AgentEdition {
            if (p.keys != PAYLOAD_KEYS || p.text("schema") != SCHEMA) fail("invalid_edition")
            val revision = (p["revision_no"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: fail("invalid_edition")
            if (revision !in 1..Int.MAX_VALUE.toLong()) fail("invalid_edition")
            val kind = AgentEditionKind.from(p.text("kind")) ?: fail("invalid_edition")
            val base = when (val b = p.text("base_edition_id") ?: fail("invalid_edition")) {
                "" -> null
                else -> b.takeIf { isUUID(it) && it == it.lowercase() } ?: fail("invalid_edition")
            }
            when (kind) {
                AgentEditionKind.CREATE, AgentEditionKind.ADOPT -> if (revision != 1L || base != null) fail("invalid_edition")
                AgentEditionKind.EDIT -> if (base == null) fail("invalid_edition")
                else -> {}
            }
            val template = p["template"] as? JsonObject ?: fail("invalid_edition")
            if (template.keys != setOf("ref", "version") || template.text("ref") != TEMPLATE_REF) fail("invalid_edition")
            val folders = (p["folders"] as? JsonArray ?: fail("invalid_edition")).map { el ->
                val f = el as? JsonObject ?: fail("invalid_edition")
                if (f.keys != setOf("path", "mode")) fail("invalid_edition")
                val mode = AgentFolderMode.from(f.text("mode")) ?: fail("invalid_edition")
                runCatching { AgentFolder.of(f.text("path") ?: "", mode) }.getOrElse { fail("invalid_edition") }
            }
            val instructors = (p["instructors"] as? JsonArray ?: fail("invalid_edition")).map { (it as? JsonPrimitive)?.takeIf { x -> x.isString }?.content ?: fail("invalid_edition") }
            val settings = AgentSettings(
                name = p.text("name") ?: fail("invalid_edition"),
                harness = AgentHarness.from(p.text("harness")) ?: fail("invalid_edition"),
                modelId = p.text("model_id") ?: fail("invalid_edition"),
                instructors = instructors,
                internet = AgentInternet.from(p.text("internet")) ?: fail("invalid_edition"),
                folders = folders,
                templateVersion = template.text("version") ?: fail("invalid_edition"),
            )
            runCatching { settings.validate() }.getOrElse { fail("invalid_edition") }
            return AgentEdition(id, ownerId, p.uuid("agent_id"), revision.toInt(), kind, base, p.uuid("home_workspace_id"),
                p.uuid("machine_binding_id"), settings, createdBy, createdAt)
        }
    }
}

enum class AgentApplyState(val wire: String, val label: String) {
    AWAITING_LOCAL_APPROVAL("awaiting_local_approval", "Waiting for approval on the machine"),
    PROVISIONED("provisioned", "Created"),
    APPLIED("applied", "Applied"),
    BLOCKED("blocked", "Blocked"),
    REJECTED("rejected", "Rejected on the machine");

    companion object { fun from(wire: String?) = entries.firstOrNull { it.wire == wire } }
}

/** One `agent_status` row (columns `id`, `owner_id`, `agent_id`, `payload`) written by the owner session on the machine. */
data class AgentStatus(
    val id: String,
    val ownerId: String,
    val agentId: String,
    val machineBindingId: String,
    val requestedEditionId: String,
    val requestedRevisionNo: Int,
    val appliedEditionId: String?,
    val appliedRevisionNo: Int?,
    val state: AgentApplyState,
    val reason: String,
    val agentNpub: String?,
    val createdByActorId: String?,
    val createdAt: String?,
) {
    companion object {
        const val SCHEMA = "ambulando.agent-status.v1"
        const val TABLE = "agent_status"
        private val KEYS = setOf("schema", "agent_id", "machine_binding_id", "requested_edition_id", "requested_revision_no",
            "applied_edition_id", "applied_revision_no", "state", "reason", "agent_npub")

        fun parse(row: JsonObject): AgentStatus {
            if (row.text("deleted_at") != null) fail("invalid_status")
            val p = row["payload"] as? JsonObject ?: fail("invalid_status")
            if (p.keys != KEYS || p.text("schema") != SCHEMA) fail("invalid_status")
            val agentId = p.uuid("agent_id")
            if (row.uuid("agent_id") != agentId) fail("invalid_status")
            val requestedNo = p.int("requested_revision_no")?.takeIf { it >= 1 } ?: fail("invalid_status")
            val appliedId = when (val a = p.text("applied_edition_id") ?: fail("invalid_status")) {
                "" -> null
                else -> a.takeIf { isUUID(it) && it == it.lowercase() } ?: fail("invalid_status")
            }
            val appliedNo = (p.int("applied_revision_no") ?: fail("invalid_status")).takeIf { it != 0 }
            if ((appliedId == null) != (appliedNo == null)) fail("invalid_status")
            val npub = when (val n = p.text("agent_npub") ?: fail("invalid_status")) {
                "" -> null
                else -> n.takeIf { NostrKeys.publicKeyHex(it) != null } ?: fail("invalid_status")
            }
            val reason = p.text("reason") ?: fail("invalid_status")
            if (reason.length > 500) fail("invalid_status")
            return AgentStatus(row.uuid("id"), row.uuid("owner_id"), agentId, p.uuid("machine_binding_id"), p.uuid("requested_edition_id"), requestedNo,
                appliedId, appliedNo, AgentApplyState.from(p.text("state")) ?: fail("invalid_status"), reason, npub,
                row.text("created_by_actor_id"), row.text("created_at"))
        }
    }
}

/** A live `agent_grants` row. Only the grantor can see it, so a delegate's own client never does. */
data class AgentGrant(val id: String, val granteeActorId: String, val canRead: Boolean, val canWrite: Boolean, val createdByActorId: String?) {
    companion object {
        const val TABLE = "agent_grants"
        fun parse(row: JsonObject): AgentGrant {
            if (row.text("deleted_at") != null) fail("invalid_grant")
            fun flag(k: String) = (row[k] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: fail("invalid_grant")
            return AgentGrant(row.uuid("id"), row.uuid("grantee_id"), flag("can_read"), flag("can_write"), row.text("created_by_actor_id"))
        }
    }
}

/**
 * The owner's offer of one enrolled machine (`agent_machines`, `ambulando.agent-machine.v1`), written only by the
 * owner session on that machine, with a copy of its latest signed model IDs. Delegates draft only on offered bindings.
 */
data class AgentMachineOffer(
    val id: String,
    val ownerId: String,
    val bindingId: String,
    val label: String,
    val offered: Boolean,
    val modelIds: List<String>?,
    val modelsReportedAt: String?,
    val createdByActorId: String?,
    val createdAt: String?,
) {
    companion object {
        const val SCHEMA = "ambulando.agent-machine.v1"
        const val TABLE = "agent_machines"
        private val KEYS = setOf("schema", "binding_id", "label", "offered", "model_ids", "models_reported_at")

        fun parse(row: JsonObject): AgentMachineOffer {
            if (row.text("deleted_at") != null) fail("invalid_machine")
            val p = row["payload"] as? JsonObject ?: fail("invalid_machine")
            if (p.keys != KEYS || p.text("schema") != SCHEMA) fail("invalid_machine")
            val binding = row.uuid("binding_id")
            if (p.uuid("binding_id") != binding) fail("invalid_machine")
            val label = p.text("label")?.takeIf { it.length in 1..80 } ?: fail("invalid_machine")
            val offered = (p["offered"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: fail("invalid_machine")
            return AgentMachineOffer(row.uuid("id"), row.uuid("owner_id"), binding, label, offered, AgentModelIds.parse(p["model_ids"]),
                p.text("models_reported_at")?.takeIf { it.isNotEmpty() }, row.text("created_by_actor_id"), row.text("created_at"))
        }
    }
}

/** A machine an editor may choose: from the owner's device directory, or from the owner's offers. */
data class AgentMachine(val bindingId: String, val name: String, val npub: String, val revoked: Boolean, val modelIds: List<String>?, val modelsReportedAt: String?, val offered: Boolean = false)

internal fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
internal fun JsonObject.uuid(key: String): String = text(key)?.takeIf { isUUID(it) && it == it.lowercase() } ?: fail("invalid_${key}")
private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
