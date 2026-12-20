package studio.otherstuff.ambulando.app.browser

import java.net.URI

internal fun siteLaunchUrl(alias: String, destination: String?): String? {
    val url = destination ?: "https://$alias/"
    val address = runCatching { URI(url) }.getOrNull() ?: return null
    return url.takeIf {
        address.scheme == "https" && address.host == alias &&
            address.rawUserInfo == null && address.port in listOf(-1, 443)
    }
}

// Existing viewers keep their slots until the verified replacement starts loading.
internal fun <T> evictionCandidate(tabs: List<T>, limit: Int, replacing: List<T>, selected: (T) -> Boolean): T? =
    if (tabs.size >= limit && replacing.isEmpty()) tabs.firstOrNull { !selected(it) } else null

// A staged viewer opens beside the viewers it replaces, so it needs a free slot only when it replaces none.
internal fun stageFits(open: Int, limit: Int, replacing: Int) = replacing > 0 || open < limit
