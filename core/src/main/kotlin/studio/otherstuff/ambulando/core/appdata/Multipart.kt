package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.Hex
import studio.otherstuff.ambulando.core.transport.*
import java.io.*
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

const val PART_BYTES = 8 * 1024 * 1024
const val MAX_TRANSFER = 5L * 1024 * 1024 * 1024

data class TransferProgress(val name:String, val total:Long, val confirmed:Long=0, val speed:Long=0, val phase:String="Checking")
class TransferPanel {
    val rows = MutableStateFlow<Map<String,TransferProgress>>(emptyMap())
    var started:()->Unit={}
    val wifiOnly=MutableStateFlow(false)
    var saveWifi:(Boolean)->Unit={}
    var onWifi:()->Boolean={true}
    var paused:(String)->Boolean={false}
    var savePause:(String,Boolean)->Unit={_,_->}
    private val commands = MutableStateFlow<Map<String,String>>(emptyMap())
    fun command(id:String, action:String) {
        savePause(id,action=="Pause")
        commands.update { it + (id to action) }
        phase(id,action)
    }
    private fun phase(id:String,value:String) {
        rows.update { map -> map[id]?.let { map+(id to it.copy(phase=value,speed=0)) } ?: map }
    }
    internal suspend fun checkpoint(id:String) {
        currentCoroutineContext().ensureActive()
        while(true) {
            if(commands.value[id]=="Cancel") throw TransferCancelled()
            val waiting=when {
                paused(id) || commands.value[id]=="Pause" -> "Paused"
                wifiOnly.value && !onWifi() -> "Waiting for Wi-Fi"
                else -> return
            }
            phase(id,waiting)
            delay(500)
        }
    }
    internal fun clear(id:String) {
        rows.update { it-id }
        commands.update { it-id }
    }
}
internal class TransferCancelled: IOException("Transfer cancelled")

suspend fun stageTransfer(input:InputStream, file:File, limit:Long=MAX_TRANSFER):String {
    val digest=MessageDigest.getInstance("SHA-256")
    val buffer=ByteArray(128*1024)
    var count=0L
    try {
        file.outputStream().use { out ->
            while(true) {
                currentCoroutineContext().ensureActive()
                val n=input.read(buffer)
                if(n<0) break
                count+=n
                require(count<=limit) {"File exceeds transfer limit"}
                out.write(buffer,0,n)
                digest.update(buffer,0,n)
            }
            out.fd.sync()
        }
        return Hex.encode(digest.digest())
    } catch(e:Throwable) { file.delete(); throw e }
}

internal interface MultipartRemote {
    suspend fun request(method:String, suffix:String, body:JsonObject?=null):JsonObject
    suspend fun put(ticket:JsonObject, file:File, offset:Long, size:Int, hash:String)
}

private val files=Semaphore(3)
private val parts=Semaphore(3)
private fun JsonObject.number(key:String)=get(key)?.jsonPrimitive?.longOrNull
private suspend fun File.hashRange(offset:Long,size:Long):String {
    val digest=MessageDigest.getInstance("SHA-256")
    RandomAccessFile(this,"r").use { f ->
        f.seek(offset)
        val buffer=ByteArray(128*1024)
        var left=size
        while(left>0) {
            currentCoroutineContext().ensureActive()
            val n=minOf(left,buffer.size.toLong()).toInt()
            f.readFully(buffer,0,n)
            digest.update(buffer,0,n)
            left-=n
        }
    }
    return Hex.encode(digest.digest())
}

