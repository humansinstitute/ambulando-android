package studio.otherstuff.ambulando.core.agentcontrol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import studio.otherstuff.ambulando.core.nostr.NostrEvent
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.wsenc.SyncEnvelope

/** Shared JSON codec for encrypted payloads inside `nstack-agent-cp-v1` envelopes. */
val AgentControlPayloadJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
}

// -----------------------------------------------------------------------------
// Encrypted Payload Schemas (Ambulando Spec §2)
// -----------------------------------------------------------------------------

@Serializable
data class DeviceCapabilities(
    val clis: List<String> = emptyList(),
    val providers: List<String> = emptyList(),
    val models: List<String> = emptyList(),
)

/** Decrypted `meta_enc` payload (slot `device`). */
@Serializable
data class DeviceMetadata(
    val v: Int = 1,
    val name: String,
    val platform: String = "macos",
    @SerialName("host_version") val hostVersion: String = "",
    val capabilities: DeviceCapabilities = DeviceCapabilities(),
    val online: Boolean = false,
    @SerialName("seen_at") val seenAt: String = "",
)

@Serializable
data class HostFolder(
    val path: String,
    val mode: String = "read_only",
) {
    fun normalized(): HostFolder {
        val canonical = AgentControlValidation.canonicalFolderPath(path)
        require(mode == "read_only" || mode == "read_write") { "folder mode must be read_only or read_write" }
        return HostFolder(canonical, mode)
    }
}

/**
 * Multi-app workspace enrolment inside `desired_enc`.
 * Binds `(origin, workspace_id)` without `app_npub`; `allowed_apps` defaults to `["*"]`.
 */
@Serializable
data class AgentWorkspaceEnrollment(
    val origin: String,
    @SerialName("workspace_id") val workspaceId: String,
    @SerialName("trusted_authors") val trustedAuthors: List<String> = emptyList(),
    @SerialName("allow_unmentioned_dm") val allowUnmentionedDm: Boolean = false,
    @SerialName("allowed_apps") val allowedApps: List<String> = listOf("*"),
)

@Serializable
data class AgentSpendingPolicy(
    val mode: String = "none",
)

/** Decrypted `desired_enc` payload (slot `desired`). */
@Serializable
data class AgentDesiredState(
    val v: Int = 1,
    @SerialName("agent_id") val agentId: String,
    val name: String,
    @SerialName("display_name") val displayName: String = name,
    val about: String = "",
    @SerialName("avatar_url") val avatarUrl: String? = null,
    val instructions: String = "",
    @SerialName("desired_state") val desiredState: String = "enabled",
    @SerialName("provider_mode") val providerMode: String = "byo_cli_sdk",
    @SerialName("cli_kind") val cliKind: String = "antigravity",
    @SerialName("model_id") val modelId: String = "",
    @SerialName("working_folder") val workingFolder: String = "",
    @SerialName("host_folders") val hostFolders: List<HostFolder> = emptyList(),
    @SerialName("internet_mode") val internetMode: String = "off",
    val workspaces: List<AgentWorkspaceEnrollment> = emptyList(),
    val spending: AgentSpendingPolicy = AgentSpendingPolicy(),
)

/** Decrypted `reported_enc` payload (slot `reported`). */
@Serializable
data class AgentReportedState(
    val v: Int = 1,
    @SerialName("agent_id") val agentId: String,
    @SerialName("agent_npub") val agentNpub: String? = null,
    @SerialName("applied_desired_rev") val appliedDesiredRev: Long = 0L,
    @SerialName("pending_desired_rev") val pendingDesiredRev: Long? = null,
    @SerialName("pending_reason") val pendingReason: String? = null,
    @SerialName("pending_desired_sig_id") val pendingDesiredSigId: String? = null,
    @SerialName("connection_state") val connectionState: String = "offline",
    @SerialName("active_provider_mode") val activeProviderMode: String = "",
    @SerialName("active_model_id") val activeModelId: String = "",
    @SerialName("enrolled_workspaces") val enrolledWorkspaces: List<String> = emptyList(),
    @SerialName("last_error") val lastError: String? = null,
    @SerialName("updated_at") val updatedAt: String = "",
)

