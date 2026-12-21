package studio.otherstuff.ambulando.app


import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.nostr.*
import java.io.File
import java.io.InputStream
import java.util.Base64

private val assetsClient by lazy { OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build() }

private const val MAX_THUMBNAIL_BYTES = 5 * 1024 * 1024

internal fun readThumbnail(input: InputStream): ByteArray = input.use { stream ->
    val bytes = ByteArray(MAX_THUMBNAIL_BYTES)
    var size = 0
    while (size < bytes.size) {
        val count = stream.read(bytes, size, bytes.size - size)
        if (count < 0) break
        require(count > 0)
        size += count
    }
    require(size > 0)
    if (size == bytes.size) {
        require(stream.read() == -1) // Probe one byte beyond the limit.
        bytes
    } else {
        bytes.copyOf(size)
    }
}

@Composable internal fun ThumbnailUpload(model: AppModel, done: (String) -> Unit) {
    val context = LocalContext.current
    val runtime = model.active ?: return
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scope.launch {
            status="Uploading…"
            try {
                val url=withContext(Dispatchers.IO) {
                    val resolver=context.contentResolver
                    val type=requireNotNull(resolver.getType(uri))
                    require(type in setOf("image/jpeg","image/png","image/webp"))
                    val bytes=readThumbnail(requireNotNull(resolver.openInputStream(uri)))
                    val options=android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds=true }
                    android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.size,options)
                    require(options.outMimeType==type && options.outWidth in 1..4096 && options.outHeight in 1..4096)
                    val hash=Sha256Hex.of(bytes)
                    val host="blossom.primal.net"
                    val tags=listOf(listOf("t","upload"),listOf("x",hash),listOf("server",host),listOf("expiration",(System.currentTimeMillis()/1000+120).toString()))
                    val hex=requireNotNull(NostrKeys.publicKeyHex(runtime.connection.signerNpub))
                    check(model.active===runtime && !model.viewLocked)
                    val event=model.identity.signUnlockedFor(hex,NostrEventTemplate(24242,tags,"Upload app thumbnail"))
                    val auth=Base64.getEncoder().encodeToString(Json.encodeToString(event).toByteArray())
                    val request=Request.Builder().url("https://$host/upload").header("Authorization","Nostr $auth").put(bytes.toRequestBody(type.toMediaType())).build()
                    ensureActive()
                    check(model.active===runtime && !model.viewLocked)
                    assetsClient.newCall(request).execute().use { response ->
                        check(response.isSuccessful)
                        val body=Json.parseToJsonElement(response.peekBody(65536).string()).jsonObject
                        require(body["sha256"]==JsonPrimitive(hash))
                        val result=appAddress(body.getValue("url").jsonPrimitive.content)
                        require(result.startsWith("https://$host/$hash"))
                        result
                    }
                }
                status=""; done(url)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { status="Could not upload. Use a PNG, JPEG or WebP up to 5 MB." }
        }
    }
    TextButton(onClick={confirm=true}) { Text("Upload to Blossom") }
    if (status.isNotEmpty()) Text(status)
    if (confirm) AlertDialog(onDismissRequest={confirm=false},title={Text("Upload a public image?")},
        text={Text("The original image and its metadata will be public on blossom.primal.net. Clearing your thumbnail won’t delete it.")},
        confirmButton={TextButton(onClick={confirm=false;picker.launch("image/*")}) { Text("Choose image") }},
        dismissButton={TextButton(onClick={confirm=false}) { Text("Cancel") }})
}

internal class Marketplace(val releases: List<AppRelease>, private val directory: File, private val scope: CoroutineScope) {
    var html by mutableStateOf<String?>(null)
    var error by mutableStateOf(false)
    private fun file(r: AppRelease)=File(directory,r.sha256)
    fun installed(def: AppDefinition)=releases.any { it.definition==def && file(it).isFile }
    fun open(def: AppDefinition) {
        scope.launch {
            try {
                html=withContext(Dispatchers.IO) {
                    val release=releases.single { it.definition==def }
                    val cached=file(release)
                    require(cached.length() in 1L..524288L)
                    release.verify(cached.readBytes())
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error=true }
        }
    }
    fun install(release: AppRelease, done: () -> Unit) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    require(release in releases && release.definition.permissions.isEmpty())
                    assetsClient.newCall(Request.Builder().url(release.url).build()).execute().use {
                        require(it.code==200 && it.request.url.toString()==release.url)
                        val bytes=it.peekBody(524289L).bytes()
                        release.verify(bytes)
                        ensureActive()
                        directory.mkdirs()
                        val temp=File.createTempFile("app",".tmp",directory)
                        try { temp.writeBytes(bytes); check(temp.renameTo(file(release))) } finally { temp.delete() }
                    }
                }
                done()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error=true }
        }
    }
}

@Composable internal fun rememberMarketplace(model: AppModel): Marketplace {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val owner=model.connection!!
    val market=remember(owner) {
        val pin="4d40c29976b0ea0e488ae9c002aaf22f867f31e9d6b9a3e8e535979d7300df4c"
        val list=runCatching { approvedApps(context.assets.open("apps-catalogue.json").use { it.readBytes() },pin) }.getOrDefault(emptyList())
        Marketplace(list,File(context.noBackupFilesDir,"apps/"+Sha256Hex.of((owner.origin+owner.signerNpub).toByteArray())),scope)
    }
    if (market.error) AlertDialog(onDismissRequest={market.error=false},title={Text("Verified release unavailable")},
        confirmButton={TextButton(onClick={market.error=false}) { Text("Done") }})
    market.html?.let { html ->
        Dialog(onDismissRequest={market.html=null}) {
            Surface { Column {
                TextButton(onClick={market.html=null}) { Text("Close") }
                // Inert text renderer with no browser, navigation, script engine or native bridge.
                Text(remember(html) { AnnotatedString.fromHtml(html) },
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()))
            } }
        }
    }
    return market
}
