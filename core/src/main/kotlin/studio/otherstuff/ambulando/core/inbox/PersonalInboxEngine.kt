package studio.otherstuff.ambulando.core.inbox

import studio.otherstuff.ambulando.core.appdata.FreshCorePersonalInboxEngine

/** What the app needs from an Inbox engine; one implementation per way a workspace stores the Inbox (core or typed). */
interface PersonalInboxEngine {
    data class Drain(val flushed: Int, val remaining: Int, val lastError: String?)

    suspend fun disconnectExisting()
    suspend fun ensureProvisioned(assignedCosNpub: String?, assignedCosDisplayName: String?, runtimeKind: String?, reconcileUnassigned: Boolean): PersonalInboxBinding

    suspend fun syncInbox(assignedCosNpub: String?, assignedCosDisplayName: String?, runtimeKind: String?, provisionIfMissing: Boolean, reconcileUnassigned: Boolean)

    suspend fun drainOutbox(assignedCosNpub: String?, assignedCosDisplayName: String?, runtimeKind: String?, includeFailed: Boolean, onlyCaptureItemId: String?): Drain
}

/** The core (fresh NStack) engine behind the shared interface. */
class CorePersonalInboxEngine(private val engine: FreshCorePersonalInboxEngine) : PersonalInboxEngine {
    override suspend fun disconnectExisting() = engine.disconnectExisting()
    override suspend fun ensureProvisioned(assignedCosNpub: String?, assignedCosDisplayName: String?, runtimeKind: String?, reconcileUnassigned: Boolean) =
        engine.ensureProvisioned(assignedCosNpub, assignedCosDisplayName, runtimeKind, reconcileUnassigned)

    override suspend fun syncInbox(assignedCosNpub: String?, assignedCosDisplayName: String?, runtimeKind: String?, provisionIfMissing: Boolean, reconcileUnassigned: Boolean) {
        engine.syncInbox(assignedCosNpub, assignedCosDisplayName, runtimeKind, provisionIfMissing, reconcileUnassigned)
    }

    override suspend fun drainOutbox(assignedCosNpub: String?, assignedCosDisplayName: String?, runtimeKind: String?, includeFailed: Boolean, onlyCaptureItemId: String?): PersonalInboxEngine.Drain =
        engine.drainOutbox(assignedCosNpub, assignedCosDisplayName, runtimeKind, includeFailed, onlyCaptureItemId).let { PersonalInboxEngine.Drain(it.flushedCount, it.remainingCount, it.lastError) }
}