// -----------------------------------------------------------------------------
// Wire Snapshot & View Models
// -----------------------------------------------------------------------------

data class KeyWrapWire(
    val recipientNpub: String? = null,
    val epoch: Long,
    val wrapperNpub: String,
    val wrappedKey: String,
)

data class DeviceWire(
    val deviceNpub: String,
    val metaEnc: SyncEnvelope?,
    val metaSig: NostrEvent?,
    val metaRev: Long,
    val revokedAt: String?,
    val createdAt: String?,
    val updatedAt: String?,
)

data class AgentWire(
    val agentId: String,
    val deviceNpub: String,
    val agentNpub: String?,
    val state: AgentControlState,
    val desiredEnc: SyncEnvelope,
    val desiredSig: NostrEvent,
    val desiredSignerNpub: String,
    val desiredResealedByNpub: String? = null,
    val desiredOriginSig: NostrEvent? = null,
    val desiredRev: Long,
    val reportedEnc: SyncEnvelope?,
    val reportedSig: NostrEvent?,
    val reportedRev: Long,
    val createdAt: String?,
    val updatedAt: String?,
) {
    /** Actual signer of [desiredSig]: the resealing owner after epoch rotation, otherwise [desiredSignerNpub]. */
    val effectiveDesiredSigSignerNpub: String get() = desiredResealedByNpub ?: desiredSignerNpub
}

data class ControlPlaneSnapshotWire(
    val ownerNpub: String,
    val currentEpoch: Long,
    val policyRev: Long,
    val delegationPolicy: DelegationPolicy,
    val delegationPolicySig: NostrEvent?,
    val myKeyWrap: KeyWrapWire?,
    val devices: List<DeviceWire>,
    val agents: List<AgentWire>,
    val cursor: Long,
)

/** Verified and decrypted device view for local cache and UI. */
@Serializable
data class DecryptedDevice(
    val deviceNpub: String,
    val metaRev: Long,
    val revokedAt: String? = null,
    val metadata: DeviceMetadata? = null,
    val metaStale: Boolean = false,
)

/** Verified and decrypted agent view for local cache and UI. */
@Serializable
data class DecryptedAgent(
    val agentId: String,
    val deviceNpub: String,
    val agentNpub: String? = null,
    val state: String,
    val desiredRev: Long,
    val desiredSignerNpub: String,
    val desiredSigId: String = "",
    val originSigId: String? = null,
    val resealedByNpub: String? = null,
    val desired: AgentDesiredState,
    val reportedRev: Long = 0L,
    val reported: AgentReportedState? = null,
    val reportedStale: Boolean = false,
    /** Last owner-approved desired state cached locally so approval diffs stay visible even when delegate overwrites desired. */
    val lastApprovedDesired: AgentDesiredState? = null,
    @kotlinx.serialization.Transient val membershipStatus: String? = null,
) {
    val controlState: AgentControlState get() = AgentControlState.fromWire(state) ?: AgentControlState.ACTIVE
    val resolvedAgentNpub: String? get() = agentNpub ?: reported?.agentNpub
    val isNewProposal: Boolean get() = isPendingApproval && desiredRev == 1L && resolvedAgentNpub == null &&
        !reportedStale && lastApprovedDesired == null && ((reportedRev == 0L && reported == null) ||
            (reported?.pendingReason == "owner_approval_required_create" && reported.appliedDesiredRev == 0L))
    val canReject: Boolean get() = false
    val isPendingApproval: Boolean get() = controlState == AgentControlState.PENDING_OWNER_APPROVAL
}

