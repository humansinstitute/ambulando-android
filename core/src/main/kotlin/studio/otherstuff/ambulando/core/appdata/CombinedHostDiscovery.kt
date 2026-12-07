package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.CancellationException

/** A core workspace whose exact installation is a bundled Ambulando profile and whose backend satisfies that profile. */
data class VerifiedCoreWorkspace(val workspace: CoreBackendWorkspace, val profile: CoreAppPackage)

sealed interface CombinedHostResult {
    /** Nothing may change: the host has no core routes, the answer was inconclusive, or the boundary moved while reading. */
    data class Unchanged(val reason: Reason) : CombinedHostResult
    enum class Reason { BACKEND_WITHOUT_CORE, INCONCLUSIVE, STALE }

    /**
     * @property verified core workspaces usable now
     * @property pendingCore core workspaces that answered capabilities but are not usable yet (capability not ready, Ambulando not
     * installed or not a bundled profile); they stay out of the listing and carry the evidence the owner needs
     * @property uncertain workspaces whose probe failed for a reason that proves nothing; the caller keeps their previous state
     */
    data class Found(val verified: List<VerifiedCoreWorkspace>, val pendingCore: List<CoreBackendWorkspace>, val uncertain: Set<String>) : CombinedHostResult
}

/**
 * Per-workspace generic selection on a backend that may host typed and core workspaces together. The descriptor and the
 * workspace list select nothing: a workspace is core only when its own member-authenticated capabilities answer and its exact
 * installation is a bundled profile. Typed workspaces (the neutral `unavailable` answer) are never touched, and transport or
 * auth failures never change a workspace's mode. This performs no installation and requests no approval.
 */
class CombinedHostDiscovery(
    private val api: CoreBackendApi,
    private val bundled: CoreAppPackage,
    private val stillCurrent: suspend () -> Boolean,
    private val maxProbes: Int = 50,
) {
    suspend fun discover(): CombinedHostResult {
        val listed = try { api.listAll(skipForeign = true) } catch (e: CancellationException) { throw e } catch (e: Exception) {
            return CombinedHostResult.Unchanged(
                if (e is CoreBackendError && CoreWorkspaceProbe.of(e) == CoreWorkspaceProbe.BackendWithoutCore) CombinedHostResult.Reason.BACKEND_WITHOUT_CORE
                else CombinedHostResult.Reason.INCONCLUSIVE,
            )
        }
        val verified = mutableListOf<VerifiedCoreWorkspace>(); val pending = mutableListOf<CoreBackendWorkspace>(); val uncertain = mutableSetOf<String>()
        for ((index, workspace) in listed.withIndex()) {
            if (index >= maxProbes) { uncertain += listed.drop(maxProbes).map { it.workspaceId }; break }
            val capabilities = try { api.capabilities(workspace.workspaceId) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                when ((e as? CoreBackendError)?.let(CoreWorkspaceProbe::of)) {
                    CoreWorkspaceProbe.TypedOrNotMember -> {}
                    else -> uncertain += workspace.workspaceId
                }
                continue
            }
            val ready = try { capabilities.requireSupported(bundled.required); true } catch (e: CoreBackendError) { false }
            val installed = try { api.installations(workspace.workspaceId).singleOrNull { it.appNpub == bundled.appNpub } } catch (e: CancellationException) { throw e } catch (e: Exception) {
                uncertain += workspace.workspaceId; continue
            }
            val profile = installed?.let { (bundled.resolve(AppSchemaInstallationStatus(true, it.version, it.sha256)) as? CoreAppResolution.Current)?.app }
            if (ready && profile != null) verified += VerifiedCoreWorkspace(workspace, profile) else pending += workspace
        }
        if (!stillCurrent()) return CombinedHostResult.Unchanged(CombinedHostResult.Reason.STALE)
        return CombinedHostResult.Found(verified, pending, uncertain)
    }
}
