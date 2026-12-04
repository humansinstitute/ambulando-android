package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.transport.*

/** Native HTML's existing exact sibling File/version/digest manifest, interpreted by Ambulando, not NStack. */
internal suspend fun FreshCoreDocumentClient.htmlAssets(html: String): Pair<List<JsonObject>,String?> = withContext(Dispatchers.IO) {
    val pattern = Regex("<script\\b[^>]*\\bid\\s*=\\s*[\"']wingman-artifact-assets[\"'][^>]*>([\\s\\S]*?)</script\\s*>",RegexOption.IGNORE_CASE)
    val matches = pattern.findAll(html).toList()
    if(matches.isEmpty()) return@withContext emptyList<JsonObject>() to null
    if(matches.size != 1) return@withContext emptyList<JsonObject>() to "multiple asset manifests"
    val manifest = parseJsonObjectOrNull(matches.single().groupValues[1].toByteArray())
        ?: return@withContext emptyList<JsonObject>() to "asset manifest is not valid JSON"
    val entries = manifest.objects("assets")
    if(flexibleLong(manifest["version"]) != 1L || entries == null || entries.size > 64) return@withContext emptyList<JsonObject>() to "invalid asset manifest"
    val names = mutableSetOf<String>()
    val uuid = Regex("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}")
    if(entries.any { e ->
        val name = e.string("name").orEmpty()
        !Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}").matches(name) || !names.add(name) ||
            !uuid.matches(e.string("file_id").orEmpty()) || !uuid.matches(e.string("version_id").orEmpty()) ||
            !Regex("[a-f0-9]{64}").matches(e.string("sha256").orEmpty())
    }) return@withContext emptyList<JsonObject>() to "invalid or duplicate asset entry"
    var total = 0L
    val assets = entries.map { e ->
        try {
            val fileId = e.string("file_id")!!; val versionId = e.string("version_id")!!
            val head = row("files",fileId)
            val version = row("file_versions",versionId)
            val size = flexibleLong(version["size_bytes"]) ?: throw TowerError.Malformed("asset size")
            val type = version.string("content_type")!!
            if(head.string("archived_at") != null || version.string("file_id") != fileId || version.string("sha256_hex") != e.string("sha256") ||
                size !in 1..8_388_608 || total+size > 33_554_432 || type !in setOf("image/png","image/jpeg","image/gif","image/webp","image/avif","image/svg+xml")) throw TowerError.Malformed("asset identity")
            // Actual byte fetch rechecks current ACL and provider integrity, independently of metadata permissions.
            val bytes = objectBytes("files",fileId,version.string("storage_object_id")!!,e.string("sha256")!!,size)
            if(Sha256Hex.of(bytes) != e.string("sha256")) throw DocumentBodyError.Integrity
            total += size
            JsonObject(e + jsonObjectOf("status" to "ready","size_bytes" to size,"content_type" to type))
        } catch(e: CancellationException) { throw e }
        catch(error: TowerError.Http) {
            if(error.status !in setOf(403,404)) throw error
            jsonObjectOf("name" to e.string("name"),"status" to "unavailable")
        } catch(_: TowerError.Malformed) { jsonObjectOf("name" to e.string("name"),"status" to "unavailable") }
    }
    assets to null
}

/** Exact version-owned nested asset bytes; use for exported/native file formats without changing object identities. */
suspend fun FreshCoreDocumentClient.fileAssetBytes(fileId: String, versionId: String, assetPath: String): ByteArray = withContext(Dispatchers.IO) {
    row("files",fileId)
    if(row("file_versions",versionId).string("file_id") != fileId) throw TowerError.Malformed("asset version parent")
    val assets = rows("file_assets","file_version_id",versionId)
    if(assets.any { it.string("file_id") != fileId }) throw TowerError.Malformed("asset file parent")
    val asset = assets.singleOrNull { it.string("asset_path") == assetPath } ?: throw TowerError.Http(404,"unavailable",null)
    objectBytes("files",fileId,asset.string("storage_object_id") ?: throw TowerError.Malformed("asset object"),
        asset.string("sha256_hex") ?: throw TowerError.Malformed("asset digest"),flexibleLong(asset["size_bytes"]) ?: throw TowerError.Malformed("asset size"))
}

