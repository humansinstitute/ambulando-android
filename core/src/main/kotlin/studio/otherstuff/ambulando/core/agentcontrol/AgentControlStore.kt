package studio.otherstuff.ambulando.core.agentcontrol

import kotlinx.serialization.Serializable

/** Boundary key isolating cached control-plane state and anti-rollback floors per `(origin, ownerNpub, signerNpub)`. */
data class AgentControlBoundary(
    val origin: String,
    val ownerNpub: String,
    val signerNpub: String,
) {
    val storageKey: String get() = listOf(origin.removeSuffix("/"), ownerNpub, signerNpub).joinToString("\u0000")
}

/** Monotonic anti-rollback floor persisted alongside cached decrypted control-plane state. */
@Serializable
data class AgentControlFloor(
    val epochFloor: Long = 0L,
    val policyRevFloor: Long = 0L,
)

/** Combined persisted local cache record (sealed on Android with non-exportable Android Keystore AES-256-GCM). */
@Serializable
data class AgentControlCachedRecord(
    val view: ControlPlaneView? = null,
    val floor: AgentControlFloor = AgentControlFloor(),
)

/**
 * Local encrypted cache seam for instant local-first Agents rendering and anti-rollback persistence.
 * Production Android seals every record with a Keystore-backed AES-256-GCM box bound to [AgentControlBoundary];
 * JVM tests use [MemoryAgentControlCache].
 */
interface AgentControlCacheStore {
    fun read(boundary: AgentControlBoundary): AgentControlCachedRecord?
    fun write(boundary: AgentControlBoundary, record: AgentControlCachedRecord)
    fun clear(boundary: AgentControlBoundary)
}

class MemoryAgentControlCache : AgentControlCacheStore {
    private val records = HashMap<String, AgentControlCachedRecord>()

    @Synchronized override fun read(boundary: AgentControlBoundary): AgentControlCachedRecord? = records[boundary.storageKey]

    @Synchronized override fun write(boundary: AgentControlBoundary, record: AgentControlCachedRecord) {
        records[boundary.storageKey] = record
    }

    @Synchronized override fun clear(boundary: AgentControlBoundary) {
        records.remove(boundary.storageKey)
    }
}
