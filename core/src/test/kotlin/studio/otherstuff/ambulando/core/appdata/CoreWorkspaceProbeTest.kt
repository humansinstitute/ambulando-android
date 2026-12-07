package studio.otherstuff.ambulando.core.appdata

import org.junit.Assert.assertSame
import org.junit.Test

class CoreWorkspaceProbeTest {
    @Test fun capabilitiesAnswerMeansCore() = assertSame(CoreWorkspaceProbe.Core, CoreWorkspaceProbe.of(null))

    @Test fun neutralDenialIsTypedOrNonMemberAndNeverCore() =
        assertSame(CoreWorkspaceProbe.TypedOrNotMember, CoreWorkspaceProbe.of(CoreBackendError("unavailable", 404)))

    @Test fun routerLevelNotFoundMeansTheBackendLacksCoreNotThatTheWorkspaceIsTyped() =
        assertSame(CoreWorkspaceProbe.BackendWithoutCore, CoreWorkspaceProbe.of(CoreBackendError("core_backend_unavailable", 404)))

    @Test fun serverAuthAndNetworkFailuresConcludeNothing() {
        for (e in listOf(CoreBackendError("core_backend_unavailable", 503), CoreBackendError("unauthorized", 401), CoreBackendError("workspace_service_unavailable", 503), CoreBackendError("backend_boundary_changed")))
            assertSame(CoreWorkspaceProbe.Inconclusive, CoreWorkspaceProbe.of(e))
    }
}
