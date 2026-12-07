package studio.otherstuff.ambulando.core.appdata

/**
 * What a member-authenticated `GET /api/v5/workspaces/{id}/capabilities` proves about ONE workspace on a backend that may
 * host typed (existing) and core workspaces together. NStack lists every workspace the signer belongs to under
 * `/api/v5/workspaces`, but only a core workspace (no typed app identity) answers capabilities, and a typed workspace answers
 * the same neutral `unavailable` 404 as a non-member. Advertised descriptor capabilities and the workspace list prove neither.
 */
sealed interface CoreWorkspaceProbe {
    /** The workspace is a core workspace and the backend reported its capabilities. */
    data object Core : CoreWorkspaceProbe
    /** The router answered with its neutral denial: a typed workspace, or one this signer is not a member of. Keep the typed path. */
    data object TypedOrNotMember : CoreWorkspaceProbe
    /** The backend does not mount the core routes at all (a router-level 404 with no machine code). Says nothing about the workspace. */
    data object BackendWithoutCore : CoreWorkspaceProbe
    /** Network, auth or server failure: no conclusion; keep whatever evidence exists. */
    data object Inconclusive : CoreWorkspaceProbe

    companion object {
        fun of(failure: CoreBackendError?): CoreWorkspaceProbe = when {
            failure == null -> Core
            failure.status == 404 && failure.code == "unavailable" -> TypedOrNotMember
            failure.status == 404 && failure.code == "core_backend_unavailable" -> BackendWithoutCore
            else -> Inconclusive
        }
    }
}
