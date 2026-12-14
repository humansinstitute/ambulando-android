package studio.otherstuff.ambulando.core.appdata

import java.io.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.transport.*

class MultipartTest {
    private class Server(val file:File):MultipartRemote {
        val id=UUID.randomUUID().toString()
        val identity=jsonObjectOf("client_mutation_id" to UUID.randomUUID().toString(),"file_name" to "test",
            "sha256_hex" to Sha256Hex.ofFile(file),"size_bytes" to file.length(),"content_type" to "application/octet-stream")
        val received=ConcurrentHashMap<Int,JsonObject>()
        val calls=AtomicInteger()
        var stopAt=Int.MAX_VALUE
        var state="uploading"
        var finalized=0
        var revoked=false
        var expire=false
        override suspend fun request(method:String,suffix:String,body:JsonObject?):JsonObject {
            if(revoked) throw TowerError.Http(403,null,null)
            if(suffix.endsWith("/parts")) return requireNotNull(body)
            if(method=="DELETE") state="aborted"
            if(suffix.endsWith("/complete")) {
                assertEquals((file.length()+PART_BYTES-1)/PART_BYTES,received.size.toLong())
                finalized++
                state="completed"
            }
            return JsonObject(identity+jsonObjectOf("object_id" to id,"state" to state,"part_bytes" to PART_BYTES,
                "max_bytes" to MAX_TRANSFER,"parts" to JsonArray(received.values.toList()),
                "completed_at" to if(state=="completed") "2026-01-01T00:00:00Z" else null))
        }
        override suspend fun put(ticket:JsonObject,file:File,offset:Long,size:Int,hash:String) {
            if(calls.incrementAndGet()>stopAt) throw IOException("Interrupted")
            if(expire) { expire=false; throw ExpiredTicket() }
            val part=ticket.getValue("part_number").jsonPrimitive.int
            assertEquals((part-1L)*PART_BYTES,offset)
            assertEquals(minOf(PART_BYTES.toLong(),file.length()-offset),size.toLong())
            assertEquals(hash,ticket.string("sha256_hex"))
            assertNull(received.putIfAbsent(part,ticket))
        }
    }
    private fun scenario(mib:Int=9, block:suspend (Server)->Unit)=runBlocking {
        val file=File.createTempFile("multipart-test-", ".bin")
        try {
            RandomAccessFile(file,"rw").use { it.setLength(mib*1024L*1024) }
            block(Server(file))
        } finally { assertTrue(file.delete()) }
    }
    @Test fun growingCaptureNeverSealsDraftAndResumesSequentially() = scenario(9) { server ->
        val mutation = UUID.randomUUID().toString()
        val remote = object : MultipartRemote by server {
            override suspend fun request(method: String, suffix: String, body: JsonObject?): JsonObject {
                if (suffix == "") {
                    assertEquals(JsonNull, body!!["size_bytes"])
                    assertEquals(JsonNull, body["sha256_hex"])
                    assertEquals("audio/aac", body.string("content_type"))
                }
                if (suffix.endsWith("/parts")) {
                    assertEquals(server.received.size + 1, body!!.getValue("part_number").jsonPrimitive.int)
                }
                val row = server.request(method, suffix, body)
                if (suffix.endsWith("/parts")) return row
                return JsonObject(row + if (server.state == "completed")
                    jsonObjectOf("size_bytes" to server.file.length(), "sha256_hex" to Sha256Hex.ofFile(server.file))
                    else jsonObjectOf("size_bytes" to null, "sha256_hex" to null))
            }
        }
        val panel = TransferPanel()
        var backed = 0L
        server.expire = true
        remote.recording(server.file, mutation, panel, null) { backed = it }
        assertEquals(PART_BYTES.toLong(), backed)
        RandomAccessFile(server.file, "rw").use { it.setLength(2L * PART_BYTES + 9000) }
        server.stopAt = server.calls.get()
        assertThrows(IOException::class.java) { runBlocking { remote.recording(server.file, mutation, panel, null) } }
        server.stopAt = Int.MAX_VALUE
        remote.recording(File(server.file.path), mutation, panel, null)
        assertEquals(2, server.received.size)
        assertEquals(0, server.finalized)
        RandomAccessFile(server.file, "rw").use { it.write(1) }
        assertTrue(runCatching { remote.recording(server.file, mutation, panel, null) }.isFailure)
        RandomAccessFile(server.file, "rw").use { it.write(0) }
        val hash = Sha256Hex.ofFile(server.file)
        repeat(2) { assertEquals(server.id, remote.recording(server.file, mutation, panel, hash)) }
        assertEquals(3, server.received.size)
        assertEquals(1, server.finalized)
    }