/** Complete decrypted control-plane snapshot persisted in local encrypted cache for instant UI opening. */
@Serializable
data class ControlPlaneView(
    val origin: String,
    val ownerNpub: String,
    val signerNpub: String,
    val initialized: Boolean,
    val currentEpoch: Long,
    val policyRev: Long,
    val delegates: List<CachedDelegate>,
    val devices: List<DecryptedDevice>,
    val agents: List<DecryptedAgent>,
    val cursor: Long,
    val updatedAtEpochMs: Long,
) {
    fun toDelegationPolicy(): DelegationPolicy = DelegationPolicy(
        v = 1,
        ownerNpub = ownerNpub,
        policyRev = policyRev,
        delegates = delegates.map { d ->
            DelegateEntry(
                npub = d.npub,
                scopes = d.scopes.mapNotNull { DelegateScope.fromWire(it) },
                allowedDevices = d.allowedDevices,
                allowHostEscalation = d.allowHostEscalation,
                expiresAt = d.expiresAt,
            )
        },
    ).normalized()

    val pendingApprovals: List<DecryptedAgent>
        get() = agents.filter { it.controlState == AgentControlState.PENDING_OWNER_APPROVAL }

    val activeDevices: List<DecryptedDevice>
        get() = devices.filter { it.revokedAt == null }
}

@Serializable
data class CachedDelegate(
    val npub: String,
    val scopes: List<String>,
    val allowedDevices: List<String>,
    val allowHostEscalation: Boolean,
    val expiresAt: String? = null,
) {
    companion object {
        fun from(entry: DelegateEntry): CachedDelegate = CachedDelegate(
            npub = entry.npub,
            scopes = entry.scopes.map { it.wire },
            allowedDevices = entry.allowedDevices,
            allowHostEscalation = entry.allowHostEscalation,
            expiresAt = entry.expiresAt,
        )
    }
}

// -----------------------------------------------------------------------------
// Cross-Client Validation & Escalation Rules (Ambulando Spec §2)
// -----------------------------------------------------------------------------

object AgentControlValidation {
    val internetModes = studio.otherstuff.ambulando.core.agentconfig.AgentInternet.entries.map { it.wire }
    val desiredStates = listOf("enabled", "stopped")
    private val INTERNET_RANK = internetModes.withIndex().associate { it.value to it.index }
    private val SECRET_PATTERNS = listOf(
        Regex("\\bnsec1[023456789acdefghjklmnpqrstuvwxyz]{20,}\\b", RegexOption.IGNORE_CASE),
        Regex("\\bsk-[A-Za-z0-9_-]{16,}\\b"),
        Regex("BEGIN\\s+[A-Z ]*PRIVATE KEY", RegexOption.IGNORE_CASE),
        Regex("Authorization\\s*:\\s*Bearer\\s+\\S+", RegexOption.IGNORE_CASE),
    )

    /** Canonical absolute folder path: rejects relative paths, `.`, `..`, NUL, and normalizes repeated/trailing slashes. */
    fun canonicalFolderPath(raw: String): String {
        val trimmed = raw.trim()
        require(trimmed.startsWith("/")) { "folder path must be absolute" }
        require('\u0000' !in trimmed && '\n' !in trimmed && '\r' !in trimmed) { "folder path contains control characters" }
        val segments = trimmed.split('/').filter { it.isNotEmpty() }
        for (segment in segments) {
            require(segment != "." && segment != "..") { "folder path must not contain '.' or '..'" }
        }
        return if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
    }

    /** Rejects accidental credential leaks in profile/instruction fields. */
    fun containsCredentialLeak(text: String): Boolean = SECRET_PATTERNS.any { it.containsMatchIn(text) }

