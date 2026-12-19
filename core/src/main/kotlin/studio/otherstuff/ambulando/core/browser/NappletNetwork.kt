package studio.otherstuff.ambulando.core.browser

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

object NappletNetwork {
    const val DAY = 86_400_000L
    const val DENIED = -1L

    /** Missing and expired choices require a new explicit decision. */
    fun decision(until: Long, now: Long = System.currentTimeMillis()): Boolean? = when {
        until == DENIED -> false
        until > now -> true
        else -> null
    }

    /** Set before execute so OkHttp cancels a stalled exchange at the earlier of both limits. */
    fun limitToGrant(call: okhttp3.Call, until: Long) {
        if (until == Long.MAX_VALUE) return
        val now = System.currentTimeMillis()
        if (until <= now) call.cancel()
        else call.timeout().deadline(until - now, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    fun request(raw: String): Request {
        require(raw.length <= 4096 && raw.startsWith("https://", true))
        require(raw.none { it <= ' ' || it == '\\' || it == '#' })
        require('@' !in raw.substringAfter("://").substringBefore('/').substringBefore('?'))
        val url = raw.toHttpUrl()
        require(url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty())
        val host = url.host.trimEnd('.')
        // OkHttp may bypass its DNS callback for an IP literal.
        require(':' !in host && host.any { it in 'a'..'z' })
        require('.' in host && !host.endsWith(".local") && !host.endsWith(".localhost"))
        return Request.Builder().url(url).header("User-Agent", "Ambulando-Android/1.0 (Napplet HTTPS)").get().build()
    }

    fun get(id: Int, url: String, register: (okhttp3.Call) -> Unit = {}, active: () -> Boolean): SiteResponse {
        val response = SiteFetch.send(request(url), id, 1024 * 1024, active, register)
        require(response.status !in 300..399)
        return response.copy(headers = emptyMap())
    }
}
