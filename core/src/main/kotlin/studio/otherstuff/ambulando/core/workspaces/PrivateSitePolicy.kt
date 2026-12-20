package studio.otherstuff.ambulando.core.workspaces

import kotlinx.serialization.Serializable
import studio.otherstuff.ambulando.core.transport.FileRecord

/**
 * Recognition of private NSite packages. The extension or type is an intent signal only:
 * trust always comes from the authenticated File record, its digest and the strict package parse.
 */
object NSitePackage {
    const val EXTENSION = ".nsite"
    const val MIME = "application/vnd.ambulando.nsite+zip"

    private fun type(value: String?) = value?.substringBefore(';')?.trim()?.lowercase()

    /** A `.nsite` File, whatever type the uploader recorded (pickers commonly send `application/octet-stream`). */
    fun declared(name: String, contentType: String?) = name.endsWith(EXTENSION, true) || type(contentType) == MIME

    /** A legacy ZIP that may contain a package. Ordinary ZIPs share this signal, so they need the package parse first. */
    fun legacy(name: String, contentType: String?) =
        !declared(name, contentType) && (name.endsWith(".zip", true) || type(contentType) == "application/zip")

    fun candidate(name: String, contentType: String?) = declared(name, contentType) || legacy(name, contentType)
}

fun FileRecord.isDeclaredNSite() = NSitePackage.declared(displayName, contentType)
fun FileRecord.isPrivatePackageCandidate() = NSitePackage.candidate(displayName, contentType)

/** The newest revision and digest ever trusted for one File in one boundary. It survives uninstallation. */
@Serializable
data class SiteHighWater(val revision: Long, val digest: String)

enum class SiteChange { INSTALL, UPDATE, REPAIR }

class SiteChangeRefused(message: String) : IllegalArgumentException(message)

/** Refuses a File revision older than the [trusted] one, e.g. a server row rolled back below an installation. */
fun refuseOlderRevision(revision: Long, trusted: Long) {
    if (revision < trusted) throw SiteChangeRefused("Revision $revision is older than trusted revision $trusted.")
}

/**
 * Decide whether [next] may replace [previous]. An update keeps the File, channel, scope, alias and installation
 * (so its storage profile), and must be a newer revision. The same revision is accepted only with identical
 * bytes, as a local repair. The high-water mark prevents a rollback even after uninstalling.
 */
fun siteChange(previous: InstalledSite?, next: InstalledSite, highWater: SiteHighWater?): SiteChange {
    if (highWater != null) {
        refuseOlderRevision(next.revision, highWater.revision)
        if (next.revision == highWater.revision && next.digest != highWater.digest)
            throw SiteChangeRefused("Revision ${next.revision} changed without a new revision.")
    }
    if (previous == null) return SiteChange.INSTALL
    if (previous.boundary != next.boundary || previous.file != next.file || previous.channel != next.channel ||
        previous.sourceScope != next.sourceScope || previous.manifest.alias != next.manifest.alias ||
        previous.installation != next.installation)
        throw SiteChangeRefused("An update must keep the File, channel, alias and installation.")
    return when {
        next.revision > previous.revision -> SiteChange.UPDATE
        next == previous -> SiteChange.REPAIR
        next.revision == previous.revision -> throw SiteChangeRefused("Revision ${next.revision} changed without a new revision.")
        else -> throw SiteChangeRefused("Revision ${next.revision} is older than installed revision ${previous.revision}.")
    }
}

fun SiteHighWater?.advance(site: InstalledSite): SiteHighWater =
    if (this == null || site.revision > revision) SiteHighWater(site.revision, site.digest) else this

/** What the locally synced File says about an installation. Computed from SQLite only. */
sealed interface SiteFreshness {
    data object Current : SiteFreshness
    data class UpdateAvailable(val latest: Long) : SiteFreshness
    /** The File reports a revision that may not replace the installation (same revision with other bytes, or older). */
    data class Refused(val latest: Long) : SiteFreshness
    data object Unknown : SiteFreshness
}

fun InstalledSite.freshness(latest: FileRecord?): SiteFreshness {
    if (latest == null || latest.id != file) return SiteFreshness.Unknown
    return when {
        latest.rowVersion > revision -> SiteFreshness.UpdateAvailable(latest.rowVersion)
        latest.rowVersion == revision && (latest.sha256 == null || latest.sha256 == digest) -> SiteFreshness.Current
        else -> SiteFreshness.Refused(latest.rowVersion)
    }
}
