package studio.otherstuff.ambulando.app.fips

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ConnectionApprovalContinuationTest {
    @Test fun returnedUiRequiresFreshVerificationAndDoesNotRepeatApproval() = runBlocking {
        var verifies = 0; var approvals = 0; var released = 0
        val consent = FipsConsentRequired({ null }, { released++ })
        verifyWithEndpointApproval({ true }, {}, {
            if (++verifies == 1) throw consent
        }, { approvals++ })
        assertEquals(2, verifies); assertEquals(1, approvals); assertEquals(1, released)
    }
    @Test fun changedIdentityOrSelectionAfterUiCannotContinue() = runBlocking {
        var current = true; var verifies = 0; var released = false
        val consent = FipsConsentRequired({ null }, { released = true })
        try {
            verifyWithEndpointApproval({ current }, {}, { verifies++; throw consent }, { current = false })
            fail("Changed identity must reject")
        } catch (_: IllegalStateException) {}
        assertEquals(1, verifies); assertTrue(released)
    }
    @Test fun cancellationDuringNativeUiAbandonsWithoutRetry() = runBlocking {
        val opened = CompletableDeferred<Unit>(); var verifies = 0; var released = false
        val consent = FipsConsentRequired({ null }, { released = true })
        val job = launch {
            verifyWithEndpointApproval({ true }, {}, { verifies++; throw consent }, { opened.complete(Unit); awaitCancellation() })
        }
        opened.await(); job.cancelAndJoin()
        assertEquals(1, verifies); assertTrue(released)
    }
    @Test fun denialNeverLoopsOrReopensNativeUi() = runBlocking {
        var verifies = 0; var approvals = 0; var released = 0
        try {
            verifyWithEndpointApproval({ true }, {}, { verifies++; throw FipsConsentRequired({ null }, { released++ }) }, { approvals++ })
            fail("Pending second response must reject")
        } catch (_: IllegalStateException) {}
        assertEquals(2, verifies); assertEquals(1, approvals); assertEquals(2, released)
    }
    @Test fun uiReturnWaitsForResumedScreenBeforeRetry() = runBlocking {
        var gates = 0; var verifies = 0
        val resumed = CompletableDeferred<Unit>(); val returned = CompletableDeferred<Unit>()
        val job = launch {
            verifyWithEndpointApproval({ true }, { if (++gates == 3) resumed.await() },
                { if (++verifies == 1) throw FipsConsentRequired({ null }, {}) }, { returned.complete(Unit) })
        }
        returned.await(); yield(); assertEquals(1, verifies)
        resumed.complete(Unit); job.join(); assertEquals(2, verifies)
    }
}
