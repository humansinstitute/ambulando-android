package studio.otherstuff.ambulando.core.e1

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.crypto.IdentityService
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.support.MemorySecretStore
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.transport.*

/** Explicitly opt in with a fresh disposable pilot invitation, never a user's link. */
class E1HostedTest {
    @Test fun syntheticOfflineInviter() {
        val path = System.getenv("E1_DISPOSABLE_INVITE")
        assumeTrue(path != null)
        val file = File(path!!)
        val origin = requireNotNull(System.getenv("E1_PILOT_ORIGIN"))
        val app = requireNotNull(System.getenv("E1_PILOT_APP"))
        val identityFile = File.createTempFile("pilot", ".vault", file.parentFile).also { it.delete() }
        val signer = IdentityService(identityFile, MemorySecretStore())
        val client = TowerClient(TowerOrigin(origin), OkHttpTransport(), signer)
        try {
            runBlocking {
                val actor = NostrKeys.publicKeyHex(signer.createIdentity(TestKeys.PIN).npub!!)!!
                E1Invite.parse(file.readText().trim(), client.origin.url).use { invite ->
                    val bytes = invite.redeem(client, actor, app, System.currentTimeMillis()/1000)
                    val response = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
                    println("Redeemed, batches " + response.getValue("grant_events").jsonArray.size)
                    invite.verifyJoin(response, actor, System.currentTimeMillis()/1000, null).use { joined ->
                        println("Verified epochs " + joined.keys.keys)
                        val root = "/api/v4/flightdeck-pg/workspaces/${invite.workspace}"
                        suspend fun list(path: String, name: String): List<JsonObject> {
                            val json = Json.parseToJsonElement(client.request(path = root + path, appNpub = app).decodeToString()).jsonObject
                            return json.getValue(name).jsonArray.map { it.jsonObject }.also { rows ->
                                println("$name count " + rows.size)
                            }
                        }
                        val scopes = list("/scopes", "scopes")
                        check(scopes.isNotEmpty())
                        for (scope in scopes.take(3)) {
                            val id = scope.getValue("id").jsonPrimitive.content
                            require(uuid4.matches(id))
                            val channels = list("/scopes/$id/channels", "channels")
                            for (channel in channels.take(3)) {
                                val cid = channel.getValue("id").jsonPrimitive.content
                                require(uuid4.matches(cid))
                                for (kind in listOf("messages", "tasks", "docs")) {
                                    list("/channels/$cid/$kind", kind)
                                }
                            }
                        }
                    }
                }
            }
        } finally { identityFile.delete() }
    }
}