/** Adding a nested asset publishes a NEW immutable File version; previously published asset sets never change. */
suspend fun FreshCoreDocumentClient.publishFileAsset(fileId: String, baseVersionId: String, assetPath: String, bytes: ByteArray,
    contentType: String, mutationId: String): String = withContext(Dispatchers.IO) {
    require(assetPath.isNotBlank() && assetPath.length <= 1024 && !assetPath.startsWith('/') && assetPath.split('/').none { it in setOf(".","..","") } && !assetPath.contains('\\'))
    val stored = putObject("files",fileId,bytes,contentType,assetPath.substringAfterLast('/').take(128),mutationId)
    fun stable(value: String) = java.util.UUID.nameUUIDFromBytes((boundary.id+"|asset-version|"+value).toByteArray()).toString()
    val versionId = stable("$fileId|$baseVersionId|$mutationId")
    transaction("asset:$mutationId",jsonObjectOf("file_id" to fileId,"base_version_id" to baseVersionId,"asset_path" to assetPath,
        "object_id" to stored.string("object_id"),"sha256_hex" to stored.string("sha256_hex"),"size_bytes" to stored["size_bytes"],"content_type" to contentType)) {
        val head = row("files",fileId)
        if(head.string("current_version_id") != baseVersionId) throw TowerError.Http(409,"stale_base_version",null)
        val base = row("file_versions",baseVersionId)
        if(base.string("file_id") != fileId) throw TowerError.Malformed("asset version parent")
        val prior = rows("file_assets","file_version_id",baseVersionId)
        require(prior.size < 64 && prior.none { it.string("asset_path") == assetPath })
        if(prior.any { it.string("file_id") != fileId }) throw TowerError.Malformed("asset parent")
        val version = JsonObject(base.filterKeys { it in setOf("file_id","display_name","storage_object_id","content_type","sha256_hex","size_bytes","metadata_json") } +
            jsonObjectOf("saved_row_version" to ((flexibleLong(base["saved_row_version"]) ?: throw TowerError.Malformed("asset base version"))+1)))
        val assets = prior + jsonObjectOf("file_id" to fileId,"asset_path" to assetPath,"storage_object_id" to stored.string("object_id"),
            "content_type" to contentType,"sha256_hex" to stored.string("sha256_hex"),"size_bytes" to stored["size_bytes"],"metadata_json" to "{}")
        listOf(rowOperation("file_versions",versionId,version,head.string("container_id"))) + assets.map { asset ->
            val path = asset.string("asset_path") ?: throw TowerError.Malformed("asset path")
            val data = JsonObject(asset.filterKeys { it in setOf("file_id","asset_path","storage_object_id","content_type","sha256_hex","size_bytes","metadata_json") } + ("file_version_id" to JsonPrimitive(versionId)))
            rowOperation("file_assets",stable("$versionId|$path"),data,head.string("container_id"))
        } + rowOperation("files",fileId,jsonObjectOf("current_version_id" to versionId),null,(flexibleLong(head["row_version"]) ?: throw TowerError.Malformed("asset head version")).toString())
    }
    versionId
}

/** Resolve version-owned images into the native sandbox's data-asset interface. Source/version bytes stay unchanged. */
internal suspend fun FreshCoreDocumentClient.inlineFileAssets(html: String,fileId: String,versionId: String,assets: List<JsonObject>): String {
    if(assets.isEmpty()) return html
    require(assets.size <= 64)
    var size = 0L
    val resolved = buildJsonObject {
        for(asset in assets) {
            val type = asset.string("content_type") ?: throw TowerError.Malformed("asset content type")
            require(type in setOf("image/png","image/jpeg","image/gif","image/webp","image/avif","image/svg+xml"))
            val path = asset.string("asset_path") ?: throw TowerError.Malformed("asset path")
            if(asset.string("file_id") != fileId || asset.string("file_version_id") != versionId) throw TowerError.Malformed("asset version binding")
            val bytes = objectBytes("files",fileId,asset.string("storage_object_id") ?: throw TowerError.Malformed("asset object"),
                asset.string("sha256_hex") ?: throw TowerError.Malformed("asset digest"),flexibleLong(asset["size_bytes"]) ?: throw TowerError.Malformed("asset size"))
            size += bytes.size; require(size <= 33_554_432)
            put(path,"data:$type;base64,"+java.util.Base64.getEncoder().encodeToString(bytes))
        }
    }.toString().replace("<","\\u003c")
    return html+"<script>(()=>{const urls=$resolved;Object.defineProperty(window,'wingmanAssets',{value:Object.freeze({url:n=>Object.hasOwn(urls,String(n))?urls[String(n)]:null,names:()=>Object.keys(urls)})});const apply=()=>{document.querySelectorAll('[data-asset],[data-asset-background]').forEach(el=>{const n=el.getAttribute('data-asset'),b=el.getAttribute('data-asset-background');if(n){const u=urls[n];if(u){if(el.namespaceURI==='http://www.w3.org/2000/svg')el.setAttribute('href',u);else el.setAttribute('src',u)}else el.removeAttribute('src');el.setAttribute('data-asset-state',u?'ready':'missing')}if(b){const u=urls[b];if(u)el.style.backgroundImage='url(\\\"'+u+'\\\")';el.setAttribute('data-asset-state',u?'ready':'missing')}})};apply();new MutationObserver(apply).observe(document.documentElement,{childList:true,subtree:true});document.dispatchEvent(new CustomEvent('wingman:assets-ready',{detail:{names:Object.keys(urls)}}))})();</script>"
}