/** Replay the same mutation after a crash. Only the provider's reconciled list counts on restart. */
internal suspend fun MultipartRemote.upload(file:File, identity:JsonObject, panel:TransferPanel):JsonObject = withContext(Dispatchers.IO) {
    val id=requireNotNull(identity.string("client_mutation_id"))
    val total=requireNotNull(identity.number("size_bytes"))
    val hash=requireNotNull(identity.string("sha256_hex"))
    require(total in 1..MAX_TRANSFER && file.length()==total)
    val progress=TransferProgress(requireNotNull(identity.string("file_name")),total)
    panel.rows.update { it+(id to progress) }
    var session:String?=null
    try {
        panel.started()
        files.withPermit {
            panel.checkpoint(id)
            require(file.hashRange(0,total)==hash) { "Source changed" }
            panel.checkpoint(id)
            val start=request("POST","",identity)
            val key=TowerAPI.uuid(requireNotNull(start.string("object_id")))
            session="/$key"
            var state=request("GET","/$key")
            fun validate(row:JsonObject) {
                require(row.string("object_id")==key && row.number("part_bytes")==PART_BYTES.toLong() &&
                    total <= requireNotNull(row.number("max_bytes")) && row.number("size_bytes")==total && row.string("sha256_hex")==hash)
            }
            validate(state)
            if(state.string("state")=="uploading") {
                val count=((total+PART_BYTES-1)/PART_BYTES).toInt()
                val saved=state.getValue("parts").jsonArray.map { it.jsonObject }
                val present=saved.associateBy { it.number("part_number") }
                require(present.size==saved.size && present.keys.all { it!=null && it in 1..count.toLong() })
                val confirmed=AtomicLong()
                val sent=AtomicLong()
                val time=System.nanoTime()
                fun report() {
                    panel.rows.update { it+(id to progress.copy(confirmed=confirmed.get(),phase="Uploading",
                        speed=sent.get()*1000/maxOf(1,(System.nanoTime()-time)/1_000_000))) }
                }
                // The first sign request allocates a provider upload under a server lease.
                // Serialize ticket issuance per session, leave disk reads and PUTs parallel.
                val tickets=Mutex()
                coroutineScope {
                    repeat(3) { lane -> launch {
                        for(i in lane until count step 3) parts.withPermit {
                            panel.checkpoint(id)
                            val offset=i.toLong()*PART_BYTES
                            val n=minOf(total-offset,PART_BYTES.toLong()).toInt()
                            val sha=file.hashRange(offset,n.toLong())
                            val old=present[i+1L]
                            if(old!=null) require(old.number("size_bytes")==n.toLong() && old.string("sha256_hex")==sha) {"Part mismatch"}
                            else {
                                val body=jsonObjectOf("part_number" to i+1,"size_bytes" to n,"sha256_hex" to sha)
                                suspend fun send() {
                                    panel.checkpoint(id)
                                    val ticket=tickets.withLock { request("POST","/$key/parts",body) }
                                    panel.checkpoint(id)
                                    put(ticket,file,offset,n,sha)
                                }
                                try { send() } catch(e:ExpiredTicket) { send() }
                                sent.addAndGet(n.toLong())
                            }
                            confirmed.addAndGet(n.toLong())
                            report()
                        }
                    } }
                }
            }
            val finish=jsonObjectOf("size_bytes" to total,"sha256_hex" to hash)
            var attempts=0
            while(state.string("state") in listOf("uploading","verifying")) {
                panel.checkpoint(id)
                panel.rows.update { it+(id to progress.copy(confirmed=total,phase="Verifying")) }
                if(attempts++>0) delay(2000)
                if(attempts>60) throw IOException("Verification pending")
                state=request("POST","/$key/complete",finish)
                validate(state)
            }
            require(state.string("state")=="completed" && state.string("completed_at")!=null) {"Upload unavailable"}
            state
        }
    } catch(e:TransferCancelled) {
        // A failed abort cannot turn user cancellation into an automatic upload retry.
        // NStack expires abandoned sessions if the actor no longer has access.
        session?.let {
            try { request("DELETE",it) }
            catch(cancel:CancellationException) { throw cancel }
            catch(_:Exception) { /* Best effort after revocation or disconnect. */ }
        }
        throw e
    } finally { panel.clear(id) }
}
internal class ExpiredTicket:IOException()

internal fun checkRange(response:HttpResponse,start:Long,end:Long,total:Long) {
    require(response.status==206 && response.header("Content-Range")=="bytes $start-$end/$total" &&
        response.body.size.toLong()==end-start+1) { "Invalid media range" }
}