    /** Validates and normalizes [AgentDesiredState] before sealing. Throws [IllegalArgumentException] on invalid input. */
    fun validateDesired(state: AgentDesiredState): AgentDesiredState {
        require(state.internetMode in internetModes) { "Unsupported internet mode" }
        require(state.desiredState in desiredStates) { "Unsupported desired state" }
        require(state.v == 1) { "desired v must be 1" }
        require(AgentControlCrypto.isLowerUuid(state.agentId)) { "agent_id must be a lowercase UUID" }
        val name = state.name.trim()
        require(name.isNotEmpty() && name.length <= 120) { "Agent name must be 1–120 characters." }
        val display = state.displayName.trim().ifEmpty { name }
        require(display.length <= 120) { "Display name must be at most 120 characters." }
        listOf(name, display, state.about, state.instructions).forEach { field ->
            require(!containsCredentialLeak(field)) { "Remove private keys, API keys, or bearer tokens from agent fields." }
        }
        val avatar = state.avatarUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (avatar != null) {
            require(avatar.startsWith("https://") || avatar.startsWith("storage://")) {
                "Avatar URL must use https:// or storage://."
            }
        }
        val normWorking = if (state.workingFolder.isNotBlank()) canonicalFolderPath(state.workingFolder) else ""
        val normFolders = state.hostFolders.map { it.normalized() }
        require(normFolders.map { it.path }.toSet().size == normFolders.size) {
            "Each host folder path may appear only once."
        }
        val normWorkspaces = state.workspaces.map { ws ->
            val wsId = ws.workspaceId.trim().lowercase()
            require(AgentControlCrypto.isLowerUuid(wsId)) { "workspace_id must be a lowercase UUID" }
            val origin = ws.origin.trim().removeSuffix("/")
            require(origin.startsWith("https://") || origin.startsWith("http://")) { "workspace origin is invalid" }
            ws.trustedAuthors.forEach { author ->
                require(NostrKeys.isValidNpub(author)) { "trusted_author must be a valid lowercase npub" }
            }
            val apps = ws.allowedApps.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val normApps = if ("*" in apps) listOf("*") else apps.sorted()
            ws.copy(
                origin = origin,
                workspaceId = wsId,
                trustedAuthors = ws.trustedAuthors.distinct().sorted(),
                allowedApps = normApps,
            )
        }
        require(normWorkspaces.map { "${it.origin}|${it.workspaceId}" }.toSet().size == normWorkspaces.size) {
            "Each workspace enrolment may appear only once."
        }
        return state.copy(
            name = name,
            displayName = display,
            avatarUrl = avatar,
            workingFolder = normWorking,
            hostFolders = normFolders,
            workspaces = normWorkspaces,
        )
    }

