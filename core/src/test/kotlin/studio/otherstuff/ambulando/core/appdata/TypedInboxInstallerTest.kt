package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.jsonObjectOf
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import java.net.URI

/** A synthetic typed workspace's App Data routes; the approval gate and exact-content binding are what is under test. */
class TypedInboxInstallerTest {
    private val pkg = TypedInboxPackage.bundled()
    private val profile = pkg.profiles.single()
    private val workspace = "00000000-0000-4000-8000-000000000001"
    private val app = TestKeys.syntheticNpub(0x33)
    private val secret = TestKeys.SECRET_HEX.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private inner class Host(var installedVersion: Long = 2, var installedSha: String = profile.base.sha256!!) : HttpTransport {
        var corrupt = false
        val calls = mutableListOf<String>(); val headers = mutableListOf<Map<String, String>>()
        private fun reply(status: Int, o: JsonObject) = HttpResponse(status, o.toString().toByteArray())
        private fun table(name: String, active: Boolean = true) = mapOf("name" to name, "profile" to "MR", "binding" to mapOf("state" to if (active) "active" else "missing", "verified" to active))
        override suspend fun send(request: HttpRequest): HttpResponse {
            val path = URI(request.url).path.substringAfter("/apps/$app/"); calls += "${request.method} $path"; headers += request.headers
            when {
                request.method == "GET" && path == "capabilities" -> {
                    val reader = request.headers[TypedInboxInstaller.PROFILE_HEADER]?.toLong()
                    val selected = (reader ?: installedVersion).toString()
                    val tables = if (reader != null && reader >= profile.version && installedVersion >= profile.version) pkg.tables.map { table(it) } else listOf(table("resource_view_states"))
                    return reply(200, jsonObjectOf("contract" to "app-data-v5", "app_slug" to "ambulando",
                        "manifest_version" to selected, "read_profile" to mapOf("verified" to true, "version" to selected),
                        "storage_manifest_version" to installedVersion.toString(), "storage_manifest_sha256" to installedSha, "manifest_sha256" to if (corrupt) "wrong" else if (reader == profile.version) profile.sha256 else installedSha, "ready" to true, "tables" to tables))
                }
            }
            error("unexpected $path")
        }
    }

    private fun installer(host: Host) = TypedInboxInstaller(TowerClient(TowerOrigin("https://typed.example"), host, EventSigner { NostrKeys.sign(it, secret) }), workspace, app, pkg)

    @Test fun readingStateNeverWritesAndOffersTheReviewedProfileOverTheInstalledBase() = runBlocking {
        val host = Host(); val state = installer(host).state()
        assertEquals(TypedInboxState.NeedsApproval(profile), state)
        assertTrue(host.calls.all { it.startsWith("GET") })
    }

    @Test fun approvalRoutesAreNotReachableFromTheClientTransport() = runBlocking {
        val client = TowerClient(TowerOrigin("https://typed.example"), Host(), EventSigner { NostrKeys.sign(it, secret) })
        for (path in listOf("manifest", "manifest/approve", "registration")) {
            try { client.exchange("PUT", "/api/v5/workspaces/$workspace/apps/$app/$path", null, ByteArray(2)); fail(path) } catch (_: studio.otherstuff.ambulando.core.transport.TowerError.UnsafePath) { }
        }
    }

    @Test fun aWorkspaceAfterManagerApprovalReadsAsReadyOnlyWhenTheInboxTablesAreVerified() = runBlocking {
        val host = Host(installedVersion = 3, installedSha = profile.sha256)
        assertEquals(TypedInboxState.Ready(3), installer(host).state())
        assertEquals(profile.version.toString(), host.headers.last()[TypedInboxInstaller.PROFILE_HEADER])
    }

    @Test fun anInstalledStateWithoutAReviewedExtensionIsUnsupportedNotGuessed() = runBlocking {
        assertEquals(TypedInboxState.Unsupported(1, "a".repeat(64)), installer(Host(installedVersion = 1, installedSha = "a".repeat(64))).state())
    }


    @Test fun verifiedInboxThreeReadsOnStorageFive() = runBlocking {
        val chief = TypedChiefOfStaffPackage.bundled()
        val storage = chief.profiles.single { it.version == 5L }
        val host = Host(storage.version, storage.sha256)
        val client = TowerClient(TowerOrigin("https://typed.example"), host, EventSigner { NostrKeys.sign(it, secret) })
        val reader = TypedInboxInstaller(client, workspace, app, pkg, chief.inboxSuccessors)
        assertEquals(TypedInboxState.Ready(3), reader.state())
        assertEquals("3", host.headers.last()[TypedInboxInstaller.PROFILE_HEADER])
        host.corrupt = true
        assertTrue(reader.state() is TypedInboxState.Unavailable)
        host.installedSha = profile.sha256
        assertTrue(reader.state() is TypedInboxState.Unsupported)
    }

    @Test fun refusesWrongReadHashDespiteActiveBindings() = runBlocking {
        val host = Host(3, profile.sha256).apply { corrupt = true }
        assertTrue(installer(host).state() is TypedInboxState.Unavailable)
    }
}