    @Test fun playbackSeeksBeyondTwoGiBAndRejectsIgnoredOrWrongRanges()=runBlocking {
        val size=MAX_TRANSFER
        val calls=mutableListOf<Long>()
        val window=TransferWindow(size) { start,end ->
            calls.add(start)
            HttpResponse(206,ByteArray((end-start+1).toInt()) { (start+it).toByte() },
                mapOf("Content-Range" to "bytes $start-$end/$size"))
        }
        val out=ByteArray(64)
        assertEquals(64,window.read(0,out,0,64))
        assertEquals(64,window.read(13,out,0,64))
        assertEquals(13.toByte(),out[0])
        assertEquals(4,window.read(size-4,out,0,64))
        assertEquals(-1,window.read(size,out,0,64))
        assertEquals(64,window.read(512,out,0,64))
        assertEquals(listOf(0L,size-4,512L),calls)
        for(status in listOf(200,206,403,416)) {
            val bad=TransferWindow(64) { _,_-> HttpResponse(status,ByteArray(64),mapOf("Content-Range" to "bytes 1-64/65")) }
            assertTrue(runCatching { bad.read(0,out,0,64) }.isFailure)
        }
    }

    @Test fun interrupted700MiBReopensAndReplaysWithoutDuplicatePartsOrPublication()=scenario(700) { server ->
        server.stopAt=12
        assertTrue(runCatching { server.upload(server.file,server.identity,TransferPanel()) }.exceptionOrNull() is IOException)
        assertTrue(server.received.isNotEmpty())
        server.stopAt=Int.MAX_VALUE
        repeat(2) { server.upload(File(server.file.path),server.identity,TransferPanel()) }
        assertEquals(88,server.received.size)
        assertEquals(1,server.finalized)
    }
    @Test fun tenConcurrentSourcesRenewExpiredTicketAndLeaveNoProgress()=scenario(1) { seed ->
        val panel=TransferPanel()
        coroutineScope {
            repeat(10) { launch {
                val server=Server(seed.file)
                server.expire=true
                server.upload(seed.file,server.identity,panel)
                assertEquals(2,server.calls.get())
            } }
        }
        assertTrue(panel.rows.value.isEmpty())
    }
    @Test fun revokedExpiredAndCorruptedSourcesFailClosed()=scenario { s ->
        s.revoked=true
        assertTrue(runCatching { s.upload(s.file,s.identity,TransferPanel()) }.exceptionOrNull() is TowerError.Http)
        s.revoked=false
        s.state="expired"
        assertTrue(runCatching { s.upload(s.file,s.identity,TransferPanel()) }.isFailure)
        s.state="uploading"
        RandomAccessFile(s.file,"rw").use { it.write(1) }
        assertTrue(runCatching { s.upload(s.file,s.identity,TransferPanel()) }.isFailure)
        assertEquals(0,s.calls.get())
        assertEquals(0,s.finalized)
    }
    @Test fun abortAfterSessionCreationAndCleanIncompleteStaging()=scenario { server ->
        val panel=TransferPanel()
        val remote=object:MultipartRemote by server {
            override suspend fun request(method:String,suffix:String,body:JsonObject?):JsonObject {
                val response=server.request(method,suffix,body)
                if(method=="GET") panel.command(server.identity.string("client_mutation_id")!!,"Cancel")
                return response
            }
        }
        assertTrue(runCatching { remote.upload(server.file,server.identity,panel) }.exceptionOrNull() is TransferCancelled)
        assertEquals("aborted",server.state)
        assertEquals(0,server.finalized)
        val stage=File.createTempFile("transfer-staging-", ".test")
        try {
            assertTrue(runCatching { stageTransfer(ByteArray(100).inputStream(),stage,99) }.isFailure)
            assertFalse(stage.exists())
        } finally { stage.delete() }
    }

    @Test fun pauseAndCancellationStopBeforeNetworkAndCleanProgress()=scenario { server ->
        val panel=TransferPanel()
        val id=server.identity.string("client_mutation_id")!!
        panel.command(id,"Pause")
        coroutineScope {
            val work=async { runCatching { server.upload(server.file,server.identity,panel) } }
            delay(100)
            assertFalse(work.isCompleted)
            panel.command(id,"Cancel")
            assertTrue(work.await().exceptionOrNull() is TransferCancelled)
        }
        assertTrue(panel.rows.value.isEmpty())
        assertEquals(0,server.calls.get())
    }
}