    /**
     * Explicit host-escalation detector (`expandsAccess(applied, next)`):
     * returns human-readable escalation reasons when [next] widens access beyond [applied].
     */
    fun expandsAccess(applied: AgentDesiredState, next: AgentDesiredState): List<String> {
        val reasons = mutableListOf<String>()
        val oldFolders = applied.hostFolders.associate { canonicalFolderPath(it.path) to it.mode }
        for (folder in next.hostFolders) {
            val path = canonicalFolderPath(folder.path)
            val prevMode = oldFolders[path]
            when {
                prevMode == null -> reasons += "Add folder $path (${folder.mode})"
                prevMode == "read_only" && folder.mode == "read_write" -> reasons += "Widen folder $path to read_write"
            }
        }
        if (next.workingFolder.isNotBlank()) {
            val nextWork = canonicalFolderPath(next.workingFolder)
            val oldWork = applied.workingFolder.takeIf { it.isNotBlank() }?.let(::canonicalFolderPath)
            if (oldWork != null && nextWork != oldWork && nextWork !in oldFolders) {
                reasons += "Change working folder to $nextWork"
            }
        }
        val oldNet = INTERNET_RANK[applied.internetMode] ?: 0
        val newNet = INTERNET_RANK[next.internetMode] ?: 3
        if (newNet > oldNet || (applied.internetMode != next.internetMode && next.internetMode !in INTERNET_RANK)) {
            reasons += "Widen internet mode (${applied.internetMode} → ${next.internetMode})"
        }
        val oldWs = applied.workspaces.associateBy { "${it.origin.removeSuffix("/")}|${it.workspaceId.lowercase()}" }
        for (ws in next.workspaces) {
            val key = "${ws.origin.removeSuffix("/")}|${ws.workspaceId.lowercase()}"
            val prev = oldWs[key]
            if (prev == null) {
                reasons += "Enrol workspace ${ws.workspaceId}"
            } else {
                val addedAuthors = ws.trustedAuthors.filter { it !in prev.trustedAuthors }
                if (addedAuthors.isNotEmpty()) {
                    reasons += "Add trusted authors in ${ws.workspaceId.take(8)}: ${addedAuthors.size}"
                }
                if (ws.allowUnmentionedDm && !prev.allowUnmentionedDm) {
                    reasons += "Enable unmentioned DM in ${ws.workspaceId.take(8)}"
                }
                if ("*" !in prev.allowedApps) {
                    val widenedApps = if ("*" in ws.allowedApps) listOf("*") else ws.allowedApps.filter { it !in prev.allowedApps }
                    if (widenedApps.isNotEmpty()) {
                        reasons += "Widen allowed apps in ${ws.workspaceId.take(8)}: ${widenedApps.joinToString(", ")}"
                    }
                }
            }
        }
        return reasons
    }

    /** Human-readable diff lines for the one-tap Owner Approval UI. */
    fun diffSummary(applied: AgentDesiredState?, proposed: AgentDesiredState): List<String> {
        if (applied == null) {
            val lines = mutableListOf(
                "Create agent \"${proposed.name}\"",
                "Runtime: ${proposed.cliKind} / ${proposed.modelId.ifBlank { "default" }} (${proposed.providerMode})",
                "Internet: ${proposed.internetMode}",
            )
            if (proposed.workingFolder.isNotBlank()) lines += "Working folder: ${proposed.workingFolder}"
            proposed.hostFolders.forEach { lines += "Folder: ${it.path} (${it.mode})" }
            proposed.workspaces.forEach { ws ->
                lines += "Workspace ${ws.workspaceId.take(8)} · apps: ${ws.allowedApps.joinToString(", ")} · trusted authors: ${ws.trustedAuthors.size}"
            }
            return lines
        }
        val lines = mutableListOf<String>()
        lines += expandsAccess(applied, proposed)
        if (applied.name != proposed.name) lines += "Name: ${applied.name} → ${proposed.name}"
        if (applied.cliKind != proposed.cliKind || applied.modelId != proposed.modelId) {
            lines += "Model: ${applied.cliKind}/${applied.modelId} → ${proposed.cliKind}/${proposed.modelId}"
        }
        if (applied.instructions != proposed.instructions) lines += "Instructions updated"
        if (applied.desiredState != proposed.desiredState) lines += "State: ${applied.desiredState} → ${proposed.desiredState}"
        if (lines.isEmpty()) lines += "Configuration updated (rev change)"
        return lines
    }
}

const val REJECTION_DISABLED = "Rejection disabled. This protocol has no signed rejection. The proposal stays pending."

private val proposalJson = Json(AgentControlPayloadJson) { ignoreUnknownKeys = false }

internal fun verifiedProposal(bytes: ByteArray, subject: String): AgentDesiredState {
    val desired = proposalJson.decodeFromString(AgentDesiredState.serializer(), bytes.decodeToString(throwOnInvalidSequence = true))
    require(desired.agentId == subject) { "Proposal agent ID mismatch" }
    AgentControlValidation.validateDesired(desired)
    return desired
}

private val reviewJson = Json(AgentControlPayloadJson) { prettyPrint = true }

fun AgentDesiredState.reviewText(): String = reviewJson.encodeToString(AgentDesiredState.serializer(), this)
