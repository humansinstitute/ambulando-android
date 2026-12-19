package studio.otherstuff.ambulando.core.browser

import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.serialization.Serializable
import okhttp3.*
import okhttp3.RequestBody.Companion.toRequestBody

@Serializable
data class SiteRequest(val id: Int, val url: String, val method: String, val headers: Map<String,String>, val body: String?)

@Serializable
data class SiteResponse(val id: Int, val status: Int, val headers: Map<String,String>, val body: String)

object SiteFetch {
    private const val limit = 8388608
    private val headers = setOf("accept","authorization","content-type","if-match","if-none-match","range","cache-control","prefer")
    internal fun external(ip: InetAddress): Boolean {
        if (ip !is Inet4Address || ip.isSiteLocalAddress || ip.isLinkLocalAddress || ip.isLoopbackAddress) return false
        val (a,b,c) = ip.address.map { it.toInt() and 255 }
        return a in 1..223 && !(a == 100 && b in 64..127) &&
            !(a == 192 && (b == 0 || b == 88 && c == 99)) &&
            !(a == 198 && (b in 18..19 || b == 51 && c == 100)) && !(a == 203 && b == 0 && c == 113)
    }

    fun build(site: SiteManifest, r: SiteRequest): Request {
        require(site.permits(r.url) && r.method in setOf("GET","HEAD","POST","PUT","PATCH","DELETE","OPTIONS"))
        val builder = Request.Builder().url(r.url)
        require(r.headers.size <= 64)
        r.headers.forEach { (name,value) ->
            require(name.lowercase() in headers || name.startsWith("x-",true))
            require(value.length <= 16384)
            builder.header(name,value)
        }
        val bytes = r.body?.let { Base64.getDecoder().decode(it) }
        require((bytes?.size ?: 0) <= limit)
        return builder.method(r.method,bytes?.toRequestBody() ?: if (r.method in setOf("POST","PUT","PATCH")) byteArrayOf().toRequestBody() else null).build()
    }

    fun execute(site: SiteManifest, r: SiteRequest, active: () -> Boolean): SiteResponse {
        return send(build(site,r), r.id, limit, active)
    }

    internal fun send(request: Request, id: Int, limit: Int, active: () -> Boolean, register: (Call) -> Unit = {}): SiteResponse {
        check(active())
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(30,TimeUnit.SECONDS)
            .dns(object : Dns {
                override fun lookup(hostname: String) = Dns.SYSTEM.lookup(hostname).filter(::external)
            }).addNetworkInterceptor {
                check(active() && external(requireNotNull(it.connection()).socket().inetAddress))
                it.proceed(it.request())
            }.build()
        try {
            client.newCall(request).also(register).execute().use { response ->
                require(!response.isRedirect && active())
                val bytes = response.peekBody(limit+1L).bytes()
                require(bytes.size <= limit)
                val safe = response.headers.names().filterNot { it.startsWith("set-cookie",true) }.associateWith { response.header(it).orEmpty() }
                return SiteResponse(id,response.code,safe,Base64.getEncoder().encodeToString(bytes))
            }
        } finally { client.connectionPool.evictAll() }
    }
}
