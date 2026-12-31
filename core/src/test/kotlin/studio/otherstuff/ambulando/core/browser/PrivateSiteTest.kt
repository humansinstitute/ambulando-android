package studio.otherstuff.ambulando.core.browser

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test

class PrivateSiteTest {
    private val manifest = SiteManifest(1,"Garden","garden.ambulando",listOf("https://api.example.org"))
    private fun archive(extra: Boolean = false): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            fun member(name: String, value: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(value.toByteArray())
                zip.closeEntry()
            }
            member("index.html","<html>Hello</html>")
            member("nsite.json","""{"version":1,"name":"Garden","alias":"garden.ambulando","origins":["https://api.example.org"]}""")
            if (extra) member("../outside","x")
        }
        return bytes.toByteArray()
    }

    @Test fun packageIntegrity() {
        val data = archive()
        fun parse(bytes: ByteArray) = PrivateSite.verify(bytes,bytes.size.toLong(),siteHash(bytes))
        assertEquals(manifest,parse(data).manifest)
        assertThrows(Exception::class.java) { PrivateSite.verify(data,data.size.toLong(),"0".repeat(64)) }
        assertThrows(Exception::class.java) { parse(data + 0.toByte()) }
        assertThrows(Exception::class.java) { parse(archive(true)) }
        for (index in listOf(0,6,30,43,data.lastIndex-5)) {
            val damaged = data.clone()
            damaged[index] = (damaged[index].toInt() xor 1).toByte()
            assertThrows(Exception::class.java) { parse(damaged) }
        }
    }

    @Test fun offlineCompatibility() {
        val path = System.getenv("PRIVATE_OFFLINE_ZIP") ?: return
        val file = File(path)
        val pkg = PrivateSite.verify(file.readBytes(),file.length(),"5526374af353b51d5eef4b8184600f74a402060a84a27d483119d6906ea8ad4c")
        assertTrue(pkg.manifest.origins.isEmpty())
        assertEquals("muster.ambulando",pkg.manifest.alias)
    }

    @Test fun optInReadOnlyDiscovery() {
        val path = System.getenv("PRIVATE_DISCOVERY_ZIP") ?: return
        val file = File(path)
        val pkg = PrivateSite.verify(file.readBytes(),file.length(),System.getenv("PRIVATE_DISCOVERY_HASH"))
        val origin = pkg.manifest.origins.first()
        require(origin == System.getenv("PRIVATE_DISCOVERY_ORIGIN"))
        val request = SiteRequest(1,"$origin/.well-known/nstack.json","GET",emptyMap(),null)
        val result = SiteFetch.execute(pkg.manifest,request) { true }
        assertEquals(200,result.status)
        val json = java.util.Base64.getDecoder().decode(result.body).decodeToString()
        assertTrue(kotlinx.serialization.json.Json.parseToJsonElement(json) is kotlinx.serialization.json.JsonObject)
    }

    @Test fun networkBoundaries() {
        val request = SiteRequest(1,"https://api.example.org/hello","GET",emptyMap(),null)
        assertEquals(request.url,SiteFetch.build(manifest,request).url.toString())
        for (url in listOf("http://api.example.org","https://api.example.org.attacker.org","https://api.example.org@evil.invalid",
            "https://api.example.org:8443/","https://api.example.org/#token","file:///etc/hosts")) {
            assertFalse(manifest.permits(url))
        }
        for (name in listOf("Cookie","Host","Proxy-Authorization","Transfer-Encoding","Origin")) {
            assertThrows(Exception::class.java) { SiteFetch.build(manifest,request.copy(headers=mapOf(name to "x"))) }
        }
        for (ip in listOf("0.0.0.0","127.0.0.1","10.0.0.1","169.254.169.254","100.100.100.200","192.168.1.1","::1","224.0.0.1")) {
            assertFalse(SiteFetch.external(InetAddress.getByName(ip)))
        }
        assertTrue(SiteFetch.external(InetAddress.getByName("1.1.1.1")))
    }
}
