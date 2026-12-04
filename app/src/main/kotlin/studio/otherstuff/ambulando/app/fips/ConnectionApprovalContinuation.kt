package studio.otherstuff.ambulando.app.fips

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Resumes read-only verification once after native UI; a UI return never establishes authority. */
internal suspend fun verifyWithEndpointApproval(
    current: () -> Boolean,
    foreground: suspend () -> Unit,
    verify: suspend () -> Unit,
    approve: suspend (FipsConsentRequired) -> Unit,
) {
    suspend fun gate() {
        foreground()
        currentCoroutineContext().ensureActive()
        check(current()) { "Connection selection or identity changed. Review again." }
    }
    gate()
    try { verify() }
    catch (required: FipsConsentRequired) {
        try {
            gate()
            approve(required)
            gate()
            try { verify() }
            catch (second: FipsConsentRequired) {
                second.abandonConsent()
                error("Endpoint approval was not granted. Review the connection to retry.")
            }
        } finally { required.abandonConsent() }
    }
}