/** One window per playback. Callers serialize reads. */
class TransferWindow internal constructor(val size:Long,private val fetch:suspend (Long,Long)->HttpResponse) {
    private var start=0L
    private var data=ByteArray(0)
    suspend fun read(position:Long,buffer:ByteArray,offset:Int,count:Int):Int {
        require(position>=0 && offset>=0 && count>=0 && offset<=buffer.size-count)
        if(count==0) return 0
        if(position>=size) return -1
        if(position !in start until start+data.size) {
            val end=minOf(size,position+1_048_576)-1
            val result=fetch(position,end)
            checkRange(result,position,end,size)
            data=result.body
            start=position
        }
        val index=(position-start).toInt()
        val length=minOf(count,data.size-index)
        data.copyInto(buffer,offset,index,index+length)
        return length
    }
}

/** Snapshot only immutable full parts during capture. A stopped, confirmed file alone
 * may seal a short last part and enter verification. Replay also handles lost replies. */
internal suspend fun MultipartRemote.recording(
    file: File, mutation: String, panel: TransferPanel, finalHash: String?,
    session: suspend (String) -> Unit = {}, confirmed: suspend (Long) -> Unit = {},
): String = withContext(Dispatchers.IO) {
    val finishing = finalHash != null
    val length = file.length()
    // ADTS frame length is 13 bits. Keep a frame behind the writer so even
    // trimming a torn tail after a crash cannot invalidate an uploaded part.
    val total = if (finishing) length else (length - 8192) / PART_BYTES * PART_BYTES
    require(total in 1..MAX_TRANSFER)
    suspend fun checkpoint() {
        currentCoroutineContext().ensureActive()
        check(!panel.wifiOnly.value || panel.onWifi()) { "Waiting for Wi-Fi. Retry when connected." }
    }
    checkpoint()
    val created = request("POST", "", recordingIdentity(mutation))
    val key = TowerAPI.uuid(requireNotNull(created.string("object_id")))
    session(key)
    var state = request("GET", "/$key")
    fun validate() {
        if (state.string("state") == "expired") throw TowerError.Http(410, "expired", "recording")
        require(state.string("object_id") == key && state.number("part_bytes") == PART_BYTES.toLong() &&
            total <= requireNotNull(state.number("max_bytes")))
        if (state.string("state") != "uploading") {
            require(finishing && state.number("size_bytes") == total && state.string("sha256_hex") == finalHash)
        }
    }
    validate()
    if (state.string("state") == "uploading") {
        val count = (total + PART_BYTES - 1) / PART_BYTES
        val receipts = state.getValue("parts").jsonArray.map { it.jsonObject }
        val saved = receipts.associateBy { it.number("part_number") }
        require(saved.size == receipts.size && saved.keys.all { it != null && it in 1..count })
        for (number in 1..count) {
            checkpoint()
            val offset = (number - 1) * PART_BYTES
            val size = minOf(total - offset, PART_BYTES.toLong())
            val hash = file.hashRange(offset, size)
            val old = saved[number]
            if (old != null) {
                require(old.number("size_bytes") == size && old.string("sha256_hex") == hash) { "Recording part changed" }
            } else parts.withPermit {
                val body = jsonObjectOf("part_number" to number, "size_bytes" to size, "sha256_hex" to hash)
                suspend fun send() {
                    checkpoint()
                    val ticket = request("POST", "/$key/parts", body)
                    checkpoint()
                    put(ticket, file, offset, size.toInt(), hash)
                }
                try { send() } catch (_: ExpiredTicket) { send() }
            }
            confirmed(offset + size)
        }
        if (!finishing) return@withContext key
    }
    val finish = jsonObjectOf("size_bytes" to total, "sha256_hex" to finalHash)
    var attempts = 0
    while (state.string("state") in listOf("uploading", "verifying")) {
        checkpoint()
        check(finishing && file.length() == total && attempts < 60)
        if (attempts++ > 0) delay(2000)
        state = request("POST", "/$key/complete", finish)
        validate()
    }
    require(state.string("state") == "completed" && state.string("completed_at") != null)
    key
}

internal fun recordingIdentity(mutation: String) = jsonObjectOf(
    "client_mutation_id" to TowerAPI.uuid(mutation), "file_name" to "Voice-$mutation.aac",
    "content_type" to "audio/aac", "size_bytes" to null, "sha256_hex" to null,
)
