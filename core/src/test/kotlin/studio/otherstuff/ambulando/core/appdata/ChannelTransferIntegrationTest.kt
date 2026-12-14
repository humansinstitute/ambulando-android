package studio.otherstuff.ambulando.core.appdata

import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.*

class ChannelTransferIntegrationTest {
    @Test fun directUploadRenewsExpiredTicketAndSendsOnlyChecksummedFileSlices()=runBlocking {
        val origin=TowerOrigin(Fixtures.ORIGIN)
        val boundary=WorkspaceBoundary(origin.url,TestKeys.NPUB,Fixtures.APP_NPUB,Fixtures.WORKSPACE_ID)
        val channel=Fixtures.CHANNEL_1
        val base=origin.url+TowerAPI.base(boundary.workspaceId)+"/channels/$channel/objects"
        val mutation=UUID.randomUUID().toString()
        val id=UUID.randomUUID().toString()
        val source=File.createTempFile("channel-transfer-", ".bin")
        val provider=MockWebServer()
        try {
            provider.start()
            for(code in listOf(403,200,200)) provider.enqueue(MockResponse.Builder().code(code).build())
            val routed=OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
                val request=chain.request()
                check(request.url.host=="provider.example")
                val local=request.url.newBuilder().scheme("http").host(provider.hostName).port(provider.port).build()
                chain.proceed(request.newBuilder().url(local).build())
            }.build()
            source.outputStream().use { out ->
                repeat(128) { index -> out.write(ByteArray(65536) { index.toByte() }) }
                out.write(byteArrayOf(1,2,3))
            }
            val digest=Sha256Hex.ofFile(source)
            val control=object:HttpTransport {
                override suspend fun send(request:HttpRequest):HttpResponse {
                    val proof=decodeAuthorization(request)
                    assertTrue(SignatureVerifier.verify(proof))
                    assertTrue(proof.tags.contains(listOf("u",request.url)))
                    assertEquals(boundary.appNpub,request.header(TowerClient.APP_NPUB_HEADER))
                    val body=request.body?.let {
                        assertTrue(proof.tags.contains(listOf("payload",Sha256Hex.of(it))))
                        parseJsonObject(it,"request")
                    }
                    fun ok(row:JsonObject)=HttpResponse(200,row.toString().toByteArray())
                    fun status(complete:Boolean=false)=ok(jsonObjectOf("object_id" to id,"state" to if(complete) "completed" else "uploading",
                        "size_bytes" to source.length(),"sha256_hex" to digest,"part_bytes" to PART_BYTES,"max_bytes" to MAX_TRANSFER,
                        "completed_at" to if(complete) "2026-01-01T00:00:00Z" else null,"parts" to JsonArray(emptyList())))
                    return when(request.url) {
                        "$base/capabilities" -> ok(jsonObjectOf("features" to listOf(jsonObjectOf("id" to "app-resource-multipart.v1",
                            "version" to 1,"ready" to true,"part_bytes" to PART_BYTES,"max_bytes" to MAX_TRANSFER))))
                        "$base/multipart" -> {
                            assertEquals(mutation,body?.string("client_mutation_id"))
                            status()
                        }
                        "$base/multipart/$id" -> status()
                        "$base/multipart/$id/parts" -> {
                            val checksum=Base64.getEncoder().encodeToString(Hex.decode(body!!.string("sha256_hex")!!))
                            val number=body.getValue("part_number").jsonPrimitive.int
                            ok(jsonObjectOf("headers" to jsonObjectOf("x-amz-checksum-sha256" to checksum),
                                "url" to "https://provider.example/part/$number"))
                        }
                        "$base/multipart/$id/complete" -> {
                            assertEquals(digest,body?.string("sha256_hex"))
                            assertEquals(3,provider.requestCount)
                            status(true)
                        }
                        else -> error("Unexpected route")
                    }
                }
            }
            val client=TowerClient(origin,BoundaryGuardTransport(control,boundary),makeIdentity())
            val transfers=WorkspaceTransfers(boundary,client,routed) {}
            assertEquals(id,transfers.uploadFile(channel,mutation,source,"clip.mp4","video/mp4",digest))
            val sizes=mutableSetOf<Int>()
            repeat(3) {
                val request=provider.takeRequest(5,TimeUnit.SECONDS)!!
                assertEquals("PUT",request.method)
                assertNull(request.headers["Authorization"])
                assertNull(request.headers["Cookie"])
                assertNull(request.headers[TowerClient.APP_NPUB_HEADER])
                val bytes=request.body!!.toByteArray()
                assertEquals(bytes.size.toString(),request.headers["Content-Length"])
                assertEquals(Base64.getEncoder().encodeToString(Sha256Hex.digest(bytes)),request.headers["x-amz-checksum-sha256"])
                if(bytes.size==3) assertArrayEquals(byteArrayOf(1,2,3),bytes)
                else assertEquals(127.toByte(),bytes.last())
                sizes.add(bytes.size)
            }
            assertEquals(setOf(PART_BYTES,3),sizes)
        } finally { provider.close(); source.delete() }
    }
}
