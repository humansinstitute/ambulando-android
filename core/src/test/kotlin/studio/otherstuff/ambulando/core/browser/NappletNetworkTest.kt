package studio.otherstuff.ambulando.core.browser

import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class NappletNetworkTest {
    @Test fun expiryCancelsStalledHttpAndAllowsLaterRecovery() {
        mockwebserver3.MockWebServer().use { server ->
            server.start()
            server.enqueue(mockwebserver3.MockResponse.Builder().body("late")
                .bodyDelay(3, java.util.concurrent.TimeUnit.SECONDS).build())
            server.enqueue(mockwebserver3.MockResponse.Builder().body("fresh").build())
            val client = okhttp3.OkHttpClient()
            fun call() = client.newCall(okhttp3.Request.Builder().url(server.url("/")).build())
            val expired = call()
            NappletNetwork.limitToGrant(expired, System.currentTimeMillis())
            assertTrue(expired.isCanceled())
            val slow = call()
            NappletNetwork.limitToGrant(slow, System.currentTimeMillis() + 700)
            assertThrows(java.io.IOException::class.java) {
                slow.execute().use { it.body.string() }
            }
            assertTrue(slow.isCanceled())
            assertEquals(1, server.requestCount)
            val fresh = call()
            NappletNetwork.limitToGrant(fresh, Long.MAX_VALUE)
            assertFalse(fresh.timeout().hasDeadline())
            fresh.execute().use { assertEquals("fresh", it.body.string()) }
        }
    }

    @Test fun expiryAndDenial() {
        val now = 1000L
        for (days in listOf(1,7)) {
            val until = now + days * NappletNetwork.DAY
            assertEquals(true, NappletNetwork.decision(until, until - 1))
            assertNull(NappletNetwork.decision(until, until))
        }
        assertNull(NappletNetwork.decision(0))
        assertEquals(false, NappletNetwork.decision(-1))
        assertEquals(true, NappletNetwork.decision(Long.MAX_VALUE))
    }

    @Test fun onlyPublicCredentialFreeGets() {
        val request = NappletNetwork.request("https://example.com/prices?currency=USD")
        assertEquals("GET", request.method)
        assertEquals(setOf("User-Agent"), request.headers.names())
        assertEquals("Ambulando-Android/1.0 (Napplet HTTPS)", request.header("User-Agent"))
        for (url in listOf("http://example.com", "file:///etc", "https://alice:pw@example.com",
            "https://example.com:444", "https://a.local/", "https://localhost", "https://127.0.0.1", "https://[::1]", "https://a.com#fragment",
            "https://a.com/".padEnd(4097,'x'))) {
            assertTrue(url, runCatching { NappletNetwork.request(url) }.isFailure)
        }
        for (ip in listOf("127.0.0.1","10.0.0.1","172.16.1.2","192.168.1.1","100.64.0.1",
            "169.254.169.254","0.0.0.0","224.0.0.1","::1","fc00::1","fe80::1")) {
            assertFalse(ip, SiteFetch.external(InetAddress.getByName(ip)))
        }
        assertTrue(SiteFetch.external(InetAddress.getByName("8.8.8.8")))
        assertThrows(IllegalStateException::class.java) {
            NappletNetwork.get(1, "https://example.com") { false }
        }
    }
}
