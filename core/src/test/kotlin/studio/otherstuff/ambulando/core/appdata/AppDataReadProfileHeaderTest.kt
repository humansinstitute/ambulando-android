package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerOrigin

/** The App Data read profile header: absent for the legacy profile, on every request of a client that has verified a profile. */
class AppDataReadProfileHeaderTest {
    private val ws = Fixtures.WORKSPACE_ID
    private val app = "npub1" + "q".repeat(58)

    private fun headersSent(profile: String?): List<String?> = runBlocking {
        val transport = StubTransport { 200 to mapOf<String, Any>() }
        val api = AppDataApi(TowerClient(TowerOrigin(Fixtures.ORIGIN), transport, makeIdentity()), ws, app, profile)
        // Responses are not valid App Data answers; only what was sent matters.
        runCatching { api.capabilities() }
        runCatching { api.queryAll(AppDataFamily.RESOURCE_VIEW_STATE) }
        runCatching { api.queryAll(AppDataFamily.RESOURCE_VIEW_STATE) } // a retry or later page is built the same way
        runCatching { api.sync(null) }
        transport.recorded.map { it.header(AppDataApi.PROFILE_HEADER) }
    }

    @Test fun theLegacyProfileSendsNoHeaderAtAll() {
        val sent = headersSent(null)
        assertEquals(true, sent.isNotEmpty()); assertEquals(true, sent.all { it == null })
    }

    @Test fun aVerifiedProfileIsOnEveryRequestIncludingRepeats() {
        val sent = headersSent("2")
        assertEquals(true, sent.size >= 4); assertEquals(true, sent.all { it == "2" })
    }
}
