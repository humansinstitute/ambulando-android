package studio.otherstuff.ambulando.core.surfaces

import studio.otherstuff.ambulando.core.crypto.OwnedAgent
import studio.otherstuff.ambulando.core.nostr.NostrKeys

enum class AgentFilter(val label: String) { ALL("All"), MINE("Mine"), DEVICE("This device"), WORKSPACE("Workspace") }

enum class AgentSection(val label: String) { OVERVIEW("Overview"), ACCESS("Access"), ACTIVITY("Activity"), AUTOPILOT("Autopilot"), ADVANCED("Advanced") }

/**
 * One agent key across the sources the viewer can see: account-owned (verified host bindings in the owner's encrypted
 * namespace), the current workspace's installations and members, and edits saved on this device. Workspace rows
 * describe membership only and never confer edit authority.
 */
data class AgentEntry(
    val agentHex: String,
    val npub: String,
    val owned: OwnedAgent?,
    val installation: WorkspaceAgentRecord?,
    val memberLabel: String?,
    /** Reported by a verified host running on this device. Saved drafts never count. */
    val onDevice: Boolean,
    /** An HTTPS Autopilot launcher is available for this agent. */
    val launcher: Boolean,
) {
    val mine get() = owned != null
    /** An edit saved on this device and not yet delivered (shown as a draft indicator, not a source). */
    val savedHere get() = owned?.queued == true
    val inWorkspace get() = installation != null || memberLabel != null
    val id get() = "agent:$agentHex"

    val name: String get() = owned?.profile?.run { displayName.ifBlank { name } }
        ?: installation?.displayName ?: memberLabel?.takeIf { it.isNotBlank() } ?: "Agent"
    val about: String get() = owned?.profile?.about.orEmpty()
    val autopilot get() = launcher || installation?.capabilities.orEmpty().isNotEmpty()

    /** Edit authority comes only from the owner's verified host binding. */
    val canEdit get() = owned != null

    fun matches(query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return true
        val fields = listOfNotNull(name, about, npub, agentHex, installation?.displayName, memberLabel,
            owned?.profile?.name, owned?.profile?.displayName) + owned?.hosts.orEmpty().flatMap { listOf(it.machine, it.host) } +
            installation?.capabilities.orEmpty()
        return fields.any { it.contains(q, true) }
    }

    fun shown(filter: AgentFilter) = when (filter) {
        AgentFilter.ALL -> true
        AgentFilter.MINE -> mine
        AgentFilter.DEVICE -> onDevice
        AgentFilter.WORKSPACE -> inWorkspace
    }

    /** Sections are shown only where the viewer has the matching authority or the agent reports the capability. */
    fun sections(): List<AgentSection> = buildList {
        add(AgentSection.OVERVIEW)
        if (inWorkspace || mine) add(AgentSection.ACCESS)
        if (inWorkspace || owned?.runtime != null) add(AgentSection.ACTIVITY)
        if (autopilot) add(AgentSection.AUTOPILOT)
        add(AgentSection.ADVANCED)
    }
}

object AgentDirectory {
    /**
     * Merges by agent public key. Workspace rows are dropped when the viewer's access to that workspace was removed;
     * account-owned rows are account-scoped and survive it. Owned first, then workspace order, then name.
     */
    fun merge(
        owned: List<OwnedAgent>, installations: List<WorkspaceAgentRecord>, members: List<Pair<String, String?>>,
        workspaceAvailable: Boolean,
        /** Host keys verified as running on this device. Empty on clients that cannot host. */
        deviceHosts: Set<String> = emptySet(), launchers: Set<String> = emptySet(),
    ): List<AgentEntry> {
        val byKey = linkedMapOf<String, AgentEntry>()
        fun hex(npub: String) = NostrKeys.publicKeyHex(npub)?.lowercase()
        owned.forEach { o ->
            val npub = NostrKeys.npub(o.agent) ?: return@forEach
            byKey[o.agent] = AgentEntry(o.agent, npub, o, null, null, o.hosts.any { it.host in deviceHosts }, false)
        }
        if (workspaceAvailable) {
            installations.filter { !it.archived && it.isVisible }.sortedBy { it.sortOrder }.forEach { row ->
                val key = hex(row.agentNpub) ?: row.agentNpub
                val prior = byKey[key]
                byKey[key] = prior?.copy(installation = prior.installation ?: row)
                    ?: AgentEntry(key, row.agentNpub, null, row, null, false, false)
            }
            members.forEach { (npub, label) ->
                val key = hex(npub) ?: npub
                val prior = byKey[key]
                byKey[key] = prior?.copy(memberLabel = prior.memberLabel ?: label ?: "")
                    ?: AgentEntry(key, npub, null, null, label ?: "", false, false)
            }
        }
        return byKey.values.map { e -> if (launchers.contains(e.npub)) e.copy(launcher = true) else e }
    }

    /** This device appears only on a client that can host agents and verify its own host key. */
    fun filters(canHost: Boolean) = AgentFilter.entries.filter { canHost || it != AgentFilter.DEVICE }

    fun visible(entries: List<AgentEntry>, filter: AgentFilter, query: String) = entries.filter { it.shown(filter) && it.matches(query) }
}
