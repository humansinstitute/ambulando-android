package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class CoreEvidenceRefreshTest {
    private val bundled = AmbulandoCorePackage.bundled()
    private val v2 = bundled.profile(2, bundled.profiles.single { it.version == 2L }.sha256)!!
    private val v1 = bundled.profile(1, bundled.profiles.single { it.version == 1L }.sha256)!!
    private fun ev(p: CoreAppPackage) = JsonObject(mapOf("manifest_version" to JsonPrimitive(p.version), "manifest_sha256" to JsonPrimitive(p.sha256)))

    private class Run { var checked = 0; var persisted = mutableListOf<JsonObject>() }

    private fun run(current: JsonObject, installed: CoreAppPackage?, target: JsonObject, run: Run, fail: Throwable? = null) = runBlocking {
        CoreEvidenceRefresh.advance(current, installed, target, { run.checked++; if (fail != null) throw fail }, { run.persisted += it })
    }

    @Test fun approvedNewerProfileWithCapabilitiesAdvancesAndPersistsExactlyOnce() {
        val r = Run()
        val old = JsonObject(mapOf("manifest_version" to JsonPrimitive(1), "manifest_sha256" to JsonPrimitive("3c4629a17273f92b199f5657d9b081dbd5bc59ecfc405093fab2daf2bbd01113")))
        val out = run(old, v2, ev(v2), r)
        assertEquals(ev(v2), out); assertEquals(listOf(ev(v2)), r.persisted); assertEquals(1, r.checked)
    }

    @Test fun missingCapabilityKeepsOldEvidenceAndPersistsNothing() {
        val r = Run(); val old = ev(v1)
        assertEquals(old, run(old, v2, ev(v2), r, fail = IllegalStateException("required_core_capability_unavailable")))
        assertTrue(r.persisted.isEmpty())
    }

    @Test fun equalOrOlderInstallationIsNeverRewrittenAndSkipsTheCapabilityCall() {
        val r = Run()
        assertEquals(ev(v2), run(ev(v2), v2, ev(v2), r)); assertEquals(ev(v2), run(ev(v2), v1, ev(v1), r))
        assertEquals(0, r.checked); assertTrue(r.persisted.isEmpty())
    }

    @Test fun unrecognisedInstallationChangesNothing() {
        val r = Run(); val old = ev(v1)
        assertEquals(old, run(old, null, ev(v2), r)); assertEquals(0, r.checked); assertTrue(r.persisted.isEmpty())
    }

    @Test fun cancellationPropagatesInsteadOfBeingTreatedAsAFailedCheck() {
        val r = Run()
        assertThrows(kotlinx.coroutines.CancellationException::class.java) { run(ev(v1), v2, ev(v2), r, fail = kotlinx.coroutines.CancellationException("x")) }
        assertTrue(r.persisted.isEmpty())
    }
}
