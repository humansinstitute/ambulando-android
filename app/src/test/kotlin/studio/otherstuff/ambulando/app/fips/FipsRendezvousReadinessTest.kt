package studio.otherstuff.ambulando.app.fips

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.app.fips.bundled.awaitFipsMesh

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class FipsRendezvousReadinessTest {
    private val queued = """{"status":"ok"}"""
    private val empty = """{"status":"ok","data":{"peers":[]}}"""
    private val connected = """{"status":"ok","data":{"peers":[{"connectivity":"connected"}]}}"""
    @Test fun selectedIdentityIsScheduledBeforeWaitingPastOldFiveSecondBudget() = runTest {
        val targets = mutableListOf<String>()
        awaitFipsMesh("selected-peer", { targets += it; queued }, {
            assertEquals(listOf("selected-peer"), targets)
            if (currentTime >= 20_000) connected else empty
        })
        assertEquals(20_000L, currentTime)
    }
    @Test fun cancellationStopsPollingAndTimeoutStaysBounded() = runTest {
        var reads = 0
        val job = launch { awaitFipsMesh("selected-peer", { queued }, { reads++; empty }) }
        runCurrent(); job.cancelAndJoin()
        val before = reads
        advanceTimeBy(31_000)
        assertEquals(before, reads)
        try { awaitFipsMesh("other-peer", { queued }, { empty }, 600); fail("timeout required") }
        catch (expected: java.io.IOException) { assertTrue(expected.message!!.contains("no authenticated mesh peers")) }
    }
    @Test fun invalidTargetAdmissionNeverReadsReadiness() = runTest {
        try { awaitFipsMesh("invalid-peer", { """{"status":"error"}""" }, { error("must not poll") }); fail("refusal required") }
        catch (expected: java.io.IOException) { assertTrue(expected.message!!.contains("could not start")) }
    }
}
